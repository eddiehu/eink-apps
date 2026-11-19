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

    fun timestampDurationTier(
        durationMs: Long,
        positionMs: Long = 0L,
    ): Int {
        val maxSec = (maxOf(durationMs, positionMs).coerceAtLeast(0L)) / 1000L
        val hours = maxSec / 3600L
        return when {
            hours >= 1000L -> 5
            hours >= 100L -> 4
            hours >= 10L -> 3
            hours >= 1L -> 2
            durationMs > 0L && maxSec < 600L -> 0
            else -> 1
        }
    }

    fun timestampTemplatesForTier(tier: Int): Pair<List<String>, List<String>> = when (tier) {
        5 -> listOf("99:59:59", "999h59m", "99999h") to listOf("-99:59:59", "-999h59m", "-99999h")
        4 -> listOf("99:59:59", "999h59m") to listOf("-99:59:59", "-999h59m")
        3 -> listOf("99:59:59") to listOf("-99:59:59")
        2 -> listOf("9:59:59") to listOf("-9:59:59")
        0 -> listOf("9:59") to listOf("-9:59")
        else -> listOf("59:59") to listOf("-59:59")
    }

    /**
     * Returns worst-case (leftElapsedTemplates, rightRemainingTemplates) for a given episode's
     * duration tier so inline timestamp slots stay compact on normal episodes, never shift width
     * mid-episode, and still accommodate 1h+, 10h+, 100h+, and 1000h+ feeds without clipping.
     */
    fun timestampTemplatesForDuration(
        durationMs: Long,
        positionMs: Long = 0L,
    ): Pair<List<String>, List<String>> =
        timestampTemplatesForTier(timestampDurationTier(durationMs = durationMs, positionMs = positionMs))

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
        stopAfterPages: Int = Int.MAX_VALUE,
        measureItemHeightPx: (T) -> Int,
    ): List<List<T>> {
        if (items.isEmpty()) return listOf(emptyList())
        val maxPx = availableHeightPx.coerceAtLeast(1)
        val maxPages = stopAfterPages.coerceAtLeast(1)
        val hasPageLimit = stopAfterPages < Int.MAX_VALUE
        val pages = mutableListOf<List<T>>()
        var currentPage = mutableListOf<T>()
        var usedPx = 0

        for (item in items) {
            val itemHeightPx = measureItemHeightPx(item).coerceAtLeast(1)
            if (currentPage.isNotEmpty() && usedPx + itemHeightPx > maxPx) {
                pages.add(currentPage)
                if (hasPageLimit && pages.size >= maxPages) {
                    return pages
                }
                currentPage = mutableListOf(item)
                usedPx = itemHeightPx
                if (hasPageLimit && pages.size + 1 >= maxPages) {
                    pages.add(currentPage)
                    return pages
                }
            } else {
                currentPage.add(item)
                usedPx += itemHeightPx
            }
        }
        if (currentPage.isNotEmpty() && (!hasPageLimit || pages.size < maxPages)) {
            pages.add(currentPage)
        }
        return pages
    }

    /**
     * Computes how many uniform fixed-height queue cells fit inside [availableHeightPx]
     * separated by `(rowsPerPage - 1)` dividers of [dividerPx] without scrolling or clipping.
     */
    fun computeQueueRowsPerPage(
        availableHeightPx: Int,
        minCellHeightPx: Int,
        dividerPx: Int,
    ): Int {
        val safeAvail = availableHeightPx.coerceAtLeast(1)
        val safeMinCell = minCellHeightPx.coerceAtLeast(1)
        val safeDiv = dividerPx.coerceAtLeast(0)
        return ((safeAvail + safeDiv) / (safeMinCell + safeDiv)).coerceAtLeast(1)
    }

    /**
     * Computes the total page count for [itemCount] items rendered in uniform pages of [rowsPerPage].
     */
    fun computeUniformPageCount(
        itemCount: Int,
        rowsPerPage: Int,
    ): Int {
        if (itemCount <= 0) return 1
        val safeRows = rowsPerPage.coerceAtLeast(1)
        return (itemCount + safeRows - 1) / safeRows
    }

    fun podcastMonogram(podcastTitle: String): String {
        val words = podcastTitle.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return "POD"
        return words.take(2).joinToString("") { it.first().uppercaseChar().toString() }
    }
}
