package com.example.capture

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import com.example.data.storage.LoopVaultStorage
import com.example.data.storage.StorageTarget
import java.nio.ByteBuffer

/**
 * Losslessly muxes the encoded video track from one MP4 (e.g., front camera) with
 * the encoded audio track from another MP4 (e.g., rear camera) using Android's
 * built-in MediaExtractor + MediaMuxer (no re-encoding, fast, zero extra libraries).
 */
object AudioTrackMerger {
    private const val TAG = "AudioTrackMerger"
    private const val BUFFER_SIZE = 1024 * 1024 // 1 MB sample buffer

    /**
     * Produces a new merged MP4 inside Documents/.LoopVault/recordings/ containing:
     * - Video track from [videoSourceLocation] (orientation preserved)
     * - Audio track from [audioSourceLocation] (trimmed cleanly to video duration)
     *
     * Returns the finalized [StorageTarget] on success, or null if merging fails
     * (in which case any partial output is deleted and the caller keeps the original video).
     */
    fun mergeAudioIntoVideo(
        context: Context,
        videoSourceLocation: String,
        audioSourceLocation: String,
        outputDisplayName: String
    ): StorageTarget? {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var outputTarget: StorageTarget? = null
        var outputPfd: android.os.ParcelFileDescriptor? = null

        return try {
            if (!setExtractorSource(context, videoExtractor, videoSourceLocation)) return null
            if (!setExtractorSource(context, audioExtractor, audioSourceLocation)) return null

            val videoTrackIndex = findTrack(videoExtractor, "video/")
            val audioTrackIndex = findTrack(audioExtractor, "audio/")
            if (videoTrackIndex < 0 || audioTrackIndex < 0) {
                Log.w(TAG, "Missing track(s) (video=$videoTrackIndex, audio=$audioTrackIndex); keeping original video.")
                return null
            }

            val videoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)
            val videoDurationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                Long.MAX_VALUE
            }
            val rotationDegrees = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else {
                0
            }

            val target = LoopVaultStorage.createRecordingTarget(
                context = context,
                displayName = outputDisplayName,
                mimeType = "video/mp4"
            )
            outputTarget = target

            val pfd = LoopVaultStorage.openWritableDescriptor(context, target) ?: run {
                LoopVaultStorage.delete(context, target.location)
                return null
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

            val buffer = ByteBuffer.allocateDirect(BUFFER_SIZE)
            val bufferInfo = MediaCodec.BufferInfo()

            // Copy all encoded video frames from front camera MP4.
            videoExtractor.selectTrack(videoTrackIndex)
            var lastVideoPtsUs = 0L
            var videoFrameCount = 0
            while (true) {
                buffer.clear()
                val sampleSize = videoExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val rawTimeUs = videoExtractor.sampleTime.coerceAtLeast(0L)
                val sampleTimeUs = if (videoFrameCount == 0) rawTimeUs else rawTimeUs.coerceAtLeast(lastVideoPtsUs)
                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = sampleTimeUs
                bufferInfo.flags = extractorFlagsToCodecFlags(videoExtractor.sampleFlags)
                mediaMuxer.writeSampleData(muxVideoTrack, buffer, bufferInfo)
                lastVideoPtsUs = sampleTimeUs
                videoFrameCount++
                videoExtractor.advance()
            }

            if (videoFrameCount == 0) {
                Log.w(TAG, "No video frames found in front recording; skipping merge.")
                mediaMuxer.release()
                muxer = null
                outputPfd?.close()
                outputPfd = null
                LoopVaultStorage.delete(context, target.location)
                return null
            }

            val maxAudioPtsUs = if (lastVideoPtsUs > 0L) lastVideoPtsUs + 50_000L else videoDurationUs

            // Copy encoded AAC audio samples from rear camera MP4 up to front video length.
            audioExtractor.selectTrack(audioTrackIndex)
            var wroteAudio = false
            var lastAudioPtsUs = 0L
            while (true) {
                buffer.clear()
                val sampleSize = audioExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val rawTimeUs = audioExtractor.sampleTime.coerceAtLeast(0L)
                if (rawTimeUs > maxAudioPtsUs) break
                val sampleTimeUs = if (!wroteAudio) rawTimeUs else rawTimeUs.coerceAtLeast(lastAudioPtsUs)
                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = sampleTimeUs
                bufferInfo.flags = extractorFlagsToCodecFlags(audioExtractor.sampleFlags)
                mediaMuxer.writeSampleData(muxAudioTrack, buffer, bufferInfo)
                lastAudioPtsUs = sampleTimeUs
                wroteAudio = true
                audioExtractor.advance()
            }

            mediaMuxer.stop()
            mediaMuxer.release()
            muxer = null
            outputPfd?.close()
            outputPfd = null

            if (!wroteAudio) {
                LoopVaultStorage.delete(context, target.location)
                return null
            }

            LoopVaultStorage.finalizePending(context, target)
            if (LoopVaultStorage.byteSize(context, target.location) <= 0L) {
                LoopVaultStorage.delete(context, target.location)
                return null
            }
            target
        } catch (e: Exception) {
            Log.w(TAG, "Audio/video merge failed; preserving original video.", e)
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                outputPfd?.close()
            } catch (_: Exception) {
            }
            outputTarget?.let { LoopVaultStorage.delete(context, it.location) }
            null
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

    private fun setExtractorSource(context: Context, extractor: MediaExtractor, location: String): Boolean = try {
        if (LoopVaultStorage.isContentUri(location)) {
            extractor.setDataSource(context, Uri.parse(location), null)
        } else {
            extractor.setDataSource(location)
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "Unable to open media source for merge: $location", e)
        false
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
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
