package com.epod.reader.backends.miniflux

import com.epod.common.isAllowedLocalCleartextHost
import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isSameOriginAs
import com.epod.reader.backends.api.AuthorizedLocalOriginTag
import com.epod.reader.backends.api.LocalOriginAuthProbeTag
import com.epod.reader.backends.common.DEFAULT_MAX_ERROR_BODY_BYTES
import com.epod.reader.backends.common.DEFAULT_MAX_JSON_RESPONSE_BYTES
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.RateLimitKey
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.executeMapped
import com.epod.reader.backends.common.mapStandardHttpError
import com.epod.reader.backends.common.readResponseBodyOrThrow
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.throwHttpError
import com.epod.reader.backends.common.withSameOriginTag
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal class MinifluxApiClient(
    private val callFactory: Call.Factory,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rateLimitExecutor: RateLimitExecutor = RateLimitExecutor(),
    private val maxJsonResponseBytes: Int = DEFAULT_MAX_JSON_RESPONSE_BYTES,
) {
    suspend fun verifyCredentials(
        baseUrl: String,
        apiToken: String,
        attachLocalProbeTag: Boolean = true,
    ): MinifluxUserDto = withContext(ioDispatcher) {
        val cleanBaseUrl = baseUrl.trim().trimEnd('/')
        val baseHttpUrl = cleanBaseUrl.toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux server URL")
        validateBaseOriginSecurity(baseHttpUrl)

        val cleanToken = sanitizeToken(apiToken)
        if (cleanToken.isEmpty()) {
            throw BackendException.Unauthorized(401, "Missing Miniflux API key")
        }

        val url = "$cleanBaseUrl/v1/me".toHttpUrl()
        executeLowLevelRequest(
            key = null,
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = attachLocalProbeTag,
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .get()
                    .apply { attachSameOriginAuth(this, url, baseHttpUrl, cleanToken) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux /v1/me",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                throw BackendException.PermanentProtocol(500, "Empty Miniflux /v1/me response")
            }
            val user = decodeJsonOrThrow("Miniflux /v1/me") {
                SharedJson.json.decodeFromString(MinifluxUserDto.serializer(), body)
            }
            if (user.id <= 0L || user.username.isBlank()) {
                throw BackendException.PermanentProtocol(
                    500,
                    "Invalid Miniflux /v1/me response: missing user identity",
                )
            }
            user
        }
    }

    suspend fun fetchFeeds(account: AccountRecord): List<MinifluxFeedDto> = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/feeds".toHttpUrl()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedGet(url, baseHttpUrl, token) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux /v1/feeds",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                emptyList()
            } else {
                decodeJsonOrThrow("Miniflux /v1/feeds") {
                    SharedJson.json.decodeFromString(ListSerializer(MinifluxFeedDto.serializer()), body)
                }
            }
        }
    }

    suspend fun fetchCategories(account: AccountRecord): List<MinifluxCategoryDto> = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/categories".toHttpUrl()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedGet(url, baseHttpUrl, token) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux /v1/categories",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                emptyList()
            } else {
                decodeJsonOrThrow("Miniflux /v1/categories") {
                    SharedJson.json.decodeFromString(ListSerializer(MinifluxCategoryDto.serializer()), body)
                }
            }
        }
    }

    suspend fun discoverFeeds(
        account: AccountRecord,
        targetUrl: String,
    ): List<MinifluxDiscoverResultDto> = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/discover".toHttpUrl()
        val payloadJson = SharedJson.json.encodeToString(
            MinifluxDiscoverRequest.serializer(),
            MinifluxDiscoverRequest(url = targetUrl),
        )
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPostJson(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            if (response.code == 404) {
                return@executeLowLevelRequest emptyList()
            }
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux POST /v1/discover",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                emptyList()
            } else {
                decodeJsonOrThrow("Miniflux POST /v1/discover") {
                    SharedJson.json.decodeFromString(ListSerializer(MinifluxDiscoverResultDto.serializer()), body)
                }
            }
        }
    }

    suspend fun createFeed(
        account: AccountRecord,
        feedUrl: String,
        categoryId: Long?,
    ): Long = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/feeds".toHttpUrl()
        val payloadJson = buildJsonObject {
            put("feed_url", feedUrl)
            if (categoryId != null && categoryId > 0L) {
                put("category_id", categoryId)
            }
        }.toString()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPostJson(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux POST /v1/feeds",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                throw BackendException.PermanentProtocol(500, "Empty Miniflux POST /v1/feeds response")
            }
            val decoded = decodeJsonOrThrow("Miniflux POST /v1/feeds") {
                SharedJson.json.decodeFromString(MinifluxCreateFeedResponseDto.serializer(), body)
            }
            if (decoded.feedId <= 0L) {
                throw BackendException.PermanentProtocol(500, "Invalid feed_id returned by Miniflux")
            }
            decoded.feedId
        }
    }

    suspend fun deleteFeed(
        account: AccountRecord,
        feedId: Long,
    ) = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/feeds/$feedId".toHttpUrl()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedDelete(url, baseHttpUrl, token) },
        ) { response ->
            if (!response.isSuccessful && response.code != 404) {
                throwHttpError(
                    response = response,
                    opName = "Miniflux DELETE /v1/feeds/$feedId",
                    maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapStandardHttpError,
                )
            }
        }
    }

    suspend fun updateFeedMetadata(
        account: AccountRecord,
        feedId: Long,
        title: String? = null,
        categoryId: Long? = null,
    ): MinifluxFeedDto = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/feeds/$feedId".toHttpUrl()
        val payloadJson = buildJsonObject {
            if (title != null) put("title", title)
            if (categoryId != null && categoryId > 0L) put("category_id", categoryId)
        }.toString()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPut(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux PUT /v1/feeds/$feedId",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                throw BackendException.PermanentProtocol(500, "Empty Miniflux PUT /v1/feeds/$feedId response")
            }
            decodeJsonOrThrow("Miniflux PUT /v1/feeds/$feedId") {
                SharedJson.json.decodeFromString(MinifluxFeedDto.serializer(), body)
            }
        }
    }

    suspend fun createCategory(
        account: AccountRecord,
        title: String,
    ): MinifluxCategoryDto = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/categories".toHttpUrl()
        val payloadJson = SharedJson.json.encodeToString(
            MinifluxCategoryTitleRequest.serializer(),
            MinifluxCategoryTitleRequest(title = title),
        )
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPostJson(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux POST /v1/categories",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                throw BackendException.PermanentProtocol(500, "Empty Miniflux POST /v1/categories response")
            }
            decodeJsonOrThrow("Miniflux POST /v1/categories") {
                SharedJson.json.decodeFromString(MinifluxCategoryDto.serializer(), body)
            }
        }
    }

    suspend fun updateCategory(
        account: AccountRecord,
        categoryId: Long,
        title: String,
    ): MinifluxCategoryDto = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/categories/$categoryId".toHttpUrl()
        val payloadJson = SharedJson.json.encodeToString(
            MinifluxCategoryTitleRequest.serializer(),
            MinifluxCategoryTitleRequest(title = title),
        )
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPut(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux PUT /v1/categories/$categoryId",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                throw BackendException.PermanentProtocol(500, "Empty Miniflux PUT /v1/categories/$categoryId response")
            }
            decodeJsonOrThrow("Miniflux PUT /v1/categories/$categoryId") {
                SharedJson.json.decodeFromString(MinifluxCategoryDto.serializer(), body)
            }
        }
    }

    suspend fun deleteCategory(
        account: AccountRecord,
        categoryId: Long,
    ) = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/categories/$categoryId".toHttpUrl()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedDelete(url, baseHttpUrl, token) },
        ) { response ->
            if (!response.isSuccessful && response.code != 404) {
                throwHttpError(
                    response = response,
                    opName = "Miniflux DELETE /v1/categories/$categoryId",
                    maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapStandardHttpError,
                )
            }
        }
    }

    suspend fun fetchEntries(
        account: AccountRecord,
        status: String? = null,
        starred: Boolean? = null,
        globallyVisible: Boolean? = null,
        publishedAfterSec: Long? = null,
        publishedBeforeSec: Long? = null,
        changedAfterSec: Long? = null,
        changedBeforeSec: Long? = null,
        afterEntryId: Long? = null,
        beforeEntryId: Long? = null,
        order: String? = null,
        direction: String? = null,
        limit: Int = DEFAULT_PAGE_SIZE,
        offset: Int = 0,
    ): MinifluxEntriesResponseDto = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val urlBuilder = "${baseHttpUrl.toString().trimEnd('/')}/v1/entries".toHttpUrl().newBuilder()
        if (!status.isNullOrBlank()) {
            urlBuilder.addQueryParameter("status", status)
        }
        if (starred != null) {
            urlBuilder.addQueryParameter("starred", starred.toString())
        }
        if (globallyVisible != null) {
            urlBuilder.addQueryParameter("globally_visible", globallyVisible.toString())
        }
        if (publishedAfterSec != null && publishedAfterSec > 0L) {
            urlBuilder.addQueryParameter("published_after", publishedAfterSec.toString())
        }
        if (publishedBeforeSec != null && publishedBeforeSec > 0L) {
            urlBuilder.addQueryParameter("published_before", publishedBeforeSec.toString())
        }
        if (changedAfterSec != null && changedAfterSec >= 0L) {
            urlBuilder.addQueryParameter("changed_after", changedAfterSec.toString())
        }
        if (changedBeforeSec != null && changedBeforeSec > 0L) {
            urlBuilder.addQueryParameter("changed_before", changedBeforeSec.toString())
        }
        if (afterEntryId != null && afterEntryId > 0L) {
            urlBuilder.addQueryParameter("after_entry_id", afterEntryId.toString())
        }
        if (beforeEntryId != null && beforeEntryId > 0L) {
            urlBuilder.addQueryParameter("before_entry_id", beforeEntryId.toString())
        }
        if (!order.isNullOrBlank()) {
            urlBuilder.addQueryParameter("order", order)
        }
        if (!direction.isNullOrBlank()) {
            urlBuilder.addQueryParameter("direction", direction)
        }
        urlBuilder.addQueryParameter("limit", limit.coerceIn(1, MAX_PAGE_SIZE).toString())
        if (offset > 0) {
            urlBuilder.addQueryParameter("offset", offset.toString())
        }
        val url = urlBuilder.build()

        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedGet(url, baseHttpUrl, token) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux /v1/entries",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                MinifluxEntriesResponseDto()
            } else {
                decodeJsonOrThrow("Miniflux /v1/entries") {
                    SharedJson.json.decodeFromString(MinifluxEntriesResponseDto.serializer(), body)
                }
            }
        }
    }

    suspend fun fetchEntry(
        account: AccountRecord,
        entryId: Long,
    ): MinifluxEntryDto? = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/entries/$entryId".toHttpUrl()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedGet(url, baseHttpUrl, token) },
        ) { response ->
            if (response.code == 404) {
                return@executeLowLevelRequest null
            }
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux /v1/entries/$entryId",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                null
            } else {
                decodeJsonOrThrow("Miniflux /v1/entries/$entryId") {
                    SharedJson.json.decodeFromString(MinifluxEntryDto.serializer(), body)
                }
            }
        }
    }

    suspend fun updateEntriesStatus(
        account: AccountRecord,
        entryIds: List<Long>,
        status: String,
    ) = withContext(ioDispatcher) {
        if (entryIds.isEmpty()) return@withContext
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/entries".toHttpUrl()
        val payloadJson = SharedJson.json.encodeToString(
            MinifluxUpdateEntriesRequest.serializer(),
            MinifluxUpdateEntriesRequest(entryIds = entryIds, status = status),
        )
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPut(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            if (!response.isSuccessful) {
                throwHttpError(
                    response = response,
                    opName = "Miniflux PUT /v1/entries status",
                    maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapStandardHttpError,
                )
            }
        }
    }

    suspend fun updateEntryStarred(
        account: AccountRecord,
        entryId: Long,
        starred: Boolean,
    ) = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/entries".toHttpUrl()
        val payloadJson = SharedJson.json.encodeToString(
            MinifluxUpdateEntriesRequest.serializer(),
            MinifluxUpdateEntriesRequest(entryIds = listOf(entryId), starred = starred),
        )
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPut(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            if (!response.isSuccessful) {
                throwHttpError(
                    response = response,
                    opName = "Miniflux PUT /v1/entries starred",
                    maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapStandardHttpError,
                )
            }
        }
    }

    suspend fun fetchEntryOriginalContent(
        account: AccountRecord,
        entryId: Long,
        updateContent: Boolean = true,
    ): MinifluxFetchContentResponseDto? = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/entries/$entryId/fetch-content".toHttpUrl()
            .newBuilder()
            .addQueryParameter("update_content", updateContent.toString())
            .build()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedGet(url, baseHttpUrl, token) },
        ) { response ->
            if (response.code == 404) {
                return@executeLowLevelRequest null
            }
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux /v1/entries/$entryId/fetch-content",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                null
            } else {
                decodeJsonOrThrow("Miniflux /v1/entries/$entryId/fetch-content") {
                    SharedJson.json.decodeFromString(MinifluxFetchContentResponseDto.serializer(), body)
                }
            }
        }
    }

    suspend fun updateFeedCrawler(
        account: AccountRecord,
        feedId: Long,
        crawler: Boolean,
    ): MinifluxFeedDto = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/feeds/$feedId".toHttpUrl()
        val payloadJson = SharedJson.json.encodeToString(
            MinifluxUpdateFeedRequest.serializer(),
            MinifluxUpdateFeedRequest(crawler = crawler),
        )
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPut(url, baseHttpUrl, token, payloadJson) },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux PUT /v1/feeds/$feedId",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                throw BackendException.PermanentProtocol(500, "Empty Miniflux PUT /v1/feeds/$feedId response")
            }
            decodeJsonOrThrow("Miniflux PUT /v1/feeds/$feedId") {
                SharedJson.json.decodeFromString(MinifluxFeedDto.serializer(), body)
            }
        }
    }

    suspend fun shareEntry(
        account: AccountRecord,
        entryId: Long,
    ): String = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/entries/$entryId/share".toHttpUrl()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedPost(url, baseHttpUrl, token) },
        ) { response ->
            if (response.code == 404 || response.code == 405) {
                throw BackendException.PermanentProtocol(
                    response.code,
                    "Miniflux server does not support API sharing (requires v2.3.6+)",
                )
            }
            if (!response.isSuccessful) {
                throwHttpError(
                    response = response,
                    opName = "Miniflux POST /v1/entries/$entryId/share",
                    maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapStandardHttpError,
                )
            }
            if (response.code !in 200..201) {
                throw BackendException.PermanentProtocol(
                    500,
                    "Unexpected Miniflux POST /v1/entries/$entryId/share status (HTTP ${response.code})",
                )
            }
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Miniflux POST /v1/entries/$entryId/share",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapStandardHttpError,
            )
            if (body.isBlank()) {
                throw BackendException.PermanentProtocol(
                    500,
                    "Empty Miniflux POST /v1/entries/$entryId/share response",
                )
            }
            val decoded = decodeJsonOrThrow("Miniflux POST /v1/entries/$entryId/share") {
                SharedJson.json.decodeFromString(MinifluxShareEntryResponseDto.serializer(), body)
            }
            sanitizeMinifluxShareCode(decoded.shareCode)
                ?: throw BackendException.PermanentProtocol(500, "Invalid Miniflux share code")
        }
    }

    suspend fun unshareEntry(
        account: AccountRecord,
        entryId: Long,
    ) = withContext(ioDispatcher) {
        val (baseHttpUrl, token) = requireBaseUrlAndToken(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}/v1/entries/$entryId/share".toHttpUrl()
        executeLowLevelRequest(
            key = rateLimitKeyFor(account, baseHttpUrl),
            expectedOrigin = baseHttpUrl,
            attachLocalProbeTag = false,
            buildRequest = { buildAuthorizedDelete(url, baseHttpUrl, token) },
        ) { response ->
            if (response.code == 404 || response.code == 405) {
                throw BackendException.PermanentProtocol(
                    response.code,
                    "Miniflux server does not support API sharing (requires v2.3.6+)",
                )
            }
            if (!response.isSuccessful) {
                throwHttpError(
                    response = response,
                    opName = "Miniflux DELETE /v1/entries/$entryId/share",
                    maxErrorBytes = DEFAULT_MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapStandardHttpError,
                )
            }
        }
    }

    private suspend fun <T> executeLowLevelRequest(
        key: RateLimitKey?,
        expectedOrigin: HttpUrl,
        attachLocalProbeTag: Boolean,
        buildRequest: () -> Request,
        onResponse: (Response) -> T,
    ): T = rateLimitExecutor.executeMapped(
        key = key,
        buildRequest = {
            val req = buildRequest()
            val builder = req.newBuilder()
                .withSameOriginTag(expectedOrigin)
            if (isLocalOrPrivateHost(expectedOrigin.host)) {
                if (attachLocalProbeTag) {
                    builder.tag(
                        LocalOriginAuthProbeTag::class.java,
                        LocalOriginAuthProbeTag(expectedOrigin.scheme, expectedOrigin.host, expectedOrigin.port),
                    )
                } else {
                    builder.tag(
                        AuthorizedLocalOriginTag::class.java,
                        AuthorizedLocalOriginTag(expectedOrigin.scheme, expectedOrigin.host, expectedOrigin.port),
                    )
                }
            }
            builder.build()
        },
        callFactory = callFactory,
        tooLargeMessage = "Miniflux response too large",
        networkErrorMessage = "Network error contacting Miniflux",
    ) { response ->
        if (!response.request.url.isSameOriginAs(expectedOrigin)) {
            throw BackendException.Unauthorized(
                401,
                "Blocked off-origin redirect from ${expectedOrigin.host} to ${response.request.url.host}",
            )
        }
        onResponse(response)
    }

    private fun buildAuthorizedGet(url: HttpUrl, baseOrigin: HttpUrl, apiToken: String): Request =
        Request.Builder()
            .url(url)
            .get()
            .apply { attachSameOriginAuth(this, url, baseOrigin, apiToken) }
            .header("Accept", "application/json")
            .build()

    private fun buildAuthorizedPut(
        url: HttpUrl,
        baseOrigin: HttpUrl,
        apiToken: String,
        payloadJson: String,
    ): Request = Request.Builder()
        .url(url)
        .put(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
        .apply { attachSameOriginAuth(this, url, baseOrigin, apiToken) }
        .header("Accept", "application/json")
        .build()

    private fun buildAuthorizedPost(
        url: HttpUrl,
        baseOrigin: HttpUrl,
        apiToken: String,
    ): Request = Request.Builder()
        .url(url)
        .post("".toRequestBody(null))
        .apply { attachSameOriginAuth(this, url, baseOrigin, apiToken) }
        .header("Accept", "application/json")
        .build()

    private fun buildAuthorizedPostJson(
        url: HttpUrl,
        baseOrigin: HttpUrl,
        apiToken: String,
        payloadJson: String,
    ): Request = Request.Builder()
        .url(url)
        .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
        .apply { attachSameOriginAuth(this, url, baseOrigin, apiToken) }
        .header("Accept", "application/json")
        .build()

    private fun buildAuthorizedDelete(
        url: HttpUrl,
        baseOrigin: HttpUrl,
        apiToken: String,
    ): Request = Request.Builder()
        .url(url)
        .delete()
        .apply { attachSameOriginAuth(this, url, baseOrigin, apiToken) }
        .header("Accept", "application/json")
        .build()

    private fun attachSameOriginAuth(
        builder: Request.Builder,
        targetUrl: HttpUrl,
        baseOrigin: HttpUrl,
        apiToken: String,
    ) {
        if (targetUrl.isSameOriginAs(baseOrigin) && apiToken.isNotBlank()) {
            builder.header("X-Auth-Token", apiToken)
        }
    }

    private fun requireBaseUrlAndToken(account: AccountRecord): Pair<HttpUrl, String> {
        val creds = (account.credentials as? AuthCredentials.MinifluxAuth)
            ?: throw BackendException.Unauthorized(401, "Missing Miniflux credentials")
        val cleanToken = sanitizeToken(creds.apiToken)
        if (cleanToken.isEmpty()) {
            throw BackendException.Unauthorized(401, "Missing Miniflux API key")
        }
        val parsed = creds.serverBaseUrl.trim().trimEnd('/').toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux base URL")
        validateBaseOriginSecurity(parsed)
        return parsed to cleanToken
    }

    private fun validateBaseOriginSecurity(baseHttpUrl: HttpUrl) {
        if (baseHttpUrl.scheme.equals("http", ignoreCase = true) &&
            !isAllowedLocalCleartextHost(baseHttpUrl.host)
        ) {
            throw BackendException.PermanentProtocol(
                400,
                "Cleartext HTTP blocked for non-local Miniflux server: ${baseHttpUrl.host}",
            )
        }
        if (baseHttpUrl.username.isNotEmpty() ||
            baseHttpUrl.password.isNotEmpty() ||
            baseHttpUrl.encodedQuery != null ||
            baseHttpUrl.encodedFragment != null
        ) {
            throw BackendException.PermanentProtocol(400, "Invalid Miniflux base URL")
        }
    }

    private fun rateLimitKeyFor(account: AccountRecord, baseHttpUrl: HttpUrl): RateLimitKey =
        RateLimitKey.forAccount(account, account.serverHost ?: baseHttpUrl.host)

    private inline fun <T> decodeJsonOrThrow(opName: String, block: () -> T): T =
        try {
            block()
        } catch (err: SerializationException) {
            throw BackendException.PermanentProtocol(500, "Invalid JSON from $opName: ${err.message}")
        } catch (err: IllegalArgumentException) {
            throw BackendException.PermanentProtocol(500, "Invalid JSON from $opName: ${err.message}")
        }

    companion object {
        const val DEFAULT_PAGE_SIZE = 100
        const val MAX_PAGE_SIZE = 200
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
