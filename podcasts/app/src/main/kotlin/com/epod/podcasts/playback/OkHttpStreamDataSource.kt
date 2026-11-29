package com.epod.podcasts.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Media3 [HttpDataSource] backed by an OkHttp [Call.Factory] so ExoPlayer HTTP streams pass
 * through [com.epod.podcasts.api.PodcastsTransportGuardInterceptor].
 */
@OptIn(UnstableApi::class)
class OkHttpStreamDataSource private constructor(
    private val callFactory: Call.Factory,
    private val userAgent: String? = null,
    private val defaultRequestProperties: HttpDataSource.RequestProperties? = null,
) : BaseDataSource(/* isNetwork = */ true), HttpDataSource {

    class Factory(
        private val callFactory: Call.Factory,
        private val userAgent: String? = null,
    ) : HttpDataSource.Factory {
        private val defaultRequestProperties = HttpDataSource.RequestProperties()

        override fun setDefaultRequestProperties(
            defaultRequestProperties: MutableMap<String, String>,
        ): HttpDataSource.Factory {
            this.defaultRequestProperties.clearAndSet(defaultRequestProperties)
            return this
        }

        override fun createDataSource(): HttpDataSource =
            OkHttpStreamDataSource(
                callFactory = callFactory,
                userAgent = userAgent,
                defaultRequestProperties = defaultRequestProperties,
            )
    }

    private val requestProperties = HttpDataSource.RequestProperties()

    private var dataSpec: DataSpec? = null
    private var response: Response? = null
    private var responseByteStream: InputStream? = null
    private var opened: Boolean = false
    private var bytesToRead: Long = 0L
    private var bytesRead: Long = 0L

    override fun getUri(): Uri? {
        val finalUrl = response?.request?.url?.toString()
        if (finalUrl != null) {
            Uri.parse(finalUrl)?.let { return it }
        }
        return dataSpec?.uri
    }

    override fun getResponseCode(): Int =
        response?.takeIf { it.code > 0 }?.code ?: -1

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.headers?.toMultimap() ?: emptyMap()

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        bytesRead = 0L
        bytesToRead = 0L
        transferInitializing(dataSpec)

        val request = makeRequest(dataSpec)
        val executedResponse = try {
            callFactory.newCall(request).execute()
        } catch (err: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                err,
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }

        response = executedResponse
        val responseBody = executedResponse.body
        responseByteStream = responseBody?.byteStream()

        val responseCode = executedResponse.code
        if (!executedResponse.isSuccessful) {
            if (responseCode == 416) {
                val documentSize = HttpUtil.getDocumentSize(executedResponse.header("Content-Range"))
                if (dataSpec.position == documentSize && documentSize != C.LENGTH_UNSET.toLong()) {
                    closeConnectionQuietly()
                    opened = true
                    transferStarted(dataSpec)
                    return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else 0L
                }
            }
            val errorBodyBytes = runCatching {
                readBoundedBytes(responseByteStream, MAX_ERROR_BODY_BYTES)
            }.getOrNull() ?: ByteArray(0)
            val headers = executedResponse.headers.toMultimap()
            val message = executedResponse.message
            closeConnectionQuietly()
            val cause: IOException? = if (responseCode == 416) {
                DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            } else {
                null
            }
            throw HttpDataSource.InvalidResponseCodeException(
                responseCode,
                message,
                cause,
                headers,
                dataSpec,
                errorBodyBytes,
            )
        }

        val bytesToSkip = if (responseCode == 200 && dataSpec.position != 0L) {
            dataSpec.position
        } else {
            0L
        }

        bytesToRead = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            val responseLength = responseBody?.contentLength() ?: -1L
            if (responseLength != -1L) responseLength - bytesToSkip else C.LENGTH_UNSET.toLong()
        }

        opened = true
        transferStarted(dataSpec)

        try {
            skipFully(bytesToSkip, dataSpec)
        } catch (err: HttpDataSource.HttpDataSourceException) {
            closeConnectionQuietly()
            throw err
        }

        return bytesToRead
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val remaining = bytesToRead - bytesRead
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            val boundedLen = minOf(length.toLong(), remaining).toInt()
            return readInternal(buffer, offset, boundedLen)
        }
        return readInternal(buffer, offset, length)
    }

    override fun close() {
        try {
            closeConnectionQuietly()
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
            dataSpec = null
        }
    }

    private fun readInternal(buffer: ByteArray, offset: Int, length: Int): Int {
        val stream = responseByteStream ?: return C.RESULT_END_OF_INPUT
        val readCount = try {
            stream.read(buffer, offset, length)
        } catch (err: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                err,
                Util.castNonNull(dataSpec),
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
        if (readCount == -1) return C.RESULT_END_OF_INPUT
        bytesRead += readCount.toLong()
        bytesTransferred(readCount)
        return readCount
    }

    private fun makeRequest(dataSpec: DataSpec): Request {
        val url = dataSpec.uri.toString().toHttpUrlOrNull()
            ?: throw HttpDataSource.HttpDataSourceException(
                "Malformed stream URL",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )

        val builder = Request.Builder().url(url)
        val mergedHeaders = LinkedHashMap<String, String>()
        defaultRequestProperties?.snapshot?.let { mergedHeaders.putAll(it) }
        mergedHeaders.putAll(requestProperties.snapshot)
        mergedHeaders.putAll(dataSpec.httpRequestHeaders)
        for ((name, value) in mergedHeaders) {
            builder.header(name, value)
        }

        val rangeHeader = HttpUtil.buildRangeRequestHeader(dataSpec.position, dataSpec.length)
        if (rangeHeader != null) {
            builder.addHeader("Range", rangeHeader)
        }
        if (userAgent != null && mergedHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            builder.addHeader("User-Agent", userAgent)
        }
        if (!dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)) {
            builder.addHeader("Accept-Encoding", "identity")
        }

        val requestBody: RequestBody? = when (dataSpec.httpMethod) {
            DataSpec.HTTP_METHOD_POST -> {
                (dataSpec.httpBody ?: ByteArray(0)).toRequestBody(null)
            }
            DataSpec.HTTP_METHOD_HEAD -> null
            else -> null
        }
        val method = when (dataSpec.httpMethod) {
            DataSpec.HTTP_METHOD_POST -> "POST"
            DataSpec.HTTP_METHOD_HEAD -> "HEAD"
            else -> "GET"
        }
        builder.method(method, requestBody)
        return builder.build()
    }

    private fun skipFully(bytesToSkip: Long, dataSpec: DataSpec) {
        if (bytesToSkip <= 0L) return
        val stream = responseByteStream ?: throw HttpDataSource.HttpDataSourceException(
            DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE),
            dataSpec,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN,
        )
        val skipBuffer = ByteArray(4096)
        var remaining = bytesToSkip
        while (remaining > 0L) {
            if (Thread.currentThread().isInterrupted) {
                throw HttpDataSource.HttpDataSourceException(
                    InterruptedIOException(),
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            val toRead = minOf(remaining, skipBuffer.size.toLong()).toInt()
            val skipped = try {
                stream.read(skipBuffer, 0, toRead)
            } catch (err: IOException) {
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    err,
                    dataSpec,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            if (skipped == -1) {
                throw HttpDataSource.HttpDataSourceException(
                    DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE),
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            remaining -= skipped.toLong()
            bytesTransferred(skipped)
        }
    }

    private fun closeConnectionQuietly() {
        runCatching { responseByteStream?.close() }
        runCatching { response?.close() }
        responseByteStream = null
        response = null
    }

    private companion object {
        const val MAX_ERROR_BODY_BYTES = 16 * 1024

        fun readBoundedBytes(stream: InputStream?, maxBytes: Int): ByteArray {
            if (stream == null || maxBytes <= 0) return ByteArray(0)
            val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
            val buffer = ByteArray(4096)
            var remaining = maxBytes
            while (remaining > 0) {
                val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
                if (read <= 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
            return out.toByteArray()
        }
    }
}
