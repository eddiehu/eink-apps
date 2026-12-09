package com.epod.common

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import okhttp3.ResponseBody

class ResponseTooLargeException(
    val maxBytes: Long,
    val actualBytes: Long? = null,
    message: String = "Response exceeded max size ($maxBytes bytes)",
) : IOException(message)

object BoundedResponseReader {
    fun readBytes(
        body: ResponseBody?,
        maxBytes: Int,
        label: String = "Response",
    ): ByteArray {
        if (body == null) return ByteArray(0)
        val declaredLength = body.contentLength()
        if (declaredLength > maxBytes) {
            throw ResponseTooLargeException(
                maxBytes = maxBytes.toLong(),
                actualBytes = declaredLength,
                message = "$label exceeds max size ($declaredLength > $maxBytes bytes)",
            )
        }
        return body.byteStream().use { input ->
            val out = ByteArrayOutputStream(
                if (declaredLength in 1..262_144) declaredLength.toInt() else 8_192,
            )
            val buf = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw ResponseTooLargeException(
                        maxBytes = maxBytes.toLong(),
                        actualBytes = total.toLong(),
                        message = "$label stream exceeded max size ($maxBytes bytes)",
                    )
                }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    fun readBytesOrNull(
        body: ResponseBody?,
        maxBytes: Int,
    ): ByteArray? {
        if (body == null) return null
        val declaredLength = body.contentLength()
        if (declaredLength > maxBytes) return null
        return body.byteStream().use { input ->
            val out = ByteArrayOutputStream(
                if (declaredLength in 1..262_144) declaredLength.toInt() else 4_096,
            )
            val buf = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    fun readUtf8(
        body: ResponseBody?,
        maxBytes: Int,
        label: String = "Response",
    ): String = String(readBytes(body, maxBytes, label), StandardCharsets.UTF_8)

    fun readTruncatedUtf8(
        body: ResponseBody?,
        maxBytes: Int,
    ): String {
        if (body == null) return ""
        return body.byteStream().use { input ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 4_096))
            val buf = ByteArray(minOf(maxBytes, 4_096).coerceAtLeast(1))
            var total = 0
            while (total < maxBytes) {
                val read = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (read < 0) break
                out.write(buf, 0, read)
                total += read
            }
            String(out.toByteArray(), StandardCharsets.UTF_8)
        }
    }
}

class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    private var totalRead: Long = 0L

    override fun read(): Int {
        val b = delegate.read()
        if (b != -1) {
            totalRead += 1L
            if (totalRead > maxBytes) {
                throw ResponseTooLargeException(
                    maxBytes = maxBytes,
                    actualBytes = totalRead,
                    message = "Response stream exceeds limit ($maxBytes bytes)",
                )
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) {
            totalRead += n.toLong()
            if (totalRead > maxBytes) {
                throw ResponseTooLargeException(
                    maxBytes = maxBytes,
                    actualBytes = totalRead,
                    message = "Response stream exceeds limit ($maxBytes bytes)",
                )
            }
        }
        return n
    }

    override fun close() {
        delegate.close()
    }
}
