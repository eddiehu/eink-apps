package com.epod.podcasts.data

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Zero-GMS, pure-Kotlin binary chapter parser for downloaded podcast audio files:
 * 1. MP3 ID3v2.3 & ID3v2.4 `CHAP` frames (`TIT2` title + `WXXX`/`WOAR` URL sub-frames)
 * 2. MP4/M4A ISO BMFF `chpl` chapter boxes (`moov -> udta -> chpl`, v0 & v1)
 *
 * Uses random-access seeking so multi-hundred-MB `.audio` files are inspected in <2 ms
 * without allocating audio payload buffers on the heap.
 */
object BinaryMediaChapterParser {

    fun parseFile(episodeUuid: String, file: File): List<ChapterEntity> {
        if (!file.exists() || file.length() < 12L) return emptyList()
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                parseSource(episodeUuid, RandomAccessFileByteSource(raf))
            }
        }.getOrDefault(emptyList())
    }

    fun parseBytes(episodeUuid: String, bytes: ByteArray): List<ChapterEntity> {
        if (bytes.size < 12) return emptyList()
        return runCatching {
            parseSource(episodeUuid, ByteArrayByteSource(bytes))
        }.getOrDefault(emptyList())
    }

    private fun parseSource(episodeUuid: String, source: SeekableByteSource): List<ChapterEntity> {
        if (source.length < 10L) return emptyList()
        val magic = source.readBytesAt(0L, minOf(12L, source.length).toInt())

        // 1. Check ID3v2 header ("ID3")
        if (magic.size >= 10 &&
            magic[0] == 'I'.code.toByte() &&
            magic[1] == 'D'.code.toByte() &&
            magic[2] == '3'.code.toByte()
        ) {
            val id3Chapters = parseId3v2Chapters(episodeUuid, source)
            if (id3Chapters.isNotEmpty()) return id3Chapters
        }

        // 2. Check ISO BMFF / MP4 / M4A ("ftyp", "moov", "styp", "free", "mdat")
        if (magic.size >= 8) {
            val boxType = String(magic, 4, 4, StandardCharsets.US_ASCII)
            if (boxType in MP4_TOP_LEVEL_TYPES) {
                val mp4Chapters = parseMp4ChplChapters(episodeUuid, source)
                if (mp4Chapters.isNotEmpty()) return mp4Chapters
            }
        }

        return emptyList()
    }

    // =========================================================================
    // MP3 ID3v2.3 / ID3v2.4 CHAP Parser
    // =========================================================================

    private fun parseId3v2Chapters(
        episodeUuid: String,
        source: SeekableByteSource,
    ): List<ChapterEntity> {
        val header = source.readBytesAt(0L, 10)
        val majorVersion = header[3].toInt() and 0xFF
        if (majorVersion != 3 && majorVersion != 4) return emptyList()

        val flags = header[5].toInt() and 0xFF
        val tagBodySize = decodeSynchsafeInt(header, 6)
        if (tagBodySize <= 0) return emptyList()

        val tagEnd = minOf(10L + tagBodySize.toLong(), source.length)
        var cursor = 10L

        // Skip optional ID3v2 extended header if flag bit 6 (0x40) is set
        if ((flags and 0x40) != 0 && cursor + 4L <= tagEnd) {
            val extSizeBytes = source.readBytesAt(cursor, 4)
            val extSize = if (majorVersion == 4) {
                decodeSynchsafeInt(extSizeBytes, 0)
            } else {
                4 + readUint32Be(extSizeBytes, 0).toInt()
            }
            if (extSize > 0) {
                cursor += extSize.toLong()
            }
        }

        data class RawChap(
            val startTimeMs: Long,
            val endTimeMs: Long?,
            val title: String,
            val url: String?,
        )

        val rawChapters = mutableListOf<RawChap>()

        while (cursor + 10L <= tagEnd) {
            val frameHeader = source.readBytesAt(cursor, 10)
            if (frameHeader[0] == 0.toByte()) {
                // Reached ID3 padding
                break
            }
            val frameId = String(frameHeader, 0, 4, StandardCharsets.ISO_8859_1)
            val frameSize = if (majorVersion == 4) {
                decodeSynchsafeInt(frameHeader, 4).toLong()
            } else {
                readUint32Be(frameHeader, 4)
            }
            if (frameSize <= 0L || cursor + 10L + frameSize > tagEnd) {
                break
            }

            val payloadStart = cursor + 10L
            if (frameId == "CHAP" && frameSize <= MAX_SINGLE_FRAME_BYTES) {
                val payload = source.readBytesAt(payloadStart, frameSize.toInt())
                parseSingleChapPayload(payload, majorVersion)?.let { chap ->
                    rawChapters.add(RawChap(chap.first, chap.second, chap.third, chap.fourth))
                }
            }
            cursor += 10L + frameSize
        }

        if (rawChapters.isEmpty()) return emptyList()

        return rawChapters
            .sortedBy { it.startTimeMs }
            .mapIndexed { idx, raw ->
                ChapterEntity(
                    episodeUuid = episodeUuid,
                    chapterIndex = idx,
                    startTimeMs = raw.startTimeMs,
                    endTimeMs = raw.endTimeMs,
                    title = raw.title.ifBlank { "Chapter ${idx + 1}" },
                    url = raw.url,
                    source = ChapterSource.EMBEDDED_ID3,
                )
            }
    }

    private data class Quad(
        val first: Long,
        val second: Long?,
        val third: String,
        val fourth: String?,
    )

    private fun parseSingleChapPayload(payload: ByteArray, majorVersion: Int): Quad? {
        // Null-terminated Element ID (ISO-8859-1) + 16 bytes (startTime, endTime, startOffset, endOffset)
        var nullPos = -1
        for (i in payload.indices) {
            if (payload[i] == 0.toByte()) {
                nullPos = i
                break
            }
        }
        if (nullPos < 0 || nullPos + 1 + 16 > payload.size) return null

        val timesOffset = nullPos + 1
        val startTimeRaw = readUint32Be(payload, timesOffset)
        if (startTimeRaw == 0xFFFF_FFFFL) return null
        val endTimeRaw = readUint32Be(payload, timesOffset + 4)
        val endTimeMs = if (endTimeRaw == 0xFFFF_FFFFL || endTimeRaw < startTimeRaw) null else endTimeRaw

        var subCursor = timesOffset + 16
        var title = ""
        var url: String? = null

        while (subCursor + 10 <= payload.size) {
            if (payload[subCursor] == 0.toByte()) break
            val subId = String(payload, subCursor, 4, StandardCharsets.ISO_8859_1)
            val subSize = if (majorVersion == 4) {
                decodeSynchsafeInt(payload, subCursor + 4).toLong()
            } else {
                readUint32Be(payload, subCursor + 4)
            }
            if (subSize <= 0L || subCursor + 10 + subSize.toInt() > payload.size) break

            val subStart = subCursor + 10
            val subLen = subSize.toInt()
            when (subId) {
                "TIT2" -> {
                    title = decodeId3TextFrame(payload, subStart, subLen)
                }
                "WXXX" -> {
                    url = decodeId3WxxxFrame(payload, subStart, subLen)
                }
                "WOAR", "WPAY", "WOAF", "WORS" -> {
                    if (url == null) {
                        url = String(payload, subStart, subLen, StandardCharsets.ISO_8859_1)
                            .trim { it <= ' ' || it == '\u0000' }
                            .takeIf { it.isNotBlank() }
                    }
                }
            }
            subCursor += 10 + subLen
        }

        return Quad(startTimeRaw, endTimeMs, title, url)
    }

    private fun decodeId3TextFrame(data: ByteArray, offset: Int, length: Int): String {
        if (length <= 1) return ""
        val encoding = data[offset].toInt() and 0xFF
        val textOffset = offset + 1
        val textLen = length - 1
        val charset: Charset = when (encoding) {
            0 -> StandardCharsets.ISO_8859_1
            1 -> StandardCharsets.UTF_16
            2 -> StandardCharsets.UTF_16BE
            3 -> StandardCharsets.UTF_8
            else -> StandardCharsets.UTF_8
        }
        return String(data, textOffset, textLen, charset)
            .trimEnd('\u0000')
            .trim()
    }

    private fun decodeId3WxxxFrame(data: ByteArray, offset: Int, length: Int): String? {
        if (length <= 2) return null
        val encoding = data[offset].toInt() and 0xFF
        var pos = offset + 1
        val end = offset + length

        // Skip null-terminated description according to encoding width (1 byte for 0/3, 2 bytes for 1/2)
        if (encoding == 1 || encoding == 2) {
            while (pos + 1 < end) {
                if (data[pos] == 0.toByte() && data[pos + 1] == 0.toByte()) {
                    pos += 2
                    break
                }
                pos += 2
            }
        } else {
            while (pos < end) {
                if (data[pos] == 0.toByte()) {
                    pos += 1
                    break
                }
                pos += 1
            }
        }
        if (pos >= end) return null
        return String(data, pos, end - pos, StandardCharsets.ISO_8859_1)
            .trimEnd('\u0000')
            .trim()
            .takeIf { it.isNotBlank() }
    }

    // =========================================================================
    // MP4 / M4A `chpl` Chapter Box Parser
    // =========================================================================

    private fun parseMp4ChplChapters(
        episodeUuid: String,
        source: SeekableByteSource,
    ): List<ChapterEntity> {
        val chplPayload = findMp4BoxPayload(source, 0L, source.length, targetType = "chpl")
            ?: return emptyList()
        return decodeChplBox(episodeUuid, chplPayload)
    }

    private fun findMp4BoxPayload(
        source: SeekableByteSource,
        rangeStart: Long,
        rangeEnd: Long,
        targetType: String,
    ): ByteArray? {
        var pos = rangeStart
        while (pos + 8L <= rangeEnd) {
            val header = source.readBytesAt(pos, 8)
            val size32 = readUint32Be(header, 0)
            val type = String(header, 4, 4, StandardCharsets.ISO_8859_1)

            var headerSize = 8L
            val boxSize: Long = when (size32) {
                0L -> rangeEnd - pos
                1L -> {
                    if (pos + 16L > rangeEnd) return null
                    headerSize = 16L
                    val ext = source.readBytesAt(pos + 8L, 8)
                    readInt64Be(ext, 0)
                }
                else -> size32
            }

            if (boxSize < headerSize || pos + boxSize > rangeEnd) {
                return null
            }

            val payloadStart = pos + headerSize
            val payloadEnd = pos + boxSize
            val payloadLen = payloadEnd - payloadStart

            if (type == targetType && payloadLen in 1..MAX_SINGLE_FRAME_BYTES) {
                return source.readBytesAt(payloadStart, payloadLen.toInt())
            }

            if (type in MP4_CONTAINER_TYPES) {
                // `meta` is a FullBox (4-byte version/flags header before child boxes)
                val childStart = if (type == "meta") payloadStart + 4L else payloadStart
                if (childStart < payloadEnd) {
                    val found = findMp4BoxPayload(source, childStart, payloadEnd, targetType)
                    if (found != null) return found
                }
            }

            pos += boxSize
        }
        return null
    }

    private fun decodeChplBox(episodeUuid: String, payload: ByteArray): List<ChapterEntity> {
        // FullBox: version (1B) + flags (3B)
        // In Nero/FFmpeg v1: reserved (4B) + chapterCount (1B, or 4B if byte 8 == 0 and payload has 4B count)
        // In v0: reserved (1B) + chapterCount (4B big-endian, or 1B)
        if (payload.size < 9) return emptyList()
        val version = payload[0].toInt() and 0xFF

        var cursor: Int
        val count: Int
        if (version >= 1) {
            if (payload.size < 9) return emptyList()
            // 1 (version) + 3 (flags) + 4 (reserved) + 1 (count) = 9 bytes
            count = payload[8].toInt() and 0xFF
            cursor = 9
        } else {
            // Version 0: 1 (version) + 3 (flags) + 1 (reserved) + 4 (uint32 count) = 9 bytes
            count = readUint32Be(payload, 5).toInt()
            cursor = 9
        }

        if (count <= 0) return emptyList()

        data class RawMp4Chap(val startTimeMs: Long, val title: String)
        val parsed = mutableListOf<RawMp4Chap>()

        for (i in 0 until count) {
            if (cursor + 9 > payload.size) break
            val rawTimestamp = readInt64Be(payload, cursor)
            cursor += 8
            val titleLen = payload[cursor].toInt() and 0xFF
            cursor += 1
            if (cursor + titleLen > payload.size) break

            val title = String(payload, cursor, titleLen, StandardCharsets.UTF_8).trim()
            cursor += titleLen

            // Nero `chpl` timestamps are in 100-nanosecond (10^-7 s) units -> divide by 10,000 for ms
            val startTimeMs = (rawTimestamp / 10_000L).coerceAtLeast(0L)
            parsed.add(RawMp4Chap(startTimeMs = startTimeMs, title = title))
        }

        if (parsed.isEmpty()) return emptyList()

        val sorted = parsed.sortedBy { it.startTimeMs }
        return sorted.mapIndexed { idx, item ->
            val nextStart = sorted.getOrNull(idx + 1)?.startTimeMs
            ChapterEntity(
                episodeUuid = episodeUuid,
                chapterIndex = idx,
                startTimeMs = item.startTimeMs,
                endTimeMs = nextStart,
                title = item.title.ifBlank { "Chapter ${idx + 1}" },
                url = null,
                source = ChapterSource.EMBEDDED_MP4,
            )
        }
    }

    // =========================================================================
    // Low-level Binary Helpers
    // =========================================================================

    private fun decodeSynchsafeInt(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)
    }

    private fun readUint32Be(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 3].toLong() and 0xFFL)
    }

    private fun readInt64Be(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFFL) shl 56) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 48) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 40) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 32) or
            ((bytes[offset + 4].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 5].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 6].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 7].toLong() and 0xFFL)
    }

    private interface SeekableByteSource {
        val length: Long
        fun readBytesAt(position: Long, count: Int): ByteArray
    }

    private class RandomAccessFileByteSource(
        private val raf: RandomAccessFile,
    ) : SeekableByteSource {
        override val length: Long = raf.length()

        override fun readBytesAt(position: Long, count: Int): ByteArray {
            val safeCount = minOf(count.toLong(), (length - position).coerceAtLeast(0L)).toInt()
            val out = ByteArray(safeCount)
            if (safeCount > 0) {
                raf.seek(position)
                raf.readFully(out)
            }
            return out
        }
    }

    private class ByteArrayByteSource(
        private val data: ByteArray,
    ) : SeekableByteSource {
        override val length: Long = data.size.toLong()

        override fun readBytesAt(position: Long, count: Int): ByteArray {
            val start = position.toInt().coerceIn(0, data.size)
            val end = (start + count).coerceIn(start, data.size)
            return data.copyOfRange(start, end)
        }
    }

    private val MP4_TOP_LEVEL_TYPES = setOf("ftyp", "moov", "styp", "free", "skip", "mdat", "wide")
    private val MP4_CONTAINER_TYPES = setOf("moov", "udta", "meta", "trak", "mdia", "minf", "stbl")
    private const val MAX_SINGLE_FRAME_BYTES = 2L * 1024L * 1024L
}
