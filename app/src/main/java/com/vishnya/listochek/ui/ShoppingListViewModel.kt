package com.vishnya.listochek.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.ShoppingListRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

internal class ShoppingListViewModel(repository: ShoppingListRepository) : ViewModel() {
    // null сохраняется до первого ответа Room. Пустой список уже означает, что данных нет.
    val items: StateFlow<List<ShoppingItem>?> = repository.observeItems().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
    )
}
