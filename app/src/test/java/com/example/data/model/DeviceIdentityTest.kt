package com.example.data.model

import com.example.activity.DailyCsvExporter
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceIdentityTest {

    @Test
    fun formatsModelWithoutDuplicateManufacturer() {
        assertEquals("Google Pixel 9 Pro", DeviceIdentity.formatModelName("google", "Pixel 9 Pro"))
        assertEquals("Samsung SM-S928B", DeviceIdentity.formatModelName("Samsung", "Samsung SM-S928B"))
        assertEquals("Android Device", DeviceIdentity.formatModelName("", ""))
    }

    @Test
    fun sanitizesDriveFolderAndFileName() {
        assertEquals("Work Phone S24", DeviceIdentity.sanitizeForDriveFolder("Work/Phone:S24?*"))
        assertEquals("Work_Phone_S24", DeviceIdentity.sanitizeForFileName("Work/Phone:S24?*"))
        assertEquals(
            "loopvault_master_Work_Phone_2027-01.xlsx",
            DailyCsvExporter.excelFileNameForMonth("2027-01-01", "Work Phone")
        )
    }
}
