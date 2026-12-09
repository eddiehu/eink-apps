package com.epod.reader.backends.readwise

import com.epod.reader.backends.api.SameOriginOnlyTag
import com.epod.reader.backends.common.BoundedResponseReader
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.RateLimitKey
import com.epod.reader.backends.common.ResponseTooLargeException
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.ProviderType
import java.io.IOException
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal class ReadwiseMcpClient(
    private val callFactory: Call.Factory,
    private val endpointUrl: String = DEFAULT_MCP_ENDPOINT,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rateLimitExecutor: RateLimitExecutor = RateLimitExecutor(),
    private val deviceModel: String? = null,
    private val deviceVendor: String? = null,
) {
    private val endpointHttpUrl = endpointUrl.trimEnd('/').toHttpUrl()
    private val endpointHost = endpointHttpUrl.host
    private val nextRequestId = AtomicLong(1L)
    private val sessionsByAccount = ConcurrentHashMap<AccountId, AccountSessionState>()

    private class AccountSessionState {
        val mutex = Mutex()
        @Volatile
        var sessionId: String? = null
        @Volatile
        var initializedForToken: String? = null
    }

    fun clearSession(accountId: AccountId) {
        sessionsByAccount[accountId]?.let { state ->
            state.sessionId = null
            state.initializedForToken = null
        }
    }

    suspend fun listBooks(
        account: AccountRecord,
        shelf: String? = null,
        updatedAfter: String? = null,
    ): List<ReadwiseBook> = withContext(ioDispatcher) {
        val normalizedStatus = normalizeBookStatus(shelf, VALID_LIST_BOOK_STATUSES)
        val cleanUpdatedAfter = updatedAfter?.trim()?.takeIf { it.isNotEmpty() }
        val allBooks = ArrayList<ReadwiseBook>()
        val seenIds = HashSet<String>()
        var cursor: String? = null

        for (page in 0 until MAX_LIST_BOOK_PAGES) {
            val args = buildJsonObject {
                if (normalizedStatus != null) put("status", normalizedStatus)
                if (cleanUpdatedAfter != null) put("updated_after", cleanUpdatedAfter)
                put("limit", LIST_BOOKS_PAGE_LIMIT)
                if (!cursor.isNullOrBlank()) put("cursor", cursor)
            }
            val payload = callTool(account, TOOL_LIST_BOOKS, args)
            for (book in ReadwiseBook.listFromJsonElement(payload)) {
                if (seenIds.add(book.id)) {
                    allBooks.add(book)
                }
            }
            val nextCursor = (payload as? JsonObject)
                ?.get("next_cursor")
                ?.let { it as? JsonPrimitive }
                ?.takeUnless { it is JsonNull }
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "null" }
            if (nextCursor == null || nextCursor == cursor) {
                break
            }
            cursor = nextCursor
        }
        allBooks
    }

    suspend fun createBook(
        account: AccountRecord,
        title: String,
        author: String? = null,
        isbn: String? = null,
    ): ReadwiseBook = withContext(ioDispatcher) {
        val cleanTitle = title.trim().ifEmpty { "Untitled Book" }
        val cleanAuthor = author?.trim()?.takeIf { it.isNotEmpty() }
        val cleanIsbn = isbn?.trim()?.takeIf { it.isNotEmpty() }
        val itemObj = buildJsonObject {
            put(
                "product",
                buildJsonObject {
                    put("title", cleanTitle)
                    if (cleanAuthor != null) put("author", cleanAuthor)
                    if (cleanIsbn != null) put("isbn", cleanIsbn)
                },
            )
            put("status", "currently_reading")
        }
        val args = buildJsonObject {
            put("items", buildJsonArray { add(itemObj) })
        }
        val payload = callTool(account, TOOL_CREATE_BOOKS, args)
        val firstResult = firstResultItem(payload)
        if (firstResult != null) {
            throwIfItemResultError(TOOL_CREATE_BOOKS, firstResult)
            val bookId = extractResultBookId(firstResult)
            if (bookId != null) {
                return@withContext ReadwiseBook(
                    id = bookId,
                    title = cleanTitle,
                    author = cleanAuthor,
                    isbn = cleanIsbn,
                    shelf = "currently_reading",
                )
            }
        }
        ReadwiseBook.listFromJsonElement(payload).firstOrNull()
            ?: throw BackendException.PermanentProtocol(
                422,
                "books_create_books returned no book record",
            )
    }

    suspend fun updateBook(
        account: AccountRecord,
        bookId: String,
        shelf: String? = null,
        pageCount: Int? = null,
        finishedReadingAt: String? = null,
    ): ReadwiseBook? = withContext(ioDispatcher) {
        val numericBookId = bookId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(
                422,
                "books_update_books requires numeric book id, got '${bookId.trim()}'",
            )
        val normalizedStatus = normalizeBookStatus(shelf, VALID_UPDATE_BOOK_STATUSES)
        val cleanFinishedAt = finishedReadingAt?.trim()?.takeIf { it.isNotEmpty() }
        val validManualPages = pageCount?.takeIf { it > 0 }

        val itemObj = buildJsonObject {
            put("id", numericBookId)
            if (normalizedStatus != null) {
                put("status", normalizedStatus)
                if (normalizedStatus == "finished" && cleanFinishedAt != null) {
                    put("finished_reading_at", cleanFinishedAt)
                }
            } else if (cleanFinishedAt != null) {
                put("finished_reading_at", cleanFinishedAt)
            }
            if (validManualPages != null) {
                put("manual_total_pages", validManualPages)
            }
        }
        val args = buildJsonObject {
            put("items", buildJsonArray { add(itemObj) })
        }
        val payload = callTool(account, TOOL_UPDATE_BOOKS, args)
        val firstResult = firstResultItem(payload)
        if (firstResult != null) {
            throwIfItemResultError(TOOL_UPDATE_BOOKS, firstResult)
            val resolvedId = extractResultBookId(firstResult) ?: numericBookId.toString()
            val resultTitle = (firstResult["title"] as? JsonPrimitive)
                ?.takeUnless { it is JsonNull }
                ?.contentOrNull
                ?.trim()
                .orEmpty()
            return@withContext ReadwiseBook(
                id = resolvedId,
                title = resultTitle,
                shelf = normalizedStatus,
                pageCount = validManualPages,
            )
        }
        ReadwiseBook.listFromJsonElement(payload).firstOrNull()
            ?: ReadwiseBook(
                id = numericBookId.toString(),
                title = "",
                shelf = normalizedStatus,
                pageCount = validManualPages,
            )
    }

    suspend fun createSession(
        account: AccountRecord,
        bookId: String,
        session: BookSessionRecord,
    ) = withContext(ioDispatcher) {
        val numericBookId = bookId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(
                422,
                "books_create_sessions requires numeric book_id, got '${bookId.trim()}'",
            )
        val durationSec = session.durationSeconds.coerceIn(1, MAX_SESSION_SPAN_SECONDS)
        val startMs = IsoTimestamps.parseEpochMs(session.startTimeIso)
        val rawEndMs = IsoTimestamps.parseEpochMs(session.endTimeIso)
        val (startedAtIso, endedAtIso, pausedSeconds) = if (startMs > 0L) {
            val minEndMs = startMs + durationSec * 1_000L
            val effectiveEndMs = maxOf(rawEndMs, minEndMs)
            val effectiveStartMs = maxOf(startMs, effectiveEndMs - MAX_SESSION_SPAN_SECONDS * 1_000L)
            val spanSeconds = ((effectiveEndMs - effectiveStartMs) / 1_000L).toInt().coerceAtLeast(durationSec)
            val paused = (spanSeconds - durationSec).coerceAtLeast(0)
            Triple(
                IsoTimestamps.formatEpochMs(effectiveStartMs),
                IsoTimestamps.formatEpochMs(effectiveEndMs),
                paused,
            )
        } else {
            Triple(session.startTimeIso, session.endTimeIso, 0)
        }

        val resolvedTimezone = TimeZone.getDefault().id?.trim()?.takeIf { it.isNotEmpty() }
        val cleanModel = deviceModel?.trim()?.takeIf { it.isNotEmpty() }
        val cleanVendor = deviceVendor?.trim()?.takeIf { it.isNotEmpty() }

        val sessionObj = buildJsonObject {
            put("book_id", numericBookId)
            put("started_at", startedAtIso)
            put("ended_at", endedAtIso)
            put("paused_seconds", pausedSeconds)
            put("format", "ebook")
            put("percent_at_start", session.startProgress.coerceIn(0f, 1f))
            put("percent_at_end", session.endProgress.coerceIn(0f, 1f))
            if (resolvedTimezone != null) {
                put("timezone", resolvedTimezone)
            }
            if (cleanModel != null) {
                put(
                    "device",
                    buildJsonObject {
                        put("model", cleanModel)
                        put("type", "E-Reader")
                        if (cleanVendor != null) put("vendor", cleanVendor)
                    },
                )
            }
            put("publish_to_feed", session.postToFeed)
        }
        val args = buildJsonObject {
            put("items", buildJsonArray { add(sessionObj) })
        }
        val payload = callTool(account, TOOL_CREATE_SESSIONS, args)
        firstResultItem(payload)?.let { throwIfItemResultError(TOOL_CREATE_SESSIONS, it) }
        Unit
    }

    suspend fun callTool(
        account: AccountRecord,
        toolName: String,
        arguments: JsonObject = JsonObject(emptyMap()),
    ): JsonElement? {
        val token = requireToken(account)
        val sessionState = sessionsByAccount.computeIfAbsent(account.id) { AccountSessionState() }
        ensureInitialized(account, sessionState, token)

        return try {
            executeToolCallOnce(account, sessionState, token, toolName, arguments)
        } catch (_: McpSessionExpiredException) {
            sessionState.mutex.withLock {
                sessionState.sessionId = null
                sessionState.initializedForToken = null
            }
            ensureInitialized(account, sessionState, token)
            executeToolCallOnce(account, sessionState, token, toolName, arguments)
        }
    }

    private suspend fun ensureInitialized(
        account: AccountRecord,
        sessionState: AccountSessionState,
        token: String,
    ) {
        if (sessionState.initializedForToken == token) return
        sessionState.mutex.withLock {
            if (sessionState.initializedForToken == token) return
            sessionState.sessionId = null

            val initId = nextRequestId.getAndIncrement()
            val initBody = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", initId)
                put("method", "initialize")
                put(
                    "params",
                    buildJsonObject {
                        put("protocolVersion", MCP_PROTOCOL_VERSION)
                        put("capabilities", buildJsonObject {})
                        put(
                            "clientInfo",
                            buildJsonObject {
                                put("name", "epod-reader")
                                put("version", "1.0.0")
                            },
                        )
                    },
                )
            }

            sendJsonRpcRequest(
                account = account,
                sessionState = sessionState,
                token = token,
                payload = initBody,
                expectedId = initId,
                isInitHandshake = true,
            )

            val initializedNotification = buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "notifications/initialized")
            }
            runCatching {
                sendNotification(account, sessionState, token, initializedNotification)
            }
            sessionState.initializedForToken = token
        }
    }

    private suspend fun executeToolCallOnce(
        account: AccountRecord,
        sessionState: AccountSessionState,
        token: String,
        toolName: String,
        arguments: JsonObject,
    ): JsonElement? {
        val reqId = nextRequestId.getAndIncrement()
        val rpcRequest = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", reqId)
            put("method", "tools/call")
            put(
                "params",
                buildJsonObject {
                    put("name", toolName)
                    put("arguments", arguments)
                },
            )
        }
        val resultObj = sendJsonRpcRequest(
            account = account,
            sessionState = sessionState,
            token = token,
            payload = rpcRequest,
            expectedId = reqId,
            isInitHandshake = false,
        )
        return extractToolContent(toolName, resultObj)
    }

    private suspend fun sendNotification(
        account: AccountRecord,
        sessionState: AccountSessionState,
        token: String,
        payload: JsonObject,
    ) {
        executeMcpCall(
            account = account,
            buildRequest = {
                val builder = Request.Builder()
                    .url(endpointUrl)
                    .post(payload.toString().toRequestBody(READWISE_JSON_MEDIA_TYPE))
                    .header("Authorization", formatReadwiseAuthHeader(token))
                    .header("Content-Type", "application/json")
                    .header("Accept", ACCEPT_STREAMABLE_HTTP)
                sessionState.sessionId?.let { builder.header(HEADER_MCP_SESSION_ID, it) }
                builder.build()
            },
        ) { response ->
            response.header(HEADER_MCP_SESSION_ID)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                sessionState.sessionId = it
            }
        }
    }

    private suspend fun sendJsonRpcRequest(
        account: AccountRecord,
        sessionState: AccountSessionState,
        token: String,
        payload: JsonObject,
        expectedId: Long,
        isInitHandshake: Boolean,
    ): JsonObject {
        val activeSession = sessionState.sessionId
        return executeMcpCall(
            account = account,
            buildRequest = {
                val builder = Request.Builder()
                    .url(endpointUrl)
                    .post(payload.toString().toRequestBody(READWISE_JSON_MEDIA_TYPE))
                    .header("Authorization", formatReadwiseAuthHeader(token))
                    .header("Content-Type", "application/json")
                    .header("Accept", ACCEPT_STREAMABLE_HTTP)
                if (!isInitHandshake && !activeSession.isNullOrBlank()) {
                    builder.header(HEADER_MCP_SESSION_ID, activeSession)
                }
                builder.build()
            },
        ) { response ->
            response.header(HEADER_MCP_SESSION_ID)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                sessionState.sessionId = it
            }
            if (!isInitHandshake && !activeSession.isNullOrBlank() &&
                (response.code == 404 || response.code == 400)
            ) {
                throw McpSessionExpiredException("MCP session expired (HTTP ${response.code})")
            }
            if (!response.isSuccessful) {
                val errorBody = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                throw mapHttpError(
                    statusCode = response.code,
                    message = "MCP HTTP ${response.code}: ${errorBody.take(200)}",
                )
            }

            val rawBody = BoundedResponseReader.readUtf8(
                body = response.body,
                maxBytes = MAX_MCP_RESPONSE_BYTES,
                label = "MCP response",
            )
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            val envelope = parseRpcEnvelope(rawBody, contentType, expectedId)
                ?: throw BackendException.PermanentProtocol(502, "Invalid or empty MCP JSON-RPC response")

            val errorObj = envelope["error"] as? JsonObject
            if (errorObj != null) {
                val code = (errorObj["code"] as? JsonPrimitive)?.intOrNull ?: -32000
                val msg = (errorObj["message"] as? JsonPrimitive)?.contentOrNull ?: "MCP RPC error"
                if (code in -32099..-32000) {
                    throw BackendException.TransientServer(502, "MCP RPC error $code: $msg")
                }
                throw BackendException.PermanentProtocol(422, "MCP RPC error $code: $msg")
            }

            (envelope["result"] as? JsonObject) ?: JsonObject(emptyMap())
        }
    }

    private suspend fun <T> executeMcpCall(
        account: AccountRecord,
        buildRequest: () -> Request,
        onResponse: (okhttp3.Response) -> T,
    ): T {
        return try {
            rateLimitExecutor.execute(
                key = RateLimitKey.of(ProviderType.READWISE, endpointHost, account.id),
                buildRequest = {
                    buildRequest().newBuilder()
                        .tag(
                            SameOriginOnlyTag::class.java,
                            SameOriginOnlyTag(endpointHttpUrl.scheme, endpointHttpUrl.host, endpointHttpUrl.port),
                        )
                        .build()
                },
                callFactory = callFactory,
                onResponse = onResponse,
            )
        } catch (expired: McpSessionExpiredException) {
            throw expired
        } catch (err: BackendException) {
            throw err
        } catch (err: ResponseTooLargeException) {
            throw BackendException.PermanentProtocol(413, err.message ?: "MCP response too large")
        } catch (err: IOException) {
            throw BackendException.Network(err.message ?: "Network error contacting Readwise MCP", err)
        }
    }

    private fun parseRpcEnvelope(
        rawBody: String,
        contentType: String,
        expectedId: Long,
    ): JsonObject? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null

        val isSse = contentType.contains("text/event-stream") ||
            trimmed.startsWith("event:") ||
            trimmed.startsWith("data:")

        if (!isSse) {
            return runCatching { SharedJson.json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
        }

        val events = ArrayList<JsonObject>()
        val currentDataLines = ArrayList<String>()

        fun flushEvent() {
            if (currentDataLines.isEmpty()) return
            val joined = currentDataLines.joinToString("\n").trim()
            currentDataLines.clear()
            if (joined.isEmpty() || joined == "[DONE]") return
            runCatching { SharedJson.json.parseToJsonElement(joined).jsonObject }
                .getOrNull()
                ?.let(events::add)
        }

        for (line in rawBody.lineSequence()) {
            val cleanLine = line.trimEnd('\r')
            when {
                cleanLine.isEmpty() -> flushEvent()
                cleanLine.startsWith("data:") -> {
                    currentDataLines.add(cleanLine.removePrefix("data:").trimStart())
                }
                else -> Unit
            }
        }
        flushEvent()

        val exactMatch = events.firstOrNull { obj ->
            val idPrim = obj["id"] as? JsonPrimitive
            idPrim?.contentOrNull == expectedId.toString()
        }
        return exactMatch ?: events.lastOrNull { "result" in it || "error" in it }
    }

    private fun extractToolContent(toolName: String, resultObj: JsonObject): JsonElement? {
        val isError = (resultObj["isError"] as? JsonPrimitive)?.booleanOrNull == true
        if (isError) {
            val errText = extractFirstText(resultObj) ?: "MCP tool $toolName returned error"
            throw BackendException.PermanentProtocol(422, errText)
        }

        val structured = resultObj["structuredContent"]
        if (structured != null && structured !is JsonNull) {
            return structured
        }

        val contentArr = resultObj["content"] as? JsonArray
        if (contentArr != null) {
            for (entry in contentArr) {
                val entryObj = entry as? JsonObject ?: continue
                val text = (entryObj["text"] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!text.isNullOrEmpty()) {
                    val parsed = runCatching { SharedJson.json.parseToJsonElement(text) }.getOrNull()
                    if (parsed != null) return parsed
                }
            }
        }

        return if (resultObj.isNotEmpty()) resultObj else null
    }

    private fun extractFirstText(resultObj: JsonObject): String? {
        val contentArr = resultObj["content"] as? JsonArray ?: return null
        for (entry in contentArr) {
            val entryObj = entry as? JsonObject ?: continue
            val text = (entryObj["text"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!text.isNullOrEmpty()) return text
        }
        return null
    }

    private fun firstResultItem(payload: JsonElement?): JsonObject? {
        val obj = payload as? JsonObject ?: return null
        val results = obj["results"] as? JsonArray ?: return null
        return results.firstOrNull() as? JsonObject
    }

    private fun extractResultBookId(resultItem: JsonObject): String? {
        for (key in listOf("book_id", "id")) {
            val prim = resultItem[key] as? JsonPrimitive ?: continue
            if (prim is JsonNull) continue
            prim.longOrNull?.let { return it.toString() }
            val text = prim.contentOrNull?.trim()
            if (!text.isNullOrEmpty() && text != "null") {
                return text
            }
        }
        return null
    }

    private fun throwIfItemResultError(toolName: String, itemResult: JsonObject) {
        val status = (itemResult["status"] as? JsonPrimitive)
            ?.takeUnless { it is JsonNull }
            ?.contentOrNull
            ?.trim()
            ?.lowercase()
        val errObj = itemResult["error"] as? JsonObject
        val errPrim = (itemResult["error"] as? JsonPrimitive)
            ?.takeUnless { it is JsonNull }
            ?.contentOrNull
            ?.trim()
        if (status == "error" || errObj != null || !errPrim.isNullOrEmpty()) {
            val code = (errObj?.get("code") as? JsonPrimitive)
                ?.takeUnless { it is JsonNull }
                ?.contentOrNull
                ?.trim()
            val msg = (errObj?.get("message") as? JsonPrimitive)
                ?.takeUnless { it is JsonNull }
                ?.contentOrNull
                ?.trim()
                ?: errPrim
                ?: (itemResult["message"] as? JsonPrimitive)
                    ?.takeUnless { it is JsonNull }
                    ?.contentOrNull
                    ?.trim()
                ?: "$toolName item failed"
            val details = errObj?.get("details")
                ?.takeUnless { it is JsonNull }
                ?.toString()
            val formatted = buildString {
                if (!code.isNullOrEmpty()) {
                    append('[').append(code).append("] ")
                }
                append(msg)
                if (!details.isNullOrEmpty() && details != "{}" && details != "[]") {
                    append(" (").append(details).append(')')
                }
            }
            throw BackendException.PermanentProtocol(422, formatted)
        }
    }

    private fun normalizeBookStatus(
        raw: String?,
        validStatuses: Set<String>,
    ): String? {
        val norm = normalizeStatusToken(raw) ?: return null
        val mapped = when (norm) {
            "read", "completed" -> "finished"
            "reading", "in_progress" -> "currently_reading"
            "to_read" -> "want_to_read"
            "dnf", "abandoned" -> "did_not_finish"
            else -> norm
        }
        return mapped.takeIf { it in validStatuses }
    }

    private fun normalizeStatusToken(raw: String?): String? =
        raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')?.takeIf { it.isNotEmpty() }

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

    private class McpSessionExpiredException(message: String) : Exception(message)

    companion object {
        const val DEFAULT_MCP_ENDPOINT = "https://mcp2.readwise.io/mcp"
        const val HEADER_MCP_SESSION_ID = "Mcp-Session-Id"
        private const val ACCEPT_STREAMABLE_HTTP = "application/json, text/event-stream"
        private const val MCP_PROTOCOL_VERSION = "2025-03-26"
        const val MAX_MCP_RESPONSE_BYTES = 16 * 1024 * 1024
        const val MAX_ERROR_BODY_BYTES = 8 * 1024

        private const val LIST_BOOKS_PAGE_LIMIT = 200
        private const val MAX_LIST_BOOK_PAGES = 20
        private const val MAX_SESSION_SPAN_SECONDS = 86_400

        private val VALID_LIST_BOOK_STATUSES = setOf(
            "want_to_read",
            "currently_reading",
            "finished",
            "did_not_finish",
        )

        private val VALID_UPDATE_BOOK_STATUSES = setOf(
            "want_to_read",
            "currently_reading",
            "finished",
            "did_not_finish",
        )

        const val TOOL_LIST_BOOKS = "books_list_books"
        const val TOOL_CREATE_BOOKS = "books_create_books"
        const val TOOL_UPDATE_BOOKS = "books_update_books"
        const val TOOL_CREATE_SESSIONS = "books_create_sessions"
    }
}
