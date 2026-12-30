package com.example.ui.settings

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.capture.HardwareProbe
import com.example.capture.LoopCaptureService
import com.example.capture.LoopCaptureState
import com.example.data.model.CaptureMode
import com.example.data.model.HardwareCapabilities
import com.example.data.model.RecorderSettings
import com.example.data.model.VideoQualityPreset
import com.example.di.AppContainer
import com.example.drive.DriveAuthOutcome
import com.example.drive.DriveSyncScheduler
import com.example.drive.GoogleDriveAuthManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val settings: RecorderSettings = RecorderSettings(),
    val capabilities: HardwareCapabilities = HardwareCapabilities(),
    val isAuthorizingDrive: Boolean = false
)

class SettingsViewModel(
    private val appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val _capabilities = MutableStateFlow(HardwareProbe.probe(appContext))
    private val _isAuthorizing = MutableStateFlow(false)
    private val _snackbarEvents = MutableSharedFlow<String>()
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private val _authResolution = MutableSharedFlow<PendingIntent>()
    val authResolution: SharedFlow<PendingIntent> = _authResolution.asSharedFlow()

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (addedDevices?.any { it.isSource } == true) refreshHardware()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (removedDevices?.any { it.isSource } == true) refreshHardware()
        }
    }

    init {
        audioManager?.registerAudioDeviceCallback(audioDeviceCallback, Handler(Looper.getMainLooper()))
    }

    override fun onCleared() {
        try {
            audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {
        }
        super.onCleared()
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        container.settingsRepository.settingsFlow,
        _capabilities,
        _isAuthorizing
    ) { settings, caps, authorizing ->
        SettingsUiState(
            settings = settings,
            capabilities = caps,
            isAuthorizingDrive = authorizing
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = SettingsUiState(capabilities = _capabilities.value)
    )

    fun refreshHardware() {
        _capabilities.value = HardwareProbe.probe(appContext)
    }

    fun connectGoogleDrive() {
        viewModelScope.launch {
            _isAuthorizing.value = true
            when (val outcome = GoogleDriveAuthManager.authorize(appContext)) {
                is DriveAuthOutcome.Authorized -> finishDriveSetup(outcome.accessToken)
                is DriveAuthOutcome.NeedsResolution -> {
                    _isAuthorizing.value = false
                    _authResolution.emit(outcome.pendingIntent)
                }
                is DriveAuthOutcome.Failed -> {
                    _isAuthorizing.value = false
                    _snackbarEvents.emit(outcome.message)
                }
            }
        }
    }

    fun onDriveResolutionResult(data: Intent?) {
        viewModelScope.launch {
            _isAuthorizing.value = true
            when (val outcome = GoogleDriveAuthManager.extractTokenFromResult(appContext, data)) {
                is DriveAuthOutcome.Authorized -> finishDriveSetup(outcome.accessToken)
                is DriveAuthOutcome.Failed -> {
                    _isAuthorizing.value = false
                    _snackbarEvents.emit(outcome.message)
                }
                is DriveAuthOutcome.NeedsResolution -> {
                    _isAuthorizing.value = false
                }
            }
        }
    }

    private suspend fun finishDriveSetup(accessToken: String) {
        val settings = container.settingsRepository.getCurrent()
        val email = withContext(Dispatchers.IO) {
            container.driveClient.fetchAccountEmail(accessToken).getOrNull()
        } ?: "Connected Google Account"
        val folderId = withContext(Dispatchers.IO) {
            container.driveClient.findOrCreateFolder(accessToken, settings.driveFolderName).getOrNull()
        }
        container.settingsRepository.updateDriveAccountEmail(email)
        container.settingsRepository.updateDriveFolderId(folderId)
        _isAuthorizing.value = false
        _snackbarEvents.emit("Google Drive connected ($email).")
        val refreshed = container.settingsRepository.getCurrent()
        if (refreshed.driveAutoUpload) {
            DriveSyncScheduler.scheduleDailyUpload(appContext, refreshed, replaceExisting = true)
            DriveSyncScheduler.enqueueImmediateOrConstrained(appContext, refreshed)
        }
    }

    fun disconnectGoogleDrive() {
        viewModelScope.launch {
            container.settingsRepository.updateDriveAccountEmail(null)
            DriveSyncScheduler.cancelDailyUpload(appContext)
            _snackbarEvents.emit("Google Drive disconnected. Local capture remains active.")
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            val settings = container.settingsRepository.getCurrent()
            if (settings.driveAccountEmail.isNullOrBlank()) {
                _snackbarEvents.emit("Connect Google Drive first to sync recordings.")
                return@launch
            }
            DriveSyncScheduler.enqueueImmediateOrConstrained(
                context = appContext,
                settings = settings,
                ignoreWifiConstraint = true
            )
            _snackbarEvents.emit("Drive upload sync scheduled.")
        }
    }

    fun setBufferMaxMinutes(minutes: Int) {
        viewModelScope.launch { container.settingsRepository.updateBufferMaxMinutes(minutes) }
    }

    fun setSegmentMinutes(minutes: Int) {
        viewModelScope.launch { container.settingsRepository.updateSegmentMinutes(minutes) }
    }

    fun setMaxStorageGb(gb: Float) {
        viewModelScope.launch { container.settingsRepository.updateMaxStorageGb(gb) }
    }

    fun setSpikeThresholdDb(db: Int) {
        viewModelScope.launch { container.settingsRepository.updateSpikeThresholdDb(db) }
    }

    fun setCaptureMode(mode: CaptureMode) {
        viewModelScope.launch {
            container.settingsRepository.updateCaptureMode(mode)
            if (LoopCaptureState.telemetry.value.isRecording) {
                appContext.startService(LoopCaptureService.switchModeIntent(appContext, mode))
            }
            if (mode == CaptureMode.DUAL_VIDEO && !_capabilities.value.supportsConcurrentDualCamera) {
                _snackbarEvents.emit("Device does not support simultaneous dual cameras — will adapt automatically.")
            }
        }
    }

    fun setVideoQuality(preset: VideoQualityPreset) {
        viewModelScope.launch { container.settingsRepository.updateVideoQuality(preset) }
    }

    fun setPreferredMicId(id: Int) {
        viewModelScope.launch { container.settingsRepository.updatePreferredMicId(id) }
    }

    fun setDriveAutoUpload(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsRepository.updateDriveAutoUpload(enabled)
            val updated = container.settingsRepository.getCurrent()
            DriveSyncScheduler.scheduleDailyUpload(appContext, updated, replaceExisting = true)
        }
    }

    fun setDriveWifiOnly(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsRepository.updateDriveWifiOnly(enabled)
            val updated = container.settingsRepository.getCurrent()
            DriveSyncScheduler.scheduleDailyUpload(appContext, updated, replaceExisting = true)
        }
    }

    fun setAutoPruneAfterUpload(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateAutoPruneAfterUpload(enabled) }
    }

    fun setDriveFolderName(name: String) {
        viewModelScope.launch {
            container.settingsRepository.updateDriveFolderName(name)
            _snackbarEvents.emit("Target Drive folder updated.")
        }
    }

    fun setDailyDriveFolders(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateDailyDriveFolders(enabled) }
    }

    fun setAutoExportDailyCsv(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateAutoExportDailyCsv(enabled) }
    }

    fun setLogNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateLogNotificationsEnabled(enabled) }
    }

    fun setLogCallsEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateLogCallsEnabled(enabled) }
    }

    fun setLogAppUsageEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateLogAppUsageEnabled(enabled) }
    }

    fun setLogLocationEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateLogLocationEnabled(enabled) }
    }

    fun setKeepAllRecordings(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateKeepAllRecordings(enabled) }
    }
}
