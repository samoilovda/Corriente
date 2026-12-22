package com.corriente.app.ui.transfer

import com.corriente.money.Money
import com.corriente.money.Minor
import com.corriente.money.CurrencyCode
import com.corriente.app.R
import com.corriente.app.ui.accounts.FakeAccountDao
import com.corriente.app.ui.currencies.FakeCurrencyDao
import com.corriente.app.ui.txnentry.FakeTxnDao
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CurrencyEntity
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.repository.TxnRepository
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class TransferEntryViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val today = LocalDate.of(2026, 7, 1)

    private class Fakes {
        val txnDao = FakeTxnDao()
        val accountDao = FakeAccountDao()
        val currencyDao = FakeCurrencyDao(
            listOf(
                CurrencyEntity("RUB", 2, 2, "₽", true, 0),
                CurrencyEntity("USD", 2, 2, "$", true, 1),
            ),
        )
    }

    private suspend fun Fakes.seed() {
        accountDao.insert(AccountEntity("rub1", "Наличные ₽", "RUB", AccountKind.CASH, 0, 0))
        accountDao.insert(AccountEntity("rub2", "Карта ₽", "RUB", AccountKind.CARD, 0, 0))
        accountDao.insert(AccountEntity("usd1", "Доллары", "USD", AccountKind.CASH, 0, 0))
    }

    private fun vm(fakes: Fakes, editingTxnId: String? = null) = TransferEntryViewModel(
        txns = TxnRepository(fakes.txnDao, fakes.accountDao),
        accounts = AccountRepository(fakes.accountDao),
        currencies = CurrencyRepository(fakes.currencyDao),
        editingTxnId = editingTxnId,
        today = { today },
    )

    private fun CoroutineScope.observe(model: TransferEntryViewModel) {
        launch { model.uiState.collect {} }
        launch { model.finished.collect {} }
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `same-currency transfer hides the second amount and mirrors the first`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        // по умолчанию from=rub1, to=rub2 (обе RUB)
        model.setFromAmount("1500")
        advanceUntilIdle()
        val s = model.uiState.value
        assertTrue(s.sameCurrency)
        assertNull(s.derivedRateLabel)
        assertTrue(s.canSave)

        model.save()
        advanceUntilIdle()
        val row = fakes.txnDao.rows.value.single()
        assertEquals(TxnKind.TRANSFER, row.kind)
        assertEquals(150000L, row.amountMinor)
        assertEquals(150000L, row.toAmountMinor)  // зачислено = отправлено
    }

    @Test
    fun `cross-currency — manual rate recomputes the received amount and the derived rate is shown`() =
        runTest(dispatcher) {
            val fakes = Fakes().apply { seed() }
            val model = vm(fakes)
            backgroundScope.observe(model)
            advanceUntilIdle()
            model.selectTo("usd1")              // from=rub1 (RUB), to=usd1 (USD)
            advanceUntilIdle()
            assertFalse(model.uiState.value.sameCurrency)

            model.setFromAmount("8695")
            model.setRate("0.011501")           // 1 RUB = 0.011501 USD
            advanceUntilIdle()
            assertEquals("100", model.uiState.value.toAmountText)   // 8695 * 0.011501 ≈ 100.00
            assertEquals("1 USD = 86.95 RUB", model.uiState.value.derivedRateLabel)

            model.save()
            advanceUntilIdle()
            val row = fakes.txnDao.rows.value.single()
            assertEquals(869500L, row.amountMinor)
            assertEquals("RUB", row.currencyCode)
            assertEquals(10000L, row.toAmountMinor)
            assertEquals("USD", row.toCurrencyCode)
        }

    @Test
    fun `cross-currency — entering both amounts yields the deal rate without a manual rate`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectTo("usd1")
        advanceUntilIdle()
        model.setFromAmount("8695")
        model.setToAmount("100")
        advanceUntilIdle()
        assertEquals("1 USD = 86.95 RUB", model.uiState.value.derivedRateLabel)
    }

    @Test
    fun `ручная правка полученной суммы сохраняет обе стороны перевода с разной точностью`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        fakes.currencyDao.insertAll(listOf(CurrencyEntity("JPY", 0, 0, "¥", true, 2)))
        fakes.accountDao.insert(AccountEntity("yen", "Иены", "JPY", AccountKind.CASH, 0, 0))
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectFrom("usd1")
        model.selectTo("yen")
        advanceUntilIdle()

        model.setFromAmount("1.25")
        model.setRate("100.4")
        advanceUntilIdle()
        assertEquals("126", model.uiState.value.toAmountText)

        model.setToAmount("124")
        advanceUntilIdle()
        assertTrue(model.save())
        advanceUntilIdle()
        val row = fakes.txnDao.rows.value.single()
        assertEquals("usd1", row.accountId)
        assertEquals("USD", row.currencyCode)
        assertEquals(125L, row.amountMinor)
        assertEquals("yen", row.toAccountId)
        assertEquals("JPY", row.toCurrencyCode)
        assertEquals(124L, row.toAmountMinor)
    }

    @Test
    fun `a negative or zero manual rate is ignored instead of crashing the received amount`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectTo("usd1")
        advanceUntilIdle()
        model.setFromAmount("8695")
        model.setToAmount("100")
        advanceUntilIdle()

        model.setRate("-0.5")   // KeyboardType.Decimal на части IME пропускает «−»
        advanceUntilIdle()
        assertEquals("100", model.uiState.value.toAmountText)  // не тронут, не упал

        model.setRate("0")
        advanceUntilIdle()
        assertEquals("100", model.uiState.value.toAmountText)

        model.setRate("0.011501")   // валидный курс всё ещё пересчитывает
        advanceUntilIdle()
        assertEquals("100", model.uiState.value.toAmountText)
    }

    @Test
    fun `cannot transfer an account into itself`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectTo("rub1")   // == from
        model.setFromAmount("100")
        advanceUntilIdle()
        assertFalse(model.uiState.value.canSave)
        assertFalse(model.save())
    }

    // F0.3 — правка перевода с архивными сторонами раньше уводила обе стороны на активные счета.
    @Test
    fun `editing a transfer keeps both archived sides on their accounts`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val transfer = repo.addTransfer(
            "rub1", com.corriente.money.Money(com.corriente.money.Minor(500_00), com.corriente.money.CurrencyCode("RUB")),
            "usd1", com.corriente.money.Money(com.corriente.money.Minor(5_00), com.corriente.money.CurrencyCode("USD")),
            today, null,
        )
        // обе стороны перевода архивируем; активным остаётся только rub2
        for (accId in listOf("rub1", "usd1")) {
            val e = fakes.accountDao.getById(accId)!!
            fakes.accountDao.update(e.copy(isArchived = true))
        }

        val model = vm(fakes, editingTxnId = transfer.id)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertEquals("rub1", model.uiState.value.fromAccountId)
        assertEquals("usd1", model.uiState.value.toAccountId)
        assertTrue(model.uiState.value.accounts.single { it.id == "rub1" }.isArchived)

        model.setNote("правка")
        advanceUntilIdle()
        assertTrue(model.save())
        advanceUntilIdle()
        val row = fakes.txnDao.rows.value.single()
        assertEquals("rub1", row.accountId)
        assertEquals("usd1", row.toAccountId)
        assertEquals("RUB", row.currencyCode)
        assertEquals("USD", row.toCurrencyCode)
    }

    @Test
    fun `edit mode loads an existing transfer`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val transfer = repo.addTransfer(
            "rub1", com.corriente.money.Money(com.corriente.money.Minor(500_00), com.corriente.money.CurrencyCode("RUB")),
            "usd1", com.corriente.money.Money(com.corriente.money.Minor(5_00), com.corriente.money.CurrencyCode("USD")),
            today, "старый",
        )
        val model = vm(fakes, editingTxnId = transfer.id)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertTrue(model.isEditing)
        assertEquals("500", model.uiState.value.fromAmountText)
        assertEquals("5", model.uiState.value.toAmountText)
        assertEquals("старый", model.uiState.value.note)
    }

    // A2.6: запятая — десятичный разделитель (русская раскладка Decimal-клавиатуры).
    @Test
    fun `a comma decimal rate recomputes the received amount like a dot`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectTo("usd1")
        advanceUntilIdle()

        model.setFromAmount("100")
        model.setRate("0,5")
        advanceUntilIdle()

        assertEquals("50", model.uiState.value.toAmountText)
    }

    @Test
    fun `an exponent rate is not accepted`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectTo("usd1")
        advanceUntilIdle()
        model.setFromAmount("100")
        model.setToAmount("7")
        advanceUntilIdle()

        model.setRate("1e10")
        advanceUntilIdle()

        assertEquals("7", model.uiState.value.toAmountText)
    }

    // A2.6: переполнение пересчёта — не краш и не мусор: сумма-приёмник прежняя, выставлена ошибка курса.
    @Test
    fun `an overflowing rate sets a field error and keeps the received amount`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.selectTo("usd1")
        advanceUntilIdle()
        model.setFromAmount("999999999999999")
        model.setToAmount("7")
        advanceUntilIdle()

        model.setRate("999999")
        advanceUntilIdle()

        assertEquals(true, model.uiState.value.rateError)
        assertEquals("7", model.uiState.value.toAmountText)

        model.setRate("2") // исправили курс — ошибка снимается
        advanceUntilIdle()
        assertEquals(false, model.uiState.value.rateError)
    }

    // W6: второй save() до пересчёта uiState (флаг saving ещё не виден в нём) не создаёт второй перевод.
    @Test
    fun `double save writes one transfer`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.setFromAmount("1500")
        advanceUntilIdle()

        assertTrue(model.save())
        assertFalse(model.save())
        advanceUntilIdle()

        assertEquals(1, fakes.txnDao.rows.value.size)
    }

    @Test fun rejectsAmbiguousAmounts() = runTest(dispatcher) {
        val model = vm(Fakes().apply { seed() })
        backgroundScope.observe(model)
        advanceUntilIdle()
        for (text in listOf("1,234.56", "1.234", "1a2", "-10")) {
            model.setFromAmount(text)
            advanceUntilIdle()
            assertNull(model.uiState.value.fromMinor)
            assertTrue(!model.uiState.value.canSave)
        }
    }

    // Ревизия 22.12, №6: пока форма открыта, сумму исправили на другом устройстве.
    @Test
    fun `сохранение не затирает пришедшую тем временем правку перевода`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = TxnRepository(fakes.txnDao, fakes.accountDao)
        val rub = CurrencyCode("RUB")
        fun money(minor: Long) = Money(Minor(minor), rub)
        val transfer = repo.addTransfer("rub1", money(100_00), "rub2", money(100_00), today)
        val model = vm(fakes, editingTxnId = transfer.id)
        backgroundScope.observe(model)
        advanceUntilIdle()
        repo.updateTransfer(transfer.id, "rub1", money(150_00), "rub2", money(150_00), today, null)

        model.setNote("заметка")
        advanceUntilIdle()
        model.save()
        advanceUntilIdle()
        assertEquals(150_00L, fakes.txnDao.rows.value.single().amountMinor)
        assertFalse(model.finished.value)
        assertFalse(model.uiState.value.saving)
        assertEquals(R.string.txn_entry_conflict_title, model.messages.value?.resId)

        model.reloadEditing()
        advanceUntilIdle()
        assertNull(model.messages.value)
        assertEquals("150", model.uiState.value.fromAmountText)
        model.setNote("заметка")
        advanceUntilIdle()
        model.save()
        advanceUntilIdle()
        assertTrue(model.finished.value)
        assertEquals(150_00L, fakes.txnDao.rows.value.single().amountMinor)
        assertEquals("заметка", fakes.txnDao.rows.value.single().note)
    }
}
