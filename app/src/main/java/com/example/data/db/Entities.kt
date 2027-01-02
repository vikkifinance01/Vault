package com.example.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "recording_sessions")
data class RecordingSession(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val startTimeMs: Long,
    val endTimeMs: Long? = null,
    val requestedMode: String,
    val effectiveMode: String,
    val lensSummary: String,
    val micSummary: String,
    val isActive: Boolean = true,
    val totalSegments: Int = 0
)

@Entity(
    tableName = "media_segments",
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["startTimeMs"]),
        Index(value = ["uploadStatus"])
    ]
)
data class MediaSegment(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: Long,
    val filePath: String,
    val mimeType: String,
    val startTimeMs: Long,
    val endTimeMs: Long? = null,
    val durationMs: Long = 0L,
    val byteSize: Long = 0L,
    val peakDb: Double = 0.0,
    val avgDb: Double = 0.0,
    val isLocked: Boolean = false,
    val isRecording: Boolean = false,
    val captureMode: String,
    val lensLabel: String,
    val micLabel: String,
    val uploadStatus: String = "LOCAL_ONLY",
    val uploadProgress: Int = 0,
    val driveFileId: String? = null,
    val retryCount: Int = 0,
    val lastError: String? = null,
    val localDeletedAfterSync: Boolean = false,
    val requestedDurationMs: Long = 0L,
    val actualVideoDurationMs: Long = 0L,
    val actualAudioDurationMs: Long = 0L,
    val integrityStatus: String = "PENDING",
    val integrityDetail: String? = null
)

@Entity(
    tableName = "event_logs",
    indices = [
        Index(value = ["timestampMs"]),
        Index(value = ["type"])
    ]
)
data class EventLogEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long,
    val sessionId: Long? = null,
    val segmentId: Long? = null,
    val type: String,
    val title: String,
    val detail: String,
    val peakDb: Double? = null
)

@Entity(
    tableName = "ai_messages",
    indices = [Index(value = ["timestampMs"])]
)
data class AiInsightMessage(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long,
    val role: String,
    val content: String,
    val scopeLabel: String,
    val modelName: String = "gemini-4-carbon"
)

@Entity(
    tableName = "activity_logs",
    indices = [
        Index(value = ["dateKey"]),
        Index(value = ["timestampMs"]),
        Index(value = ["category"]),
        Index(value = ["uniqueKey"], unique = true)
    ]
)
data class ActivityLogEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val uniqueKey: String,
    val timestampMs: Long,
    val dateKey: String,
    val category: String,
    val source: String,
    val direction: String,
    val amount: Double? = null,
    val currency: String? = null,
    val durationSec: Long? = null,
    val title: String,
    val detail: String,
    val syncStatus: String = "LOCAL_ONLY"
)

@Entity(tableName = "daily_csv_records")
data class DailyCsvRecord(
    @PrimaryKey val dateKey: String,
    val localPath: String,
    val rowCount: Int = 0,
    val byteSize: Long = 0L,
    val lastExportedMs: Long = 0L,
    val driveFolderId: String? = null,
    val driveCsvFileId: String? = null,
    val uploadStatus: String = "LOCAL_ONLY",
    val lastUploadedMs: Long? = null,
    val lastError: String? = null
)

@Entity(
    tableName = "location_logs",
    indices = [
        Index(value = ["dateKey"]),
        Index(value = ["timestampMs"])
    ]
)
data class LocationLogEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long,
    val dateKey: String,
    val source: String,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyMeters: Float? = null,
    val providerInfo: String = "",
    val cellTowerSummary: String = "",
    val wifiSummary: String = "",
    val address: String = "",
    val mapsUrl: String = "",
    val detail: String = ""
)

@Entity(
    tableName = "call_recordings",
    indices = [
        Index(value = ["dateKey"]),
        Index(value = ["startTimeMs"]),
        Index(value = ["uniqueKey"], unique = true)
    ]
)
data class CallRecordingEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val uniqueKey: String,
    val dateKey: String,
    val startTimeMs: Long,
    val endTimeMs: Long? = null,
    val durationMs: Long = 0L,
    val contactName: String = "",
    val phoneNumber: String = "",
    val captureSource: String = "DIALER_IMPORT",
    val filePath: String,
    val byteSize: Long = 0L,
    val driveFileId: String? = null,
    val uploadStatus: String = "LOCAL_ONLY",
    val lastError: String? = null,
    val localDeletedAfterSync: Boolean = false,
    val note: String = ""
)
