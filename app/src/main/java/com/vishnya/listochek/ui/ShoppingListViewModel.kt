package com.vishnya.listochek.ui

import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vishnya.listochek.R
import com.vishnya.listochek.data.ItemWriteResult
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.cleanItemName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class ShoppingListViewModel(
    private val repository: ShoppingListRepository,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    val items: StateFlow<List<ShoppingItem>?> = repository.observeItems().stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )

    val draft: StateFlow<String> = savedState.getStateFlow(DRAFT, "")
    private var draftRevision = 0

    private val mutableEditor = MutableStateFlow<ShoppingItemEditorState?>(null)
    val editor = mutableEditor.asStateFlow()

    private val mutableNotice = MutableStateFlow<ShoppingListNotice?>(null)
    val notice = mutableNotice.asStateFlow()

    private val mutableMove = MutableStateFlow<ShoppingItemMove?>(null)
    val move = mutableMove.asStateFlow()

    fun changeDraft(text: String) {
        draftRevision++
        savedState[DRAFT] = text
    }

    fun addItem() {
        val name = cleanItemName(draft.value)
        if (name.isEmpty()) return
        // Освобождаем поле до ожидания Room, чтобы сразу принять следующий товар.
        changeDraft("")
        val submittedRevision = draftRevision
        write(onFailure = {
            if (submittedRevision == draftRevision) changeDraft(name)
        }) {
            val result = repository.addItem(name)
            if (result is ItemWriteResult.Duplicate) showDuplicate(result.item)
        }
    }

    fun openEditor(item: ShoppingItem) {
        mutableEditor.value = ShoppingItemEditorState(item)
    }

    fun closeEditor() {
        if (mutableEditor.value?.saving != true) mutableEditor.value = null
    }

    fun saveItem(name: String, quantity: String, unit: String, note: String) {
        val current = mutableEditor.value ?: return
        if (current.saving || cleanItemName(name).isEmpty()) return
        mutableEditor.value = current.copy(saving = true, duplicate = null, saveFailed = false)
        write(
            onFailure = { mutableEditor.value = current.copy(duplicate = null, saveFailed = true) },
            showFailure = false,
        ) {
            when (val result = repository.editItem(current.item.id, name, quantity, unit, note)) {
                is ItemWriteResult.Duplicate -> {
                    mutableEditor.value = current.copy(duplicate = result.item, saveFailed = false)
                }
                is ItemWriteResult.Saved, ItemWriteResult.Missing -> mutableEditor.value = null
            }
        }
    }

    fun clearEditorError() {
        val current = mutableEditor.value ?: return
        if (current.duplicate != null || current.saveFailed) {
            mutableEditor.value = current.copy(duplicate = null, saveFailed = false)
        }
    }

    fun deleteItem() {
        val current = mutableEditor.value ?: return
        if (current.saving) return
        mutableEditor.value = current.copy(saving = true, duplicate = null, saveFailed = false)
        write(onFailure = { mutableEditor.value = current.copy(saveFailed = true) }, showFailure = false) {
            val deleted = repository.deleteItem(current.item.id)
            mutableEditor.value = null
            if (deleted != null) {
                mutableNotice.value = ShoppingListNotice(R.string.item_deleted, R.string.undo) {
                    write {
                        val result = repository.restoreItem(deleted)
                        if (result is ItemWriteResult.Duplicate) {
                            showDuplicate(result.item, restoring = true)
                        }
                    }
                }
            }
        }
    }

    fun togglePurchased(item: ShoppingItem) {
        write { repository.setPurchased(item.id, !item.isPurchased) }
    }

    fun restorePurchasedFromEditor() {
        val current = mutableEditor.value ?: return
        if (current.saving) return
        mutableEditor.value = current.copy(saving = true)
        write(onFailure = { mutableEditor.value = current.copy(saveFailed = true) }, showFailure = false) {
            repository.setPurchased(current.item.id, false)
            mutableEditor.value = null
        }
    }

    fun moveItem(item: ShoppingItem, targetId: String) {
        if (mutableMove.value != null || item.id == targetId) return
        mutableMove.value = ShoppingItemMove(item.id, targetId, item.sortKey)
        write {
            try {
                if (repository.moveItem(item.id, targetId)) {
                    // Сохраняем видимый порядок, пока Room публикует результат транзакции.
                    withTimeoutOrNull(2_000) {
                        items.first { rows ->
                            rows?.firstOrNull { it.id == item.id && !it.isPurchased }?.sortKey != item.sortKey
                        }
                    }
                }
            } finally {
                mutableMove.value = null
            }
        }
    }

    fun finishNotice(notice: ShoppingListNotice, runAction: Boolean) {
        if (mutableNotice.value !== notice) return
        mutableNotice.value = null
        if (runAction) notice.action?.invoke()
    }

    private fun showDuplicate(item: ShoppingItem, restoring: Boolean = false) {
        val message = when {
            restoring -> R.string.restore_duplicate
            item.isPurchased -> R.string.duplicate_purchased
            else -> R.string.duplicate_active
        }
        mutableNotice.value = ShoppingListNotice(message, R.string.show_item, item.displayName) {
            items.value?.firstOrNull { it.id == item.id }?.let(::openEditor)
        }
    }

    private fun write(
        onFailure: () -> Unit = {},
        showFailure: Boolean = true,
        operation: suspend () -> Unit,
    ) {
        viewModelScope.launch {
            try {
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e("ShoppingList", "Could not save shopping list change", error)
                onFailure()
                if (showFailure) {
                    mutableNotice.value = ShoppingListNotice(R.string.save_error)
                }
            }
        }
    }

    private companion object {
        const val DRAFT = "draft"
    }
}

internal data class ShoppingItemEditorState(
    val item: ShoppingItem,
    val duplicate: ShoppingItem? = null,
    val saving: Boolean = false,
    val saveFailed: Boolean = false,
)

internal data class ShoppingItemMove(val id: String, val targetId: String, val originalSortKey: Long)

internal class ShoppingListNotice(
    @field:StringRes val message: Int,
    @field:StringRes val actionLabel: Int? = null,
    val itemName: String? = null,
    val action: (() -> Unit)? = null,
)
