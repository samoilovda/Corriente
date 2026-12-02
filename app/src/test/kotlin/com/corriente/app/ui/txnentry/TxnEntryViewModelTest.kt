package com.corriente.app.ui.txnentry

import androidx.compose.material3.SnackbarResult
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.corriente.app.R
import com.corriente.app.navigation.PaneFormStore
import com.corriente.app.ui.accounts.FakeAccountDao
import com.corriente.app.ui.common.CategoryEditUndoViewModel
import com.corriente.app.ui.common.JustSaved
import com.corriente.app.ui.categories.FakeCategoryDao
import com.corriente.app.ui.currencies.FakeCurrencyDao
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CategoryEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.db.entity.CurrencyEntity
import com.corriente.data.db.entity.TxnEntity
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class TxnEntryViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val today = LocalDate.of(2026, 6, 15)

    private class Fakes {
        val txnDao = FakeTxnDao()
        val accountDao = FakeAccountDao()
        val currencyDao = FakeCurrencyDao(
            listOf(
                CurrencyEntity("RUB", 2, 2, "₽", true, 0),
                CurrencyEntity("CLP", 0, 0, "$", true, 1),
            ),
        )
        val categoryDao = FakeCategoryDao()
    }

    private suspend fun Fakes.seed() {
        accountDao.insert(entityAccount("acc-rub", "Наличные", "RUB"))
        accountDao.insert(entityAccount("acc-clp", "Песо", "CLP"))
        categoryDao.insert(entityCategory("cat-food", "Еда", CategoryKind.EXPENSE))
        categoryDao.insert(entityCategory("cat-salary", "Зарплата", CategoryKind.INCOME))
    }

    private fun entityAccount(id: String, name: String, code: String) = AccountEntity(
        id = id, name = name, currencyCode = code, kind = AccountKind.CASH,
        openingBalanceMinor = 0, color = 0,
    )

    private fun entityCategory(id: String, name: String, kind: CategoryKind) = CategoryEntity(
        id = id, name = name, kind = kind, color = 0,
    )

    private fun vm(
        fakes: Fakes,
        editingTxnId: String? = null,
        initialKind: EntryKind = EntryKind.EXPENSE,
        savedStateHandle: androidx.lifecycle.SavedStateHandle = androidx.lifecycle.SavedStateHandle(),
        initialCategoryId: String? = null,
        initialAccountId: String? = null,
        repeatTxnId: String? = null,
        pinned: com.corriente.data.quickentry.PinnedEntries = com.corriente.data.quickentry.InMemoryPinnedEntries(),
        favourites: com.corriente.data.quickentry.FavouriteCategories = com.corriente.data.quickentry.InMemoryFavouriteCategories(),
        lastAccount: LastAccountStore = LastAccountStore.None,
        localToday: () -> LocalDate = { today },
        categoryUndo: CategoryEditUndoViewModel? = null,
    ): TxnEntryViewModel = TxnEntryViewModel(
        txns = TxnRepository(fakes.txnDao, fakes.accountDao),
        accounts = AccountRepository(fakes.accountDao),
        categories = CategoryRepository(fakes.categoryDao),
        currencies = CurrencyRepository(fakes.currencyDao),
        editingTxnId = editingTxnId,
        initialKind = initialKind,
        today = localToday,
        initialCategoryId = initialCategoryId,
        initialAccountId = initialAccountId,
        repeatTxnId = repeatTxnId,
        savedStateHandle = savedStateHandle,
        pinnedEntries = pinned,
        favouriteCategories = favourites,
        lastAccount = lastAccount,
        categoryUndo = categoryUndo,
    )

    private fun CoroutineScope.observe(model: TxnEntryViewModel) {
        launch { model.uiState.collect {} }
        launch { model.finished.collect {} }
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `initialKind INCOME opens the form on the income branch`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes, initialKind = EntryKind.INCOME)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertEquals(EntryKind.INCOME, model.uiState.value.kind)
        assertEquals(listOf("Зарплата"), model.uiState.value.categories.map { it.name })
    }

    // Перетаскивание в панели категорий: новый порядок сохраняется в БД и приходит обратно в состояние формы.
    @Test
    fun `reordering categories changes the order shown in the form`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        fakes.categoryDao.insert(entityCategory("cat-taxi", "Такси", CategoryKind.EXPENSE))
        fakes.categoryDao.insert(entityCategory("cat-cafe", "Кафе", CategoryKind.EXPENSE))
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertEquals(listOf("cat-food", "cat-taxi", "cat-cafe"), model.uiState.value.categories.map { it.id })

        model.reorderCategories(listOf("cat-cafe", "cat-food", "cat-taxi"))
        advanceUntilIdle()

        assertEquals(listOf("cat-cafe", "cat-food", "cat-taxi"), model.uiState.value.categories.map { it.id })
    }

    @Test
    fun `favourite categories follow the setting, keep a limit of four per kind and drop with the kind`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        listOf("a", "b", "c", "d", "e").forEach { fakes.categoryDao.insert(entityCategory("cat-$it", it.uppercase(), CategoryKind.EXPENSE)) }
        val favourites = com.corriente.data.quickentry.InMemoryFavouriteCategories()
        val model = vm(fakes, favourites = favourites)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertFalse(model.uiState.value.favouritesEnabled)

        favourites.setEnabled(true)
        listOf("cat-c", "cat-a", "cat-e", "cat-b", "cat-d").forEach { model.addFavourite(it) }
        advanceUntilIdle()

        assertTrue(model.uiState.value.favouritesEnabled)
        assertEquals(listOf("cat-c", "cat-a", "cat-e", "cat-b"), model.uiState.value.favouriteCategories.map { it.id })

        model.removeFavourite("cat-a")
        advanceUntilIdle()
        assertEquals(listOf("cat-c", "cat-e", "cat-b"), model.uiState.value.favouriteCategories.map { it.id })

        model.setKind(EntryKind.INCOME)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), model.uiState.value.favouriteCategories.map { it.id })
    }

    // Тап по иконке категории на главном: форма открывается с этой категорией и выбранным в шапке счётом.
    @Test
    fun `preset category and account from the overview are applied to a new entry`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes, initialCategoryId = "cat-food", initialAccountId = "acc-clp")
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertEquals("cat-food", model.uiState.value.selectedCategoryId)
        assertEquals("acc-clp", model.uiState.value.selectedAccountId)
        assertEquals("CLP", model.uiState.value.currency?.code?.code)

        // неизвестный счёт (удалён/в архиве) — обычный счёт по умолчанию
        val other = vm(Fakes().apply { seed() }, initialCategoryId = "cat-food", initialAccountId = "gone")
        backgroundScope.observe(other)
        advanceUntilIdle()
        assertEquals("acc-rub", other.uiState.value.selectedAccountId)
    }

    @Test
    fun `account of the last saved entry is remembered and preselected next time`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        var stored: String? = null
        val store = object : LastAccountStore {
            override fun get() = stored
            override fun set(accountId: String) { stored = accountId }
        }
        val first = vm(fakes, lastAccount = store)
        backgroundScope.observe(first)
        advanceUntilIdle()
        first.selectAccount("acc-clp")
        first.pressDigit('5')
        advanceUntilIdle()
        first.save()
        advanceUntilIdle()
        assertEquals("acc-clp", stored)

        val second = vm(fakes, lastAccount = store)
        backgroundScope.observe(second)
        advanceUntilIdle()
        assertEquals("acc-clp", second.uiState.value.selectedAccountId)
    }

    @Test
    fun `first account is selected by default and its currency drives the keypad`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertEquals("acc-rub", model.uiState.value.selectedAccountId)
        assertEquals("RUB", model.uiState.value.currency?.code?.code)
    }

    @Test
    fun `cannot save with an empty amount, can once digits are entered`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertFalse(model.uiState.value.canSave)
        assertFalse(model.save())

        model.pressDigit('5'); model.pressDigit('0')
        advanceUntilIdle()
        assertTrue(model.uiState.value.canSave)
    }

    @Test
    fun `calculator adds two amounts before saving`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        // 12.50 + 3.20 = 15.70
        model.pressDigit('1'); model.pressDigit('2'); model.pressDecimalPoint(); model.pressDigit('5')
        model.pressOp(com.corriente.money.CalcOp.PLUS)
        model.pressDigit('3'); model.pressDecimalPoint(); model.pressDigit('2')
        advanceUntilIdle()
        assertTrue(model.uiState.value.hasPendingCalc)
        assertTrue(model.uiState.value.canSave) // резолвится 15.70

        model.pressEquals()
        advanceUntilIdle()
        assertFalse(model.uiState.value.hasPendingCalc)
        assertTrue(model.save())
        advanceUntilIdle()

        assertEquals(1570L, fakes.txnDao.rows.value.single().amountMinor)
    }

    @Test
    fun `calculator multiplies an amount by a plain number`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        // 12.50 × 3 = 37.50 (второй операнд — множитель, не сумма)
        model.pressDigit('1'); model.pressDigit('2'); model.pressDecimalPoint(); model.pressDigit('5')
        model.pressOp(com.corriente.money.CalcOp.TIMES)
        model.pressDigit('3')
        model.pressEquals()
        advanceUntilIdle()

        assertTrue(model.save())
        advanceUntilIdle()
        assertEquals(3750L, fakes.txnDao.rows.value.single().amountMinor)
    }

    @Test
    fun `calculator divides an amount by a plain number`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        // 100.00 ÷ 4 = 25.00
        model.pressDigit('1'); model.pressDigit('0'); model.pressDigit('0')
        model.pressOp(com.corriente.money.CalcOp.DIVIDE)
        model.pressDigit('4')
        model.pressEquals()
        advanceUntilIdle()

        assertTrue(model.save())
        advanceUntilIdle()
        assertEquals(2500L, fakes.txnDao.rows.value.single().amountMinor)
    }

    private fun TxnEntryViewModel.type(text: String) = text.forEach {
        if (it == '.') pressDecimalPoint() else pressDigit(it)
    }

    @Test
    fun `calculator overflow on multiply does not crash, blocks save and backspace recovers`() =
        runTest(dispatcher) {
            val model = vm(Fakes().apply { seed() })
            backgroundScope.observe(model)
            advanceUntilIdle()

            model.type("9".repeat(15))
            model.pressOp(com.corriente.money.CalcOp.TIMES)
            model.type("999999")
            model.pressEquals()
            advanceUntilIdle()

            assertTrue(model.uiState.value.calcOverflow)
            assertFalse(model.uiState.value.canSave)
            assertFalse(model.save())

            model.pressBackspace(); model.pressBackspace(); model.pressBackspace(); model.pressBackspace()
            model.pressBackspace(); model.pressBackspace()
            model.type("2")
            advanceUntilIdle()
            assertFalse(model.uiState.value.calcOverflow)
            assertTrue(model.uiState.value.canSave)
        }

    @Test
    fun `calculator overflow on divide by a tiny number does not crash`() = runTest(dispatcher) {
        val model = vm(Fakes().apply { seed() })
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.type("9".repeat(16))
        model.pressOp(com.corriente.money.CalcOp.DIVIDE)
        model.type("0.01")
        model.pressEquals()
        advanceUntilIdle()

        assertTrue(model.uiState.value.calcOverflow)
        assertFalse(model.uiState.value.canSave)
    }

    @Test
    fun `repeated plus of the maximum amount does not crash`() = runTest(dispatcher) {
        val model = vm(Fakes().apply { seed() })
        backgroundScope.observe(model)
        advanceUntilIdle()

        var overflowed = false
        repeat(10) {
            if (overflowed) return@repeat
            model.type("9".repeat(16))
            model.pressOp(com.corriente.money.CalcOp.PLUS)
            advanceUntilIdle()
            overflowed = model.uiState.value.calcOverflow
        }

        assertTrue(overflowed)
        assertFalse(model.uiState.value.canSave)
    }

    @Test
    fun `chained subtraction driving the accumulator negative does not crash the amount field`() =
        runTest(dispatcher) {
            val fakes = Fakes().apply { seed() }
            val model = vm(fakes)
            backgroundScope.observe(model)
            advanceUntilIdle()

            // 5 − 10 − 3 : после второго «−» накопитель = −5 (AmountInput.fromMinor его не принял бы)
            model.pressDigit('5')
            model.pressOp(com.corriente.money.CalcOp.MINUS)
            model.pressDigit('1'); model.pressDigit('0')
            model.pressOp(com.corriente.money.CalcOp.MINUS)
            model.pressDigit('3')
            advanceUntilIdle()

            assertEquals("−5 − 3", model.uiState.value.amountText) // не бросает, знак вынесен в строку
            assertFalse(model.uiState.value.canSave)                // итог −8, сохранять нечего

            // добить до плюса: −8 + 20 = 12
            model.pressOp(com.corriente.money.CalcOp.PLUS)
            model.pressDigit('2'); model.pressDigit('0')
            model.pressEquals()
            advanceUntilIdle()
            assertFalse(model.uiState.value.hasPendingCalc)
            assertTrue(model.uiState.value.canSave)
            assertTrue(model.save())
            advanceUntilIdle()
            assertEquals(1200L, fakes.txnDao.rows.value.single().amountMinor)
        }

    @Test
    fun `saving an expense writes a positive amount in the account currency with the chosen category`() =
        runTest(dispatcher) {
            val fakes = Fakes().apply { seed() }
            val model = vm(fakes)
            backgroundScope.observe(model)
            advanceUntilIdle()

            model.selectCategory("cat-food")
            model.pressDigit('1'); model.pressDigit('2'); model.pressDecimalPoint(); model.pressDigit('5')
            model.setNote("  обед  ")
            advanceUntilIdle()
            assertTrue(model.save())
            advanceUntilIdle()

            val row = fakes.txnDao.rows.value.single()
            assertEquals(TxnKind.EXPENSE, row.kind)
            assertEquals(1250L, row.amountMinor)          // 12.50, положительное (I-1)
            assertEquals("RUB", row.currencyCode)          // из счёта (I-15)
            assertEquals("acc-rub", row.accountId)
            assertEquals("cat-food", row.categoryId)
            assertEquals("обед", row.note)
            assertEquals(today.toString(), row.date)
            assertTrue(model.finished.value)
        }

    // Регрессия: save() не проверял, что запись уже в полёте — двойной тап «Сохранить» до
    // навигации прочь с экрана создавал вторую операцию. `saving` в форме, зеркалимое в
    // uiState, обязано блокировать повторный вызов, пока первая запись не завершится.
    @Test
    fun `a second save call while the first is settling is a no-op`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.selectCategory("cat-food")
        model.pressDigit('1'); model.pressDigit('2'); model.pressDecimalPoint(); model.pressDigit('5')
        advanceUntilIdle()

        assertTrue(model.save())
        // Даёт uiState догнать form.saving=true, не дожидаясь, пока запись полностью осядет.
        dispatcher.scheduler.runCurrent()
        assertFalse(model.save())
        advanceUntilIdle()

        assertEquals(1, fakes.txnDao.rows.value.size)
    }

    // U02: два тапа подряд в одном кадре — uiState ещё не пересчитан, но запись всё равно одна.
    @Test
    fun `back-to-back saves before uiState catches up write exactly one transaction`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.pressDigit('7')
        advanceUntilIdle()

        assertTrue(model.save())
        assertFalse(model.save())
        assertFalse(model.save())
        advanceUntilIdle()

        assertEquals(1, fakes.txnDao.rows.value.size)
    }

    // U02: категория → сумма и сумма → категория: выбор категории ничего не записывает сам.
    @Test
    fun `choosing a category never saves by itself, only the explicit action does`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.selectCategory("cat-food")
        model.pressDigit('5')
        model.selectCategory(null)
        model.selectCategory("cat-food")
        advanceUntilIdle()
        assertTrue(fakes.txnDao.rows.value.isEmpty())

        assertTrue(model.save())
        advanceUntilIdle()
        assertEquals(1, fakes.txnDao.rows.value.size)
        assertEquals("cat-food", fakes.txnDao.rows.value.single().categoryId)
    }

    // Тап по категории в листе при введённой сумме — сразу запись, с этой категорией, даже если uiState ещё не догнал выбор.
    @Test
    fun `category tap with an amount saves at once with that category`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val undo = CategoryEditUndoViewModel(TxnRepository(fakes.txnDao, fakes.accountDao))
        val model = vm(fakes, categoryUndo = undo)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.pressDigit('4'); model.pressDigit('2')
        advanceUntilIdle()

        assertTrue(model.selectCategoryAndSave("cat-food"))
        advanceUntilIdle()

        val row = fakes.txnDao.rows.value.single()
        assertEquals("cat-food", row.categoryId)
        assertEquals(4200L, row.amountMinor)
        assertTrue(model.finished.value)
        assertEquals(row.id, JustSaved.pending.value?.txnId)
        JustSaved.pending.value = null
        assertNull(undo.pending.value)
    }

    @Test
    fun `category tap without an amount only selects`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        assertFalse(model.selectCategoryAndSave("cat-food"))
        advanceUntilIdle()

        assertTrue(fakes.txnDao.rows.value.isEmpty())
        assertEquals("cat-food", model.uiState.value.selectedCategoryId)
        assertFalse(model.finished.value)
    }

    @Test
    fun `changing the category of an existing expense saves it without pressing save`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        fakes.categoryDao.insert(entityCategory("cat-taxi", "Такси", CategoryKind.EXPENSE))
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        repo.addExpense(
            "acc-rub", com.corriente.money.Money(com.corriente.money.Minor(12_50), com.corriente.money.CurrencyCode("RUB")),
            "cat-food", today, "обед",
        )
        val id = fakes.txnDao.rows.value.single().id
        val undo = CategoryEditUndoViewModel(repo)
        val model = vm(fakes, editingTxnId = id, categoryUndo = undo)
        backgroundScope.observe(model)
        advanceUntilIdle()

        val original = fakes.txnDao.rows.value.single()
        // Та же категория — ничего не пишем и форму не закрываем.
        assertFalse(model.selectCategoryAndSave("cat-food"))
        advanceUntilIdle()
        assertFalse(model.finished.value)
        assertEquals(original, fakes.txnDao.rows.value.single())
        assertNull(undo.pending.value)

        repeat(5) { model.pressBackspace() }
        model.pressDigit('3')
        model.setNote("дорога")
        model.selectDate(today.minusDays(1))
        advanceUntilIdle()
        assertTrue(model.selectCategoryAndSave("cat-taxi"))
        advanceUntilIdle()

        val row = fakes.txnDao.rows.value.single()
        assertEquals("cat-taxi", row.categoryId)
        assertEquals(300L, row.amountMinor)
        assertEquals("дорога", row.note)
        assertEquals(today.minusDays(1).toString(), row.date)
        assertTrue(model.finished.value)
        val edit = checkNotNull(undo.pending.value)
        assertEquals(id, edit.change.txnId)
        undo.finish(edit, undo = true)
        undo.finish(edit, undo = true)
        advanceUntilIdle()
        val restored = fakes.txnDao.rows.value.single()
        assertEquals(original, restored.copy(updatedAt = original.updatedAt))
        assertTrue(restored.updatedAt > row.updatedAt)
        assertNull(undo.pending.value)
        assertNull(undo.messages.value)
    }

    @Test
    fun quickCategoryEditRejectsAChangeSinceTheFormWasOpened() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val original = repo.addExpense("acc-rub", Money(Minor(10_000), CurrencyCode("RUB")), "cat-food", today)
        val handle = SavedStateHandle()
        val undo = CategoryEditUndoViewModel(repo)
        val model = vm(fakes, editingTxnId = original.id, savedStateHandle = handle, categoryUndo = undo)
        backgroundScope.observe(model)
        advanceUntilIdle()

        // Две версии могут иметь одинаковое время изменения. Сравниваем саму строку.
        val synced = fakes.txnDao.rows.value.single().copy(amountMinor = 12_000)
        fakes.txnDao.update(synced)
        val restoredHandle = SavedStateHandle(handle.keys().associateWith { handle.get<Any>(it) })
        val restored = vm(fakes, editingTxnId = original.id, savedStateHandle = restoredHandle, categoryUndo = undo)
        backgroundScope.observe(restored)
        advanceUntilIdle()

        for (entry in listOf(model, restored)) {
            assertTrue(entry.selectCategoryAndSave(null))
            advanceUntilIdle()
            assertEquals(synced, fakes.txnDao.rows.value.single())
            assertFalse(entry.finished.value)
            assertNull(undo.pending.value)
            assertEquals(R.string.txn_entry_conflict_title, entry.messages.value?.resId)
        }
    }

    @Test
    fun explicitSaveCannotOverwriteSyncAfterCategoryConflict() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val original = repo.addExpense("acc-rub", Money(Minor(10_000), CurrencyCode("RUB")), "cat-food", today)
        val model = vm(fakes, editingTxnId = original.id)
        backgroundScope.observe(model)
        advanceUntilIdle()

        val synced = fakes.txnDao.rows.value.single().copy(amountMinor = 15_000, note = "синхронизация")
        fakes.txnDao.update(synced)
        assertTrue(model.selectCategoryAndSave(null))
        advanceUntilIdle()
        assertEquals(synced, fakes.txnDao.rows.value.single())

        model.consumeMessage()
        assertTrue(model.save())
        advanceUntilIdle()
        assertEquals(synced, fakes.txnDao.rows.value.single())
        assertFalse(model.finished.value)
        assertEquals(R.string.txn_entry_conflict_title, model.messages.value?.resId)

        model.reloadEditing()
        advanceUntilIdle()
        assertNull(model.messages.value)
        assertFalse(model.uiState.value.dirty)
        assertEquals(Minor(15_000), model.uiState.value.resolvedMinor())
        assertEquals("cat-food", model.uiState.value.selectedCategoryId)
        model.setNote("новая заметка")
        advanceUntilIdle()
        assertTrue(model.save())
        advanceUntilIdle()
        assertTrue(model.finished.value)
        assertEquals(15_000L, fakes.txnDao.rows.value.single().amountMinor)
        assertEquals("новая заметка", fakes.txnDao.rows.value.single().note)
    }

    @Test
    fun legacyDraftCanSaveOnlyWhenItsOriginalFieldsStillMatch() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val original = repo.addExpense("acc-rub", Money(Minor(10_000), CurrencyCode("RUB")), "cat-food", today)
        val handle = SavedStateHandle()
        val model = vm(fakes, editingTxnId = original.id, savedStateHandle = handle)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.setNote("черновик")
        advanceUntilIdle()
        val legacyState = handle.keys().filterNot { it == "txn_entry.entry_snapshot" }
            .associateWith { handle.get<Any>(it) }

        val upgradedHandle = SavedStateHandle(legacyState)
        val unchanged = vm(fakes, editingTxnId = original.id, savedStateHandle = upgradedHandle)
        backgroundScope.observe(unchanged)
        advanceUntilIdle()
        assertTrue("txn_entry.entry_snapshot" in upgradedHandle.keys())
        assertTrue(unchanged.selectCategoryAndSave(null))
        advanceUntilIdle()
        assertTrue(unchanged.finished.value)
        assertEquals("черновик", fakes.txnDao.rows.value.single().note)
        assertNull(fakes.txnDao.rows.value.single().categoryId)

        val synced = fakes.txnDao.rows.value.single().copy(amountMinor = 15_000, categoryId = "cat-food", note = null)
        fakes.txnDao.update(synced)
        val outdated = vm(fakes, editingTxnId = original.id, savedStateHandle = SavedStateHandle(legacyState))
        backgroundScope.observe(outdated)
        advanceUntilIdle()
        assertTrue(outdated.save())
        advanceUntilIdle()
        assertEquals(synced, fakes.txnDao.rows.value.single())
        assertFalse(outdated.finished.value)
        assertEquals(R.string.txn_entry_conflict_title, outdated.messages.value?.resId)
    }

    @Test
    fun recreatedPaneWithTheSameDefaultKeyLoadsTheNewOperation() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val amount = Money(Minor(1250), CurrencyCode("RUB"))
        val first = repo.addExpense("acc-rub", amount, "cat-food", today, "первая")
        val second = repo.addExpense("acc-rub", amount, "cat-food", today, "вторая")
        val firstStore = PaneFormStore()
        val firstPane = ViewModelProvider.create(firstStore, viewModelFactory {
            initializer { vm(fakes, editingTxnId = first.id) }
        })[TxnEntryViewModel::class]
        backgroundScope.observe(firstPane)
        advanceUntilIdle()
        assertEquals("первая", firstPane.uiState.value.note)
        val firstScope = firstPane.viewModelScope
        firstStore.close(firstPane)
        assertFalse(firstScope.isActive)

        val recreatedStore = PaneFormStore()
        val secondPane = ViewModelProvider.create(recreatedStore, viewModelFactory {
            initializer { vm(fakes, editingTxnId = second.id) }
        })[TxnEntryViewModel::class]
        backgroundScope.observe(secondPane)
        advanceUntilIdle()
        assertEquals("вторая", secondPane.uiState.value.note)
        assertFalse(secondPane.finished.value)
        recreatedStore.close(secondPane)
    }

    @Test
    fun categoryUndoSurvivesCancellationOfTheSnackbarPresenter() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val amount = Money(Minor(1250), CurrencyCode("RUB"))
        val original = repo.addExpense("acc-rub", amount, "cat-food", today)
        var now = 0L
        val undo = CategoryEditUndoViewModel(repo, nowMs = { now })
        val model = vm(fakes, editingTxnId = original.id, categoryUndo = undo)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertTrue(model.selectCategoryAndSave(null))
        advanceUntilIdle()
        val edit = checkNotNull(undo.pending.value)
        now = edit.savedAtMs
        val showing = CompletableDeferred<Unit>()
        val presenter = launch {
            undo.present(edit) {
                showing.complete(Unit)
                awaitCancellation()
            }
        }
        showing.await()
        now += 1_000
        presenter.cancelAndJoin()
        assertEquals(edit, undo.pending.value)

        undo.present(edit) { SnackbarResult.ActionPerformed }
        advanceUntilIdle()
        assertNull(undo.pending.value)
        assertEquals("cat-food", fakes.txnDao.rows.value.single().categoryId)
    }

    @Test
    fun categoryUndoReachesTheListAfterSwitchingPanesDuringTheWrite() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val amount = Money(Minor(1250), CurrencyCode("RUB"))
        val first = repo.addExpense("acc-rub", amount, "cat-food", today)
        val second = repo.addExpense("acc-rub", amount, "cat-food", today)
        val undo = CategoryEditUndoViewModel(repo)
        val firstStore = PaneFormStore()
        val firstPane = ViewModelProvider.create(firstStore, viewModelFactory {
            initializer { vm(fakes, editingTxnId = first.id, categoryUndo = undo) }
        })[TxnEntryViewModel::class]
        val observation = backgroundScope.launch { firstPane.uiState.collect {} }
        runCurrent()
        val startWrite = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        fakes.txnDao.beforeUpdate = {
            startWrite.complete(Unit)
            finishWrite.await()
        }
        assertTrue(firstPane.selectCategoryAndSave(null))
        startWrite.await()
        assertNull(undo.pending.value)

        observation.cancelAndJoin()
        val firstScope = firstPane.viewModelScope
        firstStore.close(firstPane)
        assertTrue(firstScope.isActive)
        val secondStore = PaneFormStore()
        val secondPane = ViewModelProvider.create(secondStore, viewModelFactory {
            initializer { vm(fakes, editingTxnId = second.id, categoryUndo = undo) }
        })[TxnEntryViewModel::class]
        backgroundScope.observe(secondPane)
        finishWrite.complete(Unit)
        advanceUntilIdle()

        assertTrue(firstPane.finished.value)
        assertFalse(firstScope.isActive)
        assertFalse(secondPane.finished.value)
        assertEquals(first.id, undo.pending.value?.change?.txnId)
        assertEquals("cat-food", secondPane.uiState.value.selectedCategoryId)
        secondStore.close(secondPane)
    }

    @Test
    fun `clearing the category can be undone unless a newer change won`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val original = repo.addExpense(
            "acc-rub", com.corriente.money.Money(com.corriente.money.Minor(1250), com.corriente.money.CurrencyCode("RUB")),
            "cat-food", today,
        )
        val undo = CategoryEditUndoViewModel(repo)
        val model = vm(fakes, editingTxnId = original.id, categoryUndo = undo)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertTrue(model.selectCategoryAndSave(null))
        advanceUntilIdle()
        assertNull(fakes.txnDao.rows.value.single().categoryId)

        val edit = checkNotNull(undo.pending.value)
        undo.offer(edit.copy(savedAtMs = 0))
        undo.finish(checkNotNull(undo.pending.value), undo = true)
        assertEquals(R.string.txn_category_undo_unavailable, undo.messages.value?.resId)
        assertNull(fakes.txnDao.rows.value.single().categoryId)

        val newer = fakes.txnDao.rows.value.single().copy(note = "синхронизация")
        fakes.txnDao.update(newer)
        undo.consumeMessage()
        undo.offer(edit)
        undo.finish(edit, undo = true)
        advanceUntilIdle()
        assertEquals(newer, fakes.txnDao.rows.value.single())
        assertEquals(R.string.txn_category_undo_unavailable, undo.messages.value?.resId)

        repo.deleteById(original.id)
        assertFalse(repo.undoEntryEdit(edit.change))
        assertTrue(fakes.txnDao.rows.value.isEmpty())
    }

    @Test
    fun `failed category write and explicit save leave no category undo event`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val original = repo.addExpense(
            "acc-rub", com.corriente.money.Money(com.corriente.money.Minor(1250), com.corriente.money.CurrencyCode("RUB")),
            "cat-food", today,
        )
        val undo = CategoryEditUndoViewModel(repo)
        val model = vm(fakes, editingTxnId = original.id, categoryUndo = undo)
        backgroundScope.observe(model)
        advanceUntilIdle()

        fakes.txnDao.failWith = IllegalStateException("Ошибка записи")
        assertTrue(model.selectCategoryAndSave(null))
        advanceUntilIdle()
        assertEquals(original, repo.getById(original.id))
        assertNull(undo.pending.value)
        assertFalse(model.finished.value)
        assertEquals(R.string.txn_entry_error_save, model.messages.value?.resId)

        fakes.txnDao.failWith = null
        assertTrue(model.save())
        advanceUntilIdle()
        assertTrue(model.finished.value)
        assertNull(fakes.txnDao.rows.value.single().categoryId)
        assertNull(undo.pending.value)
    }

    @Test
    fun `yesterday uses the local date at the time of selection and leaves the draft intact`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        var localDay = LocalDate.of(2025, 12, 31)
        val model = vm(fakes, localToday = { localDay })
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectAccount("acc-clp")
        advanceUntilIdle()
        model.pressDigit('4')
        model.pressOp(com.corriente.money.CalcOp.PLUS)
        model.pressDigit('2')
        model.setNote("заметка")
        advanceUntilIdle()
        val draft = model.uiState.value

        localDay = LocalDate.of(2026, 1, 1)
        model.selectYesterday()
        advanceUntilIdle()
        assertEquals(draft.copy(date = LocalDate.of(2025, 12, 31)), model.uiState.value)

        localDay = LocalDate.of(2028, 3, 1)
        model.selectYesterday()
        advanceUntilIdle()
        assertEquals(draft.copy(date = LocalDate.of(2028, 2, 29)), model.uiState.value)
        assertTrue(fakes.txnDao.rows.value.isEmpty())
    }

    // U06: «есть изменения» — относительно исходной формы, а не «нажимал ли что-то».
    @Test
    fun `dirty is relative to the initial form`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertFalse(model.uiState.value.dirty)

        model.pressDigit('3')
        advanceUntilIdle()
        assertTrue(model.uiState.value.dirty)

        model.pressBackspace()
        advanceUntilIdle()
        assertFalse(model.uiState.value.dirty)

        model.setNote("кофе")
        advanceUntilIdle()
        assertTrue(model.uiState.value.dirty)
    }

    @Test
    fun `prefilled edit form is clean until changed and dirtiness survives process recreation`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        TxnRepository(fakes.txnDao, fakes.accountDao).addExpense(
            "acc-rub", com.corriente.money.Money(com.corriente.money.Minor(12_50), com.corriente.money.CurrencyCode("RUB")),
            "cat-food", today, "обед",
        )
        val id = fakes.txnDao.rows.value.single().id
        val handle = androidx.lifecycle.SavedStateHandle()
        val model = vm(fakes, editingTxnId = id, savedStateHandle = handle)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertFalse(model.uiState.value.dirty)

        model.setNote("ужин")
        advanceUntilIdle()
        assertTrue(model.uiState.value.dirty)

        // Процесс убит и восстановлен из того же SavedStateHandle: правка всё ещё «несохранённая».
        val restored = vm(fakes, editingTxnId = id, savedStateHandle = androidx.lifecycle.SavedStateHandle(handle.keys().associateWith { handle.get<Any>(it) }))
        backgroundScope.observe(restored)
        advanceUntilIdle()
        assertEquals("ужин", restored.uiState.value.note)
        assertTrue(restored.uiState.value.dirty)
    }

    @Test
    fun `saving an income uses the INCOME branch and allows no category`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.setKind(EntryKind.INCOME)
        advanceUntilIdle()
        assertEquals(listOf("Зарплата"), model.uiState.value.categories.map { it.name })

        model.pressDigit('9'); model.pressDigit('0'); model.pressDigit('0')
        advanceUntilIdle()
        assertTrue(model.save())
        advanceUntilIdle()

        val row = fakes.txnDao.rows.value.single()
        assertEquals(TxnKind.INCOME, row.kind)
        assertEquals(90000L, row.amountMinor)
        assertNull(row.categoryId)
    }

    @Test
    fun `switching kind clears a category that no longer matches`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectCategory("cat-food")
        advanceUntilIdle()
        assertEquals("cat-food", model.uiState.value.selectedCategoryId)

        model.setKind(EntryKind.INCOME)
        advanceUntilIdle()
        assertNull(model.uiState.value.selectedCategoryId)
    }

    @Test
    fun `edit mode prefills from the existing expense and save updates it in place`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        // сначала создаём операцию через отдельную VM
        val creator = vm(fakes)
        backgroundScope.observe(creator)
        advanceUntilIdle()
        creator.selectCategory("cat-food")
        creator.pressDigit('5'); creator.pressDigit('0'); creator.pressDigit('0')
        creator.setNote("такси")
        advanceUntilIdle()
        creator.save()
        advanceUntilIdle()
        val id = fakes.txnDao.rows.value.single().id

        val editor = vm(fakes, editingTxnId = id)
        backgroundScope.observe(editor)
        advanceUntilIdle()
        assertTrue(editor.isEditing)
        assertEquals("500", editor.uiState.value.amountText)
        assertEquals("cat-food", editor.uiState.value.selectedCategoryId)
        assertEquals("такси", editor.uiState.value.note)

        editor.pressDigit('0')          // 5000
        editor.selectCategory(null)
        advanceUntilIdle()
        assertTrue(editor.save())
        advanceUntilIdle()

        val row = fakes.txnDao.rows.value.single()   // всё та же одна операция
        assertEquals(id, row.id)
        assertEquals(500000L, row.amountMinor)
        assertNull(row.categoryId)
    }

    // UI-3.2: «Повторить» — форма как у исходной операции, но дата — сегодня; исходная строка не меняется.
    @Test
    fun `repeat prefills kind account category amount and note, with today as the date`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val creator = vm(fakes)
        backgroundScope.observe(creator)
        advanceUntilIdle()
        creator.selectCategory("cat-food")
        creator.pressDigit('5'); creator.pressDigit('0'); creator.pressDigit('0')
        creator.setNote("такси")
        advanceUntilIdle()
        creator.save()
        advanceUntilIdle()
        val original = fakes.txnDao.rows.value.single()

        val repeater = vm(fakes, repeatTxnId = original.id)
        backgroundScope.observe(repeater)
        advanceUntilIdle()
        assertFalse(repeater.isEditing)
        assertEquals("500", repeater.uiState.value.amountText)
        assertEquals("cat-food", repeater.uiState.value.selectedCategoryId)
        assertEquals("acc-rub", repeater.uiState.value.selectedAccountId)
        assertEquals("такси", repeater.uiState.value.note)
        assertEquals(today, repeater.uiState.value.date)

        assertTrue(repeater.save())
        advanceUntilIdle()
        assertEquals(2, fakes.txnDao.rows.value.size) // новая операция, исходная на месте
        assertTrue(fakes.txnDao.rows.value.any { it.id == original.id })
    }

    // F2.8 — «5 − 10 =» показывает «−5», сохранение недоступно; «+ 20 =» даёт «15».
    @Test
    fun `a non-positive calculator result is shown and blocks save, then continues`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.pressDigit('5')
        model.pressOp(com.corriente.money.CalcOp.MINUS)
        model.pressDigit('1'); model.pressDigit('0')
        model.pressEquals()
        advanceUntilIdle()
        assertEquals("−5", model.uiState.value.amountText)
        assertFalse(model.uiState.value.canSave)
        assertTrue(model.uiState.value.nonPositiveResult)

        model.pressOp(com.corriente.money.CalcOp.PLUS)
        model.pressDigit('2'); model.pressDigit('0')
        model.pressEquals()
        advanceUntilIdle()
        assertEquals("15", model.uiState.value.amountText)
        assertFalse(model.uiState.value.nonPositiveResult)
        assertTrue(model.uiState.value.canSave)
        assertTrue(model.save())
        advanceUntilIdle()
        assertEquals(1500L, fakes.txnDao.rows.value.single().amountMinor)
    }

    // F2.5 — экран не должен мигать «нет счетов» до загрузки.
    @Test
    fun `uiState starts not loaded and flips to loaded after repositories emit`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        assertFalse(model.uiState.value.loaded)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertTrue(model.uiState.value.loaded)
    }

    // F0.3 — правка операции на архивном счёте раньше уводила её на первый активный счёт.
    @Test
    fun `editing a txn on an archived account keeps it on that account`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val creator = vm(fakes)
        backgroundScope.observe(creator)
        advanceUntilIdle()
        creator.pressDigit('5'); creator.pressDigit('0'); creator.pressDigit('0')
        advanceUntilIdle()
        creator.save()
        advanceUntilIdle()
        val id = fakes.txnDao.rows.value.single().id

        val rub = fakes.accountDao.getById("acc-rub")!!
        fakes.accountDao.update(rub.copy(isArchived = true)) // счёт RUB ушёл в архив, активен только CLP

        val editor = vm(fakes, editingTxnId = id)
        backgroundScope.observe(editor)
        advanceUntilIdle()
        assertEquals("acc-rub", editor.uiState.value.selectedAccountId)
        assertTrue(editor.uiState.value.accounts.single { it.id == "acc-rub" }.isArchived)

        editor.setNote("правка")
        advanceUntilIdle()
        assertTrue(editor.save())
        advanceUntilIdle()
        val row = fakes.txnDao.rows.value.single()
        assertEquals("acc-rub", row.accountId)
        assertEquals("RUB", row.currencyCode)
    }

    // F0.4 — правка операции с архивной категорией раньше обнуляла категорию.
    @Test
    fun `editing a txn with an archived category keeps the category`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val creator = vm(fakes)
        backgroundScope.observe(creator)
        advanceUntilIdle()
        creator.selectCategory("cat-food")
        creator.pressDigit('1'); creator.pressDigit('0'); creator.pressDigit('0')
        advanceUntilIdle()
        creator.save()
        advanceUntilIdle()
        val id = fakes.txnDao.rows.value.single().id

        val food = fakes.categoryDao.getById("cat-food")!!
        fakes.categoryDao.update(food.copy(isArchived = true))

        val editor = vm(fakes, editingTxnId = id)
        backgroundScope.observe(editor)
        advanceUntilIdle()
        assertEquals("cat-food", editor.uiState.value.selectedCategoryId)
        assertTrue(editor.uiState.value.categories.any { it.id == "cat-food" && it.isArchived })

        editor.pressDigit('0') // сумма меняется
        advanceUntilIdle()
        assertTrue(editor.save())
        advanceUntilIdle()
        assertEquals("cat-food", fakes.txnDao.rows.value.single().categoryId)
    }

    // F0.2 — раньше исключение репозитория в viewModelScope убивало процесс.
    @Test
    fun `a repository failure on save surfaces a message and keeps the form`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        fakes.txnDao.failWith = IllegalStateException("boom")
        val model = vm(fakes)
        backgroundScope.observe(model)
        backgroundScope.launch { model.messages.collect {} }
        advanceUntilIdle()

        model.selectCategory("cat-food")
        model.pressDigit('5'); model.pressDigit('0')
        advanceUntilIdle()
        assertTrue(model.save())
        advanceUntilIdle()

        assertNotNull(model.messages.value)
        assertFalse(model.finished.value)
        assertTrue(fakes.txnDao.rows.value.isEmpty())
        assertTrue(model.uiState.value.canSave) // сумма и категория на месте
    }

    @Test
    fun `switching to a zero-minor-unit account re-caps the typed amount`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.pressDigit('7'); model.pressDecimalPoint(); model.pressDigit('5')  // 7.5 RUB
        advanceUntilIdle()
        model.selectAccount("acc-clp")
        advanceUntilIdle()

        assertEquals("CLP", model.uiState.value.currency?.code?.code)
        assertEquals("7", model.uiState.value.amountText) // дробная часть отброшена под CLP
        assertTrue(model.save())
        advanceUntilIdle()
        assertEquals(7L, fakes.txnDao.rows.value.single().amountMinor)
        assertEquals("CLP", fakes.txnDao.rows.value.single().currencyCode)
    }

    // R2.2 — «частые»: строка над клавиатурой на экране нового ввода, тап заполняет форму целиком.
    @Test
    fun `frequent templates surface after repeated entries and fill the form on tap`() = runTest(dispatcher) {
        val fakes = Fakes().apply {
            seed()
            repeat(3) { i ->
                txnDao.insert(
                    TxnEntity(
                        "coffee-$i", TxnKind.EXPENSE, today.minusDays(i.toLong()).toString(), 0, 0,
                        "acc-rub", 300_00, "RUB", categoryId = "cat-food",
                    ),
                )
            }
        }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        assertEquals(1, model.uiState.value.frequentOptions.size)
        val option = model.uiState.value.frequentOptions.single()
        assertEquals(300_00, option.entry.amountMinor)

        // Форма ещё пустая
        assertTrue(model.uiState.value.amount.isEmpty)

        model.applyFrequent(option)
        advanceUntilIdle()

        assertEquals("acc-rub", model.uiState.value.selectedAccountId)
        assertEquals("cat-food", model.uiState.value.selectedCategoryId)
        assertTrue(model.uiState.value.canSave)
    }

    // E1: закрепление — шаблон остаётся в строке без повторений в истории, форму заполняет, запись не создаёт.
    @Test
    fun `pinned template shows without history, applies to form and unpins`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val pinnedEntry = com.corriente.data.quickentry.FrequentEntry(
            com.corriente.data.quickentry.FrequentEntryKind.EXPENSE, "acc-rub", "cat-food", 150_00, "RUB",
        )
        val store = com.corriente.data.quickentry.InMemoryPinnedEntries(listOf(pinnedEntry))
        val model = vm(fakes, pinned = store)
        backgroundScope.observe(model)
        advanceUntilIdle()

        val option = model.uiState.value.frequentOptions.single()
        assertTrue(option.isPinned)
        model.applyFrequent(option)
        advanceUntilIdle()
        assertEquals("cat-food", model.uiState.value.selectedCategoryId)
        assertTrue(model.uiState.value.canSave)

        model.togglePinned(option)
        advanceUntilIdle()
        assertTrue(store.pinned.value.isEmpty())
        assertTrue(model.uiState.value.frequentOptions.isEmpty())
    }

    // E1: шаблон архивного счёта скрыт, но закрепление не теряется.
    @Test
    fun `pinned template of a missing account is hidden but kept`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val gone = com.corriente.data.quickentry.FrequentEntry(
            com.corriente.data.quickentry.FrequentEntryKind.EXPENSE, "acc-deleted", null, 100, "RUB",
        )
        val store = com.corriente.data.quickentry.InMemoryPinnedEntries(listOf(gone))
        val model = vm(fakes, pinned = store)
        backgroundScope.observe(model)
        advanceUntilIdle()

        assertTrue(model.uiState.value.frequentOptions.isEmpty())
        assertEquals(listOf(gone), store.pinned.value)
    }

    // R2.2: строка «частые» не показывается при редактировании существующей операции.
    @Test
    fun `frequent templates are hidden while editing an existing transaction`() = runTest(dispatcher) {
        val fakes = Fakes().apply {
            seed()
            repeat(3) { i ->
                txnDao.insert(
                    TxnEntity(
                        "coffee-$i", TxnKind.EXPENSE, today.minusDays(i.toLong()).toString(), 0, 0,
                        "acc-rub", 300_00, "RUB", categoryId = "cat-food",
                    ),
                )
            }
        }
        val model = vm(fakes, editingTxnId = "coffee-0")
        backgroundScope.observe(model)
        advanceUntilIdle()

        assertTrue(model.uiState.value.frequentOptions.isEmpty())
    }

    // R5.3: удаление физическое и немедленное (I-22), но снекбар держит копию 5 секунд.
    @Test
    fun `delete then undo restores the transaction with the same id, createdAt and import_hash`() =
        runTest(dispatcher) {
            val fakes = Fakes().apply {
                seed()
                txnDao.insert(
                    TxnEntity(
                        "txn-1", TxnKind.EXPENSE, today.toString(), createdAt = 111L, updatedAt = 111L,
                        accountId = "acc-rub", amountMinor = 500_00, currencyCode = "RUB",
                        categoryId = "cat-food", note = "такси", importHash = "hash-1",
                    ),
                )
            }
            val editor = vm(fakes, editingTxnId = "txn-1")
            backgroundScope.observe(editor)
            advanceUntilIdle()

            // ВАЖНО: не advanceUntilIdle() здесь — он проматал бы виртуальное время сквозь
            // delay(UNDO_WINDOW_MS) внутри deleteEditing и сразу подтвердил бы удаление.
            editor.deleteEditing()
            runCurrent()
            assertTrue("удаление немедленное — строки в БД уже нет", fakes.txnDao.rows.value.isEmpty())
            assertNotNull(editor.pendingUndo.value)
            assertFalse(editor.finished.value)

            editor.undoDelete()
            runCurrent()

            val restored = fakes.txnDao.rows.value.single()
            assertEquals("txn-1", restored.id)
            assertEquals(111L, restored.createdAt)
            assertEquals("hash-1", restored.importHash)
            assertEquals("такси", restored.note)
            assertNull(editor.pendingUndo.value)
            assertTrue(editor.finished.value)
        }

    @Test
    fun `leaving before the undo window expires commits the deletion`() = runTest(dispatcher) {
        val fakes = Fakes().apply {
            seed()
            txnDao.insert(
                TxnEntity(
                    "txn-2", TxnKind.EXPENSE, today.toString(), 0, 0,
                    "acc-rub", 500_00, "RUB", categoryId = "cat-food",
                ),
            )
        }
        val editor = vm(fakes, editingTxnId = "txn-2")
        backgroundScope.observe(editor)
        advanceUntilIdle()

        editor.deleteEditing()
        runCurrent()
        assertNotNull(editor.pendingUndo.value)

        // Таймер снекбара ещё не истёк — отмена всё ещё возможна, строки в БД по-прежнему нет.
        advanceTimeBy(TxnEntryViewModel.UNDO_WINDOW_MS - 1_000L)
        runCurrent()
        assertNotNull(editor.pendingUndo.value)
        assertTrue(fakes.txnDao.rows.value.isEmpty())
        assertFalse(editor.finished.value)

        // Таймер истёк — снекбар закрылся сам, экран может закрываться, отмена больше недоступна.
        advanceTimeBy(2_000L)
        runCurrent()
        assertNull(editor.pendingUndo.value)
        assertTrue(editor.finished.value)
        assertTrue(fakes.txnDao.rows.value.isEmpty())
    }

    // R5.4: устойчивость к пересозданию процесса — форма живёт в SavedStateHandle, а не только
    // в MutableStateFlow, который «Не сохранять действия» уничтожает вместе с процессом.
    @Test
    fun `constructing with a pre-populated SavedStateHandle restores amount, category and note`() =
        runTest(dispatcher) {
            val fakes = Fakes().apply { seed() }
            val savedState = androidx.lifecycle.SavedStateHandle(
                mapOf(
                    "txn_entry.kind" to EntryKind.EXPENSE.name,
                    "txn_entry.amount_text" to "12.50",
                    "txn_entry.account_id" to "acc-rub",
                    "txn_entry.category_id" to "cat-food",
                    "txn_entry.date" to today.toString(),
                    "txn_entry.note" to "восстановлено после смерти процесса",
                ),
            )
            val model = vm(fakes, savedStateHandle = savedState)
            backgroundScope.observe(model)
            advanceUntilIdle()

            assertEquals("12.50", model.uiState.value.amountText)
            assertEquals("acc-rub", model.uiState.value.selectedAccountId)
            assertEquals("cat-food", model.uiState.value.selectedCategoryId)
            assertEquals("восстановлено после смерти процесса", model.uiState.value.note)
            assertTrue(model.uiState.value.canSave)
        }

    @Test
    fun `every form field is mirrored into SavedStateHandle as it changes`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val savedState = androidx.lifecycle.SavedStateHandle()
        val model = vm(fakes, savedStateHandle = savedState)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.selectCategory("cat-food")
        model.pressDigit('7'); model.pressDigit('5')
        model.setNote("такси")
        advanceUntilIdle()

        assertEquals("75", savedState.get<String>("txn_entry.amount_text"))
        assertEquals("cat-food", savedState.get<String>("txn_entry.category_id"))
        assertEquals("такси", savedState.get<String>("txn_entry.note"))
        assertEquals("acc-rub", savedState.get<String>("txn_entry.account_id"))
        assertEquals(EntryKind.EXPENSE.name, savedState.get<String>("txn_entry.kind"))
    }

    // A2.11: экран ввода не подписывается на всю таблицу, а нажатие цифры не пересчитывает «частые».
    @Test
    fun `entry screen never subscribes to the whole txn table and digits do not refetch`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.pressDigit('1'); model.pressDigit('2'); model.pressDigit('3')
        advanceUntilIdle()

        assertEquals(0, fakes.txnDao.observeAllCalls)
    }
}
