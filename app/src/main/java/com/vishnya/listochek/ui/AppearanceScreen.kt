package com.vishnya.listochek.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.vishnya.listochek.R
import com.vishnya.listochek.data.ShoppingItem
import java.io.IOException
import kotlinx.coroutines.launch

@Composable
internal fun AppearanceScreen(settings: AppearanceSettings, close: () -> Unit) {
    BackHandler(onBack = close)
    val current = LocalAppearance.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    fun save(change: suspend () -> Unit) {
        scope.launch {
            failed = try {
                change()
                false
            } catch (_: IOException) {
                true
            }
        }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.appearance), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = close) { Text(stringResource(R.string.done_appearance)) }
            }
            if (failed) Text(stringResource(R.string.save_error), color = MaterialTheme.colorScheme.error)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val columns = (maxWidth.value / (152 * LocalDensity.current.fontScale)).toInt().coerceIn(1, 4)
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Palette.entries.chunked(columns).forEach { palettes ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            palettes.forEach { palette ->
                                Sample(palette, current.palette == palette, Modifier.weight(1f)) {
                                    save { settings.select(palette) }
                                }
                            }
                            repeat(columns - palettes.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    Text(stringResource(R.string.list_size), Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ListSize.entries.forEach { size ->
                            FilterChip(selected = current.size == size, onClick = { save { settings.select(size) } },
                                label = { Text(stringResource(size.label)) },
                                leadingIcon = if (current.size == size) ({ ShoppingListIcon(ListIcon.Check) }) else null)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = current.keepScreenOn, role = Role.Switch,
                            onValueChange = { save { settings.setKeepScreenOn(it) } },
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.keep_screen_on), Modifier.weight(1f))
                        Switch(checked = current.keepScreenOn, onCheckedChange = null)
                    }
                    Text(stringResource(R.string.preview), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.preview_help), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    PreviewList()
                }
            }
        }
    }
}

@Composable
private fun Sample(palette: Palette, selected: Boolean, modifier: Modifier, choose: () -> Unit) {
    val colors = palette.scheme
    Surface(
        modifier.selectable(selected, role = Role.RadioButton, onClick = choose),
        shape = MaterialTheme.shapes.medium, color = colors.background, contentColor = colors.onBackground,
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Аа", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Box(Modifier.size(24.dp).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
                    if (selected) ShoppingListIcon(ListIcon.Check, tint = colors.onPrimary)
                }
            }
            Text(stringResource(palette.label), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun PreviewList() {
    val products = remember {
        fun sample(id: String, name: String, quantity: String? = null, unit: String? = null) =
            ShoppingItem(id, name, quantity, unit, null, false, 0, null, null)
        listOf(sample("tomato", "Помидоры"), sample("milk", "Молоко", "2", "литра"),
            sample("butter", "Мазло"), sample("apple", "Яблоки", "1", "кг"), sample("bread", "Хлеб"))
    }
    var bought by rememberSaveable { mutableStateOf(listOf("bread")) }
    SuggestionChips(listOf(SuggestionChip("carrot", "Морковь"), SuggestionChip("cucumber", "Огурцы")))
    Column {
        products.sortedBy { it.id in bought }.forEach { product ->
            val item = product.copy(isPurchased = product.id in bought)
            ShoppingItemRow(item, onToggle = {
                bought = if (it.isPurchased) bought - it.id else bought + it.id
            }, onEdit = {}, showDragHandle = !item.isPurchased, preview = true)
        }
    }
}
