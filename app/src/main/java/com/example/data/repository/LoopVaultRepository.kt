package com.example.data.repository

import android.content.Context
import com.example.activity.ActivityClassifier
import com.example.data.db.ActivityLogDao
import com.example.data.db.ActivityLogEntry
import com.example.data.db.AiInsightDao
import com.example.data.db.AiInsightMessage
import com.example.data.db.CallRecordingDao
import com.example.data.db.CallRecordingEntry
import com.example.data.db.DailyCsvDao
import com.example.data.db.DailyCsvRecord
import com.example.data.db.EventLogDao
import com.example.data.db.EventLogEntry
import com.example.data.db.LocationLogDao
import com.example.data.db.LocationLogEntry
import com.example.data.db.MediaSegment
import com.example.data.db.MediaSegmentDao
import com.example.data.db.RecordingSession
import com.example.data.db.RecordingSessionDao
import com.example.data.model.ActivityCategory
import com.example.data.model.ActivityDirection
import com.example.data.model.EventType
import com.example.data.model.LogScope
import com.example.data.model.RecorderSettings
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class LoopVaultRepository(
    private val context: Context,
    private val sessionDao: RecordingSessionDao,
    private val segmentDao: MediaSegmentDao,
    private val eventLogDao: EventLogDao,
    private val aiInsightDao: AiInsightDao,
    private val activityLogDao: ActivityLogDao,
    private val dailyCsvDao: DailyCsvDao,
    private val locationLogDao: LocationLogDao,
    private val callRecordingDao: CallRecordingDao
) {
    val sessionsFlow: Flow<List<RecordingSession>> = sessionDao.observeRecentSessions()
    val segmentsFlow: Flow<List<MediaSegment>> = segmentDao.observeAllSegments()
    val eventLogsFlow: Flow<List<EventLogEntry>> = eventLogDao.observeRecentLogs()
    val aiMessagesFlow: Flow<List<AiInsightMessage>> = aiInsightDao.observeMessages()
    val totalLocalBytesFlow: Flow<Long> = segmentDao.observeTotalLocalBytes()
    val unlockedDurationMsFlow: Flow<Long> = segmentDao.observeUnlockedDurationMs()
    val pendingUploadCountFlow: Flow<Int> = segmentDao.observePendingUploadCount()

    suspend fun clearStaleStatesOnStartup() {
        withContext(Dispatchers.IO) {
            segmentDao.clearStaleRecordingFlags()
            sessionDao.closeStaleActiveSessions(System.currentTimeMillis())
        }
    }

    suspend fun startSession(
        requestedMode: String,
        effectiveMode: String,
        lensSummary: String,
        micSummary: String
    ): Long = sessionDao.insert(
        RecordingSession(
            startTimeMs = System.currentTimeMillis(),
            requestedMode = requestedMode,
            effectiveMode = effectiveMode,
            lensSummary = lensSummary,
            micSummary = micSummary,
            isActive = true
        )
    )

    suspend fun closeSession(sessionId: Long, totalSegments: Int) {
        val existing = sessionDao.getSessionById(sessionId) ?: return
        sessionDao.update(
            existing.copy(
                endTimeMs = System.currentTimeMillis(),
                isActive = false,
                totalSegments = totalSegments
            )
        )
    }

    suspend fun insertSegment(segment: MediaSegment): Long = segmentDao.insert(segment)

    suspend fun updateSegment(segment: MediaSegment) = segmentDao.update(segment)

    suspend fun getSegmentById(id: Long): MediaSegment? = segmentDao.getById(id)

    suspend fun setSegmentLocked(id: Long, locked: Boolean) {
        segmentDao.setLocked(id, locked)
        logEvent(
            type = if (locked) EventType.CLIP_LOCKED else EventType.CLIP_UNLOCKED,
            title = if (locked) "Segment locked" else "Segment unlocked",
            detail = "Segment #$id ${if (locked) "protected from rolling buffer overwrite." else "returned to rolling buffer."}",
            segmentId = id
        )
    }

    suspend fun lockLatestClips(): Int {
        val latest = segmentDao.getLatestTwoSegments()
        var newlyLocked = 0
        latest.forEach { segment ->
            if (!segment.isLocked) {
                segmentDao.setLocked(segment.id, true)
                newlyLocked++
                logEvent(
                    type = EventType.CLIP_LOCKED,
                    title = "Quick-lock preserved clip",
                    detail = "Segment #${segment.id} (${segment.lensLabel}) locked from overwrite.",
                    sessionId = segment.sessionId,
                    segmentId = segment.id,
                    peakDb = segment.peakDb
                )
            }
        }
        return if (newlyLocked > 0) newlyLocked else latest.size
    }

    suspend fun updateUploadState(id: Long, status: UploadStatus, progress: Int = 0, error: String? = null) {
        segmentDao.updateUploadState(id, status.name, progress.coerceIn(0, 100), error)
    }

    suspend fun markSegmentSynced(id: Long, driveFileId: String) {
        segmentDao.markSynced(id, driveFileId)
    }

    suspend fun getPendingUploads(): List<MediaSegment> = segmentDao.getPendingUploads()

    suspend fun pruneLocalCopyAfterSync(segment: MediaSegment) {
        withContext(Dispatchers.IO) {
            LoopVaultStorage.delete(context, segment.filePath)
            segmentDao.markLocalDeletedAfterSync(segment.id)
            logEvent(
                type = EventType.BUFFER_PRUNED,
                title = "Local copy deleted after Drive sync",
                detail = "Clip #${segment.id} is safely backed up in Google Drive.",
                sessionId = segment.sessionId,
                segmentId = segment.id
            )
        }
    }

    suspend fun countPendingSegmentsBetween(startMs: Long, endMs: Long): Int =
        segmentDao.countPendingSegmentsBetween(startMs, endMs)

    suspend fun deleteSegment(segment: MediaSegment) {
        withContext(Dispatchers.IO) {
            LoopVaultStorage.delete(context, segment.filePath)
            segmentDao.deleteById(segment.id)
        }
    }

    /**
     * Enforces rolling buffer time and byte limits when keepAllRecordings is disabled.
     * Never deletes segments currently uploading.
     */
    suspend fun enforceRollingBuffer(settings: RecorderSettings) {
        if (settings.keepAllRecordings) return
        withContext(Dispatchers.IO) {
            val maxBytes = (settings.maxStorageGb * 1024f * 1024f * 1024f).toLong()
            val maxDurationMs = settings.bufferMaxMinutes * 60L * 1000L

            val candidates = segmentDao.getPrunableCandidates()
            var totalBytes = candidates.sumOf { it.byteSize }
            var unlockedDuration = candidates.filter { !it.isLocked }.sumOf { it.durationMs }

            var prunedCount = 0
            for (seg in candidates) {
                if (seg.uploadStatus == UploadStatus.UPLOADING.name) continue
                val overBytes = totalBytes > maxBytes
                val overDuration = unlockedDuration > maxDurationMs
                if (!overBytes && !overDuration) break

                LoopVaultStorage.delete(context, seg.filePath)
                totalBytes -= seg.byteSize
                unlockedDuration -= seg.durationMs
                segmentDao.deleteById(seg.id)
                prunedCount++
            }

            if (prunedCount > 0) {
                logEvent(
                    type = EventType.BUFFER_PRUNED,
                    title = "Rolling buffer pruned",
                    detail = "Removed $prunedCount oldest segment(s) to stay within ${settings.bufferMaxMinutes}m / ${settings.maxStorageGb}GB limit."
                )
            }
        }
    }

    suspend fun logEvent(
        type: EventType,
        title: String,
        detail: String,
        sessionId: Long? = null,
        segmentId: Long? = null,
        peakDb: Double? = null
    ) {
        val now = System.currentTimeMillis()
        val id = eventLogDao.insert(
            EventLogEntry(
                timestampMs = now,
                sessionId = sessionId,
                segmentId = segmentId,
                type = type.name,
                title = title,
                detail = detail,
                peakDb = peakDb
            )
        )
        // Mirror recorder lifecycle events into unified daily activity CSV log.
        activityLogDao.insertIgnore(
            ActivityLogEntry(
                uniqueKey = "rec_event_$id",
                timestampMs = now,
                dateKey = ActivityClassifier.dateKeyOf(now),
                category = ActivityCategory.RECORDER.name,
                source = "LoopVault",
                direction = ActivityDirection.SYSTEM.name,
                title = title,
                detail = detail
            )
        )
    }

    val availableActivityDatesFlow: Flow<List<String>> = activityLogDao.observeAvailableDates()
    val allDailyCsvRecordsFlow: Flow<List<DailyCsvRecord>> = dailyCsvDao.observeAll()

    fun observeActivitiesByDate(dateKey: String): Flow<List<ActivityLogEntry>> =
        activityLogDao.observeByDate(dateKey)

    fun observeDailyCsvByDate(dateKey: String): Flow<DailyCsvRecord?> =
        dailyCsvDao.observeByDate(dateKey)

    suspend fun insertActivityLog(entry: ActivityLogEntry): Long =
        activityLogDao.insertIgnore(entry)

    suspend fun insertActivityLogs(entries: List<ActivityLogEntry>): Int =
        activityLogDao.insertAllIgnore(entries).count { it > 0L }

    suspend fun deleteActivityLog(id: Long) =
        activityLogDao.deleteById(id)

    suspend fun getActivitiesForScope(scope: LogScope): List<ActivityLogEntry> {
        val sinceMs = scope.durationMs?.let { System.currentTimeMillis() - it }
        return if (sinceMs != null) activityLogDao.getSince(sinceMs) else activityLogDao.getRecent()
    }

    suspend fun getPendingCsvUploads(): List<DailyCsvRecord> =
        dailyCsvDao.getPendingCsvUploads()

    suspend fun getDailyCsvRecord(dateKey: String): DailyCsvRecord? =
        dailyCsvDao.getByDate(dateKey)

    suspend fun upsertDailyCsvRecord(record: DailyCsvRecord) =
        dailyCsvDao.upsert(record)

    suspend fun markActivityDateSynced(dateKey: String, status: UploadStatus) =
        activityLogDao.updateSyncStatusForDate(dateKey, status.name)

    fun observeLocationsByDate(dateKey: String): Flow<List<LocationLogEntry>> =
        locationLogDao.observeByDate(dateKey)

    suspend fun insertLocationLog(entry: LocationLogEntry): Long =
        locationLogDao.insert(entry)

    suspend fun deleteLocationLog(id: Long) =
        locationLogDao.deleteById(id)

    fun observeCallRecordingsByDate(dateKey: String): Flow<List<CallRecordingEntry>> =
        callRecordingDao.observeByDate(dateKey)

    suspend fun insertCallRecording(entry: CallRecordingEntry): Long =
        callRecordingDao.insertIgnore(entry)

    suspend fun updateCallRecording(entry: CallRecordingEntry) =
        callRecordingDao.update(entry)

    suspend fun getPendingCallRecordings(): List<CallRecordingEntry> =
        callRecordingDao.getPendingUploads()

    suspend fun countPendingCallRecordingsForDate(dateKey: String): Int =
        callRecordingDao.countPendingForDate(dateKey)

    suspend fun markCallRecordingSynced(id: Long, driveFileId: String) =
        callRecordingDao.markSynced(id, driveFileId)

    suspend fun updateCallRecordingUploadState(id: Long, status: UploadStatus, error: String?) =
        callRecordingDao.updateUploadState(id, status.name, error)

    suspend fun pruneCallRecordingAfterSync(rec: CallRecordingEntry) {
        withContext(Dispatchers.IO) {
            LoopVaultStorage.delete(context, rec.filePath)
            callRecordingDao.markLocalDeletedAfterSync(rec.id)
        }
    }

    suspend fun deleteCallRecording(rec: CallRecordingEntry) {
        withContext(Dispatchers.IO) {
            LoopVaultStorage.delete(context, rec.filePath)
            callRecordingDao.deleteById(rec.id)
        }
    }

    suspend fun getLogBundle(scope: LogScope): Triple<List<RecordingSession>, List<MediaSegment>, List<EventLogEntry>> {
        val sinceMs = scope.durationMs?.let { System.currentTimeMillis() - it }
        return if (sinceMs != null) {
            Triple(
                sessionDao.getSessionsSince(sinceMs),
                segmentDao.getSegmentsSince(sinceMs),
                eventLogDao.getLogsSince(sinceMs)
            )
        } else {
            Triple(
                sessionDao.getAllSessions(),
                segmentDao.getRecentSegments(),
                eventLogDao.getAllRecentLogs()
            )
        }
    }

    suspend fun saveAiMessage(role: String, content: String, scopeLabel: String, modelName: String = "gemini-4-carbon") {
        aiInsightDao.insert(
            AiInsightMessage(
                timestampMs = System.currentTimeMillis(),
                role = role,
                content = content,
                scopeLabel = scopeLabel,
                modelName = modelName
            )
        )
    }

    suspend fun clearAiHistory() {
        aiInsightDao.clearAll()
    }
}
