package com.vivid.feature.streaming.youtube

import android.content.Intent
import android.content.IntentSender
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

data class YouTubeAuthState(
    val isAuthenticating: Boolean = false,
    val session: YouTubeAuthSession? = null,
    val pendingConsentIntent: IntentSender? = null,
    val error: YouTubeError? = null,
) {
    val isConnected: Boolean get() = session != null && session.channels.isNotEmpty()
}

/**
 * Manages YouTube OAuth session state, encrypted persistence, channel
 * discovery via `channels.list(mine=true)`, disconnect/revoke, and transparent
 * token refresh + 401 retry.
 */
@Singleton
class YouTubeAuthManager @Inject constructor(
    private val authClient: YouTubeAuthClient,
    private val tokenStore: YouTubeTokenStore,
    private val api: YouTubeLiveApi,
) {
    internal var timeSourceMs: () -> Long = { System.currentTimeMillis() }

    private val authMutex = Mutex()
    private val _state = MutableStateFlow(YouTubeAuthState())
    val state: StateFlow<YouTubeAuthState> = _state.asStateFlow()

    suspend fun restoreSession() {
        val stored = tokenStore.read()
        _state.value = _state.value.copy(
            session = stored,
            error = null,
            pendingConsentIntent = null,
        )
    }

    suspend fun connect() = authMutex.withLock {
        _state.value = _state.value.copy(isAuthenticating = true, error = null, pendingConsentIntent = null)
        when (val outcome = authClient.authorize()) {
            is YouTubeAuthOutcome.Authorized -> completeAuthorization(outcome.accessToken, outcome.expiresAtEpochMs)
            is YouTubeAuthOutcome.NeedsUserConsent -> {
                _state.value = _state.value.copy(
                    isAuthenticating = false,
                    pendingConsentIntent = outcome.intentSender,
                )
            }
            is YouTubeAuthOutcome.Failed -> {
                _state.value = _state.value.copy(
                    isAuthenticating = false,
                    error = outcome.error,
                )
            }
        }
    }

    suspend fun onConsentResult(resultOk: Boolean, data: Intent?) = authMutex.withLock {
        _state.value = _state.value.copy(pendingConsentIntent = null)
        if (!resultOk && data == null) {
            _state.value = _state.value.copy(isAuthenticating = false, error = YouTubeError.AuthCancelled)
            return@withLock
        }
        _state.value = _state.value.copy(isAuthenticating = true, error = null)
        when (val outcome = authClient.handleConsentResult(data)) {
            is YouTubeAuthOutcome.Authorized -> completeAuthorization(outcome.accessToken, outcome.expiresAtEpochMs)
            is YouTubeAuthOutcome.NeedsUserConsent -> {
                _state.value = _state.value.copy(
                    isAuthenticating = false,
                    pendingConsentIntent = outcome.intentSender,
                )
            }
            is YouTubeAuthOutcome.Failed -> {
                _state.value = _state.value.copy(
                    isAuthenticating = false,
                    error = outcome.error,
                )
            }
        }
    }

    fun consumePendingConsentIntent() {
        if (_state.value.pendingConsentIntent != null) {
            _state.value = _state.value.copy(pendingConsentIntent = null)
        }
    }

    suspend fun selectChannel(channelId: String) {
        val current = _state.value.session ?: return
        if (current.channels.none { it.id == channelId }) return
        tokenStore.selectChannel(channelId)
        _state.value = _state.value.copy(session = current.copy(selectedChannelId = channelId))
    }

    suspend fun disconnect() = authMutex.withLock {
        val existingToken = _state.value.session?.accessToken ?: tokenStore.read()?.accessToken
        runCatching { authClient.revokeAccess(existingToken) }
        tokenStore.clear()
        _state.value = YouTubeAuthState()
    }

    /**
     * Executes [block] with a valid OAuth access token.
     *
     * - Refreshes silently via [YouTubeAuthClient.authorize] if the stored
     *   token is expired (within a 60s safety window).
     * - If YouTube returns HTTP 401 (`YouTubeError.TokenExpired`), clears the
     *   cached Play Services token, attempts one silent re-authorization,
     *   persists the new token, and retries [block] once.
     */
    suspend fun <T> withValidToken(
        block: suspend (accessToken: String) -> YouTubeApiResult<T>,
    ): YouTubeApiResult<T> {
        val currentToken = resolveOrRefreshToken(forceRefresh = false)
            ?: return YouTubeApiResult.Failure(_state.value.error ?: YouTubeError.AuthorizationRequired)

        val firstAttempt = block(currentToken)
        if (firstAttempt !is YouTubeApiResult.Failure || firstAttempt.error !is YouTubeError.TokenExpired) {
            return firstAttempt
        }

        // Token was rejected with HTTP 401: evict stale cached token and retry once.
        authClient.clearCachedToken(currentToken)
        val refreshedToken = resolveOrRefreshToken(forceRefresh = true)
            ?: return YouTubeApiResult.Failure(_state.value.error ?: YouTubeError.TokenExpired)

        return block(refreshedToken)
    }

    private suspend fun resolveOrRefreshToken(forceRefresh: Boolean): String? = authMutex.withLock {
        val stored = _state.value.session ?: tokenStore.read()
        val now = timeSourceMs()
        if (!forceRefresh && stored != null && !stored.isExpired(now)) {
            if (_state.value.session == null) {
                _state.value = _state.value.copy(session = stored)
            }
            return@withLock stored.accessToken
        }

        when (val outcome = authClient.authorize()) {
            is YouTubeAuthOutcome.Authorized -> {
                val updated = stored?.copy(
                    accessToken = outcome.accessToken,
                    expiresAtEpochMs = outcome.expiresAtEpochMs,
                )
                if (updated != null) {
                    tokenStore.updateToken(outcome.accessToken, outcome.expiresAtEpochMs)
                    _state.value = _state.value.copy(session = updated, error = null)
                }
                outcome.accessToken
            }
            is YouTubeAuthOutcome.NeedsUserConsent -> {
                _state.value = _state.value.copy(
                    pendingConsentIntent = outcome.intentSender,
                    error = YouTubeError.AuthorizationRequired,
                )
                null
            }
            is YouTubeAuthOutcome.Failed -> {
                _state.value = _state.value.copy(error = outcome.error)
                null
            }
        }
    }

    private suspend fun completeAuthorization(accessToken: String, expiresAtEpochMs: Long) {
        when (val channelsResult = api.getMyChannels(accessToken)) {
            is YouTubeApiResult.Success -> {
                val channels = channelsResult.data
                if (channels.isEmpty()) {
                    _state.value = _state.value.copy(
                        isAuthenticating = false,
                        session = null,
                        error = YouTubeError.NoYouTubeChannel,
                    )
                    return
                }
                val previousSelected = _state.value.session?.selectedChannelId
                    ?: tokenStore.read()?.selectedChannelId
                val selectedId = channels.firstOrNull { it.id == previousSelected }?.id ?: channels.first().id
                val newSession = YouTubeAuthSession(
                    accessToken = accessToken,
                    expiresAtEpochMs = expiresAtEpochMs,
                    channels = channels,
                    selectedChannelId = selectedId,
                )
                tokenStore.save(newSession)
                _state.value = YouTubeAuthState(
                    isAuthenticating = false,
                    session = newSession,
                    pendingConsentIntent = null,
                    error = null,
                )
            }
            is YouTubeApiResult.Failure -> {
                _state.value = _state.value.copy(
                    isAuthenticating = false,
                    error = channelsResult.error,
                )
            }
        }
    }
}
