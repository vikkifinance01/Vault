package com.example.activity

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.CallLog
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.data.db.ActivityLogEntry
import com.example.data.model.ActivityCategory
import com.example.data.model.ActivityCollectorStatus
import com.example.data.model.ActivityDirection
import com.example.data.repository.LoopVaultRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object ActivityCollectorManager {

    fun checkCollectorStatus(context: Context): ActivityCollectorStatus {
        val notifEnabled = isNotificationListenerEnabled(context)
        val callLogGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
        val usageGranted = isUsageAccessGranted(context)
        val locationGranted = LocationSnapshotCollector.hasLocationPermission(context)

        return ActivityCollectorStatus(
            notificationListenerEnabled = notifEnabled,
            callLogPermissionGranted = callLogGranted,
            usageAccessGranted = usageGranted,
            locationPermissionGranted = locationGranted
        )
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val expected = ComponentName(context, ActivityNotificationListenerService::class.java)
            .flattenToString()
        val shortExpected = ComponentName(context, ActivityNotificationListenerService::class.java)
            .flattenToShortString()
        return flat.split(":").any { it.equals(expected, ignoreCase = true) || it.equals(shortExpected, ignoreCase = true) }
    }

    fun isUsageAccessGranted(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Imports real device call history rows into Room. Returns the number of newly inserted entries.
     */
    suspend fun syncCallLogs(
        context: Context,
        repository: LoopVaultRepository,
        sinceMs: Long = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000L,
        maxRows: Int = 250,
        beforeMs: Long? = null
    ): Int = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return@withContext 0
        }

        val entries = mutableListOf<ActivityLogEntry>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION
        )
        val selection = if (beforeMs != null) {
            "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} < ?"
        } else {
            "${CallLog.Calls.DATE} >= ?"
        }
        val selectionArgs = if (beforeMs != null) {
            arrayOf(sinceMs.toString(), beforeMs.toString())
        } else {
            arrayOf(sinceMs.toString())
        }

        try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(CallLog.Calls._ID)
                val numIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                val nameIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val typeIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val dateIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)
                val durIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)

                var count = 0
                while (cursor.moveToNext() && count < maxRows) {
                    val callId = cursor.getLong(idIdx)
                    val number = cursor.getString(numIdx).orEmpty().ifBlank { "Unknown number" }
                    val name = cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }
                    val typeInt = cursor.getInt(typeIdx)
                    val dateMs = cursor.getLong(dateIdx)
                    val durationSec = cursor.getLong(durIdx).coerceAtLeast(0L)

                    val (dir, label) = when (typeInt) {
                        CallLog.Calls.INCOMING_TYPE -> ActivityDirection.INCOMING to "Incoming call"
                        CallLog.Calls.OUTGOING_TYPE -> ActivityDirection.OUTGOING to "Outgoing call"
                        CallLog.Calls.MISSED_TYPE -> ActivityDirection.MISSED to "Missed call"
                        CallLog.Calls.REJECTED_TYPE -> ActivityDirection.MISSED to "Rejected call"
                        CallLog.Calls.BLOCKED_TYPE -> ActivityDirection.MISSED to "Blocked call"
                        else -> ActivityDirection.SYSTEM to "Call"
                    }

                    val who = name ?: number
                    val detail = buildString {
                        append(label)
                        if (name != null) append(" · $number")
                        if (durationSec > 0L) append(" · ${durationSec}s")
                    }

                    entries.add(
                        ActivityLogEntry(
                            uniqueKey = "call_$callId",
                            timestampMs = dateMs,
                            dateKey = ActivityClassifier.dateKeyOf(dateMs),
                            category = ActivityCategory.CALL.name,
                            source = "Phone",
                            direction = dir.name,
                            durationSec = durationSec,
                            title = who,
                            detail = detail
                        )
                    )
                    count++
                }
            }
        } catch (_: SecurityException) {
            return@withContext 0
        } catch (_: Exception) {
            return@withContext 0
        }

        if (entries.isEmpty()) 0 else repository.insertActivityLogs(entries)
    }

    /**
     * One-time historical import pulling all existing call logs from before [beforeMs].
     */
    suspend fun syncAllHistoricalCallLogs(
        context: Context,
        repository: LoopVaultRepository,
        beforeMs: Long
    ): Int = syncCallLogs(
        context = context,
        repository = repository,
        sinceMs = 0L,
        maxRows = 10_000,
        beforeMs = beforeMs
    )

    /**
     * Imports real app foreground usage stats for the selected date when Usage Access is granted.
     */
    suspend fun syncUsageStatsForDate(
        context: Context,
        repository: LoopVaultRepository,
        dateKey: String,
        dayStartMs: Long,
        dayEndMs: Long
    ): Int = withContext(Dispatchers.IO) {
        if (!isUsageAccessGranted(context)) return@withContext 0
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return@withContext 0

        val stats = try {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, dayStartMs, dayEndMs)
        } catch (_: Exception) {
            emptyList()
        }.orEmpty()

        val pm = context.packageManager
        val entries = stats
            .filter { it.totalTimeInForeground >= 10_000L && it.packageName != context.packageName }
            .sortedByDescending { it.totalTimeInForeground }
            .take(40)
            .map { stat ->
                val appLabel = try {
                    val info = pm.getApplicationInfo(stat.packageName, 0)
                    pm.getApplicationLabel(info).toString().ifBlank { stat.packageName }
                } catch (_: Exception) {
                    stat.packageName.substringAfterLast('.')
                }
                val durationSec = (stat.totalTimeInForeground / 1000L).coerceAtLeast(1L)
                val ts = stat.lastTimeUsed.coerceIn(dayStartMs, dayEndMs)
                ActivityLogEntry(
                    uniqueKey = "usage_${dateKey}_${stat.packageName}",
                    timestampMs = ts,
                    dateKey = dateKey,
                    category = ActivityCategory.APP_USAGE.name,
                    source = appLabel,
                    direction = ActivityDirection.SYSTEM.name,
                    durationSec = durationSec,
                    title = appLabel,
                    detail = "Foreground usage summary (${formatMinutesSeconds(durationSec)})"
                )
            }

        if (entries.isEmpty()) 0 else repository.insertActivityLogs(entries)
    }

    private fun formatMinutesSeconds(totalSec: Long): String {
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return when {
            h > 0L -> "${h}h ${m}m"
            m > 0L -> "${m}m ${s}s"
            else -> "${s}s"
        }
    }
}
