package com.vivid.feature.streaming.destinations

import android.content.Intent
import com.vivid.core.data.EncoderPreset
import com.vivid.feature.streaming.youtube.YouTubeFrameRate
import com.vivid.feature.streaming.youtube.YouTubePrivacyStatus
import com.vivid.feature.streaming.youtube.YouTubeResolution

enum class LivePlatform(val id: String) {
    YOUTUBE("youtube"),
    FACEBOOK("facebook"),
    INSTAGRAM("instagram"),
    TIKTOK("tiktok"),
}

enum class DestinationConnectionState {
    NOT_CONNECTED,
    CONNECTING,
    CONNECTED,
    CONFIG_REQUIRED,
    AUTH_PENDING,
    UNAVAILABLE,
    ERROR,
}

enum class BroadcastPrivacy {
    PUBLIC,
    UNLISTED,
    PRIVATE,
    ;

    fun toYouTubePrivacy(): YouTubePrivacyStatus = when (this) {
        PUBLIC -> YouTubePrivacyStatus.PUBLIC
        UNLISTED -> YouTubePrivacyStatus.UNLISTED
        PRIVATE -> YouTubePrivacyStatus.PRIVATE
    }

    fun toFacebookPrivacy(): String = when (this) {
        PUBLIC -> "EVERYONE"
        UNLISTED -> "ALL_FRIENDS"
        PRIVATE -> "SELF"
    }
}

enum class BroadcastQuality(
    val resolutionLabel: String,
    val fps: Int,
    val preset: EncoderPreset,
) {
    HD_720P_30("720p (HD)", 30, EncoderPreset.HD30),
    FHD_1080P_30("1080p (Full HD)", 30, EncoderPreset.FHD30),
    FHD_1080P_60("1080p (Full HD)", 60, EncoderPreset.FHD60),
    ;

    fun toYouTubeResolution(): YouTubeResolution = when (this) {
        HD_720P_30 -> YouTubeResolution.HD_720P
        FHD_1080P_30, FHD_1080P_60 -> YouTubeResolution.FHD_1080P
    }

    fun toYouTubeFrameRate(): YouTubeFrameRate = when (this) {
        FHD_1080P_60 -> YouTubeFrameRate.FPS_60
        HD_720P_30, FHD_1080P_30 -> YouTubeFrameRate.FPS_30
    }
}

enum class BroadcastLifecyclePhase {
    IDLE,
    PREPARING_PLATFORM,
    CONNECTING_ENCODER,
    WAITING_FOR_PLATFORM,
    LIVE,
    RECONNECTING,
    ENDED,
    ERROR,
}

data class DestinationTarget(
    val id: String,
    val name: String,
    val subtitle: String? = null,
    val avatarUrl: String? = null,
)

data class DestinationUiState(
    val platform: LivePlatform,
    val connectionState: DestinationConnectionState = DestinationConnectionState.NOT_CONNECTED,
    val accountName: String? = null,
    val accountHandle: String? = null,
    val accountAvatarUrl: String? = null,
    val targets: List<DestinationTarget> = emptyList(),
    val selectedTargetId: String? = null,
    val errorMessage: String? = null,
    val setupHint: String? = null,
    val requiresManualRtmpConfig: Boolean = false,
    val rtmpServerUrl: String = "",
    val hasStreamKey: Boolean = false,
    val supportsTitleAndPrivacy: Boolean = true,
) {
    /** Never leak RTMP URLs or credentials in logs/snapshots. */
    override fun toString(): String =
        "DestinationUiState(platform=$platform, connectionState=$connectionState, accountName=$accountName, targets=${targets.size}, hasStreamKey=$hasStreamKey)"
}

data class BroadcastFormConfig(
    val platform: LivePlatform = LivePlatform.YOUTUBE,
    val title: String = "",
    val description: String = "",
    val privacy: BroadcastPrivacy = BroadcastPrivacy.PUBLIC,
    val quality: BroadcastQuality = BroadcastQuality.FHD_1080P_60,
    val rtmpServerUrl: String = "",
    val streamKey: String = "",
    val accountLabel: String = "",
) {
    override fun toString(): String =
        "BroadcastFormConfig(platform=$platform, title=$title, privacy=$privacy, quality=$quality)"
}

data class ActiveBroadcastStatus(
    val platform: LivePlatform,
    val phase: BroadcastLifecyclePhase = BroadcastLifecyclePhase.IDLE,
    val title: String = "",
    val watchUrl: String? = null,
    val viewerCount: Int? = null,
    val measuredBitrateKbps: Int? = null,
    val statusDetail: String? = null,
    val errorMessage: String? = null,
    val requiresManualGoLiveConfirmation: Boolean = false,
)

data class BroadcastEndedSummary(
    val platform: LivePlatform,
    val title: String,
    val durationSeconds: Long,
    val watchUrl: String? = null,
    val notice: String? = null,
)

sealed interface ConnectOutcome {
    data object Connected : ConnectOutcome
    data class NeedsGoogleConsentIntent(val intent: Intent) : ConnectOutcome
    data class LaunchBrowserOAuth(val authUrl: String) : ConnectOutcome
    data object NeedsRtmpConfiguration : ConnectOutcome
    data class Unavailable(val reason: String) : ConnectOutcome
    data class Failed(val reason: String) : ConnectOutcome
}

sealed interface BroadcastStartResult {
    data class Started(val watchUrl: String? = null) : BroadcastStartResult
    data class Failed(val reason: String) : BroadcastStartResult
}
