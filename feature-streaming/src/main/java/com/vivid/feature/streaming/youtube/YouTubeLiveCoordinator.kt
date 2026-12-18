package com.vivid.feature.streaming.youtube

import com.vivid.core.data.AppOrientation
import com.vivid.core.data.CameraMode
import com.vivid.core.data.EncoderCapabilities
import com.vivid.core.data.ResolvedEncoderConfig
import com.vivid.core.data.SettingsRepository
import com.vivid.core.data.resolveEncoderConfig
import com.vivid.feature.streaming.StreamTargetStatus
import com.vivid.feature.streaming.StreamingEngine
import com.vivid.feature.streaming.StreamingServiceLauncher
import com.vivid.feature.streaming.StreamingState
import com.vivid.feature.streaming.buildStreamUrl
import com.vivid.feature.streaming.orientedEncoderCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Orchestrates the complete YouTube Live streaming lifecycle on top of the
 * existing [StreamingEngine] (RootEncoder) and [StreamingServiceLauncher]:
 *
 * 1. Explicit broadcast & stream creation (`liveBroadcasts.insert`,
 *    `liveStreams.insert`, `liveBroadcasts.bind`)
 * 2. RTMPS transmission via RootEncoder
 * 3. `liveStreams.list` verification until `streamStatus == "active"`
 * 4. Transition to `live` only after encoder is sending AND YouTube receives video
 * 5. Bounded exponential-backoff encoder reconnection reusing the active
 *    broadcast & stream (never creating duplicate broadcasts)
 * 6. Clean `complete` transition & encoder shutdown on stop.
 */
@Singleton
class YouTubeLiveCoordinator @Inject constructor(
    private val authManager: YouTubeAuthManager,
    private val api: YouTubeLiveApi,
    private val engine: StreamingEngine,
    private val launcher: StreamingServiceLauncher,
    private val settingsRepository: SettingsRepository,
    private val encoderCapabilities: EncoderCapabilities,
    private val scope: CoroutineScope,
) {
    private val lifecycleMutex = Mutex()
    private val _uiState = MutableStateFlow(YouTubeLiveUiState())
    val uiState: StateFlow<YouTubeLiveUiState> = _uiState.asStateFlow()

    internal var pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS
    internal var delayFn: suspend (Long) -> Unit = { delay(it) }
    internal var nowIsoUtc: () -> String = ::formatCurrentUtcIso8601
    internal var maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECT_ATTEMPTS
    internal var initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS

    private var pollJob: Job? = null
    private var reconnectJob: Job? = null
    private var userStopping: Boolean = false
    private var initialized: Boolean = false

    init {
        scope.launch {
            authManager.restoreSession()
            initialized = true
            observeAuthAndEngine()
        }
    }

    private suspend fun observeAuthAndEngine() {
        combine(
            authManager.state,
            engine.streamingState,
            engine.targetStates,
        ) { auth, engineState, targets ->
            Triple(auth, engineState, targets)
        }.collect { (auth, engineState, targets) ->
            applyObservedStates(auth, engineState, targets)
        }
    }

    private fun applyObservedStates(
        auth: YouTubeAuthState,
        engineState: StreamingState,
        targets: List<com.vivid.feature.streaming.StreamTargetState>,
    ) {
        val current = _uiState.value
        val activeSession = current.activeSession
        val firstBitrate = targets.firstOrNull { it.bitrateKbps != null }?.bitrateKbps

        if (activeSession == null) {
            val nextStatus = when {
                current.status == YouTubeLiveStatus.PREPARING_BROADCAST -> YouTubeLiveStatus.PREPARING_BROADCAST
                auth.isAuthenticating -> YouTubeLiveStatus.AUTHENTICATING
                auth.error != null && !auth.isConnected -> YouTubeLiveStatus.ERROR
                auth.isConnected -> {
                    if (current.status == YouTubeLiveStatus.ERROR && current.error != null) {
                        YouTubeLiveStatus.ERROR
                    } else {
                        YouTubeLiveStatus.CONNECTED
                    }
                }
                else -> YouTubeLiveStatus.DISCONNECTED
            }
            _uiState.value = current.copy(
                status = nextStatus,
                isAuthenticated = auth.isConnected,
                channels = auth.session?.channels.orEmpty(),
                selectedChannel = auth.session?.selectedChannel,
                measuredBitrateKbps = null,
                error = when {
                    auth.isAuthenticating -> null
                    auth.error != null -> auth.error
                    else -> current.error
                },
            )
            return
        }

        // Active YouTube Live session: keep coordinator status aligned with RootEncoder + YouTube streamState.
        if (userStopping) return

        val ingestFailed = engineState is StreamingState.Failed ||
            targets.any { it.status == StreamTargetStatus.FAILED }

        when {
            engineState is StreamingState.Streaming -> {
                val nextStatus = when {
                    activeSession.lifecycleStatus.equals(STATUS_LIVE, ignoreCase = true) -> YouTubeLiveStatus.LIVE
                    activeSession.streamStatus.equals(STREAM_STATUS_ACTIVE, ignoreCase = true) -> YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO
                    else -> YouTubeLiveStatus.SENDING_VIDEO
                }
                _uiState.value = current.copy(
                    status = nextStatus,
                    isAuthenticated = auth.isConnected,
                    channels = auth.session?.channels.orEmpty(),
                    selectedChannel = auth.session?.selectedChannel,
                    reconnectAttempt = 0,
                    measuredBitrateKbps = firstBitrate,
                    error = auth.error ?: current.error,
                )
                ensureStreamStatusPollingIfNeeded(activeSession)
            }
            engineState is StreamingState.Preparing -> {
                _uiState.value = current.copy(
                    status = YouTubeLiveStatus.CONNECTING_ENCODER,
                    isAuthenticated = auth.isConnected,
                    channels = auth.session?.channels.orEmpty(),
                    selectedChannel = auth.session?.selectedChannel,
                    measuredBitrateKbps = null,
                )
            }
            ingestFailed -> {
                val reason = (engineState as? StreamingState.Failed)?.reason
                    ?: targets.firstOrNull { it.failureReason != null }?.failureReason
                _uiState.value = current.copy(
                    isAuthenticated = auth.isConnected,
                    channels = auth.session?.channels.orEmpty(),
                    selectedChannel = auth.session?.selectedChannel,
                    measuredBitrateKbps = null,
                )
                triggerReconnectIfNotRunning(reason)
            }
            engineState is StreamingState.Idle &&
                (current.status == YouTubeLiveStatus.SENDING_VIDEO ||
                    current.status == YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO ||
                    current.status == YouTubeLiveStatus.LIVE) -> {
                _uiState.value = current.copy(measuredBitrateKbps = null)
                triggerReconnectIfNotRunning(null)
            }
        }
    }

    fun updateTitle(title: String) {
        updateConfig { it.copy(title = title) }
    }

    fun updateDescription(description: String) {
        updateConfig { it.copy(description = description) }
    }

    fun updatePrivacy(privacy: YouTubePrivacyStatus) {
        updateConfig { it.copy(privacyStatus = privacy) }
    }

    fun updateResolution(resolution: YouTubeResolution) {
        updateConfig { it.copy(resolution = resolution) }
    }

    fun updateFrameRate(frameRate: YouTubeFrameRate) {
        updateConfig { it.copy(frameRate = frameRate) }
    }

    private inline fun updateConfig(transform: (YouTubeBroadcastConfig) -> YouTubeBroadcastConfig) {
        val current = _uiState.value
        if (current.status.isStreamingActive()) return
        _uiState.value = current.copy(
            config = transform(current.config),
            error = if (current.error == YouTubeError.MissingBroadcastTitle) null else current.error,
        )
    }

    fun clearError() {
        val current = _uiState.value
        if (current.status == YouTubeLiveStatus.ERROR && current.activeSession == null) {
            _uiState.value = current.copy(
                status = if (current.isAuthenticated) YouTubeLiveStatus.CONNECTED else YouTubeLiveStatus.DISCONNECTED,
                error = null,
                completionNotice = null,
            )
        } else {
            _uiState.value = current.copy(error = null, completionNotice = null)
        }
    }

    fun connectAccount() {
        scope.launch { authManager.connect() }
    }

    fun onConsentResult(resultOk: Boolean, data: android.content.Intent?) {
        scope.launch { authManager.onConsentResult(resultOk, data) }
    }

    fun selectChannel(channelId: String) {
        scope.launch { authManager.selectChannel(channelId) }
    }

    fun disconnectAccount() {
        scope.launch {
            if (_uiState.value.status.isStreamingActive()) {
                stopLiveInternal()
            }
            authManager.disconnect()
            _uiState.value = _uiState.value.copy(
                status = YouTubeLiveStatus.DISCONNECTED,
                isAuthenticated = false,
                channels = emptyList(),
                selectedChannel = null,
                activeSession = null,
                error = null,
                completionNotice = null,
            )
        }
    }

    fun startLive() {
        scope.launch { startLiveInternal() }
    }

    internal suspend fun startLiveInternal(): Boolean = lifecycleMutex.withLock {
        val current = _uiState.value
        if (current.status.isStreamingActive() || current.activeSession != null) {
            return@withLock false
        }
        if (!authManager.state.value.isConnected) {
            _uiState.value = current.copy(
                status = YouTubeLiveStatus.ERROR,
                error = YouTubeError.AuthorizationRequired,
            )
            return@withLock false
        }

        val config = current.config
        val trimmedTitle = config.title.trim()
        if (trimmedTitle.isEmpty()) {
            _uiState.value = current.copy(
                status = YouTubeLiveStatus.ERROR,
                error = YouTubeError.MissingBroadcastTitle,
            )
            return@withLock false
        }

        userStopping = false
        reconnectJob?.cancel()
        pollJob?.cancel()
        _uiState.value = current.copy(
            status = YouTubeLiveStatus.PREPARING_BROADCAST,
            reconnectAttempt = 0,
            error = null,
            completionNotice = null,
        )

        // Step 1: Create explicit liveBroadcast
        val broadcastRes = authManager.withValidToken { token ->
            api.createBroadcast(
                accessToken = token,
                title = trimmedTitle,
                description = config.description.trim(),
                privacyStatus = config.privacyStatus,
                scheduledStartTimeIso = nowIsoUtc(),
            )
        }
        val broadcast = when (broadcastRes) {
            is YouTubeApiResult.Success -> broadcastRes.data
            is YouTubeApiResult.Failure -> {
                _uiState.value = _uiState.value.copy(
                    status = YouTubeLiveStatus.ERROR,
                    error = broadcastRes.error,
                )
                return@withLock false
            }
        }

        // Step 2: Create explicit liveStream (RTMPS ingestion + resolution + fps)
        val streamRes = authManager.withValidToken { token ->
            api.createLiveStream(
                accessToken = token,
                title = trimmedTitle,
                resolution = config.resolution,
                frameRate = config.frameRate,
            )
        }
        val stream = when (streamRes) {
            is YouTubeApiResult.Success -> streamRes.data
            is YouTubeApiResult.Failure -> {
                _uiState.value = _uiState.value.copy(
                    status = YouTubeLiveStatus.ERROR,
                    error = streamRes.error,
                )
                return@withLock false
            }
        }

        // Step 3: Bind broadcast to stream
        val bindRes = authManager.withValidToken { token ->
            api.bindBroadcast(
                accessToken = token,
                broadcastId = broadcast.id,
                streamId = stream.id,
            )
        }
        val boundBroadcast = when (bindRes) {
            is YouTubeApiResult.Success -> bindRes.data
            is YouTubeApiResult.Failure -> {
                _uiState.value = _uiState.value.copy(
                    status = YouTubeLiveStatus.ERROR,
                    error = bindRes.error,
                )
                return@withLock false
            }
        }

        // Step 4: Extract RTMPS endpoint & stream key without logging them
        val rtmpsAddress = stream.preferredRtmpsAddress
        val streamName = stream.streamName?.trim()?.takeIf { it.isNotEmpty() }
        if (rtmpsAddress == null || streamName == null ||
            buildStreamUrl(rtmpsAddress, streamName, useTls = true) == null
        ) {
            _uiState.value = _uiState.value.copy(
                status = YouTubeLiveStatus.ERROR,
                error = YouTubeError.InvalidIngestionInfo,
            )
            return@withLock false
        }

        val session = YouTubeBroadcastSession(
            broadcastId = boundBroadcast.id,
            streamId = stream.id,
            title = trimmedTitle,
            privacyStatus = config.privacyStatus,
            resolution = config.resolution,
            frameRate = config.frameRate,
            rtmpsIngestionAddress = rtmpsAddress,
            streamName = streamName,
            lifecycleStatus = boundBroadcast.lifeCycleStatus ?: broadcast.lifeCycleStatus,
            streamStatus = stream.streamStatus,
        )

        _uiState.value = _uiState.value.copy(
            status = YouTubeLiveStatus.CONNECTING_ENCODER,
            activeSession = session,
            error = null,
        )

        // Step 5: Configure & start existing RootEncoder + StreamingService pipeline
        val started = startEncoderWithSession(session)
        if (!started) {
            _uiState.value = _uiState.value.copy(
                status = YouTubeLiveStatus.ERROR,
                activeSession = null,
                error = YouTubeError.EncoderError(),
            )
            return@withLock false
        }
        true
    }

    fun stopLive() {
        scope.launch { stopLiveInternal() }
    }

    internal suspend fun stopLiveInternal() = lifecycleMutex.withLock {
        userStopping = true
        reconnectJob?.cancel()
        reconnectJob = null
        pollJob?.cancel()
        pollJob = null

        val session = _uiState.value.activeSession
        launcher.stopStreaming()

        var notice: YouTubeError? = null
        if (session != null && canTransitionToComplete(session.lifecycleStatus)) {
            val completeRes = authManager.withValidToken { token ->
                api.transitionBroadcast(
                    accessToken = token,
                    broadcastId = session.broadcastId,
                    broadcastStatus = STATUS_COMPLETE,
                )
            }
            if (completeRes is YouTubeApiResult.Failure) {
                notice = completeRes.error
            }
        }

        userStopping = false
        val isAuth = authManager.state.value.isConnected
        _uiState.value = _uiState.value.copy(
            status = if (isAuth) YouTubeLiveStatus.CONNECTED else YouTubeLiveStatus.DISCONNECTED,
            activeSession = null,
            reconnectAttempt = 0,
            measuredBitrateKbps = null,
            error = null,
            completionNotice = notice,
        )
    }

    private suspend fun startEncoderWithSession(session: YouTubeBroadcastSession): Boolean {
        val ingestUrl = buildStreamUrl(
            streamUrl = session.rtmpsIngestionAddress,
            streamKey = session.streamName,
            useTls = true,
        ) ?: return false

        val settings = settingsRepository.appSettingsFlow.first()
        val preset = session.resolution.encoderPresetFor(session.frameRate)
        val portrait = settings.appOrientation == AppOrientation.PORTRAIT
        val resolved = if (settings.encoderAutoFallback && settings.cameraMode == CameraMode.STANDARD) {
            resolveEncoderConfig(
                settings.videoCodecPreference,
                preset,
                orientedEncoderCapabilities(encoderCapabilities, portrait),
                session.frameRate.fps,
            )
        } else {
            ResolvedEncoderConfig(
                codec = settings.videoCodecPreference,
                preset = preset,
                fallbackApplied = false,
                fps = session.frameRate.fps,
            )
        }

        val overriddenSettings = settings.copy(
            encoderPreset = preset,
            videoFps = session.frameRate.fps,
        )
        engine.configureCameraMode(if (session.frameRate.fps == 30) CameraMode.STANDARD else settings.cameraMode)
        engine.configureStreamVideo(overriddenSettings)
        engine.configureEncoder(resolved, settings.encoderAutoFallback)
        engine.configureAdaptiveBitrate(settings.adaptiveBitrateEnabled)
        launcher.startStreaming(listOf(ingestUrl))
        return true
    }

    private fun ensureStreamStatusPollingIfNeeded(session: YouTubeBroadcastSession) {
        if (session.lifecycleStatus.equals(STATUS_LIVE, ignoreCase = true)) return
        if (pollJob?.isActive == true) return

        pollJob = scope.launch {
            pollUntilLive(session.broadcastId, session.streamId)
        }
    }

    private suspend fun pollUntilLive(broadcastId: String, streamId: String) {
        while (!userStopping) {
            val active = _uiState.value.activeSession ?: return
            if (active.broadcastId != broadcastId || active.lifecycleStatus.equals(STATUS_LIVE, ignoreCase = true)) {
                return
            }

            if (engine.streamingState.value !is StreamingState.Streaming) {
                delayFn(pollIntervalMs)
                continue
            }

            when (val statusRes = authManager.withValidToken { token -> api.getLiveStreamStatus(token, streamId) }) {
                is YouTubeApiResult.Success -> {
                    val info = statusRes.data
                    val updatedSession = _uiState.value.activeSession?.copy(
                        streamStatus = info.streamStatus,
                        healthStatus = info.healthStatus,
                    ) ?: return

                    if (info.streamStatus.equals(STREAM_STATUS_ACTIVE, ignoreCase = true) &&
                        engine.streamingState.value is StreamingState.Streaming
                    ) {
                        _uiState.value = _uiState.value.copy(
                            status = YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO,
                            activeSession = updatedSession,
                            error = null,
                        )
                        val transitioned = transitionBroadcastToLive(broadcastId)
                        if (transitioned) return
                    } else {
                        _uiState.value = _uiState.value.copy(activeSession = updatedSession)
                    }
                }
                is YouTubeApiResult.Failure -> {
                    Timber.w("Failed polling YouTube streamStatus: %s", statusRes.error)
                    if (isFatalPollingError(statusRes.error)) {
                        _uiState.value = _uiState.value.copy(
                            status = YouTubeLiveStatus.ERROR,
                            error = statusRes.error,
                        )
                        return
                    }
                }
            }

            delayFn(pollIntervalMs)
        }
    }

    private suspend fun transitionBroadcastToLive(broadcastId: String): Boolean {
        if (engine.streamingState.value !is StreamingState.Streaming || userStopping) return false

        val liveAttempt = authManager.withValidToken { token ->
            api.transitionBroadcast(token, broadcastId, STATUS_LIVE)
        }
        when (liveAttempt) {
            is YouTubeApiResult.Success -> {
                val active = _uiState.value.activeSession
                if (active != null && active.broadcastId == broadcastId && !userStopping) {
                    _uiState.value = _uiState.value.copy(
                        status = YouTubeLiveStatus.LIVE,
                        activeSession = active.copy(lifecycleStatus = liveAttempt.data.lifeCycleStatus ?: STATUS_LIVE),
                        error = null,
                    )
                }
                return true
            }
            is YouTubeApiResult.Failure -> {
                // Some channels require ready -> testing -> live if monitor stream was enforced server-side.
                val err = liveAttempt.error
                val shouldTryTestingFirst = err is YouTubeError.ApiError &&
                    (err.reason.equals("invalidTransition", ignoreCase = true) ||
                        err.detail?.contains("testing", ignoreCase = true) == true)

                if (shouldTryTestingFirst) {
                    val testingAttempt = authManager.withValidToken { token ->
                        api.transitionBroadcast(token, broadcastId, STATUS_TESTING)
                    }
                    if (testingAttempt is YouTubeApiResult.Success) {
                        val active = _uiState.value.activeSession
                        if (active != null) {
                            _uiState.value = _uiState.value.copy(
                                activeSession = active.copy(lifecycleStatus = STATUS_TESTING),
                            )
                        }
                        delayFn(pollIntervalMs)
                        val secondLiveAttempt = authManager.withValidToken { token ->
                            api.transitionBroadcast(token, broadcastId, STATUS_LIVE)
                        }
                        if (secondLiveAttempt is YouTubeApiResult.Success) {
                            val currentActive = _uiState.value.activeSession
                            if (currentActive != null && !userStopping) {
                                _uiState.value = _uiState.value.copy(
                                    status = YouTubeLiveStatus.LIVE,
                                    activeSession = currentActive.copy(
                                        lifecycleStatus = secondLiveAttempt.data.lifeCycleStatus ?: STATUS_LIVE,
                                    ),
                                    error = null,
                                )
                            }
                            return true
                        }
                    }
                }

                Timber.w("Transition to YouTube LIVE failed: %s", err)
                _uiState.value = _uiState.value.copy(
                    status = YouTubeLiveStatus.ERROR,
                    error = if (err is YouTubeError.ApiError) {
                        YouTubeError.BroadcastTransitionFailed(err.detail ?: err.reason)
                    } else {
                        err
                    },
                )
                return false
            }
        }
    }

    private fun triggerReconnectIfNotRunning(reason: String?) {
        if (userStopping || _uiState.value.activeSession == null) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            runReconnectLoop(reason)
        }
    }

    private suspend fun runReconnectLoop(initialReason: String?) {
        var lastReason = initialReason
        for (attempt in 1..maxReconnectAttempts) {
            if (userStopping) return
            val session = _uiState.value.activeSession ?: return

            _uiState.value = _uiState.value.copy(
                status = YouTubeLiveStatus.RECONNECTING,
                reconnectAttempt = attempt,
                maxReconnectAttempts = maxReconnectAttempts,
                error = lastReason?.let { YouTubeError.EncoderError(it) },
            )

            val backoffMs = initialBackoffMs shl (attempt - 1)
            delayFn(backoffMs)

            if (userStopping) return
            val latestSession = _uiState.value.activeSession ?: return

            // Reuse the SAME active broadcastId/streamId/RTMPS URL (no duplicate broadcast insert).
            val restarted = startEncoderWithSession(latestSession)
            if (!restarted) {
                lastReason = "Encoder preparation failed"
                continue
            }

            val finalState = awaitEncoderResolution()
            if (finalState is StreamingState.Streaming) {
                return
            }
            if (finalState is StreamingState.Failed) {
                lastReason = finalState.reason
            }
        }

        if (userStopping) return
        launcher.stopStreaming()
        _uiState.value = _uiState.value.copy(
            status = YouTubeLiveStatus.ERROR,
            reconnectAttempt = maxReconnectAttempts,
            error = YouTubeError.EncoderError(lastReason),
        )
    }

    private suspend fun awaitEncoderResolution(): StreamingState {
        return try {
            engine.streamingState.first {
                it is StreamingState.Streaming || it is StreamingState.Failed || it is StreamingState.Idle
            }
        } catch (ce: CancellationException) {
            throw ce
        }
    }

    private fun isFatalPollingError(error: YouTubeError): Boolean = when (error) {
        is YouTubeError.TokenExpired,
        is YouTubeError.AuthorizationRequired,
        is YouTubeError.LiveStreamingNotEnabled,
        is YouTubeError.QuotaExceeded,
        -> true
        else -> false
    }

    private fun canTransitionToComplete(lifecycleStatus: String?): Boolean =
        lifecycleStatus.equals(STATUS_LIVE, ignoreCase = true) ||
            lifecycleStatus.equals(STATUS_TESTING, ignoreCase = true)

    companion object {
        private const val STREAM_STATUS_ACTIVE = "active"
        private const val STATUS_TESTING = "testing"
        private const val STATUS_LIVE = "live"
        private const val STATUS_COMPLETE = "complete"
        private const val DEFAULT_POLL_INTERVAL_MS = 3_000L
        private const val DEFAULT_MAX_RECONNECT_ATTEMPTS = 4
        private const val DEFAULT_INITIAL_BACKOFF_MS = 2_000L

        internal fun formatCurrentUtcIso8601(date: Date = Date()): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(date)
        }
    }
}
