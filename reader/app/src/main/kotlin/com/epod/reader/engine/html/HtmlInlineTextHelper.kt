package com.epod.reader.engine.html

import com.epod.common.HtmlEntities
import com.epod.reader.engine.html.HtmlBlockParser.ClassifiedHref
import com.epod.reader.engine.html.HtmlBlockParser.MAX_OPEN_INLINE_STACK_DEPTH
import com.epod.reader.engine.html.HtmlBlockParser.MAX_SPANS_PER_BLOCK
import com.epod.reader.engine.html.HtmlBlockParser.OpenInternalLinkSpan
import com.epod.reader.engine.html.HtmlBlockParser.OpenLinkSpan
import com.epod.reader.engine.html.HtmlBlockParser.PendingInternalLink
import com.epod.reader.engine.html.HtmlBlockParser.SMALL_TAG_SIZE_SCALE
import com.epod.reader.engine.html.HtmlBlockParser.classifyHref
import com.epod.reader.engine.html.HtmlBlockParser.isTrimWhitespace
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.RichText

internal class HtmlInlineTextHelper(
    private val session: HtmlBlockParseSession,
) {
    fun carryOverInlineAndLinkStacks() {
        val openInlineStack = session.openInlineStack
        if (openInlineStack.isNotEmpty()) {
            var writeIdx = 0
            for (readIdx in openInlineStack.indices) {
                val item = openInlineStack[readIdx]
                var duplicate = false
                for (j in 0 until writeIdx) {
                    val existing = openInlineStack[j]
                    if (existing.style == item.style &&
                        existing.fromCss == item.fromCss &&
                        existing.sizeScale == item.sizeScale &&
                        existing.ownerId == item.ownerId
                    ) {
                        duplicate = true
                        break
                    }
                }
                if (!duplicate) {
                    openInlineStack[writeIdx++] = item.copy(start = 0)
                }
            }
            while (openInlineStack.size > writeIdx) {
                openInlineStack.removeAt(openInlineStack.lastIndex)
            }
        }
        for (i in session.openLinkStack.indices) {
            session.openLinkStack[i] = session.openLinkStack[i].copy(start = 0)
        }
        for (i in session.openInternalLinkStack.indices) {
            session.openInternalLinkStack[i] = session.openInternalLinkStack[i].copy(start = 0)
        }
    }

    fun buildNormalizedRichText(): RichText? {
        val activeText = session.activeText
        session.lastNormalizedInternalLinks.clear()
        if (activeText.isEmpty()) {
            session.closedSpans.clear()
            session.closedLinks.clear()
            session.closedInternalLinks.clear()
            carryOverInlineAndLinkStacks()
            return null
        }
        val rawLen = activeText.length
        val allSpans = ArrayList<OrderedInlineSpan>(session.closedSpans.size + session.openInlineStack.size)
        allSpans.addAll(session.closedSpans)
        for (open in session.openInlineStack) {
            if (rawLen > open.start && allSpans.size < MAX_SPANS_PER_BLOCK) {
                allSpans.add(OrderedInlineSpan(open.toInlineStyleSpan(rawLen), open.openSeq))
            }
        }
        val allLinks = ArrayList<InlineLinkSpan>(session.closedLinks.size + session.openLinkStack.size)
        allLinks.addAll(session.closedLinks)
        for (open in session.openLinkStack) {
            val url = open.url
            if (url != null && rawLen > open.start && allLinks.size < MAX_SPANS_PER_BLOCK) {
                allLinks.add(InlineLinkSpan(open.start, rawLen, url))
            }
        }
        val allInternalLinks = ArrayList<PendingInternalLink>(
            session.closedInternalLinks.size + session.openInternalLinkStack.size,
        )
        allInternalLinks.addAll(session.closedInternalLinks)
        for (open in session.openInternalLinkStack) {
            if (rawLen > open.start && allInternalLinks.size < MAX_SPANS_PER_BLOCK) {
                allInternalLinks.add(open.toPending(rawLen))
            }
        }

        // Trim leading/trailing horizontal spaces & newlines while remapping span indices
        var trimStart = 0
        while (trimStart < rawLen && activeText[trimStart].isTrimWhitespace()) {
            trimStart++
        }
        var trimEnd = rawLen
        while (trimEnd > trimStart && activeText[trimEnd - 1].isTrimWhitespace()) {
            trimEnd--
        }
        if (trimStart >= trimEnd) {
            activeText.setLength(0)
            session.closedSpans.clear()
            session.closedLinks.clear()
            session.closedInternalLinks.clear()
            carryOverInlineAndLinkStacks()
            return null
        }

        // Clean spaces immediately before/after '\n' while keeping index mapping exact
        val indexMap = IntArray(rawLen + 1)
        val cleaned = StringBuilder(trimEnd - trimStart)
        for (i in 0 until trimStart) {
            indexMap[i] = 0
        }
        for (i in trimStart until trimEnd) {
            indexMap[i] = cleaned.length
            val ch = activeText[i]
            if (ch == ' ') {
                val prevNewline = cleaned.isNotEmpty() && cleaned[cleaned.length - 1] == '\n'
                val nextNewline = (i + 1 < trimEnd && activeText[i + 1] == '\n')
                val prevSpace = cleaned.isNotEmpty() && cleaned[cleaned.length - 1] == ' '
                if (!prevNewline && !nextNewline && !prevSpace) {
                    cleaned.append(' ')
                }
            } else {
                cleaned.append(ch)
            }
        }
        val finalLen = cleaned.length
        for (i in trimEnd..rawLen) {
            indexMap[i] = finalLen
        }

        val remappedSpans = ArrayList<OrderedInlineSpan>(allSpans.size)
        for (entry in allSpans) {
            val ns = indexMap[entry.span.start.coerceIn(0, rawLen)]
            val ne = indexMap[entry.span.end.coerceIn(0, rawLen)]
            if (ne > ns) {
                remappedSpans.add(OrderedInlineSpan(entry.span.copy(start = ns, end = ne), entry.openSeq))
            }
        }
        val remappedLinks = ArrayList<InlineLinkSpan>(allLinks.size)
        for (link in allLinks) {
            val ns = indexMap[link.start.coerceIn(0, rawLen)]
            val ne = indexMap[link.end.coerceIn(0, rawLen)]
            if (ne > ns) {
                remappedLinks.add(InlineLinkSpan(ns, ne, link.url))
            }
        }
        for (internalLink in allInternalLinks) {
            val ns = indexMap[internalLink.start.coerceIn(0, rawLen)]
            val ne = indexMap[internalLink.end.coerceIn(0, rawLen)]
            if (ne > ns) {
                session.lastNormalizedInternalLinks.add(internalLink.copy(start = ns, end = ne))
            }
        }

        activeText.setLength(0)
        session.closedSpans.clear()
        session.closedLinks.clear()
        session.closedInternalLinks.clear()
        carryOverInlineAndLinkStacks()

        if (finalLen == 0) {
            session.lastNormalizedInternalLinks.clear()
            return null
        }
        val orderedSpans = remappedSpans
            .sortedBy { it.openSeq }
            .map { it.span }
        val finalText = cleaned.toString()
        BareUrlAutoLinker.appendBareHttpLinks(
            text = finalText,
            spans = orderedSpans,
            internalLinks = session.lastNormalizedInternalLinks,
            links = remappedLinks,
        )
        return RichText(
            plainText = finalText,
            spans = mergeAdjacentSpans(orderedSpans),
            links = mergeAdjacentLinks(remappedLinks),
        )
    }

    fun appendDecodedText(decoded: String) {
        if (decoded.isEmpty()) return
        val tableParser = session.tableBridge.tableParser
        if (tableParser.isInsideNonCellTableGap) return
        if (tableParser.hasActiveCell) {
            val capLimit = tableParser.remainingCharBudget() + 1024
            if (session.preDepth > 0) {
                if (session.preBuffer.length >= capLimit) return
            } else {
                if (session.activeText.length >= capLimit) return
            }
        }
        if (session.preDepth > 0) {
            session.preBuffer.append(decoded)
            return
        }
        val activeText = session.activeText
        for (ch in decoded) {
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '\u000C') {
                if (activeText.isNotEmpty()) {
                    val last = activeText[activeText.length - 1]
                    if (last != ' ' && last != '\n') {
                        activeText.append(' ')
                    }
                }
            } else {
                activeText.append(ch)
            }
        }
    }

    fun pushInlineStyle(
        style: InlineStyle,
        fromCss: Boolean = false,
        sizeScale: Float = 1f,
        ownerId: Int = 0,
    ) {
        if (session.openInlineStack.size >= MAX_OPEN_INLINE_STACK_DEPTH) return
        val pos = session.activeText.length
        session.openInlineStack.add(
            OpenInlineSpan(
                style = style,
                start = pos,
                fromCss = fromCss,
                sizeScale = sizeScale,
                ownerId = ownerId,
                openSeq = session.nextSpanSeq++,
            ),
        )
    }

    fun popInlineStyle(style: InlineStyle) {
        val idx = session.openInlineStack.indexOfLast { it.style == style && it.ownerId == 0 }
        if (idx >= 0) {
            val opened = session.openInlineStack.removeAt(idx)
            closeOpenSpanTo(opened, session.activeText.length, session.closedSpans)
        }
    }

    fun handleOpenInlineTag(token: MarkupToken.Tag, tag: String, idAttr: String?) {
        if (session.preDepth != 0 || token.isSelfClosing) return
        when (tag) {
            "a" -> {
                // HTML5 <a> adoption rule: auto-close any open <a> before pushing a new <a>
                while (session.openLinkStack.isNotEmpty()) {
                    val prevOpen = session.openLinkStack.removeAt(session.openLinkStack.lastIndex)
                    val endPos = session.activeText.length
                    if (prevOpen.url != null &&
                        endPos > prevOpen.start &&
                        session.closedLinks.size < MAX_SPANS_PER_BLOCK
                    ) {
                        session.closedLinks.add(InlineLinkSpan(prevOpen.start, endPos, prevOpen.url))
                    }
                }
                while (session.openInternalLinkStack.isNotEmpty()) {
                    val prevOpen = session.openInternalLinkStack.removeAt(session.openInternalLinkStack.lastIndex)
                    val endPos = session.activeText.length
                    if (endPos > prevOpen.start &&
                        session.closedInternalLinks.size < MAX_SPANS_PER_BLOCK
                    ) {
                        session.closedInternalLinks.add(prevOpen.toPending(endPos))
                    }
                }
                val decodedHref = token.attrs["href"]?.let(HtmlEntities::decode)
                val classified = classifyHref(
                    decodedHref = decodedHref,
                    baseHttpUrl = session.baseHttpUrl,
                    baseUrl = session.baseUrl,
                    chapterZipPath = session.chapterZipPath,
                    chapterDir = session.chapterDir,
                )
                when (classified) {
                    is ClassifiedHref.Internal -> {
                        val rawLinkId = (token.attrs["id"] ?: token.attrs["name"])
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: session.openInlineAnchorStack.lastOrNull()?.second
                        val qualifiedSourceAnchorId = rawLinkId?.let { id ->
                            if (session.chapterZipPath != null) "${session.chapterZipPath}#$id" else id
                        }
                        session.openInternalLinkStack.add(
                            OpenInternalLinkSpan(
                                start = session.activeText.length,
                                targetKey = classified.targetKey,
                                fallbackExternalUrl = classified.fallbackExternalUrl,
                                isExplicitNoteref = HtmlFootnoteExtractor.isExplicitNoterefAttr(token.attrs),
                                isExplicitBacklink = HtmlFootnoteExtractor.isExplicitBacklinkAttr(token.attrs),
                                inSup = session.openInlineStack.any { it.style == InlineStyle.SUPERSCRIPT },
                                sourceAnchorId = qualifiedSourceAnchorId,
                                isCrossOriginFootnoteCandidate = classified.isCrossOriginFootnoteCandidate,
                            ),
                        )
                    }
                    is ClassifiedHref.External -> {
                        session.openLinkStack.add(OpenLinkSpan(url = classified.url, start = session.activeText.length))
                    }
                    null -> {
                        session.openLinkStack.add(OpenLinkSpan(url = null, start = session.activeText.length))
                    }
                }
                session.cssCascade.openCssInlineElement(tag = tag, attrs = token.attrs)
            }
            "b", "strong" -> {
                pushInlineStyle(InlineStyle.BOLD)
                session.cssCascade.openCssInlineElement(
                    tag = tag,
                    attrs = token.attrs,
                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_BOLD,
                )
            }
            "i", "em", "cite", "dfn" -> {
                pushInlineStyle(InlineStyle.ITALIC)
                session.cssCascade.openCssInlineElement(
                    tag = tag,
                    attrs = token.attrs,
                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_ITALIC,
                )
            }
            "u", "ins" -> {
                pushInlineStyle(InlineStyle.UNDERLINE)
                session.cssCascade.openCssInlineElement(
                    tag = tag,
                    attrs = token.attrs,
                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_UNDERLINE,
                )
            }
            "s", "del", "strike" -> {
                pushInlineStyle(InlineStyle.STRIKETHROUGH)
                session.cssCascade.openCssInlineElement(
                    tag = tag,
                    attrs = token.attrs,
                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_STRIKE,
                )
            }
            "sup" -> {
                pushInlineStyle(InlineStyle.SUPERSCRIPT)
                for (i in session.openInternalLinkStack.indices) {
                    session.openInternalLinkStack[i] = session.openInternalLinkStack[i].copy(sawSupInside = true)
                }
                idAttr?.trim()?.takeIf { it.isNotEmpty() }?.let { cleanId ->
                    if (session.openInlineAnchorStack.size < MAX_OPEN_INLINE_STACK_DEPTH) {
                        session.openInlineAnchorStack.add(tag to cleanId)
                    }
                }
                session.cssCascade.openCssInlineElement(
                    tag = tag,
                    attrs = token.attrs,
                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_FONT_SIZE,
                )
            }
            "sub" -> {
                pushInlineStyle(InlineStyle.SUBSCRIPT)
                session.cssCascade.openCssInlineElement(
                    tag = tag,
                    attrs = token.attrs,
                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_FONT_SIZE,
                )
            }
            "small" -> {
                pushInlineStyle(
                    style = InlineStyle.FONT_SIZE,
                    fromCss = true,
                    sizeScale = SMALL_TAG_SIZE_SCALE,
                )
                session.cssCascade.openCssInlineElement(
                    tag = tag,
                    attrs = token.attrs,
                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_FONT_SIZE,
                )
            }
            "code", "kbd", "samp", "tt" -> {
                pushInlineStyle(InlineStyle.CODE)
                session.cssCascade.openCssInlineElement(tag = tag, attrs = token.attrs)
            }
            "span", "abbr", "q", "mark", "font" -> {
                if (tag == "span") {
                    idAttr?.trim()?.takeIf { it.isNotEmpty() }?.let { cleanId ->
                        if (session.openInlineAnchorStack.size < MAX_OPEN_INLINE_STACK_DEPTH) {
                            session.openInlineAnchorStack.add(tag to cleanId)
                        }
                    }
                }
                session.cssCascade.openCssInlineElement(tag = tag, attrs = token.attrs)
            }
        }
    }

    fun handleCloseInlineTag(tag: String) {
        if (session.preDepth != 0) return
        when (tag) {
            "a" -> {
                if (session.openLinkStack.isNotEmpty()) {
                    val opened = session.openLinkStack.removeAt(session.openLinkStack.lastIndex)
                    val endPos = session.activeText.length
                    if (opened.url != null &&
                        endPos > opened.start &&
                        session.closedLinks.size < MAX_SPANS_PER_BLOCK
                    ) {
                        session.closedLinks.add(InlineLinkSpan(opened.start, endPos, opened.url))
                    }
                }
                if (session.openInternalLinkStack.isNotEmpty()) {
                    val opened = session.openInternalLinkStack.removeAt(session.openInternalLinkStack.lastIndex)
                    val endPos = session.activeText.length
                    if (endPos > opened.start &&
                        session.closedInternalLinks.size < MAX_SPANS_PER_BLOCK
                    ) {
                        session.closedInternalLinks.add(opened.toPending(endPos))
                    }
                }
                session.cssCascade.closeCssInlineElement(tag)
            }
            "b", "strong" -> {
                popInlineStyle(InlineStyle.BOLD)
                session.cssCascade.closeCssInlineElement(tag)
            }
            "i", "em", "cite", "dfn" -> {
                popInlineStyle(InlineStyle.ITALIC)
                session.cssCascade.closeCssInlineElement(tag)
            }
            "u", "ins" -> {
                popInlineStyle(InlineStyle.UNDERLINE)
                session.cssCascade.closeCssInlineElement(tag)
            }
            "s", "del", "strike" -> {
                popInlineStyle(InlineStyle.STRIKETHROUGH)
                session.cssCascade.closeCssInlineElement(tag)
            }
            "sup" -> {
                popInlineStyle(InlineStyle.SUPERSCRIPT)
                val idx = session.openInlineAnchorStack.indexOfLast { it.first == tag }
                if (idx >= 0) {
                    session.openInlineAnchorStack.removeAt(idx)
                }
                session.cssCascade.closeCssInlineElement(tag)
            }
            "sub" -> {
                popInlineStyle(InlineStyle.SUBSCRIPT)
                session.cssCascade.closeCssInlineElement(tag)
            }
            "small" -> {
                popInlineStyle(InlineStyle.FONT_SIZE)
                session.cssCascade.closeCssInlineElement(tag)
            }
            "code", "kbd", "samp", "tt" -> {
                popInlineStyle(InlineStyle.CODE)
                session.cssCascade.closeCssInlineElement(tag)
            }
            "span", "abbr", "q", "mark", "font" -> {
                if (tag == "span") {
                    val idx = session.openInlineAnchorStack.indexOfLast { it.first == tag }
                    if (idx >= 0) {
                        session.openInlineAnchorStack.removeAt(idx)
                    }
                }
                session.cssCascade.closeCssInlineElement(tag)
            }
        }
    }
}
