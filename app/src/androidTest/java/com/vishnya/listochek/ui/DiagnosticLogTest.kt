package com.vishnya.listochek.ui

import android.content.Intent
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagnosticLogTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun loggerHonorsOptInRotatesExportsAndClears(): Unit = runBlocking {
        val settings = VoiceSettings(context)
        val previous = settings.values.first().diagnostics
        val log = settings.diagnostics
        suspend fun export(): String {
            val chooser = log.share()
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val intent = requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, intent.action)
            val uri = requireNotNull(intent.clipData).getItemAt(0).uri
            return context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
        }

        try {
            log.clear()
            settings.setDiagnostics(false)
            log.record("disabled-text")
            assertFalse(export().contains("disabled-text"))
            settings.setDiagnostics(true)
            repeat(52) { sequence -> log.record("test=$sequence " + "a".repeat(7_600)) }
            log.record("Молоко\nЯйца")
            val output = export()
            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
            assertTrue(output.startsWith("Listochek $version · Android "))
            assertTrue(output.contains("elapsedMs="))
            assertTrue(output.contains("Молоко\\nЯйца"))
            assertFalse(output.contains("test=0 "))
            assertTrue(output.toByteArray().size <= 256 * 1024 + 200)
            log.clear()
            assertEquals(1, export().trimEnd().lines().size)
        } finally {
            settings.setDiagnostics(previous)
            log.clear()
        }
    }
}
