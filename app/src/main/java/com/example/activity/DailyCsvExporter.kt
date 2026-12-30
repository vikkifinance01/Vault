package com.example.activity

import android.content.Context
import com.example.data.db.ActivityLogDao
import com.example.data.db.DailyCsvDao
import com.example.data.db.DailyCsvRecord
import com.example.data.db.MediaSegmentDao
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class DailyCsvExporter(
    private val context: Context,
    private val mediaSegmentDao: MediaSegmentDao,
    private val activityLogDao: ActivityLogDao,
    private val dailyCsvDao: DailyCsvDao
) {
    companion object {
        const val CSV_HEADER =
            "record_type,date,start_time,end_time,start_timestamp_iso,end_timestamp_iso,duration_sec,category,source,direction,amount,currency,peak_db,audio_video_path,drive_link,title,detail,sync_status"
    }

    private data class CsvRow(
        val sortTimeMs: Long,
        val fields: List<String>
    )

    fun csvFileNameForDate(dateKey: String): String =
        "loopvault_activity_${dateKey}.csv"

    suspend fun exportDate(dateKey: String): DailyCsvRecord = withContext(Dispatchers.IO) {
        val (dayStart, dayEnd) = dayBoundsMillis(dateKey)
        val segments = mediaSegmentDao.getSegmentsBetweenAsc(dayStart, dayEnd)
        val activities = activityLogDao.getByDateAsc(dateKey)
        val fileName = csvFileNameForDate(dateKey)
        val existing = dailyCsvDao.getByDate(dateKey)

        val mergedRows = ArrayList<CsvRow>(segments.size + activities.size)

        for (seg in segments) {
            val endMs = seg.endTimeMs ?: if (seg.durationMs > 0L) seg.startTimeMs + seg.durationMs else null
            val durSec = if (seg.durationMs > 0L) seg.durationMs / 1000L else endMs?.let { ((it - seg.startTimeMs) / 1000L).coerceAtLeast(0L) }
            val driveUrl = seg.driveFileId?.takeIf { it.isNotBlank() }?.let {
                "https://drive.google.com/file/d/$it/view"
            }.orEmpty()
            val mediaCategory = if (seg.mimeType.startsWith("audio")) "AUDIO" else "VIDEO"
            val title = "$mediaCategory · ${seg.lensLabel}"
            val detail = "Mode=${seg.captureMode}; Bytes=${seg.byteSize}; LocalKept=${!seg.localDeletedAfterSync}"
            val readablePath = if (LoopVaultStorage.isContentUri(seg.filePath)) {
                "${LoopVaultStorage.PUBLIC_RECORDINGS_LABEL}/${LoopVaultStorage.displayName(context, seg.filePath)}"
            } else {
                seg.filePath
            }

            mergedRows.add(
                CsvRow(
                    sortTimeMs = seg.startTimeMs,
                    fields = listOf(
                        "RECORDING",
                        dateKey,
                        ActivityClassifier.timeOf(seg.startTimeMs),
                        endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                        ActivityClassifier.isoTimestampOf(seg.startTimeMs),
                        endMs?.let { ActivityClassifier.isoTimestampOf(it) }.orEmpty(),
                        durSec?.toString().orEmpty(),
                        mediaCategory,
                        "${seg.lensLabel} · ${seg.micLabel}",
                        "CAPTURED",
                        "",
                        "",
                        if (seg.peakDb > 0.0) "%.1f".format(Locale.US, seg.peakDb) else "",
                        readablePath,
                        driveUrl,
                        title,
                        detail,
                        seg.uploadStatus
                    )
                )
            )
        }

        for (row in activities) {
            val endMs = row.durationSec?.takeIf { it > 0L }?.let { row.timestampMs + it * 1000L }
            val amtStr = row.amount?.let { "%.2f".format(Locale.US, it) }.orEmpty()
            mergedRows.add(
                CsvRow(
                    sortTimeMs = row.timestampMs,
                    fields = listOf(
                        "ACTIVITY",
                        row.dateKey,
                        ActivityClassifier.timeOf(row.timestampMs),
                        endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                        ActivityClassifier.isoTimestampOf(row.timestampMs),
                        endMs?.let { ActivityClassifier.isoTimestampOf(it) }.orEmpty(),
                        row.durationSec?.toString().orEmpty(),
                        row.category,
                        row.source,
                        row.direction,
                        amtStr,
                        row.currency.orEmpty(),
                        "",
                        "",
                        "",
                        row.title,
                        row.detail,
                        row.syncStatus
                    )
                )
            )
        }

        mergedRows.sortBy { it.sortTimeMs }

        val csvContent = buildString {
            // UTF-8 BOM ensures Excel / Sheets display currency symbols (₹, €, £) accurately.
            append('\uFEFF')
            append(CSV_HEADER)
            append('\n')
            for (item in mergedRows) {
                append(item.fields.joinToString(",") { escapeCsv(it) })
                append('\n')
            }
        }

        val target = LoopVaultStorage.writeDailyCsv(context, fileName, csvContent)
        val byteSize = LoopVaultStorage.byteSize(context, target.location)

        val now = System.currentTimeMillis()
        val totalRows = mergedRows.size
        val updatedStatus = when {
            totalRows == 0 -> UploadStatus.LOCAL_ONLY.name
            existing?.uploadStatus == UploadStatus.SYNCED.name && existing.rowCount == totalRows -> UploadStatus.SYNCED.name
            else -> UploadStatus.QUEUED.name
        }

        val record = DailyCsvRecord(
            dateKey = dateKey,
            localPath = target.location,
            rowCount = totalRows,
            byteSize = byteSize,
            lastExportedMs = now,
            driveFolderId = existing?.driveFolderId,
            driveCsvFileId = existing?.driveCsvFileId,
            uploadStatus = updatedStatus,
            lastUploadedMs = existing?.lastUploadedMs,
            lastError = null
        )
        dailyCsvDao.upsert(record)
        record
    }

    private fun dayBoundsMillis(dateKey: String): Pair<Long, Long> {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        cal.time = try { sdf.parse(dateKey) ?: Date() } catch (_: Exception) { Date() }
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, 1)
        val end = cal.timeInMillis - 1L
        return start to end
    }

    private fun escapeCsv(value: String): String {
        val cleaned = value.replace("\r", " ").replace("\n", " ")
        return if (cleaned.contains(",") || cleaned.contains("\"")) {
            "\"${cleaned.replace("\"", "\"\"")}\""
        } else {
            cleaned
        }
    }
}
