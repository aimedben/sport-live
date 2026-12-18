package com.vivid.feature.streaming.destinations

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.vivid.feature.chat.twitch.TokenCipher
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

data class FacebookAppConfig(
    val appId: String = "",
)

@Singleton
class FacebookOAuthCallbackBus @Inject constructor() {
    private val _callbacks = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val callbacks: SharedFlow<String> = _callbacks.asSharedFlow()

    fun dispatchUri(uri: String) {
        if (uri.startsWith(FacebookOAuthHelper.REDIRECT_URI)) {
            _callbacks.tryEmit(uri)
        }
    }
}

@Serializable
data class FacebookPageInfo(
    val id: String,
    val name: String,
    val accessToken: String = "",
    val category: String? = null,
    val pictureUrl: String? = null,
) {
    override fun toString(): String = "FacebookPageInfo(id=$id, name=$name, category=$category)"
}

@Serializable
data class FacebookAuthSession(
    val userId: String,
    val userName: String,
    val userAccessToken: String,
    val avatarUrl: String? = null,
    val pages: List<FacebookPageInfo> = emptyList(),
    val selectedTargetId: String? = null,
) {
    override fun toString(): String =
        "FacebookAuthSession(userId=$userId, userName=$userName, pages=${pages.size}, selectedTargetId=$selectedTargetId)"
}

data class FacebookLiveVideoCreateResult(
    val id: String,
    val streamUrl: String,
    val secureStreamUrl: String?,
    val permalinkUrl: String?,
    val status: String?,
) {
    override fun toString(): String =
        "FacebookLiveVideoCreateResult(id=$id, status=$status, permalinkUrl=$permalinkUrl)"
}

data class FacebookLiveVideoStatus(
    val id: String,
    val status: String?,
    val liveViews: Int?,
    val permalinkUrl: String?,
)

sealed interface FacebookApiResult<out T> {
    data class Success<T>(val data: T) : FacebookApiResult<T>
    data class Failure(val message: String, val authExpired: Boolean = false) : FacebookApiResult<Nothing>
}

interface FacebookLiveApi {
    suspend fun getMe(accessToken: String): FacebookApiResult<Pair<String, String>>
    suspend fun getPages(accessToken: String): FacebookApiResult<List<FacebookPageInfo>>
    suspend fun createLiveVideo(
        targetId: String,
        targetAccessToken: String,
        title: String,
        description: String,
        privacyValue: String,
    ): FacebookApiResult<FacebookLiveVideoCreateResult>

    suspend fun getLiveVideoStatus(
        liveVideoId: String,
        accessToken: String,
    ): FacebookApiResult<FacebookLiveVideoStatus>

    suspend fun endLiveVideo(
        liveVideoId: String,
        accessToken: String,
    ): FacebookApiResult<Unit>
}

@Singleton
class KtorFacebookLiveApi @Inject constructor(
    private val httpClient: HttpClient,
) : FacebookLiveApi {

    private val json = Json { ignoreUnknownKeys = true }
    internal var baseUrl: String = DEFAULT_GRAPH_BASE_URL

    override suspend fun getMe(accessToken: String): FacebookApiResult<Pair<String, String>> =
        execute<FbMeDto> {
            httpClient.get("$baseUrl/me") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("fields", "id,name")
            }
        }.let { res ->
            when (res) {
                is FacebookApiResult.Success -> {
                    val id = res.data.id.takeIf { it.isNotBlank() }
                        ?: return FacebookApiResult.Failure("Facebook did not return a user ID.")
                    FacebookApiResult.Success(id to res.data.name.ifBlank { id })
                }
                is FacebookApiResult.Failure -> res
            }
        }

    override suspend fun getPages(accessToken: String): FacebookApiResult<List<FacebookPageInfo>> =
        execute<FbPagesResponseDto> {
            httpClient.get("$baseUrl/me/accounts") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("fields", "id,name,category,access_token,picture{url}")
            }
        }.let { res ->
            when (res) {
                is FacebookApiResult.Success -> FacebookApiResult.Success(
                    res.data.data.mapNotNull { p ->
                        val id = p.id.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val token = p.accessToken.takeIf { it.isNotBlank() } ?: accessToken
                        FacebookPageInfo(
                            id = id,
                            name = p.name.ifBlank { id },
                            accessToken = token,
                            category = p.category,
                            pictureUrl = p.picture?.data?.url,
                        )
                    },
                )
                is FacebookApiResult.Failure -> res
            }
        }

    override suspend fun createLiveVideo(
        targetId: String,
        targetAccessToken: String,
        title: String,
        description: String,
        privacyValue: String,
    ): FacebookApiResult<FacebookLiveVideoCreateResult> =
        execute<FbLiveVideoCreateDto> {
            httpClient.submitForm(
                url = "$baseUrl/$targetId/live_videos",
                formParameters = Parameters.build {
                    append("status", "LIVE_NOW")
                    append("title", title)
                    if (description.isNotBlank()) append("description", description)
                    append("privacy", "{\"value\":\"$privacyValue\"}")
                },
            ) {
                header(HttpHeaders.Authorization, "Bearer $targetAccessToken")
            }
        }.let { res ->
            when (res) {
                is FacebookApiResult.Success -> {
                    val dto = res.data
                    val ingest = dto.secureStreamUrl?.takeIf { it.isNotBlank() } ?: dto.streamUrl.orEmpty()
                    if (dto.id.isBlank() || ingest.isBlank()) {
                        FacebookApiResult.Failure("Facebook did not return an RTMPS ingest URL.")
                    } else {
                        FacebookApiResult.Success(
                            FacebookLiveVideoCreateResult(
                                id = dto.id,
                                streamUrl = dto.streamUrl.orEmpty(),
                                secureStreamUrl = dto.secureStreamUrl,
                                permalinkUrl = dto.permalinkUrl?.let { raw ->
                                    if (raw.startsWith("http")) raw else "https://www.facebook.com$raw"
                                },
                                status = dto.status,
                            ),
                        )
                    }
                }
                is FacebookApiResult.Failure -> res
            }
        }

    override suspend fun getLiveVideoStatus(
        liveVideoId: String,
        accessToken: String,
    ): FacebookApiResult<FacebookLiveVideoStatus> =
        execute<FbLiveStatusDto> {
            httpClient.get("$baseUrl/$liveVideoId") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("fields", "id,status,live_views,permalink_url")
            }
        }.let { res ->
            when (res) {
                is FacebookApiResult.Success -> FacebookApiResult.Success(
                    FacebookLiveVideoStatus(
                        id = res.data.id,
                        status = res.data.status,
                        liveViews = res.data.liveViews,
                        permalinkUrl = res.data.permalinkUrl?.let { raw ->
                            if (raw.startsWith("http")) raw else "https://www.facebook.com$raw"
                        },
                    ),
                )
                is FacebookApiResult.Failure -> res
            }
        }

    override suspend fun endLiveVideo(
        liveVideoId: String,
        accessToken: String,
    ): FacebookApiResult<Unit> =
        execute<FbEndResponseDto> {
            httpClient.post("$baseUrl/$liveVideoId") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                parameter("end_live_video", "true")
            }
        }.let { res ->
            when (res) {
                is FacebookApiResult.Success -> FacebookApiResult.Success(Unit)
                is FacebookApiResult.Failure -> res
            }
        }

    private suspend inline fun <reified T> execute(crossinline block: suspend () -> HttpResponse): FacebookApiResult<T> {
        val response = try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            Timber.w(io, "Facebook API network error")
            return FacebookApiResult.Failure(io.message ?: "Network error connecting to Facebook.")
        } catch (t: Throwable) {
            Timber.w(t, "Facebook API request failed")
            return FacebookApiResult.Failure(t.message ?: "Facebook request failed.")
        }

        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val err = runCatching { json.decodeFromString<FbErrorEnvelope>(body).error }.getOrNull()
            val code = err?.code
            val authExpired = response.status.value == 401 || code == 190 || code == 102
            return FacebookApiResult.Failure(
                message = err?.message ?: "Facebook API error (${response.status.value}).",
                authExpired = authExpired,
            )
        }
        return try {
            FacebookApiResult.Success(json.decodeFromString<T>(body))
        } catch (_: Exception) {
            FacebookApiResult.Failure("Unexpected response from Facebook Graph API.")
        }
    }

    @Serializable
    private data class FbMeDto(val id: String = "", val name: String = "")

    @Serializable
    private data class FbPagesResponseDto(val data: List<FbPageDto> = emptyList())

    @Serializable
    private data class FbPageDto(
        val id: String = "",
        val name: String = "",
        val category: String? = null,
        @SerialName("access_token") val accessToken: String = "",
        val picture: FbPictureWrapper? = null,
    )

    @Serializable
    private data class FbPictureWrapper(val data: FbPictureData? = null)

    @Serializable
    private data class FbPictureData(val url: String? = null)

    @Serializable
    private data class FbLiveVideoCreateDto(
        val id: String = "",
        @SerialName("stream_url") val streamUrl: String? = null,
        @SerialName("secure_stream_url") val secureStreamUrl: String? = null,
        @SerialName("permalink_url") val permalinkUrl: String? = null,
        val status: String? = null,
    )

    @Serializable
    private data class FbLiveStatusDto(
        val id: String = "",
        val status: String? = null,
        @SerialName("live_views") val liveViews: Int? = null,
        @SerialName("permalink_url") val permalinkUrl: String? = null,
    )

    @Serializable
    private data class FbEndResponseDto(val id: String = "")

    @Serializable
    private data class FbErrorEnvelope(val error: FbErrorDetail? = null)

    @Serializable
    private data class FbErrorDetail(val message: String? = null, val code: Int? = null)

    companion object {
        const val DEFAULT_GRAPH_BASE_URL = "https://graph.facebook.com/v21.0"
    }
}

data class FacebookOAuthRequest(val url: String, val state: String)
data class FacebookOAuthCallback(val accessToken: String?, val code: String?, val state: String?, val error: String?)

object FacebookOAuthHelper {
    const val REDIRECT_URI = "vivid://oauth/facebook"
    private const val AUTH_ENDPOINT = "https://www.facebook.com/v21.0/dialog/oauth"
    private const val BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun buildAuthorizationRequest(appId: String, random: SecureRandom = SecureRandom()): FacebookOAuthRequest {
        require(appId.isNotBlank()) { "Facebook App ID required" }
        val state = ByteArray(24).also(random::nextBytes).let(::encodeUrl)
        val scopes = listOf("public_profile", "pages_show_list", "pages_read_engagement", "publish_video")
        val params = linkedMapOf(
            "client_id" to appId.trim(),
            "redirect_uri" to REDIRECT_URI,
            "state" to state,
            "response_type" to "token",
            "scope" to scopes.joinToString(","),
        )
        val query = params.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        return FacebookOAuthRequest("$AUTH_ENDPOINT?$query", state)
    }

    fun parseCallback(uri: String): FacebookOAuthCallback {
        val parsed = URI(uri)
        require(parsed.scheme == "vivid" && parsed.host == "oauth" && parsed.path == "/facebook") {
            "Unexpected Facebook OAuth redirect"
        }
        val params = mutableMapOf<String, String>()
        listOfNotNull(parsed.rawQuery, parsed.rawFragment).forEach { part ->
            part.split('&').filter { it.isNotBlank() }.forEach { pair ->
                val kv = pair.split('=', limit = 2)
                if (kv.size == 2) params[dec(kv[0])] = dec(kv[1])
            }
        }
        return FacebookOAuthCallback(
            accessToken = params["access_token"],
            code = params["code"],
            state = params["state"],
            error = params["error_description"] ?: params["error_message"] ?: params["error"],
        )
    }

    fun validateToken(callback: FacebookOAuthCallback, expectedState: String): String {
        if (!callback.error.isNullOrBlank()) throw IllegalArgumentException(callback.error)
        val stateBytes = (callback.state ?: "").toByteArray(StandardCharsets.UTF_8)
        val expectedBytes = expectedState.toByteArray(StandardCharsets.UTF_8)
        if (callback.state.isNullOrBlank() || !MessageDigest.isEqual(stateBytes, expectedBytes)) {
            throw IllegalArgumentException("Invalid OAuth state")
        }
        return callback.accessToken?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Facebook did not return an access token.")
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
    private fun dec(v: String) = URLDecoder.decode(v, "UTF-8")
    private fun encodeUrl(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var value = 0
        var bits = -6
        for (b in bytes) {
            value = (value shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 0) {
                out.append(BASE64[(value shr bits) and 0x3f])
                bits -= 6
            }
        }
        if (bits > -6) out.append(BASE64[((value shl 8) shr (bits + 8)) and 0x3f])
        return out.toString()
    }
}

interface FacebookSessionStore {
    val session: Flow<FacebookAuthSession?>
    suspend fun save(session: FacebookAuthSession)
    suspend fun clear()
}

@Singleton
class DataStoreFacebookSessionStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
) : FacebookSessionStore {
    private val json = Json { ignoreUnknownKeys = true }

    override val session: Flow<FacebookAuthSession?> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
            val raw = prefs[FB_SESSION_KEY] ?: return@map null
            runCatching {
                json.decodeFromString(FacebookAuthSession.serializer(), cipher.decrypt(raw))
            }.getOrNull()
        }

    override suspend fun save(session: FacebookAuthSession) {
        val enc = cipher.encrypt(json.encodeToString(FacebookAuthSession.serializer(), session))
        dataStore.edit { it[FB_SESSION_KEY] = enc }
    }

    override suspend fun clear() {
        dataStore.edit { it.remove(FB_SESSION_KEY) }
    }

    companion object {
        private val FB_SESSION_KEY = stringPreferencesKey("facebook_oauth_session_enc")
    }
}
