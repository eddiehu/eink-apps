package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRow

private fun buildPreviewWideTable(): DocBlock.TableBlock = DocBlock.TableBlock(
    caption = RichText.plain("E-Ink Benchmark Matrix"),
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
            cells = listOf("Model", "PPI", "Width", "Height", "RAM", "Mass").map {
                TableCell(RichText.plain(it), isHeader = true)
            },
        ),
        TableRow(
            cells = listOf("Kompakt", "240", "480", "800", "3 GB", "156 g").map { TableCell(RichText.plain(it)) },
        ),
        TableRow(
            cells = listOf("Palma 2", "300", "824", "1648", "6 GB", "170 g").map { TableCell(RichText.plain(it)) },
        ),
        TableRow(
            cells = listOf("Go Color 7", "300", "1264", "1680", "4 GB", "195 g").map { TableCell(RichText.plain(it)) },
        ),
    ),
)

@Preview(name = "Table Viewer · Mudita Kompakt Day E-Ink", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderTableViewerDayEInkPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            ReaderTableViewerSheet(
                table = buildPreviewWideTable(),
                titleLabel = "E-Ink Benchmark Matrix",
                colPage = 0,
                rowPage = 0,
                pinFirstColumn = true,
                nonEInkMode = false,
                formatting = ReaderFormatting(),
                userFonts = emptyList(),
                horizontalCutoutInset = 0.dp,
                canOpenExternalUrls = true,
                allowLinkActionSheetWithoutBrowser = true,
                onColPageChange = {},
                onRowPageChange = {},
                onTogglePinFirstColumn = {},
                onReportPageBounds = { _, _ -> },
                onOpenFootnote = {},
                onJumpToBacklink = { _, _ -> },
                onOpenLink = {},
                onDismiss = {},
                measurerOverride = PreviewParagraphMeasurer(density.density),
            )
        }
    }
}

@Preview(name = "Table Viewer · Non-E-Ink Dark", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderTableViewerNonEInkDarkPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.ON, nonEInkMode = true) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            ReaderTableViewerSheet(
                table = buildPreviewWideTable(),
                titleLabel = "E-Ink Benchmark Matrix",
                colPage = 0,
                rowPage = 0,
                pinFirstColumn = true,
                nonEInkMode = true,
                formatting = ReaderFormatting(),
                userFonts = emptyList(),
                horizontalCutoutInset = 0.dp,
                canOpenExternalUrls = true,
                allowLinkActionSheetWithoutBrowser = true,
                onColPageChange = {},
                onRowPageChange = {},
                onTogglePinFirstColumn = {},
                onReportPageBounds = { _, _ -> },
                onOpenFootnote = {},
                onJumpToBacklink = { _, _ -> },
                onOpenLink = {},
                onDismiss = {},
                measurerOverride = PreviewParagraphMeasurer(density.density),
            )
        }
    }
}
