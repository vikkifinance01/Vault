package com.example.drive

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.example.data.storage.LoopVaultStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

/**
 * Compresses video and audio recordings into a temporary cache file right before Google Drive
 * upload so Drive storage and mobile bandwidth stay small.
 *
 * Original local files are never modified. A compressed temp file is used ONLY when it is at
 * least 10% smaller than the source; otherwise the worker falls back cleanly to the original.
 * Callers must always invoke [PreparedUpload.cleanup] in a `finally` block.
 */
object MediaCompressor {
    private const val TAG = "MediaCompressor"
    private const val CACHE_SUBDIR = "upload_compressed"

    // Skip tiny files where re-encoding overhead exceeds benefit.
    private const val MIN_COMPRESS_BYTES = 512L * 1024L

    // Video compression targets: 720p max short-side, ~850 kbps (HEVC preferred, H.264 fallback).
    private const val MAX_VIDEO_SHORT_SIDE = 720
    private const val SKIP_VIDEO_BITRATE_BPS = 1_150_000L
    private const val TARGET_VIDEO_BITRATE_BPS = 850_000

    // Audio compression targets: 24 kHz mono AAC @ 48 kbps (~21 MB/hour).
    private const val SKIP_AUDIO_BITRATE_BPS = 64_000L
    private const val TARGET_AUDIO_SAMPLE_RATE = 24_000
    private const val TARGET_AUDIO_BITRATE_BPS = 48_000

    // Require at least 10% savings before using the compressed copy.
    private const val MAX_ACCEPTED_RATIO = 0.90

    // Discard stale temp files from any interrupted worker run.
    private const val STALE_TEMP_AGE_MS = 2L * 60L * 60L * 1000L

    data class PreparedUpload(
        val tempFile: File?,
        val uploadDisplayName: String,
        val uploadMimeType: String,
        val sizeBytes: Long,
        val originalBytes: Long,
        val wasCompressed: Boolean,
        val codecLabel: String? = null
    ) {
        fun cleanup() {
            if (tempFile != null) {
                try {
                    if (tempFile.exists()) tempFile.delete()
                } catch (_: Exception) {
                }
            }
        }

        fun summaryLabel(): String = if (wasCompressed && originalBytes > 0L) {
            val savedPct = (((originalBytes - sizeBytes) * 100L) / originalBytes).coerceIn(0L, 99L)
            val codec = codecLabel?.let { " · $it" }.orEmpty()
            "compressed ${formatMb(originalBytes)} → ${formatMb(sizeBytes)} (-$savedPct%$codec)"
        } else {
            formatMb(sizeBytes)
        }
    }

    suspend fun prepareForUpload(
        context: Context,
        sourceLocation: String,
        displayName: String,
        mimeType: String
    ): PreparedUpload = withContext(Dispatchers.IO) {
        val originalBytes = LoopVaultStorage.byteSize(context, sourceLocation)
        val fallback = PreparedUpload(
            tempFile = null,
            uploadDisplayName = displayName,
            uploadMimeType = mimeType,
            sizeBytes = originalBytes,
            originalBytes = originalBytes,
            wasCompressed = false
        )
        if (originalBytes < MIN_COMPRESS_BYTES) return@withContext fallback

        val cacheDir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        pruneStaleCacheFiles(cacheDir)

        val uri = toMediaUri(sourceLocation) ?: return@withContext fallback
        val meta = readMediaMeta(context, uri, originalBytes)
        val isAudio = mimeType.startsWith("audio", ignoreCase = true) ||
            displayName.endsWith(".m4a", true) ||
            displayName.endsWith(".mp3", true) ||
            displayName.endsWith(".aac", true) ||
            displayName.endsWith(".wav", true) ||
            displayName.endsWith(".amr", true)

        if (isAudio) {
            if (meta.bitrateBps in 1L..SKIP_AUDIO_BITRATE_BPS) {
                return@withContext fallback
            }
            val outFile = File(cacheDir, "cmp_${System.nanoTime()}.m4a")
            val timeoutMs = computeTimeoutMs(meta.durationMs, isVideo = false)
            val ok = try {
                withTimeoutOrNull(timeoutMs) {
                    transcodeAudioToAac(context, uri, outFile)
                } == true
            } catch (e: Exception) {
                Log.w(TAG, "Audio compression failed for $displayName", e)
                false
            }
            if (ok && isWorthUsing(outFile, originalBytes)) {
                val outName = if (displayName.endsWith(".m4a", true)) {
                    displayName
                } else {
                    "${displayName.substringBeforeLast('.')}.m4a"
                }
                return@withContext PreparedUpload(
                    tempFile = outFile,
                    uploadDisplayName = outName,
                    uploadMimeType = "audio/mp4",
                    sizeBytes = outFile.length(),
                    originalBytes = originalBytes,
                    wasCompressed = true,
                    codecLabel = "AAC 48k"
                )
            }
            safeDelete(outFile)
            return@withContext fallback
        }

        // Video path: skip if already compact AND <= 720p short side.
        val shortSide = if (meta.width > 0 && meta.height > 0) min(meta.width, meta.height) else 0
        if (meta.bitrateBps in 1L..SKIP_VIDEO_BITRATE_BPS && (shortSide == 0 || shortSide <= MAX_VIDEO_SHORT_SIDE)) {
            return@withContext fallback
        }

        val scaleHeightTo720 = shortSide > MAX_VIDEO_SHORT_SIDE
        val timeoutMs = computeTimeoutMs(meta.durationMs, isVideo = true)

        // Try HEVC (H.265) first for best compression ratio, then fall back to H.264 if unavailable.
        val codecsToTry = listOf(
            MimeTypes.VIDEO_H265 to "H.265",
            MimeTypes.VIDEO_H264 to "H.264"
        )
        for ((videoMime, label) in codecsToTry) {
            val outFile = File(cacheDir, "cmp_${System.nanoTime()}.mp4")
            val succeeded = try {
                withTimeoutOrNull(timeoutMs) {
                    transcodeVideoWithTransformer(
                        context = context,
                        inputUri = uri,
                        outputFile = outFile,
                        videoMimeType = videoMime,
                        scaleHeightTo720 = scaleHeightTo720
                    )
                } == true
            } catch (e: Exception) {
                Log.w(TAG, "Video compression ($label) failed for $displayName", e)
                false
            }
            if (succeeded && isWorthUsing(outFile, originalBytes)) {
                return@withContext PreparedUpload(
                    tempFile = outFile,
                    uploadDisplayName = displayName,
                    uploadMimeType = "video/mp4",
                    sizeBytes = outFile.length(),
                    originalBytes = originalBytes,
                    wasCompressed = true,
                    codecLabel = label
                )
            }
            safeDelete(outFile)
        }

        fallback
    }

    @OptIn(UnstableApi::class)
    private suspend fun transcodeVideoWithTransformer(
        context: Context,
        inputUri: Uri,
        outputFile: File,
        videoMimeType: String,
        scaleHeightTo720: Boolean
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { cont ->
            val videoEffects = if (scaleHeightTo720) {
                listOf(Presentation.createForHeight(MAX_VIDEO_SHORT_SIDE))
            } else {
                emptyList()
            }
            val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
                .setEffects(Effects(/* audioProcessors = */ emptyList(), videoEffects))
                .build()

            val encoderSettings = VideoEncoderSettings.Builder()
                .setBitrate(TARGET_VIDEO_BITRATE_BPS)
                .build()
            val encoderFactory = DefaultEncoderFactory.Builder(context.applicationContext)
                .setEnableFallback(true)
                .setRequestedVideoEncoderSettings(encoderSettings)
                .build()

            val transformer = Transformer.Builder(context.applicationContext)
                .setVideoMimeType(videoMimeType)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (cont.isActive) cont.resume(outputFile.exists() && outputFile.length() > 0L)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        Log.w(TAG, "Transformer error ($videoMimeType): ${exportException.errorCodeName}", exportException)
                        if (cont.isActive) cont.resume(false)
                    }
                })
                .build()

            cont.invokeOnCancellation {
                try {
                    transformer.cancel()
                } catch (_: Exception) {
                }
                safeDelete(outputFile)
            }

            try {
                transformer.start(editedMediaItem, outputFile.absolutePath)
            } catch (e: Exception) {
                Log.w(TAG, "Transformer start failed ($videoMimeType)", e)
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    /**
     * Re-encodes oversized audio (e.g., 128–320 kbps M4A/MP3/WAV) into compact 24 kHz mono AAC @ 48 kbps.
     */
    private suspend fun transcodeAudioToAac(
        context: Context,
        inputUri: Uri,
        outputFile: File
    ): Boolean = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(context, inputUri, null)
            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) return@withContext false

            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext false
            val inSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            val inChannels = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            } else 1
            val outSampleRate = min(inSampleRate, TARGET_AUDIO_SAMPLE_RATE)

            extractor.selectTrack(audioTrackIndex)
            decoder = MediaCodec.createDecoderByType(inputMime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            val encodeFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                outSampleRate,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, TARGET_AUDIO_BITRATE_BPS)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrackIndex = -1

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var totalOutputSamples = 0L

            while (!encoderDone) {
                // Feed compressed input to decoder.
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                // Drain PCM from decoder -> mono downmix + simple rate decimation -> feed encoder.
                if (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000L)
                    if (outIdx >= 0) {
                        val pcmBuf = decoder.getOutputBuffer(outIdx)
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (pcmBuf != null && decInfo.size > 0) {
                            pcmBuf.position(decInfo.offset)
                            pcmBuf.limit(decInfo.offset + decInfo.size)
                            val monoPcm = downsampleToMono16(
                                src = pcmBuf,
                                inChannels = inChannels,
                                inSampleRate = inSampleRate,
                                outSampleRate = outSampleRate
                            )
                            var offset = 0
                            while (offset < monoPcm.size) {
                                val encInIdx = encoder.dequeueInputBuffer(10_000L)
                                if (encInIdx < 0) break
                                val encInBuf = encoder.getInputBuffer(encInIdx) ?: break
                                encInBuf.clear()
                                val chunk = min(monoPcm.size - offset, encInBuf.remaining())
                                // Keep 16-bit sample alignment.
                                val alignedChunk = chunk - (chunk % 2)
                                if (alignedChunk <= 0) break
                                encInBuf.put(monoPcm, offset, alignedChunk)
                                val ptsUs = (totalOutputSamples * 1_000_000L) / outSampleRate
                                encoder.queueInputBuffer(encInIdx, 0, alignedChunk, ptsUs, 0)
                                totalOutputSamples += alignedChunk / 2
                                offset += alignedChunk
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) {
                            decoderDone = true
                            val encInIdx = encoder.dequeueInputBuffer(10_000L)
                            if (encInIdx >= 0) {
                                val ptsUs = (totalOutputSamples * 1_000_000L) / outSampleRate
                                encoder.queueInputBuffer(encInIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            }
                        }
                    }
                }

                // Drain encoded AAC packets into MP4 muxer.
                var encOutIdx = encoder.dequeueOutputBuffer(encInfo, 5_000L)
                while (encOutIdx != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerTrackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (encOutIdx >= 0) {
                        val encOutBuf = encoder.getOutputBuffer(encOutIdx)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            encInfo.size = 0
                        }
                        if (encOutBuf != null && encInfo.size > 0 && muxerStarted) {
                            encOutBuf.position(encInfo.offset)
                            encOutBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxerTrackIndex, encOutBuf, encInfo)
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            break
                        }
                    }
                    encOutIdx = encoder.dequeueOutputBuffer(encInfo, 0L)
                }
            }
            muxerStarted && outputFile.exists() && outputFile.length() > 0L
        } catch (e: Exception) {
            Log.w(TAG, "AAC audio transcode failed", e)
            false
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun downsampleToMono16(
        src: java.nio.ByteBuffer,
        inChannels: Int,
        inSampleRate: Int,
        outSampleRate: Int
    ): ByteArray {
        val sampleCount = src.remaining() / (2 * inChannels)
        if (sampleCount <= 0) return ByteArray(0)
        val step = if (inSampleRate > outSampleRate) {
            inSampleRate.toDouble() / outSampleRate.toDouble()
        } else 1.0
        val outSamples = max(1, (sampleCount / step).toInt())
        val out = ByteArray(outSamples * 2)
        val basePos = src.position()
        var outIdx = 0
        for (i in 0 until outSamples) {
            val frame = min(sampleCount - 1, (i * step).toInt())
            val byteOff = basePos + frame * inChannels * 2
            val mixed: Int = if (inChannels >= 2) {
                val l = (src.get(byteOff).toInt() and 0xFF) or (src.get(byteOff + 1).toInt() shl 8)
                val r = (src.get(byteOff + 2).toInt() and 0xFF) or (src.get(byteOff + 3).toInt() shl 8)
                ((l.toShort().toInt() + r.toShort().toInt()) / 2)
            } else {
                val lo = src.get(byteOff).toInt() and 0xFF
                val hi = src.get(byteOff + 1).toInt() shl 8
                (lo or hi).toShort().toInt()
            }
            out[outIdx++] = (mixed and 0xFF).toByte()
            out[outIdx++] = ((mixed shr 8) and 0xFF).toByte()
        }
        return out
    }

    private data class MediaMeta(
        val durationMs: Long,
        val bitrateBps: Long,
        val width: Int,
        val height: Int
    )

    private fun readMediaMeta(context: Context, uri: Uri, byteSize: Long): MediaMeta {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val reportedBitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toLongOrNull() ?: 0L
            val computedBitrate = if (reportedBitrate > 0L) {
                reportedBitrate
            } else if (durationMs > 0L && byteSize > 0L) {
                (byteSize * 8_000L) / durationMs
            } else 0L
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            MediaMeta(durationMs, computedBitrate, width, height)
        } catch (_: Exception) {
            MediaMeta(0L, 0L, 0, 0)
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun toMediaUri(location: String): Uri? = try {
        if (LoopVaultStorage.isContentUri(location)) {
            Uri.parse(location)
        } else {
            val f = File(location)
            if (f.exists()) Uri.fromFile(f) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun isWorthUsing(compressed: File, originalBytes: Long): Boolean =
        compressed.exists() &&
            compressed.length() > 0L &&
            compressed.length() < (originalBytes * MAX_ACCEPTED_RATIO).toLong()

    private fun computeTimeoutMs(durationMs: Long, isVideo: Boolean): Long {
        val floor = if (isVideo) 2L * 60L * 1000L else 60L * 1000L
        val ceiling = 15L * 60L * 1000L
        val estimated = if (durationMs > 0L) durationMs / 2L else floor
        return estimated.coerceIn(floor, ceiling)
    }

    private fun pruneStaleCacheFiles(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { file ->
            if (now - file.lastModified() > STALE_TEMP_AGE_MS) {
                safeDelete(file)
            }
        }
    }

    private fun safeDelete(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {
        }
    }

    private fun formatMb(bytes: Long): String =
        if (bytes >= 1_000_000L) {
            "%.1f MB".format(Locale.US, bytes / 1_048_576.0)
        } else {
            "${(bytes / 1024L).coerceAtLeast(1L)} KB"
        }
}
