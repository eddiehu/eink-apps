package com.epod.reader.backends.miniflux

import com.epod.common.isAllowedLocalCleartextHost
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object MinifluxUrlNormalizer {
    const val DEFAULT_HOSTED_URL = "https://reader.miniflux.app"

    sealed interface Result {
        data class Valid(val normalizedUrl: String) : Result
        data class Invalid(val message: String) : Result
    }

    private val EXPLICIT_SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
    private val NON_HTTP_COLON_SCHEME_REGEX = Regex(
        "^(?:javascript|data|file|ftp|vbscript|mailto):",
        RegexOption.IGNORE_CASE,
    )
    private val V1_API_SUFFIX_REGEX = Regex("/v1(?:/(?:me|feeds|entries)(?:/.*)?)?$", RegexOption.IGNORE_CASE)

    fun normalizeUrlOrNull(rawServerUrl: String): String? =
        when (val res = validateAndNormalize(rawServerUrl)) {
            is Result.Valid -> res.normalizedUrl
            is Result.Invalid -> null
        }

    fun validateAndNormalize(rawServerUrl: String): Result {
        val trimmed = rawServerUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.Invalid("Enter a server URL.")
        }
        if (trimmed.any { it.isWhitespace() || it.code <= 0x1F || it.code == 0x7F }) {
            return Result.Invalid("Enter a valid server URL without spaces.")
        }
        if (NON_HTTP_COLON_SCHEME_REGEX.containsMatchIn(trimmed)) {
            return Result.Invalid("Server URL must start with https:// (or http:// for local LAN servers).")
        }

        val withScheme = if (EXPLICIT_SCHEME_REGEX.containsMatchIn(trimmed)) {
            trimmed
        } else {
            "https://$trimmed"
        }

        if (!withScheme.startsWith("https://", ignoreCase = true) &&
            !withScheme.startsWith("http://", ignoreCase = true)
        ) {
            return Result.Invalid("Server URL must start with https:// (or http:// for local LAN servers).")
        }

        val authorityPart = withScheme.substringAfter("://").substringBefore('/')
            .substringBefore('?').substringBefore('#')
        if ('@' in authorityPart) {
            return Result.Invalid("Server URL must not include embedded credentials.")
        }
        if ('?' in trimmed) {
            return Result.Invalid("Server URL must not include query parameters.")
        }
        if ('#' in trimmed) {
            return Result.Invalid("Server URL must not include URL fragments.")
        }

        val parsed = withScheme.toHttpUrlOrNull()
            ?: return Result.Invalid("Enter a valid server URL.")
        if (parsed.host.isBlank() || parsed.port !in 1..65535) {
            return Result.Invalid("Enter a valid server URL.")
        }
        if (parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty() ||
            parsed.encodedUsername.isNotEmpty() ||
            parsed.encodedPassword.isNotEmpty()
        ) {
            return Result.Invalid("Server URL must not include embedded credentials.")
        }
        if (parsed.encodedQuery != null) {
            return Result.Invalid("Server URL must not include query parameters.")
        }
        if (parsed.encodedFragment != null) {
            return Result.Invalid("Server URL must not include URL fragments.")
        }

        val normalizedHost = parsed.host.trim().trimStart('[').trimEnd(']').lowercase(Locale.US)
        if (normalizedHost == "0.0.0.0" || normalizedHost == "::" || normalizedHost.startsWith("0.")) {
            return Result.Invalid("Enter a valid server host address.")
        }

        if (parsed.scheme.equals("http", ignoreCase = true) && !isAllowedLocalCleartextHost(parsed.host)) {
            return Result.Invalid(
                "Use HTTPS for remote servers. HTTP is permitted only for local LAN/homelab addresses.",
            )
        }

        var path = parsed.encodedPath.trimEnd('/')
        path = stripAccidentalV1Suffix(path).trimEnd('/')

        val rebuilt = parsed.newBuilder()
            .username("")
            .password("")
            .encodedPath(path.ifEmpty { "/" })
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')

        return Result.Valid(rebuilt)
    }

    private fun stripAccidentalV1Suffix(encodedPath: String): String {
        var current = encodedPath.trimEnd('/')
        while (current.isNotEmpty()) {
            val next = V1_API_SUFFIX_REGEX.replace(current, "").trimEnd('/')
            if (next == current) break
            current = next
        }
        return current
    }
}
