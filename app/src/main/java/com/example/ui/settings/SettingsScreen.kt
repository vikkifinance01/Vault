package com.example.ui.settings

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.activity.ActivityCollectorManager
import com.example.data.model.CaptureMode
import com.example.data.model.VideoQualityPreset
import com.example.ui.components.SectionHeader
import com.example.ui.components.SlateCard
import com.example.ui.components.StatusBadge
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val settings = uiState.settings
    var folderDraft by remember(settings.driveFolderName) { mutableStateOf(settings.driveFolderName) }
    var permRefreshKey by remember { mutableIntStateOf(0) }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permRefreshKey++
        viewModel.refreshHardware()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permRefreshKey++
                viewModel.refreshHardware()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val camGranted = remember(permRefreshKey) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }
    val micGranted = remember(permRefreshKey) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val notifGranted = remember(permRefreshKey) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val collectorStatus = remember(permRefreshKey) {
        ActivityCollectorManager.checkCollectorStatus(context)
    }

    val authLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.onDriveResolutionResult(result.data)
        } else {
            onShowMessage("Google Drive authorization was cancelled.")
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { msg -> onShowMessage(msg) }
    }
    LaunchedEffect(Unit) {
        viewModel.authResolution.collect { pendingIntent ->
            val req = IntentSenderRequest.Builder(pendingIntent.intentSender).build()
            authLauncher.launch(req)
        }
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
            item {
                Column {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Permissions, retention, audio/camera profiles, and Google Drive auto-upload.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Permissions & Access Card (centralized)
            item {
                SectionHeader(title = "Permissions & Access")
                Spacer(modifier = Modifier.height(6.dp))
                SlateCard {
                    PermissionRow(
                        icon = Icons.Outlined.Videocam,
                        title = "Camera",
                        subtitle = "Rear and front video capture.",
                        granted = camGranted,
                        actionLabel = "Grant",
                        testTag = "settings_grant_camera",
                        onClick = { runtimePermLauncher.launch(arrayOf(Manifest.permission.CAMERA)) }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Outlined.Mic,
                        title = "Microphone",
                        subtitle = "Audio capture and acoustic spike detection.",
                        granted = micGranted,
                        actionLabel = "Grant",
                        testTag = "settings_grant_mic",
                        onClick = { runtimePermLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Outlined.NotificationsActive,
                        title = "App Notifications (Silent)",
                        subtitle = "Required by Android for background recording service.",
                        granted = notifGranted,
                        actionLabel = "Allow",
                        testTag = "settings_grant_notif",
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                runtimePermLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Outlined.NotificationsActive,
                        title = "Payments & Alerts Listener",
                        subtitle = "Captures UPI, bank, GPay, PhonePe, message & call alerts.",
                        granted = collectorStatus.notificationListenerEnabled,
                        actionLabel = "Enable",
                        testTag = "settings_enable_notif_listener",
                        onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Outlined.Call,
                        title = "Device Call Log",
                        subtitle = "Imports incoming, outgoing & missed calls with duration.",
                        granted = collectorStatus.callLogPermissionGranted,
                        actionLabel = "Grant",
                        testTag = "settings_grant_call_log",
                        onClick = { runtimePermLauncher.launch(arrayOf(Manifest.permission.READ_CALL_LOG)) }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Outlined.LocationOn,
                        title = "Location (GPS, Wi-Fi & Tower)",
                        subtitle = "Logs coordinates, Wi-Fi APs & cell towers in daily Excel.",
                        granted = collectorStatus.locationPermissionGranted,
                        actionLabel = "Grant",
                        testTag = "settings_grant_location",
                        onClick = {
                            runtimePermLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                                    Manifest.permission.ACCESS_FINE_LOCATION
                                )
                            )
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Outlined.Apps,
                        title = "App Usage Stats",
                        subtitle = "Tracks daily foreground time spent in each app.",
                        granted = collectorStatus.usageAccessGranted,
                        actionLabel = "Enable",
                        testTag = "settings_enable_usage_access",
                        onClick = { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Outlined.BatteryChargingFull,
                        title = "Battery Optimization",
                        subtitle = "Set LoopVault to Unrestricted so it stays alive in background.",
                        granted = false,
                        actionLabel = "Open",
                        testTag = "settings_open_battery",
                        onClick = {
                            try {
                                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            } catch (_: Exception) {
                                onShowMessage("Open Battery settings in Android Settings to set Unrestricted.")
                            }
                        }
                    )
                }
            }

            // Google Drive Auto-Upload Card
            item {
                SectionHeader(title = "Google Drive Auto-Upload")
                Spacer(modifier = Modifier.height(6.dp))
                SlateCard {
                    val isConnected = !settings.driveAccountEmail.isNullOrBlank()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isConnected) "Connected" else "Not connected",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = settings.driveAccountEmail ?: "Uses least-privilege drive.file scope for LoopVault uploads only.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusBadge(
                            label = if (isConnected) "Linked" else "Offline",
                            tint = if (isConnected) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            container = if (isConnected) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            icon = if (isConnected) Icons.Outlined.CloudDone else Icons.Outlined.CloudOff
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!isConnected) {
                            Button(
                                onClick = { viewModel.connectGoogleDrive() },
                                enabled = !uiState.isAuthorizingDrive,
                                modifier = Modifier.testTag("connect_drive_button")
                            ) {
                                if (uiState.isAuthorizingDrive) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                                Text("Connect Google Drive")
                            }
                        } else {
                            Button(
                                onClick = { viewModel.syncNow() },
                                modifier = Modifier.testTag("drive_sync_now_button")
                            ) {
                                Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Sync Now")
                            }
                            OutlinedButton(
                                onClick = { viewModel.disconnectGoogleDrive() },
                                modifier = Modifier.testTag("disconnect_drive_button")
                            ) {
                                Text("Disconnect")
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = folderDraft,
                            onValueChange = { folderDraft = it },
                            label = { Text("Drive folder") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("drive_folder_input")
                        )
                        TextButton(
                            onClick = { viewModel.setDriveFolderName(folderDraft) },
                            modifier = Modifier.testTag("save_drive_folder_button")
                        ) {
                            Text("Save")
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    SettingSwitchRow(
                        title = "Auto-upload daily to Drive",
                        subtitle = "Uploads Documents/.LoopVault files once a day (~1:00 AM) into dated Drive folders.",
                        checked = settings.driveAutoUpload,
                        onCheckedChange = viewModel::setDriveAutoUpload,
                        testTag = "toggle_drive_auto_upload"
                    )
                    SettingSwitchRow(
                        title = "Wi-Fi only uploads",
                        subtitle = "Pause automatic uploads while on metered cellular data.",
                        checked = settings.driveWifiOnly,
                        onCheckedChange = viewModel::setDriveWifiOnly,
                        testTag = "toggle_drive_wifi_only"
                    )
                    SettingSwitchRow(
                        title = "Delete local files after upload",
                        subtitle = "Removes local recordings and past-day Excel files only after verified Drive upload.",
                        checked = settings.autoPruneAfterUpload,
                        onCheckedChange = viewModel::setAutoPruneAfterUpload,
                        testTag = "toggle_auto_prune"
                    )
                    SettingSwitchRow(
                        title = "Organize by daily Drive folders",
                        subtitle = "Upload Excel workbooks, call recordings & clips into YYYY-MM-DD folders.",
                        checked = settings.dailyDriveFolders,
                        onCheckedChange = viewModel::setDailyDriveFolders,
                        testTag = "toggle_daily_drive_folders"
                    )
                    SettingSwitchRow(
                        title = "Auto-export daily Excel (.xlsx)",
                        subtitle = "Saves separate sheets for Recordings, Call Logs, Location Logs, Call Recordings & Activity inside YYYY-MM-DD.",
                        checked = settings.autoExportDailyCsv,
                        onCheckedChange = viewModel::setAutoExportDailyCsv,
                        testTag = "toggle_auto_export_csv"
                    )
                    SettingSwitchRow(
                        title = "Log GPS, Wi-Fi & cell tower",
                        subtitle = "Capture location snapshots on recording start, segment save & Sync.",
                        checked = settings.logLocationEnabled,
                        onCheckedChange = viewModel::setLogLocationEnabled,
                        testTag = "toggle_log_location"
                    )
                    SettingSwitchRow(
                        title = "Log payment & alert notifications",
                        subtitle = "Capture UPI, bank, message & call alerts via Notification Access.",
                        checked = settings.logNotificationsEnabled,
                        onCheckedChange = viewModel::setLogNotificationsEnabled,
                        testTag = "toggle_log_notifications"
                    )
                    SettingSwitchRow(
                        title = "Include device call history",
                        subtitle = "Sync incoming, outgoing & missed calls when Call Log access is granted.",
                        checked = settings.logCallsEnabled,
                        onCheckedChange = viewModel::setLogCallsEnabled,
                        testTag = "toggle_log_calls"
                    )
                    SettingSwitchRow(
                        title = "Include daily app usage stats",
                        subtitle = "Add daily foreground app usage totals when Usage Access is granted.",
                        checked = settings.logAppUsageEnabled,
                        onCheckedChange = viewModel::setLogAppUsageEnabled,
                        testTag = "toggle_log_app_usage"
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Call recordings (both sides): Android 9+ blocks third-party apps from capturing the other caller's audio directly. Use your phone's built-in dialer recorder, then import files into the date folder from Logs.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Storage & Retention Card
            item {
                SectionHeader(title = "Storage & Retention")
                Spacer(modifier = Modifier.height(6.dp))
                SlateCard {
                    SettingSwitchRow(
                        title = "Keep all recordings (no overwrite)",
                        subtitle = "Never auto-delete old clips. Everything stays saved until you remove it.",
                        checked = settings.keepAllRecordings,
                        onCheckedChange = viewModel::setKeepAllRecordings,
                        testTag = "toggle_keep_all_recordings"
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Segment length: ${settings.segmentMinutes} min",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Length of each saved clip file. Recording runs continuously back-to-back with no gaps.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Slider(
                        value = settings.segmentMinutes.toFloat(),
                        onValueChange = { viewModel.setSegmentMinutes(it.roundToInt().coerceIn(1, 15)) },
                        valueRange = 1f..15f,
                        steps = 13
                    )

                    if (!settings.keepAllRecordings) {
                        Text(
                            text = "Buffer window: ${settings.bufferMaxMinutes} min",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Slider(
                            value = settings.bufferMaxMinutes.toFloat(),
                            onValueChange = { viewModel.setBufferMaxMinutes(((it / 15f).roundToInt() * 15).coerceIn(15, 360)) },
                            valueRange = 15f..360f,
                            steps = 22
                        )

                        Text(
                            text = "Local storage cap: ${"%.0f".format(settings.maxStorageGb)} GB",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Slider(
                            value = settings.maxStorageGb,
                            onValueChange = { viewModel.setMaxStorageGb(it.roundToInt().toFloat().coerceIn(1f, 20f)) },
                            valueRange = 1f..20f,
                            steps = 18
                        )
                    }
                }
            }

            // Audio & Video Capture Card
            item {
                SectionHeader(title = "Capture Profile")
                Spacer(modifier = Modifier.height(6.dp))
                SlateCard {
                    Text(
                        text = "Capture mode",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CaptureMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.captureMode == mode,
                                onClick = { viewModel.setCaptureMode(mode) },
                                label = { Text(mode.shortLabel) },
                                leadingIcon = {
                                    val icon = when (mode) {
                                        CaptureMode.DUAL_VIDEO -> Icons.Rounded.Cameraswitch
                                        CaptureMode.AUDIO_ONLY -> Icons.Outlined.Mic
                                        else -> Icons.Outlined.Videocam
                                    }
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                modifier = Modifier.testTag("settings_mode_chip_${mode.name.lowercase()}")
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Audio spike log threshold: ${settings.spikeThresholdDb} dB",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Tags loud moments in Logs so you can find them easily. Recording runs continuously at any volume.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Slider(
                        value = settings.spikeThresholdDb.toFloat(),
                        onValueChange = { viewModel.setSpikeThresholdDb(it.roundToInt().coerceIn(45, 95)) },
                        valueRange = 45f..95f
                    )

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Video quality",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        VideoQualityPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = settings.videoQuality == preset,
                                onClick = { viewModel.setVideoQuality(preset) },
                                label = { Text(preset.label) }
                            )
                        }
                    }

                    if (uiState.capabilities.microphones.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Preferred microphone (audio-only mode)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = settings.preferredMicId == -1,
                                onClick = { viewModel.setPreferredMicId(-1) },
                                label = { Text("Auto") },
                                leadingIcon = {
                                    Icon(Icons.Outlined.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            )
                            uiState.capabilities.microphones.forEach { mic ->
                                FilterChip(
                                    selected = settings.preferredMicId == mic.id,
                                    onClick = { viewModel.setPreferredMicId(mic.id) },
                                    label = { Text(mic.label) }
                                )
                            }
                        }
                    }
                }
            }

            // Hardware Diagnostics & System Settings
            item {
                SectionHeader(title = "Device Diagnostics")
                Spacer(modifier = Modifier.height(6.dp))
                SlateCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Memory,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = uiState.capabilities.summaryNote,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Rear camera: ${if (uiState.capabilities.hasRearCamera) "Detected" else "Unavailable"} · Front camera: ${if (uiState.capabilities.hasFrontCamera) "Detected" else "Unavailable"} · Concurrent dual: ${if (uiState.capabilities.supportsConcurrentDualCamera) "Supported" else "Fallback"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
                                context.startActivity(intent)
                            },
                            modifier = Modifier.testTag("settings_open_app_info_button")
                        ) {
                            Icon(Icons.Outlined.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("App Permissions")
                        }
                        OutlinedButton(
                            onClick = {
                                try {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                } catch (_: Exception) {
                                    onShowMessage("Open Battery settings in Android Settings to set Unrestricted.")
                                }
                            },
                            modifier = Modifier.testTag("settings_battery_button")
                        ) {
                            Text("Battery Unrestricted")
                        }
                        TextButton(onClick = { viewModel.refreshHardware() }) {
                            Text("Re-probe")
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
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
                tint = if (granted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary,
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
        if (granted) {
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
