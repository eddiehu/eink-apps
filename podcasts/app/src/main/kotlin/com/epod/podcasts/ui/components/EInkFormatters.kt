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

    /**
     * Computes dynamic queue rows per page from measured viewport height in dp.
     * Baseline 480×800 px (~533 dp at 240 dpi -> ~377 dp list height) fits 4 roomy rows;
     * larger screens scale smoothly up to 10+ rows.
     */
    fun calculateQueueRowsPerPage(availableHeightDp: Float): Int {
        if (availableHeightDp <= 0f) return 4
        return maxOf(3, (availableHeightDp / 88f).toInt())
    }

    fun calculateChaptersPerPage(availableHeightDp: Float): Int {
        if (availableHeightDp <= 0f) return 5
        return maxOf(4, (availableHeightDp / 60f).toInt())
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
