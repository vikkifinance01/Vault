package com.example.drive

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.activity.ActivityClassifier
import com.example.data.model.EventType
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import com.example.di.AppContainer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class DriveUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "DriveUploadWorker"
    }

    override suspend fun doWork(): Result {
        val container = AppContainer.getInstance(applicationContext)
        val settings = container.settingsRepository.getCurrent()

        if (!settings.driveAutoUpload) {
            return Result.success()
        }

        val todayKey = ActivityClassifier.dateKeyOf(System.currentTimeMillis())

        // Refresh today's Excel workbook before checking pending uploads so latest logs are queued.
        if (settings.autoExportDailyCsv) {
            container.csvExporter.exportDate(todayKey)
        }

        val pendingSegments = container.repository.getPendingUploads()
        val pendingCallRecordings = container.repository.getPendingCallRecordings()
        val pendingCsvs = container.repository.getPendingCsvUploads()

        if (pendingSegments.isEmpty() && pendingCallRecordings.isEmpty() && pendingCsvs.isEmpty()) {
            return Result.success()
        }

        val authOutcome = GoogleDriveAuthManager.authorize(applicationContext)
        val accessToken = when (authOutcome) {
            is DriveAuthOutcome.Authorized -> authOutcome.accessToken
            is DriveAuthOutcome.NeedsResolution -> {
                val msg = "Reconnect Google Drive in Settings to authorize uploads."
                pendingSegments.forEach {
                    container.repository.updateUploadState(it.id, UploadStatus.FAILED, 0, msg)
                }
                pendingCsvs.forEach {
                    container.repository.upsertDailyCsvRecord(
                        it.copy(uploadStatus = UploadStatus.FAILED.name, lastError = msg)
                    )
                }
                return Result.failure()
            }
            is DriveAuthOutcome.Failed -> {
                Log.w(TAG, "Drive auth failed: ${authOutcome.message}")
                pendingSegments.forEach {
                    container.repository.updateUploadState(it.id, UploadStatus.FAILED, 0, authOutcome.message)
                }
                pendingCsvs.forEach {
                    container.repository.upsertDailyCsvRecord(
                        it.copy(uploadStatus = UploadStatus.FAILED.name, lastError = authOutcome.message)
                    )
                }
                return Result.retry()
            }
        }

        val rootFolderId = settings.driveFolderId ?: run {
            val folderRes = container.driveClient.findOrCreateFolder(accessToken, settings.driveFolderName)
            val resolved = folderRes.getOrElse { err ->
                val msg = err.localizedMessage ?: "Could not access Drive folder."
                pendingSegments.forEach {
                    container.repository.updateUploadState(it.id, UploadStatus.FAILED, 0, msg)
                }
                pendingCsvs.forEach {
                    container.repository.upsertDailyCsvRecord(
                        it.copy(uploadStatus = UploadStatus.FAILED.name, lastError = msg)
                    )
                }
                return Result.retry()
            }
            container.settingsRepository.updateDriveFolderId(resolved)
            resolved
        }

        val dateFolderCache = mutableMapOf<String, String>()
        suspend fun resolveTargetFolderId(dateKey: String): kotlin.Result<String> {
            if (!settings.dailyDriveFolders) return kotlin.Result.success(rootFolderId)
            dateFolderCache[dateKey]?.let { return kotlin.Result.success(it) }

            val savedRecord = container.repository.getDailyCsvRecord(dateKey)
            if (!savedRecord?.driveFolderId.isNullOrBlank()) {
                val cachedId = savedRecord!!.driveFolderId!!
                dateFolderCache[dateKey] = cachedId
                return kotlin.Result.success(cachedId)
            }

            val res = container.driveClient.findOrCreateFolder(
                accessToken = accessToken,
                folderName = dateKey,
                parentFolderId = rootFolderId
            )
            res.onSuccess { folderId ->
                dateFolderCache[dateKey] = folderId
                if (savedRecord != null) {
                    container.repository.upsertDailyCsvRecord(savedRecord.copy(driveFolderId = folderId))
                }
            }
            return res
        }

        var hadTransientFailure = false
        val syncedCsvDates = mutableSetOf<String>()

        // 1. Upload daily structured activity CSV files into dated YYYY-MM-DD subfolders.
        for (csvRecord in pendingCsvs) {
            val freshRecord = container.csvExporter.exportDate(csvRecord.dateKey)
            if (freshRecord.rowCount == 0) continue

            val size = LoopVaultStorage.byteSize(applicationContext, freshRecord.localPath)
            if (size <= 0L) continue

            val targetFolderId = resolveTargetFolderId(freshRecord.dateKey).getOrElse { err ->
                hadTransientFailure = true
                container.repository.upsertDailyCsvRecord(
                    freshRecord.copy(
                        uploadStatus = UploadStatus.FAILED.name,
                        lastError = err.localizedMessage ?: "Could not create daily folder."
                    )
                )
                continue
            }

            val uploadRes = if (!freshRecord.driveCsvFileId.isNullOrBlank()) {
                val bytes = LoopVaultStorage.readBytes(applicationContext, freshRecord.localPath)
                if (bytes == null || bytes.isEmpty()) {
                    kotlin.Result.failure(IllegalStateException("Local Excel workbook unavailable."))
                } else {
                    container.driveClient.updateBytesMedia(
                        accessToken = accessToken,
                        fileId = freshRecord.driveCsvFileId,
                        bytes = bytes,
                        mimeType = LoopVaultStorage.XLSX_MIME_TYPE
                    )
                }
            } else {
                container.driveClient.uploadStreamMultipart(
                    accessToken = accessToken,
                    folderId = targetFolderId,
                    displayName = LoopVaultStorage.displayName(applicationContext, freshRecord.localPath),
                    contentLength = size,
                    mimeType = LoopVaultStorage.XLSX_MIME_TYPE,
                    description = "LoopVault daily Excel workbook for ${freshRecord.dateKey} (${freshRecord.rowCount} rows)",
                    openStream = { LoopVaultStorage.openInputStream(applicationContext, freshRecord.localPath) },
                    onProgress = {}
                )
            }

            uploadRes.onSuccess { driveFileId ->
                syncedCsvDates.add(freshRecord.dateKey)
                container.repository.upsertDailyCsvRecord(
                    freshRecord.copy(
                        driveFolderId = targetFolderId,
                        driveCsvFileId = driveFileId,
                        uploadStatus = UploadStatus.SYNCED.name,
                        lastUploadedMs = System.currentTimeMillis(),
                        lastError = null
                    )
                )
                container.repository.markActivityDateSynced(freshRecord.dateKey, UploadStatus.SYNCED)
            }.onFailure { err ->
                hadTransientFailure = true
                val msg = err.localizedMessage ?: "CSV upload failed."
                container.repository.upsertDailyCsvRecord(
                    freshRecord.copy(
                        driveFolderId = targetFolderId,
                        uploadStatus = UploadStatus.FAILED.name,
                        lastError = msg
                    )
                )
            }
        }

        // 2. Upload all pending video/audio segments and delete local copies right after verified upload.
        val touchedDates = mutableSetOf<String>()
        for (segment in pendingSegments) {
            val size = LoopVaultStorage.byteSize(applicationContext, segment.filePath)
            if (size <= 0L) {
                container.repository.updateUploadState(
                    segment.id,
                    UploadStatus.FAILED,
                    0,
                    "Local file missing or empty."
                )
                continue
            }

            val fileName = LoopVaultStorage.displayName(applicationContext, segment.filePath)
            val dateKey = ActivityClassifier.dateKeyOf(segment.startTimeMs)
            val targetFolderId = resolveTargetFolderId(dateKey).getOrElse { err ->
                hadTransientFailure = true
                container.repository.updateUploadState(
                    segment.id,
                    UploadStatus.FAILED,
                    0,
                    err.localizedMessage ?: "Daily Drive folder unavailable."
                )
                continue
            }

            container.repository.updateUploadState(segment.id, UploadStatus.UPLOADING, 2, null)
            val desc = "LoopVault clip #${segment.id} · ${segment.lensLabel} · Peak ${"%.1f".format(Locale.US, segment.peakDb)} dB"
            val uploadRes = container.driveClient.uploadStreamMultipart(
                accessToken = accessToken,
                folderId = targetFolderId,
                displayName = fileName,
                contentLength = size,
                mimeType = segment.mimeType,
                description = desc,
                openStream = { LoopVaultStorage.openInputStream(applicationContext, segment.filePath) },
                onProgress = { pct ->
                    kotlinx.coroutines.runBlocking {
                        container.repository.updateUploadState(segment.id, UploadStatus.UPLOADING, pct, null)
                    }
                }
            )

            uploadRes.onSuccess { driveFileId ->
                container.repository.markSegmentSynced(segment.id, driveFileId)
                touchedDates.add(dateKey)
                val pathLabel = if (settings.dailyDriveFolders) {
                    "${settings.driveFolderName}/$dateKey"
                } else {
                    settings.driveFolderName
                }
                container.repository.logEvent(
                    type = EventType.DRIVE_UPLOADED,
                    title = "Uploaded to Google Drive",
                    detail = "$fileName synced to $pathLabel.",
                    sessionId = segment.sessionId,
                    segmentId = segment.id
                )
                if (settings.autoPruneAfterUpload) {
                    container.repository.pruneLocalCopyAfterSync(segment)
                }
            }.onFailure { err ->
                hadTransientFailure = true
                val msg = err.localizedMessage ?: "Upload failed."
                container.repository.updateUploadState(segment.id, UploadStatus.FAILED, 0, msg)
                container.repository.logEvent(
                    type = EventType.DRIVE_FAILED,
                    title = "Drive upload failed",
                    detail = "$fileName: $msg",
                    sessionId = segment.sessionId,
                    segmentId = segment.id
                )
            }
        }

        // 2b. Upload call recording files inside dated YYYY-MM-DD/call_recordings/ folders.
        for (callRec in pendingCallRecordings) {
            val size = LoopVaultStorage.byteSize(applicationContext, callRec.filePath)
            if (size <= 0L) {
                container.repository.updateCallRecordingUploadState(callRec.id, UploadStatus.FAILED, "Local file missing or empty.")
                continue
            }
            val dateFolderId = resolveTargetFolderId(callRec.dateKey).getOrElse { err ->
                hadTransientFailure = true
                container.repository.updateCallRecordingUploadState(callRec.id, UploadStatus.FAILED, err.localizedMessage ?: "Daily Drive folder unavailable.")
                continue
            }
            val callFolderId = container.driveClient.findOrCreateFolder(
                accessToken = accessToken,
                folderName = LoopVaultStorage.CALL_RECORDINGS_SUBFOLDER,
                parentFolderId = dateFolderId
            ).getOrElse { err ->
                hadTransientFailure = true
                container.repository.updateCallRecordingUploadState(callRec.id, UploadStatus.FAILED, err.localizedMessage ?: "Call recordings folder unavailable.")
                continue
            }
            val fileName = LoopVaultStorage.displayName(applicationContext, callRec.filePath)
            val mime = if (fileName.endsWith(".mp3", true)) "audio/mpeg" else if (fileName.endsWith(".amr", true)) "audio/amr" else "audio/mp4"
            val uploadRes = container.driveClient.uploadStreamMultipart(
                accessToken = accessToken,
                folderId = callFolderId,
                displayName = fileName,
                contentLength = size,
                mimeType = mime,
                description = "Call recording (${callRec.contactName.ifBlank { callRec.phoneNumber.ifBlank { callRec.dateKey } }})",
                openStream = { LoopVaultStorage.openInputStream(applicationContext, callRec.filePath) },
                onProgress = {}
            )
            uploadRes.onSuccess { driveFileId ->
                container.repository.markCallRecordingSynced(callRec.id, driveFileId)
                touchedDates.add(callRec.dateKey)
                if (settings.autoPruneAfterUpload) {
                    container.repository.pruneCallRecordingAfterSync(callRec)
                }
            }.onFailure { err ->
                hadTransientFailure = true
                container.repository.updateCallRecordingUploadState(callRec.id, UploadStatus.FAILED, err.localizedMessage ?: "Upload failed.")
            }
        }

        // 3. Refresh Excel workbook for any day that received new Drive links.
        if (settings.autoExportDailyCsv && touchedDates.isNotEmpty()) {
            for (dateKey in touchedDates) {
                val updatedCsv = container.csvExporter.exportDate(dateKey)
                val size = LoopVaultStorage.byteSize(applicationContext, updatedCsv.localPath)
                if (size <= 0L || updatedCsv.rowCount == 0) continue
                val folderId = resolveTargetFolderId(dateKey).getOrNull() ?: continue
                val existingCsvDriveId = updatedCsv.driveCsvFileId
                val refreshRes = if (!existingCsvDriveId.isNullOrBlank()) {
                    val bytes = LoopVaultStorage.readBytes(applicationContext, updatedCsv.localPath)
                    if (bytes == null || bytes.isEmpty()) {
                        kotlin.Result.failure(IllegalStateException("Local Excel workbook unavailable."))
                    } else {
                        container.driveClient.updateBytesMedia(
                            accessToken = accessToken,
                            fileId = existingCsvDriveId,
                            bytes = bytes,
                            mimeType = LoopVaultStorage.XLSX_MIME_TYPE
                        )
                    }
                } else {
                    container.driveClient.uploadStreamMultipart(
                        accessToken = accessToken,
                        folderId = folderId,
                        displayName = LoopVaultStorage.displayName(applicationContext, updatedCsv.localPath),
                        contentLength = size,
                        mimeType = LoopVaultStorage.XLSX_MIME_TYPE,
                        description = "LoopVault daily Excel workbook for $dateKey (${updatedCsv.rowCount} rows)",
                        openStream = { LoopVaultStorage.openInputStream(applicationContext, updatedCsv.localPath) },
                        onProgress = {}
                    )
                }
                refreshRes.onSuccess { driveFileId ->
                    syncedCsvDates.add(dateKey)
                    container.repository.upsertDailyCsvRecord(
                        updatedCsv.copy(
                            driveFolderId = folderId,
                            driveCsvFileId = driveFileId,
                            uploadStatus = UploadStatus.SYNCED.name,
                            lastUploadedMs = System.currentTimeMillis(),
                            lastError = null
                        )
                    )
                }
            }
        }

        // 4. Delete completed past-day local Excel files after verified Drive sync when auto-delete is ON.
        if (settings.autoPruneAfterUpload && syncedCsvDates.isNotEmpty()) {
            for (dateKey in syncedCsvDates) {
                if (dateKey >= todayKey) continue
                val (dayStart, dayEnd) = dayBoundsMillis(dateKey)
                val remaining = container.repository.countPendingSegmentsBetween(dayStart, dayEnd) +
                    container.repository.countPendingCallRecordingsForDate(dateKey)
                if (remaining == 0) {
                    val rec = container.repository.getDailyCsvRecord(dateKey) ?: continue
                    if (rec.uploadStatus == UploadStatus.SYNCED.name && !rec.driveCsvFileId.isNullOrBlank()) {
                        LoopVaultStorage.delete(applicationContext, rec.localPath)
                        container.repository.upsertDailyCsvRecord(rec.copy(byteSize = 0L))
                    }
                }
            }
        }

        return if (hadTransientFailure) Result.retry() else Result.success()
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
