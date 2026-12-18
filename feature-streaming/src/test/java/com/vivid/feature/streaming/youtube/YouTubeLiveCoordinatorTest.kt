package com.vivid.feature.streaming.youtube

import com.vivid.core.data.AppSettings
import com.vivid.core.data.EncoderCapabilities
import com.vivid.core.data.SettingsRepository
import com.vivid.feature.streaming.StreamTargetState
import com.vivid.feature.streaming.StreamTargetStatus
import com.vivid.feature.streaming.StreamingEngine
import com.vivid.feature.streaming.StreamingServiceLauncher
import com.vivid.feature.streaming.StreamingState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class YouTubeLiveCoordinatorTest {

    private class FakeTokenStore(
        initial: YouTubeAuthSession? = YouTubeAuthSession(
            accessToken = "valid-yt-token",
            expiresAtEpochMs = 999_999_999L,
            channels = listOf(YouTubeChannelInfo("UC_CLUB", "Sports Club TV")),
        ),
    ) : YouTubeTokenStore {
        private val flow = MutableStateFlow(initial)
        override val session = flow
        override suspend fun read() = flow.value
        override suspend fun save(session: YouTubeAuthSession) { flow.value = session }
        override suspend fun updateToken(accessToken: String, expiresAtEpochMs: Long) {
            flow.value = flow.value?.copy(accessToken = accessToken, expiresAtEpochMs = expiresAtEpochMs)
        }
        override suspend fun selectChannel(channelId: String) {
            flow.value = flow.value?.copy(selectedChannelId = channelId)
        }
        override suspend fun clear() { flow.value = null }
    }

    private fun setupHarness(
        api: YouTubeLiveApi,
        streamingStateFlow: MutableStateFlow<StreamingState> = MutableStateFlow(StreamingState.Idle),
        targetStatesFlow: MutableStateFlow<List<StreamTargetState>> = MutableStateFlow(emptyList()),
        scope: CoroutineScope,
    ): Triple<YouTubeLiveCoordinator, StreamingEngine, StreamingServiceLauncher> {
        val tokenStore = FakeTokenStore()
        val authClient = mockk<YouTubeAuthClient>(relaxed = true)
        val authManager = YouTubeAuthManager(authClient, tokenStore, api).apply { timeSourceMs = { 1_000L } }
        val engine = mockk<StreamingEngine>(relaxed = true) {
            every { streamingState } returns streamingStateFlow
            every { targetStates } returns targetStatesFlow
        }
        val launcher = mockk<StreamingServiceLauncher>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository> {
            every { appSettingsFlow } returns MutableStateFlow(AppSettings())
        }
        val caps = object : EncoderCapabilities {
            override fun supports(mime: String, width: Int, height: Int, fps: Int) = true
        }
        val coordinator = YouTubeLiveCoordinator(
            authManager = authManager,
            api = api,
            engine = engine,
            launcher = launcher,
            settingsRepository = settingsRepo,
            encoderCapabilities = caps,
            scope = scope,
        ).apply {
            pollIntervalMs = 10L
            initialBackoffMs = 5L
            delayFn = { }
            nowIsoUtc = { "2026-12-18T19:00:00Z" }
        }
        return Triple(coordinator, engine, launcher)
    }

    @Test
    fun `full broadcast lifecycle waits for active streamStatus before transitioning to LIVE and completes on stop`() = runTest {
        val childScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val streamingFlow = MutableStateFlow<StreamingState>(StreamingState.Idle)
        val targetsFlow = MutableStateFlow<List<StreamTargetState>>(emptyList())

        var pollCount = 0
        val api = mockk<YouTubeLiveApi>(relaxed = true) {
            coEvery { createBroadcast("valid-yt-token", "Derby Day", "Live match", YouTubePrivacyStatus.PUBLIC, "2026-12-18T19:00:00Z") } returns
                YouTubeApiResult.Success(YouTubeBroadcastResult("bc_live_1", "Derby Day", "public", "created"))
            coEvery { createLiveStream("valid-yt-token", "Derby Day", YouTubeResolution.FHD_1080P, YouTubeFrameRate.FPS_60) } returns
                YouTubeApiResult.Success(
                    YouTubeLiveStreamResult(
                        id = "st_live_1",
                        rtmpsIngestionAddress = "rtmps://a.rtmps.youtube.com/live2",
                        ingestionAddress = "rtmp://a.rtmp.youtube.com/live2",
                        streamName = "stream-secret-xyz",
                        streamStatus = "ready",
                    ),
                )
            coEvery { bindBroadcast("valid-yt-token", "bc_live_1", "st_live_1") } returns
                YouTubeApiResult.Success(YouTubeBroadcastResult("bc_live_1", "Derby Day", "public", "ready"))
            coEvery { getLiveStreamStatus("valid-yt-token", "st_live_1") } answers {
                pollCount++
                val status = if (pollCount < 2) "ready" else "active"
                YouTubeApiResult.Success(YouTubeLiveStreamStatusResult("st_live_1", status, "good"))
            }
            coEvery { transitionBroadcast("valid-yt-token", "bc_live_1", "live") } returns
                YouTubeApiResult.Success(YouTubeBroadcastResult("bc_live_1", "Derby Day", "public", "live"))
            coEvery { transitionBroadcast("valid-yt-token", "bc_live_1", "complete") } returns
                YouTubeApiResult.Success(YouTubeBroadcastResult("bc_live_1", "Derby Day", "public", "complete"))
        }

        val (coordinator, engine, launcher) = setupHarness(api, streamingFlow, targetsFlow, childScope)
        advanceUntilIdle()

        assertEquals(YouTubeLiveStatus.CONNECTED, coordinator.uiState.value.status)

        coordinator.updateTitle("Derby Day")
        coordinator.updateDescription("Live match")
        coordinator.updatePrivacy(YouTubePrivacyStatus.PUBLIC)
        coordinator.updateResolution(YouTubeResolution.FHD_1080P)
        coordinator.updateFrameRate(YouTubeFrameRate.FPS_60)

        assertTrue(coordinator.startLiveInternal())
        assertEquals(YouTubeLiveStatus.CONNECTING_ENCODER, coordinator.uiState.value.status)
        assertEquals("https://youtube.com/live/bc_live_1", coordinator.uiState.value.activeSession?.watchUrl)

        verify { engine.configureStreamVideo(match { it.videoFps == 60 }) }
        verify { engine.configureEncoder(match { it.fps == 60 }, any()) }
        verify { launcher.startStreaming(listOf("rtmps://a.rtmps.youtube.com/live2/stream-secret-xyz")) }

        // Duplicate start while active must be rejected
        assertFalse(coordinator.startLiveInternal())
        coVerify(exactly = 1) { api.createBroadcast(any(), any(), any(), any(), any()) }

        // RootEncoder prepares and starts streaming -> SENDING_VIDEO, then polls -> LIVE
        streamingFlow.value = StreamingState.Preparing
        advanceUntilIdle()
        streamingFlow.value = StreamingState.Streaming
        targetsFlow.value = listOf(StreamTargetState("rtmps://...", StreamTargetStatus.STREAMING, bitrateKbps = 6400))
        advanceUntilIdle()

        assertEquals(YouTubeLiveStatus.LIVE, coordinator.uiState.value.status)
        assertEquals("good", coordinator.uiState.value.activeSession?.healthStatus)
        coVerify(exactly = 1) { api.transitionBroadcast("valid-yt-token", "bc_live_1", "live") }

        // Stop LIVE completes broadcast and stops encoder
        coordinator.stopLiveInternal()
        verify { launcher.stopStreaming() }
        coVerify(exactly = 1) { api.transitionBroadcast("valid-yt-token", "bc_live_1", "complete") }
        assertEquals(YouTubeLiveStatus.CONNECTED, coordinator.uiState.value.status)
        assertNull(coordinator.uiState.value.activeSession)

        childScope.cancel()
    }

    @Test
    fun `reconnects with bounded backoff reusing active broadcast without creating duplicate broadcasts`() = runTest {
        val childScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val streamingFlow = MutableStateFlow<StreamingState>(StreamingState.Idle)
        val targetsFlow = MutableStateFlow<List<StreamTargetState>>(emptyList())

        val api = mockk<YouTubeLiveApi>(relaxed = true) {
            coEvery { createBroadcast(any(), any(), any(), any(), any()) } returns
                YouTubeApiResult.Success(YouTubeBroadcastResult("bc_reuse", "Match", "unlisted", "created"))
            coEvery { createLiveStream(any(), any(), any(), any()) } returns
                YouTubeApiResult.Success(
                    YouTubeLiveStreamResult("st_reuse", "rtmps://a.rtmps.youtube.com/live2", null, "reuse-key", "ready"),
                )
            coEvery { bindBroadcast(any(), "bc_reuse", "st_reuse") } returns
                YouTubeApiResult.Success(YouTubeBroadcastResult("bc_reuse", "Match", "unlisted", "ready"))
            coEvery { getLiveStreamStatus(any(), "st_reuse") } returns
                YouTubeApiResult.Success(YouTubeLiveStreamStatusResult("st_reuse", "active", "good"))
            coEvery { transitionBroadcast(any(), "bc_reuse", "live") } returns
                YouTubeApiResult.Success(YouTubeBroadcastResult("bc_reuse", "Match", "unlisted", "live"))
        }

        val (coordinator, _, launcher) = setupHarness(api, streamingFlow, targetsFlow, childScope)
        val observedDelays = mutableListOf<Long>()
        coordinator.maxReconnectAttempts = 3
        coordinator.initialBackoffMs = 100L
        coordinator.delayFn = { ms ->
            observedDelays.add(ms)
            if (observedDelays.size == 2) {
                // Simulate recovery on 2nd reconnect attempt right after launcher.startStreaming
                streamingFlow.value = StreamingState.Streaming
            }
        }
        advanceUntilIdle()

        coordinator.updateTitle("Match")
        assertTrue(coordinator.startLiveInternal())

        // Simulate initial stream reaching LIVE
        streamingFlow.value = StreamingState.Streaming
        advanceUntilIdle()
        assertEquals(YouTubeLiveStatus.LIVE, coordinator.uiState.value.status)

        // Simulate unexpected RTMP network drop
        streamingFlow.value = StreamingState.Failed("Connection reset")
        advanceUntilIdle()

        // Should have backed off exponentially (100ms, 200ms), re-invoked startStreaming with same key, and NOT created a 2nd broadcast
        assertTrue(observedDelays.containsAll(listOf(100L, 200L)))
        assertEquals(YouTubeLiveStatus.LIVE, coordinator.uiState.value.status)
        coVerify(exactly = 1) { api.createBroadcast(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { api.createLiveStream(any(), any(), any(), any()) }
        verify(atLeast = 2) { launcher.startStreaming(listOf("rtmps://a.rtmps.youtube.com/live2/reuse-key")) }

        childScope.cancel()
    }

    @Test
    fun `missing title fails cleanly without calling broadcast creation API`() = runTest {
        val childScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val api = mockk<YouTubeLiveApi>(relaxed = true)
        val (coordinator, _, launcher) = setupHarness(api, scope = childScope)
        advanceUntilIdle()

        coordinator.updateTitle("   ")
        assertFalse(coordinator.startLiveInternal())
        assertEquals(YouTubeLiveStatus.ERROR, coordinator.uiState.value.status)
        assertEquals(YouTubeError.MissingBroadcastTitle, coordinator.uiState.value.error)
        coVerify(exactly = 0) { api.createBroadcast(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { launcher.startStreaming(any()) }

        childScope.cancel()
    }
}
