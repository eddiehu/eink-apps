package com.epod.podcasts.ui.components

import com.epod.podcasts.api.EpisodePlayingStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.QueuedEpisodeEntity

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
        return when (episode.downloadStatus) {
            DownloadStatus.DOWNLOADED -> timeText
            DownloadStatus.DOWNLOADING -> "$timeText · ${episode.downloadProgressPct.coerceIn(0, 99)}%"
            DownloadStatus.PENDING -> timeText
            DownloadStatus.FAILED -> "$timeText · !"
        }
    }

    private val FEED_DATE_SAME_YEAR_FORMATTER = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val FEED_DATE_OTHER_YEAR_FORMATTER = DateTimeFormatter.ofPattern("MMM d ''yy", Locale.US)

    fun formatFeedPublishedDate(
        publishedEpochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String? {
        if (publishedEpochMs <= 0L) return null
        val safeNowMs = nowEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val pubDate = Instant.ofEpochMilli(publishedEpochMs).atZone(zoneId).toLocalDate()
        val nowDate = Instant.ofEpochMilli(safeNowMs).atZone(zoneId).toLocalDate()
        val daysBetween = ChronoUnit.DAYS.between(pubDate, nowDate)
        return when {
            daysBetween in -1L..0L -> "Today"
            daysBetween == 1L -> "Yesterday"
            pubDate.year == nowDate.year -> FEED_DATE_SAME_YEAR_FORMATTER.format(pubDate)
            else -> FEED_DATE_OTHER_YEAR_FORMATTER.format(pubDate)
        }
    }

    fun formatFeedEpisodeMeta(
        episode: FeedEpisodeEntity,
        nowEpochMs: Long = System.currentTimeMillis(),
        isNowPlaying: Boolean = false,
        isQueued: Boolean = false,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = formatEpisodeMetaLine(
        publishedEpochMs = episode.publishedEpochMs,
        durationSec = episode.durationSec,
        playedUpToMs = episode.playedUpToMs,
        playingStatus = episode.playingStatus,
        nowEpochMs = nowEpochMs,
        isNowPlaying = isNowPlaying,
        isQueued = isQueued,
        zoneId = zoneId,
    )

    fun formatPodcastDetailEpisodeMeta(
        episode: PodcastDetailEpisode,
        nowEpochMs: Long = System.currentTimeMillis(),
        isNowPlaying: Boolean = false,
        isQueued: Boolean = false,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = formatEpisodeMetaLine(
        publishedEpochMs = episode.publishedEpochMs,
        durationSec = episode.durationSec,
        playedUpToMs = episode.playedUpToMs,
        playingStatus = episode.playingStatus,
        nowEpochMs = nowEpochMs,
        isNowPlaying = isNowPlaying,
        isQueued = isQueued,
        zoneId = zoneId,
    )

    fun formatEpisodeMetaLine(
        publishedEpochMs: Long,
        durationSec: Long,
        playedUpToMs: Long,
        playingStatus: Int,
        nowEpochMs: Long = System.currentTimeMillis(),
        isNowPlaying: Boolean = false,
        isQueued: Boolean = false,
        showRemainingWhenNowPlaying: Boolean = false,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val dateText = formatFeedPublishedDate(publishedEpochMs, nowEpochMs, zoneId)
        val isPlayed = !isNowPlaying && !isQueued &&
            playingStatus == EpisodePlayingStatus.COMPLETED.code
        val durationText = when {
            durationSec <= 0L -> null
            isPlayed || playedUpToMs <= 0L -> formatShortDuration(durationSec)
            isNowPlaying && !showRemainingWhenNowPlaying -> formatShortDuration(durationSec)
            else -> {
                val remSec = (durationSec - (playedUpToMs / 1000L)).coerceAtLeast(0L)
                "${formatShortDuration(remSec)} left"
            }
        }
        val statusText = when {
            isNowPlaying -> "Playing"
            isQueued -> "Queued"
            isPlayed -> "Played"
            else -> null
        }
        return listOfNotNull(dateText, durationText, statusText)
            .joinToString(" · ")
            .ifEmpty { "Unknown" }
    }

    fun formatStorageSummary(episodeCount: Int, totalMegabytes: Float): String {
        val noun = if (episodeCount == 1) "episode" else "episodes"
        return String.format(Locale.US, "%d %s downloaded · %.1f MB", episodeCount, noun, totalMegabytes)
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
