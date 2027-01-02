package com.epod.reader.data

import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.reader.testutil.ReaderTestFixtures
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.data.favicon.FaviconImageTranscoder

class FaviconImageTranscoderTest {

    @Test
    fun isLikelySupportedPayload_validatesBoundsFormatsAndRejectsMarkupAndOversized() {
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload(ByteArray(0)))
        assertFalse(
            FaviconImageTranscoder.isLikelySupportedPayload(
                ByteArray(FaviconImageTranscoder.MAX_FAVICON_DOWNLOAD_BYTES + 1),
            ),
        )
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload("<svg><rect/></svg>".toByteArray(StandardCharsets.UTF_8)))
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload("<!DOCTYPE html><html>".toByteArray(StandardCharsets.UTF_8)))
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload("<?xml version=\"1.0\"?><svg/>".toByteArray(StandardCharsets.UTF_8)))
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload(byteArrayOf(1, 2, 3, 4, 5)))

        val validPng = ReaderTestFixtures.makeValidPngHeader(48, 48)
        assertTrue(FaviconImageTranscoder.isLikelySupportedPayload(validPng))
        assertTrue(FaviconImageTranscoder.isLikelySupportedPayload(ReaderTestFixtures.makeValidPngHeader(512, 512)))
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload(ReaderTestFixtures.makeValidPngHeader(513, 48)))

        assertTrue(FaviconImageTranscoder.isLikelySupportedPayload(ReaderTestFixtures.makeValidWebpVp8x(64, 64, animated = false)))
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload(ReaderTestFixtures.makeValidWebpVp8x(600, 64, animated = false)))

        assertTrue(FaviconImageTranscoder.isLikelySupportedPayload(makeBmBmpHeader(48, 48)))
        assertTrue(FaviconImageTranscoder.isLikelySupportedPayload(makeBmBmpHeader(128, -128)))
        assertFalse(FaviconImageTranscoder.isLikelySupportedPayload(makeBmBmpHeader(513, 48)))

        val validIco = makePngInIco(validPng, 48, 48)
        assertTrue(FaviconImageTranscoder.isLikelySupportedPayload(validIco))

        // JVM fallback transcode extracts PNG from ICO and rejects > 256 KB / > 512 px / HTML
        assertArrayEquals(validPng, FaviconImageTranscoder.transcodeToFaviconPng(validIco, colorMode = false))
        assertNull(FaviconImageTranscoder.transcodeToFaviconPng("<html>404</html>".toByteArray(StandardCharsets.UTF_8), colorMode = true))
        assertNull(FaviconImageTranscoder.transcodeToFaviconPng(ReaderTestFixtures.makeValidPngHeader(513, 512), colorMode = false))
    }

    @Test
    fun scaleArgbPixels_preservesAspectRatioAndLeavesSmallImagesUnscaled() {
        assertEquals(64, FaviconImageTranscoder.FAVICON_TARGET_SIZE_PX)

        val small = IntArray(32 * 16) { 0xFF123456.toInt() }
        val (sw, sh, smallOut) = FaviconImageTranscoder.scaleArgbPixels(small, 32, 16)
        assertEquals(32, sw)
        assertEquals(16, sh)
        assertArrayEquals(small, smallOut)

        val mid = IntArray(48 * 48) { 0xFF334455.toInt() }
        val (mw, mh, midOut) = FaviconImageTranscoder.scaleArgbPixels(mid, 48, 48)
        assertEquals(48, mw)
        assertEquals(48, mh)
        assertArrayEquals(mid, midOut)

        val exact = IntArray(64 * 64) { 0xFF654321.toInt() }
        val (ew, eh, exactOut) = FaviconImageTranscoder.scaleArgbPixels(exact, 64, 64)
        assertEquals(64, ew)
        assertEquals(64, eh)
        assertArrayEquals(exact, exactOut)

        // Wide 128x64 -> 64x32
        val wide = IntArray(128 * 64) { 0xFFAA5500.toInt() }
        val (ww, wh, wideOut) = FaviconImageTranscoder.scaleArgbPixels(wide, 128, 64)
        assertEquals(64, ww)
        assertEquals(32, wh)
        assertEquals(64 * 32, wideOut.size)
        assertEquals(0xFFAA5500.toInt(), wideOut[0])

        // Tall 64x128 -> 32x64
        val tall = IntArray(64 * 128) { 0x80FF0000.toInt() }
        val (tw, th, tallOut) = FaviconImageTranscoder.scaleArgbPixels(tall, 64, 128)
        assertEquals(32, tw)
        assertEquals(64, th)
        assertEquals(32 * 64, tallOut.size)
        assertEquals(0x80FF0000.toInt(), tallOut[0])

        // Premultiplied alpha blending avoids dark fringe between opaque white and fully transparent black
        val edge = intArrayOf(
            0xFFFFFFFF.toInt(), 0x00000000, 0x00000000, 0x00000000,
            0xFFFFFFFF.toInt(), 0x00000000, 0x00000000, 0x00000000,
            0xFFFFFFFF.toInt(), 0x00000000, 0x00000000, 0x00000000,
            0xFFFFFFFF.toInt(), 0x00000000, 0x00000000, 0x00000000,
        )
        // Downscale 4x4 -> 2x2: left half blends white + transparent black -> pure white RGB (255,255,255) with partial alpha
        val scaledEdge = FaviconImageTranscoder.scaleArgbPixels(edge, 4, 4, maxDim = 2)
        val topLeft = scaledEdge.third[0]
        val alpha = topLeft ushr 24
        val red = (topLeft shr 16) and 0xFF
        assertTrue(alpha > 0)
        assertEquals(255, red)
    }

    @Test
    fun convertArgbToMonochrome_compositesAlphaOverWhiteAndUsesRec601SCurve() {
        val input = intArrayOf(
            0x00000000, // transparent -> white
            0xFF000000.toInt(), // black -> black
            (0xFF shl 24) or (0 shl 16) or (200 shl 8) or 0, // green
            (0xFF shl 24) or (200 shl 16) or (0 shl 8) or 0, // red
            (0xFF shl 24) or (0 shl 16) or (0 shl 8) or 200, // blue
            (0x80 shl 24) or (40 shl 16) or (20 shl 8) or 0, // semi-transparent dark
        )
        val out = FaviconImageTranscoder.convertArgbToMonochrome(input)
        assertEquals(input.size, out.size)
        for (i in input.indices) {
            assertEquals(MonochromeLuminanceConverter.argbToMonochromeArgb(input[i]), out[i])
        }
        assertEquals(0xFFFFFFFF.toInt(), out[0])
        assertEquals(0xFF000000.toInt(), out[1])
        val gLuma = out[2] and 0xFF
        val rLuma = out[3] and 0xFF
        val bLuma = out[4] and 0xFF
        assertTrue(gLuma > rLuma && rLuma > bLuma)
        assertEquals(0xFF, out[5] ushr 24)
        assertNotNull(out)
    }

    @Test
    fun needsLightPlateOnDark_detectsOnlyTransparentDarkSilhouettes() {
        // (f) Empty and all-transparent arrays -> false
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(IntArray(0)))
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(IntArray(100) { 0x00000000 }))

        // (a) Opaque square icons (including solid black and < 10% transparent corners) -> false
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(IntArray(100) { 0xFF000000.toInt() }))
        val barelyTransparent = IntArray(100) { idx ->
            if (idx < 9) 0x00000000 else 0xFF000000.toInt() // 9% < 10%
        }
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(barelyTransparent))

        // (b) Circular dark-gray Daring Fireball badge with white star (30% transparent, 64 dark-gray, 6 white >= 5%) -> false
        val daringFireballBadge = IntArray(100) { idx ->
            when {
                idx < 30 -> 0x00000000
                idx < 94 -> 0xFF2B2B2B.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
        }
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(daringFireballBadge))

        // (c) Colorful transparent icon (even with mean luma < 72, chroma triggers brightOrVividCount) -> false
        val darkRedTransparentIcon = IntArray(100) { idx ->
            if (idx < 50) 0x00000000 else (0xFF shl 24) or (130 shl 16) or (20 shl 8) or 20
        }
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(darkRedTransparentIcon))

        // (d) White transparent icon -> false
        val whiteTransparentIcon = IntArray(100) { idx ->
            if (idx < 50) 0x00000000 else 0xFFFFFFFF.toInt()
        }
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(whiteTransparentIcon))

        // (e) Transparent pure-black silhouette (50% transparent + 50% pure black) -> true
        val blackSilhouette = IntArray(100) { idx ->
            if (idx < 50) 0x00000000 else 0xFF000000.toInt()
        }
        assertTrue(FaviconImageTranscoder.needsLightPlateOnDark(blackSilhouette))

        // (g) Semi-transparent dark silhouette (40% alpha=64 < 128, 60% alpha=200 >= 128 with dark RGB) -> true
        val semiTransparentSilhouette = IntArray(100) { idx ->
            if (idx < 40) {
                (64 shl 24) or (20 shl 16) or (20 shl 8) or 20
            } else {
                (200 shl 24) or (20 shl 16) or (20 shl 8) or 20
            }
        }
        assertTrue(FaviconImageTranscoder.needsLightPlateOnDark(semiTransparentSilhouette))

        // Mean luma boundary: 71 (< 72) -> true, 72 (>= 72) -> false
        val luma71 = IntArray(100) { idx ->
            if (idx < 25) 0x00000000 else (0xFF shl 24) or (71 shl 16) or (71 shl 8) or 71
        }
        val luma72 = IntArray(100) { idx ->
            if (idx < 25) 0x00000000 else (0xFF shl 24) or (72 shl 16) or (72 shl 8) or 72
        }
        assertTrue(FaviconImageTranscoder.needsLightPlateOnDark(luma71))
        assertFalse(FaviconImageTranscoder.needsLightPlateOnDark(luma72))
    }

    private fun makeBmBmpHeader(width: Int, height: Int): ByteArray {
        val out = ByteArray(54)
        out[0] = 'B'.code.toByte()
        out[1] = 'M'.code.toByte()
        writeInt32LE(out, 14, 40)
        writeInt32LE(out, 18, width)
        writeInt32LE(out, 22, height)
        out[26] = 1
        out[28] = 32
        return out
    }

    private fun makePngInIco(png: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0); out.write(0)
        out.write(1); out.write(0)
        out.write(1); out.write(0)
        out.write(w); out.write(h); out.write(0); out.write(0)
        out.write(1); out.write(0); out.write(32); out.write(0)
        val len = png.size
        out.write(len and 0xFF); out.write((len ushr 8) and 0xFF); out.write((len ushr 16) and 0xFF); out.write((len ushr 24) and 0xFF)
        val off = 22
        out.write(off and 0xFF); out.write((off ushr 8) and 0xFF); out.write((off ushr 16) and 0xFF); out.write((off ushr 24) and 0xFF)
        out.write(png)
        return out.toByteArray()
    }

    private fun writeInt32LE(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        b[o + 2] = ((v ushr 16) and 0xFF).toByte()
        b[o + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
