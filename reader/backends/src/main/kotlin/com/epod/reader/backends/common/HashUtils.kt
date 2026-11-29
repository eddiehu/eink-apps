package com.epod.reader.backends.common

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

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

fun sanitizeReadwiseToken(raw: String): String {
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

fun formatReadwiseAuthHeader(token: String): String =
    "Token ${sanitizeReadwiseToken(token)}"

fun maskReadwiseToken(token: String): String {
    val clean = sanitizeReadwiseToken(token)
    return if (clean.length >= 4) {
        "Token \u2022\u2022\u2022\u2022${clean.takeLast(4)}"
    } else {
        "Token \u2022\u2022\u2022\u2022"
    }
}

fun isLocalOrPrivateHost(host: String?): Boolean {
    val raw = host?.trim()?.trimStart('[')?.trimEnd(']')?.lowercase(Locale.US)
        ?: return false
    if (raw.isEmpty()) return false
    if (raw == "localhost" || raw.endsWith(".localhost") || raw == "0.0.0.0") {
        return true
    }
    if (raw == "::1" || raw == "127.0.0.1") {
        return true
    }
    if (raw.endsWith(".local")) {
        return true
    }
    val numericIpv4 = parseStrictIpv4Octets(raw)
    if (numericIpv4 != null) {
        val (a, b, _, _) = numericIpv4
        return a == 127 ||
            a == 10 ||
            a == 0 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
    }
    if (':' in raw) {
        val addr = runCatching { InetAddress.getByName(raw) }.getOrNull() ?: return false
        return isLocalOrPrivateInetAddress(addr)
    }
    return false
}

fun isLocalOrPrivateInetAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress
    ) {
        return true
    }
    if (address is Inet4Address) {
        val bytes = address.address
        val a = bytes[0].toInt() and 0xFF
        val b = bytes[1].toInt() and 0xFF
        return a == 127 ||
            a == 10 ||
            a == 0 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }
    if (address is Inet6Address) {
        val bytes = address.address
        val first = bytes[0].toInt() and 0xFF
        // Unique Local IPv6 (fc00::/7)
        if ((first and 0xFE) == 0xFC) return true
    }
    return false
}

private fun parseStrictIpv4Octets(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val out = IntArray(4)
    for (i in 0 until 4) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return null
        val v = part.toIntOrNull() ?: return null
        if (v !in 0..255) return null
        out[i] = v
    }
    return out
}
