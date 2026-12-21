package com.epod.eink.artwork

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import com.epod.eink.storage.BoundedMemoryCache
import com.epod.eink.storage.SafeKey
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Shared E-Ink & Non-E-Ink artwork RAM + disk cache coordinator owning:
 * - `4 MB` `BoundedMemoryCache<String, Bitmap>` (`RGB_565` decoded bitmaps)
 * - Per-key `Mutex` single-flight disk/network population with lock-free read fast paths and narrow maintenance lock
 * - `artworkGeneration` invalidation on [clearCache] so in-flight fetches never resurrect wiped entries
 * - Strict `CancellationException` propagation
 * - Bounded disk reads ([MAX_IMAGE_DOWNLOAD_BYTES])
 * - Offline `!colorMode` sibling fallback without poisoning the active mode's cache
 * - Safe stem-based orphan pruning ([pruneOrphanedFiles])
 */
class MonochromeArtworkCache(
    val cacheDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val colorModeProvider: () -> Boolean = { false },
    private val bitmapDecoder: (ByteArray) -> Bitmap?,
    maxMemoryBitmapBytes: Int = DEFAULT_MEMORY_BITMAP_CACHE_BYTES,
    private val maxDiskFileBytes: Int = MAX_IMAGE_DOWNLOAD_BYTES,
    previewSuffixTag: String = DEFAULT_PREVIEW_SUFFIX_TAG,
) {
    private class KeyLockEntry(val mutex: Mutex = Mutex(), var refCount: Int = 0)

    private val safePreviewTag: String = previewSuffixTag
        .trim()
        .takeIf { it.isNotEmpty() && it.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' } }
        ?: DEFAULT_PREVIEW_SUFFIX_TAG
    private val keyLocksGuard = Any()
    private val keyLocks = HashMap<String, KeyLockEntry>()
    private val maintenanceMutex = Mutex()
    private val ramCacheLock = Any()
    private val artworkGeneration = AtomicLong(0L)
    val memoryBitmapCache = BoundedMemoryCache<String, Bitmap>(maxBytes = maxMemoryBitmapBytes) { bmp ->
        runCatching { bmp.allocationByteCount }.getOrDefault(0).coerceAtLeast(1)
    }

    suspend fun <T> withKeyLock(lockKey: String, block: suspend () -> T): T {
        val entry = synchronized(keyLocksGuard) {
            val existing = keyLocks[lockKey]
            if (existing != null) {
                existing.refCount++
                existing
            } else {
                KeyLockEntry(refCount = 1).also { keyLocks[lockKey] = it }
            }
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(keyLocksGuard) {
                entry.refCount--
                if (entry.refCount <= 0 && keyLocks[lockKey] === entry) {
                    keyLocks.remove(lockKey)
                }
            }
        }
    }

    val isColorMode: Boolean
        get() = colorModeProvider()

    fun currentGeneration(): Long = artworkGeneration.get()

    fun isGenerationCurrent(expected: Long): Boolean = artworkGeneration.get() == expected

    fun suffixFor(colorMode: Boolean = isColorMode): String =
        if (colorMode) COLOR_PNG_SUFFIX else PNG_SUFFIX

    fun previewSuffixFor(colorMode: Boolean = isColorMode): String =
        ".$safePreviewTag${suffixFor(colorMode)}"

    fun stripActiveTranscodedPngSuffix(name: String): String? {
        val colorPreviewSuffix = previewSuffixFor(colorMode = true)
        val monoPreviewSuffix = previewSuffixFor(colorMode = false)
        return when {
            name.endsWith(colorPreviewSuffix) -> name.removeSuffix(colorPreviewSuffix)
            name.endsWith(monoPreviewSuffix) -> name.removeSuffix(monoPreviewSuffix)
            name.endsWith(COLOR_PNG_SUFFIX) -> name.removeSuffix(COLOR_PNG_SUFFIX)
            name.endsWith(PNG_SUFFIX) -> name.removeSuffix(PNG_SUFFIX)
            else -> null
        }
    }

    private fun keyLockFor(cacheKey: String, isPreview: Boolean): String {
        val stem = SafeKey.toSafeFileStem(cacheKey)
        return if (isPreview) "sm:$stem" else stem
    }

    fun memoryKey(
        cacheKey: String,
        colorMode: Boolean = isColorMode,
        isPreview: Boolean = false,
    ): String = when {
        isPreview && colorMode -> "thumb:color:$cacheKey"
        isPreview -> "thumb:mono:$cacheKey"
        colorMode -> "color:$cacheKey"
        else -> "mono:$cacheKey"
    }

    fun cachedFileFor(
        cacheKey: String,
        colorMode: Boolean = isColorMode,
        isPreview: Boolean = false,
    ): File = SafeKey.resolveChildFile(
        cacheDir,
        cacheKey,
        if (isPreview) previewSuffixFor(colorMode) else suffixFor(colorMode),
    )

    fun isValidDiskFile(file: File, maxBytes: Long = maxDiskFileBytes.toLong()): Boolean =
        file.exists() && file.isFile && file.length() in 1L..maxBytes

    fun readBoundedFileBytes(file: File, maxBytes: Int = maxDiskFileBytes): ByteArray? {
        if (!file.exists() || !file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > maxBytes.toLong()) return null
        return runCatching { file.readBytes() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() && it.size <= maxBytes }
    }

    fun peekCachedBitmapOrNull(cacheKey: String, isPreview: Boolean = false): Bitmap? {
        if (cacheKey.isBlank()) return null
        return memoryBitmapCache.get(memoryKey(cacheKey, isPreview = isPreview))
    }

    private inline fun runIfGenerationCurrentLocked(expectedGeneration: Long, block: () -> Unit): Boolean =
        synchronized(ramCacheLock) {
            if (artworkGeneration.get() == expectedGeneration) {
                block()
                true
            } else {
                false
            }
        }

    fun warmDiskCachedBitmapIfPresent(
        cacheKey: String,
        onDiskBytesLoaded: ((memKey: String, bytes: ByteArray) -> Unit)? = null,
    ): Bitmap? {
        if (cacheKey.isBlank()) return null
        val expectedGen = artworkGeneration.get()
        val colorMode = isColorMode
        val memKey = memoryKey(cacheKey, colorMode)
        memoryBitmapCache.get(memKey)?.let { return it }
        val cachedFile = cachedFileFor(cacheKey, colorMode)
        val diskBytes = readBoundedFileBytes(cachedFile) ?: return null
        if (!runIfGenerationCurrentLocked(expectedGen) { onDiskBytesLoaded?.invoke(memKey, diskBytes) }) {
            return null
        }
        val decoded = bitmapDecoder(diskBytes) ?: return null
        val stored = runIfGenerationCurrentLocked(expectedGen) {
            memoryBitmapCache.put(memKey, decoded)
        }
        return if (stored) decoded else null
    }

    suspend fun getOrFetchFile(
        cacheKey: String,
        colorMode: Boolean = isColorMode,
        isPreview: Boolean = false,
        fetchAndTranscodeLocked: suspend (colorMode: Boolean, expectedGeneration: Long) -> ByteArray?,
    ): File? {
        val expectedGen = artworkGeneration.get()
        return withContext(ioDispatcher) {
            if (cacheKey.isBlank() || !isGenerationCurrent(expectedGen)) return@withContext null
            val cachedFile = cachedFileFor(cacheKey, colorMode, isPreview)
            if (isValidDiskFile(cachedFile)) {
                return@withContext cachedFile
            }

            withKeyLock(keyLockFor(cacheKey, isPreview)) {
                currentCoroutineContext().ensureActive()
                if (!isGenerationCurrent(expectedGen)) return@withKeyLock null
                if (isValidDiskFile(cachedFile)) {
                    return@withKeyLock cachedFile
                }

                val transcoded = fetchAndTranscodeLocked(colorMode, expectedGen)
                if (transcoded != null && transcoded.isNotEmpty() && transcoded.size <= maxDiskFileBytes) {
                    currentCoroutineContext().ensureActive()
                    val written = maintenanceMutex.withLock {
                        if (!isGenerationCurrent(expectedGen)) {
                            false
                        } else {
                            SafeKey.writeBytesAtomically(cachedFile, transcoded, syncFd = false)
                            true
                        }
                    }
                    return@withKeyLock if (written) cachedFile else null
                }

                val siblingFallback = cachedFileFor(cacheKey, !colorMode, isPreview)
                if (isValidDiskFile(siblingFallback)) {
                    return@withKeyLock siblingFallback
                }
                null
            }
        }
    }

    suspend fun getOrFetchBytesWithModeMatch(
        cacheKey: String,
        colorMode: Boolean = isColorMode,
        isPreview: Boolean = false,
        peekMemoryBytes: ((memKey: String) -> ByteArray?)? = null,
        onExactBytesLoaded: ((memKey: String, bytes: ByteArray) -> Unit)? = null,
        fetchAndTranscodeLocked: suspend (colorMode: Boolean, expectedGeneration: Long) -> ByteArray?,
    ): Pair<ByteArray, Boolean>? {
        val expectedGen = artworkGeneration.get()
        return withContext(ioDispatcher) {
            if (cacheKey.isBlank() || !isGenerationCurrent(expectedGen)) return@withContext null
            val key = memoryKey(cacheKey, colorMode, isPreview)
            peekMemoryBytes?.invoke(key)?.let { return@withContext it to true }

            val cachedFile = cachedFileFor(cacheKey, colorMode, isPreview)
            val fastDiskBytes = readBoundedFileBytes(cachedFile)
            if (fastDiskBytes != null) {
                val stillCurrent = runIfGenerationCurrentLocked(expectedGen) {
                    onExactBytesLoaded?.invoke(key, fastDiskBytes)
                }
                return@withContext if (stillCurrent) (fastDiskBytes to true) else null
            }

            withKeyLock(keyLockFor(cacheKey, isPreview)) {
                currentCoroutineContext().ensureActive()
                if (!isGenerationCurrent(expectedGen)) return@withKeyLock null
                peekMemoryBytes?.invoke(key)?.let { return@withKeyLock it to true }

                val lockedDiskBytes = readBoundedFileBytes(cachedFile)
                if (lockedDiskBytes != null) {
                    val stillCurrent = runIfGenerationCurrentLocked(expectedGen) {
                        onExactBytesLoaded?.invoke(key, lockedDiskBytes)
                    }
                    return@withKeyLock if (stillCurrent) (lockedDiskBytes to true) else null
                }

                val transcoded = fetchAndTranscodeLocked(colorMode, expectedGen)
                if (transcoded != null && transcoded.isNotEmpty() && transcoded.size <= maxDiskFileBytes) {
                    currentCoroutineContext().ensureActive()
                    val committed = maintenanceMutex.withLock {
                        if (!isGenerationCurrent(expectedGen)) {
                            false
                        } else {
                            SafeKey.writeBytesAtomically(cachedFile, transcoded, syncFd = false)
                            runIfGenerationCurrentLocked(expectedGen) {
                                onExactBytesLoaded?.invoke(key, transcoded)
                            }
                        }
                    }
                    return@withKeyLock if (committed) (transcoded to true) else null
                }

                // Offline fallback: serve sibling artwork without poisoning the active mode's cache
                val fallbackSibling = cachedFileFor(cacheKey, !colorMode, isPreview)
                val siblingBytes = readBoundedFileBytes(fallbackSibling)
                if (siblingBytes != null && isGenerationCurrent(expectedGen)) {
                    return@withKeyLock siblingBytes to false
                }
                null
            }
        }
    }

    fun decodeAndCacheBitmap(
        memKey: String,
        expectedGeneration: Long,
        isExactModeMatch: Boolean,
        bytes: ByteArray,
        decoder: (ByteArray) -> Bitmap? = bitmapDecoder,
    ): Bitmap? {
        if (!isGenerationCurrent(expectedGeneration)) return null
        val decoded = decoder(bytes) ?: return null
        return cacheDecodedBitmapIfCurrent(
            memKey = memKey,
            expectedGeneration = expectedGeneration,
            isExactModeMatch = isExactModeMatch,
            bitmap = decoded,
        )
    }

    fun cacheDecodedBitmapIfCurrent(
        memKey: String,
        expectedGeneration: Long,
        isExactModeMatch: Boolean,
        bitmap: Bitmap,
    ): Bitmap? {
        val stillCurrent = runIfGenerationCurrentLocked(expectedGeneration) {
            if (isExactModeMatch) {
                memoryBitmapCache.put(memKey, bitmap)
            }
        }
        return if (stillCurrent) bitmap else null
    }

    suspend fun replaceModeEntry(
        cacheKey: String,
        colorMode: Boolean,
        isPreview: Boolean = false,
        transcodedBytes: ByteArray,
        expectedGeneration: Long = currentGeneration(),
        onReplacedLocked: ((memKey: String) -> Unit)? = null,
    ): Boolean = withContext(ioDispatcher) {
        if (cacheKey.isBlank() ||
            transcodedBytes.isEmpty() ||
            transcodedBytes.size > maxDiskFileBytes ||
            !isGenerationCurrent(expectedGeneration)
        ) {
            return@withContext false
        }
        withKeyLock(keyLockFor(cacheKey, isPreview)) {
            currentCoroutineContext().ensureActive()
            if (!isGenerationCurrent(expectedGeneration)) return@withKeyLock false
            maintenanceMutex.withLock {
                if (!isGenerationCurrent(expectedGeneration)) {
                    false
                } else {
                    val cachedFile = cachedFileFor(cacheKey, colorMode, isPreview)
                    val memKey = memoryKey(cacheKey, colorMode, isPreview)
                    SafeKey.writeBytesAtomically(cachedFile, transcodedBytes, syncFd = false)
                    synchronized(ramCacheLock) {
                        if (!isGenerationCurrent(expectedGeneration)) {
                            false
                        } else {
                            memoryBitmapCache.retainIf { key -> key != memKey }
                            onReplacedLocked?.invoke(memKey)
                            true
                        }
                    }
                }
            }
        }
    }

    suspend fun removeModeEntry(
        cacheKey: String,
        colorMode: Boolean,
        isPreview: Boolean = false,
        onRemovedLocked: ((memKey: String) -> Unit)? = null,
    ) = withContext(ioDispatcher) {
        if (cacheKey.isBlank()) return@withContext
        withKeyLock(keyLockFor(cacheKey, isPreview)) {
            maintenanceMutex.withLock {
                val memKey = memoryKey(cacheKey, colorMode, isPreview)
                synchronized(ramCacheLock) {
                    memoryBitmapCache.retainIf { key -> key != memKey }
                    onRemovedLocked?.invoke(memKey)
                }
                runCatching { cachedFileFor(cacheKey, colorMode, isPreview).delete() }
            }
        }
    }

    suspend fun pruneOrphanedFiles(
        retainMemoryKeyPredicate: (String) -> Boolean = { false },
        retainStemPredicate: (String) -> Boolean,
        onPrunedLocked: (() -> Unit)? = null,
    ) = withContext(ioDispatcher) {
        maintenanceMutex.withLock {
            synchronized(ramCacheLock) {
                memoryBitmapCache.retainIf(retainMemoryKeyPredicate)
                onPrunedLocked?.invoke()
            }
            val files = cacheDir.listFiles() ?: return@withLock
            for (file in files) {
                val stem = stripActiveTranscodedPngSuffix(file.name)
                if (stem == null || !retainStemPredicate(stem)) {
                    file.delete()
                }
            }
        }
    }

    suspend fun clearCache(onClearedLocked: (() -> Unit)? = null) {
        synchronized(ramCacheLock) {
            artworkGeneration.incrementAndGet()
            memoryBitmapCache.clear()
            onClearedLocked?.invoke()
        }
        withContext(ioDispatcher) {
            maintenanceMutex.withLock {
                cacheDir.listFiles()?.forEach { it.delete() }
                synchronized(ramCacheLock) {
                    artworkGeneration.incrementAndGet()
                    memoryBitmapCache.clear()
                    onClearedLocked?.invoke()
                }
            }
        }
    }

    fun clearMemoryCache() {
        memoryBitmapCache.clear()
    }

    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            memoryBitmapCache.clear()
        }
    }

    fun totalDiskBytes(): Long =
        cacheDir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    companion object {
        const val DEFAULT_MEMORY_BITMAP_CACHE_BYTES = 4 * 1024 * 1024
        const val MAX_IMAGE_DOWNLOAD_BYTES = 16 * 1024 * 1024
        const val DEFAULT_PREVIEW_SUFFIX_TAG = "sm"
        const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX
        const val COLOR_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PNG_SUFFIX
        const val PREVIEW_PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PREVIEW_SUFFIX
        const val COLOR_PREVIEW_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PREVIEW_SUFFIX

        fun isTranscodedPngName(name: String): Boolean =
            name.endsWith(COLOR_PREVIEW_PNG_SUFFIX) ||
                name.endsWith(PREVIEW_PNG_SUFFIX) ||
                name.endsWith(COLOR_PNG_SUFFIX) ||
                name.endsWith(PNG_SUFFIX)

        fun stripTranscodedPngSuffix(name: String): String? = when {
            name.endsWith(COLOR_PREVIEW_PNG_SUFFIX) -> name.removeSuffix(COLOR_PREVIEW_PNG_SUFFIX)
            name.endsWith(PREVIEW_PNG_SUFFIX) -> name.removeSuffix(PREVIEW_PNG_SUFFIX)
            name.endsWith(COLOR_PNG_SUFFIX) -> name.removeSuffix(COLOR_PNG_SUFFIX)
            name.endsWith(PNG_SUFFIX) -> name.removeSuffix(PNG_SUFFIX)
            else -> null
        }

        inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
            runCatching(block).onFailure { if (it is CancellationException) throw it }
    }
}
