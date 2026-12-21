package com.epod.reader.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.engine.DocBlock
import com.epod.reader.ui.screens.ReaderImageViewerSheet
import com.epod.reader.ui.screens.createPreviewComicStripBitmap
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderImageViewerComposeTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true, fixedLocaleUtc = true)

    @Test
    fun eInkImageViewerSheet_handlesRotateAltZoomCyclePagingAndDismiss() {
        val sampleBmp = createPreviewComicStripBitmap(width = 360, height = 1080)
        var rowPage by mutableIntStateOf(0)
        var colPage by mutableIntStateOf(0)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/comic.png",
                        alt = "Orbital mechanics alt description.",
                        title = "Tall Comic Strip",
                        localPath = "/preview/comic.png",
                        intrinsicWidth = sampleBmp.width,
                        intrinsicHeight = sampleBmp.height,
                    ),
                    titleLabel = "Tall Comic Strip",
                    colPage = colPage,
                    rowPage = rowPage,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = { colPage = it },
                    onRowPageChange = { rowPage = it },
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _ ->
                        Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                    },
                    onDismiss = { dismissed++ },
                    computeLayoutAsync = false,
                )
            }
        }

        composeRule.onNodeWithText("Tall Comic Strip").assertIsDisplayed()
        composeRule.onNodeWithText("Width").assertIsDisplayed()

        // Next page increments rowPage
        composeRule.onNodeWithContentDescription("Next image page").performClick()
        composeRule.waitForIdle()
        assertEquals(1, rowPage)

        // Toggle Alt card on and off
        composeRule.onNodeWithContentDescription("Show alt text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Orbital mechanics alt description.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Hide alt text").performClick()
        composeRule.waitForIdle()

        // Cycle zoom mode while tall (Width -> 2× -> Fit -> Width)
        composeRule.onNodeWithContentDescription("Zoom mode: Width").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Zoom mode: 2\u00D7").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Zoom mode: 2\u00D7").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Zoom mode: Fit").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Zoom mode: Fit").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Zoom mode: Width").assertIsDisplayed()

        // Toggle Rotate 90 deg -> resets rowPage and resolves landscape default zoom (Fit)
        composeRule.onNodeWithContentDescription("Rotate 90 degrees").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Reset rotation").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Zoom mode: Fit").assertIsDisplayed()
        assertEquals(0, rowPage)

        // Dismiss
        composeRule.onNodeWithContentDescription("Close image viewer").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun nonEInkImageViewerSheet_rendersScrollStripsAndControls() {
        val sampleBmp = createPreviewComicStripBitmap(width = 360, height = 1080)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/comic.png",
                        alt = "Tonal scroll alt text.",
                        title = "Tall Strip",
                        localPath = "/preview/comic.png",
                        intrinsicWidth = sampleBmp.width,
                        intrinsicHeight = sampleBmp.height,
                    ),
                    titleLabel = "Tall Strip",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = true,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _ ->
                        Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                    },
                    onDismiss = { dismissed++ },
                    computeLayoutAsync = false,
                )
            }
        }

        composeRule.onNodeWithText("Tall Strip").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Show alt text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tonal scroll alt text.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Close image viewer").performClick()
        assertEquals(1, dismissed)
    }
}
