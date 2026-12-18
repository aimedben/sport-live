package com.vivid.feature.streaming.youtube

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Ktor-based client for YouTube Data API v3 (`youtube/v3`).
 *
 * Uses the shared [HttpClient] (with TLS enforcement and sanitized Authorization
 * header logging) and never logs OAuth tokens or stream keys.
 */
@Singleton
class KtorYouTubeLiveApi @Inject constructor(
    private val httpClient: HttpClient,
) : YouTubeLiveApi {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal var baseUrl: String = DEFAULT_BASE_URL

    override suspend fun getMyChannels(accessToken: String): YouTubeApiResult<List<YouTubeChannelInfo>> =
        executeJson<ChannelsListResponseDto> {
            httpClient.get("$baseUrl/channels") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("part", "snippet")
                parameter("mine", "true")
            }
        }.map { dto ->
            dto.items.mapNotNull { item ->
                val id = item.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val snippet = item.snippet
                YouTubeChannelInfo(
                    id = id,
                    title = snippet?.title?.takeIf { it.isNotBlank() } ?: id,
                    handle = snippet?.customUrl?.takeIf { it.isNotBlank() },
                    thumbnailUrl = snippet?.thumbnails?.bestUrl(),
                )
            }
        }

    override suspend fun createBroadcast(
        accessToken: String,
        title: String,
        description: String,
        privacyStatus: YouTubePrivacyStatus,
        scheduledStartTimeIso: String,
    ): YouTubeApiResult<YouTubeBroadcastResult> =
        executeJson<LiveBroadcastDto> {
            val payload = CreateBroadcastRequestDto(
                snippet = CreateBroadcastSnippetDto(
                    title = title,
                    description = description,
                    scheduledStartTime = scheduledStartTimeIso,
                ),
                status = CreateBroadcastStatusDto(
                    privacyStatus = privacyStatus.apiValue,
                    selfDeclaredMadeForKids = false,
                ),
                contentDetails = CreateBroadcastContentDetailsDto(
                    enableAutoStart = false,
                    enableAutoStop = true,
                    monitorStream = MonitorStreamDto(enableMonitorStream = false),
                ),
            )
            httpClient.post("$baseUrl/liveBroadcasts") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("part", "snippet,status,contentDetails")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateBroadcastRequestDto.serializer(), payload))
            }
        }.map { it.toResult(fallbackTitle = title) }

    override suspend fun createLiveStream(
        accessToken: String,
        title: String,
        resolution: YouTubeResolution,
        frameRate: YouTubeFrameRate,
    ): YouTubeApiResult<YouTubeLiveStreamResult> =
        executeJson<LiveStreamDto> {
            val payload = CreateLiveStreamRequestDto(
                snippet = CreateLiveStreamSnippetDto(title = title),
                cdn = CreateLiveStreamCdnDto(
                    frameRate = frameRate.apiValue,
                    ingestionType = "rtmp",
                    resolution = resolution.apiValue,
                ),
                contentDetails = CreateLiveStreamContentDetailsDto(isReusable = false),
            )
            httpClient.post("$baseUrl/liveStreams") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("part", "snippet,cdn,contentDetails,status")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateLiveStreamRequestDto.serializer(), payload))
            }
        }.map { dto ->
            YouTubeLiveStreamResult(
                id = dto.id,
                rtmpsIngestionAddress = dto.cdn?.ingestionInfo?.rtmpsIngestionAddress,
                ingestionAddress = dto.cdn?.ingestionInfo?.ingestionAddress,
                streamName = dto.cdn?.ingestionInfo?.streamName,
                streamStatus = dto.status?.streamStatus,
            )
        }

    override suspend fun bindBroadcast(
        accessToken: String,
        broadcastId: String,
        streamId: String,
    ): YouTubeApiResult<YouTubeBroadcastResult> =
        executeJson<LiveBroadcastDto> {
            httpClient.post("$baseUrl/liveBroadcasts/bind") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("id", broadcastId)
                parameter("part", "id,snippet,contentDetails,status")
                parameter("streamId", streamId)
            }
        }.map { it.toResult() }

    override suspend fun getLiveStreamStatus(
        accessToken: String,
        streamId: String,
    ): YouTubeApiResult<YouTubeLiveStreamStatusResult> =
        executeJson<LiveStreamsListResponseDto> {
            httpClient.get("$baseUrl/liveStreams") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("part", "status,cdn")
                parameter("id", streamId)
            }
        }.map { dto ->
            val first = dto.items.firstOrNull()
            YouTubeLiveStreamStatusResult(
                streamId = first?.id ?: streamId,
                streamStatus = first?.status?.streamStatus,
                healthStatus = first?.status?.healthStatus?.status,
            )
        }

    override suspend fun transitionBroadcast(
        accessToken: String,
        broadcastId: String,
        broadcastStatus: String,
    ): YouTubeApiResult<YouTubeBroadcastResult> =
        executeJson<LiveBroadcastDto> {
            httpClient.post("$baseUrl/liveBroadcasts/transition") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("broadcastStatus", broadcastStatus)
                parameter("id", broadcastId)
                parameter("part", "id,snippet,status")
            }
        }.map { it.toResult() }

    private suspend inline fun <reified T> executeJson(
        crossinline request: suspend () -> HttpResponse,
    ): YouTubeApiResult<T> {
        return try {
            val response = request()
            val bodyText = response.bodyAsText()
            if (response.status.isSuccess()) {
                val parsed = json.decodeFromString<T>(bodyText)
                YouTubeApiResult.Success(parsed)
            } else {
                YouTubeApiResult.Failure(parseApiError(response.status.value, bodyText))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            Timber.w("YouTube Live API network error: %s", io.javaClass.simpleName)
            YouTubeApiResult.Failure(YouTubeError.NetworkError(io.message))
        } catch (error: Exception) {
            Timber.w("YouTube Live API request failed: %s", error.javaClass.simpleName)
            YouTubeApiResult.Failure(YouTubeError.ApiError(httpCode = 0, reason = error.javaClass.simpleName, detail = error.message))
        }
    }

    private fun parseApiError(httpCode: Int, bodyText: String): YouTubeError {
        val parsed = runCatching { json.decodeFromString(GoogleErrorEnvelope.serializer(), bodyText) }.getOrNull()
        val reason = parsed?.error?.errors?.firstOrNull()?.reason
        val message = parsed?.error?.message ?: bodyText.take(200).ifBlank { null }

        if (httpCode == 401 || reason.equals("authError", ignoreCase = true)) {
            return YouTubeError.TokenExpired
        }
        if (reason.equals("liveStreamingNotEnabled", ignoreCase = true) ||
            message?.contains("not enabled for live streaming", ignoreCase = true) == true
        ) {
            return YouTubeError.LiveStreamingNotEnabled(message)
        }
        if (reason.equals("quotaExceeded", ignoreCase = true) ||
            reason.equals("dailyLimitExceeded", ignoreCase = true)
        ) {
            return YouTubeError.QuotaExceeded
        }
        if (httpCode == 403 && reason.equals("insufficientPermissions", ignoreCase = true)) {
            return YouTubeError.AuthorizationRequired
        }
        return YouTubeError.ApiError(httpCode = httpCode, reason = reason, detail = message)
    }

    private inline fun <T, R> YouTubeApiResult<T>.map(transform: (T) -> R): YouTubeApiResult<R> =
        when (this) {
            is YouTubeApiResult.Success -> YouTubeApiResult.Success(transform(data))
            is YouTubeApiResult.Failure -> this
        }

    companion object {
        const val DEFAULT_BASE_URL = "https://www.googleapis.com/youtube/v3"
    }
}

@Serializable
private data class ChannelsListResponseDto(
    val items: List<ChannelItemDto> = emptyList(),
)

@Serializable
private data class ChannelItemDto(
    val id: String? = null,
    val snippet: ChannelSnippetDto? = null,
)

@Serializable
private data class ChannelSnippetDto(
    val title: String? = null,
    val customUrl: String? = null,
    val thumbnails: ThumbnailsDto? = null,
)

@Serializable
private data class ThumbnailsDto(
    val high: ThumbnailDto? = null,
    val medium: ThumbnailDto? = null,
    val default: ThumbnailDto? = null,
) {
    fun bestUrl(): String? = high?.url ?: medium?.url ?: default?.url
}

@Serializable
private data class ThumbnailDto(
    val url: String? = null,
)

@Serializable
private data class CreateBroadcastRequestDto(
    val snippet: CreateBroadcastSnippetDto,
    val status: CreateBroadcastStatusDto,
    val contentDetails: CreateBroadcastContentDetailsDto,
)

@Serializable
private data class CreateBroadcastSnippetDto(
    val title: String,
    val description: String,
    val scheduledStartTime: String,
)

@Serializable
private data class CreateBroadcastStatusDto(
    val privacyStatus: String,
    val selfDeclaredMadeForKids: Boolean = false,
)

@Serializable
private data class CreateBroadcastContentDetailsDto(
    val enableAutoStart: Boolean = false,
    val enableAutoStop: Boolean = true,
    val monitorStream: MonitorStreamDto = MonitorStreamDto(enableMonitorStream = false),
)

@Serializable
private data class MonitorStreamDto(
    val enableMonitorStream: Boolean = false,
)

@Serializable
private data class LiveBroadcastDto(
    val id: String,
    val snippet: LiveBroadcastSnippetDto? = null,
    val status: LiveBroadcastStatusDto? = null,
) {
    fun toResult(fallbackTitle: String = ""): YouTubeBroadcastResult = YouTubeBroadcastResult(
        id = id,
        title = snippet?.title ?: fallbackTitle,
        privacyStatus = status?.privacyStatus,
        lifeCycleStatus = status?.lifeCycleStatus,
    )
}

@Serializable
private data class LiveBroadcastSnippetDto(
    val title: String? = null,
)

@Serializable
private data class LiveBroadcastStatusDto(
    val privacyStatus: String? = null,
    val lifeCycleStatus: String? = null,
)

@Serializable
private data class CreateLiveStreamRequestDto(
    val snippet: CreateLiveStreamSnippetDto,
    val cdn: CreateLiveStreamCdnDto,
    val contentDetails: CreateLiveStreamContentDetailsDto,
)

@Serializable
private data class CreateLiveStreamSnippetDto(
    val title: String,
)

@Serializable
private data class CreateLiveStreamCdnDto(
    val frameRate: String,
    val ingestionType: String,
    val resolution: String,
)

@Serializable
private data class CreateLiveStreamContentDetailsDto(
    val isReusable: Boolean = false,
)

@Serializable
private data class LiveStreamsListResponseDto(
    val items: List<LiveStreamDto> = emptyList(),
)

@Serializable
private data class LiveStreamDto(
    val id: String,
    val cdn: LiveStreamCdnDto? = null,
    val status: LiveStreamStatusDto? = null,
)

@Serializable
private data class LiveStreamCdnDto(
    val ingestionInfo: LiveStreamIngestionInfoDto? = null,
)

@Serializable
private data class LiveStreamIngestionInfoDto(
    @SerialName("streamName") val streamName: String? = null,
    @SerialName("ingestionAddress") val ingestionAddress: String? = null,
    @SerialName("rtmpsIngestionAddress") val rtmpsIngestionAddress: String? = null,
) {
    override fun toString(): String = "LiveStreamIngestionInfoDto(redacted)"
}

@Serializable
private data class LiveStreamStatusDto(
    val streamStatus: String? = null,
    val healthStatus: LiveStreamHealthStatusDto? = null,
)

@Serializable
private data class LiveStreamHealthStatusDto(
    val status: String? = null,
)

@Serializable
private data class GoogleErrorEnvelope(
    val error: GoogleErrorBody? = null,
)

@Serializable
private data class GoogleErrorBody(
    val code: Int? = null,
    val message: String? = null,
    val errors: List<GoogleErrorDetail> = emptyList(),
)

@Serializable
private data class GoogleErrorDetail(
    val reason: String? = null,
    val message: String? = null,
)
