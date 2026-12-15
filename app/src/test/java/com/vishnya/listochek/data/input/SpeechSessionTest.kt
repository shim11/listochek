package com.vishnya.listochek.data.input

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechSessionTest {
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

    private suspend fun awaitAttempts(source: FakeSpeech, count: Int) = withTimeout(1_000) {
        while (source.attempts.size < count) delay(2)
    }

    private class FakeSpeech : SpeechSource {
        val attempts = mutableListOf<Attempt>()
        override fun create(options: VoiceOptions) = Attempt().also(attempts::add)
    }

    private class Attempt : SpeechAttempt {
        lateinit var events: SpeechEvents
        var stopped = false
        var closed = false
        override fun start(events: SpeechEvents) { this.events = events }
        override fun stop() { stopped = true }
        override fun close() { closed = true }
    }
}
