package com.vishnya.listochek.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.SystemBarStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import com.vishnya.listochek.R
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vishnya.listochek.ListochekApplication
import com.vishnya.listochek.auth.AuthProvider
import com.vishnya.listochek.auth.FirebaseAuthProvider
import com.vishnya.listochek.data.input.SpeechProblem
import com.vishnya.listochek.data.input.SpeechSession
import com.vishnya.listochek.data.input.SpeechSource
import com.vishnya.listochek.data.input.VoiceOptions

class MainActivity : ComponentActivity() {
    private val inbox by viewModels<com.vishnya.listochek.family.InvitationInbox>()
    private val authProvider by lazy { FirebaseAuthProvider(this) }
    private val families by lazy { com.vishnya.listochek.family.FirebaseFamilyRepository(applicationContext) }

    private val viewModel: ShoppingListViewModel by viewModels {
        viewModelFactory {
            initializer {
                val listochek = application as ListochekApplication
                ShoppingListViewModel(listochek.shoppingListRepository, createSavedStateHandle(), listochek.diagnostics)
            }
        }
    }

    private var voiceTarget: ShoppingListViewModel? = null
    private var pendingPermission: Pair<VoiceOptions, Boolean>? = null
    private var showMicrophoneSettings by mutableStateOf(false)
    private val voice by lazy {
        SpeechSession(speechSourceOverride?.invoke(this) ?: AndroidSpeechSource(this), lifecycleScope,
            onDraft = { voiceTarget?.acceptSpeech(it) },
            now = SystemClock::elapsedRealtime, log = (application as ListochekApplication).diagnostics::record)
    }
    private val permissionHistory by lazy { getSharedPreferences("voice_permission", MODE_PRIVATE) }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requested = pendingPermission
        pendingPermission = null
        if (granted && hasMicrophonePermission()) {
            permissionHistory.edit { remove("blocked") }
            if (requested != null && canRecord()) voice.start(requested.first, requested.second)
        } else if (requested != null) {
            val blocked = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            permissionHistory.edit { putBoolean("blocked", blocked) }
            if (blocked) showMicrophoneSettings = true
            else voice.showProblem(SpeechProblem.PermissionDenied)
        }
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) interruptVoice()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        receiveInvitation(intent)
        val shoppingList = viewModel
        ContextCompat.registerReceiver(
            this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        setContent {
            ListochekContent(shoppingList)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveInvitation(intent)
    }

    private fun receiveInvitation(intent: Intent) {
        inbox.receive(intent.action, intent.dataString)
        if (intent.action == Intent.ACTION_VIEW) intent.data = null
    }

    override fun onResume() {
        super.onResume()
        if (hasMicrophonePermission()) {
            if (permissionHistory.contains("blocked")) permissionHistory.edit { remove("blocked") }
            showMicrophoneSettings = false
            if (voice.state.value.problem in listOf(SpeechProblem.PermissionDenied, SpeechProblem.PermissionBlocked))
                voice.clearProblem()
        }
    }

    override fun onPause() {
        voice.interrupt()
        super.onPause()
    }

    override fun onStop() {
        interruptVoice()
        super.onStop()
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        interruptVoice()
        voiceTarget = null
        super.onDestroy()
    }

    private fun interruptVoice() {
        pendingPermission = null
        voice.interrupt()
    }

    private fun canRecord(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
        getSystemService(PowerManager::class.java).isInteractive

    private fun microphone(options: VoiceOptions, continuous: Boolean) {
        if (voice.state.value.active) {
            if (voice.state.value.canStop) voice.stop()
            return
        }
        if (!canRecord() || pendingPermission != null) return
        when {
            hasMicrophonePermission() -> voice.start(options, continuous)
            permissionHistory.getBoolean("blocked", false) &&
                !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) ->
                showMicrophoneSettings = true
            else -> {
                voice.clearProblem()
                pendingPermission = options to continuous
                permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun openAppSettings() {
        if (!openApplicationSettings(packageName)) showMicrophoneSettings = true
    }

    @Composable
    internal fun ListochekContent(
        model: ShoppingListViewModel,
        provider: () -> AuthProvider = { authProvider },
        families: () -> com.vishnya.listochek.family.FamilyRepository = { this.families },
    ) {
        val settings = remember { AppearanceSettings(applicationContext) }
        val voiceSettings = remember { VoiceSettings(applicationContext) }
        val voiceOptions by voiceSettings.values.collectAsStateWithLifecycle(initialValue = null)
        val speech by voice.state.collectAsStateWithLifecycle()
        LaunchedEffect(voiceSettings) {
            voiceSettings.values.collect { voiceSettings.diagnostics.enabled = it.diagnostics }
        }
        LaunchedEffect(model) {
            model.reveal.collect { if (it != null) voice.clearProblem() }
        }
        SideEffect { voiceTarget = model }
        val current by settings.values.collectAsStateWithLifecycle(initialValue = null)
        val appearance = current ?: return
        if (appearance.shopping && appearance.keepScreenOn) {
            LifecycleResumeEffect(Unit) {
                window.addFlags(FLAG_KEEP_SCREEN_ON)
                onPauseOrDispose { window.clearFlags(FLAG_KEEP_SCREEN_ON) }
            }
        }
        val palette = appearance.palette
        LaunchedEffect(palette) {
            val color = palette.scheme.background.toArgb()
            val bars = SystemBarStyle.auto(color, color) { palette.dark }
            enableEdgeToEdge(bars, bars)
        }
        CompositionLocalProvider(LocalAppearance provides appearance) {
            MaterialTheme(colorScheme = palette.scheme) {
                ShoppingListScreen(
                    model, settings, voiceSettings, voiceOptions, speech,
                    authProvider = provider,
                    families = families,
                    inbox = inbox,
                    onMicrophone = ::microphone, onInterruptVoice = ::interruptVoice, onAppSettings = ::openAppSettings,
                )
                val serviceError = speech.problem == SpeechProblem.ServicePermission
                if (showMicrophoneSettings || serviceError) {
                    val service = speech.service
                    val target = if (serviceError) service?.packageName else packageName
                    var manual by remember(target) { mutableStateOf(target == null) }
                    val dismiss = {
                        showMicrophoneSettings = false
                        if (serviceError) voice.clearProblem()
                    }
                    AlertDialog(
                        onDismissRequest = dismiss,
                        title = {
                            Text(stringResource(if (serviceError) R.string.voice_service_permission_title
                                else R.string.voice_permission_title))
                        },
                        text = {
                            val message = when {
                                !serviceError && manual -> stringResource(R.string.voice_permission_manual)
                                !serviceError -> stringResource(R.string.voice_permission_message)
                                service == null -> stringResource(R.string.voice_service_permission_unknown)
                                else -> {
                                    val name = service.label ?: service.packageName
                                    val details = stringResource(R.string.voice_service_permission_message, name)
                                    if (manual) details + "\n\n" + stringResource(R.string.voice_service_permission_manual, name)
                                    else details
                                }
                            }
                            Text(message)
                        },
                        dismissButton = {
                            TextButton(onClick = dismiss) {
                                Text(stringResource(R.string.cancel))
                            }
                        },
                        confirmButton = {
                            if (!manual && target != null) {
                                TextButton(onClick = {
                                    if (openApplicationSettings(target)) dismiss() else manual = true
                                }) { Text(stringResource(R.string.voice_open_settings)) }
                            }
                        },
                    )
                }
            }
        }
    }

    internal companion object {
        // Instrumentation supplies callbacks through the same session controller as the Android source.
        var speechSourceOverride: ((Context) -> SpeechSource)? = null
    }
}

internal fun Context.hasMicrophonePermission() =
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

internal fun Context.openApplicationSettings(packageName: String): Boolean {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
    return try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
