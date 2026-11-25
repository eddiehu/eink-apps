package com.epod.podcasts.data

data class TimestampSpan(
    val startIndex: Int,
    val endIndex: Int,
    val label: String,
    val positionMs: Long,
)

data class ShowNotesBlock(
    val text: String,
    val isHeading: Boolean = false,
    val isBullet: Boolean = false,
    val timestamps: List<TimestampSpan> = emptyList(),
)

data class ParsedShowNotes(
    val plainText: String,
    val blocks: List<ShowNotesBlock>,
) {
    val allTimestamps: List<TimestampSpan>
        get() = blocks.flatMap { it.timestamps }
}

object ShowNotesParser {
    const val MAX_SHOW_NOTES_CHARS = 512 * 1024

    private val HORIZONTAL_WHITESPACE_REGEX = Regex("[ \\t\\x0B\\f\\r]+")
    private val ENTITY_REGEX =
        Regex("&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,7})|([A-Za-z][A-Za-z0-9]{1,15}));")

    /**
     * Matches standalone `mm:ss`, `mmm:ss`, or `h:mm:ss` / `hh:mm:ss` timestamps
     * bounded by non-alphanumeric/non-colon/non-slash characters so URLs (`http://...`) and ratios are ignored.
     */
    private val TIMESTAMP_REGEX =
        Regex("(?<![A-Za-z0-9:/])(?:(\\d{1,2}):(\\d{2}):(\\d{2})|(\\d{1,3}):(\\d{2}))(?![A-Za-z0-9:])")

    private val IGNORED_SUBTREE_TAGS = setOf("script", "style", "head", "noscript", "svg")
    private val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val BLOCK_CONTAINER_TAGS = setOf(
        "hr",
        "p",
        "div",
        "section",
        "article",
        "blockquote",
        "pre",
        "ul",
        "ol",
        "tr",
        "table",
    )

    private const val HEADING_MARKER = "\u0001H:"
    private const val BULLET_MARKER = "\u0001B:"
    private const val END_MARKER = "\u0001E"

    fun capHtml(rawHtml: String): String =
        if (rawHtml.length > MAX_SHOW_NOTES_CHARS) {
            rawHtml.substring(0, MAX_SHOW_NOTES_CHARS)
        } else {
            rawHtml
        }

    fun parse(rawHtml: String?): ParsedShowNotes {
        if (rawHtml.isNullOrBlank()) {
            return ParsedShowNotes(plainText = "", blocks = emptyList())
        }

        val capped = capHtml(rawHtml)
        val hasHtmlTags = containsHtmlTags(capped)
        val scanned = scanHtmlLinearly(capped, hasHtmlTags = hasHtmlTags)
        val decoded = ChapterTextDecoding.remapC1Controls(decodeHtmlEntities(scanned))

        val rawLines = decoded.split('\n')
        val blocks = mutableListOf<ShowNotesBlock>()
        var pendingHeading = false
        var pendingBullet = false

        for (rawLine in rawLines) {
            var line = rawLine
            var lineStartsHeading = false
            var lineStartsBullet = false
            var lineEndsContainer = false

            if (line.startsWith(HEADING_MARKER)) {
                lineStartsHeading = true
                pendingHeading = false
                pendingBullet = false
                line = line.removePrefix(HEADING_MARKER)
            } else if (line.startsWith(BULLET_MARKER)) {
                lineStartsBullet = true
                pendingBullet = false
                pendingHeading = false
                line = line.removePrefix(BULLET_MARKER)
            }

            if (END_MARKER in line) {
                lineEndsContainer = true
                line = line.replace(END_MARKER, "")
            }

            // Strip any stray internal markers if nested heading/list tags existed on the same line
            line = line.replace(HEADING_MARKER, "").replace(BULLET_MARKER, "")
            line = line.replace(HORIZONTAL_WHITESPACE_REGEX, " ").trim()

            if (line.isEmpty()) {
                if (lineEndsContainer) {
                    pendingHeading = false
                    pendingBullet = false
                } else {
                    if (lineStartsHeading) pendingHeading = true
                    if (lineStartsBullet) pendingBullet = true
                }
                continue
            }

            val isHeading = lineStartsHeading || pendingHeading
            val isBullet = !isHeading && (lineStartsBullet || pendingBullet)
            pendingHeading = false
            pendingBullet = false

            val displayLine = if (isBullet && !line.startsWith("•")) "• $line" else line
            val timestamps = extractTimestamps(displayLine)
            blocks.add(
                ShowNotesBlock(
                    text = displayLine,
                    isHeading = isHeading,
                    isBullet = isBullet,
                    timestamps = timestamps,
                ),
            )
        }

        val plainText = blocks.joinToString(separator = "\n\n") { it.text }
        return ParsedShowNotes(
            plainText = plainText,
            blocks = blocks,
        )
    }

    private data class TagHeader(
        val tagName: String,
        val isClosing: Boolean,
        val isSelfClosing: Boolean,
        val isDeclarationOrPi: Boolean = false,
    )

    private fun parseHtmlTagName(s: String, ltIndex: Int, gtPos: Int): TagHeader? {
        if (gtPos <= ltIndex + 1 || gtPos >= s.length) return null
        val next = s[ltIndex + 1]

        if (next == '!') {
            if (s.startsWith("<!--", ltIndex) || s.startsWith("<![CDATA[", ltIndex)) {
                return TagHeader("!", isClosing = false, isSelfClosing = true, isDeclarationOrPi = true)
            }
            if (ltIndex + 9 <= gtPos &&
                s.regionMatches(ltIndex + 2, "DOCTYPE", 0, 7, ignoreCase = true) &&
                (ltIndex + 9 == gtPos || s[ltIndex + 9].isWhitespace())
            ) {
                return TagHeader("!doctype", isClosing = false, isSelfClosing = true, isDeclarationOrPi = true)
            }
            return null
        }

        if (next == '?') {
            if (ltIndex + 2 < gtPos && isAsciiLetter(s[ltIndex + 2])) {
                return TagHeader("?", isClosing = false, isSelfClosing = true, isDeclarationOrPi = true)
            }
            return null
        }

        var isClosing = false
        var pos = ltIndex + 1
        if (next == '/') {
            isClosing = true
            pos++
            while (pos < gtPos && s[pos].isWhitespace()) {
                pos++
            }
        }

        if (pos >= gtPos || !isAsciiLetter(s[pos])) return null
        val nameStart = pos
        pos++
        while (pos < gtPos && (isAsciiAlphaNum(s[pos]) || s[pos] == '-')) {
            pos++
        }

        if (pos < gtPos && s[pos] == ':') {
            // Allow XML namespace tags (e.g. <itunes:summary>) ONLY when ':' is followed by an ASCII letter;
            // rejects autolinks such as <https://example.com> where ':' is followed by '/'.
            if (pos + 1 < gtPos && isAsciiLetter(s[pos + 1])) {
                pos += 2
                while (pos < gtPos && (isAsciiAlphaNum(s[pos]) || s[pos] == '-')) {
                    pos++
                }
            } else {
                return null
            }
        }

        val nameEnd = pos
        val validBoundary = nameEnd == gtPos ||
            s[nameEnd].isWhitespace() ||
            (!isClosing && s[nameEnd] == '/' && nameEnd + 1 == gtPos)
        if (!validBoundary) {
            return null
        }

        var trailingIdx = gtPos - 1
        while (trailingIdx >= nameEnd && s[trailingIdx].isWhitespace()) {
            trailingIdx--
        }
        val isSelfClosing = !isClosing && trailingIdx >= nameEnd && s[trailingIdx] == '/'

        return TagHeader(
            tagName = s.substring(nameStart, nameEnd).lowercase(),
            isClosing = isClosing,
            isSelfClosing = isSelfClosing,
        )
    }

    private fun containsHtmlTags(s: String): Boolean {
        val len = s.length
        var i = 0
        var nextGtPos = -2
        while (i < len) {
            if (s[i] == '<' && i + 1 < len) {
                if (s.startsWith("<!--", i) || s.startsWith("<![CDATA[", i)) return true
                val next = s[i + 1]
                if (next == '/' || next == '!' || next == '?' || isAsciiLetter(next)) {
                    if (nextGtPos != -1 && nextGtPos <= i + 1) {
                        nextGtPos = s.indexOf('>', i + 2)
                    }
                    if (nextGtPos < 0) {
                        return s.indexOf("<!--", i + 1) >= 0 || s.indexOf("<![CDATA[", i + 1) >= 0
                    }
                    if (parseHtmlTagName(s, i, nextGtPos) != null) {
                        return true
                    }
                }
            }
            i++
        }
        return false
    }

    /**
     * Single-pass `O(N)` HTML tag/comment scanner with monotonic `'>'` and closing-tag lookups
     * so unclosed `'<'`, `"<!--"`, or `"<script>"` sequences never trigger quadratic re-scanning.
     */
    private fun scanHtmlLinearly(s: String, hasHtmlTags: Boolean): String {
        val len = s.length
        val out = StringBuilder(len)
        var i = 0
        var nextGtPos = -2

        while (i < len) {
            val ch = s[i]
            if (ch == '\u0001') {
                i++
                continue
            }

            if (ch == '<' && i + 1 < len) {
                if (s.startsWith("<!--", i)) {
                    val commentEnd = s.indexOf("-->", i + 4)
                    i = if (commentEnd >= 0) commentEnd + 3 else len
                    continue
                }
                if (s.startsWith("<![CDATA[", i)) {
                    val cdataEnd = s.indexOf("]]>", i + 9)
                    if (cdataEnd >= 0) {
                        out.append(s, i + 9, cdataEnd)
                        i = cdataEnd + 3
                    } else {
                        out.append(s, i + 9, len)
                        i = len
                    }
                    continue
                }

                val next = s[i + 1]
                if (next == '/' || next == '!' || next == '?' || isAsciiLetter(next)) {
                    if (nextGtPos != -1 && nextGtPos <= i + 1) {
                        nextGtPos = s.indexOf('>', i + 2)
                    }
                    if (nextGtPos >= 0) {
                        val gtPos = nextGtPos
                        val header = parseHtmlTagName(s, i, gtPos)
                        if (header != null) {
                            if (header.isDeclarationOrPi) {
                                i = gtPos + 1
                                continue
                            }

                            val tagName = header.tagName
                            if (tagName in IGNORED_SUBTREE_TAGS) {
                                i = if (!header.isClosing && !header.isSelfClosing) {
                                    findClosingTagEnd(s, tagName, gtPos + 1)
                                } else {
                                    gtPos + 1
                                }
                                continue
                            }

                            when {
                                tagName == "br" -> out.append('\n')
                                tagName in HEADING_TAGS -> {
                                    if (!header.isClosing) {
                                        out.append("\n\n").append(HEADING_MARKER)
                                    } else {
                                        out.append("\n\n").append(END_MARKER).append("\n\n")
                                    }
                                }
                                tagName == "li" -> {
                                    if (!header.isClosing) {
                                        out.append('\n').append(BULLET_MARKER)
                                    } else {
                                        out.append('\n').append(END_MARKER).append('\n')
                                    }
                                }
                                tagName in BLOCK_CONTAINER_TAGS -> out.append("\n\n")
                            }

                            i = gtPos + 1
                            continue
                        }
                    }
                }
            }

            when (ch) {
                '\r' -> {
                    if (i + 1 < len && s[i + 1] == '\n') {
                        i++
                    }
                    out.append(if (hasHtmlTags) ' ' else '\n')
                }
                '\n' -> {
                    out.append(if (hasHtmlTags) ' ' else '\n')
                }
                else -> out.append(ch)
            }
            i++
        }

        return out.toString()
    }

    private fun findClosingTagEnd(s: String, tagName: String, startIndex: Int): Int {
        val len = s.length
        var searchFrom = startIndex
        while (searchFrom < len) {
            val closeStart = s.indexOf("</", searchFrom)
            if (closeStart < 0) return len
            var namePos = closeStart + 2
            while (namePos < len && s[namePos].isWhitespace()) {
                namePos++
            }
            val afterName = namePos + tagName.length
            if (afterName <= len &&
                s.regionMatches(namePos, tagName, 0, tagName.length, ignoreCase = true) &&
                (afterName == len || !isAsciiAlphaNum(s[afterName]))
            ) {
                val closeGt = s.indexOf('>', afterName)
                return if (closeGt >= 0) closeGt + 1 else len
            }
            searchFrom = closeStart + 2
        }
        return len
    }

    private fun isAsciiLetter(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z'

    private fun isAsciiAlphaNum(c: Char): Boolean = isAsciiLetter(c) || c in '0'..'9'

    fun extractTimestamps(text: String): List<TimestampSpan> {
        if (text.isBlank()) return emptyList()
        val spans = mutableListOf<TimestampSpan>()
        for (match in TIMESTAMP_REGEX.findAll(text)) {
            val hStr = match.groups[1]?.value
            val mWithHStr = match.groups[2]?.value
            val sWithHStr = match.groups[3]?.value
            val mOnlyStr = match.groups[4]?.value
            val sOnlyStr = match.groups[5]?.value

            val totalSeconds: Long = if (hStr != null && mWithHStr != null && sWithHStr != null) {
                val hours = hStr.toLongOrNull() ?: continue
                val minutes = mWithHStr.toLongOrNull() ?: continue
                val seconds = sWithHStr.toLongOrNull() ?: continue
                if (minutes >= 60L || seconds >= 60L) continue
                hours * 3600L + minutes * 60L + seconds
            } else if (mOnlyStr != null && sOnlyStr != null) {
                val minutes = mOnlyStr.toLongOrNull() ?: continue
                val seconds = sOnlyStr.toLongOrNull() ?: continue
                if (seconds >= 60L) continue
                minutes * 60L + seconds
            } else {
                continue
            }

            spans.add(
                TimestampSpan(
                    startIndex = match.range.first,
                    endIndex = match.range.last + 1,
                    label = match.value,
                    positionMs = totalSeconds * 1000L,
                ),
            )
        }
        return spans
    }

    fun decodeHtmlEntities(input: String): String {
        if ('&' !in input) return input
        return ENTITY_REGEX.replace(input) { m ->
            val decGroup = m.groups[1]?.value
            val hexGroup = m.groups[2]?.value
            val namedGroup = m.groups[3]?.value
            when {
                decGroup != null -> {
                    val codePoint = decGroup.toIntOrNull()
                    if (codePoint != null && isValidUnicodeCodePoint(codePoint)) {
                        String(Character.toChars(ChapterTextDecoding.remapC1CodePoint(codePoint)))
                    } else {
                        m.value
                    }
                }
                hexGroup != null -> {
                    val codePoint = hexGroup.toIntOrNull(16)
                    if (codePoint != null && isValidUnicodeCodePoint(codePoint)) {
                        String(Character.toChars(ChapterTextDecoding.remapC1CodePoint(codePoint)))
                    } else {
                        m.value
                    }
                }
                namedGroup != null -> when (namedGroup.lowercase()) {
                    "nbsp" -> " "
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    "ndash" -> "–"
                    "mdash" -> "—"
                    "lsquo" -> "‘"
                    "rsquo" -> "’"
                    "ldquo" -> "“"
                    "rdquo" -> "”"
                    "hellip" -> "…"
                    "bull" -> "•"
                    "copy" -> "©"
                    "amp" -> "&"
                    else -> m.value
                }
                else -> m.value
            }
        }
    }

    private fun isValidUnicodeCodePoint(codePoint: Int): Boolean =
        codePoint in 1..0x10FFFF && codePoint !in 0xD800..0xDFFF
}
