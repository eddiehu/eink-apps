package com.epod.reader.engine.epub

import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.model.BackendException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater
import kotlinx.coroutines.CancellationException

/**
 * Reads Calibre EPUB 2 (`calibre:series`) and EPUB 3 (`belongs-to-collection`) series metadata
 * from remote EPUBs using bounded HTTP `Range` requests on the ZIP tail, Central Directory,
 * `META-INF/container.xml`, and OPF package file (~8–64 KB instead of multi-MB full downloads).
 */
class EpubRemoteOpfSniffer(
    private val assetDownloader: AssetDownloader,
) {
    sealed interface SeriesSniffOutcome {
        data class Found(val metadata: EpubSeriesMetadata) : SeriesSniffOutcome

        data class PermanentNoMetadata(
            val reason: String,
            val statusCode: Int? = null,
            val error: BackendException? = null,
        ) : SeriesSniffOutcome

        data class TransientFailure(
            val reason: String,
            val statusCode: Int? = null,
            val error: BackendException? = null,
        ) : SeriesSniffOutcome
    }

    private sealed interface RangeFetchOutcome {
        data class Ok(val result: RangeBytesResult) : RangeFetchOutcome

        data class PermanentFailure(
            val reason: String,
            val statusCode: Int? = null,
            val error: BackendException? = null,
        ) : RangeFetchOutcome

        data class TransientFailure(
            val reason: String,
            val statusCode: Int? = null,
            val error: BackendException? = null,
        ) : RangeFetchOutcome
    }

    private sealed interface EntryReadOutcome {
        data class Ok(val text: String) : EntryReadOutcome
        data class PermanentFailure(val reason: String) : EntryReadOutcome
        data class TransientFailure(
            val reason: String,
            val statusCode: Int? = null,
            val error: BackendException? = null,
        ) : EntryReadOutcome
    }

    suspend fun sniffSeriesMetadata(rawSourceUrl: String): EpubSeriesMetadata? =
        when (val outcome = sniffSeriesMetadataOutcome(rawSourceUrl)) {
            is SeriesSniffOutcome.Found -> outcome.metadata
            is SeriesSniffOutcome.PermanentNoMetadata -> {
                if ((outcome.statusCode == 400 || outcome.statusCode == 403) && outcome.error != null) {
                    throw outcome.error
                }
                null
            }
            is SeriesSniffOutcome.TransientFailure -> {
                if ((outcome.statusCode == 400 || outcome.statusCode == 403) && outcome.error != null) {
                    throw outcome.error
                }
                null
            }
        }

    suspend fun sniffSeriesMetadataOutcome(rawSourceUrl: String): SeriesSniffOutcome {
        val cleanUrl = rawSourceUrl.trim()
        if (cleanUrl.isEmpty()) {
            return SeriesSniffOutcome.PermanentNoMetadata("Blank URL")
        }

        val tailResult = when (
            val tailFetch = fetchRangeOutcome(
                url = cleanUrl,
                rangeHeader = "bytes=-$TAIL_RANGE_BYTES",
                maxBytes = MAX_CD_BYTES,
            )
        ) {
            is RangeFetchOutcome.Ok -> tailFetch.result
            is RangeFetchOutcome.PermanentFailure -> {
                return SeriesSniffOutcome.PermanentNoMetadata(tailFetch.reason, tailFetch.statusCode, tailFetch.error)
            }
            is RangeFetchOutcome.TransientFailure -> {
                return SeriesSniffOutcome.TransientFailure(tailFetch.reason, tailFetch.statusCode, tailFetch.error)
            }
        }

        val tailBytes = tailResult.bytes
        if (tailBytes.size < EOCD_MIN_SIZE) {
            return SeriesSniffOutcome.PermanentNoMetadata("Tail shorter than EOCD")
        }

        val eocd = findEocd(tailBytes)
            ?: return SeriesSniffOutcome.PermanentNoMetadata("Missing or ZIP64 EOCD")
        if (eocd.totalEntries > EpubParser.MAX_ZIP_ENTRIES) {
            return SeriesSniffOutcome.PermanentNoMetadata("Exceeds max ZIP entries")
        }
        if (eocd.cdSize <= 0L || eocd.cdSize > MAX_CD_BYTES) {
            return SeriesSniffOutcome.PermanentNoMetadata("Invalid Central Directory size")
        }

        val tailTotalLength = tailResult.totalLength
        val tailWindowStart: Long = when {
            tailResult.statusCode == 200 -> 0L
            tailTotalLength != null -> (tailTotalLength - tailBytes.size).coerceAtLeast(0L)
            else -> (eocd.cdOffset + eocd.cdSize - eocd.eocdOffsetInTail.toLong()).coerceAtLeast(0L)
        }
        val tailWindowEnd = tailWindowStart + tailBytes.size

        val cdEnd = eocd.cdOffset + eocd.cdSize
        val cdBytes: ByteArray = if (eocd.cdOffset >= tailWindowStart && cdEnd <= tailWindowEnd) {
            val localStart = (eocd.cdOffset - tailWindowStart).toInt()
            val localEnd = localStart + eocd.cdSize.toInt()
            tailBytes.copyOfRange(localStart, localEnd)
        } else {
            if (tailResult.statusCode == 200) {
                return SeriesSniffOutcome.PermanentNoMetadata("Truncated HTTP 200 archive")
            }
            val cdResult = when (
                val cdFetch = fetchRangeOutcome(
                    url = cleanUrl,
                    rangeHeader = "bytes=${eocd.cdOffset}-${cdEnd - 1L}",
                    maxBytes = MAX_CD_BYTES,
                )
            ) {
                is RangeFetchOutcome.Ok -> cdFetch.result
                is RangeFetchOutcome.PermanentFailure -> {
                    return SeriesSniffOutcome.PermanentNoMetadata(cdFetch.reason, cdFetch.statusCode, cdFetch.error)
                }
                is RangeFetchOutcome.TransientFailure -> {
                    return SeriesSniffOutcome.TransientFailure(cdFetch.reason, cdFetch.statusCode, cdFetch.error)
                }
            }
            if (cdResult.bytes.size < eocd.cdSize.toInt()) {
                return SeriesSniffOutcome.PermanentNoMetadata("Truncated Central Directory")
            }
            if (cdResult.bytes.size == eocd.cdSize.toInt()) {
                cdResult.bytes
            } else if (cdResult.statusCode == 200 && cdEnd <= cdResult.bytes.size) {
                cdResult.bytes.copyOfRange(eocd.cdOffset.toInt(), cdEnd.toInt())
            } else {
                return SeriesSniffOutcome.PermanentNoMetadata("Unaligned Central Directory response")
            }
        }

        val parsedDir = parseCentralDirectory(cdBytes, eocd.totalEntries)
            ?: return SeriesSniffOutcome.PermanentNoMetadata("Corrupt Central Directory")
        val fullFileBuffer = if (tailResult.statusCode == 200) tailBytes else null
        val knownTotalLength = tailResult.totalLength ?: if (tailResult.statusCode == 200) tailBytes.size.toLong() else null

        suspend fun readEntryText(entry: CentralDirEntry): EntryReadOutcome {
            if (entry.compressionMethod != ZIP_METHOD_STORED && entry.compressionMethod != ZIP_METHOD_DEFLATED) {
                return EntryReadOutcome.PermanentFailure("Unsupported ZIP compression method")
            }
            if (entry.compressedSize <= 0L || entry.compressedSize > MAX_ENTRY_COMPRESSED_BYTES) {
                return EntryReadOutcome.PermanentFailure("Invalid entry compressed size")
            }
            if (entry.uncompressedSize > MAX_ENTRY_UNCOMPRESSED_BYTES) {
                return EntryReadOutcome.PermanentFailure("Entry exceeds max uncompressed size")
            }

            val compLen = entry.compressedSize.toInt()
            val lfhOffset = entry.localHeaderOffset

            val compressedBytes: ByteArray = if (fullFileBuffer != null) {
                if (lfhOffset < 0L || lfhOffset + LFH_FIXED_SIZE > fullFileBuffer.size) {
                    return EntryReadOutcome.PermanentFailure("Invalid local header offset")
                }
                extractCompressedFromChunk(
                    chunk = fullFileBuffer,
                    chunkOffsetInFile = 0L,
                    localHeaderOffset = lfhOffset,
                    compressedSize = compLen,
                ) ?: return EntryReadOutcome.PermanentFailure("Corrupt local file header")
            } else {
                val neededEndEstimate = lfhOffset + LFH_FIXED_SIZE + compLen + LFH_FETCH_SLACK_BYTES
                if (lfhOffset >= tailWindowStart && neededEndEstimate <= tailWindowEnd) {
                    val direct = extractCompressedFromChunk(
                        chunk = tailBytes,
                        chunkOffsetInFile = tailWindowStart,
                        localHeaderOffset = lfhOffset,
                        compressedSize = compLen,
                    )
                    if (direct != null) {
                        direct
                    } else {
                        when (
                            val fetched = fetchEntryCompressedBytes(
                                url = cleanUrl,
                                localHeaderOffset = lfhOffset,
                                compressedSize = compLen,
                                knownTotalLength = knownTotalLength,
                            )
                        ) {
                            is RangeFetchOutcome.Ok -> fetched.result.bytes
                            is RangeFetchOutcome.PermanentFailure -> {
                                return EntryReadOutcome.PermanentFailure(fetched.reason)
                            }
                            is RangeFetchOutcome.TransientFailure -> {
                                return EntryReadOutcome.TransientFailure(fetched.reason, fetched.statusCode, fetched.error)
                            }
                        }
                    }
                } else {
                    when (
                        val fetched = fetchEntryCompressedBytes(
                            url = cleanUrl,
                            localHeaderOffset = lfhOffset,
                            compressedSize = compLen,
                            knownTotalLength = knownTotalLength,
                        )
                    ) {
                        is RangeFetchOutcome.Ok -> fetched.result.bytes
                        is RangeFetchOutcome.PermanentFailure -> {
                            return EntryReadOutcome.PermanentFailure(fetched.reason)
                        }
                        is RangeFetchOutcome.TransientFailure -> {
                            return EntryReadOutcome.TransientFailure(fetched.reason, fetched.statusCode, fetched.error)
                        }
                    }
                }
            }

            val inflated = when (entry.compressionMethod) {
                ZIP_METHOD_STORED -> {
                    if (compressedBytes.size > MAX_ENTRY_UNCOMPRESSED_BYTES) {
                        return EntryReadOutcome.PermanentFailure("Stored entry exceeds uncompressed limit")
                    }
                    compressedBytes
                }
                ZIP_METHOD_DEFLATED -> inflateBounded(compressedBytes, MAX_ENTRY_UNCOMPRESSED_BYTES)
                    ?: return EntryReadOutcome.PermanentFailure("Corrupt deflated ZIP entry")
                else -> return EntryReadOutcome.PermanentFailure("Unsupported compression method")
            }
            return EntryReadOutcome.Ok(EpubParser.decodeUtf8StrippingBom(inflated))
        }

        val containerEntry = parsedDir.containerEntry
        var resolvedOpfEntry: CentralDirEntry? = null
        if (containerEntry != null) {
            when (val containerOutcome = readEntryText(containerEntry)) {
                is EntryReadOutcome.Ok -> {
                    val opfPath = EpubParser.findOpfPathInContainerXml(containerOutcome.text)
                    if (opfPath != null) {
                        resolvedOpfEntry = parsedDir.findOpf(opfPath)
                    }
                }
                is EntryReadOutcome.PermanentFailure -> Unit
                is EntryReadOutcome.TransientFailure -> {
                    return SeriesSniffOutcome.TransientFailure(
                        containerOutcome.reason,
                        containerOutcome.statusCode,
                        containerOutcome.error,
                    )
                }
            }
        }
        if (resolvedOpfEntry == null) {
            resolvedOpfEntry = parsedDir.firstOpfEntry
        }
        val opfEntry = resolvedOpfEntry
            ?: return SeriesSniffOutcome.PermanentNoMetadata("Missing OPF entry")
        return when (val opfOutcome = readEntryText(opfEntry)) {
            is EntryReadOutcome.Ok -> SeriesSniffOutcome.Found(EpubParser.parseOpfSeriesMetadata(opfOutcome.text))
            is EntryReadOutcome.PermanentFailure -> SeriesSniffOutcome.PermanentNoMetadata(opfOutcome.reason)
            is EntryReadOutcome.TransientFailure -> SeriesSniffOutcome.TransientFailure(
                opfOutcome.reason,
                opfOutcome.statusCode,
                opfOutcome.error,
            )
        }
    }

    private suspend fun fetchRangeOutcome(
        url: String,
        rangeHeader: String,
        maxBytes: Int,
    ): RangeFetchOutcome = try {
        val result = assetDownloader.fetchRangeBytes(
            url = url,
            rangeHeader = rangeHeader,
            maxBytes = maxBytes,
            account = null,
            includeAccountAuthIfSameOrigin = false,
        )
        if (result == null) {
            RangeFetchOutcome.PermanentFailure("Range unavailable or non-Range response >1 MB")
        } else {
            RangeFetchOutcome.Ok(result)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: BackendException) {
        when (e) {
            is BackendException.Unauthorized,
            is BackendException.RateLimited,
            is BackendException.TransientServer,
            is BackendException.Network,
            -> RangeFetchOutcome.TransientFailure(e.message, e.statusCode, e)
            is BackendException.Deleted -> RangeFetchOutcome.PermanentFailure(e.message, 404, e)
            is BackendException.PermanentProtocol -> {
                if (e.statusCode in PERMANENT_HTTP_STATUS_CODES) {
                    RangeFetchOutcome.PermanentFailure(e.message, e.statusCode, e)
                } else {
                    RangeFetchOutcome.TransientFailure(e.message, e.statusCode, e)
                }
            }
        }
    } catch (e: IOException) {
        RangeFetchOutcome.TransientFailure(e.message ?: "Network error")
    } catch (t: Throwable) {
        RangeFetchOutcome.TransientFailure(t.message ?: "Unexpected range sniff error")
    }

    private suspend fun fetchEntryCompressedBytes(
        url: String,
        localHeaderOffset: Long,
        compressedSize: Int,
        knownTotalLength: Long?,
    ): RangeFetchOutcome {
        if (localHeaderOffset < 0L) {
            return RangeFetchOutcome.PermanentFailure("Negative local header offset")
        }
        val rawEnd = localHeaderOffset + LFH_FIXED_SIZE + compressedSize.toLong() + LFH_FETCH_SLACK_BYTES - 1L
        val boundedEnd = if (knownTotalLength != null && knownTotalLength > 0L) {
            minOf(rawEnd, knownTotalLength - 1L)
        } else {
            rawEnd
        }
        if (boundedEnd < localHeaderOffset) {
            return RangeFetchOutcome.PermanentFailure("Invalid entry byte range")
        }

        val chunkResult = when (
            val chunkFetch = fetchRangeOutcome(
                url = url,
                rangeHeader = "bytes=$localHeaderOffset-$boundedEnd",
                maxBytes = MAX_ENTRY_COMPRESSED_BYTES + LFH_MAX_HEADER_OVERHEAD_BYTES,
            )
        ) {
            is RangeFetchOutcome.Ok -> chunkFetch.result
            is RangeFetchOutcome.PermanentFailure -> return chunkFetch
            is RangeFetchOutcome.TransientFailure -> return chunkFetch
        }

        if (chunkResult.statusCode == 200) {
            val extracted = extractCompressedFromChunk(
                chunk = chunkResult.bytes,
                chunkOffsetInFile = 0L,
                localHeaderOffset = localHeaderOffset,
                compressedSize = compressedSize,
            ) ?: return RangeFetchOutcome.PermanentFailure("Missing entry in HTTP 200 chunk")
            return RangeFetchOutcome.Ok(chunkResult.copy(bytes = extracted))
        }

        val chunk = chunkResult.bytes
        if (chunk.size < LFH_FIXED_SIZE) {
            return RangeFetchOutcome.PermanentFailure("Truncated local file header")
        }
        if (readInt32Le(chunk, 0) != SIG_LOCAL_FILE_HEADER) {
            return RangeFetchOutcome.PermanentFailure("Invalid local file header signature")
        }
        val nameLen = readUInt16Le(chunk, 26)
        val extraLen = readUInt16Le(chunk, 28)
        val dataStartInChunk = LFH_FIXED_SIZE + nameLen + extraLen
        val dataEndInChunk = dataStartInChunk + compressedSize
        if (dataEndInChunk <= chunk.size) {
            return RangeFetchOutcome.Ok(chunkResult.copy(bytes = chunk.copyOfRange(dataStartInChunk, dataEndInChunk)))
        }

        // Local file header had extra/name > slack; fetch exact compressed payload range
        val payloadStart = localHeaderOffset + dataStartInChunk.toLong()
        val payloadEnd = payloadStart + compressedSize.toLong() - 1L
        val payloadResult = when (
            val payloadFetch = fetchRangeOutcome(
                url = url,
                rangeHeader = "bytes=$payloadStart-$payloadEnd",
                maxBytes = MAX_ENTRY_COMPRESSED_BYTES,
            )
        ) {
            is RangeFetchOutcome.Ok -> payloadFetch.result
            is RangeFetchOutcome.PermanentFailure -> return payloadFetch
            is RangeFetchOutcome.TransientFailure -> return payloadFetch
        }
        return if (payloadResult.statusCode == 206 && payloadResult.bytes.size >= compressedSize) {
            RangeFetchOutcome.Ok(payloadResult.copy(bytes = payloadResult.bytes.copyOfRange(0, compressedSize)))
        } else {
            RangeFetchOutcome.PermanentFailure("Truncated compressed payload range")
        }
    }

    private fun extractCompressedFromChunk(
        chunk: ByteArray,
        chunkOffsetInFile: Long,
        localHeaderOffset: Long,
        compressedSize: Int,
    ): ByteArray? {
        val relStartLong = localHeaderOffset - chunkOffsetInFile
        if (relStartLong < 0L || relStartLong + LFH_FIXED_SIZE > chunk.size) return null
        val relStart = relStartLong.toInt()
        if (readInt32Le(chunk, relStart) != SIG_LOCAL_FILE_HEADER) return null
        val nameLen = readUInt16Le(chunk, relStart + 26)
        val extraLen = readUInt16Le(chunk, relStart + 28)
        val dataStart = relStart + LFH_FIXED_SIZE + nameLen + extraLen
        val dataEnd = dataStart + compressedSize
        if (dataStart < 0 || dataEnd > chunk.size) return null
        return chunk.copyOfRange(dataStart, dataEnd)
    }

    private fun findEocd(tail: ByteArray): EocdRecord? {
        val minStart = maxOf(0, tail.size - EOCD_MIN_SIZE - MAX_EOCD_COMMENT_BYTES)
        for (pos in (tail.size - EOCD_MIN_SIZE) downTo minStart) {
            if (readInt32Le(tail, pos) != SIG_EOCD) continue
            val diskNum = readUInt16Le(tail, pos + 4)
            val cdDisk = readUInt16Le(tail, pos + 6)
            val diskEntries = readUInt16Le(tail, pos + 8)
            val totalEntries = readUInt16Le(tail, pos + 10)
            val cdSize = readUInt32Le(tail, pos + 12)
            val cdOffset = readUInt32Le(tail, pos + 16)
            val commentLen = readUInt16Le(tail, pos + 20)
            if (pos + EOCD_MIN_SIZE + commentLen != tail.size) continue
            if (diskNum != 0 || cdDisk != 0 || diskEntries != totalEntries) return null
            if (totalEntries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) return null
            return EocdRecord(
                totalEntries = totalEntries,
                cdSize = cdSize,
                cdOffset = cdOffset,
                eocdOffsetInTail = pos,
            )
        }
        return null
    }

    private fun parseCentralDirectory(
        cdBytes: ByteArray,
        expectedEntries: Int,
    ): ParsedCentralDirectory? {
        var pos = 0
        var count = 0
        var containerEntry: CentralDirEntry? = null
        var firstOpfEntry: CentralDirEntry? = null
        val opfExact = LinkedHashMap<String, CentralDirEntry>()
        val opfLower = HashMap<String, CentralDirEntry>()

        while (pos + CD_FIXED_SIZE <= cdBytes.size && count < expectedEntries) {
            if (readInt32Le(cdBytes, pos) != SIG_CENTRAL_DIR_HEADER) return null
            count++
            if (count > EpubParser.MAX_ZIP_ENTRIES) return null

            val compressionMethod = readUInt16Le(cdBytes, pos + 10)
            val compressedSize = readUInt32Le(cdBytes, pos + 20)
            val uncompressedSize = readUInt32Le(cdBytes, pos + 24)
            val nameLen = readUInt16Le(cdBytes, pos + 28)
            val extraLen = readUInt16Le(cdBytes, pos + 30)
            val commentLen = readUInt16Le(cdBytes, pos + 32)
            val localHeaderOffset = readUInt32Le(cdBytes, pos + 42)

            val nameStart = pos + CD_FIXED_SIZE
            val nextPos = nameStart + nameLen + extraLen + commentLen
            if (nextPos > cdBytes.size || nameStart + nameLen > cdBytes.size) return null

            if (nameLen in 1..EpubParser.MAX_ZIP_ENTRY_NAME_CHARS) {
                val rawName = String(cdBytes, nameStart, nameLen, StandardCharsets.UTF_8)
                val norm = EpubParser.normalizeZipPath(rawName)
                if (norm.isNotEmpty() && !rawName.endsWith('/')) {
                    val entry = CentralDirEntry(
                        normalizedPath = norm,
                        compressionMethod = compressionMethod,
                        compressedSize = compressedSize,
                        uncompressedSize = uncompressedSize,
                        localHeaderOffset = localHeaderOffset,
                    )
                    if (containerEntry == null && norm.equals("META-INF/container.xml", ignoreCase = true)) {
                        containerEntry = entry
                    } else if (norm.endsWith(".opf", ignoreCase = true)) {
                        if (firstOpfEntry == null) firstOpfEntry = entry
                        opfExact[norm] = entry
                        opfLower.putIfAbsent(norm.lowercase(), entry)
                    }
                }
            }
            pos = nextPos
        }

        return ParsedCentralDirectory(
            containerEntry = containerEntry,
            firstOpfEntry = firstOpfEntry,
            opfExact = opfExact,
            opfLower = opfLower,
        )
    }

    private fun inflateBounded(compressed: ByteArray, maxOutBytes: Int): ByteArray? {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(minOf(maxOutBytes, maxOf(compressed.size * 2, 1_024)))
            val buf = ByteArray(8_192)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    total += n
                    if (total > maxOutBytes) return null
                    out.write(buf, 0, n)
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
            }
            if (!inflater.finished()) return null
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun readUInt16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readInt32Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readUInt32Le(bytes: ByteArray, offset: Int): Long =
        readInt32Le(bytes, offset).toLong() and 0xFFFFFFFFL

    private data class EocdRecord(
        val totalEntries: Int,
        val cdSize: Long,
        val cdOffset: Long,
        val eocdOffsetInTail: Int,
    )

    private data class CentralDirEntry(
        val normalizedPath: String,
        val compressionMethod: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
    )

    private class ParsedCentralDirectory(
        val containerEntry: CentralDirEntry?,
        val firstOpfEntry: CentralDirEntry?,
        private val opfExact: Map<String, CentralDirEntry>,
        private val opfLower: Map<String, CentralDirEntry>,
    ) {
        fun findOpf(path: String): CentralDirEntry? {
            val norm = EpubParser.normalizeZipPath(path)
            return opfExact[norm] ?: opfLower[norm.lowercase()]
        }
    }

    companion object {
        const val TAIL_RANGE_BYTES = 65_536
        const val MAX_CD_BYTES = 2 * 1024 * 1024
        const val MAX_ENTRY_COMPRESSED_BYTES = 512 * 1024
        const val MAX_ENTRY_UNCOMPRESSED_BYTES = 2 * 1024 * 1024
        private const val LFH_FETCH_SLACK_BYTES = 4_096
        private const val LFH_MAX_HEADER_OVERHEAD_BYTES = 64 * 1024

        private const val EOCD_MIN_SIZE = 22
        private const val MAX_EOCD_COMMENT_BYTES = 65_535
        private const val CD_FIXED_SIZE = 46
        private const val LFH_FIXED_SIZE = 30
        private const val ZIP_METHOD_STORED = 0
        private const val ZIP_METHOD_DEFLATED = 8

        private const val SIG_EOCD = 0x06054b50
        private const val SIG_CENTRAL_DIR_HEADER = 0x02014b50
        private const val SIG_LOCAL_FILE_HEADER = 0x04034b50

        private val PERMANENT_HTTP_STATUS_CODES = setOf(400, 403, 404, 405, 410, 413, 414, 416, 451)
    }
}
