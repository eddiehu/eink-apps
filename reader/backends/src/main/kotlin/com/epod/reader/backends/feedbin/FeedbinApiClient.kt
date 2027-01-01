package com.epod.reader.backends.feedbin

import com.epod.common.BoundedResponseReader
import com.epod.common.isSameOriginAs
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.RateLimitKey
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.executeMapped
import com.epod.reader.backends.common.mapHttpError as mapCommonHttpError
import com.epod.reader.backends.common.mapStandardHttpError
import com.epod.reader.backends.common.readResponseBodyOrThrow
import com.epod.reader.backends.common.throwHttpError
import com.epod.reader.backends.common.withSameOriginTag
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal data class FeedbinEntriesPageResult(
    val entries: List<FeedbinEntryDto>,
    val nextPageUrl: String?,
    val truncated: Boolean = nextPageUrl != null,
)

internal sealed interface FeedbinExtractedFetchResult {
    data class Ok(val content: FeedbinExtractedContentDto) : FeedbinExtractedFetchResult
    data class Expired(val statusCode: Int) : FeedbinExtractedFetchResult
    data object Unavailable : FeedbinExtractedFetchResult
}

internal sealed interface FeedbinCreateSubscriptionResult {
    data class Created(val subscription: FeedbinSubscriptionDto) : FeedbinCreateSubscriptionResult
    data class MultipleChoices(val choices: List<FeedbinDiscoveredFeedDto>) : FeedbinCreateSubscriptionResult
}

internal class FeedbinApiClient(
    private val callFactory: Call.Factory,
    baseUrl: String = DEFAULT_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rateLimitExecutor: RateLimitExecutor = RateLimitExecutor(),
    private val maxJsonResponseBytes: Int = MAX_JSON_RESPONSE_BYTES,
) {
    private val normalizedBaseUrl = baseUrl.trimEnd('/')
    private val baseHttpUrl = normalizedBaseUrl.toHttpUrl()

    suspend fun verifyCredentials(email: String, password: String): Boolean = withContext(ioDispatcher) {
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty() || password.isEmpty()) return@withContext false
        val authHeader = Credentials.basic(cleanEmail, password, StandardCharsets.UTF_8)
        val url = "$normalizedBaseUrl/v2/authentication.json".toHttpUrl()
        executeApiRequest(
            key = null,
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .get()
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            when {
                response.code == 200 || response.code == 204 -> true
                response.code == 401 || response.code == 403 -> false
                else -> throwHttpError(response, "Feedbin auth", MAX_ERROR_BODY_BYTES, ::mapHttpError)
            }
        }
    }

    suspend fun listSubscriptions(account: AccountRecord): List<FeedbinSubscriptionDto> = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/subscriptions.json".toHttpUrl()
        executeAuthorizedGet(account, url, "Feedbin subscriptions") { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin subscriptions")
            if (body.isBlank()) {
                emptyList()
            } else {
                SharedJson.json.decodeFromString(ListSerializer(FeedbinSubscriptionDto.serializer()), body)
            }
        }
    }

    suspend fun listIcons(account: AccountRecord): List<FeedbinIconDto> = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/icons.json".toHttpUrl()
        executeAuthorizedGet(account, url, "Feedbin icons") { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin icons")
            if (body.isBlank()) {
                emptyList()
            } else {
                SharedJson.json.decodeFromString(ListSerializer(FeedbinIconDto.serializer()), body)
            }
        }
    }

    suspend fun listTaggings(account: AccountRecord): List<FeedbinTaggingDto> = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/taggings.json".toHttpUrl()
        executeAuthorizedGet(account, url, "Feedbin taggings") { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin taggings")
            if (body.isBlank()) {
                emptyList()
            } else {
                SharedJson.json.decodeFromString(ListSerializer(FeedbinTaggingDto.serializer()), body)
            }
        }
    }

    suspend fun createSubscription(
        account: AccountRecord,
        feedUrl: String,
    ): FeedbinCreateSubscriptionResult = withContext(ioDispatcher) {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(feedUrl)
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw BackendException.PermanentProtocol(400, "Enter a valid http(s) feed URL.")
        val url = "$normalizedBaseUrl/v2/subscriptions.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinCreateSubscriptionRequest(cleanUrl))
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .post(jsonBody.toRequestBody(FEEDBIN_JSON_MEDIA_TYPE))
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            when (response.code) {
                200, 201 -> {
                    val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin subscribe")
                    val sub = SharedJson.json.decodeFromString(FeedbinSubscriptionDto.serializer(), body)
                    FeedbinCreateSubscriptionResult.Created(sub)
                }
                300 -> {
                    val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin subscribe choices")
                    val choices = if (body.isBlank()) {
                        emptyList()
                    } else {
                        SharedJson.json.decodeFromString(ListSerializer(FeedbinDiscoveredFeedDto.serializer()), body)
                    }
                    FeedbinCreateSubscriptionResult.MultipleChoices(choices)
                }
                404 -> throw BackendException.PermanentProtocol(404, "No feed found at that URL.")
                else -> throwHttpError(response, "Feedbin subscribe", MAX_ERROR_BODY_BYTES, ::mapHttpError)
            }
        }
    }

    suspend fun deleteSubscription(
        account: AccountRecord,
        subscriptionId: Long,
    ) = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/subscriptions/$subscriptionId.json".toHttpUrl()
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .delete()
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            if (!response.isSuccessful && response.code != 404) {
                throwHttpError(response, "Feedbin unsubscribe", MAX_ERROR_BODY_BYTES, ::mapHttpError)
            }
        }
    }

    suspend fun updateSubscriptionTitle(
        account: AccountRecord,
        subscriptionId: Long,
        title: String,
    ): FeedbinSubscriptionDto = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/subscriptions/$subscriptionId.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinUpdateSubscriptionRequest(title))
        executeAuthorizedJsonMutation(
            account = account,
            url = url,
            method = "PATCH",
            jsonBody = jsonBody,
            opName = "Feedbin rename subscription",
        ) { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin rename subscription")
            SharedJson.json.decodeFromString(FeedbinSubscriptionDto.serializer(), body)
        }
    }

    suspend fun createTagging(
        account: AccountRecord,
        feedId: Long,
        name: String,
    ): FeedbinTaggingDto = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/taggings.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinCreateTaggingRequest(feedId = feedId, name = name))
        executeAuthorizedJsonMutation(
            account = account,
            url = url,
            method = "POST",
            jsonBody = jsonBody,
            opName = "Feedbin create tagging",
        ) { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin create tagging")
            SharedJson.json.decodeFromString(FeedbinTaggingDto.serializer(), body)
        }
    }

    suspend fun deleteTagging(
        account: AccountRecord,
        taggingId: Long,
    ) = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/taggings/$taggingId.json".toHttpUrl()
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .delete()
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            if (!response.isSuccessful && response.code != 404) {
                throwHttpError(response, "Feedbin delete tagging", MAX_ERROR_BODY_BYTES, ::mapHttpError)
            }
        }
    }

    suspend fun renameTag(
        account: AccountRecord,
        oldName: String,
        newName: String,
    ) = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/tags.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinRenameTagRequest(oldName = oldName, newName = newName))
        executeAuthorizedJsonMutation(
            account = account,
            url = url,
            method = "POST",
            jsonBody = jsonBody,
            opName = "Feedbin rename tag",
        ) { response ->
            BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
            Unit
        }
    }

    suspend fun deleteTag(
        account: AccountRecord,
        name: String,
    ) = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/tags.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinDeleteTagRequest(name = name))
        executeAuthorizedJsonMutation(
            account = account,
            url = url,
            method = "DELETE",
            jsonBody = jsonBody,
            opName = "Feedbin delete tag",
        ) { response ->
            BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
            Unit
        }
    }

    suspend fun getFeed(account: AccountRecord, feedId: Long): FeedbinFeedDto? = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/feeds/$feedId.json".toHttpUrl()
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .get()
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            if (response.code == 404 || response.code == 403) {
                return@executeApiRequest null
            }
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Feedbin feed lookup",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapHttpError,
            )
            SharedJson.json.decodeFromString(FeedbinFeedDto.serializer(), body)
        }
    }

    suspend fun listUnreadEntryIds(account: AccountRecord): List<Long> = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/unread_entries.json".toHttpUrl()
        executeAuthorizedGet(account, url, "Feedbin unread_entries") { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin unread_entries")
            if (body.isBlank()) {
                emptyList()
            } else {
                SharedJson.json.decodeFromString(ListSerializer(Long.serializer()), body)
            }
        }
    }

    suspend fun listStarredEntryIds(account: AccountRecord): List<Long> = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/starred_entries.json".toHttpUrl()
        executeAuthorizedGet(account, url, "Feedbin starred_entries") { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin starred_entries")
            if (body.isBlank()) {
                emptyList()
            } else {
                SharedJson.json.decodeFromString(ListSerializer(Long.serializer()), body)
            }
        }
    }

    suspend fun listEntriesSince(
        account: AccountRecord,
        sinceIso: String? = null,
        feedId: Long? = null,
        maxPages: Int = DEFAULT_MAX_ENTRY_PAGES,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)? = null,
        onPage: (suspend (List<FeedbinEntryDto>) -> Unit)? = null,
    ): FeedbinEntriesPageResult = withContext(ioDispatcher) {
        val startUrlBuilder = if (feedId != null) {
            "$normalizedBaseUrl/v2/feeds/$feedId/entries.json"
        } else {
            "$normalizedBaseUrl/v2/entries.json"
        }.toHttpUrl().newBuilder()
            .addQueryParameter("mode", "extended")
            .addQueryParameter("per_page", DEFAULT_PER_PAGE.toString())
        if (!sinceIso.isNullOrBlank()) {
            startUrlBuilder.addQueryParameter("since", sinceIso)
        }
        paginateEntries(
            account = account,
            initialUrl = startUrlBuilder.build(),
            maxPages = maxPages,
            onProgress = onProgress,
            onPage = onPage,
        )
    }

    suspend fun fetchEntriesPage(
        account: AccountRecord,
        pageUrl: String,
    ): FeedbinEntriesPageResult = withContext(ioDispatcher) {
        val parsedUrl = pageUrl.trim().toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin page cursor URL")
        if (!parsedUrl.isSameOriginAs(baseHttpUrl)) {
            throw BackendException.PermanentProtocol(400, "Off-origin Feedbin page cursor rejected")
        }
        paginateEntries(
            account = account,
            initialUrl = parsedUrl,
            maxPages = 1,
            onProgress = null,
        )
    }

    suspend fun fetchEntriesByIds(
        account: AccountRecord,
        ids: List<Long>,
    ): List<FeedbinEntryDto> = withContext(ioDispatcher) {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return@withContext emptyList()
        val collected = ArrayList<FeedbinEntryDto>(distinctIds.size)
        for (chunk in distinctIds.chunked(ENTRIES_BY_IDS_CHUNK_SIZE)) {
            val url = "$normalizedBaseUrl/v2/entries.json".toHttpUrl().newBuilder()
                .addQueryParameter("ids", chunk.joinToString(","))
                .addQueryParameter("mode", "extended")
                .build()
            val pageEntries = executeAuthorizedGet(account, url, "Feedbin entries by ids") { response ->
                val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin entries")
                if (body.isBlank()) {
                    emptyList()
                } else {
                    SharedJson.json.decodeFromString(ListSerializer(FeedbinEntryDto.serializer()), body)
                }
            }
            collected.addAll(pageEntries)
        }
        collected
    }

    suspend fun fetchEntry(account: AccountRecord, entryId: Long): FeedbinEntryDto? = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/entries/$entryId.json".toHttpUrl().newBuilder()
            .addQueryParameter("mode", "extended")
            .build()
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .get()
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            if (response.code == 404 || response.code == 410) return@executeApiRequest null
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Feedbin entry fetch",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapHttpError,
            )
            SharedJson.json.decodeFromString(FeedbinEntryDto.serializer(), body)
        }
    }

    suspend fun markUnread(account: AccountRecord, entryIds: List<Long>): Set<Long> =
        mutateUnreadEntries(account = account, entryIds = entryIds, markRead = false)

    suspend fun markRead(account: AccountRecord, entryIds: List<Long>): Set<Long> =
        mutateUnreadEntries(account = account, entryIds = entryIds, markRead = true)

    private suspend fun mutateUnreadEntries(
        account: AccountRecord,
        entryIds: List<Long>,
        markRead: Boolean,
    ): Set<Long> = withContext(ioDispatcher) {
        if (entryIds.isEmpty()) return@withContext emptySet()
        val url = "$normalizedBaseUrl/v2/unread_entries.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinUnreadRequest(entryIds))
        executeAuthorizedJsonMutation(
            account = account,
            url = url,
            method = if (markRead) "DELETE" else "POST",
            jsonBody = jsonBody,
            opName = if (markRead) "Feedbin mark read" else "Feedbin mark unread",
        ) { response ->
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin unread mutation")
            if (body.isBlank()) {
                emptySet()
            } else {
                SharedJson.json.decodeFromString(ListSerializer(Long.serializer()), body).toHashSet()
            }
        }
    }

    suspend fun setStarred(
        account: AccountRecord,
        entryId: Long,
        starred: Boolean,
    ) = withContext(ioDispatcher) {
        val url = "$normalizedBaseUrl/v2/starred_entries.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinStarredRequest(listOf(entryId)))
        executeAuthorizedJsonMutation(
            account = account,
            url = url,
            method = if (starred) "POST" else "DELETE",
            jsonBody = jsonBody,
            opName = if (starred) "Feedbin star entry" else "Feedbin unstar entry",
        ) { response ->
            BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
            Unit
        }
    }

    suspend fun createPage(account: AccountRecord, targetUrl: String): FeedbinEntryDto = withContext(ioDispatcher) {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(targetUrl)
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw IllegalArgumentException("Invalid http(s) URL")
        val url = "$normalizedBaseUrl/v2/pages.json".toHttpUrl()
        val jsonBody = SharedJson.json.encodeToString(FeedbinCreatePageRequest(cleanUrl))
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .post(jsonBody.toRequestBody(FEEDBIN_JSON_MEDIA_TYPE))
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Feedbin create page",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapHttpError,
            )
            SharedJson.json.decodeFromString(FeedbinEntryDto.serializer(), body)
        }
    }

    /**
     * Fetches extracted article JSON from Feedbin's external extractor/CDN URL WITHOUT any
     * `Authorization` header.
     */
    suspend fun fetchExtractedContent(extractedUrl: String): FeedbinExtractedFetchResult = withContext(ioDispatcher) {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(extractedUrl)
            ?.toHttpUrlOrNull()
            ?: return@withContext FeedbinExtractedFetchResult.Unavailable
        executeApiRequest(
            key = null,
            buildRequest = {
                Request.Builder()
                    .url(cleanUrl)
                    .get()
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            if (response.code == 401 || response.code == 403 || response.code == 404 || response.code == 410) {
                return@executeApiRequest FeedbinExtractedFetchResult.Expired(response.code)
            }
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "Extracted content fetch",
                maxBytes = maxJsonResponseBytes,
                maxErrorBytes = MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapNonAuthError,
            )
            if (body.isBlank()) {
                return@executeApiRequest FeedbinExtractedFetchResult.Unavailable
            }
            val decoded = runCatching {
                SharedJson.json.decodeFromString(FeedbinExtractedContentDto.serializer(), body)
            }.getOrNull() ?: return@executeApiRequest FeedbinExtractedFetchResult.Unavailable
            FeedbinExtractedFetchResult.Ok(decoded)
        }
    }

    private suspend fun paginateEntries(
        account: AccountRecord,
        initialUrl: HttpUrl,
        maxPages: Int,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)?,
        onPage: (suspend (List<FeedbinEntryDto>) -> Unit)? = null,
    ): FeedbinEntriesPageResult {
        if (maxPages <= 0) {
            return FeedbinEntriesPageResult(entries = emptyList(), nextPageUrl = initialUrl.toString())
        }
        val collected = if (onPage == null) ArrayList<FeedbinEntryDto>() else null
        var loadedCount = 0
        val seenUrls = HashSet<String>()
        var currentUrl: HttpUrl? = initialUrl
        var pageCount = 0
        var cycleDetected = false
        while (currentUrl != null && pageCount < maxPages) {
            val urlKey = currentUrl.toString()
            if (!seenUrls.add(urlKey)) {
                cycleDetected = true
                currentUrl = null
                break
            }
            val (pageEntries, nextUrl) = executeAuthorizedGet(account, currentUrl, "Feedbin entries") { response ->
                val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Feedbin entries")
                val entries = if (body.isBlank()) {
                    emptyList()
                } else {
                    SharedJson.json.decodeFromString(ListSerializer(FeedbinEntryDto.serializer()), body)
                }
                val parsedNext = FeedbinLinkHeaderParser.parseNextSameOriginUrl(
                    linkHeaders = response.headers("Link"),
                    requestUrl = currentUrl!!,
                    baseOrigin = baseHttpUrl,
                )
                entries to parsedNext
            }
            if (onPage != null) {
                onPage(pageEntries)
            } else {
                collected!!.addAll(pageEntries)
            }
            loadedCount += pageEntries.size
            pageCount++
            if (nextUrl != null && nextUrl.toString() in seenUrls) {
                cycleDetected = true
                currentUrl = null
            } else {
                currentUrl = nextUrl
            }
            val progressTotal = if (currentUrl == null) {
                loadedCount
            } else {
                maxOf(loadedCount + DEFAULT_PER_PAGE, loadedCount)
            }
            onProgress?.invoke(loadedCount, progressTotal)
        }
        return FeedbinEntriesPageResult(
            entries = collected ?: emptyList(),
            nextPageUrl = currentUrl?.toString(),
            truncated = currentUrl != null || cycleDetected,
        )
    }

    private suspend fun <T> executeAuthorizedGet(
        account: AccountRecord,
        url: HttpUrl,
        opName: String,
        onSuccess: (Response) -> T,
    ): T {
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        return executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .get()
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            if (!response.isSuccessful) {
                throwHttpError(response, opName, MAX_ERROR_BODY_BYTES, ::mapHttpError)
            }
            onSuccess(response)
        }
    }

    private suspend fun <T> executeAuthorizedJsonMutation(
        account: AccountRecord,
        url: HttpUrl,
        method: String,
        jsonBody: String,
        opName: String,
        onSuccess: (Response) -> T,
    ): T {
        val authHeader = requireBasicAuth(account)
        requireSameOrigin(url)
        return executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                val body = jsonBody.toRequestBody(FEEDBIN_JSON_MEDIA_TYPE)
                val builder = Request.Builder()
                    .url(url)
                    .apply { attachSameOriginAuth(this, url, authHeader) }
                    .header("Accept", "application/json")
                when (method) {
                    "POST" -> builder.post(body)
                    "PATCH" -> builder.patch(body)
                    "DELETE" -> builder.delete(body)
                    else -> builder.method(method, body)
                }
                builder.build()
            },
        ) { response ->
            if (!response.isSuccessful) {
                throwHttpError(response, opName, MAX_ERROR_BODY_BYTES, ::mapHttpError)
            }
            onSuccess(response)
        }
    }

    private suspend fun <T> executeApiRequest(
        key: RateLimitKey?,
        buildRequest: () -> Request,
        onResponse: (Response) -> T,
    ): T = rateLimitExecutor.executeMapped(
        key = key,
        buildRequest = buildRequest,
        callFactory = callFactory,
        retryOn503 = true,
        tooLargeMessage = "Feedbin response too large",
        networkErrorMessage = "Network error contacting Feedbin",
        onResponse = onResponse,
    )

    private fun attachSameOriginAuth(builder: Request.Builder, targetUrl: HttpUrl, authHeader: String) {
        if (targetUrl.isSameOriginAs(baseHttpUrl)) {
            builder.header("Authorization", authHeader)
            builder.withSameOriginTag(baseHttpUrl)
        }
    }

    private fun requireSameOrigin(url: HttpUrl) {
        if (!url.isSameOriginAs(baseHttpUrl)) {
            throw BackendException.PermanentProtocol(400, "Blocked off-origin Feedbin request: ${url.host}")
        }
    }

    private fun requireBasicAuth(account: AccountRecord): String {
        val creds = account.credentials as? AuthCredentials.FeedbinBasic
        val email = creds?.email?.trim().orEmpty()
        val password = creds?.password.orEmpty()
        if (email.isEmpty() || password.isEmpty()) {
            throw BackendException.Unauthorized(401, "Missing Feedbin credentials")
        }
        return Credentials.basic(email, password, StandardCharsets.UTF_8)
    }

    private fun rateLimitKeyFor(account: AccountRecord): RateLimitKey =
        RateLimitKey.forAccount(account, account.serverHost ?: baseHttpUrl.host)

    private fun mapHttpError(statusCode: Int, message: String): BackendException =
        mapStandardHttpError(statusCode, message)

    internal fun mapNonAuthError(statusCode: Int, message: String): BackendException =
        mapCommonHttpError(statusCode, message, unauthorizedCodes = emptySet())

    companion object {
        const val DEFAULT_BASE_URL = "https://api.feedbin.com"
        const val DEFAULT_PER_PAGE = 100
        const val DEFAULT_MAX_ENTRY_PAGES = 20
        const val ENTRIES_BY_IDS_CHUNK_SIZE = 100
        const val MAX_WRITE_IDS_CHUNK_SIZE = 1000
        const val MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
        const val MAX_ERROR_BODY_BYTES = 8 * 1024
    }
}
