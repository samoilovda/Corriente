package com.corriente.app.ui.budgets

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Savings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.corriente.app.R
import com.corriente.app.corrienteContainer
import com.corriente.app.ui.common.parseAmount
import com.corriente.app.ui.common.rememberMessageSnackbarState

/** R2.3: экран «Бюджеты» из «Настроек» — список + создание/правка/удаление. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BudgetsScreen(
    onBack: () -> Unit,
    viewModel: BudgetsViewModel = viewModel(
        factory = with(corrienteContainer()) {
            BudgetsViewModel.factory(budgetRepository, categoryRepository, currencyRepository, txnRepository)
        },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.messages.collectAsState()
    val snackbarState = rememberMessageSnackbarState(message, viewModel::consumeMessage)
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    // W12: экран, переживший полночь последнего дня месяца, считает «потрачено» уже за новый месяц.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) viewModel.refreshToday()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.budgets_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = viewModel::startCreate) {
                Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.budgets_add))
            }
        },
    ) { padding ->
        if (state.rows.isEmpty()) {
            com.corriente.app.ui.common.EmptyState(
                icon = Icons.Outlined.Savings,
                title = stringResource(R.string.budgets_empty_title),
                body = stringResource(R.string.budgets_empty_body),
                modifier = Modifier.padding(padding),
            )
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 88.dp)) {
                // U07: за какой месяц цифры и что лимиты не складываются — сказано прямо.
                state.month?.let { month ->
                    item(key = "month") {
                        val months = androidx.compose.ui.res.stringArrayResource(R.array.month_names)
                        Text(
                            stringResource(R.string.budgets_month_note, "${months[month.monthValue - 1]} ${month.year}"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                state.rows.groupBy { it.currencyCode }.forEach { (code, rowsOfCurrency) ->
                    item(key = "currency-$code") {
                        Text(
                            code,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp)
                                .semantics { heading() },
                        )
                    }
                items(rowsOfCurrency, key = { it.id }) { row ->
                    Surface(
                        onClick = { viewModel.startEdit(row.id) },
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 3.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val name = row.categoryName
                                val categoryTitle = when {
                                    name == null -> stringResource(R.string.budgets_whole_currency)
                                    row.categoryArchived -> stringResource(R.string.entry_archived_suffix, name)
                                    else -> name
                                }
                                Text(
                                    text = categoryTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = stringResource(R.string.budgets_per_month, row.amountText),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                IconButton(
                                    onClick = { pendingDeleteId = row.id },
                                    modifier = Modifier.padding(start = 2.dp).size(36.dp),
                                ) {
                                    Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.delete))
                                }
                            }
                            row.progress?.let { p ->
                                BudgetProgressLine(p)
                            }
                        }
                    }
                }
                }
            }
        }
    }

    state.editor?.let { editor ->
        val currencies by viewModel.editorCurrencies.collectAsState(emptyList())
        val currency = currencies.firstOrNull { it.code.code == editor.currencyCode }
        BudgetEditorDialog(
            editor = editor,
            amountError = currency != null && editor.amountText.isNotBlank() && parseAmount(editor.amountText, currency) == null,
            categories = state.expenseCategories.map { it.id to it.name },
            currencyCodes = state.currencyCodes,
            onCategoryChange = viewModel::setCategory,
            onCurrencyChange = viewModel::setCurrency,
            onAmountChange = viewModel::setAmountText,
            onSave = viewModel::save,
            onDismiss = viewModel::cancelEdit,
        )
    }

    pendingDeleteId?.let { id ->
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            title = { Text(stringResource(R.string.budgets_delete_confirm_title)) },
            confirmButton = {
                TextButton(onClick = { viewModel.delete(id); pendingDeleteId = null }) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteId = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BudgetEditorDialog(
    editor: BudgetEditor,
    categories: List<Pair<String, String>>,
    currencyCodes: List<String>,
    onCategoryChange: (String?) -> Unit,
    onCurrencyChange: (String) -> Unit,
    amountError: Boolean,
    onAmountChange: (String) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val wholeLabel = stringResource(R.string.budgets_whole_currency)
    val categoryOptions = listOf<String?>(null) + categories.map { it.first }
    val categoryLabel = { id: String? -> id?.let { cid -> categories.firstOrNull { it.first == cid }?.second } ?: wholeLabel }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (editor.editingId == null) R.string.budgets_add else R.string.budgets_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SimpleDropdown(
                    label = stringResource(R.string.txn_entry_category),
                    value = categoryLabel(editor.categoryId),
                    options = categoryOptions.map(categoryLabel),
                    onSelect = { selectedLabel -> onCategoryChange(categoryOptions.firstOrNull { categoryLabel(it) == selectedLabel }) },
                )
                SimpleDropdown(
                    label = stringResource(R.string.currencies_title),
                    value = editor.currencyCode,
                    options = currencyCodes,
                    onSelect = onCurrencyChange,
                )
                OutlinedTextField(
                    value = editor.amountText,
                    isError = amountError,
                    supportingText = if (amountError) { { Text(stringResource(R.string.amount_invalid)) } } else null,
                    onValueChange = onAmountChange,
                    label = { Text(stringResource(R.string.budgets_amount)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onSave, enabled = !editor.saving && editor.canSave && !amountError) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimpleDropdown(
    label: String,
    value: String,
    options: List<String>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(option) }, onClick = { onSelect(option); expanded = false })
            }
        }
    }
}

/** U07: «потрачено X · осталось Y» или «перерасход Y» — словами, не только цветом полосы. */
@Composable
private fun BudgetProgressLine(progress: BudgetRowProgress) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(end = 8.dp)) {
        LinearProgressIndicator(
            progress = { progress.percentClamped / 100f },
            color = if (progress.isOverBudget) colors.error else colors.primary,
            trackColor = colors.surfaceContainerHighest.copy(alpha = 0.5f),
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .clearAndSetSemantics { },
        )
        Text(
            if (progress.isOverBudget) {
                stringResource(R.string.budgets_spent_over, progress.spentText, progress.remainingText)
            } else {
                stringResource(R.string.budgets_spent_left, progress.spentText, progress.remainingText)
            },
            color = if (progress.isOverBudget) colors.error else colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}
