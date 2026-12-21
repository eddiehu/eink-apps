package com.epod.reader.backends.common

import com.epod.common.BoundedResponseReader
import com.epod.common.ResponseTooLargeException
import com.epod.reader.backends.api.SameOriginOnlyTag
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response

internal data class RateLimitKey(
    val provider: ProviderType,
    val serverHost: String,
    val accountId: AccountId,
) {
    companion object {
        fun of(
            provider: ProviderType,
            serverHost: String,
            accountId: AccountId,
        ): RateLimitKey = RateLimitKey(
            provider = provider,
            serverHost = serverHost.trim().lowercase(Locale.US),
            accountId = accountId,
        )

        fun forAccount(
            account: AccountRecord,
            host: String,
        ): RateLimitKey = of(
            provider = account.provider,
            serverHost = host,
            accountId = account.id,
        )
    }
}

internal class RateLimitExecutor(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val maxRateLimitRetries: Int = 3,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val maxRetryAfterMs: Long = DEFAULT_MAX_RETRY_AFTER_MS,
    private val maxAutoWaitMs: Long = DEFAULT_MAX_AUTO_WAIT_MS,
) {
    private val cooldownUntilByKey = ConcurrentHashMap<RateLimitKey, AtomicLong>()

    suspend fun <T> execute(
        key: RateLimitKey?,
        buildRequest: () -> Request,
        callFactory: Call.Factory,
        retryOn503: Boolean = false,
        onResponse: (Response) -> T,
    ): T {
        var attempt = 0
        while (true) {
            if (key != null) {
                val now = clockMs()
                val cooldownUntil = cooldownUntilByKey[key]?.get() ?: 0L
                val remainingMs = cooldownUntil - now
                if (remainingMs > 0L) {
                    if (remainingMs > maxAutoWaitMs || attempt >= maxRateLimitRetries) {
                        throw BackendException.RateLimited(
                            retryAfterMs = remainingMs,
                            message = "Rate limit active for ${key.provider.displayName} (${remainingMs}ms remaining)",
                        )
                    }
                    sleepFn(remainingMs)
                }
            }

            currentCoroutineContext().ensureActive()
            val request = buildRequest()
            val call = callFactory.newCall(request)
            @OptIn(InternalCoroutinesApi::class)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) {
                    call.cancel()
                }
            }
            try {
                val response = try {
                    call.execute()
                } catch (io: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw BackendException.Network(io.message ?: "Network error", io)
                }

                val code = response.code
                val shouldBackoff503 = retryOn503 && code == 503
                if (code != 429 && !shouldBackoff503) {
                    return try {
                        response.use(onResponse)
                    } catch (io: IOException) {
                        currentCoroutineContext().ensureActive()
                        throw io
                    }
                }

                val retryAfterHeader = response.header("Retry-After")?.trim()
                response.close()
                val retryAfterMs = computeRetryAfterMs(retryAfterHeader, attempt)

                if (code == 429 && key != null) {
                    val targetUntil = clockMs() + retryAfterMs
                    val slot = cooldownUntilByKey.computeIfAbsent(key) { AtomicLong(0L) }
                    slot.updateAndGet { prev -> maxOf(prev, targetUntil) }
                }

                if (attempt >= maxRateLimitRetries || retryAfterMs > maxAutoWaitMs) {
                    if (code == 503) {
                        throw BackendException.TransientServer(
                            statusCode = 503,
                            message = "Service unavailable (HTTP 503; retry after ${retryAfterMs}ms)",
                        )
                    }
                    throw BackendException.RateLimited(
                        retryAfterMs = retryAfterMs,
                        message = "Rate limited (HTTP 429; retry after ${retryAfterMs}ms)",
                    )
                }

                attempt++
                sleepFn(retryAfterMs)
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    private fun computeRetryAfterMs(retryAfterHeader: String?, attempt: Int): Long {
        val retrySeconds = retryAfterHeader?.toLongOrNull()
        return if (retrySeconds != null && retrySeconds >= 0L) {
            (retrySeconds * 1_000L).coerceIn(100L, maxRetryAfterMs)
        } else {
            val exp = (5_000L shl attempt.coerceAtMost(10)).coerceIn(100L, maxBackoffMs)
            exp
        }
    }

    companion object {
        const val DEFAULT_MAX_BACKOFF_MS = 65_000L
        const val DEFAULT_MAX_RETRY_AFTER_MS = 120_000L
        const val DEFAULT_MAX_AUTO_WAIT_MS = 10_000L
    }
}

internal suspend fun <T> RateLimitExecutor.executeMapped(
    key: RateLimitKey?,
    buildRequest: () -> Request,
    callFactory: Call.Factory,
    retryOn503: Boolean = false,
    tooLargeMessage: String = "Response too large",
    networkErrorMessage: String = "Network error",
    onResponse: (Response) -> T,
): T {
    return try {
        execute(
            key = key,
            buildRequest = buildRequest,
            callFactory = callFactory,
            retryOn503 = retryOn503,
            onResponse = onResponse,
        )
    } catch (err: BackendException) {
        throw err
    } catch (err: ResponseTooLargeException) {
        throw BackendException.PermanentProtocol(413, err.message ?: tooLargeMessage)
    } catch (err: IOException) {
        currentCoroutineContext().ensureActive()
        throw BackendException.Network(err.message ?: networkErrorMessage, err)
    }
}

internal const val DEFAULT_MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
internal const val DEFAULT_MAX_ERROR_BODY_BYTES = 8 * 1024
private val STANDARD_UNAUTHORIZED_CODES = setOf(401, 403)

internal fun Request.Builder.withSameOriginTag(origin: HttpUrl): Request.Builder =
    tag(
        SameOriginOnlyTag::class.java,
        SameOriginOnlyTag(origin.scheme, origin.host, origin.port),
    )

internal fun mapStandardHttpError(statusCode: Int, message: String): BackendException =
    mapHttpError(statusCode, message, unauthorizedCodes = STANDARD_UNAUTHORIZED_CODES)

internal fun mapHttpError(
    statusCode: Int,
    message: String,
    unauthorizedCodes: Set<Int> = STANDARD_UNAUTHORIZED_CODES,
): BackendException = when {
    statusCode in unauthorizedCodes -> BackendException.Unauthorized(statusCode, message)
    statusCode == 429 -> BackendException.RateLimited(null, message)
    statusCode in 400..499 -> BackendException.PermanentProtocol(statusCode, message)
    statusCode >= 500 -> BackendException.TransientServer(statusCode, message)
    else -> BackendException.PermanentProtocol(statusCode, message)
}

internal fun throwHttpError(
    response: Response,
    opName: String,
    maxErrorBytes: Int = DEFAULT_MAX_ERROR_BODY_BYTES,
    errorMapper: (statusCode: Int, message: String) -> BackendException = ::mapStandardHttpError,
): Nothing {
    val errBody = BoundedResponseReader.readTruncatedUtf8(response.body, maxErrorBytes)
    throw errorMapper(
        response.code,
        "$opName failed (HTTP ${response.code}): ${errBody.take(200)}",
    )
}

internal fun readResponseBodyOrThrow(
    response: Response,
    opName: String,
    maxBytes: Int = DEFAULT_MAX_JSON_RESPONSE_BYTES,
    maxErrorBytes: Int = DEFAULT_MAX_ERROR_BODY_BYTES,
    errorMapper: (statusCode: Int, message: String) -> BackendException = ::mapStandardHttpError,
): String {
    if (!response.isSuccessful) {
        throwHttpError(
            response = response,
            opName = opName,
            maxErrorBytes = maxErrorBytes,
            errorMapper = errorMapper,
        )
    }
    return BoundedResponseReader.readUtf8(response.body, maxBytes, "$opName response")
}
