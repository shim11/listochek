package com.vishnya.listochek.ui

import android.content.Intent
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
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

@Composable
internal fun ShoppingListScreen(viewModel: ShoppingListViewModel) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val editor by viewModel.editor.collectAsStateWithLifecycle()
    val pendingMove by viewModel.move.collectAsStateWithLifecycle()
    val (active, purchased) = remember(items) { items.orEmpty().partition { !it.isPurchased } }
    var showPurchased by rememberSaveable { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val view = LocalView.current
    val keyboard = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }

    val noticeMessage = notice?.let { current ->
        current.itemName?.let { stringResource(current.message, it) } ?: stringResource(current.message)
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

    Scaffold(
        modifier = Modifier.imePadding(),
        snackbarHost = { SnackbarHost(snackbar) },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f),
                )
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        ShoppingListIcon(ListIcon.More, stringResource(R.string.list_actions))
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.share_list)) },
                            enabled = active.isNotEmpty(),
                            onClick = {
                                showMenu = false
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, shoppingListText(active))
                                }
                                context.startActivity(Intent.createChooser(send, null))
                            },
                        )
                    }
                }
            }

            OutlinedTextField(
                value = draft,
                onValueChange = viewModel::changeDraft,
                modifier = Modifier.fillMaxWidth().focusRequester(inputFocus),
                placeholder = { Text(stringResource(R.string.new_item)) },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { viewModel.addItem() }),
                trailingIcon = {
                    IconButton(
                        enabled = cleanItemName(draft).isNotEmpty(),
                        onClick = {
                            viewModel.addItem()
                            inputFocus.requestFocus()
                            keyboard?.show()
                        },
                    ) {
                        ShoppingListIcon(ListIcon.Add, stringResource(R.string.add_item))
                    }
                },
            )
            ShoppingItems(
                active = active,
                purchased = purchased,
                loaded = items != null,
                showPurchased = showPurchased,
                onPurchasedSectionClick = { showPurchased = !showPurchased },
                showDragHandles = true,
                pendingMove = pendingMove,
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
    editor?.let { state ->
        ShoppingItemEditor(
            state = state,
            onDismiss = viewModel::closeEditor,
            onSave = viewModel::saveItem,
            onDelete = viewModel::deleteItem,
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
    moveActions: List<CustomAccessibilityAction> = emptyList(),
) {
    val toggleLabel = stringResource(
        if (item.isPurchased) R.string.return_to_list else R.string.mark_purchased,
    )
    val editLabel = stringResource(R.string.edit_item)
    Column(modifier) {
        Box(Modifier.fillMaxWidth().heightIn(min = DragHandleSize)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = if (showDragHandle) DragHandleSize else 0.dp)
                    .heightIn(min = 56.dp)
                    .semantics {
                        toggleableState = if (item.isPurchased) ToggleableState.On else ToggleableState.Off
                    }
                    .clickable(role = Role.Checkbox, onClickLabel = toggleLabel) { onToggle(item) }
                    .padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = item.isPurchased, onCheckedChange = null)
                ShoppingItemLabel(
                    item,
                    modifier = Modifier.weight(1f).padding(start = 14.dp),
                    nameModifier = Modifier.combinedClickable(
                        onClickLabel = toggleLabel,
                        onLongClickLabel = editLabel,
                        onClick = { onToggle(item) },
                        onLongClick = { onEdit(item) },
                    ),
                )
            }
            if (showDragHandle) {
                val description = stringResource(R.string.drag_item, item.displayName)
                Box(
                    modifier = Modifier.align(Alignment.CenterEnd).size(DragHandleSize).semantics {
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
    Column(modifier) {
        Text(
            text = item.displayName,
            modifier = nameModifier,
            style = MaterialTheme.typography.bodyLarge,
            color = if (item.isPurchased) scheme.onSurfaceVariant else scheme.onSurface,
            textDecoration = if (item.isPurchased) TextDecoration.LineThrough else TextDecoration.None,
        )
        val details = listOfNotNull(item.amount().ifEmpty { null }, item.note).joinToString(" · ")
        if (details.isNotEmpty()) {
            Text(details, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal enum class ListIcon { Add, More, Drag, Up, Down, Delete }

@Composable
internal fun ShoppingListIcon(icon: ListIcon, description: String? = null) {
    val color = when (icon) {
        ListIcon.Drag -> MaterialTheme.colorScheme.onSurfaceVariant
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
            ListIcon.More -> for (y in 6..18 step 6) {
                drawCircle(color, radius = 1.6f * unit, center = Offset(12 * unit, y * unit))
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
        }
    }
}

internal fun shoppingListText(items: List<ShoppingItem>): String = items
    .filterNot { it.isPurchased }
    .joinToString("\n") { item ->
        val amount = item.amount()
        buildString {
            append("• ")
            append(item.displayName)
            if (amount.isNotEmpty()) append(" — ").append(amount)
            item.note?.let { append(" (").append(it).append(")") }
        }
    }
