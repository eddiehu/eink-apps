package com.epod.reader.engine.html

import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.engine.html.HtmlBlockParser.ActiveBlockKind
import com.epod.reader.engine.html.HtmlBlockParser.AsideCaptureState
import com.epod.reader.engine.html.HtmlBlockParser.BLOCK_LEVEL_TAGS
import com.epod.reader.engine.html.HtmlBlockParser.FOOTNOTE_CONTAINER_TRACKED_TAGS
import com.epod.reader.engine.html.HtmlBlockParser.IGNORED_OR_EMBED_CONTAINER_TAGS
import com.epod.reader.engine.html.HtmlBlockParser.IGNORED_SUBTREE_TAGS
import com.epod.reader.engine.html.HtmlBlockParser.ListContext
import com.epod.reader.engine.html.HtmlBlockParser.MAX_AUX_TAG_STACK_DEPTH
import com.epod.reader.engine.html.HtmlBlockParser.OpenAnchorScope
import com.epod.reader.engine.html.HtmlBlockParser.OpenInternalLinkSpan
import com.epod.reader.engine.html.HtmlBlockParser.OpenLinkSpan
import com.epod.reader.engine.html.HtmlBlockParser.PendingInternalLink
import com.epod.reader.engine.html.HtmlBlockParser.SCOPE_TRACKED_TAGS
import com.epod.reader.engine.html.HtmlBlockParser.TABLE_STRUCTURE_TAGS
import com.epod.reader.engine.html.HtmlBlockParser.hasCaptionClassToken
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.detectSocialBlockquote
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.splitClassTokens
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.epod.reader.engine.epub.EpubCssStylesheet
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.model.charLength
import com.epod.reader.engine.table.HtmlTableParser

internal class HtmlBlockParseSession(
    private val html: String,
    internal val baseUrl: String? = null,
    internal val cssStylesheet: EpubCssStylesheet? = null,
    internal val chapterZipPath: String? = null,
    internal val imageResolver: ((String) -> ResolvedImageAsset?)? = null,
) {
    internal val blocks = ArrayList<DocBlock>()
    internal val rawAnchors = LinkedHashMap<String, AnchorPosition>()
    internal val headingsToc = ArrayList<TocEntry>()

    internal val baseHttpUrl: HttpUrl? = baseUrl?.let { resolveExternalHttpUrl(it)?.toHttpUrlOrNull() }
    internal val chapterDir: String = chapterZipPath?.let(EpubParser::parentZipDir).orEmpty()
    internal val rawInternalLinks = ArrayList<RawInternalLink>()
    internal val openAnchorScopes = ArrayList<OpenAnchorScope>()
    internal val anchorScopes = LinkedHashMap<String, AnchorBlockScope>()
    internal val footnoteContainerStack = ArrayList<Pair<String, Boolean>>()
    internal val footnoteContainerBlockIndices = HashSet<Int>()
    internal val openInlineAnchorStack = ArrayList<Pair<String, String>>()
    internal var asideCapture: AsideCaptureState? = null
    internal val asideFootnotes = LinkedHashMap<String, CapturedAsideFootnote>()

    internal val activeText = StringBuilder()
    internal val openInlineStack = ArrayList<OpenInlineSpan>()
    internal val closedSpans = ArrayList<OrderedInlineSpan>()
    internal var nextSpanSeq = 0
    internal val openLinkStack = ArrayList<OpenLinkSpan>()
    internal val closedLinks = ArrayList<InlineLinkSpan>()
    internal val openInternalLinkStack = ArrayList<OpenInternalLinkSpan>()
    internal val closedInternalLinks = ArrayList<PendingInternalLink>()
    internal val lastNormalizedInternalLinks = ArrayList<PendingInternalLink>()

    internal var activeBlockKind: ActiveBlockKind = ActiveBlockKind.PARAGRAPH
    internal var activeHeadingLevel = 1
    internal var blockquoteDepth = 0
    internal var nextQuoteGroupId = 0
    internal var currentQuoteGroupId = 0
    internal var preDepth = 0
    internal val preBuffer = StringBuilder()
    private val ignoredTagStack = ArrayList<String>()
    private val ignoredTagCounts = HashMap<String, Int>()

    internal val listStack = ArrayList<ListContext>()
    internal var figureDepth = 0
    internal var figcaptionDepth = 0
    internal val captionTagStack = ArrayList<Pair<String, Boolean>>()
    internal val captionTagCounts = HashMap<String, Int>()

    internal val cssCascade = HtmlCssCascadeTracker(
        cssStylesheet = cssStylesheet,
        activeText = activeText,
        openInlineStack = openInlineStack,
        closedSpans = closedSpans,
        nextSpanSeq = { nextSpanSeq++ },
    )

    internal val mediaAndSocial = HtmlMediaAndSocialCaptureHelper(this)
    internal val tableBridge = HtmlTableBridgeHelper(this)
    internal val inlineHelper = HtmlInlineTextHelper(this)

    private val tableParser: HtmlTableParser
        get() = tableBridge.tableParser

    internal fun pushIgnoredTag(tag: String) {
        if (ignoredTagStack.size < MAX_AUX_TAG_STACK_DEPTH) {
            ignoredTagStack.add(tag)
            incrementTagCount(ignoredTagCounts, tag)
        }
    }

    private fun popIgnoredTag(tag: String) {
        if ((ignoredTagCounts[tag] ?: 0) <= 0) return
        val matchIdx = ignoredTagStack.lastIndexOf(tag)
        if (matchIdx >= 0) {
            while (ignoredTagStack.size > matchIdx) {
                val removed = ignoredTagStack.removeAt(ignoredTagStack.lastIndex)
                decrementTagCount(ignoredTagCounts, removed)
            }
        }
    }

    internal fun targetBlocks(): ArrayList<DocBlock> =
        tableParser.activeCellBlocks() ?: asideCapture?.blocks ?: blocks

    private fun targetRawAnchors(): LinkedHashMap<String, AnchorPosition> =
        tableParser.activeCellAnchors() ?: asideCapture?.anchors ?: rawAnchors

    private fun targetOpenAnchorScopes(): ArrayList<OpenAnchorScope> =
        tableParser.activeCellOpenAnchorScopes() ?: asideCapture?.openAnchorScopes ?: openAnchorScopes

    private fun targetAnchorScopes(): LinkedHashMap<String, AnchorBlockScope> =
        tableParser.activeCellAnchorScopes() ?: asideCapture?.anchorScopes ?: anchorScopes

    private fun targetRawInternalLinks(): ArrayList<RawInternalLink> =
        tableParser.activeCellInternalLinks() ?: asideCapture?.internalLinks ?: rawInternalLinks

    internal fun isInsideFootnotesContainer(): Boolean =
        asideCapture?.let { it.isExplicitFootnote || it.footnoteContainerStack.any { f -> f.second } } == true ||
            footnoteContainerStack.any { it.second }

    private fun currentCharOffsetForAnchor(): Int =
        if (preDepth > 0) preBuffer.length else activeText.length

    internal fun recordAnchor(idValue: String?) {
        val clean = idValue?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val anchorsMap = targetRawAnchors()
        if (!anchorsMap.containsKey(clean)) {
            anchorsMap[clean] = AnchorPosition(
                blockIndex = targetBlocks().size,
                charOffset = currentCharOffsetForAnchor(),
            )
        }
    }

    internal fun pushAnchorScope(
        idValue: String?,
        tag: String,
        attrs: Map<String, String>,
    ) {
        val clean = idValue?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val scopes = targetOpenAnchorScopes()
        if (scopes.size >= MAX_AUX_TAG_STACK_DEPTH) return
        scopes.add(
            OpenAnchorScope(
                id = clean,
                tag = tag,
                startBlockIndex = targetBlocks().size,
                isExplicitFootnote = HtmlFootnoteExtractor.isExplicitFootnoteElement(attrs),
                insideFootnotesContainer = isInsideFootnotesContainer(),
            ),
        )
    }

    internal fun popAnchorScopesForTag(tag: String) {
        val scopes = targetOpenAnchorScopes()
        val matchIdx = scopes.indexOfLast { it.tag == tag }
        if (matchIdx < 0) return
        val endBlockIdx = targetBlocks().size
        val outScopes = targetAnchorScopes()
        while (scopes.size > matchIdx) {
            val popped = scopes.removeAt(scopes.lastIndex)
            if (!outScopes.containsKey(popped.id)) {
                outScopes[popped.id] = AnchorBlockScope(
                    startBlockIndex = popped.startBlockIndex,
                    endBlockIndexExclusive = endBlockIdx,
                    tag = popped.tag,
                    isExplicitFootnote = popped.isExplicitFootnote,
                    insideFootnotesContainer = popped.insideFootnotesContainer,
                )
            }
        }
    }

    internal fun currentEnclosingListDepth(): Int {
        val enclosingListIdx = listStack.indexOfLast { it.openedAtBlockquoteDepth < blockquoteDepth }
        if (enclosingListIdx < 0) return -1
        val enclosingList = listStack[enclosingListIdx]
        val outerQuoteListIdx = listStack.indexOfLast {
            it.openedAtBlockquoteDepth < enclosingList.openedAtBlockquoteDepth
        }
        return (enclosingListIdx - (outerQuoteListIdx + 1)).coerceAtLeast(0)
    }

    internal fun flushActiveBlock() {
        if (mediaAndSocial.inSocialTableCell || tableParser.isInsideNonCellTableGap) {
            activeText.setLength(0)
            closedSpans.clear()
            closedLinks.clear()
            closedInternalLinks.clear()
            return
        }
        if (preDepth > 0) return
        val rawRich = inlineHelper.buildNormalizedRichText() ?: return
        var rich = rawRich
        var pendingInternal = if (lastNormalizedInternalLinks.isEmpty()) {
            emptyList()
        } else {
            val copy = ArrayList(lastNormalizedInternalLinks)
            lastNormalizedInternalLinks.clear()
            copy
        }

        if (tableParser.hasActiveCell) {
            if (!tableParser.canAddBlockToActiveCell()) {
                if (activeBlockKind == ActiveBlockKind.HEADING) {
                    activeBlockKind = ActiveBlockKind.PARAGRAPH
                }
                return
            }
            val remChars = tableParser.remainingCharBudget()
            if (rich.length > remChars) {
                if (remChars <= 0) {
                    tableParser.recordCellBlockChars(1)
                    if (activeBlockKind == ActiveBlockKind.HEADING) {
                        activeBlockKind = ActiveBlockKind.PARAGRAPH
                    }
                    return
                }
                val trimmedPlain = rich.plainText.substring(0, remChars)
                rich = RichText(
                    plainText = trimmedPlain,
                    spans = rich.spans.mapNotNull { sp ->
                        val e = sp.end.coerceAtMost(remChars)
                        if (e > sp.start) sp.copy(end = e) else null
                    },
                    links = rich.links.mapNotNull { lk ->
                        val e = lk.end.coerceAtMost(remChars)
                        if (e > lk.start) lk.copy(end = e) else null
                    },
                )
                pendingInternal = pendingInternal.mapNotNull { lk ->
                    val e = lk.end.coerceAtMost(remChars)
                    if (e > lk.start) lk.copy(end = e) else null
                }
            }
            tableParser.recordCellBlockChars(rich.length)
        }

        if (mediaAndSocial.tryCaptureSocialBlock(rich)) {
            return
        }

        val isCaption = figcaptionDepth > 0 ||
            captionTagStack.any { it.second } ||
            (
                figureDepth > 0 &&
                    blockquoteDepth == 0 &&
                    captionTagStack.any { it.first == "p" } &&
                    targetBlocks().lastOrNull() is DocBlock.ImageBlock
                )

        val blockPubStyle = cssCascade.activeBlockPublisherStyle?.takeUnless { it.isEmpty() }
        val currentAside = asideCapture
        val outBlocks = targetBlocks()
        val addedBlockIdx = outBlocks.size

        if (currentAside != null && !tableParser.hasActiveCell && outBlocks.size >= HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
            if (activeBlockKind == ActiveBlockKind.HEADING) {
                activeBlockKind = ActiveBlockKind.PARAGRAPH
            }
            return
        }

        val topList = listStack.lastOrNull()
        val isActiveListItem = if (topList != null) {
            blockquoteDepth <= topList.openedAtBlockquoteDepth
        } else {
            activeBlockKind == ActiveBlockKind.LIST_ITEM
        }
        val blockQuoteGroupId = if (blockquoteDepth > 0) currentQuoteGroupId else 0
        when {
            activeBlockKind == ActiveBlockKind.HEADING -> {
                val level = activeHeadingLevel.coerceIn(1, 6)
                outBlocks.add(
                    DocBlock.Heading(
                        level = level,
                        text = rich,
                        publisherStyle = blockPubStyle,
                        quoteGroupId = blockQuoteGroupId,
                    ),
                )
                if (tableParser.hasActiveCell && level <= 3) {
                    tableParser.activeCellTocEntries()?.add(
                        TocEntry(
                            title = rich.plainText.replace('\n', ' ').trim(),
                            blockIndex = addedBlockIdx,
                            charOffset = 0,
                            depth = (level - 1).coerceAtLeast(0),
                        ),
                    )
                } else if (currentAside == null && !tableParser.isInsideTable && level <= 3) {
                    headingsToc.add(
                        TocEntry(
                            title = rich.plainText.replace('\n', ' ').trim(),
                            blockIndex = addedBlockIdx,
                            charOffset = 0,
                            depth = (level - 1).coerceAtLeast(0),
                        ),
                    )
                }
            }
            isActiveListItem -> {
                val ctx = topList
                val prefix = when {
                    ctx == null -> "•"
                    !ctx.prefixConsumed -> {
                        ctx.prefixConsumed = true
                        ctx.currentPrefix
                    }
                    else -> ""
                }
                val listDepthBase = listStack.indexOfLast { it.openedAtBlockquoteDepth < blockquoteDepth } + 1
                val depth = (listStack.size - listDepthBase - 1).coerceAtLeast(0)
                outBlocks.add(
                    DocBlock.ListItem(
                        prefix = prefix,
                        text = rich,
                        depth = depth,
                        quoteGroupId = blockQuoteGroupId,
                        publisherStyle = if (blockquoteDepth > 0) blockPubStyle else null,
                    ),
                )
            }
            isCaption -> {
                val italicSpans = buildList {
                    add(InlineStyleSpan(0, rich.length, InlineStyle.ITALIC))
                    addAll(rich.spans)
                }
                outBlocks.add(
                    DocBlock.Paragraph(
                        text = RichText(rich.plainText, mergeAdjacentSpans(italicSpans), rich.links),
                        isCaption = true,
                    ),
                )
            }
            blockquoteDepth > 0 -> {
                outBlocks.add(
                    DocBlock.Blockquote(
                        text = rich,
                        quoteGroupId = currentQuoteGroupId,
                        publisherStyle = blockPubStyle,
                        listDepth = currentEnclosingListDepth(),
                    ),
                )
            }
            else -> {
                outBlocks.add(DocBlock.Paragraph(text = rich, publisherStyle = blockPubStyle))
            }
        }
        if (currentAside == null && !tableParser.isInsideTable && footnoteContainerStack.any { it.second }) {
            footnoteContainerBlockIndices.add(addedBlockIdx)
        }
        if (pendingInternal.isNotEmpty()) {
            val outLinks = targetRawInternalLinks()
            for (lk in pendingInternal) {
                outLinks.add(lk.toRawInternalLink(addedBlockIdx))
            }
        }
        if (activeBlockKind == ActiveBlockKind.HEADING) {
            activeBlockKind = ActiveBlockKind.PARAGRAPH
        }
    }

    internal fun flushPreBlock() {
        var code = preBuffer.toString().replace("\r\n", "\n").replace('\r', '\n')
        preBuffer.setLength(0)
        if (tableParser.isInsideNonCellTableGap) return
        if (code.startsWith("\n")) code = code.substring(1)
        if (code.endsWith("\n")) code = code.substring(0, code.length - 1)
        if (code.isNotBlank()) {
            if (mediaAndSocial.tryCaptureSocialPreBlock(code)) {
                return
            }
            if (tableParser.hasActiveCell) {
                if (!tableParser.canAddBlockToActiveCell()) return
                val rem = tableParser.remainingCharBudget()
                if (rem <= 0) {
                    tableParser.recordCellBlockChars(1)
                    return
                }
                if (code.length > rem) {
                    code = code.substring(0, rem)
                }
                tableParser.recordCellBlockChars(code.length)
            }
            val outBlocks = targetBlocks()
            if (tableParser.hasActiveCell || asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
                outBlocks.add(DocBlock.CodeBlock(code))
            }
        }
    }

    private fun finalizeAsideCapture(capture: AsideCaptureState) {
        if (capture.openAnchorScopes.isNotEmpty()) {
            val endIdx = capture.blocks.size
            while (capture.openAnchorScopes.isNotEmpty()) {
                val popped = capture.openAnchorScopes.removeAt(capture.openAnchorScopes.lastIndex)
                if (!capture.anchorScopes.containsKey(popped.id)) {
                    capture.anchorScopes[popped.id] = AnchorBlockScope(
                        startBlockIndex = popped.startBlockIndex,
                        endBlockIndexExclusive = endIdx,
                        tag = popped.tag,
                        isExplicitFootnote = popped.isExplicitFootnote,
                        insideFootnotesContainer = popped.insideFootnotesContainer,
                    )
                }
            }
        }
        if (capture.blocks.isEmpty()) return
        if (asideFootnotes.size >= HtmlFootnoteExtractor.MAX_FOOTNOTES_PER_DOC) return

        val rootId = capture.rootId
        if (rootId != null && !asideFootnotes.containsKey(rootId)) {
            val capBlocks = capture.blocks.take(HtmlFootnoteExtractor.MAX_FOOTNOTE_BLOCKS)
            val capLinks = capture.internalLinks.filter { it.blockIndex < capBlocks.size }
            asideFootnotes[rootId] = CapturedAsideFootnote(
                id = rootId,
                blocks = capBlocks,
                internalLinks = capLinks,
                isExplicitFootnote = capture.isExplicitFootnote,
            )
        }
        for ((scopedId, scope) in capture.anchorScopes) {
            if (asideFootnotes.size >= HtmlFootnoteExtractor.MAX_FOOTNOTES_PER_DOC) break
            if (asideFootnotes.containsKey(scopedId)) continue
            val start = scope.startBlockIndex.coerceAtLeast(0)
            val end = scope.endBlockIndexExclusive.coerceIn(
                start,
                minOf(capture.blocks.size, start + HtmlFootnoteExtractor.MAX_FOOTNOTE_BLOCKS),
            )
            if (end <= start) continue
            val subBlocks = capture.blocks.subList(start, end).toList()
            val subLinks = capture.internalLinks.mapNotNull { lk ->
                if (lk.blockIndex in start until end) {
                    lk.copy(blockIndex = lk.blockIndex - start)
                } else {
                    null
                }
            }
            asideFootnotes[scopedId] = CapturedAsideFootnote(
                id = scopedId,
                blocks = subBlocks,
                internalLinks = subLinks,
                isExplicitFootnote = scope.isExplicitFootnote || capture.isExplicitFootnote,
            )
        }
        for ((anchorId, pos) in capture.anchors) {
            if (asideFootnotes.size >= HtmlFootnoteExtractor.MAX_FOOTNOTES_PER_DOC) break
            if (asideFootnotes.containsKey(anchorId)) continue
            if (pos.blockIndex !in capture.blocks.indices) continue
            val blk = capture.blocks[pos.blockIndex]
            val subLinks = capture.internalLinks.mapNotNull { lk ->
                if (lk.blockIndex == pos.blockIndex) lk.copy(blockIndex = 0) else null
            }
            asideFootnotes[anchorId] = CapturedAsideFootnote(
                id = anchorId,
                blocks = listOf(blk),
                internalLinks = subLinks,
                isExplicitFootnote = capture.isExplicitFootnote,
            )
        }
    }

    fun parse(): HtmlParseResult {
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
                    if (ignoredTagStack.isEmpty() && mediaAndSocial.mediaElementDepth == 0 && mediaAndSocial.ignoredWrapperDivDepth == 0) {
                        inlineHelper.appendDecodedText(HtmlEntities.decode(token.text))
                    }
                }
                is MarkupToken.CData -> {
                    if (ignoredTagStack.isEmpty() && mediaAndSocial.mediaElementDepth == 0 && mediaAndSocial.ignoredWrapperDivDepth == 0) {
                        inlineHelper.appendDecodedText(token.content)
                    }
                }
                is MarkupToken.Tag -> handleTagToken(token)
            }
        }
        return finalizeParsing()
    }

    private fun handleTagToken(token: MarkupToken.Tag) {
        val tag = token.localName
        if (handleIgnoredOrMediaContainerTag(token, tag)) {
            return
        }
        if (!token.isClosing) {
            handleOpenTag(token, tag)
        } else {
            handleCloseTag(tag)
        }
    }

    private fun handleIgnoredOrMediaContainerTag(token: MarkupToken.Tag, tag: String): Boolean {
        if (ignoredTagStack.isNotEmpty()) {
            if (token.isClosing) {
                popIgnoredTag(tag)
            } else if (!token.isSelfClosing && tag in IGNORED_OR_EMBED_CONTAINER_TAGS) {
                pushIgnoredTag(tag)
            }
            return true
        }
        return mediaAndSocial.handleMediaOrWrapperDivTag(token, tag)
    }

    private fun handleOpenTag(token: MarkupToken.Tag, tag: String) {
        if (handleOpenEmbedOrAsideOrIgnoredTag(token, tag)) {
            return
        }

        // Record anchor id/name on opening/self-closing element (table tags handle anchors after opening their own buffers)
        val idAttr = token.attrs["id"] ?: token.attrs["name"]
        val isTableStructureTag = !mediaAndSocial.inSocialTable && tag in TABLE_STRUCTURE_TAGS
        if (!isTableStructureTag && !tableParser.isInsideNonCellTableGap) {
            recordOpenElementAnchorAndFootnoteContainer(token, tag, idAttr)
        }

        if (!mediaAndSocial.inSocialTable && tableParser.isInsideNonCellTableGap && tag !in TABLE_STRUCTURE_TAGS) {
            return
        }

        when (tag) {
            "h1", "h2", "h3", "h4", "h5", "h6",
            "body",
            "p", "div", "section", "article", "main", "header", "address", "dd", "dt",
            "blockquote", "ul", "ol", "li", "pre", "hr", "br", "figure", "figcaption",
            -> handleOpenBlockTag(token, tag)

            "img", "image" -> mediaAndSocial.handleOpenImageTag(token)
            "picture" -> mediaAndSocial.handleOpenPictureTag(token)
            "source" -> mediaAndSocial.handleOpenSourceTag(token)
            "video" -> mediaAndSocial.handleOpenVideoTag(token)
            "audio" -> mediaAndSocial.handleOpenAudioTag(token)

            "table", "colgroup", "col", "thead", "tbody", "tfoot", "tr", "caption", "th", "td" ->
                tableBridge.handleOpenTableTag(token, tag, idAttr)

            "a", "b", "strong", "i", "em", "cite", "dfn", "u", "ins", "s", "del", "strike",
            "sup", "sub", "small", "code", "kbd", "samp", "tt", "span", "abbr", "q", "mark", "font",
            -> inlineHelper.handleOpenInlineTag(token, tag, idAttr)
        }
    }

    private fun handleOpenEmbedOrAsideOrIgnoredTag(token: MarkupToken.Tag, tag: String): Boolean {
        if (mediaAndSocial.handleOpenIframeOrLiteEmbed(token, tag)) {
            return true
        }
        if (tag == "aside") {
            handleOpenAsideTag(token)
            return true
        }
        if (tag in IGNORED_SUBTREE_TAGS) {
            flushActiveBlock()
            if (!token.isSelfClosing) {
                pushIgnoredTag(tag)
            }
            return true
        }
        return false
    }

    private fun handleOpenAsideTag(token: MarkupToken.Tag) {
        if (asideCapture != null && !tableParser.isInsideTable) {
            flushActiveBlock()
            if (!token.isSelfClosing) {
                asideCapture!!.depth++
                val asideId = token.attrs["id"] ?: token.attrs["name"]
                pushAnchorScope(asideId, "aside", token.attrs)
                recordAnchor(asideId)
            }
        } else if (preDepth == 0 &&
            !tableParser.isInsideTable &&
            !mediaAndSocial.isCapturingSocial &&
            HtmlFootnoteExtractor.isFootnoteAside(
                attrs = token.attrs,
                captureAnyIdAside = chapterZipPath != null,
            )
        ) {
            flushActiveBlock()
            cssCascade.closeActiveLeafBlockCss()
            if (!token.isSelfClosing) {
                val rootId = (token.attrs["id"] ?: token.attrs["name"])
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val explicitFn = HtmlFootnoteExtractor.isExplicitFootnoteElement(token.attrs)
                asideCapture = AsideCaptureState(
                    rootId = rootId,
                    isExplicitFootnote = explicitFn,
                ).apply {
                    if (HtmlFootnoteExtractor.isFootnotesContainer("aside", token.attrs)) {
                        footnoteContainerStack.add("aside" to true)
                    }
                }
            }
        } else {
            flushActiveBlock()
            cssCascade.closeActiveLeafBlockCss()
            if (!token.isSelfClosing) {
                pushIgnoredTag("aside")
            }
        }
    }

    private fun recordOpenElementAnchorAndFootnoteContainer(
        token: MarkupToken.Tag,
        tag: String,
        idAttr: String?,
    ) {
        val willOpenAnchorScope = !token.isSelfClosing &&
            idAttr != null &&
            tag in SCOPE_TRACKED_TAGS &&
            preDepth == 0 &&
            !mediaAndSocial.isCapturingSocial
        if (idAttr != null &&
            (tag in BLOCK_LEVEL_TAGS || willOpenAnchorScope) &&
            preDepth == 0
        ) {
            flushActiveBlock()
        }
        if (tag == "p" && preDepth == 0 && !mediaAndSocial.isCapturingSocial) {
            if (targetOpenAnchorScopes().lastOrNull()?.tag == "p") {
                flushActiveBlock()
                popAnchorScopesForTag("p")
            }
        }
        recordAnchor(idAttr)
        if (willOpenAnchorScope) {
            pushAnchorScope(idAttr, tag, token.attrs)
        }
        if (!token.isSelfClosing &&
            tag in FOOTNOTE_CONTAINER_TRACKED_TAGS &&
            preDepth == 0 &&
            !tableParser.isInsideTable &&
            !mediaAndSocial.isCapturingSocial
        ) {
            val isFnContainer = HtmlFootnoteExtractor.isFootnotesContainer(tag, token.attrs)
            val targetStack = asideCapture?.footnoteContainerStack ?: footnoteContainerStack
            if (targetStack.size < MAX_AUX_TAG_STACK_DEPTH) {
                targetStack.add(tag to isFnContainer)
            }
        }
    }

    private fun handleOpenBlockTag(token: MarkupToken.Tag, tag: String) {
        when (tag) {
            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    activeBlockKind = ActiveBlockKind.HEADING
                    activeHeadingLevel = tag[1].digitToIntOrNull() ?: 2
                    if (preDepth == 0 && !mediaAndSocial.isCapturingSocial) {
                        cssCascade.openCssBlockElement(
                            tag = tag,
                            attrs = token.attrs,
                            isSelfClosing = token.isSelfClosing,
                            isContainer = false,
                        )
                    }
                }
            }
            "body" -> {
                if (!tableParser.isInsideTable && preDepth == 0 && !mediaAndSocial.isCapturingSocial) {
                    cssCascade.openCssBlockElement(
                        tag = tag,
                        attrs = token.attrs,
                        isSelfClosing = token.isSelfClosing,
                        isContainer = true,
                    )
                }
            }
            "p", "div", "section", "article", "main", "header", "address", "dd", "dt" -> {
                handleOpenContainerOrParagraphTag(token, tag)
            }
            "blockquote" -> {
                handleOpenBlockquoteTag(token)
            }
            "ul" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    cssCascade.closeActiveLeafBlockCss()
                    listStack.add(
                        ListContext(
                            ordered = false,
                            openedAtBlockquoteDepth = blockquoteDepth,
                        ),
                    )
                }
            }
            "ol" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    cssCascade.closeActiveLeafBlockCss()
                    val startNum = token.attrs["start"]?.toIntOrNull() ?: 1
                    listStack.add(
                        ListContext(
                            ordered = true,
                            nextIndex = startNum - 1,
                            openedAtBlockquoteDepth = blockquoteDepth,
                        ),
                    )
                }
            }
            "li" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    cssCascade.closeActiveLeafBlockCss()
                    val top = listStack.lastOrNull()
                    if (top != null && top.openedAtBlockquoteDepth >= blockquoteDepth) {
                        top.advanceItem()
                    } else {
                        listStack.add(
                            ListContext(
                                ordered = false,
                                openedAtBlockquoteDepth = blockquoteDepth,
                            ).also { it.advanceItem() },
                        )
                    }
                    activeBlockKind = ActiveBlockKind.LIST_ITEM
                }
            }
            "pre" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    cssCascade.closeActiveLeafBlockCss()
                    preDepth++
                }
            }
            "hr" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    cssCascade.closeActiveLeafBlockCss()
                    if (!mediaAndSocial.isCapturingSocial) {
                        val outBlocks = targetBlocks()
                        if (tableParser.hasActiveCell) {
                            if (tableParser.canAddBlockToActiveCell()) {
                                outBlocks.add(DocBlock.HorizontalRule)
                            }
                        } else if (asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
                            outBlocks.add(DocBlock.HorizontalRule)
                        }
                    }
                }
            }
            "br" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    if (preDepth > 0) {
                        preBuffer.append('\n')
                    } else if (activeText.isNotEmpty()) {
                        var scanIdx = activeText.length - 1
                        while (scanIdx >= 0 && (activeText[scanIdx] == ' ' || activeText[scanIdx] == '\u00A0')) {
                            scanIdx--
                        }
                        if (scanIdx >= 0 && activeText[scanIdx] == '\n') {
                            if (!mediaAndSocial.inSocialTableCell && activeBlockKind != ActiveBlockKind.HEADING) {
                                activeText.setLength(scanIdx)
                                flushActiveBlock()
                            }
                        } else if (activeText[activeText.length - 1] == ' ') {
                            activeText.setCharAt(activeText.length - 1, '\n')
                        } else {
                            activeText.append('\n')
                        }
                    }
                }
            }
            "figure" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    if (!mediaAndSocial.isCapturingSocial) {
                        if (!token.isSelfClosing) {
                            figureDepth++
                        }
                        if (preDepth == 0) {
                            cssCascade.openCssBlockElement(
                                tag = "figure",
                                attrs = token.attrs,
                                isSelfClosing = token.isSelfClosing,
                                isContainer = true,
                            )
                        }
                    }
                }
            }
            "figcaption" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    if (!token.isSelfClosing && !mediaAndSocial.isCapturingSocial) {
                        figcaptionDepth++
                    }
                }
            }
        }
    }

    private fun handleOpenContainerOrParagraphTag(token: MarkupToken.Tag, tag: String) {
        if (tableParser.isInsideNonCellTableGap || preDepth != 0) return
        flushActiveBlock()
        if (listStack.isEmpty() || blockquoteDepth > listStack.last().openedAtBlockquoteDepth) {
            activeBlockKind = ActiveBlockKind.PARAGRAPH
        }
        val activeSubstack = mediaAndSocial.substackTweetCapture
        if (activeSubstack != null) {
            if (tag == "p" && !token.isSelfClosing) {
                activeSubstack.inParagraphTag = true
            } else if (tag == "div" && !token.isSelfClosing) {
                activeSubstack.divDepth++
            }
            return
        }
        if (mediaAndSocial.socialCapture != null) {
            return
        }
        if (tag == "div" && !tableParser.isInsideTable) {
            val classes = splitClassTokens(token.attrs["class"])
            if (mediaAndSocial.tryHandleOpenEmbedDiv(token, classes)) {
                return
            }
        }
        if ((tag == "p" || tag == "div") && !token.isSelfClosing) {
            if (tag == "p" && captionTagStack.lastOrNull()?.first == "p") {
                val popped = captionTagStack.removeAt(captionTagStack.lastIndex)
                decrementTagCount(captionTagCounts, popped.first)
            }
            if (captionTagStack.size < MAX_AUX_TAG_STACK_DEPTH) {
                captionTagStack.add(tag to hasCaptionClassToken(token.attrs["class"]))
                incrementTagCount(captionTagCounts, tag)
            }
        }
        cssCascade.openCssBlockElement(
            tag = tag,
            attrs = token.attrs,
            isSelfClosing = token.isSelfClosing,
            isContainer = tag in HtmlCssCascadeTracker.CSS_CONTAINER_TAGS,
        )
    }

    private fun handleOpenBlockquoteTag(token: MarkupToken.Tag) {
        if (tableParser.isInsideNonCellTableGap) return
        flushActiveBlock()
        if (token.isSelfClosing) return
        val activeSocial = mediaAndSocial.socialCapture
        if (activeSocial != null) {
            activeSocial.depth++
        } else if (mediaAndSocial.substackTweetCapture == null && preDepth == 0 && !tableParser.isInsideTable) {
            val candidate = detectSocialBlockquote(token.attrs)
            if (candidate != null) {
                mediaAndSocial.socialCapture = candidate
            } else {
                if (blockquoteDepth == 0) {
                    nextQuoteGroupId++
                    currentQuoteGroupId = nextQuoteGroupId
                }
                blockquoteDepth++
                cssCascade.openCssBlockElement(
                    tag = "blockquote",
                    attrs = token.attrs,
                    isSelfClosing = false,
                    isContainer = true,
                )
            }
        } else if (mediaAndSocial.substackTweetCapture == null) {
            if (blockquoteDepth == 0) {
                nextQuoteGroupId++
                currentQuoteGroupId = nextQuoteGroupId
            }
            blockquoteDepth++
            if (preDepth == 0) {
                cssCascade.openCssBlockElement(
                    tag = "blockquote",
                    attrs = token.attrs,
                    isSelfClosing = false,
                    isContainer = true,
                )
            }
        }
    }

    private fun handleCloseTag(tag: String) {
        if (!mediaAndSocial.inSocialTable && tableParser.isInsideNonCellTableGap && tag !in TABLE_STRUCTURE_TAGS) {
            return
        }

        when (tag) {
            "aside", "h1", "h2", "h3", "h4", "h5", "h6", "body",
            "p", "div", "section", "article", "main", "header", "address", "dd", "dt",
            "figure", "figcaption", "blockquote", "ul", "ol", "li", "pre",
            -> handleCloseBlockTag(tag)

            "th", "td", "caption", "tr", "thead", "tbody", "tfoot", "colgroup", "table" ->
                tableBridge.handleCloseTableTag(tag)

            "picture" -> mediaAndSocial.handleClosePictureTag()

            "a", "b", "strong", "i", "em", "cite", "dfn", "u", "ins", "s", "del", "strike",
            "sup", "sub", "small", "code", "kbd", "samp", "tt", "span", "abbr", "q", "mark", "font",
            -> inlineHelper.handleCloseInlineTag(tag)
        }
    }

    private fun handleCloseBlockTag(tag: String) {
        when (tag) {
            "aside" -> {
                val curAside = asideCapture
                if (curAside != null) {
                    flushActiveBlock()
                    cssCascade.closeActiveLeafBlockCss()
                    popAnchorScopesForTag("aside")
                    curAside.depth--
                    if (curAside.depth <= 0) {
                        asideCapture = null
                        finalizeAsideCapture(curAside)
                    }
                }
            }
            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                if (!tableParser.isInsideNonCellTableGap) {
                    flushActiveBlock()
                    activeBlockKind = ActiveBlockKind.PARAGRAPH
                    if (preDepth == 0 && !mediaAndSocial.isCapturingSocial) {
                        cssCascade.closeActiveLeafBlockCss()
                    }
                }
            }
            "body" -> {
                if (!tableParser.isInsideTable && preDepth == 0 && !mediaAndSocial.isCapturingSocial) {
                    flushActiveBlock()
                    cssCascade.closeCssContainerElement(tag)
                }
            }
            "p", "div", "section", "article", "main", "header", "address", "dd", "dt" -> {
                if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
                    flushActiveBlock()
                    if (!mediaAndSocial.isCapturingSocial) {
                        popAnchorScopesForTag(tag)
                        if (tag in FOOTNOTE_CONTAINER_TRACKED_TAGS && !tableParser.isInsideTable) {
                            val targetStack = asideCapture?.footnoteContainerStack ?: footnoteContainerStack
                            val matchIdx = targetStack.indexOfLast { it.first == tag }
                            if (matchIdx >= 0) {
                                while (targetStack.size > matchIdx) {
                                    targetStack.removeAt(targetStack.lastIndex)
                                }
                            }
                        }
                    }
                    val activeSubstack = mediaAndSocial.substackTweetCapture
                    if (activeSubstack != null) {
                        if (tag == "p") {
                            activeSubstack.inParagraphTag = false
                        } else if (tag == "div") {
                            activeSubstack.divDepth--
                            if (activeSubstack.divDepth <= 0) {
                                mediaAndSocial.substackTweetCapture = null
                                mediaAndSocial.finalizeSubstackTweet(activeSubstack)
                            }
                        }
                        return
                    }
                    if (mediaAndSocial.socialCapture != null) {
                        return
                    }
                    if ((tag == "p" || tag == "div") && (captionTagCounts[tag] ?: 0) > 0) {
                        val matchIdx = captionTagStack.indexOfLast { it.first == tag }
                        if (matchIdx >= 0) {
                            while (captionTagStack.size > matchIdx) {
                                val popped = captionTagStack.removeAt(captionTagStack.lastIndex)
                                decrementTagCount(captionTagCounts, popped.first)
                            }
                        }
                    }
                    if (tag == "div" && asideCapture == null && !tableParser.isInsideTable) {
                        val wrapper = mediaAndSocial.wpEmbedWrapper
                        if (wrapper != null) {
                            wrapper.divDepth--
                            if (wrapper.divDepth <= 0) {
                                mediaAndSocial.wpEmbedWrapper = null
                                mediaAndSocial.tryConvertWpEmbedWrapper(wrapper)
                            }
                        }
                    }
                    if (tag in HtmlCssCascadeTracker.CSS_CONTAINER_TAGS) {
                        cssCascade.closeCssContainerElement(tag)
                    } else {
                        cssCascade.closeActiveLeafBlockCss()
                    }
                }
            }
            "figure" -> {
                if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
                    flushActiveBlock()
                }
                if (!mediaAndSocial.isCapturingSocial) {
                    figureDepth = (figureDepth - 1).coerceAtLeast(0)
                    if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
                        cssCascade.closeCssContainerElement("figure")
                    }
                }
            }
            "figcaption" -> {
                flushActiveBlock()
                if (!mediaAndSocial.isCapturingSocial) {
                    figcaptionDepth = (figcaptionDepth - 1).coerceAtLeast(0)
                }
            }
            "blockquote" -> {
                flushActiveBlock()
                val activeSocial = mediaAndSocial.socialCapture
                if (activeSocial != null) {
                    activeSocial.depth--
                    if (activeSocial.depth <= 0) {
                        mediaAndSocial.socialCapture = null
                        mediaAndSocial.finalizeSocialBlockquote(activeSocial)
                    }
                } else if (mediaAndSocial.substackTweetCapture == null) {
                    popAnchorScopesForTag(tag)
                    blockquoteDepth = (blockquoteDepth - 1).coerceAtLeast(0)
                    if (blockquoteDepth == 0) {
                        currentQuoteGroupId = 0
                    }
                    while (listStack.isNotEmpty() && listStack.last().openedAtBlockquoteDepth > blockquoteDepth) {
                        listStack.removeAt(listStack.lastIndex)
                    }
                    activeBlockKind = if (listStack.isNotEmpty() &&
                        blockquoteDepth <= listStack.last().openedAtBlockquoteDepth
                    ) {
                        ActiveBlockKind.LIST_ITEM
                    } else {
                        ActiveBlockKind.PARAGRAPH
                    }
                    cssCascade.closeCssContainerElement(tag)
                }
            }
            "ul", "ol" -> {
                flushActiveBlock()
                val targetStack = asideCapture?.footnoteContainerStack ?: footnoteContainerStack
                val matchIdx = targetStack.indexOfLast { it.first == tag }
                if (matchIdx >= 0) {
                    while (targetStack.size > matchIdx) {
                        targetStack.removeAt(targetStack.lastIndex)
                    }
                }
                if (listStack.isNotEmpty()) {
                    listStack.removeAt(listStack.lastIndex)
                }
                activeBlockKind = if (listStack.isNotEmpty() &&
                    blockquoteDepth <= listStack.last().openedAtBlockquoteDepth
                ) {
                    ActiveBlockKind.LIST_ITEM
                } else {
                    ActiveBlockKind.PARAGRAPH
                }
            }
            "li" -> {
                flushActiveBlock()
                popAnchorScopesForTag(tag)
                activeBlockKind = if (listStack.isNotEmpty() &&
                    blockquoteDepth <= listStack.last().openedAtBlockquoteDepth
                ) {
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
        }
    }

    private fun finalizeParsing(): HtmlParseResult {
        if (mediaAndSocial.inSocialTable) {
            mediaAndSocial.flushSocialTableRow()
            mediaAndSocial.inSocialTable = false
        }
        while (tableParser.isInsideTable) {
            tableBridge.closeActiveTable(forceAtEof = true)
        }
        if (preDepth > 0) {
            preDepth = 0
            flushPreBlock()
        }
        flushActiveBlock()
        asideCapture?.let { pendingAside ->
            asideCapture = null
            finalizeAsideCapture(pendingAside)
        }
        if (openAnchorScopes.isNotEmpty()) {
            val endIdx = blocks.size
            while (openAnchorScopes.isNotEmpty()) {
                val popped = openAnchorScopes.removeAt(openAnchorScopes.lastIndex)
                if (!anchorScopes.containsKey(popped.id)) {
                    anchorScopes[popped.id] = AnchorBlockScope(
                        startBlockIndex = popped.startBlockIndex,
                        endBlockIndexExclusive = endIdx,
                        tag = popped.tag,
                        isExplicitFootnote = popped.isExplicitFootnote,
                        insideFootnotesContainer = popped.insideFootnotesContainer,
                    )
                }
            }
        }
        mediaAndSocial.socialCapture?.let { pending ->
            mediaAndSocial.socialCapture = null
            mediaAndSocial.finalizeSocialBlockquote(pending)
        }
        mediaAndSocial.substackTweetCapture?.let { pending ->
            mediaAndSocial.substackTweetCapture = null
            mediaAndSocial.finalizeSubstackTweet(pending)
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
            internalLinks = rawInternalLinks,
            anchorScopes = anchorScopes,
            asideFootnotes = asideFootnotes,
            footnoteContainerBlockIndices = footnoteContainerBlockIndices,
        )
    }
}
