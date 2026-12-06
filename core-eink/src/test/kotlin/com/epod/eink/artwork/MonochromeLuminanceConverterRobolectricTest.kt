package com.epod.eink.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MonochromeLuminanceConverterRobolectricTest {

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
}
