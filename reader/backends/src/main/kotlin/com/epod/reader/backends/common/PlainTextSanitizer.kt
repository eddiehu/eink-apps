package com.epod.reader.backends.common

import com.epod.common.HtmlEntities
import kotlin.math.roundToInt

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

    fun estimateWordCount(rawText: String?): Int {
        val plain = sanitizePlainText(rawText, maxChars = 50_000, preCapChars = 50_000)
        if (plain.isEmpty()) return 0
        var count = 0
        var inWord = false
        for (ch in plain) {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                inWord = true
                count++
            }
        }
        return count
    }

    fun estimateReadingMinutes(wordCount: Int, wordsPerMinute: Double = 220.0): Int =
        if (wordCount > 0) (wordCount / wordsPerMinute).roundToInt().coerceAtLeast(1) else 0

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
