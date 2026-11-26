package com.epod.reader.api

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody

data class ReaderPageBatch(
    val documents: List<ReaderApiDocument>,
    val nextPageCursor: String?,
    val reportedTotal: Int,
)

data class RangeBytesResult(
    val statusCode: Int,
    val bytes: ByteArray,
    val totalLength: Long? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RangeBytesResult) return false
        return statusCode == other.statusCode &&
            totalLength == other.totalLength &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + (totalLength?.hashCode() ?: 0)
        return result
    }
}

interface ReaderApi {
    suspend fun verifyToken(token: String? = null): Boolean

    suspend fun listDocuments(
        location: String? = null,
        category: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
        pageCursor: String? = null,
    ): ReaderListResponse

    suspend fun listDocumentsBatch(
        location: String? = null,
        category: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
        startCursor: String? = null,
        maxPages: Int = 1,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)? = null,
    ): ReaderPageBatch

    suspend fun listAllDocuments(
        location: String? = null,
        category: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
        maxPages: Int = 50,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)? = null,
    ): List<ReaderApiDocument>

    suspend fun fetchDocumentById(
        docId: String,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
    ): ReaderApiDocument?

    suspend fun updateDocument(
        docId: String,
        readingProgress: Float? = null,
        location: String? = null,
        seen: Boolean? = null,
        tags: List<String>? = null,
    )

    suspend fun bulkUpdateDocuments(
        updates: List<ReaderBulkUpdateItem>,
    ): BulkUpdateOutcome

    suspend fun saveDocumentUrl(
        url: String,
        location: String = "later",
    ): ReaderSaveUrlResponse

    suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int = MAX_ASSET_BYTES,
        includeAuth: Boolean = true,
    ): ByteArray

    suspend fun fetchRangeBytes(
        url: String,
        rangeHeader: String,
        maxBytes: Int = MAX_RANGE_BYTES,
        includeAuth: Boolean = false,
    ): RangeBytesResult? = null

    suspend fun <T> streamRemoteAsset(
        url: String,
        includeAuth: Boolean = false,
        acceptHeader: String? = null,
        block: (InputStream) -> T,
    ): T = fetchRawBytes(
        url = url,
        maxBytes = 64 * 1024 * 1024,
        includeAuth = includeAuth,
    ).inputStream().use(block)

    suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File = File(destFile.parentFile, "${destFile.name}.part"),
        maxBytes: Long = MAX_EPUB_DOWNLOAD_BYTES,
        includeAuth: Boolean = true,
        acceptHeader: String? = null,
    ): File

    companion object {
        const val MAX_ASSET_BYTES = 20 * 1024 * 1024
        const val MAX_RANGE_BYTES = 2 * 1024 * 1024
        const val MAX_EPUB_DOWNLOAD_BYTES = 256L * 1024L * 1024L
        const val READWISE_PAGE_SIZE = 100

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
                val next = page.nextPageCursor
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.takeIf { seenCursors.add(it) }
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
            )
        }
    }
}

class ReadwiseReaderApiClient(
    private val callFactory: Call.Factory,
    private val authStore: TokenStorage,
    baseUrl: String = DEFAULT_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxRateLimitRetries: Int = 3,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val maxRetryAfterMs: Long = DEFAULT_MAX_RETRY_AFTER_MS,
    private val maxJsonResponseBytes: Int = MAX_JSON_RESPONSE_BYTES,
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
) : ReaderApi {

    private val normalizedBaseUrl = baseUrl.trimEnd('/')
    private val baseHttpUrl = normalizedBaseUrl.toHttpUrl()

    override suspend fun verifyToken(token: String?): Boolean = withContext(ioDispatcher) {
        val resolvedToken = (token ?: authStore.currentToken)
            ?.let(TokenStorage::sanitizeToken)
            ?.takeIf { it.isNotBlank() }
            ?: return@withContext false

        val request = Request.Builder()
            .url("$normalizedBaseUrl/api/v2/auth/")
            .get()
            .header("Authorization", TokenStorage.formatAuthHeader(resolvedToken))
            .build()

        executeWithRateLimitRetry(request).use { response ->
            when {
                response.code == 204 || response.code == 200 -> true
                response.code == 401 || response.code == 403 -> false
                else -> throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Auth check failed with HTTP ${response.code}",
                )
            }
        }
    }

    override suspend fun listDocuments(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        pageCursor: String?,
    ): ReaderListResponse = withContext(ioDispatcher) {
        val urlBuilder = "$normalizedBaseUrl/api/v3/list/".toHttpUrl().newBuilder()
        if (!location.isNullOrBlank()) urlBuilder.addQueryParameter("location", location)
        if (!category.isNullOrBlank()) urlBuilder.addQueryParameter("category", category)
        if (!updatedAfter.isNullOrBlank()) urlBuilder.addQueryParameter("updatedAfter", updatedAfter)
        if (withHtmlContent) urlBuilder.addQueryParameter("withHtmlContent", "true")
        if (withRawSourceUrl) urlBuilder.addQueryParameter("withRawSourceUrl", "true")
        if (!pageCursor.isNullOrBlank()) urlBuilder.addQueryParameter("pageCursor", pageCursor)

        executeReaderListGet(
            url = urlBuilder.build(),
            opName = "Reader list",
            returnNullOn404 = false,
        )!!
    }

    override suspend fun listDocumentsBatch(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        startCursor: String?,
        maxPages: Int,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)?,
    ): ReaderPageBatch = ReaderApi.paginateBatch(
        startCursor = startCursor,
        maxPages = maxPages,
        onProgress = onProgress,
    ) { cursor ->
        listDocuments(
            location = location,
            category = category,
            updatedAfter = updatedAfter,
            withHtmlContent = withHtmlContent,
            withRawSourceUrl = withRawSourceUrl,
            pageCursor = cursor,
        )
    }

    override suspend fun listAllDocuments(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        maxPages: Int,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)?,
    ): List<ReaderApiDocument> = listDocumentsBatch(
        location = location,
        category = category,
        updatedAfter = updatedAfter,
        withHtmlContent = withHtmlContent,
        withRawSourceUrl = withRawSourceUrl,
        startCursor = null,
        maxPages = maxPages,
        onProgress = onProgress,
    ).documents

    override suspend fun fetchDocumentById(
        docId: String,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
    ): ReaderApiDocument? = withContext(ioDispatcher) {
        if (docId.isBlank()) return@withContext null
        val urlBuilder = "$normalizedBaseUrl/api/v3/list/".toHttpUrl().newBuilder()
            .addQueryParameter("id", docId)
        if (withHtmlContent) urlBuilder.addQueryParameter("withHtmlContent", "true")
        if (withRawSourceUrl) urlBuilder.addQueryParameter("withRawSourceUrl", "true")

        val parsed = executeReaderListGet(
            url = urlBuilder.build(),
            opName = "Reader fetchDocumentById",
            returnNullOn404 = true,
        ) ?: return@withContext null
        parsed.results.firstOrNull { it.id == docId } ?: parsed.results.firstOrNull()
    }

    override suspend fun updateDocument(
        docId: String,
        readingProgress: Float?,
        location: String?,
        seen: Boolean?,
        tags: List<String>?,
    ) = withContext(ioDispatcher) {
        require(docId.isNotBlank()) { "docId must not be blank" }
        val (clampedProgress, normalizedLocation) = sanitizePatchFields(readingProgress, location)
        val normalizedTags = tags?.let(ReadwiseTags::normalizeTagList)
        if (clampedProgress == null && normalizedLocation == null && seen == null && normalizedTags == null) {
            return@withContext
        }

        val token = authStore.requireToken()
        val payload = ReaderUpdateRequest(
            readingProgress = clampedProgress,
            location = normalizedLocation,
            seen = seen,
            tags = normalizedTags,
        )
        val jsonBody = ReadwiseJson.encodeToString(payload)
        val url = "$normalizedBaseUrl/api/v3/update/".toHttpUrl().newBuilder()
            .addPathSegment(docId)
            .addPathSegment("")
            .build()

        executeJsonPatch(url, jsonBody, token) { response ->
            if (!response.isSuccessful) {
                val body = readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Reader update failed (HTTP ${response.code}): ${body.take(200)}",
                )
            }
        }
    }

    override suspend fun saveDocumentUrl(
        url: String,
        location: String,
    ): ReaderSaveUrlResponse = withContext(ioDispatcher) {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(url)
            ?.takeUnless {
                it.startsWith("http:///", ignoreCase = true) ||
                    it.startsWith("https:///", ignoreCase = true)
            }
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw IllegalArgumentException("Invalid http(s) URL")
        val normalizedLocation = location.trim().takeIf { it.isNotEmpty() }
        val token = authStore.requireToken()
        val payload = ReaderSaveUrlRequest(
            url = cleanUrl,
            location = normalizedLocation,
        )
        val jsonBody = ReadwiseJson.encodeToString(payload)
        val saveUrl = "$normalizedBaseUrl/api/v3/save/".toHttpUrl()

        val (statusCode, saved) = executeJsonPost(saveUrl, jsonBody, token) { response ->
            if (!response.isSuccessful) {
                val errBody = readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Reader save failed (HTTP ${response.code}): ${errBody.take(200)}",
                )
            }
            val body = readBoundedUtf8(response.body, maxJsonResponseBytes)
            val decoded = ReadwiseJson.decodeFromString(ReaderSaveUrlResponse.serializer(), body)
            response.code to decoded
        }
        if (statusCode == 200 && normalizedLocation != null && saved.id.isNotBlank()) {
            updateDocument(docId = saved.id, location = normalizedLocation)
        }
        saved
    }

    override suspend fun bulkUpdateDocuments(
        updates: List<ReaderBulkUpdateItem>,
    ): BulkUpdateOutcome = withContext(ioDispatcher) {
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
        if (sanitized.isEmpty()) return@withContext BulkUpdateOutcome()

        val token = authStore.requireToken()
        val url = "$normalizedBaseUrl/api/v3/bulk_update/".toHttpUrl()
        val succeededIds = LinkedHashSet<String>()
        val permanentFailedIds = LinkedHashSet<String>()
        val transientFailedIds = LinkedHashSet<String>()

        for (chunk in sanitized.chunked(BULK_UPDATE_CHUNK_SIZE)) {
            val chunkIds = chunk.mapTo(LinkedHashSet()) { it.id }
            try {
                val payload = ReaderBulkUpdateRequest(updates = chunk)
                val jsonBody = ReadwiseJson.encodeToString(payload)
                val fallbackToSingleUpdates = executeJsonPatch(url, jsonBody, token) { response ->
                    when {
                        response.code == 207 -> {
                            val body = readBoundedUtf8(response.body, maxJsonResponseBytes)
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
                        response.code == 404 || response.code == 405 -> true
                        else -> {
                            val body = readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                            throw ReadwiseApiException(
                                statusCode = response.code,
                                message = "Reader bulk_update failed (HTTP ${response.code}): ${body.take(200)}",
                            )
                        }
                    }
                }
                if (fallbackToSingleUpdates) {
                    for (item in chunk) {
                        try {
                            updateDocument(
                                docId = item.id,
                                readingProgress = item.readingProgress,
                                location = item.location,
                                seen = item.seen,
                            )
                            succeededIds.add(item.id)
                        } catch (err: CancellationException) {
                            throw err
                        } catch (err: ReadwiseApiException) {
                            if (err.statusCode in PERMANENT_HTTP_CODES) {
                                permanentFailedIds.add(item.id)
                            } else {
                                transientFailedIds.add(item.id)
                            }
                        } catch (_: IOException) {
                            transientFailedIds.add(item.id)
                        }
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (_: ReadwiseApiException) {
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

        BulkUpdateOutcome(
            succeededIds = succeededIds,
            permanentFailedIds = permanentFailedIds,
            transientFailedIds = transientFailedIds,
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
            val rootObj = runCatching { ReadwiseJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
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
                    val hasErrorField = obj["error"] != null && obj["error"] !is kotlinx.serialization.json.JsonNull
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
        url: okhttp3.HttpUrl,
        opName: String,
        returnNullOn404: Boolean,
    ): ReaderListResponse? {
        val token = authStore.requireToken()
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", TokenStorage.formatAuthHeader(token))
            .header("Accept", "application/json")
            .build()

        return executeWithRateLimitRetry(request).use { response ->
            if (returnNullOn404 && response.code == 404) return@use null
            if (!response.isSuccessful) {
                val errBody = readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "$opName failed (HTTP ${response.code}): ${errBody.take(200)}",
                )
            }
            val body = readBoundedUtf8(response.body, maxJsonResponseBytes)
            ReadwiseJson.decodeFromString(ReaderListResponse.serializer(), body)
        }
    }

    private fun readBoundedUtf8(body: ResponseBody?, maxBytes: Int): String =
        String(
            readBoundedBytes(body = body, maxBytes = maxBytes, label = "JSON response"),
            StandardCharsets.UTF_8,
        )

    private fun readBoundedBytes(body: ResponseBody?, maxBytes: Int, label: String): ByteArray {
        if (body == null) return ByteArray(0)
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw IOException("$label exceeds max size ($contentLength > $maxBytes)")
        }
        return body.byteStream().use { input ->
            val out = ByteArrayOutputStream(
                if (contentLength in 1..262_144) contentLength.toInt() else 4_096,
            )
            val buf = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IOException("$label stream exceeded max size ($maxBytes)")
                }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun readTruncatedUtf8(body: ResponseBody?, maxBytes: Int): String {
        if (body == null || maxBytes <= 0) return ""
        return runCatching {
            body.byteStream().use { input ->
                val out = ByteArrayOutputStream(minOf(maxBytes, 1_024))
                val buf = ByteArray(minOf(maxBytes, 4_096))
                var remaining = maxBytes
                while (remaining > 0) {
                    val read = input.read(buf, 0, minOf(buf.size, remaining))
                    if (read < 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                }
                out.toString(StandardCharsets.UTF_8.name())
            }
        }.getOrDefault("")
    }

    private suspend fun <T> executeJsonPost(
        url: okhttp3.HttpUrl,
        jsonBody: String,
        token: String,
        onResponse: (okhttp3.Response) -> T,
    ): T = executeJsonRequest(
        method = "POST",
        url = url,
        jsonBody = jsonBody,
        token = token,
        onResponse = onResponse,
    )

    private suspend fun <T> executeJsonPatch(
        url: okhttp3.HttpUrl,
        jsonBody: String,
        token: String,
        onResponse: (okhttp3.Response) -> T,
    ): T = executeJsonRequest(
        method = "PATCH",
        url = url,
        jsonBody = jsonBody,
        token = token,
        onResponse = onResponse,
    )

    private suspend fun <T> executeJsonRequest(
        method: String,
        url: okhttp3.HttpUrl,
        jsonBody: String,
        token: String,
        onResponse: (okhttp3.Response) -> T,
    ): T {
        val request = Request.Builder()
            .url(url)
            .method(method, jsonBody.toRequestBody(READWISE_JSON_MEDIA_TYPE))
            .header("Authorization", TokenStorage.formatAuthHeader(token))
            .header("Accept", "application/json")
            .build()
        return executeWithRateLimitRetry(request).use(onResponse)
    }

    override suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int,
        includeAuth: Boolean,
    ): ByteArray = withContext(ioDispatcher) {
        val parsedUrl = url.toHttpUrl()
        val builder = Request.Builder().url(parsedUrl).get()
        if (includeAuth) {
            maybeAttachReadwiseAuth(builder, parsedUrl)
        }

        executeWithRateLimitRetry(builder.build()).use { response ->
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Asset GET failed (HTTP ${response.code}) for $url",
                )
            }
            val body = response.body ?: throw IOException("Empty response body for $url")
            readBoundedBytes(body = body, maxBytes = maxBytes, label = "Asset")
        }
    }

    override suspend fun fetchRangeBytes(
        url: String,
        rangeHeader: String,
        maxBytes: Int,
        includeAuth: Boolean,
    ): RangeBytesResult? = withContext(ioDispatcher) {
        val parsedUrl = url.toHttpUrl()
        val builder = Request.Builder()
            .url(parsedUrl)
            .get()
            .header("Range", rangeHeader)
        if (includeAuth) {
            maybeAttachReadwiseAuth(builder, parsedUrl)
        }

        executeWithRateLimitRetry(builder.build()).use { response ->
            if (response.code == 416) {
                return@use null
            }
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Range GET failed (HTTP ${response.code}) for $url",
                )
            }
            val body = response.body ?: return@use null
            val boundedCap = if (response.code == 200) {
                minOf(maxBytes, MAX_RANGE_200_FALLBACK_BYTES)
            } else {
                maxBytes
            }
            val contentLength = body.contentLength()
            if (contentLength > boundedCap) {
                if (response.code == 200) return@use null
                throw IOException("Range response exceeds max size ($contentLength > $boundedCap)")
            }
            val bytes = readBoundedBytesOrNull(body = body, maxBytes = boundedCap)
                ?: if (response.code == 200) return@use null else throw IOException("Range stream exceeded max size ($boundedCap)")
            val totalLength = when (response.code) {
                206 -> parseContentRangeTotal(response.header("Content-Range"))
                200 -> bytes.size.toLong()
                else -> null
            }
            RangeBytesResult(
                statusCode = response.code,
                bytes = bytes,
                totalLength = totalLength,
            )
        }
    }

    private fun readBoundedBytesOrNull(body: ResponseBody, maxBytes: Int): ByteArray? {
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) return null
        return body.byteStream().use { input ->
            val out = ByteArrayOutputStream(
                if (contentLength in 1..262_144) contentLength.toInt() else 4_096,
            )
            val buf = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    override suspend fun <T> streamRemoteAsset(
        url: String,
        includeAuth: Boolean,
        acceptHeader: String?,
        block: (InputStream) -> T,
    ): T = withContext(ioDispatcher) {
        val parsedUrl = url.toHttpUrl()
        val builder = Request.Builder().url(parsedUrl).get()
        if (includeAuth) {
            maybeAttachReadwiseAuth(builder, parsedUrl)
        }
        if (!acceptHeader.isNullOrBlank()) {
            builder.header("Accept", acceptHeader)
        }

        executeWithRateLimitRetry(builder.build()).use { response ->
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Asset stream GET failed (HTTP ${response.code}) for $url",
                )
            }
            val body = response.body ?: throw IOException("Empty response body for $url")
            body.byteStream().use(block)
        }
    }

    override suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File,
        maxBytes: Long,
        includeAuth: Boolean,
        acceptHeader: String?,
    ): File = withContext(ioDispatcher) {
        destFile.parentFile?.mkdirs()
        resumePartFile.parentFile?.mkdirs()

        val existingBytes = if (resumePartFile.exists()) resumePartFile.length().coerceAtLeast(0L) else 0L
        if (existingBytes > maxBytes) {
            resumePartFile.delete()
            throw IOException("Partial download exceeds max size ($existingBytes > $maxBytes)")
        }
        val parsedUrl = url.toHttpUrl()
        val requestBuilder = Request.Builder().url(parsedUrl).get()
        if (includeAuth) {
            maybeAttachReadwiseAuth(requestBuilder, parsedUrl)
        }
        if (!acceptHeader.isNullOrBlank()) {
            requestBuilder.header("Accept", acceptHeader)
        }
        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        executeWithRateLimitRetry(requestBuilder.build()).use { response ->
            if (response.code == 416 && existingBytes > 0L) {
                // Range not satisfiable: reset partial file and retry clean GET
                resumePartFile.delete()
                return@withContext downloadToFile(
                    url = url,
                    destFile = destFile,
                    resumePartFile = resumePartFile,
                    maxBytes = maxBytes,
                    includeAuth = includeAuth,
                    acceptHeader = acceptHeader,
                )
            }
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Download failed (HTTP ${response.code}) for $url",
                )
            }
            val appendMode = response.code == 206 && existingBytes > 0L
            val baseBytes = if (appendMode) existingBytes else 0L
            val body = response.body ?: throw IOException("Empty download body")
            val contentLength = body.contentLength()
            if (contentLength > 0L && baseBytes + contentLength > maxBytes) {
                resumePartFile.delete()
                throw IOException("Download exceeds max size (${baseBytes + contentLength} > $maxBytes)")
            }
            var overflowed = false
            body.byteStream().use { input ->
                FileOutputStream(resumePartFile, appendMode).use { fos ->
                    val buffer = ByteArray(16_384)
                    var written = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (baseBytes + written > maxBytes) {
                            overflowed = true
                            break
                        }
                        fos.write(buffer, 0, read)
                    }
                    if (!overflowed) {
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                }
            }
            if (overflowed) {
                resumePartFile.delete()
                throw IOException("Download stream exceeded max size ($maxBytes)")
            }
        }

        if (destFile.exists()) {
            destFile.delete()
        }
        if (!resumePartFile.renameTo(destFile)) {
            resumePartFile.copyTo(destFile, overwrite = true)
            resumePartFile.delete()
        }
        destFile
    }

    private fun maybeAttachReadwiseAuth(builder: Request.Builder, targetUrl: okhttp3.HttpUrl) {
        val lowerHost = targetUrl.host.lowercase()
        val isSameOrigin = lowerHost == baseHttpUrl.host.lowercase() &&
            targetUrl.port == baseHttpUrl.port &&
            targetUrl.scheme == baseHttpUrl.scheme
        val isReadwiseDomain = targetUrl.scheme == "https" &&
            targetUrl.port == 443 &&
            (lowerHost == "readwise.io" || lowerHost.endsWith(".readwise.io"))
        if (isSameOrigin || isReadwiseDomain) {
            authStore.currentToken?.takeIf { it.isNotBlank() }?.let { token ->
                builder.header("Authorization", TokenStorage.formatAuthHeader(token))
            }
        }
    }

    private suspend fun executeWithRateLimitRetry(request: Request): okhttp3.Response {
        var attempt = 0
        while (true) {
            val response = callFactory.newCall(request).execute()
            if (response.code != 429 || attempt >= maxRateLimitRetries) {
                return response
            }
            val retryAfterHeader = response.header("Retry-After")?.trim()
            response.close()
            val retrySeconds = retryAfterHeader?.toLongOrNull()
            val delayMs = if (retrySeconds != null && retrySeconds >= 0L) {
                (retrySeconds * 1_000L).coerceIn(100L, maxRetryAfterMs)
            } else {
                (5_000L shl attempt).coerceIn(100L, maxBackoffMs)
            }
            attempt++
            sleepFn(delayMs)
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://readwise.io"
        const val BULK_UPDATE_CHUNK_SIZE = 50
        const val MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
        const val MAX_ERROR_BODY_BYTES = 8 * 1024
        const val MAX_RANGE_200_FALLBACK_BYTES = 1024 * 1024
        const val DEFAULT_MAX_BACKOFF_MS = 65_000L
        const val DEFAULT_MAX_RETRY_AFTER_MS = 120_000L
        private val PERMANENT_HTTP_CODES = setOf(400, 404, 410, 422)

        internal fun parseContentRangeTotal(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val slashIdx = header.lastIndexOf('/')
            if (slashIdx < 0) return null
            val totalPart = header.substring(slashIdx + 1).trim()
            if (totalPart == "*") return null
            return totalPart.toLongOrNull()?.takeIf { it > 0L }
        }
    }
}
