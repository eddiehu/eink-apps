package com.epod.reader.backends.readwise

import com.epod.reader.backends.common.SharedJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal object ReadwiseTags {
    const val FAVORITES_TAG = "favorites"

    fun parseJsonElement(element: JsonElement?): List<String> {
        if (element == null || element is JsonNull) return emptyList()
        val rawNames = when (element) {
            is JsonObject -> element.entries.mapNotNull { (key, value) ->
                val objName = ((value as? JsonObject)?.get("name") as? JsonPrimitive)
                    ?.contentOrNull
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                objName ?: key.trim().takeIf { it.isNotEmpty() }
            }
            is JsonArray -> element.mapNotNull { item ->
                when (item) {
                    is JsonPrimitive -> item.contentOrNull?.trim()
                    is JsonObject -> (item["name"] as? JsonPrimitive)?.contentOrNull?.trim()
                    else -> null
                }
            }
            else -> emptyList()
        }
        return normalizeTagList(rawNames)
    }

    fun normalizeTagList(tags: Collection<String>): List<String> {
        if (tags.isEmpty()) return emptyList()
        val seen = HashSet<String>(tags.size)
        val result = ArrayList<String>(tags.size)
        for (tag in tags) {
            val trimmed = tag.trim()
            if (trimmed.isEmpty()) continue
            if (seen.add(trimmed.lowercase())) {
                result.add(trimmed)
            }
        }
        return result
    }

    fun hasFavoriteTag(tags: Collection<String>): Boolean =
        tags.any { it.trim().equals(FAVORITES_TAG, ignoreCase = true) }

    fun withFavoriteTag(tags: Collection<String>, isFavorite: Boolean): List<String> {
        val deduped = normalizeTagList(tags)
        return if (isFavorite) {
            if (hasFavoriteTag(deduped)) deduped else deduped + FAVORITES_TAG
        } else {
            deduped.filterNot { it.equals(FAVORITES_TAG, ignoreCase = true) }
        }
    }

    fun encodeTagsJson(tags: Collection<String>): String =
        SharedJson.json.encodeToString(normalizeTagList(tags))

    fun decodeTagsJson(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            normalizeTagList(SharedJson.json.decodeFromString<List<String>>(raw))
        }.getOrDefault(emptyList())
    }
}
