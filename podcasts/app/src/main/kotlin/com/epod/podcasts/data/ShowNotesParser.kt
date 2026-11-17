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
    private val SCRIPT_STYLE_REGEX =
        Regex("(?is)<(script|style|head|noscript|svg)\\b[^>]*>.*?</\\1>")
    private val COMMENT_REGEX = Regex("(?s)<!--.*?-->")
    private val BLOCK_BREAK_OPEN_REGEX =
        Regex("(?i)<\\s*(p|div|section|article|blockquote|ul|ol|tr)\\b[^>]*>")
    private val HEADING_OPEN_REGEX = Regex("(?i)<\\s*h[1-6]\\b[^>]*>")
    private val HEADING_CLOSE_REGEX = Regex("(?i)</\\s*h[1-6]\\s*>")
    private val LIST_ITEM_OPEN_REGEX = Regex("(?i)<\\s*li\\b[^>]*>")
    private val LINE_BREAK_REGEX = Regex("(?i)<\\s*(br|hr)\\s*/?\\s*>")
    private val BLOCK_CLOSE_REGEX =
        Regex("(?i)</\\s*(p|div|section|article|blockquote|li|ul|ol|tr)\\s*>")
    private val ANY_TAG_REGEX = Regex("(?s)<[^>]+>")
    private val HORIZONTAL_WHITESPACE_REGEX = Regex("[ \\t\\x0B\\f\\r]+")
    private val NUMERIC_DEC_ENTITY_REGEX = Regex("&#(\\d{1,7});")
    private val NUMERIC_HEX_ENTITY_REGEX = Regex("&#[xX]([0-9a-fA-F]{1,6});")

    /**
     * Matches standalone `mm:ss`, `mmm:ss`, or `h:mm:ss` / `hh:mm:ss` timestamps
     * bounded by non-alphanumeric/non-colon/non-slash characters so URLs (`http://...`) and ratios are ignored.
     */
    private val TIMESTAMP_REGEX =
        Regex("(?<![A-Za-z0-9:/])(?:(\\d{1,2}):(\\d{2}):(\\d{2})|(\\d{1,3}):(\\d{2}))(?![A-Za-z0-9:])")

    private const val HEADING_MARKER = "\u0001H:"
    private const val BULLET_MARKER = "\u0001B:"

    fun parse(rawHtml: String?): ParsedShowNotes {
        if (rawHtml.isNullOrBlank()) {
            return ParsedShowNotes(plainText = "", blocks = emptyList())
        }

        var working = rawHtml
            .replace(COMMENT_REGEX, "")
            .replace(SCRIPT_STYLE_REGEX, "")
            .replace("\r\n", "\n")
            .replace('\r', '\n')

        working = working
            .replace(HEADING_OPEN_REGEX, "\n\n$HEADING_MARKER")
            .replace(HEADING_CLOSE_REGEX, "\n\n")
            .replace(LIST_ITEM_OPEN_REGEX, "\n$BULLET_MARKER")
            .replace(LINE_BREAK_REGEX, "\n")
            .replace(BLOCK_BREAK_OPEN_REGEX, "\n\n")
            .replace(BLOCK_CLOSE_REGEX, "\n")
            .replace(ANY_TAG_REGEX, "")

        working = decodeHtmlEntities(working)

        val rawLines = working.split('\n')
        val blocks = mutableListOf<ShowNotesBlock>()

        for (rawLine in rawLines) {
            var line = rawLine
            var isHeading = false
            var isBullet = false

            if (line.startsWith(HEADING_MARKER)) {
                isHeading = true
                line = line.removePrefix(HEADING_MARKER)
            } else if (line.startsWith(BULLET_MARKER)) {
                isBullet = true
                line = line.removePrefix(BULLET_MARKER)
            }

            // Strip any stray internal markers if nested tags existed
            line = line.replace(HEADING_MARKER, "").replace(BULLET_MARKER, "")
            line = line.replace(HORIZONTAL_WHITESPACE_REGEX, " ").trim()

            if (line.isEmpty()) continue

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
        var decoded = input
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&ndash;", "–")
            .replace("&mdash;", "—")
            .replace("&lsquo;", "‘")
            .replace("&rsquo;", "’")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&hellip;", "…")
            .replace("&bull;", "•")
            .replace("&copy;", "©")

        decoded = NUMERIC_DEC_ENTITY_REGEX.replace(decoded) { m ->
            val codePoint = m.groupValues[1].toIntOrNull()
            if (codePoint != null && codePoint in 1..0x10FFFF) {
                String(Character.toChars(codePoint))
            } else {
                m.value
            }
        }
        decoded = NUMERIC_HEX_ENTITY_REGEX.replace(decoded) { m ->
            val codePoint = m.groupValues[1].toIntOrNull(16)
            if (codePoint != null && codePoint in 1..0x10FFFF) {
                String(Character.toChars(codePoint))
            } else {
                m.value
            }
        }
        return decoded
    }
}
