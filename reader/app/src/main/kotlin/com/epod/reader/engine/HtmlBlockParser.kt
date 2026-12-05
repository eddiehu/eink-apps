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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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
    internal val internalLinks: List<RawInternalLink> = emptyList(),
    internal val anchorScopes: Map<String, AnchorBlockScope> = emptyMap(),
    internal val asideFootnotes: Map<String, CapturedAsideFootnote> = emptyMap(),
    internal val footnoteContainerBlockIndices: Set<Int> = emptySet(),
)

object HtmlBlockParser {

    internal const val MAX_OPEN_INLINE_STACK_DEPTH = 32
    internal const val MAX_SPANS_PER_BLOCK = 4_096
    internal const val MAX_AUX_TAG_STACK_DEPTH = 128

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
        val resolvedFootnotes = HtmlFootnoteExtractor.resolveArticleFootnotes(result)
        return ParsedDocument.create(
            docId = docId,
            title = title,
            author = author,
            blocks = resolvedFootnotes.blocks,
            toc = result.headingsToc,
            footnotes = resolvedFootnotes.footnotes,
        )
    }

    fun parseBlocks(
        html: String,
        baseUrl: String? = null,
        cssStylesheet: EpubCssStylesheet? = null,
        chapterZipPath: String? = null,
        imageResolver: ((String) -> ResolvedImageAsset?)? = null,
    ): HtmlParseResult {
        if (html.isBlank()) {
            return HtmlParseResult(emptyList(), emptyMap(), emptyList())
        }

        val blocks = ArrayList<DocBlock>()
        val rawAnchors = LinkedHashMap<String, AnchorPosition>()
        val headingsToc = ArrayList<TocEntry>()

        val baseHttpUrl: HttpUrl? = baseUrl?.let { resolveExternalHttpUrl(it)?.toHttpUrlOrNull() }
        val chapterDir: String = chapterZipPath?.let(EpubParser::parentZipDir).orEmpty()
        val rawInternalLinks = ArrayList<RawInternalLink>()
        val openAnchorScopes = ArrayList<OpenAnchorScope>()
        val anchorScopes = LinkedHashMap<String, AnchorBlockScope>()
        val footnoteContainerStack = ArrayList<Pair<String, Boolean>>()
        val footnoteContainerBlockIndices = HashSet<Int>()
        val openInlineAnchorStack = ArrayList<Pair<String, String>>()
        var asideCapture: AsideCaptureState? = null
        val asideFootnotes = LinkedHashMap<String, CapturedAsideFootnote>()

        val activeText = StringBuilder()
        val openInlineStack = ArrayList<OpenInlineSpan>()
        val closedSpans = ArrayList<OrderedInlineSpan>()
        var nextSpanSeq = 0
        val openLinkStack = ArrayList<OpenLinkSpan>()
        val closedLinks = ArrayList<InlineLinkSpan>()
        val openInternalLinkStack = ArrayList<OpenInternalLinkSpan>()
        val closedInternalLinks = ArrayList<PendingInternalLink>()
        val lastNormalizedInternalLinks = ArrayList<PendingInternalLink>()

        var activeBlockKind: ActiveBlockKind = ActiveBlockKind.PARAGRAPH
        var activeHeadingLevel = 1
        var blockquoteDepth = 0
        var nextQuoteGroupId = 0
        var currentQuoteGroupId = 0
        var preDepth = 0
        val preBuffer = StringBuilder()
        val ignoredTagStack = ArrayList<String>()
        val ignoredTagCounts = HashMap<String, Int>()

        val listStack = ArrayList<ListContext>()
        var figureDepth = 0
        var figcaptionDepth = 0
        val captionTagStack = ArrayList<Pair<String, Boolean>>()
        val captionTagCounts = HashMap<String, Int>()

        val tableParser = HtmlTableParser()
        var inSocialTable = false
        var inSocialTableCell = false
        var socialCellIsHeader = false
        val socialRowCells = ArrayList<RichText>()

        // Open <video>/<audio> awaiting a playable URL from a nested <source>; null when none pending
        var pendingMedia: PendingMedia? = null
        var mediaElementDepth = 0

        // Active offline social <blockquote>, Substack <div class="tweet">, WP embed wrapper, and YT placeholder div
        var socialCapture: SocialEmbedCapture? = null
        var substackTweetCapture: SubstackTweetCapture? = null
        var wpEmbedWrapper: WpEmbedWrapper? = null
        var ignoredWrapperDivDepth = 0

        val cssCascade = HtmlCssCascadeTracker(
            cssStylesheet = cssStylesheet,
            activeText = activeText,
            openInlineStack = openInlineStack,
            closedSpans = closedSpans,
            nextSpanSeq = { nextSpanSeq++ },
        )

        fun pushIgnoredTag(tag: String) {
            if (ignoredTagStack.size < MAX_AUX_TAG_STACK_DEPTH) {
                ignoredTagStack.add(tag)
                incrementTagCount(ignoredTagCounts, tag)
            }
        }

        fun popIgnoredTag(tag: String) {
            if ((ignoredTagCounts[tag] ?: 0) <= 0) return
            val matchIdx = ignoredTagStack.lastIndexOf(tag)
            if (matchIdx >= 0) {
                while (ignoredTagStack.size > matchIdx) {
                    val removed = ignoredTagStack.removeAt(ignoredTagStack.lastIndex)
                    decrementTagCount(ignoredTagCounts, removed)
                }
            }
        }

        fun targetBlocks(): ArrayList<DocBlock> =
            tableParser.activeCellBlocks() ?: asideCapture?.blocks ?: blocks

        fun targetRawAnchors(): LinkedHashMap<String, AnchorPosition> =
            tableParser.activeCellAnchors() ?: asideCapture?.anchors ?: rawAnchors

        fun targetOpenAnchorScopes(): ArrayList<OpenAnchorScope> =
            tableParser.activeCellOpenAnchorScopes() ?: asideCapture?.openAnchorScopes ?: openAnchorScopes

        fun targetAnchorScopes(): LinkedHashMap<String, AnchorBlockScope> =
            tableParser.activeCellAnchorScopes() ?: asideCapture?.anchorScopes ?: anchorScopes

        fun targetRawInternalLinks(): ArrayList<RawInternalLink> =
            tableParser.activeCellInternalLinks() ?: asideCapture?.internalLinks ?: rawInternalLinks

        fun isInsideFootnotesContainer(): Boolean =
            asideCapture?.let { it.isExplicitFootnote || it.footnoteContainerStack.any { f -> f.second } } == true ||
                footnoteContainerStack.any { it.second }

        fun currentCharOffsetForAnchor(): Int {
            return if (preDepth > 0) preBuffer.length else activeText.length
        }

        fun recordAnchor(idValue: String?) {
            val clean = idValue?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val anchorsMap = targetRawAnchors()
            if (!anchorsMap.containsKey(clean)) {
                anchorsMap[clean] = AnchorPosition(
                    blockIndex = targetBlocks().size,
                    charOffset = currentCharOffsetForAnchor(),
                )
            }
        }

        fun pushAnchorScope(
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

        fun popAnchorScopesForTag(tag: String) {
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
            for (i in openInternalLinkStack.indices) {
                openInternalLinkStack[i] = openInternalLinkStack[i].copy(start = 0)
            }
        }

        fun buildNormalizedRichText(): RichText? {
            lastNormalizedInternalLinks.clear()
            if (activeText.isEmpty()) {
                closedSpans.clear()
                closedLinks.clear()
                closedInternalLinks.clear()
                carryOverInlineAndLinkStacks()
                return null
            }
            val rawLen = activeText.length
            val allSpans = ArrayList<OrderedInlineSpan>(closedSpans.size + openInlineStack.size)
            allSpans.addAll(closedSpans)
            for (open in openInlineStack) {
                if (rawLen > open.start && allSpans.size < MAX_SPANS_PER_BLOCK) {
                    allSpans.add(OrderedInlineSpan(open.toInlineStyleSpan(rawLen), open.openSeq))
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
            val allInternalLinks = ArrayList<PendingInternalLink>(
                closedInternalLinks.size + openInternalLinkStack.size,
            )
            allInternalLinks.addAll(closedInternalLinks)
            for (open in openInternalLinkStack) {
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
                closedSpans.clear()
                closedLinks.clear()
                closedInternalLinks.clear()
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
                    lastNormalizedInternalLinks.add(internalLink.copy(start = ns, end = ne))
                }
            }

            activeText.setLength(0)
            closedSpans.clear()
            closedLinks.clear()
            closedInternalLinks.clear()
            carryOverInlineAndLinkStacks()

            if (finalLen == 0) {
                lastNormalizedInternalLinks.clear()
                return null
            }
            val orderedSpans = remappedSpans
                .sortedBy { it.openSeq }
                .map { it.span }
            return RichText(
                plainText = cleaned.toString(),
                spans = mergeAdjacentSpans(orderedSpans),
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
            if (inSocialTableCell || tableParser.isInsideNonCellTableGap) {
                activeText.setLength(0)
                closedSpans.clear()
                closedLinks.clear()
                closedInternalLinks.clear()
                return
            }
            if (preDepth > 0) return
            val rawRich = buildNormalizedRichText() ?: return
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
                    val prefix = if (ctx != null && !ctx.prefixConsumed) {
                        ctx.prefixConsumed = true
                        ctx.currentPrefix
                    } else {
                        "•"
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

        fun flushPreBlock() {
            var code = preBuffer.toString().replace("\r\n", "\n").replace('\r', '\n')
            preBuffer.setLength(0)
            if (tableParser.isInsideNonCellTableGap) return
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

        fun flushSocialTableCell() {
            inSocialTableCell = false
            val cellRich = buildNormalizedRichText() ?: return
            lastNormalizedInternalLinks.clear()
            if (socialCellIsHeader) {
                val bolded = buildList {
                    add(InlineStyleSpan(0, cellRich.length, InlineStyle.BOLD))
                    addAll(cellRich.spans)
                }
                socialRowCells.add(RichText(cellRich.plainText, mergeAdjacentSpans(bolded), cellRich.links))
            } else {
                socialRowCells.add(cellRich)
            }
            socialCellIsHeader = false
        }

        fun flushSocialTableRow() {
            if (inSocialTableCell) flushSocialTableCell()
            if (socialRowCells.isEmpty()) return
            val sb = StringBuilder()
            val spans = ArrayList<InlineStyleSpan>()
            val links = ArrayList<InlineLinkSpan>()
            for ((idx, cell) in socialRowCells.withIndex()) {
                if (idx > 0) sb.append(" | ")
                val offset = sb.length
                sb.append(cell.plainText.replace('\n', ' '))
                for (sp in cell.spans) {
                    spans.add(sp.copy(start = offset + sp.start, end = offset + sp.end))
                }
                for (lk in cell.links) {
                    links.add(InlineLinkSpan(offset + lk.start, offset + lk.end, lk.url))
                }
            }
            socialRowCells.clear()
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
            }
        }

        fun captureCellSnapshot(): CellParseSnapshot {
            val snap = CellParseSnapshot(
                activeText = activeText.toString(),
                openInlineStack = ArrayList(openInlineStack),
                closedSpans = ArrayList(closedSpans),
                openLinkStack = ArrayList(openLinkStack),
                closedLinks = ArrayList(closedLinks),
                openInternalLinkStack = ArrayList(openInternalLinkStack),
                closedInternalLinks = ArrayList(closedInternalLinks),
                openInlineAnchorStack = ArrayList(openInlineAnchorStack),
                activeBlockKind = activeBlockKind,
                activeHeadingLevel = activeHeadingLevel,
                listStack = listStack.map { it.copyState() },
                blockquoteDepth = blockquoteDepth,
                currentQuoteGroupId = currentQuoteGroupId,
                preDepth = preDepth,
                preBuffer = preBuffer.toString(),
                figureDepth = figureDepth,
                figcaptionDepth = figcaptionDepth,
                captionTagStack = ArrayList(captionTagStack),
                captionTagCounts = HashMap(captionTagCounts),
                footnoteContainerStack = ArrayList(footnoteContainerStack),
                cssSnapshot = cssCascade.captureSnapshotForCell(),
            )
            activeText.setLength(0)
            val keptContainerSpans = openInlineStack
                .filter { it.ownerId != 0 && cssCascade.isContainerOwner(it.ownerId) }
                .map { it.copy(start = 0) }
            openInlineStack.clear()
            openInlineStack.addAll(keptContainerSpans)
            closedSpans.clear()
            openLinkStack.clear()
            closedLinks.clear()
            openInternalLinkStack.clear()
            closedInternalLinks.clear()
            openInlineAnchorStack.clear()
            activeBlockKind = ActiveBlockKind.PARAGRAPH
            activeHeadingLevel = 1
            listStack.clear()
            blockquoteDepth = 0
            currentQuoteGroupId = 0
            preDepth = 0
            preBuffer.setLength(0)
            figureDepth = 0
            figcaptionDepth = 0
            captionTagStack.clear()
            captionTagCounts.clear()
            footnoteContainerStack.clear()
            cssCascade.resetForIsolatedCell()
            return snap
        }

        fun restoreCellSnapshot(snap: CellParseSnapshot) {
            cssCascade.restoreSnapshotAfterCell(snap.cssSnapshot)
            activeText.setLength(0)
            activeText.append(snap.activeText)
            openInlineStack.clear()
            openInlineStack.addAll(snap.openInlineStack)
            closedSpans.clear()
            closedSpans.addAll(snap.closedSpans)
            openLinkStack.clear()
            openLinkStack.addAll(snap.openLinkStack)
            closedLinks.clear()
            closedLinks.addAll(snap.closedLinks)
            openInternalLinkStack.clear()
            openInternalLinkStack.addAll(snap.openInternalLinkStack)
            closedInternalLinks.clear()
            closedInternalLinks.addAll(snap.closedInternalLinks)
            openInlineAnchorStack.clear()
            openInlineAnchorStack.addAll(snap.openInlineAnchorStack)
            activeBlockKind = snap.activeBlockKind
            activeHeadingLevel = snap.activeHeadingLevel
            listStack.clear()
            listStack.addAll(snap.listStack)
            blockquoteDepth = snap.blockquoteDepth
            currentQuoteGroupId = snap.currentQuoteGroupId
            preDepth = snap.preDepth
            preBuffer.setLength(0)
            preBuffer.append(snap.preBuffer)
            figureDepth = snap.figureDepth
            figcaptionDepth = snap.figcaptionDepth
            captionTagStack.clear()
            captionTagStack.addAll(snap.captionTagStack)
            captionTagCounts.clear()
            captionTagCounts.putAll(snap.captionTagCounts)
            footnoteContainerStack.clear()
            footnoteContainerStack.addAll(snap.footnoteContainerStack)
        }

        val flushActiveCellContent: () -> Unit = {
            if (preDepth > 0) {
                preDepth = 0
                flushPreBlock()
            }
            flushActiveBlock()
        }

        fun closeActiveTable(forceAtEof: Boolean = false) {
            val closedPopped = tableParser.closeTable(
                flushActiveCellContent = flushActiveCellContent,
                restoreSnapshot = ::restoreCellSnapshot,
                fallbackOuterBlocks = asideCapture?.blocks ?: blocks,
                fallbackOuterAnchors = asideCapture?.anchors ?: rawAnchors,
                fallbackOuterAnchorScopes = asideCapture?.anchorScopes ?: anchorScopes,
                fallbackOuterInternalLinks = asideCapture?.internalLinks ?: rawInternalLinks,
                fallbackOuterTocEntries = headingsToc,
                outerFootnoteContainerBlockIndices = footnoteContainerBlockIndices,
                isInsideAsideCapture = asideCapture != null,
                isInsideFootnotesContainer = isInsideFootnotesContainer(),
                imageResolver = imageResolver,
                forceAtEof = forceAtEof,
            )
            if (closedPopped) {
                cssCascade.closeCssContainerElement("table")
                popAnchorScopesForTag("table")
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
                    openSeq = nextSpanSeq++,
                ),
            )
        }

        fun popInlineStyle(style: InlineStyle) {
            val idx = openInlineStack.indexOfLast { it.style == style && it.ownerId == 0 }
            if (idx >= 0) {
                val opened = openInlineStack.removeAt(idx)
                closeOpenSpanTo(opened, activeText.length, closedSpans)
            }
        }

        fun addEmbedBlock(embed: DocBlock.EmbedBlock?) {
            if (embed == null) return
            if (tableParser.isInsideNonCellTableGap) return
            if (preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                flushActiveBlock()
            }
            val outBlocks = targetBlocks()
            if (tableParser.hasActiveCell && !tableParser.canAddBlockToActiveCell()) return
            val previous = outBlocks.lastOrNull()
            if (previous is DocBlock.EmbedBlock && previous.url == embed.url) {
                val upgradedTitle = previous.title ?: embed.title
                val upgradedAuthor = previous.authorLabel ?: embed.authorLabel
                val upgradedBody = previous.quoteBody ?: embed.quoteBody
                val upgradedFooter = previous.footerMeta ?: embed.footerMeta
                val upgradedThumbSrc = previous.thumbnailSrc ?: embed.thumbnailSrc
                var upgradedThumbLocalPath = previous.thumbnailLocalPath
                var upgradedThumbW = previous.thumbnailWidth
                var upgradedThumbH = previous.thumbnailHeight
                if (!tableParser.hasActiveCell && upgradedThumbLocalPath == null) {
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
                    outBlocks[outBlocks.lastIndex] = previous.copy(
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
            val resolvedThumb = if (!tableParser.hasActiveCell && embed.thumbnailLocalPath == null) {
                resolveEmbedThumb(embed.thumbnailSrc)
            } else {
                null
            }
            val resolvedEmbed = if (resolvedThumb?.localPath != null) {
                embed.copy(
                    thumbnailLocalPath = resolvedThumb.localPath,
                    thumbnailWidth = resolvedThumb.intrinsicWidth,
                    thumbnailHeight = resolvedThumb.intrinsicHeight,
                )
            } else {
                embed
            }
            if (tableParser.hasActiveCell) {
                tableParser.recordCellBlockChars((resolvedEmbed.title ?: resolvedEmbed.displayUrl).length.coerceAtLeast(1))
            }
            if (tableParser.hasActiveCell || asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
                outBlocks.add(resolvedEmbed)
            }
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

        fun finalizeAsideCapture(capture: AsideCaptureState) {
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

        fun tryConvertWpEmbedWrapper(wrapper: WpEmbedWrapper) {
            if (asideCapture != null) return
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
            rawInternalLinks.removeAll { it.blockIndex >= blocks.size }
            addEmbedBlock(embed)
        }

        fun appendDecodedText(decoded: String) {
            if (decoded.isEmpty()) return
            if (tableParser.isInsideNonCellTableGap) return
            if (tableParser.hasActiveCell) {
                val capLimit = tableParser.remainingCharBudget() + 1024
                if (preDepth > 0) {
                    if (preBuffer.length >= capLimit) return
                } else {
                    if (activeText.length >= capLimit) return
                }
            }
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
                            popIgnoredTag(tag)
                        } else if (!token.isSelfClosing && tag in IGNORED_OR_EMBED_CONTAINER_TAGS) {
                            pushIgnoredTag(tag)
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
                                    pushIgnoredTag(tag)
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
                                pushIgnoredTag(tag)
                            }
                            return@tokenize
                        }

                        if (tag == "lite-youtube" || tag == "lite-vimeo") {
                            if (socialCapture != null || substackTweetCapture != null) {
                                if (!token.isSelfClosing) {
                                    pushIgnoredTag(tag)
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
                                    pushIgnoredTag(tag)
                                }
                            }
                            return@tokenize
                        }

                        if (tag == "aside") {
                            if (asideCapture != null && !tableParser.isInsideTable) {
                                flushActiveBlock()
                                if (!token.isSelfClosing) {
                                    asideCapture!!.depth++
                                    val asideId = token.attrs["id"] ?: token.attrs["name"]
                                    pushAnchorScope(asideId, tag, token.attrs)
                                    recordAnchor(asideId)
                                }
                            } else if (preDepth == 0 &&
                                !tableParser.isInsideTable &&
                                socialCapture == null &&
                                substackTweetCapture == null &&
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
                                    pushIgnoredTag(tag)
                                }
                            }
                            return@tokenize
                        }

                        if (tag in IGNORED_SUBTREE_TAGS) {
                            flushActiveBlock()
                            if (!token.isSelfClosing) {
                                pushIgnoredTag(tag)
                            }
                            return@tokenize
                        }

                        // Record anchor id/name on opening/self-closing element (table tags handle anchors after opening their own buffers)
                        val idAttr = token.attrs["id"] ?: token.attrs["name"]
                        val isTableStructureTag = !inSocialTable && tag in TABLE_STRUCTURE_TAGS
                        if (!isTableStructureTag && !tableParser.isInsideNonCellTableGap) {
                            val willOpenAnchorScope = !token.isSelfClosing &&
                                idAttr != null &&
                                tag in SCOPE_TRACKED_TAGS &&
                                preDepth == 0 &&
                                socialCapture == null &&
                                substackTweetCapture == null
                            if (idAttr != null &&
                                (tag in BLOCK_LEVEL_TAGS || willOpenAnchorScope) &&
                                preDepth == 0
                            ) {
                                flushActiveBlock()
                            }
                            if (tag == "p" && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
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
                                socialCapture == null &&
                                substackTweetCapture == null
                            ) {
                                val isFnContainer = HtmlFootnoteExtractor.isFootnotesContainer(tag, token.attrs)
                                val targetStack = asideCapture?.footnoteContainerStack ?: footnoteContainerStack
                                if (targetStack.size < MAX_AUX_TAG_STACK_DEPTH) {
                                    targetStack.add(tag to isFnContainer)
                                }
                            }
                        }

                        if (!inSocialTable && tableParser.isInsideNonCellTableGap && tag !in TABLE_STRUCTURE_TAGS) {
                            return@tokenize
                        }

                        when (tag) {
                            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                                if (!tableParser.isInsideNonCellTableGap) {
                                    flushActiveBlock()
                                    activeBlockKind = ActiveBlockKind.HEADING
                                    activeHeadingLevel = tag[1].digitToIntOrNull() ?: 2
                                    if (preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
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
                                if (!tableParser.isInsideTable && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                                    cssCascade.openCssBlockElement(
                                        tag = tag,
                                        attrs = token.attrs,
                                        isSelfClosing = token.isSelfClosing,
                                        isContainer = true,
                                    )
                                }
                            }
                            "p", "div", "section", "article", "main", "header", "address", "dd", "dt" -> {
                                if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
                                    flushActiveBlock()
                                    if (listStack.isEmpty() || blockquoteDepth > listStack.last().openedAtBlockquoteDepth) {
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
                                    if (tag == "div" && !tableParser.isInsideTable) {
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
                            }
                            "blockquote" -> {
                                if (!tableParser.isInsideNonCellTableGap) {
                                    flushActiveBlock()
                                    if (!token.isSelfClosing) {
                                        val activeSocial = socialCapture
                                        if (activeSocial != null) {
                                            activeSocial.depth++
                                        } else if (substackTweetCapture == null && preDepth == 0 && !tableParser.isInsideTable) {
                                            val candidate = detectSocialBlockquote(token.attrs)
                                            if (candidate != null) {
                                                socialCapture = candidate
                                            } else {
                                                if (blockquoteDepth == 0) {
                                                    nextQuoteGroupId++
                                                    currentQuoteGroupId = nextQuoteGroupId
                                                }
                                                blockquoteDepth++
                                                cssCascade.openCssBlockElement(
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
                                            if (preDepth == 0) {
                                                cssCascade.openCssBlockElement(
                                                    tag = tag,
                                                    attrs = token.attrs,
                                                    isSelfClosing = false,
                                                    isContainer = true,
                                                )
                                            }
                                        }
                                    }
                                }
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
                                    if (socialCapture == null && substackTweetCapture == null) {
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
                                    } else if (activeText.isNotEmpty() && activeText[activeText.length - 1] != '\n') {
                                        if (activeText[activeText.length - 1] == ' ') {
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
                                    if (!token.isSelfClosing && socialCapture == null && substackTweetCapture == null) {
                                        figureDepth++
                                    }
                                }
                            }
                            "figcaption" -> {
                                if (!tableParser.isInsideNonCellTableGap) {
                                    flushActiveBlock()
                                    if (!token.isSelfClosing && socialCapture == null && substackTweetCapture == null) {
                                        figcaptionDepth++
                                    }
                                }
                            }
                            "img", "image" -> {
                                val decodedSrc = extractBestImageUrl(token.attrs)
                                val attrW = token.attrs["width"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                val attrH = token.attrs["height"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                                val altText = token.attrs["alt"]?.let(HtmlEntities::decode)?.trim()?.takeIf { it.isNotEmpty() }
                                if (isHiddenOrTrackingPixelImage(token.attrs, attrW, attrH, altText)) {
                                    return@tokenize
                                }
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
                                    if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
                                        flushActiveBlock()
                                    }
                                    if (tableParser.isInsideNonCellTableGap) {
                                        return@tokenize
                                    }
                                    if (tableParser.hasActiveCell) {
                                        if (tableParser.canAddBlockToActiveCell()) {
                                            val activeLinkUrl = openLinkStack.lastOrNull { it.url != null }?.url
                                            val isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(decodedSrc) ||
                                                (activeLinkUrl != null && GifFirstFrameExtractor.isLikelyAnimatedUrl(activeLinkUrl))
                                            targetBlocks().add(
                                                DocBlock.ImageBlock(
                                                    src = decodedSrc,
                                                    alt = altText,
                                                    localPath = null,
                                                    intrinsicWidth = attrW,
                                                    intrinsicHeight = attrH,
                                                    isAnimated = isAnimated,
                                                    isInlineGlyph = inlineGlyph,
                                                    linkUrl = activeLinkUrl,
                                                ),
                                            )
                                            tableParser.recordCellBlockChars((altText?.length ?: 7).coerceAtLeast(1))
                                        }
                                        return@tokenize
                                    }
                                    val activeLinkUrl = openLinkStack.lastOrNull { it.url != null }?.url
                                    val resolved = imageResolver?.invoke(decodedSrc)
                                    val finalSrc = resolved?.resolvedSrc ?: decodedSrc
                                    val hasAnimatedLinkUrl =
                                        activeLinkUrl != null && GifFirstFrameExtractor.isLikelyAnimatedUrl(activeLinkUrl)
                                    val isAnimated = hasAnimatedLinkUrl || if (resolved?.localPath != null) {
                                        resolved.isAnimated
                                    } else {
                                        (resolved?.isAnimated == true) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc) ||
                                            GifFirstFrameExtractor.isLikelyAnimatedUrl(decodedSrc)
                                    }
                                    val outBlocks = targetBlocks()
                                    if (asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
                                        outBlocks.add(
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
                            }
                            "video" -> {
                                if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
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
                                        pushIgnoredTag(tag)
                                    }
                                    return@tokenize
                                }
                                if (tableParser.isInsideNonCellTableGap) {
                                    if (!token.isSelfClosing) pushIgnoredTag(tag)
                                    return@tokenize
                                }
                                val posterSrc = decodeUsableAttr(token.attrs["poster"])
                                if (posterSrc != null && !posterSrc.startsWith("data:", ignoreCase = true)) {
                                    val resolved = if (tableParser.hasActiveCell) null else imageResolver?.invoke(posterSrc)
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
                                    val outBlocks = targetBlocks()
                                    if (!tableParser.hasActiveCell && (asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS)) {
                                        outBlocks.add(
                                            DocBlock.ImageBlock(
                                                src = finalSrc,
                                                alt = altText,
                                                localPath = resolved?.localPath,
                                                intrinsicWidth = if ((resolved?.intrinsicWidth ?: 0) > 0) resolved!!.intrinsicWidth else attrW,
                                                intrinsicHeight = if ((resolved?.intrinsicHeight ?: 0) > 0) resolved!!.intrinsicHeight else attrH,
                                                isAnimated = isAnimated,
                                            ),
                                        )
                                    } else if (tableParser.hasActiveCell && tableParser.canAddBlockToActiveCell()) {
                                        outBlocks.add(
                                            DocBlock.ImageBlock(
                                                src = posterSrc,
                                                alt = altText,
                                                localPath = null,
                                                intrinsicWidth = attrW,
                                                intrinsicHeight = attrH,
                                                isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(posterSrc),
                                            ),
                                        )
                                        tableParser.recordCellBlockChars((altText?.length ?: 7).coerceAtLeast(1))
                                    }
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
                                if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
                                    flushActiveBlock()
                                }
                                if (socialCapture != null || substackTweetCapture != null) {
                                    if (!token.isSelfClosing) {
                                        pushIgnoredTag(tag)
                                    }
                                    return@tokenize
                                }
                                if (tableParser.isInsideNonCellTableGap) {
                                    if (!token.isSelfClosing) pushIgnoredTag(tag)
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
                                if (socialCapture != null || substackTweetCapture != null) {
                                    flushActiveBlock()
                                    inSocialTable = true
                                } else {
                                    val canAttachOuter = !tableParser.isInsideNonCellTableGap &&
                                        tableParser.ignoredNestedTableDepth == 0
                                    if (canAttachOuter) {
                                        flushActiveBlock()
                                        cssCascade.closeActiveLeafBlockCss()
                                    }
                                    if (tableParser.openTable(token.attrs)) {
                                        if (canAttachOuter) {
                                            recordAnchor(idAttr)
                                            if (!token.isSelfClosing && idAttr != null && preDepth == 0) {
                                                pushAnchorScope(idAttr, tag, token.attrs)
                                            }
                                        }
                                        cssCascade.openCssBlockElement(
                                            tag = "table",
                                            attrs = token.attrs,
                                            isSelfClosing = token.isSelfClosing,
                                            isContainer = true,
                                        )
                                        if (token.isSelfClosing) {
                                            closeActiveTable()
                                        }
                                    } else if (token.isSelfClosing) {
                                        tableParser.cancelLastIgnoredOrDiscardedTable()
                                    }
                                }
                            }
                            "colgroup" -> {
                                if (!inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                                    tableParser.handleColGroupOpen(token.attrs)
                                    if (!token.isSelfClosing) {
                                        cssCascade.openCssBlockElement(
                                            tag = "colgroup",
                                            attrs = token.attrs,
                                            isSelfClosing = false,
                                            isContainer = true,
                                        )
                                    }
                                }
                            }
                            "col" -> {
                                if (!inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                                    tableParser.handleColTag(token.attrs, cssStylesheet)
                                }
                            }
                            "thead", "tbody", "tfoot" -> {
                                if (!inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                                    val section = when (tag) {
                                        "thead" -> TableSectionKind.THEAD
                                        "tfoot" -> TableSectionKind.TFOOT
                                        else -> TableSectionKind.TBODY
                                    }
                                    tableParser.openSection(section, flushActiveCellContent, ::restoreCellSnapshot)
                                    tableParser.recordGapAnchor(idAttr)
                                    if (!token.isSelfClosing) {
                                        cssCascade.openCssBlockElement(
                                            tag = tag,
                                            attrs = token.attrs,
                                            isSelfClosing = false,
                                            isContainer = true,
                                        )
                                    }
                                }
                            }
                            "tr" -> {
                                if (inSocialTable) {
                                    flushSocialTableRow()
                                } else if (tableParser.isInsideAcceptedTableStructure) {
                                    tableParser.openRow(flushActiveCellContent, ::restoreCellSnapshot)
                                    tableParser.recordGapAnchor(idAttr)
                                    if (!token.isSelfClosing) {
                                        cssCascade.openCssBlockElement(
                                            tag = "tr",
                                            attrs = token.attrs,
                                            isSelfClosing = false,
                                            isContainer = true,
                                        )
                                    }
                                }
                            }
                            "caption" -> {
                                if (!inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                                    val openedCap = tableParser.openCaption(
                                        captureSnapshot = ::captureCellSnapshot,
                                        flushActiveCellContent = flushActiveCellContent,
                                        restoreSnapshot = ::restoreCellSnapshot,
                                    )
                                    if (openedCap) {
                                        cssCascade.openCssBlockElement(
                                            tag = "caption",
                                            attrs = token.attrs,
                                            isSelfClosing = token.isSelfClosing,
                                            isContainer = true,
                                        )
                                        recordAnchor(idAttr)
                                        if (!token.isSelfClosing && idAttr != null) {
                                            pushAnchorScope(idAttr, "caption", token.attrs)
                                        }
                                        if (token.isSelfClosing) {
                                            tableParser.closeCaption(flushActiveCellContent, ::restoreCellSnapshot)
                                        }
                                    }
                                }
                            }
                            "th", "td" -> {
                                if (inSocialTable) {
                                    if (inSocialTableCell) flushSocialTableCell()
                                    inSocialTableCell = true
                                    socialCellIsHeader = (tag == "th")
                                } else if (tableParser.isInsideAcceptedTableStructure) {
                                    val openedCell = tableParser.openCell(
                                        isHeader = (tag == "th"),
                                        attrs = token.attrs,
                                        cssStylesheet = cssStylesheet,
                                        captureSnapshot = ::captureCellSnapshot,
                                        flushActiveCellContent = flushActiveCellContent,
                                        restoreSnapshot = ::restoreCellSnapshot,
                                    )
                                    if (openedCell) {
                                        cssCascade.openCssBlockElement(
                                            tag = tag,
                                            attrs = token.attrs,
                                            isSelfClosing = token.isSelfClosing,
                                            isContainer = true,
                                        )
                                        recordAnchor(idAttr)
                                        if (!token.isSelfClosing && idAttr != null) {
                                            pushAnchorScope(idAttr, tag, token.attrs)
                                        }
                                        if (token.isSelfClosing) {
                                            tableParser.closeCell(flushActiveCellContent, ::restoreCellSnapshot)
                                        }
                                    }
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
                                    while (openInternalLinkStack.isNotEmpty()) {
                                        val prevOpen = openInternalLinkStack.removeAt(openInternalLinkStack.lastIndex)
                                        val endPos = activeText.length
                                        if (endPos > prevOpen.start &&
                                            closedInternalLinks.size < MAX_SPANS_PER_BLOCK
                                        ) {
                                            closedInternalLinks.add(prevOpen.toPending(endPos))
                                        }
                                    }
                                    val decodedHref = token.attrs["href"]?.let(HtmlEntities::decode)
                                    val classified = classifyHref(
                                        decodedHref = decodedHref,
                                        baseHttpUrl = baseHttpUrl,
                                        baseUrl = baseUrl,
                                        chapterZipPath = chapterZipPath,
                                        chapterDir = chapterDir,
                                    )
                                    when (classified) {
                                        is ClassifiedHref.Internal -> {
                                            val rawLinkId = (token.attrs["id"] ?: token.attrs["name"])
                                                ?.trim()
                                                ?.takeIf { it.isNotEmpty() }
                                                ?: openInlineAnchorStack.lastOrNull()?.second
                                            val qualifiedSourceAnchorId = rawLinkId?.let { id ->
                                                if (chapterZipPath != null) "$chapterZipPath#$id" else id
                                            }
                                            openInternalLinkStack.add(
                                                OpenInternalLinkSpan(
                                                    start = activeText.length,
                                                    targetKey = classified.targetKey,
                                                    fallbackExternalUrl = classified.fallbackExternalUrl,
                                                    isExplicitNoteref = HtmlFootnoteExtractor.isExplicitNoterefAttr(token.attrs),
                                                    isExplicitBacklink = HtmlFootnoteExtractor.isExplicitBacklinkAttr(token.attrs),
                                                    inSup = openInlineStack.any { it.style == InlineStyle.SUPERSCRIPT },
                                                    sourceAnchorId = qualifiedSourceAnchorId,
                                                ),
                                            )
                                        }
                                        is ClassifiedHref.External -> {
                                            openLinkStack.add(OpenLinkSpan(url = classified.url, start = activeText.length))
                                        }
                                        null -> {
                                            openLinkStack.add(OpenLinkSpan(url = null, start = activeText.length))
                                        }
                                    }
                                    cssCascade.openCssInlineElement(tag = tag, attrs = token.attrs)
                                }
                            }
                            "b", "strong" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.BOLD)
                                cssCascade.openCssInlineElement(
                                    tag = tag,
                                    attrs = token.attrs,
                                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_BOLD,
                                )
                            }
                            "i", "em", "cite", "dfn" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.ITALIC)
                                cssCascade.openCssInlineElement(
                                    tag = tag,
                                    attrs = token.attrs,
                                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_ITALIC,
                                )
                            }
                            "u", "ins" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.UNDERLINE)
                                cssCascade.openCssInlineElement(
                                    tag = tag,
                                    attrs = token.attrs,
                                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_UNDERLINE,
                                )
                            }
                            "s", "del", "strike" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.STRIKETHROUGH)
                                cssCascade.openCssInlineElement(
                                    tag = tag,
                                    attrs = token.attrs,
                                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_STRIKE,
                                )
                            }
                            "sup" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.SUPERSCRIPT)
                                for (i in openInternalLinkStack.indices) {
                                    openInternalLinkStack[i] = openInternalLinkStack[i].copy(sawSupInside = true)
                                }
                                idAttr?.trim()?.takeIf { it.isNotEmpty() }?.let { cleanId ->
                                    if (openInlineAnchorStack.size < MAX_OPEN_INLINE_STACK_DEPTH) {
                                        openInlineAnchorStack.add(tag to cleanId)
                                    }
                                }
                                cssCascade.openCssInlineElement(
                                    tag = tag,
                                    attrs = token.attrs,
                                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_FONT_SIZE,
                                )
                            }
                            "sub" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.SUBSCRIPT)
                                cssCascade.openCssInlineElement(
                                    tag = tag,
                                    attrs = token.attrs,
                                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_FONT_SIZE,
                                )
                            }
                            "small" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(
                                    style = InlineStyle.FONT_SIZE,
                                    fromCss = true,
                                    sizeScale = SMALL_TAG_SIZE_SCALE,
                                )
                                cssCascade.openCssInlineElement(
                                    tag = tag,
                                    attrs = token.attrs,
                                    semanticSkipMask = HtmlCssCascadeTracker.SKIP_SEMANTIC_FONT_SIZE,
                                )
                            }
                            "code", "kbd", "samp", "tt" -> if (preDepth == 0 && !token.isSelfClosing) {
                                pushInlineStyle(InlineStyle.CODE)
                                cssCascade.openCssInlineElement(tag = tag, attrs = token.attrs)
                            }
                            "span", "abbr", "q", "mark", "font" -> if (preDepth == 0 && !token.isSelfClosing) {
                                if (tag == "span") {
                                    idAttr?.trim()?.takeIf { it.isNotEmpty() }?.let { cleanId ->
                                        if (openInlineAnchorStack.size < MAX_OPEN_INLINE_STACK_DEPTH) {
                                            openInlineAnchorStack.add(tag to cleanId)
                                        }
                                    }
                                }
                                cssCascade.openCssInlineElement(tag = tag, attrs = token.attrs)
                            }
                        }
                    } else {
                        // Closing tag
                        if (!inSocialTable && tableParser.isInsideNonCellTableGap && tag !in TABLE_STRUCTURE_TAGS) {
                            return@tokenize
                        }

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
                                    if (preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                                        cssCascade.closeActiveLeafBlockCss()
                                    }
                                }
                            }
                            "body" -> {
                                if (!tableParser.isInsideTable && preDepth == 0 && socialCapture == null && substackTweetCapture == null) {
                                    flushActiveBlock()
                                    cssCascade.closeCssContainerElement(tag)
                                }
                            }
                            "p", "div", "section", "article", "main", "header", "address", "dd", "dt" -> {
                                if (!tableParser.isInsideNonCellTableGap && preDepth == 0) {
                                    flushActiveBlock()
                                    if (socialCapture == null && substackTweetCapture == null) {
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
                                        val wrapper = wpEmbedWrapper
                                        if (wrapper != null) {
                                            wrapper.divDepth--
                                            if (wrapper.divDepth <= 0) {
                                                wpEmbedWrapper = null
                                                tryConvertWpEmbedWrapper(wrapper)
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
                            "th", "td" -> {
                                if (inSocialTable) {
                                    if (inSocialTableCell) flushSocialTableCell()
                                } else if (tableParser.isInsideAcceptedTableStructure) {
                                    tableParser.closeCell(flushActiveCellContent, ::restoreCellSnapshot)
                                }
                            }
                            "caption" -> {
                                if (!inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                                    tableParser.closeCaption(flushActiveCellContent, ::restoreCellSnapshot)
                                }
                            }
                            "tr" -> {
                                if (inSocialTable) {
                                    flushSocialTableRow()
                                } else if (tableParser.isInsideAcceptedTableStructure) {
                                    tableParser.closeRow(flushActiveCellContent, ::restoreCellSnapshot)
                                    cssCascade.closeCssContainerElement("tr")
                                }
                            }
                            "thead", "tbody", "tfoot" -> {
                                if (!inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                                    tableParser.closeSection(flushActiveCellContent, ::restoreCellSnapshot)
                                    cssCascade.closeCssContainerElement(tag)
                                }
                            }
                            "colgroup" -> {
                                if (!inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                                    cssCascade.closeCssContainerElement("colgroup")
                                }
                            }
                            "table" -> {
                                if (inSocialTable) {
                                    flushSocialTableRow()
                                    inSocialTable = false
                                } else if (tableParser.isInsideTable) {
                                    closeActiveTable()
                                }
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
                                    if (openInternalLinkStack.isNotEmpty()) {
                                        val opened = openInternalLinkStack.removeAt(openInternalLinkStack.lastIndex)
                                        val endPos = activeText.length
                                        if (endPos > opened.start &&
                                            closedInternalLinks.size < MAX_SPANS_PER_BLOCK
                                        ) {
                                            closedInternalLinks.add(opened.toPending(endPos))
                                        }
                                    }
                                    cssCascade.closeCssInlineElement(tag)
                                }
                            }
                            "b", "strong" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.BOLD)
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "i", "em", "cite", "dfn" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.ITALIC)
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "u", "ins" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.UNDERLINE)
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "s", "del", "strike" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.STRIKETHROUGH)
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "sup" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.SUPERSCRIPT)
                                val idx = openInlineAnchorStack.indexOfLast { it.first == tag }
                                if (idx >= 0) {
                                    openInlineAnchorStack.removeAt(idx)
                                }
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "sub" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.SUBSCRIPT)
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "small" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.FONT_SIZE)
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "code", "kbd", "samp", "tt" -> if (preDepth == 0) {
                                popInlineStyle(InlineStyle.CODE)
                                cssCascade.closeCssInlineElement(tag)
                            }
                            "span", "abbr", "q", "mark", "font" -> if (preDepth == 0) {
                                if (tag == "span") {
                                    val idx = openInlineAnchorStack.indexOfLast { it.first == tag }
                                    if (idx >= 0) {
                                        openInlineAnchorStack.removeAt(idx)
                                    }
                                }
                                cssCascade.closeCssInlineElement(tag)
                            }
                        }
                    }
                }
            }
        }

        if (inSocialTable) {
            flushSocialTableRow()
            inSocialTable = false
        }
        while (tableParser.isInsideTable) {
            closeActiveTable(forceAtEof = true)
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
            internalLinks = rawInternalLinks,
            anchorScopes = anchorScopes,
            asideFootnotes = asideFootnotes,
            footnoteContainerBlockIndices = footnoteContainerBlockIndices,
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

    private fun isHiddenOrTrackingPixelImage(
        attrs: Map<String, String>,
        attrW: Int,
        attrH: Int,
        altText: String?,
    ): Boolean {
        if (attrW in 1..2 && attrH in 1..2) return true
        if ((attrW == 1 || attrH == 1) && altText.isNullOrBlank()) return true
        val rawStyle = attrs["style"]?.takeIf { it.isNotBlank() } ?: return false
        val compact = buildString(rawStyle.length) {
            for (ch in rawStyle) {
                if (!ch.isWhitespace()) append(ch.lowercaseChar())
            }
        }
        return compact.contains("display:none") || compact.contains("visibility:hidden")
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

    private fun classifyHref(
        decodedHref: String?,
        baseHttpUrl: HttpUrl?,
        baseUrl: String?,
        chapterZipPath: String?,
        chapterDir: String,
    ): ClassifiedHref? {
        val trimmed = decodedHref?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
        if (trimmed.startsWith('#')) {
            val frag = trimmed.substring(1).trim()
            if (frag.isEmpty()) return null
            val targetKey = if (chapterZipPath != null) "$chapterZipPath#$frag" else frag
            return ClassifiedHref.Internal(targetKey = targetKey, fallbackExternalUrl = null)
        }
        val hashIdx = trimmed.indexOf('#')
        if (hashIdx > 0) {
            val rawBase = trimmed.substring(0, hashIdx)
            val frag = trimmed.substring(hashIdx + 1).trim()
            if (frag.isNotEmpty()) {
                if (chapterZipPath != null &&
                    !SCHEME_PREFIX_REGEX.containsMatchIn(rawBase) &&
                    !rawBase.startsWith("//")
                ) {
                    val cleanPath = rawBase.substringBefore('?')
                    val resolvedZip = if (cleanPath.isEmpty()) {
                        chapterZipPath
                    } else {
                        EpubParser.resolveRelativeZipPath(
                            chapterDir,
                            EpubParser.decodeUrlComponent(cleanPath),
                        )
                    }
                    if (resolvedZip.isNotEmpty()) {
                        return ClassifiedHref.Internal(
                            targetKey = "$resolvedZip#$frag",
                            fallbackExternalUrl = null,
                        )
                    }
                } else if (baseHttpUrl != null) {
                    val resolvedFull = resolveExternalHttpUrl(trimmed, baseUrl)
                    val parsedFull = resolvedFull?.toHttpUrlOrNull()
                    if (parsedFull != null && isSameDocumentHttpUrl(parsedFull, baseHttpUrl)) {
                        return ClassifiedHref.Internal(
                            targetKey = frag,
                            fallbackExternalUrl = resolvedFull,
                        )
                    }
                }
            }
        }
        return resolveExternalHttpUrl(trimmed, baseUrl)?.let { ClassifiedHref.External(it) }
    }

    private fun isSameDocumentHttpUrl(candidate: HttpUrl, base: HttpUrl): Boolean {
        if (!candidate.host.equals(base.host, ignoreCase = true)) return false
        if (candidate.port != base.port) return false
        return candidate.encodedPath.trimEnd('/') == base.encodedPath.trimEnd('/')
    }

    private fun Char.isTrimWhitespace(): Boolean =
        this == ' ' || this == '\t' || this == '\r' || this == '\n' || this == '\u000C'

    internal enum class ActiveBlockKind {
        PARAGRAPH,
        HEADING,
        LIST_ITEM,
    }

    internal data class OpenLinkSpan(
        val url: String?,
        val start: Int,
    )

    private sealed interface ClassifiedHref {
        data class External(val url: String) : ClassifiedHref
        data class Internal(
            val targetKey: String,
            val fallbackExternalUrl: String? = null,
        ) : ClassifiedHref
    }

    internal data class OpenInternalLinkSpan(
        val start: Int,
        val targetKey: String,
        val fallbackExternalUrl: String? = null,
        val isExplicitNoteref: Boolean = false,
        val isExplicitBacklink: Boolean = false,
        val inSup: Boolean = false,
        val sourceAnchorId: String? = null,
        val sawSupInside: Boolean = false,
    ) {
        fun toPending(endPos: Int): PendingInternalLink = PendingInternalLink(
            start = start,
            end = endPos,
            targetKey = targetKey,
            fallbackExternalUrl = fallbackExternalUrl,
            isExplicitNoteref = isExplicitNoteref,
            isExplicitBacklink = isExplicitBacklink,
            inSup = inSup || sawSupInside,
            sourceAnchorId = sourceAnchorId,
        )
    }

    internal data class PendingInternalLink(
        val start: Int,
        val end: Int,
        val targetKey: String,
        val fallbackExternalUrl: String? = null,
        val isExplicitNoteref: Boolean = false,
        val isExplicitBacklink: Boolean = false,
        val inSup: Boolean = false,
        val sourceAnchorId: String? = null,
    ) {
        fun toRawInternalLink(blockIndex: Int): RawInternalLink = RawInternalLink(
            blockIndex = blockIndex,
            start = start,
            end = end,
            targetKey = targetKey,
            fallbackExternalUrl = fallbackExternalUrl,
            isExplicitNoteref = isExplicitNoteref,
            isExplicitBacklink = isExplicitBacklink,
            inSup = inSup,
            sourceAnchorId = sourceAnchorId,
        )
    }

    internal data class OpenAnchorScope(
        val id: String,
        val tag: String,
        val startBlockIndex: Int,
        val isExplicitFootnote: Boolean,
        val insideFootnotesContainer: Boolean,
    )

    private class AsideCaptureState(
        val rootId: String?,
        val isExplicitFootnote: Boolean,
        var depth: Int = 1,
        val footnoteContainerStack: ArrayList<Pair<String, Boolean>> = ArrayList(),
        val blocks: ArrayList<DocBlock> = ArrayList(),
        val anchors: LinkedHashMap<String, AnchorPosition> = LinkedHashMap(),
        val openAnchorScopes: ArrayList<OpenAnchorScope> = ArrayList(),
        val anchorScopes: LinkedHashMap<String, AnchorBlockScope> = LinkedHashMap(),
        val internalLinks: ArrayList<RawInternalLink> = ArrayList(),
    )

    internal class ListContext(
        val ordered: Boolean,
        var nextIndex: Int = 0,
        val openedAtBlockquoteDepth: Int = 0,
    ) {
        var currentPrefix: String = "•"
        var prefixConsumed: Boolean = false

        fun advanceItem() {
            nextIndex++
            currentPrefix = if (ordered) "$nextIndex." else "•"
            prefixConsumed = false
        }

        fun copyState(): ListContext = ListContext(
            ordered = ordered,
            nextIndex = nextIndex,
            openedAtBlockquoteDepth = openedAtBlockquoteDepth,
        ).also {
            it.currentPrefix = currentPrefix
            it.prefixConsumed = prefixConsumed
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

    private val SCHEME_PREFIX_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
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

    private val STANDALONE_WRAPPER_EMBED_KINDS = setOf(
        EmbedKind.YOUTUBE,
        EmbedKind.VIMEO,
        EmbedKind.TWITTER,
        EmbedKind.SPOTIFY,
    )

    private val IGNORED_SUBTREE_TAGS = setOf(
        "script", "style", "head", "svg", "noscript", "nav", "footer",
    )

    private val IGNORED_OR_EMBED_CONTAINER_TAGS = IGNORED_SUBTREE_TAGS + setOf(
        "aside", "iframe", "lite-youtube", "lite-vimeo", "video", "audio",
    )

    private val BLOCK_LEVEL_TAGS = setOf(
        "p", "div", "section", "article", "main", "header", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "ul", "ol", "li", "pre", "hr", "figure", "figcaption", "video", "audio", "iframe",
        "table", "tr", "td", "th", "caption",
    )

    private val SCOPE_TRACKED_TAGS = setOf(
        "li", "div", "section", "article", "main", "header", "address", "dd", "dt", "p", "blockquote",
        "table", "tr", "td", "th", "caption",
    )

    private val TABLE_STRUCTURE_TAGS = setOf(
        "table", "colgroup", "col", "thead", "tbody", "tfoot", "tr", "td", "th", "caption",
    )

    private val FOOTNOTE_CONTAINER_TRACKED_TAGS = setOf("div", "section", "ol", "ul")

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
