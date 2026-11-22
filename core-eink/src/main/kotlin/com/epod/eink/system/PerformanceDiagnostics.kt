package com.epod.eink.system

import android.os.Debug
import android.os.Process
import android.os.SystemClock

data class PerformanceSnapshot(
    val coldStartMs: Long?,
    val totalPssMb: Float,
    val javaHeapUsedMb: Float,
    val cpuTimeMs: Long,
)

/**
 * Tracks process-start timestamp and one-shot Time-To-Full-Display (`reportFullyDrawn`)
 * across E-Ink apps without background polling.
 */
class ColdStartTracker(
    initialProcessStartRealtimeMs: Long = SystemClock.elapsedRealtime(),
) {
    @Volatile
    var processStartRealtimeMs: Long = initialProcessStartRealtimeMs
        private set

    @Volatile
    var coldStartFullyDrawnMs: Long? = null
        private set

    fun ensureProcessStartRecorded(nowRealtimeMs: Long = SystemClock.elapsedRealtime()) {
        if (processStartRealtimeMs <= 0L) {
            processStartRealtimeMs = nowRealtimeMs
        }
    }

    fun recordFullyDrawn(
        activityStartRealtimeMs: Long,
        nowRealtimeMs: Long = SystemClock.elapsedRealtime(),
    ) {
        if (coldStartFullyDrawnMs != null) return
        val fromProcessStart = nowRealtimeMs - processStartRealtimeMs
        val baselineMs = if (processStartRealtimeMs > 0L && fromProcessStart in 1L..60_000L) {
            processStartRealtimeMs
        } else {
            activityStartRealtimeMs
        }
        coldStartFullyDrawnMs = (nowRealtimeMs - baselineMs).coerceAtLeast(1L)
    }
}

/**
 * Zero-polling, on-demand process performance sampler read only when opening Dev Settings
 * or tapping [Refresh].
 */
object PerformanceDiagnostics {

    fun sampleSnapshot(coldStartMs: Long?): PerformanceSnapshot {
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
            coldStartMs = coldStartMs,
            totalPssMb = totalPssMb,
            javaHeapUsedMb = javaHeapUsedMb,
            cpuTimeMs = cpuTimeMs,
        )
    }
}
