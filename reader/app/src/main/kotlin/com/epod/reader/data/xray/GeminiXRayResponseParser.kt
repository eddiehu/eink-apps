package com.epod.reader.data.xray

import com.epod.reader.backends.common.SharedJson
import com.epod.reader.engine.xray.XRayEntityCategory
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Owns bounded JSON response parsing, safety/recitation block validation, model-list filtering
 * & ranking, and entity/string clamping for [GeminiXRayLlmClient].
 */
internal object GeminiXRayResponseParser {

    private const val MAX_REASON_CHARS = 64
    private val ENTITY_ID_INVALID_CHARS = Regex("[^a-z0-9_-]+")
    private val ENTITY_ID_MULTI_UNDERSCORE = Regex("_+")
    private val FILTERED_FINISH_REASONS = setOf(
        "SAFETY",
        "RECITATION",
        "BLOCKLIST",
        "PROHIBITED_CONTENT",
        "SPII",
        "IMAGE_SAFETY",
        "LANGUAGE",
    )
    private val GEMINI_VERSION_REGEX = Regex("^gemini-(\\d+)(?:\\.(\\d+))?(?:-|$)", RegexOption.IGNORE_CASE)
    private val EXCLUDED_MODEL_SUBSTRINGS = listOf(
        "embedding",
        "imagen",
        "veo",
        "aqa",
        "tts",
        "native-audio",
        "audio-",
        "robotics",
        "computer-use",
        "image-generation",
        "bisociative",
        "-image",
        "nano-banana",
        "omni-",
        "transcribe",
    )

    fun parseModelsListPage(rawBody: String): GeminiXRayLlmClient.ParsedModelsListPage {
        val root = runCatching {
            SharedJson.json.parseToJsonElement(rawBody) as? JsonObject
        }.getOrNull() ?: throw XRayError.MalformedResponse("Invalid models list response from Gemini")

        val nextPageToken = root["nextPageToken"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val rawModelsEl = root["models"]
        if (rawModelsEl == null || rawModelsEl is JsonNull) {
            return GeminiXRayLlmClient.ParsedModelsListPage(models = emptyList(), nextPageToken = nextPageToken)
        }
        val rawModels = rawModelsEl as? JsonArray
            ?: throw XRayError.MalformedResponse("Gemini models field was not an array")

        val parsed = ArrayList<XRayAvailableModel>()
        val seenOnPage = HashSet<String>()
        for (el in rawModels) {
            val obj = el as? JsonObject ?: continue
            val rawName = obj["name"].asStringOrNull()?.trim() ?: continue
            val strippedId = rawName.removePrefix("models/").trim()
            val validId = validateGeminiModelId(strippedId) ?: continue
            if (!isSupportedXRayModelId(validId)) continue

            val methods = obj["supportedGenerationMethods"] as? JsonArray ?: continue
            val supportsGenerateContent = methods.any { it.asStringOrNull() == "generateContent" }
            if (!supportsGenerateContent) continue
            if (!seenOnPage.add(validId)) continue

            val displayName = capString(obj["displayName"].asStringOrNull(), GeminiXRayLlmClient.MAX_NAME_CHARS)
                .ifEmpty { validId }
            parsed.add(XRayAvailableModel(id = validId, displayName = displayName))
        }
        return GeminiXRayLlmClient.ParsedModelsListPage(models = parsed, nextPageToken = nextPageToken)
    }

    fun parsePingModelVersion(
        envelopeBody: String,
        fallbackModelId: String,
    ): String {
        val root = runCatching {
            SharedJson.json.parseToJsonElement(envelopeBody) as? JsonObject
        }.getOrNull() ?: throw XRayError.MalformedResponse("Gemini returned non-JSON body")

        val resolvedModelVersion = root["modelVersion"]
            .requireOptionalStringOrNull("modelVersion")
            ?.let { redactApiKey(it, apiKey = null, maxLength = GeminiXRayLlmClient.MAX_NAME_CHARS) }
            ?.takeIf { it.isNotEmpty() }

        val promptFeedback = root["promptFeedback"] as? JsonObject
        val rawBlockReason = promptFeedback?.get("blockReason").asStringOrNull()?.trim()
        if (!rawBlockReason.isNullOrEmpty() &&
            !rawBlockReason.equals("BLOCK_REASON_UNSPECIFIED", ignoreCase = true) &&
            resolvedModelVersion == null
        ) {
            val safeReason = redactApiKey(rawBlockReason, apiKey = null, maxLength = MAX_REASON_CHARS)
            throw XRayError.ContentFiltered(
                reason = safeReason,
                message = "Content filtered by Gemini ($safeReason)",
            )
        }

        if (resolvedModelVersion != null) {
            return resolvedModelVersion
        }

        val candidates = root["candidates"] as? JsonArray
        val firstCandidate = candidates?.firstOrNull() as? JsonObject
            ?: throw XRayError.MalformedResponse("Gemini returned no candidates")
        val rawFinishReason = firstCandidate["finishReason"].asStringOrNull()
            ?.trim()
            ?.uppercase(Locale.US)
            .orEmpty()
        if (rawFinishReason in FILTERED_FINISH_REASONS) {
            val safeReason = redactApiKey(rawFinishReason, apiKey = null, maxLength = MAX_REASON_CHARS)
            throw XRayError.ContentFiltered(
                reason = safeReason,
                message = "Response filtered by Gemini ($safeReason)",
            )
        }
        return fallbackModelId
    }

    fun extractVerifiedCandidateText(envelopeBody: String): String {
        val root = runCatching {
            SharedJson.json.parseToJsonElement(envelopeBody) as? JsonObject
        }.getOrNull() ?: throw XRayError.MalformedResponse("Gemini returned non-JSON body")

        val promptFeedback = root["promptFeedback"] as? JsonObject
        val rawBlockReason = promptFeedback?.get("blockReason").asStringOrNull()?.trim()
        if (!rawBlockReason.isNullOrEmpty() && !rawBlockReason.equals("BLOCK_REASON_UNSPECIFIED", ignoreCase = true)) {
            val safeReason = redactApiKey(rawBlockReason, apiKey = null, maxLength = MAX_REASON_CHARS)
            throw XRayError.ContentFiltered(
                reason = safeReason,
                message = "Content filtered by Gemini ($safeReason)",
            )
        }

        val candidates = root["candidates"] as? JsonArray
        val firstCandidate = candidates?.firstOrNull() as? JsonObject
            ?: throw XRayError.MalformedResponse("Gemini returned no candidates")

        val rawFinishReason = firstCandidate["finishReason"].asStringOrNull()
            ?.trim()
            ?.uppercase(Locale.US)
            .orEmpty()
        val safeFinishReason = if (rawFinishReason.isEmpty()) {
            ""
        } else {
            redactApiKey(rawFinishReason, apiKey = null, maxLength = MAX_REASON_CHARS)
        }

        when {
            rawFinishReason in FILTERED_FINISH_REASONS -> {
                throw XRayError.ContentFiltered(
                    reason = safeFinishReason,
                    message = "Response filtered by Gemini ($safeFinishReason)",
                )
            }
            rawFinishReason == "MAX_TOKENS" -> {
                throw XRayError.ResponseTruncated("Gemini output truncated (MAX_TOKENS)")
            }
            rawFinishReason != "STOP" -> {
                throw XRayError.MalformedResponse(
                    "Unexpected Gemini finishReason: ${safeFinishReason.ifEmpty { "missing" }}",
                )
            }
        }

        val content = firstCandidate["content"] as? JsonObject
            ?: throw XRayError.MalformedResponse("Gemini candidate missing content")
        val parts = content["parts"] as? JsonArray
            ?: throw XRayError.MalformedResponse("Gemini candidate missing parts")

        val text = buildString {
            for (part in parts) {
                val obj = part as? JsonObject ?: continue
                val t = obj["text"].asStringOrNull()
                if (!t.isNullOrEmpty()) append(t)
            }
        }.trim()
        if (text.isEmpty()) {
            throw XRayError.MalformedResponse("Gemini candidate contained empty text")
        }
        return text
    }

    fun parseBoundedBlockResult(
        rawJsonText: String,
        expectStorySoFar: Boolean = true,
        knownEntityIds: Set<String> = emptySet(),
    ): XRayLlmBlockResult {
        val cleanedJson = stripOptionalCodeFence(rawJsonText)
        val obj = runCatching {
            SharedJson.json.parseToJsonElement(cleanedJson) as? JsonObject
        }.getOrNull() ?: throw XRayError.MalformedResponse("Gemini block output was not a JSON object")

        val blockSummary = capString(
            obj["blockSummary"].requireOptionalStringOrNull("blockSummary"),
            GeminiXRayLlmClient.MAX_BLOCK_SUMMARY_CHARS,
        )
        if (blockSummary.isEmpty()) {
            throw XRayError.MalformedResponse("Gemini block output missing blockSummary")
        }

        val storySoFar: String? = if (!expectStorySoFar) {
            null
        } else {
            capString(
                obj["storySoFar"].requireOptionalStringOrNull("storySoFar"),
                GeminiXRayLlmClient.MAX_STORY_SO_FAR_CHARS,
            ).ifEmpty { null }
        }

        val deltas = ArrayList<XRayLlmEntityDelta>()
        val seenEntityIds = HashSet<String>()
        val rawDeltas = obj["entityDeltas"] as? JsonArray
        if (rawDeltas != null) {
            for (el in rawDeltas) {
                if (deltas.size >= GeminiXRayLlmClient.MAX_ENTITIES_PER_BLOCK) break
                val item = el as? JsonObject ?: continue
                val entityId = normalizeEntityId(item["entityId"].requireOptionalStringOrNull("entityId"))
                val name = capString(item["name"].requireOptionalStringOrNull("name"), GeminiXRayLlmClient.MAX_NAME_CHARS)
                val category = XRayEntityCategory.fromWireOrNull(
                    item["category"].requireOptionalStringOrNull("category"),
                )
                if (entityId.isEmpty() || name.isEmpty() || category == null) continue
                if (!seenEntityIds.add(entityId)) continue

                val bioSnapshot = capString(
                    item["bioSnapshot"].requireOptionalStringOrNull("bioSnapshot"),
                    GeminiXRayLlmClient.MAX_BIO_CHARS,
                )
                val eventInBlock = capString(
                    item["eventInBlock"].requireOptionalStringOrNull("eventInBlock"),
                    GeminiXRayLlmClient.MAX_EVENT_CHARS,
                )
                val aliases = ArrayList<String>()
                val seenAliases = HashSet<String>()
                seenAliases.add(name.lowercase(Locale.US))
                val rawAliases = item["aliases"] as? JsonArray
                if (rawAliases != null) {
                    for (aEl in rawAliases) {
                        if (aliases.size >= GeminiXRayLlmClient.MAX_ALIASES_PER_ENTITY) break
                        val a = capString(aEl.asStringOrNull(), GeminiXRayLlmClient.MAX_ALIAS_CHARS)
                        if (a.length >= 2 && seenAliases.add(a.lowercase(Locale.US))) {
                            aliases.add(a)
                        }
                    }
                }
                val resolvedBio = if (entityId in knownEntityIds) {
                    bioSnapshot
                } else {
                    bioSnapshot.ifEmpty { eventInBlock }
                }
                deltas.add(
                    XRayLlmEntityDelta(
                        entityId = entityId,
                        name = name,
                        category = category,
                        aliases = aliases,
                        bioSnapshot = resolvedBio,
                        eventInBlock = eventInBlock.ifEmpty { bioSnapshot },
                    ),
                )
            }
        }

        val merges = ArrayList<XRayLlmAliasMerge>()
        val seenMergePairs = HashSet<Pair<String, String>>()
        val rawMerges = obj["aliasMerges"] as? JsonArray
        if (rawMerges != null) {
            for (el in rawMerges) {
                if (merges.size >= GeminiXRayLlmClient.MAX_MERGES_PER_BLOCK) break
                val item = el as? JsonObject ?: continue
                val src = normalizeEntityId(item["sourceEntityId"].requireOptionalStringOrNull("sourceEntityId"))
                val dst = normalizeEntityId(item["targetEntityId"].requireOptionalStringOrNull("targetEntityId"))
                if (src.isEmpty() || dst.isEmpty() || src == dst) continue
                if (seenMergePairs.add(src to dst)) {
                    merges.add(XRayLlmAliasMerge(sourceEntityId = src, targetEntityId = dst))
                }
            }
        }

        return XRayLlmBlockResult(
            blockSummary = blockSummary,
            storySoFar = storySoFar,
            entityDeltas = deltas,
            aliasMerges = merges,
        )
    }

    fun parseSingleTextField(
        rawJsonText: String,
        fieldName: String,
        maxChars: Int,
    ): String {
        val cleaned = stripOptionalCodeFence(rawJsonText)
        val obj = runCatching {
            SharedJson.json.parseToJsonElement(cleaned) as? JsonObject
        }.getOrNull() ?: throw XRayError.MalformedResponse("Gemini response was not a JSON object")
        val value = capString(obj[fieldName].requireOptionalStringOrNull(fieldName), maxChars)
        if (value.isEmpty()) {
            throw XRayError.MalformedResponse("Gemini response missing '$fieldName'")
        }
        return value
    }

    fun extractApiErrorMessage(rawBody: String): String {
        if (rawBody.isBlank()) return ""
        val parsed = runCatching {
            val root = SharedJson.json.parseToJsonElement(rawBody) as? JsonObject
            val errObj = root?.get("error") as? JsonObject
            errObj?.get("message").asStringOrNull()
        }.getOrNull()
        return parsed?.takeIf { it.isNotBlank() } ?: rawBody
    }

    fun isSupportedXRayModelId(modelId: String): Boolean {
        val lower = modelId.lowercase(Locale.US)
        if (!lower.startsWith("gemini-")) return false
        return EXCLUDED_MODEL_SUBSTRINGS.none { lower.contains(it) }
    }

    fun sortAvailableModels(models: List<XRayAvailableModel>): List<XRayAvailableModel> {
        fun familyRank(lowerId: String): Int = when {
            lowerId.contains("flash-lite") -> 3
            lowerId.contains("neon") || lowerId.contains("pro") -> 0
            lowerId.contains("helium") || lowerId.contains("hydrogen") || lowerId.contains("flash") -> 1
            lowerId.contains("carbon") || lowerId.contains("argon") -> 2
            else -> 4
        }

        return models.sortedWith(
            compareBy<XRayAvailableModel>(
                { model ->
                    val lower = model.id.lowercase(Locale.US)
                    when {
                        GEMINI_VERSION_REGEX.containsMatchIn(lower) -> 0
                        lower.endsWith("-latest") -> 1
                        else -> 2
                    }
                },
                { model ->
                    val match = GEMINI_VERSION_REGEX.find(model.id.lowercase(Locale.US))
                    -(match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0)
                },
                { model ->
                    val match = GEMINI_VERSION_REGEX.find(model.id.lowercase(Locale.US))
                    -(match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0)
                },
                { model ->
                    val lower = model.id.lowercase(Locale.US)
                    if (lower.contains("-preview") || lower.contains("-exp")) 1 else 0
                },
                { model -> familyRank(model.id.lowercase(Locale.US)) },
                { model -> model.id.lowercase(Locale.US) },
            ),
        )
    }

    fun normalizeEntityId(raw: String?): String {
        val lowered = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (lowered.isEmpty()) return ""
        val cleaned = ENTITY_ID_MULTI_UNDERSCORE.replace(
            ENTITY_ID_INVALID_CHARS.replace(lowered, "_"),
            "_",
        ).trim('_', '-')
        return cleaned.take(GeminiXRayLlmClient.MAX_ENTITY_ID_CHARS)
    }

    fun capString(raw: String?, maxChars: Int): String {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.length <= maxChars) return cleaned
        return cleaned.substring(0, (maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
    }

    private fun JsonElement?.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.requireOptionalStringOrNull(fieldName: String): String? = when (this) {
        null, is JsonNull -> null
        is JsonPrimitive -> contentOrNull
        else -> throw XRayError.MalformedResponse("Gemini field '$fieldName' was not a JSON primitive")
    }

    private fun stripOptionalCodeFence(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline < 0) return trimmed
        val lastFence = trimmed.lastIndexOf("```")
        if (lastFence <= firstNewline) return trimmed
        return trimmed.substring(firstNewline + 1, lastFence).trim()
    }
}
