package com.epod.reader.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.ui.screens.MAX_PROGRESS_BAR_SEGMENT_WIDTH_PX
import com.epod.reader.ui.screens.ReaderBottomProgressBar
import com.epod.reader.ui.screens.forEachHorizontalBarSegment
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w674dp-h896dp-300dpi", application = Application::class)
class ReaderBottomProgressBarTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun captureDecorBitmap(): Bitmap {
        val view = composeRule.activity.window.decorView
        val bmp = Bitmap.createBitmap(
            view.width.coerceAtLeast(1),
            view.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = AndroidCanvas(bmp)
        composeRule.runOnUiThread { view.draw(canvas) }
        return bmp
    }

    private fun collectSegments(
        startX: Float,
        width: Float,
        canvasWidth: Float,
        maxSegmentWidthPx: Float = MAX_PROGRESS_BAR_SEGMENT_WIDTH_PX,
    ): List<Pair<Float, Float>> {
        val segments = mutableListOf<Pair<Float, Float>>()
        forEachHorizontalBarSegment(
            startX = startX,
            width = width,
            canvasWidth = canvasWidth,
            maxSegmentWidthPx = maxSegmentWidthPx,
        ) { left, segWidth ->
            segments.add(left to segWidth)
        }
        return segments
    }

    @Test
    fun `forEachHorizontalBarSegment handles empty and non-finite inputs`() {
        assertTrue(collectSegments(0f, 0f, 1264f).isEmpty())
        assertTrue(collectSegments(0f, -10f, 1264f).isEmpty())
        assertTrue(collectSegments(0f, Float.NaN, 1264f).isEmpty())
        assertTrue(collectSegments(Float.NaN, 100f, 1264f).isEmpty())
        assertTrue(collectSegments(0f, 100f, 0f).isEmpty())
        assertTrue(collectSegments(0f, Float.POSITIVE_INFINITY, 1264f).isEmpty())
    }

    @Test
    fun `forEachHorizontalBarSegment tiles wide bars contiguously below full width`() {
        val cases = listOf(
            Triple(0f, 1264f, 1264f),
            Triple(885f, 379f, 1264f),
            Triple(0f, 480f, 480f),
            Triple(17f, 463f, 480f),
            Triple(0f, 100f, 100f),
        )
        for ((startX, width, canvasWidth) in cases) {
            val segments = collectSegments(startX, width, canvasWidth)
            val minExpectedSegments = if (width >= canvasWidth) 4 else 2
            assertTrue(
                "Expected at least $minExpectedSegments segments for width=$width/$canvasWidth (got ${segments.size})",
                segments.size >= minExpectedSegments,
            )
            assertEquals("First segment startX", startX, segments.first().first, 0.001f)
            val maxAllowed = ceil(minOf(MAX_PROGRESS_BAR_SEGMENT_WIDTH_PX, canvasWidth * 0.25f)) + 1f
            var cursor = startX
            for ((left, segWidth) in segments) {
                assertEquals("Contiguous segment boundary", cursor, left, 0.001f)
                assertTrue("Segment width must be positive", segWidth > 0f)
                assertTrue(
                    "Segment width $segWidth exceeded cap $maxAllowed for canvas=$canvasWidth",
                    segWidth <= maxAllowed,
                )
                cursor += segWidth
            }
            assertEquals("Final segment endX", startX + width, cursor, 0.001f)
        }

        val narrow = collectSegments(startX = 12f, width = 80f, canvasWidth = 1264f)
        assertEquals(listOf(12f to 80f), narrow)
    }

    @Test
    fun `ReaderBottomProgressBar strict E-Ink day renders accurate fill borders and updates`() {
        var progress by mutableFloatStateOf(0f)
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderBottomProgressBar(
                    progressProvider = { progress },
                    barHeight = 4.dp,
                )
            }
        }

        fun assertStrictDayBar(expectedProgress: Float) {
            progress = expectedProgress
            composeRule.waitForIdle()
            val bmp = captureDecorBitmap()
            try {
                val w = bmp.width
                val barHeightPx = (4f * composeRule.density.density).roundToInt()
                val expectedFill = when {
                    expectedProgress <= 0f -> 0
                    expectedProgress >= 1f -> w
                    else -> (w * expectedProgress).roundToInt().coerceIn(1, w)
                }
                // Top and bottom 1px border rows are solid black across the full bar width.
                for (borderY in listOf(0, barHeightPx - 1)) {
                    for (x in 0 until w) {
                        assertEquals(
                            "Expected black border at ($x, $borderY) for progress=$expectedProgress",
                            AndroidColor.BLACK,
                            bmp.getPixel(x, borderY),
                        )
                    }
                }
                // Interior rows have exact filled black prefix and white unfilled suffix with zero seams.
                for (y in 1 until (barHeightPx - 1)) {
                    for (x in 0 until w) {
                        val expected = if (x < expectedFill) AndroidColor.BLACK else AndroidColor.WHITE
                        assertEquals(
                            "Pixel mismatch at ($x, $y) for progress=$expectedProgress (fill=$expectedFill/$w)",
                            expected,
                            bmp.getPixel(x, y),
                        )
                    }
                }
            } finally {
                bmp.recycle()
            }
        }

        assertStrictDayBar(0f)
        assertStrictDayBar(0.70f)
        assertStrictDayBar(1f)
        assertStrictDayBar(0.25f)
    }

    @Test
    fun `ReaderBottomProgressBar night and tonal modes render seamlessly`() {
        var nightMode by mutableStateOf(true)
        var nonEInkMode by mutableStateOf(false)
        var progress by mutableFloatStateOf(0.60f)
        var expectedAccentArgb = 0
        var expectedUnfilledArgb = 0
        var expectedBorderArgb = 0

        composeRule.setContent {
            EInkTheme(nightMode = nightMode, nonEInkMode = nonEInkMode) {
                expectedAccentArgb = EInkTheme.colors.accent.toArgb()
                expectedUnfilledArgb = EInkTheme.colors.trackUnfilled.toArgb()
                expectedBorderArgb = EInkTheme.colors.border.toArgb()
                ReaderBottomProgressBar(
                    progressProvider = { progress },
                    barHeight = 4.dp,
                )
            }
        }
        composeRule.waitForIdle()

        // Strict E-Ink Night: white fill & borders on black unfilled track.
        val nightBmp = captureDecorBitmap()
        try {
            val w = nightBmp.width
            val barHeightPx = (4f * composeRule.density.density).roundToInt()
            val expectedFill = (w * 0.60f).roundToInt()
            for (x in 0 until w) {
                assertEquals(expectedBorderArgb, nightBmp.getPixel(x, 0))
                assertEquals(expectedBorderArgb, nightBmp.getPixel(x, barHeightPx - 1))
                val expectedMid = if (x < expectedFill) expectedAccentArgb else expectedUnfilledArgb
                assertEquals(expectedMid, nightBmp.getPixel(x, barHeightPx / 2))
            }
        } finally {
            nightBmp.recycle()
        }

        // Tonal Non E-Ink Light: borderless accent fill + tonal unfilled track across all rows.
        nightMode = false
        nonEInkMode = true
        progress = 0.40f
        composeRule.waitForIdle()

        val tonalBmp = captureDecorBitmap()
        try {
            val w = tonalBmp.width
            val barHeightPx = (4f * composeRule.density.density).roundToInt()
            val expectedFill = (w * 0.40f).roundToInt()
            for (y in 0 until barHeightPx) {
                for (x in 0 until w) {
                    val expected = if (x < expectedFill) expectedAccentArgb else expectedUnfilledArgb
                    assertEquals(
                        "Tonal pixel mismatch at ($x, $y)",
                        expected,
                        tonalBmp.getPixel(x, y),
                    )
                }
            }
        } finally {
            tonalBmp.recycle()
        }
    }
}
