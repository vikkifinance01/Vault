package com.example.ui.logs

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.activity.ActivityClassifier
import com.example.activity.ActivityCollectorManager
import com.example.data.db.ActivityLogEntry
import com.example.data.db.DailyCsvRecord
import com.example.data.db.MediaSegment
import com.example.data.model.ActivityCategory
import com.example.data.model.ActivityCollectorStatus
import com.example.data.model.RecorderSettings
import com.example.data.model.UploadStatus
import com.example.di.AppContainer
import com.example.drive.DriveSyncScheduler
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
}

enum class LogsFilter(val label: String) {
    ALL("All"),
    CLIPS("Clips"),
    PAYMENTS("Payments"),
    CALLS("Calls"),
    MESSAGES("Messages"),
    APP_USAGE("Apps"),
    RECORDER("Recorder")
}

data class LogsUiState(
    val selectedDateKey: String = ActivityClassifier.dateKeyOf(System.currentTimeMillis()),
    val selectedFilter: LogsFilter = LogsFilter.ALL,
    val items: List<LogsTimelineItem> = emptyList(),
    val allItemsForDay: List<LogsTimelineItem> = emptyList(),
    val filterCounts: Map<LogsFilter, Int> = emptyMap(),
    val clipCountForDay: Int = 0,
    val activityCountForDay: Int = 0,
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

    private val entriesForDateFlow = _selectedDateKey.flatMapLatest { dateKey ->
        container.repository.observeActivitiesByDate(dateKey)
    }

    private val csvForDateFlow = _selectedDateKey.flatMapLatest { dateKey ->
        container.repository.observeDailyCsvByDate(dateKey)
    }

    private data class MetaState(
        val dateKey: String,
        val filter: LogsFilter,
        val collectorStatus: ActivityCollectorStatus,
        val isSyncing: Boolean
    )

    private data class DataBundle(
        val segments: List<MediaSegment>,
        val activities: List<ActivityLogEntry>,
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
            csvForDateFlow,
            container.repository.totalLocalBytesFlow,
            container.settingsRepository.settingsFlow
        ) { segments, activities, csv, bytes, settings ->
            DataBundle(segments, activities, csv, bytes, settings)
        }
    ) { meta, data ->
        val (dayStart, dayEnd) = dayBoundsMillis(meta.dateKey)
        val daySegments = data.segments.filter { it.startTimeMs in dayStart..dayEnd }
        val dayActivities = data.activities

        val merged = buildList(daySegments.size + dayActivities.size) {
            daySegments.forEach { add(LogsTimelineItem.ClipItem(it)) }
            dayActivities.forEach { add(LogsTimelineItem.ActivityItem(it)) }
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
            activityCountForDay = dayActivities.size,
            totalLocalBytes = data.totalLocalBytes,
            dailyCsv = data.csv,
            collectorStatus = meta.collectorStatus,
            settings = data.settings,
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
        LogsFilter.PAYMENTS -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.PAYMENT.name
        LogsFilter.CALLS -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.CALL.name
        LogsFilter.MESSAGES -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.MESSAGE.name
        LogsFilter.APP_USAGE -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.APP_USAGE.name
        LogsFilter.RECORDER -> item is LogsTimelineItem.ActivityItem && item.entry.category == ActivityCategory.RECORDER.name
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
                    append("Synced $addedCalls call(s), $addedUsage app(s). CSV ready (${exported.rowCount} rows).")
                    if (driveReady) append(" Drive sync triggered.")
                }
            )
        }
    }

    fun exportCsvNow() {
        viewModelScope.launch {
            _isSyncing.value = true
            val record = container.csvExporter.exportDate(_selectedDateKey.value)
            _isSyncing.value = false
            _snackbarEvents.emit("Saved ${record.rowCount} rows to loopvault_activity_${record.dateKey}.csv")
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
                    "Queued $dateKey CSV and pending clips for Google Drive."
                } else {
                    "Triggered Google Drive upload for pending clips."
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
