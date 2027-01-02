package com.epod.reader.engine.table

import kotlin.math.ceil
import kotlin.math.roundToInt
import com.epod.reader.engine.layout.PageBuilder
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RelativeRectPx
import com.epod.reader.engine.model.RenderedTableRow
import com.epod.reader.engine.model.TableColumnAlign

internal data class TableViewerPageSlice(
    val visibleColumns: List<Int>,
    val columnWidthsPx: List<Int>,
    val columnOffsetsPx: List<Int>,
    val virtualWidthPx: Int,
    val ruleWidthPx: Int,
    val headerDividerHeightPx: Int,
    val repeatedHeaderRowCount: Int,
    val rows: List<RenderedTableRow>,
    val totalHeightPx: Int,
    val firstDataRowIndex: Int,
    val lastDataRowIndex: Int,
)

internal data class TableCellScanMetrics(
    val intrinsicWidthPx: Int,
    val maxTokenWidthPx: Int,
)

internal data class TableViewerPagedLayout(
    val columnWidthsPx: List<Int>,
    val colPages: List<List<Int>>,
    val canPinFirstColumn: Boolean,
    val effectivePinFirstColumn: Boolean,
    val headerRowCount: Int,
    val repeatedHeaderRowCount: Int,
    val ruleWidthPx: Int,
    val headerDividerHeightPx: Int,
    val minNoBreakColumnWidthsPx: List<Int> = emptyList(),
    val cellScanMetrics: Map<Long, TableCellScanMetrics> = emptyMap(),
)

internal data class TableViewerGridModel(
    val columnWidthsPx: List<Int>,
    val columnOffsetsPx: List<Int>,
    val virtualWidthPx: Int,
    val ruleWidthPx: Int,
    val headerDividerHeightPx: Int,
    val headerRows: List<RenderedTableRow>,
    val headerHeightPx: Int,
    val bodyRows: List<RenderedTableRow>,
    val bodyHeightPx: Int,
    val canPinFirstColumn: Boolean,
    val truncationNoticeText: String?,
)


internal object TableLayoutEngine {

    internal fun TableColumnAlign.toBlockAlignment(): BlockAlignment =
        with(TableSizingHelpers) { this@toBlockAlignment.toBlockAlignment() }

    internal fun extractUnbreakableTokenRanges(text: String): List<IntRange> =
        TableSizingHelpers.extractUnbreakableTokenRanges(text)

    internal fun buildExpandButtonRect(
        sliceWidthPx: Int,
        barTopYPx: Int,
        barHeightPx: Int,
        density: Float,
    ): RelativeRectPx = TableSizingHelpers.buildExpandButtonRect(sliceWidthPx, barTopYPx, barHeightPx, density)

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
    ): PageBuilder = TableInlineLayoutEngine.layoutTable(
        blockIndex = blockIndex,
        table = table,
        blockGlobalStart = blockGlobalStart,
        blockGlobalEnd = blockGlobalEnd,
        measurer = measurer,
        contentLeftPx = contentLeftPx,
        contentWidthPx = contentWidthPx,
        contentTopPx = contentTopPx,
        contentBottomLimitPx = contentBottomLimitPx,
        enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
        formatting = formatting,
        bodyTextSizePx = bodyTextSizePx,
        paragraphGapPx = paragraphGapPx,
        density = density,
        scaledDensity = scaledDensity,
        currentPage = currentPage,
        commitCurrentPageAndReset = commitCurrentPageAndReset,
    )

    fun buildViewerLayout(
        table: DocBlock.TableBlock,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        bodyAreaWidthPx: Int,
        density: Float,
        scaledDensity: Float,
        pinFirstColumn: Boolean,
    ): TableViewerPagedLayout = TableViewerLayoutEngine.buildViewerLayout(
        table = table,
        measurer = measurer,
        formatting = formatting,
        bodyAreaWidthPx = bodyAreaWidthPx,
        density = density,
        scaledDensity = scaledDensity,
        pinFirstColumn = pinFirstColumn,
    )

    fun buildViewerRowPagesForColPage(
        table: DocBlock.TableBlock,
        layout: TableViewerPagedLayout,
        colPageIndex: Int,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        bodyAreaWidthPx: Int,
        bodyAreaHeightPx: Int,
        density: Float,
        scaledDensity: Float,
    ): List<TableViewerPageSlice> = TableViewerLayoutEngine.buildViewerRowPagesForColPage(
        table = table,
        layout = layout,
        colPageIndex = colPageIndex,
        measurer = measurer,
        formatting = formatting,
        bodyAreaWidthPx = bodyAreaWidthPx,
        bodyAreaHeightPx = bodyAreaHeightPx,
        density = density,
        scaledDensity = scaledDensity,
    )

    fun buildViewerGrid(
        table: DocBlock.TableBlock,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        viewportWidthPx: Int,
        density: Float,
        scaledDensity: Float,
    ): TableViewerGridModel = TableViewerLayoutEngine.buildViewerGrid(
        table = table,
        measurer = measurer,
        formatting = formatting,
        viewportWidthPx = viewportWidthPx,
        density = density,
        scaledDensity = scaledDensity,
    )
}
