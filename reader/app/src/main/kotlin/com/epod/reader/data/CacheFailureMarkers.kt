package com.epod.reader.data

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
    ): Boolean {
        if (!markerFile.exists() || !markerFile.isFile) return false
        val recordedMs = runCatching {
            markerFile.readText(StandardCharsets.UTF_8).trim().toLongOrNull()
        }.getOrNull() ?: return false
        val ageMs = currentMs - recordedMs
        return ageMs in 0L until ttlMs
    }

    fun writeTimestampAtomically(
        markerFile: File,
        currentMs: Long,
    ) {
        SafeKey.writeTextAtomically(markerFile, currentMs.toString())
        runCatching { markerFile.setLastModified(currentMs) }
    }
}
