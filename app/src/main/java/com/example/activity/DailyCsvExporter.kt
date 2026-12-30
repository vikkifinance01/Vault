package com.example.activity

import android.content.Context
import com.example.data.db.ActivityLogDao
import com.example.data.db.CallRecordingDao
import com.example.data.db.DailyCsvDao
import com.example.data.db.DailyCsvRecord
import com.example.data.db.LocationLogDao
import com.example.data.db.MediaSegmentDao
import com.example.data.model.ActivityCategory
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Generates a daily multi-sheet Excel (.xlsx) workbook inside the dated folder
 * Documents/.LoopVault/YYYY-MM-DD/loopvault_activity_YYYY-MM-DD.xlsx with separate tabs:
 * 1. Recordings      (audio & video segments)
 * 2. Call Logs       (device incoming/outgoing/missed calls)
 * 3. Location Logs   (GPS, Wi-Fi, and Cell Tower snapshots)
 * 4. Call Recordings (audio files stored in Documents/.LoopVault/YYYY-MM-DD/call_recordings/)
 * 5. Activity Logs   (payments, notifications, messages, app usage, recorder events)
 */
class DailyCsvExporter(
    private val context: Context,
    private val mediaSegmentDao: MediaSegmentDao,
    private val activityLogDao: ActivityLogDao,
    private val locationLogDao: LocationLogDao,
    private val callRecordingDao: CallRecordingDao,
    private val dailyCsvDao: DailyCsvDao
) {
    fun excelFileNameForDate(dateKey: String): String =
        "loopvault_activity_${dateKey}.xlsx"

    suspend fun exportDate(dateKey: String): DailyCsvRecord = withContext(Dispatchers.IO) {
        val (dayStart, dayEnd) = dayBoundsMillis(dateKey)
        val segments = mediaSegmentDao.getSegmentsBetweenAsc(dayStart, dayEnd)
        val activities = activityLogDao.getByDateAsc(dateKey)
        val locations = locationLogDao.getByDateAsc(dateKey)
        val callRecordings = callRecordingDao.getByDateAsc(dateKey)

        val callEntries = activities.filter { it.category == ActivityCategory.CALL.name }
        val otherActivities = activities.filter { it.category != ActivityCategory.CALL.name }

        // Sheet 1: Recordings (Camera + Mic)
        val recordingsSheet = ExcelSheet(
            name = "Recordings",
            headers = listOf(
                "Date", "Start Time", "End Time", "Start ISO", "End ISO",
                "Duration (s)", "Type", "Lens / Mic", "Peak dB", "Size (bytes)",
                "Date Folder", "Local Path", "Drive Link", "Sync Status", "Detail"
            ),
            rows = segments.map { seg ->
                val endMs = seg.endTimeMs ?: if (seg.durationMs > 0L) seg.startTimeMs + seg.durationMs else null
                val durSec = if (seg.durationMs > 0L) seg.durationMs / 1000L else endMs?.let { ((it - seg.startTimeMs) / 1000L).coerceAtLeast(0L) }
                val driveUrl = seg.driveFileId?.takeIf { it.isNotBlank() }?.let {
                    "https://drive.google.com/file/d/$it/view"
                }.orEmpty()
                val mediaCategory = if (seg.mimeType.startsWith("audio")) "AUDIO" else "VIDEO"
                val readablePath = if (LoopVaultStorage.isContentUri(seg.filePath)) {
                    "${LoopVaultStorage.PUBLIC_RECORDINGS_LABEL}/${LoopVaultStorage.displayName(context, seg.filePath)}"
                } else {
                    seg.filePath
                }
                listOf(
                    dateKey,
                    ActivityClassifier.timeOf(seg.startTimeMs),
                    endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                    ActivityClassifier.isoTimestampOf(seg.startTimeMs),
                    endMs?.let { ActivityClassifier.isoTimestampOf(it) }.orEmpty(),
                    durSec?.toString().orEmpty(),
                    mediaCategory,
                    "${seg.lensLabel} · ${seg.micLabel}",
                    if (seg.peakDb > 0.0) "%.1f".format(Locale.US, seg.peakDb) else "",
                    seg.byteSize.toString(),
                    LoopVaultStorage.dateFolderLabel(dateKey),
                    readablePath,
                    driveUrl,
                    seg.uploadStatus,
                    "Mode=${seg.captureMode}; LocalKept=${!seg.localDeletedAfterSync}"
                )
            }
        )

        // Sheet 2: Call Logs
        val callsSheet = ExcelSheet(
            name = "Call Logs",
            headers = listOf(
                "Date", "Start Time", "End Time", "Timestamp ISO", "Direction",
                "Contact / Number", "Duration (s)", "Source", "Details", "Sync Status"
            ),
            rows = callEntries.map { row ->
                val endMs = row.durationSec?.takeIf { it > 0L }?.let { row.timestampMs + it * 1000L }
                listOf(
                    row.dateKey,
                    ActivityClassifier.timeOf(row.timestampMs),
                    endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                    ActivityClassifier.isoTimestampOf(row.timestampMs),
                    row.direction,
                    row.title,
                    row.durationSec?.toString().orEmpty(),
                    row.source,
                    row.detail,
                    row.syncStatus
                )
            }
        )

        // Sheet 3: Location Logs (Cell Tower, Wi-Fi & GPS)
        val locationSheet = ExcelSheet(
            name = "Location Logs",
            headers = listOf(
                "Date", "Time", "Timestamp ISO", "Source", "Latitude", "Longitude",
                "Accuracy (m)", "Provider", "Cell Towers", "Wi-Fi APs", "Address", "Maps Link", "Detail"
            ),
            rows = locations.map { loc ->
                listOf(
                    loc.dateKey,
                    ActivityClassifier.timeOf(loc.timestampMs),
                    ActivityClassifier.isoTimestampOf(loc.timestampMs),
                    loc.source,
                    loc.latitude?.let { "%.6f".format(Locale.US, it) }.orEmpty(),
                    loc.longitude?.let { "%.6f".format(Locale.US, it) }.orEmpty(),
                    loc.accuracyMeters?.let { "%.1f".format(Locale.US, it) }.orEmpty(),
                    loc.providerInfo,
                    loc.cellTowerSummary,
                    loc.wifiSummary,
                    loc.address,
                    loc.mapsUrl,
                    loc.detail
                )
            }
        )

        // Sheet 4: Call Recordings (stored inside Documents/.LoopVault/YYYY-MM-DD/call_recordings/)
        val callRecRows = if (callRecordings.isNotEmpty()) {
            callRecordings.map { rec ->
                val endMs = rec.endTimeMs ?: if (rec.durationMs > 0L) rec.startTimeMs + rec.durationMs else null
                val durSec = if (rec.durationMs > 0L) rec.durationMs / 1000L else endMs?.let { ((it - rec.startTimeMs) / 1000L).coerceAtLeast(0L) }
                val driveUrl = rec.driveFileId?.takeIf { it.isNotBlank() }?.let {
                    "https://drive.google.com/file/d/$it/view"
                }.orEmpty()
                val readablePath = if (LoopVaultStorage.isContentUri(rec.filePath)) {
                    "${LoopVaultStorage.callRecordingsFolderLabel(rec.dateKey)}/${LoopVaultStorage.displayName(context, rec.filePath)}"
                } else {
                    rec.filePath
                }
                listOf(
                    rec.dateKey,
                    ActivityClassifier.timeOf(rec.startTimeMs),
                    endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                    durSec?.toString().orEmpty(),
                    rec.contactName.ifBlank { rec.phoneNumber },
                    rec.phoneNumber,
                    rec.captureSource,
                    LoopVaultStorage.callRecordingsFolderLabel(rec.dateKey),
                    readablePath,
                    driveUrl,
                    rec.byteSize.toString(),
                    rec.uploadStatus,
                    rec.note
                )
            }
        } else {
            listOf(
                listOf(
                    dateKey,
                    "",
                    "",
                    "",
                    "",
                    "",
                    "INFO",
                    LoopVaultStorage.callRecordingsFolderLabel(dateKey),
                    "",
                    "",
                    "0",
                    "LOCAL_ONLY",
                    "Android 9+ blocks third-party apps from recording both sides of calls directly. Use Import Call Recording in Logs to save built-in dialer recordings into this date folder."
                )
            )
        }
        val callRecordingsSheet = ExcelSheet(
            name = "Call Recordings",
            headers = listOf(
                "Date", "Start Time", "End Time", "Duration (s)", "Contact",
                "Phone Number", "Capture Source", "Date Folder", "Local Path",
                "Drive Link", "Size (bytes)", "Sync Status", "Note"
            ),
            rows = callRecRows
        )

        // Sheet 5: Activity Logs (Payments, Messages, App Usage, Recorder Events)
        val activitySheet = ExcelSheet(
            name = "Activity Logs",
            headers = listOf(
                "Date", "Start Time", "End Time", "Timestamp ISO", "Category",
                "Source", "Direction", "Amount", "Currency", "Duration (s)",
                "Title", "Detail", "Sync Status"
            ),
            rows = otherActivities.map { row ->
                val endMs = row.durationSec?.takeIf { it > 0L }?.let { row.timestampMs + it * 1000L }
                listOf(
                    row.dateKey,
                    ActivityClassifier.timeOf(row.timestampMs),
                    endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                    ActivityClassifier.isoTimestampOf(row.timestampMs),
                    row.category,
                    row.source,
                    row.direction,
                    row.amount?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                    row.currency.orEmpty(),
                    row.durationSec?.toString().orEmpty(),
                    row.title,
                    row.detail,
                    row.syncStatus
                )
            }
        )

        val workbookBytes = XlsxWorkbookWriter.buildWorkbookBytes(
            listOf(recordingsSheet, callsSheet, locationSheet, callRecordingsSheet, activitySheet)
        )

        val fileName = excelFileNameForDate(dateKey)
        val target = LoopVaultStorage.writeDailyExcel(context, dateKey, fileName, workbookBytes)
        val byteSize = LoopVaultStorage.byteSize(context, target.location)
        val existing = dailyCsvDao.getByDate(dateKey)

        val totalRows = segments.size + callEntries.size + locations.size + callRecordings.size + otherActivities.size
        val now = System.currentTimeMillis()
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
}
