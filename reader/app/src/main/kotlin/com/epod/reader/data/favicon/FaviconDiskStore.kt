package com.epod.reader.data.favicon

import com.epod.eink.storage.SafeKey
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.epod.reader.data.content.CacheFailureMarkers

/**
 * Owns atomic disk persistence, monotonic write-epoch tracking, deterministic LRU eviction,
 * failure-marker file I/O, and orphan pruning for [FaviconCacheRepository].
 *
 * Lock ordering invariant: `diskWriteMutex` is always acquired AFTER `googleProbeMutex` /
 * `fetchSemaphore`, and BEFORE `cacheClearLock` (via callbacks invoked under `diskWriteMutex`).
 */
internal class FaviconDiskStore(
    private val faviconsDir: File,
    private val maxDiskFiles: Int,
    private val nowMs: () -> Long,
) {
    private data class DiskFileSortEntry(
        val file: File,
        val lastModified: Long,
        val writeEpoch: Long,
    )

    private val writeEpoch = AtomicLong(0L)
    private val diskWriteMutex = Mutex()
    private var estimatedDiskFileCount: Int = -1
    private val lastWriteEpochByFileName = HashMap<String, Long>()

    fun currentWriteEpoch(): Long = writeEpoch.get()

    fun totalDiskBytes(): Long =
        faviconsDir.listFiles()?.sumOf { file ->
            if (file.isFile && !file.name.endsWith(".tmp")) file.length() else 0L
        } ?: 0L

    fun suffixFor(colorMode: Boolean): String =
        if (colorMode) FaviconCacheRepository.COLOR_FAVICON_SUFFIX else FaviconCacheRepository.EINK_FAVICON_SUFFIX

    fun cachedFileFor(cacheKey: String, colorMode: Boolean): File =
        SafeKey.resolveChildFile(faviconsDir, cacheKey, suffixFor(colorMode))

    fun failMarkerFileFor(cacheKey: String): File =
        SafeKey.resolveChildFile(faviconsDir, cacheKey, FaviconCacheRepository.FAIL_MARKER_SUFFIX)

    fun hasActiveDiskFile(cacheKey: String, colorMode: Boolean): Boolean {
        val file = runCatching { cachedFileFor(cacheKey, colorMode) }.getOrNull() ?: return false
        return file.exists() && file.isFile &&
            file.length() in 1L..FaviconCacheRepository.MAX_FAVICON_DOWNLOAD_BYTES.toLong()
    }

    fun readBoundedFileBytes(file: File): ByteArray? {
        if (!file.exists() || !file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > FaviconCacheRepository.MAX_FAVICON_DOWNLOAD_BYTES.toLong()) return null
        return runCatching { file.readBytes() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() && it.size <= FaviconCacheRepository.MAX_FAVICON_DOWNLOAD_BYTES }
    }

    fun touchDiskFileIfStale(file: File) {
        val now = nowMs()
        if (now - file.lastModified() > FaviconCacheRepository.LRU_TOUCH_THROTTLE_MS) {
            runCatching { file.setLastModified(now) }
        }
    }

    suspend fun clearFailureMarkers(onClearedLocked: () -> Unit) {
        diskWriteMutex.withLock {
            val files = faviconsDir.listFiles().orEmpty()
            for (file in files) {
                if (file.isFile && file.name.endsWith(FaviconCacheRepository.FAIL_MARKER_SUFFIX)) {
                    if (file.delete()) {
                        lastWriteEpochByFileName.remove(file.name)
                    }
                }
            }
            if (estimatedDiskFileCount >= 0) {
                estimatedDiskFileCount = listRegularFaviconFilesLocked().size
            }
            onClearedLocked()
        }
    }

    suspend fun pruneOrphanedFavicons(
        activeSafeStems: Set<String>,
        preserveEpochAfter: Long,
        onPrunedLocked: (survivingStems: Set<String>) -> Unit,
    ): Int = diskWriteMutex.withLock {
        var deletedDiskFiles = 0
        val survivingStems = HashSet<String>(activeSafeStems)
        val files = faviconsDir.listFiles().orEmpty()
        var remainingRegular = 0

        for (file in files) {
            if (!file.isFile || file.name.endsWith(".tmp")) continue
            val stem = stripFaviconSuffix(file.name)
            if (stem != null && (
                    stem in activeSafeStems ||
                        (lastWriteEpochByFileName[file.name] ?: 0L) > preserveEpochAfter
                    )
            ) {
                survivingStems.add(stem)
                remainingRegular++
            } else {
                if (file.delete()) {
                    deletedDiskFiles++
                }
                lastWriteEpochByFileName.remove(file.name)
            }
        }
        estimatedDiskFileCount = remainingRegular
        onPrunedLocked(survivingStems)
        deletedDiskFiles
    }

    suspend fun clearAllDiskFiles(onBeforeDeleteLocked: () -> Unit) {
        diskWriteMutex.withLock {
            onBeforeDeleteLocked()
            faviconsDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    file.delete()
                }
            }
            lastWriteEpochByFileName.clear()
            estimatedDiskFileCount = 0
        }
    }

    suspend fun writeFaviconBytesLocked(
        destFile: File,
        staleFailFile: File,
        bytes: ByteArray,
        isGenerationCurrent: () -> Boolean,
        onAfterAtomicWriteLocked: () -> Unit,
        onEvictedStemsLocked: (evictedStems: Set<String>, survivingStems: Set<String>) -> Unit,
    ): Boolean = diskWriteMutex.withLock {
        if (!isGenerationCurrent()) return@withLock false
        ensureDiskCountInitializedLocked()
        val existed = destFile.exists()
        val failExisted = staleFailFile.exists()
        SafeKey.writeBytesAtomically(destFile, bytes)
        onAfterAtomicWriteLocked()
        val now = nowMs()
        runCatching { destFile.setLastModified(now) }
        val deletedFail = failExisted && staleFailFile.delete()
        if (deletedFail) {
            lastWriteEpochByFileName.remove(staleFailFile.name)
        }
        val epoch = writeEpoch.incrementAndGet()
        lastWriteEpochByFileName[destFile.name] = epoch
        if (!existed) {
            estimatedDiskFileCount++
        }
        if (deletedFail) {
            estimatedDiskFileCount = (estimatedDiskFileCount - 1).coerceAtLeast(1)
        }
        if (estimatedDiskFileCount > maxDiskFiles) {
            enforceDiskLimitLocked(now, onEvictedStemsLocked)
        }
        true
    }

    suspend fun writeFailMarkerLocked(
        failFile: File,
        isGenerationCurrent: () -> Boolean,
        onAfterTimestampWrittenLocked: (nowMs: Long) -> Unit,
        onEvictedStemsLocked: (evictedStems: Set<String>, survivingStems: Set<String>) -> Unit,
    ) {
        diskWriteMutex.withLock {
            if (!isGenerationCurrent()) return@withLock
            ensureDiskCountInitializedLocked()
            val existed = failFile.exists()
            val now = nowMs()
            CacheFailureMarkers.writeTimestampAtomically(failFile, now)
            onAfterTimestampWrittenLocked(now)
            val epoch = writeEpoch.incrementAndGet()
            lastWriteEpochByFileName[failFile.name] = epoch
            if (!existed) {
                estimatedDiskFileCount++
            }
            if (estimatedDiskFileCount > maxDiskFiles) {
                enforceDiskLimitLocked(now, onEvictedStemsLocked)
            }
        }
    }

    suspend fun deleteCorruptActiveFile(
        file: File,
        isGenerationCurrent: () -> Boolean,
    ) {
        diskWriteMutex.withLock {
            if (!isGenerationCurrent()) return@withLock
            ensureDiskCountInitializedLocked()
            if (file.exists() && file.delete()) {
                lastWriteEpochByFileName.remove(file.name)
                if (estimatedDiskFileCount > 0) {
                    estimatedDiskFileCount--
                }
            }
        }
    }

    private fun ensureDiskCountInitializedLocked() {
        if (estimatedDiskFileCount < 0) {
            estimatedDiskFileCount = listRegularFaviconFilesLocked().size
        }
    }

    private fun listRegularFaviconFilesLocked(): List<File> =
        faviconsDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }.orEmpty()

    private fun enforceDiskLimitLocked(
        now: Long,
        onEvictedStemsLocked: (evictedStems: Set<String>, survivingStems: Set<String>) -> Unit,
    ) {
        val currentFiles = listRegularFaviconFilesLocked()
        val remaining = ArrayList<DiskFileSortEntry>(currentFiles.size)
        for (file in currentFiles) {
            val fileLastModified = file.lastModified()
            if (file.name.endsWith(FaviconCacheRepository.FAIL_MARKER_SUFFIX) &&
                now - fileLastModified >= FaviconCacheRepository.FAILURE_MARKER_TTL_MS
            ) {
                if (file.delete()) {
                    lastWriteEpochByFileName.remove(file.name)
                    continue
                }
            }
            remaining.add(
                DiskFileSortEntry(
                    file = file,
                    lastModified = fileLastModified,
                    writeEpoch = lastWriteEpochByFileName[file.name] ?: 0L,
                ),
            )
        }

        if (remaining.size > maxDiskFiles) {
            remaining.sortWith(
                compareBy<DiskFileSortEntry> { it.lastModified }
                    .thenBy { it.writeEpoch }
                    .thenBy { it.file.name },
            )
            var remainingCount = remaining.size
            val evictedStems = HashSet<String>()
            val keptFiles = ArrayList<File>(maxDiskFiles)
            for (entry in remaining) {
                val victim = entry.file
                if (remainingCount <= maxDiskFiles) {
                    keptFiles.add(victim)
                    continue
                }
                if (victim.delete()) {
                    remainingCount--
                    lastWriteEpochByFileName.remove(victim.name)
                    stripFaviconSuffix(victim.name)?.let(evictedStems::add)
                } else {
                    keptFiles.add(victim)
                }
            }
            estimatedDiskFileCount = keptFiles.size
            if (evictedStems.isNotEmpty()) {
                val survivingStems = HashSet<String>(keptFiles.size)
                for (kept in keptFiles) {
                    stripFaviconSuffix(kept.name)?.let(survivingStems::add)
                }
                onEvictedStemsLocked(evictedStems, survivingStems)
            }
        } else {
            estimatedDiskFileCount = remaining.size
        }
    }

    private fun stripFaviconSuffix(name: String): String? = when {
        name.endsWith(FaviconCacheRepository.EINK_FAVICON_SUFFIX) ->
            name.removeSuffix(FaviconCacheRepository.EINK_FAVICON_SUFFIX)
        name.endsWith(FaviconCacheRepository.COLOR_FAVICON_SUFFIX) ->
            name.removeSuffix(FaviconCacheRepository.COLOR_FAVICON_SUFFIX)
        name.endsWith(FaviconCacheRepository.FAIL_MARKER_SUFFIX) ->
            name.removeSuffix(FaviconCacheRepository.FAIL_MARKER_SUFFIX)
        else -> null
    }
}
