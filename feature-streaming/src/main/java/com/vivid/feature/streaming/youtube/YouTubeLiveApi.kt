package com.vivid.feature.streaming.youtube

sealed interface YouTubeApiResult<out T> {
    data class Success<T>(val data: T) : YouTubeApiResult<T>
    data class Failure(val error: YouTubeError) : YouTubeApiResult<Nothing>
}

data class YouTubeBroadcastResult(
    val id: String,
    val title: String,
    val privacyStatus: String?,
    val lifeCycleStatus: String?,
)

data class YouTubeLiveStreamResult(
    val id: String,
    val rtmpsIngestionAddress: String?,
    val ingestionAddress: String?,
    val streamName: String?,
    val streamStatus: String?,
) {
    val preferredRtmpsAddress: String?
        get() {
            val rtmps = rtmpsIngestionAddress?.trim()?.takeIf { it.isNotEmpty() }
            if (rtmps != null) return rtmps
            val rtmp = ingestionAddress?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (rtmp.startsWith("rtmp://")) "rtmps://" + rtmp.removePrefix("rtmp://") else rtmp
        }

    /** Redact stream key and ingestion endpoint in logs or stack traces. */
    override fun toString(): String =
        "YouTubeLiveStreamResult(id=$id, streamStatus=$streamStatus, hasAddress=${!preferredRtmpsAddress.isNullOrBlank()}, hasStreamName=${!streamName.isNullOrBlank()})"
}

data class YouTubeLiveStreamStatusResult(
    val streamId: String,
    val streamStatus: String?,
    val healthStatus: String?,
)

interface YouTubeLiveApi {
    suspend fun getMyChannels(accessToken: String): YouTubeApiResult<List<YouTubeChannelInfo>>

    suspend fun createBroadcast(
        accessToken: String,
        title: String,
        description: String,
        privacyStatus: YouTubePrivacyStatus,
        scheduledStartTimeIso: String,
    ): YouTubeApiResult<YouTubeBroadcastResult>

    suspend fun createLiveStream(
        accessToken: String,
        title: String,
        resolution: YouTubeResolution,
        frameRate: YouTubeFrameRate,
    ): YouTubeApiResult<YouTubeLiveStreamResult>

    suspend fun bindBroadcast(
        accessToken: String,
        broadcastId: String,
        streamId: String,
    ): YouTubeApiResult<YouTubeBroadcastResult>

    suspend fun getLiveStreamStatus(
        accessToken: String,
        streamId: String,
    ): YouTubeApiResult<YouTubeLiveStreamStatusResult>

    suspend fun transitionBroadcast(
        accessToken: String,
        broadcastId: String,
        broadcastStatus: String,
    ): YouTubeApiResult<YouTubeBroadcastResult>
}
