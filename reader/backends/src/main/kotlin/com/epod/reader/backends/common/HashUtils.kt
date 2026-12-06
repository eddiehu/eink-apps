package com.epod.reader.backends.common

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private const val HEX_CHARS = "0123456789abcdef"

fun sha256Hex(input: String): String =
    sha256Hex(input.toByteArray(StandardCharsets.UTF_8))

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString(digest.size * 2) {
        for (b in digest) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }
}

fun sanitizeToken(raw: String): String {
    var trimmed = raw.trim()
    while (true) {
        trimmed = when {
            trimmed.startsWith("Token ", ignoreCase = true) -> trimmed.substring(6).trim()
            trimmed.startsWith("Bearer ", ignoreCase = true) -> trimmed.substring(7).trim()
            else -> break
        }
    }
    return buildString(trimmed.length) {
        for (ch in trimmed) {
            if (ch.code > 0x1F && ch.code != 0x7F) {
                append(ch)
            }
        }
    }.trim()
}
