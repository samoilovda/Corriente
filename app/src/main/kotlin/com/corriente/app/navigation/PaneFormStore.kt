package com.corriente.app.navigation

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import com.corriente.app.ui.common.WritingViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Каждое открытие правой панели получает своё хранилище. Начатая запись может закончиться после закрытия панели. */
internal class PaneFormStore : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    fun close(model: WritingViewModel) {
        if (model.activeWrites.value == 0) {
            viewModelStore.clear()
        } else {
            model.viewModelScope.launch {
                model.activeWrites.first { it == 0 }
                viewModelStore.clear()
            }
        }
    }
}
