package com.vishnya.listochek.ui

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.vishnya.listochek.ListochekApplication
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.vishnya.listochek.data.input.AdditionMode
import com.vishnya.listochek.data.input.SpeechMethod
import com.vishnya.listochek.data.input.VoiceOptions
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal val Context.voiceStore by preferencesDataStore("voice")
private val languageKey = stringPreferencesKey("language")
private val additionKey = stringPreferencesKey("addition")
private val methodKey = stringPreferencesKey("method")
private val diagnosticKey = booleanPreferencesKey("diagnostics")

internal class VoiceSettings(context: Context) {
    private val store = context.applicationContext.voiceStore
    val diagnostics = (context.applicationContext as ListochekApplication).diagnostics
    val values = store.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }.map { prefs ->
        VoiceOptions(
            language = prefs[languageKey] ?: "ru-RU",
            addition = AdditionMode.entries.find { it.name == prefs[additionKey] } ?: AdditionMode.Hybrid,
            method = SpeechMethod.entries.find { it.name == prefs[methodKey] } ?: SpeechMethod.Automatic,
            diagnostics = prefs[diagnosticKey] ?: false,
        )
    }.distinctUntilChanged()

    suspend fun setDiagnostics(enabled: Boolean) {
        store.edit { it[diagnosticKey] = enabled }
        diagnostics.enabled = enabled
    }

    suspend fun selectLanguage(tag: String) { store.edit { it[languageKey] = tag } }
    suspend fun select(mode: AdditionMode) { store.edit { it[additionKey] = mode.name } }
    suspend fun select(method: SpeechMethod) { store.edit { it[methodKey] = method.name } }
}
