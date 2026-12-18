package com.vivid.feature.streaming.youtube

import android.content.Intent
import android.content.IntentSender
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.vivid.feature.chat.twitch.AesGcmTokenCipher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import javax.crypto.KeyGenerator

class YouTubeAuthManagerTest {

    @TempDir
    lateinit var tempDir: File

    private class InMemoryTokenStore : YouTubeTokenStore {
        private val flow = MutableStateFlow<YouTubeAuthSession?>(null)
        override val session: Flow<YouTubeAuthSession?> = flow
        override suspend fun read(): YouTubeAuthSession? = flow.value
        override suspend fun save(session: YouTubeAuthSession) {
            flow.value = session
        }

        override suspend fun updateToken(accessToken: String, expiresAtEpochMs: Long) {
            flow.value = flow.value?.copy(accessToken = accessToken, expiresAtEpochMs = expiresAtEpochMs)
        }

        override suspend fun selectChannel(channelId: String) {
            val current = flow.value ?: return
            if (current.channels.any { it.id == channelId }) {
                flow.value = current.copy(selectedChannelId = channelId)
            }
        }

        override suspend fun clear() {
            flow.value = null
        }
    }

    @Test
    fun `connect loads channels, allows selecting channel, and disconnect revokes and clears store`() = runTest {
        val channels = listOf(
            YouTubeChannelInfo(id = "UC_MAIN", title = "Matchday Main", thumbnailUrl = "https://example.com/a.jpg"),
            YouTubeChannelInfo(id = "UC_ACADEMY", title = "Academy U19"),
        )
        val authClient = mockk<YouTubeAuthClient>(relaxed = true) {
            coEvery { authorize() } returns YouTubeAuthOutcome.Authorized("tok-1", expiresAtEpochMs = 999_999_999L)
        }
        val api = mockk<YouTubeLiveApi> {
            coEvery { getMyChannels("tok-1") } returns YouTubeApiResult.Success(channels)
        }
        val store = InMemoryTokenStore()
        val manager = YouTubeAuthManager(authClient, store, api).apply { timeSourceMs = { 1_000L } }

        manager.connect()
        assertTrue(manager.state.value.isConnected)
        assertEquals("UC_MAIN", manager.state.value.session?.selectedChannel?.id)

        manager.selectChannel("UC_ACADEMY")
        assertEquals("UC_ACADEMY", manager.state.value.session?.selectedChannel?.id)
        assertEquals("UC_ACADEMY", store.read()?.selectedChannelId)

        manager.disconnect()
        assertFalse(manager.state.value.isConnected)
        assertNull(store.read())
        coVerify { authClient.revokeAccess("tok-1") }
    }

    @Test
    fun `consent resolution flow completes authorization and loads channel`() = runTest {
        val sender = mockk<IntentSender>(relaxed = true)
        val authClient = mockk<YouTubeAuthClient>(relaxed = true) {
            coEvery { authorize() } returns YouTubeAuthOutcome.NeedsUserConsent(sender)
            coEvery { handleConsentResult(any()) } returns YouTubeAuthOutcome.Authorized("tok-consent", 999_999L)
        }
        val api = mockk<YouTubeLiveApi> {
            coEvery { getMyChannels("tok-consent") } returns YouTubeApiResult.Success(
                listOf(YouTubeChannelInfo(id = "UC_CONSENT", title = "Sports Club")),
            )
        }
        val store = InMemoryTokenStore()
        val manager = YouTubeAuthManager(authClient, store, api).apply { timeSourceMs = { 1_000L } }

        manager.connect()
        assertEquals(sender, manager.state.value.pendingConsentIntent)
        assertFalse(manager.state.value.isConnected)

        manager.onConsentResult(resultOk = true, data = Intent())
        assertTrue(manager.state.value.isConnected)
        assertEquals("UC_CONSENT", manager.state.value.session?.selectedChannel?.id)
        assertNull(manager.state.value.pendingConsentIntent)
    }

    @Test
    fun `empty channel list produces NoYouTubeChannel error`() = runTest {
        val authClient = mockk<YouTubeAuthClient>(relaxed = true) {
            coEvery { authorize() } returns YouTubeAuthOutcome.Authorized("tok-empty", 999_999L)
        }
        val api = mockk<YouTubeLiveApi> {
            coEvery { getMyChannels("tok-empty") } returns YouTubeApiResult.Success(emptyList())
        }
        val manager = YouTubeAuthManager(authClient, InMemoryTokenStore(), api)

        manager.connect()
        assertFalse(manager.state.value.isConnected)
        assertEquals(YouTubeError.NoYouTubeChannel, manager.state.value.error)
    }

    @Test
    fun `withValidToken refreshes expired token and retries once after HTTP 401`() = runTest {
        val store = InMemoryTokenStore().apply {
            save(
                YouTubeAuthSession(
                    accessToken = "stale-tok",
                    expiresAtEpochMs = 500L, // expired relative to timeSourceMs=10_000
                    channels = listOf(YouTubeChannelInfo("UC_1", "Club TV")),
                ),
            )
        }
        val authClient = mockk<YouTubeAuthClient>(relaxed = true) {
            coEvery { authorize() } returnsMany listOf(
                YouTubeAuthOutcome.Authorized("refreshed-tok-1", 500_000L),
                YouTubeAuthOutcome.Authorized("refreshed-tok-2", 900_000L),
            )
        }
        val api = mockk<YouTubeLiveApi>()
        val manager = YouTubeAuthManager(authClient, store, api).apply { timeSourceMs = { 10_000L } }
        manager.restoreSession()

        val usedTokens = mutableListOf<String>()
        val res = manager.withValidToken { token ->
            usedTokens.add(token)
            if (token == "refreshed-tok-1") {
                YouTubeApiResult.Failure(YouTubeError.TokenExpired)
            } else {
                YouTubeApiResult.Success("ok-after-retry")
            }
        }

        assertEquals(listOf("refreshed-tok-1", "refreshed-tok-2"), usedTokens)
        assertEquals(YouTubeApiResult.Success("ok-after-retry"), res)
        assertEquals("refreshed-tok-2", store.read()?.accessToken)
        coVerify(exactly = 1) { authClient.clearCachedToken("refreshed-tok-1") }
    }

    @Test
    fun `DataStoreYouTubeTokenStore encrypts stored token with AES-GCM cipher`() = runTest {
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val cipher = AesGcmTokenCipher(keyGen.generateKey())
        val dsFile = File(tempDir, "yt_auth_test.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = backgroundScope) { dsFile }
        val tokenStore = DataStoreYouTubeTokenStore(dataStore, cipher)

        val secretToken = "ya29.super_secret_access_token_xyz"
        tokenStore.save(
            YouTubeAuthSession(
                accessToken = secretToken,
                expiresAtEpochMs = 123_456_789L,
                channels = listOf(YouTubeChannelInfo("UC_99", "Encrypted FC")),
            ),
        )

        val rawPrefs = dataStore.data.first()
        val storedString = rawPrefs.asMap().values.joinToString()
        assertFalse(storedString.contains(secretToken))
        assertFalse(tokenStore.read().toString().contains(secretToken))

        val loaded = tokenStore.read()
        assertEquals(secretToken, loaded?.accessToken)
        assertEquals("UC_99", loaded?.selectedChannel?.id)

        tokenStore.clear()
        assertNull(tokenStore.read())
    }
}
