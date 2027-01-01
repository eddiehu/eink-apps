package com.epod.reader.backends.common

import java.net.URI
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val MAX_EXTERNAL_HTTP_URL_CHARS = 2048
private val SCHEME_PREFIX_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

/**
 * Validates a feed subscription or discovery URL, requiring a sanitized `http`/`https` URL
 * with a non-blank host accepted by both OkHttp [HttpUrl] and [URI] (rejecting malformed
 * slash-collapsing inputs such as `https:///path` and `https:////example.com`).
 */
fun validateFeedSubscribeUrl(rawUrl: String?): String? =
    PlainTextSanitizer.sanitizeHttpUrl(rawUrl)
        ?.takeIf { candidate ->
            candidate.toHttpUrlOrNull()?.host?.isNotBlank() == true &&
                runCatching { URI(candidate).host }.getOrNull()?.isNotBlank() == true
        }

/**
 * Validates and resolves [rawHref] (optionally against [baseUrl]) to an ASCII `http`/`https` URL.
 * Rejects blank inputs, `#...` fragment-only links, unsafe schemes (`javascript:`, `data:`, etc.),
 * control characters, missing hosts, and URLs exceeding 2048 characters.
 */
fun resolveExternalHttpUrl(rawHref: String?, baseUrl: String? = null): String? {
    val trimmed = rawHref?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.length > MAX_EXTERNAL_HTTP_URL_CHARS) {
        return null
    }
    if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) {
        return null
    }

    val candidate = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    if (hasEmptyHttpAuthority(candidate)) {
        return null
    }

    val uriParsed = runCatching { URI(candidate) }.getOrNull()
    if (uriParsed != null) {
        val resolved = if (uriParsed.scheme != null) {
            uriParsed
        } else {
            val base = parseValidHttpBaseUri(baseUrl)
            if (base != null) {
                runCatching { base.resolve(uriParsed) }.getOrNull() ?: return null
            } else {
                val baseHttp = parseValidHttpBaseHttpUrl(baseUrl) ?: return null
                val resolvedHttp = baseHttp.resolve(candidate) ?: return null
                if (resolvedHttp.scheme != "http" && resolvedHttp.scheme != "https") return null
                if (resolvedHttp.host.isBlank()) return null
                val finalUrl = resolvedHttp.toString()
                return finalUrl.takeIf { it.length <= MAX_EXTERNAL_HTTP_URL_CHARS }
            }
        }
        val scheme = resolved.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (resolved.host.isNullOrBlank()) return null
        if (resolved.port != -1 && resolved.port !in 1..65535) return null

        val ascii = runCatching { resolved.toASCIIString() }.getOrNull() ?: return null
        if (ascii.toHttpUrlOrNull()?.host.isNullOrBlank()) return null
        return ascii.takeIf { it.length <= MAX_EXTERNAL_HTTP_URL_CHARS }
    }

    val hasExplicitScheme = SCHEME_PREFIX_REGEX.containsMatchIn(candidate)
    val resolvedHttpUrl = if (hasExplicitScheme) {
        if (!candidate.startsWith("http://", ignoreCase = true) &&
            !candidate.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        candidate.toHttpUrlOrNull()
    } else {
        val baseHttp = parseValidHttpBaseHttpUrl(baseUrl) ?: return null
        baseHttp.resolve(candidate)
    } ?: return null

    if (resolvedHttpUrl.scheme != "http" && resolvedHttpUrl.scheme != "https") return null
    if (resolvedHttpUrl.host.isBlank()) return null
    val finalUrl = resolvedHttpUrl.toString()
    return finalUrl.takeIf { it.length <= MAX_EXTERNAL_HTTP_URL_CHARS }
}

private fun hasEmptyHttpAuthority(raw: String): Boolean =
    raw.startsWith("///") ||
        raw.startsWith("http:///", ignoreCase = true) ||
        raw.startsWith("https:///", ignoreCase = true) ||
        raw.equals("http://", ignoreCase = true) ||
        raw.equals("https://", ignoreCase = true)

private fun parseValidHttpBaseUri(baseUrl: String?): URI? {
    val trimmed = baseUrl?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_EXTERNAL_HTTP_URL_CHARS) return null
    if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
    if (hasEmptyHttpAuthority(trimmed)) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    if (uri.port != -1 && uri.port !in 1..65535) return null
    return if (uri.rawPath.isNullOrEmpty()) {
        runCatching {
            URI(uri.scheme, uri.rawUserInfo, uri.host, uri.port, "/", uri.rawQuery, null)
        }.getOrDefault(uri)
    } else {
        uri
    }
}

private fun parseValidHttpBaseHttpUrl(baseUrl: String?): HttpUrl? {
    val trimmed = baseUrl?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_EXTERNAL_HTTP_URL_CHARS) return null
    if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
    if (hasEmptyHttpAuthority(trimmed)) return null
    if (!trimmed.startsWith("http://", ignoreCase = true) &&
        !trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return null
    }
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (parsed.scheme != "http" && parsed.scheme != "https") return null
    if (parsed.host.isBlank()) return null
    return parsed
}
