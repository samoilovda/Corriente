package com.corriente.app.ui.report

import com.corriente.data.usecase.largestRemainderShares

import com.corriente.app.ui.accounts.FakeAccountDao
import com.corriente.app.ui.budgets.FakeBudgetDao
import com.corriente.app.ui.categories.FakeCategoryDao
import com.corriente.app.ui.currencies.FakeCurrencyDao
import com.corriente.app.ui.txnentry.FakeTxnDao
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.BudgetPeriod
import com.corriente.data.db.entity.CategoryEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.db.entity.CurrencyEntity
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.BudgetRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.usecase.ReportKind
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
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val rub = CurrencyCode("RUB")
    private val today = LocalDate.of(2026, 5, 20)

    private class Fakes {
        val txnDao = FakeTxnDao()
        val accountDao = FakeAccountDao()
        val currencyDao = FakeCurrencyDao(
            listOf(CurrencyEntity("RUB", 2, 2, "₽", true, 0), CurrencyEntity("USD", 2, 2, "$", true, 1)),
        )
        val categoryDao = FakeCategoryDao()
        val budgetDao = FakeBudgetDao()
    }

    private suspend fun Fakes.seed() {
        accountDao.insert(AccountEntity("acc", "Наличные", "RUB", AccountKind.CASH, 0, 0))
        accountDao.insert(AccountEntity("accu", "USD", "USD", AccountKind.CASH, 0, 0))
        categoryDao.insert(CategoryEntity("food", "Еда", CategoryKind.EXPENSE, color = 0))
        categoryDao.insert(CategoryEntity("fun", "Развлечения", CategoryKind.EXPENSE, color = 0))
    }

    private fun vm(fakes: Fakes) = ReportViewModel(
        txns = TxnRepository(fakes.txnDao, fakes.accountDao),
        categories = CategoryRepository(fakes.categoryDao),
        currencies = CurrencyRepository(fakes.currencyDao),
        budgets = BudgetRepository(fakes.budgetDao),
        today = { today },
    )

    private fun repo(fakes: Fakes) = TxnRepository(fakes.txnDao, fakes.accountDao)

    private fun CoroutineScope.observe(model: ReportViewModel) = launch { model.uiState.collect {} }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    // --- чистые функции ---

    @Test
    fun `withShares computes integer percentages against the grand total`() {
        val report = listOf(
            com.corriente.data.usecase.CategoryTotal("a", Money(Minor(7_500), rub)),
            com.corriente.data.usecase.CategoryTotal("b", Money(Minor(2_500), rub)),
        )
        val rows = withShares(
            report, mapOf("a" to "A", "b" to "B"), mapOf("a" to 111, "b" to 222),
            com.corriente.money.Currency(rub, 2, 2, "₽"),
        )
        assertEquals(listOf(75, 25), rows.map { it.sharePercent })
        assertEquals(listOf("A", "B"), rows.map { it.name })
        assertEquals(listOf(111, 222), rows.map { it.color })
    }

    // F3.6 — доли всегда дают ровно 100 при непустом отчёте (метод наибольших остатков).
    @Test
    fun `withShares - percentages always sum to exactly 100`() {
        fun sumFor(vararg minor: Long): Int {
            val report = minor.mapIndexed { i, m ->
                com.corriente.data.usecase.CategoryTotal("c$i", Money(Minor(m), rub))
            }
            return withShares(report, emptyMap(), emptyMap(), com.corriente.money.Currency(rub, 2, 2, "₽"))
                .sumOf { it.sharePercent }
        }
        assertEquals(100, sumFor(1000, 1000, 1000))      // 33.33 × 3 → 34+33+33
        assertEquals(100, sumFor(1, 1, 1, 1, 1, 1, 1))   // семь равных
        assertEquals(100, sumFor(9990, 5, 5))            // одна доминирующая
        assertEquals(0, sumFor())                         // пустой отчёт
    }

    @Test
    fun `largestRemainderShares floors then distributes the remainder to the biggest fractions`() {
        assertEquals(listOf(34, 33, 33), largestRemainderShares(listOf(1000L, 1000L, 1000L), 3000L))
        assertEquals(listOf(0, 0), largestRemainderShares(listOf(1L, 1L), 0L))
    }

    // --- ViewModel ---

    @Test
    fun `report lists categories with shares for the current month in the dominant currency`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val r = repo(fakes)
        r.addExpense("acc", Money(Minor(30_000), rub), "food", LocalDate.of(2026, 5, 3), null)
        r.addExpense("acc", Money(Minor(10_000), rub), "food", LocalDate.of(2026, 5, 9), null)
        r.addExpense("acc", Money(Minor(10_000), rub), "fun", LocalDate.of(2026, 5, 10), null)
        r.addExpense("acc", Money(Minor(99_999), rub), "food", LocalDate.of(2026, 4, 30), null) // прошлый месяц

        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        val rows = model.uiState.value.rows
        assertEquals(listOf("Еда", "Развлечения"), rows.map { it.name })
        assertEquals(listOf(80, 20), rows.map { it.sharePercent })
        assertEquals("RUB", model.uiState.value.selectedCurrency)
        assertEquals(com.corriente.app.ui.common.formatMonth(java.time.YearMonth.of(2026, 5), java.util.Locale.getDefault()), model.uiState.value.periodLabel)
    }

    @Test
    fun `shifting the period back excludes this month's transactions`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        repo(fakes).addExpense("acc", Money(Minor(1_000), rub), "food", LocalDate.of(2026, 5, 3), null)

        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertEquals(1, model.uiState.value.rows.size)

        model.shiftPeriod(-1)
        advanceUntilIdle()
        assertEquals(com.corriente.app.ui.common.formatMonth(java.time.YearMonth.of(2026, 4), java.util.Locale.getDefault()), model.uiState.value.periodLabel)
        assertTrue(model.uiState.value.rows.isEmpty())
    }

    // R3.1 — сравнение с прошлым месяцем: показано изменение, для новой категории — прочерк.
    @Test
    fun `each row shows the change against the same period last month, dash when there is no prior data`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val r = repo(fakes)
        r.addExpense("acc", Money(Minor(10_000_00), rub), "food", LocalDate.of(2026, 4, 3), null)
        r.addExpense("acc", Money(Minor(11_800_00), rub), "food", LocalDate.of(2026, 5, 3), null)
        // "fun" появилась только в этом месяце — нет данных за апрель.
        r.addExpense("acc", Money(Minor(5_000_00), rub), "fun", LocalDate.of(2026, 5, 4), null)

        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        val byName = model.uiState.value.rows.associateBy { it.name }
        assertEquals("+18 % vs. last month", byName.getValue("Еда").changeText)
        assertEquals("— vs. last month", byName.getValue("Развлечения").changeText)
    }

    // R3.1 — период CUSTOM не двигается, сравнивать не с чем: сравнение не показывается вовсе.
    @Test
    fun `a custom range has no natural previous period, so the comparison is not shown`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        repo(fakes).addExpense("acc", Money(Minor(1_000_00), rub), "food", LocalDate.of(2026, 5, 3), null)

        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.setCustomRange(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31))
        advanceUntilIdle()

        assertNull(model.uiState.value.rows.single().changeText)
    }

    @Test
    fun `drilldown lists the transactions behind a category`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val r = repo(fakes)
        r.addExpense("acc", Money(Minor(30_000), rub), "food", LocalDate.of(2026, 5, 3), "магазин")
        r.addExpense("acc", Money(Minor(10_000), rub), "food", LocalDate.of(2026, 5, 9), null)

        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        model.openDrilldown("food")
        advanceUntilIdle()

        val dd = model.uiState.value.drilldown!!
        assertEquals("Еда", dd.categoryName)
        assertEquals(2, dd.txns.size)
        assertEquals("магазин", dd.txns.first { it.note != null }.note)

        model.closeDrilldown()
        advanceUntilIdle()
        assertNull(model.uiState.value.drilldown)
    }

    // R2.3 — полоса бюджета появляется в отчёте расходов и отсутствует в отчёте доходов.
    @Test
    fun `category budget bar reflects spending, whole-currency budget is separate from a null category row`() = runTest(dispatcher) {
        val fakes = Fakes().apply {
            seed()
            budgetDao.insert(
                com.corriente.data.db.entity.BudgetEntity("b-food", "food", "RUB", 20_000, BudgetPeriod.MONTH, "2026-05-01"),
            )
            budgetDao.insert(
                com.corriente.data.db.entity.BudgetEntity("b-all", null, "RUB", 50_000, BudgetPeriod.MONTH, "2026-05-01"),
            )
        }
        val r = repo(fakes)
        r.addExpense("acc", Money(Minor(10_000), rub), "food", LocalDate.of(2026, 5, 3), null)
        r.addExpense("acc", Money(Minor(10_000), rub), "fun", LocalDate.of(2026, 5, 9), null)

        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()

        val foodBar = model.uiState.value.categoryBudgetBars.getValue("food")
        assertEquals(false, foodBar.isOverBudget)

        val wholeBar = model.uiState.value.wholeCurrencyBudgetBar!!
        assertEquals(false, wholeBar.isOverBudget)

        // Доход — бюджеты не показываются вовсе (R2.3: только расходы).
        model.setKind(ReportKind.INCOME)
        advanceUntilIdle()
        assertTrue(model.uiState.value.categoryBudgetBars.isEmpty())
        assertNull(model.uiState.value.wholeCurrencyBudgetBar)
    }

    // A2.4: месячный бюджет не сравнивается с годом/кварталом/диапазоном — полосы только в режиме «Месяц».
    @Test
    fun `budget bars are hidden outside the month mode`() = runTest(dispatcher) {
        val fakes = Fakes().apply {
            seed()
            budgetDao.insert(
                com.corriente.data.db.entity.BudgetEntity("b-food", "food", "RUB", 20_000, BudgetPeriod.MONTH, "2026-01-01"),
            )
        }
        repo(fakes).addExpense("acc", Money(Minor(10_000), rub), "food", LocalDate.of(2026, 5, 3), null)
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertTrue(model.uiState.value.categoryBudgetBars.isNotEmpty())

        listOf(PeriodMode.YEAR, PeriodMode.QUARTER).forEach { mode ->
            model.setPeriodMode(mode)
            advanceUntilIdle()
            assertTrue(mode.toString(), model.uiState.value.categoryBudgetBars.isEmpty())
        }
    }

    // A2.4: бюджет, начавший действовать позже конца периода, в этом периоде не показывается.
    @Test
    fun `a budget that starts after the period is not shown against it`() = runTest(dispatcher) {
        val fakes = Fakes().apply {
            seed()
            budgetDao.insert(
                com.corriente.data.db.entity.BudgetEntity("b-food", "food", "RUB", 20_000, BudgetPeriod.MONTH, "2026-05-15"),
            )
        }
        repo(fakes).addExpense("acc", Money(Minor(10_000), rub), "food", LocalDate.of(2026, 4, 3), null)
        repo(fakes).addExpense("acc", Money(Minor(5_000), rub), "food", LocalDate.of(2026, 5, 16), null)
        val model = vm(fakes)
        backgroundScope.observe(model)
        advanceUntilIdle()
        assertTrue(model.uiState.value.categoryBudgetBars.isNotEmpty()) // май: бюджет уже действует

        model.shiftPeriod(-1) // апрель — бюджета ещё нет
        advanceUntilIdle()

        assertTrue(model.uiState.value.categoryBudgetBars.isEmpty())
    }

    // A2.13: сравнение с прошлым периодом и «Без категории» в CSV берутся из ReportTexts (ресурсы), не из кода.
    @Test
    fun `comparison suffix and csv labels come from the injected texts`() = runTest(dispatcher) {
        val texts = object : ReportTexts {
            override fun changeSuffix(mode: PeriodMode) = if (mode == PeriodMode.MONTH) "к прошлому месяцу" else null
            override val noCategory = "Без категории"
            override val csvHeaders = com.corriente.data.export.CsvHeaders(listOf("К", "С", "Д", "И"), listOf("Д", "С", "К", "З", "С"))
        }
        val fakes = Fakes().apply { seed() }
        val r = repo(fakes)
        r.addExpense("acc", Money(Minor(10_000), rub), "food", LocalDate.of(2026, 5, 3), null)
        r.addExpense("acc", Money(Minor(5_000), rub), null, LocalDate.of(2026, 5, 4), null)
        val model = ReportViewModel(
            r, CategoryRepository(fakes.categoryDao), CurrencyRepository(fakes.currencyDao), BudgetRepository(fakes.budgetDao),
            texts = texts, today = { today },
        )
        backgroundScope.observe(model)
        advanceUntilIdle()

        assertTrue(model.uiState.value.rows.any { it.changeText?.endsWith("к прошлому месяцу") == true })
        val csv = model.exportCsv()
        assertTrue(csv, csv.startsWith("К,С,Д,И"))
        assertTrue(csv, csv.contains("Без категории"))
    }

    @Test
    fun `вкладка Все валюты - доходы и расходы месяца в каждой валюте отдельно`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val r = repo(fakes)
        val usd = CurrencyCode("USD")
        r.addExpense("acc", Money(Minor(30_000), rub), "food", LocalDate.of(2026, 5, 3), null)
        r.addExpense("acc", Money(Minor(10_000), rub), null, LocalDate.of(2026, 5, 4), null)
        r.addIncome("acc", Money(Minor(500_000), rub), null, LocalDate.of(2026, 5, 5), null)
        r.addExpense("accu", Money(Minor(2_500), usd), null, LocalDate.of(2026, 5, 6), null)
        r.addExpense("accu", Money(Minor(7_700), usd), null, LocalDate.of(2026, 4, 30), null) // прошлый месяц

        val model = vm(fakes)
        backgroundScope.observe(model)
        model.setView(ReportView.CURRENCIES)
        advanceUntilIdle()

        val state = model.uiState.value
        assertEquals(ReportView.CURRENCIES, state.view)
        assertEquals(listOf("RUB", "USD"), state.currencyTotals.map { it.currencyCode })
        val rubRow = state.currencyTotals[0]
        assertEquals(2, rubRow.expenseCount)
        assertEquals(1, rubRow.incomeCount)
        assertTrue(rubRow.expenseText, rubRow.expenseText.startsWith("400") && rubRow.expenseText.endsWith("₽"))
        assertTrue(rubRow.incomeText, rubRow.incomeText.startsWith("5") && rubRow.incomeText.endsWith("₽"))
        val usdRow = state.currencyTotals[1]
        assertEquals(1, usdRow.expenseCount)
        assertEquals("", usdRow.incomeText) // доходов в долларах не было — строки в «Доходах» нет
        assertTrue(usdRow.expenseText, usdRow.expenseText.startsWith("25") && usdRow.expenseText.endsWith("$"))

        model.shiftPeriod(-1)
        advanceUntilIdle()
        assertEquals(listOf("USD"), model.uiState.value.currencyTotals.map { it.currencyCode })
    }

    @Test
    fun `each USD total opens its own categories and back restores the custom summary`() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        fakes.categoryDao.insert(CategoryEntity("salary", "Зарплата", CategoryKind.INCOME, color = 0))
        val repo = repo(fakes)
        val usd = CurrencyCode("USD")
        val start = LocalDate.of(2026, 4, 28)
        val end = LocalDate.of(2026, 5, 3)
        repo.addExpense("accu", Money(Minor(2500), usd), "food", start)
        repo.addIncome("accu", Money(Minor(7000), usd), "salary", end)
        repo.addExpense("acc", Money(Minor(5000), rub), "food", end)
        repo.addTransfer("accu", Money(Minor(1000), usd), "acc", Money(Minor(80000), rub), end)
        repo.addAdjustment("accu", Money(Minor(-100), usd), end)
        repo.addIncome("accu", Money(Minor(900), usd), "salary", end.plusDays(1))

        val model = vm(fakes)
        backgroundScope.observe(model)
        model.setCustomRange(start, end)
        model.setView(ReportView.CURRENCIES)
        advanceUntilIdle()
        val summary = model.uiState.value
        val usdRow = summary.currencyTotals.single { it.currencyCode == "USD" }
        assertEquals(setOf("RUB", "USD"), summary.currencyTotals.map { it.currencyCode }.toSet())
        assertEquals(1, usdRow.incomeCount)
        assertEquals(1, usdRow.expenseCount)

        model.openCurrencyDetails("USD", ReportKind.INCOME)
        advanceUntilIdle()
        val incomes = model.uiState.value
        assertEquals(ReportView.CATEGORIES, incomes.view)
        assertEquals(ReportKind.INCOME, incomes.kind)
        assertEquals("USD", incomes.selectedCurrency)
        assertEquals(summary.periodLabel, incomes.periodLabel)
        assertEquals(usdRow.incomeText, incomes.totalText)
        assertEquals(usdRow.incomeText, incomes.rows.single().amountText)
        assertEquals("salary", incomes.rows.single().categoryId)
        assertTrue(incomes.canReturnToCurrencySummary)
        model.openDrilldown("salary")
        advanceUntilIdle()
        assertEquals(end, model.uiState.value.drilldown?.txns?.single()?.date)
        model.returnToCurrencySummary()
        advanceUntilIdle()
        assertEquals(ReportView.CATEGORIES, model.uiState.value.view)
        assertNull(model.uiState.value.drilldown)

        model.setPeriodMode(PeriodMode.YEAR)
        model.returnToCurrencySummary()
        advanceUntilIdle()
        assertEquals(summary, model.uiState.value)

        model.openCurrencyDetails("USD", ReportKind.EXPENSE)
        advanceUntilIdle()
        val expenses = model.uiState.value
        assertEquals(ReportKind.EXPENSE, expenses.kind)
        assertEquals("USD", expenses.selectedCurrency)
        assertEquals(PeriodMode.CUSTOM, expenses.periodMode)
        assertEquals(usdRow.expenseText, expenses.totalText)
        assertEquals(usdRow.expenseText, expenses.rows.single().amountText)
        assertEquals("food", expenses.rows.single().categoryId)

        model.setView(ReportView.CATEGORIES)
        advanceUntilIdle()
        assertFalse(model.uiState.value.canReturnToCurrencySummary)
        model.returnToCurrencySummary()
        advanceUntilIdle()
        assertEquals(ReportView.CATEGORIES, model.uiState.value.view)
    }

    @Test
    fun currencyDetailsKeepTheirCurrencyWhenTheLastOperationDisappears() = runTest(dispatcher) {
        val fakes = Fakes().apply { seed() }
        val repo = repo(fakes)
        val usd = repo.addExpense("accu", Money(Minor(2500), CurrencyCode("USD")), "food", today)
        repo.addExpense("acc", Money(Minor(5000), rub), "food", today)
        val model = vm(fakes)
        backgroundScope.observe(model)
        model.setView(ReportView.CURRENCIES)
        model.openCurrencyDetails("USD", ReportKind.EXPENSE)
        advanceUntilIdle()
        assertEquals("USD", model.uiState.value.rows.single().currencyCode)

        repo.delete(usd)
        advanceUntilIdle()

        val details = model.uiState.value
        assertEquals("USD", details.selectedCurrency)
        assertTrue("USD" in details.currencyCodes)
        assertTrue(details.rows.isEmpty())
        assertNull(details.totalText)
        model.returnToCurrencySummary()
        advanceUntilIdle()
        assertEquals(listOf("RUB"), model.uiState.value.currencyTotals.map { it.currencyCode })
    }
}
