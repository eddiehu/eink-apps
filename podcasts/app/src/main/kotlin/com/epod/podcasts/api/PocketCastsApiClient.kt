package com.epod.podcasts.api

import com.epod.podcasts.data.ChapterTextDecoding
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody

interface PocketCastsApi {
    suspend fun login(email: String, password: String): AuthSession
    suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult
    suspend fun updateEpisodeProgress(request: EpisodeSyncRequest)
    suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto>
    suspend fun fetchNewReleases(): List<NewReleaseEpisodeDto>
    suspend fun fetchSubscribedPodcasts(): List<UserPodcastDto>
    suspend fun fetchPodcastMetadata(podcastUuid: String, episodeUuid: String? = null): PodcastCacheInfoDto?
    suspend fun fetchPodcastShowNotes(podcastUuid: String): ShowNotesResponse?
    suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto>
    suspend fun fetchRawBytes(url: String): ByteArray
    fun podcastArtworkUrl(podcastUuid: String, size: Int = 480): String
    fun podcastArtworkJpegUrl(podcastUuid: String, size: Int = 400): String =
        PocketCastsApiClient.buildPodcastArtworkJpegUrl(
            baseUrl = PocketCastsConstants.DEFAULT_STATIC_BASE_URL,
            podcastUuid = podcastUuid,
            size = size,
        )
}

class PocketCastsApiClient(
    private val authStore: AuthStore,
    baseHttpClientProvider: () -> OkHttpClient,
    private val apiBaseUrl: String = PocketCastsConstants.DEFAULT_API_BASE_URL,
    private val cacheBaseUrl: String = PocketCastsConstants.DEFAULT_CACHE_BASE_URL,
    private val staticBaseUrl: String = PocketCastsConstants.DEFAULT_STATIC_BASE_URL,
    val json: Json = defaultJson(),
    internal val maxApiJsonBytes: Long = MAX_API_JSON_BYTES,
    internal val maxArtworkBytes: Long = MAX_ARTWORK_BYTES,
) : PocketCastsApi, TokenRefresher {

    constructor(
        authStore: AuthStore,
        baseHttpClient: OkHttpClient = defaultBaseHttpClient(),
        apiBaseUrl: String = PocketCastsConstants.DEFAULT_API_BASE_URL,
        cacheBaseUrl: String = PocketCastsConstants.DEFAULT_CACHE_BASE_URL,
        staticBaseUrl: String = PocketCastsConstants.DEFAULT_STATIC_BASE_URL,
        json: Json = defaultJson(),
        maxApiJsonBytes: Long = MAX_API_JSON_BYTES,
        maxArtworkBytes: Long = MAX_ARTWORK_BYTES,
    ) : this(
        authStore = authStore,
        baseHttpClientProvider = { baseHttpClient },
        apiBaseUrl = apiBaseUrl,
        cacheBaseUrl = cacheBaseUrl,
        staticBaseUrl = staticBaseUrl,
        json = json,
        maxApiJsonBytes = maxApiJsonBytes,
        maxArtworkBytes = maxArtworkBytes,
    )

    private val unauthenticatedClient: OkHttpClient by lazy {
        baseHttpClientProvider().newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .apply {
                if (interceptors().none { it is UserAgentInterceptor }) {
                    addInterceptor(UserAgentInterceptor)
                }
            }
            .build()
    }

    val authenticatedClient: OkHttpClient by lazy {
        unauthenticatedClient.newBuilder()
            .addInterceptor(BearerAuthInterceptor(authStore))
            .authenticator(TokenRefreshAuthenticator(authStore, this))
            .build()
    }

    override suspend fun login(email: String, password: String): AuthSession = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(
            LoginPocketCastsRequest(
                email = email.trim(),
                password = password,
                scope = PocketCastsConstants.SCOPE_MOBILE,
            ),
        )
        executeJsonPost(
            client = unauthenticatedClient,
            pathSegments = "user/login_pocket_casts",
            jsonPayload = payload,
            skipAuth = true,
        ) { _, body ->
            val tokenResponse = decodeBoundedJsonStreamOrNull<LoginTokenResponse>(
                body = body,
                maxBytes = maxApiJsonBytes,
            ) ?: throw IOException("Empty login response")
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
        return executeJsonPost(
            client = unauthenticatedClient,
            pathSegments = "user/token",
            jsonPayload = payload,
            skipAuth = true,
        ) { _, body ->
            decodeBoundedJsonStreamOrNull<LoginTokenResponse>(
                body = body,
                maxBytes = maxApiJsonBytes,
            ) ?: throw IOException("Empty token refresh response")
        }
    }

    override suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(request)
        executeJsonPost(
            client = authenticatedClient,
            pathSegments = "up_next/sync",
            jsonPayload = payload,
        ) { code, body ->
            if (code == 304) {
                UpNextSyncResult.NotModified
            } else {
                val parsed = decodeBoundedJsonStreamOrNull<UpNextSyncResponse>(
                    body = body,
                    maxBytes = maxApiJsonBytes,
                ) ?: throw IOException("Empty Up Next sync response")
                if (parsed.episodes == null) {
                    throw IOException("Up Next sync response missing episodes list")
                }
                UpNextSyncResult.Success(parsed)
            }
        }
    }

    override suspend fun updateEpisodeProgress(request: EpisodeSyncRequest) = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(request)
        executeJsonPost(
            client = authenticatedClient,
            pathSegments = "sync/update_episode",
            jsonPayload = payload,
        ) { _, _ -> Unit }
    }

    override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(PodcastEpisodesRequest(podcastUuid = podcastUuid))
            executeJsonPost(
                client = authenticatedClient,
                pathSegments = "user/podcast/episodes",
                jsonPayload = payload,
            ) { _, body ->
                decodeBoundedJsonStreamOrNull<PodcastEpisodesResponse>(
                    body = body,
                    maxBytes = maxApiJsonBytes,
                )?.episodes.orEmpty()
            }
        }

    override suspend fun fetchNewReleases(): List<NewReleaseEpisodeDto> = withContext(Dispatchers.IO) {
        executeJsonPost(
            client = authenticatedClient,
            pathSegments = "user/new_releases",
            jsonPayload = "{}",
        ) { _, body ->
            decodeBoundedJsonStreamOrNull<NewReleasesResponse>(
                body = body,
                maxBytes = maxApiJsonBytes,
            )?.episodes.orEmpty().filter { it.uuid.isNotBlank() }
        }
    }

    override suspend fun fetchSubscribedPodcasts(): List<UserPodcastDto> = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(PodcastListRequest(v = 1))
        executeJsonPost(
            client = authenticatedClient,
            pathSegments = "user/podcast/list",
            jsonPayload = payload,
        ) { _, body ->
            decodeBoundedJsonStreamOrNull<PodcastListResponse>(
                body = body,
                maxBytes = maxApiJsonBytes,
            )?.podcasts.orEmpty().filter { it.uuid.isNotBlank() }
        }
    }

    override suspend fun fetchPodcastMetadata(
        podcastUuid: String,
        episodeUuid: String?,
    ): PodcastCacheInfoDto? = withContext(Dispatchers.IO) {
        if (!isSafePathSegmentId(podcastUuid)) return@withContext null

        val base = cacheBaseUrl.toHttpUrl()
        val candidateUrls = buildList {
            if (!episodeUuid.isNullOrBlank() && isSafePathSegmentId(episodeUuid)) {
                add(
                    base.newBuilder()
                        .addPathSegments("mobile/podcast/findbyepisode")
                        .addPathSegment(podcastUuid)
                        .addPathSegment(episodeUuid)
                        .build(),
                )
            }
            add(
                base.newBuilder()
                    .addPathSegments("mobile/podcast/full")
                    .addPathSegment(podcastUuid)
                    .build(),
            )
        }

        for (url in candidateUrls) {
            val req = Request.Builder()
                .url(url)
                .get()
                .build()
            try {
                unauthenticatedClient.newCall(req).execute().use { response ->
                    if (response.isSuccessful) {
                        val parsed = decodeBoundedJsonStreamOrNull<PodcastCacheResponse>(
                            body = response.body,
                            maxBytes = MAX_API_JSON_BYTES,
                        )?.podcast
                        if (parsed != null) return@withContext parsed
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
            if (!isSafePathSegmentId(podcastUuid)) return@withContext null
            val locationUrl = cacheBaseUrl.toHttpUrl().newBuilder()
                .addPathSegments("mobile/show_notes/full")
                .addPathSegment(podcastUuid)
                .addQueryParameter("disableredirect", "true")
                .build()
            val locationReq = Request.Builder()
                .url(locationUrl)
                .get()
                .build()

            val firstEnvelope = unauthenticatedClient.newCall(locationReq).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                runCatching {
                    decodeBoundedJsonStreamOrNull<ShowNotesEnvelopeDto>(
                        body = response.body,
                        maxBytes = MAX_SHOW_NOTES_BYTES,
                    )
                }.getOrElse { err ->
                    if (err is IOException) throw err
                    null
                }
            } ?: return@withContext null

            // Upstream returns {"url":"https://..."} when disableredirect=true, or direct {"podcast":...}
            val redirectHttpUrl = firstEnvelope.url
                ?.takeIf { it.isNotBlank() }
                ?.toHttpUrlOrNull()

            if (redirectHttpUrl != null) {
                val notesReq = Request.Builder()
                    .url(redirectHttpUrl)
                    .get()
                    .build()
                unauthenticatedClient.newCall(notesReq).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    return@withContext decodeBoundedJsonStreamOrNull<ShowNotesResponse>(
                        body = response.body,
                        maxBytes = MAX_SHOW_NOTES_BYTES,
                    )
                }
            }

            if (firstEnvelope.podcast != null) {
                ShowNotesResponse(podcast = firstEnvelope.podcast)
            } else {
                null
            }
        }

    override suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto> =
        withContext(Dispatchers.IO) {
            val parsedUrl = chaptersUrl.trim().takeIf { it.isNotEmpty() }?.toHttpUrlOrNull()
                ?: return@withContext emptyList()
            val req = Request.Builder()
                .url(parsedUrl)
                .get()
                .build()

            unauthenticatedClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 408 || response.code == 429 || response.code >= 500) {
                        throw IOException("Failed to fetch chapters: HTTP ${response.code}")
                    }
                    return@withContext emptyList()
                }
                val body = response.body ?: return@withContext emptyList()
                val declared = ChapterTextDecoding.resolveDeclaredCharset(body.contentType()?.charset())
                val rawBytes = body.readBoundedBytes(maxApiJsonBytes)
                val jsonText = if (declared != null && declared != StandardCharsets.UTF_8) {
                    ChapterTextDecoding.remapC1Controls(String(rawBytes, declared))
                } else {
                    ChapterTextDecoding.decodeUtf8OrWindows1252(rawBytes)
                }
                if (jsonText.isBlank()) return@withContext emptyList()
                json.decodeFromString<RawChaptersResponse>(jsonText).chapters.orEmpty()
            }
        }

    override suspend fun fetchRawBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        val parsedUrl = url.trim().toHttpUrlOrNull()
            ?: throw IOException("Unsupported URL: ${redactUrlForError(url)}")
        val redactedUrl = redactUrlForError(url, parsedUrl)
        val req = Request.Builder()
            .url(parsedUrl)
            .get()
            .build()
        unauthenticatedClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to fetch $redactedUrl: HTTP ${response.code}")
            }
            response.body?.readBoundedBytes(maxArtworkBytes) ?: ByteArray(0)
        }
    }

    override fun podcastArtworkUrl(podcastUuid: String, size: Int): String {
        val bucket = when {
            size > 480 -> 960
            size > 200 -> 480
            else -> 200
        }
        val safeLeaf = if (isSafePathSegmentId(podcastUuid)) "$podcastUuid.webp" else "invalid.webp"
        return staticBaseUrl.toHttpUrl().newBuilder()
            .addPathSegments("discover/images/webp")
            .addPathSegment(bucket.toString())
            .addPathSegment(safeLeaf)
            .build()
            .toString()
    }

    override fun podcastArtworkJpegUrl(podcastUuid: String, size: Int): String =
        buildPodcastArtworkJpegUrl(
            baseUrl = staticBaseUrl,
            podcastUuid = podcastUuid,
            size = size,
        )

    private inline fun <T> executeJsonPost(
        client: OkHttpClient,
        pathSegments: String,
        jsonPayload: String,
        skipAuth: Boolean = false,
        block: (code: Int, body: ResponseBody?) -> T,
    ): T {
        val url = apiBaseUrl.toHttpUrl().newBuilder()
            .addPathSegments(pathSegments.trimStart('/'))
            .build()
        val requestBuilder = Request.Builder()
            .url(url)
            .tag(SameOriginOnlyTag::class.java, SameOriginOnlyTag)
            .post(jsonPayload.toRequestBody(JSON_MEDIA_TYPE))
        if (skipAuth) {
            requestBuilder.header(BearerAuthInterceptor.HEADER_SKIP_AUTH, "true")
        }
        return client.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 304) {
                return@use block(304, null)
            }
            if (!response.isSuccessful) {
                val errStr = response.body?.readBoundedUtf8(MAX_ERROR_BODY_BYTES).orEmpty()
                throw parseApiError(response.code, errStr)
            }
            block(response.code, response.body)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private inline fun <reified T> decodeBoundedJsonStreamOrNull(
        body: ResponseBody?,
        maxBytes: Long,
    ): T? {
        if (body == null) return null
        val reportedLength = body.contentLength()
        if (reportedLength > maxBytes) {
            throw IOException("Response content-length ($reportedLength) exceeds limit ($maxBytes bytes)")
        }
        val source = body.source()
        // Skip leading ASCII whitespace to detect blank bodies without buffering the full payload,
        // counting skipped bytes against maxBytes so oversized whitespace streams cannot bypass limits.
        var skippedWhitespaceBytes = 0L
        while (source.request(1L)) {
            val b = source.buffer[0].toInt() and 0xFF
            if (b == ' '.code || b == '\n'.code || b == '\r'.code || b == '\t'.code) {
                source.readByte()
                skippedWhitespaceBytes++
                if (skippedWhitespaceBytes > maxBytes) {
                    throw IOException("Response exceeded maximum allowed size of $maxBytes bytes")
                }
            } else {
                break
            }
        }
        if (!source.request(1L)) return null

        val remainingBudget = (maxBytes - skippedWhitespaceBytes).coerceAtLeast(0L)
        val boundedStream = BoundedInputStream(source.inputStream(), remainingBudget)
        val declared = ChapterTextDecoding.resolveDeclaredCharset(body.contentType()?.charset())
        return if (declared != null && declared != StandardCharsets.UTF_8) {
            val text = InputStreamReader(boundedStream, declared).use { it.readText() }
            val sanitized = ChapterTextDecoding.remapC1Controls(text)
            if (sanitized.isBlank()) null else json.decodeFromString<T>(sanitized)
        } else {
            json.decodeFromStream<T>(boundedStream)
        }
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

    @Serializable
    private data class ShowNotesEnvelopeDto(
        val url: String? = null,
        val podcast: ShowNotesPodcastDto? = null,
    )

    private object UserAgentInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val req = chain.request()
            val withUa = if (req.header("User-Agent") == null) {
                req.newBuilder().header("User-Agent", USER_AGENT).build()
            } else {
                req
            }
            return chain.proceed(withUa)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val USER_AGENT = "ePodPodcasts/1.0 (Android; E-Ink)"

        internal const val MAX_API_JSON_BYTES = 8L * 1024L * 1024L
        internal const val MAX_ARTWORK_BYTES = 10L * 1024L * 1024L
        internal const val MAX_SHOW_NOTES_BYTES = 24L * 1024L * 1024L
        private const val MAX_ERROR_BODY_BYTES = 256L * 1024L

        internal fun buildPodcastArtworkJpegUrl(
            baseUrl: String,
            podcastUuid: String,
            size: Int = 400,
        ): String {
            val bucket = if (size > 200) 400 else 200
            val safeLeaf = if (isSafePathSegmentId(podcastUuid)) "$podcastUuid.jpg" else "invalid.jpg"
            return baseUrl.toHttpUrl().newBuilder()
                .addPathSegments("discover/images")
                .addPathSegment(bucket.toString())
                .addPathSegment(safeLeaf)
                .build()
                .toString()
        }

        internal fun isSafePathSegmentId(id: String): Boolean {
            val trimmed = id.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed == "." || trimmed == "..") return false
            if (trimmed.equals("%2e", ignoreCase = true) ||
                trimmed.equals("%2e.", ignoreCase = true) ||
                trimmed.equals(".%2e", ignoreCase = true) ||
                trimmed.equals("%2e%2e", ignoreCase = true)
            ) {
                return false
            }
            return true
        }

        internal fun ResponseBody.readBoundedBytes(maxBytes: Long): ByteArray {
            val reportedLength = contentLength()
            if (reportedLength > maxBytes) {
                throw IOException("Response content-length ($reportedLength) exceeds limit ($maxBytes bytes)")
            }
            val src = source()
            if (src.request(maxBytes + 1L) && src.buffer.size > maxBytes) {
                throw IOException("Response body exceeds limit ($maxBytes bytes)")
            }
            return src.readByteArray()
        }

        internal fun ResponseBody.readBoundedUtf8(maxBytes: Long): String {
            return readBoundedBytes(maxBytes).toString(Charsets.UTF_8)
        }

        fun defaultJson(): Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            isLenient = true
        }

        @JvmOverloads
        fun defaultBaseHttpClient(allowLoopbackHttpForTest: Boolean = false): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .addInterceptor(UserAgentInterceptor)
                .addNetworkInterceptor(
                    PodcastsTransportGuardInterceptor(
                        allowLoopbackHttpForTest = allowLoopbackHttpForTest,
                    ),
                )
                .build()

        internal fun redactUrlForError(rawUrl: String, parsed: HttpUrl? = null): String {
            val httpUrl = parsed ?: rawUrl.trim().toHttpUrlOrNull()
            if (httpUrl != null) {
                return httpUrl.newBuilder()
                    .username("")
                    .password("")
                    .query(null)
                    .fragment(null)
                    .build()
                    .toString()
            }
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            val cutIdx = trimmed.indexOfAny(charArrayOf('?', '#'))
            val withoutQueryOrFrag = if (cutIdx >= 0) trimmed.substring(0, cutIdx) else trimmed
            val schemeEnd = withoutQueryOrFrag.indexOf("://")
            if (schemeEnd >= 0) {
                val authStart = schemeEnd + 3
                val slashIdx = withoutQueryOrFrag.indexOf('/', authStart)
                val authEnd = if (slashIdx >= 0) slashIdx else withoutQueryOrFrag.length
                val authority = withoutQueryOrFrag.substring(authStart, authEnd)
                val atIdx = authority.lastIndexOf('@')
                if (atIdx >= 0) {
                    return withoutQueryOrFrag.substring(0, authStart) +
                        authority.substring(atIdx + 1) +
                        withoutQueryOrFrag.substring(authEnd)
                }
                return withoutQueryOrFrag
            }
            val authorityPrefix = if (withoutQueryOrFrag.startsWith("//")) "//" else ""
            val authorityCandidate = if (authorityPrefix.isNotEmpty()) {
                withoutQueryOrFrag.substring(2)
            } else {
                withoutQueryOrFrag
            }
            val slashIdx = authorityCandidate.indexOf('/')
            val atIdx = authorityCandidate.indexOf('@')
            if (atIdx >= 0 && (slashIdx < 0 || atIdx < slashIdx)) {
                return authorityPrefix + authorityCandidate.substring(atIdx + 1)
            }
            return withoutQueryOrFrag
        }
    }
}

private class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    private var totalRead: Long = 0L

    override fun read(): Int {
        val b = delegate.read()
        if (b != -1) {
            totalRead += 1L
            if (totalRead > maxBytes) {
                throw IOException("Response stream exceeds limit ($maxBytes bytes)")
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) {
            totalRead += n.toLong()
            if (totalRead > maxBytes) {
                throw IOException("Response stream exceeds limit ($maxBytes bytes)")
            }
        }
        return n
    }

    override fun close() {
        delegate.close()
    }
}
