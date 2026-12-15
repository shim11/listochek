package com.vishnya.listochek.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import com.vishnya.listochek.R
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal class DiagnosticLog(private val context: Context) {
    private val files = File(context.noBackupFilesDir, "voice-diagnostics")
    private val current = File(files, "current.txt")
    private val previous = File(files, "previous.txt")
    private val shared = File(context.cacheDir, "voice-diagnostics/listochek-diagnostics.txt")
    private val actions = Channel<suspend () -> Unit>(128)
    @Volatile var enabled = false

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (action in actions) action()
        }
    }

    fun record(message: String) {
        if (!enabled) return
        val elapsed = SystemClock.elapsedRealtime()
        val text = message.take(8_000).replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")
        actions.trySend {
            if (enabled) try {
                val entry = "${System.currentTimeMillis()} elapsedMs=$elapsed $text\n".encodeToByteArray()
                if (!files.exists() && !files.mkdirs()) throw IOException("Cannot create diagnostic storage")
                if (current.length() + entry.size > FILE_LIMIT) {
                    delete(previous)
                    if (!current.renameTo(previous)) throw IOException("Cannot rotate diagnostic storage")
                }
                current.appendBytes(entry)
            } catch (_: IOException) {
                // An unavailable log does not affect recognition or saving the list.
            }
        }
    }

    suspend fun clear() = request {
        listOf(current, previous, shared).forEach(::delete)
    }

    suspend fun share() = request {
        val directory = requireNotNull(shared.parentFile)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Cannot create export directory")
        }
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        shared.outputStream().use { output ->
            output.write("Listochek $version · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n"
                .encodeToByteArray())
            for (file in listOf(previous, current)) {
                if (file.exists()) file.inputStream().use { it.copyTo(output) }
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", shared)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("Listochek diagnostics", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Intent.createChooser(send, context.getString(R.string.diagnostic_export))
    }

    private suspend fun <T> request(action: () -> T): T {
        val result = CompletableDeferred<Result<T>>()
        actions.send { result.complete(runCatching(action)) }
        return result.await().getOrThrow()
    }

    private fun delete(file: File) {
        if (file.exists() && !file.delete()) throw IOException("Cannot clear diagnostic storage")
    }

    companion object {
        private const val FILE_LIMIT = 128 * 1024
    }
}
