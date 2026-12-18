package com.vivid.feature.streaming.youtube

import com.vivid.core.data.EncoderPreset
import kotlinx.serialization.Serializable

/**
 * Explicit lifecycle & connection states surfaced to the YouTube Live UI.
 *
 * Covers the full user journey from signed-out setup through OAuth consent,
 * YouTube broadcast/stream creation, RootEncoder RTMPS ingestion, active stream
 * verification, LIVE transition, bounded reconnection, and errors.
 */
enum class YouTubeLiveStatus {
    DISCONNECTED,
    AUTHENTICATING,
    CONNECTED,
    PREPARING_BROADCAST,
    CONNECTING_ENCODER,
    SENDING_VIDEO,
    YOUTUBE_RECEIVING_VIDEO,
    LIVE,
    RECONNECTING,
    ERROR,
}

fun YouTubeLiveStatus.isStreamingActive(): Boolean = when (this) {
    YouTubeLiveStatus.PREPARING_BROADCAST,
    YouTubeLiveStatus.CONNECTING_ENCODER,
    YouTubeLiveStatus.SENDING_VIDEO,
    YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO,
    YouTubeLiveStatus.LIVE,
    YouTubeLiveStatus.RECONNECTING,
    -> true
    YouTubeLiveStatus.DISCONNECTED,
    YouTubeLiveStatus.AUTHENTICATING,
    YouTubeLiveStatus.CONNECTED,
    YouTubeLiveStatus.ERROR,
    -> false
}

enum class YouTubePrivacyStatus(val apiValue: String) {
    PUBLIC("public"),
    UNLISTED("unlisted"),
    PRIVATE("private"),
}

enum class YouTubeResolution(
    val preset: EncoderPreset,
    val apiValue: String,
    val width: Int,
    val height: Int,
) {
    SD_480P(EncoderPreset.SD30, "480p", 854, 480),
    HD_720P(EncoderPreset.HD30, "720p", 1280, 720),
    FHD_1080P(EncoderPreset.FHD30, "1080p", 1920, 1080),
    UHD_2160P(EncoderPreset.S_4K60, "2160p", 3840, 2160),
    ;

    fun encoderPresetFor(frameRate: YouTubeFrameRate): EncoderPreset = when {
        this == FHD_1080P && frameRate == YouTubeFrameRate.FPS_60 -> EncoderPreset.FHD60
        else -> preset
    }
}

enum class YouTubeFrameRate(
    val fps: Int,
    val apiValue: String,
) {
    FPS_30(30, "30fps"),
    FPS_60(60, "60fps"),
}

@Serializable
data class YouTubeChannelInfo(
    val id: String,
    val title: String,
    val handle: String? = null,
    val thumbnailUrl: String? = null,
)

data class YouTubeBroadcastConfig(
    val title: String = "",
    val description: String = "",
    val privacyStatus: YouTubePrivacyStatus = YouTubePrivacyStatus.UNLISTED,
    val resolution: YouTubeResolution = YouTubeResolution.FHD_1080P,
    val frameRate: YouTubeFrameRate = YouTubeFrameRate.FPS_30,
)

data class YouTubeBroadcastSession(
    val broadcastId: String,
    val streamId: String,
    val title: String,
    val privacyStatus: YouTubePrivacyStatus,
    val resolution: YouTubeResolution,
    val frameRate: YouTubeFrameRate,
    val rtmpsIngestionAddress: String,
    val streamName: String,
    val watchUrl: String = buildYouTubeWatchUrl(broadcastId),
    val lifecycleStatus: String? = null,
    val streamStatus: String? = null,
    val healthStatus: String? = null,
) {
    /** Never leak ingestion endpoints or stream keys in log/stack dumps. */
    override fun toString(): String =
        "YouTubeBroadcastSession(broadcastId=$broadcastId, streamId=$streamId, title=$title, " +
            "privacy=${privacyStatus.apiValue}, res=${resolution.apiValue}, fps=${frameRate.apiValue}, " +
            "lifecycle=$lifecycleStatus, streamStatus=$streamStatus, healthStatus=$healthStatus)"
}

fun buildYouTubeWatchUrl(broadcastId: String): String = "https://youtube.com/live/$broadcastId"

sealed interface YouTubeError {
    data object AuthCancelled : YouTubeError
    data object AuthorizationRequired : YouTubeError
    data object TokenExpired : YouTubeError
    data object PlayServicesUnavailable : YouTubeError
    data object NoYouTubeChannel : YouTubeError
    data class LiveStreamingNotEnabled(val detail: String? = null) : YouTubeError
    data object QuotaExceeded : YouTubeError
    data object MissingBroadcastTitle : YouTubeError
    data class NetworkError(val detail: String? = null) : YouTubeError
    data class ApiError(
        val httpCode: Int,
        val reason: String? = null,
        val detail: String? = null,
    ) : YouTubeError
    data class EncoderError(val detail: String? = null) : YouTubeError
    data class BroadcastTransitionFailed(val detail: String? = null) : YouTubeError
    data object InvalidIngestionInfo : YouTubeError
}

data class YouTubeLiveUiState(
    val status: YouTubeLiveStatus = YouTubeLiveStatus.DISCONNECTED,
    val isAuthenticated: Boolean = false,
    val channels: List<YouTubeChannelInfo> = emptyList(),
    val selectedChannel: YouTubeChannelInfo? = null,
    val config: YouTubeBroadcastConfig = YouTubeBroadcastConfig(),
    val activeSession: YouTubeBroadcastSession? = null,
    val reconnectAttempt: Int = 0,
    val maxReconnectAttempts: Int = 4,
    val measuredBitrateKbps: Int? = null,
    val error: YouTubeError? = null,
    val completionNotice: YouTubeError? = null,
)
