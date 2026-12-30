package com.example.ui.console

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.capture.LoopCaptureState
import com.example.data.model.CaptureMode
import com.example.ui.components.BreathingRecDot
import com.example.ui.components.SlateCard
import com.example.ui.components.StatusBadge
import com.example.ui.components.WaveformRibbon
import com.example.ui.theme.TabularMetricStyle
import com.example.ui.util.Formatters

@Composable
fun ConsoleScreen(
    viewModel: ConsoleViewModel,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isRecording = uiState.telemetry.isRecording
    val requiresCamera = uiState.settings.captureMode != CaptureMode.AUDIO_ONLY

    val requiredPermissions = remember(requiresCamera) {
        buildList {
            if (requiresCamera) {
                add(Manifest.permission.CAMERA)
            }
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val micGranted = result[Manifest.permission.RECORD_AUDIO]
            ?: (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val cameraGranted = !requiresCamera || (result[Manifest.permission.CAMERA]
            ?: (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED))

        viewModel.refreshHardwareCapabilities()
        if (micGranted && cameraGranted) {
            viewModel.startLoop()
        } else {
            val missing = buildList {
                if (!cameraGranted) add("camera")
                if (!micGranted) add("microphone")
            }.joinToString(" and ")
            onShowMessage("Allow $missing permission to start recording.")
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { msg -> onShowMessage(msg) }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Read-only header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "LoopVault",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        BreathingRecDot(isActive = isRecording, size = 8.dp)
                        Text(
                            text = if (isRecording) {
                                "Recording · ${uiState.telemetry.effectiveLensLabel}"
                            } else {
                                "Standby · ${uiState.capabilities.summaryNote}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Text(
                    text = Formatters.durationClock(uiState.telemetry.sessionElapsedMs),
                    style = TabularMetricStyle.copy(
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isRecording) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                )
            }

            // Read-only hardware fallback banner (shown only when relevant)
            AnimatedVisibility(visible = uiState.telemetry.isFallbackActive && !uiState.telemetry.fallbackReason.isNullOrBlank()) {
                SlateCard(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f),
                    borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)
                ) {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = "Hardware adaptation notice",
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = uiState.telemetry.fallbackReason.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }

            // Read-only error notice (shown only when relevant)
            if (!uiState.telemetry.statusError.isNullOrBlank()) {
                SlateCard(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                ) {
                    Text(
                        text = uiState.telemetry.statusError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }

            // Live Camera Preview & Acoustic Waveform Monitor
            SlateCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                val isDualRecording = isRecording &&
                    uiState.telemetry.activeMode == CaptureMode.DUAL_VIDEO
                val showVideoPreview = isRecording &&
                    uiState.telemetry.activeMode != CaptureMode.AUDIO_ONLY &&
                    !isDualRecording

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                    contentAlignment = Alignment.Center
                ) {
                    if (isDualRecording) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 14.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "DUAL BACKGROUND CAPTURE",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DualStreamHealthCard(
                                title = "Rear Camera",
                                subtitle = "Video + Live Audio",
                                bytesRecorded = uiState.telemetry.primaryBytesRecorded,
                                isActive = uiState.telemetry.primaryActive,
                                modifier = Modifier.fillMaxWidth()
                            )
                            DualStreamHealthCard(
                                title = "Front Camera",
                                subtitle = "Video + Audio merged on save",
                                bytesRecorded = uiState.telemetry.secondaryBytesRecorded,
                                isActive = uiState.telemetry.secondaryActive,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    } else if (showVideoPreview) {
                        DisposableEffect(Unit) {
                            onDispose {
                                LoopCaptureState.setPrimaryPreviewProvider(null)
                                LoopCaptureState.setSecondaryPreviewProvider(null)
                            }
                        }
                        AndroidView(
                            factory = { ctx ->
                                PreviewView(ctx).apply {
                                    scaleType = PreviewView.ScaleType.FILL_CENTER
                                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                    LoopCaptureState.setPrimaryPreviewProvider(surfaceProvider)
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Icon(
                                imageVector = if (uiState.settings.captureMode == CaptureMode.AUDIO_ONLY) {
                                    Icons.Outlined.GraphicEq
                                } else {
                                    Icons.Outlined.Videocam
                                },
                                contentDescription = "Capture monitor ready",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.size(40.dp)
                            )
                            Text(
                                text = if (isRecording) {
                                    "Audio-only loop capturing in background"
                                } else {
                                    "Tap Start to begin background capture"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StatusBadge(
                            label = if (isRecording) uiState.telemetry.effectiveLensLabel else uiState.settings.captureMode.shortLabel,
                            tint = MaterialTheme.colorScheme.onSurface,
                            container = MaterialTheme.colorScheme.background.copy(alpha = 0.78f),
                            icon = Icons.Outlined.Videocam
                        )
                        StatusBadge(
                            label = if (isRecording) uiState.telemetry.effectiveMicLabel else "${uiState.capabilities.microphones.size.coerceAtLeast(1)} Mic",
                            tint = MaterialTheme.colorScheme.primary,
                            container = MaterialTheme.colorScheme.background.copy(alpha = 0.78f),
                            icon = Icons.Outlined.Mic
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "ACOUSTIC LEVEL",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = Formatters.dbLabel(uiState.telemetry.currentDb),
                                style = TabularMetricStyle.copy(
                                    fontSize = 24.sp,
                                    color = if (uiState.telemetry.currentDb >= uiState.settings.spikeThresholdDb) {
                                        MaterialTheme.colorScheme.secondary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            )
                            Text(
                                text = "peak ${Formatters.dbLabel(uiState.telemetry.peakDb)} · spike ${uiState.settings.spikeThresholdDb} dB",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 3.dp)
                            )
                        }
                    }

                    if (isRecording) {
                        StatusBadge(
                            label = "SEG ${Formatters.durationClock(uiState.telemetry.segmentElapsedMs)} / ${uiState.settings.segmentMinutes}m",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            container = MaterialTheme.colorScheme.primaryContainer
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                WaveformRibbon(
                    samples = uiState.telemetry.recentWaveform,
                    thresholdFraction = (uiState.settings.spikeThresholdDb / 96f).coerceIn(0.25f, 0.95f),
                    isRecording = isRecording
                )
            }

            // Exactly 2 buttons: Start and Stop
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        val hasMic = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        val hasCam = !requiresCamera || ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.CAMERA
                        ) == PackageManager.PERMISSION_GRANTED

                        if (hasMic && hasCam) {
                            viewModel.startLoop()
                        } else {
                            permissionsLauncher.launch(requiredPermissions)
                        }
                    },
                    enabled = !isRecording,
                    modifier = Modifier
                        .weight(1f)
                        .height(58.dp)
                        .testTag("start_loop_button"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.background,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FiberManualRecord,
                        contentDescription = "Start recording",
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Start",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                }

                Button(
                    onClick = { viewModel.stopLoop() },
                    enabled = isRecording,
                    modifier = Modifier
                        .weight(1f)
                        .height(58.dp)
                        .testTag("stop_loop_button"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = "Stop recording",
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Stop",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                }
            }
        }
    }
}

@Composable
private fun DualStreamHealthCard(
    title: String,
    subtitle: String,
    bytesRecorded: Long,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            BreathingRecDot(isActive = isActive, size = 10.dp)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = Formatters.bytesLabel(bytesRecorded),
                style = TabularMetricStyle.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            )
            Text(
                text = if (isActive) "Writing" else if (bytesRecorded > 0L) "Waiting" else "Starting",
                style = MaterialTheme.typography.labelSmall,
                color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
