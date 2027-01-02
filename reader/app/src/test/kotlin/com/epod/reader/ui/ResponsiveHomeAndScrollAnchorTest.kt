package com.epod.reader.ui

import com.epod.reader.testutil.KOMPAKT_TEST_VIEWPORTS
import com.epod.reader.ui.screens.computeArticleMetaRowHeightDp
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.ReaderStatusClockBatteryState
import com.epod.reader.ui.screens.extractBatteryPercent
import org.junit.Assert.assertNull
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.ui.screens.ContinuousScrollAnchor
import com.epod.reader.ui.screens.ContinuousScrollPageMetrics
import com.epod.reader.ui.screens.ContinuousScrollTarget
import com.epod.reader.ui.screens.captureContinuousScrollAnchor
import com.epod.reader.ui.screens.computeAdaptiveArticleRowsPerPage
import com.epod.reader.ui.screens.computeFeedDirectoryRowsPerPage
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleMinTwoLineNoSnippetSlotDp
import com.epod.reader.ui.screens.computeContinuousScrollPage0CutoutTrimPx
import com.epod.reader.ui.screens.computeContinuousScrollPageMetrics
import com.epod.reader.ui.screens.computeContinuousScrollProgressFraction
import com.epod.reader.ui.screens.computeFeedUnseenScrollTailMinHeightDp
import com.epod.reader.ui.screens.isContinuousReaderTopHeaderDocked
import com.epod.reader.ui.screens.resolveArticleSnippetMaxLines
import com.epod.reader.ui.screens.resolveContinuousScrollTarget
import com.epod.reader.ui.screens.shouldPropagateReaderScrollOverlayChange
import com.epod.reader.ui.screens.shouldShowContinuousTopBarDivider
import com.epod.reader.ui.screens.shouldShowReaderTopBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.home.HomePaginationHelper

class ResponsiveHomeAndScrollAnchorTest {

    @Test
    fun articleRowLayout_fitsTwoLineTitlesAcrossKompaktViewportsWithoutOverflow() {
        for (availableHeightDp in KOMPAKT_TEST_VIEWPORTS) {
            val spec = computeArticleRowLayout(availableHeightDp = availableHeightDp)
            assertEquals("Expected 2-line title for height $availableHeightDp", 2, spec.titleMaxLines)
            val expectedSnippetMaxLines = if (availableHeightDp >= 413f) 2 else 1
            assertEquals(
                "Expected $expectedSnippetMaxLines-line snippet for height $availableHeightDp",
                expectedSnippetMaxLines,
                spec.snippetMaxLines,
            )
            val textHeightDp = (if (spec.snippetMaxLines == 2) 74f else 57f) + computeArticleMetaRowHeightDp(1f)
            assertTrue(
                "Expected no overflow for height $availableHeightDp (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
        }

        val largeScaleSpec = computeArticleRowLayout(
            availableHeightDp = 413.33f,
            fontScale = 1.35f,
        )
        assertEquals(2, largeScaleSpec.titleMaxLines)
        assertEquals(0, largeScaleSpec.snippetMaxLines)
        assertEquals(0, largeScaleSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            largeScaleSpec.verticalPaddingDp * 2f + largeScaleSpec.rowGapDp +
                40f * 1.35f + computeArticleMetaRowHeightDp(1.35f) <=
                largeScaleSpec.slotHeightDp + 0.01f,
        )
    }


    @Test
    fun computeArticleItemsPerPage_keepsFourOnKompaktAndScalesWithComfortablePadding() {
        for (kompaktHeight in KOMPAKT_TEST_VIEWPORTS.filter { it <= 450f }) {
            assertEquals(
                "Expected 4 rows for Kompakt viewport $kompaktHeight",
                4,
                computeArticleItemsPerPage(availableHeightDp = kompaktHeight),
            )
        }

        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 530f))
        assertEquals(5, computeArticleItemsPerPage(availableHeightDp = 560f))
        assertEquals(5, computeArticleItemsPerPage(availableHeightDp = 620f, fontScale = 1.15f))
        assertEquals(6, computeArticleItemsPerPage(availableHeightDp = 650f))
        assertEquals(7, computeArticleItemsPerPage(availableHeightDp = 750f))
        assertEquals(8, computeArticleItemsPerPage(availableHeightDp = 900f))

        // Larger font scales fit fewer rows on the same viewport
        assertEquals(6, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1f))
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.3f))
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.5f))

        // Directory rows also scale beyond 14 on large E-Ink tablets (up to 24)
        assertEquals(13, computeFeedDirectoryRowsPerPage(availableHeightDp = 600f, fontScale = 1f))
        assertEquals(19, computeFeedDirectoryRowsPerPage(availableHeightDp = 900f, fontScale = 1f))
        assertEquals(24, computeFeedDirectoryRowsPerPage(availableHeightDp = 1400f, fontScale = 1f))

        for (heightDp in KOMPAKT_TEST_VIEWPORTS + listOf(530f, 560f, 650f, 750f, 900f)) {
            val rows = computeArticleItemsPerPage(availableHeightDp = heightDp)
            val spec = computeArticleRowLayout(availableHeightDp = heightDp, rowsPerPage = rows)
            assertEquals(2, spec.titleMaxLines)
            val textHeightDp = (if (spec.snippetMaxLines == 2) 74f else 57f) + computeArticleMetaRowHeightDp(1f)
            assertTrue(
                "Expected no overflow for height $heightDp, rows=$rows (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
            if (rows > ReaderViewModel.ARTICLES_PER_PAGE) {
                assertEquals(2, spec.snippetMaxLines)
                assertTrue(
                    "Expected >= 5dp vertical padding for dynamic rows=$rows at height=$heightDp",
                    spec.verticalPaddingDp >= 5f,
                )
            }
        }

        // Sync banner reducing inner height on a tall screen tightens padding without overflow
        val outerRows = computeArticleItemsPerPage(availableHeightDp = 650f)
        assertEquals(6, outerRows)
        val bannerSpec = computeArticleRowLayout(availableHeightDp = 611f, rowsPerPage = outerRows)
        assertEquals(2, bannerSpec.titleMaxLines)
        assertEquals(2, bannerSpec.snippetMaxLines)
        assertTrue(
            bannerSpec.verticalPaddingDp * 2f + bannerSpec.rowGapDp * 2f +
                74f + computeArticleMetaRowHeightDp(1f) <=
                bannerSpec.slotHeightDp + 0.01f,
        )

        // Large fontScale (1.5f) with sync banner height reduction also fits without overflow
        val largeScaleOuterRows = computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.5f)
        assertEquals(4, largeScaleOuterRows)
        val largeScaleBannerSpec = computeArticleRowLayout(
            availableHeightDp = 611f,
            fontScale = 1.5f,
            rowsPerPage = largeScaleOuterRows,
        )
        assertEquals(2, largeScaleBannerSpec.titleMaxLines)
        assertEquals(2, largeScaleBannerSpec.snippetMaxLines)
        assertTrue(
            largeScaleBannerSpec.verticalPaddingDp * 2f + largeScaleBannerSpec.rowGapDp * 2f +
                74f * 1.5f + computeArticleMetaRowHeightDp(1.5f) <=
                largeScaleBannerSpec.slotHeightDp + 0.01f,
        )
        val kompaktLargeScaleBannerRows = computeArticleItemsPerPage(availableHeightDp = 413.33f, fontScale = 1.5f)
        assertEquals(4, kompaktLargeScaleBannerRows)
        val kompaktLargeScaleBannerSpec = computeArticleRowLayout(
            availableHeightDp = 374.33f,
            fontScale = 1.5f,
            rowsPerPage = kompaktLargeScaleBannerRows,
        )
        assertEquals(2, kompaktLargeScaleBannerSpec.titleMaxLines)
        assertEquals(0, kompaktLargeScaleBannerSpec.snippetMaxLines)
        assertEquals(0, kompaktLargeScaleBannerSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            kompaktLargeScaleBannerSpec.verticalPaddingDp * 2f + kompaktLargeScaleBannerSpec.rowGapDp +
                40f * 1.5f + computeArticleMetaRowHeightDp(1.5f) <=
                kompaktLargeScaleBannerSpec.slotHeightDp + 0.01f,
        )
    }


    @Test
    fun extractBatteryPercent_computesClampedPercentAndRejectsInvalidOrNullInputs() {
        assertNull(extractBatteryPercent(null))
        assertNull(extractBatteryPercent(level = -1, scale = 100))
        assertNull(extractBatteryPercent(level = 50, scale = 0))
        assertNull(extractBatteryPercent(level = 50, scale = -10))
        assertEquals(0, extractBatteryPercent(level = 0, scale = 100))
        assertEquals(75, extractBatteryPercent(level = 75, scale = 100))
        assertEquals(67, extractBatteryPercent(level = 2, scale = 3))
        assertEquals(100, extractBatteryPercent(level = 120, scale = 100))
    }


    @Test
    fun readerStatusClockBatteryState_samplesOnlyOnPageFlipJumpDocChangeOrResume() {
        var nowMs = 1_000L
        var batteryPct: Int? = 84
        var clockCalls = 0
        var batteryCalls = 0
        val state = ReaderStatusClockBatteryState(
            nowMsProvider = {
                clockCalls++
                nowMs
            },
            batteryPercentProvider = {
                batteryCalls++
                batteryPct
            },
        )

        // Initial active sample reads clock + battery once
        val initial = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 0, jumpSeq = 0L)
        assertEquals(1_000L, initial.nowEpochMs)
        assertEquals(84, initial.batteryPercent)
        assertEquals(1, clockCalls)
        assertEquals(1, batteryCalls)

        // Repeated recompositions on the same page do NOT re-sample even when clock/battery change
        nowMs = 61_000L
        batteryPct = 83
        val idleRecompose = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 0, jumpSeq = 0L)
        assertEquals(1_000L, idleRecompose.nowEpochMs)
        assertEquals(84, idleRecompose.batteryPercent)
        assertEquals(1, clockCalls)
        assertEquals(1, batteryCalls)

        // Page flip triggers immediate fresh sample
        val flipped = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 1, jumpSeq = 0L)
        assertEquals(61_000L, flipped.nowEpochMs)
        assertEquals(83, flipped.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Same-page jump (jumpSeq change) triggers fresh sample
        nowMs = 121_000L
        batteryPct = 82
        val jumped = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 1, jumpSeq = 1L)
        assertEquals(121_000L, jumped.nowEpochMs)
        assertEquals(82, jumped.batteryPercent)
        assertEquals(3, clockCalls)
        assertEquals(3, batteryCalls)

        // Document change triggers fresh sample; transient null preserves prior battery percent
        nowMs = 181_000L
        batteryPct = null
        val docChanged = state.sampleIfNeeded(isActive = true, docId = "doc-2", pageIndex = 1, jumpSeq = 1L)
        assertEquals(181_000L, docChanged.nowEpochMs)
        assertEquals(82, docChanged.batteryPercent)
        assertEquals(4, clockCalls)
        assertEquals(4, batteryCalls)

        // Inactive (paused/screen-off) performs zero battery IPC and caches snapshot, then re-samples on resume
        nowMs = 241_000L
        batteryPct = 80
        val inactive = state.sampleIfNeeded(isActive = false, docId = "doc-2", pageIndex = 1, jumpSeq = 1L)
        assertEquals(181_000L, inactive.nowEpochMs)
        assertEquals(82, inactive.batteryPercent)
        assertEquals(4, clockCalls)
        assertEquals(4, batteryCalls)

        val resumed = state.sampleIfNeeded(isActive = true, docId = "doc-2", pageIndex = 1, jumpSeq = 1L)
        assertEquals(241_000L, resumed.nowEpochMs)
        assertEquals(80, resumed.batteryPercent)
        assertEquals(5, clockCalls)
        assertEquals(5, batteryCalls)
    }


    @Test
    fun readerStatusClockBatteryState_resamplesWhenRevealingClockWhileActiveAndNeverWhileInactive() {
        var nowMs = 10_000L
        var batteryPct: Int? = 90
        var clockCalls = 0
        var batteryCalls = 0
        val state = ReaderStatusClockBatteryState(
            nowMsProvider = {
                clockCalls++
                nowMs
            },
            batteryPercentProvider = {
                batteryCalls++
                batteryPct
            },
        )

        // Initial sample with clock hidden (compact chapter view)
        val initial = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = false,
        )
        assertEquals(10_000L, initial.nowEpochMs)
        assertEquals(90, initial.batteryPercent)
        assertEquals(1, clockCalls)
        assertEquals(1, batteryCalls)

        // Same page after >1m: revealing clock (false -> true) triggers immediate fresh sample
        nowMs = 95_000L
        batteryPct = 88
        val revealed = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(95_000L, revealed.nowEpochMs)
        assertEquals(88, revealed.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Repeated recomposition while clock stays true does NOT re-sample
        nowMs = 120_000L
        batteryPct = 87
        val steadyTrue = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(95_000L, steadyTrue.nowEpochMs)
        assertEquals(88, steadyTrue.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Hiding clock back to chapter (true -> false) does NOT waste a sample
        val hiddenAgain = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = false,
        )
        assertEquals(95_000L, hiddenAgain.nowEpochMs)
        assertEquals(88, hiddenAgain.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Flipping false -> true while inactive (screen-off/paused) performs zero sampling
        nowMs = 180_000L
        batteryPct = 85
        val inactiveReveal = state.sampleIfNeeded(
            isActive = false,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(95_000L, inactiveReveal.nowEpochMs)
        assertEquals(88, inactiveReveal.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Resuming active samples fresh
        val resumed = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(180_000L, resumed.nowEpochMs)
        assertEquals(85, resumed.batteryPercent)
        assertEquals(3, clockCalls)
        assertEquals(3, batteryCalls)
    }


    @Test
    fun feedUnseenScrolledPastIdsToMark_handlesBoundsSeenAndSessionSeen() {
        val docs = listOf(
            ReaderDocumentEntity(
                id = "u1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen 1",
                isSeen = false,
            ),
            ReaderDocumentEntity(
                id = "s2",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Already Seen 2",
                isSeen = true,
            ),
            ReaderDocumentEntity(
                id = "ss3",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Session Seen 3",
                isSeen = false,
            ),
            ReaderDocumentEntity(
                id = "u4",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen 4",
                isSeen = false,
            ),
        )

        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = emptyList(),
                firstVisibleItemIndex = 2,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 0,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = -1,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            listOf("u1"),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 3,
                sessionSeenIds = setOf("ss3"),
            ),
        )
        assertEquals(
            listOf("u1", "u4"),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 99,
                sessionSeenIds = setOf("ss3"),
            ),
        )
    }


    @Test
    fun `continuous scroll docked top bar helpers coordinate clearance, docked state, divider elevation, and progress`() {
        // 1. Cutout trim removes redundant cutout padding above user margin on Page 0
        assertEquals(42, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 66, userVerticalMarginPx = 24, firstSliceYPx = 66))
        assertEquals(0, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 24, userVerticalMarginPx = 24, firstSliceYPx = 24))
        assertEquals(10, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 66, userVerticalMarginPx = 24, firstSliceYPx = 10))
        assertEquals(66, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 66, userVerticalMarginPx = -10, firstSliceYPx = null))

        // 2. Docked header state: only active in continuous scroll when exposing top padding (or pre-layout page 0)
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = false, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertTrue(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = null, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 0, fallbackCurrentPage = 0))
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = null, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 0, fallbackCurrentPage = 3))
        assertTrue(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertTrue(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = -96, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = -120, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 1, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))

        // 3. Divider & surface elevation stay hidden during loading / at scroll <= top margin,
        // then appear once scrolled into body content, when elevated by sheet/confirm, or in paginated mode
        assertFalse(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 0, isContentLoaded = false))
        assertFalse(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 24))
        assertFalse(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 24, page0TopMarginPx = 24))
        assertTrue(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 25, page0TopMarginPx = 24))
        assertTrue(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 24, forceElevatedSurface = true))
        assertTrue(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = false, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 24))

        // 4. Unified top bar stays pinned across scroll transitions whenever lockOverlayExpanded (picker/sheet/confirm) is active,
        // and overscroll expand triggers do not ping-pong showOverlay while docked and unlocked
        assertFalse(shouldShowReaderTopBar(showOverlay = false, isTopHeaderDocked = false, lockOverlayExpanded = false))
        assertTrue(shouldShowReaderTopBar(showOverlay = false, isTopHeaderDocked = true, lockOverlayExpanded = false))
        assertTrue(shouldShowReaderTopBar(showOverlay = true, isTopHeaderDocked = false, lockOverlayExpanded = false))
        assertTrue(shouldShowReaderTopBar(showOverlay = false, isTopHeaderDocked = false, lockOverlayExpanded = true))
        assertFalse(shouldPropagateReaderScrollOverlayChange(collapsed = false, isTopHeaderDocked = true, showOverlay = false, lockOverlayExpanded = false))
        assertTrue(shouldPropagateReaderScrollOverlayChange(collapsed = true, isTopHeaderDocked = true, showOverlay = false, lockOverlayExpanded = false))
        assertTrue(shouldPropagateReaderScrollOverlayChange(collapsed = false, isTopHeaderDocked = false, showOverlay = false, lockOverlayExpanded = false))
        assertTrue(shouldPropagateReaderScrollOverlayChange(collapsed = false, isTopHeaderDocked = true, showOverlay = false, lockOverlayExpanded = true))

        // 5. Progress fraction accounts accurately for beforeContentPaddingPx
        // pageItemHeights=[500, 500], beforeContentPadding=100, viewport=500 -> total=1100, maxScroll=600
        val paddedPages = intArrayOf(500, 500)
        assertEquals(0f, computeContinuousScrollProgressFraction(paddedPages, 0, 0, 500, canScrollForward = true, canScrollBackward = false, beforeContentPaddingPx = 100), 1e-6f)
        assertEquals(0.5f, computeContinuousScrollProgressFraction(paddedPages, 0, 300, 500, canScrollForward = true, canScrollBackward = true, beforeContentPaddingPx = 100), 1e-6f)
        assertEquals(1f, computeContinuousScrollProgressFraction(paddedPages, 1, 100, 500, canScrollForward = false, canScrollBackward = true, beforeContentPaddingPx = 100), 1e-6f)
    }


    @Test
    fun articleRowLayout_compactViewportOnKompakt_fitsFourRowsWithoutOverflow() {
        // Reduced compact viewports (e.g. 3-button nav or sync banners subtracting ~43.5dp) still fit 4 rows
        val reducedChromeDp = 43.5f
        val previewCompact = 437.33f - reducedChromeDp // 393.83f
        val gestureNavCompact = 413.33f - reducedChromeDp // 369.83f
        val threeButtonNavAfterBar = 365.33f - reducedChromeDp // 321.83f

        for (heightDp in listOf(previewCompact, gestureNavCompact)) {
            assertEquals(4, computeArticleItemsPerPage(availableHeightDp = heightDp, fontScale = 1.0f))
            assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = heightDp, fontScale = 1.0f))
            val spec = computeArticleRowLayout(availableHeightDp = heightDp, fontScale = 1.0f, rowsPerPage = 4)
            assertEquals("Expected 2-line title at height $heightDp", 2, spec.titleMaxLines)
            assertEquals("Expected 1-line snippet at height $heightDp", 1, spec.snippetMaxLines)
            assertEquals(
                "Expected single-line title to free a 2-line snippet at height $heightDp",
                2,
                spec.singleLineTitleSnippetMaxLines,
            )
            assertEquals(
                2,
                resolveArticleSnippetMaxLines(
                    titleLineCount = 1,
                    snippetMaxLines = spec.snippetMaxLines,
                    singleLineTitleSnippetMaxLines = spec.singleLineTitleSnippetMaxLines,
                ),
            )
            assertEquals(
                1,
                resolveArticleSnippetMaxLines(
                    titleLineCount = 2,
                    snippetMaxLines = spec.snippetMaxLines,
                    singleLineTitleSnippetMaxLines = spec.singleLineTitleSnippetMaxLines,
                ),
            )
            val textHeightDp = 57f + computeArticleMetaRowHeightDp(1.0f)
            assertTrue(
                "Expected no overflow at height $heightDp (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
            val singleLineTitleExpandedHeightDp = 54f + computeArticleMetaRowHeightDp(1.0f)
            assertTrue(
                "Expected no overflow for 1-line title + 2-line snippet at height $heightDp (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + singleLineTitleExpandedHeightDp <=
                    spec.slotHeightDp + 0.01f,
            )

            // Even at 1.5x font scale, 4 rows still fit without scrolling on Kompakt Preview & gesture nav
            assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = heightDp, fontScale = 1.5f))
        }

        // 3-button nav on Kompakt keeps 4 rows at 1.0x by hiding snippets to preserve 2-line titles
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.0f))
        assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.0f))
        val threeButtonSpec = computeArticleRowLayout(
            availableHeightDp = threeButtonNavAfterBar,
            fontScale = 1.0f,
            rowsPerPage = 4,
        )
        assertEquals(2, threeButtonSpec.titleMaxLines)
        assertEquals(0, threeButtonSpec.snippetMaxLines)
        assertEquals(0, threeButtonSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            threeButtonSpec.verticalPaddingDp * 2f + threeButtonSpec.rowGapDp +
                40f + computeArticleMetaRowHeightDp(1.0f) <=
                threeButtonSpec.slotHeightDp + 0.01f,
        )

        // Two-line titles take priority over 1-line title + snippet before dropping to extreme compact fallback
        val prioritizeTitleSpec = computeArticleRowLayout(
            availableHeightDp = 325f,
            fontScale = 1.0f,
            rowsPerPage = 4,
        )
        assertEquals(2, prioritizeTitleSpec.titleMaxLines)
        assertEquals(0, prioritizeTitleSpec.snippetMaxLines)
        assertEquals(0, prioritizeTitleSpec.singleLineTitleSnippetMaxLines)

        val extremeCompactSpec = computeArticleRowLayout(
            availableHeightDp = 220f,
            fontScale = 1.0f,
            rowsPerPage = 4,
        )
        assertEquals(1, extremeCompactSpec.titleMaxLines)
        assertEquals(0, extremeCompactSpec.snippetMaxLines)
        assertEquals(0, extremeCompactSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            extremeCompactSpec.verticalPaddingDp * 2f + extremeCompactSpec.rowGapDp +
                20f + computeArticleMetaRowHeightDp(1.0f) <=
                extremeCompactSpec.slotHeightDp + 0.01f,
        )

        // Larger fontScale on 3-button nav clamps rows < 4 and delegates cleanly to ArticleRowPage scroll fallback
        assertTrue(
            computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.35f) < 4,
        )
    }


    @Test
    fun articleLayout_keepsFourWithoutSnippetsAtLargeFontBeforeSteppingToThree() {
        val gestureNavAfterBar = 369.83f
        for (scale in listOf(1.0f, 1.25f, 1.30f, 1.35f, 1.40f)) {
            assertEquals(
                "Expected 4 items per page at gesture-nav + bar for scale $scale",
                4,
                computeArticleItemsPerPage(availableHeightDp = gestureNavAfterBar, fontScale = scale),
            )
        }
        val gesture140 = computeArticleRowLayout(
            availableHeightDp = gestureNavAfterBar,
            fontScale = 1.40f,
            rowsPerPage = 4,
        )
        assertEquals(2, gesture140.titleMaxLines)
        assertEquals(0, gesture140.snippetMaxLines)
        assertEquals(0, gesture140.singleLineTitleSnippetMaxLines)
        assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = gestureNavAfterBar, fontScale = 1.40f, requestedRowsPerPage = 4))
        assertTrue(
            gesture140.verticalPaddingDp * 2f + gesture140.rowGapDp +
                40f * 1.40f + computeArticleMetaRowHeightDp(1.40f) <=
                gesture140.slotHeightDp + 0.01f,
        )

        val threeButtonNavAfterBar = 321.83f
        for (scale in listOf(1.0f, 1.25f)) {
            assertEquals(
                "Expected 4 items per page at 3-button + bar for scale $scale",
                4,
                computeArticleItemsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = scale),
            )
        }
        for (scale in listOf(1.30f, 1.35f, 1.40f)) {
            assertEquals(
                "Expected fallback to 3 items per page at 3-button + bar for scale $scale",
                3,
                computeArticleItemsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = scale),
            )
        }

        val threeButton135 = computeArticleRowLayout(
            availableHeightDp = threeButtonNavAfterBar,
            fontScale = 1.35f,
            rowsPerPage = 3,
        )
        assertEquals(2, threeButton135.titleMaxLines)
        assertEquals(1, threeButton135.snippetMaxLines)
        assertEquals(3, computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.35f, requestedRowsPerPage = 3))
        assertTrue(
            threeButton135.verticalPaddingDp * 2f + threeButton135.rowGapDp * 2f +
                57f * 1.35f + computeArticleMetaRowHeightDp(1.35f) <=
                threeButton135.slotHeightDp + 0.01f,
        )

        val threeButton140 = computeArticleRowLayout(
            availableHeightDp = threeButtonNavAfterBar,
            fontScale = 1.40f,
            rowsPerPage = 3,
        )
        assertEquals(2, threeButton140.titleMaxLines)
        assertEquals(0, threeButton140.snippetMaxLines)
        assertEquals(0, threeButton140.singleLineTitleSnippetMaxLines)
        assertEquals(3, computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.40f, requestedRowsPerPage = 3))
        assertTrue(
            threeButton140.verticalPaddingDp * 2f + threeButton140.rowGapDp +
                40f * 1.40f + computeArticleMetaRowHeightDp(1.40f) <=
                threeButton140.slotHeightDp + 0.01f,
        )

        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 333f, fontScale = 1.30f))
        assertEquals(3, computeArticleItemsPerPage(availableHeightDp = 333f, fontScale = 1.35f))
        assertEquals(3, computeArticleItemsPerPage(availableHeightDp = 333f, fontScale = 1.40f))

        assertEquals(0, resolveArticleSnippetMaxLines(titleLineCount = 1, snippetMaxLines = 0, singleLineTitleSnippetMaxLines = 0))
        assertEquals(0, resolveArticleSnippetMaxLines(titleLineCount = 1, snippetMaxLines = 0, singleLineTitleSnippetMaxLines = 2))

        for (badHeight in listOf(0f, -10f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(
                ReaderViewModel.ARTICLES_PER_PAGE,
                computeArticleItemsPerPage(availableHeightDp = badHeight, fontScale = 1.4f),
            )
        }

        // Exact boundary parity: computeAdaptiveArticleRowsPerPage must never drop below
        // computeArticleItemsPerPage across [minFourRowHeightDp - 0.01f, minFourRowHeightDp)
        for (scale in listOf(1.0f, 1.25f, 1.30f, 1.35f, 1.40f, 1.50f)) {
            val minFourRowHeightDp = computeArticleMinTwoLineNoSnippetSlotDp(scale) * 4f + 3f
            for (offset in listOf(-0.02f, -0.01f, -0.005f, 0f, 0.005f)) {
                val h = minFourRowHeightDp + offset
                val items = computeArticleItemsPerPage(availableHeightDp = h, fontScale = scale)
                assertEquals(
                    "Parity mismatch at scale=$scale height=$h (minFour=$minFourRowHeightDp)",
                    items,
                    computeAdaptiveArticleRowsPerPage(
                        availableHeightDp = h,
                        fontScale = scale,
                        requestedRowsPerPage = items,
                    ),
                )
            }
        }
    }


    @Test
    fun `ParsedDocument findBlockAndLocalOffset maps global offsets across blocks, page breaks, and bounds`() {
        val emptyDoc = ParsedDocument.create(docId = "empty", title = "Empty", author = null, blocks = emptyList())
        assertEquals(AnchorPosition(0, 0), emptyDoc.findBlockAndLocalOffset(0))
        assertEquals(AnchorPosition(0, 0), emptyDoc.findBlockAndLocalOffset(50))

        val doc = ParsedDocument.create(
            docId = "blocks",
            title = "Title",
            author = null,
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Title")), // 0..4 (len 5)
                DocBlock.PageBreak, // start=5, len=0
                DocBlock.Paragraph(RichText.plain("First paragraph.")), // 5..20 (len 16)
                DocBlock.Paragraph(RichText.plain("Second paragraph.")), // 21..37 (len 17)
                DocBlock.PageBreak, // trailing zero-len at 38
            ),
        )
        assertEquals(AnchorPosition(0, 0), doc.findBlockAndLocalOffset(-5))
        assertEquals(AnchorPosition(0, 3), doc.findBlockAndLocalOffset(3))
        // Offset at PageBreak advances onto the following non-empty block (block 2, local 0)
        assertEquals(AnchorPosition(2, 0), doc.findBlockAndLocalOffset(5))
        assertEquals(AnchorPosition(2, 6), doc.findBlockAndLocalOffset(11))
        assertEquals(AnchorPosition(3, 0), doc.findBlockAndLocalOffset(21))
        // Trailing PageBreak falls back cleanly to the last non-empty block at its end
        assertEquals(AnchorPosition(3, 17), doc.findBlockAndLocalOffset(doc.totalChars))
        assertEquals(AnchorPosition(3, 17), doc.findBlockAndLocalOffset(doc.totalChars + 100))
    }


    @Test
    fun `continuous scroll anchor preserves mid-page offset, dense page-1-to-page-0 reflow, images, seams, and round-trips`() {
        val blocks = buildList {
            add(DocBlock.Heading(level = 1, text = RichText.plain("Sampling Long Scroll Anchor Article")))
            add(DocBlock.ArticleMeta(RichText.plain("Author · 6 min read")))
            add(DocBlock.ArticleHeaderRule)
            add(DocBlock.ImageBlock(src = "hero.png", localPath = null, alt = "Hero", intrinsicWidth = 480, intrinsicHeight = 180))
            for (i in 1..16) {
                add(
                    DocBlock.Paragraph(
                        RichText.plain(
                            "Paragraph $i contains distinct marker_$i prose so reflow keeps the exact line across loose and dense layouts.",
                        ),
                    ),
                )
            }
        }
        val parsed = ParsedDocument.create(docId = "scroll-anchor", title = "Title", author = "Author", blocks = blocks)
        val looseEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.56f))
        val denseEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.48f))
        val midEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.52f))

        fun buildMetrics(paginated: PaginatedDocument, fmt: ReaderFormatting): List<ContinuousScrollPageMetrics> {
            val bodyPx = fmt.fontSizeSp * 1.5f
            val paraGap = kotlin.math.round(bodyPx * PARAGRAPH_GAP_EM).toInt().coerceAtLeast(8)
            val userVPx = kotlin.math.round(fmt.verticalMarginDp * 1.5f).toInt().coerceAtLeast(0)
            val firstY = paginated.pages.firstOrNull()?.items?.minOfOrNull { it.yPx }
            val trim = computeContinuousScrollPage0CutoutTrimPx(paginated.layoutMetrics.outerVerticalMarginPx, userVPx, firstY)
            return computeContinuousScrollPageMetrics(paginated.pages, paginated.layoutMetrics.outerVerticalMarginPx, paraGap, trim)
        }

        val jostFmt = ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.5f, verticalMarginDp = 16)
        val latoFmt = ReaderFormatting(fontId = "lato", fontSizeSp = 18, lineHeightMultiplier = 1.1f, verticalMarginDp = 16)
        val interFmt = ReaderFormatting(fontId = "inter", fontSizeSp = 18, lineHeightMultiplier = 1.3f, verticalMarginDp = 16)

        val jostPaginated = looseEngine.paginate(parsed, 540, 820, jostFmt, density = 1.5f, scaledDensity = 1.5f)
        val latoPaginated = denseEngine.paginate(parsed, 540, 820, latoFmt, density = 1.5f, scaledDensity = 1.5f)
        val interPaginated = midEngine.paginate(parsed, 540, 820, interFmt, density = 1.5f, scaledDensity = 1.5f)
        assertTrue("Dense Lato should pack more chars onto page 0 than loose Jost", latoPaginated.pages[0].endCharOffset > jostPaginated.pages[0].endCharOffset)
        assertTrue(jostPaginated.pageCount >= 3 && latoPaginated.pageCount >= 2)

        val jostMetrics = buildMetrics(jostPaginated, jostFmt)
        val latoMetrics = buildMetrics(latoPaginated, latoFmt)
        val interMetrics = buildMetrics(interPaginated, interFmt)

        // 1. (0, 0) and past-last-page edge handling
        assertEquals(ContinuousScrollAnchor(0, 0), captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 0, 0))
        assertEquals(ContinuousScrollTarget(0, 0), resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, ContinuousScrollAnchor(0, 0)))
        val pastEndAnchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, jostPaginated.pageCount + 1, 20)
        assertEquals(parsed.totalChars, pastEndAnchor.globalCharOffset)

        // 2. Mid-Page-0 scroll survives repagination at non-zero pixel offset (no snap to (0, 0))
        val p0MidOffset = (jostMetrics[0].totalItemHeightPx / 2).coerceAtLeast(40)
        val midPage0Anchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 0, p0MidOffset)
        assertTrue(midPage0Anchor.globalCharOffset > 0)
        val midPage0Lato = resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, midPage0Anchor)
        assertEquals(0, midPage0Lato.pageIndex)
        assertTrue("Expected non-zero scrollOffsetPx on mid-Page-0 reflow, got $midPage0Lato", midPage0Lato.scrollOffsetPx > 0)

        // 3. Jost Page 1 top line pulled into Lato Page 0 resolves to (pageIndex=0, scrollOffsetPx > 0), NOT (0, 0)
        val jostPage1Start = jostPaginated.pages[1].startCharOffset
        assertTrue(
            "Precondition: Jost page 1 start ($jostPage1Start) fits on Lato page 0 (end=${latoPaginated.pages[0].endCharOffset})",
            jostPage1Start < latoPaginated.pages[0].endCharOffset,
        )
        val page1Anchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 1, 8)
        val page1ToLatoTarget = resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, page1Anchor)
        assertEquals(0, page1ToLatoTarget.pageIndex)
        assertTrue(
            "Expected Page 1 -> Page 0 switch to restore inside Page 0 (> 0px) rather than jumping to top",
            page1ToLatoTarget.scrollOffsetPx > 0,
        )

        // 4. Round-trip Jost -> Lato -> Inter -> Jost keeping the pinned anchor restores exact original Jost scroll spot
        val roundTripInter = resolveContinuousScrollTarget(parsed, interPaginated, interMetrics, page1Anchor)
        assertTrue(roundTripInter.pageIndex >= 0 && roundTripInter.scrollOffsetPx >= 0)
        val roundTripJost = resolveContinuousScrollTarget(parsed, jostPaginated, jostMetrics, page1Anchor)
        assertEquals(1, roundTripJost.pageIndex)
        assertEquals(8, roundTripJost.scrollOffsetPx)

        // 5. Image slice anchoring preserves offset on image
        val imgPageIdx = jostPaginated.pages.indexOfFirst { p -> p.items.any { it is PageSlice.ImageSlice } }
        assertTrue(imgPageIdx >= 0)
        val imgSlice = jostPaginated.pages[imgPageIdx].items.first { it is PageSlice.ImageSlice }
        val imgTopOffset = jostMetrics[imgPageIdx].topGapPx + (imgSlice.yPx - jostMetrics[imgPageIdx].trimTopPx) + 24
        val imgAnchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, imgPageIdx, imgTopOffset)
        assertEquals(parsed.globalCharOffset(imgSlice.blockIndex, 0), imgAnchor.globalCharOffset)
        val imgResolved = resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, imgAnchor)
        val resolvedSlice = latoPaginated.pages[imgResolved.pageIndex].items.first { it.blockIndex == imgSlice.blockIndex }
        val expectedImgY = latoMetrics[imgResolved.pageIndex].topGapPx + (resolvedSlice.yPx - latoMetrics[imgResolved.pageIndex].trimTopPx) + 24
        assertEquals(expectedImgY, imgResolved.scrollOffsetPx)

        // 6. Cross-seam negative lineTopDeltaPx wraps cleanly into previous page without losing pixels
        val boundaryAnchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 1, 0)
        val firstLineOnP1 = jostPaginated.pages[1].items.first() as PageSlice.TextSlice
        assertEquals(
            parsed.globalCharOffset(firstLineOnP1.blockIndex, firstLineOnP1.measuredParagraph.getLineCharStart(firstLineOnP1.firstLine)),
            boundaryAnchor.globalCharOffset,
        )
        val crossSeamTarget = resolveContinuousScrollTarget(
            parsed,
            latoPaginated,
            latoMetrics,
            ContinuousScrollAnchor(globalCharOffset = boundaryAnchor.globalCharOffset, lineTopDeltaPx = 10_000),
        )
        assertEquals(0, crossSeamTarget.pageIndex)
    }


    @Test
    fun `resolveContinuousScrollTarget preserves leading block offset when globalCharOffset is zero and lineTopDeltaPx is negative`() {
        val leadingImageParsed = ParsedDocument.create(
            docId = "leading-image",
            title = "Leading Image",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "hero.png",
                    localPath = null,
                    alt = "Hero",
                    intrinsicWidth = 480,
                    intrinsicHeight = 320,
                ),
                DocBlock.Paragraph(RichText.plain("Following body paragraph text for pagination.")),
            ),
        )
        val engine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.50f))
        val fmt = ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.4f, verticalMarginDp = 16)
        val paginated = engine.paginate(leadingImageParsed, 540, 820, fmt, density = 1.5f, scaledDensity = 1.5f)
        val firstY = paginated.pages.firstOrNull()?.items?.minOfOrNull { it.yPx }
        val trim = computeContinuousScrollPage0CutoutTrimPx(paginated.layoutMetrics.outerVerticalMarginPx, 24, firstY)
        val metrics = computeContinuousScrollPageMetrics(
            pages = paginated.pages,
            outerVerticalMarginPx = paginated.layoutMetrics.outerVerticalMarginPx,
            paragraphGapPx = 23,
            effectiveScrollTopCutoutPx = trim,
        )

        val imgSlice = paginated.pages[0].items.first { it is PageSlice.ImageSlice }
        val scrollDownIntoHeroPx = (metrics[0].topGapPx + (imgSlice.yPx - metrics[0].trimTopPx) + 72)
            .coerceAtLeast(1)
        val captured = captureContinuousScrollAnchor(
            parsed = leadingImageParsed,
            paginated = paginated,
            pageMetrics = metrics,
            firstVisibleItemIndex = 0,
            firstVisibleItemScrollOffsetPx = scrollDownIntoHeroPx,
        )
        assertEquals(0, captured.globalCharOffset)
        assertTrue("Expected negative lineTopDeltaPx inside scrolled leading image, got $captured", captured.lineTopDeltaPx < 0)

        val restored = resolveContinuousScrollTarget(leadingImageParsed, paginated, metrics, captured)
        assertEquals(ContinuousScrollTarget(pageIndex = 0, scrollOffsetPx = scrollDownIntoHeroPx), restored)
        assertEquals(
            ContinuousScrollTarget(pageIndex = 0, scrollOffsetPx = 0),
            resolveContinuousScrollTarget(leadingImageParsed, paginated, metrics, ContinuousScrollAnchor(0, 0)),
        )
    }


    @Test
    fun `resolveContinuousScrollTarget wraps past empty PageBreak page and anchors multi-page table slices by row`() {
        // 1. Empty PageBreak page (totalItemHeightPx == 0) must be skipped when forward seam wraps
        val p0Text = "Page zero paragraph text for seam wrapping test across multiple lines on narrow Kompakt width."
        val p2Text = "Page two paragraph text after an empty page break so forward seam jump lands cleanly."
        val pageBreakDoc = ParsedDocument.create(
            docId = "pagebreak-wrap",
            title = "Wrap",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain(p0Text)),
                DocBlock.Paragraph(RichText.plain(p2Text)),
            ),
        )
        val measurer = DeterministicTestMeasurer(averageCharWidthFactor = 0.50f)
        val measureStyle = com.epod.reader.engine.model.BlockTextStyle(
            fontFamily = com.epod.reader.engine.model.ReaderFontFamily.SANS,
            textSizePx = 24f,
            lineHeightMultiplier = 1.25f,
        )
        val fakeParagraph = measurer.measure(
            com.epod.reader.engine.model.MeasureRequest(RichText.plain(p0Text), measureStyle, maxWidthPx = 400),
        )
        val fakeParagraph2 = measurer.measure(
            com.epod.reader.engine.model.MeasureRequest(RichText.plain(p2Text), measureStyle, maxWidthPx = 400),
        )
        val p0Slice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 10,
            yPx = 20,
            widthPx = 400,
            heightPx = fakeParagraph.totalHeightPx,
            measuredParagraph = fakeParagraph,
            firstLine = 0,
            lastLine = fakeParagraph.lineCount - 1,
            plainTextSlice = p0Text,
        )
        val p2Slice = PageSlice.TextSlice(
            blockIndex = 1,
            xPx = 10,
            yPx = 20,
            widthPx = 400,
            heightPx = fakeParagraph2.totalHeightPx,
            measuredParagraph = fakeParagraph2,
            firstLine = 0,
            lastLine = fakeParagraph2.lineCount - 1,
            plainTextSlice = p2Text,
        )
        val p0End = pageBreakDoc.globalCharOffset(1, 0)
        val gapPaginated = PaginatedDocument(
            docId = pageBreakDoc.docId,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = listOf(p0Slice),
                    startCharOffset = 0,
                    endCharOffset = p0End,
                    contentBottomPx = 20 + fakeParagraph.totalHeightPx + 20,
                    activeChapterTitle = null,
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 1,
                    items = emptyList(),
                    startCharOffset = p0End,
                    endCharOffset = p0End,
                    contentBottomPx = 0,
                    activeChapterTitle = null,
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 2,
                    items = listOf(p2Slice),
                    startCharOffset = p0End,
                    endCharOffset = pageBreakDoc.totalChars,
                    contentBottomPx = 20 + fakeParagraph2.totalHeightPx + 20,
                    activeChapterTitle = null,
                    isFinalPage = true,
                ),
            ),
            totalChars = pageBreakDoc.totalChars,
        )
        val gapMetrics = computeContinuousScrollPageMetrics(
            pages = gapPaginated.pages,
            outerVerticalMarginPx = 20,
            paragraphGapPx = 16,
        )
        assertEquals(0, gapMetrics[1].totalItemHeightPx)
        val wrapped = resolveContinuousScrollTarget(
            parsed = pageBreakDoc,
            paginated = gapPaginated,
            pageMetrics = gapMetrics,
            anchor = ContinuousScrollAnchor(globalCharOffset = 12, lineTopDeltaPx = -300),
        )
        assertEquals(2, wrapped.pageIndex)
        assertTrue("Expected positive offset on page 2 after skipping empty page 1, got $wrapped", wrapped.scrollOffsetPx > 0)

        // 2. Multi-page TableSlice preserves row position on continuation slice instead of snapping to slice 0
        val tableRows = (0 until 18).map { r ->
            com.epod.reader.engine.model.TableRow(
                cells = listOf(
                    com.epod.reader.engine.model.TableCell(RichText.plain("Key_$r")),
                    com.epod.reader.engine.model.TableCell(RichText.plain("Value for row $r with enough words to fill cell")),
                ),
                isHeaderRow = (r == 0),
            )
        }
        val tableDoc = ParsedDocument.create(
            docId = "multipage-table",
            title = "Table Article",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Lead intro paragraph before a long multi-page data table.")),
                DocBlock.TableBlock(
                    caption = null,
                    rows = tableRows,
                    columnCount = 2,
                    columnAlignments = listOf(
                        com.epod.reader.engine.model.TableColumnAlign.START,
                        com.epod.reader.engine.model.TableColumnAlign.START,
                    ),
                    hasExplicitHeader = true,
                ),
                DocBlock.Paragraph(RichText.plain("Closing paragraph below table.")),
            ),
        )
        val tableEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.54f))
        val denseTableEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.46f))
        val looseTablePag = tableEngine.paginate(
            tableDoc,
            520,
            520,
            ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.5f),
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = true,
        )
        val denseTablePag = denseTableEngine.paginate(
            tableDoc,
            520,
            520,
            ReaderFormatting(fontId = "lato", fontSizeSp = 18, lineHeightMultiplier = 1.15f),
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = true,
        )
        val tablePages = looseTablePag.pages.filter { p -> p.items.any { it is PageSlice.TableSlice } }
        assertTrue("Expected multi-page TableSlice in loose layout (found ${tablePages.size})", tablePages.size >= 2)
        val contPage = tablePages[1]
        val contSlice = contPage.items.first { it is PageSlice.TableSlice } as PageSlice.TableSlice
        val looseTableMetrics = computeContinuousScrollPageMetrics(looseTablePag.pages, looseTablePag.layoutMetrics.outerVerticalMarginPx, 22)
        val denseTableMetrics = computeContinuousScrollPageMetrics(denseTablePag.pages, denseTablePag.layoutMetrics.outerVerticalMarginPx, 18)

        val targetDataRow = contSlice.rows.first { !it.isRepeatedHeader }
        val scrollAtContRow = (looseTableMetrics[contPage.pageIndex].topGapPx + (contSlice.yPx + targetDataRow.yOffsetPx - looseTableMetrics[contPage.pageIndex].trimTopPx) + 6)
            .coerceAtLeast(1)
        val tableAnchor = captureContinuousScrollAnchor(
            parsed = tableDoc,
            paginated = looseTablePag,
            pageMetrics = looseTableMetrics,
            firstVisibleItemIndex = contPage.pageIndex,
            firstVisibleItemScrollOffsetPx = scrollAtContRow,
        )
        val expectedRowLocalStart = (tableDoc.blocks[1] as DocBlock.TableBlock).charOffsetForCell(targetDataRow.sourceRowIndex, 0, 0)
        assertTrue(tableAnchor.globalCharOffset >= tableDoc.globalCharOffset(1, expectedRowLocalStart))

        val restoredTable = resolveContinuousScrollTarget(tableDoc, denseTablePag, denseTableMetrics, tableAnchor)
        val expectedDensePageIdx = denseTablePag.pages.indexOfFirst { p ->
            p.items.any { it is PageSlice.TableSlice && it.rows.any { row -> !row.isRepeatedHeader && row.sourceRowIndex == targetDataRow.sourceRowIndex } }
        }
        assertEquals(expectedDensePageIdx, restoredTable.pageIndex)
        val expectedDenseSlice = denseTablePag.pages[expectedDensePageIdx].items.first { it is PageSlice.TableSlice } as PageSlice.TableSlice
        val expectedDenseRow = expectedDenseSlice.rows.first { !it.isRepeatedHeader && it.sourceRowIndex == targetDataRow.sourceRowIndex }
        val expectedDenseY = denseTableMetrics[expectedDensePageIdx].topGapPx + (expectedDenseSlice.yPx + expectedDenseRow.yOffsetPx - denseTableMetrics[expectedDensePageIdx].trimTopPx) + 6
        assertEquals(expectedDenseY, restoredTable.scrollOffsetPx)
    }


    @Test
    fun `computeFeedUnseenScrollTailMinHeightDp subtracts bottom chrome and guards edge inputs`() {
        // Phone / Kompakt portrait
        assertEquals(477f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 533f, bottomChromePaddingDp = 56f), 0.01f)
        // Tablet / larger viewport
        assertEquals(900f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 964f, bottomChromePaddingDp = 64f), 0.01f)
        // Bottom chrome exceeding viewport clamps to 0f
        assertEquals(0f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 48f, bottomChromePaddingDp = 80f), 0.01f)
        // Zero / negative / non-finite bottom chrome behaves as 0f bottom padding
        assertEquals(533f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 533f, bottomChromePaddingDp = 0f), 0.01f)
        assertEquals(533f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 533f, bottomChromePaddingDp = -12f), 0.01f)
        assertEquals(533f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 533f, bottomChromePaddingDp = Float.NaN), 0.01f)
        assertEquals(533f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 533f, bottomChromePaddingDp = Float.POSITIVE_INFINITY), 0.01f)
        // Zero / negative / non-finite viewport height returns 0f
        assertEquals(0f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = 0f, bottomChromePaddingDp = 56f), 0.01f)
        assertEquals(0f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = -100f, bottomChromePaddingDp = 56f), 0.01f)
        assertEquals(0f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = Float.NaN, bottomChromePaddingDp = 56f), 0.01f)
        assertEquals(0f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = Float.POSITIVE_INFINITY, bottomChromePaddingDp = 56f), 0.01f)
        assertEquals(0f, computeFeedUnseenScrollTailMinHeightDp(viewportHeightDp = Float.NEGATIVE_INFINITY, bottomChromePaddingDp = 56f), 0.01f)
    }

}
