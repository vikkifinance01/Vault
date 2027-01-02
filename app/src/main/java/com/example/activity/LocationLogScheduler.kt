package com.example.activity

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.di.AppContainer
import java.util.concurrent.TimeUnit

/**
 * Periodic worker that captures a real GPS / Wi-Fi / cell-tower location snapshot every 30 minutes
 * when location logging is enabled and location permission is granted.
 * Deduplicates against recent foreground service captures to avoid double entries.
 */
class LocationLogWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val container = AppContainer.getInstance(applicationContext)
        val settings = container.settingsRepository.getCurrent()
        if (!settings.logLocationEnabled || !LocationSnapshotCollector.hasLocationPermission(applicationContext)) {
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val lastMs = container.repository.getLatestLocationTimestampMs() ?: 0L
        if (now - lastMs < LocationLogScheduler.DEDUP_WINDOW_MS) {
            return Result.success()
        }

        val snapshot = LocationSnapshotCollector.captureSnapshot(applicationContext, "Scheduled (30m)")
            ?: return Result.success()

        container.repository.insertLocationLog(snapshot)
        if (settings.autoExportDailyCsv) {
            container.csvExporter.exportDate(snapshot.dateKey)
        }
        return Result.success()
    }
}

object LocationLogScheduler {
    private const val PERIODIC_WORK_NAME = "loopvault_location_30m"
    const val INTERVAL_MINUTES = 30L
    const val INTERVAL_MS = INTERVAL_MINUTES * 60_000L
    const val DEDUP_WINDOW_MS = 25L * 60_000L

    fun schedulePeriodic(
        context: Context,
        enabled: Boolean,
        replaceExisting: Boolean = false
    ) {
        if (!enabled) {
            cancel(context)
            return
        }
        val request = PeriodicWorkRequestBuilder<LocationLogWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
            .build()
        val policy = if (replaceExisting) {
            ExistingPeriodicWorkPolicy.UPDATE
        } else {
            ExistingPeriodicWorkPolicy.KEEP
        }
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, policy, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK_NAME)
    }
}
