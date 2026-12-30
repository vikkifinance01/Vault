package com.example.ui.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Formatters {
    fun durationClock(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0) {
            "%02d:%02d:%02d".format(Locale.US, hours, mins, secs)
        } else {
            "%02d:%02d".format(Locale.US, mins, secs)
        }
    }

    fun bytesLabel(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return "%.0f KB".format(Locale.US, kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return "%.1f MB".format(Locale.US, mb)
        val gb = mb / 1024.0
        return "%.2f GB".format(Locale.US, gb)
    }

    fun shortTime(ms: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))

    fun dateTimeShort(ms: Long): String =
        SimpleDateFormat("MMM d · HH:mm", Locale.US).format(Date(ms))

    fun dbLabel(db: Double): String = "${"%.0f".format(Locale.US, db)} dB"
}
