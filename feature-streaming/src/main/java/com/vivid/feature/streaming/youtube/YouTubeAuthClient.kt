package com.vivid.feature.streaming.youtube

import android.content.Intent
import android.content.IntentSender

sealed interface YouTubeAuthOutcome {
    data class Authorized(
        val accessToken: String,
        val expiresAtEpochMs: Long,
    ) : YouTubeAuthOutcome {
        /** Never expose the OAuth access token via toString(). */
        override fun toString(): String = "Authorized(expiresAtEpochMs=$expiresAtEpochMs)"
    }

    data class NeedsUserConsent(
        val intentSender: IntentSender,
    ) : YouTubeAuthOutcome

    data class Failed(
        val error: YouTubeError,
    ) : YouTubeAuthOutcome
}

/**
 * Abstraction over Android's Google OAuth 2.0 AuthorizationClient flow so auth
 * state transitions and token expiration handling are fully testable on JVM.
 */
interface YouTubeAuthClient {
    suspend fun authorize(): YouTubeAuthOutcome
    suspend fun handleConsentResult(data: Intent?): YouTubeAuthOutcome
    suspend fun clearCachedToken(accessToken: String)
    suspend fun revokeAccess(accessToken: String?)
}
