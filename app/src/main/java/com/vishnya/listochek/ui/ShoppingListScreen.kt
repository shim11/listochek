package com.vishnya.listochek.ui

import android.content.Intent
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import java.io.IOException
import kotlinx.coroutines.launch
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vishnya.listochek.R
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.amount
import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.input.AdditionMode
import com.vishnya.listochek.data.input.SpeechState
import com.vishnya.listochek.auth.AuthProvider
import com.vishnya.listochek.data.input.VoiceOptions

@Composable
internal fun ModeBar(
    shopping: Boolean,
    hasCloud: Boolean,
    onSelect: (Boolean) -> Unit,
    actions: @Composable () -> Unit,
) {
    val labels = listOf(stringResource(R.string.mode_home), stringResource(R.string.mode_shopping))
    val style = MaterialTheme.typography.labelLarge
    val measure = rememberTextMeasurer()
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val widths = labels.map {
        with(density) { measure.measure(it, style, maxLines = 1, softWrap = false).size.width.toDp() + 2.dp }
            .coerceAtLeast(48.dp)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val reserved = if (hasCloud) 144.dp else 96.dp
        val required = widths[0] + widths[1]
        val stacked = maxWidth - reserved < required
        val available = if (stacked) maxWidth else maxWidth - reserved
        val extra = (available - required).coerceAtLeast(0.dp) / 2
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.width(available).heightIn(min = 56.dp).selectableGroup(),
                verticalAlignment = Alignment.CenterVertically) {
                labels.forEachIndexed { index, label ->
                    val selected = shopping == (index == 1)
                    val shape = if (index == 0) RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp)
                        else RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp)
                    Box(
                        Modifier.width(widths[index] + extra).heightIn(min = 48.dp)
                            .clip(shape).background(if (selected) colors.secondaryContainer else Color.Transparent)
                            .border(1.dp, colors.outline, shape)
                            .selectable(selected, role = Role.RadioButton) { if (!selected) onSelect(index == 1) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, style = style, maxLines = 1, softWrap = false, textAlign = TextAlign.Center,
                            color = if (selected) colors.onSecondaryContainer else colors.onSurface)
                    }
                }
            }
            actions()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShoppingListScreen(
    viewModel: ShoppingListViewModel,
    settings: AppearanceSettings,
    voiceSettings: VoiceSettings,
    voiceOptions: VoiceOptions?,
    speech: SpeechState,
    onMicrophone: (VoiceOptions, Boolean) -> Unit,
    onInterruptVoice: () -> Unit,
    onAppSettings: () -> Unit,
    authProvider: () -> AuthProvider,
    families: () -> com.vishnya.listochek.family.FamilyRepository,
    inbox: com.vishnya.listochek.family.InvitationInbox,
) {
    var showFamily by rememberSaveable { mutableStateOf(false) }
    var showCatalog by rememberSaveable { mutableStateOf(false) }
    val familyDeletion by viewModel.familyDeletion.collectAsStateWithLifecycle()
    val historyOpen by viewModel.historyOpen.collectAsStateWithLifecycle()
    var showAppearance by rememberSaveable { mutableStateOf(false) }
    var showVoiceSettings by rememberSaveable { mutableStateOf(false) }
    var showProductSets by rememberSaveable { mutableStateOf(false) }
    val productSets by viewModel.productSets.collectAsStateWithLifecycle()
    val setEditor by viewModel.setEditor.collectAsStateWithLifecycle()
    val preview by viewModel.purchasePreview.collectAsStateWithLifecycle()
    val recording = speech.active
    val addMode = voiceOptions?.addition ?: AdditionMode.Hybrid
    val items by viewModel.items.collectAsStateWithLifecycle()
    if (viewModel.sync != null && !historyOpen) {
        LaunchedEffect(items) {
            viewModel.sync.logUi("ui_list", "count=${items?.size ?: 0}")
        }
    }
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val editor by viewModel.editor.collectAsStateWithLifecycle()
    val pendingMove by viewModel.move.collectAsStateWithLifecycle()
    val catalog by viewModel.catalog.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val reveal by viewModel.reveal.collectAsStateWithLifecycle()
    val listActionBusy by viewModel.listActionBusy.collectAsStateWithLifecycle()
    val newSheetConfirmation by viewModel.newSheetConfirmation.collectAsStateWithLifecycle()
    val (active, purchased) = remember(items) { items.orEmpty().partition { !it.isPurchased } }
    var showPurchased by rememberSaveable { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val resources = LocalResources.current
    val version = remember(context) { InstalledVersion.read(context) }
    var infoPage by rememberSaveable { mutableStateOf<AppInfoPage?>(null) }
    val view = LocalView.current
    val keyboard = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }
    val settingsScope = rememberCoroutineScope()
    val shopping = LocalAppearance.current.shopping
    val otherLabel = stringResource(R.string.other_category)
    // Если товары пришли раньше каталога, временный заголовок «Другое» станет
    // якорем LazyColumn и уведёт список вниз при появлении остальных отделов.
    val listReady = items != null && (!shopping || catalog != null)
    val departments = remember(shopping, active, catalog, otherLabel) {
        val snapshot = catalog
        if (shopping && snapshot != null) {
            shoppingDepartments(active, otherLabel) { snapshot.category(it)?.label }
        } else emptyList()
    }
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var restoreTextKeyboard by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(preview != null) {
        if (preview != null) {
            restoreTextKeyboard = preview?.source != null && keyboardVisible
        } else if (restoreTextKeyboard) {
            restoreTextKeyboard = false
            withFrameNanos { }
            inputFocus.requestFocus()
            keyboard?.show()
        }
    }

    val noticeMessage = notice?.let { current ->
        when {
            current.itemName != null -> stringResource(current.message, current.itemName)
            current.restoredCount != null ->
                stringResource(current.message, current.restoredCount, current.skippedCount)
            else -> stringResource(current.message)
        }
    }
    val noticeAction = notice?.actionLabel?.let { stringResource(it) }
    LaunchedEffect(notice, noticeMessage, noticeAction) {
        val current = notice ?: return@LaunchedEffect
        val result = snackbar.showSnackbar(
            message = requireNotNull(noticeMessage),
            actionLabel = noticeAction,
            duration = if (noticeAction == null) SnackbarDuration.Short else SnackbarDuration.Long,
        )
        viewModel.finishNotice(current, result == SnackbarResult.ActionPerformed)
    }

    val incoming = inbox.pending
    if (incoming != null) {
        key(incoming) {
            FamilyScreen(authProvider(), families(), incoming, inbox::clear)
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.imePadding().then(
                if (historyOpen || showFamily || showAppearance || showVoiceSettings || showProductSets) Modifier.clearAndSetSemantics {} else Modifier,
            ),
            snackbarHost = { SnackbarHost(snackbar) },
        ) { contentPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding)
                    .padding(horizontal = 16.dp),
            ) {
                val cloud = viewModel.sync?.cloud?.collectAsStateWithLifecycle()?.value
                ModeBar(shopping, cloud != null, onSelect = { next ->
                    settingsScope.launch {
                        try {
                            settings.selectShoppingMode(next)
                        } catch (_: IOException) {
                            snackbar.showSnackbar(resources.getString(R.string.save_error))
                        }
                    }
                }) {
                    viewModel.sync?.let { SyncCloud(it) }
                    val newSheetLabel = stringResource(R.string.new_sheet)
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        tooltip = { PlainTooltip { Text(newSheetLabel) } },
                        state = rememberTooltipState(),
                    ) {
                        IconButton(
                            onClick = viewModel::startNewSheet,
                            enabled = !listActionBusy && items.orEmpty().isNotEmpty(),
                            modifier = Modifier.semantics { contentDescription = newSheetLabel },
                        ) {
                            ShoppingListIcon(ListIcon.NoteAdd)
                        }
                    }
                    Box {
                        val menuLabel = stringResource(R.string.list_actions)
                        IconButton(
                            onClick = { showMenu = true },
                            modifier = Modifier.semantics { contentDescription = menuLabel },
                        ) {
                            ShoppingListIcon(ListIcon.More)
                        }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.purchase_history)) },
                                onClick = {
                                    showMenu = false
                                    keyboard?.hide()
                                    onInterruptVoice()
                                    viewModel.openHistory()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.product_sets)) },
                                onClick = {
                                    showMenu = false
                                    keyboard?.hide()
                                    onInterruptVoice()
                                    showProductSets = true
                                },
                            )
                            if (catalog?.family == true) DropdownMenuItem(
                                text = { Text(stringResource(R.string.family_catalog)) },
                                onClick = {
                                    showMenu = false
                                    keyboard?.hide()
                                    onInterruptVoice()
                                    showCatalog = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.family)) },
                                onClick = {
                                    showMenu = false
                                    keyboard?.hide()
                                    onInterruptVoice()
                                    showFamily = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.appearance)) },
                                onClick = {
                                    showMenu = false
                                    keyboard?.hide()
                                    onInterruptVoice()
                                    showAppearance = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.voice_settings)) },
                                enabled = voiceOptions != null,
                                onClick = {
                                    showMenu = false
                                    keyboard?.hide()
                                    onInterruptVoice()
                                    showVoiceSettings = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.share_list)) },
                                enabled = active.isNotEmpty(),
                                onClick = {
                                    showMenu = false
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, shoppingListText(active) { name ->
                                            resources.getString(R.string.set_export_suffix, name)
                                        })
                                    }
                                    context.startActivity(Intent.createChooser(send, null))
                                },
                            )
                            HorizontalDivider()
                            AppInfoPage.entries.forEach { page ->
                                DropdownMenuItem(
                                    text = {
                                        Text(if (page == AppInfoPage.News) stringResource(R.string.app_info_news, version.name)
                                            else stringResource(R.string.app_info_about))
                                    },
                                    onClick = {
                                        showMenu = false
                                        keyboard?.hide()
                                        onInterruptVoice()
                                        infoPage = page
                                    },
                                )
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = viewModel::changeDraft,
                        modifier = Modifier.weight(1f).focusRequester(inputFocus),
                        placeholder = { Text(stringResource(R.string.new_item)) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { if (!recording) viewModel.addItem(mode = addMode) }),
                        trailingIcon = {
                            val label = stringResource(R.string.add_item)
                            IconButton(
                                modifier = Modifier.semantics { contentDescription = label },
                                enabled = !recording && cleanItemName(draft).isNotEmpty(),
                                onClick = { viewModel.addItem(mode = addMode) },
                            ) {
                                ShoppingListIcon(ListIcon.Add)
                            }
                        },
                    )
                    MicrophoneButton(speech, enabled = voiceOptions != null && preview == null && editor == null) {
                        voiceOptions?.let { options -> onMicrophone(options, it) }
                    }
                }
                VoiceStatus(speech, onAppSettings)
                if (!recording && cleanItemName(draft).isNotEmpty() &&
                    (suggestions.products.isNotEmpty() || suggestions.sets.isNotEmpty())) {
                    val latest = suggestions.text == draft
                    SuggestionChips(
                        chips = suggestions.sets.map { template ->
                            SuggestionChip(
                                "set:${template.set.id}",
                                stringResource(R.string.set_chip, template.set.name, template.items.size),
                                onClick = if (latest) ({ viewModel.showProductSet(template, fromInput = true) }) else null,
                                productSet = true,
                            )
                        } + suggestions.products.map { product ->
                            SuggestionChip(product.productId, product.label, product.state,
                                onClick = if (!latest) null else {
                                    {
                                        viewModel.addItem(product)
                                        inputFocus.requestFocus()
                                        keyboard?.show()
                                    }
                                })
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        maxRows = 2,
                    )
                }
                if (shopping) {
                    shoppingProgress(active.size, purchased.size)?.let { progress ->
                        Row(
                            Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                stringResource(R.string.shopping_progress, progress.bought, progress.total),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            LinearProgressIndicator(
                                progress = { progress.fraction },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                ShoppingItems(
                    active = active,
                    purchased = purchased,
                    loaded = listReady,
                    showPurchased = showPurchased,
                    onPurchasedSectionClick = { showPurchased = !showPurchased },
                    onClearPurchased = viewModel::clearPurchased,
                    clearPurchasedEnabled = !listActionBusy,
                    departments = departments,
                    pendingMove = pendingMove,
                    reveal = reveal,
                    onRevealShown = viewModel::finishReveal,
                    onMove = viewModel::moveItem,
                    onToggle = { item ->
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        viewModel.togglePurchased(item)
                    },
                    onEdit = viewModel::openEditor,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp),
                )
            }
        }
        when {
            historyOpen -> PurchaseHistoryScreen(viewModel, settings)
            showFamily -> FamilyScreen(authProvider(), families(), null) { showFamily = false }
            showAppearance -> AppearanceScreen(settings) { showAppearance = false }
            showVoiceSettings && voiceOptions != null -> VoiceSettingsScreen(
                voiceSettings, voiceOptions, settingsScope, viewModel,
            ) { showVoiceSettings = false }
            showProductSets -> {
                val editingSet = setEditor
                if (editingSet == null) ProductSetsScreen(productSets, viewModel) { showProductSets = false }
                else ProductSetEditorScreen(
                    editingSet, catalog, viewModel, speech, voiceOptions, onMicrophone, onInterruptVoice, onAppSettings,
                )
            }
        }
    }
    if (showCatalog) {
        val products = remember(catalog) { catalog?.userProducts().orEmpty() }
        AlertDialog(
            onDismissRequest = { showCatalog = false },
            title = { Text(stringResource(R.string.family_catalog)) },
            text = {
                androidx.compose.foundation.lazy.LazyColumn {
                    if (products.isEmpty()) item { Text(stringResource(R.string.family_catalog_empty)) }
                    items(products.size, key = { products[it].first }) { index ->
                        val (id, name) = products[index]
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(name, Modifier.weight(1f))
                            IconButton(onClick = {
                                showCatalog = false
                                viewModel.requestFamilyDeletion(id)
                            }) {
                                ShoppingListIcon(ListIcon.Delete, stringResource(R.string.delete_catalog_title, name))
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showCatalog = false }) { Text(stringResource(R.string.done_appearance)) } },
        )
    }
    familyDeletion?.let { deletion ->
        CatalogDeletionDialog(deletion, viewModel::closeFamilyDeletion, viewModel::confirmFamilyDeletion) {
            viewModel.closeFamilyDeletion()
            showProductSets = true
        }
    }
    infoPage?.let { AppInfoDialog(it, version) { infoPage = null } }
    preview?.let { PurchasePreviewDialog(it, viewModel) }
    LaunchedEffect(reveal) {
        if (reveal?.wasPurchased == true) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (reveal?.rows?.any { it.sourceSetId != null } == true) showProductSets = false
    }
    newSheetConfirmation?.let { confirmation ->
        AlertDialog(
            onDismissRequest = viewModel::cancelNewSheet,
            title = { Text(stringResource(R.string.new_sheet)) },
            text = { Text(stringResource(R.string.new_sheet_confirmation, confirmation.activeCount)) },
            dismissButton = {
                if (confirmation.selection == null) {
                    TextButton(onClick = viewModel::cancelNewSheet) { Text(stringResource(R.string.cancel)) }
                }
            },
            confirmButton = {
                if (confirmation.selection != null) {
                    Column(horizontalAlignment = Alignment.End) {
                        TextButton(onClick = viewModel::carryUnpurchased) { Text(stringResource(R.string.carry_unpurchased)) }
                        TextButton(onClick = viewModel::startNewSheet) { Text(stringResource(R.string.clear_sheet)) }
                        TextButton(onClick = viewModel::cancelNewSheet) { Text(stringResource(R.string.cancel)) }
                    }
                } else {
                    TextButton(onClick = viewModel::startNewSheet) { Text(stringResource(R.string.start_new_sheet)) }
                }
            },
        )
    }
    editor?.let { state ->
        ShoppingItemEditor(
            state = state,
            catalog = catalog,
            onDismiss = viewModel::closeEditor,
            onSave = viewModel::saveItem,
            onOpenDependentSets = {
                viewModel.closeEditor()
                showProductSets = true
            },
            onDelete = viewModel::deleteItem,
            onRequestCatalogDeletion = viewModel::requestCatalogDeletion,
            onCancelCatalogDeletion = viewModel::cancelCatalogDeletion,
            onConfirmCatalogDeletion = viewModel::confirmCatalogDeletion,
            onRestore = {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                viewModel.restorePurchasedFromEditor()
            },
            onShowDuplicate = viewModel::openEditor,
            onChange = viewModel::clearEditorError,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ShoppingItemRow(
    item: ShoppingItem,
    onToggle: (ShoppingItem) -> Unit,
    onEdit: (ShoppingItem) -> Unit,
    modifier: Modifier = Modifier,
    showDragHandle: Boolean = false,
    preview: Boolean = false,
    showPencil: Boolean = showDragHandle,
    moveActions: List<CustomAccessibilityAction> = emptyList(),
) {
    val toggleLabel = stringResource(
        if (item.isPurchased) R.string.return_to_list else R.string.mark_purchased,
    )
    val editLabel = stringResource(R.string.edit_item)
    val size = LocalAppearance.current.size
    val stacked = showDragHandle && with(LocalDensity.current) { size.title.toDp() > 28.dp }
    val actionWidth = when {
        !showPencil || stacked -> 0.dp
        showDragHandle -> DragHandleSize * 2
        else -> DragHandleSize
    }
    Column(modifier) {
        Box(Modifier.fillMaxWidth().heightIn(min = DragHandleSize)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = actionWidth)
                    .heightIn(min = 56.dp)
                    .semantics {
                        toggleableState = if (item.isPurchased) ToggleableState.On else ToggleableState.Off
                    }
                    .clickable(role = Role.Checkbox, onClickLabel = toggleLabel) { onToggle(item) }
                    .padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = item.isPurchased, onCheckedChange = null,
                    modifier = Modifier.align(Alignment.Top).padding(top = 10.dp))
                ShoppingItemLabel(
                    item,
                    modifier = Modifier.weight(1f).padding(start = if (stacked) 8.dp else 14.dp,
                        top = if (stacked) DragHandleSize else 0.dp),
                    nameModifier = Modifier.combinedClickable(
                        onClickLabel = toggleLabel,
                        onLongClickLabel = editLabel,
                        onClick = { onToggle(item) },
                        onLongClick = if (preview) null else ({ onEdit(item) }),
                    ),
                )
            }
            if (showPencil) {
                // Действия доступны с первой строки даже у названия высотой в несколько экранов.
                val action = Modifier.align(Alignment.TopEnd).padding(top = HandleInset)
                val pencil = action.padding(end = if (showDragHandle) DragHandleSize else 0.dp).size(DragHandleSize)
                if (preview) {
                    Box(pencil,
                        contentAlignment = Alignment.Center) { ShoppingListIcon(ListIcon.Edit) }
                } else IconButton(
                    modifier = pencil,
                    onClick = { onEdit(item) },
                ) {
                    ShoppingListIcon(ListIcon.Edit, stringResource(R.string.edit_named_item, item.displayName))
                }
            }
            if (showDragHandle) {
                val description = stringResource(R.string.drag_item, item.displayName)
                Box(
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = HandleInset)
                        .size(DragHandleSize).semantics {
                            contentDescription = description
                            customActions = moveActions
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    ShoppingListIcon(ListIcon.Drag)
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun ShoppingItemLabel(item: ShoppingItem, modifier: Modifier, nameModifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val size = LocalAppearance.current.size
    Column(modifier) {
        Text(
            text = item.displayName,
            modifier = nameModifier,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = size.title, lineHeight = size.title * 1.5f),
            color = if (item.isPurchased) scheme.onSurfaceVariant else scheme.onSurface,
            textDecoration = if (item.isPurchased) TextDecoration.LineThrough else TextDecoration.None,
        )
        val details = listOfNotNull(item.amount().ifEmpty { null }, item.note).joinToString(" · ")
        if (details.isNotEmpty()) {
            Text(details, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(
                fontSize = size.detail, lineHeight = size.detail * 1.4f,
            ))
        }
        item.sourceSetName?.let { name ->
            Text(stringResource(R.string.set_item_source, name), color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = size.detail, lineHeight = size.detail * 1.4f))
        }
    }
}

internal enum class ListIcon { Add, NoteAdd, More, Drag, Up, Down, Delete, Edit, Check, History, Microphone, Stop, ProductSet }

@Composable
internal fun ShoppingListIcon(icon: ListIcon, description: String? = null, tint: Color? = null) {
    val color = tint ?: when (icon) {
        ListIcon.Drag, ListIcon.Edit -> MaterialTheme.colorScheme.onSurfaceVariant
        ListIcon.Delete -> MaterialTheme.colorScheme.error
        else -> LocalContentColor.current
    }
    val semantics = if (description == null) Modifier else Modifier.semantics {
        contentDescription = description
    }
    Canvas(semantics.size(24.dp)) {
        val unit = size.width / 24f
        val stroke = 2.dp.toPx()
        fun line(x1: Int, y1: Int, x2: Int, y2: Int) {
            drawLine(color, Offset(x1 * unit, y1 * unit), Offset(x2 * unit, y2 * unit), stroke, StrokeCap.Round)
        }
        when (icon) {
            ListIcon.Add -> {
                line(5, 12, 19, 12)
                line(12, 5, 12, 19)
            }
            ListIcon.NoteAdd -> {
                line(5, 3, 14, 3)
                line(14, 3, 19, 8)
                line(14, 3, 14, 8)
                line(14, 8, 19, 8)
                line(19, 8, 19, 21)
                line(19, 21, 5, 21)
                line(5, 21, 5, 3)
                line(9, 14, 15, 14)
                line(12, 11, 12, 17)
            }
            ListIcon.More -> for (y in 6..18 step 6) {
                drawCircle(color, radius = 1.6f * unit, center = Offset(12 * unit, y * unit))
            }
            ListIcon.ProductSet -> {
                line(4, 7, 20, 7)
                line(4, 7, 6, 20)
                line(20, 7, 18, 20)
                line(6, 20, 18, 20)
                line(8, 7, 10, 4)
                line(16, 7, 14, 4)
                line(9, 11, 10, 16)
                line(15, 11, 14, 16)
            }
            ListIcon.Drag -> {
                line(6, 9, 18, 9)
                line(6, 15, 18, 15)
            }
            ListIcon.Delete -> {
                line(4, 6, 20, 6)
                line(9, 4, 15, 4)
                line(6, 7, 7, 20)
                line(7, 20, 17, 20)
                line(17, 20, 18, 7)
                line(10, 10, 10, 16)
                line(14, 10, 14, 16)
            }
            ListIcon.Up -> {
                line(7, 14, 12, 9)
                line(12, 9, 17, 14)
            }
            ListIcon.Down -> {
                line(7, 10, 12, 15)
                line(12, 15, 17, 10)
            }
            ListIcon.Edit -> {
                line(5, 19, 6, 14)
                line(6, 14, 16, 4)
                line(16, 4, 20, 8)
                line(20, 8, 10, 18)
                line(10, 18, 5, 19)
                line(14, 6, 18, 10)
            }
            ListIcon.Check -> {
                line(5, 12, 10, 17)
                line(10, 17, 19, 7)
            }
            ListIcon.Microphone -> {
                drawRoundRect(color, Offset(9 * unit, 2 * unit), Size(6 * unit, 13 * unit),
                    CornerRadius(3 * unit), style = Stroke(stroke))
                drawArc(color, 0f, 180f, false, Offset(6 * unit, 5 * unit),
                    Size(12 * unit, 14 * unit), style = Stroke(stroke, cap = StrokeCap.Round))
                line(12, 19, 12, 22)
                line(9, 22, 15, 22)
            }
            ListIcon.Stop -> drawRoundRect(color, Offset(6 * unit, 6 * unit), Size(12 * unit, 12 * unit), CornerRadius(2 * unit))
            ListIcon.History -> {
                drawArc(color, 220f, 310f, false, Offset(4 * unit, 4 * unit),
                    Size(16 * unit, 16 * unit), style = Stroke(stroke, cap = StrokeCap.Round))
                line(4, 6, 4, 11)
                line(4, 11, 9, 11)
                line(12, 8, 12, 12)
                line(12, 12, 16, 14)
            }
        }
    }
}

internal fun shoppingListText(items: List<ShoppingItem>, setSuffix: (String) -> String): String = items
    .filterNot { it.isPurchased }
    .joinToString("\n") { item ->
        val amount = item.amount()
        buildString {
            append("• ")
            append(item.displayName)
            if (amount.isNotEmpty()) append(" — ").append(amount)
            item.note?.let { append(" (").append(it).append(")") }
            item.sourceSetName?.let { append(setSuffix(it)) }
        }
    }
