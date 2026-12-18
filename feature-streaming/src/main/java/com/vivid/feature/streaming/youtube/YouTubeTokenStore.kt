package com.vivid.feature.streaming.youtube

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
data class YouTubeAuthSession(
    val accessToken: String,
    val expiresAtEpochMs: Long,
    val channels: List<YouTubeChannelInfo>,
    val selectedChannelId: String? = channels.firstOrNull()?.id,
) {
    val selectedChannel: YouTubeChannelInfo?
        get() = channels.firstOrNull { it.id == selectedChannelId } ?: channels.firstOrNull()

    fun isExpired(nowMs: Long, marginMs: Long = 60_000L): Boolean =
        accessToken.isBlank() || (expiresAtEpochMs > 0L && nowMs >= expiresAtEpochMs - marginMs)

    /** Redact access token from any stringification or crash diagnostics. */
    override fun toString(): String =
        "YouTubeAuthSession(expiresAt=$expiresAtEpochMs, channels=${channels.size}, selectedChannelId=$selectedChannelId)"
}

interface YouTubeTokenStore {
    val session: Flow<YouTubeAuthSession?>
    suspend fun read(): YouTubeAuthSession?
    suspend fun save(session: YouTubeAuthSession)
    suspend fun updateToken(accessToken: String, expiresAtEpochMs: Long)
    suspend fun selectChannel(channelId: String)
    suspend fun clear()
}
