package com.epod.reader.engine.layout

import com.epod.reader.engine.layout.PageFooterAndSpreadBalancer.filterLinksForRange
import kotlin.math.roundToInt
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.EmbedCardMetrics
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFormatting

internal object PageEmbedLayoutHelper {
    fun layoutEmbedBlock(
        block: DocBlock.EmbedBlock,
        blockIndex: Int,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        formatting: ReaderFormatting,
        passMeasurer: ParagraphMeasurer,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentBottomLimitPx: Int,
        fullPageBudgetPx: Int,
        bodyTextSizePx: Float,
        paragraphGapPx: Int,
        density: Float,
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        var page = currentPage
        val metrics = EmbedCardMetrics.from(bodyTextSizePx, density)
        val maxCardHeight = (fullPageBudgetPx * 0.88f).roundToInt().coerceAtLeast(48)
        val cardWidthPx = minOf(
            contentWidthPx,
            (PageLayoutEngine.MAX_WIDE_EMBED_WIDTH_DP * density).roundToInt().coerceAtLeast(64),
        )
        val cardLeftPx = contentLeftPx + (contentWidthPx - cardWidthPx) / 2
        val quoteBody = block.quoteBody?.takeUnless { it.isBlank() }
        val hasThumb = block.thumbnailLocalPath != null ||
            (block.kind == EmbedKind.YOUTUBE && block.thumbnailSrc != null)

        val slice: PageSlice.EmbedSlice
        val cardH: Int
        if (quoteBody != null) {
            val innerWidthPx = (cardWidthPx - 2 * metrics.paddingPx).coerceAtLeast(24)
            val measured = passMeasurer.measure(
                MeasureRequest(
                    text = quoteBody,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = (bodyTextSizePx * 0.94f).coerceAtLeast(10f),
                        lineHeightMultiplier = formatting.lineHeightMultiplier.coerceIn(1.2f, 1.45f),
                        bold = false,
                        italic = false,
                        justify = false,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        fontWidthPercent = formatting.fontWidthPercent,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    maxWidthPx = innerWidthPx,
                ),
            )
            val lineCount = measured.lineCount.coerceAtLeast(1)
            val line0Top = measured.getLineTop(0)
            val socialBaseH = metrics.socialTextAreaHeightPx(0)
            val maxBodyPx = (maxCardHeight - socialBaseH - metrics.bodyGapPx).coerceAtLeast(0)
            var bodyLastLine = -1
            for (line in (lineCount - 1) downTo 0) {
                if (measured.getLineBottom(line) - line0Top <= maxBodyPx) {
                    bodyLastLine = line
                    break
                }
            }
            val bodyHeightPx = if (bodyLastLine >= 0) {
                (measured.getLineBottom(bodyLastLine) - line0Top).coerceAtLeast(1)
            } else {
                0
            }
            val textAreaH = metrics.socialTextAreaHeightPx(bodyHeightPx).coerceAtMost(maxCardHeight)
            var thumbH = if (hasThumb) {
                minOf(
                    cardWidthPx * 9 / 16,
                    (fullPageBudgetPx * 0.35f).toInt(),
                    (maxCardHeight - textAreaH).coerceAtLeast(0),
                ).coerceAtLeast(0)
            } else {
                0
            }
            if (thumbH < (36f * density).roundToInt()) {
                thumbH = 0
            }
            val visibleCharEnd = when {
                bodyLastLine < 0 -> 0
                bodyLastLine >= lineCount - 1 -> quoteBody.plainText.length
                else -> measured.getLineCharEnd(bodyLastLine).coerceIn(0, quoteBody.plainText.length)
            }
            val bodyPlainText = if (bodyLastLine >= 0 && visibleCharEnd > 0) {
                quoteBody.plainText.substring(0, visibleCharEnd)
            } else {
                null
            }
            val bodyLinks = if (bodyLastLine >= 0 && visibleCharEnd > 0) {
                filterLinksForRange(quoteBody.links, 0, visibleCharEnd)
            } else {
                emptyList()
            }
            cardH = (thumbH + textAreaH).coerceAtLeast(1)
            val topGap = if (page.items.isEmpty()) 0 else paragraphGapPx
            if (page.items.isNotEmpty() &&
                page.cursorY + topGap + cardH > contentBottomLimitPx
            ) {
                page = commitCurrentPageAndReset()
            }
            val y = page.cursorY + (if (page.items.isEmpty()) 0 else paragraphGapPx)
            slice = PageSlice.EmbedSlice(
                blockIndex = blockIndex,
                xPx = cardLeftPx,
                yPx = y,
                widthPx = cardWidthPx,
                heightPx = cardH,
                kind = block.kind,
                url = block.url,
                title = block.title,
                providerLabel = block.providerLabel,
                displayUrl = block.displayUrl,
                thumbnailLocalPath = if (thumbH > 0) block.thumbnailLocalPath else null,
                thumbnailHeightPx = thumbH,
                titleMaxLines = 0,
                paddingPx = metrics.paddingPx,
                authorLabel = block.authorLabel,
                footerMeta = block.footerMeta,
                measuredBody = if (bodyLastLine >= 0) measured else null,
                bodyFirstLine = 0,
                bodyLastLine = bodyLastLine,
                bodyTopOffsetPx = thumbH + metrics.paddingPx + metrics.smallLinePx + metrics.bodyGapPx,
                bodyHeightPx = bodyHeightPx,
                bodyPlainText = bodyPlainText,
                bodyLinks = bodyLinks,
            )
            page.addSlice(
                slice = slice,
                charStart = blockGlobalStart,
                charEnd = blockGlobalEnd,
                nextCursorY = y + cardH + paragraphGapPx,
            )
            page.lastCssBottomGapPx = 0
        } else {
            var thumbH = if (hasThumb) {
                minOf(cardWidthPx * 9 / 16, (fullPageBudgetPx * 0.45f).toInt()).coerceAtLeast(0)
            } else {
                0
            }
            var titleLines = estimateEmbedTitleLines(
                title = block.title,
                innerWidthPx = cardWidthPx - 2 * metrics.paddingPx,
                titleTextSizePx = metrics.titleTextSizePx,
            )
            while (titleLines > 0 && metrics.textAreaHeightPx(titleLines) > maxCardHeight) {
                titleLines--
            }
            val usesSocialGap = titleLines == 0 && (block.authorLabel != null || block.footerMeta != null)
            val textAreaH = if (usesSocialGap) {
                metrics.socialTextAreaHeightPx(0).coerceAtMost(maxCardHeight)
            } else {
                metrics.textAreaHeightPx(titleLines).coerceAtMost(maxCardHeight)
            }
            if (thumbH + textAreaH > maxCardHeight) {
                thumbH = (maxCardHeight - textAreaH).coerceAtLeast(0)
            }
            cardH = (thumbH + textAreaH).coerceAtLeast(1)
            val topGap = if (page.items.isEmpty()) 0 else paragraphGapPx
            if (page.items.isNotEmpty() &&
                page.cursorY + topGap + cardH > contentBottomLimitPx
            ) {
                page = commitCurrentPageAndReset()
            }
            val y = page.cursorY + (if (page.items.isEmpty()) 0 else paragraphGapPx)
            slice = PageSlice.EmbedSlice(
                blockIndex = blockIndex,
                xPx = cardLeftPx,
                yPx = y,
                widthPx = cardWidthPx,
                heightPx = cardH,
                kind = block.kind,
                url = block.url,
                title = block.title,
                providerLabel = block.providerLabel,
                displayUrl = block.displayUrl,
                thumbnailLocalPath = if (thumbH > 0) block.thumbnailLocalPath else null,
                thumbnailHeightPx = thumbH,
                titleMaxLines = titleLines,
                paddingPx = metrics.paddingPx,
                authorLabel = block.authorLabel,
                footerMeta = block.footerMeta,
            )
            page.addSlice(
                slice = slice,
                charStart = blockGlobalStart,
                charEnd = blockGlobalEnd,
                nextCursorY = y + cardH + paragraphGapPx,
            )
            page.lastCssBottomGapPx = 0
        }
        return page
    }

    private fun estimateEmbedTitleLines(title: String?, innerWidthPx: Int, titleTextSizePx: Float): Int {
        if (title.isNullOrBlank()) return 0
        val avgCharPx = (titleTextSizePx * 0.5f).coerceAtLeast(1f)
        val charsPerLine = (innerWidthPx.coerceAtLeast(1) / avgCharPx).toInt().coerceAtLeast(1)
        return if (title.length <= charsPerLine) 1 else 2
    }
}
