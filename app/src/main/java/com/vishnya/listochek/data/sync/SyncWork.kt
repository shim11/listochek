package com.vishnya.listochek.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.vishnya.listochek.ListochekApplication
import java.util.concurrent.TimeUnit

internal fun scheduleSync(manager: WorkManager, profile: Profile) {
    val input = Data.Builder().putString("importId", profile.importId)
        .putLong("scheduled", SyncLog.now()).build()
    val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    val request = OneTimeWorkRequest.Builder(SyncWorker::class.java)
        .setConstraints(constraints)
        .setInputData(input)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
        .build()
    manager.enqueueUniqueWork("sync-${profile.importId}", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
}

internal class SyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val scheduled = inputData.getLong("scheduled", 0)
        SyncLog.event("worker", "attempt=$runAttemptCount", scheduled.takeIf { it in 1..SyncLog.now() })
        val coordinator = (applicationContext as ListochekApplication).sync ?: return Result.success()
        val id = inputData.getString("importId") ?: return Result.failure()
        return if (coordinator.work(id)) Result.success() else Result.retry()
    }
}
