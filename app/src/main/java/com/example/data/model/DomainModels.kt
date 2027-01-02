package com.example.data.model

enum class CaptureMode(val label: String, val shortLabel: String) {
    DUAL_VIDEO("Dual Cam + Audio", "Dual"),
    REAR_VIDEO("Rear Cam + Audio", "Rear"),
    FRONT_VIDEO("Front Cam + Audio", "Front"),
    AUDIO_ONLY("Audio Only", "Audio")
}

enum class UploadStatus(val label: String) {
    LOCAL_ONLY("Local"),
    QUEUED("Queued"),
    UPLOADING("Uploading"),
    SYNCED("Synced"),
    FAILED("Failed")
}

enum class EventType(val label: String) {
    SESSION_START("Session Start"),
    SESSION_STOP("Session Stop"),
    CLIP_LOCKED("Clip Locked"),
    CLIP_UNLOCKED("Clip Unlocked"),
    HARDWARE_FALLBACK("Hardware Fallback"),
    BUFFER_PRUNED("Buffer Pruned"),
    DRIVE_UPLOADED("Drive Synced"),
    DRIVE_FAILED("Drive Error"),
    PERMISSION_WARNING("Permission"),
    USER_NOTE("Note"),
    MODE_SWITCH("Mode Switch")
}

enum class VideoQualityPreset(val label: String, val detail: String) {
    LOW("Compact", "480p · Low storage"),
    STANDARD("Balanced", "720p · Recommended"),
    HIGH("Sharp", "1080p · High bitrate")
}

enum class LogScope(val label: String, val durationMs: Long?) {
    LAST_HOUR("Last Hour", 60 * 60 * 1000L),
    TODAY("Today", 24 * 60 * 60 * 1000L),
    LAST_7_DAYS("7 Days", 7L * 24 * 60 * 60 * 1000L),
    ALL("All Logs", null)
}

enum class ActivityCategory(val label: String) {
    PAYMENT("Payments"),
    CALL("Calls"),
    MESSAGE("Messages"),
    APP_USAGE("Apps"),
    CONNECTIVITY("Network"),
    RECORDER("Recorder"),
    MANUAL("Notes")
}

enum class ActivityDirection(val label: String) {
    INCOMING("In"),
    OUTGOING("Out"),
    MISSED("Missed"),
    DEBIT("Debit"),
    CREDIT("Credit"),
    SYSTEM("Event")
}

data class ActivityCollectorStatus(
    val notificationListenerEnabled: Boolean = false,
    val callLogPermissionGranted: Boolean = false,
    val usageAccessGranted: Boolean = false,
    val locationPermissionGranted: Boolean = false
)

data class MicDeviceInfo(
    val id: Int,
    val label: String,
    val typeName: String,
    val isInternal: Boolean
)

data class HardwareCapabilities(
    val hasRearCamera: Boolean = false,
    val hasFrontCamera: Boolean = false,
    val supportsConcurrentDualCamera: Boolean = false,
    val hasMicrophone: Boolean = false,
    val microphones: List<MicDeviceInfo> = emptyList(),
    val summaryNote: String = "Hardware not yet probed"
)

data class RecorderSettings(
    val bufferMaxMinutes: Int = 60,
    val segmentMinutes: Int = 60,
    val maxStorageGb: Float = 4.0f,
    val videoQuality: VideoQualityPreset = VideoQualityPreset.STANDARD,
    val preferredMicId: Int = -1,
    val captureMode: CaptureMode = CaptureMode.DUAL_VIDEO,
    val driveAutoUpload: Boolean = true,
    val driveWifiOnly: Boolean = false,
    val autoPruneAfterUpload: Boolean = true,
    val driveFolderName: String = "LoopVault Recordings",
    val driveFolderId: String? = null,
    val driveAccountEmail: String? = null,
    val dailyDriveFolders: Boolean = true,
    val autoExportDailyCsv: Boolean = true,
    val logNotificationsEnabled: Boolean = true,
    val logCallsEnabled: Boolean = true,
    val logAppUsageEnabled: Boolean = true,
    val logLocationEnabled: Boolean = true,
    val keepAllRecordings: Boolean = true,
    val isCaptureDesired: Boolean = false,
    val hasPromptedInitialPermissions: Boolean = false,
    val autoScheduleEnabled: Boolean = true,
    val scheduleStartHour: Int = 7,
    val scheduleStartMinute: Int = 0,
    val scheduleEndHour: Int = 23,
    val scheduleEndMinute: Int = 0,
    val oldCallsExported: Boolean = false,
    val installTimestampMs: Long = 0L,
    val localFolderUri: String? = null,
    val localFolderLabel: String? = null,
    val deviceName: String = "",
    val deviceDriveFolderId: String? = null
)

data class LiveTelemetry(
    val isRecording: Boolean = false,
    val activeSessionId: Long? = null,
    val activeSegmentId: Long? = null,
    val activeMode: CaptureMode = CaptureMode.REAR_VIDEO,
    val effectiveLensLabel: String = "Standby",
    val effectiveMicLabel: String = "Default Mic",
    val isFallbackActive: Boolean = false,
    val fallbackReason: String? = null,
    val sessionElapsedMs: Long = 0L,
    val segmentElapsedMs: Long = 0L,
    val segmentTargetMs: Long = 5 * 60 * 1000L,
    val currentDb: Double = 0.0,
    val peakDb: Double = 0.0,
    val recentWaveform: List<Float> = List(40) { 0.04f },
    val primaryBytesRecorded: Long = 0L,
    val secondaryBytesRecorded: Long = 0L,
    val primaryActive: Boolean = false,
    val secondaryActive: Boolean = false,
    val statusError: String? = null
)
