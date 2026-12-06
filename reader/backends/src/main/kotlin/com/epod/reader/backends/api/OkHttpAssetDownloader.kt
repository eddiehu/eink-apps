package com.epod.reader.backends.api

import com.epod.reader.backends.common.BoundedResponseReader
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.RateLimitKey
import com.epod.reader.backends.common.ResponseTooLargeException
import com.epod.reader.backends.common.isSameOriginAs
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.readwise.formatReadwiseAuthHeader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response

class OkHttpAssetDownloader internal constructor(
    private val callFactory: Call.Factory,
    readwiseBaseUrl: String = DEFAULT_READWISE_BASE_URL,
    feedbinBaseUrl: String = DEFAULT_FEEDBIN_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rateLimitExecutor: RateLimitExecutor = RateLimitExecutor(),
) : AssetDownloader {
    constructor(
        callFactory: Call.Factory,
        readwiseBaseUrl: String = DEFAULT_READWISE_BASE_URL,
        feedbinBaseUrl: String = DEFAULT_FEEDBIN_BASE_URL,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        callFactory = callFactory,
        readwiseBaseUrl = readwiseBaseUrl,
        feedbinBaseUrl = feedbinBaseUrl,
        ioDispatcher = ioDispatcher,
        rateLimitExecutor = RateLimitExecutor(),
    )

    private val parsedReadwiseBaseUrl = readwiseBaseUrl.trimEnd('/').toHttpUrl()
    private val parsedFeedbinBaseUrl = feedbinBaseUrl.trimEnd('/').toHttpUrl()

    override suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
    ): ByteArray = withContext(ioDispatcher) {
        val parsedUrl = url.toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid asset URL: ${redactUrlForError(url)}")
        val redactedUrl = redactUrlForError(url, parsedUrl)
        val rateLimitKey = sameOriginRateLimitKey(parsedUrl, account, includeAccountAuthIfSameOrigin)

        executeAssetRequest(
            key = rateLimitKey,
            buildRequest = {
                val builder = Request.Builder().url(parsedUrl).get()
                if (includeAccountAuthIfSameOrigin && account != null) {
                    maybeAttachSameOriginAuth(builder, parsedUrl, account)
                }
                builder.build()
            },
        ) { response ->
            if (!response.isSuccessful) {
                throw mapAssetHttpError(response.code, "Asset GET failed (HTTP ${response.code}) for $redactedUrl")
            }
            val body = response.body ?: throw BackendException.Network("Empty response body for $redactedUrl")
            BoundedResponseReader.readBytes(body = body, maxBytes = maxBytes, label = "Asset")
        }
    }

    override suspend fun fetchRangeBytes(
        url: String,
        rangeHeader: String,
        maxBytes: Int,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
    ): RangeBytesResult? = withContext(ioDispatcher) {
        val parsedUrl = url.toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid range URL: ${redactUrlForError(url)}")
        val redactedUrl = redactUrlForError(url, parsedUrl)
        val rateLimitKey = sameOriginRateLimitKey(parsedUrl, account, includeAccountAuthIfSameOrigin)

        executeAssetRequest(
            key = rateLimitKey,
            buildRequest = {
                val builder = Request.Builder()
                    .url(parsedUrl)
                    .get()
                    .header("Range", rangeHeader)
                if (includeAccountAuthIfSameOrigin && account != null) {
                    maybeAttachSameOriginAuth(builder, parsedUrl, account)
                }
                builder.build()
            },
        ) { response ->
            if (response.code == 416) {
                return@executeAssetRequest null
            }
            if (!response.isSuccessful) {
                throw mapAssetHttpError(response.code, "Range GET failed (HTTP ${response.code}) for $redactedUrl")
            }
            val body = response.body ?: return@executeAssetRequest null
            val boundedCap = if (response.code == 200) {
                minOf(maxBytes, MAX_RANGE_200_FALLBACK_BYTES)
            } else {
                maxBytes
            }
            val contentLength = body.contentLength()
            if (contentLength > boundedCap) {
                if (response.code == 200) return@executeAssetRequest null
                throw ResponseTooLargeException(
                    maxBytes = boundedCap.toLong(),
                    actualBytes = contentLength,
                    message = "Range response exceeds max size ($contentLength > $boundedCap)",
                )
            }
            val bytes = BoundedResponseReader.readBytesOrNull(body = body, maxBytes = boundedCap)
                ?: if (response.code == 200) {
                    return@executeAssetRequest null
                } else {
                    throw ResponseTooLargeException(
                        maxBytes = boundedCap.toLong(),
                        message = "Range stream exceeded max size ($boundedCap)",
                    )
                }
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

    override suspend fun <T> streamRemoteAsset(
        url: String,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
        acceptHeader: String?,
        block: (InputStream) -> T,
    ): T = withContext(ioDispatcher) {
        val parsedUrl = url.toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid stream URL: ${redactUrlForError(url)}")
        val redactedUrl = redactUrlForError(url, parsedUrl)
        val rateLimitKey = sameOriginRateLimitKey(parsedUrl, account, includeAccountAuthIfSameOrigin)

        executeAssetRequest(
            key = rateLimitKey,
            buildRequest = {
                val builder = Request.Builder().url(parsedUrl).get()
                if (includeAccountAuthIfSameOrigin && account != null) {
                    maybeAttachSameOriginAuth(builder, parsedUrl, account)
                }
                if (!acceptHeader.isNullOrBlank()) {
                    builder.header("Accept", acceptHeader)
                }
                builder.build()
            },
        ) { response ->
            if (!response.isSuccessful) {
                throw mapAssetHttpError(response.code, "Asset stream GET failed (HTTP ${response.code}) for $redactedUrl")
            }
            val body = response.body ?: throw BackendException.Network("Empty response body for $redactedUrl")
            body.byteStream().use(block)
        }
    }

    override suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File,
        maxBytes: Long,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
        acceptHeader: String?,
    ): File = downloadToFileInternal(
        url = url,
        destFile = destFile,
        resumePartFile = resumePartFile,
        maxBytes = maxBytes,
        account = account,
        includeAccountAuthIfSameOrigin = includeAccountAuthIfSameOrigin,
        acceptHeader = acceptHeader,
        retriedAfter416 = false,
    )

    private suspend fun downloadToFileInternal(
        url: String,
        destFile: File,
        resumePartFile: File,
        maxBytes: Long,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
        acceptHeader: String?,
        retriedAfter416: Boolean,
    ): File = withContext(ioDispatcher) {
        val parsedUrl = url.toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid download URL: ${redactUrlForError(url)}")
        val redactedUrl = redactUrlForError(url, parsedUrl)
        val rateLimitKey = sameOriginRateLimitKey(parsedUrl, account, includeAccountAuthIfSameOrigin)

        destFile.parentFile?.mkdirs()
        resumePartFile.parentFile?.mkdirs()

        val existingBytes = if (resumePartFile.exists()) resumePartFile.length().coerceAtLeast(0L) else 0L
        if (existingBytes > maxBytes) {
            resumePartFile.delete()
            throw ResponseTooLargeException(
                maxBytes = maxBytes,
                actualBytes = existingBytes,
                message = "Partial download exceeds max size ($existingBytes > $maxBytes)",
            )
        }

        val streamContext = currentCoroutineContext()
        val retryClean = executeAssetRequest(
            key = rateLimitKey,
            buildRequest = {
                val builder = Request.Builder().url(parsedUrl).get()
                if (includeAccountAuthIfSameOrigin && account != null) {
                    maybeAttachSameOriginAuth(builder, parsedUrl, account)
                }
                if (!acceptHeader.isNullOrBlank()) {
                    builder.header("Accept", acceptHeader)
                }
                if (existingBytes > 0L) {
                    builder.header("Range", "bytes=$existingBytes-")
                }
                builder.build()
            },
        ) { response ->
            if (response.code == 416 && existingBytes > 0L && !retriedAfter416) {
                resumePartFile.delete()
                return@executeAssetRequest true
            }
            if (!response.isSuccessful) {
                throw mapAssetHttpError(response.code, "Download failed (HTTP ${response.code}) for $redactedUrl")
            }
            val appendMode = response.code == 206 && existingBytes > 0L
            val baseBytes = if (appendMode) existingBytes else 0L
            val body = response.body ?: throw BackendException.Network("Empty download body for $redactedUrl")
            val contentLength = body.contentLength()
            if (contentLength > 0L && baseBytes + contentLength > maxBytes) {
                resumePartFile.delete()
                throw ResponseTooLargeException(
                    maxBytes = maxBytes,
                    actualBytes = baseBytes + contentLength,
                    message = "Download exceeds max size (${baseBytes + contentLength} > $maxBytes)",
                )
            }

            var overflowed = false
            body.byteStream().use { input ->
                FileOutputStream(resumePartFile, appendMode).use { fos ->
                    val buffer = ByteArray(16_384)
                    var written = 0L
                    while (true) {
                        streamContext.ensureActive()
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
                throw ResponseTooLargeException(
                    maxBytes = maxBytes,
                    message = "Download stream exceeded max size ($maxBytes)",
                )
            }
            false
        }

        if (retryClean) {
            return@withContext downloadToFileInternal(
                url = url,
                destFile = destFile,
                resumePartFile = resumePartFile,
                maxBytes = maxBytes,
                account = account,
                includeAccountAuthIfSameOrigin = includeAccountAuthIfSameOrigin,
                acceptHeader = acceptHeader,
                retriedAfter416 = true,
            )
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

    private suspend fun <T> executeAssetRequest(
        key: RateLimitKey?,
        buildRequest: () -> Request,
        onResponse: (Response) -> T,
    ): T {
        return try {
            rateLimitExecutor.execute(
                key = key,
                buildRequest = buildRequest,
                callFactory = callFactory,
                onResponse = onResponse,
            )
        } catch (err: BackendException) {
            throw err
        } catch (err: ResponseTooLargeException) {
            throw BackendException.PermanentProtocol(413, err.message ?: "Asset exceeds maximum allowed size")
        } catch (err: IOException) {
            currentCoroutineContext().ensureActive()
            throw BackendException.Network(err.message ?: "Network error while fetching asset", err)
        }
    }

    private fun baseOriginForAccount(account: AccountRecord): HttpUrl? =
        when (val creds = account.credentials) {
            is AuthCredentials.ReadwiseToken -> parsedReadwiseBaseUrl
            is AuthCredentials.FeedbinBasic -> parsedFeedbinBaseUrl
            is AuthCredentials.GReaderAuth -> creds.serverBaseUrl.toHttpUrlOrNull()
        }

    private fun isSameOrigin(targetUrl: HttpUrl, baseOrigin: HttpUrl?): Boolean =
        baseOrigin != null && targetUrl.isSameOriginAs(baseOrigin)

    private fun sameOriginRateLimitKey(
        targetUrl: HttpUrl,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
    ): RateLimitKey? {
        if (!includeAccountAuthIfSameOrigin || account == null) return null
        val origin = baseOriginForAccount(account) ?: return null
        if (!isSameOrigin(targetUrl, origin)) return null
        return RateLimitKey.of(account.provider, origin.host, account.id)
    }

    private fun maybeAttachSameOriginAuth(
        builder: Request.Builder,
        targetUrl: HttpUrl,
        account: AccountRecord,
    ) {
        val baseOrigin = baseOriginForAccount(account) ?: return
        if (!isSameOrigin(targetUrl, baseOrigin)) return
        when (val creds = account.credentials) {
            is AuthCredentials.ReadwiseToken -> {
                if (creds.token.isNotBlank()) {
                    builder.header("Authorization", formatReadwiseAuthHeader(creds.token))
                }
            }
            is AuthCredentials.FeedbinBasic -> {
                if (creds.email.isNotBlank()) {
                    builder.header(
                        "Authorization",
                        Credentials.basic(creds.email, creds.password, StandardCharsets.UTF_8),
                    )
                }
            }
            is AuthCredentials.GReaderAuth -> {
                if (creds.authToken.isNotBlank()) {
                    builder.header("Authorization", "GoogleLogin auth=${creds.authToken}")
                }
            }
        }
    }

    private fun mapAssetHttpError(statusCode: Int, message: String): BackendException =
        when {
            statusCode == 401 -> BackendException.Unauthorized(401, message)
            statusCode == 429 -> BackendException.RateLimited(null, message)
            statusCode in 400..499 -> BackendException.PermanentProtocol(statusCode, message)
            statusCode >= 500 -> BackendException.TransientServer(statusCode, message)
            else -> BackendException.PermanentProtocol(statusCode, message)
        }

    companion object {
        const val DEFAULT_READWISE_BASE_URL = "https://readwise.io"
        const val DEFAULT_FEEDBIN_BASE_URL = "https://api.feedbin.com"
        const val MAX_RANGE_200_FALLBACK_BYTES = 1024 * 1024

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
