package com.epod.reader.api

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
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

interface BooksMcpApi {
    suspend fun listBooks(
        shelf: String? = null,
        updatedAfter: String? = null,
    ): List<ReadwiseBook>

    suspend fun createBook(
        title: String,
        author: String?,
        isbn: String? = null,
    ): ReadwiseBook

    suspend fun updateBook(
        bookId: String,
        shelf: String? = null,
        pageCount: Int? = null,
    ): ReadwiseBook?

    suspend fun createSession(session: BookSessionPayload)
}

class ReadwiseMcpClient(
    private val okHttpClient: OkHttpClient,
    private val authStore: TokenStorage,
    private val endpointUrl: String = DEFAULT_MCP_ENDPOINT,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BooksMcpApi {

    private val sessionMutex = Mutex()
    private val nextRequestId = AtomicLong(1L)

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var initializedForToken: String? = null

    override suspend fun listBooks(
        shelf: String?,
        updatedAfter: String?,
    ): List<ReadwiseBook> = withContext(ioDispatcher) {
        val args = buildJsonObject {
            if (!shelf.isNullOrBlank()) put("shelf", shelf)
            if (!updatedAfter.isNullOrBlank()) put("updated_after", updatedAfter)
        }
        val payload = callTool(TOOL_LIST_BOOKS, args)
        ReadwiseBook.listFromJsonElement(payload)
    }

    override suspend fun createBook(
        title: String,
        author: String?,
        isbn: String?,
    ): ReadwiseBook = withContext(ioDispatcher) {
        val itemObj = buildJsonObject {
            put("title", title)
            if (!author.isNullOrBlank()) put("author", author)
            if (!isbn.isNullOrBlank()) put("isbn", isbn)
        }
        val batchArgs = buildJsonObject {
            put("books", buildJsonArray { add(itemObj) })
        }
        val payload = callToolWithSchemaFallback(
            toolName = TOOL_CREATE_BOOKS,
            primaryArgs = batchArgs,
            fallbackArgs = itemObj,
        )
        ReadwiseBook.listFromJsonElement(payload).firstOrNull()
            ?: throw ReadwiseMcpException(-1, "books_create_books returned no book record")
    }

    override suspend fun updateBook(
        bookId: String,
        shelf: String?,
        pageCount: Int?,
    ): ReadwiseBook? = withContext(ioDispatcher) {
        val itemObj = buildJsonObject {
            put("book_id", bookId)
            put("id", bookId)
            if (!shelf.isNullOrBlank()) put("shelf", shelf)
            if (pageCount != null && pageCount > 0) put("num_pages", pageCount)
        }
        val batchArgs = buildJsonObject {
            put("books", buildJsonArray { add(itemObj) })
        }
        val payload = callToolWithSchemaFallback(
            toolName = TOOL_UPDATE_BOOKS,
            primaryArgs = batchArgs,
            fallbackArgs = itemObj,
        )
        ReadwiseBook.listFromJsonElement(payload).firstOrNull()
    }

    override suspend fun createSession(session: BookSessionPayload) = withContext(ioDispatcher) {
        val sessionObj = buildJsonObject {
            put("book_id", session.bookId)
            put("start_time", session.startTimeIso)
            put("end_time", session.endTimeIso)
            put("duration_seconds", session.durationSeconds)
            put("progress_start", session.startProgress.coerceIn(0f, 1f))
            put("progress_end", session.endProgress.coerceIn(0f, 1f))
            session.startPage?.let { put("start_page", it) }
            session.endPage?.let { put("end_page", it) }
            session.pageCount?.let { put("num_pages", it) }
            put("post_to_feed", session.postToFeed)
        }
        val batchArgs = buildJsonObject {
            put("sessions", buildJsonArray { add(sessionObj) })
        }
        callToolWithSchemaFallback(
            toolName = TOOL_CREATE_SESSIONS,
            primaryArgs = batchArgs,
            fallbackArgs = sessionObj,
        )
        Unit
    }

    suspend fun resetSession() {
        sessionMutex.withLock {
            sessionId = null
            initializedForToken = null
        }
    }

    private suspend fun callToolWithSchemaFallback(
        toolName: String,
        primaryArgs: JsonObject,
        fallbackArgs: JsonObject,
    ): JsonElement? {
        return try {
            callTool(toolName, primaryArgs)
        } catch (err: ReadwiseMcpException) {
            if (err.code == -32602 || err.code == TOOL_RESULT_ERROR_CODE) {
                callTool(toolName, fallbackArgs)
            } else {
                throw err
            }
        }
    }

    suspend fun callTool(
        toolName: String,
        arguments: JsonObject = JsonObject(emptyMap()),
    ): JsonElement? {
        val token = requireToken()
        ensureInitialized(token)

        return try {
            executeToolCallOnce(token, toolName, arguments)
        } catch (expired: McpSessionExpiredException) {
            sessionMutex.withLock {
                sessionId = null
                initializedForToken = null
            }
            ensureInitialized(token)
            executeToolCallOnce(token, toolName, arguments)
        }
    }

    private suspend fun ensureInitialized(token: String) {
        if (initializedForToken == token) return
        sessionMutex.withLock {
            if (initializedForToken == token) return
            sessionId = null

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
                sendNotification(token, initializedNotification)
            }
            initializedForToken = token
        }
    }

    private fun executeToolCallOnce(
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
            token = token,
            payload = rpcRequest,
            expectedId = reqId,
            isInitHandshake = false,
        )
        return extractToolContent(toolName, resultObj)
    }

    private fun sendNotification(token: String, payload: JsonObject) {
        val requestBuilder = Request.Builder()
            .url(endpointUrl)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", TokenStorage.formatAuthHeader(token))
            .header("Content-Type", "application/json")
            .header("Accept", ACCEPT_STREAMABLE_HTTP)
        sessionId?.let { requestBuilder.header(HEADER_MCP_SESSION_ID, it) }

        okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
            response.header(HEADER_MCP_SESSION_ID)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                sessionId = it
            }
        }
    }

    private fun sendJsonRpcRequest(
        token: String,
        payload: JsonObject,
        expectedId: Long,
        isInitHandshake: Boolean,
    ): JsonObject {
        val activeSession = sessionId
        val requestBuilder = Request.Builder()
            .url(endpointUrl)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", TokenStorage.formatAuthHeader(token))
            .header("Content-Type", "application/json")
            .header("Accept", ACCEPT_STREAMABLE_HTTP)
        if (!isInitHandshake && !activeSession.isNullOrBlank()) {
            requestBuilder.header(HEADER_MCP_SESSION_ID, activeSession)
        }

        okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
            response.header(HEADER_MCP_SESSION_ID)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                sessionId = it
            }
            val rawBody = response.body?.string().orEmpty()
            if (!isInitHandshake && !activeSession.isNullOrBlank() &&
                (response.code == 404 || response.code == 400)
            ) {
                throw McpSessionExpiredException("MCP session expired (HTTP ${response.code})")
            }
            if (!response.isSuccessful) {
                throw ReadwiseApiException(
                    statusCode = response.code,
                    message = "MCP HTTP ${response.code}: ${rawBody.take(200)}",
                )
            }

            val contentType = response.header("Content-Type").orEmpty().lowercase()
            val envelope = parseRpcEnvelope(rawBody, contentType, expectedId)
                ?: throw ReadwiseMcpException(-32700, "Invalid or empty MCP JSON-RPC response")

            val errorObj = envelope["error"] as? JsonObject
            if (errorObj != null) {
                val code = (errorObj["code"] as? JsonPrimitive)?.intOrNull ?: -32000
                val msg = (errorObj["message"] as? JsonPrimitive)?.contentOrNull ?: "MCP RPC error"
                throw ReadwiseMcpException(code, msg)
            }

            return (envelope["result"] as? JsonObject) ?: JsonObject(emptyMap())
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
            return runCatching { ReadwiseJson.parseToJsonElement(trimmed).jsonObject }.getOrNull()
        }

        val events = ArrayList<JsonObject>()
        val currentDataLines = ArrayList<String>()

        fun flushEvent() {
            if (currentDataLines.isEmpty()) return
            val joined = currentDataLines.joinToString("\n").trim()
            currentDataLines.clear()
            if (joined.isEmpty() || joined == "[DONE]") return
            runCatching { ReadwiseJson.parseToJsonElement(joined).jsonObject }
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
            throw ReadwiseMcpException(TOOL_RESULT_ERROR_CODE, errText)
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
                    val parsed = runCatching { ReadwiseJson.parseToJsonElement(text) }.getOrNull()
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

    private fun requireToken(): String =
        authStore.currentToken?.takeIf { it.isNotBlank() }
            ?: throw ReadwiseApiException(401, "Missing Readwise access token")

    private class McpSessionExpiredException(message: String) : Exception(message)

    companion object {
        const val DEFAULT_MCP_ENDPOINT = "https://mcp2.readwise.io/mcp"
        const val HEADER_MCP_SESSION_ID = "Mcp-Session-Id"
        private const val ACCEPT_STREAMABLE_HTTP = "application/json, text/event-stream"
        private const val MCP_PROTOCOL_VERSION = "2025-03-26"
        private const val TOOL_RESULT_ERROR_CODE = -32001

        const val TOOL_LIST_BOOKS = "books_list_books"
        const val TOOL_CREATE_BOOKS = "books_create_books"
        const val TOOL_UPDATE_BOOKS = "books_update_books"
        const val TOOL_CREATE_SESSIONS = "books_create_sessions"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
