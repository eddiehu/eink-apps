package com.epod.reader.backends.greader

import java.util.Locale

internal object GReaderIdCodec {
    const val ITEM_PREFIX = "tag:google.com,2005:reader/item/"

    private val HEX_24_REGEX = Regex("^[0-9a-fA-F]{24}$")
    private val HEX_16_REGEX = Regex("^[0-9a-fA-F]{16}$")
    private val HEX_16_ZERO_OR_ALPHA_REGEX = Regex("^(?:0[0-9a-fA-F]{15}|(?=.*[a-fA-F])[0-9a-fA-F]{16})$")
    private val DECIMAL_64_REGEX = Regex("^-?\\d+$")
    private val SHORT_HEX_ALPHA_REGEX = Regex("^(?=.*[a-fA-F])[0-9a-fA-F]{1,15}$")

    fun canonicalizeItemId(rawId: String): String =
        tryCanonicalizeItemId(rawId)
            ?: throw IllegalArgumentException("Google Reader item id must not be blank")

    fun tryCanonicalizeItemId(rawId: String?): String? {
        val trimmed = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hasItemPrefix = trimmed.startsWith(ITEM_PREFIX, ignoreCase = true)
        val body = if (hasItemPrefix) {
            trimmed.substring(ITEM_PREFIX.length).trim()
        } else {
            trimmed
        }
        if (body.isEmpty()) return null

        // Check hex patterns BEFORE decimal parsing so already-prefixed canonical 16-hex IDs,
        // 24-hex IDs, and zero-padded/alpha 16-hex IDs are preserved verbatim rather than
        // re-parsed as base-10.
        if ((hasItemPrefix && HEX_16_REGEX.matches(body)) ||
            HEX_24_REGEX.matches(body) ||
            HEX_16_ZERO_OR_ALPHA_REGEX.matches(body)
        ) {
            return "$ITEM_PREFIX${body.lowercase(Locale.US)}"
        }

        if (DECIMAL_64_REGEX.matches(body)) {
            val value = body.toLongOrNull() ?: body.toULongOrNull()?.toLong()
            if (value != null) {
                val hex16 = java.lang.Long.toHexString(value).padStart(16, '0')
                return "$ITEM_PREFIX$hex16"
            }
        }

        if (SHORT_HEX_ALPHA_REGEX.matches(body)) {
            val hex16 = body.lowercase(Locale.US).padStart(16, '0')
            return "$ITEM_PREFIX$hex16"
        }

        return "$ITEM_PREFIX${body.lowercase(Locale.US)}"
    }
}
