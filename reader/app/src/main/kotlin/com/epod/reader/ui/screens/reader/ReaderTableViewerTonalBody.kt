package com.epod.reader.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedTableRow
import com.epod.reader.engine.table.TableLayoutEngine
import com.epod.reader.engine.table.TableViewerGridModel
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.drawTableGridRows
import com.epod.reader.ui.components.findTableGridCellTapHit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun NonEInkTableViewerBody(
    table: DocBlock.TableBlock,
    title: String,
    pinFirstColumn: Boolean,
    formatting: ReaderFormatting,
    userFonts: List<EInkFontFamily>,
    measurer: ParagraphMeasurer,
    paints: ReaderDrawPaints,
    includeExternalLinks: Boolean,
    computeLayoutAsync: Boolean,
    onTogglePinFirstColumn: () -> Unit,
    onReportPageBounds: (Int, Int) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenLink: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val readingFontScale = EInkTheme.systemFontScale
    val horizState = rememberScrollState()
    val vertState = rememberScrollState()

    LaunchedEffect(table) {
        onReportPageBounds(1, 1)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxWidth)
        val outerHPadPx = with(density) { 8.dp.roundToPx() }
        val viewportWidthPx = (constraints.maxWidth - outerHPadPx * 2).coerceAtLeast(120)

        val gridModel: TableViewerGridModel? = if (computeLayoutAsync) {
            produceState<TableViewerGridModel?>(
                initialValue = null,
                table,
                viewportWidthPx,
                formatting,
                density.density,
                readingFontScale,
                userFonts,
                measurer,
            ) {
                value = withContext(Dispatchers.Default) {
                    TableLayoutEngine.buildViewerGrid(
                        table = table,
                        measurer = measurer,
                        formatting = formatting,
                        viewportWidthPx = viewportWidthPx,
                        density = density.density,
                        scaledDensity = readingFontScale * density.density,
                    )
                }
            }.value
        } else {
            remember(
                table,
                viewportWidthPx,
                formatting,
                density.density,
                readingFontScale,
                userFonts,
                measurer,
            ) {
                TableLayoutEngine.buildViewerGrid(
                    table = table,
                    measurer = measurer,
                    formatting = formatting,
                    viewportWidthPx = viewportWidthPx,
                    density = density.density,
                    scaledDensity = readingFontScale * density.density,
                )
            }
        }

        if (gridModel == null) {
            Column(modifier = Modifier.fillMaxSize()) {
                TableViewerHeaderBar(
                    title = title,
                    canPinFirstColumn = false,
                    pinFirstColumn = pinFirstColumn,
                    isTonal = true,
                    isExpanded = uiSpacing.isExpanded,
                    onTogglePin = {},
                    onDismiss = onDismiss,
                )
                TableViewerOptionalBanners(
                    table = table,
                    title = title,
                    isTonal = true,
                )
            }
            return@BoxWithConstraints
        }

        val effectivePin = pinFirstColumn && gridModel.canPinFirstColumn && gridModel.columnWidthsPx.size >= 2
        val horizSlopPx = with(density) { 10.dp.toPx() }
        val vertSlopPx = with(density) { 8.dp.toPx() }

        fun dispatchGridTap(
            rows: List<RenderedTableRow>,
            gridTapX: Float,
            gridTapY: Float,
        ) {
            val hit = findTableGridCellTapHit(
                rows = rows,
                originX = 0f,
                originY = 0f,
                tapX = gridTapX,
                tapY = gridTapY,
                horizontalSlopPx = horizSlopPx,
                verticalSlopPx = vertSlopPx,
                footnoteHorizontalSlopPx = horizSlopPx * 1.4f,
                footnoteVerticalSlopPx = vertSlopPx * 1.4f,
                includeFootnotesAndBacklinks = true,
                includeExternalLinks = includeExternalLinks,
            )
            when (hit) {
                is PageTapHit.Footnote -> onOpenFootnote(hit.footnoteId)
                is PageTapHit.Backlink -> onJumpToBacklink(hit.targetBlockIndex, hit.targetCharOffset)
                is PageTapHit.ExternalLink -> onOpenLink(hit.url)
                is PageTapHit.TableViewer, is PageTapHit.ImageViewer, null -> Unit
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            TableViewerHeaderBar(
                title = title,
                canPinFirstColumn = gridModel.canPinFirstColumn,
                pinFirstColumn = effectivePin,
                isTonal = true,
                isExpanded = uiSpacing.isExpanded,
                onTogglePin = onTogglePinFirstColumn,
                onDismiss = onDismiss,
            )
            TableViewerOptionalBanners(
                table = table,
                title = title,
                isTonal = true,
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                val pinnedWidthPx = if (effectivePin) {
                    (gridModel.ruleWidthPx * 2 + gridModel.columnWidthsPx[0]).coerceAtLeast(1)
                } else {
                    0
                }
                val rightVirtualWidthPx = (gridModel.virtualWidthPx - pinnedWidthPx).coerceAtLeast(1)
                val hasStickyHeader = gridModel.headerRows.isNotEmpty() && gridModel.headerHeightPx > 0

                if (hasStickyHeader) {
                    NonEInkTableBand(
                        rows = gridModel.headerRows,
                        bandHeightPx = gridModel.headerHeightPx,
                        gridModel = gridModel,
                        viewportWidthPx = viewportWidthPx,
                        effectivePin = effectivePin,
                        pinnedWidthPx = pinnedWidthPx,
                        rightVirtualWidthPx = rightVirtualWidthPx,
                        skipTopRule = false,
                        horizState = horizState,
                        paints = paints,
                        includeExternalLinks = includeExternalLinks,
                        onDispatchTap = ::dispatchGridTap,
                    )
                }

                if (gridModel.bodyRows.isNotEmpty() && gridModel.bodyHeightPx > 0) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(vertState),
                    ) {
                        NonEInkTableBand(
                            rows = gridModel.bodyRows,
                            bandHeightPx = gridModel.bodyHeightPx,
                            gridModel = gridModel,
                            viewportWidthPx = viewportWidthPx,
                            effectivePin = effectivePin,
                            pinnedWidthPx = pinnedWidthPx,
                            rightVirtualWidthPx = rightVirtualWidthPx,
                            skipTopRule = hasStickyHeader,
                            horizState = horizState,
                            paints = paints,
                            includeExternalLinks = includeExternalLinks,
                            onDispatchTap = ::dispatchGridTap,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NonEInkTableBand(
    rows: List<RenderedTableRow>,
    bandHeightPx: Int,
    gridModel: TableViewerGridModel,
    viewportWidthPx: Int,
    effectivePin: Boolean,
    pinnedWidthPx: Int,
    rightVirtualWidthPx: Int,
    skipTopRule: Boolean,
    horizState: ScrollState,
    paints: ReaderDrawPaints,
    includeExternalLinks: Boolean,
    onDispatchTap: (rows: List<RenderedTableRow>, gridX: Float, gridY: Float) -> Unit,
) {
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    val bandHeightDp = with(density) { bandHeightPx.toDp() }
    if (effectivePin) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(bandHeightDp),
        ) {
            Canvas(
                modifier = Modifier
                    .width(with(density) { pinnedWidthPx.toDp() })
                    .height(bandHeightDp)
                    .clipToBounds()
                    .pointerInput(gridModel, rows, includeExternalLinks) {
                        detectTapGestures { tap ->
                            onDispatchTap(rows, tap.x, tap.y)
                        }
                    },
            ) {
                drawTableGridRows(
                    originX = 0f,
                    originY = 0f,
                    virtualWidthPx = gridModel.virtualWidthPx,
                    ruleWidthPx = gridModel.ruleWidthPx,
                    rows = rows,
                    isTonal = true,
                    surfaceSubtleColor = colors.surfaceSubtle,
                    borderColor = colors.border,
                    dividerColor = colors.divider,
                    inkArgb = paints.inkArgb,
                    linkColorArgb = paints.accentArgb,
                    footnotePillColors = paints.footnotePillColors,
                    fallbackCellPaint = paints.tableFallbackCellPaint,
                    fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                    skipTopRule = skipTopRule,
                    visibleLeftPx = 0f,
                    visibleRightPx = pinnedWidthPx.toFloat(),
                )
                drawRect(
                    color = colors.border,
                    topLeft = Offset((pinnedWidthPx - gridModel.ruleWidthPx).toFloat(), 0f),
                    size = Size(gridModel.ruleWidthPx.toFloat(), size.height),
                )
            }
            val rightViewportW = (viewportWidthPx - pinnedWidthPx).coerceAtLeast(1)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(bandHeightDp)
                    .clipToBounds()
                    .pointerInput(gridModel, rows, pinnedWidthPx, includeExternalLinks) {
                        detectTapGestures { tap ->
                            val gridX = pinnedWidthPx + horizState.value + tap.x
                            onDispatchTap(rows, gridX, tap.y)
                        }
                    },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .horizontalScroll(horizState),
                ) {
                    Canvas(
                        modifier = Modifier
                            .width(with(density) { rightVirtualWidthPx.coerceAtLeast(rightViewportW).toDp() })
                            .height(bandHeightDp),
                    ) {
                        val visLeft = (pinnedWidthPx + horizState.value).toFloat()
                        val visRight = visLeft + rightViewportW
                        drawTableGridRows(
                            originX = -pinnedWidthPx.toFloat(),
                            originY = 0f,
                            virtualWidthPx = gridModel.virtualWidthPx,
                            ruleWidthPx = gridModel.ruleWidthPx,
                            rows = rows,
                            isTonal = true,
                            surfaceSubtleColor = colors.surfaceSubtle,
                            borderColor = colors.border,
                            dividerColor = colors.divider,
                            inkArgb = paints.inkArgb,
                            linkColorArgb = paints.accentArgb,
                            footnotePillColors = paints.footnotePillColors,
                            fallbackCellPaint = paints.tableFallbackCellPaint,
                            fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                            skipTopRule = skipTopRule,
                            visibleLeftPx = visLeft,
                            visibleRightPx = visRight,
                        )
                    }
                }
            }
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(bandHeightDp)
                .clipToBounds()
                .pointerInput(gridModel, rows, includeExternalLinks) {
                    detectTapGestures { tap ->
                        onDispatchTap(rows, horizState.value + tap.x, tap.y)
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(horizState),
            ) {
                Canvas(
                    modifier = Modifier
                        .width(with(density) { gridModel.virtualWidthPx.coerceAtLeast(viewportWidthPx).toDp() })
                        .height(bandHeightDp),
                ) {
                    val visLeft = horizState.value.toFloat()
                    val visRight = visLeft + viewportWidthPx
                    drawTableGridRows(
                        originX = 0f,
                        originY = 0f,
                        virtualWidthPx = gridModel.virtualWidthPx,
                        ruleWidthPx = gridModel.ruleWidthPx,
                        rows = rows,
                        isTonal = true,
                        surfaceSubtleColor = colors.surfaceSubtle,
                        borderColor = colors.border,
                        dividerColor = colors.divider,
                        inkArgb = paints.inkArgb,
                        linkColorArgb = paints.accentArgb,
                        footnotePillColors = paints.footnotePillColors,
                        fallbackCellPaint = paints.tableFallbackCellPaint,
                        fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                        skipTopRule = skipTopRule,
                        visibleLeftPx = visLeft,
                        visibleRightPx = visRight,
                    )
                }
            }
        }
    }
}
