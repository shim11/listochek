package com.vishnya.listochek.ui

import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.sp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.vishnya.listochek.R
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal enum class Palette(
    val key: String, val label: Int,
    background: Long, text: Long, accent: Long, secondary: Long, divider: Long, chip: Long,
    val dark: Boolean = false,
) {
    Paper("paper", R.string.palette_paper,
        0xFFFFFFFF, 0xFF242424, 0xFF505B52, 0xFF646464, 0xFFE4E4E4, 0xFFEEEEEE),
    Cream("cream", R.string.palette_cream,
        0xFFFFFAEE, 0xFF40372C, 0xFF8A6839, 0xFF6F6556, 0xFFE8DFCC, 0xFFF0E5D0),
    Mint("mint", R.string.palette_mint,
        0xFFF1F8F2, 0xFF25392C, 0xFF426E51, 0xFF5B6C61, 0xFFD7E6D9, 0xFFDFEDE1),
    Sky("sky", R.string.palette_sky,
        0xFFF1F7FC, 0xFF263B4D, 0xFF426D91, 0xFF566B7D, 0xFFD8E5F0, 0xFFDFECF6),
    Sand("sand", R.string.palette_sand,
        0xFFF6F1E8, 0xFF423B32, 0xFF79664C, 0xFF6C6257, 0xFFE2D9CB, 0xFFEAE1D2),
    Lavender("lavender", R.string.palette_lavender,
        0xFFF8F4FC, 0xFF382F45, 0xFF72578D, 0xFF6D617A, 0xFFE5DDED, 0xFFEBE2F3),
    Graphite("graphite", R.string.palette_graphite,
        0xFFF1F2F3, 0xFF25292D, 0xFF515D69, 0xFF5E666E, 0xFFDADDE0, 0xFFE2E5E8),
    Dark("dark", R.string.palette_dark,
        0xFF202427, 0xFFEDF0F2, 0xFFA5C7AC, 0xFFA4ADB3, 0xFF3C4449, 0xFF343D38, dark = true);

    val scheme: ColorScheme = run {
        val paper = Color(background)
        val ink = Color(text)
        val brand = Color(accent)
        val muted = Color(secondary)
        val hint = Color(chip)
        val onBrand = if (dark) paper else Color.White
        val error = if (dark) Color(0xFFFFB4AB) else Color(0xFFAB1A19)
        val base = if (dark) darkColorScheme() else lightColorScheme()
        base.copy(
            background = paper, onBackground = ink, surface = paper, onSurface = ink,
            surfaceVariant = hint, onSurfaceVariant = muted, surfaceTint = brand,
            surfaceContainerLowest = paper, surfaceContainerLow = lerp(paper, hint, .15f),
            surfaceContainer = lerp(paper, hint, .25f), surfaceContainerHigh = lerp(paper, hint, .35f),
            surfaceContainerHighest = hint, surfaceBright = if (dark) hint else paper,
            surfaceDim = if (dark) paper else hint, outline = muted, outlineVariant = Color(divider),
            primary = brand, onPrimary = onBrand, primaryContainer = hint, onPrimaryContainer = ink,
            secondary = brand, onSecondary = onBrand, secondaryContainer = hint, onSecondaryContainer = ink,
            tertiary = brand, onTertiary = onBrand, tertiaryContainer = hint, onTertiaryContainer = ink,
            inverseSurface = ink, inverseOnSurface = paper, inversePrimary = hint,
            error = error, onError = onBrand, errorContainer = lerp(paper, error, .15f),
            onErrorContainer = error,
            primaryFixed = hint, primaryFixedDim = Color(divider), onPrimaryFixed = ink, onPrimaryFixedVariant = ink,
            secondaryFixed = hint, secondaryFixedDim = Color(divider), onSecondaryFixed = ink, onSecondaryFixedVariant = ink,
            tertiaryFixed = hint, tertiaryFixedDim = Color(divider), onTertiaryFixed = ink, onTertiaryFixedVariant = ink,
        )
    }
}

internal enum class ListSize(val key: String, val label: Int, main: Int, extra: Int) {
    Normal("normal", R.string.size_normal, 16, 12),
    Large("large", R.string.size_large, 20, 14),
    Largest("largest", R.string.size_largest, 24, 16);

    val title = main.sp
    val detail = extra.sp
}

internal data class Appearance(
    val palette: Palette = Palette.Paper,
    val size: ListSize = ListSize.Normal,
    val shopping: Boolean = false,
    val keepScreenOn: Boolean = true,
)
internal val LocalAppearance = staticCompositionLocalOf { Appearance() }

internal val Context.store by preferencesDataStore("appearance")
private val paletteKey = stringPreferencesKey("palette")
private val sizeKey = stringPreferencesKey("list_size")
private val shoppingKey = booleanPreferencesKey("shopping_mode")
private val keepScreenOnKey = booleanPreferencesKey("keep_screen_on")
private val historyModeKey = stringPreferencesKey("history_mode")

internal class AppearanceSettings(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.store)

    val values = store.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }.map { prefs ->
        Appearance(
            Palette.entries.find { it.key == prefs[paletteKey] } ?: Palette.Paper,
            ListSize.entries.find { it.key == prefs[sizeKey] } ?: ListSize.Normal,
            shopping = prefs[shoppingKey] ?: false,
            keepScreenOn = prefs[keepScreenOnKey] ?: true,
        )
    }

    val historyByProduct = store.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }.map { it[historyModeKey] == "product" }

    suspend fun selectHistoryMode(byProduct: Boolean) {
        store.edit { it[historyModeKey] = if (byProduct) "product" else "date" }
    }

    suspend fun selectShoppingMode(shopping: Boolean) { store.edit { it[shoppingKey] = shopping } }
    suspend fun setKeepScreenOn(enabled: Boolean) { store.edit { it[keepScreenOnKey] = enabled } }

    suspend fun select(palette: Palette) { store.edit { it[paletteKey] = palette.key } }
    suspend fun select(size: ListSize) { store.edit { it[sizeKey] = size.key } }
}
