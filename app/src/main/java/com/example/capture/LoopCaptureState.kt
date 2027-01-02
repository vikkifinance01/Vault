package com.example.capture

import androidx.camera.core.Preview
import com.example.data.model.LiveTelemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.lang.ref.WeakReference

/**
 * Shared in-process state bridge between LoopCaptureService and Compose UI.
 */
object LoopCaptureState {
    private val _telemetry = MutableStateFlow(LiveTelemetry())
    val telemetry: StateFlow<LiveTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var primaryPreviewSurfaceRef: WeakReference<Preview.SurfaceProvider>? = null

    @Volatile
    private var secondaryPreviewSurfaceRef: WeakReference<Preview.SurfaceProvider>? = null

    @Volatile
    var onPreviewProvidersChanged: (() -> Unit)? = null

    @Volatile
    private var activePlaybackLocation: String? = null

    fun setActivePlaybackLocation(location: String?) {
        activePlaybackLocation = location
    }

    fun isLocationInActivePlayback(location: String): Boolean =
        location.isNotBlank() && activePlaybackLocation == location

    fun setPrimaryPreviewProvider(provider: Preview.SurfaceProvider?) {
        primaryPreviewSurfaceRef = provider?.let { WeakReference(it) }
        onPreviewProvidersChanged?.invoke()
    }

    fun setSecondaryPreviewProvider(provider: Preview.SurfaceProvider?) {
        secondaryPreviewSurfaceRef = provider?.let { WeakReference(it) }
        onPreviewProvidersChanged?.invoke()
    }

    fun getPrimaryPreviewProvider(): Preview.SurfaceProvider? = primaryPreviewSurfaceRef?.get()

    fun getSecondaryPreviewProvider(): Preview.SurfaceProvider? = secondaryPreviewSurfaceRef?.get()

    fun update(transform: (LiveTelemetry) -> LiveTelemetry) {
        _telemetry.update(transform)
    }

    fun resetToStandby(error: String? = null) {
        _telemetry.value = LiveTelemetry(
            isRecording = false,
            statusError = error
        )
    }
}
