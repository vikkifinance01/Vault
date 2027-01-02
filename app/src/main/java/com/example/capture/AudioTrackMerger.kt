package com.example.capture

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import android.util.Log
import com.example.data.storage.LoopVaultStorage
import com.example.data.storage.StorageTarget
import java.nio.ByteBuffer

/**
 * Losslessly muxes the encoded video track from one MP4 (e.g., front camera) with
 * the encoded audio track from another MP4 (e.g., rear camera) using Android's
 * built-in MediaExtractor + MediaMuxer (no re-encoding, preserves B-frames, VFR,
 * H.264/AVC, H.265/HEVC, codec config, and rotation metadata).
 */
object AudioTrackMerger {
    private const val TAG = "AudioTrackMerger"
    private const val BUFFER_SIZE = 1024 * 1024 // 1 MB sample buffer

    sealed class MergeResult {
        data class Success(
            val target: StorageTarget,
            val videoTiming: VideoTimingSummary,
            val audioDurationUs: Long
        ) : MergeResult()

        data class Failure(
            val reason: String,
            val cause: Throwable? = null
        ) : MergeResult()
    }

    sealed class SafeReplacementOutcome {
        data class Replaced(
            val newLocation: String,
            val newByteSize: Long,
            val deletedOriginal: Boolean,
            val videoTiming: VideoTimingSummary,
            val audioDurationUs: Long
        ) : SafeReplacementOutcome()

        data class KeptOriginal(
            val diagnosis: DualCaptureDiagnosis,
            val reason: String,
            val discardedCandidate: Boolean
        ) : SafeReplacementOutcome()
    }

    /**
     * Pure, testable non-destructive replacement workflow:
     * 1. Keep original untouched.
     * 2. Merge into a separate candidate.
     * 3. Validate candidate against original.
     * 4. Commit replacement to DB & read-back verify before deleting anything.
     * 5. Delete superseded original ONLY after confirmed DB reference AND when not in active playback.
     */
    suspend fun executeSafeNonDestructiveReplacement(
        originalLocation: String,
        mergeCandidate: suspend () -> Pair<String?, String?>, // returns (candidateLocation, failureReason)
        validateCandidate: suspend (candidateLocation: String) -> MergeComparisonResult,
        commitAndVerifyDb: suspend (candidateLocation: String) -> Boolean,
        isInActivePlayback: (location: String) -> Boolean,
        deleteFile: suspend (location: String) -> Boolean,
        fileSize: suspend (location: String) -> Long,
        defaultVideoTiming: VideoTimingSummary,
        defaultAudioDurationUs: Long
    ): SafeReplacementOutcome {
        val (candidateLocation, mergeError) = try {
            mergeCandidate()
        } catch (e: Exception) {
            return SafeReplacementOutcome.KeptOriginal(
                diagnosis = DualCaptureDiagnosis.REMUX_DEFECT,
                reason = "Merge threw exception: ${e.message ?: e.javaClass.simpleName}",
                discardedCandidate = false
            )
        }

        if (candidateLocation.isNullOrBlank()) {
            return SafeReplacementOutcome.KeptOriginal(
                diagnosis = DualCaptureDiagnosis.REMUX_DEFECT,
                reason = mergeError ?: "Merge did not produce a candidate file.",
                discardedCandidate = false
            )
        }

        val comparison = try {
            validateCandidate(candidateLocation)
        } catch (e: Exception) {
            deleteFile(candidateLocation)
            return SafeReplacementOutcome.KeptOriginal(
                diagnosis = DualCaptureDiagnosis.REMUX_DEFECT,
                reason = "Candidate validation failed: ${e.message ?: e.javaClass.simpleName}",
                discardedCandidate = true
            )
        }

        if (!comparison.isValid) {
            deleteFile(candidateLocation)
            return SafeReplacementOutcome.KeptOriginal(
                diagnosis = comparison.diagnosis,
                reason = comparison.issues.joinToString(" | ").ifBlank { "Candidate failed integrity validation." },
                discardedCandidate = true
            )
        }

        val committed = try {
            commitAndVerifyDb(candidateLocation)
        } catch (e: Exception) {
            deleteFile(candidateLocation)
            return SafeReplacementOutcome.KeptOriginal(
                diagnosis = DualCaptureDiagnosis.REMUX_DEFECT,
                reason = "Database update failed: ${e.message ?: e.javaClass.simpleName}",
                discardedCandidate = true
            )
        }

        if (!committed) {
            deleteFile(candidateLocation)
            return SafeReplacementOutcome.KeptOriginal(
                diagnosis = DualCaptureDiagnosis.REMUX_DEFECT,
                reason = "Database did not confirm the merged replacement path.",
                discardedCandidate = true
            )
        }

        val deletedOriginal = if (!isInActivePlayback(originalLocation)) {
            deleteFile(originalLocation)
        } else {
            false
        }

        return SafeReplacementOutcome.Replaced(
            newLocation = candidateLocation,
            newByteSize = fileSize(candidateLocation),
            deletedOriginal = deletedOriginal,
            videoTiming = defaultVideoTiming,
            audioDurationUs = defaultAudioDurationUs
        )
    }

    /**
     * Produces a separate merged MP4 candidate containing:
     * - Original encoded video track from [videoSourceLocation] in exact decode order with
     *   original relative presentation timestamps (supports B-frames, VFR, AVC/HEVC, orientation).
     * - Encoded audio track from [audioSourceLocation] interleaved cleanly and cut strictly at
     *   the actual video presentation duration (no unintended audio tail).
     *
     * Never deletes or modifies either source file.
     */
    fun mergeAudioIntoVideo(
        context: Context,
        videoSourceLocation: String,
        audioSourceLocation: String,
        outputDisplayName: String,
        dateKey: String = com.example.activity.ActivityClassifier.dateKeyOf(System.currentTimeMillis())
    ): MergeResult {
        // Pass 1: scan raw video timestamps without copying payloads so we know the exact
        // presentation timeline origin, max PTS, final frame duration, and keyframe count.
        val scanResult = scanVideoTiming(context, videoSourceLocation)
            ?: return MergeResult.Failure("Unable to scan video track timestamps from $videoSourceLocation.")

        val videoSummary = scanResult.timing
        if (videoSummary.sampleCount == 0) {
            return MergeResult.Failure("Original video track contains zero encoded frames.")
        }
        if (videoSummary.syncFrameCount == 0) {
            return MergeResult.Failure("Original video track contains zero keyframes.")
        }

        val audioScan = scanAudioOrigin(context, audioSourceLocation)
            ?: return MergeResult.Failure("Missing or unreadable audio track in $audioSourceLocation.")

        // Normalize by a single constant origin offset so timestamps stay >= 0 without
        // modifying relative timing, sorting frames, or clamping individual B-frame PTS values.
        val videoOriginUs = videoSummary.minPtsUs
        val audioOriginUs = audioScan.firstPtsUs
        val maxAudioPtsUs = MediaTimelineAnalyzer.computeAudioCutoffUs(videoSummary)

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var outputTarget: StorageTarget? = null
        var outputPfd: ParcelFileDescriptor? = null

        return try {
            if (!VideoIntegrityValidator.setExtractorSource(context, videoExtractor, videoSourceLocation)) {
                return MergeResult.Failure("Could not reopen video source for remuxing.")
            }
            if (!VideoIntegrityValidator.setExtractorSource(context, audioExtractor, audioSourceLocation)) {
                return MergeResult.Failure("Could not reopen audio source for remuxing.")
            }

            val videoTrackIndex = VideoIntegrityValidator.findTrackIndex(videoExtractor, "video/")
            val audioTrackIndex = VideoIntegrityValidator.findTrackIndex(audioExtractor, "audio/")
            if (videoTrackIndex < 0) {
                return MergeResult.Failure("Video track missing in source MP4.")
            }
            if (audioTrackIndex < 0) {
                return MergeResult.Failure("Audio track missing in primary MP4.")
            }

            val videoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)
            val rotationDegrees = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else {
                0
            }

            val target = LoopVaultStorage.createRecordingTarget(
                context = context,
                displayName = outputDisplayName,
                mimeType = "video/mp4",
                dateKey = dateKey
            )
            outputTarget = target

            val pfd = LoopVaultStorage.openWritableDescriptor(context, target) ?: run {
                LoopVaultStorage.delete(context, target.location)
                return MergeResult.Failure("Could not open writable descriptor for candidate MP4.")
            }
            outputPfd = pfd

            val mediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mediaMuxer
            if (rotationDegrees != 0) {
                mediaMuxer.setOrientationHint(rotationDegrees)
            }

            val muxVideoTrack = mediaMuxer.addTrack(videoFormat)
            val muxAudioTrack = mediaMuxer.addTrack(audioFormat)
            mediaMuxer.start()

            videoExtractor.selectTrack(videoTrackIndex)
            audioExtractor.selectTrack(audioTrackIndex)

            val videoBuffer = ByteBuffer.allocateDirect(BUFFER_SIZE)
            val audioBuffer = ByteBuffer.allocateDirect(BUFFER_SIZE / 4)
            val bufferInfo = MediaCodec.BufferInfo()

            var videoDone = false
            var audioDone = false
            var videoFramesWritten = 0
            var audioSamplesWritten = 0
            var maxAudioWrittenPtsUs = 0L

            // Interleave encoded video and audio samples while preserving each track's exact
            // encoded sample order. Video PTS is NEVER clamped per frame (B-frame safe).
            while (!videoDone || !audioDone) {
                val nextVideoRawPts = if (!videoDone) videoExtractor.sampleTime else -1L
                val nextAudioRawPts = if (!audioDone) audioExtractor.sampleTime else -1L

                if (nextVideoRawPts < 0L) videoDone = true
                if (nextAudioRawPts < 0L) audioDone = true
                if (videoDone && audioDone) break

                val nextVideoNormPts = if (!videoDone) {
                    MediaTimelineAnalyzer.normalizePtsWithOrigin(nextVideoRawPts, videoOriginUs)
                } else {
                    Long.MAX_VALUE
                }
                val nextAudioNormPts = if (!audioDone) {
                    MediaTimelineAnalyzer.normalizePtsWithOrigin(nextAudioRawPts, audioOriginUs)
                } else {
                    Long.MAX_VALUE
                }

                if (!audioDone && nextAudioNormPts > maxAudioPtsUs) {
                    audioDone = true
                    continue
                }

                val writeVideo = !videoDone && (audioDone || nextVideoNormPts <= nextAudioNormPts)
                if (writeVideo) {
                    videoBuffer.clear()
                    val sampleSize = videoExtractor.readSampleData(videoBuffer, 0)
                    if (sampleSize < 0) {
                        videoDone = true
                    } else {
                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        // Preserves exact relative presentation timestamp and B-frame reorder!
                        bufferInfo.presentationTimeUs = nextVideoNormPts
                        bufferInfo.flags = extractorFlagsToCodecFlags(videoExtractor.sampleFlags)
                        mediaMuxer.writeSampleData(muxVideoTrack, videoBuffer, bufferInfo)
                        videoFramesWritten++
                        if (!videoExtractor.advance()) videoDone = true
                    }
                } else {
                    audioBuffer.clear()
                    val sampleSize = audioExtractor.readSampleData(audioBuffer, 0)
                    if (sampleSize < 0) {
                        audioDone = true
                    } else {
                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        bufferInfo.presentationTimeUs = nextAudioNormPts.coerceAtLeast(0L)
                        bufferInfo.flags = extractorFlagsToCodecFlags(audioExtractor.sampleFlags)
                        mediaMuxer.writeSampleData(muxAudioTrack, audioBuffer, bufferInfo)
                        if (nextAudioNormPts > maxAudioWrittenPtsUs) {
                            maxAudioWrittenPtsUs = nextAudioNormPts
                        }
                        audioSamplesWritten++
                        if (!audioExtractor.advance()) audioDone = true
                    }
                }
            }

            if (videoFramesWritten == 0) {
                safeCleanup(context, mediaMuxer, outputPfd, target)
                muxer = null
                outputPfd = null
                return MergeResult.Failure("No encoded video frames were written to candidate MP4.")
            }

            if (audioSamplesWritten == 0) {
                safeCleanup(context, mediaMuxer, outputPfd, target)
                muxer = null
                outputPfd = null
                return MergeResult.Failure("No audio samples fell within the video timeline.")
            }

            mediaMuxer.stop()
            mediaMuxer.release()
            muxer = null
            outputPfd?.close()
            outputPfd = null

            LoopVaultStorage.finalizePending(context, target)
            if (LoopVaultStorage.byteSize(context, target.location) <= 0L) {
                LoopVaultStorage.delete(context, target.location)
                return MergeResult.Failure("Candidate MP4 finalized with 0 bytes.")
            }

            val writtenAudioDurationUs = (maxAudioWrittenPtsUs + 23_220L).coerceAtMost(maxAudioPtsUs)
            MergeResult.Success(
                target = target,
                videoTiming = videoSummary.copy(
                    minPtsUs = 0L,
                    maxPtsUs = videoSummary.presentationSpanUs
                ),
                audioDurationUs = writtenAudioDurationUs
            )
        } catch (e: Exception) {
            Log.w(TAG, "Audio/video merge failed; original video untouched.", e)
            safeCleanup(context, muxer, outputPfd, outputTarget)
            muxer = null
            outputPfd = null
            MergeResult.Failure(
                reason = "Remux failed: ${e.message ?: e.javaClass.simpleName}",
                cause = e
            )
        } finally {
            try {
                videoExtractor.release()
            } catch (_: Exception) {
            }
            try {
                audioExtractor.release()
            } catch (_: Exception) {
            }
            try {
                outputPfd?.close()
            } catch (_: Exception) {
            }
        }
    }

    private data class VideoScanResult(val timing: VideoTimingSummary)
    private data class AudioScanResult(val firstPtsUs: Long, val sampleCount: Int)

    private fun scanVideoTiming(context: Context, location: String): VideoScanResult? {
        val extractor = MediaExtractor()
        return try {
            if (!VideoIntegrityValidator.setExtractorSource(context, extractor, location)) return null
            val trackIdx = VideoIntegrityValidator.findTrackIndex(extractor, "video/")
            if (trackIdx < 0) return null
            val format = extractor.getTrackFormat(trackIdx)
            val declaredDur = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0L }
            } else null

            extractor.selectTrack(trackIdx)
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
            VideoScanResult(
                timing = MediaTimelineAnalyzer.analyzeVideoTimestamps(
                    rawDecodeOrderPtsUs = ptsList,
                    syncFrameCount = syncCount,
                    declaredContainerDurationUs = declaredDur
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed scanning video timestamps: $location", e)
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun scanAudioOrigin(context: Context, location: String): AudioScanResult? {
        val extractor = MediaExtractor()
        return try {
            if (!VideoIntegrityValidator.setExtractorSource(context, extractor, location)) return null
            val trackIdx = VideoIntegrityValidator.findTrackIndex(extractor, "audio/")
            if (trackIdx < 0) return null
            extractor.selectTrack(trackIdx)
            var firstPts = Long.MAX_VALUE
            var count = 0
            while (true) {
                val pts = extractor.sampleTime
                if (pts < 0L) break
                if (pts < firstPts) firstPts = pts
                count++
                if (!extractor.advance()) break
            }
            if (count == 0) return null
            AudioScanResult(firstPtsUs = firstPts, sampleCount = count)
        } catch (e: Exception) {
            Log.w(TAG, "Failed scanning audio track: $location", e)
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun safeCleanup(
        context: Context,
        muxer: MediaMuxer?,
        pfd: ParcelFileDescriptor?,
        target: StorageTarget?
    ) {
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        try {
            pfd?.close()
        } catch (_: Exception) {
        }
        target?.let { LoopVaultStorage.delete(context, it.location) }
    }

    private fun extractorFlagsToCodecFlags(sampleFlags: Int): Int {
        var codecFlags = 0
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return codecFlags
    }
}
