package com.epod.camera.data

import android.os.StatFs
import com.epod.camera.model.QueuedShotMeta
import com.epod.eink.storage.SafeKey
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class RawCaptureStats(
    val count: Int,
    val totalBytes: Long,
)

/**
 * Best-effort archive of raw tightly-packed `.i420` frames + `.json` metadata for offline film
 * filter tuning.
 *
 * Write order:
 * 1. Verify readable source `.i420` and free space >= [minFreeBytes] (64 MB default).
 * 2. Copy payload into `<stem>.i420.tmp`.
 * 3. Atomically rename to `<stem>.i420`.
 * 4. Atomically write `<stem>.json` **last** (commit marker).
 *
 * Any failure cleans up partial files for the current shot and returns `false` without throwing.
 */
class RawCaptureArchiveStore(
    val rawDir: File,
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
        prettyPrint = true
    }

    fun archive(meta: QueuedShotMeta, i420File: File): Boolean = ioLock.withLock {
        if (!i420File.isFile || !i420File.canRead()) {
            return false
        }
        var tmpFile: File? = null
        var i420Dest: File? = null
        var jsonDest: File? = null
        try {
            if (!rawDir.exists() && !rawDir.mkdirs()) {
                return false
            }
            if (availableBytesProvider(rawDir) < minFreeBytes) {
                return false
            }

            val stem = buildFileStem(meta.timestampMs, meta.id)
            tmpFile = SafeKey.resolveChildFile(rawDir, stem, I420_TMP_SUFFIX)
            i420Dest = SafeKey.resolveChildFile(rawDir, stem, I420_SUFFIX)
            jsonDest = SafeKey.resolveChildFile(rawDir, stem, JSON_SUFFIX)

            FileInputStream(i420File).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    input.copyTo(output, COPY_BUFFER_BYTES)
                    output.flush()
                }
            }
            moveAtomically(tmpFile, i420Dest)
            SafeKey.writeTextAtomically(jsonDest, json.encodeToString(meta), syncFd = false)
            true
        } catch (_: Throwable) {
            runCatching { tmpFile?.delete() }
            runCatching { jsonDest?.delete() }
            runCatching { i420Dest?.delete() }
            false
        }
    }

    fun stats(): RawCaptureStats = ioLock.withLock {
        if (!rawDir.isDirectory) return RawCaptureStats(count = 0, totalBytes = 0L)
        val files = rawDir.listFiles().orEmpty()
        var count = 0
        var totalBytes = 0L
        for (file in files) {
            if (!file.isFile) continue
            totalBytes += file.length()
            if (file.name.endsWith(I420_SUFFIX)) {
                count++
            }
        }
        RawCaptureStats(count = count, totalBytes = totalBytes)
    }

    fun clearAll(): Int = ioLock.withLock {
        if (!rawDir.isDirectory) return 0
        val files = rawDir.listFiles().orEmpty()
        val removedStems = HashSet<String>()

        // Delete .json commit markers first, then .i420 payloads, then .tmp leftovers.
        for (file in files) {
            if (file.isFile && file.name.endsWith(JSON_SUFFIX)) {
                val stem = file.name.removeSuffix(JSON_SUFFIX)
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removedStems.add(stem)
                }
            }
        }
        for (file in files) {
            if (file.isFile && file.name.endsWith(I420_SUFFIX)) {
                val stem = file.name.removeSuffix(I420_SUFFIX)
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removedStems.add(stem)
                }
            }
        }
        for (file in files) {
            if (file.isFile && file.name.endsWith(TMP_SUFFIX)) {
                runCatching { file.delete() }
            }
        }
        removedStems.size
    }

    fun formatSummary(stats: RawCaptureStats): String = Companion.formatSummary(stats)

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
        const val MIN_FREE_BYTES: Long = 64L * 1024L * 1024L
        const val I420_SUFFIX = ".i420"
        const val I420_TMP_SUFFIX = ".i420.tmp"
        const val JSON_SUFFIX = ".json"
        private const val TMP_SUFFIX = ".tmp"
        private const val COPY_BUFFER_BYTES = 64 * 1024

        fun buildFileStem(timestampMs: Long, shotId: String): String {
            val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val ts = fmt.format(Date(timestampMs))
            val alnum = SafeKey.toSafeFileStem(shotId).filter { it.isLetterOrDigit() }
            val shortId = alnum.take(8).ifEmpty { "shot0000" }
            return "RAW_${ts}_$shortId"
        }

        fun formatSummary(stats: RawCaptureStats): String {
            val mb = stats.totalBytes.toDouble() / (1024.0 * 1024.0)
            return String.format(Locale.US, "%d saved · %.1f MB", stats.count, mb)
        }
    }
}
