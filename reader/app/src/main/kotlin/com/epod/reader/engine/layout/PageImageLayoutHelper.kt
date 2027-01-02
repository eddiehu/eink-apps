package com.epod.reader.engine.layout

import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.CssLength
import com.epod.reader.engine.model.CssLengthUnit
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherImageStyle
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.normalizeImageTextForComparison
import com.epod.reader.engine.model.resolveImageAltDisplay

internal object PageImageLayoutHelper {
    private data class PlannedImageStrip(
        val srcTopPx: Int,
        val srcHeightPx: Int,
        val drawWidthPx: Int,
        val drawHeightPx: Int,
        val hasOverlapFromPrevious: Boolean,
        val overlapFractionFromPrevious: Float,
        val startsOnNewPage: Boolean,
    )

    private data class ResolvedPublisherImageConstraints(
        val containerBoxW: Int,
        val imgW: Float?,
        val imgMaxW: Int?,
        val imgH: Float?,
        val imgMaxH: Int?,
    )

    fun layoutImageBlock(
        doc: ParsedDocument,
        block: DocBlock.ImageBlock,
        blockIndex: Int,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        formatting: ReaderFormatting,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentBottomLimitPx: Int,
        fullPageBudgetPx: Int,
        bodyTextSizePx: Float,
        paragraphGapPx: Int,
        imageCaptionGapPx: Int,
        density: Float,
        enableContinuousTallImageStrips: Boolean,
        imageGutterResolver: ImageGutterResolver?,
        isCancelled: () -> Boolean,
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        var page = currentPage
        val opts = formatting.publisherStyles
        val pubImg = block.publisherStyle
        val nextCaptionParagraph = (doc.blocks.getOrNull(blockIndex + 1) as? DocBlock.Paragraph)
            ?.takeIf { it.isCaption }
        val followedByCaption = nextCaptionParagraph != null
        val cleanTitle = block.title?.trim()?.takeIf { it.isNotEmpty() }
        val altDisplay = resolveImageAltDisplay(block.alt, block.title)
        val altMatchesCaption = cleanTitle == null &&
            nextCaptionParagraph != null &&
            block.alt != null &&
            normalizeImageTextForComparison(nextCaptionParagraph.text.plainText) ==
            normalizeImageTextForComparison(block.alt)
        val showAltBadge = !block.isInlineGlyph && altDisplay != null && !altMatchesCaption

        val wideCappedWidth = minOf(
            contentWidthPx,
            (PageLayoutEngine.MAX_WIDE_IMAGE_WIDTH_DP * density).roundToInt().coerceAtLeast(24),
        )
        val pubConstraints = if (opts.imageSizing && !block.isInlineGlyph && pubImg != null) {
            resolvePublisherImageConstraints(
                pubImg = pubImg,
                contentWidthPx = contentWidthPx,
                wideCappedWidth = wideCappedWidth,
                fullPageBudgetPx = fullPageBudgetPx,
                bodyTextSizePx = bodyTextSizePx,
                density = density,
            )
        } else {
            null
        }
        val tallStripTargetWidthPx = if (pubConstraints != null) {
            var targetW = minOf(wideCappedWidth, pubConstraints.containerBoxW)
            pubConstraints.imgMaxW?.let { targetW = minOf(targetW, it) }
            pubConstraints.imgW?.let { targetW = minOf(targetW, it.roundToInt().coerceAtLeast(1)) }
            if (block.intrinsicWidth > 0 && block.intrinsicHeight > 0) {
                pubConstraints.imgMaxH?.let { mh ->
                    val maxWFromH = floor(mh.toDouble() * block.intrinsicWidth.toDouble() / block.intrinsicHeight.toDouble())
                        .toInt()
                        .coerceAtLeast(1)
                    targetW = minOf(targetW, maxWFromH)
                }
                pubConstraints.imgH?.let { ih ->
                    val wFromH = floor(ih.toDouble() * block.intrinsicWidth.toDouble() / block.intrinsicHeight.toDouble())
                        .toInt()
                        .coerceAtLeast(1)
                    targetW = minOf(targetW, wFromH)
                }
            }
            targetW.coerceIn(1, wideCappedWidth)
        } else {
            wideCappedWidth
        }
        val fullWidthDrawHeightPx = if (!block.isInlineGlyph &&
            block.intrinsicWidth >= PageLayoutEngine.TALL_IMAGE_MIN_INTRINSIC_WIDTH_PX &&
            block.intrinsicHeight > 0
        ) {
            (tallStripTargetWidthPx.toDouble() * block.intrinsicHeight.toDouble() / block.intrinsicWidth.toDouble())
                .roundToInt()
        } else {
            0
        }
        val tallStripThresholdPx = (fullPageBudgetPx * PageLayoutEngine.TALL_IMAGE_MIN_PAGE_MULTIPLE).roundToInt()
        val isTallStripCandidate = !block.isInlineGlyph &&
            !block.isAnimated &&
            tallStripTargetWidthPx >= 24 &&
            block.intrinsicWidth >= PageLayoutEngine.TALL_IMAGE_MIN_INTRINSIC_WIDTH_PX &&
            block.intrinsicHeight > 0 &&
            (block.intrinsicHeight.toFloat() / block.intrinsicWidth.toFloat()) >= PageLayoutEngine.TALL_IMAGE_MIN_ASPECT_RATIO &&
            fullWidthDrawHeightPx > tallStripThresholdPx

        val usesCssTopMargin = opts.paragraphSpacing && pubImg?.marginTopEm != null
        val imgTopGapPx = if (usesCssTopMargin) {
            PageLayoutTextSpecBuilder.cssVerticalMarginPx(pubImg!!.marginTopEm, bodyTextSizePx)
        } else {
            paragraphGapPx
        }
        val collapseTopGap = opts.paragraphSpacing
        val usesCssBottomMargin = opts.paragraphSpacing && !followedByCaption && pubImg?.marginBottomEm != null
        val imgBottomGapPx = when {
            followedByCaption -> imageCaptionGapPx
            usesCssBottomMargin -> PageLayoutTextSpecBuilder.cssVerticalMarginPx(pubImg!!.marginBottomEm, bodyTextSizePx)
            else -> paragraphGapPx
        }
        val imageAlign = if (opts.alignment) pubImg?.textAlign else null

        if (isTallStripCandidate) {
            return layoutTallImageBlock(
                block = block,
                blockIndex = blockIndex,
                blockGlobalStart = blockGlobalStart,
                blockGlobalEnd = blockGlobalEnd,
                wideCappedWidth = tallStripTargetWidthPx,
                fullWidthDrawHeightPx = fullWidthDrawHeightPx,
                contentLeftPx = contentLeftPx,
                contentWidthPx = contentWidthPx,
                contentBottomLimitPx = contentBottomLimitPx,
                fullPageBudgetPx = fullPageBudgetPx,
                topGapPx = imgTopGapPx,
                bottomGapPx = imgBottomGapPx,
                collapseTopGap = collapseTopGap,
                usesCssBottomMargin = usesCssBottomMargin,
                imageAlign = imageAlign,
                baseShowAltBadge = showAltBadge,
                enableContinuousTallImageStrips = enableContinuousTallImageStrips,
                imageGutterResolver = imageGutterResolver,
                isCancelled = isCancelled,
                currentPage = page,
                commitCurrentPageAndReset = commitCurrentPageAndReset,
            )
        }

        val (drawW, drawH) = if (block.isInlineGlyph) {
            val glyphPx = (bodyTextSizePx * INLINE_GLYPH_SIZE_EM).roundToInt().coerceAtLeast(16)
            computeImageDimensions(
                intrinsicW = block.intrinsicWidth.takeIf { it > 0 } ?: glyphPx,
                intrinsicH = block.intrinsicHeight.takeIf { it > 0 } ?: glyphPx,
                maxWidthPx = minOf(contentWidthPx, glyphPx * 4),
                maxHeightPx = glyphPx,
                minDimensionPx = 16,
            )
        } else {
            val maxImgHeight = (fullPageBudgetPx * 0.88f).roundToInt().coerceAtLeast(48)
            val effectiveMaxImgWidth = if (block.intrinsicWidth in 1 until PageLayoutEngine.SMALL_IMAGE_CAP_THRESHOLD_PX) {
                minOf(
                    wideCappedWidth,
                    maxOf(block.intrinsicWidth * 2, (PageLayoutEngine.MAX_SMALL_IMAGE_WIDTH_DP * density).roundToInt()),
                )
            } else {
                wideCappedWidth
            }.coerceAtLeast(24)
            if (pubConstraints != null) {
                val hasExplicitTarget = pubConstraints.imgW != null || pubConstraints.imgH != null
                val maxW = if (hasExplicitTarget) {
                    minOf(
                        wideCappedWidth,
                        pubConstraints.imgMaxW ?: wideCappedWidth,
                        pubConstraints.containerBoxW,
                    )
                } else {
                    minOf(
                        effectiveMaxImgWidth,
                        pubConstraints.imgMaxW ?: effectiveMaxImgWidth,
                        pubConstraints.containerBoxW,
                    )
                }.coerceAtLeast(1)
                val maxH = minOf(
                    maxImgHeight,
                    pubConstraints.imgMaxH ?: maxImgHeight,
                ).coerceAtLeast(1)
                if (hasExplicitTarget) {
                    computeExplicitPublisherImageDimensions(
                        intrinsicW = block.intrinsicWidth,
                        intrinsicH = block.intrinsicHeight,
                        targetW = pubConstraints.imgW,
                        targetH = pubConstraints.imgH,
                        maxW = maxW,
                        maxH = maxH,
                        density = density,
                    )
                } else {
                    val isNarrowedByPublisher = maxW < effectiveMaxImgWidth || maxH < maxImgHeight
                    val minDimPx = if (isNarrowedByPublisher) {
                        val proportionalFloor = (4f * density).roundToInt().coerceAtLeast(4)
                        minOf(proportionalFloor, maxW, maxH).coerceAtLeast(1)
                    } else {
                        24
                    }
                    computeImageDimensions(
                        intrinsicW = block.intrinsicWidth,
                        intrinsicH = block.intrinsicHeight,
                        maxWidthPx = maxW,
                        maxHeightPx = maxH,
                        minDimensionPx = minDimPx,
                    )
                }
            } else {
                computeImageDimensions(
                    intrinsicW = block.intrinsicWidth,
                    intrinsicH = block.intrinsicHeight,
                    maxWidthPx = effectiveMaxImgWidth,
                    maxHeightPx = maxImgHeight,
                )
            }
        }
        val topGap = if (page.items.isEmpty()) {
            0
        } else {
            PageLayoutTextSpecBuilder.collapseCssTopGap(
                topGapPx = imgTopGapPx,
                usesCssVerticalMargins = collapseTopGap,
                lastCssBottomGapPx = page.lastCssBottomGapPx,
            )
        }
        if (page.items.isNotEmpty() &&
            page.cursorY + topGap + drawH > contentBottomLimitPx
        ) {
            page = commitCurrentPageAndReset()
        }
        val y = page.cursorY + if (page.items.isEmpty()) {
            0
        } else {
            PageLayoutTextSpecBuilder.collapseCssTopGap(
                topGapPx = imgTopGapPx,
                usesCssVerticalMargins = collapseTopGap,
                lastCssBottomGapPx = page.lastCssBottomGapPx,
            )
        }
        val x = resolveImageHorizontalX(contentLeftPx, contentWidthPx, drawW, imageAlign)
        page.addSlice(
            slice = PageSlice.ImageSlice(
                blockIndex = blockIndex,
                xPx = x,
                yPx = y,
                widthPx = drawW,
                heightPx = drawH,
                src = block.src,
                localPath = block.localPath,
                alt = block.alt,
                isAnimated = block.isAnimated,
                linkUrl = block.linkUrl,
                title = block.title,
                showAltBadge = showAltBadge,
                intrinsicWidthPx = block.intrinsicWidth,
                intrinsicHeightPx = block.intrinsicHeight,
                unavailableReason = block.unavailableReason,
            ),
            charStart = blockGlobalStart,
            charEnd = blockGlobalEnd,
            nextCursorY = y + drawH + imgBottomGapPx,
        )
        page.lastCssBottomGapPx = if (usesCssBottomMargin) imgBottomGapPx else 0
        return page
    }

    private fun layoutTallImageBlock(
        block: DocBlock.ImageBlock,
        blockIndex: Int,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        wideCappedWidth: Int,
        fullWidthDrawHeightPx: Int,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentBottomLimitPx: Int,
        fullPageBudgetPx: Int,
        topGapPx: Int,
        bottomGapPx: Int,
        collapseTopGap: Boolean,
        usesCssBottomMargin: Boolean,
        imageAlign: BlockTextAlign?,
        baseShowAltBadge: Boolean,
        enableContinuousTallImageStrips: Boolean,
        imageGutterResolver: ImageGutterResolver?,
        isCancelled: () -> Boolean,
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        var page = currentPage
        val topGapIfSharing = if (page.items.isEmpty()) {
            0
        } else {
            PageLayoutTextSpecBuilder.collapseCssTopGap(
                topGapPx = topGapPx,
                usesCssVerticalMargins = collapseTopGap,
                lastCssBottomGapPx = page.lastCssBottomGapPx,
            )
        }
        val remainingOnCurrentPage = contentBottomLimitPx - (page.cursorY + topGapIfSharing)
        val minFirstStripSpace = (fullPageBudgetPx * PageLayoutEngine.TALL_IMAGE_START_REMAINING_FRACTION)
            .roundToInt()
            .coerceAtLeast(48)
        if (page.items.isNotEmpty() && remainingOnCurrentPage < minFirstStripSpace) {
            page = commitCurrentPageAndReset()
        }

        val normalStripMaxH = if (enableContinuousTallImageStrips) {
            minOf(fullPageBudgetPx, PageLayoutEngine.MAX_CONTINUOUS_STRIP_DRAW_HEIGHT_PX).coerceAtLeast(1)
        } else {
            fullPageBudgetPx.coerceAtLeast(1)
        }

        val advanceFactor = if (enableContinuousTallImageStrips) 1.0 else (1.0 - PageLayoutEngine.TALL_IMAGE_OVERLAP_FRACTION)
        val maxTotalDrawHAtCap = (PageLayoutEngine.MAX_TALL_IMAGE_STRIPS.toDouble() * normalStripMaxH.toDouble() * advanceFactor)
            .coerceAtLeast(normalStripMaxH.toDouble())
        val minStripW = minOf(24, wideCappedWidth).coerceAtLeast(1)
        val stripDrawW = if (fullWidthDrawHeightPx.toDouble() > maxTotalDrawHAtCap) {
            (wideCappedWidth.toDouble() * (maxTotalDrawHAtCap / fullWidthDrawHeightPx.toDouble()))
                .roundToInt()
                .coerceIn(minStripW, wideCappedWidth)
        } else {
            wideCappedWidth
        }

        val intrinsicW = block.intrinsicWidth
        val intrinsicH = block.intrinsicHeight
        val pixelsPerSrcPx = stripDrawW.toDouble() / intrinsicW.toDouble()
        val firstStripTopGap = if (page.items.isEmpty()) {
            0
        } else {
            PageLayoutTextSpecBuilder.collapseCssTopGap(
                topGapPx = topGapPx,
                usesCssVerticalMargins = collapseTopGap,
                lastCssBottomGapPx = page.lastCssBottomGapPx,
            )
        }
        val firstStripAvailH = (contentBottomLimitPx - (page.cursorY + firstStripTopGap)).coerceAtLeast(1)

        val planned = ArrayList<PlannedImageStrip>()
        var srcStart = 0
        var prevSrcEnd = 0
        var prevOverlapped = false
        var isFirstStrip = true

        fun computeOverlapFraction(curSrcStart: Int, curSrcHeight: Int): Float =
            if (prevOverlapped && curSrcHeight > 0 && prevSrcEnd > curSrcStart) {
                ((prevSrcEnd - curSrcStart).toFloat() / curSrcHeight.toFloat()).coerceIn(0f, 0.9f)
            } else {
                0f
            }

        while (srcStart < intrinsicH && planned.size < PageLayoutEngine.MAX_TALL_IMAGE_STRIPS) {
            if (isCancelled()) {
                throw CancellationException("Pagination cancelled")
            }
            val rawAvailH = if (isFirstStrip) minOf(firstStripAvailH, normalStripMaxH) else normalStripMaxH
            val remainingSrcH = intrinsicH - srcStart
            val remainingDrawH = (remainingSrcH * pixelsPerSrcPx).roundToInt().coerceAtLeast(1)

            if (remainingDrawH <= rawAvailH) {
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = remainingSrcH,
                        drawWidthPx = stripDrawW,
                        drawHeightPx = remainingDrawH.coerceAtMost(rawAvailH),
                        hasOverlapFromPrevious = prevOverlapped,
                        overlapFractionFromPrevious = computeOverlapFraction(srcStart, remainingSrcH),
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                break
            }
            if (planned.size == PageLayoutEngine.MAX_TALL_IMAGE_STRIPS - 1) {
                val (fitW, fitH) = computeImageDimensions(
                    intrinsicW = intrinsicW,
                    intrinsicH = remainingSrcH,
                    maxWidthPx = stripDrawW,
                    maxHeightPx = rawAvailH,
                    minDimensionPx = 1,
                )
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = remainingSrcH,
                        drawWidthPx = fitW,
                        drawHeightPx = fitH,
                        hasOverlapFromPrevious = prevOverlapped,
                        overlapFractionFromPrevious = computeOverlapFraction(srcStart, remainingSrcH),
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                break
            }

            val idealSrcSpan = floor(rawAvailH.toDouble() / pixelsPerSrcPx).toInt().coerceAtLeast(1)
            val idealSrcEnd = (srcStart + idealSrcSpan).coerceAtMost(intrinsicH)
            if (idealSrcEnd >= intrinsicH) {
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = remainingSrcH,
                        drawWidthPx = stripDrawW,
                        drawHeightPx = minOf(rawAvailH, remainingDrawH),
                        hasOverlapFromPrevious = prevOverlapped,
                        overlapFractionFromPrevious = computeOverlapFraction(srcStart, remainingSrcH),
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                break
            }

            if (enableContinuousTallImageStrips) {
                val stripSrcH = idealSrcEnd - srcStart
                val stripDrawH = (stripSrcH * pixelsPerSrcPx).roundToInt().coerceIn(1, rawAvailH)
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = stripSrcH,
                        drawWidthPx = stripDrawW,
                        drawHeightPx = stripDrawH,
                        hasOverlapFromPrevious = false,
                        overlapFractionFromPrevious = 0f,
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                prevSrcEnd = idealSrcEnd
                srcStart = idealSrcEnd
                prevOverlapped = false
            } else {
                val minSearchY = (srcStart + (idealSrcSpan * PageLayoutEngine.TALL_IMAGE_GUTTER_SEARCH_START_FRACTION).roundToInt())
                    .coerceIn(srcStart + 1, idealSrcEnd)
                val localPath = block.localPath
                val gutterY = if (imageGutterResolver != null &&
                    !localPath.isNullOrBlank() &&
                    minSearchY < idealSrcEnd
                ) {
                    runCatching {
                        imageGutterResolver.findHorizontalGutterY(
                            localPath = localPath,
                            intrinsicWidthPx = intrinsicW,
                            intrinsicHeightPx = intrinsicH,
                            minSrcY = minSearchY,
                            maxSrcY = idealSrcEnd,
                            preferredSrcY = idealSrcEnd,
                        )
                    }.getOrNull()?.takeIf { it in (srcStart + 1) until intrinsicH && it <= idealSrcEnd }
                } else {
                    null
                }
                if (gutterY != null) {
                    val stripSrcH = gutterY - srcStart
                    val stripDrawH = (stripSrcH * pixelsPerSrcPx).roundToInt().coerceIn(1, rawAvailH)
                    planned.add(
                        PlannedImageStrip(
                            srcTopPx = srcStart,
                            srcHeightPx = stripSrcH,
                            drawWidthPx = stripDrawW,
                            drawHeightPx = stripDrawH,
                            hasOverlapFromPrevious = prevOverlapped,
                            overlapFractionFromPrevious = computeOverlapFraction(srcStart, stripSrcH),
                            startsOnNewPage = !isFirstStrip,
                        ),
                    )
                    prevSrcEnd = gutterY
                    srcStart = gutterY
                    prevOverlapped = false
                } else {
                    val stripSrcH = idealSrcEnd - srcStart
                    val stripDrawH = (stripSrcH * pixelsPerSrcPx).roundToInt().coerceIn(1, rawAvailH)
                    planned.add(
                        PlannedImageStrip(
                            srcTopPx = srcStart,
                            srcHeightPx = stripSrcH,
                            drawWidthPx = stripDrawW,
                            drawHeightPx = stripDrawH,
                            hasOverlapFromPrevious = prevOverlapped,
                            overlapFractionFromPrevious = computeOverlapFraction(srcStart, stripSrcH),
                            startsOnNewPage = !isFirstStrip,
                        ),
                    )
                    prevSrcEnd = idealSrcEnd
                    val overlapSrcPx = (idealSrcSpan * PageLayoutEngine.TALL_IMAGE_OVERLAP_FRACTION).roundToInt().coerceAtLeast(1)
                    srcStart = (idealSrcEnd - overlapSrcPx).coerceAtLeast(srcStart + 1)
                    prevOverlapped = true
                }
            }
            isFirstStrip = false
        }

        val totalStrips = planned.size
        val blockCharLen = (blockGlobalEnd - blockGlobalStart).coerceAtLeast(0)
        var runningCharStart = blockGlobalStart
        for ((stripIdx, strip) in planned.withIndex()) {
            if (strip.startsOnNewPage) {
                page = commitCurrentPageAndReset()
            }
            val y = if (stripIdx == 0) {
                page.cursorY + firstStripTopGap
            } else {
                page.cursorY
            }
            val x = resolveImageHorizontalX(contentLeftPx, contentWidthPx, strip.drawWidthPx, imageAlign)
            val isLastStrip = stripIdx == planned.lastIndex
            val nextCursorY = if (isLastStrip) {
                y + strip.drawHeightPx + bottomGapPx
            } else {
                y + strip.drawHeightPx
            }
            val stripCharStart = runningCharStart
            val stripCharEnd = if (isLastStrip) {
                blockGlobalEnd
            } else {
                val stripSrcEnd = (strip.srcTopPx + strip.srcHeightPx).coerceIn(0, intrinsicH)
                val proportionalEnd = blockGlobalStart +
                    ((stripSrcEnd.toDouble() / intrinsicH.toDouble()) * blockCharLen.toDouble()).roundToInt()
                if (blockCharLen >= totalStrips) {
                    val minEnd = stripCharStart + 1
                    val maxEnd = (blockGlobalEnd - (totalStrips - 1 - stripIdx)).coerceAtLeast(minEnd)
                    proportionalEnd.coerceIn(minEnd, maxEnd)
                } else {
                    proportionalEnd.coerceIn(stripCharStart, blockGlobalEnd)
                }
            }
            runningCharStart = stripCharEnd
            page.addSlice(
                slice = PageSlice.ImageSlice(
                    blockIndex = blockIndex,
                    xPx = x,
                    yPx = y,
                    widthPx = strip.drawWidthPx,
                    heightPx = strip.drawHeightPx,
                    src = block.src,
                    localPath = block.localPath,
                    alt = block.alt,
                    isAnimated = block.isAnimated,
                    linkUrl = block.linkUrl,
                    title = block.title,
                    showAltBadge = baseShowAltBadge && stripIdx == 0,
                    srcLeftPx = 0,
                    srcTopPx = strip.srcTopPx,
                    srcWidthPx = intrinsicW,
                    srcHeightPx = strip.srcHeightPx,
                    stripIndex = stripIdx,
                    stripCount = totalStrips,
                    hasOverlapFromPrevious = strip.hasOverlapFromPrevious,
                    overlapFractionFromPrevious = strip.overlapFractionFromPrevious,
                    isTallImageStrip = totalStrips > 1,
                    intrinsicWidthPx = intrinsicW,
                    intrinsicHeightPx = intrinsicH,
                    unavailableReason = block.unavailableReason,
                ),
                charStart = stripCharStart,
                charEnd = stripCharEnd,
                nextCursorY = nextCursorY,
            )
            page.lastCssBottomGapPx = if (isLastStrip && usesCssBottomMargin) bottomGapPx else 0
        }
        return page
    }

    private fun resolveCssLengthPx(
        length: CssLength,
        percentBasePx: Int,
        bodyTextSizePx: Float,
        density: Float,
    ): Float = when (length.unit) {
        CssLengthUnit.EM -> length.value * bodyTextSizePx
        CssLengthUnit.PERCENT -> length.value * percentBasePx.toFloat()
        CssLengthUnit.PX -> length.value * density
    }.coerceAtLeast(1f)

    private fun resolvePublisherImageConstraints(
        pubImg: PublisherImageStyle,
        contentWidthPx: Int,
        wideCappedWidth: Int,
        fullPageBudgetPx: Int,
        bodyTextSizePx: Float,
        density: Float,
    ): ResolvedPublisherImageConstraints {
        var containerBoxW = contentWidthPx
        pubImg.containerWidth?.let { cw ->
            val resolved = resolveCssLengthPx(cw, contentWidthPx, bodyTextSizePx, density).roundToInt()
            containerBoxW = minOf(containerBoxW, resolved)
        }
        for (cmw in pubImg.containerMaxWidths) {
            val resolved = resolveCssLengthPx(cmw, contentWidthPx, bodyTextSizePx, density).roundToInt()
            containerBoxW = minOf(containerBoxW, resolved)
        }
        containerBoxW = containerBoxW.coerceIn(1, wideCappedWidth)

        val imgW = pubImg.width?.let { resolveCssLengthPx(it, containerBoxW, bodyTextSizePx, density) }
        val imgMaxW = pubImg.maxWidth?.let {
            resolveCssLengthPx(it, containerBoxW, bodyTextSizePx, density).roundToInt().coerceAtLeast(1)
        }
        val imgH = pubImg.height?.let { resolveCssLengthPx(it, fullPageBudgetPx, bodyTextSizePx, density) }
        val imgMaxH = pubImg.maxHeight?.let {
            resolveCssLengthPx(it, fullPageBudgetPx, bodyTextSizePx, density).roundToInt().coerceAtLeast(1)
        }
        return ResolvedPublisherImageConstraints(
            containerBoxW = containerBoxW,
            imgW = imgW,
            imgMaxW = imgMaxW,
            imgH = imgH,
            imgMaxH = imgMaxH,
        )
    }

    private fun computeExplicitPublisherImageDimensions(
        intrinsicW: Int,
        intrinsicH: Int,
        targetW: Float?,
        targetH: Float?,
        maxW: Int,
        maxH: Int,
        density: Float,
    ): Pair<Int, Int> {
        val safeMaxW = maxW.coerceAtLeast(1)
        val safeMaxH = maxH.coerceAtLeast(1)
        val baseW = (if (intrinsicW > 0) intrinsicW else safeMaxW).toFloat().coerceAtLeast(1f)
        val baseH = (if (intrinsicH > 0) intrinsicH else ((safeMaxW * 3) / 4).coerceAtLeast(1)).toFloat().coerceAtLeast(1f)

        var scale = when {
            targetW != null && targetH != null -> minOf(targetW / baseW, targetH / baseH)
            targetW != null -> targetW / baseW
            targetH != null -> targetH / baseH
            else -> minOf(safeMaxW / baseW, safeMaxH / baseH)
        }
        val maxScale = minOf(safeMaxW / baseW, safeMaxH / baseH)
        if (scale > maxScale) {
            scale = maxScale
        }
        val minAxisPx = (4f * density).roundToInt().coerceAtLeast(4).toFloat()
        val maxBaseAxis = maxOf(baseW, baseH)
        if (maxBaseAxis * scale < minAxisPx) {
            val minScale = minAxisPx / maxBaseAxis
            scale = minOf(maxOf(scale, minScale), maxScale)
        }
        val w = (baseW * scale).roundToInt().coerceIn(1, safeMaxW)
        val h = (baseH * scale).roundToInt().coerceIn(1, safeMaxH)
        return w to h
    }

    private fun resolveImageHorizontalX(
        contentLeftPx: Int,
        contentWidthPx: Int,
        drawWidthPx: Int,
        textAlign: BlockTextAlign?,
    ): Int {
        if (drawWidthPx >= contentWidthPx) return contentLeftPx
        return when (textAlign) {
            BlockTextAlign.LEFT -> contentLeftPx
            BlockTextAlign.RIGHT -> contentLeftPx + contentWidthPx - drawWidthPx
            BlockTextAlign.CENTER, BlockTextAlign.JUSTIFY, null ->
                contentLeftPx + (contentWidthPx - drawWidthPx) / 2
        }
    }

    private fun computeImageDimensions(
        intrinsicW: Int,
        intrinsicH: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
        minDimensionPx: Int = 24,
    ): Pair<Int, Int> {
        val safeMaxW = maxWidthPx.coerceAtLeast(1)
        val safeMaxH = maxHeightPx.coerceAtLeast(1)
        val minW = minOf(minDimensionPx, safeMaxW).coerceAtLeast(1)
        val minH = minOf(minDimensionPx, safeMaxH).coerceAtLeast(1)
        val baseW = if (intrinsicW > 0) intrinsicW else safeMaxW
        val baseH = if (intrinsicH > 0) intrinsicH else ((safeMaxW * 3) / 4).coerceAtLeast(1)
        val scaleW = safeMaxW.toFloat() / baseW.toFloat()
        val scaleH = safeMaxH.toFloat() / baseH.toFloat()
        val isTinyIcon = intrinsicW in 1..63 && intrinsicH in 1..63
        val scale = if (isTinyIcon) {
            minOf(scaleW, scaleH, 2.0f)
        } else {
            minOf(scaleW, scaleH)
        }
        val w = (baseW * scale).roundToInt().coerceIn(minW, safeMaxW)
        val h = (baseH * scale).roundToInt().coerceIn(minH, safeMaxH)
        return w to h
    }
}
