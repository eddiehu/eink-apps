package com.epod.reader.screenshot

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.screens.ReaderImageViewerSheet
import com.epod.reader.ui.screens.createPreviewComicStripBitmap
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderImageViewerScreenshotTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true, fixedLocaleUtc = true)

    private fun captureFullScreen(content: @Composable () -> Unit) {
        composeRule.setContent(content)
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun readerImageViewer_einkDay() {
        val sampleBmp = createPreviewComicStripBitmap()
        captureFullScreen {
            EInkTheme(nightMode = false) {
                RenderSampleViewer(sampleBmp = sampleBmp, nonEInkMode = false, rowPage = 0)
            }
        }
    }

    @Test
    fun readerImageViewer_140Scale_einkDay() {
        val sampleBmp = createPreviewComicStripBitmap()
        captureFullScreen {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                RenderSampleViewer(sampleBmp = sampleBmp, nonEInkMode = false, rowPage = 1)
            }
        }
    }

    @Test
    fun readerImageViewer_einkNight() {
        val sampleBmp = createPreviewComicStripBitmap()
        captureFullScreen {
            EInkTheme(nightMode = true) {
                RenderSampleViewer(sampleBmp = sampleBmp, nonEInkMode = false, rowPage = 0)
            }
        }
    }

    @Test
    fun readerImageViewer_nonEInkTonal() {
        val sampleBmp = createPreviewComicStripBitmap()
        captureFullScreen {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                RenderSampleViewer(sampleBmp = sampleBmp, nonEInkMode = true, rowPage = 0)
            }
        }
    }

    @Test
    fun readerInlineTallImageStrip_einkDay() {
        val sampleBmp = createPreviewComicStripBitmap()
        captureFullScreen {
            EInkTheme(nightMode = false) {
            val colors = EInkTheme.colors
            val paints = rememberReaderDrawPaints(
                inkArgb = colors.ink.toArgb(),
                secondaryInkArgb = colors.inkSecondary.toArgb(),
                accentArgb = colors.accent.toArgb(),
                formatting = ReaderFormatting(),
            )
            val page = RenderedPage(
                pageIndex = 1,
                items = listOf(
                    PageSlice.ImageSlice(
                        blockIndex = 0,
                        xPx = 24,
                        yPx = 24,
                        widthPx = 432,
                        heightPx = 700,
                        src = "https://example.com/comic.png",
                        localPath = "/preview/comic.png",
                        alt = "Tall strip page 2",
                        stripIndex = 1,
                        stripCount = 3,
                        hasOverlapFromPrevious = true,
                        isTallImageStrip = true,
                        srcLeftPx = 0,
                        srcTopPx = 320,
                        srcWidthPx = 360,
                        srcHeightPx = 580,
                        intrinsicWidthPx = 360,
                        intrinsicHeightPx = 1080,
                    ),
                ),
                startCharOffset = 0,
                endCharOffset = 1,
                activeChapterTitle = null,
                isFinalPage = false,
                contentBottomPx = 740,
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background),
            ) {
                ReaderPageView(
                    page = page,
                    trimTopPx = 0,
                    nonEInkMode = false,
                    shouldPlayAnimation = false,
                    canOpenExternalUrls = true,
                    paints = paints,
                    peekInlineImageBitmap = { sampleBmp },
                    loadInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                        Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                    },
                    loadAnimatedMediaFile = { _, _, _ -> null },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        }
    }

    @Composable
    private fun RenderSampleViewer(
        sampleBmp: Bitmap,
        nonEInkMode: Boolean,
        rowPage: Int,
    ) {
        ReaderImageViewerSheet(
            image = DocBlock.ImageBlock(
                src = "https://example.com/comic.png",
                alt = "Three-panel comic strip.",
                title = "Tall Comic Strip",
                localPath = "/preview/comic.png",
                intrinsicWidth = sampleBmp.width,
                intrinsicHeight = sampleBmp.height,
            ),
            titleLabel = "Tall Comic Strip",
            colPage = 0,
            rowPage = rowPage,
            nonEInkMode = nonEInkMode,
            horizontalCutoutInset = 0.dp,
            onColPageChange = {},
            onRowPageChange = {},
            onReportPageBounds = { _, _ -> },
            peekInlineImageBitmap = { sampleBmp },
            peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
            },
            onDismiss = {},
            computeLayoutAsync = false,
        )
    }
}
