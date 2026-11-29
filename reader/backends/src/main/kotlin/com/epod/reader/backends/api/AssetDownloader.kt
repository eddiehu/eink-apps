package com.epod.reader.backends.api

import com.epod.reader.backends.model.AccountRecord
import java.io.File
import java.io.InputStream

data class RangeBytesResult(
    val statusCode: Int,
    val bytes: ByteArray,
    val totalLength: Long? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RangeBytesResult) return false
        return statusCode == other.statusCode &&
            bytes.contentEquals(other.bytes) &&
            totalLength == other.totalLength
    }

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + (totalLength?.hashCode() ?: 0)
        return result
    }
}

interface AssetDownloader {
    suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int = 20 * 1024 * 1024,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
    ): ByteArray

    suspend fun fetchRangeBytes(
        url: String,
        rangeHeader: String,
        maxBytes: Int = 2 * 1024 * 1024,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
    ): RangeBytesResult?

    suspend fun <T> streamRemoteAsset(
        url: String,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
        acceptHeader: String? = null,
        block: (InputStream) -> T,
    ): T

    suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File = File(destFile.parentFile, "${destFile.name}.part"),
        maxBytes: Long = 256L * 1024L * 1024L,
        account: AccountRecord? = null,
        includeAccountAuthIfSameOrigin: Boolean = false,
        acceptHeader: String? = null,
    ): File
}
