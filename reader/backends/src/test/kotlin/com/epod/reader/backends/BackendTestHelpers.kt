package com.epod.reader.backends

import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.model.AccountId
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout

internal class InMemoryAccountExtrasStore(
    initialJson: Map<AccountId, String> = emptyMap(),
    private val defaultJson: String = "{}",
) : AccountExtrasReader {
    val store = ConcurrentHashMap<AccountId, String>(initialJson)
    val writeCount = AtomicInteger(0)

    override fun getAccountExtrasJson(accountId: AccountId): String = store[accountId] ?: defaultJson

    override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) {
        writeCount.incrementAndGet()
        store[accountId] = extrasJson
    }
}

internal class InMemoryCallFactory(
    private val handler: (Request) -> Response,
) : Call.Factory {
    override fun newCall(request: Request): Call = InMemoryCall(request, handler)

    private class InMemoryCall(
        private val originalRequest: Request,
        private val handler: (Request) -> Response,
    ) : Call {
        @Volatile
        private var executed = false

        @Volatile
        private var canceled = false

        override fun request(): Request = originalRequest

        override fun execute(): Response {
            check(!executed) { "Already executed" }
            executed = true
            if (canceled) throw IOException("Canceled")
            return handler(originalRequest)
        }

        override fun enqueue(responseCallback: Callback) {
            try {
                responseCallback.onResponse(this, execute())
            } catch (io: IOException) {
                responseCallback.onFailure(this, io)
            }
        }

        override fun cancel() {
            canceled = true
        }

        override fun isExecuted(): Boolean = executed

        override fun isCanceled(): Boolean = canceled

        override fun timeout(): Timeout = Timeout.NONE

        override fun clone(): Call = InMemoryCall(originalRequest, handler)
    }
}

internal fun inMemoryJsonResponse(
    request: Request,
    code: Int = 200,
    body: String = "",
    headers: Headers = Headers.headersOf(),
    mediaType: String = "application/json; charset=utf-8",
): Response = Response.Builder()
    .request(request)
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message(if (code in 200..299) "OK" else "HTTP $code")
    .headers(headers)
    .body(body.toResponseBody(mediaType.toMediaType()))
    .build()

internal fun readRequestBodyUtf8(request: Request): String {
    val body = request.body ?: return ""
    val buffer = okio.Buffer()
    body.writeTo(buffer)
    return buffer.readUtf8()
}
