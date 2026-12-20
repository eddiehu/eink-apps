package com.epod.reader.data

import com.epod.reader.engine.XRayEntityCategory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

const val XRAY_MAX_ERROR_MESSAGE_CHARS = 256

private val GEMINI_API_KEY_REGEX = Regex("^[!-~]{1,256}$")
private val GEMINI_MODEL_ID_REGEX = Regex("^[a-zA-Z0-9._-]{1,64}$")
private val GEMINI_API_KEY_PATTERN = Regex("AIza[0-9A-Za-z_-]{20,}")
private val QUERY_KEY_PATTERN = Regex("(?i)([?&](?:key|api_key)=)[^&\\s]+")
private val HEADER_KEY_PATTERN = Regex("(?i)(x-goog-api-key(?:\\s+value)?\\s*[:=]\\s*)\\S+")
private val CONTROL_AND_NEWLINE_REGEX = Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]+")

/**
 * Validates a Gemini API key for safe HTTP header transmission.
 * Accepts 1..256 printable non-whitespace US-ASCII characters (`0x21..0x7E`, `^[!-~]{1,256}$`)
 * and rejects whitespace, newlines, control chars, BOM, zero-width spaces, or non-ASCII chars.
 */
fun validateGeminiApiKey(raw: String): String? {
    if (raw.isEmpty() || raw.length > 256) return null
    if (!GEMINI_API_KEY_REGEX.matches(raw)) return null
    return raw
}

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
    if (!apiKey.isNullOrEmpty() && apiKey.length >= 4) {
        out = out.replace(apiKey, "[REDACTED]", ignoreCase = false)
    }
    val cleanKey = apiKey?.trim().orEmpty()
    if (cleanKey.length >= 4) {
        if (cleanKey != apiKey) {
            out = out.replace(cleanKey, "[REDACTED]", ignoreCase = false)
        }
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
    SELECTED,
}

data class XRayModelPreset(
    val kind: XRayModelPresetKind,
    val label: String,
    val modelId: String,
)

data class XRayAvailableModel(
    val id: String,
    val displayName: String,
)

object XRayModelCatalog {
    const val FLASH_MODEL_ID = "gemini-flash-latest"
    const val PRO_MODEL_ID = "gemini-pro-latest"
    const val DEFAULT_MODEL_ID = FLASH_MODEL_ID
    internal const val LEGACY_FLASH_MODEL_ID = "gemini-2.5-flash"
    internal const val LEGACY_PRO_MODEL_ID = "gemini-2.5-pro"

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

    fun migrateLegacyModelId(modelId: String): String = when (val trimmed = modelId.trim()) {
        LEGACY_FLASH_MODEL_ID -> FLASH_MODEL_ID
        LEGACY_PRO_MODEL_ID -> PRO_MODEL_ID
        else -> trimmed
    }

    fun presetKindFor(modelId: String): XRayModelPresetKind = when (modelId.trim()) {
        FLASH_MODEL_ID -> XRayModelPresetKind.FLASH
        PRO_MODEL_ID -> XRayModelPresetKind.PRO
        else -> XRayModelPresetKind.SELECTED
    }

    fun formatModelSummary(modelId: String): String = when (presetKindFor(modelId)) {
        XRayModelPresetKind.FLASH -> "Flash"
        XRayModelPresetKind.PRO -> "Pro"
        XRayModelPresetKind.SELECTED -> modelId.trim().ifEmpty { "Flash" }
    }

    fun resolveOrDefault(modelId: String?): String =
        modelId?.trim()?.let(::validateGeminiModelId) ?: DEFAULT_MODEL_ID
}

data class XRayCacheStats(
    val indexedBookCount: Int,
    val readyBookCount: Int,
    val totalBlockCount: Int,
    val totalEntityCount: Int,
    val estimatedBytes: Long,
    val totalTrackedBookCount: Int = indexedBookCount,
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
