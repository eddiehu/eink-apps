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
 * Uses random-access seeking so multi-hundred-MB `.audio` files and embedded `APIC` chapter art
 * are inspected in <2 ms without allocating audio or image payload buffers on the heap.
 */
object BinaryMediaChapterParser {

    internal data class RawChapter(
        val startTimeMs: Long,
        val endTimeMs: Long?,
        val title: String,
        val url: String?,
    )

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
        if (header.size < 10) return emptyList()
        val majorVersion = header[3].toInt() and 0xFF
        if (majorVersion != 3 && majorVersion != 4) return emptyList()

        val flags = header[5].toInt() and 0xFF
        val tagBodySize = decodeSynchsafeInt(header, 6)
        if (tagBodySize <= 0) return emptyList()

        val tagEnd = minOf(10L + tagBodySize.toLong(), source.length)
        var cursor = 10L

        // Skip optional ID3v2 extended header if flag bit 6 (0x40) is set
        if ((flags and 0x40) != 0 && tagEnd - cursor >= 4L) {
            val extSizeBytes = source.readBytesAt(cursor, 4)
            if (extSizeBytes.size < 4) return emptyList()
            val extTotal: Long = if (majorVersion == 4) {
                decodeSynchsafeInt(extSizeBytes, 0).toLong()
            } else {
                4L + readUint32Be(extSizeBytes, 0)
            }
            if (extTotal < 4L || extTotal > (tagEnd - cursor)) {
                return emptyList()
            }
            cursor += extTotal
        }

        val rawChapters = mutableListOf<RawChapter>()
        val stepCounter = IntArray(1)

        while (tagEnd - cursor >= 10L) {
            if (++stepCounter[0] > MAX_CONTAINER_SCAN_STEPS) break
            val frameHeader = source.readBytesAt(cursor, 10)
            if (frameHeader.size < 10 || frameHeader[0] == 0.toByte()) {
                // Reached ID3 padding
                break
            }
            val frameId = String(frameHeader, 0, 4, StandardCharsets.ISO_8859_1)
            val frameSize = if (majorVersion == 4) {
                decodeSynchsafeInt(frameHeader, 4).toLong()
            } else {
                readUint32Be(frameHeader, 4)
            }
            val remainingTagBytes = tagEnd - cursor - 10L
            if (frameSize <= 0L || frameSize > remainingTagBytes) {
                break
            }

            val payloadStart = cursor + 10L
            if (frameId == "CHAP" && frameSize <= MAX_CHAP_FRAME_BYTES) {
                parseSingleChapPayload(
                    source = source,
                    payloadStart = payloadStart,
                    frameSize = frameSize,
                    majorVersion = majorVersion,
                    stepCounter = stepCounter,
                )?.let(rawChapters::add)
                if (rawChapters.size >= ChapterExtractor.MAX_CHAPTER_COUNT) {
                    break
                }
            }
            cursor += 10L + frameSize
        }

        if (rawChapters.isEmpty()) return emptyList()

        return rawChapters
            .sortedBy { it.startTimeMs }
            .take(ChapterExtractor.MAX_CHAPTER_COUNT)
            .mapIndexed { idx, raw ->
                ChapterEntity(
                    episodeUuid = episodeUuid,
                    chapterIndex = idx,
                    startTimeMs = raw.startTimeMs,
                    endTimeMs = raw.endTimeMs,
                    title = raw.title.take(ChapterExtractor.MAX_CHAPTER_TITLE_CHARS).ifBlank { "Chapter ${idx + 1}" },
                    url = raw.url,
                    source = ChapterSource.EMBEDDED_ID3,
                )
            }
    }

    internal fun parseSingleChapPayload(
        payload: ByteArray,
        majorVersion: Int,
        stepCounter: IntArray = IntArray(1),
    ): RawChapter? = parseSingleChapPayload(
        source = ByteArrayByteSource(payload),
        payloadStart = 0L,
        frameSize = payload.size.toLong(),
        majorVersion = majorVersion,
        stepCounter = stepCounter,
    )

    private fun parseSingleChapPayload(
        source: SeekableByteSource,
        payloadStart: Long,
        frameSize: Long,
        majorVersion: Int,
        stepCounter: IntArray,
    ): RawChapter? {
        val frameEnd = payloadStart + frameSize
        if (frameSize < 17L || frameEnd > source.length) return null

        // Null-terminated Element ID (ISO-8859-1) + 16 bytes (startTime, endTime, startOffset, endOffset)
        val probeLen = minOf(frameSize, MAX_CHAP_HEADER_PROBE_BYTES.toLong()).toInt()
        val probe = source.readBytesAt(payloadStart, probeLen)
        var nullPos = -1
        for (i in probe.indices) {
            if (probe[i] == 0.toByte()) {
                nullPos = i
                break
            }
        }
        if (nullPos < 0 || probe.size - nullPos < 17) return null

        val timesOffset = nullPos + 1
        val startTimeRaw = readUint32Be(probe, timesOffset)
        if (startTimeRaw == 0xFFFF_FFFFL) return null
        val endTimeRaw = readUint32Be(probe, timesOffset + 4)
        val endTimeMs = if (endTimeRaw == 0xFFFF_FFFFL || endTimeRaw < startTimeRaw) null else endTimeRaw

        var subCursor = payloadStart + (timesOffset + 16).toLong()
        var title = ""
        var url: String? = null

        while (frameEnd - subCursor >= 10L) {
            if (++stepCounter[0] > MAX_CONTAINER_SCAN_STEPS) break
            val subHeader = source.readBytesAt(subCursor, 10)
            if (subHeader.size < 10 || subHeader[0] == 0.toByte()) break
            val subId = String(subHeader, 0, 4, StandardCharsets.ISO_8859_1)
            val subSize = if (majorVersion == 4) {
                decodeSynchsafeInt(subHeader, 4).toLong()
            } else {
                readUint32Be(subHeader, 4)
            }
            val remaining = frameEnd - subCursor - 10L
            if (subSize <= 0L || subSize > remaining) break

            val subPayloadStart = subCursor + 10L
            when (subId) {
                "TIT2" -> {
                    val readLen = minOf(subSize, MAX_TEXT_SUBFRAME_BYTES.toLong()).toInt()
                    val subBytes = source.readBytesAt(subPayloadStart, readLen)
                    title = decodeId3TextFrame(subBytes, 0, subBytes.size)
                        .take(ChapterExtractor.MAX_CHAPTER_TITLE_CHARS)
                }
                "WXXX" -> {
                    if (subSize <= MAX_TEXT_SUBFRAME_BYTES.toLong()) {
                        val subBytes = source.readBytesAt(subPayloadStart, subSize.toInt())
                        url = decodeId3WxxxFrame(subBytes, 0, subBytes.size)
                            ?.takeIf { it.length <= ChapterExtractor.MAX_CHAPTER_URL_CHARS }
                    } else {
                        url = null
                    }
                }
                "WOAR", "WPAY", "WOAF", "WORS" -> {
                    if (url == null && subSize <= MAX_TEXT_SUBFRAME_BYTES.toLong()) {
                        val subBytes = source.readBytesAt(subPayloadStart, subSize.toInt())
                        url = String(subBytes, 0, subBytes.size, StandardCharsets.ISO_8859_1)
                            .trim { it <= ' ' || it == '\u0000' }
                            .takeIf { it.isNotBlank() && it.length <= ChapterExtractor.MAX_CHAPTER_URL_CHARS }
                    }
                }
                // Non-text sub-frames such as `APIC` chapter artwork are skipped cleanly via `subCursor += 10L + subSize`
            }
            subCursor += 10L + subSize
        }

        return RawChapter(
            startTimeMs = startTimeRaw,
            endTimeMs = endTimeMs,
            title = title,
            url = url,
        )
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
        val stepCounter = IntArray(1)
        val chplPayload = findMp4BoxPayload(
            source = source,
            rangeStart = 0L,
            rangeEnd = source.length,
            targetType = "chpl",
            depth = 0,
            stepCounter = stepCounter,
        ) ?: return emptyList()
        return decodeChplBox(episodeUuid, chplPayload)
    }

    private fun findMp4BoxPayload(
        source: SeekableByteSource,
        rangeStart: Long,
        rangeEnd: Long,
        targetType: String,
        depth: Int,
        stepCounter: IntArray,
    ): ByteArray? {
        if (depth >= MAX_MP4_BOX_DEPTH || rangeStart < 0L || rangeEnd <= rangeStart) {
            return null
        }
        var pos = rangeStart
        while (rangeEnd - pos >= 8L) {
            if (++stepCounter[0] > MAX_CONTAINER_SCAN_STEPS) return null
            val header = source.readBytesAt(pos, 8)
            if (header.size < 8) return null
            val size32 = readUint32Be(header, 0)
            val type = String(header, 4, 4, StandardCharsets.ISO_8859_1)

            var headerSize = 8L
            val remainingRange = rangeEnd - pos
            val boxSize: Long = when (size32) {
                0L -> remainingRange
                1L -> {
                    if (remainingRange < 16L) return null
                    headerSize = 16L
                    val ext = source.readBytesAt(pos + 8L, 8)
                    if (ext.size < 8) return null
                    readInt64Be(ext, 0)
                }
                else -> size32
            }

            if (boxSize < headerSize || boxSize > remainingRange) {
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
                    val found = findMp4BoxPayload(
                        source = source,
                        rangeStart = childStart,
                        rangeEnd = payloadEnd,
                        targetType = targetType,
                        depth = depth + 1,
                        stepCounter = stepCounter,
                    )
                    if (found != null) return found
                }
            }

            pos += boxSize
        }
        return null
    }

    private fun decodeChplBox(episodeUuid: String, payload: ByteArray): List<ChapterEntity> {
        if (payload.size < 9) return emptyList()
        val version = payload[0].toInt() and 0xFF

        var cursor: Int
        val count: Int
        if (version >= 1) {
            // 1 (version) + 3 (flags) + 4 (reserved) + 1 (count) = 9 bytes
            count = payload[8].toInt() and 0xFF
            cursor = 9
        } else {
            // Version 0: 1 (version) + 3 (flags) + 1 (reserved) + 4 (uint32 count) = 9 bytes
            val rawCount = readUint32Be(payload, 5)
            if (rawCount <= 0L) return emptyList()
            count = minOf(rawCount, ChapterExtractor.MAX_CHAPTER_COUNT.toLong()).toInt()
            cursor = 9
        }

        if (count <= 0) return emptyList()

        data class RawMp4Chap(val startTimeMs: Long, val title: String)
        val parsed = mutableListOf<RawMp4Chap>()

        for (i in 0 until count) {
            if (payload.size - cursor < 9) break
            val rawTimestamp = readInt64Be(payload, cursor)
            cursor += 8
            val titleLen = payload[cursor].toInt() and 0xFF
            cursor += 1
            if (payload.size - cursor < titleLen) break

            val title = String(payload, cursor, titleLen, StandardCharsets.UTF_8)
                .trim()
                .take(ChapterExtractor.MAX_CHAPTER_TITLE_CHARS)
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

    internal interface SeekableByteSource {
        val length: Long
        fun readBytesAt(position: Long, count: Int): ByteArray
    }

    private class RandomAccessFileByteSource(
        private val raf: RandomAccessFile,
    ) : SeekableByteSource {
        override val length: Long = raf.length()

        override fun readBytesAt(position: Long, count: Int): ByteArray {
            if (position < 0L || count <= 0) return ByteArray(0)
            val safeCount = minOf(count.toLong(), (length - position).coerceAtLeast(0L)).toInt()
            val out = ByteArray(safeCount)
            if (safeCount > 0) {
                raf.seek(position)
                raf.readFully(out)
            }
            return out
        }
    }

    internal class ByteArrayByteSource(
        private val data: ByteArray,
    ) : SeekableByteSource {
        override val length: Long = data.size.toLong()

        override fun readBytesAt(position: Long, count: Int): ByteArray {
            if (position < 0L || position >= data.size.toLong() || count <= 0) return ByteArray(0)
            val start = position.toInt()
            val end = minOf(start.toLong() + count.toLong(), data.size.toLong()).toInt()
            return data.copyOfRange(start, end)
        }
    }

    private val MP4_TOP_LEVEL_TYPES = setOf("ftyp", "moov", "styp", "free", "skip", "mdat", "wide")
    private val MP4_CONTAINER_TYPES = setOf("moov", "udta", "meta", "trak", "mdia", "minf", "stbl")
    private const val MAX_SINGLE_FRAME_BYTES = 2L * 1024L * 1024L
    private const val MAX_CHAP_FRAME_BYTES = 64L * 1024L * 1024L
    private const val MAX_CHAP_HEADER_PROBE_BYTES = 272
    internal const val MAX_TEXT_SUBFRAME_BYTES = 16 * 1024
    internal const val MAX_MP4_BOX_DEPTH = 16
    internal const val MAX_CONTAINER_SCAN_STEPS = 16_384
}
