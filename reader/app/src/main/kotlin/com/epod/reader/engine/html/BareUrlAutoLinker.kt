package com.epod.reader.engine.html

import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.engine.html.HtmlBlockParser.MAX_SPANS_PER_BLOCK
import com.epod.reader.engine.html.HtmlBlockParser.PendingInternalLink
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan

internal object BareUrlAutoLinker {

    fun appendBareHttpLinks(
        text: String,
        spans: List<InlineStyleSpan>,
        internalLinks: List<PendingInternalLink>,
        links: MutableList<InlineLinkSpan>,
    ) {
        if (links.size >= MAX_SPANS_PER_BLOCK || text.length < 8) return
        var i = 0
        while (i < text.length && links.size < MAX_SPANS_PER_BLOCK) {
            val schemeLen = when {
                text.regionMatches(i, "https://", 0, 8, ignoreCase = true) -> 8
                text.regionMatches(i, "http://", 0, 7, ignoreCase = true) -> 7
                else -> {
                    i++
                    continue
                }
            }
            if (i > 0 && text[i - 1].isLetterOrDigit()) {
                i += schemeLen
                continue
            }
            var rawEnd = i + schemeLen
            while (rawEnd < text.length && !isBareUrlTerminator(text[rawEnd])) {
                rawEnd++
            }
            var trimmedEnd = rawEnd
            while (trimmedEnd > i + schemeLen) {
                val last = text[trimmedEnd - 1]
                val shouldStrip = when (last) {
                    '.', ',', ';', ':', '!', '?', '\'', '"' -> true
                    ')' -> isUnmatchedClosingDelimiter(text, i, trimmedEnd, '(', ')')
                    ']' -> isUnmatchedClosingDelimiter(text, i, trimmedEnd, '[', ']')
                    '}' -> isUnmatchedClosingDelimiter(text, i, trimmedEnd, '{', '}')
                    else -> false
                }
                if (!shouldStrip) break
                trimmedEnd--
            }
            if (trimmedEnd > i + schemeLen &&
                !overlapsExistingLinksOrCode(i, trimmedEnd, spans, internalLinks, links)
            ) {
                val resolved = resolveExternalHttpUrl(text.substring(i, trimmedEnd))
                if (resolved != null) {
                    links.add(InlineLinkSpan(i, trimmedEnd, resolved))
                }
            }
            i = maxOf(rawEnd, i + schemeLen)
        }
    }

    private fun isBareUrlTerminator(ch: Char): Boolean =
        ch.isWhitespace() ||
            Character.isSpaceChar(ch) ||
            ch.isISOControl() ||
            ch == '<' ||
            ch == '>' ||
            ch == '"' ||
            ch == '\'' ||
            ch == '|' ||
            ch == '`'

    private fun isUnmatchedClosingDelimiter(
        text: String,
        start: Int,
        endExclusive: Int,
        openChar: Char,
        closeChar: Char,
    ): Boolean {
        var openCount = 0
        var closeCount = 0
        for (idx in start until endExclusive) {
            when (text[idx]) {
                openChar -> openCount++
                closeChar -> closeCount++
            }
        }
        return closeCount > openCount
    }

    private fun overlapsExistingLinksOrCode(
        start: Int,
        end: Int,
        spans: List<InlineStyleSpan>,
        internalLinks: List<PendingInternalLink>,
        links: List<InlineLinkSpan>,
    ): Boolean {
        for (lk in links) {
            if (start < lk.end && lk.start < end) return true
        }
        for (internal in internalLinks) {
            if (start < internal.end && internal.start < end) return true
        }
        for (sp in spans) {
            if (sp.style == InlineStyle.CODE && start < sp.end && sp.start < end) return true
        }
        return false
    }
}
