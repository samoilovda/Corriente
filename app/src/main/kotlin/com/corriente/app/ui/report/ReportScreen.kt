package com.corriente.app.ui.report

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Surface
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CurrencyExchange
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material.icons.outlined.PieChart
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.material3.SnackbarHost
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.corriente.app.ui.common.CategoryEditUndoEffect
import com.corriente.app.ui.common.categoryEditUndoViewModel
import com.corriente.app.ui.common.rememberMessageSnackbarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.corriente.app.R
import com.corriente.app.corrienteContainer
import com.corriente.app.ui.common.MoneyKind
import com.corriente.data.usecase.ReportKind
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportScreen(
    onEditTransaction: (String) -> Unit,
    onOpenFxReport: () -> Unit,
    /** U07: из отчёта — прямо к лимитам. */
    onOpenBudgets: () -> Unit = {},
    viewModel: ReportViewModel = viewModel(
        factory = with(corrienteContainer()) {
            ReportViewModel.factory(
                txnRepository, categoryRepository, currencyRepository, budgetRepository,
                ResourceReportTexts(LocalContext.current),
            )
        },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.messages.collectAsState()
    val snackbarState = rememberMessageSnackbarState(message, viewModel::consumeMessage)
    CategoryEditUndoEffect(snackbarState, categoryEditUndoViewModel(checkNotNull(LocalViewModelStoreOwner.current)))
    var rangePickerOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val currencyListState = rememberLazyListState()
    BackHandler(enabled = state.canReturnToCurrencySummary && state.drilldown == null) {
        viewModel.returnToCurrencySummary()
    }

    // R3.3: экспорт текущего отчёта в CSV через SAF — тот же паттерн, что и экспорт бэкапа
    // на «Настройках» (ActivityResultContracts.CreateDocument), суммы — MoneyFormatter (I-25).
    val exportCsvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportCsvTo { context.contentResolver.openOutputStream(uri) ?: throw java.io.FileNotFoundException(uri.toString()) }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarState) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            PrimaryTabRow(selectedTabIndex = state.view.ordinal) {
                Tab(
                    selected = state.view == ReportView.CATEGORIES,
                    onClick = { viewModel.setView(ReportView.CATEGORIES) },
                    text = { Text(stringResource(R.string.report_tab_categories)) },
                )
                Tab(
                    selected = state.view == ReportView.CURRENCIES,
                    onClick = { viewModel.setView(ReportView.CURRENCIES) },
                    text = { Text(stringResource(R.string.report_tab_currencies)) },
                )
            }
            if (state.view == ReportView.CATEGORIES) {
            // UI-2.6: «Расход/Доход» — сегментная кнопка на всю ширину, период ниже — чипы: разные по смыслу
            // переключатели выглядят по-разному.
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                SegmentedButton(
                    selected = state.kind == ReportKind.EXPENSE,
                    onClick = { viewModel.setKind(ReportKind.EXPENSE) },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                ) { Text(stringResource(R.string.category_kind_expense)) }
                SegmentedButton(
                    selected = state.kind == ReportKind.INCOME,
                    onClick = { viewModel.setKind(ReportKind.INCOME) },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                ) { Text(stringResource(R.string.category_kind_income)) }
            }
            // Действия отчёта — рядом с переключателем (верхней панели с заголовком больше нет).
            IconButton(onClick = { exportCsvLauncher.launch("corriente-report.csv") }) {
                Icon(Icons.Outlined.FileDownload, contentDescription = stringResource(R.string.report_export_csv))
            }
            IconButton(onClick = onOpenFxReport) {
                Icon(Icons.Outlined.CurrencyExchange, contentDescription = stringResource(R.string.report_open_fx))
            }
            }
            }

            ScrollableChips {
                PeriodModeChip(state.periodMode, PeriodMode.MONTH, R.string.report_period_month, viewModel::setPeriodMode)
                PeriodModeChip(state.periodMode, PeriodMode.QUARTER, R.string.report_period_quarter, viewModel::setPeriodMode)
                PeriodModeChip(state.periodMode, PeriodMode.YEAR, R.string.report_period_year, viewModel::setPeriodMode)
                FilterChip(
                    selected = state.periodMode == PeriodMode.CUSTOM,
                    onClick = { rangePickerOpen = true },
                    label = { Text(stringResource(R.string.report_period_custom)) },
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
                IconButton(onClick = { viewModel.shiftPeriod(-1) }, enabled = state.periodMode != PeriodMode.CUSTOM) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = stringResource(R.string.report_prev))
                }
                Text(
                    state.periodLabel,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                IconButton(onClick = { viewModel.shiftPeriod(1) }, enabled = state.periodMode != PeriodMode.CUSTOM) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = stringResource(R.string.report_next))
                }
            }

            if (state.view == ReportView.CURRENCIES) {
                CurrencyTotalsList(state.currencyTotals, currencyListState, viewModel::openCurrencyDetails)
            } else {
            if (state.canReturnToCurrencySummary || state.currencyCodes.size > 1) {
                ScrollableChips {
                    state.currencyCodes.forEach { code ->
                        FilterChip(
                            selected = state.selectedCurrency == code,
                            onClick = { viewModel.selectCurrency(code) },
                            label = { Text(code) },
                        )
                    }
                }
            }

            val total = state.totalText
            if (total != null) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.report_total),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            com.corriente.app.ui.common.MoneyText(
                                text = total,
                                kind = if (state.kind == ReportKind.INCOME) com.corriente.app.ui.common.MoneyKind.INCOME else com.corriente.app.ui.common.MoneyKind.EXPENSE,
                                style = MaterialTheme.typography.headlineSmall,
                                deemphasizeFraction = true,
                            )
                        }
                        // R2.3: бюджет «на всё» — общая полоса над списком категорий.
                        state.wholeCurrencyBudgetBar?.let { bar ->
                            Spacer(Modifier.height(8.dp))
                            BudgetProgressBar(bar)
                        }
                        // U07: полосы бюджета показаны здесь, а сами лимиты — в «Бюджетах»: ссылка, а не поиск по настройкам.
                        TextButton(
                            onClick = onOpenBudgets,
                            modifier = Modifier.padding(top = 4.dp).align(Alignment.Start),
                        ) {
                            Text(stringResource(if (state.wholeCurrencyBudgetBar != null || state.categoryBudgetBars.isNotEmpty()) R.string.report_open_budgets else R.string.report_set_budget))
                        }
                    }
                }
            } else {
                TextButton(onClick = onOpenBudgets, modifier = Modifier.padding(horizontal = 4.dp)) {
                    Text(stringResource(if (state.wholeCurrencyBudgetBar != null || state.categoryBudgetBars.isNotEmpty()) R.string.report_open_budgets else R.string.report_set_budget))
                }
            }

            if (state.rows.isEmpty()) {
                com.corriente.app.ui.common.EmptyState(
                    icon = Icons.Outlined.PieChart,
                    title = stringResource(R.string.report_empty_title),
                    body = stringResource(R.string.report_empty),
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    if (state.monthly.any { it.valueMinor > 0 }) {
                        item(key = "chart-monthly") {
                            Surface(
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            ) {
                                MonthlyBarChart(state.monthly, state.selectedCurrency.orEmpty())
                            }
                        }
                    }
                    if (state.slices.any { it.valueMinor > 0 }) {
                        item(key = "chart-structure") {
                            Surface(
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            ) {
                                CategoryDonut(state.slices, state.selectedCurrency.orEmpty(), state.periodLabel)
                            }
                        }
                    }
                    itemsIndexed(state.rows, key = { _, row -> row.categoryId ?: "none" }) { index, row ->
                        val dotColor = sliceColor(row.color, index)
                        Column(
                            Modifier.fillMaxWidth()
                                .clickable { viewModel.openDrilldown(row.categoryId) }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier.size(12.dp).background(dotColor, CircleShape),
                                )
                                Text(
                                    row.name ?: stringResource(R.string.report_no_category),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    "${row.sharePercent}%",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                com.corriente.app.ui.common.MoneyText(
                                    row.amountText,
                                    if (state.kind == ReportKind.INCOME) com.corriente.app.ui.common.MoneyKind.INCOME else com.corriente.app.ui.common.MoneyKind.EXPENSE,
                                    deemphasizeFraction = true,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = { (row.sharePercent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                                color = dotColor,
                                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f),
                            )
                            if (row.changeText != null) {
                                Spacer(Modifier.height(6.dp))
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Text(
                                        row.changeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            // R2.3: полоса «потрачено из бюджета» — только когда бюджет задан.
                            row.categoryId?.let { state.categoryBudgetBars[it] }?.let { bar ->
                                Spacer(Modifier.height(6.dp))
                                BudgetProgressBar(bar)
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
            }
        }
    }

    if (rangePickerOpen) {
        val rangeState = rememberDateRangePickerState()
        DatePickerDialog(
            onDismissRequest = { rangePickerOpen = false },
            confirmButton = {
                TextButton(onClick = {
                    val start = rangeState.selectedStartDateMillis
                    val end = rangeState.selectedEndDateMillis
                    if (start != null && end != null) {
                        viewModel.setCustomRange(
                            Instant.ofEpochMilli(start).atZone(ZoneOffset.UTC).toLocalDate(),
                            Instant.ofEpochMilli(end).atZone(ZoneOffset.UTC).toLocalDate(),
                        )
                    }
                    rangePickerOpen = false
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { rangePickerOpen = false }) { Text(stringResource(R.string.cancel)) } },
        ) { DateRangePicker(state = rangeState, modifier = Modifier.weight(1f)) }
    }

    state.drilldown?.let { drilldown ->
        ModalBottomSheet(onDismissRequest = viewModel::closeDrilldown) {
            Text(
                drilldown.categoryName ?: stringResource(R.string.report_no_category),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                items(drilldown.txns, key = { it.id }) { brief ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { viewModel.closeDrilldown(); onEditTransaction(brief.id) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(com.corriente.app.ui.common.shortDateLabel(brief.date))
                            brief.note?.takeIf { it.isNotBlank() }?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        com.corriente.app.ui.common.MoneyText(
                            brief.amountText,
                            if (state.kind == ReportKind.INCOME) com.corriente.app.ui.common.MoneyKind.INCOME else com.corriente.app.ui.common.MoneyKind.EXPENSE,
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

/**
 * Вкладка «Все валюты»: два раздела — все расходы и все доходы за период, по строке на валюту, каждая сумма в своей
 * валюте (I-8: без пересчёта и без общего итога).
 */
@Composable
private fun CurrencyTotalsList(
    rows: List<CurrencyTotalsRow>,
    listState: LazyListState,
    onOpenDetails: (String, ReportKind) -> Unit,
) {
    if (rows.isEmpty()) {
        com.corriente.app.ui.common.EmptyState(
            icon = Icons.Outlined.PieChart,
            title = stringResource(R.string.report_empty_title),
            body = stringResource(R.string.report_currencies_empty),
        )
        return
    }
    val expenses = rows.filter { it.expenseCount > 0 }
    val incomes = rows.filter { it.incomeCount > 0 }
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        item(key = "expenses") {
            CurrencyTotalsSection(
                title = stringResource(R.string.report_currencies_expenses),
                lines = expenses.map { Triple(it.currencyCode, it.expenseText, it.expenseCount) },
                kind = MoneyKind.EXPENSE,
                onClick = { onOpenDetails(it, ReportKind.EXPENSE) },
            )
        }
        item(key = "incomes") {
            CurrencyTotalsSection(
                title = stringResource(R.string.report_currencies_incomes),
                lines = incomes.map { Triple(it.currencyCode, it.incomeText, it.incomeCount) },
                kind = MoneyKind.INCOME,
                onClick = { onOpenDetails(it, ReportKind.INCOME) },
            )
        }
    }
}

/** Раздел «Расходы»/«Доходы»: код валюты, число операций и сумма в этой валюте. */
@Composable
private fun CurrencyTotalsSection(
    title: String,
    lines: List<Triple<String, String, Int>>,
    kind: MoneyKind,
    onClick: (String) -> Unit,
) {
    val openDetails = stringResource(R.string.report_open_currency_details)
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { heading() },
            )
            if (lines.isEmpty()) {
                Text(
                    stringResource(R.string.report_currencies_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            lines.forEach { (code, amountText, count) ->
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = openDetails) { onClick(code) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(code, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
                        Text(
                            androidx.compose.ui.res.pluralStringResource(R.plurals.report_currencies_count, count, count),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    com.corriente.app.ui.common.MoneyText(
                        amountText,
                        kind,
                        style = MaterialTheme.typography.titleMedium,
                        deemphasizeFraction = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScrollableChips(content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
private fun PeriodModeChip(current: PeriodMode, mode: PeriodMode, labelRes: Int, onSelect: (PeriodMode) -> Unit) {
    FilterChip(selected = current == mode, onClick = { onSelect(mode) }, label = { Text(stringResource(labelRes)) })
}

/** R2.3: полоса «потрачено из бюджета» — цвет меняется на error при перерасходе. */
@Composable
private fun BudgetProgressBar(bar: BudgetBar) {
    val animatedProgress by androidx.compose.animation.core.animateFloatAsState(
        targetValue = bar.percentClamped / 100f,
        label = "budget-progress",
    )
    Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        LinearProgressIndicator(
            // Float — только на этой границе с Compose (InvariantGuards floatAllowlist);
            // ViewModel считает и хранит целые проценты (I-1).
            progress = { animatedProgress },
            modifier = Modifier.fillMaxWidth(),
            color = if (bar.isOverBudget) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "${bar.spentText} / ${bar.budgetText}",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (bar.isOverBudget) {
                Text(
                    stringResource(R.string.report_budget_over),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
