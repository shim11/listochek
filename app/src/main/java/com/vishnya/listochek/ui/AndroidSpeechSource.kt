package com.vishnya.listochek.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.vishnya.listochek.BuildConfig
import com.vishnya.listochek.data.input.SpeechService
import androidx.annotation.RequiresApi
import com.vishnya.listochek.data.input.MAX_SPEECH_RESULTS
import com.vishnya.listochek.data.input.SpeechAlternative
import com.vishnya.listochek.data.input.SpeechAttempt
import com.vishnya.listochek.data.input.SpeechEvents
import com.vishnya.listochek.data.input.SpeechMethod
import com.vishnya.listochek.data.input.SpeechProblem
import com.vishnya.listochek.data.input.SpeechSource
import com.vishnya.listochek.data.input.VoiceOptions
import java.util.Locale

internal class AndroidSpeechSource(private val context: Context) : SpeechSource {
    private val support = SessionSupport()
    override fun forSession(): SpeechSource = AndroidSpeechSource(context)
    override fun create(options: VoiceOptions): SpeechAttempt = create(options, false) {}
    override fun create(options: VoiceOptions, continuous: Boolean, trace: (String) -> Unit): SpeechAttempt =
        AndroidSpeechAttempt(context, options, continuous, support, trace)
}

private class SessionSupport(
    var localModelAvailable: Boolean? = null,
    var segmentMode: SegmentMode = SegmentMode.MinimumLength,
)

private enum class SegmentMode { MinimumLength, Silence, None }

private class AndroidSpeechAttempt(
    private val context: Context,
    private val options: VoiceOptions,
    private val continuous: Boolean,
    private val support: SessionSupport,
    private val trace: (String) -> Unit,
) : SpeechAttempt {
    private val handler = Handler(Looper.getMainLooper())
    private val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, options.language)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_SPEECH_RESULTS)
        if (continuous && Build.VERSION.SDK_INT >= 33) requestSegments(this)
    }

    @RequiresApi(33)
    private fun requestSegments(intent: Intent) {
        val minimum = RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS
        val silence = RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS
        intent.removeExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION)
        intent.removeExtra(minimum)
        intent.removeExtra(silence)
        when (support.segmentMode) {
            SegmentMode.MinimumLength -> {
                intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, minimum)
                intent.putExtra(minimum, DICTATION_MINIMUM_MS)
            }
            SegmentMode.Silence -> {
                intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, silence)
                intent.putExtra(silence, 4_000)
            }
            SegmentMode.None -> Unit
        }
    }

    private var recognizer: SpeechRecognizer? = null
    private var service: SpeechService? = null
    private var events: SpeechEvents? = null
    private var supportTimeout: Runnable? = null
    private var listening = false
    private var stopping = false

    override val requestsSegments: Boolean
        get() = Build.VERSION.SDK_INT >= 33 && request.hasExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION)

    override fun start(events: SpeechEvents) {
        this.events = events
        safely(SpeechProblem.ServiceMissing) {
            when {
                options.method == SpeechMethod.System -> startSystem()
                support.localModelAvailable == false -> localUnavailable()
                support.localModelAvailable == true && Build.VERSION.SDK_INT >= 33 -> startKnownLocal()
                Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context) -> checkLocal()
                else -> localUnavailable()
            }
        }
    }

    @RequiresApi(33)
    private fun startKnownLocal() = safely(SpeechProblem.LocalUnavailable) {
        val local = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = local
        listen(local, true)
    }

    @RequiresApi(33)
    private fun checkLocal() = safely(SpeechProblem.LocalUnavailable) {
        val local = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = local
        val timeout = Runnable {
            if (recognizer === local && !listening) {
                trace("local support check timed out")
                localUnavailable()
            }
        }
        supportTimeout = timeout
        handler.postDelayed(timeout, 3_000)
        val languageRequest = Intent(request).apply {
            removeExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION)
            removeExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
            removeExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS)
        }
        local.checkRecognitionSupport(languageRequest, context.mainExecutor, object : RecognitionSupportCallback {
            override fun onSupportResult(support: RecognitionSupport) {
                if (recognizer !== local || stopping || listening) return
                cancelSupportTimeout()
                if (support.installedOnDeviceLanguages.any(::matchesLanguage)) {
                    this@AndroidSpeechAttempt.support.localModelAvailable = true
                    listen(local, true)
                } else localUnavailable()
            }

            override fun onError(error: Int) {
                if (recognizer === local && !stopping && !listening) {
                    trace("local support check error=$error")
                    localUnavailable()
                }
            }
        })
    }

    private fun matchesLanguage(tag: String): Boolean {
        val selected = Locale.forLanguageTag(options.language)
        val installed = Locale.forLanguageTag(tag)
        return selected.language == installed.language &&
            (selected.country == installed.country || installed.country.isEmpty()) &&
            (selected.script == installed.script || installed.script.isEmpty())
    }

    private fun localUnavailable() {
        trace("local model unavailable")
        support.localModelAvailable = false
        releaseRecognizer()
        if (options.method == SpeechMethod.Automatic && !stopping) startSystem()
        else events?.error(SpeechProblem.LocalUnavailable)
    }

    private fun startSystem() = safely(SpeechProblem.ServiceMissing) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            events?.error(SpeechProblem.ServiceMissing)
        } else {
            val component = configuredRecognizer(context)
            val system = if (component == null) SpeechRecognizer.createSpeechRecognizer(context)
                else SpeechRecognizer.createSpeechRecognizer(context, component)
            service = component?.let {
                val label = runCatching {
                    val info = context.packageManager.getApplicationInfo(it.packageName, 0)
                    info.loadLabel(context.packageManager).toString().trim().takeIf(String::isNotEmpty)
                }.getOrNull()
                SpeechService(it.packageName, label)
            }
            recognizer = system
            listen(system, false)
        }
    }

    private fun listen(target: SpeechRecognizer, local: Boolean) = safely(SpeechProblem.Other) {
        val mode = if (continuous && Build.VERSION.SDK_INT >= 33) support.segmentMode else SegmentMode.None
        val configuredService = service?.packageName ?: "unknown"
        trace("Android startListening recognizer=${if (local) "local" else "system"} " +
            "configuredService=$configuredService api=${Build.VERSION.SDK_INT} segmentMode=$mode " +
            "minimumMs=${request.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 0)} " +
            "silenceMs=${request.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0)}")
        var heardSpeech = false
        var ready = false
        var receivedSegments = false
        val startedAt = SystemClock.elapsedRealtime()
        target.setRecognitionListener(object : RecognitionListener {
            private fun current(event: String): SpeechEvents? {
                if (recognizer === target) return events
                trace("ignored Android $event: recognizer released or replaced")
                return null
            }

            override fun onReadyForSpeech(params: Bundle?) {
                current("ready")?.let {
                    ready = true
                    it.ready()
                }
            }
            override fun onBeginningOfSpeech() {
                current("begin")?.let {
                    heardSpeech = true
                    it.beginning()
                }
            }
            override fun onRmsChanged(rmsdB: Float) { if (recognizer === target) events?.level((rmsdB / 12f).coerceIn(0f, 1f)) }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() { current("end of speech")?.processing() }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults.bestText()
                if (text.isBlank()) return
                current("partial")?.let {
                    heardSpeech = true
                    it.partial(text)
                }
            }

            override fun onResults(results: Bundle?) {
                current("final")?.let {
                    trace("Android onResults segmentMode=$mode receivedSegments=$receivedSegments stopping=$stopping")
                    if (mode == SegmentMode.MinimumLength && !stopping && !receivedSegments &&
                        SystemClock.elapsedRealtime() - startedAt < DICTATION_MINIMUM_MS) {
                        // Some services ignore the requested mode. Try the other type on the next attempt.
                        support.segmentMode = SegmentMode.Silence
                        trace("early ordinary final; next attempt requests silence segmentation")
                    }
                    it.result(results.alternatives())
                }
            }

            override fun onSegmentResults(segmentResults: Bundle) {
                current("segment")?.let {
                    heardSpeech = true
                    receivedSegments = true
                    it.segment(segmentResults.alternatives())
                }
            }

            override fun onEndOfSegmentedSession() {
                current("end segments")?.let {
                    trace("Android onEndOfSegmentedSession segmentMode=$mode receivedSegments=$receivedSegments stopping=$stopping")
                    it.endSegments()
                }
            }

            override fun onError(error: Int) {
                val sink = current("error $error") ?: return
                val problem = reportError(error)
                if (Build.VERSION.SDK_INT >= 33 && mode != SegmentMode.None && !ready &&
                    !heardSpeech && !stopping && error == SpeechRecognizer.ERROR_CLIENT) {
                    retrySegmentation(local)
                } else if (local && options.method == SpeechMethod.Automatic && !heardSpeech && !stopping &&
                    problem in setOf(SpeechProblem.LanguageUnavailable, SpeechProblem.Network, SpeechProblem.Other)) {
                    localUnavailable()
                } else {
                    sink.error(problem, service.takeIf { problem == SpeechProblem.ServicePermission })
                }
            }
        })
        listening = true
        target.startListening(request)
    }

    @RequiresApi(33)
    private fun retrySegmentation(local: Boolean) {
        val previous = support.segmentMode
        support.segmentMode = if (previous == SegmentMode.MinimumLength) SegmentMode.Silence else SegmentMode.None
        trace("restart segmentMode=$previous -> ${support.segmentMode} after client error before readiness")
        requestSegments(request)
        releaseRecognizer()
        if (local) startKnownLocal() else startSystem()
    }

    override fun stop() {
        stopping = true
        trace("Android stop requested listening=$listening requestsSegments=$requestsSegments")
        if (!listening) events?.error(SpeechProblem.Silence)
        else safely(SpeechProblem.Interrupted) { recognizer?.stopListening() }
    }

    override fun close() {
        events = null
        releaseRecognizer()
    }

    private fun cancelSupportTimeout() {
        supportTimeout?.let(handler::removeCallbacks)
        supportTimeout = null
    }

    private fun releaseRecognizer() {
        cancelSupportTimeout()
        val current = recognizer
        recognizer = null
        service = null
        listening = false
        if (current != null) {
            trace("Android destroy recognizer")
            current.destroy()
        }
    }

    private fun reportError(code: Int?): SpeechProblem {
        val granted = context.hasMicrophonePermission()
        val problem = speechProblem(code, granted)
        if (BuildConfig.DEBUG) {
            val message = "RECORD_AUDIO=$granted code=${code ?: "SecurityException"} " +
                "service=${service?.packageName ?: "unknown"} branch=$problem"
            Log.d("ListochekSpeech", message)
            trace(message)
        }
        return problem
    }

    private inline fun safely(fallback: SpeechProblem, operation: () -> Unit) {
        try {
            operation()
        } catch (_: SecurityException) {
            val problem = reportError(null)
            events?.error(problem)
        } catch (_: RuntimeException) {
            if (fallback == SpeechProblem.LocalUnavailable) localUnavailable() else events?.error(fallback)
        }
    }
}

private const val DICTATION_MINIMUM_MS = 30_000

private fun Bundle?.bestText(): String = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
    ?.firstOrNull(String::isNotBlank).orEmpty()

private fun Bundle?.alternatives(): List<SpeechAlternative> {
    val results = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
    val scores = this?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
    return results.take(MAX_SPEECH_RESULTS).mapIndexedNotNull { index, text ->
        if (text.isNullOrBlank()) null
        else SpeechAlternative(text, scores?.getOrNull(index)?.takeIf { it in 0f..1f })
    }
}

// Pin only the configured, visible recognition service for this attempt.
private fun configuredRecognizer(context: Context): ComponentName? = runCatching {
    val value = Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
    val component = value?.let(ComponentName::unflattenFromString) ?: return@runCatching null
    val intent = Intent(android.speech.RecognitionService.SERVICE_INTERFACE).setPackage(component.packageName)
    component.takeIf {
        context.packageManager.queryIntentServices(intent, 0).any { result ->
            val info = result.serviceInfo
            info.packageName == component.packageName && info.name == component.className
        }
    }
}.getOrNull()

internal fun speechProblem(error: Int?, granted: Boolean) = when (error) {
    null -> if (granted) SpeechProblem.Other else SpeechProblem.PermissionDenied
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
        if (granted) SpeechProblem.ServicePermission else SpeechProblem.PermissionDenied
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
        SpeechProblem.LanguageUnavailable
    SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_NETWORK -> SpeechProblem.Network
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> SpeechProblem.Silence
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> SpeechProblem.Busy
    SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> SpeechProblem.Interrupted
    SpeechRecognizer.ERROR_AUDIO -> SpeechProblem.Audio
    else -> SpeechProblem.Other
}
