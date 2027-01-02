package com.example.activity

import android.content.Context
import com.example.data.db.ActivityLogDao
import com.example.data.db.ActivityLogEntry
import com.example.data.db.CallRecordingDao
import com.example.data.db.CallRecordingEntry
import com.example.data.db.DailyCsvDao
import com.example.data.db.DailyCsvRecord
import com.example.data.db.LocationLogDao
import com.example.data.db.MediaSegmentDao
import com.example.data.model.ActivityCategory
import com.example.data.model.DeviceIdentity
import com.example.data.model.UploadStatus
import com.example.data.prefs.SettingsRepository
import com.example.data.storage.LoopVaultStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Generates one rolling master Excel (.xlsx) workbook per month inside
 * Documents/.LoopVault/loopvault_master_YYYY-MM.xlsx.
 *
 * Each day's new recordings, calls, locations, and activity events are appended
 * chronologically inside the active month's workbook, and a fresh workbook is
 * started automatically on the 1st of each new month to keep file size in check.
 *
 * Every sheet has Date as column 1 and Time as column 2:
 * 1. Video Recordings (audio & video segments)
 * 2. Call Records     (device incoming/outgoing/missed calls + linked built-in dialer call audio)
 * 3. Location         (GPS, Wi-Fi, and Cell Tower snapshots)
 * 4. Activity Logs    (payments, notifications, messages, app usage, recorder events)
 * 5. Old Call Details (added once the user runs the one-time historical call export)
 */
class DailyCsvExporter(
    private val context: Context,
    private val mediaSegmentDao: MediaSegmentDao,
    private val activityLogDao: ActivityLogDao,
    private val locationLogDao: LocationLogDao,
    private val callRecordingDao: CallRecordingDao,
    private val dailyCsvDao: DailyCsvDao,
    private val settingsRepository: SettingsRepository
) {
    companion object {
        fun monthKeyOf(dateOrMonthKey: String): String =
            if (dateOrMonthKey.length >= 7) dateOrMonthKey.take(7) else dateOrMonthKey

        fun excelFileNameForMonth(monthKey: String, deviceName: String = ""): String {
            val normalized = monthKeyOf(monthKey)
            return if (deviceName.isBlank()) {
                "loopvault_master_${normalized}.xlsx"
            } else {
                "loopvault_master_${DeviceIdentity.sanitizeForFileName(deviceName)}_${normalized}.xlsx"
            }
        }

        fun monthBoundsMillis(monthKey: String): Pair<Long, Long> {
            val normalized = monthKeyOf(monthKey)
            val sdf = SimpleDateFormat("yyyy-MM", Locale.US)
            val cal = Calendar.getInstance()
            cal.time = try { sdf.parse(normalized) ?: Date() } catch (_: Exception) { Date() }
            cal.set(Calendar.DAY_OF_MONTH, 1)
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            val start = cal.timeInMillis
            cal.add(Calendar.MONTH, 1)
            val end = cal.timeInMillis - 1L
            return start to end
        }
    }

    fun excelFileNameForDate(dateKey: String): String =
        excelFileNameForMonth(dateKey)

    suspend fun exportDate(dateKey: String): DailyCsvRecord =
        exportMonth(monthKeyOf(dateKey))

    suspend fun exportMonth(rawMonthKey: String): DailyCsvRecord = withContext(Dispatchers.IO) {
        val monthKey = monthKeyOf(rawMonthKey)
        val (monthStart, monthEnd) = monthBoundsMillis(monthKey)
        val segments = mediaSegmentDao.getSegmentsBetweenAsc(monthStart, monthEnd)
        val activities = activityLogDao.getByMonthAsc(monthKey)
        val locations = locationLogDao.getByMonthAsc(monthKey)
        val callRecordings = callRecordingDao.getByMonthAsc(monthKey)
        val settings = settingsRepository.getCurrent()
        val deviceLabel = DeviceIdentity.resolve(settings.deviceName)

        val callEntries = activities.filter { it.category == ActivityCategory.CALL.name }
        val connectivityEntries = activities.filter { it.category == ActivityCategory.CONNECTIVITY.name }
        val otherActivities = activities.filter {
            it.category != ActivityCategory.CALL.name &&
                it.category != ActivityCategory.RECORDER.name &&
                it.category != ActivityCategory.CONNECTIVITY.name
        }

        // Sheet 1: Video Recordings (Date = col 1, Time = col 2)
        val recordingsSheet = ExcelSheet(
            name = "Video Recordings",
            headers = listOf(
                "Date", "Time", "Device", "End Time", "Segment Name", "Start ISO", "End ISO",
                "Duration (s)", "Type", "Lens / Mic", "Peak dB", "Size (bytes)",
                "Date Folder", "Local Path", "Drive Link", "Sync Status", "Capture Mode & Integrity"
            ),
            rows = segments.map { seg ->
                val segDateKey = ActivityClassifier.dateKeyOf(seg.startTimeMs)
                val endMs = seg.endTimeMs ?: if (seg.durationMs > 0L) seg.startTimeMs + seg.durationMs else null
                val durSec = if (seg.durationMs > 0L) seg.durationMs / 1000L else endMs?.let { ((it - seg.startTimeMs) / 1000L).coerceAtLeast(0L) }
                val driveUrl = seg.driveFileId?.takeIf { it.isNotBlank() }?.let {
                    "https://drive.google.com/file/d/$it/view"
                }.orEmpty()
                val mediaCategory = if (seg.mimeType.startsWith("audio")) "AUDIO" else "VIDEO"
                val segName = LoopVaultStorage.displayName(context, seg.filePath)
                val folderLabel = LoopVaultStorage.dateFolderLabel(segDateKey, context)
                val readablePath = if (LoopVaultStorage.isContentUri(seg.filePath)) {
                    "$folderLabel/$segName"
                } else {
                    seg.filePath
                }
                listOf(
                    segDateKey,
                    ActivityClassifier.timeOf(seg.startTimeMs),
                    deviceLabel,
                    endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                    segName,
                    ActivityClassifier.isoTimestampOf(seg.startTimeMs),
                    endMs?.let { ActivityClassifier.isoTimestampOf(it) }.orEmpty(),
                    durSec?.toString().orEmpty(),
                    mediaCategory,
                    "${seg.lensLabel} · ${seg.micLabel}",
                    if (seg.peakDb > 0.0) "%.1f".format(Locale.US, seg.peakDb) else "",
                    seg.byteSize.toString(),
                    folderLabel,
                    readablePath,
                    driveUrl,
                    seg.uploadStatus,
                    buildString {
                        append("Mode=${seg.captureMode}; LocalKept=${!seg.localDeletedAfterSync}")
                        if (seg.requestedDurationMs > 0L) append("; RequestedMs=${seg.requestedDurationMs}")
                        if (seg.actualVideoDurationMs > 0L) append("; VideoMs=${seg.actualVideoDurationMs}")
                        if (seg.actualAudioDurationMs > 0L) append("; AudioMs=${seg.actualAudioDurationMs}")
                        append("; Integrity=${seg.integrityStatus}")
                        seg.integrityDetail?.takeIf { it.isNotBlank() }?.let { append(" ($it)") }
                    }
                )
            }
        )

        // Sheet 2: Call Records (device call logs + linked call audio recordings in same sheet!)
        val matchedCallRecIds = mutableSetOf<Long>()
        val callRows = mutableListOf<List<String>>()
        for (row in callEntries) {
            val endMs = row.durationSec?.takeIf { it > 0L }?.let { row.timestampMs + it * 1000L }
            val (name, number) = extractNameAndNumber(row)
            val matchedRec = findMatchingCallRecording(row, number, callRecordings, matchedCallRecIds)
            if (matchedRec != null) matchedCallRecIds.add(matchedRec.id)

            val audioFileName = matchedRec?.let { LoopVaultStorage.displayName(context, it.filePath) }.orEmpty()
            val audioPath = matchedRec?.let { formatCallRecPath(it) }.orEmpty()
            val audioDriveUrl = matchedRec?.driveFileId?.takeIf { it.isNotBlank() }?.let {
                "https://drive.google.com/file/d/$it/view"
            }.orEmpty()
            val audioSize = matchedRec?.byteSize?.toString().orEmpty()
            val mergedStatus = when {
                matchedRec != null -> "${row.syncStatus} / Audio:${matchedRec.uploadStatus}"
                else -> row.syncStatus
            }
            callRows.add(
                listOf(
                    row.dateKey,
                    ActivityClassifier.timeOf(row.timestampMs),
                    deviceLabel,
                    endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                    name,
                    number,
                    row.direction,
                    row.durationSec?.toString().orEmpty(),
                    row.source,
                    audioFileName,
                    audioPath,
                    audioDriveUrl,
                    audioSize,
                    row.detail,
                    mergedStatus
                )
            )
        }
        // Append any call audio recordings that didn't match a device call log entry so nothing is lost.
        for (rec in callRecordings) {
            if (rec.id in matchedCallRecIds) continue
            val endMs = rec.endTimeMs ?: if (rec.durationMs > 0L) rec.startTimeMs + rec.durationMs else null
            val durSec = if (rec.durationMs > 0L) rec.durationMs / 1000L else endMs?.let { ((it - rec.startTimeMs) / 1000L).coerceAtLeast(0L) }
            val audioFileName = LoopVaultStorage.displayName(context, rec.filePath)
            val driveUrl = rec.driveFileId?.takeIf { it.isNotBlank() }?.let {
                "https://drive.google.com/file/d/$it/view"
            }.orEmpty()
            callRows.add(
                listOf(
                    rec.dateKey,
                    ActivityClassifier.timeOf(rec.startTimeMs),
                    deviceLabel,
                    endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                    rec.contactName,
                    rec.phoneNumber,
                    "CALL_AUDIO",
                    durSec?.toString().orEmpty(),
                    rec.captureSource,
                    audioFileName,
                    formatCallRecPath(rec),
                    driveUrl,
                    rec.byteSize.toString(),
                    rec.note.ifBlank { "Call recording stored in ${LoopVaultStorage.callRecordingsFolderLabel(rec.dateKey, context)}" },
                    rec.uploadStatus
                )
            )
        }
        if (callRows.isEmpty()) {
            callRows.add(
                listOf(
                    monthKey, "", deviceLabel, "", "", "", "INFO", "", "System", "", "", "", "0",
                    "Android 9+ blocks third-party apps from recording both sides directly. Import built-in dialer call recordings from Logs to link & upload them here.",
                    "LOCAL_ONLY"
                )
            )
        }
        val callsSheet = ExcelSheet(
            name = "Call Records",
            headers = listOf(
                "Date", "Time", "Device", "End Time", "Name", "Number", "Direction",
                "Duration (s)", "Source", "Call Audio File", "Audio Local Path",
                "Audio Drive Link", "Audio Size (bytes)", "Details", "Sync Status"
            ),
            rows = callRows
        )

        // Sheet 3: Location (Date = col 1, Time = col 2)
        val locationSheet = ExcelSheet(
            name = "Location",
            headers = listOf(
                "Date", "Time", "Device", "Timestamp ISO", "Source", "Latitude", "Longitude",
                "Accuracy (m)", "Provider", "Cell Towers", "Wi-Fi APs", "Address", "Maps Link", "Notes"
            ),
            rows = locations.map { loc ->
                listOf(
                    loc.dateKey,
                    ActivityClassifier.timeOf(loc.timestampMs),
                    deviceLabel,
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

        // Sheet 4: Activity Logs (Date = col 1, Time = col 2)
        val activitySheet = ExcelSheet(
            name = "Activity Logs",
            headers = listOf(
                "Date", "Time", "Device", "End Time", "Timestamp ISO", "Category",
                "Source", "Direction", "Amount", "Currency", "Duration (s)",
                "Title", "Details", "Sync Status"
            ),
            rows = otherActivities.map { row ->
                val endMs = row.durationSec?.takeIf { it > 0L }?.let { row.timestampMs + it * 1000L }
                listOf(
                    row.dateKey,
                    ActivityClassifier.timeOf(row.timestampMs),
                    deviceLabel,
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

        // Sheet 5: Connectivity Status (Wi-Fi & Mobile Data ON <-> OFF transitions)
        val connectivitySheet = ExcelSheet(
            name = "Connectivity Status",
            headers = listOf(
                "Date", "Time", "Device", "Network", "Transition", "Previous State",
                "New State", "Details", "Timestamp ISO", "Sync Status"
            ),
            rows = connectivityEntries.map { row ->
                val isOn = row.direction.equals("ON", ignoreCase = true)
                val prevState = if (isOn) "OFF" else "ON"
                val newState = if (isOn) "ON" else "OFF"
                listOf(
                    row.dateKey,
                    ActivityClassifier.timeOf(row.timestampMs),
                    deviceLabel,
                    row.source,
                    "$prevState → $newState",
                    prevState,
                    newState,
                    row.detail,
                    ActivityClassifier.isoTimestampOf(row.timestampMs),
                    row.syncStatus
                )
            }
        )

        val sheets = mutableListOf(recordingsSheet, callsSheet, locationSheet, activitySheet, connectivitySheet)
        var oldCallsCount = 0

        // Optional Sheet 5: Old Call Details (populated once the user runs the one-time historical export)
        if (settings.oldCallsExported) {
            val cutoffMs = if (settings.installTimestampMs > 0L) settings.installTimestampMs else monthStart
            val oldCalls = activityLogDao.getCallsBeforeAsc(cutoffMs)
            oldCallsCount = oldCalls.size
            sheets.add(
                ExcelSheet(
                    name = "Old Call Details",
                    headers = listOf(
                        "Date", "Time", "Device", "End Time", "Name", "Number", "Direction",
                        "Duration (s)", "Timestamp ISO", "Source", "Details", "Sync Status"
                    ),
                    rows = oldCalls.map { row ->
                        val endMs = row.durationSec?.takeIf { it > 0L }?.let { row.timestampMs + it * 1000L }
                        val (name, number) = extractNameAndNumber(row)
                        listOf(
                            row.dateKey,
                            ActivityClassifier.timeOf(row.timestampMs),
                            deviceLabel,
                            endMs?.let { ActivityClassifier.timeOf(it) }.orEmpty(),
                            name,
                            number,
                            row.direction,
                            row.durationSec?.toString().orEmpty(),
                            ActivityClassifier.isoTimestampOf(row.timestampMs),
                            row.source,
                            row.detail,
                            row.syncStatus
                        )
                    }
                )
            )
        }

        val workbookBytes = XlsxWorkbookWriter.buildWorkbookBytes(sheets)

        val fileName = excelFileNameForMonth(monthKey, deviceLabel)
        val target = LoopVaultStorage.writeMonthlyExcel(context, fileName, workbookBytes)
        val byteSize = LoopVaultStorage.byteSize(context, target.location)
        val existing = dailyCsvDao.getByDate(monthKey)

        val totalRows = segments.size + callEntries.size + locations.size + callRecordings.size +
            otherActivities.size + connectivityEntries.size + oldCallsCount
        val now = System.currentTimeMillis()
        val updatedStatus = when {
            totalRows == 0 -> UploadStatus.LOCAL_ONLY.name
            existing?.uploadStatus == UploadStatus.SYNCED.name && existing.rowCount == totalRows -> UploadStatus.SYNCED.name
            else -> UploadStatus.QUEUED.name
        }

        val record = DailyCsvRecord(
            dateKey = monthKey,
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

    private fun extractNameAndNumber(row: ActivityLogEntry): Pair<String, String> {
        // syncCallLogs formats saved contacts as detail="Incoming call · <number> · <dur>s" and title="<name>"
        val parts = row.detail.split(" · ").map { it.trim() }
        val numberFromDetail = parts.getOrNull(1)?.takeIf { candidate ->
            candidate.any { it.isDigit() } && !candidate.endsWith("s")
        }
        return if (numberFromDetail != null) {
            row.title to numberFromDetail
        } else {
            val looksLikeNumber = row.title.count { it.isDigit() } >= 5
            if (looksLikeNumber) "" to row.title else row.title to ""
        }
    }

    private fun findMatchingCallRecording(
        call: ActivityLogEntry,
        number: String,
        recordings: List<CallRecordingEntry>,
        alreadyMatched: Set<Long>
    ): CallRecordingEntry? {
        val cleanNum = number.filter { it.isDigit() }.takeLast(8)
        return recordings.firstOrNull { rec ->
            if (rec.id in alreadyMatched) return@firstOrNull false
            val recClean = rec.phoneNumber.filter { it.isDigit() }.takeLast(8)
            val timeClose = abs(rec.startTimeMs - call.timestampMs) <= 180_000L
            val numMatches = cleanNum.length >= 6 && recClean == cleanNum
            timeClose && (numMatches || recClean.isEmpty())
        }
    }

    private fun formatCallRecPath(rec: CallRecordingEntry): String =
        if (LoopVaultStorage.isContentUri(rec.filePath)) {
            "${LoopVaultStorage.callRecordingsFolderLabel(rec.dateKey, context)}/${LoopVaultStorage.displayName(context, rec.filePath)}"
        } else {
            rec.filePath
        }
}
