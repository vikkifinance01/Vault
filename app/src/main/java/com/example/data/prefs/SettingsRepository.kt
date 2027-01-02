package com.example.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.CaptureMode
import com.example.data.model.RecorderSettings
import com.example.data.model.VideoQualityPreset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.loopVaultDataStore by preferencesDataStore(name = "loopvault_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val BUFFER_MAX_MINUTES = intPreferencesKey("buffer_max_minutes")
        val SEGMENT_MINUTES = intPreferencesKey("segment_minutes")
        val MAX_STORAGE_GB = floatPreferencesKey("max_storage_gb")
        val VIDEO_QUALITY = stringPreferencesKey("video_quality")
        val PREFERRED_MIC_ID = intPreferencesKey("preferred_mic_id")
        val CAPTURE_MODE = stringPreferencesKey("capture_mode")
        val DRIVE_AUTO_UPLOAD = booleanPreferencesKey("drive_auto_upload")
        val DRIVE_WIFI_ONLY = booleanPreferencesKey("drive_wifi_only")
        val AUTO_PRUNE_AFTER_UPLOAD = booleanPreferencesKey("auto_prune_after_upload")
        val DRIVE_FOLDER_NAME = stringPreferencesKey("drive_folder_name")
        val DRIVE_FOLDER_ID = stringPreferencesKey("drive_folder_id")
        val DRIVE_ACCOUNT_EMAIL = stringPreferencesKey("drive_account_email")
        val DAILY_DRIVE_FOLDERS = booleanPreferencesKey("daily_drive_folders")
        val AUTO_EXPORT_DAILY_CSV = booleanPreferencesKey("auto_export_daily_csv")
        val LOG_NOTIFICATIONS_ENABLED = booleanPreferencesKey("log_notifications_enabled")
        val LOG_CALLS_ENABLED = booleanPreferencesKey("log_calls_enabled")
        val LOG_APP_USAGE_ENABLED = booleanPreferencesKey("log_app_usage_enabled")
        val LOG_LOCATION_ENABLED = booleanPreferencesKey("log_location_enabled")
        val KEEP_ALL_RECORDINGS = booleanPreferencesKey("keep_all_recordings")
        val IS_CAPTURE_DESIRED = booleanPreferencesKey("is_capture_desired")
        val HAS_PROMPTED_PERMISSIONS = booleanPreferencesKey("has_prompted_permissions")
        val AUTO_SCHEDULE_ENABLED = booleanPreferencesKey("auto_schedule_enabled")
        val SCHEDULE_START_HOUR = intPreferencesKey("schedule_start_hour")
        val SCHEDULE_START_MINUTE = intPreferencesKey("schedule_start_minute")
        val SCHEDULE_END_HOUR = intPreferencesKey("schedule_end_hour")
        val SCHEDULE_END_MINUTE = intPreferencesKey("schedule_end_minute")
        val OLD_CALLS_EXPORTED = booleanPreferencesKey("old_calls_exported")
        val INSTALL_TIMESTAMP_MS = androidx.datastore.preferences.core.longPreferencesKey("install_timestamp_ms")
        val LOCAL_FOLDER_URI = stringPreferencesKey("local_folder_uri")
        val LOCAL_FOLDER_LABEL = stringPreferencesKey("local_folder_label")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val DEVICE_DRIVE_FOLDER_ID = stringPreferencesKey("device_drive_folder_id")
    }

    val settingsFlow: Flow<RecorderSettings> = context.loopVaultDataStore.data.map { prefs ->
        val mode = prefs[Keys.CAPTURE_MODE]?.let { name ->
            CaptureMode.entries.firstOrNull { it.name == name }
        } ?: CaptureMode.DUAL_VIDEO

        val quality = prefs[Keys.VIDEO_QUALITY]?.let { name ->
            VideoQualityPreset.entries.firstOrNull { it.name == name }
        } ?: VideoQualityPreset.STANDARD

        RecorderSettings(
            bufferMaxMinutes = prefs[Keys.BUFFER_MAX_MINUTES] ?: 60,
            segmentMinutes = prefs[Keys.SEGMENT_MINUTES] ?: 60,
            maxStorageGb = prefs[Keys.MAX_STORAGE_GB] ?: 4.0f,
            videoQuality = quality,
            preferredMicId = prefs[Keys.PREFERRED_MIC_ID] ?: -1,
            captureMode = mode,
            driveAutoUpload = prefs[Keys.DRIVE_AUTO_UPLOAD] ?: true,
            driveWifiOnly = prefs[Keys.DRIVE_WIFI_ONLY] ?: false,
            autoPruneAfterUpload = prefs[Keys.AUTO_PRUNE_AFTER_UPLOAD] ?: true,
            driveFolderName = prefs[Keys.DRIVE_FOLDER_NAME] ?: "LoopVault Recordings",
            driveFolderId = prefs[Keys.DRIVE_FOLDER_ID],
            driveAccountEmail = prefs[Keys.DRIVE_ACCOUNT_EMAIL],
            dailyDriveFolders = prefs[Keys.DAILY_DRIVE_FOLDERS] ?: true,
            autoExportDailyCsv = prefs[Keys.AUTO_EXPORT_DAILY_CSV] ?: true,
            logNotificationsEnabled = prefs[Keys.LOG_NOTIFICATIONS_ENABLED] ?: true,
            logCallsEnabled = prefs[Keys.LOG_CALLS_ENABLED] ?: true,
            logAppUsageEnabled = prefs[Keys.LOG_APP_USAGE_ENABLED] ?: true,
            logLocationEnabled = prefs[Keys.LOG_LOCATION_ENABLED] ?: true,
            keepAllRecordings = prefs[Keys.KEEP_ALL_RECORDINGS] ?: true,
            isCaptureDesired = prefs[Keys.IS_CAPTURE_DESIRED] ?: false,
            hasPromptedInitialPermissions = prefs[Keys.HAS_PROMPTED_PERMISSIONS] ?: false,
            autoScheduleEnabled = prefs[Keys.AUTO_SCHEDULE_ENABLED] ?: true,
            scheduleStartHour = prefs[Keys.SCHEDULE_START_HOUR] ?: 7,
            scheduleStartMinute = prefs[Keys.SCHEDULE_START_MINUTE] ?: 0,
            scheduleEndHour = prefs[Keys.SCHEDULE_END_HOUR] ?: 23,
            scheduleEndMinute = prefs[Keys.SCHEDULE_END_MINUTE] ?: 0,
            oldCallsExported = prefs[Keys.OLD_CALLS_EXPORTED] ?: false,
            installTimestampMs = prefs[Keys.INSTALL_TIMESTAMP_MS] ?: 0L,
            localFolderUri = prefs[Keys.LOCAL_FOLDER_URI],
            localFolderLabel = prefs[Keys.LOCAL_FOLDER_LABEL],
            deviceName = prefs[Keys.DEVICE_NAME].orEmpty(),
            deviceDriveFolderId = prefs[Keys.DEVICE_DRIVE_FOLDER_ID]
        )
    }

    suspend fun getCurrent(): RecorderSettings = settingsFlow.first()

    suspend fun updateBufferMaxMinutes(minutes: Int) {
        context.loopVaultDataStore.edit { it[Keys.BUFFER_MAX_MINUTES] = minutes.coerceIn(15, 360) }
    }

    suspend fun updateSegmentMinutes(minutes: Int) {
        context.loopVaultDataStore.edit { it[Keys.SEGMENT_MINUTES] = minutes.coerceIn(1, 120) }
    }

    suspend fun updateMaxStorageGb(gb: Float) {
        context.loopVaultDataStore.edit { it[Keys.MAX_STORAGE_GB] = gb.coerceIn(1f, 20f) }
    }

    suspend fun updateVideoQuality(preset: VideoQualityPreset) {
        context.loopVaultDataStore.edit { it[Keys.VIDEO_QUALITY] = preset.name }
    }

    suspend fun updatePreferredMicId(micId: Int) {
        context.loopVaultDataStore.edit { it[Keys.PREFERRED_MIC_ID] = micId }
    }

    suspend fun updateCaptureMode(mode: CaptureMode) {
        context.loopVaultDataStore.edit { it[Keys.CAPTURE_MODE] = mode.name }
    }

    suspend fun updateDriveAutoUpload(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.DRIVE_AUTO_UPLOAD] = enabled }
    }

    suspend fun updateDriveWifiOnly(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.DRIVE_WIFI_ONLY] = enabled }
    }

    suspend fun updateAutoPruneAfterUpload(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.AUTO_PRUNE_AFTER_UPLOAD] = enabled }
    }

    suspend fun updateDriveFolderName(name: String) {
        val cleaned = name.trim().ifBlank { "LoopVault Recordings" }
        context.loopVaultDataStore.edit {
            it[Keys.DRIVE_FOLDER_NAME] = cleaned
            it.remove(Keys.DRIVE_FOLDER_ID)
            it.remove(Keys.DEVICE_DRIVE_FOLDER_ID)
        }
    }

    suspend fun updateDriveFolderId(folderId: String?) {
        context.loopVaultDataStore.edit {
            if (folderId.isNullOrBlank()) {
                it.remove(Keys.DRIVE_FOLDER_ID)
            } else {
                it[Keys.DRIVE_FOLDER_ID] = folderId
            }
        }
    }

    suspend fun updateDriveAccountEmail(email: String?) {
        context.loopVaultDataStore.edit {
            if (email.isNullOrBlank()) {
                it.remove(Keys.DRIVE_ACCOUNT_EMAIL)
                it.remove(Keys.DRIVE_FOLDER_ID)
                it.remove(Keys.DEVICE_DRIVE_FOLDER_ID)
            } else {
                it[Keys.DRIVE_ACCOUNT_EMAIL] = email
            }
        }
    }

    suspend fun updateDailyDriveFolders(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.DAILY_DRIVE_FOLDERS] = enabled }
    }

    suspend fun updateAutoExportDailyCsv(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.AUTO_EXPORT_DAILY_CSV] = enabled }
    }

    suspend fun updateLogNotificationsEnabled(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.LOG_NOTIFICATIONS_ENABLED] = enabled }
    }

    suspend fun updateLogCallsEnabled(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.LOG_CALLS_ENABLED] = enabled }
    }

    suspend fun updateLogAppUsageEnabled(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.LOG_APP_USAGE_ENABLED] = enabled }
    }

    suspend fun updateLogLocationEnabled(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.LOG_LOCATION_ENABLED] = enabled }
    }

    suspend fun updateKeepAllRecordings(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.KEEP_ALL_RECORDINGS] = enabled }
    }

    suspend fun updateCaptureDesired(desired: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.IS_CAPTURE_DESIRED] = desired }
    }

    suspend fun updatePromptedInitialPermissions(prompted: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.HAS_PROMPTED_PERMISSIONS] = prompted }
    }

    suspend fun updateAutoScheduleEnabled(enabled: Boolean) {
        context.loopVaultDataStore.edit { it[Keys.AUTO_SCHEDULE_ENABLED] = enabled }
    }

    suspend fun updateScheduleStart(hour: Int, minute: Int) {
        context.loopVaultDataStore.edit {
            it[Keys.SCHEDULE_START_HOUR] = hour.coerceIn(0, 23)
            it[Keys.SCHEDULE_START_MINUTE] = minute.coerceIn(0, 59)
        }
    }

    suspend fun updateScheduleEnd(hour: Int, minute: Int) {
        context.loopVaultDataStore.edit {
            it[Keys.SCHEDULE_END_HOUR] = hour.coerceIn(0, 23)
            it[Keys.SCHEDULE_END_MINUTE] = minute.coerceIn(0, 59)
        }
    }

    suspend fun markOldCallsExported() {
        context.loopVaultDataStore.edit { it[Keys.OLD_CALLS_EXPORTED] = true }
    }

    suspend fun ensureInstallTimestampMs(defaultMs: Long): Long {
        var resolved = defaultMs
        context.loopVaultDataStore.edit { prefs ->
            val existing = prefs[Keys.INSTALL_TIMESTAMP_MS] ?: 0L
            if (existing > 0L) {
                resolved = existing
            } else {
                prefs[Keys.INSTALL_TIMESTAMP_MS] = defaultMs
                resolved = defaultMs
            }
        }
        return resolved
    }

    suspend fun updateLocalFolder(uri: String?, label: String?) {
        context.loopVaultDataStore.edit { prefs ->
            if (uri.isNullOrBlank()) {
                prefs.remove(Keys.LOCAL_FOLDER_URI)
                prefs.remove(Keys.LOCAL_FOLDER_LABEL)
            } else {
                prefs[Keys.LOCAL_FOLDER_URI] = uri
                if (label.isNullOrBlank()) {
                    prefs.remove(Keys.LOCAL_FOLDER_LABEL)
                } else {
                    prefs[Keys.LOCAL_FOLDER_LABEL] = label
                }
            }
        }
    }

    suspend fun updateDeviceName(name: String) {
        val cleaned = name.trim()
        context.loopVaultDataStore.edit { prefs ->
            if (cleaned.isBlank()) {
                prefs.remove(Keys.DEVICE_NAME)
            } else {
                prefs[Keys.DEVICE_NAME] = cleaned
            }
            prefs.remove(Keys.DEVICE_DRIVE_FOLDER_ID)
        }
    }

    suspend fun updateDeviceDriveFolderId(folderId: String?) {
        context.loopVaultDataStore.edit { prefs ->
            if (folderId.isNullOrBlank()) {
                prefs.remove(Keys.DEVICE_DRIVE_FOLDER_ID)
            } else {
                prefs[Keys.DEVICE_DRIVE_FOLDER_ID] = folderId
            }
        }
    }
}
