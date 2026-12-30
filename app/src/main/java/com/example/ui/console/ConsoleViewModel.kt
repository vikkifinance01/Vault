package com.example.ui.console

import android.content.Context
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.capture.HardwareProbe
import com.example.capture.LoopCaptureService
import com.example.capture.LoopCaptureState
import com.example.data.model.HardwareCapabilities
import com.example.data.model.LiveTelemetry
import com.example.data.model.RecorderSettings
import com.example.di.AppContainer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ConsoleUiState(
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val settings: RecorderSettings = RecorderSettings(),
    val capabilities: HardwareCapabilities = HardwareCapabilities()
)

class ConsoleViewModel(
    private val appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val _capabilities = MutableStateFlow(HardwareCapabilities())
    private val _snackbarEvents = MutableSharedFlow<String>()
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    init {
        refreshHardwareCapabilities()
        viewModelScope.launch {
            container.repository.clearStaleStatesOnStartup()
        }
    }

    val uiState: StateFlow<ConsoleUiState> = combine(
        LoopCaptureState.telemetry,
        container.settingsRepository.settingsFlow,
        _capabilities
    ) { telemetry, settings, caps ->
        ConsoleUiState(
            telemetry = telemetry,
            settings = settings,
            capabilities = caps
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = ConsoleUiState(capabilities = _capabilities.value)
    )

    fun refreshHardwareCapabilities() {
        _capabilities.value = HardwareProbe.probe(appContext)
    }

    fun startLoop() {
        val mode = uiState.value.settings.captureMode
        val intent = LoopCaptureService.startIntent(appContext, mode)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(appContext, intent)
            } else {
                appContext.startService(intent)
            }
        } catch (e: Exception) {
            viewModelScope.launch {
                _snackbarEvents.emit(e.localizedMessage ?: "Unable to start background recorder.")
            }
        }
    }

    fun stopLoop() {
        try {
            appContext.startService(LoopCaptureService.stopIntent(appContext))
        } catch (e: Exception) {
            LoopCaptureState.resetToStandby(e.localizedMessage)
        }
    }
}
