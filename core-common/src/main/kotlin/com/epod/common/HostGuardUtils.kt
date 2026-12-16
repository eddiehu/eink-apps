package com.epod.common

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

fun isLocalOrPrivateHost(
    host: String?,
    failClosedOnBlank: Boolean = false,
): Boolean {
    val raw = normalizeHostCandidate(host) ?: return failClosedOnBlank
    if (raw == "localhost" ||
        raw == "localhost.localdomain" ||
        raw == "ip6-localhost" ||
        raw == "ip6-loopback" ||
        raw == "local" ||
        raw == "lan" ||
        raw == "home.arpa" ||
        raw == "0.0.0.0" ||
        raw == "::1" ||
        raw == "127.0.0.1" ||
        (raw.length > 10 && raw.endsWith(".localhost")) ||
        (raw.length > 6 && raw.endsWith(".local")) ||
        (raw.length > 4 && raw.endsWith(".lan")) ||
        (raw.length > 10 && raw.endsWith(".home.arpa"))
    ) {
        return true
    }
    val numericIpv4 = parseStrictIpv4Octets(raw)
    if (numericIpv4 != null) {
        return isPrivateOrReservedIpv4Octets(
            numericIpv4[0],
            numericIpv4[1],
            numericIpv4[2],
            includeZeroNet = true,
        )
    }
    // Reject non-canonical integer, hex, octal, or short IPv4 bypass encodings (e.g. 0177.0.0.1, 127.1).
    if (isSuspectNumericIpv4Notation(raw)) {
        return true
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
        raw == "localhost.localdomain" ||
        raw == "ip6-localhost" ||
        raw == "ip6-loopback" ||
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
        return isAllowedCleartextPrivateIpv4Octets(numericIpv4[0], numericIpv4[1])
    }
    if (':' in raw) {
        val addr = parseStrictIpv6Address(raw) ?: return false
        if (addr.isAnyLocalAddress || addr.isMulticastAddress) return false
        if (addr is Inet4Address) {
            val bytes = addr.address
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            return isAllowedCleartextPrivateIpv4Octets(a, b)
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
    if (raw == "localhost" ||
        raw == "localhost.localdomain" ||
        raw == "ip6-localhost" ||
        raw == "ip6-loopback" ||
        (raw.length > 10 && raw.endsWith(".localhost"))
    ) {
        return true
    }
    val numericIpv4 = parseStrictIpv4Octets(raw)
    if (numericIpv4 != null) {
        return numericIpv4[0] == 127
    }
    if (':' in raw) {
        val addr = parseStrictIpv6Address(raw) ?: return false
        return isLoopbackInetAddress(addr)
    }
    return false
}

fun isLocalOrPrivateInetAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) {
        return true
    }
    return when (address) {
        is Inet4Address -> {
            val bytes = address.address
            isPrivateOrReservedIpv4Octets(
                bytes[0].toInt() and 0xFF,
                bytes[1].toInt() and 0xFF,
                bytes[2].toInt() and 0xFF,
                includeZeroNet = true,
            )
        }
        is Inet6Address -> {
            val bytes = address.address
            if (bytes.size != 16) return true
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            // Unique Local IPv6 (fc00::/7)
            if ((first and 0xFE) == 0xFC) return true
            // Link-local fe80::/10
            if (first == 0xFE && (second and 0xC0) == 0x80) return true
            // Unspecified ::/128
            if (bytes.all { it.toInt() == 0 }) return true
            // IPv4-mapped ::ffff:0:0/96
            val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return isPrivateOrReservedIpv4Octets(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    includeZeroNet = true,
                )
            }
            // IPv4-compatible ::/96
            val isV4Compatible = (0 until 12).all { bytes[it].toInt() == 0 }
            if (isV4Compatible) {
                return isPrivateOrReservedIpv4Octets(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    includeZeroNet = true,
                )
            }
            // NAT64 Well-Known Prefix 64:ff9b::/96 (RFC 6052) and Local-Use Prefix 64:ff9b:1::/48 (RFC 8215)
            val isNat64Prefix = first == 0x00 &&
                second == 0x64 &&
                (bytes[2].toInt() and 0xFF) == 0xFF &&
                (bytes[3].toInt() and 0xFF) == 0x9B
            if (isNat64Prefix) {
                if (bytes[4].toInt() == 0 && (bytes[5].toInt() and 0xFF) == 0x01) {
                    return true
                }
                if ((4 until 12).all { bytes[it].toInt() == 0 }) {
                    return isPrivateOrReservedIpv4Octets(
                        bytes[12].toInt() and 0xFF,
                        bytes[13].toInt() and 0xFF,
                        bytes[14].toInt() and 0xFF,
                        includeZeroNet = true,
                    )
                }
            }
            // SIIT IPv4-translated ::ffff:0:0:0/96 (RFC 2765)
            val isSiitTranslated = (0 until 8).all { bytes[it].toInt() == 0 } &&
                (bytes[8].toInt() and 0xFF) == 0xFF &&
                (bytes[9].toInt() and 0xFF) == 0xFF &&
                bytes[10].toInt() == 0 &&
                bytes[11].toInt() == 0
            if (isSiitTranslated) {
                return isPrivateOrReservedIpv4Octets(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    includeZeroNet = true,
                )
            }
            // 6to4 2002::/16 (RFC 3056) embeds IPv4 in bytes[2..5]
            if (first == 0x20 && second == 0x02) {
                return isPrivateOrReservedIpv4Octets(
                    bytes[2].toInt() and 0xFF,
                    bytes[3].toInt() and 0xFF,
                    bytes[4].toInt() and 0xFF,
                    includeZeroNet = true,
                )
            }
            false
        }
        else -> true
    }
}

private fun isLoopbackInetAddress(address: InetAddress): Boolean {
    if (address.isLoopbackAddress) return true
    if (address is Inet6Address) {
        val b = address.address
        val isV4Mapped = b.size == 16 &&
            (0 until 10).all { b[it].toInt() == 0 } &&
            (b[10].toInt() and 0xFF) == 0xFF &&
            (b[11].toInt() and 0xFF) == 0xFF
        if (isV4Mapped) {
            return (b[12].toInt() and 0xFF) == 127
        }
    }
    return false
}

private fun isAllowedCleartextPrivateIpv4Octets(a: Int, b: Int): Boolean =
    a == 127 ||
        a == 10 ||
        (a == 172 && b in 16..31) ||
        (a == 192 && b == 168) ||
        (a == 169 && b == 254) ||
        (a == 100 && b in 64..127)

private fun isPrivateOrReservedIpv4Octets(
    a: Int,
    b: Int,
    c: Int,
    includeZeroNet: Boolean,
): Boolean =
    (includeZeroNet && a == 0) ||
        a == 127 ||
        a == 10 ||
        (a == 172 && b in 16..31) ||
        (a == 192 && b == 168) ||
        (a == 169 && b == 254) ||
        (a == 100 && b in 64..127) ||
        (a == 192 && b == 0 && c == 0) ||
        (a == 198 && b in 18..19) ||
        a >= 224

private fun normalizeHostCandidate(host: String?): String? {
    val trimmed = host?.trim()?.trimStart('[')?.trimEnd(']')?.lowercase(Locale.US)
        ?: return null
    val normalized = trimmed.trimEnd('.')
    return normalized.takeIf { it.isNotEmpty() }
}

private fun isSuspectNumericIpv4Notation(host: String): Boolean {
    if (':' in host) return false
    val parts = host.split('.')
    if (parts.isEmpty() || parts.size > 4) return false
    if (parts.size == 1) {
        val seg = parts[0]
        return seg.all { it in '0'..'9' } ||
            ((seg.startsWith("0x") || seg.startsWith("0X")) && seg.length > 2 && seg.substring(2).all { it.isHexDigit() })
    }
    return parts.all { seg ->
        seg.isNotEmpty() && (
            seg.all { it in '0'..'9' } ||
                ((seg.startsWith("0x") || seg.startsWith("0X")) && seg.length > 2 && seg.substring(2).all { it.isHexDigit() })
            )
    }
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
        } else if (!ch.isHexDigit() && ch != '.') {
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
            if (!seg.all { it.isHexDigit() }) return null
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
        if (part.length > 1 && part[0] == '0') return null
        val v = part.toIntOrNull() ?: return null
        if (v !in 0..255) return null
        out[i] = v
    }
    return out
}

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
