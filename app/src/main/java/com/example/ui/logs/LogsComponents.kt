package com.example.ui.logs

import android.media.MediaPlayer
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SignalCellularAlt
import androidx.compose.material.icons.outlined.SignalCellularOff
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.capture.LoopCaptureState
import com.example.data.db.ActivityLogEntry
import com.example.data.db.CallRecordingEntry
import com.example.data.db.LocationLogEntry
import com.example.data.db.MediaSegment
import com.example.data.model.ActivityCategory
import com.example.data.model.ActivityDirection
import com.example.data.model.UploadStatus
import com.example.data.storage.LoopVaultStorage
import com.example.ui.components.MatteProgressBar
import com.example.ui.components.SlateCard
import com.example.ui.components.StatusBadge
import com.example.ui.util.Formatters
import java.util.Locale

@Composable
internal fun CollectorRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    actionLabel: String,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f).padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(20.dp)
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (enabled) {
            StatusBadge(
                label = "Active",
                tint = MaterialTheme.colorScheme.tertiary,
                container = MaterialTheme.colorScheme.tertiaryContainer
            )
        } else {
            OutlinedButton(
                onClick = onClick,
                modifier = Modifier.testTag(testTag)
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
internal fun SegmentTimelineCard(
    segment: MediaSegment,
    onOpen: () -> Unit
) {
    val (statusLabel, statusIcon, statusTint, statusBg) = when (segment.uploadStatus) {
        UploadStatus.SYNCED.name -> LogsQuad(
            "Synced",
            Icons.Outlined.CloudDone,
            MaterialTheme.colorScheme.tertiary,
            MaterialTheme.colorScheme.tertiaryContainer
        )
        UploadStatus.UPLOADING.name -> LogsQuad(
            "${segment.uploadProgress}%",
            Icons.Outlined.CloudUpload,
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer
        )
        UploadStatus.QUEUED.name -> LogsQuad(
            "Queued",
            Icons.Outlined.CloudQueue,
            MaterialTheme.colorScheme.secondary,
            MaterialTheme.colorScheme.secondaryContainer
        )
        UploadStatus.FAILED.name -> LogsQuad(
            "Failed",
            Icons.Outlined.CloudOff,
            MaterialTheme.colorScheme.error,
            MaterialTheme.colorScheme.errorContainer
        )
        else -> LogsQuad(
            if (segment.isRecording) "Live" else "Local",
            if (segment.isRecording) Icons.Outlined.GraphicEq else Icons.Outlined.CloudQueue,
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.surfaceContainerHigh
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .testTag("segment_card_${segment.id}"),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = if (segment.mimeType.startsWith("audio")) Icons.Outlined.GraphicEq else Icons.Outlined.Videocam,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${if (segment.mimeType.startsWith("audio")) "Audio clip" else "Video clip"} · ${Formatters.shortTime(segment.startTimeMs)}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${segment.lensLabel} · ${Formatters.durationClock(segment.durationMs)} · ${
                            if (segment.localDeletedAfterSync) "Drive only" else Formatters.bytesLabel(segment.byteSize)
                        }",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusBadge(
                    label = "CLIP",
                    tint = MaterialTheme.colorScheme.primary,
                    container = MaterialTheme.colorScheme.primaryContainer
                )
                StatusBadge(label = statusLabel, tint = statusTint, container = statusBg, icon = statusIcon)
                if (segment.peakDb > 0.0) {
                    StatusBadge(
                        label = Formatters.dbLabel(segment.peakDb),
                        tint = MaterialTheme.colorScheme.secondary,
                        container = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                    )
                }
            }

            if (segment.uploadStatus == UploadStatus.UPLOADING.name) {
                Spacer(modifier = Modifier.height(8.dp))
                MatteProgressBar(
                    fraction = segment.uploadProgress / 100f,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (!segment.lastError.isNullOrBlank() && segment.uploadStatus == UploadStatus.FAILED.name) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = segment.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun ActivityTimelineCard(
    entry: ActivityLogEntry,
    onDelete: () -> Unit
) {
    val (icon, tint, container) = when (entry.category) {
        ActivityCategory.PAYMENT.name -> Triple(
            Icons.Outlined.Payments,
            if (entry.direction == ActivityDirection.CREDIT.name) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary,
            if (entry.direction == ActivityDirection.CREDIT.name) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.secondaryContainer
        )
        ActivityCategory.CALL.name -> Triple(
            Icons.Outlined.Call,
            if (entry.direction == ActivityDirection.MISSED.name) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            if (entry.direction == ActivityDirection.MISSED.name) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
        )
        ActivityCategory.MESSAGE.name -> Triple(
            Icons.Outlined.Forum,
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer
        )
        ActivityCategory.CONNECTIVITY.name -> {
            val isOn = entry.direction.equals("ON", ignoreCase = true)
            val isWifi = entry.source.equals("Wi-Fi", ignoreCase = true)
            val netIcon = when {
                isWifi && isOn -> Icons.Outlined.Wifi
                isWifi -> Icons.Outlined.WifiOff
                isOn -> Icons.Outlined.SignalCellularAlt
                else -> Icons.Outlined.SignalCellularOff
            }
            Triple(
                netIcon,
                if (isOn) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                if (isOn) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.errorContainer
            )
        }
        ActivityCategory.RECORDER.name -> Triple(
            Icons.Outlined.GraphicEq,
            MaterialTheme.colorScheme.tertiary,
            MaterialTheme.colorScheme.tertiaryContainer
        )
        ActivityCategory.MANUAL.name -> Triple(
            Icons.Outlined.EditNote,
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer
        )
        else -> Triple(
            Icons.Outlined.Apps,
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.surfaceContainerHigh
        )
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
                    Column {
                        Text(
                            text = entry.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${entry.source} · ${Formatters.shortTime(entry.timestampMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_activity_${entry.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Remove activity row",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (entry.detail.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = entry.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusBadge(label = entry.category, tint = tint, container = container)
                if (entry.amount != null) {
                    val sign = if (entry.direction == ActivityDirection.CREDIT.name) "+" else "-"
                    val amtText = "$sign${entry.currency.orEmpty()} ${"%.2f".format(Locale.US, entry.amount)}"
                    StatusBadge(label = amtText, tint = tint, container = container)
                }
                if (entry.durationSec != null && entry.durationSec > 0L) {
                    StatusBadge(
                        label = "${entry.durationSec}s",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        container = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                }
            }
        }
    }
}

@Composable
internal fun SegmentDetailContent(
    segment: MediaSegment,
    onUploadNow: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val exists = remember(segment.filePath, segment.localDeletedAfterSync) {
        !segment.localDeletedAfterSync && LoopVaultStorage.exists(context, segment.filePath)
    }
    val playbackUri = remember(segment.filePath, exists) {
        if (exists) LoopVaultStorage.toPlaybackUri(context, segment.filePath) else null
    }
    var isAudioPlaying by remember { mutableStateOf(false) }
    var audioPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(segment.id, segment.filePath) {
        LoopCaptureState.setActivePlaybackLocation(segment.filePath)
        onDispose {
            LoopCaptureState.setActivePlaybackLocation(null)
            try {
                audioPlayer?.stop()
                audioPlayer?.release()
            } catch (_: Exception) {
            }
            audioPlayer = null
            isAudioPlaying = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Clip #${segment.id} · ${segment.lensLabel}",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = "${Formatters.dateTimeShort(segment.startTimeMs)} · ${segment.micLabel}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (playbackUri != null && segment.mimeType.startsWith("video") && !segment.isRecording) {
            AndroidView(
                factory = { ctx ->
                    VideoView(ctx).apply {
                        val controller = MediaController(ctx)
                        controller.setAnchorView(this)
                        setMediaController(controller)
                        tag = playbackUri.toString()
                        setVideoURI(playbackUri)
                        setOnPreparedListener { mp -> mp.isLooping = false }
                    }
                },
                update = { videoView ->
                    val targetUriString = playbackUri.toString()
                    if (videoView.tag as? String != targetUriString) {
                        videoView.stopPlayback()
                        videoView.tag = targetUriString
                        videoView.setVideoURI(playbackUri)
                    }
                },
                onRelease = { videoView ->
                    videoView.stopPlayback()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .clip(RoundedCornerShape(12.dp))
            )
        } else if (playbackUri != null && segment.mimeType.startsWith("audio") && !segment.isRecording) {
            SlateCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (isAudioPlaying) "Playing audio clip…" else "Audio clip ready",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Button(
                        onClick = {
                            if (isAudioPlaying) {
                                audioPlayer?.pause()
                                isAudioPlaying = false
                            } else {
                                try {
                                    val player = audioPlayer ?: MediaPlayer().apply {
                                        setDataSource(context, playbackUri)
                                        prepare()
                                        setOnCompletionListener { isAudioPlaying = false }
                                    }
                                    audioPlayer = player
                                    player.start()
                                    isAudioPlaying = true
                                } catch (_: Exception) {
                                    isAudioPlaying = false
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Outlined.PlayCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isAudioPlaying) "Pause" else "Play")
                    }
                }
            }
        } else {
            SlateCard(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest) {
                Text(
                    text = if (segment.isRecording) "Recording in progress — playback unlocks when segment finishes."
                    else "Stored in Google Drive (local copy was freed).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onUploadNow,
                enabled = exists && segment.uploadStatus != UploadStatus.SYNCED.name,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Upload")
            }
            OutlinedButton(
                onClick = onShare,
                enabled = exists,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Share")
            }
            OutlinedButton(
                onClick = onDelete,
                modifier = Modifier.weight(1f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
            ) {
                Icon(
                    Icons.Outlined.DeleteOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

internal data class LogsQuad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

@Composable
internal fun LocationTimelineCard(
    entry: LocationLogEntry,
    onDelete: () -> Unit
) {
    val coords = if (entry.latitude != null && entry.longitude != null) {
        "${"%.5f".format(Locale.US, entry.latitude)}, ${"%.5f".format(Locale.US, entry.longitude)}" +
            (entry.accuracyMeters?.let { " (±${it.toInt()}m)" } ?: "")
    } else {
        "Tower / Wi-Fi snapshot"
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.LocationOn,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(19.dp)
                    )
                    Column {
                        Text(
                            text = coords,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${entry.source} · ${Formatters.shortTime(entry.timestampMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_location_${entry.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Remove location snapshot",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            if (entry.address.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = entry.address,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (entry.cellTowerSummary.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Tower: ${entry.cellTowerSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (entry.wifiSummary.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Wi-Fi: ${entry.wifiSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            StatusBadge(
                label = "LOCATION",
                tint = MaterialTheme.colorScheme.tertiary,
                container = MaterialTheme.colorScheme.tertiaryContainer
            )
        }
    }
}

@Composable
internal fun CallRecordingTimelineCard(
    entry: CallRecordingEntry,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val fileName = remember(entry.filePath) { LoopVaultStorage.displayName(context, entry.filePath) }
    val statusTint = if (entry.uploadStatus == UploadStatus.SYNCED.name) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.secondary
    }
    val statusBg = if (entry.uploadStatus == UploadStatus.SYNCED.name) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PhoneInTalk,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(19.dp)
                    )
                    Column {
                        Text(
                            text = entry.contactName.ifBlank { fileName },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${Formatters.shortTime(entry.startTimeMs)} · ${
                                if (entry.localDeletedAfterSync) "Drive only" else Formatters.bytesLabel(entry.byteSize)
                            }",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_call_rec_${entry.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Remove call recording",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "${LoopVaultStorage.callRecordingsFolderLabel(entry.dateKey, context)}/$fileName",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (entry.note.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = entry.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusBadge(
                    label = "CALL AUDIO",
                    tint = MaterialTheme.colorScheme.primary,
                    container = MaterialTheme.colorScheme.primaryContainer
                )
                StatusBadge(
                    label = if (entry.uploadStatus == UploadStatus.SYNCED.name) "Synced" else "Local",
                    tint = statusTint,
                    container = statusBg
                )
            }
        }
    }
}
