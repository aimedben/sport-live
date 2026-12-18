package com.vivid.feature.streaming.destinations

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.vivid.core.data.AppOrientation
import com.vivid.core.data.CameraMode
import com.vivid.core.data.EncoderCapabilities
import com.vivid.core.data.ResolvedEncoderConfig
import com.vivid.core.data.SettingsRepository
import com.vivid.core.data.resolveEncoderConfig
import com.vivid.feature.chat.twitch.TokenCipher
import com.vivid.feature.streaming.StreamingEngine
import com.vivid.feature.streaming.StreamingServiceLauncher
import com.vivid.feature.streaming.StreamingState
import com.vivid.feature.streaming.buildStreamUrl
import com.vivid.feature.streaming.orientedEncoderCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class RtmpDestinationCredentials(
    val serverUrl: String = "",
    val streamKey: String = "",
    val accountLabel: String = "",
) {
    val isConfigured: Boolean
        get() = buildStreamUrl(serverUrl, streamKey, useTls = false) != null && streamKey.isNotBlank()

    override fun toString(): String =
        "RtmpDestinationCredentials(serverUrlConfigured=${serverUrl.isNotBlank()}, keyConfigured=${streamKey.isNotBlank()})"
}

interface RtmpDestinationCredentialsStore {
    fun observe(platform: LivePlatform): Flow<RtmpDestinationCredentials?>
    suspend fun save(platform: LivePlatform, credentials: RtmpDestinationCredentials)
    suspend fun clear(platform: LivePlatform)
}

@Singleton
class DataStoreRtmpDestinationCredentialsStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
) : RtmpDestinationCredentialsStore {

    private val json = Json { ignoreUnknownKeys = true }

    private fun keyFor(platform: LivePlatform) = stringPreferencesKey("rtmp_dest_creds_${platform.id}")

    override fun observe(platform: LivePlatform): Flow<RtmpDestinationCredentials?> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
            val raw = prefs[keyFor(platform)] ?: return@map null
            runCatching {
                json.decodeFromString(
                    RtmpDestinationCredentials.serializer(),
                    cipher.decrypt(raw),
                )
            }.getOrNull()
        }

    override suspend fun save(platform: LivePlatform, credentials: RtmpDestinationCredentials) {
        val enc = cipher.encrypt(json.encodeToString(RtmpDestinationCredentials.serializer(), credentials))
        dataStore.edit { it[keyFor(platform)] = enc }
    }

    override suspend fun clear(platform: LivePlatform) {
        dataStore.edit { it.remove(keyFor(platform)) }
    }
}

abstract class BaseRtmpDestinationAdapter(
    override val platform: LivePlatform,
    private val defaultServerUrl: String,
    private val setupHintText: String,
    private val waitingForPlatformDetail: String,
    private val requiresManualGoLive: Boolean,
    private val credentialsStore: RtmpDestinationCredentialsStore,
    private val engine: StreamingEngine,
    private val launcher: StreamingServiceLauncher,
    private val settingsRepository: SettingsRepository,
    private val encoderCapabilities: EncoderCapabilities,
    private val scope: CoroutineScope,
) : LiveDestinationAdapter {

    private val _destinationState = MutableStateFlow(unconfiguredState())
    override val destinationState: StateFlow<DestinationUiState> = _destinationState.asStateFlow()

    private val _broadcastStatus = MutableStateFlow(ActiveBroadcastStatus(platform = platform))
    override val broadcastStatus: StateFlow<ActiveBroadcastStatus> = _broadcastStatus.asStateFlow()

    private var savedCredentials: RtmpDestinationCredentials? = null
    private var sessionActive: Boolean = false
    private var lastTitle: String = ""

    init {
        scope.launch {
            credentialsStore.observe(platform).collect { creds ->
                savedCredentials = creds
                publishState(creds)
            }
        }
        scope.launch {
            engine.streamingState.collect { engineState ->
                if (!sessionActive) return@collect
                val kbps = engine.targetStates.value.firstOrNull { it.bitrateKbps != null }?.bitrateKbps
                val cur = _broadcastStatus.value
                _broadcastStatus.value = when (engineState) {
                    is StreamingState.Preparing -> cur.copy(
                        phase = BroadcastLifecyclePhase.CONNECTING_ENCODER,
                        statusDetail = "Connecting RTMP encoder…",
                        errorMessage = null,
                    )
                    is StreamingState.Streaming -> cur.copy(
                        phase = if (requiresManualGoLive) {
                            BroadcastLifecyclePhase.WAITING_FOR_PLATFORM
                        } else {
                            BroadcastLifecyclePhase.LIVE
                        },
                        measuredBitrateKbps = kbps,
                        statusDetail = waitingForPlatformDetail,
                        requiresManualGoLiveConfirmation = requiresManualGoLive,
                        errorMessage = null,
                    )
                    is StreamingState.Failed -> cur.copy(
                        phase = BroadcastLifecyclePhase.ERROR,
                        errorMessage = engineState.reason ?: "RTMP stream failed.",
                    )
                    is StreamingState.Idle -> cur
                }
            }
        }
    }

    private fun unconfiguredState() = DestinationUiState(
        platform = platform,
        connectionState = DestinationConnectionState.CONFIG_REQUIRED,
        setupHint = setupHintText,
        requiresManualRtmpConfig = true,
        rtmpServerUrl = defaultServerUrl,
        hasStreamKey = false,
        supportsTitleAndPrivacy = false,
    )

    private fun publishState(creds: RtmpDestinationCredentials?) {
        if (creds == null || !creds.isConfigured) {
            _destinationState.value = unconfiguredState()
            return
        }
        val label = creds.accountLabel.ifBlank {
            if (platform == LivePlatform.INSTAGRAM) "Instagram Live Producer" else "TikTok LIVE Stream Key"
        }
        _destinationState.value = DestinationUiState(
            platform = platform,
            connectionState = DestinationConnectionState.CONNECTED,
            accountName = label,
            accountHandle = creds.serverUrl,
            setupHint = setupHintText,
            requiresManualRtmpConfig = true,
            rtmpServerUrl = creds.serverUrl,
            hasStreamKey = true,
            supportsTitleAndPrivacy = false,
        )
    }

    override suspend fun connect(): ConnectOutcome {
        val creds = credentialsStore.observe(platform).first()
        return if (creds != null && creds.isConfigured) {
            savedCredentials = creds
            publishState(creds)
            ConnectOutcome.Connected
        } else {
            _destinationState.value = unconfiguredState()
            ConnectOutcome.NeedsRtmpConfiguration
        }
    }

    override suspend fun disconnect() {
        savedCredentials = null
        credentialsStore.clear(platform)
        _destinationState.value = unconfiguredState()
    }

    override suspend fun selectTarget(targetId: String) = Unit

    override suspend fun saveRtmpConfiguration(
        serverUrl: String,
        streamKey: String,
        accountLabel: String,
    ): Result<Unit> {
        val cleanedUrl = serverUrl.trim().ifBlank { defaultServerUrl }
        val cleanedKey = streamKey.trim()
        if (cleanedKey.isBlank()) {
            return Result.failure(IllegalArgumentException("Please enter a valid stream key."))
        }
        val combined = buildStreamUrl(cleanedUrl, cleanedKey, useTls = false)
            ?: return Result.failure(IllegalArgumentException("Please enter a valid RTMP or RTMPS server URL."))
        // Never persist/return invalid URLs
        if (!combined.startsWith("rtmp://", ignoreCase = true) &&
            !combined.startsWith("rtmps://", ignoreCase = true)
        ) {
            return Result.failure(IllegalArgumentException("Server URL must start with rtmp:// or rtmps://."))
        }
        val next = RtmpDestinationCredentials(
            serverUrl = cleanedUrl,
            streamKey = cleanedKey,
            accountLabel = accountLabel.trim(),
        )
        credentialsStore.save(platform, next)
        savedCredentials = next
        publishState(next)
        return Result.success(Unit)
    }

    override suspend fun startBroadcast(config: BroadcastFormConfig): BroadcastStartResult {
        val server = config.rtmpServerUrl.trim().ifBlank { savedCredentials?.serverUrl.orEmpty().ifBlank { defaultServerUrl } }
        val key = config.streamKey.trim().ifBlank { savedCredentials?.streamKey.orEmpty() }
        if (key.isBlank()) {
            return BroadcastStartResult.Failed("Stream key is required before going live.")
        }
        val fullUrl = buildStreamUrl(server, key, useTls = false)
            ?: return BroadcastStartResult.Failed("Invalid RTMP/RTMPS server URL.")

        if (config.streamKey.isNotBlank()) {
            saveRtmpConfiguration(server, key, config.accountLabel)
        }

        lastTitle = config.title.trim().ifBlank { platform.name.lowercase().replaceFirstChar { it.uppercase() } }
        sessionActive = true
        _broadcastStatus.value = ActiveBroadcastStatus(
            platform = platform,
            phase = BroadcastLifecyclePhase.CONNECTING_ENCODER,
            title = lastTitle,
            statusDetail = "Connecting RTMP encoder…",
            requiresManualGoLiveConfirmation = requiresManualGoLive,
        )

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
        launcher.startStreaming(listOf(fullUrl))
        return BroadcastStartResult.Started(watchUrl = null)
    }

    override suspend fun stopBroadcast(): Result<BroadcastEndedSummary> {
        val startedAt = engine.streamStartedAtMs.value
        val durationSec = if (startedAt != null) ((engine.timeSource() - startedAt).coerceAtLeast(0L) / 1000L) else 0L
        sessionActive = false
        launcher.stopStreaming()
        _broadcastStatus.value = ActiveBroadcastStatus(platform = platform)
        return Result.success(
            BroadcastEndedSummary(
                platform = platform,
                title = lastTitle,
                durationSeconds = durationSec,
                watchUrl = null,
                notice = if (requiresManualGoLive) {
                    "Remember to also end the session in Instagram Live Producer if still open."
                } else {
                    null
                },
            ),
        )
    }

    override fun clearError() {
        _destinationState.value = _destinationState.value.copy(errorMessage = null)
        if (_broadcastStatus.value.phase == BroadcastLifecyclePhase.ERROR) {
            _broadcastStatus.value = ActiveBroadcastStatus(platform = platform)
        }
    }
}

@Singleton
class InstagramDestinationAdapter @Inject constructor(
    credentialsStore: RtmpDestinationCredentialsStore,
    engine: StreamingEngine,
    launcher: StreamingServiceLauncher,
    settingsRepository: SettingsRepository,
    encoderCapabilities: EncoderCapabilities,
    scope: CoroutineScope,
) : BaseRtmpDestinationAdapter(
    platform = LivePlatform.INSTAGRAM,
    defaultServerUrl = INSTAGRAM_LIVE_PRODUCER_RTMPS,
    setupHintText = "Paste your stream key from Instagram Live Producer on the web. After pressing Go Live here, click 'Go Live' inside Instagram Live Producer to start broadcasting.",
    waitingForPlatformDetail = "Sending video to Instagram Live Producer — click 'Go Live' in Live Producer to publish.",
    requiresManualGoLive = true,
    credentialsStore = credentialsStore,
    engine = engine,
    launcher = launcher,
    settingsRepository = settingsRepository,
    encoderCapabilities = encoderCapabilities,
    scope = scope,
) {
    companion object {
        const val INSTAGRAM_LIVE_PRODUCER_RTMPS = "rtmps://live-upload.instagram.com:443/rtmp/"
    }
}

@Singleton
class TikTokDestinationAdapter @Inject constructor(
    credentialsStore: RtmpDestinationCredentialsStore,
    engine: StreamingEngine,
    launcher: StreamingServiceLauncher,
    settingsRepository: SettingsRepository,
    encoderCapabilities: EncoderCapabilities,
    scope: CoroutineScope,
) : BaseRtmpDestinationAdapter(
    platform = LivePlatform.TIKTOK,
    defaultServerUrl = "",
    setupHintText = "TikTok LIVE requires an approved Server URL and Stream Key from your TikTok LIVE dashboard. Accounts without RTMP stream-key access cannot broadcast directly.",
    waitingForPlatformDetail = "Broadcast is live via TikTok LIVE RTMP",
    requiresManualGoLive = false,
    credentialsStore = credentialsStore,
    engine = engine,
    launcher = launcher,
    settingsRepository = settingsRepository,
    encoderCapabilities = encoderCapabilities,
    scope = scope,
)
