package com.epod.common

object HtmlEntities {
    private val NAMED_ENTITIES: Map<String, String> = mapOf(
        "amp" to "&",
        "AMP" to "&",
        "lt" to "<",
        "LT" to "<",
        "gt" to ">",
        "GT" to ">",
        "quot" to "\"",
        "QUOT" to "\"",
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
        "lsaquo" to "‹",
        "rsaquo" to "›",
        "bull" to "•",
        "middot" to "·",
        "copy" to "©",
        "COPY" to "©",
        "reg" to "®",
        "REG" to "®",
        "trade" to "™",
        "TRADE" to "™",
        "deg" to "°",
        "plusmn" to "±",
        "times" to "×",
        "divide" to "÷",
        "micro" to "µ",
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
        "permil" to "‰",
        "larr" to "←",
        "rarr" to "→",
        "uarr" to "↑",
        "darr" to "↓",
        "harr" to "↔",
        "prime" to "′",
        "Prime" to "″",
        "le" to "≤",
        "ge" to "≥",
        "ne" to "≠",
        "asymp" to "≈",
        "equiv" to "≡",
        "infin" to "∞",
        "sum" to "∑",
        "prod" to "∏",
        "radic" to "√",
        "int" to "∫",
        "part" to "∂",
        "nabla" to "∇",
        "check" to "✓",
        "cross" to "✗",
        "iexcl" to "¡",
        "iquest" to "¿",
        "ordf" to "ª",
        "ordm" to "º",
        "not" to "¬",
        "sup1" to "¹",
        "sup2" to "²",
        "sup3" to "³",
        // Latin uppercase & lowercase accented characters
        "Agrave" to "À",
        "Aacute" to "Á",
        "Acirc" to "Â",
        "Atilde" to "Ã",
        "Auml" to "Ä",
        "Aring" to "Å",
        "AElig" to "Æ",
        "Ccedil" to "Ç",
        "Egrave" to "È",
        "Eacute" to "É",
        "Ecirc" to "Ê",
        "Euml" to "Ë",
        "Igrave" to "Ì",
        "Iacute" to "Í",
        "Icirc" to "Î",
        "Iuml" to "Ï",
        "ETH" to "Ð",
        "Ntilde" to "Ñ",
        "Ograve" to "Ò",
        "Oacute" to "Ó",
        "Ocirc" to "Ô",
        "Otilde" to "Õ",
        "Ouml" to "Ö",
        "Oslash" to "Ø",
        "OElig" to "Œ",
        "Ugrave" to "Ù",
        "Uacute" to "Ú",
        "Ucirc" to "Û",
        "Uuml" to "Ü",
        "Yacute" to "Ý",
        "Yuml" to "Ÿ",
        "THORN" to "Þ",
        "Scaron" to "Š",
        "agrave" to "à",
        "aacute" to "á",
        "acirc" to "â",
        "atilde" to "ã",
        "auml" to "ä",
        "aring" to "å",
        "aelig" to "æ",
        "ccedil" to "ç",
        "egrave" to "è",
        "eacute" to "é",
        "ecirc" to "ê",
        "euml" to "ë",
        "igrave" to "ì",
        "iacute" to "í",
        "icirc" to "î",
        "iuml" to "ï",
        "eth" to "ð",
        "ntilde" to "ñ",
        "ograve" to "ò",
        "oacute" to "ó",
        "ocirc" to "ô",
        "otilde" to "õ",
        "ouml" to "ö",
        "oslash" to "ø",
        "oelig" to "œ",
        "oe" to "œ",
        "ugrave" to "ù",
        "uacute" to "ú",
        "ucirc" to "û",
        "uuml" to "ü",
        "yacute" to "ý",
        "yuml" to "ÿ",
        "thorn" to "þ",
        "scaron" to "š",
        "szlig" to "ß",
        // Greek letters
        "Alpha" to "Α",
        "Beta" to "Β",
        "Gamma" to "Γ",
        "Delta" to "Δ",
        "Epsilon" to "Ε",
        "Zeta" to "Ζ",
        "Eta" to "Η",
        "Theta" to "Θ",
        "Iota" to "Ι",
        "Kappa" to "Κ",
        "Lambda" to "Λ",
        "Mu" to "Μ",
        "Nu" to "Ν",
        "Xi" to "Ξ",
        "Omicron" to "Ο",
        "Pi" to "Π",
        "Rho" to "Ρ",
        "Sigma" to "Σ",
        "Tau" to "Τ",
        "Upsilon" to "Υ",
        "Phi" to "Φ",
        "Chi" to "Χ",
        "Psi" to "Ψ",
        "Omega" to "Ω",
        "alpha" to "α",
        "beta" to "β",
        "gamma" to "γ",
        "delta" to "δ",
        "epsilon" to "ε",
        "zeta" to "ζ",
        "eta" to "η",
        "theta" to "θ",
        "iota" to "ι",
        "kappa" to "κ",
        "lambda" to "λ",
        "mu" to "μ",
        "nu" to "ν",
        "xi" to "ξ",
        "omicron" to "ο",
        "pi" to "π",
        "rho" to "ρ",
        "sigma" to "σ",
        "sigmaf" to "ς",
        "tau" to "τ",
        "upsilon" to "υ",
        "phi" to "φ",
        "chi" to "χ",
        "psi" to "ψ",
        "omega" to "ω",
    )

    // HTML5 Windows-1252 replacement table for C1 numeric character references (0x80..0x9F)
    private val WINDOWS_1252_C1_MAP: IntArray = intArrayOf(
        0x20AC, // 0x80
        0x0081, // 0x81
        0x201A, // 0x82
        0x0192, // 0x83
        0x201E, // 0x84
        0x2026, // 0x85
        0x2020, // 0x86
        0x2021, // 0x87
        0x02C6, // 0x88
        0x2030, // 0x89
        0x0160, // 0x8A
        0x2039, // 0x8B
        0x0152, // 0x8C
        0x008D, // 0x8D
        0x017D, // 0x8E
        0x008F, // 0x8F
        0x0090, // 0x90
        0x2018, // 0x91
        0x2019, // 0x92
        0x201C, // 0x93
        0x201D, // 0x94
        0x2022, // 0x95
        0x2013, // 0x96
        0x2014, // 0x97
        0x02DC, // 0x98
        0x2122, // 0x99
        0x0161, // 0x9A
        0x203A, // 0x9B
        0x0153, // 0x9C
        0x009D, // 0x9D
        0x017E, // 0x9E
        0x0178, // 0x9F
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

    fun decode(input: String, nbspAsSpace: Boolean = false): String {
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
            val decoded = decodeEntityToken(token, nbspAsSpace)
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

    private fun decodeEntityToken(token: String, nbspAsSpace: Boolean): String? {
        if (token.startsWith("#")) {
            val codePoint = if (token.length > 2 && (token[1] == 'x' || token[1] == 'X')) {
                token.substring(2).toIntOrNull(16)
            } else {
                token.substring(1).toIntOrNull(10)
            }
            if (codePoint != null && codePoint in 1..0x10FFFF &&
                codePoint !in 0xD800..0xDFFF
            ) {
                val mapped = if (codePoint in 0x80..0x9F) {
                    WINDOWS_1252_C1_MAP[codePoint - 0x80]
                } else {
                    codePoint
                }
                return String(Character.toChars(mapped))
            }
            return null
        }
        if (nbspAsSpace && token.equals("nbsp", ignoreCase = true)) {
            return " "
        }
        return NAMED_ENTITIES[token]
    }
}
