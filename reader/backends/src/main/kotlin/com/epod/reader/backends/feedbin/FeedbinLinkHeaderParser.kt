package com.epod.reader.backends.feedbin

import java.util.Locale
import okhttp3.HttpUrl

internal object FeedbinLinkHeaderParser {
    fun parseNextSameOriginUrl(
        linkHeaders: List<String>,
        requestUrl: HttpUrl,
        baseOrigin: HttpUrl,
    ): HttpUrl? {
        for (headerValue in linkHeaders) {
            if (headerValue.isBlank()) continue
            for (segment in splitLinkEntries(headerValue)) {
                val parsed = parseSegment(segment) ?: continue
                if (!parsed.isRelNext) continue
                val resolved = requestUrl.resolve(parsed.targetUrl) ?: return null
                if (!isSameOrigin(resolved, baseOrigin)) {
                    return null
                }
                return resolved
            }
        }
        return null
    }

    internal fun isSameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme == b.scheme &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    private data class ParsedLinkSegment(
        val targetUrl: String,
        val isRelNext: Boolean,
    )

    private fun splitLinkEntries(headerValue: String): List<String> {
        val entries = ArrayList<String>()
        var inAngles = false
        var inQuotes = false
        var start = 0
        for (i in headerValue.indices) {
            when (val ch = headerValue[i]) {
                '<' -> if (!inQuotes) inAngles = true
                '>' -> if (!inQuotes) inAngles = false
                '"' -> if (!inAngles && (i == 0 || headerValue[i - 1] != '\\')) inQuotes = !inQuotes
                ',' -> if (!inAngles && !inQuotes) {
                    val part = headerValue.substring(start, i).trim()
                    if (part.isNotEmpty()) entries.add(part)
                    start = i + 1
                }
            }
        }
        val tail = headerValue.substring(start).trim()
        if (tail.isNotEmpty()) entries.add(tail)
        return entries
    }

    private fun parseSegment(segment: String): ParsedLinkSegment? {
        val openIdx = segment.indexOf('<')
        val closeIdx = segment.indexOf('>', openIdx + 1)
        if (openIdx < 0 || closeIdx <= openIdx + 1) return null
        val targetUrl = segment.substring(openIdx + 1, closeIdx).trim()
        if (targetUrl.isEmpty()) return null
        val paramsRaw = segment.substring(closeIdx + 1)
        var isRelNext = false
        for (param in paramsRaw.split(';')) {
            val eqIdx = param.indexOf('=')
            if (eqIdx <= 0) continue
            val name = param.substring(0, eqIdx).trim().lowercase(Locale.US)
            if (name != "rel") continue
            val rawVal = param.substring(eqIdx + 1).trim()
            val unquoted = if (rawVal.length >= 2 && rawVal.startsWith('"') && rawVal.endsWith('"')) {
                rawVal.substring(1, rawVal.length - 1)
            } else {
                rawVal
            }
            val relTokens = unquoted.trim().split(WHITESPACE_REGEX)
            if (relTokens.any { it.equals("next", ignoreCase = true) }) {
                isRelNext = true
                break
            }
        }
        return ParsedLinkSegment(targetUrl = targetUrl, isRelNext = isRelNext)
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
}
