package com.epod.podcasts.ui.components

import com.epod.eink.ui.components.computeResponsiveRowHorizontalPaddingDp
import com.epod.eink.ui.components.computeResponsiveTopBarHorizontalPaddingDp
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.ui.screens.shouldUseExpandedMiniPlayerBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun `storage and performance formatters match UI spec`() {
        assertEquals("1 episode downloaded · 12.5 MB", EInkFormatters.formatStorageSummary(1, 12.5f))
        assertEquals("4 episodes downloaded · 98.0 MB", EInkFormatters.formatStorageSummary(4, 98.04f))
        assertEquals(
            "Startup: 142 ms · RAM: 38.4 MB PSS · CPU: 0.84s",
            com.epod.eink.ui.components.formatPerformanceSummary(coldStartMs = 142L, totalPssMb = 38.42f, cpuTimeMs = 840L),
        )
        assertEquals(
            "Startup: — · RAM: 24.0 MB PSS · CPU: 0.12s",
            com.epod.eink.ui.components.formatPerformanceSummary(coldStartMs = null, totalPssMb = 24.0f, cpuTimeMs = 120L),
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

        val pages = com.epod.eink.ui.components.paginateItemsByHeight(
            items = rows,
            availableHeightPx = 415,
        ) { it.heightPx }

        assertEquals(2, pages.size)
        assertEquals(listOf(1, 2, 3, 4, 5), pages[0].map { it.id })
        assertEquals(listOf(6, 7), pages[1].map { it.id })

        // Empty list returns single empty page sentinel
        assertEquals(
            listOf(emptyList<FakeRow>()),
            com.epod.eink.ui.components.paginateItemsByHeight<FakeRow>(emptyList(), 415) { it.heightPx },
        )

        // Oversized item exceeding availableHeightPx still lands 1-per-page without clipping or infinite loops
        val tinyViewportPages = com.epod.eink.ui.components.paginateItemsByHeight(
            items = listOf(FakeRow(1, 120), FakeRow(2, 120)),
            availableHeightPx = 60,
        ) { it.heightPx }
        assertEquals(listOf(listOf(1), listOf(2)), tinyViewportPages.map { p -> p.map { it.id } })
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
    fun `QueueScreen responsive horizontal padding aligns across Kompakt, cutout phones, preview override, and unfolded screens`() {
        // Kompakt 320x533: compact top bar (10dp) & rows (12dp)
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(320f, 320f, 0f, false), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(320f, 0f, false), 0.01f)

        // Kompakt preview suppresses expanded outer gutter even on tablet host
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(704f, 704f, 0f, true), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, true), 0.01f)

        // Compact phone with horizontal cutout (412dp, 24dp cutout already absorbed by MainActivity)
        assertEquals(12f, computeResponsiveTopBarHorizontalPaddingDp(364f, 412f, 24f, false), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(412f, 24f, false), 0.01f)

        // Expanded tablet/foldable (>= 600dp smallest width): 48dp aligned keyline
        assertEquals(48f, computeResponsiveTopBarHorizontalPaddingDp(704f, 704f, 0f, false), 0.01f)
        assertEquals(48f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, false), 0.01f)

        // Expanded tablet with partial cutout absorption subtracts applied cutout from 36dp outer gutter
        assertEquals(28f, computeResponsiveTopBarHorizontalPaddingDp(664f, 704f, 20f, false), 0.01f)
        assertEquals(28f, computeResponsiveRowHorizontalPaddingDp(704f, 20f, false), 0.01f)
    }
}
