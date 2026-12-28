package com.vishnya.listochek.data.sync

import android.os.SystemClock
import android.util.Log
import com.vishnya.listochek.BuildConfig
import java.security.MessageDigest

internal object SyncLog {
    private const val TAG = "ListochekSync"
    val enabled = BuildConfig.DEMO || BuildConfig.DEBUG

    fun now() = SystemClock.elapsedRealtime()

    // Только случайные UUID операций. Не выводим содержимое, идентификаторы аккаунта или исключения.
    fun trace(id: String): String {
        if (!enabled) return ""
        return MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            .take(6).joinToString("") { "%02x".format(it) }
    }

    fun event(name: String, fields: String = "", start: Long? = null) {
        if (!enabled) return
        val elapsed = if (start == null) "" else " durationMs=${now() - start}"
        Log.i(TAG, "event=$name atMs=${System.currentTimeMillis()} $fields$elapsed")
    }
}
