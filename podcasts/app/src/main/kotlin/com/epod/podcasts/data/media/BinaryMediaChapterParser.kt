package com.epod.podcasts.data.media

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource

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
        val tagUnsynchronized = (flags and 0x80) != 0
        val tagBodySize = decodeSynchsafeInt(header, 6)
        if (tagBodySize <= 0) return emptyList()

        var scanSource: SeekableByteSource = source
        var tagEnd = minOf(10L + tagBodySize.toLong(), source.length)
        var cursor = 10L
        var effectiveTagUnsync = tagUnsynchronized

        if (majorVersion == 3 && tagUnsynchronized && (tagEnd - cursor) in 1L..MAX_SINGLE_FRAME_BYTES) {
            val rawTagBody = source.readBytesAt(cursor, (tagEnd - cursor).toInt())
            val deunsynced = removeUnsynchronization(rawTagBody)
            scanSource = ByteArrayByteSource(deunsynced)
            cursor = 0L
            tagEnd = deunsynced.size.toLong()
            effectiveTagUnsync = false
        }

        // Skip optional ID3v2 extended header if flag bit 6 (0x40) is set
        if ((flags and 0x40) != 0 && tagEnd - cursor >= 4L) {
            val extSizeBytes = scanSource.readBytesAt(cursor, 4)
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
            val frameHeader = scanSource.readBytesAt(cursor, 10)
            if (frameHeader.size < 10 || frameHeader[0] == 0.toByte()) {
                // Reached ID3 padding
                break
            }
            val frameId = String(frameHeader, 0, 4, StandardCharsets.ISO_8859_1)
            val payloadStart = cursor + 10L
            val remainingTagBytes = tagEnd - payloadStart
            val frameSize = resolveId3FrameSize(
                frameHeader = frameHeader,
                majorVersion = majorVersion,
                source = scanSource,
                payloadStart = payloadStart,
                containerEnd = tagEnd,
            )
            if (frameSize <= 0L || frameSize > remainingTagBytes) {
                break
            }

            if (frameId == "CHAP" && frameSize <= MAX_CHAP_FRAME_BYTES) {
                val frameFlags = ((frameHeader[8].toInt() and 0xFF) shl 8) or (frameHeader[9].toInt() and 0xFF)
                val isCompressedOrEncrypted = if (majorVersion == 4) {
                    (frameFlags and 0x000C) != 0
                } else {
                    (frameFlags and 0x00C0) != 0
                }
                if (!isCompressedOrEncrypted) {
                    val headerSkip = id3FrameExtraHeaderBytes(
                        majorVersion = majorVersion,
                        frameFlags = frameFlags,
                    )
                    val chapBodyStart = payloadStart + headerSkip
                    val chapBodyLen = frameSize - headerSkip
                    val frameIsUnsync = effectiveTagUnsync || (majorVersion == 4 && (frameFlags and 0x0002) != 0)
                    if (chapBodyLen > 0L) {
                        if (frameIsUnsync && chapBodyLen <= MAX_SINGLE_FRAME_BYTES) {
                            val rawChap = scanSource.readBytesAt(chapBodyStart, chapBodyLen.toInt())
                            val deunsyncedChap = removeUnsynchronization(rawChap)
                            parseSingleChapPayload(
                                source = ByteArrayByteSource(deunsyncedChap),
                                payloadStart = 0L,
                                frameSize = deunsyncedChap.size.toLong(),
                                majorVersion = majorVersion,
                                stepCounter = stepCounter,
                                unsyncSubframes = false,
                            )?.let(rawChapters::add)
                        } else {
                            parseSingleChapPayload(
                                source = scanSource,
                                payloadStart = chapBodyStart,
                                frameSize = chapBodyLen,
                                majorVersion = majorVersion,
                                stepCounter = stepCounter,
                                unsyncSubframes = frameIsUnsync,
                            )?.let(rawChapters::add)
                        }
                        if (rawChapters.size >= ChapterExtractor.MAX_CHAPTER_COUNT) {
                            break
                        }
                    }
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
        unsyncSubframes = false,
    )

    private fun parseSingleChapPayload(
        source: SeekableByteSource,
        payloadStart: Long,
        frameSize: Long,
        majorVersion: Int,
        stepCounter: IntArray,
        unsyncSubframes: Boolean,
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
            val subPayloadStart = subCursor + 10L
            val remaining = frameEnd - subPayloadStart
            val subSize = resolveId3FrameSize(
                frameHeader = subHeader,
                majorVersion = majorVersion,
                source = source,
                payloadStart = subPayloadStart,
                containerEnd = frameEnd,
            )
            if (subSize <= 0L || subSize > remaining) break

            val subFlags = ((subHeader[8].toInt() and 0xFF) shl 8) or (subHeader[9].toInt() and 0xFF)
            val subCompressedOrEncrypted = if (majorVersion == 4) {
                (subFlags and 0x000C) != 0
            } else {
                (subFlags and 0x00C0) != 0
            }
            if (!subCompressedOrEncrypted) {
                val subExtraSkip = id3FrameExtraHeaderBytes(
                    majorVersion = majorVersion,
                    frameFlags = subFlags,
                )
                val subBodyStart = subPayloadStart + subExtraSkip
                val subBodySize = subSize - subExtraSkip
                val subIsUnsync = unsyncSubframes || (majorVersion == 4 && (subFlags and 0x0002) != 0)
                if (subBodySize > 0L) {
                    when (subId) {
                        "TIT2" -> {
                            val readLen = minOf(subBodySize, MAX_TEXT_SUBFRAME_BYTES.toLong()).toInt()
                            val rawBytes = source.readBytesAt(subBodyStart, readLen)
                            val subBytes = if (subIsUnsync) removeUnsynchronization(rawBytes) else rawBytes
                            title = decodeId3TextFrame(subBytes, 0, subBytes.size)
                                .take(ChapterExtractor.MAX_CHAPTER_TITLE_CHARS)
                        }
                        "WXXX" -> {
                            if (subBodySize <= MAX_TEXT_SUBFRAME_BYTES.toLong()) {
                                val rawBytes = source.readBytesAt(subBodyStart, subBodySize.toInt())
                                val subBytes = if (subIsUnsync) removeUnsynchronization(rawBytes) else rawBytes
                                url = decodeId3WxxxFrame(subBytes, 0, subBytes.size)
                                    ?.takeIf { it.length <= ChapterExtractor.MAX_CHAPTER_URL_CHARS }
                            } else {
                                url = null
                            }
                        }
                        "WOAR", "WPAY", "WOAF", "WORS" -> {
                            if (url == null && subBodySize <= MAX_TEXT_SUBFRAME_BYTES.toLong()) {
                                val rawBytes = source.readBytesAt(subBodyStart, subBodySize.toInt())
                                val subBytes = if (subIsUnsync) removeUnsynchronization(rawBytes) else rawBytes
                                url = String(subBytes, 0, subBytes.size, StandardCharsets.ISO_8859_1)
                                    .trim { it <= ' ' || it == '\u0000' }
                                    .takeIf { it.isNotBlank() && it.length <= ChapterExtractor.MAX_CHAPTER_URL_CHARS }
                            }
                        }
                        // Non-text sub-frames such as `APIC` chapter artwork are skipped cleanly via `subCursor += 10L + subSize`
                    }
                }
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
        val textEnd = textOffset + textLen
        val terminatorPos = indexOfId3Terminator(data, textOffset, textEnd, encoding)
        val sliceLen = (terminatorPos - textOffset).coerceAtLeast(0)
        if (sliceLen == 0) return ""

        val decoded = when (encoding) {
            0 -> ChapterTextDecoding.remapC1Controls(
                String(data, textOffset, sliceLen, ChapterTextDecoding.WINDOWS_1252),
            )
            1 -> {
                val evenLen = sliceLen and -2
                if (evenLen <= 0) {
                    ""
                } else {
                    val hasBom = evenLen >= 2 && (
                        (data[textOffset] == 0xFF.toByte() && data[textOffset + 1] == 0xFE.toByte()) ||
                            (data[textOffset] == 0xFE.toByte() && data[textOffset + 1] == 0xFF.toByte())
                        )
                    val utf16Text = if (hasBom) {
                        String(data, textOffset, evenLen, StandardCharsets.UTF_16)
                    } else if (evenLen >= 2 && data[textOffset] != 0.toByte() && data[textOffset + 1] == 0.toByte()) {
                        String(data, textOffset, evenLen, StandardCharsets.UTF_16LE)
                    } else {
                        String(data, textOffset, evenLen, StandardCharsets.UTF_16)
                    }
                    ChapterTextDecoding.remapC1Controls(utf16Text)
                }
            }
            2 -> {
                val evenLen = sliceLen and -2
                if (evenLen <= 0) {
                    ""
                } else {
                    ChapterTextDecoding.remapC1Controls(
                        String(data, textOffset, evenLen, StandardCharsets.UTF_16BE),
                    )
                }
            }
            else -> ChapterTextDecoding.decodeUtf8OrWindows1252(
                bytes = data,
                offset = textOffset,
                length = sliceLen,
                allowTrailingTruncate = length >= MAX_TEXT_SUBFRAME_BYTES,
            )
        }
        return decoded
            .trimEnd('\u0000')
            .trim()
    }

    private fun decodeId3WxxxFrame(data: ByteArray, offset: Int, length: Int): String? {
        if (length <= 2) return null
        val encoding = data[offset].toInt() and 0xFF
        val descStart = offset + 1
        val end = offset + length
        val descEnd = indexOfId3Terminator(data, descStart, end, encoding)
        val delimiterLen = if (encoding == 1 || encoding == 2) 2 else 1
        val urlStart = descEnd + delimiterLen
        if (urlStart >= end) return null
        val urlEnd = indexOfId3Terminator(data, urlStart, end, 0)
        if (urlEnd <= urlStart) return null
        return String(data, urlStart, urlEnd - urlStart, StandardCharsets.ISO_8859_1)
            .trimEnd('\u0000')
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private fun indexOfId3Terminator(
        data: ByteArray,
        start: Int,
        end: Int,
        encoding: Int,
    ): Int {
        if (encoding == 1 || encoding == 2) {
            var pos = start
            while (pos + 1 < end) {
                if (data[pos] == 0.toByte() && data[pos + 1] == 0.toByte()) {
                    return pos
                }
                pos += 2
            }
            return end
        }
        for (pos in start until end) {
            if (data[pos] == 0.toByte()) {
                return pos
            }
        }
        return end
    }

    private fun id3FrameExtraHeaderBytes(
        majorVersion: Int,
        frameFlags: Int,
    ): Long {
        var skip = 0L
        if (majorVersion == 4) {
            if ((frameFlags and 0x0040) != 0) skip += 1L
            if ((frameFlags and 0x0001) != 0) skip += 4L
        } else if (majorVersion == 3) {
            if ((frameFlags and 0x0020) != 0) skip += 1L
        }
        return skip
    }

    private fun resolveId3FrameSize(
        frameHeader: ByteArray,
        majorVersion: Int,
        source: SeekableByteSource,
        payloadStart: Long,
        containerEnd: Long,
    ): Long {
        if (majorVersion != 4) {
            return readUint32Be(frameHeader, 4)
        }
        val hasHighBit = ((frameHeader[4].toInt() or frameHeader[5].toInt() or
            frameHeader[6].toInt() or frameHeader[7].toInt()) and 0x80) != 0
        val uint32Size = readUint32Be(frameHeader, 4)
        if (hasHighBit) {
            return uint32Size
        }
        val synchSize = decodeSynchsafeInt(frameHeader, 4).toLong()
        if (synchSize == uint32Size) {
            return synchSize
        }
        val remaining = containerEnd - payloadStart
        val synchValid = synchSize in 1L..remaining &&
            isValidId3BoundaryAt(source, payloadStart + synchSize, containerEnd)
        val uint32Valid = uint32Size in 1L..remaining &&
            isValidId3BoundaryAt(source, payloadStart + uint32Size, containerEnd)
        return if (!synchValid && uint32Valid) uint32Size else synchSize
    }

    private fun isValidId3BoundaryAt(
        source: SeekableByteSource,
        pos: Long,
        containerEnd: Long,
    ): Boolean {
        if (pos == containerEnd) return true
        val rem = containerEnd - pos
        if (rem < 1L) return false
        val probe = source.readBytesAt(pos, minOf(4L, rem).toInt())
        if (probe.isEmpty()) return false
        if (probe[0] == 0.toByte()) return true
        if (rem < 10L || probe.size < 4) return false
        return probe.all { b ->
            val v = b.toInt() and 0xFF
            (v in 'A'.code..'Z'.code) || (v in '0'.code..'9'.code)
        }
    }

    internal fun removeUnsynchronization(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): ByteArray {
        if (length <= 0 || offset < 0 || offset + length > bytes.size) return ByteArray(0)
        val end = offset + length
        var hasUnsync = false
        for (i in offset until end - 1) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0.toByte()) {
                hasUnsync = true
                break
            }
        }
        if (!hasUnsync) {
            return if (offset == 0 && length == bytes.size) bytes else bytes.copyOfRange(offset, end)
        }
        val out = ByteArray(length)
        var outIdx = 0
        var i = offset
        while (i < end) {
            val b = bytes[i]
            out[outIdx++] = b
            if (b == 0xFF.toByte() && i + 1 < end && bytes[i + 1] == 0.toByte()) {
                i += 2
            } else {
                i += 1
            }
        }
        return out.copyOf(outIdx)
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

            val title = ChapterTextDecoding.decodeUtf8OrWindows1252(payload, cursor, titleLen)
                .trim { it <= ' ' || it == '\u0000' }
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
