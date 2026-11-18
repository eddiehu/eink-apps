package com.epod.podcasts.ui.components

import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure formatting and layout-pagination math shared between Compose screens and JVM unit tests.
 */
object EInkFormatters {

    fun formatPlaybackSpeed(speed: Float): String {
        val tenths = (speed * 10f).roundToInt()
        val whole = tenths / 10
        val frac = tenths % 10
        return "${whole}.${frac}×"
    }

    fun formatClockTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return when {
            hours >= 1000L -> "${hours.coerceAtMost(99_999L)}h"
            hours >= 100L -> String.format(Locale.US, "%dh%02dm", hours, minutes)
            hours > 0L -> String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            else -> String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    fun formatRemainingClockTime(positionMs: Long, durationMs: Long): String {
        if (durationMs <= 0L) return "-0:00"
        val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)
        return "-${formatClockTime(remainingMs)}"
    }

    /**
     * Returns worst-case (leftElapsedTemplates, rightRemainingTemplates) for a given episode's
     * duration tier so inline timestamp slots stay compact on normal episodes, never shift width
     * mid-episode, and still accommodate 1h+, 10h+, 100h+, and 1000h+ feeds without clipping.
     */
    fun timestampTemplatesForDuration(
        durationMs: Long,
        positionMs: Long = 0L,
    ): Pair<List<String>, List<String>> {
        val maxSec = (maxOf(durationMs, positionMs).coerceAtLeast(0L)) / 1000L
        val hours = maxSec / 3600L
        return when {
            hours >= 1000L ->
                listOf("99:59:59", "999h59m", "99999h") to listOf("-99:59:59", "-999h59m", "-99999h")
            hours >= 100L ->
                listOf("99:59:59", "999h59m") to listOf("-99:59:59", "-999h59m")
            hours >= 10L ->
                listOf("99:59:59") to listOf("-99:59:59")
            hours >= 1L ->
                listOf("9:59:59") to listOf("-9:59:59")
            durationMs > 0L && maxSec < 600L ->
                listOf("9:59") to listOf("-9:59")
            else ->
                listOf("59:59") to listOf("-59:59")
        }
    }

    fun formatShortDuration(seconds: Long): String {
        val clamped = seconds.coerceAtLeast(0L)
        if (clamped in 1L..59L) return "< 1m"
        val totalMinutes = clamped / 60L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L && minutes > 0L -> "${hours}h ${minutes}m"
            hours > 0L -> "${hours}h"
            else -> "${totalMinutes}m"
        }
    }

    fun formatQueueEpisodeMeta(episode: QueuedEpisodeEntity): String {
        val timeText = when {
            episode.durationSec <= 0L -> "Unknown"
            episode.queuePosition == 0 || episode.playedUpToMs > 0L ->
                "${formatShortDuration(episode.remainingSec)} left"
            else -> formatShortDuration(episode.durationSec)
        }
        val dlIcon = when (episode.downloadStatus) {
            DownloadStatus.DOWNLOADED -> "✓"
            DownloadStatus.DOWNLOADING -> "↓ ${episode.downloadProgressPct.coerceIn(0, 99)}%"
            DownloadStatus.PENDING -> "○"
            DownloadStatus.FAILED -> "!"
        }
        return "$timeText · $dlIcon"
    }

    fun formatStorageSummary(episodeCount: Int, totalMegabytes: Float): String {
        val noun = if (episodeCount == 1) "episode" else "episodes"
        return String.format(Locale.US, "%d %s downloaded · %.1f MB", episodeCount, noun, totalMegabytes)
    }

    fun formatPerformanceSummary(
        coldStartMs: Long?,
        totalPssMb: Float,
        cpuTimeMs: Long,
    ): String {
        val startupPart = if (coldStartMs != null && coldStartMs > 0L) {
            "Startup: ${coldStartMs} ms"
        } else {
            "Startup: —"
        }
        val ramPart = String.format(Locale.US, "RAM: %.1f MB PSS", totalPssMb.coerceAtLeast(0f))
        val cpuPart = String.format(Locale.US, "CPU: %.2fs", cpuTimeMs.coerceAtLeast(0L) / 1000f)
        return "$startupPart · $ramPart · $cpuPart"
    }

    const val PAGER_BAR_RESERVE_DP = 47f

    /**
     * Greedily packs variable-height items in order into pages without exceeding [availableHeightPx].
     * Always places at least 1 item per page even on tiny viewports, and returns `listOf(emptyList())`
     * only when [items] is empty.
     */
    fun <T> paginateItemsByHeight(
        items: List<T>,
        availableHeightPx: Int,
        measureItemHeightPx: (T) -> Int,
    ): List<List<T>> {
        if (items.isEmpty()) return listOf(emptyList())
        val maxPx = availableHeightPx.coerceAtLeast(1)
        val pages = mutableListOf<List<T>>()
        var currentPage = mutableListOf<T>()
        var usedPx = 0

        for (item in items) {
            val itemHeightPx = measureItemHeightPx(item).coerceAtLeast(1)
            if (currentPage.isNotEmpty() && usedPx + itemHeightPx > maxPx) {
                pages.add(currentPage)
                currentPage = mutableListOf(item)
                usedPx = itemHeightPx
            } else {
                currentPage.add(item)
                usedPx += itemHeightPx
            }
        }
        if (currentPage.isNotEmpty()) {
            pages.add(currentPage)
        }
        return pages
    }

    fun podcastMonogram(podcastTitle: String): String {
        val words = podcastTitle.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return "POD"
        return words.take(2).joinToString("") { it.first().uppercaseChar().toString() }
    }
}
