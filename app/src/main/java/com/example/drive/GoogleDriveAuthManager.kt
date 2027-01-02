package com.example.drive

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.MessageDigest
import kotlin.coroutines.resume

sealed interface DriveAuthOutcome {
    data class Authorized(val accessToken: String) : DriveAuthOutcome
    data class NeedsResolution(val pendingIntent: PendingIntent) : DriveAuthOutcome
    data class Failed(val message: String) : DriveAuthOutcome
}

object GoogleDriveAuthManager {
    private const val TAG = "GoogleDriveAuthManager"
    const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"

    fun buildRequest(): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
            .build()

    suspend fun authorize(context: Context): DriveAuthOutcome =
        suspendCancellableCoroutine { cont ->
            try {
                val client = Identity.getAuthorizationClient(context)
                client.authorize(buildRequest())
                    .addOnSuccessListener { result ->
                        if (!cont.isActive) return@addOnSuccessListener
                        val pending = result.pendingIntent
                        val token = result.accessToken
                        when {
                            result.hasResolution() && pending != null ->
                                cont.resume(DriveAuthOutcome.NeedsResolution(pending))
                            !token.isNullOrBlank() ->
                                cont.resume(DriveAuthOutcome.Authorized(token))
                            else ->
                                cont.resume(DriveAuthOutcome.Failed("No access token returned by Google Play Services."))
                        }
                    }
                    .addOnFailureListener { e ->
                        if (!cont.isActive) return@addOnFailureListener
                        Log.w(TAG, "authorize() failed", e)
                        cont.resume(DriveAuthOutcome.Failed(formatAuthException(e)))
                    }
            } catch (e: Exception) {
                if (cont.isActive) {
                    Log.w(TAG, "authorize() threw", e)
                    cont.resume(DriveAuthOutcome.Failed(formatAuthException(e)))
                }
            }
        }

    fun extractTokenFromResult(
        context: Context,
        resultCode: Int,
        data: Intent?
    ): DriveAuthOutcome {
        Log.d(TAG, "extractTokenFromResult resultCode=$resultCode hasData=${data != null}")
        if (data != null) {
            try {
                val result = Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
                val token = result.accessToken
                if (!token.isNullOrBlank()) {
                    return DriveAuthOutcome.Authorized(token)
                }
                if (resultCode == Activity.RESULT_OK) {
                    return DriveAuthOutcome.Failed("Google Drive returned an empty access token.")
                }
            } catch (e: Exception) {
                Log.w(TAG, "getAuthorizationResultFromIntent failed (resultCode=$resultCode)", e)
                return DriveAuthOutcome.Failed(formatAuthException(e))
            }
        }
        return if (resultCode == Activity.RESULT_OK) {
            DriveAuthOutcome.Failed("Google Drive sign-in returned no data.")
        } else {
            DriveAuthOutcome.Failed(
                "Google Play Services closed the sign-in prompt (code $resultCode). " +
                    "If you did not tap Cancel, register this app's Package Name and SHA-1 as an Android OAuth client in Google Cloud Console and enable Google Drive API."
            )
        }
    }

    private fun formatAuthException(e: Throwable): String {
        if (e is ApiException) {
            val codeName = CommonStatusCodes.getStatusCodeString(e.statusCode)
            val detail = when (e.statusCode) {
                CommonStatusCodes.DEVELOPER_ERROR ->
                    "Android OAuth client (package name + SHA-1) or Google Drive API is not configured in Google Cloud Console."
                CommonStatusCodes.NETWORK_ERROR ->
                    "Network error while contacting Google Play Services."
                CommonStatusCodes.CANCELED ->
                    "Sign-in was cancelled or rejected by Google Play Services (check Android OAuth client & test users)."
                else -> e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Google Drive authorization failed."
            }
            return "$detail ($codeName / ${e.statusCode})"
        }
        return e.localizedMessage ?: "Google Drive authorization unavailable on this device."
    }

    /**
     * Reads the SHA-1 signing certificate fingerprint of the currently installed APK
     * (works for both debug and release builds).
     */
    fun readAppSigningSha1(context: Context): String? = try {
        val pm = context.packageManager
        val certBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val pkgInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = pkgInfo.signingInfo
            val sig = if (signingInfo?.hasMultipleSigners() == true) {
                signingInfo.apkContentsSigners.firstOrNull()
            } else {
                signingInfo?.signingCertificateHistory?.firstOrNull()
            }
            sig?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            val pkgInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            pkgInfo.signatures?.firstOrNull()?.toByteArray()
        }
        certBytes?.let { bytes ->
            val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
            digest.joinToString(":") { "%02X".format(it) }
        }
    } catch (_: Exception) {
        null
    }
}
