package com.epod.reader.api

import com.epod.reader.engine.HtmlEntities
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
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
    val tags: JsonElement? = null,
) {
    fun parsedTagNames(): List<String> = ReadwiseTags.parseJsonElement(tags)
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
        const val MAX_SUMMARY_CHARS = PlainTextSanitizer.MAX_SUMMARY_CHARS
        private val FIRST_INT_REGEX = Regex("\\d+")

        fun normalizeSummary(raw: String?, maxChars: Int = MAX_SUMMARY_CHARS): String =
            PlainTextSanitizer.sanitizeSummary(raw, maxChars)
    }
}

object PlainTextSanitizer {
    const val MAX_SUMMARY_PRECAP_CHARS = 4096
    const val MAX_FIELD_PRECAP_CHARS = 2048
    const val MAX_SUMMARY_CHARS = 280
    const val MAX_TITLE_CHARS = 512
    const val MAX_AUTHOR_CHARS = 256
    const val MAX_SOURCE_NAME_CHARS = 128
    const val MAX_URL_CHARS = 2048

    private val BLOCK_SPACE_TAGS = setOf(
        "br", "p", "div", "li", "ul", "ol", "tr", "td", "th",
        "blockquote", "hr", "h1", "h2", "h3", "h4", "h5", "h6",
        "section", "article", "header", "footer",
    )

    fun sanitizeSummary(raw: String?, maxChars: Int = MAX_SUMMARY_CHARS): String =
        sanitizePlainText(raw, maxChars = maxChars, preCapChars = MAX_SUMMARY_PRECAP_CHARS)

    fun sanitizeTitle(raw: String?, maxChars: Int = MAX_TITLE_CHARS): String =
        sanitizePlainText(raw, maxChars = maxChars, preCapChars = MAX_FIELD_PRECAP_CHARS)

    fun sanitizeAuthor(raw: String?, maxChars: Int = MAX_AUTHOR_CHARS): String =
        sanitizePlainText(raw, maxChars = maxChars, preCapChars = MAX_FIELD_PRECAP_CHARS)

    fun sanitizeSourceName(raw: String?, maxChars: Int = MAX_SOURCE_NAME_CHARS): String =
        sanitizePlainText(raw, maxChars = maxChars, preCapChars = MAX_FIELD_PRECAP_CHARS)

    fun sanitizeHttpUrl(raw: String?, maxChars: Int = MAX_URL_CHARS): String? {
        if (raw.isNullOrBlank() || maxChars <= 0) return null
        val start = raw.indexOfFirst { !it.isWhitespace() }
        if (start < 0) return null
        val sliceEnd = minOf(raw.length, start + maxChars + 64)
        val capped = truncateUtf16Safe(raw.substring(start, sliceEnd), maxChars + 64)
        val out = StringBuilder(minOf(capped.length, maxChars))
        for (ch in capped) {
            if (ch.isWhitespace() || ch == '\u00A0' || isControlOrBidiChar(ch)) continue
            out.append(ch)
        }
        val cleaned = truncateUtf16Safe(out.toString(), maxChars)
        val validHttp = (cleaned.startsWith("http://", ignoreCase = true) && cleaned.length > 7) ||
            (cleaned.startsWith("https://", ignoreCase = true) && cleaned.length > 8)
        return if (validHttp) cleaned else null
    }

    fun sanitizePlainText(
        raw: String?,
        maxChars: Int,
        preCapChars: Int = MAX_FIELD_PRECAP_CHARS,
    ): String {
        if (raw.isNullOrBlank() || maxChars <= 0 || preCapChars <= 0) return ""
        val wasPreCapped = raw.length > preCapChars
        val capped = truncateUtf16Safe(raw, preCapChars)
        val tagStripped = stripHtmlTags(capped, dropUnclosedTrailingTag = wasPreCapped)
        val decoded = HtmlEntities.decode(tagStripped)
        val cleaned = stripControlBidiAndCollapseSpaces(decoded)
        if (cleaned.length <= maxChars) return cleaned
        return truncateUtf16Safe(cleaned, maxChars).trimEnd()
    }

    fun truncateUtf16Safe(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return if (end <= 0) "" else text.substring(0, end)
    }

    private fun stripHtmlTags(input: String, dropUnclosedTrailingTag: Boolean): String {
        val firstLt = input.indexOf('<')
        if (firstLt < 0) return input
        val len = input.length
        val out = StringBuilder(len)
        out.append(input, 0, firstLt)
        var i = firstLt
        while (i < len) {
            val ch = input[i]
            if (ch == '<' && i + 1 < len) {
                val c1 = input[i + 1]
                val looksLikeTag = c1.isAsciiLetter() ||
                    c1 == '!' ||
                    c1 == '?' ||
                    (c1 == '/' && i + 2 < len && input[i + 2].isAsciiLetter())
                if (looksLikeTag) {
                    val closeIdx = input.indexOf('>', i + 1)
                    if (closeIdx > i) {
                        val nameStart = if (c1 == '/') i + 2 else i + 1
                        var nameEnd = nameStart
                        while (nameEnd < closeIdx && input[nameEnd].isAsciiAlnum()) {
                            nameEnd++
                        }
                        if (nameEnd > nameStart) {
                            val tagName = input.substring(nameStart, nameEnd).lowercase()
                            if (tagName in BLOCK_SPACE_TAGS) {
                                out.append(' ')
                            }
                        }
                        i = closeIdx + 1
                        continue
                    } else if (dropUnclosedTrailingTag) {
                        break
                    }
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun stripControlBidiAndCollapseSpaces(input: String): String {
        if (input.isEmpty()) return ""
        val out = StringBuilder(input.length)
        for (ch in input) {
            if (ch.isWhitespace() || ch == '\u00A0') {
                if (out.isNotEmpty() && out[out.length - 1] != ' ') {
                    out.append(' ')
                }
            } else if (!isControlOrBidiChar(ch)) {
                out.append(ch)
            }
        }
        if (out.isNotEmpty() && out[out.length - 1] == ' ') {
            out.setLength(out.length - 1)
        }
        return out.toString()
    }

    private fun isControlOrBidiChar(ch: Char): Boolean {
        val code = ch.code
        return code in 0x0000..0x001F ||
            code in 0x007F..0x009F ||
            ch == '\u200E' ||
            ch == '\u200F' ||
            ch in '\u202A'..'\u202E' ||
            ch in '\u2066'..'\u2069' ||
            ch == '\u061C'
    }

    private fun Char.isAsciiLetter(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z'

    private fun Char.isAsciiAlnum(): Boolean =
        isAsciiLetter() || this in '0'..'9'
}

data class BulkUpdateOutcome(
    val succeededIds: Set<String> = emptySet(),
    val permanentFailedIds: Set<String> = emptySet(),
    val transientFailedIds: Set<String> = emptySet(),
)

object ReadwiseTags {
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
        ReadwiseJson.encodeToString(normalizeTagList(tags))

    fun decodeTagsJson(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            normalizeTagList(ReadwiseJson.decodeFromString<List<String>>(raw))
        }.getOrDefault(emptyList())
    }
}

@Serializable
data class ReaderUpdateRequest(
    @SerialName("reading_progress") val readingProgress: Float? = null,
    val location: String? = null,
    val seen: Boolean? = null,
    val tags: List<String>? = null,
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
data class ReaderSaveUrlRequest(
    val url: String,
    val location: String? = null,
)

@Serializable
data class ReaderSaveUrlResponse(
    val id: String = "",
    val url: String = "",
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

    val isDidNotFinish: Boolean
        get() {
            val s = normalizedShelf ?: return false
            return s == "did_not_finish" || s == "dnf" || s == "abandoned"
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
            val rawTitle = obj.firstString("title", "book_title")
                ?: productObj?.firstString("title")
            val title = PlainTextSanitizer.sanitizeTitle(rawTitle).ifEmpty { "Untitled Book" }
            val rawAuthor = obj.firstAuthor("author", "authors", "author_name")
                ?: productObj?.firstAuthor("author", "authors")
            val author = PlainTextSanitizer.sanitizeAuthor(rawAuthor).takeIf { it.isNotEmpty() }
            val shelf = obj.firstString("status", "shelf", "reading_status")
            val pageCount = obj.firstInt("manual_total_pages", "num_pages", "page_count", "pages")
                ?: productObj?.firstInt("page_count", "num_pages", "pages")
            val rawCoverUrl = obj.firstString("cover_image_url", "image_url", "cover_url")
                ?: productObj?.firstString("cover_url", "cover_thumbnail_url")
            val coverUrl = PlainTextSanitizer.sanitizeHttpUrl(rawCoverUrl)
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
                "finished_reading_at",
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

open class ReadwiseApiException(
    val statusCode: Int,
    message: String,
) : Exception(message)

class RemoteDocumentDeletedException(
    val docId: String,
    message: String = "Document $docId no longer exists on Readwise",
) : ReadwiseApiException(404, message)

class ReadwiseMcpException(
    val code: Int,
    message: String,
) : Exception(message)

object ReadwiseTimestamps {
    private const val MIN_EPOCH_SECONDS = 100_000_000L
    private const val EPOCH_SECONDS_CUTOFF = 100_000_000_000L

    fun parseEpochMs(raw: String?): Long {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) } ?: return 0L
        if (text.length == 4 && text.all(Char::isDigit)) {
            val year = text.toIntOrNull()
            if (year != null && year in 1000..9999) {
                return runCatching {
                    LocalDate.of(year, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                }.getOrDefault(0L)
            }
            return 0L
        }
        if (text.length == 8 && text.all(Char::isDigit)) {
            val year = text.substring(0, 4).toIntOrNull()
            val month = text.substring(4, 6).toIntOrNull()
            val day = text.substring(6, 8).toIntOrNull()
            if (year != null && month != null && day != null && year in 1000..9999) {
                return runCatching {
                    LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                }.getOrDefault(0L)
            }
            return 0L
        }
        text.toLongOrNull()?.let { numeric ->
            if (numeric < MIN_EPOCH_SECONDS) return 0L
            return if (numeric < EPOCH_SECONDS_CUTOFF) numeric * 1000L else numeric
        }
        text.toDoubleOrNull()?.let { dbl ->
            if (!dbl.isFinite() || dbl < MIN_EPOCH_SECONDS.toDouble()) return 0L
            return if (dbl < EPOCH_SECONDS_CUTOFF.toDouble()) {
                (dbl * 1000.0).roundToLong()
            } else {
                dbl.roundToLong()
            }
        }
        val normalized = if (' ' in text && 'T' !in text) text.replaceFirst(' ', 'T') else text
        runCatching { return Instant.parse(text).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(normalized).toInstant().toEpochMilli() }
        runCatching {
            return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        runCatching {
            return LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC).toEpochMilli()
        }
        return 0L
    }

    fun parseJsonEpochMs(element: JsonElement?): Long {
        if (element == null || element is JsonNull) return 0L
        val prim = element as? JsonPrimitive ?: return 0L
        return parseEpochMs(prim.contentOrNull)
    }

    fun formatEpochMs(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).toString()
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
