package com.corriente.app.ui.common

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.corriente.app.R
import com.corriente.app.corrienteContainer
import com.corriente.data.repository.TxnRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull

data class CategoryEdit(
    val change: TxnRepository.EntryEdit,
    val savedAtMs: Long = System.currentTimeMillis(),
) {
    fun remainingMs(nowMs: Long): Long = undoRemainingMs(savedAtMs, nowMs, JustSaved.WINDOW_MS)
}

/** Принадлежит экрану, из которого открыли форму. */
class CategoryEditUndoViewModel(
    private val txns: TxnRepository,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : WritingViewModel() {
    private val _pending = MutableStateFlow<CategoryEdit?>(null)
    val pending = _pending.asStateFlow()

    fun offer(edit: CategoryEdit) {
        _pending.value = edit
    }

    fun finish(edit: CategoryEdit, undo: Boolean) {
        if (!_pending.compareAndSet(edit, null) || !undo) return
        if (edit.remainingMs(nowMs()) == 0L) {
            postMessage(R.string.txn_category_undo_unavailable)
            return
        }
        launchWrite(onError = { uiMessage(R.string.txn_category_undo_unavailable) }) {
            if (!txns.undoEntryEdit(edit.change)) postMessage(R.string.txn_category_undo_unavailable)
        }
    }

    internal suspend fun present(edit: CategoryEdit, show: suspend () -> SnackbarResult) {
        val remaining = edit.remainingMs(nowMs())
        val result = if (remaining > 0L) withTimeoutOrNull(remaining) { show() } else null
        finish(edit, undo = result == SnackbarResult.ActionPerformed)
    }
}

@Composable
fun categoryEditUndoViewModel(owner: ViewModelStoreOwner): CategoryEditUndoViewModel {
    val txns = corrienteContainer().txnRepository
    return viewModel(viewModelStoreOwner = owner, factory = viewModelFactory {
        initializer { CategoryEditUndoViewModel(txns) }
    })
}

@Composable
fun CategoryEditUndoEffect(host: SnackbarHostState, model: CategoryEditUndoViewModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val label = stringResource(R.string.undo)
    val text = stringResource(R.string.txn_category_saved_message)
    val message by model.messages.collectAsState()
    MessageSnackbarEffect(host, message, model::consumeMessage)

    LaunchedEffect(lifecycle, host, model, text, label) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            model.pending.collectLatest { edit ->
                if (edit == null) return@collectLatest
                model.present(edit) {
                    host.showSnackbar(text, label, duration = SnackbarDuration.Indefinite)
                }
            }
        }
    }
}
