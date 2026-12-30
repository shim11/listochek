package com.vishnya.listochek.ui

import android.speech.SpeechRecognizer
import com.vishnya.listochek.data.input.SpeechProblem
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechPermissionTest {
    @Test fun permissionErrorChecksTheCurrentGrant() {
        val code = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
        assertEquals(SpeechProblem.PermissionDenied, speechProblem(code, false))
        assertEquals(SpeechProblem.ServicePermission, speechProblem(code, true))
        assertEquals(SpeechProblem.PermissionDenied, speechProblem(null, false))
        assertEquals(SpeechProblem.Other, speechProblem(null, true))
    }

    @Test fun otherErrorsKeepTheirMeaning() {
        val expected = mapOf(
            SpeechRecognizer.ERROR_AUDIO to SpeechProblem.Audio,
            SpeechRecognizer.ERROR_NETWORK to SpeechProblem.Network,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT to SpeechProblem.Network,
            SpeechRecognizer.ERROR_NO_MATCH to SpeechProblem.Silence,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT to SpeechProblem.Silence,
            SpeechRecognizer.ERROR_CLIENT to SpeechProblem.Interrupted,
            102 to SpeechProblem.Other,
        )
        for ((code, problem) in expected) {
            assertEquals(problem, speechProblem(code, true))
            assertEquals(problem, speechProblem(code, false))
        }
    }
}
