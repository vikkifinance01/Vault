package com.example.drive

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.example.data.model.RecorderSettings
import java.util.Calendar
import java.util.concurrent.TimeUnit

object DriveSyncScheduler {
    private const val UNIQUE_WORK_NAME = "loopvault_drive_upload"
    private const val DAILY_PERIODIC_WORK_NAME = "loopvault_drive_daily_upload"

    fun enqueueImmediateOrConstrained(
        context: Context,
        settings: RecorderSettings,
        ignoreWifiConstraint: Boolean = false
    ) {
        val networkType = if (settings.driveWifiOnly && !ignoreWifiConstraint) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()

        val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun scheduleDailyUpload(
        context: Context,
        settings: RecorderSettings,
        replaceExisting: Boolean = false
    ) {
        if (!settings.driveAutoUpload || settings.driveAccountEmail.isNullOrBlank()) {
            cancelDailyUpload(context)
            return
        }

        val networkType = if (settings.driveWifiOnly) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()

        val initialDelayMs = millisUntilNextDailyWindow(hourOfDay = 1, minute = 0)
        val request = PeriodicWorkRequestBuilder<DriveUploadWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()

        val policy = if (replaceExisting) {
            ExistingPeriodicWorkPolicy.UPDATE
        } else {
            ExistingPeriodicWorkPolicy.KEEP
        }

        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(DAILY_PERIODIC_WORK_NAME, policy, request)
    }

    fun cancelDailyUpload(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(DAILY_PERIODIC_WORK_NAME)
    }

    private fun millisUntilNextDailyWindow(hourOfDay: Int, minute: Int): Long {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hourOfDay)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (before(now) || timeInMillis - now.timeInMillis < 60_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return (target.timeInMillis - now.timeInMillis).coerceAtLeast(60_000L)
    }
}
