package com.vivid.feature.streaming.youtube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class KtorYouTubeLiveApiTest {

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    @Test
    fun `getMyChannels sends mine true with Bearer token and parses channel metadata`() = runTest {
        var capturedAuth: String? = null
        var capturedPart: String? = null
        var capturedMine: String? = null

        val client = HttpClient(
            MockEngine { request ->
                capturedAuth = request.headers[HttpHeaders.Authorization]
                capturedPart = request.url.parameters["part"]
                capturedMine = request.url.parameters["mine"]
                respond(
                    content = """
                        {
                          "items": [
                            {
                              "id": "UC_SPORT_CHANNEL_01",
                              "snippet": {
                                "title": "Sports Live FC",
                                "customUrl": "@sportslivefc",
                                "thumbnails": {
                                  "high": { "url": "https://yt3.ggpht.com/avatar_high.jpg" },
                                  "default": { "url": "https://yt3.ggpht.com/avatar_def.jpg" }
                                }
                              }
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders(),
                )
            },
        )

        val api = KtorYouTubeLiveApi(client)
        val result = api.getMyChannels("oauth-token-abc")

        assertEquals("Bearer oauth-token-abc", capturedAuth)
        assertEquals("snippet", capturedPart)
        assertEquals("true", capturedMine)
        val channels = (result as YouTubeApiResult.Success).data
        assertEquals(1, channels.size)
        assertEquals("UC_SPORT_CHANNEL_01", channels[0].id)
        assertEquals("Sports Live FC", channels[0].title)
        assertEquals("@sportslivefc", channels[0].handle)
        assertEquals("https://yt3.ggpht.com/avatar_high.jpg", channels[0].thumbnailUrl)
    }

    @Test
    fun `broadcast insert, stream insert, bind, status poll and transitions send expected payloads`() = runTest {
        val requests = mutableListOf<Triple<HttpMethod, String, String>>()
        val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                val body = request.body.toByteArray().decodeToString()
                requests.add(Triple(request.method, path, body))
                when {
                    path.endsWith("/liveBroadcasts") -> respond(
                        content = """{"id":"bc_123","snippet":{"title":"Cup Final"},"status":{"privacyStatus":"public","lifeCycleStatus":"created"}}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                    path.endsWith("/liveStreams") && request.method == HttpMethod.Post -> respond(
                        content = """
                            {
                              "id":"st_456",
                              "cdn":{"ingestionInfo":{"streamName":"secret-stream-key-99","rtmpsIngestionAddress":"rtmps://a.rtmps.youtube.com/live2","ingestionAddress":"rtmp://a.rtmp.youtube.com/live2"}},
                              "status":{"streamStatus":"ready"}
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                    path.endsWith("/liveBroadcasts/bind") -> respond(
                        content = """{"id":"bc_123","snippet":{"title":"Cup Final"},"status":{"privacyStatus":"public","lifeCycleStatus":"ready"}}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                    path.endsWith("/liveStreams") && request.method == HttpMethod.Get -> respond(
                        content = """{"items":[{"id":"st_456","status":{"streamStatus":"active","healthStatus":{"status":"good"}}}]}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                    path.endsWith("/liveBroadcasts/transition") -> {
                        val nextStatus = request.url.parameters["broadcastStatus"]
                        respond(
                            content = """{"id":"bc_123","snippet":{"title":"Cup Final"},"status":{"privacyStatus":"public","lifeCycleStatus":"$nextStatus"}}""",
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders(),
                        )
                    }
                    else -> error("Unexpected path: $path")
                }
            },
        )

        val api = KtorYouTubeLiveApi(client)

        val bc = (api.createBroadcast("tok", "Cup Final", "Kickoff 19:00", YouTubePrivacyStatus.PUBLIC, "2026-12-18T19:00:00Z") as YouTubeApiResult.Success).data
        assertEquals("bc_123", bc.id)
        assertTrue(requests[0].third.contains("\"privacyStatus\":\"public\""))
        assertTrue(requests[0].third.contains("\"enableAutoStop\":true"))
        assertTrue(requests[0].third.contains("\"enableMonitorStream\":false"))

        val stream = (api.createLiveStream("tok", "Cup Final", YouTubeResolution.FHD_1080P, YouTubeFrameRate.FPS_60) as YouTubeApiResult.Success).data
        assertEquals("st_456", stream.id)
        assertEquals("rtmps://a.rtmps.youtube.com/live2", stream.preferredRtmpsAddress)
        assertEquals("secret-stream-key-99", stream.streamName)
        assertFalse(stream.toString().contains("secret-stream-key-99"))
        assertTrue(requests[1].third.contains("\"ingestionType\":\"rtmp\""))
        assertTrue(requests[1].third.contains("\"resolution\":\"1080p\""))
        assertTrue(requests[1].third.contains("\"frameRate\":\"60fps\""))

        val bound = (api.bindBroadcast("tok", "bc_123", "st_456") as YouTubeApiResult.Success).data
        assertEquals("ready", bound.lifeCycleStatus)

        val polled = (api.getLiveStreamStatus("tok", "st_456") as YouTubeApiResult.Success).data
        assertEquals("active", polled.streamStatus)
        assertEquals("good", polled.healthStatus)

        val live = (api.transitionBroadcast("tok", "bc_123", "live") as YouTubeApiResult.Success).data
        assertEquals("live", live.lifeCycleStatus)

        val completed = (api.transitionBroadcast("tok", "bc_123", "complete") as YouTubeApiResult.Success).data
        assertEquals("complete", completed.lifeCycleStatus)
    }

    @Test
    fun `maps 401, liveStreamingNotEnabled, quotaExceeded and network IOException cleanly`() = runTest {
        val api401 = KtorYouTubeLiveApi(
            HttpClient(
                MockEngine {
                    respond(
                        content = """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""",
                        status = HttpStatusCode.Unauthorized,
                        headers = jsonHeaders(),
                    )
                },
            ),
        )
        assertEquals(YouTubeError.TokenExpired, (api401.getMyChannels("bad") as YouTubeApiResult.Failure).error)

        val apiNotEnabled = KtorYouTubeLiveApi(
            HttpClient(
                MockEngine {
                    respond(
                        content = """{"error":{"code":403,"message":"The user is not enabled for live streaming.","errors":[{"reason":"liveStreamingNotEnabled"}]}}""",
                        status = HttpStatusCode.Forbidden,
                        headers = jsonHeaders(),
                    )
                },
            ),
        )
        assertInstanceOf(
            YouTubeError.LiveStreamingNotEnabled::class.java,
            (apiNotEnabled.createBroadcast("t", "T", "", YouTubePrivacyStatus.PRIVATE, "2026-12-18T19:00:00Z") as YouTubeApiResult.Failure).error,
        )

        val apiQuota = KtorYouTubeLiveApi(
            HttpClient(
                MockEngine {
                    respond(
                        content = """{"error":{"code":403,"message":"Quota exceeded","errors":[{"reason":"quotaExceeded"}]}}""",
                        status = HttpStatusCode.Forbidden,
                        headers = jsonHeaders(),
                    )
                },
            ),
        )
        assertEquals(
            YouTubeError.QuotaExceeded,
            (apiQuota.createLiveStream("t", "T", YouTubeResolution.HD_720P, YouTubeFrameRate.FPS_30) as YouTubeApiResult.Failure).error,
        )

        val apiNetwork = KtorYouTubeLiveApi(
            HttpClient(MockEngine { throw IOException("DNS lookup failed") }),
        )
        assertInstanceOf(
            YouTubeError.NetworkError::class.java,
            (apiNetwork.getLiveStreamStatus("t", "st") as YouTubeApiResult.Failure).error,
        )
    }
}
