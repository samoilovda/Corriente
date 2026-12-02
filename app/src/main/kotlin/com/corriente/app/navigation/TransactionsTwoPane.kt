package com.corriente.app.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.ui.platform.LocalContext
import com.corriente.app.UiPrefs
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.corriente.app.R
import com.corriente.app.corrienteContainer
import com.corriente.app.ui.common.EmptyState
import com.corriente.app.ui.common.categoryEditUndoViewModel
import com.corriente.app.ui.transactions.TransactionsScreen
import com.corriente.app.ui.transfer.TransferEntryScreen
import com.corriente.app.ui.transfer.TransferEntryViewModel
import com.corriente.app.ui.txnentry.EntryKind
import com.corriente.app.ui.txnentry.TxnEntryScreen
import com.corriente.app.ui.txnentry.TxnEntryViewModel

/** Каждый экземпляр обозначает отдельное открытие правой панели. */
private sealed interface Detail {
    class Entry(
        val kind: EntryKind = EntryKind.EXPENSE,
        val editingId: String? = null,
        val repeatId: String? = null,
        val categoryId: String? = null,
        val accountId: String? = null,
    ) : Detail

    class Transfer(val editingId: String? = null) : Detail
}

/**
 * UI-3.3: «Операции» на широком экране — слева список, справа ввод/правка выбранной операции
 * (list-detail вручную, без новых зависимостей). Закрытие формы возвращает правой панели подсказку.
 */
@Composable
fun TransactionsTwoPane(
    onCreateAccount: () -> Unit,
    onOpenBudgets: () -> Unit = {},
    onOpenRecurring: () -> Unit = {},
    onOpenBackup: () -> Unit = {},
) {
    var detail by remember { mutableStateOf<Detail?>(null) }

    Row(Modifier.fillMaxSize()) {
        Box(Modifier.width(420.dp).fillMaxHeight()) {
            TransactionsScreen(
                onAddExpense = { detail = Detail.Entry(EntryKind.EXPENSE) },
                onAddIncome = { detail = Detail.Entry(EntryKind.INCOME) },
                onAddTransfer = { detail = Detail.Transfer() },
                onEditTransaction = { id -> detail = Detail.Entry(editingId = id) },
                onEditTransfer = { id -> detail = Detail.Transfer(editingId = id) },
                onRepeatTransaction = { id, kind -> detail = Detail.Entry(kind, repeatId = id) },
                onAddInCategory = { kind, categoryId, accountId ->
                    detail = Detail.Entry(kind, categoryId = categoryId, accountId = accountId)
                },
                onOpenBudgets = onOpenBudgets,
                onOpenRecurring = onOpenRecurring,
                onCreateAccount = onCreateAccount,
                onOpenBackup = onOpenBackup,
            )
        }
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
            val current = detail
            key(current) {
                val onDone: () -> Unit = { if (detail === current) detail = null }
                when (current) {
                    null -> EmptyState(
                        icon = Icons.Outlined.ReceiptLong,
                        title = stringResource(R.string.txn_pane_empty_title),
                        body = stringResource(R.string.txn_pane_empty_body),
                    )
                    is Detail.Entry -> EntryPane(current, onDone, onCreateAccount)
                    is Detail.Transfer -> TransferPane(current, onDone)
                }
            }
        }
    }
}

@Composable
private fun EntryPane(entry: Detail.Entry, onDone: () -> Unit, onCreateAccount: () -> Unit) {
    val undo = categoryEditUndoViewModel(checkNotNull(LocalViewModelStoreOwner.current))
    val owner = remember { PaneFormStore() }
    // У формы в панели состояние живёт столько же, сколько и её собственное хранилище.
    val draft = remember { SavedStateHandle() }
    val model: TxnEntryViewModel = viewModel(
        viewModelStoreOwner = owner,
        factory = with(corrienteContainer()) {
            TxnEntryViewModel.factory(
                txnRepository, accountRepository, categoryRepository, currencyRepository,
                entry.editingId, entry.kind, entry.categoryId, entry.accountId, entry.repeatId,
                pinnedEntries = UiPrefs.pinnedEntries(LocalContext.current),
                favouriteCategories = UiPrefs.favouriteCategories(LocalContext.current),
                lastAccount = UiPrefs.lastAccount(LocalContext.current),
                categoryUndo = undo,
                savedStateHandle = draft,
            )
        },
    )
    DisposableEffect(owner) { onDispose { owner.close(model) } }
    TxnEntryScreen(
        onDone = onDone,
        onCreateAccount = onCreateAccount,
        viewModel = model,
    )
}

@Composable
private fun TransferPane(transfer: Detail.Transfer, onDone: () -> Unit) {
    val owner = remember { PaneFormStore() }
    val model: TransferEntryViewModel = viewModel(
        viewModelStoreOwner = owner,
        factory = with(corrienteContainer()) {
            TransferEntryViewModel.factory(txnRepository, accountRepository, currencyRepository, transfer.editingId)
        },
    )
    DisposableEffect(owner) { onDispose { owner.close(model) } }
    TransferEntryScreen(onDone = onDone, viewModel = model)
}
