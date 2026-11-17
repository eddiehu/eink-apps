package com.epod.podcasts.ui.components

import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkFormattersTest {

    @Test
    fun `pagination math scales from 480x800 Mudita Kompakt to large tablets`() {
        // 480x800 px at 240 dpi -> ~533 dp total height, ~377 dp queue body height
        val kompaktRows = EInkFormatters.calculateQueueRowsPerPage(377f)
        assertEquals(4, kompaktRows)

        // 480x800 px at 160 dpi -> ~800 dp total height, ~644 dp queue body height
        val mdpiRows = EInkFormatters.calculateQueueRowsPerPage(644f)
        assertEquals(7, mdpiRows)

        // Larger 10-inch e-reader / tablet viewport (~950 dp body height)
        val tabletRows = EInkFormatters.calculateQueueRowsPerPage(950f)
        assertEquals(10, tabletRows)

        // Minimum floor of 3 rows even on constrained windows
        assertEquals(3, EInkFormatters.calculateQueueRowsPerPage(120f))

        // Page slicing and total page counts
        val items = (1..10).toList()
        assertEquals(3, EInkFormatters.pageCount<Int>(items.size, perPage = 4))
        assertEquals(listOf(1, 2, 3, 4), EInkFormatters.slicePage(items, pageIndex = 0, perPage = 4))
        assertEquals(listOf(5, 6, 7, 8), EInkFormatters.slicePage(items, pageIndex = 1, perPage = 4))
        assertEquals(listOf(9, 10), EInkFormatters.slicePage(items, pageIndex = 2, perPage = 4))
        // Out-of-bounds page clamps safely
        assertEquals(listOf(9, 10), EInkFormatters.slicePage(items, pageIndex = 99, perPage = 4))
    }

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
        assertEquals("-21:55", EInkFormatters.formatRemainingClockTime(18 * 60_000L, (39 * 60 + 55) * 1000L))

        assertEquals("44m", EInkFormatters.formatShortDuration(44 * 60L))
        assertEquals("3h 12m", EInkFormatters.formatShortDuration(3 * 3600L + 12 * 60L))
        assertEquals("< 1m", EInkFormatters.formatShortDuration(35L))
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
        assertEquals("22m left · ✓", EInkFormatters.formatQueueEpisodeMeta(nowPlaying))

        val downloading = QueuedEpisodeEntity(
            uuid = "ep-2",
            queuePosition = 1,
            podcastUuid = "pod-1",
            durationSec = 3 * 3600L + 12 * 60L,
            playedUpToMs = 0L,
            downloadStatus = DownloadStatus.DOWNLOADING,
            downloadProgressPct = 68,
        )
        assertEquals("3h 12m · ↓ 68%", EInkFormatters.formatQueueEpisodeMeta(downloading))

        val failed = downloading.copy(downloadStatus = DownloadStatus.FAILED, downloadProgressPct = 0)
        assertTrue(EInkFormatters.formatQueueEpisodeMeta(failed).endsWith("· !"))
    }

    @Test
    fun `sync and storage formatters match UI spec`() {
        assertEquals("Synced", EInkFormatters.formatSyncLabel(SyncStatus.Synced(1000L)))
        assertEquals("Syncing…", EInkFormatters.formatSyncLabel(SyncStatus.Syncing))
        assertEquals("Offline", EInkFormatters.formatSyncLabel(SyncStatus.Offline(2)))
        assertEquals("Error", EInkFormatters.formatSyncLabel(SyncStatus.Error("500")))

        assertEquals("1 episode downloaded · 12.5 MB", EInkFormatters.formatStorageSummary(1, 12.5f))
        assertEquals("4 episodes downloaded · 98.0 MB", EInkFormatters.formatStorageSummary(4, 98.04f))
    }
}
