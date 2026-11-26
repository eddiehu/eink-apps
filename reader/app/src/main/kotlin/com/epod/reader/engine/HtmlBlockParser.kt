package com.epod.reader.engine

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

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

        // Active offline social <blockquote>, Substack <div class="tweet">, WP embed wrapper, and YT placeholder div
        var socialCapture: SocialEmbedCapture? = null
        var substackTweetCapture: SubstackTweetCapture? = null
        var wpEmbedWrapper: WpEmbedWrapper? = null
        var ignoredWrapperDivDepth = 0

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

        fun resolveEmbedThumb(src: String?): ResolvedImageAsset? =
            if (src != null && imageResolver != null) imageResolver.invoke(src) else null

        fun emitSocialThumbnailFallback(thumb: String?) {
            if (thumb == null) return
            val resolved = resolveEmbedThumb(thumb)
            val finalSrc = resolved?.resolvedSrc ?: thumb
            blocks.add(
                DocBlock.ImageBlock(
                    src = finalSrc,
                    localPath = resolved?.localPath,
                    intrinsicWidth = resolved?.intrinsicWidth ?: 0,
                    intrinsicHeight = resolved?.intrinsicHeight ?: 0,
                    isAnimated = resolved?.isAnimated == true || GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc),
                ),
            )
        }

        fun emitFallbackSocialBlockquote(capture: SocialEmbedCapture) {
            if (capture.paragraphs.isEmpty() && capture.thumbnailSrc == null) return
            nextQuoteGroupId++
            val groupId = nextQuoteGroupId
            for (p in capture.paragraphs) {
                blocks.add(DocBlock.Blockquote(p, quoteGroupId = groupId))
            }
            emitSocialThumbnailFallback(capture.thumbnailSrc)
        }

        fun abortSocialCaptureToBlockquote() {
            val capture = socialCapture ?: return
            socialCapture = null
            if (blockquoteDepth == 0) {
                nextQuoteGroupId++
                currentQuoteGroupId = nextQuoteGroupId
            }
            blockquoteDepth += capture.depth
            for (p in capture.paragraphs) {
                blocks.add(DocBlock.Blockquote(p, quoteGroupId = currentQuoteGroupId))
            }
            emitSocialThumbnailFallback(capture.thumbnailSrc)
        }

        fun flushActiveBlock() {
            if (inTableCell) return
            if (preDepth > 0) return
            val rich = buildNormalizedRichText() ?: return

            val activeSocial = socialCapture
            if (activeSocial != null) {
                activeSocial.paragraphs.add(rich)
                if (activeBlockKind == ActiveBlockKind.HEADING) {
                    activeBlockKind = ActiveBlockKind.PARAGRAPH
                }
                if ((activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK &&
                        !activeSocial.hasAnyPermalinkCandidate()) ||
                    activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_HARD
                ) {
                    abortSocialCaptureToBlockquote()
                }
                return
            }

            val activeSubstackTweet = substackTweetCapture
            if (activeSubstackTweet != null) {
                if (activeSubstackTweet.items.size < MAX_SOCIAL_PARAGRAPHS_HARD) {
                    activeSubstackTweet.items.add(
                        CapturedTweetItem(
                            text = rich,
                            isParagraphTag = activeSubstackTweet.inParagraphTag,
                        ),
                    )
                }
                if (activeBlockKind == ActiveBlockKind.HEADING) {
                    activeBlockKind = ActiveBlockKind.PARAGRAPH
                }
                return
            }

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
                val activeSocial = socialCapture
                if (activeSocial != null) {
                    activeSocial.paragraphs.add(
                        RichText(
                            plainText = code,
                            spans = listOf(InlineStyleSpan(0, code.length, InlineStyle.CODE)),
                        ),
                    )
                    if ((activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK &&
                            !activeSocial.hasAnyPermalinkCandidate()) ||
                        activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_HARD
                    ) {
                        abortSocialCaptureToBlockquote()
                    }
                    return
                }
                val activeSubstackTweet = substackTweetCapture
                if (activeSubstackTweet != null) {
                    if (activeSubstackTweet.items.size < MAX_SOCIAL_PARAGRAPHS_HARD) {
                        activeSubstackTweet.items.add(
                            CapturedTweetItem(
                                text = RichText(
                                    plainText = code,
                                    spans = listOf(InlineStyleSpan(0, code.length, InlineStyle.CODE)),
                                ),
                                isParagraphTag = false,
                            ),
                        )
                    }
                    return
                }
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
                val richRow = RichText(sb.toString(), mergeAdjacentSpans(spans), mergeAdjacentLinks(links))
                val activeSocial = socialCapture
                if (activeSocial != null) {
                    activeSocial.paragraphs.add(richRow)
                    return
                }
                val activeSubstackTweet = substackTweetCapture
                if (activeSubstackTweet != null) {
                    if (activeSubstackTweet.items.size < MAX_SOCIAL_PARAGRAPHS_HARD) {
                        activeSubstackTweet.items.add(CapturedTweetItem(richRow, isParagraphTag = false))
                    }
                    return
                }
                blocks.add(DocBlock.Paragraph(richRow))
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
            if (!inTableCell && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                flushActiveBlock()
            }
            val previous = blocks.lastOrNull()
            if (previous is DocBlock.EmbedBlock && previous.url == embed.url) {
                val upgradedTitle = previous.title ?: embed.title
                val upgradedAuthor = previous.authorLabel ?: embed.authorLabel
                val upgradedBody = previous.quoteBody ?: embed.quoteBody
                val upgradedFooter = previous.footerMeta ?: embed.footerMeta
                val upgradedThumbSrc = previous.thumbnailSrc ?: embed.thumbnailSrc
                var upgradedThumbLocalPath = previous.thumbnailLocalPath
                var upgradedThumbW = previous.thumbnailWidth
                var upgradedThumbH = previous.thumbnailHeight
                if (upgradedThumbLocalPath == null) {
                    if (embed.thumbnailLocalPath != null) {
                        upgradedThumbLocalPath = embed.thumbnailLocalPath
                        upgradedThumbW = embed.thumbnailWidth
                        upgradedThumbH = embed.thumbnailHeight
                    } else if (previous.thumbnailSrc == null && embed.thumbnailSrc != null) {
                        val resolved = resolveEmbedThumb(embed.thumbnailSrc)
                        if (resolved?.localPath != null) {
                            upgradedThumbLocalPath = resolved.localPath
                            upgradedThumbW = resolved.intrinsicWidth
                            upgradedThumbH = resolved.intrinsicHeight
                        }
                    }
                }
                if (upgradedTitle != previous.title ||
                    upgradedAuthor != previous.authorLabel ||
                    upgradedBody != previous.quoteBody ||
                    upgradedFooter != previous.footerMeta ||
                    upgradedThumbSrc != previous.thumbnailSrc ||
                    upgradedThumbLocalPath != previous.thumbnailLocalPath
                ) {
                    blocks[blocks.lastIndex] = previous.copy(
                        title = upgradedTitle,
                        authorLabel = upgradedAuthor,
                        quoteBody = upgradedBody,
                        footerMeta = upgradedFooter,
                        thumbnailSrc = upgradedThumbSrc,
                        thumbnailLocalPath = upgradedThumbLocalPath,
                        thumbnailWidth = upgradedThumbW,
                        thumbnailHeight = upgradedThumbH,
                    )
                }
                return
            }
            val resolvedThumb = if (embed.thumbnailLocalPath == null) resolveEmbedThumb(embed.thumbnailSrc) else null
            val resolvedEmbed = if (resolvedThumb?.localPath != null) {
                embed.copy(
                    thumbnailLocalPath = resolvedThumb.localPath,
                    thumbnailWidth = resolvedThumb.intrinsicWidth,
                    thumbnailHeight = resolvedThumb.intrinsicHeight,
                )
            } else {
                embed
            }
            blocks.add(resolvedEmbed)
        }

        fun finalizeSocialBlockquote(capture: SocialEmbedCapture) {
            val embed = buildSocialEmbedFromCapture(capture)
            if (embed != null) {
                addEmbedBlock(embed)
            } else {
                emitFallbackSocialBlockquote(capture)
            }
        }

        fun finalizeSubstackTweet(capture: SubstackTweetCapture) {
            val quoteBody = buildSubstackTweetBody(capture)
            addEmbedBlock(
                capture.baseEmbed.copy(
                    thumbnailSrc = capture.photoThumb,
                    authorLabel = capture.authorLabel,
                    quoteBody = quoteBody,
                    footerMeta = capture.footerMeta,
                ),
            )
        }

        fun tryConvertWpEmbedWrapper(wrapper: WpEmbedWrapper) {
            if (blocks.size != wrapper.startBlockIndex + 1 || headingsToc.size != wrapper.startTocSize) {
                return
            }
            val candidate = blocks[wrapper.startBlockIndex] as? DocBlock.Paragraph ?: return
            if (candidate.isCaption) return
            val trimmed = candidate.text.plainText.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return
            val embed = EmbedClassifier.classify(trimmed, null, "iframe") ?: return
            if (embed.kind !in STANDALONE_WRAPPER_EMBED_KINDS) return
            blocks.removeAt(blocks.lastIndex)
            addEmbedBlock(embed)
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
                    if (ignoredTagStack.isEmpty() && mediaElementDepth == 0 && ignoredWrapperDivDepth == 0) {
                        appendDecodedText(HtmlEntities.decode(token.text))
                    }
                }
                is MarkupToken.CData -> {
                    if (ignoredTagStack.isEmpty() && mediaElementDepth == 0 && ignoredWrapperDivDepth == 0) {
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
                        } else if (!token.isSelfClosing && tag in IGNORED_OR_EMBED_CONTAINER_TAGS) {
                            ignoredTagStack.add(tag)
                        }
                        return@tokenize
                    }
                    if (ignoredWrapperDivDepth > 0) {
                        if (token.isClosing) {
                            if (tag == "div") {
                                ignoredWrapperDivDepth = (ignoredWrapperDivDepth - 1).coerceAtLeast(0)
                            }
                        } else if (!token.isSelfClosing && tag == "div") {
                            ignoredWrapperDivDepth++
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
                            if (socialCapture != null || substackTweetCapture != null) {
                                if (!token.isSelfClosing) {
                                    ignoredTagStack.add(tag)
                                }
                                return@tokenize
                            }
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

                        if (tag == "lite-youtube" || tag == "lite-vimeo") {
                            if (socialCapture != null || substackTweetCapture != null) {
                                if (!token.isSelfClosing) {
                                    ignoredTagStack.add(tag)
                                }
                                return@tokenize
                            }
                            val videoId = decodeEmbedAttr(token.attrs["videoid"])
                                ?: decodeEmbedAttr(token.attrs["video-id"])
                                ?: decodeEmbedAttr(token.attrs["data-id"])
                            val rawLabel = (token.attrs["playlabel"]
                                ?: token.attrs["title"]
                                ?: token.attrs["data-title"]
                                ?: token.attrs["aria-label"])?.let(HtmlEntities::decode)
                            val label = EmbedClassifier.cleanPlayLabel(rawLabel)
                            val targetUrl = when {
                                videoId == null -> null
                                tag == "lite-youtube" -> "https://www.youtube.com/watch?v=$videoId"
                                else -> "https://vimeo.com/$videoId"
                            }
                            val embed = targetUrl?.let { EmbedClassifier.classify(it, label, "iframe") }
                            if (embed != null) {
                                addEmbedBlock(embed)
                                if (!token.isSelfClosing) {
                                    ignoredTagStack.add(tag)
                                }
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
                                    val activeSubstack = substackTweetCapture
                                    if (activeSubstack != null) {
                                        if (tag == "p" && !token.isSelfClosing) {
                                            activeSubstack.inParagraphTag = true
                                        } else if (tag == "div" && !token.isSelfClosing) {
                                            activeSubstack.divDepth++
                                        }
                                        return@tokenize
                                    }
                                    if (socialCapture != null) {
                                        return@tokenize
                                    }
                                    if (tag == "div") {
                                        val classes = splitClassTokens(token.attrs["class"])
                                        if ("tweet" in classes) {
                                            val parsedTweet = parseSubstackTweetWrapper(token.attrs)
                                            if (parsedTweet != null) {
                                                if (token.isSelfClosing) {
                                                    val fallbackBody = parsedTweet.fullText?.let {
                                                        joinRichTextParagraphs(listOf(RichText.plain(it)), MAX_SOCIAL_BODY_CHARS)
                                                    }
                                                    addEmbedBlock(
                                                        parsedTweet.baseEmbed.copy(
                                                            thumbnailSrc = parsedTweet.photoThumb,
                                                            authorLabel = parsedTweet.authorLabel,
                                                            quoteBody = fallbackBody,
                                                            footerMeta = parsedTweet.footerMeta,
                                                        ),
                                                    )
                                                } else {
                                                    substackTweetCapture = parsedTweet
                                                }
                                                return@tokenize
                                            }
                                        }
                                        val ytWrapper = classifyYoutubeWrapperDiv(token.attrs, classes)
                                        if (ytWrapper != null) {
                                            addEmbedBlock(ytWrapper)
                                            if (!token.isSelfClosing) {
                                                ignoredWrapperDivDepth = 1
                                            }
                                            return@tokenize
                                        }
                                        if ("youtube-wrap" in classes) {
                                            addEmbedBlock(classifySubstackYoutubeWrapper(token.attrs))
                                        }
                                        if (!token.isSelfClosing) {
                                            if (wpEmbedWrapper != null) {
                                                wpEmbedWrapper!!.divDepth++
                                            } else if ("wp-block-embed__wrapper" in classes) {
                                                wpEmbedWrapper = WpEmbedWrapper(
                                                    divDepth = 1,
                                                    startBlockIndex = blocks.size,
                                                    startTocSize = headingsToc.size,
                                                )
                                            }
                                        }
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
                                if (!token.isSelfClosing) {
                                    val activeSocial = socialCapture
                                    if (activeSocial != null) {
                                        activeSocial.depth++
                                    } else if (substackTweetCapture == null && preDepth == 0 && !inTableCell) {
                                        val candidate = detectSocialBlockquote(token.attrs)
                                        if (candidate != null) {
                                            socialCapture = candidate
                                        } else {
                                            if (blockquoteDepth == 0) {
                                                nextQuoteGroupId++
                                                currentQuoteGroupId = nextQuoteGroupId
                                            }
                                            blockquoteDepth++
                                        }
                                    } else if (substackTweetCapture == null) {
                                        if (blockquoteDepth == 0) {
                                            nextQuoteGroupId++
                                            currentQuoteGroupId = nextQuoteGroupId
                                        }
                                        blockquoteDepth++
                                    }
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
                                if (socialCapture == null && substackTweetCapture == null) {
                                    blocks.add(DocBlock.HorizontalRule)
                                }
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
                                if (!token.isSelfClosing && socialCapture == null && substackTweetCapture == null) {
                                    figureDepth++
                                }
                            }
                            "figcaption" -> {
                                flushActiveBlock()
                                if (!token.isSelfClosing && socialCapture == null && substackTweetCapture == null) {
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
                                val activeSocial = socialCapture
                                val activeSubstack = substackTweetCapture
                                if (inlineAltText != null && preDepth == 0) {
                                    // Emoji/glyph images (™, ®, 🙂 …) flow with the text as their alt glyph.
                                    appendDecodedText(inlineAltText)
                                } else if (activeSocial != null || activeSubstack != null) {
                                    if (decodedSrc != null &&
                                        !inlineGlyph &&
                                        !isSocialAvatarOrIconImage(token.attrs, decodedSrc, attrW, attrH)
                                    ) {
                                        val resolvedHttp = resolveExternalHttpUrl(decodedSrc, baseUrl)
                                        if (resolvedHttp != null) {
                                            if (activeSocial != null && activeSocial.thumbnailSrc == null) {
                                                activeSocial.thumbnailSrc = resolvedHttp
                                            } else if (activeSubstack != null && activeSubstack.photoThumb == null) {
                                                activeSubstack.photoThumb = resolvedHttp
                                            }
                                        }
                                    }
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
                                val activeSocial = socialCapture
                                val activeSubstack = substackTweetCapture
                                if (activeSocial != null || activeSubstack != null) {
                                    val posterSrc = decodeUsableAttr(token.attrs["poster"])
                                    val resolvedPoster = posterSrc?.let { resolveExternalHttpUrl(it, baseUrl) }
                                    if (resolvedPoster != null && !isSocialAvatarOrIconImage(emptyMap(), resolvedPoster, 0, 0)) {
                                        if (activeSocial != null && activeSocial.thumbnailSrc == null) {
                                            activeSocial.thumbnailSrc = resolvedPoster
                                        } else if (activeSubstack != null && activeSubstack.photoThumb == null) {
                                            activeSubstack.photoThumb = resolvedPoster
                                        }
                                    }
                                    if (!token.isSelfClosing) {
                                        ignoredTagStack.add(tag)
                                    }
                                    return@tokenize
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
                                if (socialCapture != null || substackTweetCapture != null) {
                                    if (!token.isSelfClosing) {
                                        ignoredTagStack.add(tag)
                                    }
                                    return@tokenize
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
                                    val activeSubstack = substackTweetCapture
                                    if (activeSubstack != null) {
                                        if (tag == "p") {
                                            activeSubstack.inParagraphTag = false
                                        } else if (tag == "div") {
                                            activeSubstack.divDepth--
                                            if (activeSubstack.divDepth <= 0) {
                                                substackTweetCapture = null
                                                finalizeSubstackTweet(activeSubstack)
                                            }
                                        }
                                        return@tokenize
                                    }
                                    if (socialCapture != null) {
                                        return@tokenize
                                    }
                                    if (tag == "p" || tag == "div") {
                                        val matchIdx = captionTagStack.indexOfLast { it.first == tag }
                                        if (matchIdx >= 0) {
                                            while (captionTagStack.size > matchIdx) {
                                                captionTagStack.removeAt(captionTagStack.lastIndex)
                                            }
                                        }
                                    }
                                    if (tag == "div") {
                                        val wrapper = wpEmbedWrapper
                                        if (wrapper != null) {
                                            wrapper.divDepth--
                                            if (wrapper.divDepth <= 0) {
                                                wpEmbedWrapper = null
                                                tryConvertWpEmbedWrapper(wrapper)
                                            }
                                        }
                                    }
                                }
                            }
                            "figure" -> {
                                if (!inTableCell && preDepth == 0) {
                                    flushActiveBlock()
                                }
                                if (socialCapture == null && substackTweetCapture == null) {
                                    figureDepth = (figureDepth - 1).coerceAtLeast(0)
                                }
                            }
                            "figcaption" -> {
                                flushActiveBlock()
                                if (socialCapture == null && substackTweetCapture == null) {
                                    figcaptionDepth = (figcaptionDepth - 1).coerceAtLeast(0)
                                }
                            }
                            "blockquote" -> {
                                flushActiveBlock()
                                val activeSocial = socialCapture
                                if (activeSocial != null) {
                                    activeSocial.depth--
                                    if (activeSocial.depth <= 0) {
                                        socialCapture = null
                                        finalizeSocialBlockquote(activeSocial)
                                    }
                                } else if (substackTweetCapture == null) {
                                    blockquoteDepth = (blockquoteDepth - 1).coerceAtLeast(0)
                                    if (blockquoteDepth == 0) {
                                        currentQuoteGroupId = 0
                                    }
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
        socialCapture?.let { pending ->
            socialCapture = null
            finalizeSocialBlockquote(pending)
        }
        substackTweetCapture?.let { pending ->
            substackTweetCapture = null
            finalizeSubstackTweet(pending)
        }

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

    private fun splitClassTokens(classAttr: String?): Set<String> {
        if (classAttr.isNullOrBlank()) return emptySet()
        return classAttr.lowercase(Locale.US)
            .split(' ', '\t', '\n', '\r')
            .filterTo(HashSet()) { it.isNotEmpty() }
    }

    private fun detectSocialBlockquote(attrs: Map<String, String>): SocialEmbedCapture? {
        val classes = splitClassTokens(attrs["class"])
        val classSpec: Pair<EmbedKind, String>? = when {
            "twitter-tweet" in classes || "twitter-video" in classes -> EmbedKind.TWITTER to "X"
            "bluesky-embed" in classes -> EmbedKind.SOCIAL to "Bluesky"
            "mastodon-embed" in classes -> EmbedKind.SOCIAL to "Mastodon"
            "instagram-media" in classes -> EmbedKind.SOCIAL to "Instagram"
            "text-post-media" in classes -> EmbedKind.SOCIAL to "Threads"
            "tiktok-embed" in classes -> EmbedKind.SOCIAL to "TikTok"
            "reddit-embed-bq" in classes || "reddit-card" in classes -> EmbedKind.SOCIAL to "Reddit"
            else -> null
        }

        val attrPermalinks = ArrayList<String>(4)
        decodeEmbedAttr(attrs["data-instgrm-permalink"])?.let { resolveExternalHttpUrl(it) }?.let(attrPermalinks::add)
        decodeEmbedAttr(attrs["data-text-post-permalink"])?.let { resolveExternalHttpUrl(it) }?.let(attrPermalinks::add)
        val dataEmbedUrl = decodeEmbedAttr(attrs["data-embed-url"])?.let { resolveExternalHttpUrl(it) }
        if (dataEmbedUrl != null) attrPermalinks.add(dataEmbedUrl)
        decodeEmbedAttr(attrs["cite"])?.let { resolveExternalHttpUrl(it) }?.let(attrPermalinks::add)
        val dataTweetId = decodeEmbedAttr(attrs["data-tweet-id"])?.takeIf { DIGITS_ID_REGEX.matches(it) }
        if (dataTweetId != null) attrPermalinks.add("https://x.com/i/status/$dataTweetId")

        val attrSpec: Pair<EmbedKind, String>? = when {
            dataTweetId != null -> EmbedKind.TWITTER to "X"
            !attrs["data-bluesky-uri"].isNullOrBlank() -> EmbedKind.SOCIAL to "Bluesky"
            decodeEmbedAttr(attrs["data-instgrm-permalink"])?.let { resolveExternalHttpUrl(it) } != null ->
                EmbedKind.SOCIAL to "Instagram"
            decodeEmbedAttr(attrs["data-text-post-permalink"])?.let { resolveExternalHttpUrl(it) } != null ->
                EmbedKind.SOCIAL to "Threads"
            dataEmbedUrl != null -> {
                val classified = EmbedClassifier.canonicalizeSocialPermalink(
                    rawUrl = dataEmbedUrl,
                    expectedKind = EmbedKind.SOCIAL,
                    fallbackProviderLabel = "",
                )
                if (classified != null) classified.kind to classified.providerLabel else EmbedKind.SOCIAL to "Social"
            }
            else -> null
        }

        val (expectedKind, providerLabel) = classSpec ?: attrSpec ?: return null
        return SocialEmbedCapture(
            expectedKind = expectedKind,
            fallbackProviderLabel = providerLabel,
            attrPermalinks = attrPermalinks,
        )
    }

    private fun buildSocialEmbedFromCapture(capture: SocialEmbedCapture): DocBlock.EmbedBlock? {
        val remaining = ArrayList(capture.paragraphs)
        var authorLabel: String? = null
        var footerMeta: String? = null
        var attributionUrl: String? = null
        val boilerplateUrls = ArrayList<String>()

        // Case A: trailing attribution paragraph starting with a dash + link or attr permalink
        val last = remaining.lastOrNull()
        if (last != null) {
            val dashLen = leadingAttributionDashLength(last.plainText)
            if (dashLen > 0) {
                val trailingLink = last.links.lastOrNull()?.takeIf { isTrailingLink(last.plainText, it) }
                if (trailingLink != null || capture.attrPermalinks.isNotEmpty()) {
                    if (trailingLink != null) {
                        attributionUrl = trailingLink.url
                        authorLabel = cleanSocialAuthorFragment(last.plainText.substring(dashLen, trailingLink.start))
                        footerMeta = cleanSocialFooterMeta(last.plainText.substring(trailingLink.start, trailingLink.end))
                    } else {
                        authorLabel = cleanSocialAuthorFragment(last.plainText.substring(dashLen))
                    }
                    remaining.removeAt(remaining.lastIndex)
                }
            }
        }

        // Case B: platform boilerplate lines ("View on ...", "A post shared by ...")
        val bodyParagraphs = ArrayList<RichText>(remaining.size)
        for (p in remaining) {
            val trimmed = p.plainText.trim()
            val lower = trimmed.lowercase(Locale.US)
            val hasPermalinkContext = p.links.isNotEmpty() || capture.attrPermalinks.isNotEmpty() || attributionUrl != null
            if (hasPermalinkContext && lower in SOCIAL_VIEW_BOILERPLATE) {
                for (lk in p.links) boilerplateUrls.add(lk.url)
            } else if (hasPermalinkContext && lower.startsWith("a post shared by ")) {
                val shared = trimmed.substring("a post shared by ".length).trim()
                if (authorLabel == null && shared.isNotEmpty()) {
                    authorLabel = capLabel(shared, MAX_SOCIAL_AUTHOR_CHARS)
                }
                for (lk in p.links) boilerplateUrls.add(lk.url)
            } else {
                bodyParagraphs.add(p)
            }
        }

        val resolvedPermalink = resolveSocialPermalink(
            capture = capture,
            attributionUrl = attributionUrl,
            boilerplateUrls = boilerplateUrls,
            bodyParagraphs = bodyParagraphs,
        ) ?: return null

        if (authorLabel == null) {
            authorLabel = resolvedPermalink.inferredHandle?.let { capLabel(it, MAX_SOCIAL_AUTHOR_CHARS) }
        }
        val quoteBody = joinRichTextParagraphs(bodyParagraphs, MAX_SOCIAL_BODY_CHARS)
        return DocBlock.EmbedBlock(
            kind = resolvedPermalink.kind,
            url = resolvedPermalink.url,
            title = null,
            providerLabel = resolvedPermalink.providerLabel,
            displayUrl = resolvedPermalink.displayUrl,
            thumbnailSrc = capture.thumbnailSrc,
            authorLabel = authorLabel,
            quoteBody = quoteBody,
            footerMeta = footerMeta,
        )
    }

    private fun resolveSocialPermalink(
        capture: SocialEmbedCapture,
        attributionUrl: String?,
        boilerplateUrls: List<String>,
        bodyParagraphs: List<RichText>,
    ): SocialPermalink? {
        fun matchesExpectedPlatform(candidate: SocialPermalink): Boolean =
            if (capture.expectedKind == EmbedKind.TWITTER) {
                candidate.kind == EmbedKind.TWITTER
            } else {
                candidate.kind == EmbedKind.SOCIAL &&
                    (
                        capture.fallbackProviderLabel.isBlank() ||
                            capture.fallbackProviderLabel == "Social" ||
                            candidate.providerLabel == capture.fallbackProviderLabel
                        )
            }

        val primaryCandidates = buildList {
            if (attributionUrl != null) add(attributionUrl)
            addAll(boilerplateUrls)
            addAll(capture.attrPermalinks)
        }

        // 1. Exact platform match on attribution / boilerplate / attribute candidates
        for (raw in primaryCandidates) {
            val parsed = EmbedClassifier.canonicalizeSocialPermalink(raw, expectedKind = null) ?: continue
            if (matchesExpectedPlatform(parsed)) return parsed
        }
        // 2. Exact platform match on the last matching platform link inside body paragraphs
        for (p in bodyParagraphs.asReversed()) {
            for (lk in p.links.asReversed()) {
                val parsed = EmbedClassifier.canonicalizeSocialPermalink(lk.url, expectedKind = null) ?: continue
                if (matchesExpectedPlatform(parsed)) return parsed
            }
        }
        // 3. Any known social platform match on primary candidates (e.g. data-embed-url pointing to a known host)
        for (raw in primaryCandidates) {
            val parsed = EmbedClassifier.canonicalizeSocialPermalink(raw, expectedKind = null)
            if (parsed != null) return parsed
        }
        // 4. Fallback http(s) canonicalization on primary candidates using capture's expected kind/provider
        for (raw in primaryCandidates) {
            val parsed = EmbedClassifier.canonicalizeSocialPermalink(
                rawUrl = raw,
                expectedKind = capture.expectedKind,
                fallbackProviderLabel = capture.fallbackProviderLabel,
            )
            if (parsed != null) return parsed
        }
        return null
    }

    private fun leadingAttributionDashLength(text: String): Int = when {
        text.startsWith("—") || text.startsWith("–") -> 1
        text.startsWith("--") || text.startsWith("- ") -> 2
        else -> 0
    }

    private fun isTrailingLink(plainText: String, link: InlineLinkSpan): Boolean {
        if (link.end <= link.start || link.end > plainText.length) return false
        val trailing = plainText.substring(link.end)
        if (trailing.length > 2) return false
        return trailing.all { it.isWhitespace() || it == ')' || it == '.' || it == ']' }
    }

    private fun cleanSocialAuthorFragment(raw: String): String? {
        var s = raw.trim()
        while (s.isNotEmpty() && s.last() in SOCIAL_AUTHOR_TRAILING_SEPARATORS) {
            s = s.dropLast(1).trimEnd()
        }
        return s.takeIf { it.isNotEmpty() }?.let { capLabel(it, MAX_SOCIAL_AUTHOR_CHARS) }
    }

    private fun cleanSocialFooterMeta(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return null
        }
        if (trimmed.lowercase(Locale.US) in SOCIAL_VIEW_BOILERPLATE) return null
        return capLabel(trimmed, MAX_SOCIAL_FOOTER_CHARS)
    }

    private fun capLabel(raw: String, maxChars: Int): String {
        val collapsed = raw.replace(WHITESPACE_RUN, " ").trim()
        if (collapsed.length <= maxChars) return collapsed
        var cut = (maxChars - 1).coerceAtLeast(1)
        if (cut < collapsed.length &&
            Character.isHighSurrogate(collapsed[cut - 1]) &&
            Character.isLowSurrogate(collapsed[cut])
        ) {
            cut--
        }
        return collapsed.substring(0, cut).trimEnd() + "…"
    }

    private fun joinRichTextParagraphs(paragraphs: List<RichText>, maxChars: Int): RichText? {
        val nonBlank = paragraphs.filter { !it.isBlank() }
        if (nonBlank.isEmpty() || maxChars <= 0) return null
        val sb = StringBuilder()
        val joinedSpans = ArrayList<InlineStyleSpan>()
        val joinedLinks = ArrayList<InlineLinkSpan>()

        for (p in nonBlank) {
            val needSep = sb.isNotEmpty()
            val sepLen = if (needSep) 2 else 0
            val availForText = maxChars - sb.length - sepLen
            if (availForText <= 0) break

            val raw = p.plainText
            var copyLen = minOf(raw.length, availForText)
            if (copyLen < raw.length &&
                copyLen > 0 &&
                Character.isHighSurrogate(raw[copyLen - 1]) &&
                Character.isLowSurrogate(raw[copyLen])
            ) {
                copyLen--
            }
            if (copyLen <= 0) break

            if (needSep) {
                sb.append("\n\n")
            }
            val offset = sb.length
            sb.append(raw, 0, copyLen)
            for (sp in p.spans) {
                val s = sp.start.coerceIn(0, copyLen)
                val e = sp.end.coerceIn(s, copyLen)
                if (e > s && joinedSpans.size < MAX_SPANS_PER_BLOCK) {
                    joinedSpans.add(InlineStyleSpan(offset + s, offset + e, sp.style))
                }
            }
            for (lk in p.links) {
                val s = lk.start.coerceIn(0, copyLen)
                val e = lk.end.coerceIn(s, copyLen)
                if (e > s && joinedLinks.size < MAX_SPANS_PER_BLOCK) {
                    joinedLinks.add(InlineLinkSpan(offset + s, offset + e, lk.url))
                }
            }
            if (copyLen < raw.length) break
        }

        if (sb.isBlank()) return null
        return RichText(
            plainText = sb.toString(),
            spans = mergeAdjacentSpans(joinedSpans),
            links = mergeAdjacentLinks(joinedLinks),
        )
    }

    private fun isSocialAvatarOrIconImage(
        attrs: Map<String, String>,
        src: String,
        attrW: Int,
        attrH: Int,
    ): Boolean {
        val lowerSrc = src.lowercase(Locale.US)
        if (SOCIAL_AVATAR_URL_MARKERS.any { lowerSrc.contains(it) }) return true
        val classes = splitClassTokens(attrs["class"])
        if (classes.any { it.contains("avatar") || it.contains("profile") }) return true
        if ((attrW in 1..MAX_SOCIAL_ICON_PX && attrH <= MAX_SOCIAL_ICON_PX) ||
            (attrH in 1..MAX_SOCIAL_ICON_PX && attrW <= MAX_SOCIAL_ICON_PX)
        ) {
            return true
        }
        return false
    }

    private fun classifyYoutubeWrapperDiv(
        attrs: Map<String, String>,
        classes: Set<String>,
    ): DocBlock.EmbedBlock? {
        val videoId = decodeEmbedAttr(attrs["data-youtube-id"])
            ?: if ("youtube-player" in classes || "rll-youtube-player" in classes) {
                decodeEmbedAttr(attrs["data-id"])
            } else {
                null
            }
            ?: return null
        val title = (attrs["title"] ?: attrs["data-title"])?.let(HtmlEntities::decode)
            ?: attrs["aria-label"]?.let(HtmlEntities::decode)?.let(EmbedClassifier::cleanPlayLabel)
        return EmbedClassifier.classify("https://www.youtube.com/watch?v=$videoId", title, "iframe")
    }

    private fun classifySubstackYoutubeWrapper(attrs: Map<String, String>): DocBlock.EmbedBlock? {
        val dataAttrs = attrs["data-attrs"]?.let(HtmlEntities::decode)?.takeIf { it.length <= MAX_DATA_ATTRS_CHARS }
            ?: return null
        return runCatching {
            val obj = parseJsonObjectOrNull(dataAttrs)
            val videoId = jsonString(obj, "videoId")
                ?: SUBSTACK_VIDEO_ID.find(dataAttrs)?.groupValues?.get(1)
                ?: return@runCatching null
            val title = jsonString(obj, "title")
                ?: extractJsonStringFallback(dataAttrs, "title")
            EmbedClassifier.classify("https://www.youtube.com/watch?v=$videoId", title, "iframe")
        }.getOrNull()
    }

    private fun parseSubstackTweetWrapper(attrs: Map<String, String>): SubstackTweetCapture? {
        val dataAttrs = attrs["data-attrs"]?.let(HtmlEntities::decode)?.takeIf { it.length <= MAX_DATA_ATTRS_CHARS }
            ?: return null
        return runCatching {
            val obj = parseJsonObjectOrNull(dataAttrs)
            val directUrl = jsonString(obj, "url")
            val baseEmbed = directUrl?.let {
                EmbedClassifier.classify(it, null, "iframe")?.takeIf { e -> e.kind == EmbedKind.TWITTER }
            } ?: SUBSTACK_URL.findAll(dataAttrs).firstNotNullOfOrNull { match ->
                val raw = unescapeJsonString(match.groupValues[1])
                EmbedClassifier.classify(raw, null, "iframe")?.takeIf { it.kind == EmbedKind.TWITTER }
            } ?: return@runCatching null

            val name = (jsonString(obj, "name") ?: extractJsonStringFallback(dataAttrs, "name"))
                ?.trim()?.takeIf { it.isNotEmpty() }
            val rawScreen = (jsonString(obj, "screen_name")
                ?: jsonString(obj, "username")
                ?: jsonString(obj, "handle")
                ?: extractJsonStringFallback(dataAttrs, "screen_name"))
                ?.trim()?.removePrefix("@")?.takeIf { it.isNotEmpty() }
            val handle = rawScreen?.let { "@$it" }
            val authorLabel = when {
                name != null && handle != null -> {
                    if (name.equals(handle, ignoreCase = true)) {
                        handle
                    } else {
                        "$name ($handle)"
                    }
                }
                else -> name ?: handle
            }?.let { capLabel(it, MAX_SOCIAL_AUTHOR_CHARS) }

            val rawFullText = jsonString(obj, "full_text") ?: extractJsonStringFallback(dataAttrs, "full_text")
            val fullText = rawFullText
                ?.replace("\r\n", "\n")
                ?.replace('\r', '\n')
                ?.let(HtmlEntities::decode)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            val footerMeta = (jsonString(obj, "date") ?: extractJsonStringFallback(dataAttrs, "date"))
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { capLabel(it, MAX_SOCIAL_FOOTER_CHARS) }

            val photoThumb = extractSubstackPhotosThumb(obj)

            SubstackTweetCapture(
                divDepth = 1,
                baseEmbed = baseEmbed,
                authorLabel = authorLabel,
                rawName = name,
                rawHandle = handle,
                fullText = fullText,
                footerMeta = footerMeta,
                photoThumb = photoThumb,
            )
        }.getOrNull()
    }

    private fun extractSubstackPhotosThumb(obj: JsonObject?): String? {
        val photos = obj?.get("photos") as? JsonArray ?: return null
        for (el in photos) {
            val candidate = when (el) {
                is JsonObject -> jsonString(el, "url") ?: jsonString(el, "src")
                is JsonPrimitive -> el.takeIf { it.isString }?.contentOrNull
                else -> null
            } ?: continue
            val resolved = resolveExternalHttpUrl(candidate) ?: continue
            if (!isSocialAvatarOrIconImage(emptyMap(), resolved, 0, 0)) {
                return resolved
            }
        }
        return null
    }

    private fun buildSubstackTweetBody(capture: SubstackTweetCapture): RichText? {
        val chromeLines = HashSet<String>().apply {
            capture.authorLabel?.lowercase(Locale.US)?.let(::add)
            capture.rawName?.lowercase(Locale.US)?.let(::add)
            capture.rawHandle?.lowercase(Locale.US)?.let(::add)
            if (capture.rawName != null && capture.rawHandle != null) {
                add("${capture.rawName} ${capture.rawHandle}".lowercase(Locale.US))
                add("${capture.rawName} (${capture.rawHandle})".lowercase(Locale.US))
            }
            capture.footerMeta?.lowercase(Locale.US)?.let(::add)
        }
        val filtered = capture.items.filter { item ->
            val trimmed = item.text.plainText.trim()
            if (trimmed.isEmpty()) return@filter false
            val lower = trimmed.lowercase(Locale.US)
            lower !in chromeLines && lower !in SOCIAL_VIEW_BOILERPLATE
        }
        val paragraphItems = filtered.filter { it.isParagraphTag }.map { it.text }
        if (paragraphItems.isNotEmpty()) {
            return joinRichTextParagraphs(paragraphItems, MAX_SOCIAL_BODY_CHARS)
        }
        if (!capture.fullText.isNullOrBlank()) {
            return joinRichTextParagraphs(listOf(RichText.plain(capture.fullText)), MAX_SOCIAL_BODY_CHARS)
        }
        if (filtered.isNotEmpty()) {
            return joinRichTextParagraphs(filtered.map { it.text }, MAX_SOCIAL_BODY_CHARS)
        }
        return null
    }

    private fun parseJsonObjectOrNull(raw: String): JsonObject? =
        runCatching { LENIENT_JSON.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun jsonString(obj: JsonObject?, key: String): String? {
        val prim = obj?.get(key) as? JsonPrimitive ?: return null
        return if (prim.isString) prim.contentOrNull else null
    }

    private fun extractJsonStringFallback(json: String, key: String): String? {
        val keyRegex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val raw = keyRegex.find(json)?.groupValues?.get(1) ?: return null
        return unescapeJsonString(raw)
    }

    private fun unescapeJsonString(raw: String): String {
        if (!raw.contains('\\')) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> { out.append('"'); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    '/' -> { out.append('/'); i += 2 }
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'b' -> { out.append('\b'); i += 2 }
                    'f' -> { out.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                out.append(code.toChar())
                                i += 6
                            } else {
                                out.append(next)
                                i += 2
                            }
                        } else {
                            out.append(next)
                            i += 2
                        }
                    }
                    else -> { out.append(next); i += 2 }
                }
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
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

    private class SocialEmbedCapture(
        val expectedKind: EmbedKind,
        val fallbackProviderLabel: String,
        val attrPermalinks: List<String>,
        var depth: Int = 1,
        val paragraphs: ArrayList<RichText> = ArrayList(),
        var thumbnailSrc: String? = null,
    ) {
        fun hasAnyPermalinkCandidate(): Boolean =
            attrPermalinks.isNotEmpty() || paragraphs.any { it.links.isNotEmpty() }
    }

    private data class CapturedTweetItem(
        val text: RichText,
        val isParagraphTag: Boolean,
    )

    private class SubstackTweetCapture(
        var divDepth: Int,
        val baseEmbed: DocBlock.EmbedBlock,
        val authorLabel: String?,
        val rawName: String?,
        val rawHandle: String?,
        val fullText: String?,
        val footerMeta: String?,
        var photoThumb: String?,
        var inParagraphTag: Boolean = false,
        val items: ArrayList<CapturedTweetItem> = ArrayList(),
    )

    private class WpEmbedWrapper(
        var divDepth: Int,
        val startBlockIndex: Int,
        val startTocSize: Int,
    )

    private const val TARGET_SRCSET_MIN_WIDTH_PX = 720
    private const val MAX_INLINE_GLYPH_PX = 32
    private const val MAX_INLINE_GLYPH_DECLARED_PX = 96
    private const val MAX_INLINE_GLYPH_ALT_CHARS = 8
    private const val MAX_DATA_ATTRS_CHARS = 16_384
    private const val MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK = 20
    private const val MAX_SOCIAL_PARAGRAPHS_HARD = 40
    private const val MAX_SOCIAL_BODY_CHARS = 4_096
    private const val MAX_SOCIAL_AUTHOR_CHARS = 80
    private const val MAX_SOCIAL_FOOTER_CHARS = 64
    private const val MAX_SOCIAL_ICON_PX = 96
    private val LENIENT_JSON = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }
    private val INLINE_GLYPH_CLASS_MARKERS = listOf("emoji", "smiley", "emoticon")
    private val INLINE_GLYPH_SRC_MARKERS = listOf(
        "s.w.org/images/core/emoji",
        "twemoji",
        "/emoji/",
        "emojicdn",
        "notoemoji",
        "twimg.com/emoji",
    )
    private val SOCIAL_AVATAR_URL_MARKERS = listOf(
        "profile_images",
        "/avatars/",
        "/avatar/",
        "avatar_",
        "_avatar",
        "abs.twimg.com",
        "/emoji",
    )
    private val SOCIAL_VIEW_BOILERPLATE = setOf(
        "view this post on instagram",
        "view on instagram",
        "view on threads",
        "view on mastodon",
        "open on mastodon",
        "view on bluesky",
        "view on x",
        "view on twitter",
        "view post on tiktok",
        "view on tiktok",
        "view on reddit",
        "view post",
        "permalink",
    )
    private val SOCIAL_AUTHOR_TRAILING_SEPARATORS = setOf('·', '•', '|', '-', '–', '—', ',', '(', ':')
    private val WHITESPACE_RUN = Regex("\\s+")
    private val DIGITS_ID_REGEX = Regex("^[0-9]{1,20}$")
    private val SUBSTACK_VIDEO_ID = Regex("\"videoId\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")
    private val SUBSTACK_URL = Regex("\"url\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){1,2048})\"")

    private val STANDALONE_WRAPPER_EMBED_KINDS = setOf(
        EmbedKind.YOUTUBE,
        EmbedKind.VIMEO,
        EmbedKind.TWITTER,
        EmbedKind.SPOTIFY,
    )

    private val IGNORED_SUBTREE_TAGS = setOf(
        "script", "style", "head", "svg", "noscript", "nav", "aside", "footer",
    )

    private val IGNORED_OR_EMBED_CONTAINER_TAGS = IGNORED_SUBTREE_TAGS + setOf(
        "iframe", "lite-youtube", "lite-vimeo", "video", "audio",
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
