package com.epod.reader.data.xray

import com.epod.common.BoundedResponseReader
import com.epod.common.ResponseTooLargeException
import com.epod.reader.backends.api.SameOriginOnlyTag
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * BYOK Gemini REST API client implementing [XRayLlmClient].
 *
 * Security invariants:
 * - Derives an isolated [OkHttpClient] from [baseHttpClient] (`readTimeout=90s`, `callTimeout=120s`,
 *   `followRedirects=false`, `followSslRedirects=false`), inheriting its connection pool and
 *   [com.epod.reader.backends.api.StrictTransportGuardInterceptor].
 * - Tags every request with [SameOriginOnlyTag] and transmits API keys strictly via `x-goog-api-key`
 *   after validating against [validateGeminiApiKey].
 * - Validates `modelId` against [validateGeminiModelId] and constructs paths strictly via
 *   [HttpUrl.Builder.addPathSegment].
 * - Enforces bounded response reads (`4 MB` success, `16 KB` error), scrubs API keys from all
 *   errors, rejects safety/recitation blocks as non-retryable [XRayError.ContentFiltered], and
 *   clamps all parsed JSON arrays and strings to hard safety bounds.
 */
class GeminiXRayLlmClient internal constructor(
    baseHttpClient: OkHttpClient,
    private val retryExecutor: XRayRetryExecutor = XRayRetryExecutor(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : XRayLlmClient {

    constructor(
        baseHttpClient: OkHttpClient,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        baseHttpClient = baseHttpClient,
        retryExecutor = XRayRetryExecutor(),
        baseUrl = DEFAULT_BASE_URL,
        ioDispatcher = ioDispatcher,
    )

    private val httpClient: OkHttpClient by lazy {
        baseHttpClient.newBuilder()
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private data class ThinkingFallbackKey(
        val modelId: String,
        val thinkingLevel: XRayThinkingLevel,
        val isInteractive: Boolean,
        val isPing: Boolean,
    )

    private val thinkingFallbackIndexCache = ConcurrentHashMap<ThinkingFallbackKey, Int>()

    private val baseHttpUrl: HttpUrl by lazy { baseUrl.toHttpUrl() }

    override suspend fun testConnection(
        apiKey: String,
        modelId: String,
        thinkingLevel: XRayThinkingLevel,
    ): String = withContext(ioDispatcher) {
        val validModel = requireValidModelId(modelId)
        postGeminiJson(
            apiKey = apiKey,
            modelId = validModel,
            thinkingLevel = thinkingLevel,
            isInteractive = true,
            isPing = true,
            buildRequestJson = { thinkingConfig ->
                GeminiXRayPromptsAndSchemas.buildPingRequestJson(thinkingConfig = thinkingConfig)
            },
        ) { bodyText ->
            GeminiXRayResponseParser.parsePingModelVersion(
                envelopeBody = bodyText,
                fallbackModelId = validModel,
            )
        }
    }

    override suspend fun listModels(
        apiKey: String,
    ): List<XRayAvailableModel> = withContext(ioDispatcher) {
        val cleanKey = requireCleanApiKey(apiKey)
        val seenIds = LinkedHashSet<String>()
        val collected = ArrayList<XRayAvailableModel>()
        val seenTokens = HashSet<String>()
        var nextPageToken: String? = null

        for (page in 0 until MAX_LIST_MODELS_PAGES) {
            val url = buildListModelsUrl(nextPageToken)
            val pageResult = executeGeminiRequest(
                apiKey = cleanKey,
                maxSuccessBodyBytes = MAX_LIST_MODELS_BODY_BYTES,
                buildRequest = { buildGeminiRequest(url = url, apiKey = cleanKey, jsonBody = null) },
            ) { bodyText ->
                GeminiXRayResponseParser.parseModelsListPage(bodyText)
            }
            for (model in pageResult.models) {
                if (collected.size >= MAX_LIST_MODELS_RESULTS) break
                if (seenIds.add(model.id)) {
                    collected.add(model)
                }
            }
            if (collected.size >= MAX_LIST_MODELS_RESULTS) break
            val token = pageResult.nextPageToken?.trim()?.takeIf { it.isNotEmpty() }
            if (token == null || !seenTokens.add(token)) break
            nextPageToken = token
        }

        GeminiXRayResponseParser.sortAvailableModels(collected)
    }

    override suspend fun indexBlock(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        blockIndex: Int,
        totalBlocks: Int,
        blockTitle: String,
        blockText: String,
        priorBlockSummaries: List<String>,
        priorStorySoFar: String?,
        activeEntities: List<XRayLlmActiveEntitySeed>,
        deadlineEpochMs: Long?,
        compactEntityRoster: List<XRayLlmCompactEntitySeed>,
        includeStorySoFar: Boolean,
        knownEntityIds: Set<String>,
        thinkingLevel: XRayThinkingLevel,
        priorStorySoFarThroughBlockIndex: Int?,
    ): XRayLlmBlockResult = withContext(ioDispatcher) {
        val userPrompt = GeminiXRayPromptsAndSchemas.buildIndexBlockUserPrompt(
            bookTitle = bookTitle,
            bookAuthor = bookAuthor,
            blockIndex = blockIndex,
            totalBlocks = totalBlocks,
            blockTitle = blockTitle,
            blockText = blockText,
            priorBlockSummaries = priorBlockSummaries,
            priorStorySoFar = priorStorySoFar,
            activeEntities = activeEntities,
            compactEntityRoster = compactEntityRoster,
            priorStorySoFarThroughBlockIndex = priorStorySoFarThroughBlockIndex,
        )
        val systemInstruction = GeminiXRayPromptsAndSchemas.buildIndexSystemInstruction(
            includeStorySoFar = includeStorySoFar,
        )
        val indexResponseSchema = GeminiXRayPromptsAndSchemas.buildIndexResponseSchema(
            includeStorySoFar = includeStorySoFar,
        )
        postGeminiJson(
            apiKey = apiKey,
            modelId = modelId,
            thinkingLevel = thinkingLevel,
            isInteractive = false,
            isPing = false,
            buildRequestJson = { thinkingConfig ->
                GeminiXRayPromptsAndSchemas.buildGenerateContentRequestJson(
                    systemInstruction = systemInstruction,
                    userPrompt = userPrompt,
                    responseSchema = indexResponseSchema,
                    maxOutputTokens = INDEX_MAX_OUTPUT_TOKENS,
                    thinkingConfig = thinkingConfig,
                )
            },
            deadlineEpochMs = deadlineEpochMs,
            maxInProcessRetryDelayMs = if (deadlineEpochMs != null) {
                XRayRetryExecutor.DEFAULT_BACKGROUND_MAX_IN_PROCESS_RETRY_DELAY_MS
            } else {
                null
            },
        ) { bodyText ->
            val candidateText = GeminiXRayResponseParser.extractVerifiedCandidateText(bodyText)
            GeminiXRayResponseParser.parseBoundedBlockResult(
                rawJsonText = candidateText,
                expectStorySoFar = includeStorySoFar,
                knownEntityIds = knownEntityIds,
            )
        }
    }

    override suspend fun refineRecap(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        priorStorySoFar: String?,
        excerptLabel: String,
        excerptText: String,
        thinkingLevel: XRayThinkingLevel,
    ): String = withContext(ioDispatcher) {
        val prompt = GeminiXRayPromptsAndSchemas.buildRefineRecapUserPrompt(
            bookTitle = bookTitle,
            bookAuthor = bookAuthor,
            priorStorySoFar = priorStorySoFar,
            excerptLabel = excerptLabel,
            excerptText = excerptText,
        )

        postGeminiJson(
            apiKey = apiKey,
            modelId = modelId,
            thinkingLevel = thinkingLevel,
            isInteractive = true,
            isPing = false,
            buildRequestJson = { thinkingConfig ->
                GeminiXRayPromptsAndSchemas.buildTextSchemaRequestJson(
                    systemInstruction = GeminiXRayPromptsAndSchemas.REFINE_RECAP_SYSTEM_INSTRUCTION,
                    userPrompt = prompt,
                    fieldName = "summary",
                    fieldDescription = "2 short paragraphs (~80-130 words total) in smooth, plain-English present tense, strictly spoiler-free and grounded in the provided excerpt and prior summary. Gloss established unfamiliar coined terms once in parentheses on first mention.",
                    maxOutputTokens = ONLINE_MAX_OUTPUT_TOKENS,
                    thinkingConfig = thinkingConfig,
                )
            },
        ) { bodyText ->
            val candidateText = GeminiXRayResponseParser.extractVerifiedCandidateText(bodyText)
            GeminiXRayResponseParser.parseSingleTextField(
                rawJsonText = candidateText,
                fieldName = "summary",
                maxChars = MAX_REFINEMENT_CHARS,
            )
        }
    }

    override suspend fun explainFromExcerpts(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        term: String,
        priorExcerpts: List<String>,
        currentPageContext: String?,
        thinkingLevel: XRayThinkingLevel,
    ): String = withContext(ioDispatcher) {
        val prompt = GeminiXRayPromptsAndSchemas.buildExplainFromExcerptsUserPrompt(
            bookTitle = bookTitle,
            bookAuthor = bookAuthor,
            term = term,
            priorExcerpts = priorExcerpts,
            currentPageContext = currentPageContext,
        )

        postGeminiJson(
            apiKey = apiKey,
            modelId = modelId,
            thinkingLevel = thinkingLevel,
            isInteractive = true,
            isPing = false,
            buildRequestJson = { thinkingConfig ->
                GeminiXRayPromptsAndSchemas.buildTextSchemaRequestJson(
                    systemInstruction = GeminiXRayPromptsAndSchemas.EXPLAIN_TERM_SYSTEM_INSTRUCTION,
                    userPrompt = prompt,
                    fieldName = "explanation",
                    fieldDescription = "2-3 smooth, plain-English present-tense sentences (<=60 words) strictly grounded in the provided excerpts, or a brief refusal if unattested.",
                    maxOutputTokens = ONLINE_MAX_OUTPUT_TOKENS,
                    thinkingConfig = thinkingConfig,
                )
            },
        ) { bodyText ->
            val candidateText = GeminiXRayResponseParser.extractVerifiedCandidateText(bodyText)
            GeminiXRayResponseParser.parseSingleTextField(
                rawJsonText = candidateText,
                fieldName = "explanation",
                maxChars = MAX_REFINEMENT_CHARS,
            )
        }
    }

    private suspend fun <T> postGeminiJson(
        apiKey: String,
        modelId: String,
        thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
        isInteractive: Boolean = false,
        isPing: Boolean = false,
        buildRequestJson: (thinkingConfig: JsonObject?) -> String,
        deadlineEpochMs: Long? = null,
        maxInProcessRetryDelayMs: Long? = null,
        parseSuccess: (String) -> T,
    ): T {
        val cleanKey = requireCleanApiKey(apiKey)
        val validModel = requireValidModelId(modelId)
        val url = buildGenerateContentUrl(validModel)
        val thinkingChain = GeminiXRayPromptsAndSchemas.buildThinkingConfigFallbackChain(
            modelId = validModel,
            thinkingLevel = thinkingLevel,
            isInteractive = isInteractive,
            isPing = isPing,
        )
        val fallbackKey = ThinkingFallbackKey(
            modelId = validModel,
            thinkingLevel = thinkingLevel,
            isInteractive = isInteractive,
            isPing = isPing,
        )
        val startIdx = (thinkingFallbackIndexCache[fallbackKey] ?: 0)
            .coerceIn(0, (thinkingChain.size - 1).coerceAtLeast(0))
        var lastError: XRayError.PermanentProtocol? = null
        for (idx in startIdx until thinkingChain.size) {
            val thinkingConfig = thinkingChain[idx]
            val requestJson = buildRequestJson(thinkingConfig)
            try {
                val result = executeGeminiRequest(
                    apiKey = cleanKey,
                    deadlineEpochMs = deadlineEpochMs,
                    maxInProcessRetryDelayMs = maxInProcessRetryDelayMs,
                    buildRequest = { buildGeminiRequest(url = url, apiKey = cleanKey, jsonBody = requestJson) },
                    parseSuccess = parseSuccess,
                )
                if (idx > 0) {
                    if (thinkingFallbackIndexCache.size >= MAX_THINKING_FALLBACK_CACHE_ENTRIES &&
                        !thinkingFallbackIndexCache.containsKey(fallbackKey)
                    ) {
                        thinkingFallbackIndexCache.clear()
                    }
                    thinkingFallbackIndexCache[fallbackKey] = idx
                }
                return result
            } catch (err: XRayError.PermanentProtocol) {
                val hasNextFallback = idx + 1 < thinkingChain.size
                if (thinkingConfig != null &&
                    hasNextFallback &&
                    err.statusCode == 400 &&
                    GeminiXRayPromptsAndSchemas.isThinkingConfigError(err.message)
                ) {
                    lastError = err
                    continue
                }
                throw err
            }
        }
        throw lastError ?: XRayError.PermanentProtocol(400, "Gemini API error (HTTP 400)")
    }

    private fun buildGeminiRequest(
        url: HttpUrl,
        apiKey: String,
        jsonBody: String?,
    ): Request = Request.Builder()
        .url(url)
        .apply {
            if (jsonBody == null) {
                get()
            } else {
                post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            }
        }
        .header(HEADER_API_KEY, apiKey)
        .header("Accept", "application/json")
        .tag(SameOriginOnlyTag::class.java, SameOriginOnlyTag(url.scheme, url.host, url.port))
        .build()

    private suspend fun <T> executeGeminiRequest(
        apiKey: String,
        deadlineEpochMs: Long? = null,
        maxInProcessRetryDelayMs: Long? = null,
        maxSuccessBodyBytes: Int = MAX_SUCCESS_BODY_BYTES,
        buildRequest: () -> Request,
        parseSuccess: (String) -> T,
    ): T {
        return try {
            retryExecutor.execute(
                buildRequest = buildRequest,
                callFactory = httpClient,
                deadlineEpochMs = deadlineEpochMs,
                maxInProcessRetryDelayMs = maxInProcessRetryDelayMs,
            ) { response, lastRetryAfterMs ->
                handleResponse(
                    response = response,
                    apiKey = apiKey,
                    lastRetryAfterMs = lastRetryAfterMs,
                    maxSuccessBodyBytes = maxSuccessBodyBytes,
                    parseSuccess = parseSuccess,
                )
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: XRayError) {
            throw err
        } catch (err: ResponseTooLargeException) {
            throw XRayError.MalformedResponse(
                redactApiKey("Gemini response exceeded size limit", apiKey),
            )
        } catch (err: IllegalArgumentException) {
            // Never propagate OkHttp/header IllegalArgumentException or attach a raw secret-bearing cause
            throw XRayError.PermanentProtocol(
                statusCode = 0,
                message = redactApiKey(err.message ?: "Invalid Gemini request", apiKey),
            )
        } catch (err: IOException) {
            throw XRayError.Network(
                redactApiKey(err.message ?: "Network error contacting Gemini", apiKey),
            )
        }
    }

    private fun <T> handleResponse(
        response: Response,
        apiKey: String,
        lastRetryAfterMs: Long?,
        maxSuccessBodyBytes: Int = MAX_SUCCESS_BODY_BYTES,
        parseSuccess: (String) -> T,
    ): T {
        val code = response.code
        if (response.isRedirect || code in 300..399) {
            throw XRayError.PermanentProtocol(
                statusCode = code,
                message = "Unexpected redirect from Gemini (HTTP $code)",
            )
        }
        if (code !in 200..299) {
            val rawErr = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
            val extractedMsg = GeminiXRayResponseParser.extractApiErrorMessage(rawErr)
                .ifBlank { "Gemini API error (HTTP $code)" }
            val safeMsg = redactApiKey(extractedMsg, apiKey)
            throw when {
                code == 401 || code == 403 -> XRayError.Unauthorized(code, safeMsg)
                code == 429 -> XRayError.RateLimited(lastRetryAfterMs, safeMsg)
                code in 500..599 -> XRayError.TransientServer(code, safeMsg)
                else -> XRayError.PermanentProtocol(code, safeMsg)
            }
        }
        val bodyText = try {
            BoundedResponseReader.readUtf8(
                body = response.body,
                maxBytes = maxSuccessBodyBytes,
                label = "Gemini response",
            )
        } catch (_: ResponseTooLargeException) {
            val limitMb = (maxSuccessBodyBytes / (1024 * 1024)).coerceAtLeast(1)
            throw XRayError.MalformedResponse(
                redactApiKey("Gemini response exceeded $limitMb MB limit", apiKey),
            )
        }
        return try {
            parseSuccess(bodyText)
        } catch (err: XRayError) {
            throw err
        } catch (err: IllegalArgumentException) {
            throw XRayError.MalformedResponse(
                redactApiKey(err.message ?: "Malformed JSON response from Gemini", apiKey),
            )
        } catch (err: SerializationException) {
            throw XRayError.MalformedResponse(
                redactApiKey(err.message ?: "Malformed JSON response from Gemini", apiKey),
            )
        }
    }

    internal fun buildGenerateContentUrl(validModelId: String): HttpUrl =
        baseHttpUrl.newBuilder()
            .addPathSegment("v1beta")
            .addPathSegment("models")
            .addPathSegment("$validModelId:generateContent")
            .build()

    internal fun buildListModelsUrl(pageToken: String? = null): HttpUrl =
        baseHttpUrl.newBuilder()
            .addPathSegment("v1beta")
            .addPathSegment("models")
            .addQueryParameter("pageSize", LIST_MODELS_PAGE_SIZE.toString())
            .apply {
                val cleanToken = pageToken?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanToken != null) {
                    addQueryParameter("pageToken", cleanToken)
                }
            }
            .build()

    internal data class ParsedModelsListPage(
        val models: List<XRayAvailableModel>,
        val nextPageToken: String?,
    )

    internal fun parseModelsListPage(rawBody: String): ParsedModelsListPage =
        GeminiXRayResponseParser.parseModelsListPage(rawBody)

    internal fun parsePingModelVersion(
        envelopeBody: String,
        fallbackModelId: String,
    ): String = GeminiXRayResponseParser.parsePingModelVersion(envelopeBody, fallbackModelId)

    internal fun extractVerifiedCandidateText(envelopeBody: String): String =
        GeminiXRayResponseParser.extractVerifiedCandidateText(envelopeBody)

    internal fun parseBoundedBlockResult(
        rawJsonText: String,
        expectStorySoFar: Boolean = true,
        knownEntityIds: Set<String> = emptySet(),
    ): XRayLlmBlockResult = GeminiXRayResponseParser.parseBoundedBlockResult(
        rawJsonText = rawJsonText,
        expectStorySoFar = expectStorySoFar,
        knownEntityIds = knownEntityIds,
    )

    internal fun buildIndexResponseSchema(
        includeStorySoFar: Boolean = true,
    ): JsonObject = GeminiXRayPromptsAndSchemas.buildIndexResponseSchema(includeStorySoFar)

    private fun requireCleanApiKey(apiKey: String): String {
        if (apiKey.isEmpty() || apiKey.all { it == ' ' }) {
            throw XRayError.MissingApiKey()
        }
        return validateGeminiApiKey(apiKey.trim(' '))
            ?: throw XRayError.Unauthorized(0, "Gemini API key contains invalid characters")
    }

    private fun requireValidModelId(modelId: String): String =
        validateGeminiModelId(modelId)
            ?: throw XRayError.InvalidModelId("Invalid Gemini model ID")

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        const val HEADER_API_KEY = "x-goog-api-key"

        const val READ_TIMEOUT_SECONDS = 90L
        const val CALL_TIMEOUT_SECONDS = 120L
        private const val MAX_THINKING_FALLBACK_CACHE_ENTRIES = 32

        const val MAX_SUCCESS_BODY_BYTES = 4 * 1024 * 1024
        const val MAX_LIST_MODELS_BODY_BYTES = 2 * 1024 * 1024
        const val MAX_ERROR_BODY_BYTES = 16 * 1024
        const val LIST_MODELS_PAGE_SIZE = 1000
        const val MAX_LIST_MODELS_PAGES = 3
        const val MAX_LIST_MODELS_RESULTS = 200

        const val MAX_ENTITIES_PER_BLOCK = 40
        const val MAX_ALIASES_PER_ENTITY = 12
        const val MAX_MERGES_PER_BLOCK = 16
        const val MAX_ENTITY_ID_CHARS = 64
        const val MAX_NAME_CHARS = 120
        const val MAX_ALIAS_CHARS = 120
        const val MAX_BIO_CHARS = 600
        const val MAX_EVENT_CHARS = 400
        const val MAX_BLOCK_SUMMARY_CHARS = 1_500
        const val MAX_STORY_SO_FAR_CHARS = 3_500
        const val MAX_REFINEMENT_CHARS = 2_000
        const val MAX_INDEX_BLOCK_CHARS = 32_000
        internal const val MAX_SEED_BIO_PROMPT_CHARS = 200
        internal const val INDEX_MAX_OUTPUT_TOKENS = 16_384
        internal const val ONLINE_MAX_OUTPUT_TOKENS = 4_096
        internal const val TEST_CONNECTION_MAX_OUTPUT_TOKENS = 256

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun buildThinkingConfig(
            modelId: String,
            thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
            isInteractive: Boolean = false,
            isPing: Boolean = false,
        ): JsonObject? = GeminiXRayPromptsAndSchemas.buildThinkingConfig(
            modelId = modelId,
            thinkingLevel = thinkingLevel,
            isInteractive = isInteractive,
            isPing = isPing,
        )

        internal fun buildThinkingConfigFallbackChain(
            modelId: String,
            thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
            isInteractive: Boolean = false,
            isPing: Boolean = false,
        ): List<JsonObject?> = GeminiXRayPromptsAndSchemas.buildThinkingConfigFallbackChain(
            modelId = modelId,
            thinkingLevel = thinkingLevel,
            isInteractive = isInteractive,
            isPing = isPing,
        )

        internal fun isSupportedXRayModelId(modelId: String): Boolean =
            GeminiXRayResponseParser.isSupportedXRayModelId(modelId)

        internal fun sortAvailableModels(models: List<XRayAvailableModel>): List<XRayAvailableModel> =
            GeminiXRayResponseParser.sortAvailableModels(models)

        internal fun wrapBookExcerpt(rawText: String): String =
            GeminiXRayPromptsAndSchemas.wrapBookExcerpt(rawText)

        internal fun wrapPriorContext(rawText: String): String =
            GeminiXRayPromptsAndSchemas.wrapPriorContext(rawText)

        internal fun normalizeEntityId(raw: String?): String =
            GeminiXRayResponseParser.normalizeEntityId(raw)

        internal fun capString(raw: String?, maxChars: Int): String =
            GeminiXRayResponseParser.capString(raw, maxChars)

        internal fun buildIndexSystemInstruction(includeStorySoFar: Boolean): String =
            GeminiXRayPromptsAndSchemas.buildIndexSystemInstruction(includeStorySoFar)
    }
}
