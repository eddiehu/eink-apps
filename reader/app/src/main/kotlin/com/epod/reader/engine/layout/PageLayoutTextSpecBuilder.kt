package com.epod.reader.engine.layout

import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import kotlin.math.roundToInt
import com.epod.reader.engine.epub.EpubCssParser
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.PublisherBlockStyle
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TextSliceRole

internal data class TextBlockSpec(
    val richText: RichText,
    val style: BlockTextStyle,
    val textLeftPx: Int,
    val textWidthPx: Int,
    val topGapPx: Int,
    val bottomGapPx: Int,
    val isHeading: Boolean = false,
    val quoteBarX: Int = 0,
    val quoteBarWidthPx: Int = 0,
    val quoteGroupId: Int = 0,
    val listPrefix: String? = null,
    val listPrefixX: Int = 0,
    val role: TextSliceRole = TextSliceRole.BODY,
    val usesCssVerticalMargins: Boolean = false,
)

internal data class ListItemRunMetrics(
    val isOrdered: Boolean,
    val maxMarkerWidthPx: Int,
    val markerGapPx: Int,
    val gutterPx: Int,
    private val markerWidthsPx: Map<Int, Int> = emptyMap(),
) {
    fun markerWidthPxOrNull(blockIndex: Int): Int? = markerWidthsPx[blockIndex]
}

internal object PageLayoutTextSpecBuilder {

    private const val LIST_BASE_GUTTER_DP = 22f
    private const val LIST_DEPTH_INDENT_DP = 14f
    private const val LIST_MIN_GUTTER_PX = 14
    private const val LIST_MARKER_GAP_EM = 0.35f
    private const val LIST_MIN_MARKER_GAP_DP = 6f
    private const val LIST_MIN_TEXT_WIDTH_PX = 48

    private data class ResolvedBlockCssTextProps(
        val bold: Boolean,
        val italic: Boolean,
        val alignment: BlockAlignment,
        val justify: Boolean,
        val leftIndentPx: Int,
        val rightIndentPx: Int,
        val textWidthPx: Int,
        val firstLineIndentPx: Int,
        val hangingIndentPx: Int,
    )

    private fun DocBlock?.quoteGroupIdOrZero(): Int = when (this) {
        is DocBlock.Blockquote -> quoteGroupId
        is DocBlock.ListItem -> quoteGroupId
        is DocBlock.Heading -> quoteGroupId
        else -> 0
    }

    private fun isOrderedPrefix(prefix: String): Boolean = prefix.isNotEmpty() && prefix != "•"

    private fun isBlockquoteNestedInList(
        block: DocBlock,
        targetDepth: Int,
        targetQuoteGroupId: Int,
    ): Boolean = block is DocBlock.Blockquote &&
        block.listDepth >= targetDepth &&
        (targetQuoteGroupId <= 0 || block.quoteGroupId == targetQuoteGroupId)

    /**
     * Resolves the enclosing list run metrics for a [DocBlock.Blockquote] nested inside a list
     * item so the blockquote aligns cleanly with the item's text column. Returns null when the
     * quote is top-level or shares its quote group with non-blockquote blocks (keeping the quote
     * bar unbroken). Memoizes results across the contiguous quote group in [blockquoteCache] to
     * avoid O(M²) scanning on long multi-paragraph blockquotes.
     */
    fun resolveEnclosingListRunMetricsForBlockquote(
        blocks: List<DocBlock>,
        blockIndex: Int,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        bodyTextSizePx: Float,
        density: Float,
        cache: MutableMap<Int, ListItemRunMetrics>? = null,
        blockquoteCache: MutableMap<Int, ListItemRunMetrics?>? = null,
    ): ListItemRunMetrics? {
        if (blockquoteCache != null && blockquoteCache.containsKey(blockIndex)) {
            return blockquoteCache[blockIndex]
        }
        val quote = blocks[blockIndex] as? DocBlock.Blockquote ?: return null
        if (quote.listDepth < 0) {
            blockquoteCache?.put(blockIndex, null)
            return null
        }

        val groupQuoteIndices = ArrayList<Int>()
        groupQuoteIndices.add(blockIndex)
        var mixedGroup = false
        var groupStart = blockIndex
        if (quote.quoteGroupId > 0) {
            var s = blockIndex - 1
            while (s >= 0 && blocks[s].quoteGroupIdOrZero() == quote.quoteGroupId) {
                if (blocks[s] is DocBlock.Blockquote) {
                    groupQuoteIndices.add(s)
                    groupStart = s
                } else {
                    mixedGroup = true
                }
                s--
            }
            var e = blockIndex + 1
            while (e < blocks.size && blocks[e].quoteGroupIdOrZero() == quote.quoteGroupId) {
                if (blocks[e] is DocBlock.Blockquote) {
                    groupQuoteIndices.add(e)
                } else {
                    mixedGroup = true
                }
                e++
            }
        }

        val resolved: ListItemRunMetrics? = if (mixedGroup) {
            null
        } else {
            var i = groupStart - 1
            var found: ListItemRunMetrics? = null
            while (i >= 0) {
                val b = blocks[i]
                when {
                    b is DocBlock.Blockquote && b.listDepth >= quote.listDepth -> i--
                    b is DocBlock.HorizontalRule ||
                        b is DocBlock.ImageBlock ||
                        b is DocBlock.CodeBlock ||
                        b is DocBlock.TableBlock ||
                        b is DocBlock.EmbedBlock -> i--
                    b is DocBlock.ListItem -> {
                        if (b.depth == quote.listDepth && b.quoteGroupId <= 0) {
                            found = resolveListItemRunMetrics(
                                blocks = blocks,
                                blockIndex = i,
                                measurer = measurer,
                                formatting = formatting,
                                bodyTextSizePx = bodyTextSizePx,
                                density = density,
                                cache = cache,
                            )
                            break
                        }
                        if (b.depth < quote.listDepth) break
                        i--
                    }
                    else -> break
                }
            }
            found
        }
        if (blockquoteCache != null) {
            for (idx in groupQuoteIndices) {
                blockquoteCache[idx] = resolved
            }
        }
        return resolved
    }

    private fun buildListItemTextStyle(
        block: DocBlock.ListItem,
        formatting: ReaderFormatting,
        bodyTextSizePx: Float,
        opts: PublisherStyleOptions,
    ): BlockTextStyle {
        if (block.quoteGroupId <= 0) {
            return BlockTextStyle(
                fontFamily = formatting.fontFamily,
                textSizePx = bodyTextSizePx,
                lineHeightMultiplier = formatting.lineHeightMultiplier,
                justify = formatting.justified,
                fontId = formatting.fontId,
                fontWeight = formatting.fontWeight,
                fontWidthPercent = formatting.fontWidthPercent,
                customFontGeneration = formatting.customFontGeneration,
                applyPublisherTextSizing = opts.textSizing,
                applyPublisherTextTransform = opts.textTransform,
                applyPublisherTextDecorations = opts.textDecorations,
            )
        }
        val ps = block.publisherStyle
        val bold = if (opts.textDecorations && ps?.fontWeight != null) {
            ps.fontWeight == CssFontWeight.BOLD
        } else {
            false
        }
        val italic = if (opts.textDecorations && ps?.fontStyle != null) {
            ps.fontStyle == CssFontStyle.ITALIC
        } else {
            true
        }
        val scale = if (opts.textSizing && ps?.fontSizeScale != null) {
            (ps.fontSizeScale * 0.96f).coerceIn(
                EpubCssParser.MIN_TEXT_SIZE_SCALE,
                EpubCssParser.MAX_TEXT_SIZE_SCALE,
            )
        } else {
            0.96f
        }
        return BlockTextStyle(
            fontFamily = formatting.fontFamily,
            textSizePx = (bodyTextSizePx * scale).coerceAtLeast(10f),
            lineHeightMultiplier = formatting.lineHeightMultiplier,
            bold = bold,
            italic = italic,
            justify = formatting.justified,
            fontId = formatting.fontId,
            fontWeight = formatting.fontWeight,
            fontWidthPercent = formatting.fontWidthPercent,
            customFontGeneration = formatting.customFontGeneration,
            applyPublisherTextSizing = opts.textSizing,
            applyPublisherTextTransform = opts.textTransform,
            applyPublisherTextDecorations = opts.textDecorations,
        )
    }

    /**
     * Measures the marker column for the contiguous list run containing [blockIndex] at the same
     * nesting depth and quote group, skipping deeper nested sublists so sibling items (e.g. 8.–11.
     * or 1.–100.) share a consistent hanging indent and never clip or overlap item text.
     */
    fun resolveListItemRunMetrics(
        blocks: List<DocBlock>,
        blockIndex: Int,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        bodyTextSizePx: Float,
        density: Float,
        cache: MutableMap<Int, ListItemRunMetrics>? = null,
    ): ListItemRunMetrics {
        cache?.get(blockIndex)?.let { return it }
        val target = blocks[blockIndex] as DocBlock.ListItem
        val targetDepth = target.depth
        val targetQuoteGroupId = target.quoteGroupId
        var targetIsOrdered: Boolean? = if (target.prefix.isEmpty()) null else isOrderedPrefix(target.prefix)
        val runIndices = ArrayList<Int>()
        runIndices.add(blockIndex)
        val pendingContinuations = ArrayList<Int>()

        var i = blockIndex - 1
        while (i >= 0) {
            val block = blocks[i]
            if (isBlockquoteNestedInList(block, targetDepth, targetQuoteGroupId)) {
                i--
                continue
            }
            val b = block as? DocBlock.ListItem ?: break
            if (b.quoteGroupId != targetQuoteGroupId || b.depth < targetDepth) break
            if (b.depth == targetDepth) {
                if (b.prefix.isEmpty()) {
                    pendingContinuations.add(i)
                } else {
                    val bOrdered = isOrderedPrefix(b.prefix)
                    if (targetIsOrdered == null) {
                        targetIsOrdered = bOrdered
                    } else if (bOrdered != targetIsOrdered) {
                        break
                    }
                    if (pendingContinuations.isNotEmpty()) {
                        runIndices.addAll(pendingContinuations)
                        pendingContinuations.clear()
                    }
                    runIndices.add(i)
                }
            }
            i--
        }
        // Only keep trailing continuations when target itself is a continuation; otherwise any
        // unconsumed pendingContinuations belonged to a preceding list of a different type or orphan.
        if (target.prefix.isEmpty() && targetIsOrdered == null && pendingContinuations.isNotEmpty()) {
            runIndices.addAll(pendingContinuations)
        }

        val resolvedIsOrdered = targetIsOrdered ?: false
        if (target.prefix.isNotEmpty() || targetIsOrdered != null) {
            var j = blockIndex + 1
            while (j < blocks.size) {
                val block = blocks[j]
                if (isBlockquoteNestedInList(block, targetDepth, targetQuoteGroupId)) {
                    j++
                    continue
                }
                val b = block as? DocBlock.ListItem ?: break
                if (b.quoteGroupId != targetQuoteGroupId || b.depth < targetDepth) break
                if (b.depth == targetDepth) {
                    if (b.prefix.isNotEmpty() && isOrderedPrefix(b.prefix) != resolvedIsOrdered) break
                    runIndices.add(j)
                }
                j++
            }
        }

        val baseGutterPx = (LIST_BASE_GUTTER_DP * density).roundToInt().coerceAtLeast(LIST_MIN_GUTTER_PX)
        val opts = formatting.publisherStyles
        var maxMarkerWidthPx = 0
        var maxMarkerTextSizePx = 0f
        val markerWidths = if (resolvedIsOrdered) HashMap<Int, Int>(runIndices.size) else null
        for (idx in runIndices) {
            val item = blocks[idx] as DocBlock.ListItem
            if (item.prefix.isEmpty()) continue
            val style = buildListItemTextStyle(item, formatting, bodyTextSizePx, opts)
            if (style.textSizePx > maxMarkerTextSizePx) maxMarkerTextSizePx = style.textSizePx
            val widthPx = measurer.measureIntrinsicWidthPx(RichText.plain(item.prefix), style).coerceAtLeast(0)
            if (widthPx > maxMarkerWidthPx) maxMarkerWidthPx = widthPx
            markerWidths?.put(idx, widthPx)
        }
        val markerGapPx = if (maxMarkerWidthPx > 0) {
            (maxMarkerTextSizePx * LIST_MARKER_GAP_EM)
                .roundToInt()
                .coerceAtLeast((LIST_MIN_MARKER_GAP_DP * density).roundToInt().coerceAtLeast(4))
        } else {
            0
        }
        val gutterPx = maxOf(baseGutterPx, maxMarkerWidthPx + markerGapPx)
        val metrics = ListItemRunMetrics(
            isOrdered = resolvedIsOrdered,
            maxMarkerWidthPx = maxMarkerWidthPx,
            markerGapPx = markerGapPx,
            gutterPx = gutterPx,
            markerWidthsPx = markerWidths ?: emptyMap(),
        )
        if (cache != null) {
            for (idx in runIndices) {
                cache[idx] = metrics
            }
        }
        return metrics
    }

    fun buildTextBlockSpec(
        block: DocBlock,
        blockIndex: Int = -1,
        prevBlock: DocBlock?,
        nextBlock: DocBlock?,
        formatting: ReaderFormatting,
        bodyTextSizePx: Float,
        density: Float,
        contentLeftPx: Int,
        contentWidthPx: Int,
        paragraphGapPx: Int,
        headingTopGapPx: Int,
        headingBottomGapPx: Int,
        listRunMetrics: ListItemRunMetrics? = null,
    ): TextBlockSpec {
        val opts = formatting.publisherStyles
        return when (block) {
            is DocBlock.Heading -> {
                val ps = block.publisherStyle
                val isQuoted = block.quoteGroupId > 0
                val quoteIndentPx = if (isQuoted) (16f * density).roundToInt().coerceAtLeast(8) else 0
                val barWidthPx = if (isQuoted) (2f * density).roundToInt().coerceAtLeast(2) else 0
                val sameAsPrev = isQuoted && prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val sameAsNext = isQuoted && nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val baseWidth = if (isQuoted) (contentWidthPx - quoteIndentPx).coerceAtLeast(48) else contentWidthPx
                val defaultScale = when (block.level) {
                    1 -> 1.34f
                    2 -> 1.22f
                    3 -> 1.12f
                    else -> 1.05f
                }
                val scale = if (opts.textSizing && ps?.fontSizeScale != null) {
                    ps.fontSizeScale.coerceIn(1.0f, EpubCssParser.MAX_TEXT_SIZE_SCALE)
                } else {
                    defaultScale
                }
                val resolved = resolveBlockCssTextProps(
                    ps = ps,
                    opts = opts,
                    bodyTextSizePx = bodyTextSizePx,
                    availableWidthPx = baseWidth,
                    defaultBold = true,
                    defaultItalic = false,
                    userJustified = false,
                    allowUserJustify = false,
                )
                val usesCssMargins = opts.paragraphSpacing &&
                    ps != null &&
                    (ps.marginTopEm != null || ps.marginBottomEm != null)
                val topGap = when {
                    usesCssMargins -> cssVerticalMarginPx(ps?.marginTopEm, bodyTextSizePx)
                    isQuoted && sameAsPrev -> 0
                    else -> headingTopGapPx
                }
                val bottomGap = when {
                    usesCssMargins -> cssVerticalMarginPx(ps?.marginBottomEm, bodyTextSizePx)
                    isQuoted && !sameAsNext -> paragraphGapPx
                    else -> headingBottomGapPx
                }
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = (bodyTextSizePx * scale).coerceAtLeast(10f),
                        lineHeightMultiplier = (formatting.lineHeightMultiplier * 0.92f)
                            .coerceAtLeast(ReaderFormatting.MIN_LINE_HEIGHT),
                        bold = resolved.bold,
                        italic = resolved.italic,
                        justify = false,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        fontWidthPercent = formatting.fontWidthPercent,
                        customFontGeneration = formatting.customFontGeneration,
                        alignment = resolved.alignment,
                        firstLineIndentPx = resolved.firstLineIndentPx,
                        hangingIndentPx = resolved.hangingIndentPx,
                        applyPublisherTextSizing = opts.textSizing,
                        applyPublisherTextTransform = opts.textTransform,
                        applyPublisherTextDecorations = opts.textDecorations,
                    ),
                    textLeftPx = contentLeftPx + quoteIndentPx + resolved.leftIndentPx,
                    textWidthPx = resolved.textWidthPx,
                    topGapPx = topGap,
                    bottomGapPx = bottomGap,
                    isHeading = true,
                    quoteBarX = if (isQuoted) contentLeftPx + (4f * density).roundToInt() else 0,
                    quoteBarWidthPx = barWidthPx,
                    quoteGroupId = if (isQuoted) block.quoteGroupId else 0,
                    role = TextSliceRole.HEADING,
                    usesCssVerticalMargins = usesCssMargins,
                )
            }

            is DocBlock.ArticleMeta -> {
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = ReaderFontFamily.SANS,
                        textSizePx = (bodyTextSizePx * 0.78f).coerceAtLeast(10f),
                        lineHeightMultiplier = 1.3f,
                        bold = false,
                        italic = false,
                        justify = false,
                        fontId = EInkFontCatalog.DEFAULT_READING_SANS_ID,
                        fontWeight = EInkFontWeight.REGULAR,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    textLeftPx = contentLeftPx,
                    textWidthPx = contentWidthPx,
                    topGapPx = 0,
                    bottomGapPx = (bodyTextSizePx * 0.55f).roundToInt().coerceAtLeast(6),
                    role = TextSliceRole.META,
                )
            }

            is DocBlock.Paragraph -> {
                if (block.isCaption) {
                    TextBlockSpec(
                        richText = block.text,
                        style = BlockTextStyle(
                            fontFamily = formatting.fontFamily,
                            textSizePx = (bodyTextSizePx * 0.88f).coerceAtLeast(10f),
                            lineHeightMultiplier = formatting.lineHeightMultiplier,
                            italic = true,
                            justify = false,
                            fontId = formatting.fontId,
                            fontWeight = formatting.fontWeight,
                            fontWidthPercent = formatting.fontWidthPercent,
                            customFontGeneration = formatting.customFontGeneration,
                            alignment = BlockAlignment.CENTER,
                            applyPublisherTextSizing = opts.textSizing,
                            applyPublisherTextTransform = opts.textTransform,
                            applyPublisherTextDecorations = opts.textDecorations,
                        ),
                        textLeftPx = contentLeftPx,
                        textWidthPx = contentWidthPx,
                        topGapPx = 0,
                        bottomGapPx = paragraphGapPx,
                        role = TextSliceRole.CAPTION,
                    )
                } else {
                    val ps = block.publisherStyle
                    val sizeScale = if (opts.textSizing && ps?.fontSizeScale != null) {
                        ps.fontSizeScale.coerceIn(
                            EpubCssParser.MIN_TEXT_SIZE_SCALE,
                            EpubCssParser.MAX_TEXT_SIZE_SCALE,
                        )
                    } else {
                        1f
                    }
                    val effectiveTextSizePx = (bodyTextSizePx * sizeScale).coerceAtLeast(10f)
                    val isPromotedHeading = sizeScale >= 1.15f && block.text.length <= 200
                    val effectiveLineHeight = if (isPromotedHeading) {
                        (formatting.lineHeightMultiplier * 0.92f)
                            .coerceAtLeast(ReaderFormatting.MIN_LINE_HEIGHT)
                    } else {
                        formatting.lineHeightMultiplier
                    }
                    val resolved = resolveBlockCssTextProps(
                        ps = ps,
                        opts = opts,
                        bodyTextSizePx = bodyTextSizePx,
                        availableWidthPx = contentWidthPx,
                        defaultBold = false,
                        defaultItalic = false,
                        userJustified = formatting.justified,
                        allowUserJustify = true,
                    )
                    val usesCssMargins = opts.paragraphSpacing &&
                        ps != null &&
                        (ps.marginTopEm != null || ps.marginBottomEm != null)
                    val topGap: Int
                    val bottomGap: Int
                    if (usesCssMargins) {
                        topGap = cssVerticalMarginPx(ps?.marginTopEm, bodyTextSizePx)
                        var rawBottom = cssVerticalMarginPx(ps?.marginBottomEm, bodyTextSizePx)
                        if (rawBottom == 0 && nextBlock is DocBlock.Paragraph && !nextBlock.isCaption) {
                            val nextPs = nextBlock.publisherStyle
                            val nextTopPx = if (nextPs != null && (nextPs.marginTopEm != null || nextPs.marginBottomEm != null)) {
                                cssVerticalMarginPx(nextPs.marginTopEm, bodyTextSizePx)
                            } else {
                                0
                            }
                            val nextHasVisibleFirstLineIndent = opts.firstLineIndent && (nextPs?.textIndentEm ?: 0f) > 0.05f
                            val curDifferentiated = isVisuallyDifferentiatedParagraph(ps, opts)
                            val nextDifferentiated = isVisuallyDifferentiatedParagraph(nextPs, opts)
                            if (nextTopPx == 0 && !nextHasVisibleFirstLineIndent && !curDifferentiated && !nextDifferentiated) {
                                rawBottom = paragraphGapPx
                            }
                        }
                        bottomGap = rawBottom
                    } else {
                        topGap = if (isPromotedHeading) headingTopGapPx else 0
                        bottomGap = if (isPromotedHeading) headingBottomGapPx else paragraphGapPx
                    }
                    TextBlockSpec(
                        richText = block.text,
                        style = BlockTextStyle(
                            fontFamily = formatting.fontFamily,
                            textSizePx = effectiveTextSizePx,
                            lineHeightMultiplier = effectiveLineHeight,
                            bold = resolved.bold,
                            italic = resolved.italic,
                            justify = resolved.justify,
                            fontId = formatting.fontId,
                            fontWeight = formatting.fontWeight,
                            fontWidthPercent = formatting.fontWidthPercent,
                            customFontGeneration = formatting.customFontGeneration,
                            alignment = resolved.alignment,
                            firstLineIndentPx = resolved.firstLineIndentPx,
                            hangingIndentPx = resolved.hangingIndentPx,
                            applyPublisherTextSizing = opts.textSizing,
                            applyPublisherTextTransform = opts.textTransform,
                            applyPublisherTextDecorations = opts.textDecorations,
                        ),
                        textLeftPx = contentLeftPx + resolved.leftIndentPx,
                        textWidthPx = resolved.textWidthPx,
                        topGapPx = topGap,
                        bottomGapPx = bottomGap,
                        isHeading = isPromotedHeading,
                        role = TextSliceRole.BODY,
                        usesCssVerticalMargins = usesCssMargins,
                    )
                }
            }

            is DocBlock.Blockquote -> {
                val ps = block.publisherStyle
                val indentPx = (16f * density).roundToInt().coerceAtLeast(8)
                val barWidthPx = (2f * density).roundToInt().coerceAtLeast(2)
                val rawListIndentPx = if (block.listDepth >= 0 && listRunMetrics != null) {
                    val depthIndent = (block.listDepth.coerceIn(0, 4) * LIST_DEPTH_INDENT_DP * density).roundToInt()
                    val maxListIndent = (contentWidthPx - LIST_MIN_TEXT_WIDTH_PX).coerceAtLeast(0)
                    val effectiveGutterPx = listRunMetrics.gutterPx.coerceAtMost(maxListIndent)
                    val effectiveDepthIndent = depthIndent.coerceAtMost((maxListIndent - effectiveGutterPx).coerceAtLeast(0))
                    effectiveDepthIndent + effectiveGutterPx
                } else {
                    0
                }
                val maxListBlockquoteIndent = (contentWidthPx - indentPx - LIST_MIN_TEXT_WIDTH_PX).coerceAtLeast(0)
                val initialListIndentPx = rawListIndentPx.coerceAtMost(maxListBlockquoteIndent)
                val sameAsPrev = block.quoteGroupId > 0 &&
                    prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val sameAsNext = block.quoteGroupId > 0 &&
                    nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val baseWidth = (contentWidthPx - initialListIndentPx - indentPx).coerceAtLeast(LIST_MIN_TEXT_WIDTH_PX)
                val resolved = resolveBlockCssTextProps(
                    ps = ps,
                    opts = opts,
                    bodyTextSizePx = bodyTextSizePx,
                    availableWidthPx = baseWidth,
                    defaultBold = false,
                    defaultItalic = true,
                    userJustified = formatting.justified,
                    allowUserJustify = true,
                )
                val rightOverflowPx = if (block.listDepth >= 0 && initialListIndentPx > 0) {
                    (initialListIndentPx + indentPx + resolved.leftIndentPx + resolved.textWidthPx - contentWidthPx)
                        .coerceAtLeast(0)
                } else {
                    0
                }
                val listIndentPx = (initialListIndentPx - rightOverflowPx).coerceAtLeast(0)
                val quoteOriginX = contentLeftPx + listIndentPx
                val scale = if (opts.textSizing && ps?.fontSizeScale != null) {
                    (ps.fontSizeScale * 0.96f).coerceIn(
                        EpubCssParser.MIN_TEXT_SIZE_SCALE,
                        EpubCssParser.MAX_TEXT_SIZE_SCALE,
                    )
                } else {
                    0.96f
                }
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = (bodyTextSizePx * scale).coerceAtLeast(10f),
                        lineHeightMultiplier = formatting.lineHeightMultiplier,
                        bold = resolved.bold,
                        italic = resolved.italic,
                        justify = resolved.justify,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        fontWidthPercent = formatting.fontWidthPercent,
                        customFontGeneration = formatting.customFontGeneration,
                        alignment = resolved.alignment,
                        firstLineIndentPx = resolved.firstLineIndentPx,
                        hangingIndentPx = resolved.hangingIndentPx,
                        applyPublisherTextSizing = opts.textSizing,
                        applyPublisherTextTransform = opts.textTransform,
                        applyPublisherTextDecorations = opts.textDecorations,
                    ),
                    textLeftPx = quoteOriginX + indentPx + resolved.leftIndentPx,
                    textWidthPx = resolved.textWidthPx,
                    topGapPx = if (sameAsPrev) 0 else (paragraphGapPx / 2),
                    bottomGapPx = if (sameAsNext) (paragraphGapPx * 0.7f).roundToInt().coerceAtLeast(4) else paragraphGapPx,
                    quoteBarX = quoteOriginX + (4f * density).roundToInt(),
                    quoteBarWidthPx = barWidthPx,
                    quoteGroupId = block.quoteGroupId,
                    role = TextSliceRole.BLOCKQUOTE,
                )
            }

            is DocBlock.ListItem -> {
                val depthIndent = (block.depth.coerceIn(0, 4) * LIST_DEPTH_INDENT_DP * density).roundToInt()
                val baseGutterPx = (LIST_BASE_GUTTER_DP * density).roundToInt().coerceAtLeast(LIST_MIN_GUTTER_PX)
                val gutterPx = listRunMetrics?.gutterPx ?: baseGutterPx
                val itemStyle = buildListItemTextStyle(block, formatting, bodyTextSizePx, opts)
                val isFollowedByContinuation = nextBlock is DocBlock.ListItem && nextBlock.prefix.isEmpty()
                fun resolvePrefixX(slotLeftPx: Int, effectiveGutterPx: Int): Int {
                    if (
                        block.prefix.isEmpty() ||
                        listRunMetrics == null ||
                        !listRunMetrics.isOrdered ||
                        listRunMetrics.maxMarkerWidthPx <= 0
                    ) {
                        return slotLeftPx
                    }
                    val markerWidthPx = listRunMetrics.markerWidthPxOrNull(blockIndex) ?: return slotLeftPx
                    val rightEdgeShift = (listRunMetrics.maxMarkerWidthPx - markerWidthPx).coerceAtLeast(0)
                    val maxShift = (effectiveGutterPx - listRunMetrics.markerGapPx - markerWidthPx).coerceAtLeast(0)
                    return slotLeftPx + rightEdgeShift.coerceAtMost(maxShift)
                }
                if (block.quoteGroupId <= 0) {
                    val maxListIndent = (contentWidthPx - LIST_MIN_TEXT_WIDTH_PX).coerceAtLeast(0)
                    val effectiveGutterPx = gutterPx.coerceAtMost(maxListIndent)
                    val effectiveDepthIndent = depthIndent.coerceAtMost((maxListIndent - effectiveGutterPx).coerceAtLeast(0))
                    val slotLeftPx = contentLeftPx + effectiveDepthIndent
                    val totalIndent = effectiveDepthIndent + effectiveGutterPx
                    val bottomGapPx = when {
                        isFollowedByContinuation -> (paragraphGapPx * 0.75f).roundToInt().coerceAtLeast(4)
                        block.prefix.isEmpty() -> paragraphGapPx
                        else -> (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4)
                    }
                    TextBlockSpec(
                        richText = block.text,
                        style = itemStyle,
                        textLeftPx = contentLeftPx + totalIndent,
                        textWidthPx = (contentWidthPx - totalIndent).coerceAtLeast(LIST_MIN_TEXT_WIDTH_PX),
                        topGapPx = 0,
                        bottomGapPx = bottomGapPx,
                        listPrefix = block.prefix,
                        listPrefixX = resolvePrefixX(slotLeftPx, effectiveGutterPx),
                        role = TextSliceRole.BODY,
                    )
                } else {
                    val quoteIndentPx = (16f * density).roundToInt().coerceAtLeast(8)
                    val barWidthPx = (2f * density).roundToInt().coerceAtLeast(2)
                    val sameAsPrev = prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                    val sameAsNext = nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                    val baseWidth = (contentWidthPx - quoteIndentPx).coerceAtLeast(LIST_MIN_TEXT_WIDTH_PX)
                    val (cssLeftIndentPx, cssRightIndentPx, _) = computeHorizontalBlockIndents(
                        ps = block.publisherStyle,
                        opts = opts,
                        bodyTextSizePx = bodyTextSizePx,
                        availableWidthPx = baseWidth,
                    )
                    val availableAfterCss = (baseWidth - cssLeftIndentPx - cssRightIndentPx).coerceAtLeast(LIST_MIN_TEXT_WIDTH_PX)
                    val maxListIndent = (availableAfterCss - LIST_MIN_TEXT_WIDTH_PX).coerceAtLeast(0)
                    val effectiveGutterPx = gutterPx.coerceAtMost(maxListIndent)
                    val effectiveDepthIndent = depthIndent.coerceAtMost((maxListIndent - effectiveGutterPx).coerceAtLeast(0))
                    val slotLeftPx = contentLeftPx + quoteIndentPx + cssLeftIndentPx + effectiveDepthIndent
                    val textLeftPx = slotLeftPx + effectiveGutterPx
                    val textWidthPx = (availableAfterCss - effectiveDepthIndent - effectiveGutterPx).coerceAtLeast(LIST_MIN_TEXT_WIDTH_PX)
                    val topGapPx = if (sameAsPrev) 0 else (paragraphGapPx / 2)
                    val bottomGapPx = when {
                        !sameAsNext -> paragraphGapPx
                        isFollowedByContinuation -> (paragraphGapPx * 0.75f).roundToInt().coerceAtLeast(4)
                        block.prefix.isEmpty() -> paragraphGapPx
                        nextBlock is DocBlock.ListItem -> (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4)
                        else -> (paragraphGapPx * 0.7f).roundToInt().coerceAtLeast(4)
                    }
                    TextBlockSpec(
                        richText = block.text,
                        style = itemStyle,
                        textLeftPx = textLeftPx,
                        textWidthPx = textWidthPx,
                        topGapPx = topGapPx,
                        bottomGapPx = bottomGapPx,
                        quoteBarX = contentLeftPx + (4f * density).roundToInt(),
                        quoteBarWidthPx = barWidthPx,
                        quoteGroupId = block.quoteGroupId,
                        listPrefix = block.prefix,
                        listPrefixX = resolvePrefixX(slotLeftPx, effectiveGutterPx),
                        role = TextSliceRole.BLOCKQUOTE,
                    )
                }
            }

            is DocBlock.CodeBlock -> {
                val padPx = (8f * density).roundToInt().coerceAtLeast(4)
                TextBlockSpec(
                    richText = RichText.plain(block.code),
                    style = BlockTextStyle(
                        fontFamily = ReaderFontFamily.MONO,
                        textSizePx = (bodyTextSizePx * 0.86f).coerceAtLeast(10f),
                        lineHeightMultiplier = 1.3f,
                        justify = false,
                        isCodeBlock = true,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    textLeftPx = contentLeftPx + padPx,
                    textWidthPx = (contentWidthPx - 2 * padPx).coerceAtLeast(48),
                    topGapPx = (paragraphGapPx / 2),
                    bottomGapPx = paragraphGapPx,
                    role = TextSliceRole.CODE_BLOCK,
                )
            }

            else -> error("Non-text block passed to buildTextBlockSpec: $block")
        }
    }

    fun collapseCssTopGap(
        topGapPx: Int,
        usesCssVerticalMargins: Boolean,
        lastCssBottomGapPx: Int,
    ): Int = if (usesCssVerticalMargins && lastCssBottomGapPx > 0) {
        (topGapPx - lastCssBottomGapPx).coerceAtLeast(0)
    } else {
        topGapPx
    }

    private fun resolveBlockCssTextProps(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        bodyTextSizePx: Float,
        availableWidthPx: Int,
        defaultBold: Boolean,
        defaultItalic: Boolean,
        userJustified: Boolean,
        allowUserJustify: Boolean,
    ): ResolvedBlockCssTextProps {
        val bold = if (opts.textDecorations && ps?.fontWeight != null) {
            ps.fontWeight == CssFontWeight.BOLD
        } else {
            defaultBold
        }
        val italic = if (opts.textDecorations && ps?.fontStyle != null) {
            ps.fontStyle == CssFontStyle.ITALIC
        } else {
            defaultItalic
        }
        val (alignment, justify) = resolveBlockAlignmentAndJustify(
            ps = ps,
            opts = opts,
            userJustified = userJustified,
            allowUserJustify = allowUserJustify,
        )
        val (leftIndentPx, rightIndentPx, hangingPx) = computeHorizontalBlockIndents(
            ps = ps,
            opts = opts,
            bodyTextSizePx = bodyTextSizePx,
            availableWidthPx = availableWidthPx,
        )
        val textWidthPx = (availableWidthPx - leftIndentPx - rightIndentPx).coerceAtLeast(48)
        val firstLineIndentPx = computeFirstLineIndentPx(
            ps = ps,
            opts = opts,
            alignment = alignment,
            bodyTextSizePx = bodyTextSizePx,
            textWidthPx = textWidthPx,
        )
        return ResolvedBlockCssTextProps(
            bold = bold,
            italic = italic,
            alignment = alignment,
            justify = justify,
            leftIndentPx = leftIndentPx,
            rightIndentPx = rightIndentPx,
            textWidthPx = textWidthPx,
            firstLineIndentPx = firstLineIndentPx,
            hangingIndentPx = hangingPx,
        )
    }

    internal fun cssVerticalMarginPx(marginEm: Float?, bodyTextSizePx: Float): Int =
        ((marginEm ?: 0f).coerceIn(0f, EpubCssParser.MAX_VERTICAL_MARGIN_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceAtLeast(0)

    private fun resolveBlockAlignmentAndJustify(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        userJustified: Boolean,
        allowUserJustify: Boolean,
    ): Pair<BlockAlignment, Boolean> {
        if (opts.alignment && ps?.textAlign != null) {
            return when (ps.textAlign) {
                BlockTextAlign.CENTER -> BlockAlignment.CENTER to false
                BlockTextAlign.RIGHT -> BlockAlignment.OPPOSITE to false
                BlockTextAlign.LEFT -> BlockAlignment.NORMAL to false
                BlockTextAlign.JUSTIFY -> BlockAlignment.NORMAL to (allowUserJustify && userJustified)
            }
        }
        return BlockAlignment.NORMAL to (allowUserJustify && userJustified)
    }

    private fun computeHorizontalBlockIndents(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        bodyTextSizePx: Float,
        availableWidthPx: Int,
    ): Triple<Int, Int, Int> {
        if (!opts.blockIndents || ps == null) return Triple(0, 0, 0)
        var rawLeft = ((ps.marginLeftEm ?: 0f).coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceAtLeast(0)
        var rawRight = ((ps.marginRightEm ?: 0f).coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceAtLeast(0)
        val maxTotalPx = (availableWidthPx * 0.40f).roundToInt().coerceAtLeast(0)
        if (rawLeft + rawRight > maxTotalPx && (rawLeft + rawRight) > 0) {
            val ratio = maxTotalPx.toFloat() / (rawLeft + rawRight).toFloat()
            rawLeft = (rawLeft * ratio).roundToInt()
            rawRight = (rawRight * ratio).roundToInt()
        }
        val rawHang = if ((ps.textIndentEm ?: 0f) < 0f && rawLeft > 0) {
            ((-(ps.textIndentEm!!)).coerceIn(0f, EpubCssParser.MAX_HANGING_INDENT_EM) * bodyTextSizePx)
                .roundToInt()
                .coerceIn(0, rawLeft)
        } else {
            0
        }
        val effectiveLeft = (rawLeft - rawHang).coerceAtLeast(0)
        return Triple(effectiveLeft, rawRight.coerceAtLeast(0), rawHang)
    }

    private fun computeFirstLineIndentPx(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        alignment: BlockAlignment,
        bodyTextSizePx: Float,
        textWidthPx: Int,
    ): Int {
        if (!opts.firstLineIndent || ps?.textIndentEm == null || ps.textIndentEm <= 0f) return 0
        if (alignment != BlockAlignment.NORMAL) return 0
        return (ps.textIndentEm.coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceIn(0, textWidthPx / 3)
    }

    private fun isVisuallyDifferentiatedParagraph(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
    ): Boolean {
        if (ps == null) return false
        if (opts.textSizing && ps.fontSizeScale != null && ps.fontSizeScale !in 0.97f..1.03f) {
            return true
        }
        if (opts.alignment && (ps.textAlign == BlockTextAlign.CENTER || ps.textAlign == BlockTextAlign.RIGHT)) {
            return true
        }
        if (opts.blockIndents &&
            ((ps.marginLeftEm ?: 0f) > 0.05f || (ps.marginRightEm ?: 0f) > 0.05f || (ps.textIndentEm ?: 0f) < -0.05f)
        ) {
            return true
        }
        return false
    }
}
