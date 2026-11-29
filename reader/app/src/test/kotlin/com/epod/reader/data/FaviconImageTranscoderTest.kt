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
        val small = IntArray(32 * 16) { 0xFF123456.toInt() }
        val (sw, sh, smallOut) = FaviconImageTranscoder.scaleArgbPixels(small, 32, 16, maxDim = 48)
        assertEquals(32, sw)
        assertEquals(16, sh)
        assertArrayEquals(small, smallOut)

        val exact = IntArray(48 * 48) { 0xFF654321.toInt() }
        val (ew, eh, exactOut) = FaviconImageTranscoder.scaleArgbPixels(exact, 48, 48, maxDim = 48)
        assertEquals(48, ew)
        assertEquals(48, eh)
        assertArrayEquals(exact, exactOut)

        // Wide 96x48 -> 48x24
        val wide = IntArray(96 * 48) { 0xFFAA5500.toInt() }
        val (ww, wh, wideOut) = FaviconImageTranscoder.scaleArgbPixels(wide, 96, 48, maxDim = 48)
        assertEquals(48, ww)
        assertEquals(24, wh)
        assertEquals(48 * 24, wideOut.size)
        assertEquals(0xFFAA5500.toInt(), wideOut[0])

        // Tall 48x96 -> 24x48
        val tall = IntArray(48 * 96) { 0x80FF0000.toInt() }
        val (tw, th, tallOut) = FaviconImageTranscoder.scaleArgbPixels(tall, 48, 96, maxDim = 48)
        assertEquals(24, tw)
        assertEquals(48, th)
        assertEquals(24 * 48, tallOut.size)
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
