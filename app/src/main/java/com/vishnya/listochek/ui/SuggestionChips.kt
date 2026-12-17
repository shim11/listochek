package com.vishnya.listochek.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.vishnya.listochek.R
import com.vishnya.listochek.data.catalog.SuggestionState

internal data class SuggestionChip(
    val key: String,
    val label: String,
    val state: SuggestionState = SuggestionState.NEW,
    val remove: Boolean = false,
    val onClick: (() -> Unit)? = null,
    val productSet: Boolean = false,
)

@Composable
internal fun SuggestionChips(
    chips: List<SuggestionChip>,
    modifier: Modifier = Modifier,
    maxRows: Int = Int.MAX_VALUE,
) {
    SubcomposeLayout(modifier) { constraints ->
        val gap = 6.dp.roundToPx()
        val width = constraints.maxWidth
        val placed = mutableListOf<Triple<androidx.compose.ui.layout.Placeable, Int, Int>>()
        var x = 0
        var y = 0
        var rowHeight = 0
        var row = 1
        for (chip in chips) {
            val measurable = subcompose(chip.key) { CompactChip(chip) }.single()
            val chipConstraints = if (maxRows == Int.MAX_VALUE) Constraints(maxWidth = width) else Constraints()
            val placeable = measurable.measure(chipConstraints)
            // В основном списке пропускаем длинную подсказку целиком. В редакторе
            // полный текст может переноситься внутри кнопки, а сам блок прокручивается.
            if (placeable.width > width) continue
            if (x > 0 && x + placeable.width > width) {
                if (row == maxRows) break
                row++
                x = 0
                y += rowHeight + gap
                rowHeight = 0
            }
            if (y + placeable.height > constraints.maxHeight) break
            placed.add(Triple(placeable, x, y))
            x += placeable.width + gap
            rowHeight = maxOf(rowHeight, placeable.height)
        }
        layout(width, (y + rowHeight).coerceIn(constraints.minHeight, constraints.maxHeight)) {
            placed.forEach { (chip, left, top) -> chip.placeRelative(left, top) }
        }
    }
}

@Composable
private fun CompactChip(chip: SuggestionChip) {
    val onClick = chip.onClick
    val action = if (onClick == null) Modifier else Modifier.clickable(
        onClickLabel = if (chip.remove) stringResource(R.string.remove_alias) else null,
        role = Role.Button,
        onClick = onClick,
    )
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (chip.productSet) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            modifier = action.heightIn(min = 40.dp).padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (chip.productSet) {
                ShoppingListIcon(ListIcon.ProductSet, stringResource(R.string.set_suggestion))
            } else when (chip.state) {
                SuggestionState.ACTIVE -> ShoppingListIcon(
                    ListIcon.Check,
                    stringResource(R.string.suggestion_active),
                    tint = MaterialTheme.colorScheme.primary,
                )
                SuggestionState.PURCHASED -> ShoppingListIcon(
                    ListIcon.History,
                    stringResource(R.string.suggestion_purchased),
                )
                SuggestionState.NEW -> Unit
            }
            Text(chip.label, style = MaterialTheme.typography.labelLarge)
            if (chip.remove) Text("×", style = MaterialTheme.typography.labelLarge)
        }
    }
}
