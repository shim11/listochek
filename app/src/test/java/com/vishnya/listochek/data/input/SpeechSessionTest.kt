package com.vishnya.listochek.data.input

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechSessionTest {
    @Test fun servicePermissionEndsDictationWithoutRetryOrLeakingSpeech() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val logs = mutableListOf<String>()
        val session = SpeechSession(source, this, drafts::add, log = logs::add)
        val service = SpeechService("org.example.recognizer", "Распознаватель")
        session.start(VoiceOptions(), true)
        val attempt = source.attempts.single()
        attempt.events.ready()
        attempt.events.segment("Молоко")
        attempt.events.partial("Хлеб")
        attempt.events.error(SpeechProblem.ServicePermission, service)
        attempt.events.error(SpeechProblem.ServicePermission)
        assertTrue(attempt.closed)
        assertFalse(session.state.value.active)
        assertFalse(session.state.value.phase.acceptsSpeech)
        assertEquals(service, session.state.value.service)
        assertEquals("Молоко\nХлеб", drafts.single().text)
        assertFalse(logs.any { "Молоко" in it || "Хлеб" in it })
        session.clearProblem()
        assertEquals(SpeechState(), session.state.value)
        assertEquals(1, source.attempts.size)
        session.start(VoiceOptions(), false)
        assertEquals(2, source.attempts.size)
        session.interrupt()
    }

    @Test fun finalCallbackIsAcceptedOnceAndLateCallbacksCannotAffectNewAttempt() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), false)
        val first = source.attempts.single()
        first.events.ready()
        assertEquals(SpeechPhase.Listening, session.state.value.phase)
        first.events.partial("Мо")
        first.events.partial("Молоко")
        first.events.partial("Молоко")
        assertEquals("Молоко", session.state.value.transcript)
        first.events.result("Молоко")
        first.events.result("Молоко")
        assertTrue(first.closed)
        assertEquals(listOf(SpeechDraft("Молоко", VoiceOptions(), false)), drafts)
        session.start(VoiceOptions(), false)
        first.events.error(SpeechProblem.Network)
        assertEquals(SpeechPhase.Preparing, session.state.value.phase)
        session.interrupt()
    }

    @Test fun continuousRetriesKeepDraftAndStopPreventsNewAttempts() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add, restartDelay = 2)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.ready()
        assertEquals(SpeechPhase.Listening, session.state.value.phase)
        first.events.result("Молоко")
        awaitAttempts(source, 2)
        val second = source.attempts[1]
        second.events.partial("хлеб")
        second.events.error(SpeechProblem.Network)
        awaitAttempts(source, 3)
        assertEquals("Молоко\nхлеб", session.state.value.transcript)
        val third = source.attempts[2]
        session.stop()
        assertTrue(third.stopped)
        assertFalse(session.state.value.canStop)
        third.events.result("яйца")
        third.events.result("яйца")
        assertEquals(listOf(SpeechDraft("Молоко\nхлеб\nяйца", VoiceOptions(), true)), drafts)
        assertEquals(3, source.attempts.size)
    }

    @Test fun segmentedResultsCarryAlternativesWithoutRepeatingCommittedText() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val events = source.attempts.single().events
        events.segment(listOf(SpeechAlternative("хобус", .55f), SpeechAlternative("хумус", .4f)))
        session.stop()
        events.result(listOf(SpeechAlternative("хобус и хлеб"), SpeechAlternative("хобус и лаваш", .2f)))
        val draft = drafts.single()
        assertEquals(listOf("хобус", "и хлеб"), draft.parts)
        assertEquals(listOf(0, 1), draft.variants.map { it.index })
        assertEquals("хумус", draft.variants[0].alternatives[1].text)
        assertEquals("и лаваш", draft.variants[1].alternatives[1].text)
    }

    @Test fun unavailableServiceAndBoundedRetries() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add, restartDelay = 2)
        session.start(VoiceOptions(), false)
        source.attempts.single().events.error(SpeechProblem.ServiceMissing)
        assertEquals(SpeechProblem.ServiceMissing, session.state.value.problem)
        assertTrue(drafts.isEmpty())
        session.start(VoiceOptions(), true)
        source.attempts[1].events.error(SpeechProblem.Busy)
        awaitAttempts(source, 3)
        source.attempts[2].events.error(SpeechProblem.Busy)
        awaitAttempts(source, 4)
        source.attempts[3].events.error(SpeechProblem.Busy)
        assertEquals(SpeechProblem.Busy, session.state.value.problem)
        assertEquals(4, source.attempts.size)
    }

    @Test fun interruptionKeepsPartialWithoutImmediateAddition() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.showProblem(SpeechProblem.PermissionDenied)
        assertEquals(SpeechPhase.Failed, session.state.value.phase)
        session.start(VoiceOptions(), false)
        source.attempts.single().events.partial("2 литра молока")
        session.interrupt()
        assertTrue(source.attempts.single().closed)
        source.attempts.single().events.result("Другая фраза")
        assertEquals(listOf(SpeechDraft("2 литра молока", VoiceOptions(), true)), drafts)
    }

    @Test fun segmentedCallbacksCommitOnceAndLogMonotonicTimings() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val logs = mutableListOf<String>()
        var time = 1_000L
        val session = SpeechSession(source, this, drafts::add, now = { time }, log = logs::add)
        session.start(VoiceOptions(), true)
        assertEquals(SpeechPhase.Preparing, session.state.value.phase)
        val first = source.attempts.single()
        first.events.level(0.4f)
        assertEquals(null, session.state.value.level)
        time = 1_080
        first.events.ready()
        assertEquals(SpeechPhase.Listening, session.state.value.phase)
        first.events.level(0f)
        assertEquals(0f, session.state.value.level)
        first.events.beginning()
        assertEquals(SpeechPhase.Dictating, session.state.value.phase)
        first.events.level(0.7f)
        assertEquals(0.7f, session.state.value.level)
        first.events.partial("Мо")
        time = 1_200
        first.events.processing()
        assertEquals(SpeechPhase.Processing, session.state.value.phase)
        assertEquals(null, session.state.value.level)
        time = 1_270
        first.events.segment("Молоко")
        assertEquals("Молоко", session.state.value.transcript)
        first.events.partial("Яй")
        first.events.partial("Яйца")
        first.events.segment("Яйца")
        first.events.result("Молоко Яйца")
        first.events.endSegments()
        assertEquals(SpeechPhase.Restarting, session.state.value.phase)
        awaitAttempts(source, 2)
        time = 1_312
        source.attempts[1].events.ready()
        session.stop()
        assertEquals(SpeechPhase.Finishing, session.state.value.phase)
        source.attempts[1].events.error(SpeechProblem.Silence)
        first.events.error(SpeechProblem.Network)
        assertEquals(SpeechState(), session.state.value)
        assertEquals("Молоко\nЯйца", drafts.single().text)
        assertTrue(logs.any { "readyInMs=80" in it })
        assertTrue(logs.any { "afterSpeechMs=70" in it })
        assertTrue(logs.any { "restartReadyInMs=42" in it })
        assertTrue(logs.any { "ended session" in it && "ignored" in it })
    }

    @Test fun silenceInLaterAttemptsDoesNotReportAFalseErrorAndUserCanStopDuringRestart() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add, restartDelay = 3)
        session.start(VoiceOptions(), true)
        source.attempts[0].events.result("Молоко")
        awaitAttempts(source, 2)
        source.attempts[1].events.error(SpeechProblem.Silence)
        awaitAttempts(source, 3)
        source.attempts[2].events.error(SpeechProblem.Silence)
        awaitAttempts(source, 4)
        source.attempts[3].events.error(SpeechProblem.Silence)
        assertEquals("Молоко", drafts.single().text)
        assertEquals(SpeechState(), session.state.value)
        session.start(VoiceOptions(), true)
        source.attempts[4].events.result("Хлеб")
        session.stop()
        delay(10)
        assertEquals(5, source.attempts.size)
        assertEquals("Хлеб", drafts.last().text)
        assertEquals(SpeechState(), session.state.value)
    }

    @Test fun finalSpokenAgainInAnotherAttemptIsKept() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        source.attempts[0].events.result("Яйца")
        awaitAttempts(source, 2)
        session.stop()
        source.attempts[1].events.result("Яйца")
        assertEquals("Яйца\nЯйца", drafts.single().text)
    }

    @Test fun latestPartialIsReplacedByFinalAndOnlyStopPublishesDictation() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val events = source.attempts.single().events
        events.ready()
        events.beginning()
        events.partial("два литра")
        events.partial("два литра молока упаковка")
        events.processing()
        session.stop()
        assertTrue(drafts.isEmpty())
        events.result("два литра молока упаковку яиц")
        assertEquals("два литра молока упаковку яиц", drafts.single().text)
        assertEquals(1, source.attempts.size)
    }

    @Test fun accumulatedPartialAfterSegmentsKeepsOnlyNewTailOnError() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val events = source.attempts.single().events
        events.segment("Два литра молока")
        events.partial("два литра молока,")
        assertEquals("Два литра молока", session.state.value.transcript)
        events.partial("два литра молока, упаковку яиц")
        events.partial("два литра молока, упаковку яиц")
        events.error(SpeechProblem.Network)
        awaitAttempts(source, 2)
        session.stop()
        source.attempts[1].events.result("килограмм помидоров полкило огурцов")
        assertEquals(listOf("Два литра молока", "упаковку яиц", "килограмм помидоров полкило огурцов"),
            drafts.single().parts)
    }

    @Test fun cumulativeFinalWithPunctuationKeepsOnlyNewTextAndAlignedAlternatives() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val events = source.attempts.single().events
        events.segment("Два литра молока")
        events.segment("Упаковку яиц")
        events.beginning()
        session.stop()
        events.result(listOf(
            SpeechAlternative("два литра молока, упаковку яиц, килограмм помидоров", .7f),
            SpeechAlternative("Два литра молока упаковку яиц килограмм помидор", .4f),
        ))
        assertEquals(listOf("Два литра молока", "Упаковку яиц", "килограмм помидоров"), drafts.single().parts)
        assertEquals(listOf("килограмм помидоров", "килограмм помидор"),
            drafts.single().variants.single().alternatives.map { it.text })
    }

    @Test fun repeatedProductInNewSegmentOrFreshFinalIsRetained() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val events = source.attempts.single().events
        events.segment("Яйца")
        events.beginning()
        events.partial("Яйца")
        events.segment("Яйца")
        events.beginning()
        session.stop()
        events.result("Яйца")
        assertEquals(listOf("Яйца", "Яйца", "Яйца"), drafts.single().parts)
    }

    @Test fun stopDuringSegmentProcessingStopsRecognizerWhenItReturnsToListening() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.processing()
        session.stop()
        assertFalse(first.stopped)
        first.events.segment("Молоко")
        assertTrue(first.stopped)
        first.events.segment("Яйца")
        first.events.endSegments()
        assertEquals("Молоко\nЯйца", drafts.single().text)
    }

    @Test fun userStopAfterSegmentAndEndOfSpeechRequestsTerminalImmediately() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val logs = mutableListOf<String>()
        val session = SpeechSession(source, this, drafts::add, log = logs::add)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.segment("Молоко")
        first.events.segment("Яйца")
        first.events.processing()
        session.stop()
        session.stop()
        assertEquals(1, first.stopCount)
        assertTrue(drafts.isEmpty())
        first.events.endSegments()
        first.events.result("Молоко Яйца")
        assertEquals(listOf("Молоко", "Яйца"), drafts.single().parts)
        assertEquals(SpeechState(), session.state.value)
        assertEquals(1, source.attempts.size)
        assertTrue(logs.any { "stopListening reason=user afterEndOfSpeech=true segmented=true" in it })
        assertFalse(logs.any { "timeout" in it })
    }

    @Test fun userStopWithPendingSegmentWaitsForFinalAndKeepsItOnce() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.segment("Молоко")
        first.events.partial("Молоко, упако")
        first.events.processing()
        session.stop()
        assertTrue(first.stopped)
        assertTrue(drafts.isEmpty())
        first.events.partial("Молоко, упаковку яиц")
        first.events.segment("Упаковку яиц")
        first.events.result("Молоко упаковку яиц")
        first.events.endSegments()
        assertEquals(1, first.stopCount)
        assertEquals(listOf("Молоко", "Упаковку яиц"), drafts.single().parts)
    }

    @Test fun userStopKeepsUncommittedTailWhenTerminalRepeatsOnlyCommittedSegments() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.segment("Молоко")
        first.events.partial("Молоко, Яйца")
        first.events.processing()
        session.stop()
        first.events.result("Молоко")
        first.events.endSegments()
        assertEquals(listOf("Молоко", "Яйца"), drafts.single().parts)
    }

    @Test fun userStopKeepsPendingWordsBeyondTheLastSegment() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.segment("Молоко")
        first.events.partial("Молоко, Яйца Хлеб")
        first.events.processing()
        session.stop()
        first.events.segment("Яйца")
        first.events.endSegments()
        assertEquals(listOf("Молоко", "Яйца", "Хлеб"), drafts.single().parts)
    }

    @Test fun requestedSegmentModeStopsBeforeFirstSegmentAndKeepsPendingOnTimeout() = runBlocking {
        val source = FakeSpeech(requestsSegments = true)
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add, stopTimeout = 40)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.partial("Молоко")
        first.events.processing()
        session.stop()
        assertTrue(first.stopped)
        assertTrue(drafts.isEmpty())
        withTimeout(1_000) { while (drafts.isEmpty()) delay(2) }
        first.events.result("Молоко")
        assertEquals(listOf("Молоко"), drafts.single().parts)
        assertEquals(SpeechState(), session.state.value)
    }

    @Test fun ordinaryShortInputAfterEndOfSpeechStillWaitsForResult() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add)
        session.start(VoiceOptions(), false)
        val first = source.attempts.single()
        first.events.partial("Молоко")
        first.events.processing()
        session.stop()
        assertFalse(first.stopped)
        first.events.result("Молоко")
        assertEquals(listOf(SpeechDraft("Молоко", VoiceOptions(), false)), drafts)
    }

    @Test fun watchdogRequestsFinalAndRetriesInsteadOfPublishingDuringDictation() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add, attemptTimeout = 30, stopTimeout = 100)
        session.start(VoiceOptions(), true)
        val first = source.attempts.single()
        first.events.partial("Молоко")
        withTimeout(1_000) { while (!first.stopped) delay(2) }
        assertTrue(drafts.isEmpty())
        first.events.result("Два литра молока")
        awaitAttempts(source, 2)
        assertTrue(drafts.isEmpty())
        session.stop()
        source.attempts[1].events.result("Яйца")
        assertEquals("Два литра молока\nЯйца", drafts.single().text)
    }

    @Test fun missingTerminalAfterWatchdogPreservesPartialAndEarlierFinal() = runBlocking {
        val source = FakeSpeech()
        val drafts = mutableListOf<SpeechDraft>()
        val session = SpeechSession(source, this, drafts::add, attemptTimeout = 40, stopTimeout = 20)
        session.start(VoiceOptions(), true)
        source.attempts[0].events.result("Молоко")
        awaitAttempts(source, 2)
        source.attempts[1].events.partial("Яйца")
        awaitAttempts(source, 3)
        assertTrue(source.attempts[1].closed)
        assertTrue(drafts.isEmpty())
        assertEquals("Молоко\nЯйца", session.state.value.transcript)
        session.stop()
        source.attempts[2].events.result("Хлеб")
        assertEquals("Молоко\nЯйца\nХлеб", drafts.single().text)
    }

    private suspend fun awaitAttempts(source: FakeSpeech, count: Int) = withTimeout(1_000) {
        while (source.attempts.size < count) delay(2)
    }

    private class FakeSpeech(private val requestsSegments: Boolean = false) : SpeechSource {
        val attempts = mutableListOf<Attempt>()
        override fun create(options: VoiceOptions) = Attempt(requestsSegments).also(attempts::add)
    }

    private class Attempt(override val requestsSegments: Boolean) : SpeechAttempt {
        lateinit var events: SpeechEvents
        var stopped = false
        var stopCount = 0
        var closed = false
        override fun start(events: SpeechEvents) { this.events = events }
        override fun stop() { stopped = true; stopCount++ }
        override fun close() { closed = true }
    }
}
