package com.epod.camera.data

import android.os.StatFs
import com.epod.camera.model.QueuedShotMeta
import com.epod.eink.storage.SafeKey
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class InsufficientStorageException(message: String) : IOException(message)

data class YuvPlaneInput(
    val buffer: ByteBuffer,
    val rowStride: Int,
    val pixelStride: Int,
)

/**
 * Atomic file-backed queue of raw tightly-packed I420 frames waiting to be developed.
 *
 * Write order:
 * 1. Check free space >= [MIN_FREE_BYTES] (32 MB).
 * 2. Stream tightly packed I420 (stripping row/pixel stride) to `<id>.i420.tmp`.
 * 3. Atomic rename to `<id>.i420`.
 * 4. Best-effort write `<id>.thumb.png`.
 * 5. Atomically write `<id>.json` **last** (commit marker).
 *
 * Delete order:
 * 1. Delete `<id>.json` **first** (so crashes never resurrect an orphan).
 * 2. Delete `<id>.i420` and `<id>.thumb.png`.
 */
class CaptureQueueStore(
    val queueDir: File,
    private val availableBytesProvider: (File) -> Long = { dir ->
        dir.mkdirs()
        runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(0L)
    },
    private val minFreeBytes: Long = MIN_FREE_BYTES,
) {
    private val ioLock = ReentrantLock()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _queueFlow = MutableStateFlow<List<QueuedShotMeta>>(emptyList())
    val queueFlow: StateFlow<List<QueuedShotMeta>> = _queueFlow.asStateFlow()

    private val _hasLoadedFlow = MutableStateFlow(false)
    val hasLoadedFlow: StateFlow<Boolean> = _hasLoadedFlow.asStateFlow()

    val pendingCount: Int
        get() = _queueFlow.value.size

    fun i420FileFor(id: String): File = SafeKey.resolveChildFile(queueDir, id, I420_SUFFIX)

    fun thumbFileFor(id: String): File = SafeKey.resolveChildFile(queueDir, id, THUMB_SUFFIX)

    fun metaFileFor(id: String): File = SafeKey.resolveChildFile(queueDir, id, JSON_SUFFIX)

    fun getMeta(id: String): QueuedShotMeta? =
        _queueFlow.value.firstOrNull { it.id == id }

    fun oldestPending(): QueuedShotMeta? =
        _queueFlow.value.minWithOrNull(compareBy<QueuedShotMeta> { it.timestampMs }.thenBy { it.id })

    fun existingThumbPathOrNull(id: String): String? {
        val file = thumbFileFor(id)
        return file.absolutePath.takeIf { file.isFile && file.length() > 0L }
    }

    /**
     * Streams a `YUV_420_888` frame directly into a tightly packed I420 file without allocating a
     * full-frame intermediate `ByteArray`, then writes optional thumbnail and commits `<id>.json`.
     */
    fun enqueueYuv(
        meta: QueuedShotMeta,
        yPlane: YuvPlaneInput,
        uPlane: YuvPlaneInput,
        vPlane: YuvPlaneInput,
        thumbPngBytes: ByteArray? = null,
    ): QueuedShotMeta {
        require(meta.width > 0 && meta.height > 0 && meta.width % 2 == 0 && meta.height % 2 == 0) {
            "I420 dimensions must be positive even integers: ${meta.width}x${meta.height}"
        }
        queueDir.mkdirs()
        val available = availableBytesProvider(queueDir)
        if (available < minFreeBytes) {
            throw InsufficientStorageException(
                "Need at least $minFreeBytes free bytes to capture, only $available available",
            )
        }

        val expectedBytes = expectedI420Bytes(meta.width, meta.height)
        val committedMeta = if (meta.i420Bytes == expectedBytes) meta else meta.copy(i420Bytes = expectedBytes)
        val tmpFile = SafeKey.resolveChildFile(queueDir, committedMeta.id, I420_TMP_SUFFIX)
        val finalI420 = i420FileFor(committedMeta.id)
        val thumbFile = thumbFileFor(committedMeta.id)
        val metaFile = metaFileFor(committedMeta.id)
        val maxStride = maxOf(yPlane.rowStride, uPlane.rowStride, vPlane.rowStride)
        val strideBuf = if (yPlane.pixelStride > 1 || uPlane.pixelStride > 1 || vPlane.pixelStride > 1) {
            ByteArray(maxStride)
        } else {
            null
        }

        return ioLock.withLock {
            try {
                val rowBuf = ByteArray(committedMeta.width)
                BufferedOutputStream(FileOutputStream(tmpFile), STREAM_BUFFER_BYTES).use { out ->
                    writePlane(out, yPlane, committedMeta.width, committedMeta.height, rowBuf, strideBuf)
                    val chromaW = committedMeta.width / 2
                    val chromaH = committedMeta.height / 2
                    writePlane(out, uPlane, chromaW, chromaH, rowBuf, strideBuf)
                    writePlane(out, vPlane, chromaW, chromaH, rowBuf, strideBuf)
                    out.flush()
                }
                moveAtomically(tmpFile, finalI420)
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                runCatching { finalI420.delete() }
                throw t
            }

            if (thumbPngBytes != null && thumbPngBytes.isNotEmpty()) {
                runCatching {
                    SafeKey.writeBytesAtomically(thumbFile, thumbPngBytes, syncFd = false)
                }
            }

            try {
                SafeKey.writeTextAtomically(metaFile, json.encodeToString(committedMeta), syncFd = false)
            } catch (t: Throwable) {
                runCatching { metaFile.delete() }
                runCatching { finalI420.delete() }
                runCatching { thumbFile.delete() }
                throw t
            }

            val updated = (_queueFlow.value.filterNot { it.id == committedMeta.id } + committedMeta)
                .sortedWith(NEWEST_FIRST)
            _queueFlow.value = updated
            committedMeta
        }
    }

    /**
     * Deletes a queued shot with `.json` removed **first**, followed by `.i420` and `.thumb.png`.
     */
    fun deleteShot(id: String) = ioLock.withLock {
        val metaFile = runCatching { metaFileFor(id) }.getOrNull()
        val i420File = runCatching { i420FileFor(id) }.getOrNull()
        val thumbFile = runCatching { thumbFileFor(id) }.getOrNull()
        // Delete commit marker first.
        runCatching { metaFile?.delete() }
        runCatching { i420File?.delete() }
        runCatching { thumbFile?.delete() }
        _queueFlow.value = _queueFlow.value.filterNot { it.id == id }
    }

    /**
     * Increments [QueuedShotMeta.retryCount] on transient failure. Deletes the shot if it hits
     * [MAX_RETRY_COUNT] (poison-pill guard) and returns `false`; returns `true` if kept for retry.
     */
    fun recordTransientFailure(id: String): Boolean = ioLock.withLock {
        val current = _queueFlow.value.firstOrNull { it.id == id } ?: return false
        val nextCount = current.retryCount + 1
        if (nextCount >= MAX_RETRY_COUNT) {
            deleteShot(id)
            return false
        }
        val updated = current.copy(retryCount = nextCount)
        try {
            SafeKey.writeTextAtomically(metaFileFor(id), json.encodeToString(updated), syncFd = false)
            _queueFlow.value = (_queueFlow.value.filterNot { it.id == id } + updated)
                .sortedWith(NEWEST_FIRST)
            true
        } catch (_: Throwable) {
            deleteShot(id)
            false
        }
    }

    /**
     * Scans [queueDir], prunes `*.tmp` files, orphans without `.json`, malformed `.json` files,
     * corrupt `.i420` payloads (missing or size mismatch), and shots exceeding [MAX_RETRY_COUNT].
     */
    fun recoverAndRefresh(): List<QueuedShotMeta> = ioLock.withLock {
        queueDir.mkdirs()
        val files = queueDir.listFiles().orEmpty()

        // 1. Prune all temporary files.
        for (file in files) {
            if (file.isFile && file.name.endsWith(".tmp")) {
                runCatching { file.delete() }
            }
        }

        // 2. Parse metadata markers and validate integrity.
        val validStems = HashSet<String>()
        val validMetas = ArrayList<QueuedShotMeta>()
        val remaining = queueDir.listFiles().orEmpty()
        for (file in remaining) {
            if (!file.isFile || !file.name.endsWith(JSON_SUFFIX)) continue
            val stem = file.name.removeSuffix(JSON_SUFFIX)
            val parsed = runCatching {
                json.decodeFromString<QueuedShotMeta>(file.readText())
            }.getOrNull()

            if (parsed == null || parsed.id.isBlank()) {
                runCatching { file.delete() }
                continue
            }
            val expectedStem = SafeKey.toSafeFileStem(parsed.id)
            val expectedBytes = if (parsed.width > 0 && parsed.height > 0 && parsed.width % 2 == 0 && parsed.height % 2 == 0) {
                expectedI420Bytes(parsed.width, parsed.height)
            } else {
                -1L
            }
            val i420 = runCatching { i420FileFor(parsed.id) }.getOrNull()
            val payloadValid = stem == expectedStem &&
                expectedBytes > 0L &&
                parsed.i420Bytes == expectedBytes &&
                parsed.retryCount < MAX_RETRY_COUNT &&
                i420 != null &&
                i420.isFile &&
                i420.length() == parsed.i420Bytes

            if (!payloadValid) {
                // Delete commit marker first, then siblings matching this file's own stem.
                runCatching { file.delete() }
                if (stem != expectedStem) {
                    runCatching { File(queueDir, "$stem$I420_SUFFIX").delete() }
                } else {
                    runCatching { i420?.delete() }
                }
                runCatching { File(queueDir, "$stem$THUMB_SUFFIX").delete() }
                continue
            }
            validStems.add(stem)
            validMetas.add(parsed)
        }

        // 3. Delete orphan .i420 / .thumb.png files without a valid .json commit marker.
        for (file in queueDir.listFiles().orEmpty()) {
            if (!file.isFile) continue
            val name = file.name
            val stem = when {
                name.endsWith(I420_SUFFIX) -> name.removeSuffix(I420_SUFFIX)
                name.endsWith(THUMB_SUFFIX) -> name.removeSuffix(THUMB_SUFFIX)
                else -> null
            }
            if (stem != null && stem !in validStems) {
                runCatching { file.delete() }
            }
        }

        val sorted = validMetas.sortedWith(NEWEST_FIRST)
        _queueFlow.value = sorted
        _hasLoadedFlow.value = true
        sorted
    }

    private fun writePlane(
        out: BufferedOutputStream,
        plane: YuvPlaneInput,
        width: Int,
        height: Int,
        rowBuf: ByteArray,
        strideBuf: ByteArray?,
    ) {
        val dup = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        require(pixelStride >= 1) { "pixelStride must be >= 1, got $pixelStride" }
        val rowBytes = (width - 1) * pixelStride + 1
        require(rowStride >= rowBytes) {
            "rowStride $rowStride too small for width=$width pixelStride=$pixelStride"
        }
        if (pixelStride == 1) {
            for (row in 0 until height) {
                dup.position(row * rowStride)
                dup.get(rowBuf, 0, width)
                out.write(rowBuf, 0, width)
            }
        } else {
            val scratch = strideBuf ?: ByteArray(rowStride)
            for (row in 0 until height) {
                dup.position(row * rowStride)
                dup.get(scratch, 0, rowBytes)
                var src = 0
                for (col in 0 until width) {
                    rowBuf[col] = scratch[src]
                    src += pixelStride
                }
                out.write(rowBuf, 0, width)
            }
        }
    }

    private fun moveAtomically(src: File, dest: File) {
        try {
            Files.move(
                src.toPath(),
                dest.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                src.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        const val MIN_FREE_BYTES: Long = 32L * 1024L * 1024L
        const val MAX_RETRY_COUNT: Int = 3
        const val I420_SUFFIX = ".i420"
        const val I420_TMP_SUFFIX = ".i420.tmp"
        const val THUMB_SUFFIX = ".thumb.png"
        const val JSON_SUFFIX = ".json"
        private const val STREAM_BUFFER_BYTES = 64 * 1024

        private val NEWEST_FIRST = compareByDescending<QueuedShotMeta> { it.timestampMs }
            .thenByDescending { it.id }

        fun expectedI420Bytes(width: Int, height: Int): Long =
            width.toLong() * height.toLong() * 3L / 2L
    }
}
