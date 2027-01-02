package com.example.capture

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.model.EventType
import com.example.data.model.RecorderSettings
import com.example.di.AppContainer
import com.example.drive.DriveSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Schedules daily automatic recording start (default 07:00) and stop (default 23:00)
 * using AlarmManager setAndAllowWhileIdle so no special SCHEDULE_EXACT_ALARM permission is required.
 */
object RecordingScheduleManager {
    private const val TAG = "RecordingSchedule"
    const val ACTION_SCHEDULE_START = "com.example.capture.action.SCHEDULE_START"
    const val ACTION_SCHEDULE_STOP = "com.example.capture.action.SCHEDULE_STOP"
    private const val REQ_START = 7001
    private const val REQ_STOP = 7002

    fun scheduleDailyWindow(context: Context, settings: RecorderSettings) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        if (!settings.autoScheduleEnabled) {
            cancelAll(context)
            return
        }

        val nextStart = nextTriggerMillis(settings.scheduleStartHour, settings.scheduleStartMinute)
        val nextStop = nextTriggerMillis(settings.scheduleEndHour, settings.scheduleEndMinute)

        scheduleSingle(alarmManager, startPendingIntent(context), nextStart)
        scheduleSingle(alarmManager, stopPendingIntent(context), nextStop)
        Log.i(
            TAG,
            "Scheduled daily recording window: start=${formatTime(settings.scheduleStartHour, settings.scheduleStartMinute)}, " +
                "stop=${formatTime(settings.scheduleEndHour, settings.scheduleEndMinute)}"
        )
    }

    fun cancelAll(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        alarmManager.cancel(startPendingIntent(context))
        alarmManager.cancel(stopPendingIntent(context))
    }

    fun isWithinActiveWindow(settings: RecorderSettings, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!settings.autoScheduleEnabled) return false
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val currentMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val startMinutes = settings.scheduleStartHour * 60 + settings.scheduleStartMinute
        val endMinutes = settings.scheduleEndHour * 60 + settings.scheduleEndMinute
        return if (startMinutes <= endMinutes) {
            currentMinutes in startMinutes until endMinutes
        } else {
            currentMinutes >= startMinutes || currentMinutes < endMinutes
        }
    }

    fun formatTime(hour: Int, minute: Int): String =
        "%02d:%02d".format(hour.coerceIn(0, 23), minute.coerceIn(0, 59))

    fun nextTriggerMillis(hour: Int, minute: Int, nowMillis: Long = System.currentTimeMillis()): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMillis + 5_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return cal.timeInMillis
    }

    private fun scheduleSingle(alarmManager: AlarmManager, pendingIntent: PendingIntent, triggerAtMs: Long) {
        try {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule alarm", e)
        }
    }

    private fun startPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, RecordingScheduleReceiver::class.java).apply {
            action = ACTION_SCHEDULE_START
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_START,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, RecordingScheduleReceiver::class.java).apply {
            action = ACTION_SCHEDULE_STOP
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_STOP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

class RecordingScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val container = AppContainer.getInstance(appContext)
                val settings = container.settingsRepository.getCurrent()

                // Always re-arm the next day's window.
                RecordingScheduleManager.scheduleDailyWindow(appContext, settings)

                if (!settings.autoScheduleEnabled) return@launch

                when (action) {
                    RecordingScheduleManager.ACTION_SCHEDULE_START -> {
                        if (LoopCaptureState.telemetry.value.isRecording) return@launch
                        try {
                            val startIntent = LoopCaptureService.startIntent(appContext, settings.captureMode)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                ContextCompat.startForegroundService(appContext, startIntent)
                            } else {
                                appContext.startService(startIntent)
                            }
                        } catch (e: Exception) {
                            Log.w("RecordingSchedule", "OS blocked scheduled foreground start", e)
                            container.repository.logEvent(
                                type = EventType.PERMISSION_WARNING,
                                title = "Scheduled start blocked by Android",
                                detail = "Set Battery to Unrestricted in Settings so 7 AM auto-start can run: ${e.localizedMessage}"
                            )
                        }
                    }

                    RecordingScheduleManager.ACTION_SCHEDULE_STOP -> {
                        try {
                            val stopIntent = LoopCaptureService.stopIntent(appContext)
                            appContext.startService(stopIntent)
                        } catch (e: Exception) {
                            Log.w("RecordingSchedule", "Unable to send scheduled stop", e)
                        }
                        if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                            DriveSyncScheduler.enqueueImmediateOrConstrained(appContext, settings)
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
