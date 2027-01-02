package com.epod.reader.data.content

import com.epod.eink.storage.SafeKey
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Shared 24-hour `.fail` / `.animfail` marker helpers for reader disk caches.
 */
internal object CacheFailureMarkers {
    const val FAILURE_MARKER_TTL_MS = 24L * 60L * 60L * 1000L

    fun isFresh(
        markerFile: File,
        currentMs: Long,
        ttlMs: Long = FAILURE_MARKER_TTL_MS,
    ): Boolean = freshUntilMs(markerFile, currentMs, ttlMs) != null

    fun freshUntilMs(
        markerFile: File,
        currentMs: Long,
        ttlMs: Long = FAILURE_MARKER_TTL_MS,
    ): Long? {
        if (!markerFile.exists() || !markerFile.isFile) return null
        val recordedMs = runCatching {
            markerFile.readText(StandardCharsets.UTF_8).trim().toLongOrNull()
        }.getOrNull() ?: return null
        val ageMs = currentMs - recordedMs
        return if (ageMs in 0L until ttlMs) recordedMs + ttlMs else null
    }

    fun writeTimestampAtomically(
        markerFile: File,
        currentMs: Long,
        syncFd: Boolean = false,
    ) {
        SafeKey.writeTextAtomically(markerFile, currentMs.toString(), syncFd = syncFd)
        runCatching { markerFile.setLastModified(currentMs) }
    }
}
