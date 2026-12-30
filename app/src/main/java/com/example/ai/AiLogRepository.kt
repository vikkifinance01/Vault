package com.example.ai

import android.util.Log
import com.example.data.db.ActivityLogEntry
import com.example.data.db.EventLogEntry
import com.example.data.db.MediaSegment
import com.example.data.db.RecordingSession
import com.example.data.model.HardwareCapabilities
import com.example.data.model.LogScope
import com.example.data.model.RecorderSettings
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface AiStreamEvent {
    data object Thinking : AiStreamEvent
    data class Chunk(val accumulatedText: String) : AiStreamEvent
    data class Completed(val fullText: String) : AiStreamEvent
    data class Failed(val message: String) : AiStreamEvent
}

class AiLogRepository {

    companion object {
        private const val TAG = "AiLogRepository"
        const val MODEL_NAME = "gemini-4-carbon"

        private const val SYSTEM_PROMPT = """
You are LoopVault's deep-thinking log analyst.
Analyze ONLY the real recording session logs, segment metadata, audio spike events, mobile activity logs (calls, payments, messages, app usage), Drive sync statuses, and hardware capability facts provided in the prompt.
Rules:
1. Cite exact timestamps, segment IDs, peak decibel values, payment amounts/directions, call durations, and upload statuses whenever relevant.
2. Never fabricate recordings, payments, calls, transcripts, or events that are not present in the logs. If there is no data yet for the selected scope, state that clearly and suggest what to enable or record.
3. Highlight anomalies clearly: high dB spikes, large/unusual payments, missed calls, hardware fallbacks, unexpected gaps, or failed Drive/CSV uploads.
4. Keep responses well-structured, concise, and calm with clear section headings or short bullets.
"""
    }

    // Lazily initialized so Firebase.ai is only evaluated on the first AI query.
    // Uses gemini-4-carbon with ThinkingLevel.HIGH and NO maxOutputTokens per spec.
    private val deepThinkingModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = MODEL_NAME,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.HIGH
                }
            },
            systemInstruction = content { text(SYSTEM_PROMPT) }
        )
    }

    fun analyzeLogsStream(
        question: String,
        scope: LogScope,
        sessions: List<RecordingSession>,
        segments: List<MediaSegment>,
        events: List<EventLogEntry>,
        activities: List<ActivityLogEntry>,
        capabilities: HardwareCapabilities,
        settings: RecorderSettings
    ): Flow<AiStreamEvent> = flow {
        emit(AiStreamEvent.Thinking)
        val prompt = buildContextPrompt(
            question = question,
            scope = scope,
            sessions = sessions,
            segments = segments,
            events = events,
            activities = activities,
            capabilities = capabilities,
            settings = settings
        )

        try {
            val accumulated = StringBuilder()
            deepThinkingModel.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    emit(AiStreamEvent.Chunk(accumulated.toString()))
                }
            }
            val finalText = accumulated.toString()
            if (finalText.isNotBlank()) {
                emit(AiStreamEvent.Completed(finalText))
            } else {
                emit(AiStreamEvent.Failed("The model returned an empty response. Please try again."))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Firebase AI analysis failed", e)
            val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: "Unable to complete AI analysis. Check connectivity and App Check setup."
            emit(AiStreamEvent.Failed(msg))
        }
    }

    private fun buildContextPrompt(
        question: String,
        scope: LogScope,
        sessions: List<RecordingSession>,
        segments: List<MediaSegment>,
        events: List<EventLogEntry>,
        activities: List<ActivityLogEntry>,
        capabilities: HardwareCapabilities,
        settings: RecorderSettings
    ): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("LOG SCOPE: ${scope.label}")
        sb.appendLine("GENERATED AT: ${fmt.format(Date())}")
        sb.appendLine()
        sb.appendLine("=== DEVICE HARDWARE & SETTINGS ===")
        sb.appendLine("- Hardware: ${capabilities.summaryNote}")
        sb.appendLine("- Dual concurrent cameras supported: ${capabilities.supportsConcurrentDualCamera}")
        sb.appendLine("- Detected mics: ${capabilities.microphones.joinToString { it.label }.ifBlank { "Default only" }}")
        sb.appendLine("- Rolling buffer: ${settings.bufferMaxMinutes}m max / ${settings.segmentMinutes}m segments / ${settings.maxStorageGb}GB cap")
        sb.appendLine("- Audio spike threshold: ${settings.spikeThresholdDb} dB")
        sb.appendLine("- Drive auto-upload: ${settings.driveAutoUpload} (Daily YYYY-MM-DD folders: ${settings.dailyDriveFolders}, Wi-Fi only: ${settings.driveWifiOnly}, Folder: ${settings.driveFolderName}, Connected: ${!settings.driveAccountEmail.isNullOrBlank()})")
        sb.appendLine()

        sb.appendLine("=== MOBILE ACTIVITY LOGS — CALLS, PAYMENTS, MESSAGES, APPS (${activities.size}) ===")
        if (activities.isEmpty()) {
            sb.appendLine("No activity logs recorded in this scope.")
        } else {
            activities.take(150).forEach { a ->
                val amountTag = if (a.amount != null) " | Amt=${"%.2f".format(Locale.US, a.amount)} ${a.currency.orEmpty()}" else ""
                val durTag = if (a.durationSec != null) " | Dur=${a.durationSec}s" else ""
                sb.appendLine("- ${fmt.format(Date(a.timestampMs))} | ${a.category}/${a.direction} | ${a.source}$amountTag$durTag | ${a.title}: ${a.detail} [CSV=${a.syncStatus}]")
            }
        }
        sb.appendLine()

        sb.appendLine("=== SESSIONS (${sessions.size}) ===")
        if (sessions.isEmpty()) {
            sb.appendLine("None in this scope.")
        } else {
            sessions.take(25).forEach { s ->
                val endLabel = s.endTimeMs?.let { fmt.format(Date(it)) } ?: "ACTIVE"
                sb.appendLine("- Session #${s.id}: ${fmt.format(Date(s.startTimeMs))} -> $endLabel | Mode: ${s.effectiveMode} (req ${s.requestedMode}) | Lens: ${s.lensSummary} | Mic: ${s.micSummary} | Segments: ${s.totalSegments}")
            }
        }
        sb.appendLine()

        sb.appendLine("=== MEDIA SEGMENTS (${segments.size}) ===")
        if (segments.isEmpty()) {
            sb.appendLine("None in this scope.")
        } else {
            segments.take(80).forEach { seg ->
                val mb = "%.2f".format(Locale.US, seg.byteSize / (1024.0 * 1024.0))
                val durSec = seg.durationMs / 1000L
                val lockTag = if (seg.isLocked) "LOCKED" else "ROLLING"
                val errSuffix = seg.lastError?.let { " | err=$it" } ?: ""
                sb.appendLine("- Seg #${seg.id} (S#${seg.sessionId}): ${fmt.format(Date(seg.startTimeMs))} | ${durSec}s | ${mb}MB | ${seg.lensLabel} | Peak=${"%.1f".format(Locale.US, seg.peakDb)}dB Avg=${"%.1f".format(Locale.US, seg.avgDb)}dB | $lockTag | Drive=${seg.uploadStatus}${if (seg.localDeletedAfterSync) " (local freed)" else ""}$errSuffix")
            }
        }
        sb.appendLine()

        sb.appendLine("=== EVENT TIMELINE (${events.size}) ===")
        if (events.isEmpty()) {
            sb.appendLine("No events logged in this scope.")
        } else {
            events.take(150).forEach { ev ->
                val dbTag = ev.peakDb?.let { " [${"%.1f".format(Locale.US, it)} dB]" } ?: ""
                sb.appendLine("- ${fmt.format(Date(ev.timestampMs))} | ${ev.type} | ${ev.title}$dbTag: ${ev.detail}")
            }
        }
        sb.appendLine()
        sb.appendLine("=== USER QUESTION ===")
        sb.appendLine(question)
        return sb.toString()
    }
}
