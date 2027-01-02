package com.epod.reader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.layout.PageBuilder
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRow
import com.epod.reader.engine.model.charLength
import com.epod.reader.engine.table.TableLayoutEngine
import com.epod.reader.ui.screens.PreviewParagraphMeasurer

@Preview(name = "Inline Table · Mudita Kompakt Day", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderInlineTableKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            val formatting = ReaderFormatting()
            val paints = rememberReaderDrawPaints(
                inkArgb = EInkTheme.colors.ink.toArgb(),
                secondaryInkArgb = EInkTheme.colors.inkSecondary.toArgb(),
                accentArgb = EInkTheme.colors.accent.toArgb(),
                formatting = formatting,
            )
            val measurer = PreviewParagraphMeasurer(density.density)
            val contentLeft = with(density) { 14.dp.roundToPx() }
            val contentWidth = with(density) { 292.dp.roundToPx() }
            val contentTop = with(density) { 16.dp.roundToPx() }
            val contentBottom = with(density) { 500.dp.roundToPx() }
            val sampleTable = DocBlock.TableBlock(
                caption = RichText.plain("Quarterly Hardware Metrics"),
                columnCount = 3,
                columnAlignments = listOf(
                    TableColumnAlign.START,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                ),
                hasExplicitHeader = true,
                rows = listOf(
                    TableRow(
                        isHeaderRow = true,
                        cells = listOf(
                            TableCell(RichText.plain("Device"), isHeader = true),
                            TableCell(RichText.plain("DPI"), isHeader = true),
                            TableCell(RichText.plain("Mass"), isHeader = true),
                        ),
                    ),
                    TableRow(
                        cells = listOf(
                            TableCell(RichText.plain("Kompakt")),
                            TableCell(RichText.plain("240")),
                            TableCell(RichText.plain("156 g")),
                        ),
                    ),
                    TableRow(
                        cells = listOf(
                            TableCell(RichText.plain("Palma 2")),
                            TableCell(RichText.plain("300")),
                            TableCell(RichText.plain("170 g")),
                        ),
                    ),
                ),
            )
            val wideTable = DocBlock.TableBlock(
                caption = RichText.plain("Wide Spec Matrix (Stacked Cards)"),
                columnCount = 6,
                columnAlignments = listOf(
                    TableColumnAlign.START,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                ),
                hasExplicitHeader = true,
                rows = listOf(
                    TableRow(
                        isHeaderRow = true,
                        cells = (1..6).map { TableCell(RichText.plain("Col $it"), isHeader = true) },
                    ),
                    TableRow(
                        cells = listOf(
                            TableCell(RichText.plain("Carta 1300")),
                            TableCell(RichText.plain("480")),
                            TableCell(RichText.plain("800")),
                            TableCell(RichText.plain("240")),
                            TableCell(RichText.plain("320")),
                            TableCell(RichText.plain("533")),
                        ),
                    ),
                ),
            )
            var pageBuilder = PageBuilder(initialTopPx = contentTop)
            pageBuilder = TableLayoutEngine.layoutTable(
                blockIndex = 0,
                table = sampleTable,
                blockGlobalStart = 0,
                blockGlobalEnd = sampleTable.charLength(),
                measurer = measurer,
                contentLeftPx = contentLeft,
                contentWidthPx = contentWidth,
                contentTopPx = contentTop,
                contentBottomLimitPx = contentBottom,
                enableWideTableHorizontalScroll = false,
                formatting = formatting,
                bodyTextSizePx = formatting.fontSizeSp * density.fontScale * density.density,
                paragraphGapPx = with(density) { 10.dp.roundToPx() },
                density = density.density,
                scaledDensity = density.fontScale * density.density,
                currentPage = pageBuilder,
                commitCurrentPageAndReset = { pageBuilder },
            )
            pageBuilder = TableLayoutEngine.layoutTable(
                blockIndex = 1,
                table = wideTable,
                blockGlobalStart = sampleTable.charLength() + 1,
                blockGlobalEnd = sampleTable.charLength() + 1 + wideTable.charLength(),
                measurer = measurer,
                contentLeftPx = contentLeft,
                contentWidthPx = contentWidth,
                contentTopPx = contentTop,
                contentBottomLimitPx = contentBottom,
                enableWideTableHorizontalScroll = false,
                formatting = formatting,
                bodyTextSizePx = formatting.fontSizeSp * density.fontScale * density.density,
                paragraphGapPx = with(density) { 10.dp.roundToPx() },
                density = density.density,
                scaledDensity = density.fontScale * density.density,
                currentPage = pageBuilder,
                commitCurrentPageAndReset = { pageBuilder },
            )
            val previewPage = RenderedPage(
                pageIndex = 0,
                items = pageBuilder.items,
                startCharOffset = 0,
                endCharOffset = 120,
                activeChapterTitle = null,
                isFinalPage = true,
                contentBottomPx = pageBuilder.contentBottomPx,
            )
            ReaderPageView(
                page = previewPage,
                trimTopPx = 0,
                nonEInkMode = false,
                shouldPlayAnimation = false,
                canOpenExternalUrls = true,
                paints = paints,
                peekInlineImageBitmap = { null },
                loadInlineImageBitmap = { null },
                loadAnimatedMediaFile = { _, _, _ -> null },
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            )
        }
    }
}
