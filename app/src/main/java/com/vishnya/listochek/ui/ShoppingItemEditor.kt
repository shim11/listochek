package com.vishnya.listochek.ui

import android.text.format.DateFormat
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.vishnya.listochek.R
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.catalog.AliasOption
import com.vishnya.listochek.data.catalog.AliasProblem
import com.vishnya.listochek.data.catalog.AliasValidation
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.catalog.OTHER_CATEGORY
import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.itemNameKey
import java.util.Date

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ShoppingItemEditor(
    state: ShoppingItemEditorState,
    catalog: CatalogSnapshot?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, CatalogEdits) -> Unit,
    onDelete: () -> Unit,
    onRequestCatalogDeletion: () -> Unit,
    onCancelCatalogDeletion: () -> Unit,
    onConfirmCatalogDeletion: () -> Unit,
    onRestore: () -> Unit,
    onShowDuplicate: (ShoppingItem) -> Unit,
    onChange: () -> Unit,
    ingredient: Boolean = false,
    initialCategory: CategoryChoice? = null,
    onOpenDependentSets: (() -> Unit)? = null,
) = key(state.item.id) {
    val item = state.item
    var name by rememberSaveable { mutableStateOf(item.displayName) }
    var quantity by rememberSaveable { mutableStateOf(item.quantity.orEmpty()) }
    var unit by rememberSaveable { mutableStateOf(item.unit.orEmpty()) }
    var note by rememberSaveable { mutableStateOf(item.note.orEmpty()) }
    var showMetadata by rememberSaveable { mutableStateOf(false) }
    var resetBuiltin by rememberSaveable { mutableStateOf(false) }
    var renamedCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var showCategories by rememberSaveable { mutableStateOf(false) }
    var categoryQuery by rememberSaveable { mutableStateOf("") }
    var categoryError by rememberSaveable { mutableStateOf(false) }
    var selectedCategoryId by rememberSaveable { mutableStateOf((initialCategory as? CategoryChoice.Existing)?.id) }
    var newCategory by rememberSaveable { mutableStateOf((initialCategory as? CategoryChoice.New)?.name) }
    var showAliases by rememberSaveable { mutableStateOf(false) }
    var aliasQuery by rememberSaveable { mutableStateOf("") }
    var catalogDraftName by rememberSaveable { mutableStateOf(item.displayName) }
    var originalName by rememberSaveable { mutableStateOf(item.displayName) }
    LaunchedEffect(item.displayName) {
        if (name == originalName) name = item.displayName
        if (catalogDraftName == originalName) catalogDraftName = item.displayName
        originalName = item.displayName
    }
    var addedAliases by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var confirmedAliases by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var sharedAlias by remember { mutableStateOf<String?>(null) }
    var saveAfterConfirmation by remember { mutableStateOf(false) }
    var removedAliases by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var aliasErrorName by rememberSaveable { mutableStateOf<String?>(null) }
    var aliasErrorType by rememberSaveable { mutableStateOf<AliasProblem?>(null) }
    var reveal by remember { mutableStateOf<EditorReveal?>(null) }
    var viewportHeight by remember { mutableIntStateOf(0) }
    var focusedInput by remember { mutableStateOf<EditorInput?>(null) }
    val nameFocus = remember { FocusRequester() }
    val categoryFocus = remember { FocusRequester() }
    val aliasFocus = remember { FocusRequester() }
    val dismiss by rememberUpdatedState(onDismiss)
    val duplicate = state.duplicate
    val enabled = !state.saving
    fun productFor(value: String): String? =
        if (resetBuiltin || catalog?.family == true || itemNameKey(value) == itemNameKey(item.displayName)) item.productId
        else catalog?.resolve(value)

    val productId = productFor(name)
    val sameDraft = productId == productFor(catalogDraftName) &&
        (productId != null || itemNameKey(name) == itemNameKey(catalogDraftName))
    val promotion = if (!resetBuiltin && productId == item.productId && itemNameKey(name) != itemNameKey(item.displayName)) {
        catalog?.aliasPromotion(productId, name)
    } else null
    val defaultCategory = if (productId == item.productId) item.categoryId else catalog?.categoryId(productId)
    val draftCategoryId = selectedCategoryId.takeIf { sameDraft }
    val draftNewCategory = newCategory.takeIf { sameDraft }
    val categoryChoice = draftNewCategory?.let(CategoryChoice::New) ?: draftCategoryId?.let(CategoryChoice::Existing)
    val categoryLabel = renamedCategory ?: draftNewCategory ?: catalog?.category(draftCategoryId ?: defaultCategory ?: OTHER_CATEGORY)?.label
        ?: stringResource(R.string.other_category)
    val edits = CatalogEdits(categoryChoice, addedAliases.takeIf { sameDraft }.orEmpty(),
        removedAliases.takeIf { sameDraft }.orEmpty().toSet(), renamedCategory, resetBuiltin,
        confirmedAliases.takeIf { sameDraft }.orEmpty().toSet())
    val draftAliasQuery = aliasQuery.takeIf { sameDraft }.orEmpty()
    val hasChanges = name != item.displayName || quantity != item.quantity.orEmpty() ||
        unit != item.unit.orEmpty() || note != item.note.orEmpty() || edits != CatalogEdits() ||
        cleanItemName(draftAliasQuery).isNotEmpty() || cleanItemName(categoryQuery).isNotEmpty()

    fun retargetDraft() {
        if (sameDraft) return
        catalogDraftName = name
        selectedCategoryId = null
        newCategory = null
        renamedCategory = null
        resetBuiltin = false
        addedAliases = emptyList()
        confirmedAliases = emptyList()
        removedAliases = emptyList()
        aliasQuery = ""
    }

    fun inputFocusChanged(input: EditorInput, isFocused: Boolean) {
        if (isFocused) {
            focusedInput = input
            if (reveal?.section != input.section || reveal?.validation != true) {
                reveal = input.section?.let { EditorReveal(it) }
            }
        } else if (focusedInput == input) {
            focusedInput = null
        }
    }

    fun Modifier.editorInput(input: EditorInput): Modifier =
        testTag("editor-${input.name}").onFocusChanged { inputFocusChanged(input, it.isFocused) }

    fun aliasesWithInput(saving: Boolean): List<String>? {
        val alias = cleanItemName(draftAliasQuery)
        if (alias.isEmpty()) return edits.addedAliases
        val snapshot = catalog ?: return null
        return when (val validation = snapshot.validateAlias(
            alias, name, productId, edits.removedAliases, edits.addedAliases.map(::itemNameKey).toSet(), promotion,
        )) {
            AliasValidation.Existing -> edits.addedAliases
            AliasValidation.New -> edits.addedAliases + alias
            is AliasValidation.Invalid -> {
                if (validation.problem == AliasProblem.SHARED) {
                    sharedAlias = alias
                    saveAfterConfirmation = saving
                    return null
                }
                aliasErrorName = alias
                aliasErrorType = validation.problem
                showAliases = true
                reveal = EditorReveal(EditorSection.Aliases, validation = true)
                null
            }
        }
    }

    fun stageAliases(aliases: List<String>) {
        val aliasAdded = aliases.size > edits.addedAliases.size
        retargetDraft()
        addedAliases = aliases
        aliasQuery = ""
        aliasErrorName = null
        reveal = EditorReveal(EditorSection.Aliases, showEnd = aliasAdded)
        onChange()
    }

    fun addAliasToDraft() {
        if (!enabled) return
        val aliases = aliasesWithInput(saving = false) ?: return
        stageAliases(aliases)
    }

    fun clearCategorySearch() {
        categoryQuery = ""
        categoryError = false
        onChange()
    }

    LaunchedEffect(state.invalidAlias) {
        val invalid = state.invalidAlias ?: return@LaunchedEffect
        if (invalid.problem == AliasProblem.SHARED) {
            sharedAlias = invalid.name
            saveAfterConfirmation = true
            return@LaunchedEffect
        }
        if (cleanItemName(draftAliasQuery).isEmpty()) {
            val key = itemNameKey(invalid.name)
            retargetDraft()
            aliasQuery = edits.addedAliases.firstOrNull { itemNameKey(it) == key } ?: invalid.name
            if (sameDraft) addedAliases = addedAliases.filterNot { itemNameKey(it) == key }
        }
        showAliases = true
        reveal = EditorReveal(EditorSection.Aliases, validation = true)
    }

    LaunchedEffect(duplicate) {
        if (duplicate != null) reveal = EditorReveal(EditorSection.Name, validation = true)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = LocalView.current
        val dark = LocalAppearance.current.palette.dark
        LaunchedEffect(view, dark) {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        val scrollState = rememberScrollState()
        val dragging by scrollState.interactionSource.collectIsDraggedAsState()
        val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val request = reveal?.takeIf {
            !dragging && (!imeVisible || focusedInput == null || focusedInput?.section == it.section || it.validation)
        }
        LaunchedEffect(dragging) {
            if (dragging) reveal = null
        }
        LaunchedEffect(request) {
            if (request?.validation != true || !imeVisible || focusedInput?.section == request.section) {
                return@LaunchedEffect
            }
            when (request.section) {
                EditorSection.Name -> nameFocus.requestFocus()
                EditorSection.Categories -> categoryFocus.requestFocus()
                EditorSection.Aliases -> aliasFocus.requestFocus()
                EditorSection.Metadata -> Unit
            }
        }
        Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }, contentAlignment = Alignment.Center) {
            Spacer(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { dismiss() } })
            Box(
                modifier = Modifier.safeDrawingPadding().padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column {
                        Column(
                            modifier = Modifier.weight(1f, fill = false)
                                .onSizeChanged { viewportHeight = it.height }
                                .verticalScroll(scrollState)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(stringResource(R.string.edit_item), style = MaterialTheme.typography.titleLarge)
                            EditorRevealSection(
                                request?.takeIf { it.section == EditorSection.Name },
                                viewportHeight,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) { preferred, fallback ->
                                Column(modifier = preferred, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = name,
                                        onValueChange = {
                                            if (enabled) {
                                                resetBuiltin = false
                                                name = it
                                                aliasErrorName = null
                                                onChange()
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth().focusRequester(nameFocus)
                                            .editorInput(EditorInput.Name),
                                        label = { Text(stringResource(R.string.item_name)) },
                                        singleLine = true,
                                        isError = duplicate != null,
                                        keyboardOptions = KeyboardOptions(
                                            capitalization = KeyboardCapitalization.Sentences,
                                            imeAction = ImeAction.Next,
                                        ),
                                    )
                                    if (duplicate != null) {
                                        val message = if (duplicate.isPurchased) R.string.duplicate_purchased
                                            else R.string.duplicate_active
                                        Text(
                                            stringResource(message, duplicate.displayName),
                                            modifier = fallback,
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                                if (duplicate != null) {
                                    TextButton(onClick = { onShowDuplicate(duplicate) }) {
                                        Text(stringResource(R.string.show_item))
                                    }
                                }
                            }
                            QuantityAndUnitFields { fieldWidth ->
                                OutlinedTextField(
                                    value = quantity,
                                    onValueChange = {
                                        if (enabled) {
                                            quantity = it
                                            onChange()
                                        }
                                    },
                                    modifier = Modifier.width(fieldWidth).editorInput(EditorInput.Quantity),
                                    label = { Text(stringResource(R.string.item_quantity)) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Decimal,
                                        imeAction = ImeAction.Next,
                                    ),
                                )
                                OutlinedTextField(
                                    value = unit,
                                    onValueChange = {
                                        if (enabled) {
                                            unit = it
                                            onChange()
                                        }
                                    },
                                    modifier = Modifier.width(fieldWidth).editorInput(EditorInput.Unit),
                                    label = { Text(stringResource(R.string.item_unit)) },
                                    trailingIcon = {
                                        MeasureUnitMenu(unit, enabled, compact = true) {
                                            unit = it
                                            onChange()
                                        }
                                    },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                )
                            }
                            OutlinedTextField(
                                value = note,
                                onValueChange = {
                                    if (enabled) {
                                        note = it
                                        onChange()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().editorInput(EditorInput.Note),
                                label = { Text(stringResource(R.string.item_note)) },
                                maxLines = 3,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                            )
                            if (catalog != null) {
                                TextButton(
                                    onClick = {
                                        showCategories = !showCategories
                                        if (showCategories) reveal = EditorReveal(EditorSection.Categories)
                                    },
                                    enabled = enabled,
                                ) {
                                    Text(
                                        stringResource(R.string.category_field, categoryLabel),
                                        modifier = Modifier.padding(end = 4.dp),
                                    )
                                    ShoppingListIcon(if (showCategories) ListIcon.Up else ListIcon.Down)
                                }
                                if (!ingredient && catalog.family && !resetBuiltin && catalog.builtinLabel(item.productId) != null &&
                                    item.productId?.let { catalog.preference(it) }?.let {
                                        it.preferredName != null || it.categoryId != null
                                    } == true) {
                                    TextButton(enabled = enabled, onClick = {
                                        resetBuiltin = true
                                        name = requireNotNull(catalog.builtinLabel(item.productId))
                                        selectedCategoryId = catalog.builtinCategory(item.productId)
                                        newCategory = null
                                        renamedCategory = null
                                        catalogDraftName = name
                                        clearCategorySearch()
                                    }) { Text(stringResource(R.string.reset_builtin_product)) }
                                }
                                if (showCategories) {
                                    val label = cleanItemName(categoryQuery)
                                    val categories = remember(catalog, categoryQuery) { catalog.findCategories(categoryQuery) }
                                    val canCreate = label.isNotEmpty() && catalog.categoryWithName(label) == null
                                    val cancelSearch = stringResource(R.string.cancel_category_search)
                                    EditorRevealSection(
                                        request?.takeIf { it.section == EditorSection.Categories },
                                        viewportHeight,
                                        contentChanged = canCreate,
                                    ) { preferred, fallback ->
                                        Column(
                                            modifier = preferred,
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            OutlinedTextField(
                                                value = categoryQuery,
                                                onValueChange = {
                                                    if (enabled) {
                                                        categoryQuery = it
                                                        categoryError = false
                                                        if (reveal?.section != EditorSection.Categories) {
                                                            reveal = EditorReveal(EditorSection.Categories)
                                                        }
                                                        onChange()
                                                    }
                                                },
                                                label = { Text(stringResource(R.string.find_category)) },
                                                modifier = Modifier.fillMaxWidth().focusRequester(categoryFocus)
                                                    .editorInput(EditorInput.Category),
                                                singleLine = true,
                                                isError = categoryError,
                                                trailingIcon = if (label.isNotEmpty()) {
                                                    {
                                                        IconButton(
                                                            onClick = ::clearCategorySearch,
                                                            enabled = enabled,
                                                            modifier = Modifier.semantics {
                                                                contentDescription = cancelSearch
                                                            },
                                                        ) {
                                                            Text("×", Modifier.clearAndSetSemantics {})
                                                        }
                                                    }
                                                } else null,
                                            )
                                            if (categoryError) {
                                                Text(
                                                    stringResource(R.string.unfinished_category_search),
                                                    modifier = fallback,
                                                    color = MaterialTheme.colorScheme.error,
                                                )
                                            }
                                            val currentCategory = draftCategoryId ?: defaultCategory
                                            if (canCreate && !ingredient && catalog.isUserCategory(currentCategory)) {
                                                TextButton(enabled = enabled, onClick = {
                                                    retargetDraft()
                                                    selectedCategoryId = currentCategory
                                                    newCategory = null
                                                    renamedCategory = label
                                                    showCategories = false
                                                    clearCategorySearch()
                                                }) { Text(stringResource(R.string.rename_user_category, label)) }
                                            }
                                            if (canCreate) {
                                                TextButton(
                                                    onClick = {
                                                        retargetDraft()
                                                        resetBuiltin = false
                                                        renamedCategory = null
                                                        newCategory = label
                                                        selectedCategoryId = null
                                                        showCategories = false
                                                        clearCategorySearch()
                                                    },
                                                    modifier = if (categoryError) Modifier else fallback,
                                                    enabled = enabled,
                                                ) {
                                                    Text(stringResource(R.string.create_category, label))
                                                }
                                            }
                                        }
                                        SuggestionChips(categories.map { category ->
                                            SuggestionChip(
                                                category.id,
                                                category.label,
                                                onClick = if (!enabled) null else {
                                                    {
                                                        retargetDraft()
                                                        resetBuiltin = false
                                                        renamedCategory = null
                                                        selectedCategoryId = category.id
                                                        newCategory = null
                                                        showCategories = false
                                                        clearCategorySearch()
                                                    }
                                                },
                                            )
                                        }, Modifier.fillMaxWidth())
                                    }
                                }
                                if (!ingredient) TextButton(
                                    onClick = {
                                        showAliases = !showAliases
                                        if (showAliases) reveal = EditorReveal(EditorSection.Aliases)
                                    },
                                    enabled = enabled,
                                ) {
                                    Text(stringResource(R.string.other_item_names), modifier = Modifier.padding(end = 4.dp))
                                    ShoppingListIcon(if (showAliases) ListIcon.Up else ListIcon.Down)
                                }
                                if (showAliases) {
                                    val aliases = remember(catalog, productId) { catalog.aliases(productId) }
                                    val displayedAliases = if (promotion == null) aliases else {
                                        listOf(AliasOption(promotion.previousName, false)) + aliases.filterNot {
                                            val key = itemNameKey(it.name)
                                            key == promotion.promotedKey || key == promotion.previousKey
                                        }
                                    }
                                    val chips = buildList {
                                        for (alias in displayedAliases.distinctBy { itemNameKey(it.name) }) {
                                            val key = itemNameKey(alias.name)
                                            if (key in edits.removedAliases && alias.userDefined) continue
                                            add(SuggestionChip(key, alias.name, remove = alias.userDefined,
                                                onClick = if (!alias.userDefined || !enabled) null else {
                                                    {
                                                        retargetDraft()
                                                        removedAliases = removedAliases + key
                                                        addedAliases = addedAliases.filterNot { itemNameKey(it) == key }
                                                        aliasErrorName = null
                                                        onChange()
                                                    }
                                                }))
                                        }
                                        for (alias in edits.addedAliases) {
                                            val key = itemNameKey(alias)
                                            if (key == promotion?.promotedKey) continue
                                            add(SuggestionChip(key, alias, remove = true,
                                                onClick = if (!enabled) null else {
                                                    {
                                                        addedAliases = addedAliases - alias
                                                        confirmedAliases = confirmedAliases - key
                                                        aliasErrorName = null
                                                        onChange()
                                                    }
                                                }))
                                        }
                                    }.distinctBy(SuggestionChip::key)
                                    val invalid = state.invalidAlias?.takeUnless { it.problem == AliasProblem.SHARED }
                                    val errorName = invalid?.name ?: aliasErrorName
                                    val errorType = invalid?.problem ?: aliasErrorType
                                    EditorRevealSection(
                                        request?.takeIf { it.section == EditorSection.Aliases },
                                        viewportHeight,
                                    ) { preferred, fallback ->
                                        if (chips.isNotEmpty()) SuggestionChips(chips, Modifier.fillMaxWidth())
                                        Column(
                                            modifier = preferred,
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            OutlinedTextField(
                                                value = draftAliasQuery,
                                                onValueChange = {
                                                    if (enabled) {
                                                        retargetDraft()
                                                        aliasQuery = it
                                                        aliasErrorName = null
                                                        onChange()
                                                    }
                                                },
                                                label = { Text(stringResource(R.string.alias_name)) },
                                                modifier = Modifier.fillMaxWidth().focusRequester(aliasFocus)
                                                    .editorInput(EditorInput.Alias),
                                                singleLine = true,
                                                isError = errorName != null,
                                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                                keyboardActions = KeyboardActions(onDone = { addAliasToDraft() }),
                                                trailingIcon = {
                                                    IconButton(
                                                        onClick = ::addAliasToDraft,
                                                        enabled = enabled && cleanItemName(draftAliasQuery).isNotEmpty(),
                                                    ) {
                                                        ShoppingListIcon(ListIcon.Add, stringResource(R.string.add_alias))
                                                    }
                                                },
                                            )
                                            if (errorName != null && errorType != null) {
                                                val message = if (errorType == AliasProblem.CONFLICT) R.string.alias_conflict
                                                    else R.string.alias_duplicate
                                                Text(
                                                    stringResource(message, errorName),
                                                    modifier = fallback,
                                                    color = MaterialTheme.colorScheme.error,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (state.saveFailed) {
                                Text(stringResource(R.string.save_error), color = MaterialTheme.colorScheme.error)
                            }
                            if (!ingredient) EditorRevealSection(
                                request?.takeIf { showMetadata && it.section == EditorSection.Metadata },
                                viewportHeight,
                            ) { preferred, _ ->
                                TextButton(onClick = {
                                    showMetadata = !showMetadata
                                    if (showMetadata) reveal = EditorReveal(EditorSection.Metadata)
                                }) {
                                    Text(stringResource(R.string.item_metadata), modifier = Modifier.padding(end = 4.dp))
                                    ShoppingListIcon(if (showMetadata) ListIcon.Up else ListIcon.Down)
                                }
                                if (showMetadata) ItemMetadata(item, preferred)
                            }
                            if (item.isPurchased) {
                                TextButton(onClick = onRestore, enabled = enabled && !hasChanges) {
                                    Text(stringResource(R.string.return_to_list))
                                }
                            }
                            if (!ingredient && catalog?.isUserProduct(item.productId) == true) {
                                HorizontalDivider(Modifier.padding(top = 8.dp))
                                if (state.catalogDeleteFailed) {
                                    Text(stringResource(R.string.delete_catalog_error), color = MaterialTheme.colorScheme.error)
                                }
                                TextButton(
                                    onClick = onRequestCatalogDeletion,
                                    enabled = enabled,
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                ) {
                                    ShoppingListIcon(ListIcon.Delete, tint = LocalContentColor.current)
                                    Text(stringResource(R.string.delete_from_catalog), Modifier.padding(start = 8.dp))
                                }
                            }
                        }
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            IconButton(onClick = onDelete, enabled = enabled) {
                                ShoppingListIcon(ListIcon.Delete, stringResource(R.string.delete_item))
                            }
                            Spacer(Modifier.weight(0.1f))
                            TextButton(
                                onClick = onDismiss,
                                enabled = enabled,
                                modifier = Modifier.weight(0.9f, fill = false),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                Text(stringResource(R.string.cancel))
                            }
                            Button(
                                onClick = {
                                    if (cleanItemName(categoryQuery).isNotEmpty()) {
                                        categoryError = true
                                        showCategories = true
                                        reveal = EditorReveal(EditorSection.Categories, validation = true)
                                    } else {
                                        aliasesWithInput(saving = true)?.let { aliases ->
                                            onSave(name, quantity, unit, note, edits.copy(addedAliases = aliases))
                                        }
                                    }
                                },
                                enabled = enabled && cleanItemName(name).isNotEmpty(),
                                modifier = Modifier.weight(1.2f, fill = false),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                Text(stringResource(R.string.save_item))
                            }
                        }
                    }
                }
            }
        }
    }
    sharedAlias?.let { alias ->
        val owners = catalog?.inputOwners(alias).orEmpty().filterNot { it == productId }
            .mapNotNull { catalog?.inputLabel(it) }
        fun cancel() {
            sharedAlias = null
            if (state.invalidAlias?.problem == AliasProblem.SHARED) onChange()
        }
        AlertDialog(
            onDismissRequest = ::cancel,
            title = { Text(stringResource(R.string.alias_shared_title)) },
            text = {
                Text(stringResource(R.string.alias_shared_message, alias, owners.joinToString(", "), name))
            },
            dismissButton = { TextButton(onClick = ::cancel) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    sharedAlias = null
                    val key = itemNameKey(alias)
                    val aliases = (edits.addedAliases + alias).distinctBy(::itemNameKey)
                    val confirmed = edits.confirmedSharedAliases + key
                    stageAliases(aliases)
                    confirmedAliases = confirmed.toList()
                    if (saveAfterConfirmation) {
                        onSave(name, quantity, unit, note, edits.copy(
                            addedAliases = aliases, confirmedSharedAliases = confirmed,
                        ))
                    }
                }) { Text(stringResource(R.string.alias_shared_confirm)) }
            },
        )
    }
    state.catalogDeletion?.let { deletion ->
        CatalogDeletionDialog(deletion, onCancelCatalogDeletion, onConfirmCatalogDeletion, onOpenDependentSets)
    }
}

@Composable
internal fun CatalogDeletionDialog(
    deletion: com.vishnya.listochek.data.CatalogDeletion,
    onCancelCatalogDeletion: () -> Unit,
    onConfirmCatalogDeletion: () -> Unit,
    onOpenDependentSets: (() -> Unit)? = null,
) {
        AlertDialog(
            onDismissRequest = onCancelCatalogDeletion,
            title = { Text(stringResource(R.string.delete_catalog_title, deletion.name)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (deletion.family && !deletion.sharedSets) {
                        Text(stringResource(R.string.family_catalog_delete_blocked))
                    } else if (deletion.affectedSets.isEmpty()) {
                        if (deletion.hasActive && !deletion.family) Text(stringResource(R.string.delete_catalog_active))
                        if (deletion.hasPurchased && !deletion.family) Text(stringResource(R.string.delete_catalog_purchased))
                        if (!deletion.family) Text(stringResource(R.string.delete_catalog_knowledge))
                        else Text(stringResource(if (deletion.canDelete) R.string.family_delete_check else R.string.family_delete_purchases))
                    } else Text(stringResource(R.string.set_catalog_dependency, deletion.affectedSets.joinToString(", ")))
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelCatalogDeletion) {
                    Text(stringResource(if (deletion.canDelete) R.string.cancel else R.string.done_appearance))
                }
            },
            confirmButton = {
                if (deletion.canDelete) TextButton(
                    onClick = onConfirmCatalogDeletion,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.delete_confirm)) }
                else if (deletion.affectedSets.isNotEmpty() && onOpenDependentSets != null) TextButton(onClick = onOpenDependentSets) {
                    Text(stringResource(R.string.product_sets))
                }
            },
        )
}

@Composable
private fun QuantityAndUnitFields(content: @Composable (Dp) -> Unit) {
    val measure = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = MaterialTheme.typography.bodyLarge
    val quantity = stringResource(R.string.item_quantity)
    val unit = stringResource(R.string.item_unit)
    val gap = 8.dp
    val minimum = with(density) {
        val quantityWidth = measure.measure(quantity, style, maxLines = 1).size.width.toDp()
        val unitWidth = measure.measure(unit, style, maxLines = 1).size.width.toDp()
        // Поля равной ширины, отступы текста и область кнопки выбора единицы.
        maxOf(quantityWidth, unitWidth + 48.dp) + 36.dp
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = if (maxWidth >= minimum * 2 + gap) {
            with(density) { ((constraints.maxWidth - gap.roundToPx()) / 2).toDp() }
        } else maxWidth
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) { content(width) }
    }
}

private enum class EditorSection { Name, Categories, Aliases, Metadata }

private enum class EditorInput(val section: EditorSection? = null) {
    Name(EditorSection.Name), Quantity, Unit, Note, Category(EditorSection.Categories), Alias(EditorSection.Aliases),
}

private class EditorReveal(val section: EditorSection, val showEnd: Boolean = false, val validation: Boolean = false)

@Composable
private fun EditorRevealSection(
    request: EditorReveal?,
    viewportHeight: Int,
    contentChanged: Boolean = false,
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(4.dp),
    content: @Composable (preferred: Modifier, fallback: Modifier) -> Unit,
) {
    val section = remember { BringIntoViewRequester() }
    val preferred = remember { BringIntoViewRequester() }
    val fallback = remember { BringIntoViewRequester() }
    var sectionHeight by remember { mutableIntStateOf(0) }
    var preferredHeight by remember { mutableIntStateOf(0) }
    var fallbackHeight by remember { mutableIntStateOf(0) }

    LaunchedEffect(request, viewportHeight, sectionHeight, preferredHeight, fallbackHeight, contentChanged) {
        if (request == null || viewportHeight == 0 || sectionHeight == 0) return@LaunchedEffect
        // Compose прокручивает ровно до видимых границ. На коротком экране
        // сначала стараемся показать поле с действием или ошибкой, затем само действие или ошибку.
        when {
            sectionHeight <= viewportHeight -> section.bringIntoView()
            preferredHeight in 1..viewportHeight && (request.showEnd || request.section == EditorSection.Categories) -> {
                // Показываем соседние чипы в той части раздела, которая помещается на экране.
                val top = if (request.showEnd) sectionHeight - viewportHeight else 0
                section.bringIntoView(Rect(0f, top.toFloat(), 1f, (top + viewportHeight).toFloat()))
            }
            preferredHeight in 1..viewportHeight -> preferred.bringIntoView()
            fallbackHeight > 0 -> fallback.bringIntoView()
            preferredHeight > 0 -> preferred.bringIntoView()
            else -> section.bringIntoView()
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(section)
            .onSizeChanged { sectionHeight = it.height },
        verticalArrangement = verticalArrangement,
    ) {
        content(
            Modifier.bringIntoViewRequester(preferred).onSizeChanged { preferredHeight = it.height },
            Modifier.bringIntoViewRequester(fallback).onSizeChanged { fallbackHeight = it.height },
        )
    }
}

@Composable
private fun ItemMetadata(item: ShoppingItem, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    fun format(timestamp: Long): String {
        val date = Date(timestamp)
        return DateFormat.getDateFormat(context).format(date) + " " +
            DateFormat.getTimeFormat(context).format(date)
    }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.item_local_author), style = style, color = color)
        item.createdAt?.let {
            Text(stringResource(R.string.item_created, format(it)), style = style, color = color)
        }
        item.updatedAt?.let {
            Text(stringResource(R.string.item_updated, format(it)), style = style, color = color)
        }
    }
}
