package com.epod.reader.testutil

import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import java.io.File
import java.io.InputStream

open class FakeAssetDownloader(
    val binaryAssets: MutableMap<String, ByteArray> = mutableMapOf(),
    val streamProviders: MutableMap<String, () -> InputStream> = mutableMapOf(),
    val failDownloadStatusByUrl: MutableMap<String, Int> = mutableMapOf(),
    var fetchRangeHandler: (suspend (url: String, rangeHeader: String, maxBytes: Int, account: AccountRecord?, includeAuth: Boolean) -> RangeBytesResult?)? = null,
    var serveRangeFromBinaryAssets: Boolean = false,
    var onStreamHook: (suspend (String) -> Unit)? = null,
) : AssetDownloader {
    val lastFetchIncludeAuthByUrl = HashMap<String, Boolean>()
    val lastFetchAccountByUrl = HashMap<String, AccountRecord?>()
    val lastFetchAcceptHeaderByUrl = HashMap<String, String?>()
    val streamedBytesReadByUrl = HashMap<String, Long>()
    val rangeRequests = ArrayList<Triple<String, String, Boolean>>()

    private fun statusException(status: Int, url: String): BackendException = when (status) {
        401 -> BackendException.Unauthorized(401, "Unauthorized ($status): $url")
        429 -> BackendException.RateLimited(null, "Rate limited ($status): $url")
        in 400..499 -> BackendException.PermanentProtocol(status, "Protocol error ($status): $url")
        else -> BackendException.TransientServer(status, "Server error ($status): $url")
    }

    override suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
    ): ByteArray {
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        failDownloadStatusByUrl[url]?.let { status -> throw statusException(status, url) }
        return binaryAssets[url] ?: throw BackendException.PermanentProtocol(404, "Not found: $url")
    }

    override suspend fun fetchRangeBytes(
        url: String,
        rangeHeader: String,
        maxBytes: Int,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
    ): RangeBytesResult? {
        rangeRequests.add(Triple(url, rangeHeader, includeAccountAuthIfSameOrigin))
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        fetchRangeHandler?.let { return it(url, rangeHeader, maxBytes, account, includeAccountAuthIfSameOrigin) }
        if (!serveRangeFromBinaryAssets) return null
        val bytes = binaryAssets[url] ?: throw BackendException.PermanentProtocol(404, "Not found: $url")
        val range = rangeHeader.removePrefix("bytes=").trim()
        val dash = range.indexOf('-')
        if (dash < 0) return null
        val startStr = range.substring(0, dash)
        val endStr = range.substring(dash + 1)
        val total = bytes.size
        val (start, endInclusive) = if (startStr.isEmpty()) {
            val suffix = endStr.toIntOrNull()?.coerceAtLeast(1) ?: return null
            maxOf(0, total - suffix) to (total - 1)
        } else {
            val s = startStr.toIntOrNull() ?: return null
            val e = if (endStr.isEmpty()) total - 1 else minOf(total - 1, endStr.toIntOrNull() ?: return null)
            s to e
        }
        if (start >= total || start > endInclusive) return null
        val slice = bytes.copyOfRange(start, endInclusive + 1)
        return if (slice.size > maxBytes) null else RangeBytesResult(206, slice, total.toLong())
    }

    override suspend fun <T> streamRemoteAsset(
        url: String,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
        acceptHeader: String?,
        block: (InputStream) -> T,
    ): T {
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        lastFetchAcceptHeaderByUrl[url] = acceptHeader
        onStreamHook?.invoke(url)
        val rawStream = streamProviders[url]?.invoke()
            ?: binaryAssets[url]?.inputStream()
            ?: throw BackendException.PermanentProtocol(404, "Not found: $url")
        val counting = CountingInputStream(rawStream)
        return try {
            counting.use(block)
        } finally {
            streamedBytesReadByUrl[url] = counting.bytesRead
        }
    }

    override suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File,
        maxBytes: Long,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
        acceptHeader: String?,
    ): File {
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        lastFetchAcceptHeaderByUrl[url] = acceptHeader
        failDownloadStatusByUrl[url]?.let { status ->
            throw statusException(status, url)
        }
        val bytes = binaryAssets[url] ?: throw BackendException.PermanentProtocol(404, "Missing fixture: $url")
        if (bytes.size.toLong() > maxBytes) {
            resumePartFile.delete()
            throw java.io.IOException("Download exceeds maxBytes")
        }
        destFile.parentFile?.mkdirs()
        resumePartFile.parentFile?.mkdirs()
        resumePartFile.writeBytes(bytes)
        resumePartFile.copyTo(destFile, overwrite = true)
        resumePartFile.delete()
        return destFile
    }

    private class CountingInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val v = delegate.read()
            if (v >= 0) bytesRead++
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }

        override fun close() {
            delegate.close()
        }
    }
}

