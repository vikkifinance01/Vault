package com.example.data.model

import android.os.Build

/**
 * Resolves a human-friendly device name used both as a column in every sheet of the
 * monthly master Excel workbook and as a dedicated subfolder inside Google Drive so
 * multiple phones backing up to the same account stay completely separate.
 */
object DeviceIdentity {

    fun defaultDeviceName(): String = formatModelName(Build.MANUFACTURER, Build.MODEL)

    fun formatModelName(manufacturer: String?, model: String?): String {
        val mfg = manufacturer.orEmpty().trim()
        val mdl = model.orEmpty().trim()
        val raw = when {
            mdl.isBlank() && mfg.isBlank() -> "Android Device"
            mfg.isBlank() -> mdl
            mdl.isBlank() -> mfg.replaceFirstChar { it.uppercase() }
            mdl.startsWith(mfg, ignoreCase = true) -> mdl
            else -> "${mfg.replaceFirstChar { it.uppercase() }} $mdl"
        }
        return sanitizeForDriveFolder(raw).ifBlank { "Android Device" }
    }

    fun resolve(customName: String?): String {
        val trimmed = customName?.trim().orEmpty()
        return if (trimmed.isNotBlank()) sanitizeForDriveFolder(trimmed) else defaultDeviceName()
    }

    fun sanitizeForDriveFolder(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(48)
            .ifBlank { "Android Device" }

    fun sanitizeForFileName(name: String): String =
        sanitizeForDriveFolder(name)
            .replace(Regex("""[^A-Za-z0-9_-]+"""), "_")
            .trim('_')
            .take(32)
            .ifBlank { "device" }
}
