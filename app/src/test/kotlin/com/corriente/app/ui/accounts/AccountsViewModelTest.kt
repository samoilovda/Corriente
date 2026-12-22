package com.corriente.app.ui.accounts

import com.corriente.app.ui.currencies.FakeCurrencyDao
import com.corriente.app.ui.txnentry.FakeTxnDao
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CurrencyEntity
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.usecase.AccountBalanceUseCase
import com.corriente.money.Currency
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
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
import kotlinx.coroutines.flow.first
import com.corriente.data.model.Txn
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class AccountsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val rub = Currency(CurrencyCode("RUB"), minorUnits = 2, displayScale = 2, symbol = "₽")
    private val clp = Currency(CurrencyCode("CLP"), minorUnits = 0, displayScale = 0, symbol = "$")

    private fun currencyEntity(code: String, minorUnits: Int, active: Boolean) = CurrencyEntity(
        code = code,
        minorUnits = minorUnits,
        displayScale = minorUnits,
        symbol = code,
        isActive = active,
        displayOrder = 0,
    )

    private lateinit var txnRepository: TxnRepository

    private fun build(today: () -> LocalDate = LocalDate::now): Triple<AccountsViewModel, FakeAccountDao, CurrencyRepository> {
        val accountDao = FakeAccountDao()
        val txnDao = FakeTxnDao()
        val currencyDao = FakeCurrencyDao(
            listOf(
                currencyEntity("RUB", 2, active = true),
                currencyEntity("USD", 2, active = true),
                currencyEntity("UZS", 2, active = true),
                currencyEntity("CLP", 0, active = false),
            ),
        )
        val currencies = CurrencyRepository(currencyDao)
        val accountRepository = AccountRepository(accountDao)
        txnRepository = TxnRepository(txnDao, accountDao)
        val vm = AccountsViewModel(
            accountRepository,
            currencies,
            AccountBalanceUseCase(accountRepository, txnRepository),
            txnRepository,
            today = today,
        )
        return Triple(vm, accountDao, currencies)
    }

    private fun activeRows(vm: AccountsViewModel) = vm.uiState.value.groups.flatMap { it.rows }

    private fun CoroutineScope.observe(vm: AccountsViewModel) {
        launch { vm.uiState.collect {} }
        launch { vm.editor.collect {} }
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    // --- чистые функции ---

    @Test
    fun `opening balance parses magnitude and sign, locale-independent`() {
        assertEquals(Minor(123456), openingBalanceMinor("1234.56", rub))
        assertEquals(Minor(123456), openingBalanceMinor("1234,56", rub))
        assertEquals(Minor(-50000), openingBalanceMinor("-500", rub))
        assertEquals(Minor(0), openingBalanceMinor("", rub))
        assertEquals(Minor(500), openingBalanceMinor("500", clp))
        assertNull(openingBalanceMinor("500.99", clp)) // CLP: неверная точность запрещает запись
    }

    @Test
    fun `opening balance text round-trips through the parser`() {
        for (raw in listOf(0L, 5L, 100L, 123456L, -7500L)) {
            val text = openingBalanceText(Minor(raw), rub)
            assertEquals(Minor(raw), openingBalanceMinor(text, rub))
        }
        assertEquals("", openingBalanceText(Minor(0), rub))
        assertEquals("1234.56", openingBalanceText(Minor(123456), rub))
        assertEquals("-75.00", openingBalanceText(Minor(-7500), rub))
    }

    // --- ViewModel ---

    @Test
    fun `startCreate opens an editor defaulted to the first active currency`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        advanceUntilIdle()
        vm.startCreate()
        advanceUntilIdle()
        val editor = vm.editor.value!!
        assertNull(editor.editingId)
        assertFalse(editor.currencyLocked)
        assertEquals("RUB", editor.currency?.code)
    }

    @Test
    fun `save creates an account that shows up in the active list`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        vm.startCreate()
        advanceUntilIdle()
        val ok = vm.save(
            AccountForm("Наличные", CurrencyCode("RUB"), AccountKind.CASH, "10000", includeInTotal = true),
        )
        advanceUntilIdle()
        assertTrue(ok)
        val rows = activeRows(vm)
        assertEquals(1, rows.size)
        assertEquals("Наличные", rows.single().account.name)
        assertEquals(Minor(1_000_000), rows.single().account.openingBalance.amount)
        assertNull(vm.editor.value)
    }

    @Test
    fun `save rejects a blank name and keeps the editor open`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        vm.startCreate()
        advanceUntilIdle()
        assertFalse(vm.save(AccountForm("  ", CurrencyCode("RUB"), AccountKind.CASH, "1", includeInTotal = true)))
        advanceUntilIdle()
        assertTrue(activeRows(vm).isEmpty())
    }

    @Test
    fun `editing an account with transactions locks the currency and save cannot change it`() =
        runTest(dispatcher) {
            val (vm, dao, _) = build()
            backgroundScope.observe(vm)
            vm.startCreate()
            advanceUntilIdle()
            vm.save(AccountForm("Карта", CurrencyCode("RUB"), AccountKind.CARD, "0", includeInTotal = true))
            advanceUntilIdle()

            val account = activeRows(vm).single().account
            dao.markHasTransactions(account.id)

            vm.startEdit(account)
            advanceUntilIdle()
            assertTrue(vm.editor.value!!.currencyLocked)

            // Пытаемся сменить валюту на USD — должно быть проигнорировано (I-23).
            vm.save(AccountForm("Карта", CurrencyCode("USD"), AccountKind.CARD, "0", includeInTotal = true))
            advanceUntilIdle()
            assertEquals("RUB", activeRows(vm).single().account.currency.code)
        }

    // F3.3 — правка счёта не должна сбрасывать цвет и иконку.
    @Test
    fun `editing an account keeps its color and icon`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        vm.startCreate(); advanceUntilIdle()
        vm.save(
            AccountForm(
                "Карта", CurrencyCode("RUB"), AccountKind.CARD, "0", includeInTotal = true,
                color = 0xFF29B6F6.toInt(), icon = "💳",
            ),
        )
        advanceUntilIdle()
        val account = activeRows(vm).single().account
        assertEquals(0xFF29B6F6.toInt(), account.color)
        assertEquals("💳", account.icon)

        vm.startEdit(account); advanceUntilIdle()
        val editor = vm.editor.value!!
        assertEquals(0xFF29B6F6.toInt(), editor.color)
        assertEquals("💳", editor.icon)
        // сохраняем только с новым именем — форма отдаёт цвет/иконку из редактора
        vm.save(
            AccountForm(
                "Карта банка", CurrencyCode("RUB"), AccountKind.CARD, "0", includeInTotal = true,
                color = editor.color, icon = editor.icon,
            ),
        )
        advanceUntilIdle()
        val saved = activeRows(vm).single().account
        assertEquals("Карта банка", saved.name)
        assertEquals(0xFF29B6F6.toInt(), saved.color)
        assertEquals("💳", saved.icon)
    }

    // F0.2 — гонка: редактор открыт без блокировки валюты, но к счёту успела прийти операция.
    @Test
    fun `save re-checks hasTransactions and keeps the currency locked with a message`() = runTest(dispatcher) {
        val (vm, dao, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.messages.collect {} }
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Карта", CurrencyCode("RUB"), AccountKind.CARD, "0", includeInTotal = true))
        advanceUntilIdle()
        val account = activeRows(vm).single().account

        vm.startEdit(account)
        advanceUntilIdle()
        assertFalse(vm.editor.value!!.currencyLocked) // на момент открытия операций не было

        dao.markHasTransactions(account.id) // ...а теперь появились
        vm.save(AccountForm("Карта+", CurrencyCode("USD"), AccountKind.CARD, "0", includeInTotal = true))
        advanceUntilIdle()

        val saved = vm.uiState.value.groups.flatMap { it.rows }.single().account
        assertEquals("RUB", saved.currency.code)   // валюта не сменилась
        assertEquals("Карта+", saved.name)          // имя — сменилось
        assertEquals(com.corriente.app.R.string.accounts_error_currency_fixed, vm.messages.value?.resId)
    }

    @Test
    fun `accounts are grouped by currency with a per-currency total that skips excluded accounts`() =
        runTest(dispatcher) {
            val (vm, _, _) = build()
            backgroundScope.observe(vm)
            advanceUntilIdle()

            vm.startCreate(); advanceUntilIdle()
            vm.save(AccountForm("Наличные", CurrencyCode("RUB"), AccountKind.CASH, "10000", includeInTotal = true))
            advanceUntilIdle()
            vm.startCreate(); advanceUntilIdle()
            vm.save(AccountForm("Долг", CurrencyCode("RUB"), AccountKind.DEBT, "-3000", includeInTotal = false))
            advanceUntilIdle()
            vm.startCreate(); advanceUntilIdle()
            vm.save(AccountForm("Карта", CurrencyCode("USD"), AccountKind.CARD, "100", includeInTotal = true))
            advanceUntilIdle()

            val cash = activeRows(vm).first { it.account.name == "Наличные" }.account
            // расход 1 500 ₽ и доход 500 ₽ по «Наличные» → баланс 10000 − 1500 + 500 = 9000
            txnRepository.addExpense(cash.id, Money(Minor(1_500_00), CurrencyCode("RUB")), null, java.time.LocalDate.now(), null)
            txnRepository.addIncome(cash.id, Money(Minor(500_00), CurrencyCode("RUB")), null, java.time.LocalDate.now(), null)
            advanceUntilIdle()

            val groups = vm.uiState.value.groups.associateBy { it.currency.code.code }
            assertEquals(setOf("RUB", "USD"), groups.keys)

            assertEquals(
                Minor(9_000_00),
                groups.getValue("RUB").rows.first { it.account.name == "Наличные" }.balance!!.amount,
            )
            // итог по RUB = только «Наличные» (9 000), «Долг» исключён из итога
            assertEquals(Minor(9_000_00), groups.getValue("RUB").total!!.amount)
            assertEquals(Minor(100_00), groups.getValue("USD").total!!.amount)
        }

    @Test
    fun `archive then unarchive moves the account between lists`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        vm.startCreate()
        advanceUntilIdle()
        vm.save(AccountForm("Копилка", CurrencyCode("RUB"), AccountKind.SAVINGS, "0", includeInTotal = true))
        advanceUntilIdle()
        val id = activeRows(vm).single().account.id

        vm.archive(id)
        advanceUntilIdle()
        assertTrue(activeRows(vm).isEmpty())
        assertEquals(listOf(id), vm.uiState.value.archived.map { it.account.id })

        vm.unarchive(id)
        advanceUntilIdle()
        assertEquals(listOf(id), activeRows(vm).map { it.account.id })
    }

    // A1.6
    @Test
    fun `currency is locked for an account referenced only by a recurring rule`() = runTest(dispatcher) {
        val (vm, dao, _) = build()
        backgroundScope.observe(vm)
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Карта", CurrencyCode("RUB"), AccountKind.CARD, "0", includeInTotal = true))
        advanceUntilIdle()
        val account = activeRows(vm).single().account
        dao.markHasRecurrence(account.id)

        vm.startEdit(account)
        advanceUntilIdle()

        assertTrue(vm.editor.value!!.currencyLocked)
    }

    // A2.2: счёт с операциями — «Удалить» не молчит: причина в сообщении, счёт на месте, редактор открыт.
    @Test
    fun `deleting an account that has transactions explains why`() = runTest(dispatcher) {
        val (vm, dao, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.messages.collect {} }
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Карта", CurrencyCode("RUB"), AccountKind.CARD, "0", includeInTotal = true)); advanceUntilIdle()
        val account = activeRows(vm).single().account
        dao.markHasTransactions(account.id)
        vm.startEdit(account); advanceUntilIdle()

        vm.deleteIfUnused(account.id); advanceUntilIdle()

        assertEquals(com.corriente.app.R.string.delete_blocked_account_transactions, vm.messages.value?.resId)
        assertEquals(1, activeRows(vm).size)
        assertTrue(vm.editor.value != null)
    }

    @Test
    fun `balance adjustment records the difference to the actual balance as a signed entry`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Наличные", CurrencyCode("RUB"), AccountKind.CASH, "1000", includeInTotal = true)); advanceUntilIdle()
        val account = activeRows(vm).single().account

        vm.startAdjust(account.id); advanceUntilIdle()
        assertEquals(100_000L, vm.adjust.value!!.balance.amount.raw)
        assertTrue(vm.saveAdjust("750.50")); advanceUntilIdle()

        assertEquals(null, vm.adjust.value)
        assertEquals(75_050L, activeRows(vm).single().balance!!.amount.raw)
        val adj = txnRepository.observeAll().first().single() as Txn.Adjustment
        assertEquals(-24_950L, adj.delta.amount.raw)
    }

    @Test
    fun adjustmentRejectsBalanceChangedBeforeTheWrite() = runTest(dispatcher) {
        val day = LocalDate.of(2026, 12, 2)
        val (vm, dao, _) = build { day }
        dao.insert(AccountEntity("cash", "Наличные", "RUB", AccountKind.CASH, 100_000, 0))
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        advanceUntilIdle()
        vm.startAdjust("cash")
        advanceUntilIdle()
        assertEquals(100_000L, vm.adjust.value?.balance?.amount?.raw)

        assertTrue(vm.saveAdjust("850"))
        // Синхронизация успела записать расход, а корутина корректировки ещё не запустилась.
        txnRepository.addExpense("cash", Money(Minor(10_000), rub.code), null, day)
        advanceUntilIdle()

        assertTrue(txnRepository.observeAll().first().none { it is Txn.Adjustment })
        assertEquals(90_000L, vm.adjust.value?.balance?.amount?.raw)
        assertTrue(vm.adjustBalanceChanged.value)

        assertTrue(vm.saveAdjust("850"))
        advanceUntilIdle()
        assertEquals(85_000L, activeRows(vm).single().balance?.amount?.raw)
        assertNull(vm.adjust.value)
    }

    @Test
    fun `balance adjustment to the same balance writes nothing`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Наличные", CurrencyCode("RUB"), AccountKind.CASH, "1000", includeInTotal = true)); advanceUntilIdle()
        vm.startAdjust(activeRows(vm).single().account.id); advanceUntilIdle()

        assertTrue(vm.saveAdjust("1000")); advanceUntilIdle()

        assertTrue(txnRepository.observeAll().first().isEmpty())
    }

    @Test
    fun `adjustment is computed from today's balance, future entries stay out of it`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Наличные", CurrencyCode("RUB"), AccountKind.CASH, "10000", includeInTotal = true)); advanceUntilIdle()
        val account = activeRows(vm).single().account
        val rubCode = CurrencyCode("RUB")
        txnRepository.addExpense(account.id, Money(Minor(300_000), rubCode), null, java.time.LocalDate.now().plusDays(1))
        advanceUntilIdle()

        vm.startAdjust(account.id); advanceUntilIdle()
        assertEquals(1_000_000L, vm.adjust.value!!.balance.amount.raw)
        assertEquals(-300_000L, vm.adjust.value!!.upcoming!!.amount.raw)
        assertTrue(vm.saveAdjust("9500")); advanceUntilIdle()

        val adj = txnRepository.observeAll().first().filterIsInstance<Txn.Adjustment>().single()
        assertEquals(-50_000L, adj.delta.amount.raw)
    }

    @Test
    fun `accounts and an open adjustment move to the new day together`() = runTest(dispatcher) {
        var day = LocalDate.of(2026, 4, 30)
        val (vm, dao, _) = build { day }
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        val uzs = CurrencyCode("UZS")
        val usd = CurrencyCode("USD")
        dao.insert(AccountEntity("cash", "Наличные", "UZS", AccountKind.CASH, 800_000_00, 0))
        dao.insert(AccountEntity("card", "Карта", "USD", AccountKind.CARD, 100_00, 0))
        dao.insert(AccountEntity("debt", "Долг", "UZS", AccountKind.DEBT, -50_000_00, 0, includeInTotal = false))
        val tomorrow = day.plusDays(1)
        txnRepository.addExpense("cash", Money(Minor(100_000_00), uzs), null, tomorrow)
        txnRepository.addTransfer("debt", Money(Minor(20_000_00), uzs), "card", Money(Minor(2_00), usd), tomorrow)
        txnRepository.addIncome("debt", Money(Minor(30_000_00), uzs), null, tomorrow)
        txnRepository.addAdjustment("debt", Money(Minor(-10_000_00), uzs), tomorrow)
        advanceUntilIdle()

        fun row(id: String) = activeRows(vm).single { it.account.id == id }
        fun groupTotal(code: CurrencyCode) = vm.uiState.value.groups.single { it.currency.code == code }.total

        assertEquals(Money(Minor(800_000_00), uzs), row("cash").balance)
        assertEquals(Money(Minor(700_000_00), uzs), row("cash").projectedBalance)
        assertEquals(row("cash").balance, groupTotal(uzs))
        assertNull(row("debt").projectedBalance)
        assertEquals(Money(Minor(100_00), usd), groupTotal(usd))
        assertEquals(Money(Minor(102_00), usd), row("card").projectedBalance)

        vm.startAdjust("cash")
        advanceUntilIdle()
        assertEquals(row("cash").balance, vm.adjust.value?.balance)
        assertEquals(Money(Minor(-100_000_00), uzs), vm.adjust.value?.upcoming)

        day = tomorrow
        assertFalse(vm.saveAdjust("700000"))
        vm.refreshToday()
        advanceUntilIdle()
        assertEquals(Money(Minor(700_000_00), uzs), row("cash").balance)
        assertEquals(row("cash").balance, groupTotal(uzs))
        assertEquals(row("cash").balance, vm.adjust.value?.balance)
        assertNull(row("cash").projectedBalance)
        assertNull(vm.adjust.value?.upcoming)
        assertEquals(Money(Minor(102_00), usd), groupTotal(usd))
        assertNull(row("card").projectedBalance)
    }

    @Test
    fun `местная полночь включает обе стороны перевода и датирует корректировку`() = runTest(dispatcher) {
        val midnight = Instant.parse("2026-01-31T19:00:00Z")
        var instant = midnight.minusSeconds(1)
        var zone: ZoneId = ZoneId.of("Asia/Tashkent")
        val transferDate = LocalDate.of(2026, 2, 1)
        val (vm, dao, _) = build { instant.atZone(zone).toLocalDate() }
        val usd = CurrencyCode("USD")
        dao.insert(AccountEntity("cash", "Наличные", "RUB", AccountKind.CASH, 10_000, 0))
        dao.insert(AccountEntity("card", "Карта", "USD", AccountKind.CARD, 1_000, 0))
        txnRepository.addTransfer("cash", Money(Minor(12_000), rub.code), "card", Money(Minor(500), usd), transferDate)
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        advanceUntilIdle()

        fun row(id: String) = activeRows(vm).single { it.account.id == id }
        assertEquals(transferDate.minusDays(1), vm.uiState.value.balanceDate)
        assertEquals(Money(Minor(10_000), rub.code), row("cash").balance)
        assertEquals(Money(Minor(-2_000), rub.code), row("cash").projectedBalance)
        assertEquals(Money(Minor(1_000), usd), row("card").balance)
        assertEquals(Money(Minor(1_500), usd), row("card").projectedBalance)

        instant = midnight
        vm.refreshToday()
        advanceUntilIdle()
        assertEquals(transferDate, vm.uiState.value.balanceDate)
        assertEquals(Money(Minor(-2_000), rub.code), row("cash").balance)
        assertEquals(Money(Minor(1_500), usd), row("card").balance)
        assertNull(row("cash").projectedBalance)
        assertNull(row("card").projectedBalance)

        vm.startAdjust("cash")
        advanceUntilIdle()
        assertTrue(vm.saveAdjust("-10.50"))
        advanceUntilIdle()
        val adjustment = txnRepository.observeAll().first().filterIsInstance<Txn.Adjustment>().single()
        assertEquals(transferDate, adjustment.date)
        assertEquals(Money(Minor(950), rub.code), adjustment.delta)
        assertEquals(Money(Minor(-1_050), rub.code), row("cash").balance)

        zone = ZoneOffset.UTC
        vm.refreshToday()
        advanceUntilIdle()
        assertEquals(transferDate.minusDays(1), vm.uiState.value.balanceDate)
        assertEquals(Money(Minor(10_000), rub.code), row("cash").balance)
        assertEquals(Money(Minor(-1_050), rub.code), row("cash").projectedBalance)
        assertEquals(Money(Minor(1_000), usd), row("card").balance)
        assertEquals(Money(Minor(1_500), usd), row("card").projectedBalance)
    }

    @Test
    fun `adjustment rejects text without digits and understands the unicode minus`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Наличные", CurrencyCode("RUB"), AccountKind.CASH, "100", includeInTotal = true)); advanceUntilIdle()
        vm.startAdjust(activeRows(vm).single().account.id); advanceUntilIdle()

        assertFalse(vm.saveAdjust("-"))
        assertFalse(vm.saveAdjust("abc"))
        assertEquals(-5_000L, requireNotNull(openingBalanceMinor("−50", rub)).raw)
        assertTrue(txnRepository.observeAll().first().isEmpty())
    }

    // W3: двойной тап по «Сохранить» до конца записи — одна поправка, а не две от того же остатка.
    @Test
    fun `double save of an adjustment writes one entry`() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        vm.startCreate(); advanceUntilIdle()
        vm.save(AccountForm("Наличные", CurrencyCode("RUB"), AccountKind.CASH, "7000", includeInTotal = true)); advanceUntilIdle()
        vm.startAdjust(activeRows(vm).single().account.id); advanceUntilIdle()

        assertTrue(vm.saveAdjust("10000"))
        assertTrue(AccountsViewModel.WRITE_ADJUST in vm.writing.value)
        assertFalse(vm.saveAdjust("10000"))
        advanceUntilIdle()

        assertEquals(1, txnRepository.observeAll().first().filterIsInstance<Txn.Adjustment>().size)
        assertEquals(1_000_000L, activeRows(vm).single().balance!!.amount.raw)
        assertTrue(vm.writing.value.isEmpty())
    }

    @Test fun malformedBalanceIsNeverWritten() = runTest(dispatcher) {
        val (vm, _, _) = build()
        backgroundScope.observe(vm)
        backgroundScope.launch { vm.adjust.collect {} }
        vm.startCreate()
        advanceUntilIdle()
        val form = AccountForm("Карта", rub.code, AccountKind.CARD, "-1,234.56", true)
        vm.save(form)
        advanceUntilIdle()
        assertTrue(activeRows(vm).isEmpty())
        assertTrue(vm.editor.value != null)
        vm.save(form.copy(openingBalanceText = "-10"))
        advanceUntilIdle()
        vm.startAdjust(activeRows(vm).single().account.id)
        advanceUntilIdle()
        assertFalse(vm.saveAdjust("12.345"))
        advanceUntilIdle()
        assertTrue(txnRepository.observeAll().first().isEmpty())
    }
}
