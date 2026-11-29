package com.epod.reader.backends.common

object HtmlEntities {
    private val NAMED_ENTITIES: Map<String, String> = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to "\u00A0",
        "ensp" to "\u2002",
        "emsp" to "\u2003",
        "thinsp" to "\u2009",
        "shy" to "\u00AD",
        "zwj" to "\u200D",
        "zwnj" to "\u200C",
        "mdash" to "—",
        "ndash" to "–",
        "minus" to "−",
        "hellip" to "…",
        "lsquo" to "‘",
        "rsquo" to "’",
        "sbquo" to "‚",
        "ldquo" to "“",
        "rdquo" to "”",
        "bdquo" to "„",
        "laquo" to "«",
        "raquo" to "»",
        "bull" to "•",
        "middot" to "·",
        "copy" to "©",
        "reg" to "®",
        "trade" to "™",
        "deg" to "°",
        "plusmn" to "±",
        "times" to "×",
        "divide" to "÷",
        "frac12" to "½",
        "frac14" to "¼",
        "frac34" to "¾",
        "euro" to "€",
        "pound" to "£",
        "yen" to "¥",
        "cent" to "¢",
        "sect" to "§",
        "para" to "¶",
        "dagger" to "†",
        "Dagger" to "‡",
        "larr" to "←",
        "rarr" to "→",
        "uarr" to "↑",
        "darr" to "↓",
        "harr" to "↔",
        "prime" to "′",
        "Prime" to "″",
        "eacute" to "é",
        "egrave" to "è",
        "ecirc" to "ê",
        "euml" to "ë",
        "Eacute" to "É",
        "aacute" to "á",
        "agrave" to "à",
        "acirc" to "â",
        "auml" to "ä",
        "aring" to "å",
        "aelig" to "æ",
        "ccedil" to "ç",
        "Ccedil" to "Ç",
        "iacute" to "í",
        "igrave" to "ì",
        "icirc" to "î",
        "iuml" to "ï",
        "ntilde" to "ñ",
        "Ntilde" to "Ñ",
        "oacute" to "ó",
        "ograve" to "ò",
        "ocirc" to "ô",
        "ouml" to "ö",
        "oslash" to "ø",
        "oe" to "œ",
        "uacute" to "ú",
        "ugrave" to "ù",
        "ucirc" to "û",
        "uuml" to "ü",
        "szlig" to "ß",
        "yuml" to "ÿ",
    )

    fun escape(input: String): String {
        if (input.isEmpty()) return ""
        var needsEscape = false
        for (ch in input) {
            if (ch == '&' || ch == '<' || ch == '>' || ch == '"' || ch == '\'') {
                needsEscape = true
                break
            }
        }
        if (!needsEscape) return input
        val out = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&#39;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    fun decode(input: String): String {
        val firstAmp = input.indexOf('&')
        if (firstAmp < 0) return input

        val len = input.length
        val out = StringBuilder(len)
        out.append(input, 0, firstAmp)
        var i = firstAmp

        while (i < len) {
            val ch = input[i]
            if (ch != '&') {
                out.append(ch)
                i++
                continue
            }

            val maxSemi = minOf(len, i + 14)
            var semi = -1
            for (k in (i + 1) until maxSemi) {
                val c = input[k]
                if (c == ';') {
                    semi = k
                    break
                }
                if (c == '&' || c.isWhitespace()) break
            }

            if (semi <= i + 1) {
                out.append('&')
                i++
                continue
            }

            val token = input.substring(i + 1, semi)
            val decoded = decodeEntityToken(token)
            if (decoded != null) {
                out.append(decoded)
                i = semi + 1
            } else {
                out.append('&')
                i++
            }
        }
        return out.toString()
    }

    private fun decodeEntityToken(token: String): String? {
        if (token.startsWith("#")) {
            val codePoint = if (token.length > 2 && (token[1] == 'x' || token[1] == 'X')) {
                token.substring(2).toIntOrNull(16)
            } else {
                token.substring(1).toIntOrNull(10)
            }
            if (codePoint != null && codePoint in 1..0x10FFFF &&
                codePoint !in 0xD800..0xDFFF
            ) {
                return String(Character.toChars(codePoint))
            }
            return null
        }
        return NAMED_ENTITIES[token] ?: NAMED_ENTITIES[token.lowercase()]
    }
}
