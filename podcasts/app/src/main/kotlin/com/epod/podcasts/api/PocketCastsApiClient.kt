package com.epod.podcasts.api

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

interface PocketCastsApi {
    suspend fun login(email: String, password: String): AuthSession
    suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult
    suspend fun updateEpisodeProgress(request: EpisodeSyncRequest)
    suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto>
    suspend fun fetchPodcastMetadata(podcastUuid: String, episodeUuid: String? = null): PodcastCacheInfoDto?
    suspend fun fetchPodcastShowNotes(podcastUuid: String): ShowNotesResponse?
    suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto>
    suspend fun fetchRawBytes(url: String): ByteArray
    fun podcastArtworkUrl(podcastUuid: String, size: Int = 480): String
}

class PocketCastsApiClient(
    private val authStore: AuthStore,
    baseHttpClient: OkHttpClient = defaultBaseHttpClient(),
    private val apiBaseUrl: String = PocketCastsConstants.DEFAULT_API_BASE_URL,
    private val cacheBaseUrl: String = PocketCastsConstants.DEFAULT_CACHE_BASE_URL,
    private val staticBaseUrl: String = PocketCastsConstants.DEFAULT_STATIC_BASE_URL,
    val json: Json = defaultJson(),
) : PocketCastsApi, TokenRefresher {

    private val unauthenticatedClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val authenticatedClient: OkHttpClient = unauthenticatedClient.newBuilder()
        .addInterceptor(BearerAuthInterceptor(authStore))
        .authenticator(TokenRefreshAuthenticator(authStore, this))
        .build()

    override suspend fun login(email: String, password: String): AuthSession = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(
            LoginPocketCastsRequest(
                email = email.trim(),
                password = password,
                scope = PocketCastsConstants.SCOPE_MOBILE,
            ),
        )
        val request = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/user/login_pocket_casts")
            .header(BearerAuthInterceptor.HEADER_SKIP_AUTH, "true")
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        unauthenticatedClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw parseApiError(response.code, bodyStr)
            }
            val tokenResponse = json.decodeFromString<LoginTokenResponse>(bodyStr)
            val session = AuthSession(
                accessToken = tokenResponse.accessToken,
                refreshToken = tokenResponse.refreshToken,
                email = tokenResponse.email.ifBlank { email.trim() },
                uuid = tokenResponse.uuid,
            )
            authStore.saveSession(session)
            session
        }
    }

    override fun refreshTokensBlocking(refreshToken: String): LoginTokenResponse {
        val payload = json.encodeToString(
            LoginTokenRequest(
                grantType = "refresh_token",
                refreshToken = refreshToken,
            ),
        )
        val request = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/user/token")
            .header(BearerAuthInterceptor.HEADER_SKIP_AUTH, "true")
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        unauthenticatedClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw parseApiError(response.code, bodyStr)
            }
            return json.decodeFromString<LoginTokenResponse>(bodyStr)
        }
    }

    override suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(request)
        val httpRequest = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/up_next/sync")
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        authenticatedClient.newCall(httpRequest).execute().use { response ->
            if (response.code == 304) {
                return@use UpNextSyncResult.NotModified
            }
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw parseApiError(response.code, bodyStr)
            }
            val parsed = if (bodyStr.isBlank()) {
                UpNextSyncResponse()
            } else {
                json.decodeFromString<UpNextSyncResponse>(bodyStr)
            }
            UpNextSyncResult.Success(parsed)
        }
    }

    override suspend fun updateEpisodeProgress(request: EpisodeSyncRequest) = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(request)
        val httpRequest = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/sync/update_episode")
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        authenticatedClient.newCall(httpRequest).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw parseApiError(response.code, bodyStr)
            }
        }
    }

    override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(PodcastEpisodesRequest(podcastUuid = podcastUuid))
            val httpRequest = Request.Builder()
                .url("${apiBaseUrl.trimEnd('/')}/user/podcast/episodes")
                .header("User-Agent", USER_AGENT)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            authenticatedClient.newCall(httpRequest).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw parseApiError(response.code, bodyStr)
                }
                if (bodyStr.isBlank()) return@use emptyList()
                json.decodeFromString<PodcastEpisodesResponse>(bodyStr).episodes.orEmpty()
            }
        }

    override suspend fun fetchPodcastMetadata(
        podcastUuid: String,
        episodeUuid: String?,
    ): PodcastCacheInfoDto? = withContext(Dispatchers.IO) {
        if (podcastUuid.isBlank()) return@withContext null

        val candidateUrls = buildList {
            if (!episodeUuid.isNullOrBlank()) {
                add("${cacheBaseUrl.trimEnd('/')}/mobile/podcast/findbyepisode/$podcastUuid/$episodeUuid")
            }
            add("${cacheBaseUrl.trimEnd('/')}/mobile/podcast/full/$podcastUuid")
        }

        for (url in candidateUrls) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            try {
                unauthenticatedClient.newCall(req).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string().orEmpty()
                        if (body.isNotBlank()) {
                            val parsed = json.decodeFromString<PodcastCacheResponse>(body).podcast
                            if (parsed != null) return@withContext parsed
                        }
                    }
                }
            } catch (_: Exception) {
                // Try fallback cache endpoint
            }
        }
        null
    }

    override suspend fun fetchPodcastShowNotes(podcastUuid: String): ShowNotesResponse? =
        withContext(Dispatchers.IO) {
            if (podcastUuid.isBlank()) return@withContext null
            val locationUrl =
                "${cacheBaseUrl.trimEnd('/')}/mobile/show_notes/full/$podcastUuid?disableredirect=true"
            val locationReq = Request.Builder()
                .url(locationUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()

            val firstBody = unauthenticatedClient.newCall(locationReq).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                response.body?.string().orEmpty()
            }
            if (firstBody.isBlank()) return@withContext null

            // Upstream returns {"url":"https://..."} when disableredirect=true, or direct {"podcast":...}
            val redirectUrl = runCatching {
                json.decodeFromString<ShowNotesLocationResponse>(firstBody).url.takeIf { it.isNotBlank() }
            }.getOrNull()

            if (redirectUrl != null) {
                val notesReq = Request.Builder()
                    .url(redirectUrl)
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
                unauthenticatedClient.newCall(notesReq).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val notesBody = response.body?.string().orEmpty()
                    if (notesBody.isBlank()) return@withContext null
                    return@withContext json.decodeFromString<ShowNotesResponse>(notesBody)
                }
            }

            runCatching { json.decodeFromString<ShowNotesResponse>(firstBody) }.getOrNull()
        }

    override suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto> =
        withContext(Dispatchers.IO) {
            if (chaptersUrl.isBlank()) return@withContext emptyList()
            val req = Request.Builder()
                .url(chaptersUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()

            unauthenticatedClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return@withContext emptyList()
                json.decodeFromString<RawChaptersResponse>(body).chapters.orEmpty()
            }
        }

    override suspend fun fetchRawBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        unauthenticatedClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to fetch $url: HTTP ${response.code}")
            }
            response.body?.bytes() ?: ByteArray(0)
        }
    }

    override fun podcastArtworkUrl(podcastUuid: String, size: Int): String {
        val bucket = when {
            size > 480 -> 960
            size > 200 -> 480
            else -> 200
        }
        return "${staticBaseUrl.trimEnd('/')}/discover/images/webp/$bucket/$podcastUuid.webp"
    }

    private fun parseApiError(statusCode: Int, rawBody: String): PocketCastsApiException {
        val parsed = runCatching { json.decodeFromString<ApiErrorResponse>(rawBody) }.getOrNull()
        val message = parsed?.errorDescription
            ?: parsed?.message
            ?: parsed?.error
            ?: rawBody.take(200).ifBlank { "Request failed ($statusCode)" }
        return PocketCastsApiException(
            statusCode = statusCode,
            message = message,
            errorBody = rawBody,
        )
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val USER_AGENT = "ePodPodcasts/1.0 (Android; E-Ink)"

        fun defaultJson(): Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            isLenient = true
        }

        fun defaultBaseHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
