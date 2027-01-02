package com.epod.reader.engine.table

import kotlin.math.roundToInt
import com.epod.reader.engine.layout.PageBuilder
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableRenderMode
import com.epod.reader.engine.model.resolveTextBlockStyle

internal object TableInlineLayoutEngine {
    fun layoutTable(
        blockIndex: Int,
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        measurer: ParagraphMeasurer,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentTopPx: Int,
        contentBottomLimitPx: Int,
        enableWideTableHorizontalScroll: Boolean,
        formatting: ReaderFormatting,
        bodyTextSizePx: Float,
        paragraphGapPx: Int,
        density: Float,
        scaledDensity: Float,
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        if (table.rows.isEmpty() || table.columnCount <= 0) return currentPage

        val fullPageBudgetPx = (contentBottomLimitPx - contentTopPx).coerceAtLeast(64)
        val tableTextSizePx = maxOf(bodyTextSizePx * 0.85f, 10.5f * scaledDensity)
        val captionTextSizePx = maxOf(bodyTextSizePx * 0.85f, 10.5f * scaledDensity)
        val cellPadHPx = (6f * density).roundToInt().coerceAtLeast(3)
        val cellPadVPx = (5f * density).roundToInt().coerceAtLeast(2)
        val ruleWidthPx = (1f * density).roundToInt().coerceAtLeast(1)
        val headerDividerHeightPx = 2 * ruleWidthPx
        val minColWidthPx = (48f * density).roundToInt().coerceAtLeast(32)
        val maxWideColWidthPx = (210f * density).roundToInt().coerceAtLeast(120)
        val outerTopGapPx = (paragraphGapPx * 0.6f).roundToInt().coerceAtLeast((8f * density).roundToInt())
        val outerBottomGapPx = outerTopGapPx
        val captionGapPx = (6f * density).roundToInt().coerceAtLeast(3)

        val baseCellStyle = resolveTextBlockStyle(
            formatting = formatting,
            textSizePx = tableTextSizePx,
            lineHeightMultiplier = 1.28f,
            bold = false,
            italic = false,
            tabularFigures = true,
        )
        val baseHeaderStyle = baseCellStyle.copy(bold = true)

        val sizing = TableSizingHelpers.computeColumnSizing(
            table = table,
            measurer = measurer,
            availableWidthPx = contentWidthPx,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            baseCellStyle = baseCellStyle,
            baseHeaderStyle = baseHeaderStyle,
            cellPadHPx = cellPadHPx,
            ruleWidthPx = ruleWidthPx,
            minColWidthPx = minColWidthPx,
            maxWideColWidthPx = maxWideColWidthPx,
            density = density,
        )

        val captionRich = table.caption?.takeUnless { it.isBlank() }
        val captionMeasured = captionRich?.let { cap ->
            val capStyle = resolveTextBlockStyle(
                formatting = formatting,
                textSizePx = captionTextSizePx,
                lineHeightMultiplier = 1.25f,
                italic = true,
                alignment = BlockAlignment.CENTER,
            )
            measurer.measure(MeasureRequest(cap, capStyle, contentWidthPx.coerceAtLeast(32)))
        }
        val captionHeightPx = captionMeasured?.let {
            (it.getLineBottom(it.lineCount - 1) - it.getLineTop(0) + it.lastLineTrailingExtraPx).coerceAtLeast(1)
        } ?: 0

        val truncationText = if (table.truncatedByCap) {
            "Showing first ${table.rows.size} rows · Table truncated"
        } else {
            null
        }
        val truncationMeasured = truncationText?.let { notice ->
            val noticeStyle = resolveTextBlockStyle(
                formatting = formatting,
                textSizePx = maxOf(bodyTextSizePx * 0.78f, 10f * scaledDensity),
                lineHeightMultiplier = 1.25f,
                italic = true,
                tabularFigures = true,
            )
            measurer.measure(MeasureRequest(RichText.plain(notice), noticeStyle, contentWidthPx.coerceAtLeast(32)))
        }
        val truncationNoticeHeightPx = truncationMeasured?.let {
            (it.getLineBottom(it.lineCount - 1) - it.getLineTop(0) + it.lastLineTrailingExtraPx).coerceAtLeast(1)
        } ?: 0
        val truncationNoticeGapPx = if (truncationMeasured != null) (6f * density).roundToInt().coerceAtLeast(3) else 0

        if (sizing.renderMode == TableRenderMode.STACKED_CARDS) {
            return TableStackedCardLayoutEngine.layoutStackedCards(
                blockIndex = blockIndex,
                table = table,
                blockGlobalStart = blockGlobalStart,
                blockGlobalEnd = blockGlobalEnd,
                measurer = measurer,
                contentLeftPx = contentLeftPx,
                contentWidthPx = contentWidthPx,
                contentBottomLimitPx = contentBottomLimitPx,
                baseCellStyle = baseCellStyle,
                baseHeaderStyle = baseHeaderStyle,
                cellPadHPx = cellPadHPx,
                cellPadVPx = cellPadVPx,
                ruleWidthPx = ruleWidthPx,
                outerTopGapPx = outerTopGapPx,
                outerBottomGapPx = outerBottomGapPx,
                captionRich = captionRich,
                captionMeasured = captionMeasured,
                captionHeightPx = captionHeightPx,
                captionGapPx = captionGapPx,
                truncationText = truncationText,
                truncationMeasured = truncationMeasured,
                truncationNoticeHeightPx = truncationNoticeHeightPx,
                truncationNoticeGapPx = truncationNoticeGapPx,
                density = density,
                scaledDensity = scaledDensity,
                currentPage = currentPage,
                commitCurrentPageAndReset = commitCurrentPageAndReset,
            )
        }

        return TableGridLayoutEngine.layoutGrid(
            blockIndex = blockIndex,
            table = table,
            blockGlobalStart = blockGlobalStart,
            blockGlobalEnd = blockGlobalEnd,
            measurer = measurer,
            sizing = sizing,
            contentLeftPx = contentLeftPx,
            contentWidthPx = contentWidthPx,
            contentTopPx = contentTopPx,
            contentBottomLimitPx = contentBottomLimitPx,
            fullPageBudgetPx = fullPageBudgetPx,
            baseCellStyle = baseCellStyle,
            baseHeaderStyle = baseHeaderStyle,
            cellPadVPx = cellPadVPx,
            ruleWidthPx = ruleWidthPx,
            headerDividerHeightPx = headerDividerHeightPx,
            outerTopGapPx = outerTopGapPx,
            outerBottomGapPx = outerBottomGapPx,
            captionRich = captionRich,
            captionMeasured = captionMeasured,
            captionHeightPx = captionHeightPx,
            captionGapPx = captionGapPx,
            truncationText = truncationText,
            truncationMeasured = truncationMeasured,
            truncationNoticeHeightPx = truncationNoticeHeightPx,
            truncationNoticeGapPx = truncationNoticeGapPx,
            density = density,
            currentPage = currentPage,
            commitCurrentPageAndReset = commitCurrentPageAndReset,
        )
    }

    internal fun appendStandaloneTruncationNoticeSlice(
        blockIndex: Int,
        contentLeftPx: Int,
        sliceWidthPx: Int,
        virtualWidthPx: Int,
        colCount: Int,
        colWidths: List<Int>,
        colOffsets: List<Int>,
        ruleWidthPx: Int,
        headerDividerHeightPx: Int,
        renderMode: TableRenderMode,
        isWideTable: Boolean,
        truncationText: String,
        truncationMeasured: MeasuredParagraph,
        truncationNoticeHeightPx: Int,
        outerBottomGapPx: Int,
        charOffset: Int,
        page: PageBuilder,
    ): PageBuilder {
        val y = page.cursorY
        page.addSlice(
            slice = PageSlice.TableSlice(
                blockIndex = blockIndex,
                xPx = contentLeftPx,
                yPx = y,
                widthPx = sliceWidthPx,
                heightPx = truncationNoticeHeightPx,
                renderMode = renderMode,
                virtualWidthPx = virtualWidthPx,
                columnCount = colCount,
                columnWidthsPx = colWidths,
                columnOffsetsPx = colOffsets,
                ruleWidthPx = ruleWidthPx,
                headerDividerHeightPx = headerDividerHeightPx,
                isWideTable = isWideTable,
                isContinuation = true,
                repeatedHeaderRowCount = 0,
                repeatedHeaderHeightPx = 0,
                rows = emptyList(),
                truncationNoticeText = truncationText,
                truncationNoticeMeasured = truncationMeasured,
                truncationNoticeOffsetYPx = 0,
                truncationNoticeHeightPx = truncationNoticeHeightPx,
            ),
            charStart = charOffset,
            charEnd = charOffset,
            nextCursorY = y + truncationNoticeHeightPx + outerBottomGapPx,
        )
        page.lastCssBottomGapPx = 0
        return page
    }
}
