package com.epod.podcasts.ui.components

import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.ui.screens.computePodcastDetailPaginationPlan
import com.epod.podcasts.ui.screens.computePodcastsGridPageSpec
import com.epod.podcasts.ui.screens.shouldUseExpandedMiniPlayerBar
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FEED_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs

class EInkFormattersTest {

    @Test
    fun `time and speed formatters produce concise E-Ink labels`() {
        assertEquals("0.8×", EInkFormatters.formatPlaybackSpeed(0.8f))
        assertEquals("1.0×", EInkFormatters.formatPlaybackSpeed(1.0f))
        assertEquals("1.2×", EInkFormatters.formatPlaybackSpeed(1.2f))
        assertEquals("1.5×", EInkFormatters.formatPlaybackSpeed(1.5f))
        assertEquals("2.0×", EInkFormatters.formatPlaybackSpeed(2.0f))

        assertEquals("0:00", EInkFormatters.formatClockTime(0L))
        assertEquals("18:20", EInkFormatters.formatClockTime((18 * 60 + 20) * 1000L))
        assertEquals("1:04:12", EInkFormatters.formatClockTime((3600 + 4 * 60 + 12) * 1000L))
        assertEquals("99:59:59", EInkFormatters.formatClockTime((99L * 3600L + 59L * 60L + 59L) * 1000L))
        assertEquals("-99:59:59", EInkFormatters.formatRemainingClockTime(0L, (99L * 3600L + 59L * 60L + 59L) * 1000L))
        assertEquals("120h05m", EInkFormatters.formatClockTime((120L * 3600L + 5L * 60L + 42L) * 1000L))
        assertEquals("-120h05m", EInkFormatters.formatRemainingClockTime(0L, (120L * 3600L + 5L * 60L) * 1000L))
        assertEquals("1500h", EInkFormatters.formatClockTime(1500L * 3600L * 1000L))
        assertEquals("-21:55", EInkFormatters.formatRemainingClockTime(18 * 60_000L, (39 * 60 + 55) * 1000L))

        assertEquals("44m", EInkFormatters.formatShortDuration(44 * 60L))
        assertEquals("3h 12m", EInkFormatters.formatShortDuration(3 * 3600L + 12 * 60L))
        assertEquals("< 1m", EInkFormatters.formatShortDuration(35L))
    }

    @Test
    fun `timestampTemplatesForTier selects compact constant-width tiers and guards long episodes`() {
        assertEquals(
            listOf("9:59") to listOf("-9:59"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 5 * 60_000L, positionMs = 30_000L),
            ),
        )
        assertEquals(
            listOf("59:59") to listOf("-59:59"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 36 * 60_000L, positionMs = 0L),
            ),
        )
        assertEquals(
            listOf("59:59") to listOf("-59:59"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 0L, positionMs = 0L),
            ),
        )
        assertEquals(
            listOf("9:59:59") to listOf("-9:59:59"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 2 * 3600_000L, positionMs = 45_000L),
            ),
        )
        // Dynamic-ad overrun past 1h on an episode originally listed as 59m
        assertEquals(
            listOf("9:59:59") to listOf("-9:59:59"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 59 * 60_000L, positionMs = 3605_000L),
            ),
        )
        assertEquals(
            listOf("99:59:59") to listOf("-99:59:59"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 24 * 3600_000L),
            ),
        )
        assertEquals(
            listOf("99:59:59", "999h59m") to listOf("-99:59:59", "-999h59m"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 150L * 3600_000L),
            ),
        )
        assertEquals(
            listOf("99:59:59", "999h59m", "99999h") to listOf("-99:59:59", "-999h59m", "-99999h"),
            EInkFormatters.timestampTemplatesForTier(
                EInkFormatters.timestampDurationTier(durationMs = 1200L * 3600_000L),
            ),
        )
    }

    @Test
    fun `queue episode metadata formats download state and remaining time`() {
        val nowPlaying = QueuedEpisodeEntity(
            uuid = "ep-1",
            queuePosition = 0,
            podcastUuid = "pod-1",
            durationSec = 40 * 60L,
            playedUpToMs = 18 * 60_000L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        )
        assertEquals("22m left", EInkFormatters.formatQueueEpisodeMeta(nowPlaying))

        val downloading = QueuedEpisodeEntity(
            uuid = "ep-2",
            queuePosition = 1,
            podcastUuid = "pod-1",
            durationSec = 3 * 3600L + 12 * 60L,
            playedUpToMs = 0L,
            downloadStatus = DownloadStatus.DOWNLOADING,
            downloadProgressPct = 68,
        )
        assertEquals("3h 12m · 68%", EInkFormatters.formatQueueEpisodeMeta(downloading))

        val pending = downloading.copy(downloadStatus = DownloadStatus.PENDING, downloadProgressPct = 0)
        assertEquals("3h 12m", EInkFormatters.formatQueueEpisodeMeta(pending))

        val failed = downloading.copy(downloadStatus = DownloadStatus.FAILED, downloadProgressPct = 0)
        assertTrue(EInkFormatters.formatQueueEpisodeMeta(failed).endsWith("· !"))
    }

    @Test
    fun `storage formatter matches UI spec`() {
        assertEquals("1 episode downloaded · 12.5 MB", EInkFormatters.formatStorageSummary(1, 12.5f))
        assertEquals("4 episodes downloaded · 98.0 MB", EInkFormatters.formatStorageSummary(4, 98.04f))
    }

    @Test
    fun `computeQueueRowsPerPage computes uniform row counts across Kompakt viewports and font scales`() {
        // 1.5x density: 1.dp = 2px, ~67.5.dp minCellHeight = 101px
        assertEquals(6, EInkFormatters.computeQueueRowsPerPage(availableHeightPx = 620, minCellHeightPx = 101, dividerPx = 2))
        assertEquals(5, EInkFormatters.computeQueueRowsPerPage(availableHeightPx = 548, minCellHeightPx = 101, dividerPx = 2))
        assertEquals(6, EInkFormatters.computeQueueRowsPerPage(availableHeightPx = 656, minCellHeightPx = 101, dividerPx = 2))
        // 1.3x fontScale: ~84.6.dp minCellHeight = 127px
        assertEquals(4, EInkFormatters.computeQueueRowsPerPage(availableHeightPx = 620, minCellHeightPx = 127, dividerPx = 2))
        // Tiny viewport still guarantees at least 1 row
        assertEquals(1, EInkFormatters.computeQueueRowsPerPage(availableHeightPx = 80, minCellHeightPx = 101, dividerPx = 2))
        assertEquals(1, EInkFormatters.computeQueueRowsPerPage(availableHeightPx = 0, minCellHeightPx = 101, dividerPx = 2))
    }

    @Test
    fun `computeUniformPageCount handles empty, exact multiples, and partial final pages`() {
        assertEquals(1, EInkFormatters.computeUniformPageCount(itemCount = 0, rowsPerPage = 6))
        assertEquals(1, EInkFormatters.computeUniformPageCount(itemCount = -3, rowsPerPage = 6))
        assertEquals(1, EInkFormatters.computeUniformPageCount(itemCount = 1, rowsPerPage = 6))
        assertEquals(2, EInkFormatters.computeUniformPageCount(itemCount = 12, rowsPerPage = 6))
        assertEquals(3, EInkFormatters.computeUniformPageCount(itemCount = 13, rowsPerPage = 6))
        assertEquals(2, EInkFormatters.computeUniformPageCount(itemCount = 7, rowsPerPage = 5))
    }

    @Test
    fun `shouldUseExpandedMiniPlayerBar adapts across Kompakt, preview override, phones, tablets, and non-finite inputs`() {
        // Mudita Kompakt 320x533 uses compact 46dp bar
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = 320f, maxHeightDp = 533f, isKompaktPreview = false))

        // Kompakt preview suppresses expanded bar even on phone/tablet host dimensions
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = 412f, maxHeightDp = 915f, isKompaktPreview = true))
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = 720f, maxHeightDp = 900f, isKompaktPreview = true))

        // Phone (412x915) and tablet/foldable (720x900) enable expanded 72dp bar
        assertTrue(shouldUseExpandedMiniPlayerBar(maxWidthDp = 412f, maxHeightDp = 915f, isKompaktPreview = false))
        assertTrue(shouldUseExpandedMiniPlayerBar(maxWidthDp = 720f, maxHeightDp = 900f, isKompaktPreview = false))

        // Threshold boundaries
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = 419.9f, maxHeightDp = 699.9f, isKompaktPreview = false))
        assertTrue(shouldUseExpandedMiniPlayerBar(maxWidthDp = 420f, maxHeightDp = 500f, isKompaktPreview = false))
        assertTrue(shouldUseExpandedMiniPlayerBar(maxWidthDp = 360f, maxHeightDp = 700f, isKompaktPreview = false))

        // Non-finite and non-positive values fall back safely to false
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = Float.NaN, maxHeightDp = Float.NaN, isKompaktPreview = false))
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = Float.POSITIVE_INFINITY, maxHeightDp = 500f, isKompaktPreview = false))
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = 320f, maxHeightDp = Float.NEGATIVE_INFINITY, isKompaktPreview = false))
        assertFalse(shouldUseExpandedMiniPlayerBar(maxWidthDp = -450f, maxHeightDp = 0f, isKompaktPreview = false))
    }

    @Test
    fun `EpisodePlayingStatus fromCode handles 0, null, 1, 2, 3 cleanly`() {
        assertEquals(EpisodePlayingStatus.NOT_PLAYED, EpisodePlayingStatus.fromCode(null))
        assertEquals(EpisodePlayingStatus.NOT_PLAYED, EpisodePlayingStatus.fromCode(0))
        assertEquals(EpisodePlayingStatus.NOT_PLAYED, EpisodePlayingStatus.fromCode(1))
        assertEquals(EpisodePlayingStatus.IN_PROGRESS, EpisodePlayingStatus.fromCode(2))
        assertEquals(EpisodePlayingStatus.COMPLETED, EpisodePlayingStatus.fromCode(3))
        assertEquals(EpisodePlayingStatus.NOT_PLAYED, EpisodePlayingStatus.fromCode(99))
    }

    @Test
    fun `parsePublishedEpochMs parses ISO variants and FEED_REVERSE_CHRONO_COMPARATOR sorts newest first`() {
        val zMs = parsePublishedEpochMs("2026-12-03T14:30:00Z")
        assertEquals(Instant.parse("2026-12-03T14:30:00Z").toEpochMilli(), zMs)
        assertEquals(zMs, parsePublishedEpochMs("2026-12-03T16:30:00+02:00"))
        assertEquals(zMs, parsePublishedEpochMs("2026-12-03 16:30:00+0200"))
        assertEquals(zMs, parsePublishedEpochMs("2026-12-03T14:30:00Z[UTC]"))
        assertEquals(zMs, parsePublishedEpochMs("2026-12-03T14:30:00"))
        assertEquals(
            Instant.parse("2026-12-03T00:00:00Z").toEpochMilli(),
            parsePublishedEpochMs("2026-12-03"),
        )
        assertEquals(0L, parsePublishedEpochMs(null))
        assertEquals(0L, parsePublishedEpochMs("  "))
        assertEquals(0L, parsePublishedEpochMs("not-a-date"))

        val sorted = listOf(
            FeedEpisodeEntity(uuid = "ep-b", podcastUuid = "p", publishedEpochMs = 2_000L),
            FeedEpisodeEntity(uuid = "ep-a", podcastUuid = "p", publishedEpochMs = 2_000L),
            FeedEpisodeEntity(uuid = "ep-new", podcastUuid = "p", publishedEpochMs = 5_000L),
            FeedEpisodeEntity(uuid = "ep-old", podcastUuid = "p", publishedEpochMs = 1_000L),
        ).sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
        assertEquals(listOf("ep-new", "ep-a", "ep-b", "ep-old"), sorted.map { it.uuid })
    }

    @Test
    fun `formatFeedPublishedDate and formatFeedEpisodeMeta render deterministic dates, durations, and status badges`() {
        val nowMs = Instant.parse("2026-12-04T18:00:00Z").toEpochMilli()
        val zone = ZoneOffset.UTC

        assertEquals("Today", EInkFormatters.formatFeedPublishedDate(Instant.parse("2026-12-04T06:00:00Z").toEpochMilli(), nowMs, zone))
        assertEquals("Yesterday", EInkFormatters.formatFeedPublishedDate(Instant.parse("2026-12-03T23:00:00Z").toEpochMilli(), nowMs, zone))
        assertEquals("Dec 2", EInkFormatters.formatFeedPublishedDate(Instant.parse("2026-12-02T12:00:00Z").toEpochMilli(), nowMs, zone))
        assertEquals("Nov 18 '25", EInkFormatters.formatFeedPublishedDate(Instant.parse("2025-11-18T12:00:00Z").toEpochMilli(), nowMs, zone))
        assertEquals(null, EInkFormatters.formatFeedPublishedDate(0L, nowMs, zone))

        val unplayedToday = FeedEpisodeEntity(
            uuid = "1",
            podcastUuid = "p",
            publishedEpochMs = Instant.parse("2026-12-04T09:00:00Z").toEpochMilli(),
            durationSec = 42 * 60L,
        )
        assertEquals("Today · 42m", EInkFormatters.formatFeedEpisodeMeta(unplayedToday, nowMs, zoneId = zone))

        val partialQueuedYesterday = FeedEpisodeEntity(
            uuid = "2",
            podcastUuid = "p",
            publishedEpochMs = Instant.parse("2026-12-03T09:00:00Z").toEpochMilli(),
            durationSec = 40 * 60L,
            playedUpToMs = 22 * 60_000L,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        )
        assertEquals(
            "Yesterday · 18m left · Queued",
            EInkFormatters.formatFeedEpisodeMeta(partialQueuedYesterday, nowMs, isQueued = true, zoneId = zone),
        )

        val playingDec2 = FeedEpisodeEntity(
            uuid = "3",
            podcastUuid = "p",
            publishedEpochMs = Instant.parse("2026-12-02T09:00:00Z").toEpochMilli(),
            durationSec = 47 * 60L,
            playedUpToMs = 10 * 60_000L,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        )
        assertEquals(
            "Dec 2 · 47m · Playing",
            EInkFormatters.formatFeedEpisodeMeta(playingDec2, nowMs, isNowPlaying = true, isQueued = true, zoneId = zone),
        )

        val completedDec2 = FeedEpisodeEntity(
            uuid = "4",
            podcastUuid = "p",
            publishedEpochMs = Instant.parse("2026-12-02T09:00:00Z").toEpochMilli(),
            durationSec = 47 * 60L,
            playedUpToMs = 47 * 60_000L,
            playingStatus = EpisodePlayingStatus.COMPLETED.code,
        )
        assertEquals(
            "Dec 2 · 47m · Played",
            EInkFormatters.formatFeedEpisodeMeta(completedDec2, nowMs, zoneId = zone),
        )

        val unknownAll = FeedEpisodeEntity(uuid = "5", podcastUuid = "p")
        assertEquals("Unknown", EInkFormatters.formatFeedEpisodeMeta(unknownAll, nowMs, zoneId = zone))
    }

    @Test
    fun `formatPodcastDetailEpisodeMeta and formatEpisodeMetaLine support active remaining time`() {
        val nowMs = Instant.parse("2026-12-04T18:00:00Z").toEpochMilli()
        val zone = ZoneOffset.UTC
        val ep = PodcastDetailEpisode(
            uuid = "pd-1",
            podcastUuid = "pod-1",
            podcastTitle = "Show",
            title = "Ep",
            enclosureUrl = "",
            publishedIso = "2026-12-04T09:00:00Z",
            publishedEpochMs = Instant.parse("2026-12-04T09:00:00Z").toEpochMilli(),
            durationSec = 40 * 60L,
            playedUpToMs = 15 * 60_000L,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        )
        assertEquals("Today · 25m left", EInkFormatters.formatPodcastDetailEpisodeMeta(ep, nowMs, zoneId = zone))
        assertEquals(
            "Today · 25m left · Playing",
            EInkFormatters.formatEpisodeMetaLine(
                publishedEpochMs = ep.publishedEpochMs,
                durationSec = ep.durationSec,
                playedUpToMs = ep.playedUpToMs,
                playingStatus = ep.playingStatus,
                nowEpochMs = nowMs,
                isNowPlaying = true,
                isQueued = true,
                showRemainingWhenNowPlaying = true,
                zoneId = zone,
            ),
        )
    }

    @Test
    fun `computePodcastsGridPageSpec adapts rows and cover size across 100pct and 140pct on Kompakt`() {
        val grid3Normal = computePodcastsGridPageSpec(
            availableWidthDp = 320f,
            availableHeightDp = 392f,
            columns = 3,
            showTitles = true,
            fontScale = 1.0f,
        )
        assertEquals(3, grid3Normal.columns)
        assertEquals(3, grid3Normal.rows)
        assertEquals(9, grid3Normal.itemsPerPage)
        assertTrue(grid3Normal.coverSizeDp >= 70f)

        val grid3Large = computePodcastsGridPageSpec(
            availableWidthDp = 320f,
            availableHeightDp = 392f,
            columns = 3,
            showTitles = true,
            fontScale = 1.4f,
        )
        assertEquals(3, grid3Large.columns)
        assertEquals(2, grid3Large.rows)
        assertEquals(6, grid3Large.itemsPerPage)

        val grid2Large = computePodcastsGridPageSpec(
            availableWidthDp = 320f,
            availableHeightDp = 392f,
            columns = 2,
            showTitles = true,
            fontScale = 1.4f,
        )
        assertEquals(2, grid2Large.columns)
        assertEquals(2, grid2Large.rows)
        assertEquals(4, grid2Large.itemsPerPage)

        val grid3NoTitles = computePodcastsGridPageSpec(
            availableWidthDp = 320f,
            availableHeightDp = 392f,
            columns = 3,
            showTitles = false,
            fontScale = 1.4f,
        )
        assertEquals(3, grid3NoTitles.rows)
        assertEquals(9, grid3NoTitles.itemsPerPage)
    }

    @Test
    fun `computePodcastDetailPaginationPlan budgets Page 1 below header and full height on Page 2+`() {
        val plan = computePodcastDetailPaginationPlan(
            episodeCount = 10,
            totalHeightPx = 600,
            headerHeightPx = 180,
            minCellHeightPx = 100,
            dividerPx = 2,
        )
        assertEquals(4, plan.page1Rows)
        assertEquals(5, plan.otherPageRows)
        assertEquals(3, plan.totalPages)
    }
}
