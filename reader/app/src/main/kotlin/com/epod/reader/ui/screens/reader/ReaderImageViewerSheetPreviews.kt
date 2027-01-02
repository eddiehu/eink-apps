package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.model.DocBlock

internal fun createPreviewComicStripBitmap(
    width: Int = 360,
    height: Int = 1080,
): Bitmap {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
    val canvas = android.graphics.Canvas(bmp)
    canvas.drawColor(android.graphics.Color.WHITE)
    val borderPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.BLACK
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 4f
    }
    val fillPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.rgb(220, 220, 220)
        style = android.graphics.Paint.Style.FILL
    }
    val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.BLACK
        textSize = 30f
        textAlign = android.graphics.Paint.Align.CENTER
    }
    val panelH = (height - 48) / 3
    for (i in 0 until 3) {
        val top = 16 + i * (panelH + 8)
        val bottom = top + panelH
        canvas.drawRect(16f, top.toFloat(), (width - 16).toFloat(), bottom.toFloat(), fillPaint)
        canvas.drawRect(16f, top.toFloat(), (width - 16).toFloat(), bottom.toFloat(), borderPaint)
        canvas.drawText("Panel ${i + 1}", width * 0.5f, top + panelH * 0.52f, textPaint)
    }
    return bmp
}

@Preview(name = "Image Viewer · Mudita Kompakt Day E-Ink", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageViewerDayEInkPreview() {
    val previewBmp = remember { createPreviewComicStripBitmap() }
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderImageViewerSheet(
                image = DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    alt = "Three-panel comic demonstrating tall strip pagination.",
                    title = "Tall Comic Strip",
                    localPath = "/preview/comic.png",
                    intrinsicWidth = previewBmp.width,
                    intrinsicHeight = previewBmp.height,
                ),
                titleLabel = "Tall Comic Strip",
                colPage = 0,
                rowPage = 0,
                nonEInkMode = false,
                horizontalCutoutInset = 0.dp,
                onColPageChange = {},
                onRowPageChange = {},
                onReportPageBounds = { _, _ -> },
                peekInlineImageBitmap = { previewBmp },
                peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                    Bitmap.createBitmap(previewBmp, srcL, srcT, srcW, srcH)
                },
                onDismiss = {},
                computeLayoutAsync = false,
            )
        }
    }
}

@Preview(name = "Image Viewer · Mudita Kompakt Night E-Ink", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageViewerNightEInkPreview() {
    val previewBmp = remember { createPreviewComicStripBitmap() }
    EInkTheme(nightModeSetting = NightModeSetting.ON) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderImageViewerSheet(
                image = DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    alt = "Three-panel comic demonstrating tall strip pagination.",
                    title = "Tall Comic Strip",
                    localPath = "/preview/comic.png",
                    intrinsicWidth = previewBmp.width,
                    intrinsicHeight = previewBmp.height,
                ),
                titleLabel = "Tall Comic Strip",
                colPage = 0,
                rowPage = 0,
                nonEInkMode = false,
                horizontalCutoutInset = 0.dp,
                onColPageChange = {},
                onRowPageChange = {},
                onReportPageBounds = { _, _ -> },
                peekInlineImageBitmap = { previewBmp },
                peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                    Bitmap.createBitmap(previewBmp, srcL, srcT, srcW, srcH)
                },
                onDismiss = {},
                computeLayoutAsync = false,
            )
        }
    }
}

@Preview(name = "Image Viewer · Non-E-Ink Sepia", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageViewerTonalSepiaPreview() {
    val previewBmp = remember { createPreviewComicStripBitmap() }
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    ) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderImageViewerSheet(
                image = DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    alt = "Three-panel comic demonstrating tall strip pagination.",
                    title = "Tall Comic Strip",
                    localPath = "/preview/comic.png",
                    intrinsicWidth = previewBmp.width,
                    intrinsicHeight = previewBmp.height,
                ),
                titleLabel = "Tall Comic Strip",
                colPage = 0,
                rowPage = 0,
                nonEInkMode = true,
                horizontalCutoutInset = 0.dp,
                onColPageChange = {},
                onRowPageChange = {},
                onReportPageBounds = { _, _ -> },
                peekInlineImageBitmap = { previewBmp },
                peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                    Bitmap.createBitmap(previewBmp, srcL, srcT, srcW, srcH)
                },
                onDismiss = {},
                computeLayoutAsync = false,
            )
        }
    }
}
