package com.corriente.app.ui.recurring

import com.corriente.app.ui.accounts.FakeAccountDao
import com.corriente.app.ui.categories.FakeCategoryDao
import com.corriente.app.ui.currencies.FakeCurrencyDao
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CategoryEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.db.entity.CurrencyEntity
import com.corriente.data.db.entity.RecurrenceRuleType
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.recurrence.RecurrenceRule
import com.corriente.data.repository.RecurrenceRepository
import com.corriente.app.ui.txnentry.FakeTxnDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/** R2.4 — ViewModel экрана «Повторяющиеся»: создание (оба типа правила), правка, удаление. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecurringViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val today = LocalDate.of(2026, 9, 2)

    private class Fakes {
        val recurrenceDao = FakeRecurrenceDao()
        val accountDao = FakeAccountDao()
        val categoryDao = FakeCategoryDao()
        val currencyDao = FakeCurrencyDao(listOf(CurrencyEntity("RUB", 2, 2, "₽", true, 0)))
    }

    private suspend fun Fakes.seed() {
        accountDao.insert(AccountEntity("cash", "Наличные", "RUB", AccountKind.CASH, 0, 0))
        categoryDao.insert(CategoryEntity("rent", "Аренда", CategoryKind.EXPENSE, color = 0))
    }

    private fun vm(fakes: Fakes) = RecurringViewModel(
        recurrenceRepository = RecurrenceRepository(fakes.recurrenceDao, FakeTxnDao()),
        accountRepository = AccountRepository(fakes.accountDao),
        categoryRepository = CategoryRepository(fakes.categoryDao),
        currencyRepository = CurrencyRepository(fakes.currencyDao),
        today = { today },
    )

    private fun CoroutineScope.observe(model: RecurringViewModel) = launch { model.uiState.collect {} }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `creating a day-of-month rule adds it to the list`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.startCreate()
        model.setCategory("rent")
        model.setAmountText("5000")
        model.setRuleType(RecurrenceRuleType.DAY_OF_MONTH)
        model.setDayOfMonthText("1")
        model.save()
        advanceUntilIdle()

        val row = model.uiState.value.rows.single()
        assertEquals("Аренда", row.categoryName)
        assertEquals("5\u00A0000.00\u00A0₽", row.amountText)
        assertEquals(RecurrenceRule.DayOfMonth(1), row.rule)
        assertEquals(null, model.uiState.value.editor)
    }

    @Test
    fun `creating an every-N-days income rule works`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.startCreate()
        model.setKind(TxnKind.INCOME)
        model.setAmountText("100")
        model.setRuleType(RecurrenceRuleType.EVERY_N_DAYS)
        model.setIntervalDaysText("14")
        model.save()
        advanceUntilIdle()

        val row = model.uiState.value.rows.single()
        assertEquals(TxnKind.INCOME, row.kind)
        assertEquals(RecurrenceRule.EveryNDays(14), row.rule)
    }

    @Test
    fun `editing changes the amount and reschedules from today`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.startCreate()
        model.setAmountText("100")
        model.save()
        advanceUntilIdle()
        val id = model.uiState.value.rows.single().id

        model.startEdit(id)
        advanceUntilIdle()
        model.setAmountText("200")
        model.save()
        advanceUntilIdle()

        assertEquals("200.00\u00A0₽", model.uiState.value.rows.single().amountText)
    }

    @Test
    fun `deleting removes the rule`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        model.startCreate()
        model.setAmountText("1")
        model.save()
        advanceUntilIdle()
        val id = model.uiState.value.rows.single().id

        model.delete(id)
        advanceUntilIdle()
        assertTrue(model.uiState.value.rows.isEmpty())
    }

    // A2.3: пустая сумма или день «abc»/40 — редактор открыт, сообщение, ничего не сохранено и не «поправлено».
    @Test
    fun `invalid amount or day keeps the editor open with a message`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        backgroundScope.launch { model.messages.collect {} }
        advanceUntilIdle()

        model.startCreate()
        advanceUntilIdle()
        assertEquals(false, model.uiState.value.editor!!.canSave)
        model.save(); advanceUntilIdle()
        assertEquals(com.corriente.app.R.string.recurring_error_invalid_amount, model.messages.value?.resId)

        model.consumeMessage()
        model.setAmountText("100")
        model.setDayOfMonthText("abc")
        advanceUntilIdle()
        assertEquals(false, model.uiState.value.editor!!.canSave)
        model.save(); advanceUntilIdle()
        assertEquals(com.corriente.app.R.string.recurring_error_invalid_day, model.messages.value?.resId)

        model.setDayOfMonthText("40")
        model.save(); advanceUntilIdle()

        assertEquals(true, model.uiState.value.rows.isEmpty())
        assertEquals(true, model.uiState.value.editor != null)
    }

    @Test fun invalidPrecisionDoesNotSave() = runTest(dispatcher) {
        val model = vm(Fakes().apply { seed() })
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.startCreate()
        model.setAmountText("1.234")
        model.save()
        advanceUntilIdle()
        assertTrue(model.uiState.value.rows.isEmpty())
        assertTrue(model.uiState.value.editor != null)
        assertTrue(model.messages.value != null)
    }

    @Test fun pickerDistinguishesAccountsWithTheSameName() = runTest(dispatcher) {
        val fakes = Fakes()
        fakes.accountDao.insert(AccountEntity("r", "Карта", "RUB", AccountKind.CARD, 0, 0))
        fakes.accountDao.insert(AccountEntity("u", "Карта", "USD", AccountKind.CARD, 0, 0))
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.startCreate()
        val options = recurringAccountOptions(model.uiState.value.accounts)
        val usd = options.single { it.first == "u" }
        assertEquals("Карта · USD", usd.second)
        model.setAccount(usd.first)
        advanceUntilIdle()
        assertEquals("u", model.uiState.value.editor?.accountId)
    }
}
