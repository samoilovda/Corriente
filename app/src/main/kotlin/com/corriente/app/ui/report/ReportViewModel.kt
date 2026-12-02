package com.corriente.app.ui.report

import com.corriente.app.ui.common.WritingViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.corriente.data.model.Txn
import com.corriente.data.repository.BudgetRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.usecase.CategoryTotal
import com.corriente.data.usecase.ReportKind
import com.corriente.data.usecase.budgetProgress
import com.corriente.data.usecase.categoryReport
import com.corriente.data.usecase.currencyTotals
import com.corriente.data.usecase.monthlySeries
import com.corriente.data.usecase.periodOverPeriodChange
import com.corriente.data.usecase.largestRemainderShares
import com.corriente.money.Currency
import com.corriente.money.CurrencyCode
import com.corriente.money.MoneyFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.time.LocalDate

/** F2.1: сколько месяцев назад от «якоря» строится график «по месяцам». */
private const val MONTHLY_SERIES_MONTHS = 6L

data class ReportRow(
    val categoryId: String?,
    /** null — «Без категории» (R6.3, ROADMAP.md §8): текст ресурса подставляет экран. */
    val name: String?,
    val amountText: String,
    val sharePercent: Int,
    val color: Int = 0,
    /**
     * R3.1: «+18 % к прошлому месяцу» и т.п. `null` — сравнение неприменимо (режим CUSTOM,
     * у произвольного диапазона нет естественного «того же периода раньше»). Прочерк при
     * отсутствии данных за прошлый период уже вшит в текст (не 0 %, I-8/критерий приёмки).
     */
    val changeText: String? = null,
    /** A3.15: сумма числом для CSV («1234.56»); у строки без валюты пусто. */
    val amountPlain: String = "",
    val currencyCode: String = "",
)

/** T5.3: столбец графика «по месяцам» — значение уже посчитано (I-1), Float только в Canvas. */
data class MonthlyBar(val label: String, val valueMinor: Long, val amountText: String)

/** T5.3: доля категории для кольцевой диаграммы. null у [name] — «Без категории» (R6.3). */
data class CategorySlice(val name: String?, val valueMinor: Long, val color: Int, val amountText: String)

data class TxnBrief(val id: String, val date: LocalDate, val amountText: String, val note: String?)

/** null у [categoryName] — «Без категории» (R6.3): текст ресурса подставляет экран. */
data class Drilldown(val categoryName: String?, val txns: List<TxnBrief>)

/**
 * R2.3: полоса «потрачено из бюджета» под строкой категории. [percentClamped] уже зажат в
 * [0, 100] (I-1: целые проценты, не Float — `Float` появляется только на границе с
 * `LinearProgressIndicator`, внутри `ReportScreen.kt`, не здесь); факт перерасхода — отдельный
 * флаг [isOverBudget], не выводится из сравнения процентов.
 */
data class BudgetBar(
    val categoryId: String?,
    val spentText: String,
    val budgetText: String,
    val percentClamped: Int,
    val isOverBudget: Boolean,
)

/** Вкладки «Отчёта»: по категориям в одной валюте или сводка по всем валютам сразу. */
enum class ReportView { CATEGORIES, CURRENCIES }

/**
 * Строка вкладки «Все валюты»: доходы и расходы за период в своей валюте (I-8: без пересчёта). Пустой текст —
 * операций этого вида в валюте не было (экран такую строку в соответствующем разделе не показывает).
 */
data class CurrencyTotalsRow(
    val currencyCode: String,
    val incomeText: String,
    val expenseText: String,
    val incomeCount: Int,
    val expenseCount: Int,
)

data class ReportUiState(
    val view: ReportView = ReportView.CATEGORIES,
    val kind: ReportKind = ReportKind.EXPENSE,
    val periodMode: PeriodMode = PeriodMode.MONTH,
    val periodLabel: String = "",
    val currencyCodes: List<String> = emptyList(),
    val selectedCurrency: String? = null,
    val rows: List<ReportRow> = emptyList(),
    val totalText: String? = null,
    val drilldown: Drilldown? = null,
    val monthly: List<MonthlyBar> = emptyList(),
    val slices: List<CategorySlice> = emptyList(),
    /**
     * Бюджеты категорий, ключ — `categoryId` (только для расходов, R2.3). Бюджет «на всё»
     * (`categoryId == null`) хранится отдельно от [ReportRow] с `categoryId == null` («Без
     * категории») — это разные вещи, которые иначе конфликтовали бы за один и тот же ключ.
     */
    val categoryBudgetBars: Map<String, BudgetBar> = emptyMap(),
    val wholeCurrencyBudgetBar: BudgetBar? = null,
    /** Вкладка «Все валюты»: строка на каждую валюту, где за период были доходы или расходы. */
    val currencyTotals: List<CurrencyTotalsRow> = emptyList(),
    val canReturnToCurrencySummary: Boolean = false,
)

internal fun withShares(
    report: List<CategoryTotal>,
    names: Map<String, String>,
    colors: Map<String, Int>,
    currency: Currency,
    /** R3.1: категория → процент изменения к прошлому периоду; `null` значение — прочерк. */
    changes: Map<String?, Int?> = emptyMap(),
    /** R3.1: «к прошлому месяцу» / «к прошлому кварталу» / «к прошлому году»; `null` — сравнение неприменимо (CUSTOM). */
    changeSuffix: String? = null,
): List<ReportRow> {
    val grand = report.sumOf { it.total.amount.raw }
    // F3.6: доли по методу наибольших остатков — их сумма ровно 100 при непустом отчёте, а не 97–99.
    val shares = largestRemainderShares(report.map { it.total.amount.raw }, grand)
    return report.mapIndexed { i, total ->
        ReportRow(
            categoryId = total.categoryId,
            name = total.categoryId?.let { names[it] },
            amountText = MoneyFormatter.format(total.total, currency),
            amountPlain = MoneyFormatter.formatPlain(total.total, currency),
            currencyCode = currency.code.code,
            sharePercent = shares[i],
            color = total.categoryId?.let { colors[it] } ?: 0,
            changeText = changeSuffix?.let { suffix ->
                val percent = changes[total.categoryId]
                val percentText = percent?.let { String.format(java.util.Locale.ROOT, "%+d %%", it) } ?: "—"
                "$percentText $suffix"
            },
        )
    }
}


class ReportViewModel(
    private val txns: TxnRepository,
    private val categories: CategoryRepository,
    private val currencies: CurrencyRepository,
    private val budgets: BudgetRepository,
    private val texts: ReportTexts = EnglishReportTexts,
    io: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.IO,
    private val today: () -> LocalDate = LocalDate::now,
) : WritingViewModel(io) {

    private data class Form(
        val view: ReportView = ReportView.CATEGORIES,
        val kind: ReportKind = ReportKind.EXPENSE,
        val mode: PeriodMode = PeriodMode.MONTH,
        val anchor: LocalDate,
        val customStart: LocalDate,
        val customEnd: LocalDate,
        val currency: String? = null,
        val drilldownCategoryId: String? = null,
        val drilldownActive: Boolean = false,
        /** Снимок формы сводки для системного «Назад» после перехода по строке валюты. */
        val currencySummary: Form? = null,
    )

    private val form = MutableStateFlow(today().let { Form(anchor = it, customStart = it.withDayOfMonth(1), customEnd = it) })

    /** R3.1: диапазон «того же периода раньше» — CUSTOM не двигается (у него нет «раньше»). */
    private fun previousRange(f: Form): ClosedRange<LocalDate>? {
        if (f.mode == PeriodMode.CUSTOM) return null
        val previousAnchor = shiftAnchor(f.mode, f.anchor, delta = -1)
        return periodRange(f.mode, previousAnchor)
    }

    /** F2.1/R3.1: диапазон, который реально нужен экрану — период отчёта, 6 месяцев назад для
     * графика по месяцам (T5.3) и предыдущий период того же вида для сравнения (R3.1). */
    private fun queryRange(f: Form): Pair<LocalDate, LocalDate> {
        val range = periodRange(f.mode, f.anchor, f.customStart, f.customEnd)
        val monthlyStart = f.anchor.minusMonths(MONTHLY_SERIES_MONTHS).withDayOfMonth(1)
        val previousStart = previousRange(f)?.start
        val start = listOfNotNull(range.start, monthlyStart, previousStart).min()
        return start to maxOf(range.endInclusive, today())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<ReportUiState> = form.flatMapLatest { f ->
        val (from, to) = queryRange(f)
        combine(
            txns.observeRange(from, to),
            categories.observeAllForLookup(),
            currencies.observeAll(),
            budgets.observeAll(),
        ) { allTxns, allCategories, allCurrencies, allBudgets ->
        val range = periodRange(f.mode, f.anchor, f.customStart, f.customEnd)
        val byCode = allCurrencies.associateBy { it.code.code }
        val names = allCategories.associate { it.id to it.name }
        val colors = allCategories.associate { it.id to it.color }
        val inPeriod = allTxns.filter { it.date in range }
        val currencyCodes = inPeriod
            .mapNotNull {
                when (it) {
                    is Txn.Expense -> it.amount.currency.code
                    is Txn.Income -> it.amount.currency.code
                    is Txn.Transfer, is Txn.Adjustment -> null
                }
            }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
        val selected = f.currency?.takeIf { f.currencySummary != null || it in currencyCodes }
            ?: currencyCodes.firstOrNull()
        val currency = selected?.let { byCode[it] } ?: selected?.let { fallbackCurrency(it) }

        val report = if (selected == null) emptyList() else
            categoryReport(allTxns, CurrencyCode(selected), range, f.kind)

        // R3.1: сравнение с тем же периодом раньше — только внутри одной валюты (I-8), и только
        // там, где у периода вообще есть естественное «раньше» (CUSTOM не двигается).
        val previous = previousRange(f)
        val previousReport = if (selected == null || previous == null) emptyList() else
            categoryReport(allTxns, CurrencyCode(selected), previous, f.kind)
        val changes = periodOverPeriodChange(report, previousReport)
        val changeSuffix = texts.changeSuffix(f.mode)

        val rows = if (currency == null) emptyList() else
            withShares(report, names, colors, currency, changes, changeSuffix)
        val total = if (report.isEmpty() || currency == null) null else
            MoneyFormatter.format(report.map { it.total }.reduce { a, b -> a + b }, currency)

        val monthly = if (selected == null || currency == null) emptyList() else
            monthlySeries(allTxns, CurrencyCode(selected), f.kind, f.anchor, monthsBack = 6).map { point ->
                MonthlyBar(
                    label = String.format(java.util.Locale.ROOT, "%02d.%02d", point.month.monthValue, point.month.year % 100),
                    valueMinor = point.total.amount.raw,
                    amountText = MoneyFormatter.format(point.total, currency),
                )
            }
        val slices = if (currency == null) emptyList() else rows
            .filter { it.amountText.isNotEmpty() }
            .map { r ->
                CategorySlice(
                    name = r.name,
                    valueMinor = report.first { it.categoryId == r.categoryId }.total.amount.raw,
                    color = r.color,
                    amountText = r.amountText,
                )
            }

        // R2.3: полоса бюджета — только для расходов, только в валюте отчёта (ADR-012/I-8).
        // A2.4: единственный период бюджета — месяц, поэтому полосы — только в режиме «Месяц» (квартал/год/
        // произвольный диапазон сравнивали бы месячный лимит с суммой за другой срок), и только для бюджетов,
        // уже начавших действовать к концу периода. Бюджет родителя не включает подкатегории — `categoryReport`
        // группирует по точному `categoryId` (решение: консервативно).
        val budgetBars: List<BudgetBar> = if (
            f.kind != ReportKind.EXPENSE || f.mode != PeriodMode.MONTH || selected == null || currency == null
        ) {
            emptyList()
        } else {
            val nonNullCurrency = currency
            val active = allBudgets.filter { !it.startsOn.isAfter(range.endInclusive) }
            budgetProgress(active, report, CurrencyCode(selected)).map { p ->
                BudgetBar(
                    categoryId = p.budget.categoryId,
                    spentText = MoneyFormatter.format(p.spent, nonNullCurrency),
                    budgetText = MoneyFormatter.format(p.budget.amount, nonNullCurrency),
                    percentClamped = p.percent?.coerceIn(0, 100) ?: if (p.isOverBudget) 100 else 0,
                    isOverBudget = p.isOverBudget,
                )
            }
        }
        val categoryBudgetBars = budgetBars.filter { it.categoryId != null }.associateBy { it.categoryId!! }
        val wholeCurrencyBudgetBar = budgetBars.firstOrNull { it.categoryId == null }

        val drilldown = if (f.drilldownActive && selected != null && currency != null) {
            val catName = f.drilldownCategoryId?.let { names[it] }
            val briefs = inPeriod
                .filter { txnMatches(it, f.kind, selected, f.drilldownCategoryId) }
                .sortedByDescending { it.date }
                .map { txn ->
                    val amount = when (txn) {
                        is Txn.Expense -> txn.amount
                        is Txn.Income -> txn.amount
                        is Txn.Transfer -> txn.fromAmount
                        is Txn.Adjustment -> txn.delta
                    }
                    TxnBrief(txn.id, txn.date, MoneyFormatter.format(amount, currency), txn.note)
                }
            Drilldown(catName, briefs)
        } else {
            null
        }

        val totalsByCurrency = currencyTotals(allTxns, range).map { t ->
            val cur = byCode[t.currency.code] ?: fallbackCurrency(t.currency.code)
            CurrencyTotalsRow(
                currencyCode = t.currency.code,
                incomeText = if (t.incomeCount == 0) "" else MoneyFormatter.format(t.income, cur),
                expenseText = if (t.expenseCount == 0) "" else MoneyFormatter.format(t.expense, cur),
                incomeCount = t.incomeCount,
                expenseCount = t.expenseCount,
            )
        }

        ReportUiState(
            view = f.view,
            kind = f.kind,
            periodMode = f.mode,
            periodLabel = periodLabel(f.mode, range),
            currencyCodes = if (selected != null && selected !in currencyCodes) currencyCodes + selected else currencyCodes,
            selectedCurrency = selected,
            rows = rows,
            totalText = total,
            drilldown = drilldown,
            monthly = monthly,
            slices = slices,
            categoryBudgetBars = categoryBudgetBars,
            wholeCurrencyBudgetBar = wholeCurrencyBudgetBar,
            currencyTotals = totalsByCurrency,
            canReturnToCurrencySummary = f.currencySummary != null,
        )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ReportUiState())

    fun setView(view: ReportView) = form.update {
        it.copy(view = view, drilldownActive = false, currencySummary = null)
    }

    fun openCurrencyDetails(code: String, kind: ReportKind) = form.update {
        if (it.view != ReportView.CURRENCIES) it else it.copy(
            view = ReportView.CATEGORIES,
            kind = kind,
            currency = code,
            drilldownActive = false,
            currencySummary = it,
        )
    }

    fun returnToCurrencySummary() = form.update {
        when {
            it.drilldownActive -> it.copy(drilldownActive = false)
            else -> it.currencySummary ?: it
        }
    }

    fun setKind(kind: ReportKind) = form.update { it.copy(kind = kind, drilldownActive = false) }

    fun setPeriodMode(mode: PeriodMode) = form.update { it.copy(mode = mode, drilldownActive = false) }

    fun shiftPeriod(delta: Long) = form.update {
        it.copy(anchor = shiftAnchor(it.mode, it.anchor, delta), drilldownActive = false)
    }

    fun setCustomRange(start: LocalDate, end: LocalDate) = form.update {
        it.copy(mode = PeriodMode.CUSTOM, customStart = start, customEnd = end, drilldownActive = false)
    }

    fun selectCurrency(code: String) = form.update { it.copy(currency = code, drilldownActive = false) }

    fun openDrilldown(categoryId: String?) = form.update {
        it.copy(drilldownCategoryId = categoryId, drilldownActive = true)
    }

    fun closeDrilldown() = form.update { it.copy(drilldownActive = false) }

    /**
     * R3.3: CSV текущего отчёта — ровно то, что видно на экране сейчас (те же строки, суммы,
     * доли, сравнение с прошлым периодом из R3.1), суммы уже отформатированы [MoneyFormatter]
     * (I-25 — то же самое число, что на экране, независимо от локали устройства).
     *
     * A2.13: заголовки колонок, «Без категории» и текст сравнения берутся из [texts] (ресурсы приложения).
     */
    /** A2.1: CSV отчёта в файл, выбранный через SAF ([open] вызывается на IO). */
    fun exportCsvTo(open: () -> java.io.OutputStream) = writeFile(open) { com.corriente.data.export.CsvExport.encodeForFile(exportCsv()) }

    fun exportCsv(): String {
        val rows = uiState.value.rows.map { row ->
            com.corriente.data.export.ReportCsvRow(
                category = row.name ?: texts.noCategory,
                amountText = row.amountText,
                sharePercent = row.sharePercent,
                changeText = row.changeText ?: "",
                amountValue = row.amountPlain,
                currency = row.currencyCode,
            )
        }
        return com.corriente.data.export.CsvExport.reportCsv(rows, texts.csvHeaders)
    }

    companion object {
        fun factory(
            txns: TxnRepository,
            categories: CategoryRepository,
            currencies: CurrencyRepository,
            budgets: BudgetRepository,
            texts: ReportTexts = EnglishReportTexts,
        ) = viewModelFactory {
            initializer { ReportViewModel(txns, categories, currencies, budgets, texts) }
        }
    }
}

private fun fallbackCurrency(code: String): Currency =
    Currency(CurrencyCode(code), minorUnits = 2, displayScale = 2, symbol = code)

private fun txnMatches(txn: Txn, kind: ReportKind, currency: String, categoryId: String?): Boolean = when {
    kind == ReportKind.EXPENSE && txn is Txn.Expense ->
        txn.amount.currency.code == currency && txn.categoryId == categoryId
    kind == ReportKind.INCOME && txn is Txn.Income ->
        txn.amount.currency.code == currency && txn.categoryId == categoryId
    else -> false
}
