package com.epod.reader.data.favicon

import com.epod.eink.artwork.ImageHeaderSniffer
import kotlin.math.abs

sealed interface IcoDecodedFrame {
    data class EncodedPng(val pngBytes: ByteArray) : IcoDecodedFrame {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EncodedPng) return false
            return pngBytes.contentEquals(other.pngBytes)
        }

        override fun hashCode(): Int = pngBytes.contentHashCode()
    }

    data class ArgbPixels(val width: Int, val height: Int, val argb: IntArray) : IcoDecodedFrame {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ArgbPixels) return false
            return width == other.width && height == other.height && argb.contentEquals(other.argb)
        }

        override fun hashCode(): Int {
            var result = width
            result = 31 * result + height
            result = 31 * result + argb.contentHashCode()
            return result
        }
    }
}

/**
 * Pure-Kotlin `.ico` container decoder supporting embedded PNG slices and Windows BMP DIBs
 * (`BITMAPINFOHEADER` `biSize in {40, 52, 56, 108, 124}`, `1/4/8/24/32` bpp, `BI_RGB` +
 * `32`-bpp `BI_BITFIELDS`, top-down/bottom-up rows, and `1`-bit `AND`-mask alpha fallback).
 */
object IcoDecoder {
    const val MAX_FAVICON_SOURCE_PX = 512
    const val DEFAULT_TARGET_SIZE_PX = 64
    private const val MAX_ICO_DIRECTORY_ENTRIES = 64
    private const val MIN_ICO_HEADER_AND_ENTRY_BYTES = 22
    private const val BI_RGB = 0
    private const val BI_BITFIELDS = 3

    private val SUPPORTED_DIB_HEADER_SIZES = setOf(40, 52, 56, 108, 124)
    private val ALPHA_BITFIELDS_DIB_SIZES = setOf(56, 108, 124)
    private val SUPPORTED_BPP = setOf(1, 4, 8, 24, 32)
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(),
        0x50,
        0x4E,
        0x47,
        0x0D,
        0x0A,
        0x1A,
        0x0A,
    )

    private data class ScoredEntry(
        val index: Int,
        val width: Int,
        val height: Int,
        val effectiveBpp: Int,
        val offset: Int,
        val size: Int,
        val bucket: Int,
        val primaryMetric: Int,
        val isSquare: Boolean,
    )

    fun isXmlOrTextMarkupPrefix(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        var pos = 0
        // Skip UTF-8 BOM if present
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            pos = 3
        }
        val limit = minOf(bytes.size, pos + 64)
        while (pos < limit) {
            val b = bytes[pos].toInt() and 0xFF
            if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) {
                pos++
                continue
            }
            return b == '<'.code
        }
        return false
    }

    fun isIcoContainer(bytes: ByteArray): Boolean {
        if (isXmlOrTextMarkupPrefix(bytes)) return false
        if (bytes.size < MIN_ICO_HEADER_AND_ENTRY_BYTES) return false
        val reserved = readUInt16LE(bytes, 0)
        val type = readUInt16LE(bytes, 2)
        val count = readUInt16LE(bytes, 4)
        if (reserved != 0 || type != 1 || count !in 1..MAX_ICO_DIRECTORY_ENTRIES) {
            return false
        }
        val dirEnd = 6 + count * 16
        return dirEnd <= bytes.size
    }

    fun decodeBestFrame(
        bytes: ByteArray,
        targetSizePx: Int = DEFAULT_TARGET_SIZE_PX,
    ): IcoDecodedFrame? {
        if (!isIcoContainer(bytes)) return null
        val count = readUInt16LE(bytes, 4)
        val dirEnd = 6 + count * 16
        val totalLen = bytes.size.toLong()
        val candidates = ArrayList<ScoredEntry>(count)

        for (i in 0 until count) {
            val entryOff = 6 + i * 16
            val width = (bytes[entryOff].toInt() and 0xFF).let { if (it == 0) 256 else it }
            val height = (bytes[entryOff + 1].toInt() and 0xFF).let { if (it == 0) 256 else it }
            val entryBitCount = readUInt16LE(bytes, entryOff + 6)
            val bytesInRes = readUInt32LE(bytes, entryOff + 8)
            val imageOffset = readUInt32LE(bytes, entryOff + 12)

            if (imageOffset < dirEnd.toLong() ||
                bytesInRes <= 0L ||
                imageOffset + bytesInRes > totalLen
            ) {
                continue
            }
            if (width !in 1..MAX_FAVICON_SOURCE_PX || height !in 1..MAX_FAVICON_SOURCE_PX) {
                continue
            }

            val offset = imageOffset.toInt()
            val size = bytesInRes.toInt()
            val effectiveBpp = resolveEffectiveBitDepth(bytes, offset, size, entryBitCount)
            val maxDim = maxOf(width, height)
            val (bucket, primaryMetric) = when {
                maxDim >= targetSizePx -> 0 to maxDim
                maxDim >= 32 -> 1 to -maxDim
                else -> 2 to -maxDim
            }
            candidates.add(
                ScoredEntry(
                    index = i,
                    width = width,
                    height = height,
                    effectiveBpp = effectiveBpp,
                    offset = offset,
                    size = size,
                    bucket = bucket,
                    primaryMetric = primaryMetric,
                    isSquare = width == height,
                ),
            )
        }

        if (candidates.isEmpty()) return null
        candidates.sortWith(
            compareBy<ScoredEntry> { it.bucket }
                .thenBy { it.primaryMetric }
                .thenBy { if (it.isSquare) 0 else 1 }
                .thenByDescending { it.effectiveBpp }
                .thenBy { it.index },
        )

        for (candidate in candidates) {
            decodeEntry(bytes, candidate)?.let { return it }
        }
        return null
    }

    private fun resolveEffectiveBitDepth(
        bytes: ByteArray,
        offset: Int,
        size: Int,
        entryBitCount: Int,
    ): Int {
        if (hasPngMagic(bytes, offset, size)) {
            return 32
        }
        if (entryBitCount > 0) return entryBitCount
        if (size >= 40) {
            val biSize = readInt32LE(bytes, offset)
            if (biSize in SUPPORTED_DIB_HEADER_SIZES) {
                return readUInt16LE(bytes, offset + 14)
            }
        }
        return 0
    }

    private fun hasPngMagic(bytes: ByteArray, offset: Int, size: Int): Boolean {
        if (size < PNG_MAGIC.size || offset + PNG_MAGIC.size > bytes.size) return false
        for (i in PNG_MAGIC.indices) {
            if (bytes[offset + i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    private fun decodeEntry(bytes: ByteArray, entry: ScoredEntry): IcoDecodedFrame? {
        val offset = entry.offset
        val size = entry.size
        if (hasPngMagic(bytes, offset, size)) {
            if (size < 24) return null
            val pngSlice = bytes.copyOfRange(offset, offset + size)
            val dims = ImageHeaderSniffer.sniffBytes(pngSlice) ?: return null
            if (dims.first !in 1..MAX_FAVICON_SOURCE_PX || dims.second !in 1..MAX_FAVICON_SOURCE_PX) {
                return null
            }
            return IcoDecodedFrame.EncodedPng(pngSlice)
        }

        return decodeDibEntry(bytes, offset, size, entry.height)
    }

    private fun decodeDibEntry(
        bytes: ByteArray,
        offset: Int,
        size: Int,
        entryHeight: Int,
    ): IcoDecodedFrame.ArgbPixels? {
        if (size < 40) return null
        val payloadEnd = offset.toLong() + size.toLong()
        val biSize = readInt32LE(bytes, offset)
        if (biSize !in SUPPORTED_DIB_HEADER_SIZES || size.toLong() < biSize.toLong()) {
            return null
        }

        val biWidth = readInt32LE(bytes, offset + 4)
        if (biWidth !in 1..MAX_FAVICON_SOURCE_PX) return null

        val biHeightRaw = readInt32LE(bytes, offset + 8)
        if (biHeightRaw == 0 || biHeightRaw == Int.MIN_VALUE) return null
        val topDown = biHeightRaw < 0
        val absDibH = abs(biHeightRaw.toLong())
        val heightLong = when {
            absDibH == entryHeight.toLong() * 2L -> entryHeight.toLong()
            absDibH == entryHeight.toLong() -> entryHeight.toLong()
            (absDibH and 1L) == 0L -> absDibH / 2L
            else -> absDibH
        }
        if (heightLong !in 1L..MAX_FAVICON_SOURCE_PX.toLong()) return null

        val width = biWidth
        val height = heightLong.toInt()
        val biPlanes = readUInt16LE(bytes, offset + 12)
        if (biPlanes != 1) return null

        val biBitCount = readUInt16LE(bytes, offset + 14)
        if (biBitCount !in SUPPORTED_BPP) return null

        val biCompression = readInt32LE(bytes, offset + 16)
        val isBitfields = when (biCompression) {
            BI_RGB -> false
            BI_BITFIELDS -> if (biBitCount == 32) true else return null
            else -> return null
        }

        val extraBitfieldsBytes = if (isBitfields && biSize == 40) 12 else 0
        if (isBitfields && offset.toLong() + 52L > payloadEnd) return null
        val rMask = if (isBitfields) readUInt32LE(bytes, offset + 40) else 0L
        val gMask = if (isBitfields) readUInt32LE(bytes, offset + 44) else 0L
        val bMask = if (isBitfields) readUInt32LE(bytes, offset + 48) else 0L
        val aMask = if (isBitfields && biSize in ALPHA_BITFIELDS_DIB_SIZES) {
            readUInt32LE(bytes, offset + 52)
        } else {
            0L
        }

        val paletteOffset = offset.toLong() + biSize.toLong() + extraBitfieldsBytes.toLong()
        val palette: IntArray?
        val colorCount: Int
        if (biBitCount <= 8) {
            val maxPaletteEntries = 1 shl biBitCount
            val biClrUsed = readUInt32LE(bytes, offset + 32)
            if (biClrUsed > maxPaletteEntries.toLong()) return null
            colorCount = if (biClrUsed > 0L) biClrUsed.toInt() else maxPaletteEntries
            if (colorCount !in 1..256) return null
            val paletteBytes = colorCount.toLong() * 4L
            if (paletteOffset + paletteBytes > payloadEnd) return null
            palette = IntArray(colorCount) { k ->
                val p = (paletteOffset + k.toLong() * 4L).toInt()
                val b = bytes[p].toInt() and 0xFF
                val g = bytes[p + 1].toInt() and 0xFF
                val r = bytes[p + 2].toInt() and 0xFF
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        } else {
            colorCount = 0
            palette = null
        }

        val xorOffset = paletteOffset + colorCount.toLong() * 4L
        val xorStride = ((width * biBitCount + 31) / 32) * 4
        if (xorOffset + xorStride.toLong() * height.toLong() > payloadEnd) return null

        val argb = IntArray(width * height)
        var hasNonZeroAlpha = false

        for (r in 0 until height) {
            val y = if (topDown) r else (height - 1 - r)
            val rowBase = y * width
            val xorRow = (xorOffset + r.toLong() * xorStride.toLong()).toInt()
            when (biBitCount) {
                32 -> {
                    for (x in 0 until width) {
                        val pxOff = xorRow + x * 4
                        val a: Int
                        val red: Int
                        val green: Int
                        val blue: Int
                        if (isBitfields) {
                            val rawPixel = readUInt32LE(bytes, pxOff)
                            red = extractMaskedChannel(rawPixel, rMask)
                            green = extractMaskedChannel(rawPixel, gMask)
                            blue = extractMaskedChannel(rawPixel, bMask)
                            a = extractMaskedChannel(rawPixel, aMask)
                        } else {
                            blue = bytes[pxOff].toInt() and 0xFF
                            green = bytes[pxOff + 1].toInt() and 0xFF
                            red = bytes[pxOff + 2].toInt() and 0xFF
                            a = bytes[pxOff + 3].toInt() and 0xFF
                        }
                        if (a != 0) hasNonZeroAlpha = true
                        argb[rowBase + x] = (a shl 24) or (red shl 16) or (green shl 8) or blue
                    }
                }
                24 -> {
                    for (x in 0 until width) {
                        val pxOff = xorRow + x * 3
                        val blue = bytes[pxOff].toInt() and 0xFF
                        val green = bytes[pxOff + 1].toInt() and 0xFF
                        val red = bytes[pxOff + 2].toInt() and 0xFF
                        argb[rowBase + x] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
                    }
                }
                8 -> {
                    val pal = palette!!
                    for (x in 0 until width) {
                        val idx = bytes[xorRow + x].toInt() and 0xFF
                        if (idx >= colorCount) return null
                        argb[rowBase + x] = pal[idx]
                    }
                }
                4 -> {
                    val pal = palette!!
                    for (x in 0 until width) {
                        val packed = bytes[xorRow + (x ushr 1)].toInt() and 0xFF
                        val idx = if ((x and 1) == 0) (packed ushr 4) else (packed and 0x0F)
                        if (idx >= colorCount) return null
                        argb[rowBase + x] = pal[idx]
                    }
                }
                1 -> {
                    val pal = palette!!
                    for (x in 0 until width) {
                        val packed = bytes[xorRow + (x ushr 3)].toInt() and 0xFF
                        val idx = (packed ushr (7 - (x and 7))) and 1
                        if (idx >= colorCount) return null
                        argb[rowBase + x] = pal[idx]
                    }
                }
            }
        }

        val andOffset = xorOffset + xorStride.toLong() * height.toLong()
        val andStride = ((width + 31) / 32) * 4
        val hasAndMask = andOffset + andStride.toLong() * height.toLong() <= payloadEnd

        if (biBitCount == 32 && hasNonZeroAlpha) {
            return IcoDecodedFrame.ArgbPixels(width = width, height = height, argb = argb)
        }

        if (hasAndMask) {
            for (r in 0 until height) {
                val y = if (topDown) r else (height - 1 - r)
                val rowBase = y * width
                val andRow = (andOffset + r.toLong() * andStride.toLong()).toInt()
                for (x in 0 until width) {
                    val andByte = bytes[andRow + (x ushr 3)].toInt() and 0xFF
                    val bit = (andByte ushr (7 - (x and 7))) and 1
                    val rgb = argb[rowBase + x] and 0x00FFFFFF
                    argb[rowBase + x] = if (bit == 1) rgb else ((0xFF shl 24) or rgb)
                }
            }
        } else if (biBitCount == 32) {
            for (i in argb.indices) {
                argb[i] = (0xFF shl 24) or (argb[i] and 0x00FFFFFF)
            }
        }

        return IcoDecodedFrame.ArgbPixels(width = width, height = height, argb = argb)
    }

    private fun extractMaskedChannel(pixel: Long, mask: Long): Int {
        if (mask == 0L) return 0
        val shift = java.lang.Long.numberOfTrailingZeros(mask)
        val bits = java.lang.Long.bitCount(mask)
        if (bits <= 0) return 0
        val raw = (pixel and mask) ushr shift
        return when {
            bits == 8 -> raw.toInt() and 0xFF
            bits > 8 -> (raw ushr (bits - 8)).toInt() and 0xFF
            else -> {
                val maxVal = (1 shl bits) - 1
                ((raw.toInt() * 255 + (maxVal / 2)) / maxVal).coerceIn(0, 255)
            }
        }
    }

    internal fun readUInt16LE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    internal fun readInt32LE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    internal fun readUInt32LE(b: ByteArray, o: Int): Long =
        readInt32LE(b, o).toLong() and 0xFFFFFFFFL
}
