package com.example.activity

import com.example.data.model.ActivityCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class ConnectivityStatusMonitorTest {

    @Test
    fun noTransitionsWhenStateUnchanged() {
        val result = ConnectivityStatusMonitor.evaluateTransitions(
            previousWifiOn = true,
            previousMobileOn = false,
            currentWifiOn = true,
            currentMobileOn = false,
            timestampMs = 1_700_000_000_000L
        )
        assertTrue(result.entries.isEmpty())
        assertTrue(result.nextWifiOn)
        assertEquals(false, result.nextMobileOn)
    }

    @Test
    fun logsWifiOnToOffTransition() {
        val result = ConnectivityStatusMonitor.evaluateTransitions(
            previousWifiOn = true,
            previousMobileOn = true,
            currentWifiOn = false,
            currentMobileOn = true,
            timestampMs = 1_700_000_001_000L
        )
        assertEquals(1, result.entries.size)
        val entry = result.entries.single()
        assertEquals(ActivityCategory.CONNECTIVITY.name, entry.category)
        assertEquals("Wi-Fi", entry.source)
        assertEquals("OFF", entry.direction)
        assertEquals("Wi-Fi turned OFF", entry.title)
        assertTrue(entry.detail.contains("ON → OFF"))
    }

    @Test
    fun logsMobileDataOffToOnAndWifiOffTogether() {
        val result = ConnectivityStatusMonitor.evaluateTransitions(
            previousWifiOn = true,
            previousMobileOn = false,
            currentWifiOn = false,
            currentMobileOn = true,
            timestampMs = 1_700_000_002_000L
        )
        assertEquals(2, result.entries.size)
        val wifi = result.entries.first { it.source == "Wi-Fi" }
        val mobile = result.entries.first { it.source == "Mobile Data" }
        assertEquals("OFF", wifi.direction)
        assertEquals("ON", mobile.direction)
        assertTrue(mobile.detail.contains("OFF → ON"))
    }

    @Test
    fun connectivityStatusSheetSerializesInWorkbook() {
        val bytes = XlsxWorkbookWriter.buildWorkbookBytes(
            listOf(
                ExcelSheet(
                    name = "Connectivity Status",
                    headers = listOf("Date", "Time", "Network", "Transition", "Previous State", "New State"),
                    rows = listOf(listOf("2026-12-31", "09:15:00", "Wi-Fi", "ON → OFF", "ON", "OFF"))
                )
            )
        )
        val xmlEntries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                xmlEntries[entry.name] = zis.readBytes().toString(Charsets.UTF_8)
                entry = zis.nextEntry
            }
        }
        assertTrue(xmlEntries["xl/workbook.xml"]?.contains("Connectivity Status") == true)
        assertTrue(xmlEntries["xl/worksheets/sheet1.xml"]?.contains("Wi-Fi") == true)
        assertTrue(xmlEntries["xl/worksheets/sheet1.xml"]?.contains("ON → OFF") == true)
    }
}
