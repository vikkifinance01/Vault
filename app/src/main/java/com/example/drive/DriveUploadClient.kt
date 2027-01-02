package com.example.drive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

data class DriveUploadReceipt(
    val fileId: String,
    val sizeBytes: Long?
)

class DriveUploadClient {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    fun findOrCreateFolder(
        accessToken: String,
        folderName: String,
        parentFolderId: String? = null
    ): Result<String> = runCatching {
        val escaped = folderName.replace("'", "\\'")
        val parentClause = if (!parentFolderId.isNullOrBlank()) " and '$parentFolderId' in parents" else ""
        val query = "name='$escaped' and mimeType='application/vnd.google-apps.folder'$parentClause and trashed=false"
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val listUrl = "https://www.googleapis.com/drive/v3/files?q=$encodedQuery&fields=files(id,name)&pageSize=1"

        val listReq = Request.Builder()
            .url(listUrl)
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()

        httpClient.newCall(listReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Drive folder lookup failed (HTTP ${resp.code}): ${extractErrorMessage(body)}")
            }
            val files = JSONObject(body).optJSONArray("files")
            if (files != null && files.length() > 0) {
                return@runCatching files.getJSONObject(0).getString("id")
            }
        }

        val createMeta = JSONObject().apply {
            put("name", folderName)
            put("mimeType", "application/vnd.google-apps.folder")
            if (!parentFolderId.isNullOrBlank()) {
                put("parents", listOf(parentFolderId))
            }
        }.toString()

        val createReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?fields=id")
            .addHeader("Authorization", "Bearer $accessToken")
            .post(createMeta.toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .build()

        httpClient.newCall(createReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Drive folder creation failed (HTTP ${resp.code}): ${extractErrorMessage(body)}")
            }
            JSONObject(body).getString("id")
        }
    }

    fun fetchAccountEmail(accessToken: String): Result<String?> =
        fetchAccountEmailVerified(accessToken).recover { null }

    fun fetchAccountEmailVerified(accessToken: String): Result<String?> = runCatching {
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)")
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Drive API verification failed (HTTP ${resp.code}): ${extractErrorMessage(body)}")
            }
            JSONObject(body).optJSONObject("user")?.optString("emailAddress")?.takeIf { it.isNotBlank() }
        }
    }

    fun uploadSegmentMultipart(
        accessToken: String,
        folderId: String,
        file: File,
        mimeType: String,
        description: String,
        onProgress: (Int) -> Unit
    ): Result<String> = runCatching {
        require(file.exists() && file.length() > 0L) { "Recording file is missing or empty." }
        uploadStreamMultipart(
            accessToken = accessToken,
            folderId = folderId,
            displayName = file.name,
            contentLength = file.length(),
            mimeType = mimeType,
            description = description,
            openStream = { FileInputStream(file) },
            onProgress = onProgress
        ).getOrThrow()
    }

    fun uploadStreamMultipart(
        accessToken: String,
        folderId: String,
        displayName: String,
        contentLength: Long,
        mimeType: String,
        description: String,
        openStream: () -> java.io.InputStream?,
        onProgress: (Int) -> Unit
    ): Result<String> = uploadStreamMultipartVerified(
        accessToken = accessToken,
        folderId = folderId,
        displayName = displayName,
        contentLength = contentLength,
        mimeType = mimeType,
        description = description,
        openStream = openStream,
        onProgress = onProgress
    ).map { it.fileId }

    fun uploadStreamMultipartVerified(
        accessToken: String,
        folderId: String,
        displayName: String,
        contentLength: Long,
        mimeType: String,
        description: String,
        openStream: () -> java.io.InputStream?,
        onProgress: (Int) -> Unit
    ): Result<DriveUploadReceipt> = runCatching {
        require(contentLength > 0L) { "File is missing or empty." }

        val boundary = "loopvault_${UUID.randomUUID().toString().replace("-", "")}"
        val metadata = JSONObject().apply {
            put("name", displayName)
            put("parents", listOf(folderId))
            put("description", description)
        }.toString()

        val requestBody = object : RequestBody() {
            private val headerPart = buildString {
                append("--$boundary\r\n")
                append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                append(metadata)
                append("\r\n--$boundary\r\n")
                append("Content-Type: $mimeType\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)

            private val footerPart = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)

            override fun contentType() = "multipart/related; boundary=$boundary".toMediaType()

            override fun contentLength(): Long = headerPart.size.toLong() + contentLength + footerPart.size.toLong()

            override fun writeTo(sink: BufferedSink) {
                sink.write(headerPart)
                val totalBytes = contentLength.coerceAtLeast(1L)
                var uploaded = 0L
                var lastPct = -1
                val buffer = ByteArray(16 * 1024)
                val stream = openStream() ?: error("Unable to open local file stream for $displayName.")
                stream.use { fis ->
                    while (true) {
                        val read = fis.read(buffer)
                        if (read == -1) break
                        sink.write(buffer, 0, read)
                        uploaded += read
                        val pct = ((uploaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                        if (pct >= lastPct + 5 || pct == 99) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
                sink.write(footerPart)
            }
        }

        val req = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,size")
            .addHeader("Authorization", "Bearer $accessToken")
            .post(requestBody)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Drive upload failed (HTTP ${resp.code}): ${extractErrorMessage(body)}")
            }
            val json = JSONObject(body)
            onProgress(100)
            DriveUploadReceipt(
                fileId = json.getString("id"),
                sizeBytes = json.optString("size").toLongOrNull()
            )
        }
    }

    fun updateFileMedia(
        accessToken: String,
        fileId: String,
        file: File,
        mimeType: String
    ): Result<String> = runCatching {
        require(file.exists() && file.length() > 0L) { "CSV file is missing or empty." }
        updateBytesMedia(accessToken, fileId, file.readBytes(), mimeType).getOrThrow()
    }

    fun updateBytesMedia(
        accessToken: String,
        fileId: String,
        bytes: ByteArray,
        mimeType: String
    ): Result<String> = updateBytesMediaVerified(accessToken, fileId, bytes, mimeType).map { it.fileId }

    fun updateBytesMediaVerified(
        accessToken: String,
        fileId: String,
        bytes: ByteArray,
        mimeType: String
    ): Result<DriveUploadReceipt> = runCatching {
        require(bytes.isNotEmpty()) { "File content is empty." }
        val req = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files/$fileId?uploadType=media&fields=id,size")
            .addHeader("Authorization", "Bearer $accessToken")
            .patch(bytes.toRequestBody(mimeType.toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Drive file update failed (HTTP ${resp.code}): ${extractErrorMessage(body)}")
            }
            val json = JSONObject(body)
            DriveUploadReceipt(
                fileId = json.optString("id", fileId),
                sizeBytes = json.optString("size").toLongOrNull()
            )
        }
    }

    /**
     * Confirms Google Drive reports the uploaded file as non-trashed and with a byte size
     * matching [expectedBytes] before local cleanup is permitted.
     */
    fun verifyRemoteFileSize(
        accessToken: String,
        fileId: String,
        expectedBytes: Long,
        knownRemoteSize: Long? = null
    ): Result<Boolean> = runCatching {
        if (fileId.isBlank() || expectedBytes <= 0L) return@runCatching false
        if (knownRemoteSize != null) {
            return@runCatching knownRemoteSize == expectedBytes
        }
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId?fields=id,size,trashed")
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Drive verification check failed (HTTP ${resp.code}): ${extractErrorMessage(body)}")
            }
            val json = JSONObject(body)
            val trashed = json.optBoolean("trashed", false)
            val remoteSize = json.optString("size").toLongOrNull()
            !trashed && remoteSize != null && remoteSize == expectedBytes
        }
    }

    companion object {
        fun isDriveApiDisabledError(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val lower = message.lowercase()
            return lower.contains("accessnotconfigured") ||
                lower.contains("has not been used") ||
                lower.contains("is disabled") ||
                lower.contains("enable it by visiting")
        }
    }

    private fun extractErrorMessage(body: String): String = try {
        JSONObject(body).optJSONObject("error")?.optString("message")
            ?.takeIf { it.isNotBlank() } ?: body.take(180)
    } catch (_: Exception) {
        body.take(180).ifBlank { "Unknown Drive API error" }
    }
}
