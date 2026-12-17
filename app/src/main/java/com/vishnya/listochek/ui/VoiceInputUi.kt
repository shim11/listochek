package com.vishnya.listochek.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vishnya.listochek.R
import com.vishnya.listochek.data.input.AdditionMode
import com.vishnya.listochek.data.input.SpeechMethod
import com.vishnya.listochek.data.input.SpeechPhase
import com.vishnya.listochek.data.input.SpeechProblem
import com.vishnya.listochek.data.input.SpeechState
import com.vishnya.listochek.data.input.VoiceOptions
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun MicrophoneButton(state: SpeechState, enabled: Boolean, onClick: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val view = LocalView.current
    val active = state.active
    val available = enabled && (!active || state.canStop)
    val description = stringResource(if (active) R.string.voice_stop else R.string.voice_start)
    val longLabel = stringResource(R.string.voice_dictate)
    val status = stringResource(phaseLabel(state.phase))
    val container = when (state.phase) {
        SpeechPhase.Listening -> scheme.primaryContainer
        SpeechPhase.Dictating -> scheme.tertiaryContainer
        SpeechPhase.Preparing, SpeechPhase.Processing, SpeechPhase.Restarting, SpeechPhase.Finishing -> scheme.secondaryContainer
        SpeechPhase.Failed -> scheme.errorContainer
        SpeechPhase.Idle -> scheme.surfaceContainerHighest
    }
    val iconColor = when (state.phase) {
        SpeechPhase.Listening -> scheme.onPrimaryContainer
        SpeechPhase.Dictating -> scheme.onTertiaryContainer
        SpeechPhase.Preparing, SpeechPhase.Processing, SpeechPhase.Restarting, SpeechPhase.Finishing -> scheme.onSecondaryContainer
        SpeechPhase.Failed -> scheme.onErrorContainer
        SpeechPhase.Idle -> scheme.onSurface
    }
    Box(
        Modifier.size(48.dp).clip(CircleShape).background(container)
            .semantics { stateDescription = status }
            .combinedClickable(
                enabled = available, role = Role.Button, onClickLabel = description,
                onClick = {
                    if (active && state.continuous) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onClick(false)
                }, onLongClickLabel = longLabel,
                onLongClick = if (active) null else ({
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onClick(true)
                }),
                hapticFeedbackEnabled = false,
            ),
        contentAlignment = Alignment.Center,
    ) {
        ShoppingListIcon(if (active) ListIcon.Stop else ListIcon.Microphone, description, iconColor)
    }
}

@Composable
internal fun VoiceStatus(state: SpeechState, onSettings: () -> Unit) {
    if (state.phase == SpeechPhase.Idle) return
    val error = state.problem
    val status = stringResource(error?.let(::problemLabel) ?: phaseLabel(state.phase))
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.active && state.continuous) {
                val pulse = rememberInfiniteTransition(label = "dictation")
                val opacity by pulse.animateFloat(
                    initialValue = 1f, targetValue = 0.45f,
                    animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse), label = "dictation dot",
                )
                Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.error.copy(alpha = opacity), CircleShape))
            }
            Text(
                status, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (state.phase.acceptsSpeech && state.level != null) {
            val level by animateFloatAsState(state.level, label = "microphone level")
            LinearProgressIndicator(progress = { level },
                Modifier.fillMaxWidth().padding(top = 4.dp).clearAndSetSemantics {})
        }
        if (state.transcript.isNotBlank()) {
            Text(state.transcript.replace("\n", " · "), maxLines = 3, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium)
        }
        if (error == SpeechProblem.PermissionBlocked) {
            TextButton(onClick = onSettings) { Text(stringResource(R.string.voice_open_settings)) }
        }
    }
}

@StringRes
private fun phaseLabel(phase: SpeechPhase) = when (phase) {
    SpeechPhase.Idle -> R.string.voice_idle
    SpeechPhase.Preparing -> R.string.voice_preparing
    SpeechPhase.Listening -> R.string.voice_listening
    SpeechPhase.Dictating -> R.string.voice_dictating
    SpeechPhase.Processing -> R.string.voice_processing
    SpeechPhase.Restarting -> R.string.voice_restarting
    SpeechPhase.Finishing -> R.string.voice_finishing
    SpeechPhase.Failed -> R.string.voice_error
}

@StringRes
private fun problemLabel(error: SpeechProblem) = when (error) {
    SpeechProblem.PermissionDenied -> R.string.voice_permission_denied
    SpeechProblem.PermissionBlocked -> R.string.voice_permission_blocked
    SpeechProblem.ServiceMissing -> R.string.voice_service_missing
    SpeechProblem.LocalUnavailable -> R.string.voice_local_unavailable
    SpeechProblem.LanguageUnavailable -> R.string.voice_language_unavailable
    SpeechProblem.Network -> R.string.voice_network
    SpeechProblem.Silence -> R.string.voice_silence
    SpeechProblem.Busy -> R.string.voice_busy
    SpeechProblem.Interrupted -> R.string.voice_interrupted
    SpeechProblem.Audio -> R.string.voice_audio
    SpeechProblem.Other -> R.string.voice_error
}

@Composable
internal fun VoiceSettingsScreen(
    settings: VoiceSettings, options: VoiceOptions, scope: CoroutineScope, model: ShoppingListViewModel,
    close: () -> Unit,
) {
    val context = LocalContext.current
    BackHandler(onBack = close)
    var failed by remember { mutableStateOf(false) }
    val corrections by model.voiceCorrections.collectAsStateWithLifecycle()
    val catalog by model.catalog.collectAsStateWithLifecycle()
    val sets by model.productSets.collectAsStateWithLifecycle()
    fun save(action: suspend () -> Unit) {
        scope.launch {
            failed = try {
                action()
                false
            } catch (_: IOException) {
                true
            }
        }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.voice_settings), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = close) { Text(stringResource(R.string.done_appearance)) }
            }
            if (failed) Text(stringResource(R.string.save_error), color = MaterialTheme.colorScheme.error)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                SettingTitle(R.string.voice_language)
                Column(Modifier.selectableGroup()) {
                    languages.forEach { (tag, name) ->
                        SettingOption(name, options.language == tag) { save { settings.selectLanguage(tag) } }
                    }
                }
                SettingTitle(R.string.voice_addition)
                Column(Modifier.selectableGroup()) {
                    AdditionMode.entries.forEach { mode ->
                        SettingOption(additionLabel(mode), options.addition == mode) { save { settings.select(mode) } }
                    }
                }
                SettingTitle(R.string.voice_method)
                Column(Modifier.selectableGroup()) {
                    SpeechMethod.entries.forEach { method ->
                        val (label, details) = methodLabels(method)
                        SettingOption(label, options.method == method, details) { save { settings.select(method) } }
                    }
                }
                SettingTitle(R.string.voice_corrections)
                if (corrections.isEmpty()) Text(stringResource(R.string.voice_no_corrections))
                for (entry in corrections) {
                    val label = if (entry.isSet) sets.firstOrNull { it.set.id == entry.productId }?.set?.name
                        else catalog?.inputLabel(entry.productId)
                    if (label == null) continue
                    val target = stringResource(if (entry.isSet) R.string.set_suggestion else R.string.set_target_product)
                    FlowRow(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.Center) {
                        Text(stringResource(R.string.set_correction_target, entry.spelling, label, target, entry.language),
                            modifier = Modifier.padding(vertical = 10.dp))
                        TextButton(onClick = { model.deleteVoiceCorrection(entry) }) {
                            Text(stringResource(R.string.voice_remove_correction))
                        }
                    }
                }
                SettingTitle(R.string.diagnostic_title)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.diagnostic_enable), Modifier.weight(1f))
                    Switch(options.diagnostics, { enabled -> save { settings.setDiagnostics(enabled) } })
                }
                Text(stringResource(R.string.diagnostic_text), color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow {
                    TextButton(onClick = { save { context.startActivity(settings.diagnostics.share()) } }) {
                        Text(stringResource(R.string.diagnostic_export))
                    }
                    TextButton(onClick = { save { settings.diagnostics.clear() } }) {
                        Text(stringResource(R.string.diagnostic_clear))
                    }
                }
                SettingTitle(R.string.voice_control)
                Text(stringResource(R.string.voice_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private val languages = listOf(
    "ru-RU" to R.string.voice_russian, "he-IL" to R.string.voice_hebrew, "en-US" to R.string.voice_english,
    "es-ES" to R.string.voice_spanish, "it-IT" to R.string.voice_italian,
)

private fun additionLabel(mode: AdditionMode): Int = when (mode) {
    AdditionMode.Immediate -> R.string.voice_immediate
    AdditionMode.Preview -> R.string.input_preview
    AdditionMode.Hybrid -> R.string.voice_hybrid
}

private fun methodLabels(method: SpeechMethod): Pair<Int, Int> = when (method) {
    SpeechMethod.Automatic -> R.string.voice_automatic to R.string.voice_automatic_description
    SpeechMethod.Local -> R.string.voice_local to R.string.voice_local_description
    SpeechMethod.System -> R.string.voice_system to R.string.voice_system_description
}

@Composable
private fun SettingTitle(@StringRes label: Int) {
    Text(stringResource(label), Modifier.padding(top = 14.dp, bottom = 4.dp), style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun SettingOption(@StringRes label: Int, selected: Boolean, @StringRes details: Int? = null, choose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = choose),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null, modifier = Modifier.padding(horizontal = 12.dp))
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(stringResource(label))
            if (details != null) Text(stringResource(details), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
