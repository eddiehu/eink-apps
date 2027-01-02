package com.epod.reader.engine.epub

import com.epod.common.HtmlEntities
import java.nio.charset.StandardCharsets
import com.epod.reader.engine.html.MarkupToken
import com.epod.reader.engine.html.MarkupTokenizer

internal object EpubStylesheetAndSvgHelper {
    internal fun extractChapterStylesheet(
        chapterHtml: String,
        chapterDir: String,
        entryIndex: ZipEntryIndex,
        parsedCssCache: MutableMap<String, EpubCssStylesheet>,
        remainingTotalCssBudget: Long,
    ): Pair<EpubCssStylesheet, Long> {
        if (!chapterHtml.contains("<link", ignoreCase = true) &&
            !chapterHtml.contains("<style", ignoreCase = true)
        ) {
            return EpubCssStylesheet.EMPTY to 0L
        }
        val headCloseIdx = chapterHtml.indexOf("</head", ignoreCase = true)
        val scanHtml = if (headCloseIdx >= 0) {
            val headCloseEnd = chapterHtml.indexOf('>', startIndex = headCloseIdx)
            val sliceEnd = if (headCloseEnd >= 0) headCloseEnd + 1 else headCloseIdx + 6
            if (chapterHtml.indexOf("<style", startIndex = sliceEnd, ignoreCase = true) < 0) {
                chapterHtml.substring(0, sliceEnd)
            } else {
                chapterHtml
            }
        } else {
            chapterHtml
        }

        val sheets = ArrayList<EpubCssStylesheet>(4)
        var consumedBytes = 0L
        var accumulatedRules = 0
        var inStyleTag = false
        val styleBuffer = StringBuilder()

        fun appendBoundedSheet(sheet: EpubCssStylesheet) {
            if (sheet.ruleCount <= 0) return
            val headroom = EpubCssParser.MAX_RULES_PER_STYLESHEET - accumulatedRules
            if (headroom <= 0) return
            if (sheet.ruleCount <= headroom) {
                sheets.add(sheet)
                accumulatedRules += sheet.ruleCount
            } else {
                sheets.add(EpubCssStylesheet(sheet.rules.subList(0, headroom).toList()))
                accumulatedRules += headroom
            }
        }

        fun appendStyleChunk(rawChunk: String, decodeEntities: Boolean) {
            if (accumulatedRules >= EpubCssParser.MAX_RULES_PER_STYLESHEET) return
            val budgetChars = (remainingTotalCssBudget - consumedBytes)
                .coerceAtMost(EpubCssParser.MAX_SINGLE_CSS_BYTES.toLong())
                .toInt()
            val remainingChars = budgetChars - styleBuffer.length
            if (remainingChars <= 0) return
            val decoded = if (decodeEntities) HtmlEntities.decode(rawChunk) else rawChunk
            if (decoded.isEmpty()) return
            styleBuffer.append(
                if (decoded.length > remainingChars) decoded.substring(0, remainingChars) else decoded,
            )
        }

        MarkupTokenizer.tokenize(
            input = scanHtml,
            rawTextTags = MarkupTokenizer.HTML_RAW_TEXT_TAGS,
            voidTags = MarkupTokenizer.HTML_VOID_TAGS,
            allowDotInTagName = false,
            decodeEntities = false,
            emitStrayLtAsText = false,
        ) { token ->
            if (accumulatedRules >= EpubCssParser.MAX_RULES_PER_STYLESHEET) return@tokenize
            when (token) {
                is MarkupToken.Text -> if (inStyleTag) {
                    appendStyleChunk(token.text, decodeEntities = true)
                }
                is MarkupToken.CData -> if (inStyleTag) {
                    appendStyleChunk(token.content, decodeEntities = false)
                }
                is MarkupToken.Tag -> {
                    val tag = token.localName
                    if (!token.isClosing) {
                        if (tag == "style" && !token.isSelfClosing) {
                            styleBuffer.setLength(0)
                            inStyleTag = (remainingTotalCssBudget - consumedBytes) > 0L
                        } else if (tag == "link") {
                            val rel = token.attrs["rel"]?.let(HtmlEntities::decode)?.lowercase().orEmpty()
                            val type = token.attrs["type"]?.let(HtmlEntities::decode)?.lowercase().orEmpty()
                            val href = token.attrs["href"]?.let(HtmlEntities::decode)?.trim().orEmpty()
                            val isCssLink = href.isNotEmpty() &&
                                !href.startsWith("http://", ignoreCase = true) &&
                                !href.startsWith("https://", ignoreCase = true) &&
                                !href.startsWith("data:", ignoreCase = true) &&
                                (
                                    "stylesheet" in rel ||
                                        type == "text/css" ||
                                        EpubOpfAndTocParser.stripFragmentAndQuery(href).endsWith(".css", ignoreCase = true)
                                    )
                            if (isCssLink) {
                                val cleanHref = EpubOpfAndTocParser.stripFragmentAndQuery(EpubParser.decodeUrlComponent(href))
                                val cssZipPath = EpubParser.normalizeZipPath(EpubParser.resolveRelativeZipPath(chapterDir, cleanHref))
                                if (cssZipPath.isNotEmpty()) {
                                    val cached = parsedCssCache[cssZipPath]
                                    if (cached != null) {
                                        appendBoundedSheet(cached)
                                    } else {
                                        val budget = (remainingTotalCssBudget - consumedBytes)
                                            .coerceAtMost(EpubCssParser.MAX_SINGLE_CSS_BYTES.toLong())
                                            .toInt()
                                        if (budget > 0) {
                                            val read = entryIndex.readUtf8TextAndSize(cssZipPath, budget)
                                            if (read != null) {
                                                consumedBytes += read.second
                                                val parsed = EpubCssParser.parse(read.first)
                                                parsedCssCache[cssZipPath] = parsed
                                                appendBoundedSheet(parsed)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (tag == "style" && inStyleTag) {
                        inStyleTag = false
                        if (styleBuffer.isNotEmpty()) {
                            val remainingBudget = (remainingTotalCssBudget - consumedBytes).coerceAtLeast(0L)
                            if (remainingBudget > 0L && accumulatedRules < EpubCssParser.MAX_RULES_PER_STYLESHEET) {
                                val rawText = styleBuffer.toString()
                                val rawBytes = rawText.toByteArray(StandardCharsets.UTF_8)
                                val maxAllowedBytes = minOf(
                                    remainingBudget,
                                    EpubCssParser.MAX_SINGLE_CSS_BYTES.toLong(),
                                ).toInt()
                                val boundedCssText = if (rawBytes.size > maxAllowedBytes) {
                                    consumedBytes += maxAllowedBytes.toLong()
                                    String(rawBytes, 0, maxAllowedBytes, StandardCharsets.UTF_8)
                                } else {
                                    consumedBytes += rawBytes.size.toLong()
                                    rawText
                                }
                                appendBoundedSheet(EpubCssParser.parse(boundedCssText))
                            }
                            styleBuffer.setLength(0)
                        }
                    }
                }
            }
        }
        if (sheets.isEmpty()) return EpubCssStylesheet.EMPTY to consumedBytes
        return EpubCssStylesheet.merge(sheets) to consumedBytes
    }

    internal fun unwrapSvgCoverImages(html: String): String {
        val firstSvg = findSvgTag(html, startIndex = 0, isClosing = false)
        if (firstSvg < 0) return html

        val len = html.length
        val out = StringBuilder(len)
        var cursor = 0
        var svgStart = firstSvg

        while (svgStart >= 0 && svgStart < len) {
            if (svgStart > cursor) {
                out.append(html, cursor, svgStart)
            }
            val openTagEndInfo = findTagEndRespectingQuotes(html, svgStart + 4)
            if (openTagEndInfo == null) {
                out.append(html, svgStart, len)
                return out.toString()
            }
            val (openTagEnd, isSelfClosing) = openTagEndInfo
            if (isSelfClosing) {
                out.append(html, svgStart, openTagEnd)
                cursor = openTagEnd
                svgStart = findSvgTag(html, startIndex = cursor, isClosing = false)
                continue
            }

            val closeSvgStart = findSvgTag(html, startIndex = openTagEnd, isClosing = true)
            if (closeSvgStart < 0) {
                out.append(html, svgStart, len)
                return out.toString()
            }
            val closeTagEndInfo = findTagEndRespectingQuotes(html, closeSvgStart + 5)
            if (closeTagEndInfo == null) {
                out.append(html, svgStart, len)
                return out.toString()
            }
            val closeTagEnd = closeTagEndInfo.first
            val svgBlock = html.substring(svgStart, closeTagEnd)

            val imageHref = if (svgBlock.contains("<image", ignoreCase = true)) {
                XmlLite.parseElements(svgBlock).firstNotNullOfOrNull { el ->
                    if (!el.isClosing && el.localName == "image") {
                        (el.attr("href") ?: el.attr("xlink:href"))?.trim()?.takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                }
            } else {
                null
            }

            if (imageHref != null) {
                val escapedSrc = imageHref
                    .replace("&", "&amp;")
                    .replace("\"", "&quot;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                out.append("<img src=\"").append(escapedSrc).append("\" />")
            } else {
                out.append(svgBlock)
            }

            cursor = closeTagEnd
            svgStart = findSvgTag(html, startIndex = cursor, isClosing = false)
        }

        if (cursor < len) {
            out.append(html, cursor, len)
        }
        return out.toString()
    }

    private fun findSvgTag(html: String, startIndex: Int, isClosing: Boolean): Int {
        val needle = if (isClosing) "</svg" else "<svg"
        val needleLen = needle.length
        var pos = startIndex
        val len = html.length
        while (pos < len) {
            val idx = html.indexOf(needle, startIndex = pos, ignoreCase = true)
            if (idx < 0) return -1
            val after = idx + needleLen
            if (after < len) {
                val nextCh = html[after]
                if (nextCh.isWhitespace() || nextCh == '>' || (!isClosing && nextCh == '/')) {
                    return idx
                }
            }
            pos = idx + 1
        }
        return -1
    }

    private fun findTagEndRespectingQuotes(html: String, startIndex: Int): Pair<Int, Boolean>? {
        val len = html.length
        var i = startIndex
        var activeQuote: Char = '\u0000'
        var lastNonWs: Char = '\u0000'
        while (i < len) {
            val ch = html[i]
            if (activeQuote != '\u0000') {
                if (ch == activeQuote) activeQuote = '\u0000'
            } else {
                when (ch) {
                    '"', '\'' -> {
                        activeQuote = ch
                        lastNonWs = ch
                    }
                    '>' -> return (i + 1) to (lastNonWs == '/')
                    else -> if (!ch.isWhitespace()) lastNonWs = ch
                }
            }
            i++
        }
        return null
    }
}
