package com.epod.podcasts.ui.components

import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkFormattersTest {

    @Test
    fun `pagination math scales from 480x800 Mudita Kompakt to large tablets and fontScale`() {
        // 480x800 px at 240 dpi -> ~533 dp total height, ~377 dp queue body height (101 dp worst-case row)
        val kompaktRows = EInkFormatters.calculateQueueRowsPerPage(377f, fontScale = 1f)
        assertEquals(3, kompaktRows)

        // 480x800 px at 160 dpi -> ~800 dp total height, ~644 dp queue body height
        val mdpiRows = EInkFormatters.calculateQueueRowsPerPage(644f, fontScale = 1f)
        assertEquals(6, mdpiRows)

        // Larger 10-inch e-reader / tablet viewport (~950 dp body height)
        val tabletRows = EInkFormatters.calculateQueueRowsPerPage(950f, fontScale = 1f)
        assertEquals(9, tabletRows)

        // Large system fontScale (1.3x -> 27 + 74 * 1.3 = 123.2 dp/row) shrinks rows per page to prevent clipping
        assertEquals(3, EInkFormatters.calculateQueueRowsPerPage(377f, fontScale = 1.3f))
        assertEquals(5, EInkFormatters.calculateQueueRowsPerPage(644f, fontScale = 1.3f))

        // Minimum floor of 1 row even on constrained windows
        assertEquals(1, EInkFormatters.calculateQueueRowsPerPage(120f, fontScale = 1f))
        assertEquals(1, EInkFormatters.calculateQueueRowsPerPage(120f, fontScale = 1.3f))

        // Chapters per page at 1.0x (61 dp/row) vs 1.3x (73 dp/row)
        assertEquals(6, EInkFormatters.calculateChaptersPerPage(377f, fontScale = 1f))
        assertEquals(5, EInkFormatters.calculateChaptersPerPage(377f, fontScale = 1.3f))
        assertEquals(1, EInkFormatters.calculateChaptersPerPage(70f, fontScale = 1.3f))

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
    fun `pager height reservation prevents bottom clipping when items exceed single page`() {
        // 410 dp fits 4 worst-case queue rows (4 * 101 = 404 dp) without a pager bar
        val singlePage = EInkFormatters.computePagedCounts(
            totalItems = 4,
            availableHeightDp = 410f,
        ) { h -> EInkFormatters.calculateQueueRowsPerPage(h, fontScale = 1f) }
        assertEquals(4 to 1, singlePage)

        // Adding a 5th item activates the 57 dp pager bar (410 - 57 = 353 dp -> 3 rows/page, 2 pages)
        val multiPage = EInkFormatters.computePagedCounts(
            totalItems = 5,
            availableHeightDp = 410f,
        ) { h -> EInkFormatters.calculateQueueRowsPerPage(h, fontScale = 1f) }
        assertEquals(3 to 2, multiPage)

        // Chapters: 377 dp fits 6 chapters (6 * 61 = 366 dp); adding 7th reserves 57 dp -> 320 dp -> 5 chapters/page
        val singleChapterPage = EInkFormatters.computePagedCounts(
            totalItems = 6,
            availableHeightDp = 377f,
        ) { h -> EInkFormatters.calculateChaptersPerPage(h, fontScale = 1f) }
        assertEquals(6 to 1, singleChapterPage)

        val multiChapterPage = EInkFormatters.computePagedCounts(
            totalItems = 7,
            availableHeightDp = 377f,
        ) { h -> EInkFormatters.calculateChaptersPerPage(h, fontScale = 1f) }
        assertEquals(5 to 2, multiChapterPage)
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
        assertEquals(
            "Startup: 142 ms · RAM: 38.4 MB PSS · CPU: 0.84s",
            EInkFormatters.formatPerformanceSummary(coldStartMs = 142L, totalPssMb = 38.42f, cpuTimeMs = 840L),
        )
        assertEquals(
            "Startup: — · RAM: 24.0 MB PSS · CPU: 0.12s",
            EInkFormatters.formatPerformanceSummary(coldStartMs = null, totalPssMb = 24.0f, cpuTimeMs = 120L),
        )
    }

    @Test
    fun `paginateItemsByHeight packs mixed 1-line and 2-line items tighter than worst-case fixed chunking`() {
        data class FakeRow(val id: Int, val heightPx: Int)

        // Viewport = 415px. Worst-case 95px fixed row math only fits floor(415 / 95) = 4 items!
        // With actual heights (four 1-line 75px items + one 2-line 95px item = 395px <= 415px),
        // dynamic height packing cleanly fits 5 items on page 1 and places the remaining 2 on page 2.
        val rows = listOf(
            FakeRow(1, 75),
            FakeRow(2, 95),
            FakeRow(3, 75),
            FakeRow(4, 75),
            FakeRow(5, 75),
            FakeRow(6, 95),
            FakeRow(7, 75),
        )

        val pages = EInkFormatters.paginateItemsByHeight(
            items = rows,
            availableHeightPx = 415,
        ) { it.heightPx }

        assertEquals(2, pages.size)
        assertEquals(listOf(1, 2, 3, 4, 5), pages[0].map { it.id })
        assertEquals(listOf(6, 7), pages[1].map { it.id })

        // Empty list returns single empty page sentinel
        assertEquals(
            listOf(emptyList<FakeRow>()),
            EInkFormatters.paginateItemsByHeight<FakeRow>(emptyList(), 415) { it.heightPx },
        )

        // Oversized item exceeding availableHeightPx still lands 1-per-page without clipping or infinite loops
        val tinyViewportPages = EInkFormatters.paginateItemsByHeight(
            items = listOf(FakeRow(1, 120), FakeRow(2, 120)),
            availableHeightPx = 60,
        ) { it.heightPx }
        assertEquals(listOf(listOf(1), listOf(2)), tinyViewportPages.map { p -> p.map { it.id } })
    }
}
