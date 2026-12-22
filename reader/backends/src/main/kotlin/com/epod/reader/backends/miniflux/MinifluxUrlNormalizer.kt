package com.epod.reader.backends.miniflux

import com.epod.reader.backends.common.ServerUrlNormalizer

internal object MinifluxUrlNormalizer {
    const val DEFAULT_HOSTED_URL = "https://reader.miniflux.app"

    sealed interface Result {
        data class Valid(val normalizedUrl: String) : Result
        data class Invalid(val message: String) : Result
    }

    private val V1_API_SUFFIX_REGEX = Regex("/v1(?:/(?:me|feeds|entries)(?:/.*)?)?$", RegexOption.IGNORE_CASE)

    fun normalizeUrlOrNull(rawServerUrl: String): String? =
        when (val res = validateAndNormalize(rawServerUrl)) {
            is Result.Valid -> res.normalizedUrl
            is Result.Invalid -> null
        }

    fun validateAndNormalize(rawServerUrl: String): Result =
        when (
            val res = ServerUrlNormalizer.validateAndNormalize(
                rawServerUrl = rawServerUrl,
                rejectCredentialsQueryAndFragment = true,
                normalizePath = ::stripAccidentalV1Suffix,
            )
        ) {
            is ServerUrlNormalizer.Result.Valid -> Result.Valid(res.normalizedUrl)
            is ServerUrlNormalizer.Result.Invalid -> Result.Invalid(res.message)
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
