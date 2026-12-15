package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.itemNameKey
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal enum class SpeechProblem {
    PermissionDenied, PermissionBlocked, ServiceMissing, LocalUnavailable, LanguageUnavailable,
    Network, Silence, Busy, Interrupted, Audio, Other,
}

internal enum class SpeechPhase {
    Idle, Preparing, Listening, Dictating, Processing, Restarting, Finishing, Failed;

    val acceptsSpeech get() = this == Listening || this == Dictating
}

internal data class SpeechState(
    val phase: SpeechPhase = SpeechPhase.Idle,
    val transcript: String = "",
    val level: Float? = null,
    val problem: SpeechProblem? = null,
    val canStop: Boolean = false,
    val continuous: Boolean = false,
) {
    val active get() = phase != SpeechPhase.Idle && phase != SpeechPhase.Failed
}

internal data class SpeechAlternative(val text: String, val confidence: Float? = null)
internal data class SpeechVariants(val index: Int, val alternatives: List<SpeechAlternative>)
internal data class SpeechDraft(
    val text: String,
    val options: VoiceOptions,
    val review: Boolean,
    val parts: List<String> = text.split('\n'),
    val variants: List<SpeechVariants> = emptyList(),
)

internal const val MAX_SPEECH_RESULTS = 4

internal interface SpeechSource {
    fun forSession(): SpeechSource = this
    fun create(options: VoiceOptions): SpeechAttempt
    fun create(options: VoiceOptions, continuous: Boolean, trace: (String) -> Unit): SpeechAttempt = create(options)
}

internal interface SpeechAttempt {
    fun start(events: SpeechEvents)
    fun stop()
    fun close()
}

internal interface SpeechEvents {
    fun ready()
    fun beginning() {}
    fun segment(text: String) {}
    fun segment(alternatives: List<SpeechAlternative>) = segment(alternatives.firstOrNull()?.text.orEmpty())
    fun endSegments() {}
    fun level(normalized: Float)
    fun partial(text: String)
    fun processing()
    fun result(text: String)
    fun result(alternatives: List<SpeechAlternative>) = result(alternatives.firstOrNull()?.text.orEmpty())
    fun error(problem: SpeechProblem)
}

internal class SpeechSession(
    private val source: SpeechSource,
    private val scope: CoroutineScope,
    private val onDraft: (SpeechDraft) -> Unit,
    private val restartDelay: Long = 0,
    private val stopTimeout: Long = 5_000,
    private val attemptTimeout: Long = 45_000,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit = {},
    private val logging: () -> Boolean = { true },
) {
    private val mutableState = MutableStateFlow(SpeechState())
    val state = mutableState.asStateFlow()
    private var run: Dictation? = null
    private var attempt: SpeechAttempt? = null
    private var generation = 0L
    private var nextAttempt: Job? = null
    private var watchdog: Job? = null

    fun start(options: VoiceOptions, continuous: Boolean) {
        if (run != null) return
        val current = Dictation(ids.incrementAndGet(), options, continuous, source.forSession())
        run = current
        trace(current, "start language=${options.language} method=${options.method} continuous=$continuous")
        startAttempt(current)
    }

    fun stop() {
        val current = run ?: return
        if (current.stopping) return
        current.stopping = true
        trace(current, "user stop")
        val active = attempt
        if (active == null) {
            finish(current)
        } else {
            show(current, SpeechPhase.Finishing)
            setWatchdog(current, stopTimeout)
            if (!current.ended) active.stop()
        }
    }

    fun interrupt() {
        val current = run ?: return
        trace(current, "interrupted by lifecycle")
        finish(current, SpeechProblem.Interrupted, keepPartial = true)
    }

    fun clearProblem() {
        if (run == null && mutableState.value.problem != null) mutableState.value = SpeechState()
    }

    fun showProblem(problem: SpeechProblem) {
        log("voice permission/service before session: $problem")
        if (run == null) mutableState.value = SpeechState(SpeechPhase.Failed, problem = problem)
    }

    private fun startAttempt(current: Dictation) {
        if (run !== current || current.stopping) return
        val number = ++current.sessions
        current.ended = false
        val attemptStarted = now()
        var endOfSpeech: Long? = null
        val committed = mutableListOf<String>()
        val id = ++generation
        fun traceAttempt(event: String) = log("voice session=${current.id} attempt=$number $event")
        show(current, if (number == 1) SpeechPhase.Preparing else SpeechPhase.Restarting)
        setWatchdog(current, attemptTimeout)
        traceAttempt("start")
        val active = current.source.create(current.options, current.continuous, ::traceAttempt)
        attempt = active
        active.start(object : SpeechEvents {
            private fun valid(event: String): Boolean {
                if (id == generation && run === current) return true
                val reason = if (run === current) "previous attempt" else "ended session"
                traceAttempt("ignored $event: $reason")
                return false
            }

            override fun ready() {
                if (!valid("ready") || current.stopping) return
                val time = now()
                val gap = current.lastTerminal?.let { " restartReadyInMs=${time - it}" }.orEmpty()
                traceAttempt("ready readyInMs=${time - attemptStarted}$gap")
                current.ended = false
                if (mutableState.value.phase != SpeechPhase.Dictating) show(current, SpeechPhase.Listening)
            }

            override fun beginning() {
                if (!valid("begin") || current.stopping) return
                traceAttempt("begin")
                current.ended = false
                endOfSpeech = null
                show(current, SpeechPhase.Dictating, mutableState.value.level)
                setWatchdog(current, attemptTimeout)
            }

            override fun level(normalized: Float) {
                if (id == generation && run === current &&
                    mutableState.value.phase.acceptsSpeech && normalized.isFinite()) {
                    mutableState.value = mutableState.value.copy(level = normalized.coerceIn(0f, 1f))
                }
            }

            override fun partial(text: String) {
                if (!valid("partial") || text.isBlank()) return
                traceAttempt("partial=$text")
                current.partial = text.trim()
                val state = mutableState.value
                val phase = if (state.phase == SpeechPhase.Listening) SpeechPhase.Dictating else state.phase
                show(current, phase, state.level)
            }

            override fun processing() {
                if (!valid("end of speech")) return
                traceAttempt("end of speech")
                endOfSpeech = now()
                current.ended = true
                show(current, if (current.stopping) SpeechPhase.Finishing else SpeechPhase.Processing)
            }

            override fun segment(text: String) = segment(listOf(SpeechAlternative(text)))

            override fun segment(alternatives: List<SpeechAlternative>) {
                val text = alternatives.firstOrNull()?.text.orEmpty()
                if (!valid("segment") || text.isBlank()) return
                traceAttempt("segment=$text" + latency(endOfSpeech))
                committed += text.trim()
                current.partial = ""
                append(current, text, alternatives)
                if (!current.stopping) {
                    current.ended = false
                    setWatchdog(current, attemptTimeout)
                    show(current, SpeechPhase.Listening)
                } else {
                    show(current, SpeechPhase.Finishing)
                }
            }

            override fun endSegments() {
                if (!valid("end segments")) return
                traceAttempt("end of segmented attempt")
                if (committed.isEmpty()) {
                    error(SpeechProblem.Silence)
                    return
                }
                preservePartial(current)
                complete(current)
            }

            override fun result(text: String) = result(listOf(SpeechAlternative(text)))

            override fun result(alternatives: List<SpeechAlternative>) {
                val text = alternatives.firstOrNull()?.text.orEmpty()
                if (!valid("final")) return
                traceAttempt("final=$text" + latency(endOfSpeech))
                if (text.isBlank()) {
                    if (committed.isEmpty()) error(SpeechProblem.Silence) else endSegments()
                    return
                }
                current.partial = ""
                if (committed.isEmpty()) {
                    append(current, text, alternatives)
                } else {
                    val prefix = committed.joinToString(" ")
                    val normalized = itemNameKey(text)
                    if (normalized != itemNameKey(prefix) && normalized != itemNameKey(committed.last())) {
                        val normalizedText = cleanItemName(text)
                        val remainder = if (normalizedText.startsWith("$prefix ", ignoreCase = true)) {
                            normalizedText.drop(prefix.length).trim()
                        } else normalizedText
                        if (remainder.isNotEmpty()) {
                            val variantRemainders = if (remainder == normalizedText) alternatives else {
                                alternatives.mapNotNull { variant ->
                                    val variantText = cleanItemName(variant.text)
                                    variant.copy(text = variantText.drop(prefix.length).trim())
                                        .takeIf { variantText.startsWith("$prefix ", ignoreCase = true) }
                                }
                            }
                            append(current, remainder, variantRemainders)
                        }
                    }
                }
                complete(current)
            }

            override fun error(problem: SpeechProblem) {
                if (!valid("error $problem")) return
                traceAttempt("error=$problem" + latency(endOfSpeech))
                current.lastTerminal = now()
                closeAttempt()
                preservePartial(current)
                if (current.stopping || !current.continuous || problem !in retryable || ++current.errors > 2) {
                    finish(current, problem)
                } else {
                    scheduleNext(current, "retry $problem", retryDelay(problem, current.errors))
                }
            }
        })
    }

    private fun complete(current: Dictation) {
        current.lastTerminal = now()
        closeAttempt()
        current.errors = 0
        if (current.stopping || !current.continuous) finish(current)
        else scheduleNext(current, "completed attempt", restartDelay)
    }

    private fun retryDelay(problem: SpeechProblem, errors: Int) = when (problem) {
        SpeechProblem.Busy, SpeechProblem.Network -> maxOf(restartDelay, 250) * errors
        else -> maxOf(restartDelay, 100)
    }

    private fun scheduleNext(current: Dictation, reason: String, wait: Long) {
        if (current.sessions >= 20 || current.fragments.sumOf(String::length) >= MAX_TEXT) {
            trace(current, "dictation limit reached")
            finish(current)
            return
        }
        trace(current, "restart reason=$reason delayMs=$wait")
        show(current, SpeechPhase.Restarting)
        nextAttempt = scope.launch {
            if (wait > 0) delay(wait) else yield()
            nextAttempt = null
            startAttempt(current)
        }
    }

    private fun latency(endedAt: Long?) =
        endedAt?.let { " afterSpeechMs=${now() - it}" }.orEmpty()

    private fun trace(current: Dictation, event: String) =
        log("voice session=${current.id} attempt=${current.sessions} $event")

    private fun setWatchdog(current: Dictation, timeout: Long) {
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(timeout)
            trace(current, "timeout afterMs=$timeout")
            finish(current, SpeechProblem.Interrupted, keepPartial = true)
        }
    }

    private fun show(current: Dictation, phase: SpeechPhase, level: Float? = null) {
        mutableState.value = SpeechState(
            phase, transcript(current), level, canStop = !current.stopping,
            continuous = current.continuous,
        )
    }

    private fun transcript(current: Dictation) =
        (current.fragments + listOf(current.partial).filter(String::isNotBlank)).joinToString("\n")

    private fun append(current: Dictation, text: String, results: List<SpeechAlternative> = emptyList()) {
        val clean = text.trim()
        if (clean.isNotEmpty()) {
            val distinct = results.take(MAX_SPEECH_RESULTS).filter { it.text.isNotBlank() }
                .distinctBy { itemNameKey(it.text) }
            if (distinct.size > 1 || distinct.any { it.confidence != null }) {
                current.variants += SpeechVariants(current.fragments.size, distinct)
                if (logging()) log("voice hypotheses=" + distinct.joinToString {
                    "${it.text} confidence=${it.confidence}"
                })
            }
            current.fragments += clean
        }
    }

    private fun preservePartial(current: Dictation) {
        if (current.partial.isBlank()) return
        append(current, current.partial)
        current.partial = ""
        current.partialPreserved = true
    }

    private fun finish(current: Dictation, problem: SpeechProblem? = null, keepPartial: Boolean = false) {
        if (run !== current) return
        run = null
        nextAttempt?.cancel()
        nextAttempt = null
        closeAttempt()
        if (keepPartial) preservePartial(current)
        val text = transcript(current)
        val visibleProblem = problem.takeUnless { current.stopping ||
            text.isNotBlank() && it == SpeechProblem.Silence }
        trace(current, "finish problem=$problem shown=$visibleProblem accumulated=$text")
        mutableState.value = if (visibleProblem == null) SpeechState()
            else SpeechState(SpeechPhase.Failed, problem = visibleProblem)
        if (text.isNotBlank()) {
            onDraft(SpeechDraft(text, current.options, current.continuous || problem != null || current.partialPreserved,
                current.fragments.toList(), current.variants.toList()))
        }
    }

    private fun closeAttempt() {
        generation++
        watchdog?.cancel()
        watchdog = null
        attempt?.close()
        attempt = null
    }

    private class Dictation(
        val id: Long, val options: VoiceOptions, val continuous: Boolean, val source: SpeechSource,
    ) {
        val fragments = mutableListOf<String>()
        val variants = mutableListOf<SpeechVariants>()
        var partial = ""
        var partialPreserved = false
        var stopping = false
        var ended = false
        var errors = 0
        var sessions = 0
        var lastTerminal: Long? = null
    }

    companion object {
        private val ids = AtomicLong()
        private const val MAX_TEXT = 4_000
        private val retryable = setOf(SpeechProblem.Silence, SpeechProblem.Busy, SpeechProblem.Network)
    }
}
