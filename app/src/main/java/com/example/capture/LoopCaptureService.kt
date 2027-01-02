package com.example.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.CamcorderProfile
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.DynamicRange
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.example.MainActivity
import com.example.R
import com.example.activity.ActivityClassifier
import com.example.activity.LocationLogScheduler
import com.example.activity.LocationSnapshotCollector
import com.example.data.db.MediaSegment
import com.example.data.model.CaptureMode
import com.example.data.model.EventType
import com.example.data.model.RecorderSettings
import com.example.data.model.UploadStatus
import com.example.data.model.VideoQualityPreset
import com.example.data.storage.LoopVaultStorage
import com.example.data.storage.StorageTarget
import com.example.di.AppContainer
import com.example.drive.DriveSyncScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max

class LoopCaptureService : Service(), LifecycleOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Separate scope so closing the service never aborts an active final front-video audio merge.
    private val mergeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightMerges = java.util.Collections.synchronizedList(mutableListOf<CompletableDeferred<Unit>>())

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "LoopCaptureService"
        private const val CHANNEL_ID = "loopvault_capture_silent_v2"
        private const val NOTIFICATION_ID = 4107

        const val ACTION_START = "com.example.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.action.STOP_CAPTURE"
        const val ACTION_LOCK_LAST = "com.example.action.LOCK_LAST_CLIP"
        const val ACTION_SWITCH_MODE = "com.example.action.SWITCH_MODE"
        const val EXTRA_MODE = "extra_capture_mode"

        fun startIntent(context: Context, mode: CaptureMode): Intent =
            Intent(context, LoopCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.name)
            }

        fun stopIntent(context: Context): Intent =
            Intent(context, LoopCaptureService::class.java).apply {
                action = ACTION_STOP
            }

        fun lockIntent(context: Context): Intent =
            Intent(context, LoopCaptureService::class.java).apply {
                action = ACTION_LOCK_LAST
            }

        fun switchModeIntent(context: Context, mode: CaptureMode): Intent =
            Intent(context, LoopCaptureService::class.java).apply {
                action = ACTION_SWITCH_MODE
                putExtra(EXTRA_MODE, mode.name)
            }
    }

    private lateinit var container: AppContainer
    private var wakeLock: PowerManager.WakeLock? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var primaryPreview: Preview? = null
    private var secondaryPreview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var secondaryVideoCapture: VideoCapture<Recorder>? = null
    private var activeSecondaryRecording: Recording? = null
    private var mediaRecorder: MediaRecorder? = null

    private var timerJob: Job? = null
    private var audioMeterJob: Job? = null
    private var locationLogJob: Job? = null

    private var shouldContinueLoop = false
    private var activeSessionId: Long? = null
    private var activeSegmentId: Long? = null
    private var activeSegmentTarget: StorageTarget? = null
    private var activeAudioPfd: ParcelFileDescriptor? = null
    private var activeSecondarySegmentId: Long? = null
    private var activeSecondaryTarget: StorageTarget? = null
    private var sessionStartMs = 0L
    private var segmentStartMs = 0L
    private var segmentsInSession = 0

    private var currentMode: CaptureMode = CaptureMode.DUAL_VIDEO
    private var effectiveMode: CaptureMode = CaptureMode.REAR_VIDEO
    private var effectiveLensLabel: String = "Standby"
    private var effectiveMicLabel: String = "Default Mic"
    private var isFallbackActive = false
    private var fallbackReason: String? = null

    private var segmentPeakDb = 0.0
    private var segmentDbSum = 0.0
    private var segmentDbSamples = 0L
    private var currentSettings = RecorderSettings()
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var isMicSilencedByOs = false
    private var wasCallActive = false
    private var pausedForCall = false
    private var isPipelineBound = false
    private var boundEffectiveMode: CaptureMode? = null
    private var primaryLastBytes = -1L
    private var secondaryLastBytes = -1L
    private var primaryLastDurationNs = -1L
    private var secondaryLastDurationNs = -1L
    private var primaryLastAdvanceMs = 0L
    private var secondaryLastAdvanceMs = 0L
    private var dualStallRecoveries = 0
    private var forceDualLowQuality = false
    private var pendingStallRebind = false

    private class DualPairState(
        val sessionId: Long,
        val micLabel: String,
        val primarySegIdDeferred: CompletableDeferred<Long> = CompletableDeferred(),
        val secondarySegIdDeferred: CompletableDeferred<Long> = CompletableDeferred(),
        val mergeCompleted: CompletableDeferred<Unit> = CompletableDeferred(),
        var primaryTarget: StorageTarget? = null,
        var secondaryTarget: StorageTarget? = null,
        var primaryDone: Boolean = false,
        var secondaryDone: Boolean = false,
        var primaryError: Boolean = false,
        var secondaryError: Boolean = false,
        var mergeHandled: Boolean = false
    )

    private var activeDualPair: DualPairState? = null

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        container = AppContainer.getInstance(applicationContext)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        createNotificationChannel()
        registerAudioDeviceCallback()
        registerAudioRecordingCallback()
        LoopCaptureState.onPreviewProvidersChanged = {
            if (shouldContinueLoop) {
                attachPreviewsIfBound()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> {
                val requested = intent.getStringExtra(EXTRA_MODE)?.let { name ->
                    CaptureMode.entries.firstOrNull { it.name == name }
                } ?: currentMode
                startCaptureLoop(requested)
            }
            ACTION_STOP -> stopCaptureLoop()
            ACTION_LOCK_LAST -> handleQuickLock()
            ACTION_SWITCH_MODE -> {
                val requested = intent.getStringExtra(EXTRA_MODE)?.let { name ->
                    CaptureMode.entries.firstOrNull { it.name == name }
                }
                if (requested != null && shouldContinueLoop) {
                    switchModeWhileRunning(requested)
                }
            }
            null -> {
                // OS restarted a killed START_STICKY service: resume if user never pressed Stop.
                serviceScope.launch {
                    val saved = container.settingsRepository.getCurrent()
                    if (saved.isCaptureDesired && !shouldContinueLoop) {
                        startCaptureLoop(saved.captureMode)
                    } else if (!shouldContinueLoop) {
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!shouldContinueLoop) return
        try {
            val restartIntent = startIntent(applicationContext, currentMode)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(applicationContext, restartIntent)
            } else {
                startService(restartIntent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Task removed restart restricted by OS", e)
        }
    }

    override fun onDestroy() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        LoopCaptureState.onPreviewProvidersChanged = null
        unregisterAudioDeviceCallback()
        unregisterAudioRecordingCallback()
        teardownCaptureHardware()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startCaptureLoop(requestedMode: CaptureMode) {
        if (shouldContinueLoop) return

        val camGranted = hasCameraPermission()
        val micGranted = hasMicPermission()
        if (!micGranted && !camGranted) {
            LoopCaptureState.resetToStandby("Grant Camera and Microphone permissions first.")
            stopSelf()
            return
        }

        val resolvedStartMode = if (!camGranted && requestedMode != CaptureMode.AUDIO_ONLY) {
            CaptureMode.AUDIO_ONLY
        } else {
            requestedMode
        }

        promoteToForeground(resolvedStartMode, camGranted, micGranted)
        acquireWakeLock()

        shouldContinueLoop = true
        currentMode = requestedMode

        serviceScope.launch {
            container.settingsRepository.updateCaptureDesired(true)
            currentSettings = container.settingsRepository.getCurrent()
            val caps = HardwareProbe.probe(applicationContext)
            val chosenMic = resolvePreferredOrBestMicLabel(caps)
            effectiveMicLabel = if (micGranted) chosenMic else "Audio Muted (No Permission)"

            sessionStartMs = System.currentTimeMillis()
            segmentsInSession = 0
            dualStallRecoveries = 0
            forceDualLowQuality = false
            pendingStallRebind = false

            val (resolvedMode, lensDesc, fallbackMsg) = resolveEffectiveMode(
                requested = requestedMode,
                capsHasRear = caps.hasRearCamera,
                capsHasFront = caps.hasFrontCamera,
                capsConcurrent = caps.supportsConcurrentDualCamera,
                hasCamPerm = camGranted
            )
            effectiveMode = resolvedMode
            effectiveLensLabel = lensDesc
            isFallbackActive = fallbackMsg != null
            fallbackReason = fallbackMsg

            val sessionId = container.repository.startSession(
                requestedMode = requestedMode.name,
                effectiveMode = effectiveMode.name,
                lensSummary = effectiveLensLabel,
                micSummary = effectiveMicLabel
            )
            activeSessionId = sessionId

            container.repository.logEvent(
                type = EventType.SESSION_START,
                title = "Loop capture started",
                detail = "Mode: ${effectiveMode.label} ($effectiveLensLabel) · Mic: $effectiveMicLabel · ${if (currentSettings.keepAllRecordings) "Keep all recordings" else "Buffer ${currentSettings.bufferMaxMinutes}m"} / ${currentSettings.segmentMinutes}m clips.",
                sessionId = sessionId
            )

            if (fallbackMsg != null) {
                container.repository.logEvent(
                    type = EventType.HARDWARE_FALLBACK,
                    title = "Hardware adaptation active",
                    detail = fallbackMsg,
                    sessionId = sessionId
                )
            }

            LoopCaptureState.update {
                it.copy(
                    isRecording = true,
                    activeSessionId = sessionId,
                    activeMode = effectiveMode,
                    effectiveLensLabel = effectiveLensLabel,
                    effectiveMicLabel = effectiveMicLabel,
                    isFallbackActive = isFallbackActive,
                    fallbackReason = fallbackReason,
                    sessionElapsedMs = 0L,
                    segmentElapsedMs = 0L,
                    segmentTargetMs = currentSettings.segmentMinutes * 60_000L,
                    statusError = null
                )
            }

            updateNotificationText()
            startPipelineAndSegment()
            startTelemetryTicker()
            startLocationTicker()
            if (currentSettings.logLocationEnabled && LocationSnapshotCollector.hasLocationPermission(applicationContext)) {
                serviceScope.launch {
                    LocationSnapshotCollector.captureSnapshot(applicationContext, "Session start")?.let {
                        container.repository.insertLocationLog(it)
                        if (currentSettings.autoExportDailyCsv) {
                            container.csvExporter.exportDate(it.dateKey)
                        }
                    }
                }
            }
        }
    }

    private fun switchModeWhileRunning(requested: CaptureMode) {
        serviceScope.launch {
            currentSettings = container.settingsRepository.getCurrent()
            val caps = HardwareProbe.probe(applicationContext)
            val camGranted = hasCameraPermission()
            val (resolved, lensDesc, fallbackMsg) = resolveEffectiveMode(
                requested = requested,
                capsHasRear = caps.hasRearCamera,
                capsHasFront = caps.hasFrontCamera,
                capsConcurrent = caps.supportsConcurrentDualCamera,
                hasCamPerm = camGranted
            )
            currentMode = requested
            effectiveMode = resolved
            effectiveLensLabel = lensDesc
            isFallbackActive = fallbackMsg != null
            fallbackReason = fallbackMsg

            container.repository.logEvent(
                type = EventType.MODE_SWITCH,
                title = "Capture mode switched",
                detail = "Now recording ${resolved.label} ($lensDesc).",
                sessionId = activeSessionId
            )
            if (fallbackMsg != null) {
                container.repository.logEvent(
                    type = EventType.HARDWARE_FALLBACK,
                    title = "Hardware adaptation active",
                    detail = fallbackMsg,
                    sessionId = activeSessionId
                )
            }

            teardownCaptureHardware()
            LoopCaptureState.update {
                it.copy(
                    activeMode = effectiveMode,
                    effectiveLensLabel = effectiveLensLabel,
                    isFallbackActive = isFallbackActive,
                    fallbackReason = fallbackReason
                )
            }
            updateNotificationText()
            startPipelineAndSegment()
        }
    }

    private fun resolveEffectiveMode(
        requested: CaptureMode,
        capsHasRear: Boolean,
        capsHasFront: Boolean,
        capsConcurrent: Boolean,
        hasCamPerm: Boolean
    ): Triple<CaptureMode, String, String?> {
        if (!hasCamPerm || requested == CaptureMode.AUDIO_ONLY) {
            val reason = if (!hasCamPerm && requested != CaptureMode.AUDIO_ONLY) {
                "Camera permission unavailable; continuing in Audio Only mode."
            } else null
            return Triple(CaptureMode.AUDIO_ONLY, "Audio Only", reason)
        }
        return when (requested) {
            CaptureMode.DUAL_VIDEO -> when {
                capsConcurrent && capsHasRear && capsHasFront ->
                    Triple(CaptureMode.DUAL_VIDEO, "Rear + Front Dual", null)
                capsHasRear ->
                    Triple(
                        CaptureMode.REAR_VIDEO,
                        "Rear Camera",
                        "Concurrent dual camera not supported by this device hardware; automatically fell back to Rear Camera."
                    )
                capsHasFront ->
                    Triple(
                        CaptureMode.FRONT_VIDEO,
                        "Front Camera",
                        "Concurrent dual camera not supported; fell back to Front Camera."
                    )
                else ->
                    Triple(
                        CaptureMode.AUDIO_ONLY,
                        "Audio Only",
                        "No camera sensor available; continuing with Microphone capture."
                    )
            }
            CaptureMode.REAR_VIDEO -> when {
                capsHasRear -> Triple(CaptureMode.REAR_VIDEO, "Rear Camera", null)
                capsHasFront -> Triple(
                    CaptureMode.FRONT_VIDEO,
                    "Front Camera",
                    "Rear camera unavailable; fell back to Front Camera."
                )
                else -> Triple(
                    CaptureMode.AUDIO_ONLY,
                    "Audio Only",
                    "No camera sensor available; continuing with Audio Only."
                )
            }
            CaptureMode.FRONT_VIDEO -> when {
                capsHasFront -> Triple(CaptureMode.FRONT_VIDEO, "Front Camera", null)
                capsHasRear -> Triple(
                    CaptureMode.REAR_VIDEO,
                    "Rear Camera",
                    "Front camera unavailable; fell back to Rear Camera."
                )
                else -> Triple(
                    CaptureMode.AUDIO_ONLY,
                    "Audio Only",
                    "No camera sensor available; continuing with Audio Only."
                )
            }
            CaptureMode.AUDIO_ONLY -> Triple(CaptureMode.AUDIO_ONLY, "Audio Only", null)
        }
    }

    private fun startPipelineAndSegment(forceRebind: Boolean = false) {
        if (!shouldContinueLoop || pausedForCall) return
        if (effectiveMode == CaptureMode.AUDIO_ONLY) {
            startAudioOnlySegment()
            return
        }
        val canReuseBound = !forceRebind &&
            isPipelineBound &&
            boundEffectiveMode == effectiveMode &&
            videoCapture != null &&
            (effectiveMode != CaptureMode.DUAL_VIDEO || secondaryVideoCapture != null)
        if (canReuseBound) {
            startNextSegmentOnBoundPipeline()
        } else {
            bindCameraAndStartSegment()
        }
    }

    private fun startNextSegmentOnBoundPipeline() {
        val pri = videoCapture ?: run {
            bindCameraAndStartSegment()
            return
        }
        if (effectiveMode == CaptureMode.DUAL_VIDEO) {
            val sec = secondaryVideoCapture ?: run {
                bindCameraAndStartSegment()
                return
            }
            val sessionId = activeSessionId ?: return
            val pairState = DualPairState(
                sessionId = sessionId,
                micLabel = effectiveMicLabel
            )
            activeDualPair = pairState
            resetStreamHealthCounters()
            startVideoSegment(pri, lensLabel = "Rear (Dual)", isPrimary = true, dualPair = pairState)
            startVideoSegment(sec, lensLabel = "Front (Dual)", isPrimary = false, dualPair = pairState)
        } else {
            resetStreamHealthCounters()
            startVideoSegment(
                pri,
                lensLabel = if (effectiveMode == CaptureMode.FRONT_VIDEO) "Front Camera" else "Rear Camera",
                isPrimary = true
            )
        }
    }

    private fun resetStreamHealthCounters() {
        val now = System.currentTimeMillis()
        primaryLastBytes = -1L
        secondaryLastBytes = -1L
        primaryLastDurationNs = -1L
        secondaryLastDurationNs = -1L
        primaryLastAdvanceMs = now
        secondaryLastAdvanceMs = now
        LoopCaptureState.update {
            it.copy(
                primaryBytesRecorded = 0L,
                secondaryBytesRecorded = 0L,
                primaryActive = false,
                secondaryActive = false
            )
        }
    }

    private fun bindCameraAndStartSegment() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                if (!shouldContinueLoop) return@addListener
                val provider = providerFuture.get()
                cameraProvider = provider
                provider.unbindAll()
                isPipelineBound = false
                boundEffectiveMode = null
                primaryPreview = null
                secondaryPreview = null
                secondaryVideoCapture = null

                val quality = when (currentSettings.videoQuality) {
                    VideoQualityPreset.LOW -> Quality.SD
                    VideoQualityPreset.STANDARD -> Quality.HD
                    VideoQualityPreset.HIGH -> Quality.FHD
                }

                if (effectiveMode == CaptureMode.DUAL_VIDEO) {
                    val concurrentInfos = provider.availableConcurrentCameraInfos
                    val pair = concurrentInfos.firstOrNull { list ->
                        list.any { it.lensFacing == CameraSelector.LENS_FACING_BACK } &&
                            list.any { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
                    }
                    if (pair != null) {
                        val backInfo = pair.first { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                        val frontInfo = pair.first { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
                        val backSelector = backInfo.cameraSelector
                        val frontSelector = frontInfo.cameraSelector

                        val backSupported = getSupportedVideoQualities(backInfo)
                        val frontSupported = getSupportedVideoQualities(frontInfo)

                        var boundBackVideo: VideoCapture<Recorder>? = null
                        var boundFrontVideo: VideoCapture<Recorder>? = null

                        if (backSupported.isNotEmpty() && frontSupported.isNotEmpty()) {
                            // Bind pure VideoCapture-only streams (NO Preview use cases) in dual mode so
                            // closing/backgrounding the app never detaches a Preview surface or freezes the
                            // front camera, and ISP load stays at 2 streams instead of 4.
                            val useLowDual = forceDualLowQuality || currentSettings.videoQuality == VideoQualityPreset.LOW
                            val desiredPairs = if (useLowDual) {
                                listOf(Quality.SD to Quality.SD)
                            } else {
                                listOf(Quality.HD to Quality.SD, Quality.SD to Quality.SD)
                            }
                            val resolvedPairs = desiredPairs
                                .map { (bPref, fPref) ->
                                    pickClosestSupportedQuality(backSupported, bPref) to
                                        pickClosestSupportedQuality(frontSupported, fPref)
                                }
                                .distinct()

                            for ((backQ, frontQ) in resolvedPairs) {
                                try {
                                    val dualBackRecorder = Recorder.Builder()
                                        .setQualitySelector(buildSupportedQualitySelector(backSupported, backQ))
                                        .setTargetVideoEncodingBitRate(targetVideoBitrateBps(backQ))
                                        .build()
                                    val dualBackVideo = VideoCapture.withOutput(dualBackRecorder)

                                    val sRecorder = Recorder.Builder()
                                        .setQualitySelector(buildSupportedQualitySelector(frontSupported, frontQ))
                                        .setTargetVideoEncodingBitRate(targetVideoBitrateBps(frontQ))
                                        .build()
                                    val sVideo = VideoCapture.withOutput(sRecorder)

                                    val backGroup = UseCaseGroup.Builder()
                                        .addUseCase(dualBackVideo)
                                        .build()
                                    val frontGroup = UseCaseGroup.Builder()
                                        .addUseCase(sVideo)
                                        .build()
                                    provider.bindToLifecycle(
                                        listOf(
                                            ConcurrentCamera.SingleCameraConfig(backSelector, backGroup, this),
                                            ConcurrentCamera.SingleCameraConfig(frontSelector, frontGroup, this)
                                        )
                                    )
                                    boundBackVideo = dualBackVideo
                                    boundFrontVideo = sVideo
                                    break
                                } catch (e: Exception) {
                                    Log.w(TAG, "Dual headless bind failed for ($backQ/$frontQ)", e)
                                    provider.unbindAll()
                                }
                            }
                        } else {
                            Log.w(
                                TAG,
                                "Skipping dual video bind: no supported EncoderProfiles (back=${backSupported.size}, front=${frontSupported.size})."
                            )
                        }

                        if (boundBackVideo != null && boundFrontVideo != null) {
                            videoCapture = boundBackVideo
                            secondaryVideoCapture = boundFrontVideo
                            isPipelineBound = true
                            boundEffectiveMode = CaptureMode.DUAL_VIDEO
                            startNextSegmentOnBoundPipeline()
                            return@addListener
                        }

                        // Dual bind unavailable or failed — fall back cleanly to rear camera.
                        effectiveMode = CaptureMode.REAR_VIDEO
                        effectiveLensLabel = "Rear Camera"
                        isFallbackActive = true
                        fallbackReason = if (backSupported.isEmpty() || frontSupported.isEmpty()) {
                            "Device camera did not report supported video EncoderProfiles for dual capture; trying single camera."
                        } else {
                            "Dual concurrent recording exceeded camera ISP capacity; fell back to Rear Camera."
                        }
                        LoopCaptureState.update {
                            it.copy(
                                activeMode = effectiveMode,
                                effectiveLensLabel = effectiveLensLabel,
                                isFallbackActive = true,
                                fallbackReason = fallbackReason
                            )
                        }
                        serviceScope.launch {
                            container.repository.logEvent(
                                type = EventType.HARDWARE_FALLBACK,
                                title = "Dual camera fallback",
                                detail = fallbackReason.orEmpty(),
                                sessionId = activeSessionId
                            )
                        }
                    }
                }

                val selector = if (effectiveMode == CaptureMode.FRONT_VIDEO) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                val targetInfo = try {
                    selector.filter(provider.availableCameraInfos).firstOrNull()
                } catch (_: Exception) {
                    null
                }
                val supportedQualities = targetInfo?.let { getSupportedVideoQualities(it) }.orEmpty()
                if (supportedQualities.isEmpty()) {
                    throw IllegalStateException("Camera does not report any supported video EncoderProfiles.")
                }

                val qualitySelector = buildSupportedQualitySelector(supportedQualities, quality)
                val pPreview = Preview.Builder().build()
                primaryPreview = pPreview
                val pRecorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .setTargetVideoEncodingBitRate(targetVideoBitrateBps(quality))
                    .build()
                val pVideo = VideoCapture.withOutput(pRecorder)
                videoCapture = pVideo

                provider.bindToLifecycle(this, selector, pPreview, pVideo)
                isPipelineBound = true
                boundEffectiveMode = effectiveMode
                attachPreviewsIfBound()
                resetStreamHealthCounters()
                startVideoSegment(
                    pVideo,
                    lensLabel = if (effectiveMode == CaptureMode.FRONT_VIDEO) "Front Camera" else "Rear Camera",
                    isPrimary = true
                )
            } catch (e: Exception) {
                Log.e(TAG, "Camera initialization failed; switching to Audio Only", e)
                serviceScope.launch {
                    container.repository.logEvent(
                        type = EventType.HARDWARE_FALLBACK,
                        title = "Camera unavailable",
                        detail = "Switched to Audio Only: ${e.localizedMessage ?: "Camera bind error"}",
                        sessionId = activeSessionId
                    )
                }
                if (hasMicPermission()) {
                    effectiveMode = CaptureMode.AUDIO_ONLY
                    effectiveLensLabel = "Audio Only"
                    isFallbackActive = true
                    fallbackReason = "Camera unavailable; continuing continuous audio capture."
                    LoopCaptureState.update {
                        it.copy(
                            activeMode = effectiveMode,
                            effectiveLensLabel = effectiveLensLabel,
                            isFallbackActive = true,
                            fallbackReason = fallbackReason
                        )
                    }
                    startAudioOnlySegment()
                } else {
                    LoopCaptureState.update { it.copy(statusError = "Camera failed to start: ${e.localizedMessage}") }
                    stopCaptureLoop()
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun attachPreviewsIfBound() {
        primaryPreview?.setSurfaceProvider(LoopCaptureState.getPrimaryPreviewProvider())
        secondaryPreview?.setSurfaceProvider(LoopCaptureState.getSecondaryPreviewProvider())
    }

    /**
     * Checks CamcorderProfile / EncoderProfiles directly before invoking CameraX's
     * Recorder.getVideoCapabilities(), avoiding repeated "No supported EncoderProfiles" errors
     * on virtual cameras or hardware that exposes no video profiles for a lens.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun hasAnyEncoderProfile(cameraInfo: CameraInfo): Boolean {
        val cameraId = try {
            Camera2CameraInfo.from(cameraInfo).cameraId
        } catch (_: Exception) {
            return false
        }
        val standardQualities = intArrayOf(
            CamcorderProfile.QUALITY_HIGH,
            CamcorderProfile.QUALITY_LOW,
            CamcorderProfile.QUALITY_2160P,
            CamcorderProfile.QUALITY_1080P,
            CamcorderProfile.QUALITY_720P,
            CamcorderProfile.QUALITY_480P,
            CamcorderProfile.QUALITY_CIF,
            CamcorderProfile.QUALITY_QVGA,
            CamcorderProfile.QUALITY_QCIF
        )
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                standardQualities.any { q ->
                    try {
                        CamcorderProfile.getAll(cameraId, q)?.videoProfiles?.isNotEmpty() == true
                    } catch (_: Exception) {
                        false
                    }
                }
            } else {
                val idInt = cameraId.toIntOrNull() ?: return false
                standardQualities.any { q ->
                    try {
                        CamcorderProfile.hasProfile(idInt, q)
                    } catch (_: Exception) {
                        false
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun getSupportedVideoQualities(cameraInfo: CameraInfo): List<Quality> {
        if (!hasAnyEncoderProfile(cameraInfo)) return emptyList()
        return try {
            Recorder.getVideoCapabilities(cameraInfo)
                .getSupportedQualities(DynamicRange.SDR)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query supported video qualities", e)
            emptyList()
        }
    }

    private fun pickClosestSupportedQuality(supported: List<Quality>, preferred: Quality): Quality {
        if (preferred in supported) return preferred
        val rankOrder = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD, Quality.LOWEST)
        val prefIdx = rankOrder.indexOf(preferred).takeIf { it >= 0 } ?: rankOrder.indexOf(Quality.HD)
        // Prefer the highest supported quality at or below preferred, otherwise closest higher.
        for (i in prefIdx until rankOrder.size) {
            if (rankOrder[i] in supported) return rankOrder[i]
        }
        for (i in (prefIdx - 1) downTo 0) {
            if (rankOrder[i] in supported) return rankOrder[i]
        }
        return supported.first()
    }

    private fun buildSupportedQualitySelector(supported: List<Quality>, preferred: Quality): QualitySelector {
        val chosen = pickClosestSupportedQuality(supported, preferred)
        val ordered = listOf(chosen) + supported.filter { it != chosen }
        return QualitySelector.fromOrderedList(
            ordered,
            FallbackStrategy.lowerQualityOrHigherThan(chosen)
        )
    }

    private fun targetVideoBitrateBps(quality: Quality): Int = when (quality) {
        Quality.SD -> 450_000
        Quality.HD -> 900_000
        Quality.FHD -> 1_800_000
        else -> 2_400_000
    }

    @SuppressLint("MissingPermission")
    private fun startVideoSegment(
        capture: VideoCapture<Recorder>,
        lensLabel: String,
        isPrimary: Boolean,
        dualPair: DualPairState? = null
    ) {
        val sessionId = activeSessionId ?: return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val suffix = if (isPrimary) "primary" else "front"
        val target = LoopVaultStorage.createRecordingTarget(
            context = this,
            displayName = "LV_${stamp}_${suffix}.mp4",
            mimeType = "video/mp4"
        )
        val pfd = LoopVaultStorage.openWritableDescriptor(this, target)
        if (pfd == null) {
            LoopVaultStorage.delete(this, target.location)
            Log.e(TAG, "Unable to open writable file descriptor for ${target.displayName}")
            if (isPrimary) {
                LoopCaptureState.update { it.copy(statusError = "Unable to create recording file in ${LoopVaultStorage.rootFolderLabel(this)}.") }
                stopCaptureLoop()
            } else if (dualPair != null) {
                if (!dualPair.secondarySegIdDeferred.isCompleted) {
                    dualPair.secondarySegIdDeferred.complete(-1L)
                }
                serviceScope.launch { onDualLegDone(dualPair, isPrimary = false, hadError = true) }
            }
            return
        }

        val outputOptions = FileDescriptorOutputOptions.Builder(pfd).build()
        // In dual-camera mode, rear captures the single live mic stream; front records video-only and
        // gets the exact AAC audio track merged losslessly via MediaExtractor+MediaMuxer after finalize.
        // Always reassign PendingRecording because CameraX builder methods are immutable.
        val attachAudio = hasMicPermission() && isPrimary
        val basePending = capture.output.prepareRecording(this, outputOptions)
        val pending = if (attachAudio) {
            basePending.withAudioEnabled()
        } else {
            basePending
        }

        if (isPrimary) {
            segmentStartMs = System.currentTimeMillis()
            segmentPeakDb = 0.0
            segmentDbSum = 0.0
            segmentDbSamples = 0L
            activeSegmentTarget = target
            dualPair?.primaryTarget = target
        } else {
            activeSecondaryTarget = target
            dualPair?.secondaryTarget = target
        }

        val insertedSegIdDeferred = when {
            dualPair != null && isPrimary -> dualPair.primarySegIdDeferred
            dualPair != null && !isPrimary -> dualPair.secondarySegIdDeferred
            else -> CompletableDeferred()
        }

        serviceScope.launch {
            val segId = container.repository.insertSegment(
                MediaSegment(
                    sessionId = sessionId,
                    filePath = target.location,
                    mimeType = "video/mp4",
                    startTimeMs = System.currentTimeMillis(),
                    isRecording = true,
                    captureMode = effectiveMode.name,
                    lensLabel = lensLabel,
                    micLabel = when {
                        attachAudio -> effectiveMicLabel
                        dualPair != null && hasMicPermission() -> "$effectiveMicLabel (merging)"
                        else -> "No audio"
                    }
                )
            )
            insertedSegIdDeferred.complete(segId)
            if (isPrimary) {
                activeSegmentId = segId
                segmentsInSession++
                LoopCaptureState.update { it.copy(activeSegmentId = segId) }
            } else {
                activeSecondarySegmentId = segId
            }
        }

        val recording = try {
            pending.start(ContextCompat.getMainExecutor(this)) { event ->
                when (event) {
                    is VideoRecordEvent.Status -> {
                        val now = System.currentTimeMillis()
                        val bytes = event.recordingStats.numBytesRecorded
                        val durNs = event.recordingStats.recordedDurationNanos
                        if (isPrimary) {
                            val amp = event.recordingStats.audioStats.audioAmplitude
                            val db = amplitudeToDb(amp)
                            recordDbSample(db)
                            if (bytes > primaryLastBytes || durNs > primaryLastDurationNs) {
                                primaryLastBytes = bytes
                                primaryLastDurationNs = durNs
                                primaryLastAdvanceMs = now
                            }
                            LoopCaptureState.update {
                                it.copy(
                                    primaryBytesRecorded = bytes,
                                    primaryActive = (now - primaryLastAdvanceMs) < 3_000L
                                )
                            }
                        } else {
                            if (bytes > secondaryLastBytes || durNs > secondaryLastDurationNs) {
                                secondaryLastBytes = bytes
                                secondaryLastDurationNs = durNs
                                secondaryLastAdvanceMs = now
                            }
                            LoopCaptureState.update {
                                it.copy(
                                    secondaryBytesRecorded = bytes,
                                    secondaryActive = (now - secondaryLastAdvanceMs) < 3_000L
                                )
                            }
                        }
                    }
                    is VideoRecordEvent.Finalize -> {
                        try {
                            pfd.close()
                        } catch (_: Exception) {
                        }
                        LoopVaultStorage.finalizePending(applicationContext, target)
                        val errorMsg = if (event.hasError()) {
                            "Finalize code ${event.error}"
                        } else null
                        val capturedPeak = if (isPrimary) segmentPeakDb else 0.0
                        val capturedAvg = if (isPrimary && segmentDbSamples > 0) segmentDbSum / segmentDbSamples else 0.0

                        serviceScope.launch {
                            val segIdToFinalize = insertedSegIdDeferred.await().takeIf { it > 0L }
                            finalizeSegmentInDb(
                                segmentId = segIdToFinalize,
                                target = target,
                                peakDb = capturedPeak,
                                avgDb = capturedAvg,
                                errorMsg = errorMsg
                            )

                            if (dualPair != null) {
                                onDualLegDone(dualPair, isPrimary = isPrimary, hadError = event.hasError())
                            } else if (isPrimary && shouldContinueLoop && !pausedForCall) {
                                if (event.hasError()) delay(800L)
                                startPipelineAndSegment(forceRebind = event.hasError())
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            try {
                pfd.close()
            } catch (_: Exception) {
            }
            LoopVaultStorage.delete(this, target.location)
            Log.e(TAG, "Video recording start failed", e)
            if (isPrimary) {
                LoopCaptureState.update { it.copy(statusError = "Recording failed: ${e.localizedMessage}") }
                stopCaptureLoop()
            } else if (dualPair != null) {
                if (!dualPair.secondarySegIdDeferred.isCompleted) {
                    dualPair.secondarySegIdDeferred.complete(-1L)
                }
                serviceScope.launch { onDualLegDone(dualPair, isPrimary = false, hadError = true) }
            }
            return
        }

        if (isPrimary) {
            activeRecording = recording
        } else {
            activeSecondaryRecording = recording
        }
    }

    private suspend fun onDualLegDone(dualPair: DualPairState, isPrimary: Boolean, hadError: Boolean) {
        if (isPrimary) {
            dualPair.primaryDone = true
            dualPair.primaryError = dualPair.primaryError || hadError
        } else {
            dualPair.secondaryDone = true
            dualPair.secondaryError = dualPair.secondaryError || hadError
        }
        if (dualPair.primaryDone && dualPair.secondaryDone && !dualPair.mergeHandled) {
            dualPair.mergeHandled = true
            if (activeDualPair === dualPair) activeDualPair = null
            inFlightMerges.add(dualPair.mergeCompleted)
            val mergeJob = mergeScope.launch {
                try {
                    mergeDualAudioIfAvailable(dualPair)
                } finally {
                    inFlightMerges.remove(dualPair.mergeCompleted)
                }
            }
            if (shouldContinueLoop && !pausedForCall) {
                mergeJob.invokeOnCompletion {
                    if (shouldContinueLoop && !pausedForCall) {
                        serviceScope.launch {
                            val shouldRebind = dualPair.primaryError || dualPair.secondaryError || pendingStallRebind
                            pendingStallRebind = false
                            if (shouldRebind) delay(800L)
                            if (shouldContinueLoop && !pausedForCall) {
                                startPipelineAndSegment(forceRebind = shouldRebind)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun mergeDualAudioIfAvailable(pair: DualPairState) {
        try {
            if (!hasMicPermission()) return
            val priTarget = pair.primaryTarget ?: return
            val secTarget = pair.secondaryTarget ?: return
            val secSegId = pair.secondarySegIdDeferred.await().takeIf { it > 0L } ?: return
            val priSegId = pair.primarySegIdDeferred.await().takeIf { it > 0L }

            withContext(Dispatchers.IO) {
                val priSize = LoopVaultStorage.byteSize(applicationContext, priTarget.location)
                val secSize = LoopVaultStorage.byteSize(applicationContext, secTarget.location)
                if (priSize <= 0L || secSize <= 0L) return@withContext

                val existingSec = container.repository.getSegmentById(secSegId) ?: return@withContext
                val priReport = VideoIntegrityValidator.validateSingleFile(
                    context = applicationContext,
                    location = priTarget.location,
                    expectVideo = true,
                    requestedDurationMs = existingSec.requestedDurationMs
                )
                val secReport = VideoIntegrityValidator.validateSingleFile(
                    context = applicationContext,
                    location = secTarget.location,
                    expectVideo = true,
                    requestedDurationMs = existingSec.requestedDurationMs
                )

                // Case B: Detect pre-merge defects in the original camera recordings.
                if (!secReport.isPlayableVideo) {
                    val detail = "Case B (source truncated/corrupt before merge): ${secReport.diagnosisNote}"
                    container.repository.updateSegment(
                        existingSec.copy(
                            durationMs = secReport.actualVideoDurationMs,
                            actualVideoDurationMs = secReport.actualVideoDurationMs,
                            actualAudioDurationMs = secReport.actualAudioDurationMs,
                            integrityStatus = "CORRUPT",
                            integrityDetail = detail,
                            micLabel = "Video incomplete (merge skipped)"
                        )
                    )
                    container.repository.logEvent(
                        type = EventType.HARDWARE_FALLBACK,
                        title = "Front source video invalid before merge",
                        detail = detail,
                        sessionId = pair.sessionId,
                        segmentId = secSegId
                    )
                    return@withContext
                }

                if (!priReport.hasAudioTrack || priReport.audioDurationUs <= 0L) {
                    val detail = "Primary rear clip (${priSegId ?: "?"}) has no valid audio track; original front video kept."
                    container.repository.updateSegment(
                        existingSec.copy(
                            integrityStatus = "MERGE_FAILED",
                            integrityDetail = detail,
                            micLabel = "Video only (no rear audio)"
                        )
                    )
                    container.repository.logEvent(
                        type = EventType.HARDWARE_FALLBACK,
                        title = "Front video audio merge skipped",
                        detail = detail,
                        sessionId = pair.sessionId,
                        segmentId = secSegId
                    )
                    return@withContext
                }

                val mergedName = secTarget.displayName.replace("_front.mp4", "_front_audio.mp4")
                    .let { if (it == secTarget.displayName) "merged_${secTarget.displayName}" else it }

                val segDateKey = ActivityClassifier.dateKeyOf(existingSec.startTimeMs)
                var latestMergeSuccess: AudioTrackMerger.MergeResult.Success? = null
                val outcome = AudioTrackMerger.executeSafeNonDestructiveReplacement(
                    originalLocation = secTarget.location,
                    mergeCandidate = {
                        when (
                            val res = AudioTrackMerger.mergeAudioIntoVideo(
                                context = applicationContext,
                                videoSourceLocation = secTarget.location,
                                audioSourceLocation = priTarget.location,
                                outputDisplayName = mergedName,
                                dateKey = segDateKey
                            )
                        ) {
                            is AudioTrackMerger.MergeResult.Success -> {
                                latestMergeSuccess = res
                                res.target.location to null
                            }
                            is AudioTrackMerger.MergeResult.Failure -> {
                                null to res.reason
                            }
                        }
                    },
                    validateCandidate = { candidateLocation ->
                        val (_, comparison) = VideoIntegrityValidator.validateMergedAgainstOriginal(
                            context = applicationContext,
                            originalReport = secReport,
                            mergedLocation = candidateLocation
                        )
                        comparison
                    },
                    commitAndVerifyDb = { candidateLocation ->
                        val success = latestMergeSuccess
                            ?: return@executeSafeNonDestructiveReplacement false
                        val candidateBytes = LoopVaultStorage.byteSize(applicationContext, candidateLocation)
                        if (candidateBytes <= 0L) return@executeSafeNonDestructiveReplacement false
                        val freshSec = container.repository.getSegmentById(secSegId)
                            ?: return@executeSafeNonDestructiveReplacement false
                        val updated = freshSec.copy(
                            filePath = candidateLocation,
                            byteSize = candidateBytes,
                            durationMs = success.videoTiming.durationMs,
                            actualVideoDurationMs = success.videoTiming.durationMs,
                            actualAudioDurationMs = success.audioDurationUs / 1_000L,
                            integrityStatus = "VERIFIED",
                            integrityDetail = "Merged & verified (${success.videoTiming.sampleCount} frames, ${success.videoTiming.syncFrameCount} keyframes" +
                                (if (success.videoTiming.hasOutOfOrderBFrames) ", B-frames preserved" else "") + ")",
                            micLabel = "${pair.micLabel} (merged)"
                        )
                        container.repository.updateSegment(updated)
                        val confirmed = container.repository.getSegmentById(secSegId)
                        confirmed?.filePath == candidateLocation
                    },
                    isInActivePlayback = { location ->
                        LoopCaptureState.isLocationInActivePlayback(location)
                    },
                    deleteFile = { location ->
                        LoopVaultStorage.delete(applicationContext, location)
                    },
                    fileSize = { location ->
                        LoopVaultStorage.byteSize(applicationContext, location)
                    },
                    defaultVideoTiming = secReport.videoTiming!!,
                    defaultAudioDurationUs = priReport.audioDurationUs
                )

                when (outcome) {
                    is AudioTrackMerger.SafeReplacementOutcome.Replaced -> {
                        val settings = container.settingsRepository.getCurrent()
                        if (settings.autoExportDailyCsv) {
                            container.csvExporter.exportDate(segDateKey)
                        }
                        if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                            DriveSyncScheduler.enqueueImmediateOrConstrained(applicationContext, settings)
                        }
                    }
                    is AudioTrackMerger.SafeReplacementOutcome.KeptOriginal -> {
                        val diagnosisPrefix = when (outcome.diagnosis) {
                            DualCaptureDiagnosis.REMUX_DEFECT -> "Case A (remux rejected): "
                            DualCaptureDiagnosis.SOURCE_TRUNCATED -> "Case B (source truncated): "
                            else -> ""
                        }
                        val fullReason = "$diagnosisPrefix${outcome.reason}"
                        val freshSec = container.repository.getSegmentById(secSegId) ?: existingSec
                        container.repository.updateSegment(
                            freshSec.copy(
                                integrityStatus = "MERGE_FAILED",
                                integrityDetail = fullReason,
                                micLabel = "Video only (merge failed)"
                            )
                        )
                        container.repository.logEvent(
                            type = EventType.HARDWARE_FALLBACK,
                            title = "Front video kept — merge rejected",
                            detail = fullReason,
                            sessionId = pair.sessionId,
                            segmentId = secSegId
                        )
                    }
                }
            }
        } finally {
            if (!pair.mergeCompleted.isCompleted) {
                pair.mergeCompleted.complete(Unit)
            }
        }
    }

    private fun startAudioOnlySegment() {
        val sessionId = activeSessionId ?: return
        if (!hasMicPermission()) {
            LoopCaptureState.update { it.copy(statusError = "Microphone permission is required.") }
            stopCaptureLoop()
            return
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val target = LoopVaultStorage.createRecordingTarget(
            context = this,
            displayName = "LV_${stamp}_audio.m4a",
            mimeType = "audio/mp4"
        )

        segmentStartMs = System.currentTimeMillis()
        segmentPeakDb = 0.0
        segmentDbSum = 0.0
        segmentDbSamples = 0L
        activeSegmentTarget = target

        val pfd = if (target.uri != null) {
            LoopVaultStorage.openWritableDescriptor(this, target)
        } else null
        if (target.uri != null && pfd == null) {
            LoopVaultStorage.delete(this, target.location)
            LoopCaptureState.update { it.copy(statusError = "Unable to create audio file in ${LoopVaultStorage.rootFolderLabel(this)}.") }
            stopCaptureLoop()
            return
        }
        activeAudioPfd = pfd

        try {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(24000)
                setAudioEncodingBitRate(48000)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // Allow foreground apps / Assistant (Gemini, ChatGPT) to claim mic focus cleanly.
                    setPrivacySensitive(false)
                }
                if (pfd != null) {
                    setOutputFile(pfd.fileDescriptor)
                } else {
                    setOutputFile(target.legacyFile!!.absolutePath)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HardwareProbe.findAudioDeviceById(applicationContext, currentSettings.preferredMicId)
                        ?.let { setPreferredDevice(it) }
                }
                prepare()
                start()
            }
            mediaRecorder = recorder

            serviceScope.launch {
                val segId = container.repository.insertSegment(
                    MediaSegment(
                        sessionId = sessionId,
                        filePath = target.location,
                        mimeType = "audio/mp4",
                        startTimeMs = segmentStartMs,
                        isRecording = true,
                        captureMode = CaptureMode.AUDIO_ONLY.name,
                        lensLabel = "Audio Only",
                        micLabel = effectiveMicLabel
                    )
                )
                activeSegmentId = segId
                segmentsInSession++
                LoopCaptureState.update { it.copy(activeSegmentId = segId) }
            }

            audioMeterJob?.cancel()
            audioMeterJob = serviceScope.launch {
                while (isActive && mediaRecorder != null && shouldContinueLoop) {
                    val maxAmp = try {
                        mediaRecorder?.maxAmplitude ?: 0
                    } catch (_: Exception) {
                        0
                    }
                    val normalized = (maxAmp / 32767.0).coerceIn(0.0, 1.0)
                    recordDbSample(amplitudeToDb(normalized))
                    delay(140L)
                }
            }
        } catch (e: Exception) {
            closeActiveAudioPfd()
            LoopVaultStorage.delete(this, target.location)
            Log.e(TAG, "Audio-only MediaRecorder failed", e)
            LoopCaptureState.update { it.copy(statusError = "Mic start failed: ${e.localizedMessage}") }
            stopCaptureLoop()
        }
    }

    private fun closeActiveAudioPfd() {
        val pfd = activeAudioPfd
        activeAudioPfd = null
        if (pfd != null) {
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopAudioSegmentAndRotate() {
        val segId = activeSegmentId
        val target = activeSegmentTarget
        val peak = segmentPeakDb
        val avg = if (segmentDbSamples > 0) segmentDbSum / segmentDbSamples else 0.0

        audioMeterJob?.cancel()
        audioMeterJob = null

        val recorder = mediaRecorder
        mediaRecorder = null
        var errorMsg: String? = null
        if (recorder != null) {
            try {
                recorder.stop()
            } catch (e: Exception) {
                errorMsg = e.localizedMessage
            } finally {
                try {
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }
        closeActiveAudioPfd()
        if (target != null) {
            LoopVaultStorage.finalizePending(applicationContext, target)
        }

        serviceScope.launch {
            finalizeSegmentInDb(segId, target, peak, avg, errorMsg)
            if (shouldContinueLoop) {
                startAudioOnlySegment()
            }
        }
    }

    private suspend fun finalizeSegmentInDb(
        segmentId: Long?,
        target: StorageTarget?,
        peakDb: Double,
        avgDb: Double,
        errorMsg: String?
    ) {
        if (segmentId == null) return
        withContext(Dispatchers.IO) {
            val existing = container.repository.getSegmentById(segmentId) ?: return@withContext
            val now = System.currentTimeMillis()
            val location = target?.location ?: existing.filePath
            val bytes = LoopVaultStorage.byteSize(applicationContext, location)
            val requestedDurationMs = max(0L, now - existing.startTimeMs)
            val isVideo = existing.mimeType.startsWith("video")
            val validation = VideoIntegrityValidator.validateSingleFile(
                context = applicationContext,
                location = location,
                expectVideo = isVideo,
                requestedDurationMs = requestedDurationMs
            )
            // Store actual media-track duration instead of wall-clock elapsed time.
            val actualDurationMs = if (isVideo) {
                validation.actualVideoDurationMs
            } else {
                validation.actualAudioDurationMs
            }
            val integrityStatus = when {
                errorMsg != null && validation.status == VideoHealthStatus.HEALTHY -> "INCOMPLETE"
                validation.status == VideoHealthStatus.HEALTHY -> "VERIFIED"
                validation.status == VideoHealthStatus.INCOMPLETE -> "INCOMPLETE"
                else -> "CORRUPT"
            }
            val integrityDetail = when {
                errorMsg != null && validation.diagnosisNote.isNotBlank() ->
                    "$errorMsg | ${validation.diagnosisNote}"
                else -> validation.diagnosisNote
            }
            val settings = container.settingsRepository.getCurrent()

            val shouldQueueDrive = settings.driveAutoUpload &&
                !settings.driveAccountEmail.isNullOrBlank() &&
                bytes > 0L

            val updated = existing.copy(
                endTimeMs = now,
                durationMs = actualDurationMs,
                requestedDurationMs = requestedDurationMs,
                actualVideoDurationMs = validation.actualVideoDurationMs,
                actualAudioDurationMs = validation.actualAudioDurationMs,
                integrityStatus = integrityStatus,
                integrityDetail = integrityDetail,
                byteSize = bytes,
                peakDb = peakDb,
                avgDb = avgDb,
                isRecording = false,
                uploadStatus = if (shouldQueueDrive) UploadStatus.QUEUED.name else UploadStatus.LOCAL_ONLY.name,
                lastError = errorMsg
            )
            container.repository.updateSegment(updated)
            if (isVideo && (validation.status == VideoHealthStatus.INCOMPLETE || validation.status == VideoHealthStatus.CORRUPT)) {
                container.repository.logEvent(
                    type = EventType.HARDWARE_FALLBACK,
                    title = "Recording incomplete (${existing.lensLabel})",
                    detail = "Case B — Requested=${requestedDurationMs}ms, ActualVideo=${validation.actualVideoDurationMs}ms. ${validation.diagnosisNote}",
                    sessionId = existing.sessionId,
                    segmentId = segmentId
                )
            }
            container.repository.enforceRollingBuffer(settings)
            if (settings.autoExportDailyCsv) {
                val dateKey = ActivityClassifier.dateKeyOf(existing.startTimeMs)
                container.csvExporter.exportDate(dateKey)
            }
            if (shouldQueueDrive) {
                DriveSyncScheduler.scheduleDailyUpload(applicationContext, settings)
                DriveSyncScheduler.enqueueImmediateOrConstrained(applicationContext, settings)
            }
        }
    }

    private fun startTelemetryTicker() {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (isActive && shouldContinueLoop) {
                val now = System.currentTimeMillis()
                val sessionElapsed = now - sessionStartMs
                val segmentElapsed = if (segmentStartMs > 0L) now - segmentStartMs else 0L
                val targetMs = currentSettings.segmentMinutes * 60_000L

                LoopCaptureState.update {
                    it.copy(
                        sessionElapsedMs = sessionElapsed,
                        segmentElapsedMs = segmentElapsed,
                        segmentTargetMs = targetMs,
                        primaryActive = if (primaryLastAdvanceMs > 0L) (now - primaryLastAdvanceMs) < 3_000L else false,
                        secondaryActive = if (secondaryLastAdvanceMs > 0L) (now - secondaryLastAdvanceMs) < 3_000L else false
                    )
                }

                checkPhoneCallState()

                // Auto-recover if the front camera stalls in dual mode while rear keeps writing frames.
                if (!pausedForCall &&
                    effectiveMode == CaptureMode.DUAL_VIDEO &&
                    activeDualPair != null &&
                    segmentStartMs > 0L &&
                    segmentElapsed > 6_000L &&
                    !pendingStallRebind
                ) {
                    val rearFlowing = (now - primaryLastAdvanceMs) < 3_000L
                    val frontStalled = (now - secondaryLastAdvanceMs) > 6_000L
                    if (rearFlowing && frontStalled && dualStallRecoveries < 2) {
                        dualStallRecoveries++
                        forceDualLowQuality = true
                        pendingStallRebind = true
                        serviceScope.launch {
                            container.repository.logEvent(
                                type = EventType.HARDWARE_FALLBACK,
                                title = "Front camera stalled — recovering",
                                detail = "Front video stopped advancing frames; rebinding dual cameras at SD+SD without preview streams (attempt $dualStallRecoveries/2).",
                                sessionId = activeSessionId
                            )
                        }
                        rotateSegment()
                    }
                }

                if (!pausedForCall && segmentStartMs > 0L && segmentElapsed >= targetMs) {
                    rotateSegment()
                }
                delay(500L)
            }
        }
    }

    private fun startLocationTicker() {
        locationLogJob?.cancel()
        locationLogJob = serviceScope.launch {
            while (isActive && shouldContinueLoop) {
                delay(LocationLogScheduler.INTERVAL_MS)
                if (!isActive || !shouldContinueLoop) break
                val settings = container.settingsRepository.getCurrent()
                if (settings.logLocationEnabled && LocationSnapshotCollector.hasLocationPermission(applicationContext)) {
                    LocationSnapshotCollector.captureSnapshot(applicationContext, "Scheduled (30m)")?.let {
                        container.repository.insertLocationLog(it)
                        if (settings.autoExportDailyCsv) {
                            container.csvExporter.exportDate(it.dateKey)
                        }
                    }
                }
            }
        }
    }

    private fun checkPhoneCallState() {
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val callActive = mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION

        if (callActive && !wasCallActive) {
            wasCallActive = true
            if (effectiveMode == CaptureMode.AUDIO_ONLY) {
                pausedForCall = true
                audioMeterJob?.cancel()
                audioMeterJob = null
                val segId = activeSegmentId
                val target = activeSegmentTarget
                val peak = segmentPeakDb
                val avg = if (segmentDbSamples > 0) segmentDbSum / segmentDbSamples else 0.0
                val recorder = mediaRecorder
                mediaRecorder = null
                if (recorder != null) {
                    try {
                        recorder.stop()
                    } catch (_: Exception) {
                    } finally {
                        try {
                            recorder.release()
                        } catch (_: Exception) {
                        }
                    }
                }
                closeActiveAudioPfd()
                if (target != null) {
                    LoopVaultStorage.finalizePending(applicationContext, target)
                }
                serviceScope.launch {
                    finalizeSegmentInDb(segId, target, peak, avg, null)
                    container.repository.logEvent(
                        type = EventType.HARDWARE_FALLBACK,
                        title = "Paused during phone call",
                        detail = "Android reserves the microphone during calls. Capture resumes automatically when the call ends.",
                        sessionId = activeSessionId
                    )
                }
            } else {
                serviceScope.launch {
                    container.repository.logEvent(
                        type = EventType.HARDWARE_FALLBACK,
                        title = "Phone call active",
                        detail = "Android may silence or reserve the microphone until the call ends.",
                        sessionId = activeSessionId
                    )
                }
            }
            LoopCaptureState.update {
                it.copy(
                    isFallbackActive = true,
                    fallbackReason = "Phone call active — Android holds call audio; capture resumes automatically afterward."
                )
            }
        } else if (!callActive && wasCallActive) {
            wasCallActive = false
            LoopCaptureState.update {
                it.copy(
                    isFallbackActive = fallbackReason != null,
                    fallbackReason = fallbackReason
                )
            }
            if (pausedForCall && shouldContinueLoop) {
                pausedForCall = false
                serviceScope.launch {
                    container.repository.logEvent(
                        type = EventType.SESSION_START,
                        title = "Resumed after phone call",
                        detail = "Microphone capture restarted automatically on $effectiveMicLabel.",
                        sessionId = activeSessionId
                    )
                    startAudioOnlySegment()
                }
            }
        }
    }

    private fun resolvePreferredOrBestMicLabel(caps: com.example.data.model.HardwareCapabilities): String {
        if (currentSettings.preferredMicId >= 0) {
            caps.microphones.firstOrNull { it.id == currentSettings.preferredMicId }?.let { return it.label }
        }
        // Prefer external headset/USB/Bluetooth mic automatically if connected.
        val external = caps.microphones.firstOrNull { !it.isInternal }
        return (external ?: caps.microphones.firstOrNull())?.label ?: "Default Mic"
    }

    private fun registerAudioDeviceCallback() {
        val am = audioManager ?: return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val micAdded = addedDevices?.any { it.isSource } == true
                if (!micAdded || !shouldContinueLoop) return
                handleAudioRouteChanged("External audio input connected")
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val micRemoved = removedDevices?.any { it.isSource } == true
                if (!micRemoved || !shouldContinueLoop) return
                handleAudioRouteChanged("Audio input disconnected; returned to available mic")
            }
        }
        audioDeviceCallback = callback
        am.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    private fun unregisterAudioDeviceCallback() {
        val cb = audioDeviceCallback ?: return
        audioDeviceCallback = null
        try {
            audioManager?.unregisterAudioDeviceCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun registerAudioRecordingCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val am = audioManager ?: return
        val cb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                if (!shouldContinueLoop || configs == null) return
                val ownConfig = configs.firstOrNull { it.clientAudioSource == MediaRecorder.AudioSource.MIC || it.clientAudioSource == MediaRecorder.AudioSource.CAMCORDER }
                    ?: return
                val silenced = ownConfig.isClientSilenced
                if (silenced == isMicSilencedByOs) return
                isMicSilencedByOs = silenced
                if (silenced) {
                    LoopCaptureState.update {
                        it.copy(
                            isFallbackActive = true,
                            fallbackReason = "Mic temporarily in use by another app — resumes automatically afterward."
                        )
                    }
                    serviceScope.launch {
                        container.repository.logEvent(
                            type = EventType.HARDWARE_FALLBACK,
                            title = "Mic shared with foreground app",
                            detail = "Android gave microphone priority to the active app; background recording remains alive and resumes automatically.",
                            sessionId = activeSessionId
                        )
                    }
                } else {
                    LoopCaptureState.update {
                        it.copy(
                            isFallbackActive = fallbackReason != null,
                            fallbackReason = fallbackReason
                        )
                    }
                }
            }
        }
        audioRecordingCallback = cb
        am.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
    }

    private fun unregisterAudioRecordingCallback() {
        val cb = audioRecordingCallback ?: return
        audioRecordingCallback = null
        try {
            audioManager?.unregisterAudioRecordingCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun handleAudioRouteChanged(reason: String) {
        serviceScope.launch {
            val caps = HardwareProbe.probe(applicationContext)
            val newMic = resolvePreferredOrBestMicLabel(caps)
            val changed = newMic != effectiveMicLabel
            effectiveMicLabel = newMic
            LoopCaptureState.update { it.copy(effectiveMicLabel = newMic) }
            if (changed) {
                container.repository.logEvent(
                    type = EventType.MODE_SWITCH,
                    title = "Microphone changed",
                    detail = "$reason · Active input: $newMic.",
                    sessionId = activeSessionId
                )
            }
            // In auto audio-only mode, rotate cleanly so MediaRecorder adopts/recovers the active route.
            if (changed && !pausedForCall && effectiveMode == CaptureMode.AUDIO_ONLY && currentSettings.preferredMicId == -1) {
                stopAudioSegmentAndRotate()
            }
        }
    }

    private fun rotateSegment() {
        if (effectiveMode == CaptureMode.AUDIO_ONLY) {
            stopAudioSegmentAndRotate()
        } else {
            val rec = activeRecording
            val secRec = activeSecondaryRecording
            activeRecording = null
            activeSecondaryRecording = null
            segmentStartMs = 0L
            secRec?.stop()
            rec?.stop()
        }
    }

    private fun recordDbSample(db: Double) {
        if (db > segmentPeakDb) segmentPeakDb = db
        segmentDbSum += db
        segmentDbSamples++
        val normalizedWave = (db / 96.0).toFloat().coerceIn(0.04f, 1.0f)

        LoopCaptureState.update { prev ->
            val nextWave = (prev.recentWaveform.drop(1) + normalizedWave)
            prev.copy(
                currentDb = db,
                peakDb = max(prev.peakDb, db),
                recentWaveform = nextWave
            )
        }
    }

    private fun amplitudeToDb(amplitude: Double): Double {
        if (amplitude <= 0.0001) return 18.0
        val dbFs = 20.0 * log10(amplitude.coerceIn(0.0001, 1.0))
        return (dbFs + 96.0).coerceIn(18.0, 96.0)
    }

    private fun handleQuickLock() {
        serviceScope.launch {
            container.repository.lockLatestClips()
            val settings = container.settingsRepository.getCurrent()
            if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                DriveSyncScheduler.enqueueImmediateOrConstrained(applicationContext, settings)
            }
        }
    }

    private fun stopCaptureLoop() {
        if (!shouldContinueLoop) {
            stopSelf()
            return
        }
        shouldContinueLoop = false
        pausedForCall = false
        wasCallActive = false
        timerJob?.cancel()
        timerJob = null
        locationLogJob?.cancel()
        locationLogJob = null
        audioMeterJob?.cancel()
        audioMeterJob = null

        val closingSessionId = activeSessionId
        val closingSegmentCount = segmentsInSession
        val segId = activeSegmentId
        val target = activeSegmentTarget
        val peak = segmentPeakDb
        val avg = if (segmentDbSamples > 0) segmentDbSum / segmentDbSamples else 0.0
        val pendingDualPair = activeDualPair

        val wasAudioOnly = effectiveMode == CaptureMode.AUDIO_ONLY
        if (pendingDualPair != null) {
            try {
                activeSecondaryRecording?.stop()
            } catch (_: Exception) {
            }
            activeSecondaryRecording = null
            try {
                activeRecording?.stop()
            } catch (_: Exception) {
            }
            activeRecording = null
        } else {
            teardownCaptureHardware()
        }
        if (wasAudioOnly && target != null) {
            LoopVaultStorage.finalizePending(applicationContext, target)
        }

        serviceScope.launch {
            try {
                container.settingsRepository.updateCaptureDesired(false)
                // Wait generously for both the just-stopped dual pair AND any prior rotating merge
                // so the last front video always finishes getting its rear audio merged before stopSelf().
                val pendingList = synchronized(inFlightMerges) {
                    buildList {
                        if (pendingDualPair != null) add(pendingDualPair.mergeCompleted)
                        addAll(inFlightMerges)
                    }.distinct()
                }
                if (pendingList.isNotEmpty()) {
                    withTimeoutOrNull(180_000L) {
                        pendingList.forEach { it.await() }
                    }
                    teardownCaptureHardware()
                }
                if (wasAudioOnly) {
                    finalizeSegmentInDb(segId, target, peak, avg, null)
                }
                if (closingSessionId != null) {
                    container.repository.closeSession(closingSessionId, closingSegmentCount)
                    container.repository.logEvent(
                        type = EventType.SESSION_STOP,
                        title = "Loop capture stopped",
                        detail = "Recorded $closingSegmentCount segment(s) in session #$closingSessionId.",
                        sessionId = closingSessionId
                    )
                }
                val settings = container.settingsRepository.getCurrent()
                if (settings.autoExportDailyCsv) {
                    container.csvExporter.exportDate(ActivityClassifier.dateKeyOf(System.currentTimeMillis()))
                }
                if (settings.driveAutoUpload && !settings.driveAccountEmail.isNullOrBlank()) {
                    DriveSyncScheduler.enqueueImmediateOrConstrained(applicationContext, settings)
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                LoopCaptureState.resetToStandby()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun teardownCaptureHardware() {
        try {
            activeSecondaryRecording?.stop()
        } catch (_: Exception) {
        }
        activeSecondaryRecording = null

        try {
            activeRecording?.stop()
        } catch (_: Exception) {
        }
        activeRecording = null

        val recorder = mediaRecorder
        mediaRecorder = null
        if (recorder != null) {
            try {
                recorder.stop()
            } catch (_: Exception) {
            } finally {
                try {
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }
        closeActiveAudioPfd()

        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        isPipelineBound = false
        boundEffectiveMode = null
        primaryPreview = null
        secondaryPreview = null
        videoCapture = null
        secondaryVideoCapture = null
    }

    private fun promoteToForeground(mode: CaptureMode, hasCam: Boolean, hasMic: Boolean) {
        val notification = buildNotification("Starting ${mode.shortLabel} loop…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var type = 0
            if (hasCam && mode != CaptureMode.AUDIO_ONLY) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (hasMic) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (LocationSnapshotCollector.hasLocationPermission(this)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotificationText() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification("Background service active"))
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_rec)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(subtitle)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LoopVault::CaptureLoop").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }
}
