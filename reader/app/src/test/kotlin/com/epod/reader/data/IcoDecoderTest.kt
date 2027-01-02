package com.epod.reader.data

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
import com.epod.reader.data.favicon.IcoDecodedFrame
import com.epod.reader.data.favicon.IcoDecoder

class IcoDecoderTest {

    @Test
    fun isIcoContainerAndDecodeBestFrame_rejectMalformedHeadersMarkupAndOverflowBounds() {
        assertFalse(IcoDecoder.isIcoContainer("<svg></svg>".toByteArray(StandardCharsets.UTF_8)))
        assertFalse(IcoDecoder.isIcoContainer("<?xml version=\"1.0\"?><svg/>".toByteArray(StandardCharsets.UTF_8)))
        assertFalse(IcoDecoder.isIcoContainer("<!DOCTYPE html><html></html>".toByteArray(StandardCharsets.UTF_8)))
        val bomSvg = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "<svg/>".toByteArray(StandardCharsets.UTF_8)
        assertNull(IcoDecoder.decodeBestFrame(bomSvg))

        // Too short (< 22 bytes)
        assertFalse(IcoDecoder.isIcoContainer(ByteArray(21)))

        val baseValid = buildIco(
            listOf(
                IcoEntryInput(width = 16, height = 16, bitCount = 32, payload = makeDib32Rgba(16, 16, 0xFF112233.toInt())),
            ),
        )

        // reserved != 0
        val badReserved = baseValid.copyOf().apply { this[0] = 1 }
        assertNull(IcoDecoder.decodeBestFrame(badReserved))

        // type == 2 (CUR)
        val cursorType = baseValid.copyOf().apply { this[2] = 2 }
        assertNull(IcoDecoder.decodeBestFrame(cursorType))

        // count == 0
        val zeroCount = baseValid.copyOf().apply { this[4] = 0; this[5] = 0 }
        assertNull(IcoDecoder.decodeBestFrame(zeroCount))

        // count == 65 (> 64)
        val excessiveCount = ByteArray(6 + 65 * 16).apply {
            this[2] = 1
            this[4] = 65
        }
        assertNull(IcoDecoder.decodeBestFrame(excessiveCount))

        // Truncated directory
        val truncatedDir = ByteArray(6 + 2 * 16 - 1).apply {
            this[2] = 1
            this[4] = 2
        }
        assertNull(IcoDecoder.decodeBestFrame(truncatedDir))

        // Int32 offset + size overflow (offset = 0x7FFFFFF0, size = 0x100)
        val overflowIco = ByteArray(64).apply {
            this[2] = 1 // type = 1
            this[4] = 1 // count = 1
            this[6] = 16; this[7] = 16
            writeInt32LE(this, 14, 0x100)
            writeInt32LE(this, 18, 0x7FFFFFF0)
        }
        assertNull(IcoDecoder.decodeBestFrame(overflowIco))

        // Offset inside directory (< 22)
        val insideDirIco = baseValid.copyOf().apply {
            writeInt32LE(this, 18, 10)
        }
        assertNull(IcoDecoder.decodeBestFrame(insideDirIco))
    }

    @Test
    fun decodeBestFrame_scores64pxOptimalSizesAndFallsBackWhenTopCandidateCorrupt() {
        assertEquals(64, IcoDecoder.DEFAULT_TARGET_SIZE_PX)
        val png16 = ReaderTestFixtures.makeValidPngHeader(16, 16)
        val png32 = ReaderTestFixtures.makeValidPngHeader(32, 32)
        val png48 = ReaderTestFixtures.makeValidPngHeader(48, 48)
        val png64 = ReaderTestFixtures.makeValidPngHeader(64, 64)
        val png128 = ReaderTestFixtures.makeValidPngHeader(128, 128)
        val png256 = ReaderTestFixtures.makeValidPngHeader(256, 256)

        // Prefers smallest >= 64 (64 over 128, 256, 48, 32, 16)
        val ico = buildIco(
            listOf(
                IcoEntryInput(16, 16, 32, png16),
                IcoEntryInput(0, 0, 32, png256),
                IcoEntryInput(48, 48, 32, png48),
                IcoEntryInput(128, 128, 32, png128),
                IcoEntryInput(32, 32, 32, png32),
                IcoEntryInput(64, 64, 32, png64),
            ),
        )
        val chosen = IcoDecoder.decodeBestFrame(ico)
        assertTrue(chosen is IcoDecodedFrame.EncodedPng)
        assertArrayEquals(png64, (chosen as IcoDecodedFrame.EncodedPng).pngBytes)

        // When all are < 64, prefers largest (48 over 40 over 32 over 16)
        val dib40 = makeDib32Rgba(40, 40, 0xFF00AA00.toInt())
        val smallIco = buildIco(
            listOf(
                IcoEntryInput(16, 16, 32, png16),
                IcoEntryInput(32, 32, 32, png32),
                IcoEntryInput(40, 40, 32, dib40),
                IcoEntryInput(48, 48, 32, png48),
            ),
        )
        val smallChosen = IcoDecoder.decodeBestFrame(smallIco)
        assertTrue(smallChosen is IcoDecodedFrame.EncodedPng)
        assertArrayEquals(png48, (smallChosen as IcoDecodedFrame.EncodedPng).pngBytes)

        val under48Ico = buildIco(
            listOf(
                IcoEntryInput(16, 16, 32, png16),
                IcoEntryInput(32, 32, 32, png32),
                IcoEntryInput(40, 40, 32, dib40),
            ),
        )
        val under48Chosen = IcoDecoder.decodeBestFrame(under48Ico)
        assertTrue(under48Chosen is IcoDecodedFrame.ArgbPixels)
        assertEquals(40, (under48Chosen as IcoDecodedFrame.ArgbPixels).width)

        // Higher bpp tie-breaker at same dimension (32-bpp over 8-bpp)
        val dib8 = makeDib8Palette(64, 64, palette = intArrayOf(0xFF111111.toInt()), pixelIndices = IntArray(64 * 64) { 0 })
        val bppTieIco = buildIco(
            listOf(
                IcoEntryInput(64, 64, 8, dib8),
                IcoEntryInput(64, 64, 32, png64),
            ),
        )
        val bppChosen = IcoDecoder.decodeBestFrame(bppTieIco)
        assertTrue(bppChosen is IcoDecodedFrame.EncodedPng)
        assertArrayEquals(png64, (bppChosen as IcoDecodedFrame.EncodedPng).pngBytes)

        // Corrupt 1st candidate falls back cleanly to 2nd valid candidate
        val corruptTopIco = buildIco(
            listOf(
                IcoEntryInput(64, 64, 32, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)),
                IcoEntryInput(32, 32, 32, png32),
            ),
        )
        val fallbackChosen = IcoDecoder.decodeBestFrame(corruptTopIco)
        assertTrue(fallbackChosen is IcoDecodedFrame.EncodedPng)
        assertArrayEquals(png32, (fallbackChosen as IcoDecodedFrame.EncodedPng).pngBytes)
    }

    @Test
    fun decodeBestFrame_handles1_4_8_24BppDibsWithAndMaskAndOobPaletteSafety() {
        // 1 bpp (3x2 odd width tests 4-byte row stride padding & MSB-first bit ordering)
        // Row 0 (top in image, bottom in bottom-up DIB = row 1): [1, 0, 1] -> black, white, black; mask [0, 1, 0] -> opaque, transparent, opaque
        val dib1 = makeDib1Bpp(
            width = 3,
            height = 2,
            color0 = 0xFF000000.toInt(),
            color1 = 0xFFFFFFFF.toInt(),
            xorRowsTopDown = arrayOf(
                intArrayOf(0, 1, 0),
                intArrayOf(1, 0, 1),
            ),
            andRowsTopDown = arrayOf(
                intArrayOf(0, 1, 0),
                intArrayOf(1, 0, 0),
            ),
        )
        val frame1 = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(3, 2, 1, dib1)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(frame1)
        assertEquals(3, frame1!!.width)
        assertEquals(2, frame1.height)
        assertEquals(0xFF000000.toInt(), frame1.argb[0]) // top-left opaque black
        assertEquals(0, frame1.argb[1] ushr 24) // top-middle transparent via AND mask
        assertEquals(0xFF000000.toInt(), frame1.argb[2]) // top-right opaque black
        assertEquals(0, frame1.argb[3] ushr 24) // bottom-left transparent via AND mask
        assertEquals(0xFF000000.toInt(), frame1.argb[4]) // bottom-middle opaque black
        assertEquals(0xFFFFFFFF.toInt(), frame1.argb[5]) // bottom-right opaque white

        // 4 bpp high/low nibble ordering
        val dib4 = makeDib4Bpp(
            width = 2,
            height = 2,
            palette = intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFF00.toInt()),
            indicesTopDown = arrayOf(
                intArrayOf(0, 1),
                intArrayOf(2, 3),
            ),
        )
        val frame4 = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 4, dib4)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(frame4)
        assertEquals(0xFFFF0000.toInt(), frame4!!.argb[0])
        assertEquals(0xFF00FF00.toInt(), frame4.argb[1])
        assertEquals(0xFF0000FF.toInt(), frame4.argb[2])
        assertEquals(0xFFFFFF00.toInt(), frame4.argb[3])

        // 8 bpp with biClrUsed = 2 and OOB index = 5 -> rejected safely without exception
        val oobDib8 = makeDib8Palette(
            width = 2,
            height = 2,
            palette = intArrayOf(0xFF111111.toInt(), 0xFF222222.toInt()),
            pixelIndices = intArrayOf(0, 5, 1, 0),
        )
        assertNull(IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 8, oobDib8)))))

        // 24 bpp BGR + AND mask + padding
        val dib24 = makeDib24Bpp(
            width = 3,
            height = 2,
            pixelsTopDown = arrayOf(
                intArrayOf(0xFF112233.toInt(), 0xFF445566.toInt(), 0xFF778899.toInt()),
                intArrayOf(0xFFAABBCC.toInt(), 0xFFDDEEFF.toInt(), 0xFF010203.toInt()),
            ),
            andRowsTopDown = arrayOf(
                intArrayOf(0, 1, 0),
                intArrayOf(0, 0, 1),
            ),
        )
        val frame24 = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(3, 2, 24, dib24)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(frame24)
        assertEquals(0xFF112233.toInt(), frame24!!.argb[0])
        assertEquals(0, frame24.argb[1] ushr 24)
        assertEquals(0xFF778899.toInt(), frame24.argb[2])
        assertEquals(0xFFAABBCC.toInt(), frame24.argb[3])
        assertEquals(0xFFDDEEFF.toInt(), frame24.argb[4])
        assertEquals(0, frame24.argb[5] ushr 24)
    }

    @Test
    fun decodeBestFrame_handles32BppAlphaQuirkTopDownAndExtendedBitfieldsDibs() {
        // 32-bpp with non-zero embedded alpha ignores AND mask (even if AND mask says transparent)
        val embeddedAlphaDib = makeDib32Rgba(
            width = 2,
            height = 2,
            pixel = 0x80336699.toInt(),
            includeAllTransparentAndMask = true,
            topDown = false,
        )
        val alphaFrame = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 32, embeddedAlphaDib)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(alphaFrame)
        assertEquals(0x80336699.toInt(), alphaFrame!!.argb[0])

        // 32-bpp with ALL-ZERO embedded alpha falls back to 1-bit AND mask
        val zeroAlphaDib = makeDib32Rgba(
            width = 2,
            height = 2,
            pixel = 0x00123456,
            includeAllTransparentAndMask = false,
            andMaskRowsTopDown = arrayOf(
                intArrayOf(0, 1),
                intArrayOf(1, 0),
            ),
        )
        val fallbackFrame = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 32, zeroAlphaDib)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(fallbackFrame)
        assertEquals(0xFF123456.toInt(), fallbackFrame!!.argb[0])
        assertEquals(0, fallbackFrame.argb[1] ushr 24)
        assertEquals(0, fallbackFrame.argb[2] ushr 24)
        assertEquals(0xFF123456.toInt(), fallbackFrame.argb[3])

        // Negative top-down biHeight & 0 -> 256 entry width/height
        val topDownDib = makeDib32TopDownDistinctRows(
            width = 2,
            height = 2,
            topRowColor = 0xFFFF0000.toInt(),
            bottomRowColor = 0xFF0000FF.toInt(),
        )
        val topDownFrame = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 32, topDownDib)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(topDownFrame)
        assertEquals(0xFFFF0000.toInt(), topDownFrame!!.argb[0])
        assertEquals(0xFF0000FF.toInt(), topDownFrame.argb[2])

        // width = 0 -> 256
        val dib256 = makeDib32Rgba(256, 256, 0xFF0A0B0C.toInt())
        val frame256 = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(0, 0, 32, dib256)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(frame256)
        assertEquals(256, frame256!!.width)
        assertEquals(256, frame256.height)

        // Extended biSize in {40, 52, 56, 108, 124} with 32-bpp BI_BITFIELDS (RGBA order custom masks)
        for (biSize in listOf(40, 52, 56, 108, 124)) {
            val bitfieldsDib = makeDib32Bitfields(
                biSize = biSize,
                width = 2,
                height = 2,
                r = 0x11,
                g = 0x22,
                b = 0x33,
                a = if (biSize in setOf(56, 108, 124)) 0xCC else 0x00,
            )
            val bfFrame = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 32, bitfieldsDib)))) as? IcoDecodedFrame.ArgbPixels
            assertNotNull("Expected decode success for biSize=$biSize", bfFrame)
            val expectedAlpha = if (biSize in setOf(56, 108, 124)) 0xCC else 0xFF
            assertEquals((expectedAlpha shl 24) or 0x112233, bfFrame!!.argb[0])
        }
    }

    @Test
    fun decodeBestFrame_rejectsOversizedOver512BeforePixelAllocation() {
        // Entry claims 48x48, but embedded PNG header claims 513x513 -> rejected
        val oversizedPng = ReaderTestFixtures.makeValidPngHeader(513, 513)
        assertNull(IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(48, 48, 32, oversizedPng)))))

        // Entry claims 48x48, but DIB header claims 513x48 (without allocating 513*48 pixels)
        val oversizedDibHeaderOnly = ByteArray(40).apply {
            writeInt32LE(this, 0, 40)
            writeInt32LE(this, 4, 513)
            writeInt32LE(this, 8, 96)
            writeUInt16LE(this, 12, 1)
            writeUInt16LE(this, 14, 32)
        }
        assertNull(IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(48, 48, 32, oversizedDibHeaderOnly)))))
    }

    @Test
    fun decodeBestFrame_rejectsExcessBiClrUsedAndNon32Bitfields_andHandlesSingleHeightZeroAlphaAndNon8BitMasks() {
        // 1. Reject biClrUsed > (1 shl biBitCount) (300 on 8-bpp)
        val excessPaletteDib = ByteArray(40 + 300 * 4 + 4 * 2).apply {
            writeInt32LE(this, 0, 40)
            writeInt32LE(this, 4, 2)
            writeInt32LE(this, 8, 4)
            writeUInt16LE(this, 12, 1)
            writeUInt16LE(this, 14, 8)
            writeInt32LE(this, 32, 300)
        }
        assertNull(IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 8, excessPaletteDib)))))

        // 2. Reject non-32-bpp BI_BITFIELDS (24-bpp)
        val bitfields24Dib = ByteArray(40 + 8 * 2).apply {
            writeInt32LE(this, 0, 40)
            writeInt32LE(this, 4, 2)
            writeInt32LE(this, 8, 4)
            writeUInt16LE(this, 12, 1)
            writeUInt16LE(this, 14, 24)
            writeInt32LE(this, 16, 3) // BI_BITFIELDS
        }
        assertNull(IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 24, bitfields24Dib)))))

        // 3. Single-height DIB (absDibH == entryHeight) + 32-bpp all-zero alpha with NO AND mask promoted to 0xFF opaque
        val singleHeightZeroAlphaNoAnd = ByteArray(40 + 2 * 2 * 4).apply {
            writeInt32LE(this, 0, 40)
            writeInt32LE(this, 4, 2)
            writeInt32LE(this, 8, 2) // single height == entryHeight
            writeUInt16LE(this, 12, 1)
            writeUInt16LE(this, 14, 32)
            for (i in 0 until 4) {
                val off = 40 + i * 4
                this[off] = 0x56
                this[off + 1] = 0x34
                this[off + 2] = 0x12
                this[off + 3] = 0x00 // all-zero alpha
            }
        }
        val singleFrame = IcoDecoder.decodeBestFrame(
            buildIco(listOf(IcoEntryInput(2, 2, 32, singleHeightZeroAlphaNoAnd))),
        ) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(singleFrame)
        assertEquals(2, singleFrame!!.width)
        assertEquals(2, singleFrame.height)
        for (px in singleFrame.argb) {
            assertEquals(0xFF123456.toInt(), px)
        }

        // 4. Non-8-bit BI_BITFIELDS channel scaling: 5-6-5 in 32-bpp container (no alpha mask -> promoted 0xFF)
        val packed565 = (16 shl 11) or (32 shl 5) or 31 // R=16->132, G=32->130, B=31->255
        val dib565 = makeDib32CustomBitfields(
            width = 2,
            height = 2,
            rMask = 0x0000F800L,
            gMask = 0x000007E0L,
            bMask = 0x0000001FL,
            aMask = 0L,
            packedPixel = packed565,
        )
        val frame565 = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 32, dib565)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(frame565)
        assertEquals(0xFF8482FF.toInt(), frame565!!.argb[0])

        // 5. Non-8-bit BI_BITFIELDS channel scaling: 10-10-10-2 in 32-bpp container
        val packed1010102 = (2 shl 30) or (0x3FF shl 20) or (0x200 shl 10) or 0x104 // A=2->170(0xAA), R=255, G=128, B=65
        val dib1010102 = makeDib32CustomBitfields(
            width = 2,
            height = 2,
            rMask = 0x3FF00000L,
            gMask = 0x000FFC00L,
            bMask = 0x000003FFL,
            aMask = 0xC0000000L,
            packedPixel = packed1010102,
        )
        val frame10 = IcoDecoder.decodeBestFrame(buildIco(listOf(IcoEntryInput(2, 2, 32, dib1010102)))) as? IcoDecodedFrame.ArgbPixels
        assertNotNull(frame10)
        assertEquals(0xAAFF8041.toInt(), frame10!!.argb[0])
    }

    private data class IcoEntryInput(
        val width: Int,
        val height: Int,
        val bitCount: Int,
        val payload: ByteArray,
    )

    private fun buildIco(entries: List<IcoEntryInput>): ByteArray {
        val dirSize = 6 + entries.size * 16
        val out = ByteArrayOutputStream()
        // ICONDIR
        out.write(0); out.write(0)
        out.write(1); out.write(0)
        out.write(entries.size and 0xFF); out.write((entries.size ushr 8) and 0xFF)
        var offset = dirSize
        for (entry in entries) {
            out.write(entry.width and 0xFF)
            out.write(entry.height and 0xFF)
            out.write(0)
            out.write(0)
            out.write(1); out.write(0)
            out.write(entry.bitCount and 0xFF); out.write((entry.bitCount ushr 8) and 0xFF)
            writeInt32LEToStream(out, entry.payload.size)
            writeInt32LEToStream(out, offset)
            offset += entry.payload.size
        }
        for (entry in entries) {
            out.write(entry.payload)
        }
        return out.toByteArray()
    }

    private fun makeDib32Rgba(
        width: Int,
        height: Int,
        pixel: Int,
        includeAllTransparentAndMask: Boolean = false,
        andMaskRowsTopDown: Array<IntArray>? = null,
        topDown: Boolean = false,
    ): ByteArray {
        val xorBytes = width * 4 * height
        val andStride = ((width + 31) / 32) * 4
        val hasAnd = includeAllTransparentAndMask || andMaskRowsTopDown != null
        val andBytes = if (hasAnd) andStride * height else 0
        val out = ByteArray(40 + xorBytes + andBytes)
        writeInt32LE(out, 0, 40)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, if (topDown) -(height * 2) else height * 2)
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 32)
        writeInt32LE(out, 16, 0)
        val b = (pixel and 0xFF).toByte()
        val g = ((pixel ushr 8) and 0xFF).toByte()
        val r = ((pixel ushr 16) and 0xFF).toByte()
        val a = ((pixel ushr 24) and 0xFF).toByte()
        for (i in 0 until width * height) {
            val off = 40 + i * 4
            out[off] = b; out[off + 1] = g; out[off + 2] = r; out[off + 3] = a
        }
        if (includeAllTransparentAndMask) {
            for (i in 40 + xorBytes until out.size) {
                out[i] = 0xFF.toByte()
            }
        } else if (andMaskRowsTopDown != null) {
            writeAndMask(out, 40 + xorBytes, width, height, andMaskRowsTopDown, topDown)
        }
        return out
    }

    private fun makeDib32TopDownDistinctRows(
        width: Int,
        height: Int,
        topRowColor: Int,
        bottomRowColor: Int,
    ): ByteArray {
        val out = ByteArray(40 + width * height * 4)
        writeInt32LE(out, 0, 40)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, -(height * 2))
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 32)
        for (r in 0 until height) {
            val col = if (r == 0) topRowColor else bottomRowColor
            for (x in 0 until width) {
                val off = 40 + (r * width + x) * 4
                out[off] = (col and 0xFF).toByte()
                out[off + 1] = ((col ushr 8) and 0xFF).toByte()
                out[off + 2] = ((col ushr 16) and 0xFF).toByte()
                out[off + 3] = ((col ushr 24) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun makeDib32Bitfields(
        biSize: Int,
        width: Int,
        height: Int,
        r: Int,
        g: Int,
        b: Int,
        a: Int,
    ): ByteArray {
        val extraMasks = if (biSize == 40) 12 else 0
        val xorOffset = biSize + extraMasks
        val out = ByteArray(xorOffset + width * height * 4)
        writeInt32LE(out, 0, biSize)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, height * 2)
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 32)
        writeInt32LE(out, 16, 3) // BI_BITFIELDS
        // Use RGBA big-endian-style masks (distinct from BGRA default!) to verify masks are respected
        writeInt32LE(out, 40, 0x000000FF) // R in low byte
        writeInt32LE(out, 44, 0x0000FF00) // G in byte 1
        writeInt32LE(out, 48, 0x00FF0000) // B in byte 2
        if (biSize in setOf(56, 108, 124)) {
            writeInt32LE(out, 52, 0xFF000000.toInt()) // A in byte 3
        }
        val packed = (r and 0xFF) or ((g and 0xFF) shl 8) or ((b and 0xFF) shl 16) or ((a and 0xFF) shl 24)
        for (i in 0 until width * height) {
            writeInt32LE(out, xorOffset + i * 4, packed)
        }
        return out
    }

    private fun makeDib32CustomBitfields(
        width: Int,
        height: Int,
        rMask: Long,
        gMask: Long,
        bMask: Long,
        aMask: Long,
        packedPixel: Int,
    ): ByteArray {
        val biSize = 56
        val out = ByteArray(biSize + width * height * 4)
        writeInt32LE(out, 0, biSize)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, height * 2)
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 32)
        writeInt32LE(out, 16, 3) // BI_BITFIELDS
        writeInt32LE(out, 40, rMask.toInt())
        writeInt32LE(out, 44, gMask.toInt())
        writeInt32LE(out, 48, bMask.toInt())
        writeInt32LE(out, 52, aMask.toInt())
        for (i in 0 until width * height) {
            writeInt32LE(out, biSize + i * 4, packedPixel)
        }
        return out
    }

    private fun makeDib24Bpp(
        width: Int,
        height: Int,
        pixelsTopDown: Array<IntArray>,
        andRowsTopDown: Array<IntArray>,
    ): ByteArray {
        val xorStride = ((width * 24 + 31) / 32) * 4
        val andStride = ((width + 31) / 32) * 4
        val xorOffset = 40
        val andOffset = xorOffset + xorStride * height
        val out = ByteArray(andOffset + andStride * height)
        writeInt32LE(out, 0, 40)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, height * 2)
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 24)
        for (r in 0 until height) {
            val y = height - 1 - r
            val rowOff = xorOffset + r * xorStride
            for (x in 0 until width) {
                val p = pixelsTopDown[y][x]
                out[rowOff + x * 3] = (p and 0xFF).toByte()
                out[rowOff + x * 3 + 1] = ((p ushr 8) and 0xFF).toByte()
                out[rowOff + x * 3 + 2] = ((p ushr 16) and 0xFF).toByte()
            }
        }
        writeAndMask(out, andOffset, width, height, andRowsTopDown, topDown = false)
        return out
    }

    private fun makeDib8Palette(
        width: Int,
        height: Int,
        palette: IntArray,
        pixelIndices: IntArray,
    ): ByteArray {
        val xorStride = ((width * 8 + 31) / 32) * 4
        val paletteBytes = palette.size * 4
        val xorOffset = 40 + paletteBytes
        val out = ByteArray(xorOffset + xorStride * height)
        writeInt32LE(out, 0, 40)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, height * 2)
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 8)
        writeInt32LE(out, 32, palette.size)
        for (i in palette.indices) {
            val c = palette[i]
            val p = 40 + i * 4
            out[p] = (c and 0xFF).toByte()
            out[p + 1] = ((c ushr 8) and 0xFF).toByte()
            out[p + 2] = ((c ushr 16) and 0xFF).toByte()
        }
        for (r in 0 until height) {
            val y = height - 1 - r
            for (x in 0 until width) {
                out[xorOffset + r * xorStride + x] = pixelIndices[y * width + x].toByte()
            }
        }
        return out
    }

    private fun makeDib4Bpp(
        width: Int,
        height: Int,
        palette: IntArray,
        indicesTopDown: Array<IntArray>,
    ): ByteArray {
        val xorStride = ((width * 4 + 31) / 32) * 4
        val paletteOffset = 40
        val xorOffset = paletteOffset + 16 * 4
        val out = ByteArray(xorOffset + xorStride * height)
        writeInt32LE(out, 0, 40)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, height * 2)
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 4)
        for (i in palette.indices) {
            val c = palette[i]
            val p = paletteOffset + i * 4
            out[p] = (c and 0xFF).toByte()
            out[p + 1] = ((c ushr 8) and 0xFF).toByte()
            out[p + 2] = ((c ushr 16) and 0xFF).toByte()
        }
        for (r in 0 until height) {
            val y = height - 1 - r
            val rowOff = xorOffset + r * xorStride
            for (x in 0 until width) {
                val idx = indicesTopDown[y][x] and 0x0F
                val bOff = rowOff + (x ushr 1)
                val cur = out[bOff].toInt() and 0xFF
                out[bOff] = if ((x and 1) == 0) {
                    ((idx shl 4) or (cur and 0x0F)).toByte()
                } else {
                    ((cur and 0xF0) or idx).toByte()
                }
            }
        }
        return out
    }

    private fun makeDib1Bpp(
        width: Int,
        height: Int,
        color0: Int,
        color1: Int,
        xorRowsTopDown: Array<IntArray>,
        andRowsTopDown: Array<IntArray>,
    ): ByteArray {
        val xorStride = ((width + 31) / 32) * 4
        val andStride = ((width + 31) / 32) * 4
        val paletteOffset = 40
        val xorOffset = paletteOffset + 8
        val andOffset = xorOffset + xorStride * height
        val out = ByteArray(andOffset + andStride * height)
        writeInt32LE(out, 0, 40)
        writeInt32LE(out, 4, width)
        writeInt32LE(out, 8, height * 2)
        writeUInt16LE(out, 12, 1)
        writeUInt16LE(out, 14, 1)
        for ((i, c) in listOf(color0, color1).withIndex()) {
            val p = paletteOffset + i * 4
            out[p] = (c and 0xFF).toByte()
            out[p + 1] = ((c ushr 8) and 0xFF).toByte()
            out[p + 2] = ((c ushr 16) and 0xFF).toByte()
        }
        for (r in 0 until height) {
            val y = height - 1 - r
            val rowOff = xorOffset + r * xorStride
            for (x in 0 until width) {
                if (xorRowsTopDown[y][x] == 1) {
                    val bOff = rowOff + (x ushr 3)
                    out[bOff] = ((out[bOff].toInt() and 0xFF) or (1 shl (7 - (x and 7)))).toByte()
                }
            }
        }
        writeAndMask(out, andOffset, width, height, andRowsTopDown, topDown = false)
        return out
    }

    private fun writeAndMask(
        out: ByteArray,
        andOffset: Int,
        width: Int,
        height: Int,
        andRowsTopDown: Array<IntArray>,
        topDown: Boolean,
    ) {
        val andStride = ((width + 31) / 32) * 4
        for (r in 0 until height) {
            val y = if (topDown) r else (height - 1 - r)
            val rowOff = andOffset + r * andStride
            for (x in 0 until width) {
                if (andRowsTopDown[y][x] == 1) {
                    val bOff = rowOff + (x ushr 3)
                    out[bOff] = ((out[bOff].toInt() and 0xFF) or (1 shl (7 - (x and 7)))).toByte()
                }
            }
        }
    }

    private fun writeUInt16LE(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun writeInt32LE(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        b[o + 2] = ((v ushr 16) and 0xFF).toByte()
        b[o + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun writeInt32LEToStream(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }
}
