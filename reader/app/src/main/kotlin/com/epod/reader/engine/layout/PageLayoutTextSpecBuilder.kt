package com.epod.reader.engine

import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import kotlin.math.roundToInt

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

internal object PageLayoutTextSpecBuilder {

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

    fun buildTextBlockSpec(
        block: DocBlock,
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
                val sameAsPrev = block.quoteGroupId > 0 &&
                    prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val sameAsNext = block.quoteGroupId > 0 &&
                    nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val baseWidth = (contentWidthPx - indentPx).coerceAtLeast(48)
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
                    textLeftPx = contentLeftPx + indentPx + resolved.leftIndentPx,
                    textWidthPx = resolved.textWidthPx,
                    topGapPx = if (sameAsPrev) 0 else (paragraphGapPx / 2),
                    bottomGapPx = if (sameAsNext) (paragraphGapPx * 0.7f).roundToInt().coerceAtLeast(4) else paragraphGapPx,
                    quoteBarX = contentLeftPx + (4f * density).roundToInt(),
                    quoteBarWidthPx = barWidthPx,
                    quoteGroupId = block.quoteGroupId,
                    role = TextSliceRole.BLOCKQUOTE,
                )
            }

            is DocBlock.ListItem -> {
                val depthIndent = (block.depth.coerceIn(0, 4) * 14f * density).roundToInt()
                val gutterPx = (22f * density).roundToInt().coerceAtLeast(14)
                val isFollowedByContinuation = nextBlock is DocBlock.ListItem && nextBlock.prefix.isEmpty()
                if (block.quoteGroupId <= 0) {
                    val totalIndent = depthIndent + gutterPx
                    val bottomGapPx = when {
                        isFollowedByContinuation -> (paragraphGapPx * 0.75f).roundToInt().coerceAtLeast(4)
                        block.prefix.isEmpty() -> paragraphGapPx
                        else -> (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4)
                    }
                    TextBlockSpec(
                        richText = block.text,
                        style = BlockTextStyle(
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
                        ),
                        textLeftPx = contentLeftPx + totalIndent,
                        textWidthPx = (contentWidthPx - totalIndent).coerceAtLeast(48),
                        topGapPx = 0,
                        bottomGapPx = bottomGapPx,
                        listPrefix = block.prefix,
                        listPrefixX = contentLeftPx + depthIndent,
                        role = TextSliceRole.BODY,
                    )
                } else {
                    val quoteIndentPx = (16f * density).roundToInt().coerceAtLeast(8)
                    val barWidthPx = (2f * density).roundToInt().coerceAtLeast(2)
                    val sameAsPrev = prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                    val sameAsNext = nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                    val baseWidth = (contentWidthPx - quoteIndentPx).coerceAtLeast(48)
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
                    val (cssLeftIndentPx, cssRightIndentPx, _) = computeHorizontalBlockIndents(
                        ps = ps,
                        opts = opts,
                        bodyTextSizePx = bodyTextSizePx,
                        availableWidthPx = baseWidth,
                    )
                    val availableAfterCss = (baseWidth - cssLeftIndentPx - cssRightIndentPx).coerceAtLeast(48)
                    val maxListIndent = (availableAfterCss - 48).coerceAtLeast(0)
                    val effectiveGutterPx = gutterPx.coerceAtMost(maxListIndent)
                    val effectiveDepthIndent = depthIndent.coerceAtMost((maxListIndent - effectiveGutterPx).coerceAtLeast(0))
                    val listPrefixX = contentLeftPx + quoteIndentPx + cssLeftIndentPx + effectiveDepthIndent
                    val textLeftPx = listPrefixX + effectiveGutterPx
                    val textWidthPx = (availableAfterCss - effectiveDepthIndent - effectiveGutterPx).coerceAtLeast(48)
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
                        style = BlockTextStyle(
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
                        ),
                        textLeftPx = textLeftPx,
                        textWidthPx = textWidthPx,
                        topGapPx = topGapPx,
                        bottomGapPx = bottomGapPx,
                        quoteBarX = contentLeftPx + (4f * density).roundToInt(),
                        quoteBarWidthPx = barWidthPx,
                        quoteGroupId = block.quoteGroupId,
                        listPrefix = block.prefix,
                        listPrefixX = listPrefixX,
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
