package com.epod.reader.engine

import com.epod.reader.backends.common.HtmlEntities
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_BODY_CHARS
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_PARAGRAPHS_HARD
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.buildSocialEmbedFromCapture
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.buildSubstackTweetBody
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.classifySubstackYoutubeWrapper
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.classifyYoutubeWrapperDiv
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.decodeEmbedAttr
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.detectSocialBlockquote
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.isSocialAvatarOrIconImage
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.joinRichTextParagraphs
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.parseSubstackTweetWrapper
import com.epod.reader.engine.HtmlSocialAndMediaEmbedParser.splitClassTokens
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
        cssStylesheet: EpubCssStylesheet? = null,
        imageResolver: ((String) -> ResolvedImageAsset?)? = null,
    ): ParsedDocument {
        val result = parseBlocks(
            html = html,
            baseUrl = baseUrl,
            cssStylesheet = cssStylesheet,
            imageResolver = imageResolver,
        )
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
        cssStylesheet: EpubCssStylesheet? = null,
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

        val containerCssStack = ArrayList<ContainerCssFrame>()
        var activeLeafBlockCss: LeafCssEntry? = null
        val inlineCssTagStack = ArrayList<InlineCssEntry>()
        var activeBlockPublisherStyle: PublisherBlockStyle? = null
        var rootLastBlockTag: String? = null
        var nextCssOwnerId = 1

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
                    allSpans.add(
                        InlineStyleSpan(
                            start = open.start,
                            end = rawLen,
                            style = open.style,
                            fromCss = open.fromCss,
                            sizeScale = open.sizeScale,
                        ),
                    )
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
                    remappedSpans.add(span.copy(start = ns, end = ne))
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

            val blockPubStyle = activeBlockPublisherStyle?.takeUnless { it.isEmpty() }

            when {
                activeBlockKind == ActiveBlockKind.HEADING -> {
                    val level = activeHeadingLevel.coerceIn(1, 6)
                    val blockIdx = blocks.size
                    blocks.add(DocBlock.Heading(level = level, text = rich, publisherStyle = blockPubStyle))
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
                    blocks.add(
                        DocBlock.Blockquote(
                            text = rich,
                            quoteGroupId = currentQuoteGroupId,
                            publisherStyle = blockPubStyle,
                        ),
                    )
                }
                else -> {
                    blocks.add(DocBlock.Paragraph(text = rich, publisherStyle = blockPubStyle))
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

        fun pushInlineStyle(
            style: InlineStyle,
            fromCss: Boolean = false,
            sizeScale: Float = 1f,
            ownerId: Int = 0,
        ) {
            if (openInlineStack.size >= MAX_OPEN_INLINE_STACK_DEPTH) return
            val pos = activeText.length
            openInlineStack.add(
                OpenInlineSpan(
                    style = style,
                    start = pos,
                    fromCss = fromCss,
                    sizeScale = sizeScale,
                    ownerId = ownerId,
                ),
            )
        }

        fun popInlineStyle(style: InlineStyle) {
            val idx = openInlineStack.indexOfLast { it.style == style && it.ownerId == 0 }
            if (idx >= 0) {
                val opened = openInlineStack.removeAt(idx)
                val endPos = activeText.length
                if (endPos > opened.start && closedSpans.size < MAX_SPANS_PER_BLOCK) {
                    closedSpans.add(
                        InlineStyleSpan(
                            start = opened.start,
                            end = endPos,
                            style = opened.style,
                            fromCss = opened.fromCss,
                            sizeScale = opened.sizeScale,
                        ),
                    )
                }
            }
        }

        fun closeCssOwnerSpans(ownerId: Int) {
            if (ownerId == 0 || openInlineStack.isEmpty()) return
            for (i in openInlineStack.lastIndex downTo 0) {
                if (openInlineStack[i].ownerId == ownerId) {
                    val opened = openInlineStack.removeAt(i)
                    val endPos = activeText.length
                    if (endPos > opened.start && closedSpans.size < MAX_SPANS_PER_BLOCK) {
                        closedSpans.add(
                            InlineStyleSpan(
                                start = opened.start,
                                end = endPos,
                                style = opened.style,
                                fromCss = opened.fromCss,
                                sizeScale = opened.sizeScale,
                            ),
                        )
                    }
                }
            }
        }

        fun pushBlockCssInlineSpans(
            textTransform: CssTextTransform?,
            smallCaps: Boolean?,
            textUnderline: Boolean?,
            textStrikethrough: Boolean?,
            ownerId: Int,
        ) {
            when (textTransform) {
                CssTextTransform.UPPERCASE -> pushInlineStyle(InlineStyle.UPPERCASE, fromCss = true, ownerId = ownerId)
                CssTextTransform.LOWERCASE -> pushInlineStyle(InlineStyle.LOWERCASE, fromCss = true, ownerId = ownerId)
                CssTextTransform.CAPITALIZE -> pushInlineStyle(InlineStyle.CAPITALIZE, fromCss = true, ownerId = ownerId)
                CssTextTransform.NONE, null -> Unit
            }
            if (smallCaps == true) {
                pushInlineStyle(InlineStyle.SMALL_CAPS, fromCss = true, ownerId = ownerId)
            }
            if (textUnderline == true) {
                pushInlineStyle(InlineStyle.UNDERLINE, fromCss = true, ownerId = ownerId)
            }
            if (textStrikethrough == true) {
                pushInlineStyle(InlineStyle.STRIKETHROUGH, fromCss = true, ownerId = ownerId)
            }
        }

        fun closeActiveLeafBlockCss() {
            val prevLeaf = activeLeafBlockCss ?: return
            activeLeafBlockCss = null
            closeCssOwnerSpans(prevLeaf.ownerId)
            val parent = containerCssStack.lastOrNull()
            if (parent != null) {
                parent.lastChildBlockTag = prevLeaf.tag
                activeBlockPublisherStyle = parent.ownBlockStyle
            } else {
                rootLastBlockTag = prevLeaf.tag
                activeBlockPublisherStyle = null
            }
        }

        fun openCssBlockElement(
            tag: String,
            attrs: Map<String, String>,
            isSelfClosing: Boolean,
            isContainer: Boolean,
        ) {
            if (cssStylesheet == null) return
            closeActiveLeafBlockCss()
            val isBody = (tag == "body")
            val parent = containerCssStack.lastOrNull()
            val prevSibling = parent?.lastChildBlockTag ?: rootLastBlockTag
            val classes = splitClassTokens(attrs["class"])
            val id = attrs["id"]
            val inlineStyle = attrs["style"]
            val computed = cssStylesheet.resolve(
                tag = tag,
                classes = classes,
                id = id,
                inlineStyle = inlineStyle,
                prevSiblingTag = prevSibling,
            )

            if (isBody) {
                if (!isSelfClosing) {
                    val bodyAlign = computed.textAlign?.takeIf {
                        it == BlockTextAlign.CENTER || it == BlockTextAlign.RIGHT
                    }
                    val ownerId = if (computed.textTransform != null && computed.textTransform != CssTextTransform.NONE ||
                        computed.smallCaps == true ||
                        computed.textUnderline == true ||
                        computed.textStrikethrough == true
                    ) {
                        nextCssOwnerId++
                    } else {
                        0
                    }
                    if (ownerId != 0) {
                        pushBlockCssInlineSpans(
                            textTransform = computed.textTransform,
                            smallCaps = computed.smallCaps,
                            textUnderline = computed.textUnderline,
                            textStrikethrough = computed.textStrikethrough,
                            ownerId = ownerId,
                        )
                    }
                    val bodyOwnStyle = PublisherBlockStyle(
                        fontWeight = computed.fontWeight,
                        fontStyle = computed.fontStyle,
                        textAlign = bodyAlign,
                    ).takeUnless { it.isEmpty() }
                    containerCssStack.add(
                        ContainerCssFrame(
                            tag = tag,
                            ownerId = ownerId,
                            ownBlockStyle = bodyOwnStyle,
                            inheritedFontSizeScale = 1f,
                            inheritedFontWeight = computed.fontWeight,
                            inheritedFontStyle = computed.fontStyle,
                            inheritedTextAlign = bodyAlign,
                            inheritedTextTransform = computed.textTransform?.takeUnless { it == CssTextTransform.NONE },
                            inheritedSmallCaps = computed.smallCaps == true,
                            accumulatedMarginLeftEm = 0f,
                            accumulatedMarginRightEm = 0f,
                        ),
                    )
                    activeBlockPublisherStyle = bodyOwnStyle
                }
                return
            }

            val parentScale = parent?.inheritedFontSizeScale ?: 1f
            val combinedScale = if (computed.fontSizeScale != null) {
                (parentScale * computed.fontSizeScale).coerceIn(
                    EpubCssParser.MIN_TEXT_SIZE_SCALE,
                    EpubCssParser.MAX_TEXT_SIZE_SCALE,
                )
            } else {
                parentScale
            }
            val effectiveScale = combinedScale.takeUnless { it in 0.97f..1.03f }
            val effWeight = computed.fontWeight ?: parent?.inheritedFontWeight
            val effStyle = computed.fontStyle ?: parent?.inheritedFontStyle
            val isDifferentiated = tag in HEADING_TAGS ||
                tag == "blockquote" ||
                classes.isNotEmpty() ||
                !id.isNullOrBlank() ||
                !inlineStyle.isNullOrBlank() ||
                parent?.inheritedTextAlign != null ||
                effectiveScale != null
            val effAlign = when {
                computed.textAlign == BlockTextAlign.LEFT && !isDifferentiated -> null
                computed.textAlign != null -> computed.textAlign
                else -> parent?.inheritedTextAlign
            }
            val effMarginLeft = ((parent?.accumulatedMarginLeftEm ?: 0f) + (computed.marginLeftEm ?: 0f))
                .coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM)
            val effMarginRight = ((parent?.accumulatedMarginRightEm ?: 0f) + (computed.marginRightEm ?: 0f))
                .coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM)
            val blockStyle = PublisherBlockStyle(
                fontSizeScale = effectiveScale,
                fontWeight = effWeight,
                fontStyle = effStyle,
                textAlign = effAlign,
                marginTopEm = computed.marginTopEm,
                marginBottomEm = computed.marginBottomEm,
                marginLeftEm = effMarginLeft.takeIf { it > 0f || computed.marginLeftEm != null },
                marginRightEm = effMarginRight.takeIf { it > 0f || computed.marginRightEm != null },
                textIndentEm = computed.textIndentEm,
            ).takeUnless { it.isEmpty() }

            if (isSelfClosing) {
                if (parent != null) parent.lastChildBlockTag = tag else rootLastBlockTag = tag
                return
            }

            // Determine CSS inline-like effects (text-transform, small-caps, underline, strikethrough)
            val ownOrInheritedTransform = computed.textTransform?.takeUnless { it == CssTextTransform.NONE }
            val pushTransform = if (isContainer) {
                ownOrInheritedTransform
            } else {
                ownOrInheritedTransform?.takeIf { it != parent?.inheritedTextTransform }
            }
            val pushSmallCaps = if (isContainer) {
                computed.smallCaps == true
            } else {
                computed.smallCaps == true && parent?.inheritedSmallCaps != true
            }
            val needsInlineSpan = pushTransform != null ||
                pushSmallCaps ||
                computed.textUnderline == true ||
                computed.textStrikethrough == true
            val ownerId = if (needsInlineSpan) nextCssOwnerId++ else 0
            if (ownerId != 0) {
                pushBlockCssInlineSpans(
                    textTransform = pushTransform,
                    smallCaps = if (pushSmallCaps) true else null,
                    textUnderline = computed.textUnderline,
                    textStrikethrough = computed.textStrikethrough,
                    ownerId = ownerId,
                )
            }

            if (isContainer) {
                val containerTransform = when (computed.textTransform) {
                    CssTextTransform.NONE -> null
                    null -> parent?.inheritedTextTransform
                    else -> computed.textTransform
                }
                val containerSmallCaps = computed.smallCaps ?: (parent?.inheritedSmallCaps ?: false)
                containerCssStack.add(
                    ContainerCssFrame(
                        tag = tag,
                        ownerId = ownerId,
                        ownBlockStyle = blockStyle,
                        inheritedFontSizeScale = combinedScale,
                        inheritedFontWeight = effWeight,
                        inheritedFontStyle = effStyle,
                        inheritedTextAlign = effAlign,
                        inheritedTextTransform = containerTransform,
                        inheritedSmallCaps = containerSmallCaps,
                        accumulatedMarginLeftEm = effMarginLeft,
                        accumulatedMarginRightEm = effMarginRight,
                    ),
                )
                activeBlockPublisherStyle = blockStyle
            } else {
                activeLeafBlockCss = LeafCssEntry(tag = tag, ownerId = ownerId)
                activeBlockPublisherStyle = blockStyle
            }
        }

        fun closeCssContainerElement(tag: String) {
            if (cssStylesheet == null) return
            closeActiveLeafBlockCss()
            val matchIdx = containerCssStack.indexOfLast { it.tag == tag }
            if (matchIdx >= 0) {
                while (containerCssStack.size > matchIdx) {
                    val popped = containerCssStack.removeAt(containerCssStack.lastIndex)
                    closeCssOwnerSpans(popped.ownerId)
                }
                val newParent = containerCssStack.lastOrNull()
                if (tag != "body") {
                    if (newParent != null) {
                        newParent.lastChildBlockTag = tag
                    } else {
                        rootLastBlockTag = tag
                    }
                }
                activeBlockPublisherStyle = newParent?.ownBlockStyle
            }
        }

        fun openCssInlineElement(
            tag: String,
            attrs: Map<String, String>,
            semanticSkipMask: Int = 0,
        ) {
            if (cssStylesheet == null) return
            val classes = splitClassTokens(attrs["class"])
            val id = attrs["id"]
            val inlineStyle = attrs["style"]
            val computed = cssStylesheet.resolve(
                tag = tag,
                classes = classes,
                id = id,
                inlineStyle = inlineStyle,
                prevSiblingTag = null,
            )
            var ownerId = 0
            fun ensureOwnerId(): Int {
                if (ownerId == 0) ownerId = nextCssOwnerId++
                return ownerId
            }

            if (computed.fontWeight == CssFontWeight.BOLD && (semanticSkipMask and SKIP_SEMANTIC_BOLD) == 0) {
                pushInlineStyle(InlineStyle.BOLD, fromCss = true, ownerId = ensureOwnerId())
            }
            if (computed.fontStyle == CssFontStyle.ITALIC && (semanticSkipMask and SKIP_SEMANTIC_ITALIC) == 0) {
                pushInlineStyle(InlineStyle.ITALIC, fromCss = true, ownerId = ensureOwnerId())
            }
            if (computed.textUnderline == true && (semanticSkipMask and SKIP_SEMANTIC_UNDERLINE) == 0) {
                pushInlineStyle(InlineStyle.UNDERLINE, fromCss = true, ownerId = ensureOwnerId())
            }
            if (computed.textStrikethrough == true && (semanticSkipMask and SKIP_SEMANTIC_STRIKE) == 0) {
                pushInlineStyle(InlineStyle.STRIKETHROUGH, fromCss = true, ownerId = ensureOwnerId())
            }
            when (computed.textTransform) {
                CssTextTransform.UPPERCASE -> pushInlineStyle(InlineStyle.UPPERCASE, fromCss = true, ownerId = ensureOwnerId())
                CssTextTransform.LOWERCASE -> pushInlineStyle(InlineStyle.LOWERCASE, fromCss = true, ownerId = ensureOwnerId())
                CssTextTransform.CAPITALIZE -> pushInlineStyle(InlineStyle.CAPITALIZE, fromCss = true, ownerId = ensureOwnerId())
                CssTextTransform.NONE, null -> Unit
            }
            if (computed.smallCaps == true) {
                pushInlineStyle(InlineStyle.SMALL_CAPS, fromCss = true, ownerId = ensureOwnerId())
            }
            val scale = computed.fontSizeScale
            if (scale != null && scale !in 0.97f..1.03f && (semanticSkipMask and SKIP_SEMANTIC_FONT_SIZE) == 0) {
                pushInlineStyle(
                    style = InlineStyle.FONT_SIZE,
                    fromCss = true,
                    sizeScale = scale,
                    ownerId = ensureOwnerId(),
                )
            }
            inlineCssTagStack.add(InlineCssEntry(tag = tag, ownerId = ownerId))
        }

        fun closeCssInlineElement(tag: String) {
            if (cssStylesheet == null || inlineCssTagStack.isEmpty()) return
            val matchIdx = inlineCssTagStack.indexOfLast { it.tag == tag }
            if (matchIdx >= 0) {
                while (inlineCssTagStack.size > matchIdx) {
                    val popped = inlineCssTagStack.removeAt(inlineCssTagStack.lastIndex)
                    closeCssOwnerSpans(popped.ownerId)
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
                                if (!inTableCell && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                                    openCssBlockElement(
                                        tag = tag,
                                        attrs = token.attrs,
                                        isSelfClosing = token.isSelfClosing,
                                        isContainer = false,
                                    )
                                }
                            }
                            "body" -> {
                                if (!inTableCell && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                                    openCssBlockElement(
                                        tag = tag,
                                        attrs = token.attrs,
                                        isSelfClosing = token.isSelfClosing,
                                        isContainer = true,
                                    )
                                }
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
                                    openCssBlockElement(
                                        tag = tag,
                                        attrs = token.attrs,
                                        isSelfClosing = token.isSelfClosing,
                                        isContainer = tag in CSS_CONTAINER_TAGS,
                                    )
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
                                            openCssBlockElement(
                                                tag = tag,
                                                attrs = token.attrs,
                                                isSelfClosing = false,
                                                isContainer = true,
                                            )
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
                                closeActiveLeafBlockCss()
                                listStack.add(ListContext(ordered = false))
                            }
                            "ol" -> {
                                flushActiveBlock()
                                closeActiveLeafBlockCss()
                                val startNum = token.attrs["start"]?.toIntOrNull() ?: 1
                                listStack.add(ListContext(ordered = true, nextIndex = startNum - 1))
                            }
                            "li" -> {
                                flushActiveBlock()
                                closeActiveLeafBlockCss()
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
                                closeActiveLeafBlockCss()
                                preDepth++
                            }
                            "hr" -> {
                                flushActiveBlock()
                                closeActiveLeafBlockCss()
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
                                    openCssInlineElement(tag = tag, attrs = token.attrs)
                                }
                            }
                            "b", "strong" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.BOLD)
                                openCssInlineElement(tag = tag, attrs = token.attrs, semanticSkipMask = SKIP_SEMANTIC_BOLD)
                            }
                            "i", "em", "cite", "dfn" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.ITALIC)
                                openCssInlineElement(tag = tag, attrs = token.attrs, semanticSkipMask = SKIP_SEMANTIC_ITALIC)
                            }
                            "u", "ins" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.UNDERLINE)
                                openCssInlineElement(tag = tag, attrs = token.attrs, semanticSkipMask = SKIP_SEMANTIC_UNDERLINE)
                            }
                            "s", "del", "strike" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.STRIKETHROUGH)
                                openCssInlineElement(tag = tag, attrs = token.attrs, semanticSkipMask = SKIP_SEMANTIC_STRIKE)
                            }
                            "sup" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.SUPERSCRIPT)
                                openCssInlineElement(tag = tag, attrs = token.attrs, semanticSkipMask = SKIP_SEMANTIC_FONT_SIZE)
                            }
                            "sub" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.SUBSCRIPT)
                                openCssInlineElement(tag = tag, attrs = token.attrs, semanticSkipMask = SKIP_SEMANTIC_FONT_SIZE)
                            }
                            "small" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(
                                    style = InlineStyle.FONT_SIZE,
                                    fromCss = true,
                                    sizeScale = SMALL_TAG_SIZE_SCALE,
                                )
                                openCssInlineElement(tag = tag, attrs = token.attrs, semanticSkipMask = SKIP_SEMANTIC_FONT_SIZE)
                            }
                            "code", "kbd", "samp", "tt" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.CODE)
                                openCssInlineElement(tag = tag, attrs = token.attrs)
                            }
                            "span", "abbr", "q", "mark", "font" -> if (preDepth == 0 && !token.isSelfClosing) {
                                openCssInlineElement(tag = tag, attrs = token.attrs)
                            }
                        }
                    } else {
                        // Closing tag
                        when (tag) {
                            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                                flushActiveBlock()
                                activeBlockKind = ActiveBlockKind.PARAGRAPH
                                if (!inTableCell && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                                    closeActiveLeafBlockCss()
                                }
                            }
                            "body" -> {
                                if (!inTableCell && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                                    flushActiveBlock()
                                    closeCssContainerElement(tag)
                                }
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
                                    if (tag in CSS_CONTAINER_TAGS) {
                                        closeCssContainerElement(tag)
                                    } else {
                                        closeActiveLeafBlockCss()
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
                                    closeCssContainerElement(tag)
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
                                if (preDepth == 0) {
                                    if (openLinkStack.isNotEmpty()) {
                                        val opened = openLinkStack.removeAt(openLinkStack.lastIndex)
                                        val endPos = activeText.length
                                        if (opened.url != null &&
                                            endPos > opened.start &&
                                            closedLinks.size < MAX_SPANS_PER_BLOCK
                                        ) {
                                            closedLinks.add(InlineLinkSpan(opened.start, endPos, opened.url))
                                        }
                                    }
                                    closeCssInlineElement(tag)
                                }
                            }
                            "b", "strong" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.BOLD)
                                closeCssInlineElement(tag)
                            }
                            "i", "em", "cite", "dfn" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.ITALIC)
                                closeCssInlineElement(tag)
                            }
                            "u", "ins" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.UNDERLINE)
                                closeCssInlineElement(tag)
                            }
                            "s", "del", "strike" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.STRIKETHROUGH)
                                closeCssInlineElement(tag)
                            }
                            "sup" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.SUPERSCRIPT)
                                closeCssInlineElement(tag)
                            }
                            "sub" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.SUBSCRIPT)
                                closeCssInlineElement(tag)
                            }
                            "small" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.FONT_SIZE)
                                closeCssInlineElement(tag)
                            }
                            "code", "kbd", "samp", "tt" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.CODE)
                                closeCssInlineElement(tag)
                            }
                            "span", "abbr", "q", "mark", "font" -> if (preDepth == 0) {
                                closeCssInlineElement(tag)
                            }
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

    private fun decodedTitleAttr(attrs: Map<String, String>): String? =
        (attrs["title"] ?: attrs["aria-label"])?.let(HtmlEntities::decode)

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
        val fromCss: Boolean = false,
        val sizeScale: Float = 1f,
        val ownerId: Int = 0,
    )

    private class ContainerCssFrame(
        val tag: String,
        val ownerId: Int,
        val ownBlockStyle: PublisherBlockStyle?,
        val inheritedFontSizeScale: Float,
        val inheritedFontWeight: CssFontWeight?,
        val inheritedFontStyle: CssFontStyle?,
        val inheritedTextAlign: BlockTextAlign?,
        val inheritedTextTransform: CssTextTransform?,
        val inheritedSmallCaps: Boolean,
        val accumulatedMarginLeftEm: Float,
        val accumulatedMarginRightEm: Float,
        var lastChildBlockTag: String? = null,
    )

    private class LeafCssEntry(
        val tag: String,
        val ownerId: Int,
    )

    private class InlineCssEntry(
        val tag: String,
        val ownerId: Int,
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

    private class WpEmbedWrapper(
        var divDepth: Int,
        val startBlockIndex: Int,
        val startTocSize: Int,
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

    private const val SMALL_TAG_SIZE_SCALE = 0.82f
    private const val SKIP_SEMANTIC_BOLD = 1 shl 0
    private const val SKIP_SEMANTIC_ITALIC = 1 shl 1
    private const val SKIP_SEMANTIC_UNDERLINE = 1 shl 2
    private const val SKIP_SEMANTIC_STRIKE = 1 shl 3
    private const val SKIP_SEMANTIC_FONT_SIZE = 1 shl 4

    private val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val CSS_CONTAINER_TAGS = setOf("body", "div", "section", "article", "main", "header", "address", "blockquote")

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
