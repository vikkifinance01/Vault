package com.example.capture

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoIntegrityAndMergeTest {

    @Test
    fun `normal sequential video timestamps preserve timing and have zero duplicates`() {
        val rawPts = listOf(0L, 33_333L, 66_666L, 99_999L, 133_332L)
        val summary = MediaTimelineAnalyzer.analyzeVideoTimestamps(
            rawDecodeOrderPtsUs = rawPts,
            syncFrameCount = 1
        )
        val normalized = rawPts.map { MediaTimelineAnalyzer.normalizePtsWithOrigin(it, summary.minPtsUs) }

        assertEquals(rawPts, normalized)
        assertEquals(5, summary.sampleCount)
        assertEquals(1, summary.syncFrameCount)
        assertEquals(0, summary.duplicatePtsCount)
        assertFalse(summary.hasOutOfOrderBFrames)
        assertEquals(133_332L, summary.presentationSpanUs)
        assertEquals(133_332L + 33_333L, summary.durationUs)
    }

    @Test
    fun `reordered B-frame timestamps preserve all distinct presentation times without clamping`() {
        val rawPts = listOf(0L, 99_999L, 33_333L, 66_666L, 199_998L, 133_332L, 166_665L)
        val summary = MediaTimelineAnalyzer.analyzeVideoTimestamps(
            rawDecodeOrderPtsUs = rawPts,
            syncFrameCount = 2
        )
        val normalized = rawPts.map { MediaTimelineAnalyzer.normalizePtsWithOrigin(it, summary.minPtsUs) }

        // Exact decode order and all 7 distinct timestamps preserved (old clamp collapsed 7 -> 3).
        assertEquals(rawPts, normalized)
        assertEquals(7, normalized.distinct().size)
        assertEquals(0, summary.duplicatePtsCount)
        assertTrue(summary.hasOutOfOrderBFrames)
        assertEquals(0L, summary.minPtsUs)
        assertEquals(199_998L, summary.maxPtsUs)
        assertEquals(33_333L, summary.estimatedLastFrameDurationUs)
        assertEquals(199_998L + 33_333L, summary.durationUs)
    }

    @Test
    fun `audio cutoff matches actual video duration and rejects excessive audio tail`() {
        val rawPts = listOf(0L, 99_999L, 33_333L, 66_666L, 199_998L, 133_332L, 166_665L)
        val timing = MediaTimelineAnalyzer.analyzeVideoTimestamps(rawPts, syncFrameCount = 2)
        val cutoffUs = MediaTimelineAnalyzer.computeAudioCutoffUs(timing)
        assertEquals(timing.durationUs, cutoffUs)

        val original = healthyReport("orig_front.mp4", timing, audioUs = 0L)
        val mergedWithLongAudio = healthyReport(
            "cand_long_audio.mp4",
            timing,
            audioUs = timing.durationUs + 600_000L // 600ms tail past video end
        )
        val cmp = MediaTimelineAnalyzer.compareMergedAgainstOriginal(original, mergedWithLongAudio)
        assertFalse(cmp.isValid)
        assertEquals(DualCaptureDiagnosis.REMUX_DEFECT, cmp.diagnosis)
        assertTrue(cmp.issues.any { it.contains("Audio extends") })
    }

    @Test
    fun `missing audio fails comparison and preserves original video`() = runTest {
        val timing = MediaTimelineAnalyzer.analyzeVideoTimestamps(
            listOf(0L, 33_333L, 66_666L, 99_999L),
            syncFrameCount = 1
        )
        val original = healthyReport("orig_front.mp4", timing, audioUs = 0L)
        val mergedNoAudio = healthyReport("cand_no_audio.mp4", timing, audioUs = 0L)
            .copy(hasAudioTrack = false)

        val deleted = mutableListOf<String>()
        val outcome = AudioTrackMerger.executeSafeNonDestructiveReplacement(
            originalLocation = original.location,
            mergeCandidate = { mergedNoAudio.location to null },
            validateCandidate = { MediaTimelineAnalyzer.compareMergedAgainstOriginal(original, mergedNoAudio) },
            commitAndVerifyDb = { error("DB must not update when candidate lacks audio") },
            isInActivePlayback = { false },
            deleteFile = { loc -> deleted.add(loc); true },
            fileSize = { 123_456L },
            defaultVideoTiming = timing,
            defaultAudioDurationUs = 0L
        )

        assertTrue(outcome is AudioTrackMerger.SafeReplacementOutcome.KeptOriginal)
        val kept = outcome as AudioTrackMerger.SafeReplacementOutcome.KeptOriginal
        assertEquals(DualCaptureDiagnosis.REMUX_DEFECT, kept.diagnosis)
        assertTrue(kept.discardedCandidate)
        assertEquals(listOf("cand_no_audio.mp4"), deleted)
        assertFalse(deleted.contains(original.location))
    }

    @Test
    fun `truncated original video classifies as Case B SOURCE_TRUNCATED`() {
        val shortTiming = MediaTimelineAnalyzer.analyzeVideoTimestamps(
            listOf(0L, 33_333L, 66_666L),
            syncFrameCount = 1
        )
        val rearHealthy = healthyReport(
            "rear.mp4",
            MediaTimelineAnalyzer.analyzeVideoTimestamps(listOf(0L, 33_333L, 66_666L, 99_999L), 1),
            audioUs = 130_000L
        )
        val frontTruncated = healthyReport("front_short.mp4", shortTiming, audioUs = 0L)
            .copy(
                status = VideoHealthStatus.INCOMPLETE,
                issues = listOf("Actual video duration (99ms) is shorter than requested (5000ms).")
            )

        val diagnosis = MediaTimelineAnalyzer.classifyDualCapture(
            originalPrimary = rearHealthy,
            originalSecondary = frontTruncated,
            mergedSecondary = null
        )
        assertEquals(DualCaptureDiagnosis.SOURCE_TRUNCATED, diagnosis)
        assertEquals(99L, frontTruncated.actualVideoDurationMs)
    }

    @Test
    fun `failed merge preserves original without touching database`() = runTest {
        val timing = MediaTimelineAnalyzer.analyzeVideoTimestamps(listOf(0L, 33_333L), 1)
        val deleted = mutableListOf<String>()
        var dbUpdated = false

        val outcome = AudioTrackMerger.executeSafeNonDestructiveReplacement(
            originalLocation = "orig_front.mp4",
            mergeCandidate = { null to "MediaMuxer stop failed" },
            validateCandidate = { error("Should not validate when merge failed") },
            commitAndVerifyDb = { dbUpdated = true; true },
            isInActivePlayback = { false },
            deleteFile = { deleted.add(it); true },
            fileSize = { 0L },
            defaultVideoTiming = timing,
            defaultAudioDurationUs = 60_000L
        )

        assertTrue(outcome is AudioTrackMerger.SafeReplacementOutcome.KeptOriginal)
        val kept = outcome as AudioTrackMerger.SafeReplacementOutcome.KeptOriginal
        assertEquals("MediaMuxer stop failed", kept.reason)
        assertFalse(kept.discardedCandidate)
        assertFalse(dbUpdated)
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `failed database update discards candidate and preserves original`() = runTest {
        val timing = MediaTimelineAnalyzer.analyzeVideoTimestamps(listOf(0L, 33_333L, 66_666L), 1)
        val original = healthyReport("orig_front.mp4", timing, audioUs = 0L)
        val merged = healthyReport("cand_merged.mp4", timing, audioUs = timing.durationUs)
        val deleted = mutableListOf<String>()

        val outcome = AudioTrackMerger.executeSafeNonDestructiveReplacement(
            originalLocation = original.location,
            mergeCandidate = { merged.location to null },
            validateCandidate = { MediaTimelineAnalyzer.compareMergedAgainstOriginal(original, merged) },
            commitAndVerifyDb = { throw IllegalStateException("SQLite disk full") },
            isInActivePlayback = { false },
            deleteFile = { deleted.add(it); true },
            fileSize = { 50_000L },
            defaultVideoTiming = timing,
            defaultAudioDurationUs = timing.durationUs
        )

        assertTrue(outcome is AudioTrackMerger.SafeReplacementOutcome.KeptOriginal)
        val kept = outcome as AudioTrackMerger.SafeReplacementOutcome.KeptOriginal
        assertTrue(kept.discardedCandidate)
        assertTrue(kept.reason.contains("SQLite disk full"))
        assertEquals(listOf("cand_merged.mp4"), deleted)
    }

    @Test
    fun `invalid replacement MP4 with collapsed B-frame timestamps classifies as Case A REMUX_DEFECT`() = runTest {
        val rawPts = listOf(0L, 99_999L, 33_333L, 66_666L, 199_998L, 133_332L, 166_665L)
        val clampedPts = listOf(0L, 99_999L, 99_999L, 99_999L, 199_998L, 199_998L, 199_998L)

        val origTiming = MediaTimelineAnalyzer.analyzeVideoTimestamps(rawPts, syncFrameCount = 2)
        val brokenTiming = MediaTimelineAnalyzer.analyzeVideoTimestamps(clampedPts, syncFrameCount = 2)

        val original = healthyReport("orig_front.mp4", origTiming, audioUs = 0L)
        val brokenMerged = healthyReport("cand_corrupt.mp4", brokenTiming, audioUs = brokenTiming.durationUs)

        val deleted = mutableListOf<String>()
        val outcome = AudioTrackMerger.executeSafeNonDestructiveReplacement(
            originalLocation = original.location,
            mergeCandidate = { brokenMerged.location to null },
            validateCandidate = { MediaTimelineAnalyzer.compareMergedAgainstOriginal(original, brokenMerged) },
            commitAndVerifyDb = { error("Must not commit corrupt replacement") },
            isInActivePlayback = { false },
            deleteFile = { deleted.add(it); true },
            fileSize = { 99_000L },
            defaultVideoTiming = origTiming,
            defaultAudioDurationUs = origTiming.durationUs
        )

        assertTrue(outcome is AudioTrackMerger.SafeReplacementOutcome.KeptOriginal)
        val kept = outcome as AudioTrackMerger.SafeReplacementOutcome.KeptOriginal
        assertEquals(DualCaptureDiagnosis.REMUX_DEFECT, kept.diagnosis)
        assertTrue(kept.reason.contains("duplicate presentation timestamps"))
        assertEquals(listOf("cand_corrupt.mp4"), deleted)
    }

    @Test
    fun `original video is preserved while in active playback even after verified DB swap`() = runTest {
        val timing = MediaTimelineAnalyzer.analyzeVideoTimestamps(
            listOf(0L, 99_999L, 33_333L, 66_666L, 199_998L),
            syncFrameCount = 2
        )
        val original = healthyReport("orig_front.mp4", timing, audioUs = 0L)
        val merged = healthyReport("cand_merged.mp4", timing, audioUs = timing.durationUs)
        val deleted = mutableListOf<String>()

        val outcome = AudioTrackMerger.executeSafeNonDestructiveReplacement(
            originalLocation = original.location,
            mergeCandidate = { merged.location to null },
            validateCandidate = { MediaTimelineAnalyzer.compareMergedAgainstOriginal(original, merged) },
            commitAndVerifyDb = { true },
            isInActivePlayback = { loc -> loc == original.location },
            deleteFile = { deleted.add(it); true },
            fileSize = { 200_000L },
            defaultVideoTiming = timing,
            defaultAudioDurationUs = timing.durationUs
        )

        assertTrue(outcome is AudioTrackMerger.SafeReplacementOutcome.Replaced)
        val replaced = outcome as AudioTrackMerger.SafeReplacementOutcome.Replaced
        assertEquals("cand_merged.mp4", replaced.newLocation)
        assertFalse(replaced.deletedOriginal)
        assertTrue(deleted.isEmpty())
    }

    private fun healthyReport(
        location: String,
        timing: VideoTimingSummary,
        audioUs: Long
    ) = VideoValidationReport(
        location = location,
        status = VideoHealthStatus.HEALTHY,
        mimeType = "video/avc",
        byteSize = 100_000L,
        hasVideoTrack = true,
        hasAudioTrack = audioUs > 0L,
        videoTiming = timing,
        audioDurationUs = audioUs
    )
}
