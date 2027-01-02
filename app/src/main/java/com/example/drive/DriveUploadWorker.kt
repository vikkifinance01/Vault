package com.example.drive

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.activity.ActivityClassifier
import com.example.activity.DailyCsvExporter
import com.example.data.model.DeviceIdentity
import com.example.data.model.EventType
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import com.example.di.AppContainer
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
        val currentMonthKey = DailyCsvExporter.monthKeyOf(todayKey)

        // Refresh this month's master Excel workbook before checking pending uploads so latest logs are appended.
        if (settings.autoExportDailyCsv) {
            container.csvExporter.exportMonth(currentMonthKey)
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

        val deviceLabel = DeviceIdentity.resolve(settings.deviceName)
        val deviceFolderId = settings.deviceDriveFolderId ?: run {
            val deviceRes = container.driveClient.findOrCreateFolder(
                accessToken = accessToken,
                folderName = deviceLabel,
                parentFolderId = rootFolderId
            )
            val resolved = deviceRes.getOrElse { err ->
                val msg = err.localizedMessage ?: "Could not access device folder '$deviceLabel' on Drive."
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
            container.settingsRepository.updateDeviceDriveFolderId(resolved)
            resolved
        }

        val driveDisplayRoot = "${settings.driveFolderName}/$deviceLabel"
        val dateFolderCache = mutableMapOf<String, String>()
        suspend fun resolveTargetFolderId(dateKey: String): kotlin.Result<String> {
            if (!settings.dailyDriveFolders) return kotlin.Result.success(deviceFolderId)
            dateFolderCache[dateKey]?.let { return kotlin.Result.success(it) }

            val res = container.driveClient.findOrCreateFolder(
                accessToken = accessToken,
                folderName = dateKey,
                parentFolderId = deviceFolderId
            )
            res.onSuccess { folderId ->
                dateFolderCache[dateKey] = folderId
            }
            return res
        }

        var hadTransientFailure = false
        val syncedMonths = mutableSetOf<String>()
        val pendingMonthKeys = pendingCsvs.map { DailyCsvExporter.monthKeyOf(it.dateKey) }.distinct()

        // Mark any legacy per-day records (YYYY-MM-DD) as synced once rolled into the monthly master workbook.
        val legacyDailyRecords = pendingCsvs.filter { it.dateKey.length > 7 }

        // 1. Upload/update each monthly master Excel workbook in this device's Drive subfolder.
        for (monthKey in pendingMonthKeys) {
            val freshRecord = container.csvExporter.exportMonth(monthKey)
            if (freshRecord.rowCount == 0) continue

            val size = LoopVaultStorage.byteSize(applicationContext, freshRecord.localPath)
            if (size <= 0L) continue

            val reusableDriveFileId = freshRecord.driveCsvFileId?.takeIf {
                freshRecord.driveFolderId == deviceFolderId
            }
            val uploadRes = if (!reusableDriveFileId.isNullOrBlank()) {
                val bytes = LoopVaultStorage.readBytes(applicationContext, freshRecord.localPath)
                if (bytes == null || bytes.isEmpty()) {
                    kotlin.Result.failure(IllegalStateException("Local master Excel workbook unavailable."))
                } else {
                    container.driveClient.updateBytesMedia(
                        accessToken = accessToken,
                        fileId = reusableDriveFileId,
                        bytes = bytes,
                        mimeType = LoopVaultStorage.XLSX_MIME_TYPE
                    )
                }
            } else {
                container.driveClient.uploadStreamMultipart(
                    accessToken = accessToken,
                    folderId = deviceFolderId,
                    displayName = LoopVaultStorage.displayName(applicationContext, freshRecord.localPath),
                    contentLength = size,
                    mimeType = LoopVaultStorage.XLSX_MIME_TYPE,
                    description = "LoopVault monthly master Excel workbook · $deviceLabel · $monthKey (${freshRecord.rowCount} rows)",
                    openStream = { LoopVaultStorage.openInputStream(applicationContext, freshRecord.localPath) },
                    onProgress = {}
                )
            }

            uploadRes.onSuccess { driveFileId ->
                syncedMonths.add(monthKey)
                container.repository.upsertDailyCsvRecord(
                    freshRecord.copy(
                        driveFolderId = deviceFolderId,
                        driveCsvFileId = driveFileId,
                        uploadStatus = UploadStatus.SYNCED.name,
                        lastUploadedMs = System.currentTimeMillis(),
                        lastError = null
                    )
                )
                container.repository.markActivityMonthSynced(monthKey, UploadStatus.SYNCED)
                legacyDailyRecords
                    .filter { DailyCsvExporter.monthKeyOf(it.dateKey) == monthKey }
                    .forEach { legacy ->
                        container.repository.upsertDailyCsvRecord(
                            legacy.copy(
                                driveFolderId = deviceFolderId,
                                driveCsvFileId = driveFileId,
                                uploadStatus = UploadStatus.SYNCED.name,
                                lastUploadedMs = System.currentTimeMillis(),
                                lastError = null
                            )
                        )
                    }
            }.onFailure { err ->
                hadTransientFailure = true
                val msg = err.localizedMessage ?: "Master Excel upload failed."
                container.repository.upsertDailyCsvRecord(
                    freshRecord.copy(
                        driveFolderId = deviceFolderId,
                        uploadStatus = UploadStatus.FAILED.name,
                        lastError = msg
                    )
                )
            }
        }

        // 2. Compress (when beneficial), upload all pending video/audio segments, and delete local copies right after verified upload.
        val touchedDates = mutableSetOf<String>()
        for (segment in pendingSegments) {
            val originalSize = LoopVaultStorage.byteSize(applicationContext, segment.filePath)
            if (originalSize <= 0L) {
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
            val prepared = MediaCompressor.prepareForUpload(
                context = applicationContext,
                sourceLocation = segment.filePath,
                displayName = fileName,
                mimeType = segment.mimeType
            )
            try {
                val uploadSize = prepared.sizeBytes
                val desc = "LoopVault clip #${segment.id} · $deviceLabel · ${segment.lensLabel} · Peak ${"%.1f".format(Locale.US, segment.peakDb)} dB · ${prepared.summaryLabel()}"
                val uploadRes = container.driveClient.uploadStreamMultipartVerified(
                    accessToken = accessToken,
                    folderId = targetFolderId,
                    displayName = prepared.uploadDisplayName,
                    contentLength = uploadSize,
                    mimeType = prepared.uploadMimeType,
                    description = desc,
                    openStream = {
                        if (prepared.tempFile != null) {
                            prepared.tempFile.inputStream()
                        } else {
                            LoopVaultStorage.openInputStream(applicationContext, segment.filePath)
                        }
                    },
                    onProgress = { pct ->
                        kotlinx.coroutines.runBlocking {
                            container.repository.updateUploadState(segment.id, UploadStatus.UPLOADING, pct, null)
                        }
                    }
                )

                uploadRes.onSuccess { receipt ->
                    val verified = container.driveClient.verifyRemoteFileSize(
                        accessToken = accessToken,
                        fileId = receipt.fileId,
                        expectedBytes = uploadSize,
                        knownRemoteSize = receipt.sizeBytes
                    ).getOrDefault(false)
                    val pathLabel = if (settings.dailyDriveFolders) {
                        "$driveDisplayRoot/$dateKey"
                    } else {
                        driveDisplayRoot
                    }
                    if (verified) {
                        container.repository.markSegmentSynced(segment.id, receipt.fileId)
                        touchedDates.add(dateKey)
                        container.repository.logEvent(
                            type = EventType.DRIVE_UPLOADED,
                            title = "Uploaded & verified on Drive",
                            detail = "${prepared.uploadDisplayName} (${prepared.summaryLabel()}) synced to $pathLabel.",
                            sessionId = segment.sessionId,
                            segmentId = segment.id
                        )
                        if (settings.autoPruneAfterUpload) {
                            container.repository.pruneLocalCopyAfterSync(segment)
                        }
                    } else {
                        hadTransientFailure = true
                        container.repository.updateUploadState(
                            segment.id,
                            UploadStatus.FAILED,
                            0,
                            "Drive size mismatch — local file kept safely."
                        )
                        container.repository.logEvent(
                            type = EventType.DRIVE_FAILED,
                            title = "Drive size verification failed",
                            detail = "${prepared.uploadDisplayName} kept locally because Drive did not confirm $uploadSize bytes.",
                            sessionId = segment.sessionId,
                            segmentId = segment.id
                        )
                    }
                }.onFailure { err ->
                    hadTransientFailure = true
                    val msg = err.localizedMessage ?: "Upload failed."
                    container.repository.updateUploadState(segment.id, UploadStatus.FAILED, 0, msg)
                    container.repository.logEvent(
                        type = EventType.DRIVE_FAILED,
                        title = "Drive upload failed",
                        detail = "${prepared.uploadDisplayName}: $msg",
                        sessionId = segment.sessionId,
                        segmentId = segment.id
                    )
                }
            } finally {
                prepared.cleanup()
            }
        }

        // 2b. Compress (when beneficial) and upload call recording files inside dated YYYY-MM-DD/call_recordings/ folders.
        for (callRec in pendingCallRecordings) {
            val originalSize = LoopVaultStorage.byteSize(applicationContext, callRec.filePath)
            if (originalSize <= 0L) {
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
            val prepared = MediaCompressor.prepareForUpload(
                context = applicationContext,
                sourceLocation = callRec.filePath,
                displayName = fileName,
                mimeType = mime
            )
            try {
                val uploadSize = prepared.sizeBytes
                val uploadRes = container.driveClient.uploadStreamMultipartVerified(
                    accessToken = accessToken,
                    folderId = callFolderId,
                    displayName = prepared.uploadDisplayName,
                    contentLength = uploadSize,
                    mimeType = prepared.uploadMimeType,
                    description = "Call recording (${callRec.contactName.ifBlank { callRec.phoneNumber.ifBlank { callRec.dateKey } }}) · ${prepared.summaryLabel()}",
                    openStream = {
                        if (prepared.tempFile != null) {
                            prepared.tempFile.inputStream()
                        } else {
                            LoopVaultStorage.openInputStream(applicationContext, callRec.filePath)
                        }
                    },
                    onProgress = {}
                )
                uploadRes.onSuccess { receipt ->
                    val verified = container.driveClient.verifyRemoteFileSize(
                        accessToken = accessToken,
                        fileId = receipt.fileId,
                        expectedBytes = uploadSize,
                        knownRemoteSize = receipt.sizeBytes
                    ).getOrDefault(false)
                    if (verified) {
                        container.repository.markCallRecordingSynced(callRec.id, receipt.fileId)
                        touchedDates.add(callRec.dateKey)
                        if (settings.autoPruneAfterUpload) {
                            container.repository.pruneCallRecordingAfterSync(callRec)
                        }
                    } else {
                        hadTransientFailure = true
                        container.repository.updateCallRecordingUploadState(
                            callRec.id,
                            UploadStatus.FAILED,
                            "Drive size mismatch — local file kept safely."
                        )
                    }
                }.onFailure { err ->
                    hadTransientFailure = true
                    container.repository.updateCallRecordingUploadState(callRec.id, UploadStatus.FAILED, err.localizedMessage ?: "Upload failed.")
                }
            } finally {
                prepared.cleanup()
            }
        }

        // 3. Refresh monthly master Excel workbook for any month that received new Drive links.
        val touchedMonths = touchedDates.map { DailyCsvExporter.monthKeyOf(it) }.toSet()
        if (settings.autoExportDailyCsv && touchedMonths.isNotEmpty()) {
            for (monthKey in touchedMonths) {
                val updatedCsv = container.csvExporter.exportMonth(monthKey)
                val size = LoopVaultStorage.byteSize(applicationContext, updatedCsv.localPath)
                if (size <= 0L || updatedCsv.rowCount == 0) continue
                val existingCsvDriveId = updatedCsv.driveCsvFileId?.takeIf {
                    updatedCsv.driveFolderId == deviceFolderId
                }
                val refreshRes = if (!existingCsvDriveId.isNullOrBlank()) {
                    val bytes = LoopVaultStorage.readBytes(applicationContext, updatedCsv.localPath)
                    if (bytes == null || bytes.isEmpty()) {
                        kotlin.Result.failure(IllegalStateException("Local master Excel workbook unavailable."))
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
                        folderId = deviceFolderId,
                        displayName = LoopVaultStorage.displayName(applicationContext, updatedCsv.localPath),
                        contentLength = size,
                        mimeType = LoopVaultStorage.XLSX_MIME_TYPE,
                        description = "LoopVault monthly master Excel workbook · $deviceLabel · $monthKey (${updatedCsv.rowCount} rows)",
                        openStream = { LoopVaultStorage.openInputStream(applicationContext, updatedCsv.localPath) },
                        onProgress = {}
                    )
                }
                refreshRes.onSuccess { driveFileId ->
                    syncedMonths.add(monthKey)
                    container.repository.upsertDailyCsvRecord(
                        updatedCsv.copy(
                            driveFolderId = deviceFolderId,
                            driveCsvFileId = driveFileId,
                            uploadStatus = UploadStatus.SYNCED.name,
                            lastUploadedMs = System.currentTimeMillis(),
                            lastError = null
                        )
                    )
                }
            }
        }

        // 4. Delete completed past-month local master Excel files after verified Drive sync when auto-delete is ON.
        // Never delete the active month's workbook while new daily rows are still appending.
        if (settings.autoPruneAfterUpload && syncedMonths.isNotEmpty()) {
            for (monthKey in syncedMonths) {
                if (monthKey.length != 7 || monthKey >= currentMonthKey) continue
                val (monthStart, monthEnd) = DailyCsvExporter.monthBoundsMillis(monthKey)
                val remaining = container.repository.countPendingSegmentsBetween(monthStart, monthEnd) +
                    container.repository.countPendingCallRecordingsForMonth(monthKey)
                if (remaining == 0) {
                    val rec = container.repository.getDailyCsvRecord(monthKey) ?: continue
                    val localExcelSize = LoopVaultStorage.byteSize(applicationContext, rec.localPath)
                    val remoteFileId = rec.driveCsvFileId
                    if (rec.uploadStatus == UploadStatus.SYNCED.name && !remoteFileId.isNullOrBlank() && localExcelSize > 0L) {
                        val verified = container.driveClient.verifyRemoteFileSize(
                            accessToken = accessToken,
                            fileId = remoteFileId,
                            expectedBytes = localExcelSize
                        ).getOrDefault(false)
                        if (verified) {
                            LoopVaultStorage.delete(applicationContext, rec.localPath)
                            container.repository.upsertDailyCsvRecord(rec.copy(byteSize = 0L))
                        }
                    }
                }
            }
        }

        return if (hadTransientFailure) Result.retry() else Result.success()
    }
}
