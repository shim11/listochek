package com.vishnya.listochek.ui

import android.text.format.DateFormat
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vishnya.listochek.R
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.cleanItemName
import java.util.Date

@Composable
internal fun ShoppingItemEditor(
    state: ShoppingItemEditorState,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String) -> Unit,
    onDelete: () -> Unit,
    onRestore: () -> Unit,
    onShowDuplicate: (ShoppingItem) -> Unit,
    onChange: () -> Unit,
) = key(state.item.id) {
    val item = state.item
    var name by rememberSaveable { mutableStateOf(item.displayName) }
    var quantity by rememberSaveable { mutableStateOf(item.quantity.orEmpty()) }
    var unit by rememberSaveable { mutableStateOf(item.unit.orEmpty()) }
    var note by rememberSaveable { mutableStateOf(item.note.orEmpty()) }
    var showMetadata by rememberSaveable { mutableStateOf(false) }
    val dismiss by rememberUpdatedState(onDismiss)
    val duplicate = state.duplicate
    val enabled = !state.saving
    val hasChanges = name != item.displayName || quantity != item.quantity.orEmpty() ||
        unit != item.unit.orEmpty() || note != item.note.orEmpty()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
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
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(stringResource(R.string.edit_item), style = MaterialTheme.typography.titleLarge)
                            OutlinedTextField(
                                value = name,
                                onValueChange = {
                                    name = it
                                    onChange()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = enabled,
                                label = { Text(stringResource(R.string.item_name)) },
                                singleLine = true,
                                isError = duplicate != null,
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Sentences,
                                    imeAction = ImeAction.Next,
                                ),
                            )
                            if (duplicate != null) {
                                val message = if (duplicate.isPurchased) {
                                    R.string.duplicate_purchased
                                } else {
                                    R.string.duplicate_active
                                }
                                Text(
                                    stringResource(message, duplicate.displayName),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                TextButton(onClick = { onShowDuplicate(duplicate) }) {
                                    Text(stringResource(R.string.show_item))
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = quantity,
                                    onValueChange = {
                                        quantity = it
                                        onChange()
                                    },
                                    modifier = Modifier.weight(1f),
                                    enabled = enabled,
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
                                        unit = it
                                        onChange()
                                    },
                                    modifier = Modifier.weight(1f),
                                    enabled = enabled,
                                    label = { Text(stringResource(R.string.item_unit)) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                )
                            }
                            OutlinedTextField(
                                value = note,
                                onValueChange = {
                                    note = it
                                    onChange()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = enabled,
                                label = { Text(stringResource(R.string.item_note)) },
                                maxLines = 3,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                            )
                            if (state.saveFailed) {
                                Text(stringResource(R.string.save_error), color = MaterialTheme.colorScheme.error)
                            }
                            TextButton(onClick = { showMetadata = !showMetadata }) {
                                Text(stringResource(R.string.item_metadata), modifier = Modifier.padding(end = 4.dp))
                                ShoppingListIcon(if (showMetadata) ListIcon.Up else ListIcon.Down)
                            }
                            if (showMetadata) ItemMetadata(item)
                            if (item.isPurchased) {
                                TextButton(onClick = onRestore, enabled = enabled && !hasChanges) {
                                    Text(stringResource(R.string.return_to_list))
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
                                onClick = { onSave(name, quantity, unit, note) },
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
}

@Composable
private fun ItemMetadata(item: ShoppingItem) {
    val context = LocalContext.current
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    fun format(timestamp: Long): String {
        val date = Date(timestamp)
        return DateFormat.getDateFormat(context).format(date) + " " +
            DateFormat.getTimeFormat(context).format(date)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.item_local_author), style = style, color = color)
        item.createdAt?.let {
            Text(stringResource(R.string.item_created, format(it)), style = style, color = color)
        }
        item.updatedAt?.let {
            Text(stringResource(R.string.item_updated, format(it)), style = style, color = color)
        }
    }
}
