package com.epod.reader.backends.readwise

import com.epod.reader.backends.api.SameOriginOnlyTag
import com.epod.common.BoundedResponseReader
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.RateLimitKey
import com.epod.common.ResponseTooLargeException
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.SaveUrlMetadata
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal class ReadwiseReaderApiClient(
    private val callFactory: Call.Factory,
    baseUrl: String = DEFAULT_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rateLimitExecutor: RateLimitExecutor = RateLimitExecutor(),
    private val maxJsonResponseBytes: Int = MAX_JSON_RESPONSE_BYTES,
) {
    private val normalizedBaseUrl = baseUrl.trimEnd('/')
    private val baseHttpUrl = normalizedBaseUrl.toHttpUrl()

    suspend fun verifyToken(rawToken: String): Boolean = withContext(ioDispatcher) {
        val cleanToken = sanitizeToken(rawToken)
        if (cleanToken.isBlank()) return@withContext false

        executeApiRequest(
            key = null,
            buildRequest = {
                Request.Builder()
                    .url("$normalizedBaseUrl/api/v2/auth/")
                    .get()
                    .header("Authorization", formatReadwiseAuthHeader(cleanToken))
                    .build()
            },
        ) { response ->
            when {
                response.code == 204 || response.code == 200 -> true
                response.code == 401 || response.code == 403 -> false
                else -> throw mapHttpError(response.code, "Auth check failed with HTTP ${response.code}")
            }
        }
    }

    suspend fun listDocuments(
        account: AccountRecord,
        location: String? = null,
        category: String? = null,
        tag: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
        pageCursor: String? = null,
    ): ReaderListResponse = withContext(ioDispatcher) {
        val urlBuilder = "$normalizedBaseUrl/api/v3/list/".toHttpUrl().newBuilder()
        if (!location.isNullOrBlank()) urlBuilder.addQueryParameter("location", location)
        if (!category.isNullOrBlank()) urlBuilder.addQueryParameter("category", category)
        if (!tag.isNullOrBlank()) urlBuilder.addQueryParameter("tag", tag)
        if (!updatedAfter.isNullOrBlank()) urlBuilder.addQueryParameter("updatedAfter", updatedAfter)
        if (withHtmlContent) urlBuilder.addQueryParameter("withHtmlContent", "true")
        if (withRawSourceUrl) urlBuilder.addQueryParameter("withRawSourceUrl", "true")
        if (!pageCursor.isNullOrBlank()) urlBuilder.addQueryParameter("pageCursor", pageCursor)

        executeReaderListGet(
            account = account,
            url = urlBuilder.build(),
            opName = "Reader list",
            returnNullOn404 = false,
        )!!
    }

    suspend fun listDocumentsBatch(
        account: AccountRecord,
        location: String? = null,
        category: String? = null,
        tag: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
        startCursor: String? = null,
        maxPages: Int = DEFAULT_MAX_LIST_PAGES,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)? = null,
    ): ReaderPageBatch = paginateBatch(
        startCursor = startCursor,
        maxPages = maxPages,
        onProgress = onProgress,
    ) { cursor ->
        listDocuments(
            account = account,
            location = location,
            category = category,
            tag = tag,
            updatedAfter = updatedAfter,
            withHtmlContent = withHtmlContent,
            withRawSourceUrl = withRawSourceUrl,
            pageCursor = cursor,
        )
    }

    suspend fun listAllDocuments(
        account: AccountRecord,
        location: String? = null,
        category: String? = null,
        tag: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
        maxPages: Int = DEFAULT_MAX_LIST_PAGES,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)? = null,
    ): List<ReaderApiDocument> = listDocumentsBatch(
        account = account,
        location = location,
        category = category,
        tag = tag,
        updatedAfter = updatedAfter,
        withHtmlContent = withHtmlContent,
        withRawSourceUrl = withRawSourceUrl,
        startCursor = null,
        maxPages = maxPages,
        onProgress = onProgress,
    ).documents

    suspend fun fetchDocumentById(
        account: AccountRecord,
        docId: String,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
    ): ReaderApiDocument? = withContext(ioDispatcher) {
        if (docId.isBlank()) return@withContext null
        val urlBuilder = "$normalizedBaseUrl/api/v3/list/".toHttpUrl().newBuilder()
            .addQueryParameter("id", docId)
        if (withHtmlContent) urlBuilder.addQueryParameter("withHtmlContent", "true")
        if (withRawSourceUrl) urlBuilder.addQueryParameter("withRawSourceUrl", "true")

        val parsed = executeReaderListGet(
            account = account,
            url = urlBuilder.build(),
            opName = "Reader fetchDocumentById",
            returnNullOn404 = true,
        ) ?: return@withContext null
        parsed.results.firstOrNull { it.id == docId }
    }

    suspend fun updateDocument(
        account: AccountRecord,
        docId: String,
        readingProgress: Float? = null,
        location: String? = null,
        seen: Boolean? = null,
        tags: List<String>? = null,
    ) = withContext(ioDispatcher) {
        require(docId.isNotBlank()) { "docId must not be blank" }
        val (clampedProgress, normalizedLocation) = sanitizePatchFields(readingProgress, location)
        val normalizedTags = tags?.let(ReadwiseTags::normalizeTagList)
        if (clampedProgress == null && normalizedLocation == null && seen == null && normalizedTags == null) {
            return@withContext
        }

        val token = requireToken(account)
        val payload = ReaderUpdateRequest(
            readingProgress = clampedProgress,
            location = normalizedLocation,
            seen = seen,
            tags = normalizedTags,
        )
        val jsonBody = SharedJson.json.encodeToString(payload)
        val url = "$normalizedBaseUrl/api/v3/update/".toHttpUrl().newBuilder()
            .addPathSegment(docId)
            .addPathSegment("")
            .build()

        executeJsonPatch(account, url, jsonBody, token) { response ->
            if (!response.isSuccessful) {
                val body = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                throw mapHttpError(
                    statusCode = response.code,
                    message = "Reader update failed (HTTP ${response.code}): ${body.take(200)}",
                )
            }
        }
    }

    suspend fun saveDocumentUrl(
        account: AccountRecord,
        url: String,
        location: String = "later",
        metadata: SaveUrlMetadata? = null,
    ): ReaderSaveUrlResponse = withContext(ioDispatcher) {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(url)
            ?.takeUnless {
                it.startsWith("http:///", ignoreCase = true) ||
                    it.startsWith("https:///", ignoreCase = true)
            }
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw IllegalArgumentException("Invalid http(s) URL")
        val normalizedLocation = location.trim().takeIf { it.isNotEmpty() }
        val cleanTitle = PlainTextSanitizer.sanitizeTitle(metadata?.title).takeIf { it.isNotEmpty() }
        val cleanAuthor = PlainTextSanitizer.sanitizeAuthor(metadata?.author).takeIf { it.isNotEmpty() }
        val cleanPublishedDate = metadata?.publishedAtMs?.takeIf { it > 0L }?.let(IsoTimestamps::formatEpochMs)
        val cleanImageUrl = PlainTextSanitizer.sanitizeHttpUrl(metadata?.imageUrl)
            ?.takeUnless {
                it.startsWith("http:///", ignoreCase = true) ||
                    it.startsWith("https:///", ignoreCase = true)
            }
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
        val cleanHtml = metadata?.html
            ?.takeIf { it.isNotBlank() && it.length <= MAX_SAVE_HTML_CHARS }
        val shouldCleanHtml = if (cleanHtml != null && metadata?.shouldCleanHtml == true) true else null
        val token = requireToken(account)
        val payload = ReaderSaveUrlRequest(
            url = cleanUrl,
            location = normalizedLocation,
            html = cleanHtml,
            shouldCleanHtml = shouldCleanHtml,
            title = cleanTitle,
            author = cleanAuthor,
            publishedDate = cleanPublishedDate,
            imageUrl = cleanImageUrl,
        )
        val jsonBody = SharedJson.json.encodeToString(payload)
        val saveUrl = "$normalizedBaseUrl/api/v3/save/".toHttpUrl()

        val (statusCode, saved) = executeJsonPost(account, saveUrl, jsonBody, token) { response ->
            if (!response.isSuccessful) {
                val errBody = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                throw mapHttpError(
                    statusCode = response.code,
                    message = "Reader save failed (HTTP ${response.code}): ${errBody.take(200)}",
                )
            }
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "Reader save response")
            val decoded = SharedJson.json.decodeFromString(ReaderSaveUrlResponse.serializer(), body)
            response.code to decoded
        }
        if (statusCode == 200 && normalizedLocation != null && saved.id.isNotBlank()) {
            updateDocument(account = account, docId = saved.id, location = normalizedLocation)
        }
        saved
    }

    suspend fun bulkUpdateDocuments(
        account: AccountRecord,
        updates: List<ReaderBulkUpdateItem>,
    ): BulkMutationOutcome = withContext(ioDispatcher) {
        val sanitized = updates.mapNotNull { item ->
            val cleanId = item.id.trim()
            if (cleanId.isEmpty()) return@mapNotNull null
            val (clampedProgress, normalizedLocation) = sanitizePatchFields(item.readingProgress, item.location)
            if (item.seen == null && normalizedLocation == null && clampedProgress == null) {
                return@mapNotNull null
            }
            ReaderBulkUpdateItem(
                id = cleanId,
                seen = item.seen,
                location = normalizedLocation,
                readingProgress = clampedProgress,
            )
        }
        if (sanitized.isEmpty()) return@withContext BulkMutationOutcome()

        val token = requireToken(account)
        val url = "$normalizedBaseUrl/api/v3/bulk_update/".toHttpUrl()
        val succeededIds = LinkedHashSet<String>()
        val permanentFailedIds = LinkedHashSet<String>()
        val transientFailedIds = LinkedHashSet<String>()

        for (chunk in sanitized.chunked(BULK_UPDATE_CHUNK_SIZE)) {
            val chunkIds = chunk.mapTo(LinkedHashSet()) { it.id }
            try {
                val payload = ReaderBulkUpdateRequest(updates = chunk)
                val jsonBody = SharedJson.json.encodeToString(payload)
                val fallbackToSingleUpdates = executeJsonPatch(account, url, jsonBody, token) { response ->
                    when {
                        response.code == 207 -> {
                            val body = BoundedResponseReader.readUtf8(
                                body = response.body,
                                maxBytes = maxJsonResponseBytes,
                                label = "Reader bulk_update response",
                            )
                            parseMultiStatusOutcome(
                                body = body,
                                chunkIds = chunkIds,
                                succeededIds = succeededIds,
                                permanentFailedIds = permanentFailedIds,
                                transientFailedIds = transientFailedIds,
                            )
                            false
                        }
                        response.isSuccessful -> {
                            succeededIds.addAll(chunkIds)
                            false
                        }
                        response.code == 400 ||
                            response.code == 404 ||
                            response.code == 405 ||
                            response.code == 422 -> true
                        else -> {
                            val body = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                            throw mapHttpError(
                                statusCode = response.code,
                                message = "Reader bulk_update failed (HTTP ${response.code}): ${body.take(200)}",
                            )
                        }
                    }
                }
                if (fallbackToSingleUpdates) {
                    for (item in chunk) {
                        if (item.id in succeededIds || item.id in permanentFailedIds) continue
                        try {
                            updateDocument(
                                account = account,
                                docId = item.id,
                                readingProgress = item.readingProgress,
                                location = item.location,
                                seen = item.seen,
                            )
                            succeededIds.add(item.id)
                        } catch (err: CancellationException) {
                            throw err
                        } catch (err: BackendException.Unauthorized) {
                            throw err
                        } catch (err: BackendException.RateLimited) {
                            throw err
                        } catch (err: BackendException.PermanentProtocol) {
                            permanentFailedIds.add(item.id)
                        } catch (_: BackendException) {
                            transientFailedIds.add(item.id)
                        } catch (_: IOException) {
                            transientFailedIds.add(item.id)
                        }
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                throw err
            } catch (err: BackendException.RateLimited) {
                throw err
            } catch (_: BackendException.PermanentProtocol) {
                for (item in chunk) {
                    if (item.id in succeededIds || item.id in permanentFailedIds) continue
                    try {
                        updateDocument(
                            account = account,
                            docId = item.id,
                            readingProgress = item.readingProgress,
                            location = item.location,
                            seen = item.seen,
                        )
                        succeededIds.add(item.id)
                    } catch (err: CancellationException) {
                        throw err
                    } catch (err: BackendException.Unauthorized) {
                        throw err
                    } catch (err: BackendException.RateLimited) {
                        throw err
                    } catch (_: BackendException.PermanentProtocol) {
                        permanentFailedIds.add(item.id)
                    } catch (_: BackendException) {
                        transientFailedIds.add(item.id)
                    } catch (_: IOException) {
                        transientFailedIds.add(item.id)
                    }
                }
            } catch (_: BackendException) {
                for (id in chunkIds) {
                    if (id !in succeededIds && id !in permanentFailedIds) {
                        transientFailedIds.add(id)
                    }
                }
            } catch (_: IOException) {
                for (id in chunkIds) {
                    if (id !in succeededIds && id !in permanentFailedIds) {
                        transientFailedIds.add(id)
                    }
                }
            }
        }

        BulkMutationOutcome(
            succeededRemoteIds = succeededIds,
            permanentFailedRemoteIds = permanentFailedIds,
            transientFailedRemoteIds = transientFailedIds,
        )
    }

    private fun parseMultiStatusOutcome(
        body: String,
        chunkIds: Set<String>,
        succeededIds: MutableSet<String>,
        permanentFailedIds: MutableSet<String>,
        transientFailedIds: MutableSet<String>,
    ) {
        val handledInChunk = HashSet<String>()
        if (body.isNotBlank()) {
            val rootObj = runCatching { SharedJson.json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            val resultsArray = (rootObj?.get("results") as? JsonArray)
                ?: (rootObj?.get("items") as? JsonArray)
            if (resultsArray != null) {
                for (el in resultsArray) {
                    val obj = el as? JsonObject ?: continue
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
                    if (id !in chunkIds) continue
                    val success = (obj["success"] as? JsonPrimitive)?.booleanOrNull
                        ?: (obj["ok"] as? JsonPrimitive)?.booleanOrNull
                    val status = (obj["status"] as? JsonPrimitive)?.intOrNull
                        ?: (obj["status_code"] as? JsonPrimitive)?.intOrNull
                        ?: (obj["code"] as? JsonPrimitive)?.intOrNull
                    val hasErrorField = obj["error"] != null && obj["error"] !is JsonNull
                    if (status == 401 || status == 403) {
                        throw BackendException.Unauthorized(status, "Readwise bulk_update returned $status for $id")
                    }
                    handledInChunk.add(id)
                    when {
                        success == true || (success == null && status != null && status in 200..299 && !hasErrorField) -> {
                            succeededIds.add(id)
                        }
                        status != null && status in PERMANENT_HTTP_CODES -> {
                            permanentFailedIds.add(id)
                        }
                        else -> {
                            transientFailedIds.add(id)
                        }
                    }
                }
            }
        }
        for (id in chunkIds) {
            if (id !in handledInChunk) {
                transientFailedIds.add(id)
            }
        }
    }

    private fun sanitizePatchFields(
        readingProgress: Float?,
        location: String?,
    ): Pair<Float?, String?> {
        val clampedProgress = readingProgress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
        val normalizedLocation = location?.trim()?.takeIf { it.isNotEmpty() }
        return clampedProgress to normalizedLocation
    }

    private suspend fun executeReaderListGet(
        account: AccountRecord,
        url: HttpUrl,
        opName: String,
        returnNullOn404: Boolean,
    ): ReaderListResponse? {
        val token = requireToken(account)
        return executeApiRequest(
            key = rateLimitKeyFor(account),
            buildRequest = {
                Request.Builder()
                    .url(url)
                    .get()
                    .header("Authorization", formatReadwiseAuthHeader(token))
                    .header("Accept", "application/json")
                    .build()
            },
        ) { response ->
            if (returnNullOn404 && response.code == 404) return@executeApiRequest null
            if (!response.isSuccessful) {
                val errBody = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                throw mapHttpError(
                    statusCode = response.code,
                    message = "$opName failed (HTTP ${response.code}): ${errBody.take(200)}",
                )
            }
            val body = BoundedResponseReader.readUtf8(response.body, maxJsonResponseBytes, "$opName response")
            SharedJson.json.decodeFromString(ReaderListResponse.serializer(), body)
        }
    }

    private suspend fun <T> executeJsonPost(
        account: AccountRecord,
        url: HttpUrl,
        jsonBody: String,
        token: String,
        onResponse: (Response) -> T,
    ): T = executeApiRequest(
        key = rateLimitKeyFor(account),
        buildRequest = {
            Request.Builder()
                .url(url)
                .post(jsonBody.toRequestBody(READWISE_JSON_MEDIA_TYPE))
                .header("Authorization", formatReadwiseAuthHeader(token))
                .header("Accept", "application/json")
                .build()
        },
        onResponse = onResponse,
    )

    private suspend fun <T> executeJsonPatch(
        account: AccountRecord,
        url: HttpUrl,
        jsonBody: String,
        token: String,
        onResponse: (Response) -> T,
    ): T = executeApiRequest(
        key = rateLimitKeyFor(account),
        buildRequest = {
            Request.Builder()
                .url(url)
                .patch(jsonBody.toRequestBody(READWISE_JSON_MEDIA_TYPE))
                .header("Authorization", formatReadwiseAuthHeader(token))
                .header("Accept", "application/json")
                .build()
        },
        onResponse = onResponse,
    )

    private suspend fun <T> executeApiRequest(
        key: RateLimitKey?,
        buildRequest: () -> Request,
        onResponse: (Response) -> T,
    ): T {
        return try {
            rateLimitExecutor.execute(
                key = key,
                buildRequest = {
                    buildRequest().newBuilder()
                        .tag(
                            SameOriginOnlyTag::class.java,
                            SameOriginOnlyTag(baseHttpUrl.scheme, baseHttpUrl.host, baseHttpUrl.port),
                        )
                        .build()
                },
                callFactory = callFactory,
                onResponse = onResponse,
            )
        } catch (err: BackendException) {
            throw err
        } catch (err: ResponseTooLargeException) {
            throw BackendException.PermanentProtocol(413, err.message ?: "Readwise response too large")
        } catch (err: IOException) {
            throw BackendException.Network(err.message ?: "Network error contacting Readwise", err)
        }
    }

    private fun rateLimitKeyFor(account: AccountRecord): RateLimitKey =
        RateLimitKey.of(
            provider = ProviderType.READWISE,
            serverHost = account.serverHost ?: baseHttpUrl.host,
            accountId = account.id,
        )

    private fun requireToken(account: AccountRecord): String {
        val raw = (account.credentials as? AuthCredentials.ReadwiseToken)?.token
            ?.let(::sanitizeToken)
            ?.takeIf { it.isNotBlank() }
        return raw ?: throw BackendException.Unauthorized(401, "Missing Readwise access token")
    }

    private fun mapHttpError(statusCode: Int, message: String): BackendException =
        when {
            statusCode == 401 || statusCode == 403 -> BackendException.Unauthorized(statusCode, message)
            statusCode == 429 -> BackendException.RateLimited(null, message)
            statusCode in 400..499 -> BackendException.PermanentProtocol(statusCode, message)
            statusCode >= 500 -> BackendException.TransientServer(statusCode, message)
            else -> BackendException.PermanentProtocol(statusCode, message)
        }

    companion object {
        const val DEFAULT_BASE_URL = "https://readwise.io"
        const val BULK_UPDATE_CHUNK_SIZE = 50
        const val READWISE_PAGE_SIZE = 100
        const val DEFAULT_MAX_LIST_PAGES = 50
        const val MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
        const val MAX_ERROR_BODY_BYTES = 8 * 1024
        const val MAX_SAVE_HTML_CHARS = 2_000_000
        private val PERMANENT_HTTP_CODES = setOf(400, 404, 410, 422)

        suspend fun paginateBatch(
            startCursor: String?,
            maxPages: Int,
            onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)?,
            fetchPage: suspend (pageCursor: String?) -> ReaderListResponse,
        ): ReaderPageBatch {
            val normalizedStart = startCursor?.trim()?.takeIf { it.isNotEmpty() }
            if (maxPages <= 0) {
                return ReaderPageBatch(
                    documents = emptyList(),
                    nextPageCursor = normalizedStart,
                    reportedTotal = 0,
                )
            }
            val collected = ArrayList<ReaderApiDocument>()
            val seenCursors = HashSet<String>()
            var cursor: String? = normalizedStart
            if (cursor != null) {
                seenCursors.add(cursor)
            }
            var pageCount = 0
            var reportedTotal = 0
            var cycleDetected = false
            val maxBoundedItems = maxPages.toLong()
                .times(READWISE_PAGE_SIZE)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()

            while (pageCount < maxPages) {
                val page = fetchPage(cursor)
                collected.addAll(page.results)
                if (page.count > reportedTotal) {
                    reportedTotal = page.count
                }
                val rawNext = page.nextPageCursor
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val next = if (rawNext != null) {
                    if (seenCursors.add(rawNext)) {
                        rawNext
                    } else {
                        cycleDetected = true
                        null
                    }
                } else {
                    null
                }
                val progressTotal = if (normalizedStart != null && next == null) {
                    collected.size
                } else {
                    minOf(reportedTotal, maxBoundedItems)
                }
                onProgress?.invoke(collected.size, maxOf(progressTotal, collected.size))
                cursor = next
                pageCount++
                if (cursor == null) break
            }

            return ReaderPageBatch(
                documents = collected,
                nextPageCursor = cursor,
                reportedTotal = reportedTotal,
                truncated = cursor != null || cycleDetected,
            )
        }
    }
}
