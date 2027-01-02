package com.example.ui.logs

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.activity.ActivityClassifier
import com.example.data.db.MediaSegment
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import com.example.ui.components.SlateCard
import com.example.ui.components.StatusBadge
import com.example.ui.util.Formatters

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(
    viewModel: LogsViewModel,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val todayKey = remember { ActivityClassifier.dateKeyOf(System.currentTimeMillis()) }

    var selectedSegment by remember { mutableStateOf<MediaSegment?>(null) }
    var segmentPendingDelete by remember { mutableStateOf<MediaSegment?>(null) }

    val importCallLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importCallRecording(uri)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshCollectorStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { msg -> onShowMessage(msg) }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = "Logs",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "${uiState.clipCountForDay} clips · ${uiState.locationCountForDay} loc · ${uiState.callRecordingCountForDay} call rec · ${Formatters.bytesLabel(uiState.totalLocalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = { viewModel.syncLogsAndDriveNow() },
                        enabled = !uiState.isSyncing,
                        modifier = Modifier.testTag("sync_all_logs_button")
                    ) {
                        if (uiState.isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.Sync,
                                contentDescription = "Sync device logs and Drive uploads",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Date Stepper & Daily CSV Export Card
            item {
                SlateCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        IconButton(
                            onClick = { viewModel.stepDate(-1) },
                            modifier = Modifier.testTag("logs_prev_day_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Previous day"
                            )
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = if (uiState.selectedDateKey == todayKey) "Today · ${uiState.selectedDateKey}" else uiState.selectedDateKey,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Local: ${LoopVaultStorage.dateFolderLabel(uiState.selectedDateKey, context)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { viewModel.stepDate(1) },
                            enabled = uiState.selectedDateKey < todayKey,
                            modifier = Modifier.testTag("logs_next_day_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                contentDescription = "Next day"
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    val csv = uiState.dailyCsv
                    val (badgeText, badgeIcon, badgeTint, badgeBg) = when (csv?.uploadStatus) {
                        UploadStatus.SYNCED.name -> LogsQuad(
                            "Excel Synced",
                            Icons.Outlined.CloudDone,
                            MaterialTheme.colorScheme.tertiary,
                            MaterialTheme.colorScheme.tertiaryContainer
                        )
                        UploadStatus.QUEUED.name -> LogsQuad(
                            "Queued",
                            Icons.Outlined.CloudQueue,
                            MaterialTheme.colorScheme.secondary,
                            MaterialTheme.colorScheme.secondaryContainer
                        )
                        UploadStatus.FAILED.name -> LogsQuad(
                            "Upload Error",
                            Icons.Outlined.CloudOff,
                            MaterialTheme.colorScheme.error,
                            MaterialTheme.colorScheme.errorContainer
                        )
                        else -> LogsQuad(
                            "Local Excel",
                            Icons.Outlined.Download,
                            MaterialTheme.colorScheme.onSurfaceVariant,
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        )
                    }

                    val totalWorkbookRows = csv?.rowCount ?: (
                        uiState.clipCountForDay +
                            uiState.activityCountForDay +
                            uiState.locationCountForDay +
                            uiState.callRecordingCountForDay
                        )
                    val monthLabel = uiState.selectedDateKey.take(7)
                    val sheetCountText = if (uiState.settings.oldCallsExported) {
                        "5 sheets"
                    } else {
                        "4 sheets"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$monthLabel Master · $totalWorkbookRows rows · $sheetCountText · ${
                                if (csv != null && csv.byteSize > 0L) Formatters.bytesLabel(csv.byteSize) else ".xlsx"
                            }",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        StatusBadge(label = badgeText, tint = badgeTint, container = badgeBg, icon = badgeIcon)
                    }

                    if (!csv?.lastError.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = csv?.lastError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val path = csv?.localPath
                                if (path.isNullOrBlank() || !LoopVaultStorage.exists(context, path)) {
                                    viewModel.exportCsvNow()
                                    onShowMessage("Preparing monthly master Excel workbook — tap Share again in a moment.")
                                } else {
                                    val uri = LoopVaultStorage.toShareUri(context, path)
                                    if (uri == null) {
                                        onShowMessage("Unable to share Excel file.")
                                    } else {
                                        try {
                                            val share = Intent(Intent.ACTION_SEND).apply {
                                                type = LoopVaultStorage.XLSX_MIME_TYPE
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(share, "Share master Excel (.xlsx)"))
                                        } catch (e: Exception) {
                                            onShowMessage(e.localizedMessage ?: "Unable to share Excel file.")
                                        }
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("share_csv_button")
                        ) {
                            Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Share .xlsx")
                        }
                        Button(
                            onClick = { viewModel.uploadDailyFolderNow() },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("upload_daily_csv_button")
                        ) {
                            Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Upload")
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { importCallLauncher.launch(arrayOf("audio/*")) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("import_call_recording_button")
                    ) {
                        Icon(Icons.Outlined.PhoneInTalk, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Import Call Recording into Date Folder")
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            if (!uiState.collectorStatus.callLogPermissionGranted) {
                                onShowMessage("Grant Device Call Log permission in Settings first.")
                            } else {
                                viewModel.exportOldCallsOneTime()
                            }
                        },
                        enabled = !uiState.isSyncing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("export_old_calls_button")
                    ) {
                        Icon(Icons.Outlined.ReceiptLong, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            if (uiState.settings.oldCallsExported) {
                                "Refresh 'Old Call Details' Sheet"
                            } else {
                                "Export Old Call Data (One-Time Sheet)"
                            }
                        )
                    }
                }
            }

            // Unified Filter Chips
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LogsFilter.entries.forEach { filter ->
                        val count = uiState.filterCounts[filter] ?: 0
                        FilterChip(
                            selected = uiState.selectedFilter == filter,
                            onClick = { viewModel.selectFilter(filter) },
                            label = { Text("${filter.label} ($count)") },
                            modifier = Modifier.testTag("logs_filter_${filter.name.lowercase()}")
                        )
                    }
                }
            }

            // Unified Chronological Timeline (Clips + Activity Rows)
            if (uiState.items.isEmpty()) {
                item {
                    SlateCard(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ReceiptLong,
                                contentDescription = "No logs yet",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.size(34.dp)
                            )
                            Text(
                                text = "No ${uiState.selectedFilter.label.lowercase()} logs for ${uiState.selectedDateKey}",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Start recording on Console, manage access in Settings, or tap Sync to refresh calls and app usage.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(uiState.items, key = { it.stableKey }) { item ->
                    when (item) {
                        is LogsTimelineItem.ClipItem -> SegmentTimelineCard(
                            segment = item.segment,
                            onOpen = { selectedSegment = item.segment }
                        )
                        is LogsTimelineItem.ActivityItem -> ActivityTimelineCard(
                            entry = item.entry,
                            onDelete = { viewModel.deleteEntry(item.entry) }
                        )
                        is LogsTimelineItem.LocationItem -> LocationTimelineCard(
                            entry = item.entry,
                            onDelete = { viewModel.deleteLocation(item.entry) }
                        )
                        is LogsTimelineItem.CallRecordingItem -> CallRecordingTimelineCard(
                            entry = item.entry,
                            onDelete = { viewModel.deleteCallRecording(item.entry) }
                        )
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }

    val activeDetail = selectedSegment
    if (activeDetail != null) {
        ModalBottomSheet(
            onDismissRequest = { selectedSegment = null },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            SegmentDetailContent(
                segment = activeDetail,
                onUploadNow = { viewModel.queueSegmentUpload(activeDetail) },
                onShare = {
                    if (!LoopVaultStorage.exists(context, activeDetail.filePath)) {
                        onShowMessage("Local file was deleted after Google Drive sync.")
                    } else {
                        val uri = LoopVaultStorage.toShareUri(context, activeDetail.filePath)
                        if (uri == null) {
                            onShowMessage("Unable to share file.")
                        } else {
                            try {
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = activeDetail.mimeType
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(shareIntent, "Share recording"))
                            } catch (e: Exception) {
                                onShowMessage(e.localizedMessage ?: "Unable to share file.")
                            }
                        }
                    }
                },
                onDelete = {
                    selectedSegment = null
                    segmentPendingDelete = activeDetail
                }
            )
        }
    }

    val deleteTarget = segmentPendingDelete
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { segmentPendingDelete = null },
            title = { Text("Delete local clip?") },
            text = {
                Text(
                    if (deleteTarget.uploadStatus == UploadStatus.SYNCED.name) {
                        "This removes the local copy on your phone. Your Google Drive backup stays intact."
                    } else {
                        "This clip has not finished syncing to Google Drive. Deleting it removes it permanently."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteSegment(deleteTarget)
                        segmentPendingDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("confirm_delete_segment_button")
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { segmentPendingDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
