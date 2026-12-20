package com.epod.reader.data

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

const val XRAY_MAX_ERROR_MESSAGE_CHARS = 256

private val GEMINI_MODEL_ID_REGEX = Regex("^[a-zA-Z0-9._-]{1,64}$")
private val GEMINI_API_KEY_PATTERN = Regex("AIza[0-9A-Za-z_-]{20,}")
private val QUERY_KEY_PATTERN = Regex("(?i)([?&](?:key|api_key)=)[^&\\s]+")
private val HEADER_KEY_PATTERN = Regex("(?i)(x-goog-api-key\\s*[:=]\\s*)\\S+")
private val CONTROL_AND_NEWLINE_REGEX = Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]+")

/**
 * Validates a Gemini model identifier for safe path segment insertion.
 * Accepts 1..64 characters matching `^[a-zA-Z0-9._-]{1,64}$` and rejects `.`, `..`,
 * and any `..` traversal substring. Returns the validated ID or `null` if invalid.
 */
fun validateGeminiModelId(modelId: String): String? {
    if (modelId.isEmpty() || modelId.length > 64) return null
    if (modelId == "." || modelId == ".." || modelId.contains("..")) return null
    if (!GEMINI_MODEL_ID_REGEX.matches(modelId)) return null
    return modelId
}

/**
 * Scrubs any exact [apiKey] occurrence (raw or URL-encoded), Google `AIza...` key tokens,
 * and header/query key parameters from an error message, collapsing control characters and
 * capping output to [maxLength] characters (default 256).
 */
fun redactApiKey(
    message: String?,
    apiKey: String? = null,
    maxLength: Int = XRAY_MAX_ERROR_MESSAGE_CHARS,
): String {
    var out = message.orEmpty()
    val cleanKey = apiKey?.trim().orEmpty()
    if (cleanKey.length >= 4) {
        out = out.replace(cleanKey, "[REDACTED]", ignoreCase = false)
        val encodedKey = runCatching {
            URLEncoder.encode(cleanKey, StandardCharsets.UTF_8.name())
        }.getOrNull()
        if (!encodedKey.isNullOrEmpty() && encodedKey != cleanKey) {
            out = out.replace(encodedKey, "[REDACTED]", ignoreCase = false)
        }
    }
    out = GEMINI_API_KEY_PATTERN.replace(out, "[REDACTED]")
    out = QUERY_KEY_PATTERN.replace(out, "$1[REDACTED]")
    out = HEADER_KEY_PATTERN.replace(out, "$1[REDACTED]")
    out = CONTROL_AND_NEWLINE_REGEX.replace(out, " ").trim()
    val cap = maxLength.coerceAtLeast(1)
    if (out.length <= cap) return out
    return if (cap == 1) "…" else out.substring(0, cap - 1).trimEnd() + "…"
}

enum class XRayModelPresetKind {
    FLASH,
    PRO,
    CUSTOM,
}

data class XRayModelPreset(
    val kind: XRayModelPresetKind,
    val label: String,
    val modelId: String,
)

object XRayModelCatalog {
    const val FLASH_MODEL_ID = "gemini-2.5-flash"
    const val PRO_MODEL_ID = "gemini-2.5-pro"
    const val DEFAULT_MODEL_ID = FLASH_MODEL_ID

    val presets: List<XRayModelPreset> = listOf(
        XRayModelPreset(
            kind = XRayModelPresetKind.FLASH,
            label = "Flash",
            modelId = FLASH_MODEL_ID,
        ),
        XRayModelPreset(
            kind = XRayModelPresetKind.PRO,
            label = "Pro",
            modelId = PRO_MODEL_ID,
        ),
    )

    fun presetKindFor(modelId: String): XRayModelPresetKind = when (modelId.trim()) {
        FLASH_MODEL_ID -> XRayModelPresetKind.FLASH
        PRO_MODEL_ID -> XRayModelPresetKind.PRO
        else -> XRayModelPresetKind.CUSTOM
    }

    fun resolveOrDefault(modelId: String?): String =
        modelId?.trim()?.let(::validateGeminiModelId) ?: DEFAULT_MODEL_ID
}

enum class XRayEntityCategory(val displayLabel: String) {
    CHARACTER("People"),
    CONCEPT("Lore"),
    PLACE("Places");

    companion object {
        fun fromWireOrNull(raw: String?): XRayEntityCategory? = when (raw?.trim()?.uppercase(Locale.US)) {
            "CHARACTER", "PERSON", "PEOPLE" -> CHARACTER
            "CONCEPT", "LORE", "FACTION", "ARTIFACT", "TERM" -> CONCEPT
            "PLACE", "LOCATION", "PLACES" -> PLACE
            else -> null
        }

        fun fromStorageOrDefault(raw: String?): XRayEntityCategory =
            fromWireOrNull(raw) ?: CONCEPT
    }
}

enum class XRayBookIndexStatus {
    NOT_INDEXED,
    QUEUED,
    INDEXING,
    PAUSED,
    READY,
    FAILED,
    STALE;

    val isActiveOrPending: Boolean
        get() = this == QUEUED || this == INDEXING

    companion object {
        fun fromStorage(raw: String?): XRayBookIndexStatus =
            entries.firstOrNull { it.name == raw } ?: NOT_INDEXED
    }
}

data class XRayBlockChunk(
    val blockIndex: Int,
    val title: String,
    val startDocBlockIndex: Int,
    val endDocBlockIndexExclusive: Int,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val wordCount: Int,
    val text: String,
    val actIndex: Int = 0,
)

data class XRayIndexingEstimate(
    val blockCount: Int,
    val totalWords: Int,
    val estimatedInputTokens: Int,
    val estimatedOutputTokens: Int,
    val estimatedTotalTokens: Int,
    val estimatedApiCalls: Int,
)

data class XRayChunkedBook(
    val docId: String,
    val contentHash: String,
    val chunks: List<XRayBlockChunk>,
    val estimate: XRayIndexingEstimate,
)

data class XRayBlockSummary(
    val blockIndex: Int,
    val title: String,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val blockSummary: String?,
    val storySoFar: String?,
    val actIndex: Int = 0,
)

data class XRayEntityTimelineEntry(
    val blockIndex: Int,
    val blockTitle: String,
    val bioSnapshot: String,
    val eventInBlock: String,
)

data class XRayEntityCard(
    val entityId: String,
    val category: XRayEntityCategory,
    val canonicalName: String,
    val aliases: List<String>,
    val firstBlockIndex: Int,
    val latestBio: String,
    val timeline: List<XRayEntityTimelineEntry>,
    val lastSeenBlockIndex: Int,
)

data class XRayMentionExcerpt(
    val blockIndex: Int,
    val globalCharOffset: Int,
    val chapterTitle: String?,
    val snippet: String,
    val matchStartInSnippet: Int,
    val matchEndInSnippet: Int,
)

data class XRaySessionRecapRange(
    val sessionId: Long,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val startCharOffset: Int?,
    val endCharOffset: Int?,
    val startBlockIndex: Int,
    val endBlockIndexExclusive: Int,
)

data class XRayRecapSnapshot(
    val docId: String,
    val status: XRayBookIndexStatus,
    val totalBlocks: Int,
    val completedBlocks: Int,
    val cutoffBlockExclusive: Int,
    val effectiveCutoff: Int,
    val currentChapterTitle: String?,
    val lastCompletedBlockTitle: String?,
    val isStale: Boolean,
    val lastSession: XRaySessionRecapRange?,
    val lastSessionSummaries: List<XRayBlockSummary>,
    val recentBlocks: List<XRayBlockSummary>,
    val storySoFar: String?,
    val lastError: String? = null,
)

data class XRayCacheStats(
    val indexedBookCount: Int,
    val readyBookCount: Int,
    val totalBlockCount: Int,
    val totalEntityCount: Int,
    val estimatedBytes: Long,
)

data class XRayLlmActiveEntitySeed(
    val entityId: String,
    val canonicalName: String,
    val category: XRayEntityCategory,
    val aliases: List<String>,
    val latestBio: String,
)

data class XRayLlmEntityDelta(
    val entityId: String,
    val name: String,
    val category: XRayEntityCategory,
    val aliases: List<String> = emptyList(),
    val bioSnapshot: String,
    val eventInBlock: String,
)

data class XRayLlmAliasMerge(
    val sourceEntityId: String,
    val targetEntityId: String,
)

data class XRayLlmBlockResult(
    val blockSummary: String,
    val storySoFar: String,
    val entityDeltas: List<XRayLlmEntityDelta>,
    val aliasMerges: List<XRayLlmAliasMerge> = emptyList(),
)

sealed class XRayError(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class MissingApiKey(
        message: String = "Add a Gemini API key in AI X-Ray settings",
    ) : XRayError(message)

    class InvalidModelId(
        message: String = "Invalid Gemini model ID",
    ) : XRayError(message)

    class Unauthorized(
        val statusCode: Int,
        message: String,
    ) : XRayError(message)

    class RateLimited(
        val retryAfterMs: Long?,
        message: String,
    ) : XRayError(message)

    class ContentFiltered(
        val reason: String,
        message: String,
    ) : XRayError(message)

    class ResponseTruncated(
        message: String,
    ) : XRayError(message)

    class MalformedResponse(
        message: String,
        cause: Throwable? = null,
    ) : XRayError(message, cause)

    class Network(
        message: String,
        cause: Throwable? = null,
    ) : XRayError(message, cause)

    class TransientServer(
        val statusCode: Int,
        message: String,
    ) : XRayError(message)

    class PermanentProtocol(
        val statusCode: Int,
        message: String,
    ) : XRayError(message)

    val isPermanent: Boolean
        get() = this is MissingApiKey ||
            this is InvalidModelId ||
            this is Unauthorized ||
            this is ContentFiltered ||
            this is PermanentProtocol
}
