package com.vishnya.listochek.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.vishnya.listochek.R
import com.vishnya.listochek.data.IngredientDraft
import com.vishnya.listochek.data.ProductSetSaveResult
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.catalog.ProductSuggestion
import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.input.SpeechState
import com.vishnya.listochek.data.input.VoiceOptions
import com.vishnya.listochek.data.input.normalizeQuantity
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.local.ProductSetTemplate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

@Composable
internal fun ProductSetsScreen(
    sets: List<ProductSetTemplate>, model: ShoppingListViewModel, close: () -> Unit,
) {
    BackHandler(onBack = close)
    val pending by model.setNotice.collectAsStateWithLifecycle(false)
    var notice by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    LaunchedEffect(pending, visible, resumed) {
        if (pending && visible && resumed) {
            withFrameNanos { }
            if (visible && resumed && model.consumeSetNotice()) notice = true
        }
    }
    var deleting by remember { mutableStateOf<ProductSetTemplate?>(null) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.product_sets), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(vertical = 10.dp))
                TextButton(onClick = close) { Text(stringResource(R.string.done_appearance)) }
            }
            if (pending || notice) Text(stringResource(R.string.set_import_notice), Modifier.padding(vertical = 8.dp)
                .onGloballyPositioned { visible = !it.boundsInWindow().isEmpty },
                color = MaterialTheme.colorScheme.primary)
            Button(onClick = { model.openProductSetEditor() }) { Text(stringResource(R.string.set_create)) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                if (sets.isEmpty()) item {
                    Text(stringResource(R.string.set_empty), Modifier.padding(vertical = 16.dp))
                }
                items(sets, key = { it.set.id }) { template ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable { model.showProductSet(template) }.padding(vertical = 12.dp)) {
                            Text(template.set.name, style = MaterialTheme.typography.titleMedium)
                            Text(pluralStringResource(R.plurals.set_ingredient_count, template.items.size, template.items.size),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { model.openProductSetEditor(template) }) {
                            ShoppingListIcon(ListIcon.Edit, stringResource(R.string.edit_named_item, template.set.name))
                        }
                        IconButton(onClick = { deleting = template }) {
                            ShoppingListIcon(ListIcon.Delete, stringResource(R.string.set_delete_named, template.set.name))
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
    deleting?.let { template ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.set_delete_named, template.set.name)) },
            text = { Text(stringResource(R.string.set_delete_message)) },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = { model.deleteProductSet(template); deleting = null }) {
                    Text(stringResource(R.string.delete_confirm))
                }
            },
        )
    }
}

@Composable
internal fun ProductSetEditorScreen(
    state: ProductSetEditorState, catalog: CatalogSnapshot?, model: ShoppingListViewModel,
    speech: SpeechState, voiceOptions: VoiceOptions?, microphone: (VoiceOptions, Boolean) -> Unit,
    interruptVoice: () -> Unit, openAppSettings: () -> Unit,
) {
    val draft = state.draft
    var ingredientInput by rememberSaveable { mutableStateOf("") }
    var aliasInput by rememberSaveable { mutableStateOf("") }
    var aliasError by rememberSaveable { mutableStateOf(false) }
    var confirmExit by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var ingredientError by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf(emptyList<ProductSuggestion>()) }
    val list = rememberLazyListState()
    var dragging by remember { mutableStateOf<String?>(null) }
    var dragPosition by remember { mutableFloatStateOf(0f) }
    val dragTarget by remember(list, draft.ingredients) {
        derivedStateOf {
            if (dragging == null) null else list.layoutInfo.visibleItemsInfo
                .filter { info -> draft.ingredients.any { it.id == info.key } }
                .minByOrNull { abs(dragPosition - it.offset - it.size / 2f) }?.key as? String
        }
    }
    val latestTarget by rememberUpdatedState(dragTarget)
    val edge = with(LocalDensity.current) { 44.dp.toPx() }
    val speed = with(LocalDensity.current) { 390.dp.toPx() }
    val ready = !state.saving && !speech.active && state.duplicate == null
    val canSave = ready && cleanItemName(draft.name).isNotBlank() && draft.ingredients.isNotEmpty()
    val size = LocalAppearance.current.size

    LaunchedEffect(dragging, edge, speed) {
        if (dragging == null) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (dragging != null) {
            val frame = withFrameNanos { it }
            val layout = list.layoutInfo
            val step = ((frame - last) / 1_000_000_000f).coerceAtMost(0.05f) * speed
            last = frame
            val bottom = (1f - (layout.viewportEndOffset - dragPosition) / edge).coerceIn(0f, 1f)
            val top = (1f - (dragPosition - layout.viewportStartOffset) / edge).coerceIn(0f, 1f)
            if (top != bottom) list.scrollBy(step * (bottom - top))
        }
    }

    LaunchedEffect(ingredientInput, catalog) {
        suggestions = emptyList()
        if (ingredientInput.isNotBlank() && catalog != null) {
            suggestions = withContext(Dispatchers.Default) {
                catalog.suggest(ingredientInput, emptyList(), System.currentTimeMillis())
            }
        }
    }
    fun addIngredient(suggestion: ProductSuggestion? = null) {
        if (ready && cleanItemName(ingredientInput).isNotEmpty()) {
            model.addSetIngredient(ingredientInput, suggestion)
            ingredientInput = ""
        }
    }
    fun addAlias(): Boolean {
        val name = cleanItemName(aliasInput)
        if (name.isEmpty()) return true
        val key = itemNameKey(name)
        aliasError = key == itemNameKey(draft.name) || draft.aliases.any { itemNameKey(it) == key }
        if (aliasError) return false
        model.editProductSet { it.copy(aliases = it.aliases + name) }
        aliasInput = ""
        return true
    }
    fun save() {
        if (canSave && addAlias()) {
            confirmExit = false
            model.saveProductSet()
        }
    }
    fun close() {
        if (state.saving) return
        interruptVoice()
        if (draft != state.original || aliasInput.isNotBlank() || ingredientInput.isNotBlank()) confirmExit = true
        else model.closeProductSetEditor()
    }
    fun move(id: String, target: String) {
        model.editProductSet {
            val from = it.ingredients.indexOfFirst { ingredient -> ingredient.id == id }
            val to = it.ingredients.indexOfFirst { ingredient -> ingredient.id == target }
            if (from < 0 || to < 0 || from == to) it else it.copy(
                ingredients = it.ingredients.toMutableList().apply { add(to, removeAt(from)) },
            )
        }
    }
    val latestMove by rememberUpdatedState(::move)
    BackHandler(onBack = ::close)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(), state = list,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item("name") {
                    Text(stringResource(if (draft.id == null) R.string.set_create else R.string.set_edit),
                        style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(vertical = 8.dp))
                    OutlinedTextField(
                        draft.name, { name -> model.editProductSet { it.copy(name = name) } },
                        label = { Text(stringResource(R.string.set_name)) }, enabled = ready,
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                item("input") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            ingredientInput, { ingredientInput = it }, Modifier.weight(1f),
                            label = { Text(stringResource(R.string.set_add_ingredient)) }, singleLine = true, enabled = ready,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { addIngredient() }),
                            trailingIcon = {
                                IconButton(onClick = { addIngredient() }, enabled = ready && ingredientInput.isNotBlank()) {
                                    ShoppingListIcon(ListIcon.Add, stringResource(R.string.set_add_ingredient))
                                }
                            },
                        )
                        MicrophoneButton(speech, enabled = voiceOptions != null && !state.saving && state.duplicate == null) {
                            voiceOptions?.let { options -> microphone(options, it) }
                        }
                    }
                    VoiceStatus(speech, openAppSettings)
                    if (ready && ingredientInput.isNotBlank() && suggestions.isNotEmpty()) {
                        SuggestionChips(suggestions.map { suggestion ->
                            SuggestionChip(suggestion.productId, suggestion.label, onClick = { addIngredient(suggestion) })
                        }, Modifier.fillMaxWidth(), maxRows = 2)
                    }
                }
                itemsIndexed(draft.ingredients, key = { _, ingredient -> ingredient.id }) { index, ingredient ->
                    val up = stringResource(R.string.move_up)
                    val down = stringResource(R.string.move_down)
                    val actions = if (ready) buildList {
                        draft.ingredients.getOrNull(index - 1)?.let { previous ->
                            add(CustomAccessibilityAction(up) { move(ingredient.id, previous.id); true })
                        }
                        draft.ingredients.getOrNull(index + 1)?.let { next ->
                            add(CustomAccessibilityAction(down) { move(ingredient.id, next.id); true })
                        }
                    } else emptyList()
                    val reorderFeedback = when (ingredient.id) {
                        dragging -> Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        dragTarget -> Modifier.background(MaterialTheme.colorScheme.tertiaryContainer)
                        else -> Modifier
                    }
                    Row(Modifier.fillMaxWidth().animateItem().then(reorderFeedback),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                            Text(ingredient.row.name, style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = size.title, lineHeight = size.title * 1.4f,
                            ))
                            val details = listOf(listOf(ingredient.row.quantity, ingredient.row.unit)
                                .filter(String::isNotBlank).joinToString(" "), ingredient.row.note)
                                .filter(String::isNotBlank).joinToString(" · ")
                            if (details.isNotEmpty()) Text(details, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = size.detail, lineHeight = size.detail * 1.4f,
                                ))
                        }
                        IconButton(onClick = { editingId = ingredient.id; ingredientError = false }, enabled = ready) {
                            ShoppingListIcon(ListIcon.Edit, stringResource(R.string.edit_named_item, ingredient.row.name))
                        }
                        if (draft.ingredients.size > 1) {
                            val dragLabel = stringResource(R.string.drag_item, ingredient.row.name)
                            Box(Modifier.size(48.dp).semantics { customActions = actions }
                                .pointerInput(ingredient.id, ready) {
                                    if (!ready) return@pointerInput
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            dragPosition = list.layoutInfo.visibleItemsInfo
                                                .firstOrNull { it.key == ingredient.id }
                                                ?.let { it.offset + it.size / 2f } ?: 0f
                                            dragging = ingredient.id
                                        },
                                        onDragEnd = {
                                            latestTarget?.let { latestMove(ingredient.id, it) }
                                            dragging = null
                                        },
                                        onDragCancel = { dragging = null },
                                        onDrag = { change, amount -> change.consume(); dragPosition += amount.y },
                                    )
                                }, contentAlignment = Alignment.Center) {
                                ShoppingListIcon(ListIcon.Drag, dragLabel)
                            }
                        }
                    }
                    if (ingredient.row.voiceSpelling != null && ingredient.row.productId != null) {
                        val label = stringResource(R.string.voice_remember_correction)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(ingredient.row.rememberVoice, { remember ->
                                model.editProductSet {
                                    it.copy(ingredients = it.ingredients.map { candidate ->
                                        if (candidate.id == ingredient.id) candidate.copy(
                                            row = candidate.row.copy(rememberVoice = remember),
                                        ) else candidate
                                    })
                                }
                            }, enabled = ready, modifier = Modifier.semantics { contentDescription = label })
                            Text(label)
                        }
                    }
                    HorizontalDivider()
                }
                item("aliases") {
                    Text(stringResource(R.string.set_aliases), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 12.dp))
                    OutlinedTextField(
                        aliasInput, { aliasInput = it; aliasError = false }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.set_alias)) }, enabled = ready, isError = aliasError,
                        singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { addAlias() }),
                        trailingIcon = {
                            IconButton(onClick = { addAlias() }, enabled = ready && aliasInput.isNotBlank()) {
                                ShoppingListIcon(ListIcon.Add, stringResource(R.string.set_add_alias))
                            }
                        },
                        supportingText = if (aliasError) ({
                            Text(stringResource(R.string.alias_duplicate, cleanItemName(aliasInput)))
                        }) else null,
                    )
                    SuggestionChips(draft.aliases.map { name ->
                        SuggestionChip(itemNameKey(name), name, remove = true, onClick = if (ready) ({
                            model.editProductSet { it.copy(aliases = it.aliases - name) }
                        }) else null)
                    }, Modifier.fillMaxWidth())
                }
            }
            HorizontalDivider()
            state.result?.let { result ->
                val message = when (result) {
                    is ProductSetSaveResult.NameConflict -> stringResource(R.string.set_name_conflict, result.name)
                    is ProductSetSaveResult.CorrectionConflict -> stringResource(R.string.set_correction_conflict, result.spelling)
                    ProductSetSaveResult.Deleted -> stringResource(R.string.set_removed)
                    ProductSetSaveResult.Unavailable -> stringResource(R.string.set_product_unavailable)
                    else -> stringResource(R.string.set_save_invalid)
                }
                Text(message, color = MaterialTheme.colorScheme.error)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = ::close, enabled = !state.saving) { Text(stringResource(R.string.cancel)) }
                Button(onClick = ::save, enabled = canSave) { Text(stringResource(R.string.save_item)) }
            }
        }
    }
    if (confirmExit) {
        AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text(stringResource(R.string.set_unsaved)) },
            text = { Text(stringResource(R.string.set_unsaved_message)) },
            dismissButton = {
                TextButton(onClick = model::closeProductSetEditor) { Text(stringResource(R.string.set_discard)) }
            },
            confirmButton = { TextButton(onClick = ::save, enabled = canSave) { Text(stringResource(R.string.save_item)) } },
        )
    }
    draft.ingredients.firstOrNull { it.id == editingId }?.let { ingredient ->
        IngredientEditor(ingredient, catalog, ingredientError, close = { editingId = null },
            delete = {
                model.editProductSet { it.copy(ingredients = it.ingredients.filterNot { row -> row.id == ingredient.id }) }
                editingId = null
            },
            save = { replacement ->
                val repeated = draft.ingredients.any {
                    it.id != replacement.id && itemNameKey(it.row.note) == itemNameKey(replacement.row.note) &&
                        (replacement.row.productId != null && replacement.row.productId == it.row.productId ||
                            itemNameKey(replacement.row.name) == itemNameKey(it.row.name))
                }
                if (repeated) ingredientError = true
                else {
                    model.editProductSet { it.copy(ingredients = it.ingredients.map { row ->
                        if (row.id == replacement.id) replacement else row
                    }) }
                    editingId = null
                }
            }, onChange = { ingredientError = false },
        )
    }
    state.duplicate?.let { duplicate ->
        AlertDialog(
            onDismissRequest = { model.resolveIngredientDuplicate(false, discard = true) },
            title = { Text(stringResource(R.string.input_duplicate_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.input_duplicate_existing, duplicate.existing.row.ingredientDetails()))
                    Text(stringResource(R.string.input_duplicate_incoming, duplicate.incoming.row.ingredientDetails()))
                }
            },
            confirmButton = {
                TextButton(onClick = { model.resolveIngredientDuplicate(true) }) {
                    Text(stringResource(R.string.set_replace_ingredient))
                }
            },
            dismissButton = {
                FlowRow {
                    TextButton(onClick = { model.resolveIngredientDuplicate(false, discard = true) }) {
                        Text(stringResource(R.string.cancel))
                    }
                    if (duplicate.canKeepBoth) TextButton(onClick = { model.resolveIngredientDuplicate(false) }) {
                        Text(stringResource(R.string.input_duplicate_separate))
                    }
                }
            },
        )
    }
}

private fun com.vishnya.listochek.data.input.PurchaseDraftRow.ingredientDetails() =
    listOf(name, listOf(quantity, unit).filter(String::isNotBlank).joinToString(" "), note)
        .filter(String::isNotBlank).joinToString(" · ")

@Composable
private fun IngredientEditor(
    ingredient: IngredientDraft, catalog: CatalogSnapshot?, error: Boolean, close: () -> Unit, delete: () -> Unit,
    save: (IngredientDraft) -> Unit, onChange: () -> Unit,
) {
    val row = ingredient.row
    var invalid by remember(ingredient.id) { mutableStateOf(false) }
    ShoppingItemEditor(
        state = ShoppingItemEditorState(
            ShoppingItem(ingredient.id, row.name, row.quantity, row.unit, row.note, false, 0, null, null,
                productId = row.productId, categoryId = catalog?.categoryId(row.productId) ?: "other"),
            saveFailed = error || invalid,
        ),
        catalog = catalog,
        onDismiss = close,
        onSave = { name, quantity, unit, note, edits ->
            val displayName = cleanItemName(name)
            val edited = if (itemNameKey(displayName) == itemNameKey(row.name)) row.copy(name = displayName)
                else row.copy(
                    name = displayName, enteredName = displayName, productId = catalog?.resolve(displayName),
                    needsReview = catalog?.inputOwners(displayName).orEmpty().size > 1,
                    options = emptyList(), offerAlias = false, rememberAlias = false, useOwnName = false,
                    voiceSpelling = null, rememberVoice = false, appliedCorrection = null, voiceLabel = null,
                )
            val next = edited.copy(quantity = quantity.trim(), unit = unit.trim(), note = note.trim(),
                explicitName = true, templateIngredient = true)
            invalid = !next.valid || (quantity.isNotBlank() && normalizeQuantity(quantity) == null)
            if (!invalid) save(ingredient.copy(row = next, category = edits.category))
        },
        onDelete = delete,
        onRequestCatalogDeletion = {},
        onCancelCatalogDeletion = {},
        onConfirmCatalogDeletion = {},
        onRestore = {},
        onShowDuplicate = {},
        onChange = { invalid = false; onChange() },
        ingredient = true,
        initialCategory = ingredient.category,
    )
}
