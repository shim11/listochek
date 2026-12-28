package com.vishnya.listochek.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vishnya.listochek.R
import com.vishnya.listochek.data.local.PurchaseHistoryEntity
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val HISTORY_PAGE = 40
private val historySorts = listOf(R.string.history_latest, R.string.history_frequent, R.string.history_alphabetical)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PurchaseHistoryScreen(model: ShoppingListViewModel, settings: AppearanceSettings) {
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val byProduct by settings.historyByProduct.collectAsStateWithLifecycle(initialValue = false)
    val busy by model.historyBusy.collectAsStateWithLifecycle()
    val error by model.historyError.collectAsStateWithLifecycle()
    val variants by model.historyVariants.collectAsStateWithLifecycle()
    val noteConflict by model.historyNote.collectAsStateWithLifecycle()
    var selected by rememberSaveable(stateSaver = listSaver<List<String>, String>(save = { it }, restore = { it })) {
        mutableStateOf(emptyList())
    }
    var query by rememberSaveable { mutableStateOf("") }
    var search by remember { mutableStateOf(query) }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var detailsPage by rememberSaveable { mutableIntStateOf(0) }
    var actionMenu by remember { mutableStateOf(false) }
    var orderMenu by remember { mutableStateOf(false) }
    var periodOpen by rememberSaveable { mutableStateOf(false) }
    var today by rememberSaveable { mutableLongStateOf(pickerToday()) }
    var periodStart by rememberSaveable { mutableLongStateOf(0L) }
    var periodEnd by rememberSaveable { mutableLongStateOf(0L) }
    var preset by rememberSaveable { mutableStateOf<HistoryPeriodPreset?>(null) }
    var repeatSelection by rememberSaveable(stateSaver = listSaver<List<String>, String>(save = { it }, restore = { it })) {
        mutableStateOf(emptyList())
    }
    var confirm by remember { mutableStateOf<HistoryDeletion?>(null) }
    var cleared by rememberSaveable { mutableStateOf(false) }
    var localError by rememberSaveable { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf(false) }
    val ready = !busy && !deleting
    val total by remember(model) { model.historyTotal() }.collectAsStateWithLifecycle(initialValue = -1)

    fun toggle(id: String) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun changeView() {
        page = 0
        detailsPage = 0
        expanded = null
    }

    fun close() {
        keyboard?.hide()
        if (ready) model.closeHistory()
    }

    fun deletionAction(operation: suspend () -> Unit) {
        if (!ready) return
        deleting = true
        scope.launch {
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                localError = R.string.history_changed
            } finally {
                deleting = false
            }
        }
    }

    fun preparePeriod(start: Long, end: Long) = deletionAction {
        val count = model.historyCount(start, end)
        if (count > 0) confirm = HistoryDeletion.Period(start, end, count)
        else localError = R.string.history_no_results
    }

    BackHandler {
        if (keyboardVisible) keyboard?.hide() else close()
    }
    LaunchedEffect(query) {
        delay(180)
        if (search != query) {
            changeView()
            search = query
        }
    }

    Surface(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            // На маленьком экране клавиатура оставляет место для поиска,
            // результатов и фиксированной кнопки даже при крупном шрифте.
            val compact = keyboardVisible && maxHeight < 360.dp
            val showHeader = !keyboardVisible || maxHeight >= 220.dp
            Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                if (showHeader) Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = ::close, enabled = ready) { Text(stringResource(R.string.history_back)) }
                    Text(stringResource(R.string.purchase_history), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    Box {
                        IconButton(onClick = { actionMenu = true }, enabled = ready) {
                            ShoppingListIcon(ListIcon.More, stringResource(R.string.list_actions))
                        }
                        DropdownMenu(actionMenu, { actionMenu = false }) {
                            DropdownMenuItem({ Text(stringResource(R.string.history_delete_period)) }, {
                                actionMenu = false
                                keyboard?.hide()
                                today = pickerToday()
                                preset = HistoryPeriodPreset.Month
                                val initial = HistoryPeriodPreset.Month.endingAt(today)
                                periodStart = initial.start
                                periodEnd = initial.end
                                periodOpen = true
                            }, enabled = total > 0)
                            DropdownMenuItem({ Text(stringResource(R.string.history_delete_all)) }, {
                                actionMenu = false
                                keyboard?.hide()
                                preparePeriod(Long.MIN_VALUE, Long.MAX_VALUE)
                            }, enabled = total > 0)
                        }
                    }
                }
                if (!compact) Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(
                        selected = !byProduct, onClick = {
                            changeView()
                            scope.launch { settings.selectHistoryMode(false) }
                        }, label = { Text(stringResource(R.string.history_dates)) }, modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    FilterChip(
                        selected = byProduct, onClick = {
                            changeView()
                            scope.launch { settings.selectHistoryMode(true) }
                        }, label = { Text(stringResource(R.string.history_products)) }, modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.history_search)) })
                if (byProduct && !compact) Box {
                    TextButton(onClick = { orderMenu = true }) { Text(stringResource(historySorts[sort])) }
                    DropdownMenu(orderMenu, { orderMenu = false }) {
                        historySorts.forEachIndexed { index, label ->
                            DropdownMenuItem({ Text(stringResource(label)) }, {
                                orderMenu = false
                                sort = index
                                changeView()
                            })
                        }
                    }
                }

                // Room повторно читает только запрошенное окно. При поиске прежняя
                // подписка отменяется, а раскрытая группа имеет собственное окно.
                val dates by remember(search, page, byProduct) {
                    if (byProduct) kotlinx.coroutines.flow.flowOf(emptyList()) else model.historyDates(search, HISTORY_PAGE + 1, page * HISTORY_PAGE)
                }.collectAsStateWithLifecycle(initialValue = null)
                val groups by remember(search, sort, page, byProduct) {
                    if (!byProduct) kotlinx.coroutines.flow.flowOf(emptyList()) else model.historyGroups(search, sort, HISTORY_PAGE + 1, page * HISTORY_PAGE)
                }.collectAsStateWithLifecycle(initialValue = null)
                val details by remember(expanded, detailsPage) {
                    expanded?.let { model.historyPurchases(it, HISTORY_PAGE + 1, detailsPage * HISTORY_PAGE) } ?: kotlinx.coroutines.flow.flowOf(emptyList())
                }.collectAsStateWithLifecycle(initialValue = null)
                if (model.sync != null) {
                    LaunchedEffect(dates, groups, details) {
                        model.sync.logUi("ui_history",
                            "rows=${if (byProduct) groups?.size else dates?.size} details=${details?.size}")
                    }
                }
                val localDates = remember(dates) {
                    dates.orEmpty().take(HISTORY_PAGE).groupBy { localMidnight(it.purchasedAt) }
                }
                val listState = rememberLazyListState()
                LaunchedEffect(page, search, byProduct, sort) { listState.scrollToItem(0) }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState) {
                    val hasRows = if (byProduct) groups?.isNotEmpty() else dates?.isNotEmpty()
                    if (hasRows == false && total >= 0) item {
                        val status = when {
                            total == 0 && cleared -> R.string.history_cleared
                            total == 0 -> R.string.history_empty
                            else -> R.string.history_no_results
                        }
                        Text(stringResource(status), Modifier.padding(vertical = 16.dp))
                    }
                    if (!byProduct) {
                        localDates.forEach { (day, purchases) ->
                            item(key = day) {
                                Text(historyDate(day), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                            }
                            items(purchases, key = { it.id }) { row ->
                                HistoryPurchaseRow(row, false, row.id in selected, ready, { toggle(row.id) }) {
                                    confirm = HistoryDeletion.Single(row)
                                }
                            }
                        }
                    } else {
                        groups.orEmpty().take(HISTORY_PAGE).forEach { group ->
                            val row = group.latest
                            item(key = row.groupKey) {
                                val open = expanded == row.groupKey
                                val toggleLabel = stringResource(if (open) R.string.history_collapse_group
                                    else R.string.history_expand_group)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Row(
                                        Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClickLabel = toggleLabel) {
                                            expanded = row.groupKey.takeUnless { open }
                                            detailsPage = 0
                                        }.padding(vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(row.displayName, fontSize = LocalAppearance.current.size.title)
                                            if (!open) {
                                                val count = pluralStringResource(
                                                    R.plurals.history_purchase_count, group.purchaseCount.toInt(), group.purchaseCount,
                                                )
                                                Text(
                                                    listOf(count, compactHistoryDate(row.purchasedAt), row.historyAmount())
                                                        .filter { it.isNotEmpty() }.joinToString(" · "),
                                                    fontSize = LocalAppearance.current.size.detail,
                                                )
                                            }
                                        }
                                        Icon(
                                            painterResource(R.drawable.ic_expand_more), toggleLabel,
                                            Modifier.padding(horizontal = 6.dp).size(24.dp)
                                                .rotate(if (open) 180f else 0f),
                                        )
                                    }
                                    if (!open) HistorySelect(row.id in selected, ready) { toggle(row.id) }
                                }
                                HorizontalDivider()
                            }
                            if (expanded == row.groupKey) {
                                items(details.orEmpty().filter { it.groupKey == expanded }.take(HISTORY_PAGE),
                                    key = { it.id }) { purchase ->
                                    HistoryPurchaseRow(purchase, true, purchase.id in selected, ready, { toggle(purchase.id) }) {
                                        confirm = HistoryDeletion.Single(purchase)
                                    }
                                }
                                if (detailsPage > 0 || details.orEmpty().size > HISTORY_PAGE) item(key = "detail-more") {
                                    HistoryPageButtons(detailsPage > 0, details.orEmpty().size > HISTORY_PAGE,
                                        previous = { detailsPage-- }, next = { detailsPage++ })
                                }
                            }
                        }
                    }
                    val hasNext = ((if (byProduct) groups?.size else dates?.size) ?: 0) > HISTORY_PAGE
                    if (page > 0 || hasNext) item(key = "history-more") {
                        HistoryPageButtons(page > 0, hasNext, previous = { page-- }, next = { page++ })
                    }
                }
                Button(onClick = {
                    keyboard?.hide()
                    repeatSelection = selected
                    model.repeatHistory(repeatSelection)
                }, enabled = selected.isNotEmpty() && ready, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.history_add, selected.size))
                }
            }
        }
    }

    if (periodOpen && confirm == null && localError == 0) {
        val earliest by remember(model) { model.earliestPurchase() }.collectAsStateWithLifecycle(initialValue = null)
        HistoryPeriodDialog(
            today, earliest?.let { pickerToday(now = it) }, HistoryPeriod(periodStart, periodEnd), preset, ready,
            onChange = { updated, choice ->
                periodStart = updated.start
                periodEnd = updated.end
                preset = choice
            },
            close = { if (ready) periodOpen = false },
            submit = { preparePeriod(pickerDayStart(periodStart), pickerDayStart(periodEnd, nextDay = true)) },
        )
    }
    confirm?.let { pending ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(when (pending) {
                is HistoryDeletion.Single -> R.string.history_delete
                is HistoryDeletion.Period -> if (pending.start == Long.MIN_VALUE) R.string.history_delete_all
                    else R.string.history_delete_period
            })) },
            text = { Text(when (pending) {
                is HistoryDeletion.Single -> pending.purchase.displayName
                is HistoryDeletion.Period -> stringResource(R.string.history_delete_count, pending.count)
            }) },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    deletionAction {
                        when (pending) {
                            is HistoryDeletion.Single -> {
                                model.deleteHistoryPurchase(pending.purchase.id)
                                selected = selected - pending.purchase.id
                            }
                            is HistoryDeletion.Period -> {
                                model.deleteHistoryPeriod(pending.start, pending.end)
                                periodOpen = false
                                val existing = model.existingHistoryIds(selected)
                                selected = selected.filter { it in existing }
                                changeView()
                                cleared = true
                            }
                        }
                    }
                }) { Text(stringResource(R.string.history_confirm_delete)) }
            },
        )
    }
    if (variants.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = model::clearHistoryDialog,
            title = { Text(variants.first().displayName) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.history_repeat_question))
                    variants.forEach { row ->
                        OutlinedCard(
                            onClick = {
                                val rejected = variants.filter { it.id != row.id }.map { it.id }.toSet()
                                repeatSelection = repeatSelection.filter { it !in rejected }
                                model.repeatHistory(repeatSelection, continuing = true)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(row.historyAmount().ifBlank { stringResource(R.string.history_amount_unspecified) },
                                        style = MaterialTheme.typography.titleMedium)
                                    row.note?.takeIf { it.isNotBlank() }?.let { Text(it) }
                                    row.sourceSetName?.let { Text(stringResource(R.string.set_item_source, it)) }
                                }
                                Text("›", Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = model::clearHistoryDialog) { Text(stringResource(R.string.cancel)) } },
        )
    }
    noteConflict?.let { conflict ->
        AlertDialog(
            onDismissRequest = model::clearHistoryDialog,
            title = { Text(stringResource(R.string.history_note_conflict)) },
            text = { Text(listOfNotNull(conflict.note.existing, conflict.note.incoming).joinToString("\n")) },
            dismissButton = { TextButton(onClick = model::clearHistoryDialog) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = { model.approveHistoryNote(repeatSelection, conflict) }) {
                    Text(stringResource(R.string.history_merge_notes))
                }
            },
        )
    }
    if (error != null || localError != 0) {
        val dismiss = { localError = 0; model.clearHistoryDialog() }
        AlertDialog(onDismissRequest = dismiss,
            text = { Text(stringResource(error ?: localError)) },
            confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.history_back)) } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoryPageButtons(hasPrevious: Boolean, hasNext: Boolean, previous: () -> Unit, next: () -> Unit) {
    FlowRow {
        if (hasPrevious) TextButton(onClick = previous) { Text(stringResource(R.string.history_previous)) }
        if (hasNext) TextButton(onClick = next) { Text(stringResource(R.string.history_more)) }
    }
}

private sealed interface HistoryDeletion {
    data class Single(val purchase: PurchaseHistoryEntity) : HistoryDeletion
    data class Period(val start: Long, val end: Long, val count: Int) : HistoryDeletion
}

@Composable
private fun HistoryPurchaseRow(
    row: PurchaseHistoryEntity, showDate: Boolean, selected: Boolean, enabled: Boolean,
    toggle: () -> Unit, delete: () -> Unit,
) {
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val indent = if (showDate) Modifier.padding(start = 8.dp).drawBehind {
        drawLine(lineColor, Offset.Zero, Offset(0f, size.height), strokeWidth = 1.dp.toPx())
    }.padding(start = 10.dp) else Modifier
    Row(indent, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(if (showDate) compactHistoryDate(row.purchasedAt) else row.displayName,
                fontSize = LocalAppearance.current.size.title)
            val details = listOfNotNull(row.historyAmount().takeIf { it.isNotEmpty() }, row.note)
            if (details.isNotEmpty()) Text(details.joinToString(" · "), fontSize = LocalAppearance.current.size.detail)
            row.sourceSetName?.let {
                Text(stringResource(R.string.set_item_source, it), fontSize = LocalAppearance.current.size.detail)
            }
        }
        IconButton(onClick = delete, enabled = enabled) {
            ShoppingListIcon(ListIcon.Delete, stringResource(R.string.history_delete))
        }
        HistorySelect(selected, enabled, toggle)
    }
    if (!showDate) HorizontalDivider()
}

@Composable
private fun HistorySelect(selected: Boolean, enabled: Boolean, toggle: () -> Unit) {
    IconButton(onClick = toggle, enabled = enabled) {
        ShoppingListIcon(
            if (selected) ListIcon.Check else ListIcon.Add,
            stringResource(if (selected) R.string.history_deselect else R.string.history_select),
        )
    }
}

private fun PurchaseHistoryEntity.historyAmount() = listOfNotNull(quantity, unit).joinToString(" ")

private fun historyDate(time: Long) = DateFormat.getDateInstance(DateFormat.FULL).format(Date(time))

private fun localMidnight(time: Long): Long = Calendar.getInstance().apply {
    timeInMillis = time
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis


