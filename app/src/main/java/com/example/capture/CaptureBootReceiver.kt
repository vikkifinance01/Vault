package com.example.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Attempts to resume continuous capture after device reboot or app update
 * when the user previously left recording active.
 * Note: Android 14+ may block camera/mic foreground service launch from BOOT_COMPLETED;
 * any OS restriction is caught safely and logged without crashing.
 */
class CaptureBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val container = AppContainer.getInstance(appContext)
                val settings = container.settingsRepository.getCurrent()
                RecordingScheduleManager.scheduleDailyWindow(appContext, settings)
                if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                    com.example.drive.DriveSyncScheduler.scheduleDailyUpload(appContext, settings)
                    com.example.drive.DriveSyncScheduler.enqueueImmediateOrConstrained(appContext, settings)
                }
                val shouldRunNow = settings.isCaptureDesired || RecordingScheduleManager.isWithinActiveWindow(settings)
                if (!shouldRunNow) return@launch

                val startIntent = LoopCaptureService.startIntent(appContext, settings.captureMode)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(appContext, startIntent)
                } else {
                    appContext.startService(startIntent)
                }
            } catch (e: Exception) {
                Log.w("CaptureBootReceiver", "OS blocked auto-restart from $action", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
