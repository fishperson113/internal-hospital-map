package com.example

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class MapSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val maps = (applicationContext as MapApplication).container.hospitalMapDataSource
        // A rejected map is retried at the next scheduled run, without a tight retry loop.
        return if (maps.refresh()) Result.success() else Result.failure()
    }

    companion object {
        fun schedule(context: Context) {
            val job = PeriodicWorkRequestBuilder<MapSyncWorker>(15, TimeUnit.MINUTES)
                .setInitialDelay(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork("tower-map", ExistingPeriodicWorkPolicy.KEEP, job)
        }
    }
}
