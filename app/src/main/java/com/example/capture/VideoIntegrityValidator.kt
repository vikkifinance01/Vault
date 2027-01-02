package com.example.capture

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.example.data.storage.LoopVaultStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.abs

enum class VideoHealthStatus {
    HEALTHY,
    INCOMPLETE,
    CORRUPT,
    MISSING
}

enum class DualCaptureDiagnosis {
    ALL_HEALTHY,
    /** Case A: Originals are healthy, but merged MP4 has a remux/timing/audio defect. */
    REMUX_DEFECT,
    /** Case B: Original video already contains a truncated or corrupt video track before merging. */
    SOURCE_TRUNCATED,
    /** Case C: Both original and merged files are healthy; freeze is in the in-app playback lifecycle. */
    PLAYBACK_LIFECYCLE
}

data class VideoTimingSummary(
    val sampleCount: Int,
    val syncFrameCount: Int,
    val minPtsUs: Long,
    val maxPtsUs: Long,
    val estimatedLastFrameDurationUs: Long,
    val duplicatePtsCount: Int,
    val maxGapUs: Long,
    val hasOutOfOrderBFrames: Boolean,
    val declaredContainerDurationUs: Long? = null
) {
    val presentationSpanUs: Long
        get() = (maxPtsUs - minPtsUs).coerceAtLeast(0L)

    /** Actual presentation duration computed strictly from encoded video timestamps + final frame duration. */
    val durationUs: Long
        get() = if (sampleCount <= 0) 0L else presentationSpanUs + estimatedLastFrameDurationUs

    val durationMs: Long
        get() = durationUs / 1_000L
}

data class VideoValidationReport(
    val location: String,
    val status: VideoHealthStatus,
    val mimeType: String = "",
    val rotationDegrees: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val byteSize: Long = 0L,
    val hasVideoTrack: Boolean = false,
    val hasAudioTrack: Boolean = false,
    val videoTiming: VideoTimingSummary? = null,
    val audioDurationUs: Long = 0L,
    val decodeCheckPerformed: Boolean = false,
    val decodeCheckPassed: Boolean? = null,
    val issues: List<String> = emptyList(),
    val diagnosisNote: String = ""
) {
    val isPlayableVideo: Boolean
        get() = hasVideoTrack && (videoTiming?.sampleCount ?: 0) > 0 && status != VideoHealthStatus.CORRUPT && status != VideoHealthStatus.MISSING

    val actualVideoDurationMs: Long
        get() = videoTiming?.durationMs ?: 0L

    val actualAudioDurationMs: Long
        get() = audioDurationUs / 1_000L
}

data class MergeComparisonResult(
    val isValid: Boolean,
    val diagnosis: DualCaptureDiagnosis,
    val issues: List<String>
)

/**
 * Pure Kotlin timing and diagnostic logic (JVM-testable without hardware codecs).
 */
object MediaTimelineAnalyzer {
    const val DEFAULT_FRAME_DURATION_US = 33_333L
    private const val MIN_REASONABLE_FRAME_US = 16_666L
    private const val MAX_REASONABLE_FRAME_US = 100_000L
    const val MAX_TIMELINE_GAP_US = 1_500_000L
    const val MAX_AUDIO_TAIL_TOLERANCE_US = 250_000L
    const val SPAN_DRIFT_TOLERANCE_US = 1_500L

    /**
     * Analyzes raw decode-order presentation timestamps (in microseconds) without sorting
     * or modifying encoded order. Properly handles B-frames where decode order != presentation order.
     */
    fun analyzeVideoTimestamps(
        rawDecodeOrderPtsUs: List<Long>,
        syncFrameCount: Int,
        declaredContainerDurationUs: Long? = null
    ): VideoTimingSummary {
        if (rawDecodeOrderPtsUs.isEmpty()) {
            return VideoTimingSummary(
                sampleCount = 0,
                syncFrameCount = 0,
                minPtsUs = 0L,
                maxPtsUs = 0L,
                estimatedLastFrameDurationUs = 0L,
                duplicatePtsCount = 0,
                maxGapUs = 0L,
                hasOutOfOrderBFrames = false,
                declaredContainerDurationUs = declaredContainerDurationUs
            )
        }

        var minPts = Long.MAX_VALUE
        var maxPts = Long.MIN_VALUE
        var prevDecodePts = rawDecodeOrderPtsUs.first()
        var hasOutOfOrder = false

        for (i in rawDecodeOrderPtsUs.indices) {
            val pts = rawDecodeOrderPtsUs[i]
            if (pts < minPts) minPts = pts
            if (pts > maxPts) maxPts = pts
            if (i > 0 && pts < prevDecodePts) {
                hasOutOfOrder = true
            }
            prevDecodePts = pts
        }

        // Analyze gaps & duplicates in presentation order (copy only for metrics; never alters output mux order).
        val sortedPts = rawDecodeOrderPtsUs.sorted()
        var duplicateCount = 0
        var maxGapUs = 0L
        val positiveDeltas = ArrayList<Long>(sortedPts.size)
        for (i in 1 until sortedPts.size) {
            val delta = sortedPts[i] - sortedPts[i - 1]
            if (delta == 0L) {
                duplicateCount++
            } else if (delta > 0L) {
                positiveDeltas.add(delta)
                if (delta > maxGapUs) maxGapUs = delta
            }
        }

        val estimatedLastFrameUs = estimateFrameDurationUs(positiveDeltas)

        return VideoTimingSummary(
            sampleCount = rawDecodeOrderPtsUs.size,
            syncFrameCount = syncFrameCount,
            minPtsUs = minPts,
            maxPtsUs = maxPts,
            estimatedLastFrameDurationUs = estimatedLastFrameUs,
            duplicatePtsCount = duplicateCount,
            maxGapUs = maxGapUs,
            hasOutOfOrderBFrames = hasOutOfOrder,
            declaredContainerDurationUs = declaredContainerDurationUs
        )
    }

    /**
     * Applies a single constant offset so timestamps remain non-negative while preserving
     * exact relative sample timing and B-frame reordering. Never clamps individual frames.
     */
    fun normalizePtsWithOrigin(rawPtsUs: Long, originPtsUs: Long): Long =
        rawPtsUs - originPtsUs

    /**
     * Returns the maximum allowed audio presentation timestamp aligned to actual video duration.
     * Never uses wall-clock recording time and never exceeds video duration.
     */
    fun computeAudioCutoffUs(videoTiming: VideoTimingSummary): Long =
        videoTiming.durationUs

    fun estimateFrameDurationUs(positiveDeltasUs: List<Long>): Long {
        if (positiveDeltasUs.isEmpty()) return DEFAULT_FRAME_DURATION_US
        val sorted = positiveDeltasUs.sorted()
        val median = sorted[sorted.size / 2]
        return median.coerceIn(MIN_REASONABLE_FRAME_US, MAX_REASONABLE_FRAME_US)
    }

    /**
     * Verifies a merged MP4 candidate against its original video source without rejecting
     * naturally stationary scenes.
     */
    fun compareMergedAgainstOriginal(
        original: VideoValidationReport,
        merged: VideoValidationReport
    ): MergeComparisonResult {
        val issues = mutableListOf<String>()

        if (!original.hasVideoTrack || original.videoTiming == null || original.videoTiming.sampleCount <= 0) {
            return MergeComparisonResult(
                isValid = false,
                diagnosis = DualCaptureDiagnosis.SOURCE_TRUNCATED,
                issues = listOf("Original video track is missing or contains no encoded frames.")
            )
        }

        if (merged.status == VideoHealthStatus.MISSING || merged.byteSize <= 0L) {
            return MergeComparisonResult(
                isValid = false,
                diagnosis = DualCaptureDiagnosis.REMUX_DEFECT,
                issues = listOf("Merged candidate file is missing or empty.")
            )
        }

        if (!merged.hasVideoTrack || merged.videoTiming == null || merged.videoTiming.sampleCount <= 0) {
            issues.add("Merged candidate is missing a valid video track.")
        }
        if (!merged.hasAudioTrack || merged.audioDurationUs <= 0L) {
            issues.add("Merged candidate is missing a valid audio track.")
        }

        val origTiming = original.videoTiming
        val mergedTiming = merged.videoTiming
        if (mergedTiming != null && mergedTiming.sampleCount > 0) {
            if (mergedTiming.sampleCount != origTiming.sampleCount) {
                issues.add(
                    "Video sample count changed during merge (original=${origTiming.sampleCount}, merged=${mergedTiming.sampleCount})."
                )
            }
            if (mergedTiming.syncFrameCount != origTiming.syncFrameCount) {
                issues.add(
                    "Keyframe count changed during merge (original=${origTiming.syncFrameCount}, merged=${mergedTiming.syncFrameCount})."
                )
            }
            if (mergedTiming.syncFrameCount <= 0) {
                issues.add("Merged candidate contains zero keyframes.")
            }
            val spanDiff = abs(mergedTiming.presentationSpanUs - origTiming.presentationSpanUs)
            if (spanDiff > SPAN_DRIFT_TOLERANCE_US) {
                issues.add(
                    "Video presentation timeline shifted (original=${origTiming.presentationSpanUs}us, merged=${mergedTiming.presentationSpanUs}us)."
                )
            }
            if (mergedTiming.duplicatePtsCount > origTiming.duplicatePtsCount) {
                issues.add(
                    "Merge introduced duplicate presentation timestamps (original=${origTiming.duplicatePtsCount}, merged=${mergedTiming.duplicatePtsCount})."
                )
            }
            if (mergedTiming.maxGapUs > origTiming.maxGapUs + SPAN_DRIFT_TOLERANCE_US) {
                issues.add(
                    "Merge introduced an unexpected video timeline gap (original=${origTiming.maxGapUs}us, merged=${mergedTiming.maxGapUs}us)."
                )
            }
            if (origTiming.hasOutOfOrderBFrames && !mergedTiming.hasOutOfOrderBFrames) {
                issues.add("Merge altered B-frame presentation ordering from the original stream.")
            }
            val audioOverage = merged.audioDurationUs - mergedTiming.durationUs
            if (audioOverage > MAX_AUDIO_TAIL_TOLERANCE_US) {
                issues.add(
                    "Audio extends ${audioOverage / 1_000L}ms past the actual video duration."
                )
            }
        }

        if (merged.decodeCheckPerformed && merged.decodeCheckPassed == false) {
            issues.add("Frame decode probe failed on the merged candidate.")
        }

        if (issues.isNotEmpty()) {
            return MergeComparisonResult(
                isValid = false,
                diagnosis = DualCaptureDiagnosis.REMUX_DEFECT,
                issues = issues
            )
        }

        return MergeComparisonResult(
            isValid = true,
            diagnosis = DualCaptureDiagnosis.ALL_HEALTHY,
            issues = emptyList()
        )
    }

    /**
     * Classifies the three dual-camera files into Case A, Case B, Case C, or healthy.
     */
    fun classifyDualCapture(
        originalPrimary: VideoValidationReport,
        originalSecondary: VideoValidationReport,
        mergedSecondary: VideoValidationReport?,
        externalPlayerHealthy: Boolean = true
    ): DualCaptureDiagnosis {
        val primaryDefective = originalPrimary.status == VideoHealthStatus.CORRUPT ||
            originalPrimary.status == VideoHealthStatus.INCOMPLETE ||
            originalPrimary.status == VideoHealthStatus.MISSING
        val secondaryDefective = originalSecondary.status == VideoHealthStatus.CORRUPT ||
            originalSecondary.status == VideoHealthStatus.INCOMPLETE ||
            originalSecondary.status == VideoHealthStatus.MISSING

        if (primaryDefective || secondaryDefective) {
            return DualCaptureDiagnosis.SOURCE_TRUNCATED
        }
        if (mergedSecondary != null) {
            val comparison = compareMergedAgainstOriginal(originalSecondary, mergedSecondary)
            if (!comparison.isValid) {
                return DualCaptureDiagnosis.REMUX_DEFECT
            }
        }
        return if (!externalPlayerHealthy) {
            DualCaptureDiagnosis.PLAYBACK_LIFECYCLE
        } else {
            DualCaptureDiagnosis.ALL_HEALTHY
        }
    }
}

/**
 * Reusable MP4/audio integrity validator using native Android media APIs on Dispatchers.IO.
 * Performs lightweight header & timestamp inspection by default; reserves expensive frame
 * decoding for suspicious files or explicit diagnostic runs.
 */
object VideoIntegrityValidator {
    private const val TAG = "VideoIntegrityValidator"
    private const val TRUNCATION_RATIO_THRESHOLD = 0.80
    private const val MIN_REQUESTED_FOR_TRUNCATION_CHECK_MS = 4_000L

    suspend fun validateSingleFile(
        context: Context,
        location: String,
        expectVideo: Boolean,
        requestedDurationMs: Long = 0L,
        deepDecodeCheck: Boolean = false
    ): VideoValidationReport = withContext(Dispatchers.IO) {
        val byteSize = LoopVaultStorage.byteSize(context, location)
        if (location.isBlank() || byteSize <= 0L) {
            return@withContext VideoValidationReport(
                location = location,
                status = VideoHealthStatus.MISSING,
                byteSize = byteSize,
                issues = listOf("File is missing or empty (0 bytes)."),
                diagnosisNote = "File missing or empty."
            )
        }

        val extractor = MediaExtractor()
        val issues = mutableListOf<String>()
        var hasVideo = false
        var hasAudio = false
        var mimeType = ""
        var rotation = 0
        var width = 0
        var height = 0
        var videoTiming: VideoTimingSummary? = null
        var audioDurationUs = 0L
        var decodeCheckPerformed = false
        var decodeCheckPassed: Boolean? = null

        try {
            if (!setExtractorSource(context, extractor, location)) {
                return@withContext VideoValidationReport(
                    location = location,
                    status = VideoHealthStatus.CORRUPT,
                    byteSize = byteSize,
                    issues = listOf("MediaExtractor could not open the media container."),
                    diagnosisNote = "Container unreadable."
                )
            }

            val videoTrackIdx = findTrackIndex(extractor, "video/")
            val audioTrackIdx = findTrackIndex(extractor, "audio/")
            hasVideo = videoTrackIdx >= 0
            hasAudio = audioTrackIdx >= 0

            if (expectVideo && !hasVideo) {
                issues.add("No video track found in MP4.")
            }
            if (!expectVideo && !hasAudio) {
                issues.add("No audio track found in media file.")
            }

            if (hasVideo) {
                val format = extractor.getTrackFormat(videoTrackIdx)
                mimeType = format.getString(MediaFormat.KEY_MIME).orEmpty()
                width = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
                height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
                rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
                val declaredDur = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0L }
                } else null

                extractor.selectTrack(videoTrackIdx)
                val ptsList = ArrayList<Long>(512)
                var syncCount = 0
                while (true) {
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0L) break
                    ptsList.add(sampleTime)
                    if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        syncCount++
                    }
                    if (!extractor.advance()) break
                }
                extractor.unselectTrack(videoTrackIdx)

                val timing = MediaTimelineAnalyzer.analyzeVideoTimestamps(
                    rawDecodeOrderPtsUs = ptsList,
                    syncFrameCount = syncCount,
                    declaredContainerDurationUs = declaredDur
                )
                videoTiming = timing

                if (timing.sampleCount == 0) {
                    issues.add("Video track contains zero encoded frames.")
                } else {
                    if (timing.syncFrameCount == 0) {
                        issues.add("Video track contains zero keyframes.")
                    }
                    if (timing.duplicatePtsCount > 0) {
                        issues.add("Video track has ${timing.duplicatePtsCount} duplicate presentation timestamp(s).")
                    }
                    if (timing.maxGapUs > MediaTimelineAnalyzer.MAX_TIMELINE_GAP_US) {
                        issues.add("Video track has a large timestamp gap (${timing.maxGapUs / 1_000L}ms).")
                    }
                    if (requestedDurationMs >= MIN_REQUESTED_FOR_TRUNCATION_CHECK_MS &&
                        timing.durationMs < (requestedDurationMs * TRUNCATION_RATIO_THRESHOLD).toLong()
                    ) {
                        issues.add(
                            "Actual video duration (${timing.durationMs}ms) is shorter than requested (${requestedDurationMs}ms)."
                        )
                    }
                }
            }

            if (hasAudio) {
                val aFormat = extractor.getTrackFormat(audioTrackIdx)
                if (!expectVideo) {
                    mimeType = aFormat.getString(MediaFormat.KEY_MIME).orEmpty()
                }
                val declaredAudioUs = if (aFormat.containsKey(MediaFormat.KEY_DURATION)) {
                    aFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
                } else 0L

                extractor.selectTrack(audioTrackIdx)
                var minAudioPts = Long.MAX_VALUE
                var maxAudioPts = Long.MIN_VALUE
                var audioSamples = 0
                while (true) {
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0L) break
                    if (sampleTime < minAudioPts) minAudioPts = sampleTime
                    if (sampleTime > maxAudioPts) maxAudioPts = sampleTime
                    audioSamples++
                    if (!extractor.advance()) break
                }
                extractor.unselectTrack(audioTrackIdx)

                audioDurationUs = if (audioSamples > 0) {
                    // Add typical AAC frame duration (~23.2ms @ 44.1kHz) to final audio sample timestamp.
                    val measuredSpan = (maxAudioPts - minAudioPts).coerceAtLeast(0L) + 23_220L
                    maxOf(measuredSpan, if (declaredAudioUs in measuredSpan..(measuredSpan + 100_000L)) declaredAudioUs else 0L)
                } else {
                    0L
                }

                if (hasVideo && videoTiming != null && videoTiming.sampleCount > 0) {
                    val audioOverage = audioDurationUs - videoTiming.durationUs
                    if (audioOverage > MediaTimelineAnalyzer.MAX_AUDIO_TAIL_TOLERANCE_US) {
                        issues.add("Audio duration exceeds video duration by ${audioOverage / 1_000L}ms.")
                    }
                }
            }

            val suspicious = issues.isNotEmpty() || (expectVideo && (videoTiming?.sampleCount ?: 0) < 3)
            if (expectVideo && hasVideo && (videoTiming?.sampleCount ?: 0) > 0 && (deepDecodeCheck || suspicious)) {
                decodeCheckPerformed = true
                decodeCheckPassed = verifyDecodablePositions(context, location, videoTiming!!.durationUs)
                if (decodeCheckPassed == false) {
                    issues.add("Unable to decode sample frames near start/middle/end.")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Validation failed for $location", e)
            issues.add("Validation exception: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }

        val status = when {
            expectVideo && (!hasVideo || (videoTiming?.sampleCount ?: 0) == 0 || decodeCheckPassed == false) ->
                VideoHealthStatus.CORRUPT
            !expectVideo && (!hasAudio || audioDurationUs <= 0L) ->
                VideoHealthStatus.CORRUPT
            issues.isNotEmpty() ->
                VideoHealthStatus.INCOMPLETE
            else ->
                VideoHealthStatus.HEALTHY
        }

        val note = when (status) {
            VideoHealthStatus.HEALTHY -> {
                val durMs = if (expectVideo) videoTiming?.durationMs ?: 0L else audioDurationUs / 1_000L
                "Verified (${durMs}ms" +
                    (videoTiming?.let { ", ${it.sampleCount} frames, ${it.syncFrameCount} keyframes" } ?: "") +
                    ")"
            }
            VideoHealthStatus.INCOMPLETE -> issues.joinToString(" | ")
            VideoHealthStatus.CORRUPT -> issues.joinToString(" | ").ifBlank { "Corrupt media track." }
            VideoHealthStatus.MISSING -> "File missing or empty."
        }

        VideoValidationReport(
            location = location,
            status = status,
            mimeType = mimeType,
            rotationDegrees = rotation,
            width = width,
            height = height,
            byteSize = byteSize,
            hasVideoTrack = hasVideo,
            hasAudioTrack = hasAudio,
            videoTiming = videoTiming,
            audioDurationUs = audioDurationUs,
            decodeCheckPerformed = decodeCheckPerformed,
            decodeCheckPassed = decodeCheckPassed,
            issues = issues,
            diagnosisNote = note
        )
    }

    suspend fun validateMergedAgainstOriginal(
        context: Context,
        originalReport: VideoValidationReport,
        mergedLocation: String,
        deepDecodeCheck: Boolean = false
    ): Pair<VideoValidationReport, MergeComparisonResult> = withContext(Dispatchers.IO) {
        val mergedReport = validateSingleFile(
            context = context,
            location = mergedLocation,
            expectVideo = true,
            deepDecodeCheck = deepDecodeCheck
        )
        val comparison = MediaTimelineAnalyzer.compareMergedAgainstOriginal(originalReport, mergedReport)
        val finalReport = if (!comparison.isValid && mergedReport.status == VideoHealthStatus.HEALTHY) {
            mergedReport.copy(
                status = VideoHealthStatus.CORRUPT,
                issues = (mergedReport.issues + comparison.issues).distinct(),
                diagnosisNote = comparison.issues.joinToString(" | ")
            )
        } else {
            mergedReport
        }
        finalReport to comparison
    }

    /**
     * Checks decodability near beginning, middle, and end using MediaMetadataRetriever,
     * falling back to a brief MediaCodec init+queue probe when metadata decoding fails.
     */
    private fun verifyDecodablePositions(
        context: Context,
        location: String,
        durationUs: Long
    ): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            if (LoopVaultStorage.isContentUri(location)) {
                retriever.setDataSource(context, Uri.parse(location))
            } else {
                retriever.setDataSource(location)
            }
            val safeEndUs = (durationUs - 50_000L).coerceAtLeast(0L)
            val probeTimes = listOf(0L, safeEndUs / 2L, safeEndUs).distinct()
            val decodedAny = probeTimes.count { t ->
                val bmp = retriever.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                val ok = bmp != null
                bmp?.recycle()
                ok
            }
            if (decodedAny >= probeTimes.size.coerceAtMost(2)) {
                true
            } else {
                probeCodecKeyframeDecode(context, location)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Retriever decode probe failed for $location", e)
            probeCodecKeyframeDecode(context, location)
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun probeCodecKeyframeDecode(context: Context, location: String): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            if (!setExtractorSource(context, extractor, location)) return false
            val trackIdx = findTrackIndex(extractor, "video/")
            if (trackIdx < 0) return false
            val format = extractor.getTrackFormat(trackIdx)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            extractor.selectTrack(trackIdx)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var sawOutput = false
            var fedSamples = 0
            while (fedSamples < 12 && !sawOutput) {
                val inIdx = codec.dequeueInputBuffer(15_000L)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        val read = extractor.readSampleData(buf, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            break
                        } else {
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                read,
                                extractor.sampleTime.coerceAtLeast(0L),
                                if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            )
                            fedSamples++
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 15_000L)
                if (outIdx >= 0) {
                    sawOutput = true
                    codec.releaseOutputBuffer(outIdx, false)
                }
            }
            sawOutput || fedSamples > 0
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec probe failed for $location", e)
            false
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    internal fun setExtractorSource(context: Context, extractor: MediaExtractor, location: String): Boolean = try {
        if (LoopVaultStorage.isContentUri(location)) {
            extractor.setDataSource(context, Uri.parse(location), null)
        } else {
            extractor.setDataSource(location)
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "Unable to open media source: $location", e)
        false
    }

    internal fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }
}
