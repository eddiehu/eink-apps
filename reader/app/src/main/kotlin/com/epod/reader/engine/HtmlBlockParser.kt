package com.epod.reader.engine

import java.util.Locale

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

    internal const val MAX_OPEN_INLINE_STACK_DEPTH = 32
    internal const val MAX_SPANS_PER_BLOCK = 4_096

    fun parseDocument(
        docId: String,
        title: String,
        author: String?,
        html: String,
        baseUrl: String? = null,
        imageResolver: ((String) -> ResolvedImageAsset?)? = null,
    ): ParsedDocument {
        val result = parseBlocks(html, baseUrl = baseUrl, imageResolver = imageResolver)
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
        baseUrl: String? = null,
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
        val openLinkStack = ArrayList<OpenLinkSpan>()
        val closedLinks = ArrayList<InlineLinkSpan>()

        var activeBlockKind: ActiveBlockKind = ActiveBlockKind.PARAGRAPH
        var activeHeadingLevel = 1
        var blockquoteDepth = 0
        var nextQuoteGroupId = 0
        var currentQuoteGroupId = 0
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

        // Open <video>/<audio> awaiting a playable URL from a nested <source>; null when none pending
        var pendingMedia: PendingMedia? = null
        var mediaElementDepth = 0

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

        fun carryOverInlineAndLinkStacks() {
            if (openInlineStack.isNotEmpty()) {
                var seenMask = 0
                var writeIdx = 0
                for (readIdx in openInlineStack.indices) {
                    val style = openInlineStack[readIdx].style
                    val bit = 1 shl style.ordinal
                    if ((seenMask and bit) == 0) {
                        seenMask = seenMask or bit
                        openInlineStack[writeIdx++] = OpenInlineSpan(style = style, start = 0)
                    }
                }
                while (openInlineStack.size > writeIdx) {
                    openInlineStack.removeAt(openInlineStack.lastIndex)
                }
            }
            for (i in openLinkStack.indices) {
                openLinkStack[i] = openLinkStack[i].copy(start = 0)
            }
        }

        fun buildNormalizedRichText(): RichText? {
            if (activeText.isEmpty()) {
                openInlineStack.clear()
                closedSpans.clear()
                closedLinks.clear()
                for (i in openLinkStack.indices) {
                    openLinkStack[i] = openLinkStack[i].copy(start = 0)
                }
                return null
            }
            val rawLen = activeText.length
            val allSpans = ArrayList<InlineStyleSpan>(closedSpans.size + openInlineStack.size)
            allSpans.addAll(closedSpans)
            for (open in openInlineStack) {
                if (rawLen > open.start && allSpans.size < MAX_SPANS_PER_BLOCK) {
                    allSpans.add(InlineStyleSpan(open.start, rawLen, open.style))
                }
            }
            val allLinks = ArrayList<InlineLinkSpan>(closedLinks.size + openLinkStack.size)
            allLinks.addAll(closedLinks)
            for (open in openLinkStack) {
                val url = open.url
                if (url != null && rawLen > open.start && allLinks.size < MAX_SPANS_PER_BLOCK) {
                    allLinks.add(InlineLinkSpan(open.start, rawLen, url))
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
                closedLinks.clear()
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

            val remappedSpans = ArrayList<InlineStyleSpan>(allSpans.size)
            for (span in allSpans) {
                val ns = indexMap[span.start.coerceIn(0, rawLen)]
                val ne = indexMap[span.end.coerceIn(0, rawLen)]
                if (ne > ns) {
                    remappedSpans.add(InlineStyleSpan(ns, ne, span.style))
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

            activeText.setLength(0)
            closedSpans.clear()
            closedLinks.clear()
            carryOverInlineAndLinkStacks()

            if (finalLen == 0) return null
            return RichText(
                plainText = cleaned.toString(),
                spans = mergeAdjacentSpans(remappedSpans),
                links = mergeAdjacentLinks(remappedLinks),
            )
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
                            text = RichText(rich.plainText, mergeAdjacentSpans(italicSpans), rich.links),
                            isCaption = true,
                        ),
                    )
                }
                blockquoteDepth > 0 -> {
                    blocks.add(DocBlock.Blockquote(rich, quoteGroupId = currentQuoteGroupId))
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
                currentRowCells.add(RichText(cellRich.plainText, mergeAdjacentSpans(bolded), cellRich.links))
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
            val links = ArrayList<InlineLinkSpan>()
            for ((idx, cell) in currentRowCells.withIndex()) {
                if (idx > 0) sb.append(" | ")
                val offset = sb.length
                sb.append(cell.plainText.replace('\n', ' '))
                for (sp in cell.spans) {
                    spans.add(InlineStyleSpan(offset + sp.start, offset + sp.end, sp.style))
                }
                for (lk in cell.links) {
                    links.add(InlineLinkSpan(offset + lk.start, offset + lk.end, lk.url))
                }
            }
            currentRowCells.clear()
            if (sb.isNotBlank()) {
                blocks.add(
                    DocBlock.Paragraph(
                        RichText(sb.toString(), mergeAdjacentSpans(spans), mergeAdjacentLinks(links)),
                    ),
                )
            }
        }

        fun pushInlineStyle(style: InlineStyle) {
            if (openInlineStack.size >= MAX_OPEN_INLINE_STACK_DEPTH) return
            val pos = activeText.length
            openInlineStack.add(OpenInlineSpan(style = style, start = pos))
        }

        fun popInlineStyle(style: InlineStyle) {
            val idx = openInlineStack.indexOfLast { it.style == style }
            if (idx >= 0) {
                val opened = openInlineStack.removeAt(idx)
                val endPos = activeText.length
                if (endPos > opened.start && closedSpans.size < MAX_SPANS_PER_BLOCK) {
                    closedSpans.add(InlineStyleSpan(opened.start, endPos, opened.style))
                }
            }
        }

        fun addEmbedBlock(embed: DocBlock.EmbedBlock?) {
            if (embed == null) return
            if (!inTableCell && preDepth == 0) {
                flushActiveBlock()
            }
            val previous = blocks.lastOrNull()
            if (previous is DocBlock.EmbedBlock && previous.url == embed.url) {
                val upgradedTitle = previous.title ?: embed.title
                val hasNewThumb = previous.thumbnailLocalPath == null && embed.thumbnailLocalPath != null
                if (upgradedTitle != previous.title || hasNewThumb) {
                    blocks[blocks.lastIndex] = previous.copy(
                        title = upgradedTitle,
                        thumbnailLocalPath = if (hasNewThumb) embed.thumbnailLocalPath else previous.thumbnailLocalPath,
                        thumbnailWidth = if (hasNewThumb) embed.thumbnailWidth else previous.thumbnailWidth,
                        thumbnailHeight = if (hasNewThumb) embed.thumbnailHeight else previous.thumbnailHeight,
                    )
                }
                return
            }
            val thumb = embed.thumbnailSrc
            val resolvedEmbed = if (thumb != null && imageResolver != null) {
                val resolved = imageResolver.invoke(thumb)
                if (resolved?.localPath != null) {
                    embed.copy(
                        thumbnailLocalPath = resolved.localPath,
                        thumbnailWidth = resolved.intrinsicWidth,
                        thumbnailHeight = resolved.intrinsicHeight,
                    )
                } else {
                    embed
                }
            } else {
                embed
            }
            blocks.add(resolvedEmbed)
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
                    if (ignoredTagStack.isEmpty() && mediaElementDepth == 0) {
                        appendDecodedText(HtmlEntities.decode(token.text))
                    }
                }
                is MarkupToken.CData -> {
                    if (ignoredTagStack.isEmpty() && mediaElementDepth == 0) {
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
                        } else if (!token.isSelfClosing && (tag in IGNORED_SUBTREE_TAGS || tag == "iframe")) {
                            ignoredTagStack.add(tag)
                        }
                        return@tokenize
                    }
                    if (mediaElementDepth > 0) {
                        if (token.isClosing) {
                            if (tag == "video" || tag == "audio") {
                                mediaElementDepth = (mediaElementDepth - 1).coerceAtLeast(0)
                                if (mediaElementDepth == 0 || pendingMedia?.tag == tag) {
                                    pendingMedia = null
                                }
                            }
                        } else if (tag == "video" || tag == "audio") {
                            if (!token.isSelfClosing) {
                                mediaElementDepth++
                            }
                        } else if (tag == "source") {
                            val pending = pendingMedia
                            if (pending != null && !pending.emitted) {
                                val sourceEmbed = decodeEmbedAttr(token.attrs["src"])?.let {
                                    EmbedClassifier.classify(rawSrc = it, titleAttr = pending.title, tag = pending.tag)
                                }
                                if (sourceEmbed != null) {
                                    addEmbedBlock(sourceEmbed)
                                    pending.emitted = true
                                }
                            }
                        }
                        return@tokenize
                    }

                    if (!token.isClosing) {
                        if (tag == "iframe") {
                            val embedSrc = decodeEmbedAttr(token.attrs["src"])
                                ?: decodeEmbedAttr(token.attrs["data-src"])
                                ?: decodeEmbedAttr(token.attrs["data-lazy-src"])
                            if (embedSrc != null) {
                                addEmbedBlock(
                                    EmbedClassifier.classify(
                                        rawSrc = embedSrc,
                                        titleAttr = decodedTitleAttr(token.attrs),
                                        tag = tag,
                                        widthAttr = token.attrs["width"],
                                        heightAttr = token.attrs["height"],
                                    ),
                                )
                            }
                            // Fallback text inside <iframe>…</iframe> must never become stray paragraphs
                            if (!token.isSelfClosing) {
                                ignoredTagStack.add(tag)
                            }
                            return@tokenize
                        }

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
                                    if (tag == "div") {
                                        addEmbedBlock(classifySubstackWrapper(token.attrs))
                                    }
                                }
                            }
                            "blockquote" -> {
                                flushActiveBlock()
                                if (!token.isSelfClosing) {
                                    if (blockquoteDepth == 0) {
                                        nextQuoteGroupId++
                                        currentQuoteGroupId = nextQuoteGroupId
                                    }
                                    blockquoteDepth++
                                }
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
                                val attrW = token.attrs["width"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                val attrH = token.attrs["height"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                val altText = token.attrs["alt"]?.let(HtmlEntities::decode)?.trim()?.takeIf { it.isNotEmpty() }
                                val inTextRun = preDepth == 0 && activeText.isNotBlank()
                                val inlineGlyph = decodedSrc != null &&
                                    isInlineGlyphImage(token.attrs, decodedSrc, attrW, attrH, inTextRun)
                                val inlineAltText = altText?.takeIf { inlineGlyph && it.length <= MAX_INLINE_GLYPH_ALT_CHARS }
                                if (inlineAltText != null && preDepth == 0) {
                                    // Emoji/glyph images (™, ®, 🙂 …) flow with the text as their alt glyph.
                                    appendDecodedText(inlineAltText)
                                } else if (decodedSrc != null && !decodedSrc.startsWith("data:", ignoreCase = true)) {
                                    if (!inTableCell && preDepth == 0) {
                                        flushActiveBlock()
                                    }
                                    val resolved = imageResolver?.invoke(decodedSrc)
                                    val finalSrc = resolved?.resolvedSrc ?: decodedSrc
                                    val isAnimated = if (resolved?.localPath != null) {
                                        resolved.isAnimated
                                    } else {
                                        (resolved?.isAnimated == true) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(decodedSrc)
                                    }
                                    val activeLinkUrl = openLinkStack.lastOrNull { it.url != null }?.url
                                    blocks.add(
                                        DocBlock.ImageBlock(
                                            src = finalSrc,
                                            alt = altText,
                                            localPath = resolved?.localPath,
                                            intrinsicWidth = if ((resolved?.intrinsicWidth ?: 0) > 0) resolved!!.intrinsicWidth else attrW,
                                            intrinsicHeight = if ((resolved?.intrinsicHeight ?: 0) > 0) resolved!!.intrinsicHeight else attrH,
                                            isAnimated = isAnimated,
                                            isInlineGlyph = inlineGlyph,
                                            linkUrl = activeLinkUrl,
                                        ),
                                    )
                                }
                            }
                            "video" -> {
                                if (!inTableCell && preDepth == 0) {
                                    flushActiveBlock()
                                }
                                val posterSrc = decodeUsableAttr(token.attrs["poster"])
                                if (posterSrc != null && !posterSrc.startsWith("data:", ignoreCase = true)) {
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
                                val mediaTitle = decodedTitleAttr(token.attrs)
                                val directSrc = decodeEmbedAttr(token.attrs["src"])
                                val directEmbed = directSrc?.let {
                                    EmbedClassifier.classify(rawSrc = it, titleAttr = mediaTitle, tag = tag)
                                }
                                if (directEmbed != null) {
                                    addEmbedBlock(directEmbed)
                                }
                                if (token.isSelfClosing) {
                                    pendingMedia = null
                                } else {
                                    pendingMedia = PendingMedia(tag = tag, title = mediaTitle, emitted = directEmbed != null)
                                    mediaElementDepth++
                                }
                            }
                            "audio" -> {
                                if (!inTableCell && preDepth == 0) {
                                    flushActiveBlock()
                                }
                                val mediaTitle = decodedTitleAttr(token.attrs)
                                val directEmbed = decodeEmbedAttr(token.attrs["src"])?.let {
                                    EmbedClassifier.classify(rawSrc = it, titleAttr = mediaTitle, tag = tag)
                                }
                                if (directEmbed != null) {
                                    addEmbedBlock(directEmbed)
                                }
                                if (token.isSelfClosing) {
                                    pendingMedia = null
                                } else {
                                    pendingMedia = PendingMedia(tag = tag, title = mediaTitle, emitted = directEmbed != null)
                                    mediaElementDepth++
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
                            "a" -> {
                                if (preDepth == 0 && !token.isSelfClosing) {
                                    // HTML5 <a> adoption rule: auto-close any open <a> before pushing a new <a>
                                    while (openLinkStack.isNotEmpty()) {
                                        val prevOpen = openLinkStack.removeAt(openLinkStack.lastIndex)
                                        val endPos = activeText.length
                                        if (prevOpen.url != null &&
                                            endPos > prevOpen.start &&
                                            closedLinks.size < MAX_SPANS_PER_BLOCK
                                        ) {
                                            closedLinks.add(InlineLinkSpan(prevOpen.start, endPos, prevOpen.url))
                                        }
                                    }
                                    val decodedHref = token.attrs["href"]?.let(HtmlEntities::decode)
                                    val resolvedUrl = resolveExternalHttpUrl(decodedHref, baseUrl)
                                    openLinkStack.add(OpenLinkSpan(url = resolvedUrl, start = activeText.length))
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
                            "blockquote" -> {
                                flushActiveBlock()
                                blockquoteDepth = (blockquoteDepth - 1).coerceAtLeast(0)
                                if (blockquoteDepth == 0) {
                                    currentQuoteGroupId = 0
                                }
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
                            "a" -> {
                                if (preDepth == 0 && openLinkStack.isNotEmpty()) {
                                    val opened = openLinkStack.removeAt(openLinkStack.lastIndex)
                                    val endPos = activeText.length
                                    if (opened.url != null &&
                                        endPos > opened.start &&
                                        closedLinks.size < MAX_SPANS_PER_BLOCK
                                    ) {
                                        closedLinks.add(InlineLinkSpan(opened.start, endPos, opened.url))
                                    }
                                }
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

    private fun mergeAdjacentLinks(links: List<InlineLinkSpan>): List<InlineLinkSpan> {
        if (links.size <= 1) return links.filter { it.end > it.start }
        val sorted = links.sortedWith(compareBy<InlineLinkSpan> { it.start }.thenBy { it.end })
        val merged = ArrayList<InlineLinkSpan>(sorted.size)
        for (lk in sorted) {
            if (lk.end <= lk.start) continue
            val last = merged.lastOrNull()
            if (last != null && last.url == lk.url && lk.start <= last.end) {
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, lk.end))
            } else {
                merged.add(lk)
            }
        }
        return merged
    }

    /**
     * True when an `<img>` is an inline glyph (emoji, ™/® marks, smileys) rather than an in-flow
     * figure: emoji class tokens, known emoji CDNs, `height: 1em`-style sizing, or tiny (≤32px)
     * declared dimensions while inside a running text paragraph.
     */
    private fun isInlineGlyphImage(
        attrs: Map<String, String>,
        src: String,
        attrW: Int,
        attrH: Int,
        inTextRun: Boolean,
    ): Boolean {
        if (attrW > MAX_INLINE_GLYPH_DECLARED_PX || attrH > MAX_INLINE_GLYPH_DECLARED_PX) return false
        val classTokens = attrs["class"].orEmpty().lowercase(Locale.US).split(' ', '\t', '\n').filter { it.isNotEmpty() }
        if (classTokens.any { token -> INLINE_GLYPH_CLASS_MARKERS.any { token.contains(it) } }) return true
        val lowerSrc = src.lowercase(Locale.US)
        if (INLINE_GLYPH_SRC_MARKERS.any { lowerSrc.contains(it) }) return true
        val style = attrs["style"].orEmpty().lowercase(Locale.US).replace(" ", "")
        if (style.contains("height:1em") || style.contains("width:1em")) return true
        return inTextRun && attrW in 1..MAX_INLINE_GLYPH_PX && attrH in 1..MAX_INLINE_GLYPH_PX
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

    private fun decodeEmbedAttr(rawValue: String?): String? {
        if (rawValue.isNullOrBlank()) return null
        return HtmlEntities.decode(rawValue).trim().takeIf { it.isNotEmpty() }
    }

    private fun decodedTitleAttr(attrs: Map<String, String>): String? =
        (attrs["title"] ?: attrs["aria-label"])?.let(HtmlEntities::decode)

    /**
     * Substack wrappers: `<div class="youtube-wrap" data-attrs='{"videoId":"…"}'>` and
     * `<div class="tweet" data-attrs='{"url":"…"}'>`. Single-key regex lookup; null on any failure.
     */
    private fun classifySubstackWrapper(attrs: Map<String, String>): DocBlock.EmbedBlock? {
        val classAttr = attrs["class"] ?: return null
        val classes = classAttr.split(' ', '\t', '\n', '\r').filter { it.isNotEmpty() }
        val isYoutube = "youtube-wrap" in classes
        val isTweet = "tweet" in classes
        if (!isYoutube && !isTweet) return null
        val dataAttrs = attrs["data-attrs"]?.let(HtmlEntities::decode)?.takeIf { it.length <= 8_192 } ?: return null
        return runCatching {
            if (isYoutube) {
                val videoId = SUBSTACK_VIDEO_ID.find(dataAttrs)?.groupValues?.get(1) ?: return@runCatching null
                EmbedClassifier.classify("https://www.youtube.com/watch?v=$videoId", null, "iframe")
            } else {
                SUBSTACK_URL.findAll(dataAttrs).firstNotNullOfOrNull { match ->
                    val url = match.groupValues[1].replace("\\/", "/")
                    EmbedClassifier.classify(url, null, "iframe")?.takeIf { it.kind == EmbedKind.TWITTER }
                }
            }
        }.getOrNull()
    }

    private fun decodeUsableAttr(rawValue: String?): String? {
        if (rawValue.isNullOrBlank()) return null
        val start = rawValue.indexOfFirst { !it.isWhitespace() }
        if (start < 0) return null
        if (rawValue.regionMatches(start, "data:", 0, 5, ignoreCase = true)) return null
        val decoded = HtmlEntities.decode(rawValue).trim()
        return decoded.takeIf(::isUsableImageCandidate)
    }

    private fun isUsableImageCandidate(url: String): Boolean {
        if (url.isBlank()) return false
        if (url.equals("about:blank", ignoreCase = true)) return false
        if (url.startsWith("data:", ignoreCase = true)) return false
        return true
    }

    private fun selectBestSrcsetUrl(rawSrcset: String?): String? {
        if (rawSrcset.isNullOrBlank()) return null
        val decoded = HtmlEntities.decode(rawSrcset)
        val len = decoded.length
        var i = 0
        var smallestAdequateWidthUrl: String? = null
        var smallestAdequateWidth = Int.MAX_VALUE
        var largestSubTargetWidthUrl: String? = null
        var largestSubTargetWidth = -1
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
                if (widthDesc >= TARGET_SRCSET_MIN_WIDTH_PX) {
                    if (widthDesc < smallestAdequateWidth) {
                        smallestAdequateWidth = widthDesc
                        smallestAdequateWidthUrl = candidate
                    }
                } else if (widthDesc > 0) {
                    if (widthDesc >= largestSubTargetWidth) {
                        largestSubTargetWidth = widthDesc
                        largestSubTargetWidthUrl = candidate
                    }
                } else if (densityDesc > 0f && densityDesc >= bestDensity) {
                    bestDensity = densityDesc
                    bestDensityUrl = candidate
                }
            }
        }

        return smallestAdequateWidthUrl
            ?: largestSubTargetWidthUrl
            ?: bestDensityUrl
            ?: lastFallbackUrl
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

    private data class OpenLinkSpan(
        val url: String?,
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

    private class PendingMedia(
        val tag: String,
        val title: String?,
        var emitted: Boolean,
    )

    private const val TARGET_SRCSET_MIN_WIDTH_PX = 720
    private const val MAX_INLINE_GLYPH_PX = 32
    private const val MAX_INLINE_GLYPH_DECLARED_PX = 96
    private const val MAX_INLINE_GLYPH_ALT_CHARS = 8
    private val INLINE_GLYPH_CLASS_MARKERS = listOf("emoji", "smiley", "emoticon")
    private val INLINE_GLYPH_SRC_MARKERS = listOf(
        "s.w.org/images/core/emoji",
        "twemoji",
        "/emoji/",
        "emojicdn",
        "notoemoji",
        "twimg.com/emoji",
    )
    private val SUBSTACK_VIDEO_ID = Regex("\"videoId\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")
    private val SUBSTACK_URL = Regex("\"url\"\\s*:\\s*\"([^\"]{1,2048})\"")

    private val IGNORED_SUBTREE_TAGS = setOf(
        "script", "style", "head", "svg", "noscript", "nav", "aside", "footer",
    )

    private val BLOCK_LEVEL_TAGS = setOf(
        "p", "div", "section", "article", "main", "header", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "ul", "ol", "li", "pre", "hr", "figure", "figcaption", "video", "audio", "iframe", "table", "tr",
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
