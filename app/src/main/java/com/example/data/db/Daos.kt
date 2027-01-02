package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface RecordingSessionDao {
    @Query("SELECT * FROM recording_sessions ORDER BY startTimeMs DESC LIMIT 50")
    fun observeRecentSessions(): Flow<List<RecordingSession>>

    @Query("SELECT * FROM recording_sessions WHERE id = :id")
    suspend fun getSessionById(id: Long): RecordingSession?

    @Query("SELECT * FROM recording_sessions WHERE startTimeMs >= :sinceMs ORDER BY startTimeMs DESC")
    suspend fun getSessionsSince(sinceMs: Long): List<RecordingSession>

    @Query("SELECT * FROM recording_sessions ORDER BY startTimeMs DESC LIMIT 100")
    suspend fun getAllSessions(): List<RecordingSession>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(session: RecordingSession): Long

    @Update
    suspend fun update(session: RecordingSession)

    @Query("UPDATE recording_sessions SET isActive = 0, endTimeMs = :endMs WHERE isActive = 1")
    suspend fun closeStaleActiveSessions(endMs: Long)
}

@Dao
interface MediaSegmentDao {
    @Query("SELECT * FROM media_segments ORDER BY startTimeMs DESC")
    fun observeAllSegments(): Flow<List<MediaSegment>>

    @Query("SELECT * FROM media_segments WHERE id = :id")
    suspend fun getById(id: Long): MediaSegment?

    @Query("SELECT * FROM media_segments WHERE isRecording = 0 AND localDeletedAfterSync = 0 ORDER BY startTimeMs ASC")
    suspend fun getPrunableCandidates(): List<MediaSegment>

    @Query("SELECT * FROM media_segments WHERE isRecording = 0 AND localDeletedAfterSync = 0 AND uploadStatus IN ('QUEUED', 'FAILED') ORDER BY isLocked DESC, startTimeMs ASC")
    suspend fun getPendingUploads(): List<MediaSegment>

    @Query("SELECT * FROM media_segments WHERE startTimeMs >= :sinceMs ORDER BY startTimeMs DESC LIMIT 200")
    suspend fun getSegmentsSince(sinceMs: Long): List<MediaSegment>

    @Query("SELECT * FROM media_segments WHERE startTimeMs BETWEEN :startMs AND :endMs ORDER BY startTimeMs ASC")
    suspend fun getSegmentsBetweenAsc(startMs: Long, endMs: Long): List<MediaSegment>

    @Query("SELECT * FROM media_segments ORDER BY startTimeMs DESC LIMIT 200")
    suspend fun getRecentSegments(): List<MediaSegment>

    @Query("SELECT * FROM media_segments ORDER BY startTimeMs DESC LIMIT 2")
    suspend fun getLatestTwoSegments(): List<MediaSegment>

    @Query("SELECT COALESCE(SUM(byteSize), 0) FROM media_segments WHERE localDeletedAfterSync = 0")
    fun observeTotalLocalBytes(): Flow<Long>

    @Query("SELECT COALESCE(SUM(durationMs), 0) FROM media_segments WHERE localDeletedAfterSync = 0 AND isLocked = 0")
    fun observeUnlockedDurationMs(): Flow<Long>

    @Query("SELECT COUNT(*) FROM media_segments WHERE startTimeMs BETWEEN :startMs AND :endMs AND localDeletedAfterSync = 0 AND uploadStatus != 'SYNCED'")
    suspend fun countPendingSegmentsBetween(startMs: Long, endMs: Long): Int

    @Query("SELECT COUNT(*) FROM media_segments WHERE uploadStatus IN ('QUEUED', 'UPLOADING', 'FAILED')")
    fun observePendingUploadCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(segment: MediaSegment): Long

    @Update
    suspend fun update(segment: MediaSegment)

    @Query("UPDATE media_segments SET isLocked = :locked WHERE id = :id")
    suspend fun setLocked(id: Long, locked: Boolean)

    @Query("UPDATE media_segments SET uploadStatus = :status, uploadProgress = :progress, lastError = :error WHERE id = :id")
    suspend fun updateUploadState(id: Long, status: String, progress: Int, error: String?)

    @Query("UPDATE media_segments SET uploadStatus = 'SYNCED', uploadProgress = 100, driveFileId = :driveFileId, lastError = NULL WHERE id = :id")
    suspend fun markSynced(id: Long, driveFileId: String)

    @Query("UPDATE media_segments SET localDeletedAfterSync = 1, byteSize = 0 WHERE id = :id")
    suspend fun markLocalDeletedAfterSync(id: Long)

    @Query("UPDATE media_segments SET isRecording = 0 WHERE isRecording = 1")
    suspend fun clearStaleRecordingFlags()

    @Query("DELETE FROM media_segments WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface EventLogDao {
    @Query("SELECT * FROM event_logs ORDER BY timestampMs DESC LIMIT 250")
    fun observeRecentLogs(): Flow<List<EventLogEntry>>

    @Query("SELECT * FROM event_logs WHERE timestampMs >= :sinceMs ORDER BY timestampMs DESC LIMIT 400")
    suspend fun getLogsSince(sinceMs: Long): List<EventLogEntry>

    @Query("SELECT * FROM event_logs ORDER BY timestampMs DESC LIMIT 400")
    suspend fun getAllRecentLogs(): List<EventLogEntry>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: EventLogEntry): Long

    @Query("DELETE FROM event_logs WHERE timestampMs < :olderThanMs")
    suspend fun pruneOlderThan(olderThanMs: Long)
}

@Dao
interface AiInsightDao {
    @Query("SELECT * FROM ai_messages ORDER BY timestampMs ASC")
    fun observeMessages(): Flow<List<AiInsightMessage>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: AiInsightMessage): Long

    @Query("DELETE FROM ai_messages")
    suspend fun clearAll()
}

@Dao
interface ActivityLogDao {
    @Query("SELECT * FROM activity_logs WHERE dateKey = :dateKey ORDER BY timestampMs DESC")
    fun observeByDate(dateKey: String): Flow<List<ActivityLogEntry>>

    @Query("SELECT * FROM activity_logs WHERE dateKey = :dateKey ORDER BY timestampMs ASC")
    suspend fun getByDateAsc(dateKey: String): List<ActivityLogEntry>

    @Query("SELECT * FROM activity_logs WHERE dateKey LIKE :monthPrefix || '%' ORDER BY timestampMs ASC")
    suspend fun getByMonthAsc(monthPrefix: String): List<ActivityLogEntry>

    @Query("SELECT * FROM activity_logs WHERE category = 'CALL' AND timestampMs < :beforeMs ORDER BY timestampMs ASC")
    suspend fun getCallsBeforeAsc(beforeMs: Long): List<ActivityLogEntry>

    @Query("SELECT * FROM activity_logs WHERE timestampMs >= :sinceMs ORDER BY timestampMs DESC LIMIT 300")
    suspend fun getSince(sinceMs: Long): List<ActivityLogEntry>

    @Query("SELECT * FROM activity_logs ORDER BY timestampMs DESC LIMIT 300")
    suspend fun getRecent(): List<ActivityLogEntry>

    @Query("SELECT DISTINCT dateKey FROM activity_logs ORDER BY dateKey DESC LIMIT 60")
    fun observeAvailableDates(): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM activity_logs WHERE dateKey = :dateKey")
    suspend fun countForDate(dateKey: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entry: ActivityLogEntry): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(entries: List<ActivityLogEntry>): List<Long>

    @Query("UPDATE activity_logs SET syncStatus = :status WHERE dateKey = :dateKey")
    suspend fun updateSyncStatusForDate(dateKey: String, status: String)

    @Query("UPDATE activity_logs SET syncStatus = :status WHERE dateKey LIKE :monthPrefix || '%'")
    suspend fun updateSyncStatusForMonth(monthPrefix: String, status: String)

    @Query("DELETE FROM activity_logs WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM activity_logs WHERE category = 'RECORDER' OR uniqueKey LIKE '%_' || :packageName")
    suspend fun deleteSelfSpam(packageName: String)
}

@Dao
interface DailyCsvDao {
    @Query("SELECT * FROM daily_csv_records ORDER BY dateKey DESC LIMIT 60")
    fun observeAll(): Flow<List<DailyCsvRecord>>

    @Query("SELECT * FROM daily_csv_records WHERE dateKey = :dateKey")
    fun observeByDate(dateKey: String): Flow<DailyCsvRecord?>

    @Query("SELECT * FROM daily_csv_records WHERE dateKey = :dateKey")
    suspend fun getByDate(dateKey: String): DailyCsvRecord?

    @Query("SELECT * FROM daily_csv_records WHERE uploadStatus IN ('QUEUED', 'FAILED', 'LOCAL_ONLY') AND rowCount > 0 ORDER BY dateKey DESC")
    suspend fun getPendingCsvUploads(): List<DailyCsvRecord>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: DailyCsvRecord)
}

@Dao
interface LocationLogDao {
    @Query("SELECT * FROM location_logs WHERE dateKey = :dateKey ORDER BY timestampMs DESC")
    fun observeByDate(dateKey: String): Flow<List<LocationLogEntry>>

    @Query("SELECT * FROM location_logs WHERE dateKey = :dateKey ORDER BY timestampMs ASC")
    suspend fun getByDateAsc(dateKey: String): List<LocationLogEntry>

    @Query("SELECT * FROM location_logs WHERE dateKey LIKE :monthPrefix || '%' ORDER BY timestampMs ASC")
    suspend fun getByMonthAsc(monthPrefix: String): List<LocationLogEntry>

    @Query("SELECT MAX(timestampMs) FROM location_logs")
    suspend fun getLatestTimestampMs(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: LocationLogEntry): Long

    @Query("DELETE FROM location_logs WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface CallRecordingDao {
    @Query("SELECT * FROM call_recordings WHERE dateKey = :dateKey ORDER BY startTimeMs DESC")
    fun observeByDate(dateKey: String): Flow<List<CallRecordingEntry>>

    @Query("SELECT * FROM call_recordings WHERE dateKey = :dateKey ORDER BY startTimeMs ASC")
    suspend fun getByDateAsc(dateKey: String): List<CallRecordingEntry>

    @Query("SELECT * FROM call_recordings WHERE dateKey LIKE :monthPrefix || '%' ORDER BY startTimeMs ASC")
    suspend fun getByMonthAsc(monthPrefix: String): List<CallRecordingEntry>

    @Query("SELECT * FROM call_recordings WHERE localDeletedAfterSync = 0 AND uploadStatus IN ('QUEUED', 'FAILED', 'LOCAL_ONLY') ORDER BY startTimeMs ASC")
    suspend fun getPendingUploads(): List<CallRecordingEntry>

    @Query("SELECT COUNT(*) FROM call_recordings WHERE dateKey = :dateKey AND localDeletedAfterSync = 0 AND uploadStatus != 'SYNCED'")
    suspend fun countPendingForDate(dateKey: String): Int

    @Query("SELECT COUNT(*) FROM call_recordings WHERE dateKey LIKE :monthPrefix || '%' AND localDeletedAfterSync = 0 AND uploadStatus != 'SYNCED'")
    suspend fun countPendingForMonth(monthPrefix: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entry: CallRecordingEntry): Long

    @Update
    suspend fun update(entry: CallRecordingEntry)

    @Query("UPDATE call_recordings SET uploadStatus = 'SYNCED', driveFileId = :driveFileId, lastError = NULL WHERE id = :id")
    suspend fun markSynced(id: Long, driveFileId: String)

    @Query("UPDATE call_recordings SET uploadStatus = :status, lastError = :error WHERE id = :id")
    suspend fun updateUploadState(id: Long, status: String, error: String?)

    @Query("UPDATE call_recordings SET localDeletedAfterSync = 1, byteSize = 0 WHERE id = :id")
    suspend fun markLocalDeletedAfterSync(id: Long)

    @Query("DELETE FROM call_recordings WHERE id = :id")
    suspend fun deleteById(id: Long)
}
