package com.vivid.feature.streaming.destinations

import com.vivid.core.data.AppOrientation
import com.vivid.core.data.CameraMode
import com.vivid.core.data.EncoderCapabilities
import com.vivid.core.data.ResolvedEncoderConfig
import com.vivid.core.data.SettingsRepository
import com.vivid.core.data.resolveEncoderConfig
import com.vivid.feature.streaming.StreamingEngine
import com.vivid.feature.streaming.StreamingServiceLauncher
import com.vivid.feature.streaming.StreamingState
import com.vivid.feature.streaming.orientedEncoderCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FacebookDestinationAdapter @Inject constructor(
    private val appConfig: FacebookAppConfig,
    private val api: FacebookLiveApi,
    private val sessionStore: FacebookSessionStore,
    private val callbackBus: FacebookOAuthCallbackBus,
    private val engine: StreamingEngine,
    private val launcher: StreamingServiceLauncher,
    private val settingsRepository: SettingsRepository,
    private val encoderCapabilities: EncoderCapabilities,
    private val scope: CoroutineScope,
) : LiveDestinationAdapter {

    override val platform: LivePlatform = LivePlatform.FACEBOOK

    private val _destinationState = MutableStateFlow(initialState())
    override val destinationState: StateFlow<DestinationUiState> = _destinationState.asStateFlow()

    private val _broadcastStatus = MutableStateFlow(ActiveBroadcastStatus(platform = LivePlatform.FACEBOOK))
    override val broadcastStatus: StateFlow<ActiveBroadcastStatus> = _broadcastStatus.asStateFlow()

    private var pendingOAuthState: String? = null
    private var currentSession: FacebookAuthSession? = null
    private var activeLiveVideoId: String? = null
    private var activeLiveAccessToken: String? = null
    private var pollJob: Job? = null

    init {
        scope.launch {
            val saved = sessionStore.session.first()
            if (saved != null && appConfig.appId.isNotBlank()) {
                applyConnectedSession(saved)
            }
        }
        scope.launch {
            callbackBus.callbacks.collect { uri ->
                handleOAuthRedirectUri(uri)
            }
        }
        scope.launch {
            engine.targetStates.collect { targets ->
                val activeId = activeLiveVideoId ?: return@collect
                if (activeId.isBlank()) return@collect
                val kbps = targets.firstOrNull { it.bitrateKbps != null }?.bitrateKbps
                val cur = _broadcastStatus.value
                val engineState = engine.streamingState.value
                val nextPhase = when {
                    engineState is StreamingState.Failed -> BroadcastLifecyclePhase.ERROR
                    cur.phase == BroadcastLifecyclePhase.LIVE -> BroadcastLifecyclePhase.LIVE
                    engineState is StreamingState.Streaming -> BroadcastLifecyclePhase.WAITING_FOR_PLATFORM
                    engineState is StreamingState.Preparing -> BroadcastLifecyclePhase.CONNECTING_ENCODER
                    else -> cur.phase
                }
                _broadcastStatus.value = cur.copy(
                    phase = nextPhase,
                    measuredBitrateKbps = kbps,
                    errorMessage = (engineState as? StreamingState.Failed)?.reason ?: cur.errorMessage,
                )
            }
        }
    }

    private fun initialState(): DestinationUiState = if (appConfig.appId.isBlank()) {
        DestinationUiState(
            platform = LivePlatform.FACEBOOK,
            connectionState = DestinationConnectionState.UNAVAILABLE,
            setupHint = "Add FACEBOOK_APP_ID in AI Studio Secrets to enable Meta OAuth and Facebook Live Video API.",
            supportsTitleAndPrivacy = true,
        )
    } else {
        DestinationUiState(
            platform = LivePlatform.FACEBOOK,
            connectionState = DestinationConnectionState.NOT_CONNECTED,
            supportsTitleAndPrivacy = true,
        )
    }

    override suspend fun connect(): ConnectOutcome {
        if (appConfig.appId.isBlank()) {
            val reason = "Facebook Live requires a Meta App ID (FACEBOOK_APP_ID)."
            _destinationState.value = initialState()
            return ConnectOutcome.Unavailable(reason)
        }
        val req = FacebookOAuthHelper.buildAuthorizationRequest(appConfig.appId)
        pendingOAuthState = req.state
        _destinationState.value = _destinationState.value.copy(
            connectionState = DestinationConnectionState.AUTH_PENDING,
            errorMessage = null,
        )
        return ConnectOutcome.LaunchBrowserOAuth(req.url)
    }

    internal suspend fun handleOAuthRedirectUri(uri: String) {
        val expected = pendingOAuthState ?: return
        pendingOAuthState = null
        _destinationState.value = _destinationState.value.copy(
            connectionState = DestinationConnectionState.CONNECTING,
            errorMessage = null,
        )
        val token = try {
            val cb = FacebookOAuthHelper.parseCallback(uri)
            FacebookOAuthHelper.validateToken(cb, expected)
        } catch (t: Throwable) {
            _destinationState.value = _destinationState.value.copy(
                connectionState = DestinationConnectionState.ERROR,
                errorMessage = t.message ?: "Facebook sign-in failed.",
            )
            return
        }

        val meRes = api.getMe(token)
        if (meRes is FacebookApiResult.Failure) {
            _destinationState.value = _destinationState.value.copy(
                connectionState = DestinationConnectionState.ERROR,
                errorMessage = meRes.message,
            )
            return
        }
        val (userId, userName) = (meRes as FacebookApiResult.Success).data
        val pagesRes = api.getPages(token)
        val pages = (pagesRes as? FacebookApiResult.Success)?.data.orEmpty()
        val session = FacebookAuthSession(
            userId = userId,
            userName = userName,
            userAccessToken = token,
            pages = pages,
            selectedTargetId = pages.firstOrNull()?.id ?: userId,
        )
        sessionStore.save(session)
        applyConnectedSession(session)
    }

    private fun applyConnectedSession(session: FacebookAuthSession) {
        currentSession = session
        val targets = buildList {
            session.pages.forEach { page ->
                add(DestinationTarget(page.id, page.name, page.category, page.pictureUrl))
            }
            add(DestinationTarget(session.userId, "${session.userName} (Timeline)", "Personal Profile", session.avatarUrl))
        }
        val selected = targets.firstOrNull { it.id == session.selectedTargetId } ?: targets.firstOrNull()
        _destinationState.value = DestinationUiState(
            platform = LivePlatform.FACEBOOK,
            connectionState = DestinationConnectionState.CONNECTED,
            accountName = selected?.name ?: session.userName,
            accountHandle = if (selected != null && selected.id != session.userId) "Facebook Page" else session.userName,
            accountAvatarUrl = selected?.avatarUrl,
            targets = targets,
            selectedTargetId = selected?.id ?: session.userId,
            errorMessage = null,
            supportsTitleAndPrivacy = true,
        )
    }

    override suspend fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        activeLiveVideoId = null
        activeLiveAccessToken = null
        currentSession = null
        sessionStore.clear()
        _destinationState.value = initialState()
    }

    override suspend fun selectTarget(targetId: String) {
        val existing = currentSession ?: return
        val updated = existing.copy(selectedTargetId = targetId)
        sessionStore.save(updated)
        applyConnectedSession(updated)
    }

    override suspend fun startBroadcast(config: BroadcastFormConfig): BroadcastStartResult {
        val session = currentSession
            ?: return BroadcastStartResult.Failed("Please connect your Facebook account first.")
        val targetId = _destinationState.value.selectedTargetId ?: session.userId
        val targetPage = session.pages.firstOrNull { it.id == targetId }
        val accessToken = targetPage?.accessToken ?: session.userAccessToken
        val title = config.title.trim().ifBlank { "Live Match" }

        _broadcastStatus.value = ActiveBroadcastStatus(
            platform = LivePlatform.FACEBOOK,
            phase = BroadcastLifecyclePhase.PREPARING_PLATFORM,
            title = title,
            statusDetail = "Creating Facebook Live broadcast…",
        )

        val createRes = api.createLiveVideo(
            targetId = targetId,
            targetAccessToken = accessToken,
            title = title,
            description = config.description.trim(),
            privacyValue = config.privacy.toFacebookPrivacy(),
        )
        val liveVideo = when (createRes) {
            is FacebookApiResult.Success -> createRes.data
            is FacebookApiResult.Failure -> {
                if (createRes.authExpired) {
                    _destinationState.value = _destinationState.value.copy(
                        connectionState = DestinationConnectionState.ERROR,
                        errorMessage = createRes.message,
                    )
                }
                _broadcastStatus.value = _broadcastStatus.value.copy(
                    phase = BroadcastLifecyclePhase.ERROR,
                    errorMessage = createRes.message,
                )
                return BroadcastStartResult.Failed(createRes.message)
            }
        }

        val ingestUrl = liveVideo.secureStreamUrl?.takeIf { it.isNotBlank() } ?: liveVideo.streamUrl
        activeLiveVideoId = liveVideo.id
        activeLiveAccessToken = accessToken

        _broadcastStatus.value = _broadcastStatus.value.copy(
            phase = BroadcastLifecyclePhase.CONNECTING_ENCODER,
            watchUrl = liveVideo.permalinkUrl,
            statusDetail = "Connecting RTMPS encoder to Facebook…",
        )

        configureEngine(config)
        launcher.startStreaming(listOf(ingestUrl))

        pollJob?.cancel()
        pollJob = scope.launch {
            pollFacebookLiveStatus(liveVideo.id, accessToken)
        }
        return BroadcastStartResult.Started(watchUrl = liveVideo.permalinkUrl)
    }

    private suspend fun configureEngine(config: BroadcastFormConfig) {
        val settings = settingsRepository.appSettingsFlow.first()
        val preset = config.quality.preset
        val portrait = settings.appOrientation == AppOrientation.PORTRAIT
        val resolved = if (settings.encoderAutoFallback && settings.cameraMode == CameraMode.STANDARD) {
            resolveEncoderConfig(
                settings.videoCodecPreference,
                preset,
                orientedEncoderCapabilities(encoderCapabilities, portrait),
                config.quality.fps,
            )
        } else {
            ResolvedEncoderConfig(
                codec = settings.videoCodecPreference,
                preset = preset,
                fallbackApplied = false,
                fps = config.quality.fps,
            )
        }
        engine.configureCameraMode(if (config.quality.fps == 30) CameraMode.STANDARD else settings.cameraMode)
        engine.configureStreamVideo(settings.copy(encoderPreset = preset, videoFps = config.quality.fps))
        engine.configureEncoder(resolved, settings.encoderAutoFallback)
        engine.configureAdaptiveBitrate(settings.adaptiveBitrateEnabled)
    }

    private suspend fun pollFacebookLiveStatus(liveVideoId: String, token: String) {
        while (activeLiveVideoId == liveVideoId) {
            when (val statusRes = api.getLiveVideoStatus(liveVideoId, token)) {
                is FacebookApiResult.Success -> {
                    val info = statusRes.data
                    val isLive = info.status.equals("LIVE", ignoreCase = true)
                    _broadcastStatus.value = _broadcastStatus.value.copy(
                        phase = if (isLive) BroadcastLifecyclePhase.LIVE else _broadcastStatus.value.phase,
                        viewerCount = info.liveViews ?: _broadcastStatus.value.viewerCount,
                        watchUrl = info.permalinkUrl ?: _broadcastStatus.value.watchUrl,
                        statusDetail = if (isLive) "Broadcast is live on Facebook" else _broadcastStatus.value.statusDetail,
                    )
                }
                is FacebookApiResult.Failure -> Timber.w("Facebook Live status poll failed: %s", statusRes.message)
            }
            delay(4_000L)
        }
    }

    override suspend fun stopBroadcast(): Result<BroadcastEndedSummary> {
        val liveId = activeLiveVideoId
        val token = activeLiveAccessToken
        val current = _broadcastStatus.value
        val startedAt = engine.streamStartedAtMs.value
        val durationSec = if (startedAt != null) ((engine.timeSource() - startedAt).coerceAtLeast(0L) / 1000L) else 0L

        pollJob?.cancel()
        pollJob = null
        activeLiveVideoId = null
        activeLiveAccessToken = null
        launcher.stopStreaming()

        var notice: String? = null
        if (!liveId.isNullOrBlank() && !token.isNullOrBlank()) {
            val endRes = api.endLiveVideo(liveId, token)
            if (endRes is FacebookApiResult.Failure) {
                notice = endRes.message
            }
        }
        _broadcastStatus.value = ActiveBroadcastStatus(platform = LivePlatform.FACEBOOK)
        return Result.success(
            BroadcastEndedSummary(
                platform = LivePlatform.FACEBOOK,
                title = current.title,
                durationSeconds = durationSec,
                watchUrl = current.watchUrl,
                notice = notice,
            ),
        )
    }

    override fun clearError() {
        _destinationState.value = _destinationState.value.copy(errorMessage = null)
        if (_broadcastStatus.value.phase == BroadcastLifecyclePhase.ERROR) {
            _broadcastStatus.value = ActiveBroadcastStatus(platform = LivePlatform.FACEBOOK)
        }
    }
}
