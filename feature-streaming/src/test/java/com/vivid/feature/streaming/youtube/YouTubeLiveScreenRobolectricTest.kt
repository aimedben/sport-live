package com.vivid.feature.streaming.youtube

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class YouTubeLiveScreenRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `disconnected state shows connect button and disables broadcast controls`() {
        var connectClicked = false
        composeRule.setContent {
            MaterialTheme {
                YouTubeLiveScreen(
                    state = YouTubeLiveUiState(status = YouTubeLiveStatus.DISCONNECTED),
                    onBack = {},
                    onOpenCameraPreview = {},
                    onConnect = { connectClicked = true },
                    onDisconnect = {},
                    onSelectChannel = {},
                    onTitleChange = {},
                    onDescriptionChange = {},
                    onPrivacyChange = {},
                    onResolutionChange = {},
                    onFrameRateChange = {},
                    onStartLive = {},
                    onStopLive = {},
                    onDismissError = {},
                )
            }
        }

        composeRule.onNodeWithTag("yt_status_label").assertTextEquals("Disconnected")
        composeRule.onNodeWithTag("yt_connect_button").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(connectClicked)
        composeRule.onNodeWithTag("yt_start_live_button").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `connected state displays channel details, configuration controls, and enables Start LIVE`() {
        var started = false
        var selectedPrivacy: YouTubePrivacyStatus? = null
        var selectedRes: YouTubeResolution? = null
        var selectedFps: YouTubeFrameRate? = null

        composeRule.setContent {
            MaterialTheme {
                YouTubeLiveScreen(
                    state = YouTubeLiveUiState(
                        status = YouTubeLiveStatus.CONNECTED,
                        isAuthenticated = true,
                        channels = listOf(YouTubeChannelInfo("UC_FOOTBALL_123", "Matchday TV")),
                        selectedChannel = YouTubeChannelInfo("UC_FOOTBALL_123", "Matchday TV"),
                        config = YouTubeBroadcastConfig(
                            title = "FC Home vs Away",
                            description = "League match",
                        ),
                    ),
                    onBack = {},
                    onOpenCameraPreview = {},
                    onConnect = {},
                    onDisconnect = {},
                    onSelectChannel = {},
                    onTitleChange = {},
                    onDescriptionChange = {},
                    onPrivacyChange = { selectedPrivacy = it },
                    onResolutionChange = { selectedRes = it },
                    onFrameRateChange = { selectedFps = it },
                    onStartLive = { started = true },
                    onStopLive = {},
                    onDismissError = {},
                )
            }
        }

        composeRule.onNodeWithTag("yt_status_label").assertTextEquals("Connected")
        composeRule.onNodeWithTag("yt_channel_name").assertTextEquals("Matchday TV")
        composeRule.onNodeWithTag("yt_channel_id").assertTextEquals("Channel ID: UC_FOOTBALL_123")
        composeRule.onNodeWithTag("yt_privacy_PUBLIC").performScrollTo().performClick()
        composeRule.onNodeWithTag("yt_res_HD_720P").performScrollTo().performClick()
        composeRule.onNodeWithTag("yt_fps_60").performScrollTo().performClick()
        composeRule.onNodeWithTag("yt_start_live_button").performScrollTo().assertIsEnabled().performClick()

        assertEquals(YouTubePrivacyStatus.PUBLIC, selectedPrivacy)
        assertEquals(YouTubeResolution.HD_720P, selectedRes)
        assertEquals(YouTubeFrameRate.FPS_60, selectedFps)
        assertTrue(started)
    }

    @Test
    fun `live state displays watch url, Stop LIVE confirmation, and open camera preview`() {
        var stopped = false
        val session = YouTubeBroadcastSession(
            broadcastId = "bc_999",
            streamId = "st_999",
            title = "Matchday",
            privacyStatus = YouTubePrivacyStatus.PUBLIC,
            resolution = YouTubeResolution.FHD_1080P,
            frameRate = YouTubeFrameRate.FPS_60,
            rtmpsIngestionAddress = "rtmps://a.rtmps.youtube.com/live2",
            streamName = "secret-key",
        )

        composeRule.setContent {
            MaterialTheme {
                YouTubeLiveScreen(
                    state = YouTubeLiveUiState(
                        status = YouTubeLiveStatus.LIVE,
                        isAuthenticated = true,
                        channels = listOf(YouTubeChannelInfo("UC_1", "Club")),
                        selectedChannel = YouTubeChannelInfo("UC_1", "Club"),
                        activeSession = session,
                        measuredBitrateKbps = 8500,
                    ),
                    onBack = {},
                    onOpenCameraPreview = {},
                    onConnect = {},
                    onDisconnect = {},
                    onSelectChannel = {},
                    onTitleChange = {},
                    onDescriptionChange = {},
                    onPrivacyChange = {},
                    onResolutionChange = {},
                    onFrameRateChange = {},
                    onStartLive = {},
                    onStopLive = { stopped = true },
                    onDismissError = {},
                )
            }
        }

        composeRule.onNodeWithTag("yt_status_label").assertTextEquals("LIVE")
        composeRule.onNodeWithTag("yt_watch_url_text").assertTextEquals("https://youtube.com/live/bc_999")
        composeRule.onNodeWithTag("yt_copy_link_button").assertIsDisplayed()
        composeRule.onNodeWithTag("yt_open_link_button").assertIsDisplayed()
        composeRule.onNodeWithTag("yt_return_camera_button").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("yt_stop_live_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("yt_confirm_stop_button").performClick()
        assertTrue(stopped)
    }

    @Test
    fun `all 10 explicit statuses render expected labels`() {
        val expectedLabels = mapOf(
            YouTubeLiveStatus.DISCONNECTED to "Disconnected",
            YouTubeLiveStatus.AUTHENTICATING to "Authenticating",
            YouTubeLiveStatus.CONNECTED to "Connected",
            YouTubeLiveStatus.PREPARING_BROADCAST to "Preparing broadcast",
            YouTubeLiveStatus.CONNECTING_ENCODER to "Connecting encoder",
            YouTubeLiveStatus.SENDING_VIDEO to "Sending video",
            YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO to "YouTube receiving video",
            YouTubeLiveStatus.LIVE to "LIVE",
            YouTubeLiveStatus.RECONNECTING to "Reconnecting",
            YouTubeLiveStatus.ERROR to "Error",
        )
        assertEquals(YouTubeLiveStatus.entries.size, expectedLabels.size)

        composeRule.setContent {
            Column {
                YouTubeLiveStatus.entries.forEach { status ->
                    Text(
                        text = statusLabel(status),
                        modifier = Modifier.testTag("label_${status.name}"),
                    )
                }
            }
        }

        expectedLabels.forEach { (status, expectedText) ->
            composeRule.onNodeWithTag("label_${status.name}").assertTextEquals(expectedText)
        }
    }
}
