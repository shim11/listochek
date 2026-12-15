package com.vishnya.listochek.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.vishnya.listochek.R

@Composable
internal fun MeasureUnitMenu(current: String, enabled: Boolean, compact: Boolean = false, onPick: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val label = stringResource(R.string.input_pick_unit)
        if (compact) {
            IconButton(onClick = { expanded = true }, enabled = enabled) {
                ShoppingListIcon(ListIcon.More, label)
            }
        } else {
            TextButton(onClick = { expanded = true }, enabled = enabled) { Text(label) }
        }
        DropdownMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            for ((value, label) in units) {
                if (value == current) continue
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                    expanded = false
                    onPick(value)
                })
            }
        }
    }
}

private val units = listOf(
    "шт." to R.string.unit_piece, "кг" to R.string.unit_kilogram,
    "г" to R.string.unit_gram, "л" to R.string.unit_liter, "мл" to R.string.unit_milliliter,
    "пач." to R.string.unit_pack, "уп." to R.string.unit_package,
    "бут." to R.string.unit_bottle, "банк." to R.string.unit_jar,
    "зубч." to R.string.unit_clove, "пуч." to R.string.unit_bunch,
    "гол." to R.string.unit_head, "кор." to R.string.unit_box,
    "пак." to R.string.unit_bag, "кочан" to R.string.unit_cabbage,
    "рул." to R.string.unit_roll, "тюб." to R.string.unit_tube,
    "плит." to R.string.unit_bar,
)
