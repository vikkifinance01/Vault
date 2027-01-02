package com.example.ui.logs

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.activity.ActivityClassifier
import com.example.activity.ActivityCollectorManager
import com.example.activity.LocationSnapshotCollector
import com.example.data.db.ActivityLogEntry
import com.example.data.db.CallRecordingEntry
import com.example.data.db.DailyCsvRecord
import com.example.data.db.LocationLogEntry
import com.example.data.db.MediaSegment
import com.example.data.model.ActivityCategory
import com.example.data.model.ActivityCollectorStatus
import com.example.data.model.RecorderSettings
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import com.example.di.AppContainer
import com.example.drive.DriveSyncScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed interface LogsTimelineItem {
    val stableKey: String
    val timestampMs: Long

    data class ClipItem(val segment: MediaSegment) : LogsTimelineItem {
        override val stableKey: String = "clip_${segment.id}"
        override val timestampMs: Long = segment.startTimeMs
    }

    data class ActivityItem(val entry: ActivityLogEntry) : LogsTimelineItem {
        override val stableKey: String = "activity_${entry.id}"
        override val timestampMs: Long = entry.timestampMs
    }

    data class LocationItem(val entry: LocationLogEntry) : LogsTimelineItem {
        override val stableKey: String = "loc_${entry.id}"
        override val timestampMs: Long = entry.timestampMs
    }

    data class CallRecordingItem(val entry: CallRecordingEntry) : LogsTimelineItem {
        override val stableKey: String = "call_rec_${entry.id}"
        override val timestampMs: Long = entry.startTimeMs
    }
}

enum class LogsFilter(val label: String) {
    ALL("All"),
    CLIPS("Clips"),
    CALLS("Calls"),
    CALL_RECORDINGS("Call Audio"),
    LOCATIONS("Locations"),
    PAYMENTS("Payments"),
    MESSAGES("Messages"),
    APP_USAGE("Apps"),
    CONNECTIVITY("Network")
}

data class LogsUiState(
    val selectedDateKey: String = ActivityClassifier.dateKeyOf(System.currentTimeMillis()),
    val selectedFilter: LogsFilter = LogsFilter.ALL,
    val items: List<LogsTimelineItem> = emptyList(),
    val allItemsForDay: List<LogsTimelineItem> = emptyList(),
    val filterCounts: Map<LogsFilter, Int> = emptyMap(),
    val clipCountForDay: Int = 0,
    val activityCountForDay: Int = 0,
    val locationCountForDay: Int = 0,
    val callRecordingCountForDay: Int = 0,
    val totalLocalBytes: Long = 0L,
    val dailyCsv: DailyCsvRecord? = null,
    val collectorStatus: ActivityCollectorStatus = ActivityCollectorStatus(),
    val settings: RecorderSettings = RecorderSettings(),
    val isSyncing: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
class LogsViewModel(
    private val appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val _selectedDateKey = MutableStateFlow(ActivityClassifier.dateKeyOf(System.currentTimeMillis()))
    private val _selectedFilter = MutableStateFlow(LogsFilter.ALL)
    private val _collectorStatus = MutableStateFlow(ActivityCollectorManager.checkCollectorStatus(appContext))
    private val _isSyncing = MutableStateFlow(false)
    private val _snackbarEvents = MutableSharedFlow<String>()
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    init {
        viewModelScope.launch {
            container.repository.purgeSelfActivitySpam(appContext.packageName)
        }
    }

    private val entriesForDateFlow = _selectedDateKey.flatMapLatest { dateKey ->
        container.repository.observeActivitiesByDate(dateKey)
    }

    private val locationsForDateFlow = _selectedDateKey.flatMapLatest { dateKey ->
        container.repository.observeLocationsByDate(dateKey)
    }

    private val callRecordingsForDateFlow = _selectedDateKey.flatMapLatest { dateKey ->
        container.repository.observeCallRecordingsByDate(dateKey)
    }

    private val csvForDateFlow = _selectedDateKey.flatMapLatest { dateKey ->
        container.repository.observeDailyCsvByDate(dateKey.take(7))
    }

    private data class MetaState(
        val dateKey: String,
        val filter: LogsFilter,
        val collectorStatus: ActivityCollectorStatus,
        val isSyncing: Boolean
    )

    private data class RecordsBundle(
        val segments: List<MediaSegment>,
        val activities: List<ActivityLogEntry>,
        val locations: List<LocationLogEntry>,
        val callRecordings: List<CallRecordingEntry>
    )

    private data class StorageBundle(
        val csv: DailyCsvRecord?,
        val totalLocalBytes: Long,
        val settings: RecorderSettings
    )

    val uiState: StateFlow<LogsUiState> = combine(
        combine(_selectedDateKey, _selectedFilter, _collectorStatus, _isSyncing) { date, filter, status, syncing ->
            MetaState(date, filter, status, syncing)
        },
        combine(
            container.repository.segmentsFlow,
            entriesForDateFlow,
            locationsForDateFlow,
            callRecordingsForDateFlow
        ) { segments, activities, locations, callRecs ->
            RecordsBundle(segments, activities, locations, callRecs)
        },
        combine(
            csvForDateFlow,
            container.repository.totalLocalBytesFlow,
            container.settingsRepository.settingsFlow
        ) { csv, bytes, settings ->
            StorageBundle(csv, bytes, settings)
        }
    ) { meta, rec, storage ->
        val (dayStart, dayEnd) = dayBoundsMillis(meta.dateKey)
        val daySegments = rec.segments.filter { it.startTimeMs in dayStart..dayEnd }
        val visibleActivities = rec.activities.filter { it.category != ActivityCategory.RECORDER.name }

        val merged = buildList(
            daySegments.size + visibleActivities.size + rec.locations.size + rec.callRecordings.size
        ) {
            daySegments.forEach { add(LogsTimelineItem.ClipItem(it)) }
            visibleActivities.forEach { add(LogsTimelineItem.ActivityItem(it)) }
            rec.locations.forEach { add(LogsTimelineItem.LocationItem(it)) }
            rec.callRecordings.forEach { add(LogsTimelineItem.CallRecordingItem(it)) }
        }.sortedByDescending { it.timestampMs }

        val counts = LogsFilter.entries.associateWith { filter ->
            merged.count { matchesFilter(it, filter) }
        }
        val filtered = merged.filter { matchesFilter(it, meta.filter) }

        LogsUiState(
            selectedDateKey = meta.dateKey,
            selectedFilter = meta.filter,
            items = filtered,
            allItemsForDay = merged,
            filterCounts = counts,
            clipCountForDay = daySegments.size,
            activityCountForDay = visibleActivities.size,
            locationCountForDay = rec.locations.size,
            callRecordingCountForDay = rec.callRecordings.size,
            totalLocalBytes = storage.totalLocalBytes,
            dailyCsv = storage.csv,
            collectorStatus = meta.collectorStatus,
            settings = storage.settings,
            isSyncing = meta.isSyncing
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LogsUiState(collectorStatus = _collectorStatus.value)
    )

    private fun matchesFilter(item: LogsTimelineItem, filter: LogsFilter): Boolean = when (filter) {
        LogsFilter.ALL -> true
        LogsFilter.CLIPS -> item is LogsTimelineItem.ClipItem
        LogsFilter.CALLS -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.CALL.name
        LogsFilter.CALL_RECORDINGS -> item is LogsTimelineItem.CallRecordingItem
        LogsFilter.LOCATIONS -> item is LogsTimelineItem.LocationItem
        LogsFilter.PAYMENTS -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.PAYMENT.name
        LogsFilter.MESSAGES -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.MESSAGE.name
        LogsFilter.APP_USAGE -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.APP_USAGE.name
        LogsFilter.CONNECTIVITY -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.CONNECTIVITY.name
    }

    fun refreshCollectorStatus() {
        _collectorStatus.value = ActivityCollectorManager.checkCollectorStatus(appContext)
    }

    fun selectFilter(filter: LogsFilter) {
        _selectedFilter.value = filter
    }

    fun stepDate(daysDelta: Int) {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        try {
            cal.time = sdf.parse(_selectedDateKey.value) ?: Date()
        } catch (_: Exception) {
            cal.time = Date()
        }
        cal.add(Calendar.DAY_OF_YEAR, daysDelta)
        val today = ActivityClassifier.dateKeyOf(System.currentTimeMillis())
        val next = sdf.format(cal.time)
        if (next <= today) {
            _selectedDateKey.value = next
        }
    }

    fun syncLogsAndDriveNow() {
        viewModelScope.launch {
            _isSyncing.value = true
            refreshCollectorStatus()
            val settings = container.settingsRepository.getCurrent()
            val dateKey = _selectedDateKey.value
            val (dayStart, dayEnd) = dayBoundsMillis(dateKey)

            var addedCalls = 0
            var addedUsage = 0
            var capturedLocation = false
            if (settings.logCallsEnabled) {
                addedCalls = ActivityCollectorManager.syncCallLogs(
                    context = appContext,
                    repository = container.repository,
                    sinceMs = dayStart - 6L * 24 * 60 * 60 * 1000L
                )
            }
            if (settings.logAppUsageEnabled) {
                addedUsage = ActivityCollectorManager.syncUsageStatsForDate(
                    context = appContext,
                    repository = container.repository,
                    dateKey = dateKey,
                    dayStartMs = dayStart,
                    dayEndMs = dayEnd
                )
            }
            if (settings.logLocationEnabled && LocationSnapshotCollector.hasLocationPermission(appContext)) {
                LocationSnapshotCollector.captureSnapshot(appContext, "Manual sync")?.let { loc ->
                    container.repository.insertLocationLog(loc)
                    capturedLocation = true
                }
            }

            val exported = container.csvExporter.exportDate(dateKey)
            val driveReady = !settings.driveAccountEmail.isNullOrBlank()
            if (driveReady) {
                DriveSyncScheduler.enqueueImmediateOrConstrained(
                    context = appContext,
                    settings = settings,
                    ignoreWifiConstraint = true
                )
            }
            _isSyncing.value = false
            _snackbarEvents.emit(
                buildString {
                    append("Synced $addedCalls call(s), $addedUsage app(s)")
                    if (capturedLocation) append(", 1 location")
                    append(". Master Excel updated (${exported.rowCount} rows in ${exported.dateKey}).")
                    if (driveReady) append(" Drive sync triggered.")
                }
            )
        }
    }

    fun importCallRecording(sourceUri: Uri) {
        viewModelScope.launch {
            _isSyncing.value = true
            val dateKey = _selectedDateKey.value
            val copied = withContext(Dispatchers.IO) {
                LoopVaultStorage.copyUriToCallRecordingFolder(appContext, dateKey, sourceUri)
            }
            if (copied == null) {
                _isSyncing.value = false
                _snackbarEvents.emit("Could not copy call recording into date folder.")
                return@launch
            }
            val (durationMs, sizeBytes) = withContext(Dispatchers.IO) {
                val retriever = MediaMetadataRetriever()
                val dur = try {
                    retriever.setDataSource(appContext, Uri.parse(copied.location))
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } catch (_: Exception) {
                    0L
                } finally {
                    try {
                        retriever.release()
                    } catch (_: Exception) {
                    }
                }
                dur to LoopVaultStorage.byteSize(appContext, copied.location)
            }
            val now = System.currentTimeMillis()
            val entry = CallRecordingEntry(
                uniqueKey = "callrec_${dateKey}_${copied.displayName}",
                dateKey = dateKey,
                startTimeMs = now,
                endTimeMs = if (durationMs > 0L) now + durationMs else null,
                durationMs = durationMs,
                contactName = copied.displayName.substringBeforeLast('.'),
                captureSource = "DIALER_IMPORT",
                filePath = copied.location,
                byteSize = sizeBytes,
                uploadStatus = UploadStatus.QUEUED.name,
                note = "Imported into ${LoopVaultStorage.callRecordingsFolderLabel(dateKey, appContext)}"
            )
            container.repository.insertCallRecording(entry)
            container.csvExporter.exportDate(dateKey)
            val settings = container.settingsRepository.getCurrent()
            if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                DriveSyncScheduler.enqueueImmediateOrConstrained(appContext, settings)
            }
            _isSyncing.value = false
            _snackbarEvents.emit("Saved ${copied.displayName} into $dateKey/call_recordings & Call Records sheet.")
        }
    }

    fun exportOldCallsOneTime() {
        viewModelScope.launch {
            _isSyncing.value = true
            refreshCollectorStatus()
            val settings = container.settingsRepository.getCurrent()
            val dateKey = _selectedDateKey.value
            val (todayStart, _) = dayBoundsMillis(ActivityClassifier.dateKeyOf(System.currentTimeMillis()))
            val cutoffMs = if (settings.installTimestampMs > 0L && settings.installTimestampMs < todayStart) {
                settings.installTimestampMs
            } else {
                todayStart
            }
            val importedCount = ActivityCollectorManager.syncAllHistoricalCallLogs(
                context = appContext,
                repository = container.repository,
                beforeMs = cutoffMs
            )
            container.settingsRepository.markOldCallsExported()
            val exported = container.csvExporter.exportDate(dateKey)
            if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                DriveSyncScheduler.enqueueImmediateOrConstrained(appContext, settings)
            }
            _isSyncing.value = false
            _snackbarEvents.emit(
                "Exported $importedCount old call record(s) into the 'Old Call Details' Excel sheet (${exported.rowCount} total rows)."
            )
        }
    }

    fun exportCsvNow() {
        viewModelScope.launch {
            _isSyncing.value = true
            val record = container.csvExporter.exportDate(_selectedDateKey.value)
            _isSyncing.value = false
            val fileName = LoopVaultStorage.displayName(appContext, record.localPath)
            _snackbarEvents.emit("Saved ${record.rowCount} rows to $fileName")
        }
    }

    fun uploadDailyFolderNow() {
        viewModelScope.launch {
            val settings = container.settingsRepository.getCurrent()
            if (settings.driveAccountEmail.isNullOrBlank()) {
                _snackbarEvents.emit("Connect Google Drive in Settings first.")
                return@launch
            }
            val dateKey = _selectedDateKey.value
            val record = container.csvExporter.exportDate(dateKey)
            if (record.rowCount > 0) {
                container.repository.upsertDailyCsvRecord(
                    record.copy(uploadStatus = UploadStatus.QUEUED.name, lastError = null)
                )
            }
            DriveSyncScheduler.enqueueImmediateOrConstrained(
                context = appContext,
                settings = settings,
                ignoreWifiConstraint = true
            )
            _snackbarEvents.emit(
                if (record.rowCount > 0) {
                    "Queued ${record.dateKey} master Excel, call audio & clips for Google Drive."
                } else {
                    "Triggered Google Drive upload for pending files."
                }
            )
        }
    }

    fun queueSegmentUpload(segment: MediaSegment) {
        viewModelScope.launch {
            val settings = container.settingsRepository.getCurrent()
            if (settings.driveAccountEmail.isNullOrBlank()) {
                _snackbarEvents.emit("Connect Google Drive in Settings first.")
                return@launch
            }
            container.repository.updateUploadState(segment.id, UploadStatus.QUEUED, 0, null)
            DriveSyncScheduler.enqueueImmediateOrConstrained(
                context = appContext,
                settings = settings,
                ignoreWifiConstraint = true
            )
            _snackbarEvents.emit("Queued clip for immediate Google Drive upload.")
        }
    }

    fun deleteSegment(segment: MediaSegment) {
        viewModelScope.launch {
            container.repository.deleteSegment(segment)
            _snackbarEvents.emit("Clip removed from local storage.")
        }
    }

    fun deleteEntry(entry: ActivityLogEntry) {
        viewModelScope.launch {
            container.repository.deleteActivityLog(entry.id)
            if (container.settingsRepository.getCurrent().autoExportDailyCsv) {
                container.csvExporter.exportDate(entry.dateKey)
            }
        }
    }

    fun deleteLocation(entry: LocationLogEntry) {
        viewModelScope.launch {
            container.repository.deleteLocationLog(entry.id)
            if (container.settingsRepository.getCurrent().autoExportDailyCsv) {
                container.csvExporter.exportDate(entry.dateKey)
            }
        }
    }

    fun deleteCallRecording(entry: CallRecordingEntry) {
        viewModelScope.launch {
            container.repository.deleteCallRecording(entry)
            if (container.settingsRepository.getCurrent().autoExportDailyCsv) {
                container.csvExporter.exportDate(entry.dateKey)
            }
        }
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
