package com.epod.reader.api

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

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
    )

    suspend fun bulkUpdateDocuments(
        updates: List<ReaderBulkUpdateItem>,
    )

    suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int = MAX_ASSET_BYTES,
        includeAuth: Boolean = true,
    ): ByteArray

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
        const val MAX_EPUB_DOWNLOAD_BYTES = 256L * 1024L * 1024L
    }
}

class ReadwiseReaderApiClient(
    private val callFactory: Call.Factory,
    private val authStore: TokenStorage,
    baseUrl: String = DEFAULT_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxRateLimitRetries: Int = 3,
    private val maxBackoffMs: Long = 30_000L,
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
        val token = authStore.requireToken()
        val urlBuilder = "$normalizedBaseUrl/api/v3/list/".toHttpUrl().newBuilder()
        if (!location.isNullOrBlank()) urlBuilder.addQueryParameter("location", location)
        if (!category.isNullOrBlank()) urlBuilder.addQueryParameter("category", category)
        if (!updatedAfter.isNullOrBlank()) urlBuilder.addQueryParameter("updatedAfter", updatedAfter)
        if (withHtmlContent) urlBuilder.addQueryParameter("withHtmlContent", "true")
        if (withRawSourceUrl) urlBuilder.addQueryParameter("withRawSourceUrl", "true")
        if (!pageCursor.isNullOrBlank()) urlBuilder.addQueryParameter("pageCursor", pageCursor)

        val request = Request.Builder()
            .url(urlBuilder.build())
            .get()
            .header("Authorization", TokenStorage.formatAuthHeader(token))
            .header("Accept", "application/json")
            .build()

        executeWithRateLimitRetry(request).use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Reader list failed (HTTP ${response.code}): ${body.take(200)}",
                )
            }
            ReadwiseJson.decodeFromString(ReaderListResponse.serializer(), body)
        }
    }

    override suspend fun listAllDocuments(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        maxPages: Int,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)?,
    ): List<ReaderApiDocument> {
        val collected = ArrayList<ReaderApiDocument>()
        val seenCursors = HashSet<String>()
        var cursor: String? = null
        var pageCount = 0
        var reportedTotal = 0

        while (pageCount < maxPages) {
            val page = listDocuments(
                location = location,
                category = category,
                updatedAfter = updatedAfter,
                withHtmlContent = withHtmlContent,
                withRawSourceUrl = withRawSourceUrl,
                pageCursor = cursor,
            )
            collected.addAll(page.results)
            if (page.count > reportedTotal) {
                reportedTotal = page.count
            }
            onProgress?.invoke(collected.size, maxOf(reportedTotal, collected.size))
            pageCount++
            val next = page.nextPageCursor?.trim()?.takeIf { it.isNotEmpty() } ?: break
            if (!seenCursors.add(next)) break
            cursor = next
        }
        return collected
    }

    override suspend fun fetchDocumentById(
        docId: String,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
    ): ReaderApiDocument? = withContext(ioDispatcher) {
        if (docId.isBlank()) return@withContext null
        val token = authStore.requireToken()
        val urlBuilder = "$normalizedBaseUrl/api/v3/list/".toHttpUrl().newBuilder()
            .addQueryParameter("id", docId)
        if (withHtmlContent) urlBuilder.addQueryParameter("withHtmlContent", "true")
        if (withRawSourceUrl) urlBuilder.addQueryParameter("withRawSourceUrl", "true")

        val request = Request.Builder()
            .url(urlBuilder.build())
            .get()
            .header("Authorization", TokenStorage.formatAuthHeader(token))
            .header("Accept", "application/json")
            .build()

        executeWithRateLimitRetry(request).use { response ->
            if (response.code == 404) return@withContext null
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Reader fetchDocumentById failed (HTTP ${response.code}): ${body.take(200)}",
                )
            }
            val parsed = ReadwiseJson.decodeFromString(ReaderListResponse.serializer(), body)
            parsed.results.firstOrNull { it.id == docId } ?: parsed.results.firstOrNull()
        }
    }

    override suspend fun updateDocument(
        docId: String,
        readingProgress: Float?,
        location: String?,
        seen: Boolean?,
    ) = withContext(ioDispatcher) {
        require(docId.isNotBlank()) { "docId must not be blank" }
        val clampedProgress = readingProgress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
        val normalizedLocation = location?.trim()?.takeIf { it.isNotEmpty() }
        if (clampedProgress == null && normalizedLocation == null && seen == null) return@withContext

        val token = authStore.requireToken()
        val payload = ReaderUpdateRequest(
            readingProgress = clampedProgress,
            location = normalizedLocation,
            seen = seen,
        )
        val jsonBody = ReadwiseJson.encodeToString(payload)
        val url = "$normalizedBaseUrl/api/v3/update/".toHttpUrl().newBuilder()
            .addPathSegment(docId)
            .addPathSegment("")
            .build()

        val request = Request.Builder()
            .url(url)
            .patch(jsonBody.toRequestBody(READWISE_JSON_MEDIA_TYPE))
            .header("Authorization", TokenStorage.formatAuthHeader(token))
            .header("Accept", "application/json")
            .build()

        executeWithRateLimitRetry(request).use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Reader update failed (HTTP ${response.code}): ${body.take(200)}",
                )
            }
        }
    }

    override suspend fun bulkUpdateDocuments(
        updates: List<ReaderBulkUpdateItem>,
    ) = withContext(ioDispatcher) {
        val sanitized = updates.mapNotNull { item ->
            val cleanId = item.id.trim()
            if (cleanId.isEmpty()) return@mapNotNull null
            val clampedProgress = item.readingProgress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
            val normalizedLocation = item.location?.trim()?.takeIf { it.isNotEmpty() }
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
        if (sanitized.isEmpty()) return@withContext

        val token = authStore.requireToken()
        val url = "$normalizedBaseUrl/api/v3/bulk_update/".toHttpUrl()

        for (chunk in sanitized.chunked(BULK_UPDATE_CHUNK_SIZE)) {
            val payload = ReaderBulkUpdateRequest(updates = chunk)
            val jsonBody = ReadwiseJson.encodeToString(payload)
            val request = Request.Builder()
                .url(url)
                .patch(jsonBody.toRequestBody(READWISE_JSON_MEDIA_TYPE))
                .header("Authorization", TokenStorage.formatAuthHeader(token))
                .header("Accept", "application/json")
                .build()

            var fallbackToSingleUpdates = false
            executeWithRateLimitRetry(request).use { response ->
                if (response.isSuccessful) {
                    return@use
                }
                if (response.code == 404 || response.code == 405) {
                    fallbackToSingleUpdates = true
                    return@use
                }
                val body = response.body?.string().orEmpty()
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "Reader bulk_update failed (HTTP ${response.code}): ${body.take(200)}",
                )
            }
            if (fallbackToSingleUpdates) {
                for (item in chunk) {
                    updateDocument(
                        docId = item.id,
                        readingProgress = item.readingProgress,
                        location = item.location,
                        seen = item.seen,
                    )
                }
            }
        }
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
            val contentLength = body.contentLength()
            if (contentLength > maxBytes) {
                throw IOException("Asset exceeds max size ($contentLength > $maxBytes)")
            }
            body.byteStream().use { input ->
                val out = ByteArrayOutputStream(
                    if (contentLength in 1..262_144) contentLength.toInt() else 16_384,
                )
                val buf = ByteArray(8_192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        throw IOException("Asset stream exceeded max size ($maxBytes)")
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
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
                (retrySeconds * 1_000L).coerceIn(100L, maxBackoffMs)
            } else {
                (1_000L shl attempt).coerceAtMost(maxBackoffMs)
            }
            attempt++
            sleepFn(delayMs)
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://readwise.io"
        const val BULK_UPDATE_CHUNK_SIZE = 50
    }
}
