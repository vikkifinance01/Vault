package com.example.activity

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.data.db.ActivityLogEntry
import com.example.di.AppContainer
import com.example.drive.DriveSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ActivityNotificationListenerService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        // Ignore our own ongoing foreground service notification and system UI noise.
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 &&
            (notification.flags and Notification.FLAG_NO_CLEAR) != 0
        ) {
            return
        }

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val detail = (bigText.ifBlank { text }).take(320)

        if (title.isBlank() && detail.isBlank()) return

        val postedMs = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val dateKey = ActivityClassifier.dateKeyOf(postedMs)
        val appLabel = resolveAppLabel(pkg)
        val classified = ActivityClassifier.classifyNotification(pkg, title, detail)
        val uniqueKey = "notif_${pkg}_${sbn.id}_${postedMs / 5000L}_${title.hashCode()}"

        scope.launch {
            val container = AppContainer.getInstance(applicationContext)
            val settings = container.settingsRepository.getCurrent()
            if (!settings.logNotificationsEnabled) return@launch

            val insertedId = container.repository.insertActivityLog(
                ActivityLogEntry(
                    uniqueKey = uniqueKey,
                    timestampMs = postedMs,
                    dateKey = dateKey,
                    category = classified.category.name,
                    source = appLabel,
                    direction = classified.direction.name,
                    amount = classified.amount,
                    currency = classified.currency,
                    title = title.ifBlank { appLabel },
                    detail = detail
                )
            )

            if (insertedId > 0L && settings.autoExportDailyCsv) {
                container.csvExporter.exportDate(dateKey)
                if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                    DriveSyncScheduler.enqueueImmediateOrConstrained(applicationContext, settings)
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun resolveAppLabel(pkg: String): String = try {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString().ifBlank { pkg }
    } catch (_: PackageManager.NameNotFoundException) {
        pkg.substringAfterLast('.')
    } catch (_: Exception) {
        pkg.substringAfterLast('.')
    }
}
