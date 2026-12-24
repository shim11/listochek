package com.vishnya.listochek.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vishnya.listochek.R
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.input.DuplicateDecision
import com.vishnya.listochek.data.input.PossibleDuplicate
import com.vishnya.listochek.data.input.PurchaseDraftRow
import com.vishnya.listochek.data.input.PurchaseRowStatus
import com.vishnya.listochek.data.input.exactMatch
import com.vishnya.listochek.data.input.existingSetPurchase
import com.vishnya.listochek.data.input.normalizeQuantity

@Composable
internal fun PurchasePreviewDialog(preview: PurchasePreview, model: ShoppingListViewModel) {
    if (preview.rows.size == 1 && 0 in preview.potential && preview.rows[0].valid &&
        preview.rows[0].note.isBlank() && preview.recognition == null && preview.rows[0].voiceLanguage == null) {
        CompactDuplicateDialog(preview, model)
        return
    }
    val items by model.items.collectAsStateWithLifecycle()
    Dialog(
        onDismissRequest = model::cancelPurchases,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
                Text(
                    stringResource(R.string.input_preview),
                    Modifier.padding(vertical = 10.dp),
                    style = MaterialTheme.typography.titleLarge,
                )
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (preview.rows.any { it.sourceSet != null }) {
                        item {
                            FlowRow {
                                TextButton(onClick = { model.includeAllSetIngredients(true) }, enabled = !preview.saving) {
                                    Text(stringResource(R.string.set_select_all))
                                }
                                TextButton(onClick = { model.includeAllSetIngredients(false) }, enabled = !preview.saving) {
                                    Text(stringResource(R.string.set_select_none))
                                }
                            }
                        }
                    }
                    preview.recognition?.let { recognition ->
                        item {
                            Text(stringResource(R.string.input_original, preview.original))
                            Text(stringResource(R.string.voice_alternative, recognition.selectedText))
                            TextButton(onClick = { model.useSpeechTranscript(!preview.usingOriginal) },
                                enabled = !preview.saving) {
                                Text(stringResource(if (preview.usingOriginal) R.string.voice_use_alternative
                                    else R.string.voice_use_original))
                            }
                        }
                    }
                    itemsIndexed(preview.rows) { index, row ->
                        val addition = row.toAddition()
                        val sourceSet = row.sourceSet
                        val existing = if (sourceSet != null) addition.existingSetPurchase(items.orEmpty()) else
                            items.orEmpty().filter { addition.exactMatch(it) }.minByOrNull { it.isPurchased }
                        val firstInGroup = index == 0 || preview.rows[index - 1].sourceSet?.id != sourceSet?.id
                        if (sourceSet != null && firstInGroup) {
                            Text(sourceSet.name, style = MaterialTheme.typography.titleMedium)
                            if (row.voiceSpelling != null) {
                                val label = stringResource(R.string.voice_remember_correction)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(row.rememberVoice, { model.rememberSetCorrection(sourceSet.id, it) },
                                        enabled = !preview.saving, modifier = Modifier.semantics { contentDescription = label })
                                    Text(label)
                                }
                            }
                        } else if (sourceSet == null && firstInGroup && preview.rows.any { it.sourceSet != null }) {
                            Text(stringResource(R.string.set_ordinary_group), style = MaterialTheme.typography.titleMedium)
                        }
                        val implicitUnit = existing?.unit ?: stringResource(R.string.input_pieces).takeIf {
                            row.quantity.isNotEmpty() && normalizeQuantity(row.quantity)?.all(Char::isDigit) == true
                        }
                        val setStatus = sourceSet?.let {
                            when (existing?.isPurchased) {
                                true -> R.string.set_already_purchased
                                false -> R.string.set_already_active
                                null -> R.string.set_missing
                            }
                        }
                        androidx.compose.runtime.key(sourceSet?.ingredientId ?: index) {
                            PreviewRow(index, row, implicitUnit.takeIf { sourceSet == null }, preview.saving, model, setStatus,
                                canMergePrevious = index > 0 && preview.rows[index - 1].sourceSet == null,
                                canMergeNext = index < preview.rows.lastIndex && preview.rows[index + 1].sourceSet == null)
                        }
                        preview.noteConflicts[index]?.let { note ->
                            Text(stringResource(R.string.input_note_conflict, note.existing.orEmpty(),
                                note.incoming.orEmpty()), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { model.approvePurchaseNote(index) }, enabled = !preview.saving) {
                                Text(stringResource(R.string.input_confirm_notes))
                            }
                        }
                        if (row.included && index in preview.potential) DuplicateChoices(index, preview, model)
                        HorizontalDivider(Modifier.padding(top = 6.dp))
                    }
                }
                preview.error?.let { error ->
                    Text(
                        preview.conflictName?.let { stringResource(error, it) } ?: stringResource(error),
                        Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.error,
                    )
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = model::cancelPurchases, enabled = !preview.saving) {
                        Text(stringResource(R.string.cancel))
                    }
                    TextButton(onClick = model::confirmPurchases, enabled = preview.canConfirm) {
                        Text(stringResource(R.string.input_add_count, preview.count))
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactDuplicateDialog(preview: PurchasePreview, model: ShoppingListViewModel) {
    val options = preview.availableTargets(0)
    val row = preview.rows.single()
    fun decide(decision: DuplicateDecision) {
        model.decidePurchaseDuplicate(0, decision)
        model.confirmPurchases()
    }

    AlertDialog(
        onDismissRequest = model::cancelPurchases,
        title = { Text(stringResource(R.string.input_duplicate_title)) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.input_duplicate_incoming, previewName(row)))
                for (candidate in options) {
                    Text(stringResource(R.string.input_duplicate_existing, candidate.description()))
                    UnitChange(row, candidate)
                    if (options.size > 1) {
                        TextButton(onClick = { decide(DuplicateDecision.Merge(candidate)) }, enabled = !preview.saving) {
                            Text(stringResource(R.string.input_duplicate_merge))
                        }
                    }
                }
                preview.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = {
            TextButton(onClick = model::cancelPurchases, enabled = !preview.saving) {
                Text(stringResource(R.string.cancel))
            }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.End) {
                options.singleOrNull()?.let { candidate ->
                    TextButton(onClick = { decide(DuplicateDecision.Merge(candidate)) }, enabled = !preview.saving) {
                        Text(stringResource(R.string.input_duplicate_merge))
                    }
                }
                TextButton(onClick = { decide(DuplicateDecision.Separate) }, enabled = !preview.saving) {
                    Text(stringResource(R.string.input_duplicate_separate))
                }
            }
        },
    )
}

@Composable
private fun DuplicateChoices(index: Int, preview: PurchasePreview, model: ShoppingListViewModel) {
    val decision = preview.decisions[index]
    val available = preview.availableTargets(index)
    Column(Modifier.fillMaxWidth().padding(start = 4.dp)) {
        Text(stringResource(R.string.input_duplicate_title), style = MaterialTheme.typography.titleSmall)
        for (candidate in preview.potential[index].orEmpty()) {
            val merge = DuplicateDecision.Merge(candidate)
            Text(candidate.description())
            UnitChange(preview.rows[index], candidate)
            TextButton(onClick = { model.decidePurchaseDuplicate(index, merge) },
                enabled = !preview.saving && candidate in available) {
                Text(stringResource(if (decision == merge) R.string.input_duplicate_merged else R.string.input_duplicate_merge))
            }
        }
        TextButton(onClick = { model.decidePurchaseDuplicate(index, DuplicateDecision.Separate) }, enabled = !preview.saving) {
            Text(stringResource(if (decision == DuplicateDecision.Separate) R.string.input_duplicate_separated
                else R.string.input_duplicate_separate))
        }
    }
}

@Composable
private fun UnitChange(row: PurchaseDraftRow, candidate: PossibleDuplicate) {
    if (row.unit.isNotBlank() && !candidate.unit.isNullOrBlank() && itemNameKey(row.unit) != itemNameKey(candidate.unit)) {
        Text(stringResource(R.string.input_duplicate_use_new_amount), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun PossibleDuplicate.description() = if (amount.isBlank()) name else "$name — $amount"

private fun previewName(row: PurchaseDraftRow): String {
    val amount = listOf(row.quantity, row.unit).filter(String::isNotBlank).joinToString(" ")
    return if (amount.isBlank()) row.name else "${row.name} — $amount"
}

@Composable
private fun PreviewRow(
    index: Int, row: PurchaseDraftRow, implicitUnit: String?, saving: Boolean, model: ShoppingListViewModel,
    setStatus: Int? = null,
    canMergePrevious: Boolean = false,
    canMergeNext: Boolean = false,
) {
    var editing by rememberSaveable(row.original, index) { mutableStateOf(false) }
    var choosingSplit by remember(row.original, index) { mutableStateOf(false) }
    val quantityView = remember { BringIntoViewRequester() }
    LaunchedEffect(editing, row.included) {
        if (editing && row.included && row.sourceSet != null) {
            withFrameNanos { }
            quantityView.bringIntoView()
        }
    }
    val size = LocalAppearance.current.size
    val include = stringResource(R.string.input_include, row.name)
    val unitWithoutAmount = row.unit.isNotBlank() && row.quantity.isBlank() &&
        row.sourceSet == null && !row.templateIngredient
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Checkbox(row.included, onCheckedChange = { model.includePurchase(index, it) },
            enabled = !saving, modifier = Modifier.semantics { contentDescription = include })
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(row.name, style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = size.title, lineHeight = size.title * 1.4f,
            ))
            val amount = if (row.quantity.isBlank()) row.unit.takeUnless { unitWithoutAmount }.orEmpty()
                else listOfNotNull(row.quantity, row.unit.ifBlank { implicitUnit.orEmpty() }.ifBlank { null }).joinToString(" ")
            val status = if (row.voiceLanguage != null && setStatus == null && row.status == PurchaseRowStatus.Catalog) "" else stringResource(setStatus ?: when (row.status) {
                PurchaseRowStatus.Catalog -> R.string.input_known
                PurchaseRowStatus.New -> R.string.input_new
                PurchaseRowStatus.Ambiguous -> R.string.input_ambiguous
            })
            val details = listOf(amount, row.note, status).filter(String::isNotBlank).joinToString(" · ")
            if (details.isNotBlank()) Text(details, style = MaterialTheme.typography.bodySmall.copy(
                fontSize = size.detail, lineHeight = size.detail * 1.4f,
            ), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = { editing = !editing }, enabled = row.included && !saving) {
            ShoppingListIcon(ListIcon.Edit, stringResource(R.string.edit_named_item, row.name))
        }
    }
    if (!row.included) return
    if (editing || row.needsReview && row.voiceLanguage == null) {
        Column(Modifier.fillMaxWidth().padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (row.needsReview) Text(
                stringResource(R.string.input_original, row.original),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (row.sourceSet == null) OutlinedTextField(
                value = row.name, onValueChange = {
                    editing = true
                    model.editPurchaseName(index, it)
                },
                label = { Text(stringResource(R.string.input_name)) },
                singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth(),
            )
            if (row.needsReview) {
                if (row.options.isNotEmpty() || row.setOptions.isNotEmpty()) Text(stringResource(
                    when {
                        row.setOptions.isNotEmpty() -> R.string.set_choose_target
                        row.voiceLanguage != null -> R.string.voice_choose_product
                        else -> R.string.input_options
                    },
                ))
                for (choice in row.options) {
                    TextButton(onClick = { model.selectPurchase(index, choice) }, enabled = !saving) {
                        Text(if (row.setOptions.isEmpty()) choice.name else stringResource(R.string.set_choice_product, choice.name))
                    }
                }
                for (choice in row.setOptions) {
                    TextButton(onClick = { model.selectSetPurchase(index, choice) }, enabled = !saving) {
                        Text(stringResource(R.string.set_choice_template, choice.template.set.name, choice.template.items.size))
                    }
                }
                if (row.productId != null && row.options.isEmpty()) {
                    TextButton(onClick = { model.acceptPurchaseReview(index) }, enabled = !saving) {
                        Text(stringResource(R.string.input_accept_position))
                    }
                } else if (row.setOptions.isEmpty() || row.options.isEmpty()) {
                    TextButton(onClick = { model.selectOwnPurchase(index) },
                        enabled = !saving && row.enteredName.any(Char::isLetter)) {
                        Text(if (row.voiceSpelling == null) stringResource(R.string.input_use_own)
                            else stringResource(R.string.voice_new_named, row.enteredName))
                    }
                }
            }
            if (editing) {
                if (row.voiceLanguage != null && row.sourceSet == null) {
                    val words = row.name.trim().split(Regex("\\s+"))
                    FlowRow {
                        if (words.size > 1) TextButton(onClick = { choosingSplit = true }, enabled = !saving) {
                            Text(stringResource(R.string.voice_split))
                        }
                        if (canMergePrevious) TextButton(onClick = {
                            model.mergePurchase(index, index - 1)
                            editing = true
                        }, enabled = !saving) { Text(stringResource(R.string.voice_merge_previous)) }
                        if (canMergeNext) TextButton(onClick = {
                            model.mergePurchase(index, index + 1)
                            editing = true
                        }, enabled = !saving) { Text(stringResource(R.string.voice_merge_next)) }
                    }
                    if (choosingSplit) AlertDialog(
                        onDismissRequest = { choosingSplit = false },
                        title = { Text(stringResource(R.string.voice_split)) },
                        text = {
                            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                                if (row.quantity.isNotBlank() || row.unit.isNotBlank() || row.note.isNotBlank())
                                    Text(stringResource(R.string.voice_split_details))
                                for (boundary in 1 until words.size) {
                                    TextButton(onClick = {
                                        choosingSplit = false
                                        model.splitPurchase(index, boundary)
                                    }) {
                                        Text(words.take(boundary).joinToString(" ") + " | " + words.drop(boundary).joinToString(" "))
                                    }
                                }
                            }
                        },
                        confirmButton = {},
                        dismissButton = { TextButton(onClick = { choosingSplit = false }) { Text(stringResource(R.string.cancel)) } },
                    )
                }
                OutlinedTextField(
                    row.quantity, { model.editPurchaseQuantity(index, it) },
                    enabled = !saving, label = { Text(stringResource(R.string.input_quantity)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth().bringIntoViewRequester(quantityView),
                    isError = row.quantity.isNotBlank() && normalizeQuantity(row.quantity) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedTextField(
                    row.unit, { model.editPurchaseUnit(index, it) },
                    enabled = !saving, label = { Text(stringResource(R.string.input_unit)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    isError = unitWithoutAmount,
                )
                MeasureUnitMenu(row.unit, !saving) { model.editPurchaseUnit(index, it) }
                OutlinedTextField(
                    row.note, { model.editPurchaseNote(index, it) },
                    enabled = !saving, label = { Text(stringResource(R.string.item_note)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (row.quantity.isNotBlank() && normalizeQuantity(row.quantity) == null ||
                    unitWithoutAmount) {
                    Text(stringResource(R.string.input_invalid_amount), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (editing && row.sourceSet == null && row.voiceSpelling != null && row.productId != null && !row.needsReview) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val label = stringResource(R.string.voice_remember_correction)
            Checkbox(row.rememberVoice, onCheckedChange = { model.rememberVoiceCorrection(index, it) },
                enabled = !saving, modifier = Modifier.semantics { contentDescription = label })
            Text(label, Modifier.weight(1f))
        }
    }
    if (row.alias != null && !row.needsReview) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val label = stringResource(R.string.input_remember_alias, requireNotNull(row.alias))
            Checkbox(row.rememberAlias, onCheckedChange = { model.rememberPurchaseAlias(index, it) },
                enabled = !saving, modifier = Modifier.semantics { contentDescription = label })
            Text(label, Modifier.weight(1f))
        }
    }
}
