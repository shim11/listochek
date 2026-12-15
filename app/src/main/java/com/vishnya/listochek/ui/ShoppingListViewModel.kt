package com.vishnya.listochek.ui

import android.util.Log
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vishnya.listochek.R
import com.vishnya.listochek.data.CatalogDeletion
import com.vishnya.listochek.data.DeletedShoppingItem
import com.vishnya.listochek.data.ItemWriteResult
import com.vishnya.listochek.data.NewSheetResult
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.PurchaseGroupResult
import com.vishnya.listochek.data.catalog.AliasProblem
import com.vishnya.listochek.data.input.AdditionMode
import com.vishnya.listochek.data.input.PurchaseChoice
import com.vishnya.listochek.data.input.DuplicateDecision
import com.vishnya.listochek.data.input.PossibleDuplicate
import com.vishnya.listochek.data.input.possiblePurchaseDuplicates
import com.vishnya.listochek.data.input.PurchaseDraftRow
import com.vishnya.listochek.data.input.PurchaseMatcher
import com.vishnya.listochek.data.input.SpeechDraft
import com.vishnya.listochek.data.input.NoteReview
import com.vishnya.listochek.data.input.VoiceRecognition
import com.vishnya.listochek.data.input.recognize
import com.vishnya.listochek.data.local.VoiceCorrection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.vishnya.listochek.data.input.requiresPreview
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.catalog.ProductSuggestion
import com.vishnya.listochek.data.cleanItemName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@OptIn(ExperimentalCoroutinesApi::class)
internal class ShoppingListViewModel(
    private val repository: ShoppingListRepository,
    private val savedState: SavedStateHandle,
    private val diagnostics: DiagnosticLog? = null,
) : ViewModel() {
    val items: StateFlow<List<ShoppingItem>?> = repository.observeItems().stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )

    val draft: StateFlow<String> = savedState.getStateFlow(DRAFT, "")
    private var draftRevision = 0
    private val submitting = Mutex()
    private var waitingSpeech: SpeechDraft? = null
    private val mutablePreview = MutableStateFlow<PurchasePreview?>(null)
    val purchasePreview = mutablePreview.asStateFlow()
    val voiceCorrections = repository.observeVoiceCorrections()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun deleteVoiceCorrection(entry: VoiceCorrection) {
        write { repository.deleteVoiceCorrection(entry) }
    }

    val catalog = repository.observeCatalog().stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val suggestions = combine(draft, catalog, items, ::SuggestionQuery)
        .mapLatest { (text, catalog, items) ->
            SuggestionBatch(text, catalog?.suggest(text, items.orEmpty(), System.currentTimeMillis()).orEmpty())
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, SuggestionBatch("", emptyList()))

    private val mutableEditor = MutableStateFlow<ShoppingItemEditorState?>(null)
    val editor = mutableEditor.asStateFlow()

    private val mutableNotice = MutableStateFlow<ShoppingListNotice?>(null)
    val notice = mutableNotice.asStateFlow()

    private val mutableListActionBusy = MutableStateFlow(false)
    val listActionBusy = mutableListActionBusy.asStateFlow()
    private val mutableNewSheetConfirmation = MutableStateFlow<Int?>(null)
    val newSheetConfirmation = mutableNewSheetConfirmation.asStateFlow()

    private val mutableMove = MutableStateFlow<ShoppingItemMove?>(null)
    val move = mutableMove.asStateFlow()
    private val mutableReveal = MutableStateFlow<ShoppingItemReveal?>(null)
    val reveal = mutableReveal.asStateFlow()

    fun changeDraft(text: String) {
        draftRevision++
        savedState[DRAFT] = text
    }

    fun addItem(suggestion: ProductSuggestion? = null, mode: AdditionMode = AdditionMode.Hybrid) {
        if (mutablePreview.value != null) return
        if (suggestion != null && (suggestions.value.text != draft.value || suggestions.value.products.none {
                it.productId == suggestion.productId && it.label == suggestion.label
            })) return
        val originalText = draft.value
        if (cleanItemName(originalText).isEmpty()) return
        changeDraft("")
        val revision = draftRevision
        val source = SubmittedText(originalText, revision)
        write(onFailure = { restoreDraft(source) }) {
            submitting.withLock {
                if (suggestion != null) {
                    val row = PurchaseDraftRow(suggestion.label, suggestion.label, productId = suggestion.productId)
                    val preview = PurchasePreview(originalText, listOf(row), source, suggestion = true)
                        .withPotentialDuplicates(items.first { it != null }.orEmpty())
                    if (preview.potential.isNotEmpty()) {
                        mutablePreview.value = preview
                        restoreDraft(source)
                    } else savePurchases(preview)
                } else {
                    analyze(originalText, mode, false, source)
                }
            }
        }
    }

    fun acceptSpeech(draft: SpeechDraft) {
        write {
            submitting.withLock {
                if (mutablePreview.value == null) {
                    analyze(draft.text, draft.options.addition, draft.review, null, draft)
                } else {
                    waitingSpeech = draft
                }
            }
        }
    }

    private suspend fun analyze(
        text: String, mode: AdditionMode, voiceReview: Boolean, source: SubmittedText?, speech: SpeechDraft? = null,
    ) {
        val currentCatalog = catalog.first { it != null } ?: return
        val currentItems = items.first { it != null }.orEmpty()
        val corrections = if (speech != null) repository.observeVoiceCorrections().first() else emptyList()
        val analyzed = withContext(Dispatchers.Default) {
            val logging = diagnostics?.enabled == true
            val started = if (logging) SystemClock.elapsedRealtime() else 0L
            if (logging) diagnostics.record("parser input=$text")
            val trace = if (logging) diagnostics?.let { logger -> { message: String -> logger.record("parser $message") } }
                else null
            val context = currentCoroutineContext()
            val matcher = PurchaseMatcher(currentCatalog, "ru-RU", speech?.options?.language, corrections,
                currentItems.filterNot { it.isPurchased }.mapNotNull { it.productId }.toSet(), trace,
                checkCancelled = context::ensureActive)
            val result = if (speech == null) VoiceRecognition(
                matcher.analyze(text) { fragment, reason -> trace?.invoke("ignored=$fragment reason=$reason") }, text,
            ) else matcher.recognize(speech, trace)
            if (logging) {
                diagnostics.record("parser durationMs=${SystemClock.elapsedRealtime() - started} positions=" +
                    result.rows.joinToString(" | ") { row ->
                        "${row.name} ${row.quantity} ${row.unit} ${row.note} review=${row.needsReview}" +
                            if (row.needsReview) " original=${row.original}" else ""
                    })
            }
            result
        }
        val rows = analyzed.rows
        if (rows.isEmpty()) {
            mutableNotice.value = ShoppingListNotice(R.string.input_empty)
            source?.let(::restoreDraft)
            return
        }
        val preview = PurchasePreview(text, rows, source, recognition = analyzed.takeIf { it.originalRows != null })
            .withPotentialDuplicates(currentItems)
        if (preview.potential.isNotEmpty() || preview.recognition != null || mode.requiresPreview(rows, voiceReview)) {
            if (diagnostics?.enabled == true) diagnostics.record("parser preview mode=$mode dictation=$voiceReview " +
                "unresolved=${rows.count { !it.valid }} alternative=${preview.recognition != null} duplicates=${preview.potential.size}")
            if (mutablePreview.value == null) mutablePreview.value = preview
            source?.let(::restoreDraft)
        } else {
            savePurchases(preview)
        }
    }

    fun cancelPurchases() {
        val preview = mutablePreview.value ?: return
        if (!preview.saving) {
            mutablePreview.value = null
            processWaitingSpeech()
        }
    }

    fun editPurchaseName(index: Int, name: String) {
        val current = catalog.value ?: return
        editPurchase(index) { row -> PurchaseMatcher(current, "ru-RU").editName(row, name) }
    }

    fun editPurchaseQuantity(index: Int, quantity: String) {
        editPurchase(index) { row -> row.copy(quantity = quantity) }
    }

    fun editPurchaseUnit(index: Int, unit: String) {
        editPurchase(index) { row -> row.copy(unit = unit) }
    }

    fun editPurchaseNote(index: Int, value: String) {
        editPurchase(index) { row -> row.copy(note = value) }
    }

    fun rememberVoiceCorrection(index: Int, remember: Boolean) {
        editPurchase(index) { row -> row.copy(rememberVoice = remember) }
    }

    fun acceptPurchaseReview(index: Int) {
        editPurchase(index) { row -> row.copy(needsReview = false) }
    }

    fun useSpeechTranscript(useOriginal: Boolean) {
        val preview = mutablePreview.value ?: return
        val recognition = preview.recognition ?: return
        if (preview.saving || useOriginal == preview.usingOriginal) return
        mutablePreview.value = preview.copy(
            rows = if (useOriginal) requireNotNull(recognition.originalRows) else recognition.rows,
            usingOriginal = useOriginal, decisions = emptyMap(), noteConflicts = emptyMap(),
            reviewedNotes = emptyMap(), error = null, conflictName = null,
        ).withPotentialDuplicates(items.value.orEmpty())
    }

    fun approvePurchaseNote(index: Int) {
        val preview = mutablePreview.value ?: return
        val note = preview.noteConflicts[index] ?: return
        if (!preview.saving) mutablePreview.value = preview.copy(
            noteConflicts = preview.noteConflicts - index, reviewedNotes = preview.reviewedNotes + (index to note),
        )
    }

    fun selectPurchase(index: Int, choice: PurchaseChoice) {
        editPurchase(index) { row -> row.choose(choice) }
    }

    fun selectOwnPurchase(index: Int) {
        editPurchase(index) { row -> row.chooseOwnName() }
    }

    fun includePurchase(index: Int, included: Boolean) {
        editPurchase(index) { row -> row.copy(included = included) }
    }

    fun rememberPurchaseAlias(index: Int, remember: Boolean) {
        editPurchase(index) { row -> row.copy(rememberAlias = remember) }
    }

    fun decidePurchaseDuplicate(index: Int, decision: DuplicateDecision) {
        val preview = mutablePreview.value ?: return
        if (preview.saving || preview.potential[index].isNullOrEmpty()) return
        if (decision is DuplicateDecision.Merge && decision.target !in preview.availableTargets(index)) return
        mutablePreview.value = preview.copy(decisions = preview.decisions + (index to decision))
    }

    private fun editPurchase(index: Int, update: (PurchaseDraftRow) -> PurchaseDraftRow) {
        val preview = mutablePreview.value ?: return
        if (preview.saving || index !in preview.rows.indices) return
        val rows = preview.rows.toMutableList()
        rows[index] = update(rows[index])
        mutablePreview.value = preview.copy(rows = rows, decisions = preview.decisions - index,
            noteConflicts = emptyMap(), reviewedNotes = emptyMap(), error = null, conflictName = null).withPotentialDuplicates(items.value.orEmpty())
    }

    fun confirmPurchases() {
        val preview = mutablePreview.value ?: return
        if (!preview.canConfirm) return
        mutablePreview.value = preview.copy(saving = true, error = null, conflictName = null)
        write(showFailure = false, onFailure = {
            mutablePreview.value = preview.copy(error = R.string.save_error)
        }) {
            submitting.withLock { savePurchases(preview) }
        }
    }

    private suspend fun savePurchases(preview: PurchasePreview) {
        val selected = preview.rows.filter(PurchaseDraftRow::included)
        val result = try {
            repository.addPurchases(preview.additions(), keepSuggestionLabel = preview.suggestion)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e("ShoppingList", "Could not save purchases", error)
            preview.source?.let(::restoreDraft)
            mutablePreview.value = preview.copy(saving = false, error = R.string.save_error)
            return
        }
        when (result) {
            is PurchaseGroupResult.DuplicateReview -> {
                preview.source?.let(::restoreDraft)
                mutablePreview.value = preview.copy(
                    saving = false, potential = result.candidates, decisions = emptyMap(),
                    error = R.string.input_duplicates_changed,
                )
            }
            is PurchaseGroupResult.NoteConflict -> {
                preview.source?.let(::restoreDraft)
                mutablePreview.value = preview.copy(saving = false,
                    noteConflicts = preview.noteConflicts + (result.index to result.note))
                if (diagnostics?.enabled == true) diagnostics.record("parser preview reason=conflicting notes")
            }
            is PurchaseGroupResult.Conflict -> {
                preview.source?.let(::restoreDraft)
                val message = when (result.aliasProblem) {
                    AliasProblem.CONFLICT -> R.string.input_alias_conflict
                    AliasProblem.DUPLICATE -> R.string.input_alias_duplicate
                    null -> R.string.input_catalog_changed
                }
                mutablePreview.value = preview.copy(saving = false, error = message, conflictName = result.name)
            }
            is PurchaseGroupResult.Saved -> {
                val previous = mutablePreview.value
                if (previous?.source === preview.source && previous?.original == preview.original) {
                    mutablePreview.value = null
                    if (preview.source != null && draft.value == preview.source.text) changeDraft("")
                    processWaitingSpeech()
                }
                val saved = result.items
                val wasPurchased = result.changes.any { it.before?.isPurchased == true }
                val highlight = if (preview.source == null || selected.size > 1) saved.map { it.id }.toSet()
                    else result.changes.filter { it.before != null }.map { it.after.id }.toSet()
                mutableReveal.value = ShoppingItemReveal(
                    saved.first().id, wasPurchased = wasPurchased, rows = saved, highlightIds = highlight,
                )
                if (result.showUndo || selected.size > 1) {
                    mutableNotice.value = ShoppingListNotice(
                        R.string.input_saved, R.string.undo, restoredCount = result.added, skippedCount = result.updated,
                    ) {
                        write {
                            val undo = repository.undoPurchases(result)
                            if (undo.listConflicts > 0 || undo.catalogConflicts > 0) {
                                mutableNotice.value = ShoppingListNotice(
                                    R.string.input_undo_conflicts,
                                    restoredCount = undo.listConflicts, skippedCount = undo.catalogConflicts,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun processWaitingSpeech() {
        val next = waitingSpeech ?: return
        waitingSpeech = null
        acceptSpeech(next)
    }

    private fun restoreDraft(source: SubmittedText) {
        if (source.revision == draftRevision) changeDraft(source.text)
    }

    fun finishReveal(reveal: ShoppingItemReveal) {
        if (mutableReveal.value === reveal) mutableReveal.value = null
    }

    fun openEditor(item: ShoppingItem) {
        mutableEditor.value = ShoppingItemEditorState(item)
    }

    fun closeEditor() {
        if (mutableEditor.value?.saving != true) mutableEditor.value = null
    }

    fun saveItem(name: String, quantity: String, unit: String, note: String, edits: CatalogEdits) {
        val current = mutableEditor.value ?: return
        if (current.saving || cleanItemName(name).isEmpty()) return
        mutableEditor.value = current.copy(saving = true, duplicate = null, saveFailed = false, invalidAlias = null)
        write(
            onFailure = { mutableEditor.value = current.copy(duplicate = null, saveFailed = true, invalidAlias = null) },
            showFailure = false,
        ) {
            when (val result = repository.editItem(current.item.id, name, quantity, unit, note, edits)) {
                is ItemWriteResult.Duplicate -> {
                    mutableEditor.value = current.copy(duplicate = result.item, saveFailed = false)
                }
                is ItemWriteResult.InvalidAlias -> mutableEditor.value = current.copy(invalidAlias = result)
                is ItemWriteResult.Saved, ItemWriteResult.Missing -> mutableEditor.value = null
                is ItemWriteResult.Repeated -> error("Неожиданный результат редактирования")
            }
        }
    }

    fun clearEditorError() {
        val current = mutableEditor.value ?: return
        if (current.duplicate != null || current.saveFailed || current.invalidAlias != null || current.catalogDeleteFailed) {
            mutableEditor.value = current.copy(
                duplicate = null, saveFailed = false, invalidAlias = null, catalogDeleteFailed = false,
            )
        }
    }

    fun requestCatalogDeletion() {
        val current = mutableEditor.value ?: return
        val productId = current.item.productId ?: return
        if (current.saving || catalog.value?.isUserProduct(productId) != true) return
        mutableEditor.value = current.copy(saving = true, catalogDeleteFailed = false)
        write(onFailure = { mutableEditor.value = current.copy(catalogDeleteFailed = true) }, showFailure = false) {
            val deletion = repository.catalogDeletion(productId)
            mutableEditor.value = current.copy(catalogDeletion = deletion, catalogDeleteFailed = deletion == null)
        }
    }

    fun cancelCatalogDeletion() {
        val current = mutableEditor.value ?: return
        mutableEditor.value = current.copy(catalogDeletion = null)
    }

    fun confirmCatalogDeletion() {
        val current = mutableEditor.value ?: return
        val deletion = current.catalogDeletion ?: return
        val editing = current.copy(catalogDeletion = null)
        mutableEditor.value = editing.copy(saving = true)
        write(
            onFailure = { mutableEditor.value = editing.copy(catalogDeleteFailed = true) },
            showFailure = false,
        ) {
            if (repository.deleteCatalogProduct(deletion.productId)) {
                mutableEditor.value = null
            } else {
                mutableEditor.value = editing.copy(catalogDeleteFailed = true)
            }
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
                            showRestoreDuplicate(result.item)
                        } else if (result == ItemWriteResult.Missing) {
                            mutableNotice.value = ShoppingListNotice(R.string.restore_unavailable)
                        }
                    }
                }
            }
        }
    }

    fun clearPurchased() {
        writeListAction {
            showGroupUndo(R.string.purchased_cleared, repository.clearPurchased())
        }
    }

    fun startNewSheet() {
        val confirmedActiveCount = mutableNewSheetConfirmation.value
        mutableNewSheetConfirmation.value = null
        writeListAction {
            when (val result = repository.startNewSheet(confirmedActiveCount)) {
                is NewSheetResult.ConfirmationRequired -> mutableNewSheetConfirmation.value = result.activeCount
                is NewSheetResult.Cleared -> showGroupUndo(R.string.new_sheet, result.deleted)
            }
        }
    }

    fun cancelNewSheet() {
        mutableNewSheetConfirmation.value = null
    }

    private fun writeListAction(operation: suspend () -> Unit) {
        if (mutableListActionBusy.value) return
        mutableListActionBusy.value = true
        write {
            try {
                operation()
            } finally {
                mutableListActionBusy.value = false
            }
        }
    }

    private fun showGroupUndo(@StringRes message: Int, deleted: List<DeletedShoppingItem>) {
        if (deleted.isEmpty()) return
        mutableNotice.value = ShoppingListNotice(message, R.string.undo) {
            write {
                val result = repository.restoreItems(deleted)
                if (result.restoredCount < deleted.size) {
                    mutableNotice.value = ShoppingListNotice(
                        R.string.restore_group_result,
                        restoredCount = result.restoredCount,
                        skippedCount = deleted.size - result.restoredCount,
                    )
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

    private fun showRestoreDuplicate(item: ShoppingItem) {
        mutableNotice.value = ShoppingListNotice(R.string.restore_duplicate, R.string.show_item, item.displayName) {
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
    val invalidAlias: ItemWriteResult.InvalidAlias? = null,
    val catalogDeletion: CatalogDeletion? = null,
    val catalogDeleteFailed: Boolean = false,
)

private data class SuggestionQuery(
    val text: String,
    val catalog: CatalogSnapshot?,
    val items: List<ShoppingItem>?,
)

internal data class SuggestionBatch(val text: String, val products: List<ProductSuggestion>)

internal data class SubmittedText(val text: String, val revision: Int)

internal data class PurchasePreview(
    val original: String,
    val rows: List<PurchaseDraftRow>,
    val source: SubmittedText?,
    val saving: Boolean = false,
    @field:StringRes val error: Int? = null,
    val conflictName: String? = null,
    val suggestion: Boolean = false,
    val potential: Map<Int, List<PossibleDuplicate>> = emptyMap(),
    val decisions: Map<Int, DuplicateDecision> = emptyMap(),
    val noteConflicts: Map<Int, NoteReview> = emptyMap(),
    val reviewedNotes: Map<Int, NoteReview> = emptyMap(),
    val recognition: VoiceRecognition? = null,
    val usingOriginal: Boolean = false,
) {
    val count get() = rows.count(PurchaseDraftRow::included)
    val canConfirm get() = !saving && count > 0 && noteConflicts.isEmpty() && rows.all { !it.included || it.valid } &&
        potential.keys.all { index ->
            when (val decision = decisions[index]) {
                null -> false
                DuplicateDecision.Separate -> true
                is DuplicateDecision.Merge -> decision.target in availableTargets(index)
            }
        }

    fun additions() = rows.mapIndexedNotNull { index, row ->
        if (row.included && row.valid) row.toAddition()
            .copy(previewIndex = index, duplicateDecision = decisions[index], reviewedNote = reviewedNotes[index]) else null
    }

    fun availableTargets(index: Int) = potential[index].orEmpty().filter { candidate ->
        decisions.none { (otherIndex, decision) ->
            otherIndex != index && decision is DuplicateDecision.Merge &&
                (decision.target == candidate || candidate.draftIndex == otherIndex)
        }
    }

    fun withPotentialDuplicates(items: List<ShoppingItem>): PurchasePreview {
        val choices = possiblePurchaseDuplicates(additions(), items)
        return copy(potential = choices, decisions = decisions.filter { (index, decision) ->
            index in choices && (decision !is DuplicateDecision.Merge || decision.target in choices[index].orEmpty())
        })
    }
}

internal class ShoppingItemReveal(
    val id: String,
    repeated: Boolean = false,
    val wasPurchased: Boolean = false,
    val rows: List<ShoppingItem> = emptyList(),
    val highlightIds: Set<String> = if (repeated) setOf(id) else emptySet(),
)

internal data class ShoppingItemMove(val id: String, val targetId: String, val originalSortKey: Long)

internal class ShoppingListNotice(
    @field:StringRes val message: Int,
    @field:StringRes val actionLabel: Int? = null,
    val itemName: String? = null,
    val restoredCount: Int? = null,
    val skippedCount: Int = 0,
    val action: (() -> Unit)? = null,
)
