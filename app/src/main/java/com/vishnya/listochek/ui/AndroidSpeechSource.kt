package com.vishnya.listochek.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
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
    var allowSegments: Boolean = true,
)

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
        if (continuous && support.allowSegments && Build.VERSION.SDK_INT >= 33) requestSegments(this)
    }
    @RequiresApi(33)
    private fun requestSegments(intent: Intent) {
        val silence = RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS
        intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, silence)
        intent.putExtra(silence, 1_800L)
    }

    private var recognizer: SpeechRecognizer? = null
    private var events: SpeechEvents? = null
    private var supportTimeout: Runnable? = null
    private var listening = false
    private var stopping = false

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
            if (recognizer === local && !listening) localUnavailable()
        }
        supportTimeout = timeout
        handler.postDelayed(timeout, 3_000)
        val languageRequest = Intent(request).apply {
            removeExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION)
            removeExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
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
                if (recognizer === local && !stopping && !listening) localUnavailable()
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
            val system = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = system
            listen(system, false)
        }
    }

    private fun listen(target: SpeechRecognizer, local: Boolean) = safely(SpeechProblem.Other) {
        trace("recognizer=${if (local) "local" else "system"} segmentedRequested=${continuous && support.allowSegments && Build.VERSION.SDK_INT >= 33}")
        var heardSpeech = false
        var ready = false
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

            override fun onResults(results: Bundle?) { current("final")?.result(results.alternatives()) }

            override fun onSegmentResults(segmentResults: Bundle) {
                current("segment")?.let {
                    heardSpeech = true
                    it.segment(segmentResults.alternatives())
                }
            }

            override fun onEndOfSegmentedSession() { current("end segments")?.endSegments() }

            override fun onError(error: Int) {
                val sink = current("error $error") ?: return
                trace("Android error code=$error")
                val problem = speechProblem(error)
                if (Build.VERSION.SDK_INT >= 33 && support.allowSegments && continuous && !ready &&
                    !heardSpeech && !stopping && error == SpeechRecognizer.ERROR_CLIENT) {
                    retryWithoutSegments(local)
                } else if (local && options.method == SpeechMethod.Automatic && !heardSpeech && !stopping &&
                    problem in setOf(SpeechProblem.LanguageUnavailable, SpeechProblem.Network, SpeechProblem.Other)) {
                    localUnavailable()
                } else {
                    sink.error(problem)
                }
            }
        })
        listening = true
        target.startListening(request)
    }

    @RequiresApi(33)
    private fun retryWithoutSegments(local: Boolean) {
        trace("restart without segmentation after client error before readiness")
        support.allowSegments = false
        request.removeExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION)
        request.removeExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
        releaseRecognizer()
        if (local) startKnownLocal() else startSystem()
    }

    override fun stop() {
        stopping = true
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
        listening = false
        current?.destroy()
    }

    private inline fun safely(fallback: SpeechProblem, operation: () -> Unit) {
        try {
            operation()
        } catch (_: SecurityException) {
            events?.error(SpeechProblem.PermissionDenied)
        } catch (_: RuntimeException) {
            if (fallback == SpeechProblem.LocalUnavailable) localUnavailable() else events?.error(fallback)
        }
    }
}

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

private fun speechProblem(error: Int) = when (error) {
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> SpeechProblem.PermissionDenied
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
        SpeechProblem.LanguageUnavailable
    SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_NETWORK -> SpeechProblem.Network
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> SpeechProblem.Silence
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> SpeechProblem.Busy
    SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> SpeechProblem.Interrupted
    SpeechRecognizer.ERROR_AUDIO -> SpeechProblem.Audio
    else -> SpeechProblem.Other
}
