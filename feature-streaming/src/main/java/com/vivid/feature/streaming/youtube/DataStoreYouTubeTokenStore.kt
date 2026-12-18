package com.vivid.feature.streaming.youtube

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.vivid.feature.chat.twitch.TokenCipher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists the YouTube OAuth session in Preferences DataStore encrypted with
 * [TokenCipher] (Android Keystore AES-256-GCM). Access tokens never appear in
 * plaintext on disk or in application logs.
 */
@Singleton
class DataStoreYouTubeTokenStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
) : YouTubeTokenStore {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override val session: Flow<YouTubeAuthSession?> = dataStore.data
        .catch { error ->
            if (error is IOException) {
                Timber.w(error, "Could not read YouTube session store; emitting empty session")
                emit(emptyPreferences())
            } else {
                throw error
            }
        }
        .map { prefs -> decodeSession(prefs[SESSION_KEY]) }

    override suspend fun read(): YouTubeAuthSession? = session.first()

    override suspend fun save(session: YouTubeAuthSession) {
        val serialized = json.encodeToString(YouTubeAuthSession.serializer(), session)
        val encrypted = cipher.encrypt(serialized)
        dataStore.edit { prefs ->
            prefs[SESSION_KEY] = encrypted
        }
    }

    override suspend fun updateToken(accessToken: String, expiresAtEpochMs: Long) {
        val existing = read() ?: return
        save(existing.copy(accessToken = accessToken, expiresAtEpochMs = expiresAtEpochMs))
    }

    override suspend fun selectChannel(channelId: String) {
        val existing = read() ?: return
        if (existing.channels.none { it.id == channelId }) return
        save(existing.copy(selectedChannelId = channelId))
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(SESSION_KEY)
        }
    }

    private fun decodeSession(encrypted: String?): YouTubeAuthSession? {
        if (encrypted.isNullOrBlank()) return null
        return try {
            val decrypted = cipher.decrypt(encrypted)
            json.decodeFromString(YouTubeAuthSession.serializer(), decrypted)
                .takeIf { it.accessToken.isNotBlank() && it.channels.isNotEmpty() }
        } catch (error: Exception) {
            Timber.w("Stored YouTube OAuth session could not be decrypted; treating as signed out (%s)", error.javaClass.simpleName)
            null
        }
    }

    companion object {
        private val SESSION_KEY = stringPreferencesKey("youtube_oauth_session_enc")
    }
}
