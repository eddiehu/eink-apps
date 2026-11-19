package com.epod.eink.artwork

import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Lightweight zero-allocation raster header parser (PNG, GIF, JPEG SOF0..SOF15, WebP VP8/VP8L/VP8X).
 */
object ImageHeaderSniffer {
    private const val FAST_HEADER_BYTES = 4_096L
    private const val JPEG_HEADER_BYTES = 65_536L

    fun sniffFile(file: File): Pair<Int, Int>? = runCatching {
        val fileLen = file.length()
        if (!file.exists() || fileLen < 10L) return null
        file.inputStream().use { input ->
            val fastCap = minOf(fileLen, FAST_HEADER_BYTES).toInt()
            val fastHeader = ByteArray(fastCap)
            var readLen = readUpTo(input, fastHeader, offset = 0, maxCount = fastCap)
            sniffBytes(fastHeader, readLen)?.let { return@use it }

            val isJpeg = readLen >= 2 &&
                (fastHeader[0].toInt() and 0xFF) == 0xFF &&
                (fastHeader[1].toInt() and 0xFF) == 0xD8
            if (!isJpeg || fileLen <= fastCap) return@use null

            val fullCap = minOf(fileLen, JPEG_HEADER_BYTES).toInt()
            val fullHeader = fastHeader.copyOf(fullCap)
            readLen += readUpTo(input, fullHeader, offset = readLen, maxCount = fullCap - readLen)
            sniffBytes(fullHeader, readLen)
        }
    }.getOrNull()

    private fun readUpTo(input: InputStream, dst: ByteArray, offset: Int, maxCount: Int): Int {
        var total = 0
        while (total < maxCount) {
            val r = input.read(dst, offset + total, maxCount - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    fun sniffBytes(bytes: ByteArray, length: Int = bytes.size): Pair<Int, Int>? {
        val cap = minOf(length, bytes.size)
        if (cap < 10) return null

        // PNG
        if (cap >= 24 &&
            (bytes[0].toInt() and 0xFF) == 0x89 &&
            bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() &&
            bytes[3] == 'G'.code.toByte()
        ) {
            val w = readInt32BE(bytes, 16)
            val h = readInt32BE(bytes, 20)
            if (w > 0 && h > 0) return w to h
        }

        // GIF
        if (bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte()
        ) {
            val w = readUInt16LE(bytes, 6)
            val h = readUInt16LE(bytes, 8)
            if (w > 0 && h > 0) return w to h
        }

        // JPEG
        if ((bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xD8) {
            var pos = 2
            while (pos + 8 < cap) {
                if ((bytes[pos].toInt() and 0xFF) != 0xFF) {
                    pos++
                    continue
                }
                while (pos < cap && (bytes[pos].toInt() and 0xFF) == 0xFF) {
                    pos++
                }
                if (pos >= cap) break
                val marker = bytes[pos].toInt() and 0xFF
                pos++
                if (marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7 || marker == 0x01) {
                    continue
                }
                if (pos + 2 > cap) break
                val segLen = readUInt16BE(bytes, pos)
                if (segLen < 2) break
                if (marker in listOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)) {
                    if (pos + 7 <= cap) {
                        val h = readUInt16BE(bytes, pos + 3)
                        val w = readUInt16BE(bytes, pos + 5)
                        if (w > 0 && h > 0) return w to h
                    }
                    break
                }
                pos += segLen
            }
        }

        // WebP
        if (cap >= 30 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            val chunk = String(bytes, 12, 4, StandardCharsets.US_ASCII)
            when (chunk) {
                "VP8X" -> {
                    val w = 1 + ((bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or ((bytes[26].toInt() and 0xFF) shl 16))
                    val h = 1 + ((bytes[27].toInt() and 0xFF) or ((bytes[28].toInt() and 0xFF) shl 8) or ((bytes[29].toInt() and 0xFF) shl 16))
                    if (w > 0 && h > 0) return w to h
                }
                "VP8 " -> {
                    val w = readUInt16LE(bytes, 26) and 0x3FFF
                    val h = readUInt16LE(bytes, 28) and 0x3FFF
                    if (w > 0 && h > 0) return w to h
                }
                "VP8L" -> {
                    val b0 = bytes[21].toInt() and 0xFF
                    val b1 = bytes[22].toInt() and 0xFF
                    val b2 = bytes[23].toInt() and 0xFF
                    val b3 = bytes[24].toInt() and 0xFF
                    val w = 1 + (b0 or ((b1 and 0x3F) shl 8))
                    val h = 1 + ((b1 ushr 6) or (b2 shl 2) or ((b3 and 0x0F) shl 10))
                    if (w > 0 && h > 0) return w to h
                }
            }
        }

        return null
    }

    private fun readInt32BE(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)

    private fun readUInt16BE(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun readUInt16LE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
}
