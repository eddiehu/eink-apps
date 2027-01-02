package com.epod.reader.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.text.TextPaint
import com.epod.reader.engine.layout.FootnotePillSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderFootnotePillNativeGraphicsTest {

    @Test
    fun `FootnotePillSpan centers vector symbol glyphs and numeric labels optically inside pill`() {
        val sourcePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 54f
            color = AndroidColor.BLACK
        }

        val widthByLabel = HashMap<String, Int>()
        val labelsToCheck = listOf("*", "**", "***", "†", "‡", "#", "1", "12")
        for (label in labelsToCheck) {
            val span = FootnotePillSpan(label).apply {
                isTonal = true
                fillColorArgb = AndroidColor.WHITE
                borderColorArgb = AndroidColor.BLUE
                textColorArgb = AndroidColor.RED
                pillStrokeWidthPx = 3f
            }
            val spanWidth = span.getSize(sourcePaint, label, 0, label.length, null)
            widthByLabel[label] = spanWidth

            val bmp = Bitmap.createBitmap(200, 120, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(AndroidColor.WHITE)
            span.draw(
                canvas = canvas,
                text = label,
                start = 0,
                end = label.length,
                x = 20f,
                top = 0,
                y = 80,
                bottom = 110,
                paint = sourcePaint,
            )

            var borderMinX = Int.MAX_VALUE
            var borderMaxX = Int.MIN_VALUE
            var borderMinY = Int.MAX_VALUE
            var borderMaxY = Int.MIN_VALUE
            var glyphMinX = Int.MAX_VALUE
            var glyphMaxX = Int.MIN_VALUE
            var glyphMinY = Int.MAX_VALUE
            var glyphMaxY = Int.MIN_VALUE

            for (py in 0 until bmp.height) {
                for (px in 0 until bmp.width) {
                    val argb = bmp.getPixel(px, py)
                    val r = AndroidColor.red(argb)
                    val g = AndroidColor.green(argb)
                    val b = AndroidColor.blue(argb)
                    if (b > 200 && r < 100 && g < 100) {
                        if (px < borderMinX) borderMinX = px
                        if (px > borderMaxX) borderMaxX = px
                        if (py < borderMinY) borderMinY = py
                        if (py > borderMaxY) borderMaxY = py
                    } else if (r > 200 && g < 100 && b < 100) {
                        if (px < glyphMinX) glyphMinX = px
                        if (px > glyphMaxX) glyphMaxX = px
                        if (py < glyphMinY) glyphMinY = py
                        if (py > glyphMaxY) glyphMaxY = py
                    }
                }
            }

            assertTrue("Expected border pixels for '$label'", borderMaxX > borderMinX && borderMaxY > borderMinY)
            assertTrue("Expected glyph pixels for '$label'", glyphMaxX > glyphMinX && glyphMaxY > glyphMinY)

            val borderCenterX = (borderMinX + borderMaxX) * 0.5f
            val borderCenterY = (borderMinY + borderMaxY) * 0.5f
            val glyphCenterX = (glyphMinX + glyphMaxX) * 0.5f
            val glyphCenterY = (glyphMinY + glyphMaxY) * 0.5f
            val baseFm = sourcePaint.fontMetrics
            val expectedLineCenterY = 80f + (baseFm.ascent + baseFm.descent) * 0.5f

            assertTrue(
                "Expected pill vertically centered with line (pill=$borderCenterY vs line=$expectedLineCenterY)",
                kotlin.math.abs(borderCenterY - expectedLineCenterY) <= 1.5f,
            )
            assertTrue(
                "Expected '$label' horizontally centered (glyph=$glyphCenterX vs pill=$borderCenterX)",
                kotlin.math.abs(glyphCenterX - borderCenterX) <= 1.5f,
            )
            assertTrue(
                "Expected '$label' vertically centered (glyph=$glyphCenterY vs pill=$borderCenterY)",
                kotlin.math.abs(glyphCenterY - borderCenterY) <= 1.5f,
            )
            bmp.recycle()
        }

        assertEquals(widthByLabel["*"], widthByLabel["†"])
        assertEquals(widthByLabel["*"], widthByLabel["‡"])
        assertEquals(widthByLabel["*"], widthByLabel["#"])
        assertTrue(widthByLabel.getValue("*") < widthByLabel.getValue("**"))
        assertTrue(widthByLabel.getValue("**") < widthByLabel.getValue("***"))
    }
}
