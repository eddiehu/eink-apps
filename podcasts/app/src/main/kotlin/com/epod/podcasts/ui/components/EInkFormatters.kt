package com.epod.podcasts.ui.components

import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncStatus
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
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    fun formatRemainingClockTime(positionMs: Long, durationMs: Long): String {
        if (durationMs <= 0L) return "-0:00"
        val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)
        return "-${formatClockTime(remainingMs)}"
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

    fun formatSyncLabel(status: SyncStatus): String = when (status) {
        is SyncStatus.Idle -> "Sync"
        is SyncStatus.Syncing -> "Syncing…"
        is SyncStatus.Synced -> "Synced"
        is SyncStatus.Offline -> "Offline"
        is SyncStatus.Error -> "Error"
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

    /**
     * Computes dynamic queue rows per page from measured viewport height in dp and system fontScale.
     * Worst-case 2-line QueueEpisodeRow + 1.dp divider is 27.dp fixed + 74.sp text.
     */
    fun calculateQueueRowsPerPage(availableHeightDp: Float, fontScale: Float = 1f): Int {
        if (availableHeightDp <= 0f) return 3
        val scale = fontScale.coerceAtLeast(1f)
        val rowHeightDp = 27f + 74f * scale
        return (availableHeightDp / rowHeightDp).toInt().coerceAtLeast(1)
    }

    /**
     * Computes dynamic chapters per page from measured viewport height in dp and system fontScale.
     * Worst-case 2-line ChapterRow + 1.dp divider is max(57.dp, 21.dp + 40.sp).
     */
    fun calculateChaptersPerPage(availableHeightDp: Float, fontScale: Float = 1f): Int {
        if (availableHeightDp <= 0f) return 4
        val scale = fontScale.coerceAtLeast(1f)
        val rowHeightDp = maxOf(57f, 21f + 40f * scale)
        return (availableHeightDp / rowHeightDp).toInt().coerceAtLeast(1)
    }

    /**
     * Two-pass pager sizing for fixed-row lists: checks if items fit in full height without a pager bar,
     * and subtracts [pagerReserveDp] (`1.dp` divider + `46.dp` pager bar) if multiple pages are needed.
     */
    fun computePagedCounts(
        totalItems: Int,
        availableHeightDp: Float,
        pagerReserveDp: Float = PAGER_BAR_RESERVE_DP,
        perPageForHeight: (Float) -> Int,
    ): Pair<Int, Int> {
        val fullPerPage = perPageForHeight(availableHeightDp).coerceAtLeast(1)
        val initialPages = pageCount<Any>(totalItems, fullPerPage)
        if (initialPages <= 1) {
            return fullPerPage to initialPages
        }
        val reducedHeightDp = (availableHeightDp - pagerReserveDp).coerceAtLeast(80f)
        val pagedPerPage = perPageForHeight(reducedHeightDp).coerceAtLeast(1)
        return pagedPerPage to pageCount<Any>(totalItems, pagedPerPage)
    }

    fun <T> pageCount(totalItems: Int, perPage: Int): Int {
        if (totalItems <= 0 || perPage <= 0) return 1
        return (totalItems + perPage - 1) / perPage
    }

    fun <T> slicePage(items: List<T>, pageIndex: Int, perPage: Int): List<T> {
        if (items.isEmpty() || perPage <= 0) return emptyList()
        val total = (items.size + perPage - 1) / perPage
        val safePage = pageIndex.coerceIn(0, total - 1)
        val from = safePage * perPage
        val to = (from + perPage).coerceAtMost(items.size)
        return items.subList(from, to)
    }

    fun podcastMonogram(podcastTitle: String): String {
        val words = podcastTitle.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return "POD"
        return words.take(2).joinToString("") { it.first().uppercaseChar().toString() }
    }
}
