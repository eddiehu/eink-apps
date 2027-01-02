package com.epod.reader.data.xray

import com.epod.reader.backends.common.IsoTimestamps
import java.io.IOException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response

/**
 * Dedicated HTTP retry executor for AI X-Ray LLM calls.
 * Retries HTTP 429, 500, 502, 503, and 504 (honoring `Retry-After` seconds or HTTP-date headers)
 * with exponential backoff; never retries 400, 401, 403, 404, or redirects.
 * Short-circuits long in-process retry sleeps when a background deadline or max in-process delay
 * would be exceeded so `JobScheduler` handles backoff without holding a wakelock.
 */
class XRayRetryExecutor(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val maxRetryAfterMs: Long = DEFAULT_MAX_RETRY_AFTER_MS,
) {
    suspend fun <T> execute(
        buildRequest: () -> Request,
        callFactory: Call.Factory,
        deadlineEpochMs: Long? = null,
        maxInProcessRetryDelayMs: Long? = null,
        onResponse: (Response, lastRetryAfterMs: Long?) -> T,
    ): T {
        var attempt = 0
        while (true) {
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
                    throw io
                }

                val code = response.code
                val isRetryableStatus = code in RETRYABLE_STATUS_CODES
                if (!isRetryableStatus) {
                    return try {
                        response.use { onResponse(it, null) }
                    } catch (io: IOException) {
                        currentCoroutineContext().ensureActive()
                        throw io
                    }
                }

                val retryAfterHeader = response.header("Retry-After")?.trim()
                val retryAfterMs = computeRetryDelayMs(retryAfterHeader, attempt)
                val exceedsInProcessCap = maxInProcessRetryDelayMs != null &&
                    retryAfterMs > maxInProcessRetryDelayMs
                val exceedsDeadline = deadlineEpochMs != null &&
                    clockMs() + retryAfterMs > deadlineEpochMs
                if (attempt >= maxRetries || exceedsInProcessCap || exceedsDeadline) {
                    return try {
                        response.use { onResponse(it, retryAfterMs) }
                    } catch (io: IOException) {
                        currentCoroutineContext().ensureActive()
                        throw io
                    }
                }

                response.close()
                attempt++
                sleepFn(retryAfterMs)
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    internal fun computeRetryDelayMs(retryAfterHeader: String?, attempt: Int): Long {
        if (!retryAfterHeader.isNullOrBlank()) {
            val numericSeconds = retryAfterHeader.toLongOrNull()
            if (numericSeconds != null && numericSeconds >= 0L) {
                return (numericSeconds * 1_000L).coerceIn(MIN_RETRY_DELAY_MS, maxRetryAfterMs)
            }
            val parsedEpochMs = IsoTimestamps.parseEpochMs(retryAfterHeader)
            if (parsedEpochMs > 0L) {
                val delta = (parsedEpochMs - clockMs()).coerceAtLeast(MIN_RETRY_DELAY_MS)
                return delta.coerceIn(MIN_RETRY_DELAY_MS, maxRetryAfterMs)
            }
        }
        val shift = attempt.coerceIn(0, 10)
        val exp = baseBackoffMs shl shift
        return exp.coerceIn(MIN_RETRY_DELAY_MS, maxBackoffMs)
    }

    companion object {
        const val DEFAULT_MAX_RETRIES = 3
        const val DEFAULT_BASE_BACKOFF_MS = 2_000L
        const val DEFAULT_MAX_BACKOFF_MS = 30_000L
        const val DEFAULT_MAX_RETRY_AFTER_MS = 60_000L
        const val DEFAULT_BACKGROUND_MAX_IN_PROCESS_RETRY_DELAY_MS = 15_000L
        private const val MIN_RETRY_DELAY_MS = 100L

        val RETRYABLE_STATUS_CODES: Set<Int> = setOf(429, 500, 502, 503, 504)
    }
}
