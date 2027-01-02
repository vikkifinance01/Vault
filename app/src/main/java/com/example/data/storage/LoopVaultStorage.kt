package com.example.data.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StorageTarget(
    val location: String,
    val displayName: String,
    val mimeType: String,
    val uri: Uri? = null,
    val legacyFile: File? = null
)

/**
 * Manages local storage for recordings, call audio, and the monthly master Excel workbook.
 *
 * - Default mode (no custom folder selected): stores everything inside the hidden app-private
 *   vault directory (`<externalFilesDir>/.vault` with `.nomedia`), so neither recordings nor
 *   Excel workbooks show up in Android's Files, Recents, or Gallery apps.
 * - Custom folder mode: when the user selects a folder in Settings via SAF (`OpenDocumentTree`),
 *   writes clips, call audio, and the monthly Excel workbook inside that chosen folder (and adds
 *   `.nomedia` files so Gallery/Photos hide recorded media).
 *
 * Existing MediaStore URIs, SAF document URIs, and legacy file paths already stored in Room
 * continue to resolve cleanly for playback, sharing, Drive upload, and deletion.
 */
object LoopVaultStorage {
    const val ROOT_FOLDER_NAME = ".LoopVault"
    private const val FALLBACK_FOLDER_NAME = "LoopVault"
    private const val PRIVATE_VAULT_DIR_NAME = ".vault"
    const val RECORDINGS_SUBFOLDER = "recordings"
    const val CALL_RECORDINGS_SUBFOLDER = "call_recordings"
    const val CSV_SUBFOLDER = "activity_csv"
    const val XLSX_MIME_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

    const val PRIVATE_ROOT_LABEL = "Private Hidden Vault"
    const val PUBLIC_ROOT_LABEL = PRIVATE_ROOT_LABEL
    const val PUBLIC_RECORDINGS_LABEL = "$PRIVATE_ROOT_LABEL/$RECORDINGS_SUBFOLDER"
    const val PUBLIC_CSV_LABEL = "$PRIVATE_ROOT_LABEL/$CSV_SUBFOLDER"

    private const val PREFS_NAME = "loopvault_storage_prefs"
    private const val KEY_TREE_URI = "custom_tree_uri"
    private const val KEY_TREE_LABEL = "custom_tree_label"

    fun setCustomRootFolder(context: Context, treeUri: String?, label: String?) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (treeUri.isNullOrBlank()) {
                remove(KEY_TREE_URI)
                remove(KEY_TREE_LABEL)
            } else {
                putString(KEY_TREE_URI, treeUri)
                if (label.isNullOrBlank()) {
                    remove(KEY_TREE_LABEL)
                } else {
                    putString(KEY_TREE_LABEL, label)
                }
            }
        }.apply()
    }

    fun getCustomRootTreeUri(context: Context): Uri? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_TREE_URI, null)?.takeIf { it.isNotBlank() } ?: return null
        val uri = try { Uri.parse(raw) } catch (_: Exception) { return null }
        return if (hasPersistedWriteAccess(context, uri)) uri else null
    }

    fun rootFolderLabel(context: Context? = null): String {
        if (context == null) return PRIVATE_ROOT_LABEL
        val activeUri = getCustomRootTreeUri(context) ?: return PRIVATE_ROOT_LABEL
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_TREE_LABEL, null)?.takeIf { it.isNotBlank() }
        return saved ?: formatTreeLabel(activeUri)
    }

    fun dateFolderLabel(dateKey: String, context: Context? = null): String =
        "${rootFolderLabel(context)}/$dateKey"

    fun callRecordingsFolderLabel(dateKey: String, context: Context? = null): String =
        "${rootFolderLabel(context)}/$dateKey/$CALL_RECORDINGS_SUBFOLDER"

    fun formatTreeLabel(treeUri: Uri): String {
        val docId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            treeUri.lastPathSegment.orEmpty()
        }
        val cleaned = docId
            .replace("primary:", "Internal/")
            .replace(':', '/')
            .trim('/')
        return cleaned.ifBlank { "Selected Folder" }
    }

    fun hasPersistedWriteAccess(context: Context, treeUri: Uri): Boolean = try {
        val target = treeUri.toString()
        context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri.toString() == target && perm.isReadPermission && perm.isWritePermission
        }
    } catch (_: Exception) {
        false
    }

    fun isContentUri(location: String): Boolean = location.startsWith("content://")

    fun createRecordingTarget(
        context: Context,
        displayName: String,
        mimeType: String,
        dateKey: String = todayDateKey()
    ): StorageTarget {
        getCustomRootTreeUri(context)?.let { treeUri ->
            createSafTarget(
                context = context,
                treeUri = treeUri,
                subFolders = listOf(dateKey),
                displayName = displayName,
                mimeType = mimeType,
                replaceExisting = false,
                addNoMedia = true
            )?.let { return it }
        }
        val dir = privateVaultDir(context, dateKey)
        ensureNoMedia(dir)
        val file = File(dir, displayName)
        return StorageTarget(
            location = file.absolutePath,
            displayName = displayName,
            mimeType = mimeType,
            legacyFile = file
        )
    }

    fun openWritableDescriptor(context: Context, target: StorageTarget): ParcelFileDescriptor? = try {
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

    fun finalizePending(context: Context, target: StorageTarget) {
        val uri = target.uri ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == MediaStore.AUTHORITY) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, values, null, null)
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
        getCustomRootTreeUri(context)?.let { treeUri ->
            val target = createSafTarget(
                context = context,
                treeUri = treeUri,
                subFolders = listOf(CSV_SUBFOLDER),
                displayName = fileName,
                mimeType = "text/csv",
                replaceExisting = true,
                addNoMedia = true
            )
            if (target?.uri != null && writeBytesToUri(context, target.uri, bytes)) {
                return target
            }
        }
        val dir = privateVaultDir(context, CSV_SUBFOLDER)
        ensureNoMedia(dir)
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
        getCustomRootTreeUri(context)?.let { treeUri ->
            val target = createSafTarget(
                context = context,
                treeUri = treeUri,
                subFolders = listOf(dateKey),
                displayName = fileName,
                mimeType = XLSX_MIME_TYPE,
                replaceExisting = true,
                addNoMedia = true
            )
            if (target?.uri != null && writeBytesToUri(context, target.uri, xlsxBytes)) {
                return target
            }
        }
        val dir = privateVaultDir(context, dateKey)
        ensureNoMedia(dir)
        val file = File(dir, fileName)
        file.writeBytes(xlsxBytes)
        return StorageTarget(
            location = file.absolutePath,
            displayName = fileName,
            mimeType = XLSX_MIME_TYPE,
            legacyFile = file
        )
    }

    /**
     * Writes (or overwrites in place) the monthly master Excel workbook.
     * In default mode, saves inside the hidden app-private vault so Excel files never appear
     * in Android's Files, Recents, or Gallery apps, and removes any stale public duplicate
     * under Documents/.LoopVault/ only after the private file is verified written.
     */
    fun writeMonthlyExcel(
        context: Context,
        fileName: String,
        xlsxBytes: ByteArray
    ): StorageTarget {
        getCustomRootTreeUri(context)?.let { treeUri ->
            val target = createSafTarget(
                context = context,
                treeUri = treeUri,
                subFolders = emptyList(),
                displayName = fileName,
                mimeType = XLSX_MIME_TYPE,
                replaceExisting = true,
                addNoMedia = true
            )
            if (target?.uri != null && writeBytesToUri(context, target.uri, xlsxBytes)) {
                return target
            }
        }
        val dir = privateVaultDir(context, "")
        ensureNoMedia(dir)
        val file = File(dir, fileName)
        file.writeBytes(xlsxBytes)
        if (file.exists() && file.length() > 0L) {
            removePublicExcelDuplicate(context, fileName)
        }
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
        getCustomRootTreeUri(context)?.let { treeUri ->
            createSafTarget(
                context = context,
                treeUri = treeUri,
                subFolders = listOf(dateKey, CALL_RECORDINGS_SUBFOLDER),
                displayName = displayName,
                mimeType = mimeType,
                replaceExisting = false,
                addNoMedia = true
            )?.let { return it }
        }
        val dir = privateVaultDir(context, "$dateKey/$CALL_RECORDINGS_SUBFOLDER")
        ensureNoMedia(dir)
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
                val uri = Uri.parse(location)
                val deletedDoc = try {
                    if (DocumentsContract.isDocumentUri(context, uri)) {
                        DocumentsContract.deleteDocument(context.contentResolver, uri)
                    } else false
                } catch (_: Exception) {
                    false
                }
                deletedDoc || context.contentResolver.delete(uri, null, null) > 0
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

    /**
     * Checks if a newly picked tree URI can be accessed persistently with read+write rights.
     */
    fun takeFolderPermission(context: Context, treeUri: Uri): Boolean = try {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(treeUri, flags)
        true
    } catch (_: Exception) {
        false
    }

    fun releaseFolderPermission(context: Context, oldTreeUri: String?) {
        if (oldTreeUri.isNullOrBlank()) return
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.releasePersistableUriPermission(Uri.parse(oldTreeUri), flags)
        } catch (_: Exception) {
        }
    }

    /**
     * Removes any old duplicate master Excel workbook in public Documents/.LoopVault/ or
     * Documents/LoopVault/ so it stops appearing in Android's Files app.
     */
    fun removePublicExcelDuplicate(context: Context, fileName: String) {
        if (!fileName.endsWith(".xlsx", ignoreCase = true)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            for (root in listOf(ROOT_FOLDER_NAME, FALLBACK_FOLDER_NAME)) {
                val rel = "${Environment.DIRECTORY_DOCUMENTS}/$root/"
                findMediaStoreFile(context, collection, fileName, rel)?.let { uri ->
                    try {
                        context.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            val publicDocs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            if (publicDocs != null) {
                for (root in listOf(ROOT_FOLDER_NAME, FALLBACK_FOLDER_NAME)) {
                    val f = File(publicDocs, "$root/$fileName")
                    if (f.exists()) f.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun createSafTarget(
        context: Context,
        treeUri: Uri,
        subFolders: List<String>,
        displayName: String,
        mimeType: String,
        replaceExisting: Boolean,
        addNoMedia: Boolean
    ): StorageTarget? = try {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        var currentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        if (addNoMedia) ensureSafNoMedia(context, treeUri, currentDocUri)

        for (segment in subFolders) {
            val clean = segment.trim('/').ifBlank { continue }
            currentDocUri = findOrCreateSafFolder(context, treeUri, currentDocUri, clean) ?: return null
            if (addNoMedia) ensureSafNoMedia(context, treeUri, currentDocUri)
        }

        val docUri = if (replaceExisting) {
            findSafChild(context, treeUri, currentDocUri, displayName)?.first
                ?: DocumentsContract.createDocument(resolver, currentDocUri, mimeType, displayName)
        } else {
            DocumentsContract.createDocument(resolver, currentDocUri, mimeType, displayName)
        } ?: return null

        StorageTarget(
            location = docUri.toString(),
            displayName = displayName,
            mimeType = mimeType,
            uri = docUri
        )
    } catch (_: Exception) {
        null
    }

    private fun findOrCreateSafFolder(
        context: Context,
        treeUri: Uri,
        parentDocUri: Uri,
        folderName: String
    ): Uri? {
        val existing = findSafChild(context, treeUri, parentDocUri, folderName)
        if (existing != null && existing.second == DocumentsContract.Document.MIME_TYPE_DIR) {
            return existing.first
        }
        return try {
            DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                folderName
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun findSafChild(
        context: Context,
        treeUri: Uri,
        parentDocUri: Uri,
        displayName: String
    ): Pair<Uri, String>? {
        val parentDocId = DocumentsContract.getDocumentId(parentDocUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        return try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1)
                    if (name == displayName) {
                        val childId = cursor.getString(0)
                        val mime = cursor.getString(2).orEmpty()
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, childId) to mime
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureSafNoMedia(context: Context, treeUri: Uri, folderDocUri: Uri) {
        try {
            if (findSafChild(context, treeUri, folderDocUri, ".nomedia") != null) return
            DocumentsContract.createDocument(
                context.contentResolver,
                folderDocUri,
                "application/octet-stream",
                ".nomedia"
            )
        } catch (_: Exception) {
        }
    }

    private fun writeBytesToUri(context: Context, uri: Uri, bytes: ByteArray): Boolean = try {
        context.contentResolver.openOutputStream(uri, "wt")?.use { os ->
            os.write(bytes)
            os.flush()
        } ?: return false
        true
    } catch (_: Exception) {
        false
    }

    private fun privateVaultDir(context: Context, subFolder: String): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val root = File(base, PRIVATE_VAULT_DIR_NAME)
        if (!root.exists()) root.mkdirs()
        ensureNoMedia(root)
        val target = if (subFolder.isBlank()) root else File(root, subFolder)
        if (!target.exists()) target.mkdirs()
        return target
    }

    private fun ensureNoMedia(dir: File) {
        try {
            val nomedia = File(dir, ".nomedia")
            if (!nomedia.exists()) nomedia.createNewFile()
        } catch (_: Exception) {
        }
    }

    private fun todayDateKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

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
}
