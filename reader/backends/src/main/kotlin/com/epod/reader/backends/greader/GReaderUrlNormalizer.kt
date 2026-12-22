package com.epod.reader.backends.greader

import com.epod.reader.backends.common.ServerUrlNormalizer
import com.epod.reader.backends.model.GReaderPreset
import java.util.Locale

internal object GReaderUrlNormalizer {
    sealed interface Result {
        data class Valid(val normalizedUrl: String) : Result
        data class Invalid(val message: String) : Result
    }

    private const val FRESHRSS_SUFFIX = "/api/greader.php"
    private const val READER_API_SUFFIX = "/reader/api/0"
    private const val CLIENT_LOGIN_SUFFIX = "/accounts/clientlogin"

    fun normalizeUrlOrNull(preset: GReaderPreset, rawServerUrl: String): String? =
        when (val res = validateAndNormalize(preset, rawServerUrl)) {
            is Result.Valid -> res.normalizedUrl
            is Result.Invalid -> null
        }

    fun validateAndNormalize(preset: GReaderPreset, rawServerUrl: String): Result {
        preset.defaultBaseUrl?.let { fixed ->
            return Result.Valid(fixed.trimEnd('/'))
        }

        val res = ServerUrlNormalizer.validateAndNormalize(
            rawServerUrl = rawServerUrl,
            rejectCredentialsQueryAndFragment = false,
        ) { encodedPath ->
            val stripped = stripAccidentalApiSuffixes(encodedPath).trimEnd('/')
            if (preset == GReaderPreset.FRESHRSS &&
                !stripped.lowercase(Locale.US).endsWith(FRESHRSS_SUFFIX)
            ) {
                "$stripped$FRESHRSS_SUFFIX"
            } else {
                stripped
            }
        }
        return when (res) {
            is ServerUrlNormalizer.Result.Valid -> Result.Valid(res.normalizedUrl)
            is ServerUrlNormalizer.Result.Invalid -> Result.Invalid(res.message)
        }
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
