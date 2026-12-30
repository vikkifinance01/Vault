package com.example.data.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

data class StorageTarget(
    val location: String,
    val displayName: String,
    val mimeType: String,
    val uri: Uri? = null,
    val legacyFile: File? = null
)

/**
 * Stores recordings and daily CSV files inside the public Documents/LoopVault/ folder
 * without requesting broad storage permissions (uses MediaStore.Files on Android 10+).
 * Also remains backwards-compatible with any legacy internal File paths already stored in Room.
 */
object LoopVaultStorage {
    const val ROOT_FOLDER_NAME = ".LoopVault"
    private const val FALLBACK_FOLDER_NAME = "LoopVault"
    const val RECORDINGS_SUBFOLDER = "recordings"
    const val CALL_RECORDINGS_SUBFOLDER = "call_recordings"
    const val CSV_SUBFOLDER = "activity_csv"
    const val XLSX_MIME_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val PUBLIC_ROOT_LABEL = "Documents/$ROOT_FOLDER_NAME"
    const val PUBLIC_RECORDINGS_LABEL = "$PUBLIC_ROOT_LABEL/$RECORDINGS_SUBFOLDER"
    const val PUBLIC_CSV_LABEL = "$PUBLIC_ROOT_LABEL/$CSV_SUBFOLDER"

    fun dateFolderLabel(dateKey: String): String = "$PUBLIC_ROOT_LABEL/$dateKey"
    fun callRecordingsFolderLabel(dateKey: String): String = "$PUBLIC_ROOT_LABEL/$dateKey/$CALL_RECORDINGS_SUBFOLDER"

    private val recordingsRelativePath: String =
        "${Environment.DIRECTORY_DOCUMENTS}/$ROOT_FOLDER_NAME/$RECORDINGS_SUBFOLDER/"
    private val recordingsFallbackRelativePath: String =
        "${Environment.DIRECTORY_DOCUMENTS}/$FALLBACK_FOLDER_NAME/$RECORDINGS_SUBFOLDER/"
    private val csvRelativePath: String =
        "${Environment.DIRECTORY_DOCUMENTS}/$ROOT_FOLDER_NAME/$CSV_SUBFOLDER/"
    private val csvFallbackRelativePath: String =
        "${Environment.DIRECTORY_DOCUMENTS}/$FALLBACK_FOLDER_NAME/$CSV_SUBFOLDER/"

    private fun dateRelativePath(dateKey: String, root: String = ROOT_FOLDER_NAME): String =
        "${Environment.DIRECTORY_DOCUMENTS}/$root/$dateKey/"

    private fun callRecordingsRelativePath(dateKey: String, root: String = ROOT_FOLDER_NAME): String =
        "${Environment.DIRECTORY_DOCUMENTS}/$root/$dateKey/$CALL_RECORDINGS_SUBFOLDER/"

    fun isContentUri(location: String): Boolean = location.startsWith("content://")

    fun createRecordingTarget(
        context: Context,
        displayName: String,
        mimeType: String
    ): StorageTarget {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = insertMediaStoreFile(context, collection, displayName, mimeType, recordingsRelativePath)
                ?.also { ensureNoMediaFile(context, collection, recordingsRelativePath) }
                ?: insertMediaStoreFile(context, collection, displayName, mimeType, recordingsFallbackRelativePath)
                    ?.also { ensureNoMediaFile(context, collection, recordingsFallbackRelativePath) }
            if (uri != null) {
                return StorageTarget(
                    location = uri.toString(),
                    displayName = displayName,
                    mimeType = mimeType,
                    uri = uri
                )
            }
        }
        val legacyDir = legacyDocumentsDir(context, RECORDINGS_SUBFOLDER)
        ensureLegacyNoMedia(legacyDir)
        val file = File(legacyDir, displayName)
        return StorageTarget(
            location = file.absolutePath,
            displayName = displayName,
            mimeType = mimeType,
            legacyFile = file
        )
    }

    private fun insertMediaStoreFile(
        context: Context,
        collection: Uri,
        displayName: String,
        mimeType: String,
        relativePath: String
    ): Uri? = try {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        context.contentResolver.insert(collection, values)
    } catch (_: Exception) {
        null
    }

    private fun ensureNoMediaFile(context: Context, collection: Uri, relativePath: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            if (findMediaStoreFile(context, collection, ".nomedia", relativePath) != null) return
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, ".nomedia")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            }
            context.contentResolver.insert(collection, values)
        } catch (_: Exception) {
        }
    }

    private fun ensureLegacyNoMedia(dir: File) {
        try {
            val nomedia = File(dir, ".nomedia")
            if (!nomedia.exists()) nomedia.createNewFile()
        } catch (_: Exception) {
        }
    }

    fun openWritableDescriptor(context: Context, target: StorageTarget): ParcelFileDescriptor? {
        return try {
            when {
                target.uri != null -> context.contentResolver.openFileDescriptor(target.uri, "rw")
                target.legacyFile != null -> ParcelFileDescriptor.open(
                    target.legacyFile,
                    ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_READ_WRITE or
                        ParcelFileDescriptor.MODE_TRUNCATE
                )
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun finalizePending(context: Context, target: StorageTarget) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.uri != null) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(target.uri, values, null, null)
            } catch (_: Exception) {
            }
        }
    }

    fun writeDailyCsv(
        context: Context,
        fileName: String,
        contentUtf8WithBom: String
    ): StorageTarget {
        val bytes = contentUtf8WithBom.toByteArray(StandardCharsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val existingUri = findMediaStoreFile(context, collection, fileName, csvRelativePath)
                ?: findMediaStoreFile(context, collection, fileName, csvFallbackRelativePath)
            val targetUri = existingUri
                ?: insertMediaStoreFile(context, collection, fileName, "text/csv", csvRelativePath)
                ?: insertMediaStoreFile(context, collection, fileName, "text/csv", csvFallbackRelativePath)
            if (targetUri != null) {
                try {
                    context.contentResolver.openOutputStream(targetUri, "wt")?.use { os ->
                        os.write(bytes)
                        os.flush()
                    }
                    if (existingUri == null) {
                        val done = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        context.contentResolver.update(targetUri, done, null, null)
                    }
                    return StorageTarget(
                        location = targetUri.toString(),
                        displayName = fileName,
                        mimeType = "text/csv",
                        uri = targetUri
                    )
                } catch (_: Exception) {
                    // Fall through to legacy directory only if MediaStore write unexpectedly failed.
                }
            }
        }
        val dir = legacyDocumentsDir(context, CSV_SUBFOLDER)
        val file = File(dir, fileName)
        file.writeBytes(bytes)
        return StorageTarget(
            location = file.absolutePath,
            displayName = fileName,
            mimeType = "text/csv",
            legacyFile = file
        )
    }

    fun writeDailyExcel(
        context: Context,
        dateKey: String,
        fileName: String,
        xlsxBytes: ByteArray
    ): StorageTarget {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val primaryRel = dateRelativePath(dateKey, ROOT_FOLDER_NAME)
            val fallbackRel = dateRelativePath(dateKey, FALLBACK_FOLDER_NAME)
            val existingUri = findMediaStoreFile(context, collection, fileName, primaryRel)
                ?: findMediaStoreFile(context, collection, fileName, fallbackRel)
            val targetUri = existingUri
                ?: insertMediaStoreFile(context, collection, fileName, XLSX_MIME_TYPE, primaryRel)
                    ?.also { ensureNoMediaFile(context, collection, primaryRel) }
                ?: insertMediaStoreFile(context, collection, fileName, XLSX_MIME_TYPE, fallbackRel)
                    ?.also { ensureNoMediaFile(context, collection, fallbackRel) }
            if (targetUri != null) {
                try {
                    context.contentResolver.openOutputStream(targetUri, "wt")?.use { os ->
                        os.write(xlsxBytes)
                        os.flush()
                    }
                    if (existingUri == null) {
                        val done = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        context.contentResolver.update(targetUri, done, null, null)
                    }
                    return StorageTarget(
                        location = targetUri.toString(),
                        displayName = fileName,
                        mimeType = XLSX_MIME_TYPE,
                        uri = targetUri
                    )
                } catch (_: Exception) {
                }
            }
        }
        val dir = legacyDocumentsDir(context, dateKey)
        ensureLegacyNoMedia(dir)
        val file = File(dir, fileName)
        file.writeBytes(xlsxBytes)
        return StorageTarget(
            location = file.absolutePath,
            displayName = fileName,
            mimeType = XLSX_MIME_TYPE,
            legacyFile = file
        )
    }

    fun createCallRecordingTarget(
        context: Context,
        dateKey: String,
        displayName: String,
        mimeType: String = "audio/mp4"
    ): StorageTarget {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val primaryRel = callRecordingsRelativePath(dateKey, ROOT_FOLDER_NAME)
            val fallbackRel = callRecordingsRelativePath(dateKey, FALLBACK_FOLDER_NAME)
            val uri = insertMediaStoreFile(context, collection, displayName, mimeType, primaryRel)
                ?.also { ensureNoMediaFile(context, collection, primaryRel) }
                ?: insertMediaStoreFile(context, collection, displayName, mimeType, fallbackRel)
                    ?.also { ensureNoMediaFile(context, collection, fallbackRel) }
            if (uri != null) {
                return StorageTarget(
                    location = uri.toString(),
                    displayName = displayName,
                    mimeType = mimeType,
                    uri = uri
                )
            }
        }
        val dir = legacyDocumentsDir(context, "$dateKey/$CALL_RECORDINGS_SUBFOLDER")
        ensureLegacyNoMedia(dir)
        val file = File(dir, displayName)
        return StorageTarget(
            location = file.absolutePath,
            displayName = displayName,
            mimeType = mimeType,
            legacyFile = file
        )
    }

    fun copyUriToCallRecordingFolder(
        context: Context,
        dateKey: String,
        sourceUri: Uri
    ): StorageTarget? {
        val originalName = displayName(context, sourceUri.toString())
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .ifBlank { "call_${System.currentTimeMillis()}.m4a" }
        val mime = context.contentResolver.getType(sourceUri) ?: "audio/mp4"
        val target = createCallRecordingTarget(context, dateKey, originalName, mime)
        return try {
            val input = context.contentResolver.openInputStream(sourceUri) ?: run {
                delete(context, target.location)
                return null
            }
            val output = when {
                target.uri != null -> context.contentResolver.openOutputStream(target.uri, "wt")
                target.legacyFile != null -> target.legacyFile.outputStream()
                else -> null
            } ?: run {
                input.close()
                delete(context, target.location)
                return null
            }
            input.use { fis ->
                output.use { fos ->
                    fis.copyTo(fos)
                    fos.flush()
                }
            }
            finalizePending(context, target)
            if (byteSize(context, target.location) <= 0L) {
                delete(context, target.location)
                null
            } else {
                target
            }
        } catch (_: Exception) {
            delete(context, target.location)
            null
        }
    }

    fun exists(context: Context, location: String?): Boolean {
        if (location.isNullOrBlank()) return false
        return if (isContentUri(location)) {
            byteSize(context, location) > 0L
        } else {
            val file = File(location)
            file.exists() && file.length() > 0L
        }
    }

    fun byteSize(context: Context, location: String?): Long {
        if (location.isNullOrBlank()) return 0L
        if (!isContentUri(location)) {
            val file = File(location)
            return if (file.exists()) file.length() else 0L
        }
        val uri = Uri.parse(location)
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    val size = cursor.getLong(0)
                    if (size > 0L) return size
                }
            }
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length >= 0L) afd.length else 0L
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun displayName(context: Context, location: String): String {
        if (!isContentUri(location)) return File(location).name
        val uri = Uri.parse(location)
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    cursor.getString(0)
                } else null
            } ?: uri.lastPathSegment ?: "loopvault_file"
        } catch (_: Exception) {
            uri.lastPathSegment ?: "loopvault_file"
        }
    }

    fun openInputStream(context: Context, location: String): InputStream? = try {
        if (isContentUri(location)) {
            context.contentResolver.openInputStream(Uri.parse(location))
        } else {
            val file = File(location)
            if (file.exists()) FileInputStream(file) else null
        }
    } catch (_: Exception) {
        null
    }

    fun readBytes(context: Context, location: String): ByteArray? = try {
        openInputStream(context, location)?.use { it.readBytes() }
    } catch (_: Exception) {
        null
    }

    fun delete(context: Context, location: String?): Boolean {
        if (location.isNullOrBlank()) return false
        return try {
            if (isContentUri(location)) {
                context.contentResolver.delete(Uri.parse(location), null, null) > 0
            } else {
                val file = File(location)
                if (file.exists()) file.delete() else false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun toShareUri(context: Context, location: String): Uri? = try {
        if (isContentUri(location)) {
            Uri.parse(location)
        } else {
            val file = File(location)
            if (file.exists()) {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } else null
        }
    } catch (_: Exception) {
        null
    }

    fun toPlaybackUri(context: Context, location: String): Uri? = try {
        if (isContentUri(location)) {
            Uri.parse(location)
        } else {
            val file = File(location)
            if (file.exists()) Uri.fromFile(file) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun findMediaStoreFile(
        context: Context,
        collection: Uri,
        displayName: String,
        relativePath: String
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val args = arrayOf(displayName, relativePath)
        return try {
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(collection, id)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun legacyDocumentsDir(context: Context, subFolder: String): File {
        @Suppress("DEPRECATION")
        val publicDocs = try {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        } catch (_: Exception) {
            null
        }
        if (publicDocs != null) {
            val target = File(publicDocs, "$ROOT_FOLDER_NAME/$subFolder")
            if (target.exists() || target.mkdirs()) {
                if (target.canWrite()) return target
            }
        }
        val appDocs = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val fallback = File(appDocs, "$ROOT_FOLDER_NAME/$subFolder")
        if (!fallback.exists()) fallback.mkdirs()
        return fallback
    }
}
