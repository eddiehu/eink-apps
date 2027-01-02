package com.epod.reader.data.content

internal const val MAX_SUPPORTED_MEDIA_URL_CHARS = 2048

internal fun isSupportedHttpMediaUrl(
    url: String,
    maxLength: Int = MAX_SUPPORTED_MEDIA_URL_CHARS,
): Boolean =
    url.length in 8..maxLength &&
        (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) &&
        url.none { it.code <= 0x1F || it.code == 0x7F }
