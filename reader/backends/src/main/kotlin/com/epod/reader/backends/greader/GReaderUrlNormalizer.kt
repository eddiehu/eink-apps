package com.epod.reader.backends.greader

import com.epod.reader.backends.common.isAllowedLocalCleartextHost
import com.epod.reader.backends.model.GReaderPreset
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object GReaderUrlNormalizer {
    sealed interface Result {
        data class Valid(val normalizedUrl: String) : Result
        data class Invalid(val message: String) : Result
    }

    private const val FRESHRSS_SUFFIX = "/api/greader.php"
    private const val READER_API_SUFFIX = "/reader/api/0"
    private const val CLIENT_LOGIN_SUFFIX = "/accounts/clientlogin"
    private val EXPLICIT_SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
    private val NON_HTTP_COLON_SCHEME_REGEX = Regex("^(?:javascript|data|file|ftp|vbscript|mailto):", RegexOption.IGNORE_CASE)

    fun normalizeUrlOrNull(preset: GReaderPreset, rawServerUrl: String): String? =
        when (val res = validateAndNormalize(preset, rawServerUrl)) {
            is Result.Valid -> res.normalizedUrl
            is Result.Invalid -> null
        }

    fun validateAndNormalize(preset: GReaderPreset, rawServerUrl: String): Result {
        preset.defaultBaseUrl?.let { fixed ->
            return Result.Valid(fixed.trimEnd('/'))
        }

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

        val parsed = withScheme.toHttpUrlOrNull()
            ?: return Result.Invalid("Enter a valid server URL.")
        if (parsed.host.isBlank() || parsed.port !in 1..65535) {
            return Result.Invalid("Enter a valid server URL.")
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
        path = stripAccidentalApiSuffixes(path).trimEnd('/')

        if (preset == GReaderPreset.FRESHRSS) {
            if (!path.lowercase(Locale.US).endsWith(FRESHRSS_SUFFIX)) {
                path = "$path$FRESHRSS_SUFFIX"
            }
        }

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

    private fun stripAccidentalApiSuffixes(encodedPath: String): String {
        var current = encodedPath
        while (true) {
            val lower = current.lowercase(Locale.US)
            val readerIdx = findSegmentPrefixIndex(lower, READER_API_SUFFIX)
            val loginIdx = findSegmentPrefixIndex(lower, CLIENT_LOGIN_SUFFIX)
            val cutIdx = when {
                readerIdx >= 0 && loginIdx >= 0 -> minOf(readerIdx, loginIdx)
                readerIdx >= 0 -> readerIdx
                loginIdx >= 0 -> loginIdx
                else -> -1
            }
            if (cutIdx < 0) break
            current = current.substring(0, cutIdx).trimEnd('/')
        }
        return current
    }

    private fun findSegmentPrefixIndex(lowerPath: String, suffix: String): Int {
        var idx = lowerPath.indexOf(suffix)
        while (idx >= 0) {
            val end = idx + suffix.length
            if (end == lowerPath.length || lowerPath[end] == '/') {
                return idx
            }
            idx = lowerPath.indexOf(suffix, idx + 1)
        }
        return -1
    }
}
