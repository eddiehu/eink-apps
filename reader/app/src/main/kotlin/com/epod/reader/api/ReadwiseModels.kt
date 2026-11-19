package com.epod.reader.api

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType

internal val READWISE_JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

internal fun TokenStorage.requireToken(): String =
    currentToken?.takeIf { it.isNotBlank() }
        ?: throw ReadwiseApiException(401, "Missing Readwise access token")

@OptIn(ExperimentalSerializationApi::class)
val ReadwiseJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    isLenient = true
    explicitNulls = false
}

@Serializable
data class ReaderListResponse(
    val count: Int = 0,
    val nextPageCursor: String? = null,
    val results: List<ReaderApiDocument> = emptyList(),
)

@Serializable
data class ReaderApiDocument(
    val id: String = "",
    val url: String = "",
    @SerialName("source_url") val sourceUrl: String? = null,
    val title: String? = null,
    val author: String? = null,
    @SerialName("site_name") val siteName: String? = null,
    val summary: String? = null,
    val category: String? = null,
    val location: String? = null,
    @SerialName("word_count") val wordCount: Int? = null,
    @SerialName("reading_time") val readingTime: JsonElement? = null,
    @SerialName("reading_progress") val readingProgress: Float = 0f,
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("raw_source_url") val rawSourceUrl: String? = null,
    @SerialName("html_content") val htmlContent: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("saved_at") val savedAt: String? = null,
    @SerialName("last_moved_at") val lastMovedAt: String? = null,
    @SerialName("published_date") val publishedDate: JsonElement? = null,
    @SerialName("first_opened_at") val firstOpenedAt: String? = null,
    @SerialName("last_opened_at") val lastOpenedAt: String? = null,
) {
    fun estimatedReadingMinutes(): Int {
        val raw = (readingTime as? JsonPrimitive)?.contentOrNull?.trim()
        if (!raw.isNullOrEmpty()) {
            raw.toIntOrNull()?.let { if (it > 0) return it }
            val match = FIRST_INT_REGEX.find(raw)?.value?.toIntOrNull()
            if (match != null && match > 0) return match
            if (raw.contains("less than", ignoreCase = true)) return 1
        }
        val words = wordCount ?: 0
        if (words <= 0) return 0
        return (words / 220.0).roundToInt().coerceAtLeast(1)
    }

    fun resolvedPublishedAtMs(): Long {
        ReadwiseTimestamps.parseJsonEpochMs(publishedDate).takeIf { it > 0L }?.let { return it }
        ReadwiseTimestamps.parseEpochMs(savedAt).takeIf { it > 0L }?.let { return it }
        ReadwiseTimestamps.parseEpochMs(createdAt).takeIf { it > 0L }?.let { return it }
        return 0L
    }

    fun normalizedSummary(maxChars: Int = MAX_SUMMARY_CHARS): String =
        normalizeSummary(summary, maxChars)

    companion object {
        const val MAX_SUMMARY_CHARS = 280
        private val FIRST_INT_REGEX = Regex("\\d+")
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun normalizeSummary(raw: String?, maxChars: Int = MAX_SUMMARY_CHARS): String {
            if (raw.isNullOrBlank() || maxChars <= 0) return ""
            val collapsed = raw.trim().replace(WHITESPACE_REGEX, " ")
            if (collapsed.length <= maxChars) return collapsed
            return collapsed.substring(0, maxChars).trimEnd()
        }
    }
}

@Serializable
data class ReaderUpdateRequest(
    @SerialName("reading_progress") val readingProgress: Float? = null,
    val location: String? = null,
    val seen: Boolean? = null,
)

@Serializable
data class ReaderBulkUpdateItem(
    val id: String,
    val seen: Boolean? = null,
    val location: String? = null,
    @SerialName("reading_progress") val readingProgress: Float? = null,
)

@Serializable
data class ReaderBulkUpdateRequest(
    val updates: List<ReaderBulkUpdateItem>,
)

@Serializable
data class ReadwiseBook(
    val id: String,
    val title: String,
    val author: String? = null,
    val shelf: String? = null,
    val pageCount: Int? = null,
    val coverUrl: String? = null,
    val isbn: String? = null,
    val asin: String? = null,
    val readerDocId: String? = null,
    val progress: Float? = null,
    val updatedAt: String? = null,
) {
    val normalizedShelf: String?
        get() = shelf?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')

    val isFinished: Boolean
        get() {
            val s = normalizedShelf ?: return false
            return s == "finished" || s == "read" || s == "completed"
        }

    val isCurrentlyReading: Boolean
        get() {
            val s = normalizedShelf ?: return false
            return s == "currently_reading" || s == "reading" || s == "in_progress"
        }

    companion object {
        fun fromJsonObject(obj: JsonObject): ReadwiseBook? {
            val id = obj.firstString("id", "book_id", "user_book_id") ?: return null
            val productObj = obj["product"] as? JsonObject
            val title = obj.firstString("title", "book_title")
                ?: productObj?.firstString("title")
                ?: "Untitled Book"
            val author = obj.firstAuthor("author", "authors", "author_name")
                ?: productObj?.firstAuthor("author", "authors")
            val shelf = obj.firstString("status", "shelf", "reading_status")
            val pageCount = obj.firstInt("manual_total_pages", "num_pages", "page_count", "pages")
                ?: productObj?.firstInt("page_count", "num_pages", "pages")
            val coverUrl = obj.firstString("cover_image_url", "image_url", "cover_url")
                ?: productObj?.firstString("cover_url", "cover_thumbnail_url")
            val isbn = obj.firstString("isbn", "isbn13", "isbn_13", "isbn10")
                ?: productObj?.firstString("isbn")
            val asin = obj.firstString("asin") ?: productObj?.firstString("asin")
            val readerDocId = obj.firstString("reader_doc_id", "document_id", "reader_document_id")
                ?: productObj?.firstString("reader_doc_id", "document_id")
            val progress = obj.firstFloat("progress")?.takeIf { it in 0f..1f }
            val updatedAt = obj.firstString(
                "updated",
                "updated_at",
                "status_changed_at",
                "last_read_at",
                "modified_at",
                "created",
                "created_at",
            )
            return ReadwiseBook(
                id = id,
                title = title,
                author = author,
                shelf = shelf,
                pageCount = pageCount,
                coverUrl = coverUrl,
                isbn = isbn,
                asin = asin,
                readerDocId = readerDocId,
                progress = progress,
                updatedAt = updatedAt,
            )
        }

        fun listFromJsonElement(element: JsonElement?): List<ReadwiseBook> {
            if (element == null || element is JsonNull) return emptyList()
            return when (element) {
                is JsonArray -> element.mapNotNull { (it as? JsonObject)?.let(::fromJsonObject) }
                is JsonObject -> {
                    for (key in listOf("books", "results", "items", "data")) {
                        val nested = element[key]
                        if (nested is JsonArray) {
                            return nested.mapNotNull { (it as? JsonObject)?.let(::fromJsonObject) }
                        }
                        if (nested is JsonObject) {
                            fromJsonObject(nested)?.let { return listOf(it) }
                            val innerList = listFromJsonElement(nested)
                            if (innerList.isNotEmpty()) return innerList
                        }
                    }
                    val singleBook = (element["book"] as? JsonObject)?.let(::fromJsonObject)
                        ?: fromJsonObject(element)
                    listOfNotNull(singleBook)
                }
                else -> emptyList()
            }
        }
    }
}

@Serializable
data class BookSessionPayload(
    @SerialName("book_id") val bookId: String,
    @SerialName("start_time") val startTimeIso: String,
    @SerialName("end_time") val endTimeIso: String,
    @SerialName("duration_seconds") val durationSeconds: Int,
    @SerialName("start_progress") val startProgress: Float,
    @SerialName("end_progress") val endProgress: Float,
    @SerialName("start_page") val startPage: Int? = null,
    @SerialName("end_page") val endPage: Int? = null,
    @SerialName("page_count") val pageCount: Int? = null,
    @SerialName("timezone") val timezone: String? = null,
    @SerialName("post_to_feed") val postToFeed: Boolean = false,
)

class ReadwiseApiException(
    val statusCode: Int,
    message: String,
) : Exception(message)

class ReadwiseMcpException(
    val code: Int,
    message: String,
) : Exception(message)

object ReadwiseTimestamps {
    private const val EPOCH_SECONDS_CUTOFF = 100_000_000_000L

    fun parseEpochMs(raw: String?): Long {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return 0L
        text.toLongOrNull()?.let { numeric ->
            if (numeric <= 0L) return 0L
            return if (numeric < EPOCH_SECONDS_CUTOFF) numeric * 1000L else numeric
        }
        text.toDoubleOrNull()?.let { dbl ->
            if (dbl.isFinite() && dbl > 0.0) {
                return if (dbl < EPOCH_SECONDS_CUTOFF.toDouble()) {
                    (dbl * 1000.0).roundToLong()
                } else {
                    dbl.roundToLong()
                }
            }
        }
        runCatching { return Instant.parse(text).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(text).toInstant().toEpochMilli() }
        runCatching {
            return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        return 0L
    }

    fun parseJsonEpochMs(element: JsonElement?): Long {
        if (element == null || element is JsonNull) return 0L
        val prim = element as? JsonPrimitive ?: return 0L
        if (!prim.isString) {
            prim.longOrNull?.let { numeric ->
                if (numeric <= 0L) return 0L
                return if (numeric < EPOCH_SECONDS_CUTOFF) numeric * 1000L else numeric
            }
            prim.doubleOrNull?.let { dbl ->
                if (!dbl.isFinite() || dbl <= 0.0) return 0L
                return if (dbl < EPOCH_SECONDS_CUTOFF.toDouble()) {
                    (dbl * 1000.0).roundToLong()
                } else {
                    dbl.roundToLong()
                }
            }
        }
        return parseEpochMs(prim.contentOrNull)
    }

    fun formatIsoInstant(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).toString()

    fun formatIso(epochMs: Long): String =
        formatIsoInstant(epochMs)

    fun formatEpochMs(epochMs: Long): String =
        formatIsoInstant(epochMs)
}

private fun JsonObject.firstString(vararg keys: String): String? {
    for (key in keys) {
        val el = this[key] ?: continue
        if (el is JsonNull) continue
        val prim = el as? JsonPrimitive ?: continue
        val text = prim.contentOrNull?.trim()
        if (!text.isNullOrEmpty() && text != "null") {
            return text
        }
    }
    return null
}

private fun JsonObject.firstAuthor(vararg keys: String): String? {
    for (key in keys) {
        val el = this[key] ?: continue
        when (el) {
            is JsonPrimitive -> {
                val text = el.contentOrNull?.trim()
                if (!text.isNullOrEmpty() && text != "null") return text
            }
            is JsonArray -> {
                val joined = el.mapNotNull { item ->
                    when (item) {
                        is JsonPrimitive -> item.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                        is JsonObject -> item.firstString("name", "full_name")
                        else -> null
                    }
                }.joinToString(", ")
                if (joined.isNotEmpty()) return joined
            }
            is JsonObject -> {
                el.firstString("name", "full_name")?.let { return it }
            }
        }
    }
    return null
}

private fun JsonObject.firstInt(vararg keys: String): Int? {
    for (key in keys) {
        val prim = this[key] as? JsonPrimitive ?: continue
        prim.intOrNull?.let { return it }
        prim.longOrNull?.toInt()?.let { return it }
        prim.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
    }
    return null
}

private fun JsonObject.firstFloat(vararg keys: String): Float? {
    for (key in keys) {
        val el = this[key] ?: continue
        if (el is JsonNull) continue
        val prim = el as? JsonPrimitive ?: continue
        val value = prim.doubleOrNull?.toFloat()
            ?: prim.contentOrNull?.trim()?.toFloatOrNull()
        if (value != null && value.isFinite()) {
            return value
        }
    }
    return null
}
