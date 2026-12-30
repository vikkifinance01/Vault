package com.example.drive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

sealed interface DriveAuthOutcome {
    data class Authorized(val accessToken: String) : DriveAuthOutcome
    data class NeedsResolution(val pendingIntent: PendingIntent) : DriveAuthOutcome
    data class Failed(val message: String) : DriveAuthOutcome
}

object GoogleDriveAuthManager {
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
                        cont.resume(
                            DriveAuthOutcome.Failed(
                                e.localizedMessage ?: "Google Drive authorization failed."
                            )
                        )
                    }
            } catch (e: Exception) {
                if (cont.isActive) {
                    cont.resume(
                        DriveAuthOutcome.Failed(
                            e.localizedMessage ?: "Google Drive authorization unavailable on this device."
                        )
                    )
                }
            }
        }

    fun extractTokenFromResult(context: Context, data: Intent?): DriveAuthOutcome {
        if (data == null) {
            return DriveAuthOutcome.Failed("Authorization cancelled.")
        }
        return try {
            val result = Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
            val token = result.accessToken
            if (!token.isNullOrBlank()) {
                DriveAuthOutcome.Authorized(token)
            } else {
                DriveAuthOutcome.Failed("Google Drive returned an empty access token.")
            }
        } catch (e: Exception) {
            DriveAuthOutcome.Failed(e.localizedMessage ?: "Could not complete Google Drive sign-in.")
        }
    }
}
