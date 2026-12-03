package com.epod.reader.engine

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class ExtractedInlineMedia(
    val firstFrameBytes: ByteArray,
    val isAnimated: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExtractedInlineMedia) return false
        return isAnimated == other.isAnimated && firstFrameBytes.contentEquals(other.firstFrameBytes)
    }

    override fun hashCode(): Int {
        var result = firstFrameBytes.contentHashCode()
        result = 31 * result + isAnimated.hashCode()
        return result
    }
}

object GifFirstFrameExtractor {

    const val DEFAULT_MAX_NON_GIF_BYTES = 24 * 1024 * 1024
    const val DEFAULT_MAX_GIF_FRAME_BYTES = 16 * 1024 * 1024
    const val MAX_MEDIA_URL_CHARS = 2048
    private const val MAX_POST_FRAME0_PEEK_BYTES = 4_096
    private const val GIF_HEADER_AND_LSD_BYTES = 13
    private const val SUBSTACK_CDN_FETCH_PREFIX = "https://substackcdn.com/image/fetch/"

    fun extractFirstFrameOrBoundedBytes(
        input: InputStream,
        maxNonGifBytes: Int = DEFAULT_MAX_NON_GIF_BYTES,
        maxGifFrameBytes: Int = DEFAULT_MAX_GIF_FRAME_BYTES,
    ): ExtractedInlineMedia? {
        if (maxNonGifBytes <= 0 || maxGifFrameBytes <= 0) return null

        val prefix = ByteArray(GIF_HEADER_AND_LSD_BYTES)
        val prefixLen = readUpTo(input, prefix, 0, GIF_HEADER_AND_LSD_BYTES)
        if (prefixLen <= 0) return null

        if (prefixLen == GIF_HEADER_AND_LSD_BYTES && isGifSignature(prefix, prefixLen)) {
            return extractGifFirstFrame(
                headerAndLsd = prefix,
                remainder = input,
                maxGifFrameBytes = maxGifFrameBytes,
            )
        }

        if (prefixLen > maxNonGifBytes) return null
        val out = ByteArrayOutputStream(maxOf(prefixLen, 16_384).coerceAtMost(maxNonGifBytes))
        out.write(prefix, 0, prefixLen)
        val buf = ByteArray(8_192)
        var total = prefixLen
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            total += r
            if (total > maxNonGifBytes) return null
            out.write(buf, 0, r)
        }
        val allBytes = out.toByteArray()
        return ExtractedInlineMedia(
            firstFrameBytes = allBytes,
            isAnimated = isAnimatedWebpBytes(allBytes, allBytes.size),
        )
    }

    fun isAnimatedBytes(bytes: ByteArray, length: Int = bytes.size): Boolean {
        val safeLen = length.coerceIn(0, bytes.size)
        if (safeLen < 13) return false
        if (isAnimatedWebpBytes(bytes, safeLen)) return true
        if (!isGifSignature(bytes, safeLen)) return false
        return ByteArrayInputStream(bytes, 0, safeLen).use { stream ->
            isAnimatedGifStream(
                input = stream,
                maxFrame0Bytes = DEFAULT_MAX_GIF_FRAME_BYTES,
                allowTruncatedLoopHint = true,
            )
        }
    }

    fun isAnimatedFile(file: File): Boolean = runCatching {
        if (!file.exists() || !file.isFile || file.length() < 14L) return false
        file.inputStream().buffered(8192).use { input ->
            val header = ByteArray(21)
            val readLen = readUpTo(input, header, 0, header.size)
            if (readLen < 13) return@use false
            if (isAnimatedWebpBytes(header, readLen)) return@use true
            if (!isGifSignature(header, readLen)) return@use false
            val replay = PrefixedInputStream(header, 0, readLen, input)
            isAnimatedGifStream(
                input = replay,
                maxFrame0Bytes = DEFAULT_MAX_GIF_FRAME_BYTES,
                allowTruncatedLoopHint = false,
            )
        }
    }.getOrDefault(false)

    fun isAnimatedWebpBytes(bytes: ByteArray, length: Int = bytes.size): Boolean {
        val safeLen = minOf(length, bytes.size)
        if (safeLen < 21) return false
        return bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte() &&
            bytes[12] == 'V'.code.toByte() &&
            bytes[13] == 'P'.code.toByte() &&
            bytes[14] == '8'.code.toByte() &&
            bytes[15] == 'X'.code.toByte() &&
            (bytes[20].toInt() and 0x02) != 0
    }

    fun isLikelyAnimatedUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return false
        if (hasGifPathOrFormatQuery(trimmed)) return true
        if (!trimmed.contains('%')) return false

        val decodedOnce = decodeUrlSafely(trimmed)
        if (decodedOnce != trimmed) {
            if (hasGifPathOrFormatQuery(decodedOnce)) return true
            if (decodedOnce.contains('%')) {
                val decodedTwice = decodeUrlSafely(decodedOnce)
                if (decodedTwice != decodedOnce && hasGifPathOrFormatQuery(decodedTwice)) {
                    return true
                }
            }
        }
        return false
    }

    fun buildAnimatedMediaCandidateUrls(
        src: String,
        fallbackAnimatedUrl: String? = null,
    ): List<String> {
        val trimmedSrc = src.trim().takeIf(::isSupportedHttpMediaUrl)
        val trimmedFallback = fallbackAnimatedUrl?.trim()?.takeIf {
            isSupportedHttpMediaUrl(it) && isLikelyAnimatedUrl(it)
        }
        val ordered = LinkedHashSet<String>(6)
        if (trimmedSrc != null && isLikelyAnimatedUrl(trimmedSrc)) {
            ordered.addAll(deriveSubstackAnimatedCandidates(trimmedSrc))
            if (trimmedFallback != null) {
                ordered.addAll(deriveSubstackAnimatedCandidates(trimmedFallback))
            }
        } else if (trimmedFallback != null) {
            ordered.addAll(deriveSubstackAnimatedCandidates(trimmedFallback))
            if (trimmedSrc != null) {
                ordered.add(trimmedSrc)
            }
        } else if (trimmedSrc != null) {
            ordered.add(trimmedSrc)
        }
        return ordered.toList()
    }

    private fun deriveSubstackAnimatedCandidates(url: String): List<String> {
        val out = LinkedHashSet<String>(3)
        if (url.startsWith(SUBSTACK_CDN_FETCH_PREFIX, ignoreCase = true)) {
            val remainder = url.substring(SUBSTACK_CDN_FETCH_PREFIX.length)
            val slashIdx = remainder.indexOf('/')
            if (slashIdx > 0 && slashIdx + 1 < remainder.length) {
                val paramsSegment = remainder.substring(0, slashIdx)
                val encodedInner = remainder.substring(slashIdx + 1)
                val decodedInner = decodeUrlSafely(encodedInner).trim()
                if (isSafeSubstackInnerAnimatedHttpsUrl(decodedInner)) {
                    val rewrittenTokens = ArrayList<String>(8)
                    val seenTokens = HashSet<String>(8)
                    var hasFormatToken = false
                    var hasLossyToken = false
                    for (rawTok in paramsSegment.split(',')) {
                        val tok = rawTok.trim()
                        if (tok.isEmpty()) continue
                        if (tok.startsWith("pg_", ignoreCase = true)) continue
                        if (tok.equals("fl_progressive", ignoreCase = true) ||
                            tok.startsWith("fl_progressive:", ignoreCase = true)
                        ) {
                            continue
                        }
                        val mapped = if (tok.startsWith("f_", ignoreCase = true)) {
                            hasFormatToken = true
                            "f_webp"
                        } else {
                            tok
                        }
                        if (mapped.equals("fl_lossy", ignoreCase = true)) {
                            hasLossyToken = true
                        }
                        if (seenTokens.add(mapped)) {
                            rewrittenTokens.add(mapped)
                        }
                    }
                    if (!hasFormatToken && seenTokens.add("f_webp")) {
                        rewrittenTokens.add("f_webp")
                    }
                    if (!hasLossyToken && seenTokens.add("fl_lossy")) {
                        rewrittenTokens.add("fl_lossy")
                    }
                    if (rewrittenTokens.isNotEmpty()) {
                        val webpVariant = "$SUBSTACK_CDN_FETCH_PREFIX${rewrittenTokens.joinToString(",")}/$encodedInner"
                        if (isSupportedHttpMediaUrl(webpVariant)) {
                            out.add(webpVariant)
                        }
                    }
                    out.add(url)
                    out.add(decodedInner)
                    return out.toList()
                }
            }
        }
        out.add(url)
        return out.toList()
    }

    private fun isSafeSubstackInnerAnimatedHttpsUrl(candidate: String): Boolean {
        if (!candidate.startsWith("https://", ignoreCase = true)) return false
        if (!isSupportedHttpMediaUrl(candidate)) return false
        if (candidate.any { it.isWhitespace() }) return false
        val afterScheme = candidate.substring("https://".length)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
        if (authority.isEmpty() || authority.contains('@')) return false
        return isLikelyAnimatedUrl(candidate)
    }

    private fun isSupportedHttpMediaUrl(url: String): Boolean =
        url.length in 8..MAX_MEDIA_URL_CHARS &&
            (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) &&
            url.none { it.code <= 0x1F || it.code == 0x7F }

    private fun hasGifPathOrFormatQuery(candidate: String): Boolean {
        val hashIdx = candidate.indexOf('#')
        val withoutFragment = if (hashIdx >= 0) candidate.substring(0, hashIdx) else candidate
        val queryIdx = withoutFragment.indexOf('?')
        val pathPart = if (queryIdx >= 0) withoutFragment.substring(0, queryIdx) else withoutFragment
        if (pathPart.endsWith(".gif", ignoreCase = true)) return true

        if (queryIdx >= 0 && queryIdx + 1 < withoutFragment.length) {
            val queryPart = withoutFragment.substring(queryIdx + 1)
            for (param in queryPart.split('&')) {
                val eqIdx = param.indexOf('=')
                if (eqIdx <= 0 || eqIdx + 1 >= param.length) continue
                val key = param.substring(0, eqIdx)
                val value = param.substring(eqIdx + 1)
                if ((key.equals("format", ignoreCase = true) ||
                        key.equals("fm", ignoreCase = true) ||
                        key.equals("f", ignoreCase = true)) &&
                    value.equals("gif", ignoreCase = true)
                ) {
                    return true
                }
                if (valueEndsWithGifPath(value)) {
                    return true
                }
                if (value.contains('%')) {
                    val decodedValue = decodeUrlSafely(value)
                    if (decodedValue != value && valueEndsWithGifPath(decodedValue)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun valueEndsWithGifPath(value: String): Boolean {
        val valPath = value.substringBefore('#').substringBefore('?')
        return valPath.endsWith(".gif", ignoreCase = true)
    }

    private fun decodeUrlSafely(raw: String): String = runCatching {
        URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    }.getOrDefault(raw)

    private fun extractGifFirstFrame(
        headerAndLsd: ByteArray,
        remainder: InputStream,
        maxGifFrameBytes: Int,
    ): ExtractedInlineMedia? {
        val canvasWidth = readUInt16LE(headerAndLsd, 6)
        val canvasHeight = readUInt16LE(headerAndLsd, 8)
        if (canvasWidth <= 0 || canvasHeight <= 0) return null
        if (GIF_HEADER_AND_LSD_BYTES + 1 > maxGifFrameBytes) return null

        val out = ByteArrayOutputStream(minOf(maxGifFrameBytes, 32_768))
        out.write(headerAndLsd, 0, GIF_HEADER_AND_LSD_BYTES)

        val scratch = ByteArray(256)
        val lsdPacked = headerAndLsd[10].toInt() and 0xFF
        if ((lsdPacked and 0x80) != 0) {
            val gctBytes = 3 * (1 shl ((lsdPacked and 0x07) + 1))
            if (out.size() + gctBytes >= maxGifFrameBytes) return null
            if (!copyExact(remainder, out, scratch, gctBytes)) return null
        }

        while (out.size() < maxGifFrameBytes) {
            val blockType = remainder.read()
            if (blockType < 0 || blockType == 0x3B) {
                return null
            }
            when (blockType) {
                0x21 -> {
                    val label = remainder.read()
                    if (label < 0) return null
                    if (out.size() + 2 >= maxGifFrameBytes) return null
                    out.write(0x21)
                    out.write(label)
                    while (true) {
                        val subLen = remainder.read()
                        if (subLen < 0) return null
                        if (out.size() + 1 + subLen >= maxGifFrameBytes) return null
                        out.write(subLen)
                        if (subLen == 0) break
                        if (!copyExact(remainder, out, scratch, subLen)) return null
                    }
                }

                0x2C -> {
                    val imgDesc = ByteArray(9)
                    if (readUpTo(remainder, imgDesc, 0, 9) != 9) return null
                    val frameW = readUInt16LE(imgDesc, 4)
                    val frameH = readUInt16LE(imgDesc, 6)
                    if (frameW <= 0 || frameH <= 0) return null
                    if (out.size() + 10 >= maxGifFrameBytes) return null
                    out.write(0x2C)
                    out.write(imgDesc, 0, 9)

                    val imgPacked = imgDesc[8].toInt() and 0xFF
                    if ((imgPacked and 0x80) != 0) {
                        val lctBytes = 3 * (1 shl ((imgPacked and 0x07) + 1))
                        if (out.size() + lctBytes >= maxGifFrameBytes) return null
                        if (!copyExact(remainder, out, scratch, lctBytes)) return null
                    }

                    val lzwMinCodeSize = remainder.read()
                    if (lzwMinCodeSize < 0) return null
                    if (out.size() + 2 > maxGifFrameBytes) return null
                    out.write(lzwMinCodeSize)

                    while (true) {
                        val subLen = remainder.read()
                        if (subLen < 0) return null
                        if (out.size() + 1 + subLen + 1 > maxGifFrameBytes) return null
                        out.write(subLen)
                        if (subLen == 0) break
                        if (!copyExact(remainder, out, scratch, subLen)) return null
                    }

                    val isAnimated = peekHasSecondGifFrame(remainder, scratch, MAX_POST_FRAME0_PEEK_BYTES)
                    out.write(0x3B)
                    return ExtractedInlineMedia(
                        firstFrameBytes = out.toByteArray(),
                        isAnimated = isAnimated,
                    )
                }

                else -> {
                    // Unexpected block byte before Frame 0: read bounded fallback if small, else null on truncation/overflow
                    if (out.size() + 1 > maxGifFrameBytes) return null
                    out.write(blockType)
                    val buf = ByteArray(4_096)
                    while (true) {
                        val r = remainder.read(buf)
                        if (r < 0) break
                        if (out.size() + r > maxGifFrameBytes) return null
                        out.write(buf, 0, r)
                    }
                    val fallback = out.toByteArray()
                    return if (fallback.size > GIF_HEADER_AND_LSD_BYTES + 1 &&
                        fallback[fallback.lastIndex] == 0x3B.toByte()
                    ) {
                        ExtractedInlineMedia(firstFrameBytes = fallback, isAnimated = false)
                    } else {
                        null
                    }
                }
            }
        }
        return null
    }

    private fun isAnimatedGifStream(
        input: InputStream,
        maxFrame0Bytes: Int,
        allowTruncatedLoopHint: Boolean,
    ): Boolean {
        val header = ByteArray(GIF_HEADER_AND_LSD_BYTES)
        if (readUpTo(input, header, 0, GIF_HEADER_AND_LSD_BYTES) != GIF_HEADER_AND_LSD_BYTES) return false
        if (!isGifSignature(header, GIF_HEADER_AND_LSD_BYTES)) return false
        val canvasWidth = readUInt16LE(header, 6)
        val canvasHeight = readUInt16LE(header, 8)
        if (canvasWidth <= 0 || canvasHeight <= 0) return false

        var walked = GIF_HEADER_AND_LSD_BYTES
        val scratch = ByteArray(256)
        val lsdPacked = header[10].toInt() and 0xFF
        if ((lsdPacked and 0x80) != 0) {
            val gctBytes = 3 * (1 shl ((lsdPacked and 0x07) + 1))
            if (walked + gctBytes > maxFrame0Bytes) return false
            if (!skipExact(input, scratch, gctBytes)) return false
            walked += gctBytes
        }

        var sawLoopExtension = false
        while (walked <= maxFrame0Bytes) {
            val blockType = input.read()
            if (blockType < 0) return allowTruncatedLoopHint && sawLoopExtension
            if (blockType == 0x3B) return false
            walked++

            when (blockType) {
                0x21 -> {
                    val label = input.read()
                    if (label < 0) return allowTruncatedLoopHint && sawLoopExtension
                    walked++
                    var firstSub = true
                    while (true) {
                        val subLen = input.read()
                        if (subLen < 0) return allowTruncatedLoopHint && sawLoopExtension
                        walked++
                        if (subLen == 0) break
                        if (walked + subLen > maxFrame0Bytes) return false
                        if (readUpTo(input, scratch, 0, subLen) != subLen) {
                            return allowTruncatedLoopHint && sawLoopExtension
                        }
                        if (firstSub && label == 0xFF && subLen == 11 && isLoopAppId(scratch)) {
                            sawLoopExtension = true
                        }
                        firstSub = false
                        walked += subLen
                    }
                }

                0x2C -> {
                    val imgDesc = ByteArray(9)
                    if (readUpTo(input, imgDesc, 0, 9) != 9) return allowTruncatedLoopHint && sawLoopExtension
                    walked += 9
                    val frameW = readUInt16LE(imgDesc, 4)
                    val frameH = readUInt16LE(imgDesc, 6)
                    if (frameW <= 0 || frameH <= 0) return false

                    val imgPacked = imgDesc[8].toInt() and 0xFF
                    if ((imgPacked and 0x80) != 0) {
                        val lctBytes = 3 * (1 shl ((imgPacked and 0x07) + 1))
                        if (walked + lctBytes > maxFrame0Bytes) return false
                        if (!skipExact(input, scratch, lctBytes)) return allowTruncatedLoopHint && sawLoopExtension
                        walked += lctBytes
                    }

                    val lzwMinCodeSize = input.read()
                    if (lzwMinCodeSize < 0) return allowTruncatedLoopHint && sawLoopExtension
                    walked++

                    while (true) {
                        val subLen = input.read()
                        if (subLen < 0) return allowTruncatedLoopHint && sawLoopExtension
                        walked++
                        if (subLen == 0) break
                        if (walked + subLen > maxFrame0Bytes) return false
                        if (!skipExact(input, scratch, subLen)) return allowTruncatedLoopHint && sawLoopExtension
                        walked += subLen
                    }

                    return peekHasSecondGifFrame(input, scratch, MAX_POST_FRAME0_PEEK_BYTES)
                }

                else -> return false
            }
        }
        return false
    }

    private fun peekHasSecondGifFrame(
        input: InputStream,
        scratch: ByteArray,
        maxPeekBytes: Int,
    ): Boolean {
        var peeked = 0
        while (true) {
            if (peeked > maxPeekBytes) return true
            val nextBlock = input.read()
            if (nextBlock < 0 || nextBlock == 0x3B) return false
            peeked++
            if (nextBlock == 0x2C) return true
            if (nextBlock == 0x21) {
                val extLabel = input.read()
                if (extLabel < 0) return false
                peeked++
                while (true) {
                    if (peeked > maxPeekBytes) return true
                    val subLen = input.read()
                    if (subLen < 0) return false
                    peeked++
                    if (subLen == 0) break
                    if (peeked + subLen > maxPeekBytes) return true
                    if (!skipExact(input, scratch, subLen)) return false
                    peeked += subLen
                }
                continue
            }
            return false
        }
    }

    private fun isGifSignature(bytes: ByteArray, length: Int): Boolean {
        if (length < 6) return false
        return bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
    }

    private fun isLoopAppId(buf: ByteArray): Boolean {
        val id = String(buf, 0, 11, StandardCharsets.US_ASCII)
        return id == "NETSCAPE2.0" || id == "ANIMEXTS1.0"
    }

    private fun readUInt16LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readUpTo(input: InputStream, dst: ByteArray, offset: Int, count: Int): Int {
        var total = 0
        while (total < count) {
            val r = input.read(dst, offset + total, count - total)
            if (r < 0) break
            total += r
        }
        return total
    }

    private fun copyExact(
        input: InputStream,
        out: ByteArrayOutputStream,
        scratch: ByteArray,
        count: Int,
    ): Boolean {
        var remaining = count
        while (remaining > 0) {
            val chunk = minOf(remaining, scratch.size)
            val got = readUpTo(input, scratch, 0, chunk)
            if (got != chunk) return false
            out.write(scratch, 0, got)
            remaining -= got
        }
        return true
    }

    private fun skipExact(
        input: InputStream,
        scratch: ByteArray,
        count: Int,
    ): Boolean {
        var remaining = count
        while (remaining > 0) {
            val chunk = minOf(remaining, scratch.size)
            val got = readUpTo(input, scratch, 0, chunk)
            if (got != chunk) return false
            remaining -= got
        }
        return true
    }

    private class PrefixedInputStream(
        private val prefix: ByteArray,
        initialOffset: Int,
        private val endExclusive: Int,
        private val tail: InputStream,
    ) : InputStream() {
        private var pos = initialOffset

        override fun read(): Int {
            if (pos < endExclusive) {
                return prefix[pos++].toInt() and 0xFF
            }
            return tail.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos < endExclusive) {
                val n = minOf(len, endExclusive - pos)
                System.arraycopy(prefix, pos, b, off, n)
                pos += n
                return n
            }
            return tail.read(b, off, len)
        }
    }
}
