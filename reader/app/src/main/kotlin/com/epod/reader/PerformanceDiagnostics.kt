package com.epod.reader

import android.os.Debug
import android.os.Process

data class PerformanceSnapshot(
    val coldStartMs: Long?,
    val totalPssMb: Float,
    val javaHeapUsedMb: Float,
    val cpuTimeMs: Long,
)

/**
 * Zero-polling, on-demand process performance sampler read only when opening Dev Settings
 * or tapping [Refresh].
 */
object PerformanceDiagnostics {

    fun sampleSnapshot(): PerformanceSnapshot {
        val totalPssMb = runCatching {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            memInfo.totalPss.coerceAtLeast(0) / 1024f
        }.getOrDefault(0f)

        val javaHeapUsedMb = runCatching {
            val rt = Runtime.getRuntime()
            val usedBytes = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            usedBytes.toFloat() / (1024f * 1024f)
        }.getOrDefault(0f)

        val cpuTimeMs = runCatching {
            Process.getElapsedCpuTime().coerceAtLeast(0L)
        }.getOrDefault(0L)

        return PerformanceSnapshot(
            coldStartMs = ReaderApplication.coldStartFullyDrawnMs,
            totalPssMb = totalPssMb,
            javaHeapUsedMb = javaHeapUsedMb,
            cpuTimeMs = cpuTimeMs,
        )
    }
}
