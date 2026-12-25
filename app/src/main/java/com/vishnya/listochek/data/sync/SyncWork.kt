package com.vishnya.listochek.data.sync

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager

// В 0.8.4 зависимость нужна только для компиляции. Worker должен повторно проверять членство.
internal fun scheduleSync(manager: WorkManager, worker: Class<out ListenableWorker>, profile: Profile) {
    val input = Data.Builder().putString("importId", profile.importId).build()
    val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    val request = OneTimeWorkRequest.Builder(worker).setConstraints(constraints).setInputData(input).build()
    manager.enqueueUniqueWork("sync-${profile.importId}", ExistingWorkPolicy.KEEP, request)
}
