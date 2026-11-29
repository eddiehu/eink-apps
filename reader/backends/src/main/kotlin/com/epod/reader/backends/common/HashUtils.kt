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
    val raw = normalizeHostCandidate(host) ?: return false
    if (raw == "localhost" || (raw.length > 10 && raw.endsWith(".localhost")) || raw == "0.0.0.0") {
        return true
    }
    if (raw == "::1" || raw == "127.0.0.1") {
        return true
    }
    if ((raw.length > 6 && raw.endsWith(".local")) ||
        (raw.length > 4 && raw.endsWith(".lan")) ||
        raw == "home.arpa" ||
        (raw.length > 10 && raw.endsWith(".home.arpa"))
    ) {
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
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }
    if (':' in raw) {
        val addr = parseStrictIpv6Address(raw) ?: return false
        return isLocalOrPrivateInetAddress(addr)
    }
    return false
}

fun isAllowedLocalCleartextHost(host: String?): Boolean {
    val raw = normalizeHostCandidate(host) ?: return false
    if (raw == "0.0.0.0" || raw == "::") return false
    if (raw == "localhost" ||
        (raw.length > 10 && raw.endsWith(".localhost")) ||
        (raw.length > 6 && raw.endsWith(".local")) ||
        (raw.length > 4 && raw.endsWith(".lan")) ||
        raw == "home.arpa" ||
        (raw.length > 10 && raw.endsWith(".home.arpa"))
    ) {
        return true
    }
    if (raw == "::1") return true
    val numericIpv4 = parseStrictIpv4Octets(raw)
    if (numericIpv4 != null) {
        val (a, b, _, _) = numericIpv4
        if (a == 0) return false
        return a == 127 ||
            a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }
    if (':' in raw) {
        val addr = parseStrictIpv6Address(raw) ?: return false
        if (addr.isAnyLocalAddress) return false
        if (addr is Inet4Address) {
            val bytes = addr.address
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            if (a == 0) return false
            return a == 127 ||
                a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                (a == 100 && b in 64..127)
        }
        if (addr is Inet6Address) {
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress) return true
            val bytes = addr.address
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // Unique Local IPv6 (fc00::/7) or link-local (fe80::/10)
            if ((b0 and 0xFE) == 0xFC) return true
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        }
        return false
    }
    return false
}

fun isLoopbackHost(host: String?): Boolean {
    val raw = normalizeHostCandidate(host) ?: return false
    if (raw == "localhost" || (raw.length > 10 && raw.endsWith(".localhost"))) return true
    val numericIpv4 = parseStrictIpv4Octets(raw)
    if (numericIpv4 != null) {
        return numericIpv4[0] == 127
    }
    if (':' in raw) {
        val addr = parseStrictIpv6Address(raw) ?: return false
        return addr.isLoopbackAddress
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

private fun normalizeHostCandidate(host: String?): String? {
    val trimmed = host?.trim()?.trimStart('[')?.trimEnd(']')?.lowercase(Locale.US)
        ?: return null
    val normalized = trimmed.trimEnd('.')
    return normalized.takeIf { it.isNotEmpty() }
}

private fun parseStrictIpv6Address(host: String): InetAddress? {
    val percentIdx = host.indexOf('%')
    val addrPart: String
    if (percentIdx >= 0) {
        addrPart = host.substring(0, percentIdx)
        val zone = host.substring(percentIdx + 1)
        if (zone.isEmpty() || '%' in zone) return null
        if (!zone.all { ch ->
                ch in 'a'..'z' ||
                    ch in 'A'..'Z' ||
                    ch in '0'..'9' ||
                    ch == '_' ||
                    ch == '-' ||
                    ch == '.'
            }
        ) {
            return null
        }
    } else {
        addrPart = host
    }
    if (!isValidIpv6Syntax(addrPart)) return null
    return runCatching { InetAddress.getByName(addrPart) }.getOrNull()
}

private fun isValidIpv6Syntax(addr: String): Boolean {
    if (addr.length !in 2..45) return false
    var colonCount = 0
    for (ch in addr) {
        if (ch == ':') {
            colonCount++
        } else if (ch !in '0'..'9' && ch !in 'a'..'f' && ch !in 'A'..'F' && ch != '.') {
            return false
        }
    }
    if (colonCount < 2 || ":::" in addr) return false
    val doubleColonIdx = addr.indexOf("::")
    return if (doubleColonIdx >= 0) {
        if (addr.indexOf("::", doubleColonIdx + 2) >= 0) return false
        val left = addr.substring(0, doubleColonIdx)
        val right = addr.substring(doubleColonIdx + 2)
        if (left.startsWith(':') || left.endsWith(':')) return false
        if (right.startsWith(':') || right.endsWith(':')) return false
        val leftGroups = if (left.isEmpty()) 0 else countIpv6Groups(left, allowTrailingIpv4 = false) ?: return false
        val rightGroups = if (right.isEmpty()) 0 else countIpv6Groups(right, allowTrailingIpv4 = true) ?: return false
        leftGroups + rightGroups < 8
    } else {
        if (addr.startsWith(':') || addr.endsWith(':')) return false
        val groups = countIpv6Groups(addr, allowTrailingIpv4 = true) ?: return false
        groups == 8
    }
}

private fun countIpv6Groups(part: String, allowTrailingIpv4: Boolean): Int? {
    val segments = part.split(':')
    var groups = 0
    for (i in segments.indices) {
        val seg = segments[i]
        if (seg.isEmpty()) return null
        if ('.' in seg) {
            if (!allowTrailingIpv4 || i != segments.lastIndex) return null
            if (parseStrictIpv4Octets(seg) == null) return null
            groups += 2
        } else {
            if (seg.length !in 1..4) return null
            if (!seg.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }) return null
            groups += 1
        }
    }
    return groups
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
