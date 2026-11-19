package com.epod.reader.engine

data class ResolvedImageAsset(
    val resolvedSrc: String? = null,
    val localPath: String? = null,
    val intrinsicWidth: Int = 0,
    val intrinsicHeight: Int = 0,
    val isAnimated: Boolean = false,
)

data class HtmlParseResult(
    val blocks: List<DocBlock>,
    val anchors: Map<String, AnchorPosition>,
    val headingsToc: List<TocEntry>,
)

object HtmlBlockParser {

    fun parseDocument(
        docId: String,
        title: String,
        author: String?,
        html: String,
        imageResolver: ((String) -> ResolvedImageAsset?)? = null,
    ): ParsedDocument {
        val result = parseBlocks(html, imageResolver)
        return ParsedDocument.create(
            docId = docId,
            title = title,
            author = author,
            blocks = result.blocks,
            toc = result.headingsToc,
        )
    }

    fun parseBlocks(
        html: String,
        imageResolver: ((String) -> ResolvedImageAsset?)? = null,
    ): HtmlParseResult {
        if (html.isBlank()) {
            return HtmlParseResult(emptyList(), emptyMap(), emptyList())
        }

        val blocks = ArrayList<DocBlock>()
        val rawAnchors = LinkedHashMap<String, AnchorPosition>()
        val headingsToc = ArrayList<TocEntry>()

        val activeText = StringBuilder()
        val openInlineStack = ArrayList<OpenInlineSpan>()
        val closedSpans = ArrayList<InlineStyleSpan>()

        var activeBlockKind: ActiveBlockKind = ActiveBlockKind.PARAGRAPH
        var activeHeadingLevel = 1
        var blockquoteDepth = 0
        var preDepth = 0
        val preBuffer = StringBuilder()
        var ignoredTagStack = ArrayList<String>()

        val listStack = ArrayList<ListContext>()
        var figureDepth = 0
        var figcaptionDepth = 0
        val captionTagStack = ArrayList<Pair<String, Boolean>>()

        var inTable = false
        var inTableCell = false
        var currentCellIsHeader = false
        val currentRowCells = ArrayList<RichText>()

        fun currentCharOffsetForAnchor(): Int {
            return if (preDepth > 0) preBuffer.length else activeText.length
        }

        fun recordAnchor(idValue: String?) {
            val clean = idValue?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (!rawAnchors.containsKey(clean)) {
                rawAnchors[clean] = AnchorPosition(
                    blockIndex = blocks.size,
                    charOffset = currentCharOffsetForAnchor(),
                )
            }
        }

        fun buildNormalizedRichText(): RichText? {
            if (activeText.isEmpty()) {
                openInlineStack.clear()
                closedSpans.clear()
                return null
            }
            val rawLen = activeText.length
            val allSpans = ArrayList<InlineStyleSpan>(closedSpans.size + openInlineStack.size)
            allSpans.addAll(closedSpans)
            for (open in openInlineStack) {
                if (rawLen > open.start) {
                    allSpans.add(InlineStyleSpan(open.start, rawLen, open.style))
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
                closedSpans.clear()
                for (i in openInlineStack.indices) {
                    openInlineStack[i] = openInlineStack[i].copy(start = 0)
                }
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

            val remappedSpans = ArrayList<InlineStyleSpan>(allSpans.size)
            for (span in allSpans) {
                val ns = indexMap[span.start.coerceIn(0, rawLen)]
                val ne = indexMap[span.end.coerceIn(0, rawLen)]
                if (ne > ns) {
                    remappedSpans.add(InlineStyleSpan(ns, ne, span.style))
                }
            }

            activeText.setLength(0)
            closedSpans.clear()
            for (i in openInlineStack.indices) {
                openInlineStack[i] = openInlineStack[i].copy(start = 0)
            }

            if (finalLen == 0) return null
            return RichText(cleaned.toString(), mergeAdjacentSpans(remappedSpans))
        }

        fun flushActiveBlock() {
            if (inTableCell) return
            if (preDepth > 0) return
            val rich = buildNormalizedRichText() ?: return

            val isCaption = figcaptionDepth > 0 ||
                captionTagStack.any { it.second } ||
                (
                    figureDepth > 0 &&
                        blockquoteDepth == 0 &&
                        captionTagStack.any { it.first == "p" } &&
                        blocks.lastOrNull() is DocBlock.ImageBlock
                    )

            when {
                activeBlockKind == ActiveBlockKind.HEADING -> {
                    val level = activeHeadingLevel.coerceIn(1, 6)
                    val blockIdx = blocks.size
                    blocks.add(DocBlock.Heading(level = level, text = rich))
                    if (level <= 3) {
                        headingsToc.add(
                            TocEntry(
                                title = rich.plainText.replace('\n', ' ').trim(),
                                blockIndex = blockIdx,
                                charOffset = 0,
                                depth = (level - 1).coerceAtLeast(0),
                            ),
                        )
                    }
                }
                activeBlockKind == ActiveBlockKind.LIST_ITEM || listStack.isNotEmpty() -> {
                    val ctx = listStack.lastOrNull()
                    val prefix = if (ctx != null && !ctx.prefixConsumed) {
                        ctx.prefixConsumed = true
                        ctx.currentPrefix
                    } else {
                        "•"
                    }
                    val depth = (listStack.size - 1).coerceAtLeast(0)
                    blocks.add(DocBlock.ListItem(prefix = prefix, text = rich, depth = depth))
                }
                isCaption -> {
                    val italicSpans = buildList {
                        add(InlineStyleSpan(0, rich.length, InlineStyle.ITALIC))
                        addAll(rich.spans)
                    }
                    blocks.add(
                        DocBlock.Paragraph(
                            text = RichText(rich.plainText, mergeAdjacentSpans(italicSpans)),
                            isCaption = true,
                        ),
                    )
                }
                blockquoteDepth > 0 -> {
                    blocks.add(DocBlock.Blockquote(rich))
                }
                else -> {
                    blocks.add(DocBlock.Paragraph(rich))
                }
            }
            if (activeBlockKind == ActiveBlockKind.HEADING) {
                activeBlockKind = ActiveBlockKind.PARAGRAPH
            }
        }

        fun flushPreBlock() {
            var code = preBuffer.toString().replace("\r\n", "\n").replace('\r', '\n')
            preBuffer.setLength(0)
            if (code.startsWith("\n")) code = code.substring(1)
            if (code.endsWith("\n")) code = code.substring(0, code.length - 1)
            if (code.isNotBlank()) {
                blocks.add(DocBlock.CodeBlock(code))
            }
        }

        fun flushTableCell() {
            inTableCell = false
            val cellRich = buildNormalizedRichText() ?: return
            if (currentCellIsHeader) {
                val bolded = buildList {
                    add(InlineStyleSpan(0, cellRich.length, InlineStyle.BOLD))
                    addAll(cellRich.spans)
                }
                currentRowCells.add(RichText(cellRich.plainText, mergeAdjacentSpans(bolded)))
            } else {
                currentRowCells.add(cellRich)
            }
            currentCellIsHeader = false
        }

        fun flushTableRow() {
            if (inTableCell) flushTableCell()
            if (currentRowCells.isEmpty()) return
            val sb = StringBuilder()
            val spans = ArrayList<InlineStyleSpan>()
            for ((idx, cell) in currentRowCells.withIndex()) {
                if (idx > 0) sb.append(" | ")
                val offset = sb.length
                sb.append(cell.plainText.replace('\n', ' '))
                for (sp in cell.spans) {
                    spans.add(InlineStyleSpan(offset + sp.start, offset + sp.end, sp.style))
                }
            }
            currentRowCells.clear()
            if (sb.isNotBlank()) {
                blocks.add(DocBlock.Paragraph(RichText(sb.toString(), mergeAdjacentSpans(spans))))
            }
        }

        fun pushInlineStyle(style: InlineStyle) {
            val pos = activeText.length
            openInlineStack.add(OpenInlineSpan(style = style, start = pos))
        }

        fun popInlineStyle(style: InlineStyle) {
            val idx = openInlineStack.indexOfLast { it.style == style }
            if (idx >= 0) {
                val opened = openInlineStack.removeAt(idx)
                val endPos = activeText.length
                if (endPos > opened.start) {
                    closedSpans.add(InlineStyleSpan(opened.start, endPos, opened.style))
                }
            }
        }

        fun appendDecodedText(decoded: String) {
            if (decoded.isEmpty()) return
            if (preDepth > 0) {
                preBuffer.append(decoded)
                return
            }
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

        MarkupTokenizer.tokenize(
            input = html,
            rawTextTags = MarkupTokenizer.HTML_RAW_TEXT_TAGS,
            voidTags = MarkupTokenizer.HTML_VOID_TAGS,
            allowDotInTagName = false,
            decodeEntities = false,
            emitStrayLtAsText = true,
        ) { token ->
            when (token) {
                is MarkupToken.Text -> {
                    if (ignoredTagStack.isEmpty()) {
                        appendDecodedText(HtmlEntities.decode(token.text))
                    }
                }
                is MarkupToken.CData -> {
                    if (ignoredTagStack.isEmpty()) {
                        appendDecodedText(token.content)
                    }
                }
                is MarkupToken.Tag -> {
                    val tag = token.localName
                    if (ignoredTagStack.isNotEmpty()) {
                        if (token.isClosing) {
                            val matchIdx = ignoredTagStack.lastIndexOf(tag)
                            if (matchIdx >= 0) {
                                while (ignoredTagStack.size > matchIdx) {
                                    ignoredTagStack.removeAt(ignoredTagStack.lastIndex)
                                }
                            }
                        } else if (!token.isSelfClosing && tag in IGNORED_SUBTREE_TAGS) {
                            ignoredTagStack.add(tag)
                        }
                        return@tokenize
                    }

                    if (!token.isClosing) {
                        if (tag in IGNORED_SUBTREE_TAGS) {
                            flushActiveBlock()
                            if (!token.isSelfClosing) {
                                ignoredTagStack.add(tag)
                            }
                            return@tokenize
                        }

                        // Record anchor id/name on opening/self-closing element
                        val idAttr = token.attrs["id"] ?: token.attrs["name"]
                        if (idAttr != null && tag in BLOCK_LEVEL_TAGS && preDepth == 0 && !inTableCell) {
                            flushActiveBlock()
                        }
                        recordAnchor(idAttr)

                        when (tag) {
                            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                                flushActiveBlock()
                                activeBlockKind = ActiveBlockKind.HEADING
                                activeHeadingLevel = tag[1].digitToIntOrNull() ?: 2
                            }
                            "p", "div", "section", "article", "main", "header", "address", "dd", "dt" -> {
                                if (!inTableCell && preDepth == 0) {
                                    flushActiveBlock()
                                    if (listStack.isEmpty()) {
                                        activeBlockKind = ActiveBlockKind.PARAGRAPH
                                    }
                                    if ((tag == "p" || tag == "div") && !token.isSelfClosing) {
                                        if (tag == "p" && captionTagStack.lastOrNull()?.first == "p") {
                                            captionTagStack.removeAt(captionTagStack.lastIndex)
                                        }
                                        captionTagStack.add(tag to hasCaptionClassToken(token.attrs["class"]))
                                    }
                                }
                            }
                            "blockquote" -> {
                                flushActiveBlock()
                                blockquoteDepth++
                            }
                            "ul" -> {
                                flushActiveBlock()
                                listStack.add(ListContext(ordered = false))
                            }
                            "ol" -> {
                                flushActiveBlock()
                                val startNum = token.attrs["start"]?.toIntOrNull() ?: 1
                                listStack.add(ListContext(ordered = true, nextIndex = startNum - 1))
                            }
                            "li" -> {
                                flushActiveBlock()
                                val top = listStack.lastOrNull()
                                if (top != null) {
                                    top.advanceItem()
                                } else {
                                    listStack.add(ListContext(ordered = false).also { it.advanceItem() })
                                }
                                activeBlockKind = ActiveBlockKind.LIST_ITEM
                            }
                            "pre" -> {
                                flushActiveBlock()
                                preDepth++
                            }
                            "hr" -> {
                                flushActiveBlock()
                                blocks.add(DocBlock.HorizontalRule)
                            }
                            "br" -> {
                                if (preDepth > 0) {
                                    preBuffer.append('\n')
                                } else if (activeText.isNotEmpty() && activeText[activeText.length - 1] != '\n') {
                                    if (activeText[activeText.length - 1] == ' ') {
                                        activeText.setCharAt(activeText.length - 1, '\n')
                                    } else {
                                        activeText.append('\n')
                                    }
                                }
                            }
                            "figure" -> {
                                flushActiveBlock()
                                if (!token.isSelfClosing) {
                                    figureDepth++
                                }
                            }
                            "figcaption" -> {
                                flushActiveBlock()
                                if (!token.isSelfClosing) {
                                    figcaptionDepth++
                                }
                            }
                            "img", "image" -> {
                                val decodedSrc = extractBestImageUrl(token.attrs)
                                if (decodedSrc != null) {
                                    if (!inTableCell && preDepth == 0) {
                                        flushActiveBlock()
                                    }
                                    val resolved = imageResolver?.invoke(decodedSrc)
                                    val finalSrc = resolved?.resolvedSrc ?: decodedSrc
                                    val attrW = token.attrs["width"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                    val attrH = token.attrs["height"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                    val altText = token.attrs["alt"]?.let(HtmlEntities::decode)?.trim()?.takeIf { it.isNotEmpty() }
                                    val isAnimated = if (resolved?.localPath != null) {
                                        resolved.isAnimated
                                    } else {
                                        (resolved?.isAnimated == true) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(decodedSrc)
                                    }
                                    blocks.add(
                                        DocBlock.ImageBlock(
                                            src = finalSrc,
                                            alt = altText,
                                            localPath = resolved?.localPath,
                                            intrinsicWidth = if ((resolved?.intrinsicWidth ?: 0) > 0) resolved!!.intrinsicWidth else attrW,
                                            intrinsicHeight = if ((resolved?.intrinsicHeight ?: 0) > 0) resolved!!.intrinsicHeight else attrH,
                                            isAnimated = isAnimated,
                                        ),
                                    )
                                }
                            }
                            "video" -> {
                                val posterSrc = decodeUsableAttr(token.attrs["poster"])
                                if (posterSrc != null) {
                                    if (!inTableCell && preDepth == 0) {
                                        flushActiveBlock()
                                    }
                                    val resolved = imageResolver?.invoke(posterSrc)
                                    val finalSrc = resolved?.resolvedSrc ?: posterSrc
                                    val attrW = token.attrs["width"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                    val attrH = token.attrs["height"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                    val altText = (token.attrs["title"] ?: token.attrs["aria-label"])
                                        ?.let(HtmlEntities::decode)
                                        ?.trim()
                                        ?.takeIf { it.isNotEmpty() }
                                    val isAnimated = if (resolved?.localPath != null) {
                                        resolved.isAnimated
                                    } else {
                                        (resolved?.isAnimated == true) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(posterSrc)
                                    }
                                    blocks.add(
                                        DocBlock.ImageBlock(
                                            src = finalSrc,
                                            alt = altText,
                                            localPath = resolved?.localPath,
                                            intrinsicWidth = if ((resolved?.intrinsicWidth ?: 0) > 0) resolved!!.intrinsicWidth else attrW,
                                            intrinsicHeight = if ((resolved?.intrinsicHeight ?: 0) > 0) resolved!!.intrinsicHeight else attrH,
                                            isAnimated = isAnimated,
                                        ),
                                    )
                                }
                            }
                            "table" -> {
                                flushActiveBlock()
                                inTable = true
                            }
                            "tr" -> {
                                if (inTable) {
                                    flushTableRow()
                                }
                            }
                            "th", "td" -> {
                                if (inTable) {
                                    if (inTableCell) flushTableCell()
                                    inTableCell = true
                                    currentCellIsHeader = (tag == "th")
                                }
                            }
                            "b", "strong" -> if (preDepth == 0) pushInlineStyle(InlineStyle.BOLD)
                            "i", "em", "cite", "dfn" -> if (preDepth == 0) pushInlineStyle(InlineStyle.ITALIC)
                            "u", "ins" -> if (preDepth == 0) pushInlineStyle(InlineStyle.UNDERLINE)
                            "code", "kbd", "samp", "tt" -> if (preDepth == 0) pushInlineStyle(InlineStyle.CODE)
                        }
                    } else {
                        // Closing tag
                        when (tag) {
                            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                                flushActiveBlock()
                                activeBlockKind = ActiveBlockKind.PARAGRAPH
                            }
                            "p", "div", "section", "article", "main", "header", "address", "dd", "dt" -> {
                                if (!inTableCell && preDepth == 0) {
                                    flushActiveBlock()
                                    if (tag == "p" || tag == "div") {
                                        val matchIdx = captionTagStack.indexOfLast { it.first == tag }
                                        if (matchIdx >= 0) {
                                            while (captionTagStack.size > matchIdx) {
                                                captionTagStack.removeAt(captionTagStack.lastIndex)
                                            }
                                        }
                                    }
                                }
                            }
                            "figure" -> {
                                if (!inTableCell && preDepth == 0) {
                                    flushActiveBlock()
                                }
                                figureDepth = (figureDepth - 1).coerceAtLeast(0)
                            }
                            "figcaption" -> {
                                flushActiveBlock()
                                figcaptionDepth = (figcaptionDepth - 1).coerceAtLeast(0)
                            }
                            "video" -> {
                                if (!inTableCell && preDepth == 0) {
                                    flushActiveBlock()
                                }
                            }
                            "blockquote" -> {
                                flushActiveBlock()
                                blockquoteDepth = (blockquoteDepth - 1).coerceAtLeast(0)
                            }
                            "ul", "ol" -> {
                                flushActiveBlock()
                                if (listStack.isNotEmpty()) {
                                    listStack.removeAt(listStack.lastIndex)
                                }
                                activeBlockKind = if (listStack.isNotEmpty()) {
                                    ActiveBlockKind.LIST_ITEM
                                } else {
                                    ActiveBlockKind.PARAGRAPH
                                }
                            }
                            "li" -> {
                                flushActiveBlock()
                                activeBlockKind = if (listStack.isNotEmpty()) {
                                    ActiveBlockKind.LIST_ITEM
                                } else {
                                    ActiveBlockKind.PARAGRAPH
                                }
                            }
                            "pre" -> {
                                preDepth = (preDepth - 1).coerceAtLeast(0)
                                if (preDepth == 0) {
                                    flushPreBlock()
                                }
                            }
                            "th", "td" -> {
                                if (inTableCell) flushTableCell()
                            }
                            "tr" -> {
                                if (inTable) flushTableRow()
                            }
                            "table" -> {
                                flushTableRow()
                                inTable = false
                            }
                            "b", "strong" -> if (preDepth == 0) popInlineStyle(InlineStyle.BOLD)
                            "i", "em", "cite", "dfn" -> if (preDepth == 0) popInlineStyle(InlineStyle.ITALIC)
                            "u", "ins" -> if (preDepth == 0) popInlineStyle(InlineStyle.UNDERLINE)
                            "code", "kbd", "samp", "tt" -> if (preDepth == 0) popInlineStyle(InlineStyle.CODE)
                        }
                    }
                }
            }
        }

        if (inTableCell || currentRowCells.isNotEmpty()) {
            flushTableRow()
        }
        if (preDepth > 0) {
            preDepth = 0
            flushPreBlock()
        }
        flushActiveBlock()

        val maxBlockIdx = (blocks.size - 1).coerceAtLeast(0)
        val clampedAnchors = LinkedHashMap<String, AnchorPosition>(rawAnchors.size)
        for ((key, pos) in rawAnchors) {
            val bIdx = pos.blockIndex.coerceIn(0, maxBlockIdx)
            val maxOffset = if (blocks.isNotEmpty()) (blocks[bIdx].charLength() - 1).coerceAtLeast(0) else 0
            clampedAnchors[key] = AnchorPosition(
                blockIndex = bIdx,
                charOffset = pos.charOffset.coerceIn(0, maxOffset),
            )
        }

        return HtmlParseResult(
            blocks = blocks,
            anchors = clampedAnchors,
            headingsToc = headingsToc,
        )
    }

    private fun mergeAdjacentSpans(spans: List<InlineStyleSpan>): List<InlineStyleSpan> {
        if (spans.size <= 1) return spans
        val sorted = spans.sortedWith(compareBy<InlineStyleSpan> { it.style.ordinal }.thenBy { it.start }.thenBy { it.end })
        val merged = ArrayList<InlineStyleSpan>(sorted.size)
        for (sp in sorted) {
            if (sp.end <= sp.start) continue
            val last = merged.lastOrNull()
            if (last != null && last.style == sp.style && sp.start <= last.end) {
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, sp.end))
            } else {
                merged.add(sp)
            }
        }
        return merged.sortedWith(compareBy<InlineStyleSpan> { it.start }.thenBy { it.end })
    }

    private fun extractBestImageUrl(attrs: Map<String, String>): String? {
        decodeUsableAttr(attrs["src"])?.let { return it }
        decodeUsableAttr(attrs["data-src"])?.let { return it }
        decodeUsableAttr(attrs["data-lazy-src"])?.let { return it }
        decodeUsableAttr(attrs["data-original"])?.let { return it }
        selectBestSrcsetUrl(attrs["srcset"])?.let { return it }
        selectBestSrcsetUrl(attrs["data-srcset"])?.let { return it }
        decodeUsableAttr(attrs["href"])?.let { return it }
        decodeUsableAttr(attrs["xlink:href"])?.let { return it }
        return null
    }

    private fun decodeUsableAttr(rawValue: String?): String? {
        if (rawValue.isNullOrBlank()) return null
        val decoded = HtmlEntities.decode(rawValue).trim()
        return decoded.takeIf(::isUsableImageCandidate)
    }

    private fun isUsableImageCandidate(url: String): Boolean {
        if (url.isBlank()) return false
        if (url.equals("about:blank", ignoreCase = true)) return false
        for (spacerPrefix in SPACER_DATA_URI_PREFIXES) {
            if (url.startsWith(spacerPrefix, ignoreCase = false) ||
                url.startsWith(spacerPrefix, ignoreCase = true) && spacerPrefix.endsWith(",")
            ) {
                return false
            }
        }
        return true
    }

    private fun selectBestSrcsetUrl(rawSrcset: String?): String? {
        if (rawSrcset.isNullOrBlank()) return null
        val decoded = HtmlEntities.decode(rawSrcset)
        val len = decoded.length
        var i = 0
        var bestWidthUrl: String? = null
        var bestWidth = -1
        var bestDensityUrl: String? = null
        var bestDensity = -1f
        var lastFallbackUrl: String? = null

        while (i < len) {
            while (i < len && (decoded[i].isWhitespace() || decoded[i] == ',')) {
                i++
            }
            if (i >= len) break

            val urlStart = i
            while (i < len && !decoded[i].isWhitespace()) {
                i++
            }
            var rawUrl = decoded.substring(urlStart, i)
            var endedAtTrailingComma = false
            while (rawUrl.endsWith(",")) {
                rawUrl = rawUrl.substring(0, rawUrl.length - 1)
                endedAtTrailingComma = true
            }

            var widthDesc = -1
            var densityDesc = -1f
            if (!endedAtTrailingComma) {
                while (i < len && decoded[i].isWhitespace()) {
                    i++
                }
                val descStart = i
                var parenDepth = 0
                while (i < len) {
                    val ch = decoded[i]
                    if (ch == '(') {
                        parenDepth++
                    } else if (ch == ')' && parenDepth > 0) {
                        parenDepth--
                    } else if (ch == ',' && parenDepth == 0) {
                        i++
                        break
                    }
                    i++
                }
                val descRaw = decoded.substring(descStart, i).trimEnd(',').trim()
                if (descRaw.isNotEmpty()) {
                    for (tok in descRaw.split(' ', '\t', '\r', '\n')) {
                        val cleanTok = tok.trim().lowercase()
                        if (cleanTok.endsWith("w") && cleanTok.length > 1) {
                            val w = cleanTok.substring(0, cleanTok.length - 1).toIntOrNull()
                            if (w != null && w > 0) widthDesc = w
                        } else if (cleanTok.endsWith("x") && cleanTok.length > 1) {
                            val d = cleanTok.substring(0, cleanTok.length - 1).toFloatOrNull()
                            if (d != null && d.isFinite() && d > 0f) densityDesc = d
                        }
                    }
                }
            }

            val candidate = rawUrl.trim()
            if (isUsableImageCandidate(candidate)) {
                lastFallbackUrl = candidate
                if (widthDesc > 0 && widthDesc >= bestWidth) {
                    bestWidth = widthDesc
                    bestWidthUrl = candidate
                } else if (densityDesc > 0f && densityDesc >= bestDensity) {
                    bestDensity = densityDesc
                    bestDensityUrl = candidate
                }
            }
        }

        return bestWidthUrl ?: bestDensityUrl ?: lastFallbackUrl
    }

    private fun hasCaptionClassToken(classAttr: String?): Boolean {
        if (classAttr.isNullOrBlank()) return false
        var start = -1
        for (i in 0..classAttr.length) {
            val isSep = (i == classAttr.length) || classAttr[i].isWhitespace()
            if (isSep) {
                if (start >= 0) {
                    val token = classAttr.substring(start, i).lowercase()
                    if (token in CAPTION_CLASS_TOKENS) return true
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
        }
        return false
    }

    private fun Char.isTrimWhitespace(): Boolean =
        this == ' ' || this == '\t' || this == '\r' || this == '\n' || this == '\u000C'

    private enum class ActiveBlockKind {
        PARAGRAPH,
        HEADING,
        LIST_ITEM,
    }

    private data class OpenInlineSpan(
        val style: InlineStyle,
        val start: Int,
    )

    private class ListContext(
        val ordered: Boolean,
        var nextIndex: Int = 0,
    ) {
        var currentPrefix: String = "•"
        var prefixConsumed: Boolean = false

        fun advanceItem() {
            nextIndex++
            currentPrefix = if (ordered) "$nextIndex." else "•"
            prefixConsumed = false
        }
    }

    private val IGNORED_SUBTREE_TAGS = setOf(
        "script", "style", "head", "svg", "noscript", "nav", "aside", "footer",
    )

    private val BLOCK_LEVEL_TAGS = setOf(
        "p", "div", "section", "article", "main", "header", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "ul", "ol", "li", "pre", "hr", "figure", "figcaption", "video", "table", "tr",
    )

    private val SPACER_DATA_URI_PREFIXES = listOf(
        "data:image/svg+xml;base64,PHN2ZyB3aWR0aD0iMSI",
        "data:image/gif;base64,R0lGODlhAQAB",
        "data:image/gif;base64,R0lGODdhAQAB",
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB",
    )

    private val CAPTION_CLASS_TOKENS = setOf(
        "image-caption",
        "wp-caption-text",
        "figcaption",
        "figure-caption",
        "caption-text",
        "photo-caption",
        "media-caption",
    )
}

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
