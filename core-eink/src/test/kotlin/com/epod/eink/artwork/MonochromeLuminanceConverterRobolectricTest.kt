package com.epod.eink.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MonochromeLuminanceConverterRobolectricTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun encodeSampleBitmap(
        width: Int = 160,
        height: Int = 120,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
        withTransparency: Boolean = false,
    ): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val color = if (withTransparency && x < width / 2) {
                    Color.TRANSPARENT
                } else {
                    Color.rgb((x * 255) / width, (y * 255) / height, 80)
                }
                bmp.setPixel(x, y, color)
            }
        }
        val out = ByteArrayOutputStream()
        assertTrue(bmp.compress(format, 95, out))
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    fun `transcodeToMonochromePng, compressed encoders, and decodeSampledRgb565 handle valid and corrupt images`() {
        val pngWithAlpha = encodeSampleBitmap(width = 160, height = 120, format = Bitmap.CompressFormat.PNG, withTransparency = true)
        val jpegBytes = encodeSampleBitmap(width = 320, height = 320, format = Bitmap.CompressFormat.JPEG)

        val monoPng = MonochromeLuminanceConverter.transcodeToMonochromePng(
            encodedImage = pngWithAlpha,
            maxWidthPx = 80,
            maxHeightPx = 80,
        )
        assertNotNull(monoPng)
        assertEquals(80 to 60, ImageHeaderSniffer.sniffBytes(monoPng!!))

        val decodedMono = MonochromeLuminanceConverter.decodeSampledRgb565(
            bytes = monoPng,
            maxWidthPx = 80,
            maxHeightPx = 80,
        )
        assertNotNull(decodedMono)
        assertEquals(Bitmap.Config.RGB_565, decodedMono!!.config)
        assertFalse(decodedMono.hasAlpha())
        // Transparent pixels must composite onto solid white (opaque #FFFFFF)
        val topLeft = decodedMono.getPixel(0, 0)
        assertEquals(255, Color.red(topLeft))
        assertEquals(255, Color.green(topLeft))
        assertEquals(255, Color.blue(topLeft))
        decodedMono.recycle()

        val monoJpg = MonochromeLuminanceConverter.transcodeToCompressedMonochrome(
            encodedImage = jpegBytes,
            maxWidthPx = 120,
            maxHeightPx = 120,
        )
        assertNotNull(monoJpg)
        assertTrue(monoJpg!!.isNotEmpty())

        val colorJpg = MonochromeLuminanceConverter.transcodeToCompressedColor(
            encodedImage = jpegBytes,
            maxWidthPx = 120,
            maxHeightPx = 120,
        )
        assertNotNull(colorJpg)
        assertTrue(colorJpg!!.isNotEmpty())

        val sampledJpg = BitmapFactory.decodeByteArray(colorJpg, 0, colorJpg.size)
        assertNotNull(sampledJpg)
        assertTrue(sampledJpg!!.width <= 120 && sampledJpg.height <= 120)
        sampledJpg.recycle()

        // Invalid and empty inputs safely return null
        val corrupt = byteArrayOf(0x00, 0x01, 0x02, 0x03)
        assertNull(MonochromeLuminanceConverter.decodeSampledRgb565(ByteArray(0), 120, 120))
        assertNull(MonochromeLuminanceConverter.decodeSampledRgb565(corrupt, 120, 120))
        assertNull(MonochromeLuminanceConverter.transcodeToMonochromePng(corrupt, 120, 120))
        assertNull(MonochromeLuminanceConverter.transcodeToCompressedMonochrome(corrupt, 120, 120))
        assertNull(MonochromeLuminanceConverter.transcodeToCompressedColor(corrupt, 120, 120))
    }

    @Test
    fun `decodeRegionRgb565 decodes bounded strip regions and decodeSampledRgb565 caps tall textures at 2048px`() {
        val stripWidth = 120
        val stripHeight = 1600
        val stripBmp = Bitmap.createBitmap(stripWidth, stripHeight, Bitmap.Config.ARGB_8888)
        // Top half black (0..799), bottom half white (800..1599)
        Canvas(stripBmp).apply {
            val paint = Paint()
            paint.color = Color.BLACK
            drawRect(0f, 0f, stripWidth.toFloat(), 800f, paint)
            paint.color = Color.WHITE
            drawRect(0f, 800f, stripWidth.toFloat(), stripHeight.toFloat(), paint)
        }
        val stripOut = ByteArrayOutputStream()
        assertTrue(stripBmp.compress(Bitmap.CompressFormat.PNG, 100, stripOut))
        stripBmp.recycle()
        val stripFile = File(tempFolder.root, "strip_1600.png").apply { writeBytes(stripOut.toByteArray()) }

        // 1. decodeRegionRgb565 decodes exact top black strip and clamped bottom white strip cleanly
        val topStrip = MonochromeLuminanceConverter.decodeRegionRgb565(
            file = stripFile,
            srcLeft = 0,
            srcTop = 0,
            srcWidth = stripWidth,
            srcHeight = 400,
            maxOutWidthPx = 480,
            maxOutHeightPx = 800,
        )
        assertNotNull(topStrip)
        assertEquals(120, topStrip!!.width)
        assertEquals(400, topStrip.height)
        assertEquals(0, Color.red(topStrip.getPixel(60, 200)))
        topStrip.recycle()

        val bottomStrip = MonochromeLuminanceConverter.decodeRegionRgb565(
            file = stripFile,
            srcLeft = 0,
            srcTop = 1000,
            srcWidth = stripWidth,
            srcHeight = 900, // overflows past 1600 -> clamped to 600
            maxOutWidthPx = 480,
            maxOutHeightPx = 800,
        )
        assertNotNull(bottomStrip)
        assertEquals(120, bottomStrip!!.width)
        assertEquals(600, bottomStrip.height)
        assertEquals(255, Color.red(bottomStrip.getPixel(60, 300)))
        bottomStrip.recycle()

        // 2. Output strictly honors maxOut bounds even for huge region requests
        val downsampledRegion = MonochromeLuminanceConverter.decodeRegionRgb565(
            file = stripFile,
            srcLeft = 0,
            srcTop = 0,
            srcWidth = stripWidth,
            srcHeight = stripHeight,
            maxOutWidthPx = 480,
            maxOutHeightPx = 400,
        )
        assertNotNull(downsampledRegion)
        assertTrue(downsampledRegion!!.height <= 400)
        assertTrue(downsampledRegion.width <= 480)
        downsampledRegion.recycle()

        // 3. Invalid / out-of-range / missing inputs return null safely
        assertNull(MonochromeLuminanceConverter.decodeRegionRgb565(stripFile, 0, 1600, 120, 400, 480, 800))
        assertNull(MonochromeLuminanceConverter.decodeRegionRgb565(stripFile, 0, 0, 0, 400, 480, 800))
        assertNull(MonochromeLuminanceConverter.decodeRegionRgb565(File(tempFolder.root, "missing.png"), 0, 0, 100, 100, 100, 100))

        // 3b. Expected source dimensions differing from actual file dimensions scale proportionally
        //     (e.g., preview-to-full-res upgrade or mode switch where layout expected 240x3200 vs actual 120x1600)
        val scaledTop = MonochromeLuminanceConverter.decodeRegionRgb565(
            file = stripFile,
            srcLeft = 0,
            srcTop = 0,
            srcWidth = 240,
            srcHeight = 800,
            maxOutWidthPx = 480,
            maxOutHeightPx = 800,
            expectedSrcWidthPx = 240,
            expectedSrcHeightPx = 3200,
        )
        assertNotNull(scaledTop)
        assertEquals(120, scaledTop!!.width)
        assertEquals(400, scaledTop.height)
        assertEquals(0, Color.red(scaledTop.getPixel(60, 200)))
        scaledTop.recycle()

        val scaledBottom = MonochromeLuminanceConverter.decodeRegionRgb565(
            file = stripFile,
            srcLeft = 0,
            srcTop = 2000,
            srcWidth = 240,
            srcHeight = 1200,
            maxOutWidthPx = 480,
            maxOutHeightPx = 800,
            expectedSrcWidthPx = 240,
            expectedSrcHeightPx = 3200,
        )
        assertNotNull(scaledBottom)
        assertEquals(120, scaledBottom!!.width)
        assertEquals(600, scaledBottom.height)
        assertEquals(255, Color.red(scaledBottom.getPixel(60, 300)))
        scaledBottom.recycle()

        // Out-of-bounds region in expected coordinate space still returns null
        assertNull(
            MonochromeLuminanceConverter.decodeRegionRgb565(
                file = stripFile,
                srcLeft = 0,
                srcTop = 3200,
                srcWidth = 240,
                srcHeight = 400,
                maxOutWidthPx = 480,
                maxOutHeightPx = 800,
                expectedSrcWidthPx = 240,
                expectedSrcHeightPx = 3200,
            ),
        )

        // 4. Tall >2048px image: full decodeSampledRgb565 caps height <= MAX_INLINE_DECODE_DIM_PX (2048)
        //    and decodeRegionRgb565 still returns valid bounded strips
        val tallHeight = 2600
        val tallBmp = Bitmap.createBitmap(stripWidth, tallHeight, Bitmap.Config.ARGB_8888)
        Canvas(tallBmp).apply {
            val paint = Paint()
            paint.color = Color.BLACK
            drawRect(0f, 0f, stripWidth.toFloat(), 1300f, paint)
            paint.color = Color.WHITE
            drawRect(0f, 1300f, stripWidth.toFloat(), tallHeight.toFloat(), paint)
        }
        val tallOut = ByteArrayOutputStream()
        assertTrue(tallBmp.compress(Bitmap.CompressFormat.PNG, 100, tallOut))
        tallBmp.recycle()
        val tallBytes = tallOut.toByteArray()
        val tallFile = File(tempFolder.root, "tall_2600.png").apply { writeBytes(tallBytes) }

        val fullSampled = MonochromeLuminanceConverter.decodeSampledRgb565(
            bytes = tallBytes,
            maxWidthPx = 1080,
            maxHeightPx = 1620,
        )
        assertNotNull(fullSampled)
        assertTrue(
            "Expected sampled tall height <= 2048, got ${fullSampled!!.height}",
            fullSampled.height <= MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
        )
        fullSampled.recycle()

        val tallBottomStrip = MonochromeLuminanceConverter.decodeRegionRgb565(
            file = tallFile,
            srcLeft = 0,
            srcTop = 2000,
            srcWidth = stripWidth,
            srcHeight = 600,
            maxOutWidthPx = 480,
            maxOutHeightPx = 800,
        )
        assertNotNull(tallBottomStrip)
        assertTrue(tallBottomStrip!!.width in 1..480 && tallBottomStrip.height in 1..800)
        assertEquals(255, Color.red(tallBottomStrip.getPixel(tallBottomStrip.width / 2, tallBottomStrip.height / 2)))
        tallBottomStrip.recycle()
    }
}
