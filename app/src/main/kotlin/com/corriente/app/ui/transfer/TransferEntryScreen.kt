package com.corriente.app.ui.transfer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.corriente.app.R
import com.corriente.app.corrienteContainer
import com.corriente.app.ui.common.rememberMessageSnackbarState
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferEntryScreen(
    onDone: () -> Unit,
    editingTxnId: String? = null,
    viewModel: TransferEntryViewModel = viewModel(
        factory = with(corrienteContainer()) {
            TransferEntryViewModel.factory(txnRepository, accountRepository, currencyRepository, editingTxnId)
        },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    val fromError = state.fromAmountText.isNotBlank() && state.fromMinor == null
    val toError = state.toAmountText.isNotBlank() && state.toMinor == null
    val finished by viewModel.finished.collectAsState()
    val message by viewModel.messages.collectAsState()
    val pendingUndo by viewModel.pendingUndo.collectAsState()
    val editConflict = message?.resId == R.string.txn_entry_conflict_title
    val snackbarState = rememberMessageSnackbarState(message.takeUnless { editConflict }, viewModel::consumeMessage)
    var datePickerOpen by remember { mutableStateOf(false) }

    if (editConflict) {
        AlertDialog(
            onDismissRequest = viewModel::consumeMessage,
            title = { Text(stringResource(R.string.txn_entry_conflict_title)) },
            text = { Text(stringResource(R.string.txn_entry_conflict_body)) },
            confirmButton = { TextButton(onClick = viewModel::reloadEditing) { Text(stringResource(R.string.txn_entry_reload)) } },
            dismissButton = { TextButton(onClick = viewModel::consumeMessage) { Text(stringResource(R.string.cancel)) } },
        )
    }

    LaunchedEffect(finished) { if (finished) onDone() }

    // R5.3: см. TxnEntryScreen — снекбар «Операция удалена — Отменить».
    val undoMessage = stringResource(R.string.txn_deleted_undo_message)
    val undoLabel = stringResource(R.string.undo)
    LaunchedEffect(pendingUndo != null) {
        if (pendingUndo == null) return@LaunchedEffect
        val result = snackbarState.showSnackbar(undoMessage, undoLabel, duration = SnackbarDuration.Indefinite)
        if (result == SnackbarResult.ActionPerformed) viewModel.undoDelete()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.transfer_title)) },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (viewModel.isEditing) {
                        TextButton(onClick = viewModel::deleteEditing, enabled = pendingUndo == null) {
                            Text(stringResource(R.string.txn_entry_delete))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding().padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!state.loaded) {
                return@Column
            }
            if (state.accounts.size < 2) {
                Text(stringResource(R.string.transfer_need_two_accounts), style = MaterialTheme.typography.bodyMedium)
                return@Column
            }

            AccountDropdown(
                label = stringResource(R.string.transfer_from),
                selected = state.fromAccount,
                options = state.accounts,
                onSelect = viewModel::selectFrom,
            )
            OutlinedTextField(
                value = state.fromAmountText,
                onValueChange = viewModel::setFromAmount,
                isError = fromError,
                supportingText = if (fromError) { { Text(stringResource(R.string.amount_invalid)) } } else null,
                label = { Text("${stringResource(R.string.transfer_amount)}, ${state.fromAccount?.currency?.code?.code.orEmpty()}") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )

            AccountDropdown(
                label = stringResource(R.string.transfer_to),
                selected = state.toAccount,
                options = state.accounts,
                onSelect = viewModel::selectTo,
            )
            if (!state.sameCurrency) {
                OutlinedTextField(
                    value = state.toAmountText,
                    onValueChange = viewModel::setToAmount,
                    isError = toError,
                    supportingText = if (toError) { { Text(stringResource(R.string.amount_invalid)) } } else null,
                    label = { Text("${stringResource(R.string.transfer_received)}, ${state.toAccount?.currency?.code?.code.orEmpty()}") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = state.rateText,
                    onValueChange = viewModel::setRate,
                    label = { Text(stringResource(R.string.transfer_rate_manual)) },
                    isError = state.rateError,
                    supportingText = if (state.rateError) {
                        { Text(stringResource(R.string.transfer_error_amount_too_large)) }
                    } else {
                        null
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                state.derivedRateLabel?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
            }

            Row {
                Text(stringResource(R.string.txn_entry_date), Modifier.weight(1f))
                TextButton(onClick = { datePickerOpen = true }) { Text(com.corriente.app.ui.common.dayLabel(state.date)) }
            }
            OutlinedTextField(
                value = state.note,
                onValueChange = viewModel::setNote,
                label = { Text(stringResource(R.string.txn_entry_note)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = { viewModel.save() },
                enabled = state.canSave && !state.saving && pendingUndo == null,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.save)) }
        }
    }

    if (datePickerOpen) {
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = state.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { datePickerOpen = false },
            confirmButton = {
                TextButton(onClick = {
                    pickerState.selectedDateMillis?.let {
                        viewModel.setDate(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate())
                    }
                    datePickerOpen = false
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { datePickerOpen = false }) { Text(stringResource(R.string.cancel)) } },
        ) { DatePicker(state = pickerState) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountDropdown(
    label: String,
    selected: TransferAccount?,
    options: List<TransferAccount>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val archivedFmt = stringResource(R.string.entry_archived_suffix, "%s")
    fun optionLabel(a: TransferAccount): String {
        val base = "${a.name} · ${a.currency.code.code}"
        return if (a.isArchived) archivedFmt.format(base) else base
    }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected?.let(::optionLabel) ?: "",
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(optionLabel(option)) },
                    onClick = { onSelect(option.id); expanded = false },
                )
            }
        }
    }
}
