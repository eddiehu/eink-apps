package com.epod.podcasts.data.media

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Character-encoding helpers for podcast chapters, JSON endpoints, and show notes.
 *
 * Podcast encoders and feeds frequently label Windows-1252 smart punctuation (`’` `0x92`,
 * `–` `0x96`, `—` `0x97`, `“` `0x93`, `”` `0x94`) as ISO-8859-1 or mis-tag it as UTF-8.
 * Decoding strict UTF-8 first with a Windows-1252 fallback (and remapping C1 control code points
 * `U+0080..U+009F`) avoids `U+FFFD` replacement characters while preserving valid UTF-8 text.
 */
internal object ChapterTextDecoding {
    val WINDOWS_1252: Charset =
        runCatching { Charset.forName("windows-1252") }.getOrDefault(StandardCharsets.ISO_8859_1)

    fun remapC1CodePoint(codePoint: Int): Int = when (codePoint) {
        0x80 -> 0x20AC // €
        0x82 -> 0x201A // ‚
        0x83 -> 0x0192 // ƒ
        0x84 -> 0x201E // „
        0x85 -> 0x2026 // …
        0x86 -> 0x2020 // †
        0x87 -> 0x2021 // ‡
        0x88 -> 0x02C6 // ˆ
        0x89 -> 0x2030 // ‰
        0x8A -> 0x0160 // Š
        0x8B -> 0x2039 // ‹
        0x8C -> 0x0152 // Œ
        0x8E -> 0x017D // Ž
        0x91 -> 0x2018 // ‘
        0x92 -> 0x2019 // ’
        0x93 -> 0x201C // “
        0x94 -> 0x201D // ”
        0x95 -> 0x2022 // •
        0x96 -> 0x2013 // –
        0x97 -> 0x2014 // —
        0x98 -> 0x02DC // ˜
        0x99 -> 0x2122 // ™
        0x9A -> 0x0161 // š
        0x9B -> 0x203A // ›
        0x9C -> 0x0153 // œ
        0x9E -> 0x017E // ž
        0x9F -> 0x0178 // Ÿ
        else -> codePoint
    }

    fun remapC1Controls(input: String): String {
        if (input.isEmpty()) return input
        var hasLeadingBom = input[0] == '\uFEFF'
        var hasC1 = false
        for (i in 0 until input.length) {
            val ch = input[i]
            if (ch in '\u0080'..'\u009F') {
                hasC1 = true
                break
            }
        }
        if (!hasLeadingBom && !hasC1) return input

        val start = if (hasLeadingBom) 1 else 0
        if (!hasC1) {
            return input.substring(start)
        }
        val sb = StringBuilder(input.length - start)
        for (i in start until input.length) {
            val ch = input[i]
            if (ch in '\u0080'..'\u009F') {
                sb.append(remapC1CodePoint(ch.code).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun resolveDeclaredCharset(charset: Charset?): Charset? {
        if (charset == null) return null
        if (charset == StandardCharsets.ISO_8859_1 ||
            charset.name().equals("ISO-8859-1", ignoreCase = true) ||
            charset.name().equals("latin1", ignoreCase = true)
        ) {
            return WINDOWS_1252
        }
        return charset
    }

    fun validUtf8PrefixLength(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        allowTrailingTruncate: Boolean = false,
    ): Int {
        if (length < 0 || offset < 0 || offset + length > bytes.size) return -1
        val end = offset + length
        var i = offset
        while (i < end) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 <= 0x7F) {
                i += 1
            } else if (b0 in 0xC2..0xDF) {
                if (i + 1 >= end) {
                    return if (allowTrailingTruncate) i - offset else -1
                }
                val b1 = bytes[i + 1].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) return -1
                i += 2
            } else if (b0 in 0xE0..0xEF) {
                if (i + 1 >= end) {
                    return if (allowTrailingTruncate) i - offset else -1
                }
                val b1 = bytes[i + 1].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) return -1
                if (b0 == 0xE0 && b1 < 0xA0) return -1
                if (b0 == 0xED && b1 > 0x9F) return -1
                if (i + 2 >= end) {
                    return if (allowTrailingTruncate) i - offset else -1
                }
                val b2 = bytes[i + 2].toInt() and 0xFF
                if ((b2 and 0xC0) != 0x80) return -1
                i += 3
            } else if (b0 in 0xF0..0xF4) {
                if (i + 1 >= end) {
                    return if (allowTrailingTruncate) i - offset else -1
                }
                val b1 = bytes[i + 1].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) return -1
                if (b0 == 0xF0 && b1 < 0x90) return -1
                if (b0 == 0xF4 && b1 > 0x8F) return -1
                if (i + 2 >= end) {
                    return if (allowTrailingTruncate) i - offset else -1
                }
                val b2 = bytes[i + 2].toInt() and 0xFF
                if ((b2 and 0xC0) != 0x80) return -1
                if (i + 3 >= end) {
                    return if (allowTrailingTruncate) i - offset else -1
                }
                val b3 = bytes[i + 3].toInt() and 0xFF
                if ((b3 and 0xC0) != 0x80) return -1
                i += 4
            } else {
                return -1
            }
        }
        return i - offset
    }

    fun decodeUtf8OrWindows1252(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        allowTrailingTruncate: Boolean = false,
    ): String {
        if (length <= 0 || offset < 0 || offset + length > bytes.size) return ""
        var start = offset
        var remainingLen = length
        if (remainingLen >= 3 &&
            (bytes[start].toInt() and 0xFF) == 0xEF &&
            (bytes[start + 1].toInt() and 0xFF) == 0xBB &&
            (bytes[start + 2].toInt() and 0xFF) == 0xBF
        ) {
            start += 3
            remainingLen -= 3
        }
        if (remainingLen <= 0) return ""

        val validLen = validUtf8PrefixLength(
            bytes = bytes,
            offset = start,
            length = remainingLen,
            allowTrailingTruncate = allowTrailingTruncate,
        )
        val raw = if (validLen >= 0) {
            String(bytes, start, validLen, StandardCharsets.UTF_8)
        } else {
            String(bytes, start, remainingLen, WINDOWS_1252)
        }
        return remapC1Controls(raw)
    }

    fun hasCorruptedChapterText(text: String): Boolean {
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch == '\uFFFD' || ch in '\u0080'..'\u009F') {
                return true
            }
        }
        return false
    }
}
