package com.epod.podcasts.api

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

internal fun isLoopbackHost(rawHost: String): Boolean {
    val host = normalizeHostForGuard(rawHost) ?: return false
    if (host == "localhost" ||
        host == "localhost.localdomain" ||
        host == "ip6-localhost" ||
        host == "ip6-loopback" ||
        host.endsWith(".localhost")
    ) {
        return true
    }
    val ipv4 = parseStrictIpv4Bytes(host)
    if (ipv4 != null) {
        return ipv4[0] == 127
    }
    val literal = parseStrictIpv6Address(host) ?: return false
    return isLoopbackInetAddress(literal)
}

internal fun isLocalOrPrivateHost(rawHost: String): Boolean {
    val host = normalizeHostForGuard(rawHost) ?: return true
    if (host == "localhost" ||
        host == "localhost.localdomain" ||
        host == "ip6-localhost" ||
        host == "ip6-loopback" ||
        host == "local" ||
        host == "lan" ||
        host == "home.arpa" ||
        host.endsWith(".localhost") ||
        host.endsWith(".local") ||
        host.endsWith(".lan") ||
        host.endsWith(".home.arpa")
    ) {
        return true
    }

    val strictIpv4 = parseStrictIpv4Bytes(host)
    if (strictIpv4 != null) {
        return isLocalOrPrivateIpv4Bytes(strictIpv4[0], strictIpv4[1], strictIpv4[2], strictIpv4[3])
    }

    // Reject non-canonical integer, hex, octal, or short IPv4 bypass encodings (e.g. 0177.0.0.1, 127.1).
    if (isSuspectNumericIpv4Notation(host)) {
        return true
    }

    val literal = parseStrictIpv6Address(host)
    if (literal != null) {
        return isLocalOrPrivateInetAddress(literal)
    }

    return false
}

internal fun isLocalOrPrivateInetAddress(address: InetAddress): Boolean {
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
            val b = address.address
            isLocalOrPrivateIpv4Bytes(
                b[0].toInt() and 0xFF,
                b[1].toInt() and 0xFF,
                b[2].toInt() and 0xFF,
                b[3].toInt() and 0xFF,
            )
        }
        is Inet6Address -> {
            val b = address.address
            if (b.size != 16) return true
            val firstByte = b[0].toInt() and 0xFF
            val secondByte = b[1].toInt() and 0xFF
            // Unique Local Address fc00::/7
            if ((firstByte and 0xFE) == 0xFC) return true
            // Link-local fe80::/10
            if (firstByte == 0xFE && (secondByte and 0xC0) == 0x80) return true
            // Unspecified ::/128
            if (b.all { it.toInt() == 0 }) return true
            // IPv4-mapped ::ffff:0:0/96
            val isV4Mapped = (0 until 10).all { b[it].toInt() == 0 } &&
                (b[10].toInt() and 0xFF) == 0xFF &&
                (b[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return isLocalOrPrivateIpv4Bytes(
                    b[12].toInt() and 0xFF,
                    b[13].toInt() and 0xFF,
                    b[14].toInt() and 0xFF,
                    b[15].toInt() and 0xFF,
                )
            }
            // IPv4-compatible ::/96 (excluding :: and ::1 handled above)
            val isV4Compatible = (0 until 12).all { b[it].toInt() == 0 }
            if (isV4Compatible) {
                return isLocalOrPrivateIpv4Bytes(
                    b[12].toInt() and 0xFF,
                    b[13].toInt() and 0xFF,
                    b[14].toInt() and 0xFF,
                    b[15].toInt() and 0xFF,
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

private fun isLocalOrPrivateIpv4Bytes(b0: Int, b1: Int, b2: Int, b3: Int): Boolean {
    if (b0 == 0) return true // 0.0.0.0/8 ("this network", includes 0.0.0.0)
    if (b0 == 10) return true // 10.0.0.0/8 (RFC1918)
    if (b0 == 100 && b1 in 64..127) return true // 100.64.0.0/10 (CGNAT)
    if (b0 == 127) return true // 127.0.0.0/8 (loopback)
    if (b0 == 169 && b1 == 254) return true // 169.254.0.0/16 (link-local)
    if (b0 == 172 && b1 in 16..31) return true // 172.16.0.0/12 (RFC1918)
    if (b0 == 192 && b1 == 168) return true // 192.168.0.0/16 (RFC1918)
    if (b0 == 192 && b1 == 0 && b2 == 0) return true // 192.0.0.0/24 (IETF protocol assignments)
    if (b0 == 198 && b1 in 18..19) return true // 198.18.0.0/15 (benchmarking)
    if (b0 >= 224) return true // multicast + reserved (incl. 255.255.255.255)
    @Suppress("UNUSED_VARIABLE")
    val unused = b3
    return false
}

private fun normalizeHostForGuard(rawHost: String): String? {
    var host = rawHost.trim()
    if (host.isEmpty()) return null
    if (host.startsWith("[") && host.endsWith("]") && host.length >= 2) {
        host = host.substring(1, host.length - 1)
    }
    val zoneIdx = host.indexOf('%')
    if (zoneIdx >= 0) {
        host = host.substring(0, zoneIdx)
    }
    host = host.trimEnd('.').lowercase(Locale.US)
    return host.takeIf { it.isNotEmpty() }
}

private fun parseStrictIpv4Bytes(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val bytes = IntArray(4)
    for (i in 0 until 4) {
        val seg = parts[i]
        if (seg.isEmpty() || seg.length > 3 || !seg.all { it in '0'..'9' }) return null
        if (seg.length > 1 && seg[0] == '0') return null
        val value = seg.toIntOrNull() ?: return null
        if (value !in 0..255) return null
        bytes[i] = value
    }
    return bytes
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
    if (':' !in host) return null
    if (!isValidIpv6Syntax(host)) return null
    return runCatching { InetAddress.getByName(host) }.getOrNull()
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
            if (parseStrictIpv4Bytes(seg) == null) return null
            groups += 2
        } else {
            if (seg.length !in 1..4) return null
            if (!seg.all { it.isHexDigit() }) return null
            groups += 1
        }
    }
    return groups
}

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
