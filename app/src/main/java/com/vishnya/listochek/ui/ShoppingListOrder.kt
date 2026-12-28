package com.vishnya.listochek.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.vishnya.listochek.R
import com.vishnya.listochek.data.ShoppingItem
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal val DragHandleSize = 48.dp
internal val HandleInset = 4.dp

@Composable
internal fun ShoppingItems(
    active: List<ShoppingItem>,
    purchased: List<ShoppingItem>,
    loaded: Boolean,
    showPurchased: Boolean,
    onPurchasedSectionClick: () -> Unit,
    onClearPurchased: () -> Unit,
    clearPurchasedEnabled: Boolean,
    departments: List<ShoppingDepartment>,
    pendingMove: ShoppingItemMove?,
    reveal: ShoppingItemReveal?,
    onRevealShown: (ShoppingItemReveal) -> Unit,
    onMove: (ShoppingItem, String) -> Unit,
    onToggle: (ShoppingItem) -> Unit,
    onEdit: (ShoppingItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val showDragHandles = !LocalAppearance.current.shopping
    val listState = rememberLazyListState()
    var previousMode by remember { mutableStateOf(showDragHandles) }
    LaunchedEffect(showDragHandles) {
        if (previousMode != showDragHandles) {
            listState.scrollToItem(0)
            previousMode = showDragHandles
        }
    }
    var drag by remember { mutableStateOf<ShoppingItemDrag?>(null) }
    var highlight by remember { mutableStateOf<ShoppingItemReveal?>(null) }
    val pending = pendingMove?.takeIf { move ->
        showDragHandles && active.any { it.id == move.id && it.sortKey == move.originalSortKey }
    }
    val movingId = drag?.id ?: pending?.id
    val targetId = drag?.targetId ?: pending?.targetId
    val ordered = remember(active, movingId, targetId, showDragHandles) {
        if (showDragHandles) active.moveTo(movingId, targetId) else active
    }
    val currentActive by rememberUpdatedState(active)
    val currentMove by rememberUpdatedState(onMove)
    val allowDrag by rememberUpdatedState(showDragHandles && pendingMove == null)
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val handleWidth = with(density) { DragHandleSize.toPx() }
    val handleInset = with(density) { HandleInset.toPx() }
    val edge = with(density) { 56.dp.toPx() }
    val maxSpeed = with(density) { 840.dp.toPx() }
    val draggedId = drag?.id
    // При вставке сверху LazyColumn удерживает старый ключ. Проверяем положение
    // до измерения новых строк и меняем якорь только для новых UUID.
    var previousIds by remember { mutableStateOf<Set<String>?>(null) }
    val ids = remember(active, purchased) { (active + purchased).mapTo(mutableSetOf()) { it.id } }
    val previous = previousIds
    val atStart by remember {
        androidx.compose.runtime.derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }
    androidx.compose.runtime.SideEffect {
        if (loaded && showDragHandles && previous != null && atStart && !listState.isScrollInProgress &&
            movingId == null && reveal == null && active.any { it.id !in previous }) {
            listState.requestScrollToItem(0)
        }
        previousIds = ids.takeIf { loaded }
    }
    val firstId = ordered.firstOrNull()?.id
    val revealed = loaded && reveal?.let { firstId == it.id && ordered.take(it.rows.size) == it.rows } == true
    LaunchedEffect(reveal, revealed) {
        if (reveal == null || !revealed) return@LaunchedEffect
        val departmentIndex = departments.indexOfFirst { group -> group.items.any { it.id == reveal.id } }
        val offset = departments.take(departmentIndex.coerceAtLeast(0)).sumOf { it.items.size + 1 }
        listState.scrollToItem(offset)
        highlight = reveal.takeIf { it.highlightIds.isNotEmpty() }
        onRevealShown(reveal)
    }

    LaunchedEffect(highlight) {
        if (highlight != null) {
            delay(1_500) // Только длительность подсветки.
            highlight = null
        }
    }

    LaunchedEffect(draggedId, showDragHandles, edge, maxSpeed) {
        if (!showDragHandles) {
            drag = null
            return@LaunchedEffect
        }
        if (draggedId == null) return@LaunchedEffect
        var lastFrame = withFrameNanos { it }
        while (true) {
            val frame = withFrameNanos { it }
            val elapsed = ((frame - lastFrame) / 1_000_000_000f).coerceAtMost(0.05f)
            lastFrame = frame
            val current = drag ?: break
            val rows = currentActive
            if (rows.none { it.id == current.id }) {
                drag = null
                break
            }
            val layout = listState.layoutInfo
            val edgeSize = edge.coerceAtMost((layout.viewportEndOffset - layout.viewportStartOffset) / 2f)
            if (edgeSize > 0f) {
                val fromTop = (current.pointerY - layout.viewportStartOffset) / edgeSize
                val fromBottom = (layout.viewportEndOffset - current.pointerY) / edgeSize
                val direction = (1f - fromBottom).coerceIn(0f, 1f) - (1f - fromTop).coerceIn(0f, 1f)
                // Внизу останавливаемся на активных строках, даже если «Куплено» развёрнуто.
                val lastActive = layout.visibleItemsInfo.lastOrNull { it.index == rows.lastIndex }
                val distance = direction * maxSpeed * elapsed
                val scroll = if (distance > 0f && lastActive != null) {
                    minOf(distance, (lastActive.offset + lastActive.size - layout.viewportEndOffset).coerceAtLeast(0).toFloat())
                } else {
                    distance
                }
                if (scroll != 0f) listState.scrollBy(scroll)
            }
            val latest = drag ?: break
            val target = listState.targetFor(latest, rows)
            if (target != latest.targetId) {
                // LazyColumn обычно сохраняет ключ первой строки, а при перестановке нужен тот же экранный участок.
                listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                drag = latest.copy(targetId = target)
            }
        }
    }

    Box(
        modifier.clipToBounds().pointerInput(listState, rtl, handleWidth, handleInset) {
            // Обработчик живёт на списке, даже когда перетаскиваемая строка выходит за пределы экрана.
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val inHandleColumn = if (rtl) down.position.x < handleWidth else down.position.x >= size.width - handleWidth
                if (!allowDrag || !inHandleColumn || currentActive.size < 2) return@awaitEachGesture
                val row = listState.layoutInfo.visibleItemsInfo.firstOrNull {
                    val center = it.offset + handleInset + handleWidth / 2f
                    abs(down.position.y - center) <= handleWidth / 2f
                } ?: return@awaitEachGesture
                val item = currentActive.getOrNull(row.index)?.takeIf { it.id == row.key }
                    ?: return@awaitEachGesture
                down.consume()
                try {
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes
                            .firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        change.consume()
                        if (!change.pressed) {
                            val current = drag ?: break
                            val target = listState.targetFor(current.copy(pointerY = change.position.y), currentActive)
                            if (target != current.id) currentMove(item, target)
                            break
                        }
                        val current = drag
                        if (current != null) {
                            drag = current.copy(pointerY = change.position.y)
                        } else if (abs(change.position.y - down.position.y) > viewConfiguration.touchSlop) {
                            drag = ShoppingItemDrag(item.id, item.id, row.size, down.position.y - row.offset, change.position.y)
                        }
                    }
                } finally {
                    drag = null
                }
            }
        },
    ) {
        val up = stringResource(R.string.move_up)
        val down = stringResource(R.string.move_down)
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            if (!loaded) return@LazyColumn
            if (active.isEmpty()) {
                item(key = "empty") {
                    val message = if (purchased.isEmpty()) R.string.shopping_list_empty else R.string.all_purchased
                    Text(
                        text = stringResource(message),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp, horizontal = 4.dp),
                    )
                }
            }
            departments.forEach { group ->
                item(key = "department:${group.id}") {
                    Text(
                        group.label,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp).semantics { heading() },
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = LocalAppearance.current.size.detail,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                items(group.items, key = { it.id }) { item ->
                    ShoppingItemRow(
                        item, onToggle, onEdit, showPencil = true,
                        modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
                            .highlighted(item, highlight),
                    )
                }
            }
            if (showDragHandles) itemsIndexed(ordered, key = { _, item -> item.id }) { index, item ->
                val current = drag
                if (current?.id == item.id) {
                    Spacer(Modifier.fillMaxWidth().height(with(density) { current.height.toDp() }))
                } else {
                    val actions = if (pendingMove == null && current == null) {
                        buildList {
                            ordered.getOrNull(index - 1)?.let { neighbor ->
                                add(CustomAccessibilityAction(up) {
                                    onMove(item, neighbor.id)
                                    true
                                })
                            }
                            ordered.getOrNull(index + 1)?.let { neighbor ->
                                add(CustomAccessibilityAction(down) {
                                    onMove(item, neighbor.id)
                                    true
                                })
                            }
                        }
                    } else {
                        emptyList()
                    }
                    ShoppingItemRow(
                        item, onToggle, onEdit,
                        modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
                            .highlighted(item, highlight),
                        showDragHandle = true,
                        moveActions = actions,
                    )
                }
            }
            if (purchased.isNotEmpty()) {
                item(key = "purchased") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            TextButton(onClick = onPurchasedSectionClick) {
                                Text(stringResource(R.string.purchased_count, purchased.size), Modifier.weight(1f, fill = false))
                                Spacer(Modifier.width(8.dp))
                                ShoppingListIcon(
                                    if (showPurchased) ListIcon.Up else ListIcon.Down,
                                    stringResource(if (showPurchased) R.string.hide_purchased else R.string.show_purchased),
                                )
                            }
                        }
                        IconButton(onClick = onClearPurchased, enabled = clearPurchasedEnabled) {
                            ShoppingListIcon(ListIcon.Delete, stringResource(R.string.clear_purchased),
                                tint = if (clearPurchasedEnabled) null else LocalContentColor.current)
                        }
                    }
                }
                if (showPurchased) {
                    items(purchased, key = { it.id }) { item ->
                        ShoppingItemRow(item, onToggle, onEdit, showPencil = !showDragHandles)
                    }
                }
            }
        }
        val current = drag
        val lifted = current?.let { active.firstOrNull { item -> item.id == it.id } }
        if (current != null && lifted != null) {
            ShoppingItemRow(
                lifted, {}, {},
                modifier = Modifier
                    .offset { IntOffset(0, current.top.roundToInt()) }
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .clearAndSetSemantics { hideFromAccessibility() },
                showDragHandle = true,
            )
        }
    }
}

@Composable
private fun Modifier.highlighted(item: ShoppingItem, reveal: ShoppingItemReveal?): Modifier =
    if (reveal?.highlightIds?.contains(item.id) == true) background(MaterialTheme.colorScheme.tertiaryContainer)
    else this

private data class ShoppingItemDrag(
    val id: String,
    val targetId: String,
    val height: Int,
    val grabOffset: Float,
    val pointerY: Float,
) {
    val top: Float get() = pointerY - grabOffset
}

private fun LazyListState.targetFor(drag: ShoppingItemDrag, active: List<ShoppingItem>): String {
    val slot = active.indexOfFirst { it.id == drag.targetId }
    if (slot < 0) return drag.id
    val visible = layoutInfo.visibleItemsInfo
    // При быстрой смене порядка даём LazyColumn сначала применить новую раскладку.
    val measuredSlot = visible.firstOrNull { it.key == drag.id }?.index
    if (measuredSlot != null && measuredSlot != slot) return drag.targetId
    val center = drag.top + drag.height / 2f
    val above = visible.firstOrNull { it.index < slot && center < it.offset + it.size / 2f }
    val below = visible.lastOrNull {
        it.index > slot && it.index < active.size && center > it.offset + it.size / 2f
    }
    return (above ?: below)?.let { active[it.index].id } ?: drag.targetId
}

private fun List<ShoppingItem>.moveTo(id: String?, targetId: String?): List<ShoppingItem> {
    if (id == null || targetId == null || id == targetId) return this
    val from = indexOfFirst { it.id == id }
    val to = indexOfFirst { it.id == targetId }
    if (from < 0 || to < 0) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}
