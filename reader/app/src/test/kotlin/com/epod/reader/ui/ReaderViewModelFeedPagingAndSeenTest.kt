package com.epod.reader.ui

import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.testNormalizedDocument
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFeedPagingAndSeenTest : ReaderViewModelTestBase() {

    @Test
    fun feedTabPersistenceAndSwitchSync_respectsFiveMinuteCooldown() = runTest(testDispatcher) {
        val baseEpochMs = 1_763_500_000_000L
        val clock: () -> Long = { baseEpochMs + testScheduler.currentTime }
        val prefs = InMemoryAppPreferences()
        val feedBackend = FakeFeedBackend()

        val harness1 = createHarness(
            feedBackend = feedBackend,
            preferences = prefs,
            nowMs = clock,
        )
        advanceUntilIdle()

        assertEquals(HomeTab.FEED, harness1.viewModel.uiState.value.selectedTab)
        assertEquals(HomeTabKey.FEED, prefs.selectedHomeTabFlow.value)

        // Switching to Later persists HomeTabKey.LATER across ViewModel recreation
        harness1.viewModel.selectHomeTab(HomeTab.LATER)
        assertEquals(HomeTab.LATER, harness1.viewModel.uiState.value.selectedTab)
        assertEquals(HomeTabKey.LATER, prefs.selectedHomeTabFlow.value)

        val harness2 = createHarness(
            feedBackend = feedBackend,
            preferences = prefs,
            nowMs = clock,
        )
        advanceUntilIdle()
        assertEquals(HomeTab.LATER, harness2.viewModel.uiState.value.selectedTab)

        // Transitioning back to FEED with no prior sync triggers syncTab(FEED)
        val callsBeforeFirstFeed = feedBackend.syncCalls.size
        harness2.viewModel.selectHomeTab(HomeTab.FEED)
        advanceUntilIdle()
        val callsAfterFirstFeed = feedBackend.syncCalls.size
        assertTrue("Expected switching to Feed to trigger sync", callsAfterFirstFeed > callsBeforeFirstFeed)

        // Immediate switch LATER -> FEED within 5-minute cooldown must NOT sync again
        harness2.viewModel.selectHomeTab(HomeTab.LATER)
        advanceTimeBy(60_000L)
        harness2.viewModel.selectHomeTab(HomeTab.FEED)
        advanceUntilIdle()
        assertEquals(callsAfterFirstFeed, feedBackend.syncCalls.size)

        // After 5-minute cooldown elapses, switching LATER -> FEED triggers incremental sync
        harness2.viewModel.selectHomeTab(HomeTab.LATER)
        advanceTimeBy(4 * 60_000L + 1_000L)
        harness2.viewModel.selectHomeTab(HomeTab.FEED)
        advanceUntilIdle()
        assertTrue("Expected sync after 5-min cooldown elapsed", feedBackend.syncCalls.size > callsAfterFirstFeed)
    }


    @Test
    fun feedTabSorting_unseenOldestFirstAndSeenNewestFirst() = runTest(testDispatcher) {
        val docs = listOf(
            ReaderDocumentEntity(
                id = "u_new",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen Newer",
                isSeen = false,
                feedPublishedAtMs = 3_000L,
            ),
            ReaderDocumentEntity(
                id = "u_old",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen Older",
                isSeen = false,
                feedPublishedAtMs = 1_000L,
            ),
            ReaderDocumentEntity(
                id = "s_old",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen Older",
                isSeen = true,
                feedPublishedAtMs = 2_000L,
            ),
            ReaderDocumentEntity(
                id = "s_new",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen Newer",
                isSeen = true,
                feedPublishedAtMs = 4_000L,
            ),
        )
        val harness = createHarness(
            initialDocs = docs,
        )
        advanceUntilIdle()

        assertEquals(listOf("u_old", "u_new"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertEquals(listOf("s_new", "s_old"), harness.viewModel.uiState.value.feedSeenArticles.map { it.id })
    }


    @Test
    fun feedMarkSeenOnFlip_preservesSessionPageStabilityCoalescesOutboxAndClearsOnFinalPageOrReset() = runTest(testDispatcher) {
        val feedDocs = (1..10).map { idx ->
            ReaderDocumentEntity(
                id = "feed_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Item $idx",
                summary = "Summary $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
        )
        advanceUntilIdle()

        assertEquals(10, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertEquals(0, harness.viewModel.uiState.value.feedUnseenPage)

        // Flip page 0 -> 1: marks feed_1..feed_4 seen in DB + keeps them in sessionSeenIds so page 1 shows 5..8
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        val stateAfterFlip1 = harness.viewModel.uiState.value
        assertEquals(1, stateAfterFlip1.feedUnseenPage)
        assertEquals(setOf("feed_1", "feed_2", "feed_3", "feed_4"), stateAfterFlip1.sessionSeenIds)
        assertEquals(10, stateAfterFlip1.feedUnseenArticles.size)
        assertEquals(listOf("feed_5", "feed_6", "feed_7", "feed_8"), stateAfterFlip1.feedUnseenArticles.subList(4, 8).map { it.id })
        for (i in 1..4) {
            assertTrue(harness.documentDao.getById("feed_$i")!!.isSeen)
        }
        assertTrue("Debounce should coalesce before 1500ms", feedBackend.bulkSetSeenCalls.isEmpty())

        // Flip page 1 -> 2 before debounce fires: marks feed_5..feed_8 seen and coalesces into 1 HTTP bulk_update
        harness.viewModel.setFeedUnseenPage(2)
        advanceTimeBy(1_500L)
        advanceUntilIdle()

        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(8, feedBackend.bulkSetSeenCalls[0].first.size)
        assertTrue(feedBackend.bulkSetSeenCalls[0].second)

        // Flipping backward 2 -> 1 shows previously seen items in place
        harness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage)
        assertEquals(10, harness.viewModel.uiState.value.feedUnseenArticles.size)

        // Resetting page pill [p / N] clears sessionSeenIds so only unseen feed_9..feed_10 remain
        harness.viewModel.resetCurrentHomePageToZero()
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.feedUnseenPage)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertEquals(listOf("feed_9", "feed_10"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })

        // Volume Down on final Unseen page invokes advancePastFinalFeedUnseenPage -> marks 9..10 seen and clears Unseen
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        assertEquals(10, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertTrue(harness.documentDao.getById("feed_9")!!.isSeen)
        assertTrue(harness.documentDao.getById("feed_10")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.any { it.second && "feed_9" in it.first && "feed_10" in it.first })
    }


    @Test
    fun openFeedArticle_autoMarksSeenAndSupportsOneTapSaveToLaterAndMarkUnseen() = runTest(testDispatcher) {
        val feed1 = ReaderDocumentEntity(
            id = "feed_open_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Article One",
            isSeen = false,
            feedPublishedAtMs = 1_000L,
        )
        val feed2 = ReaderDocumentEntity(
            id = "feed_open_2",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Article Two",
            isSeen = false,
            feedPublishedAtMs = 2_000L,
        )
        val feedBackend = FakeFeedBackend(
            docById = mutableMapOf(
                "feed_open_1" to testNormalizedDocument(
                    remoteId = "feed_open_1",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article One",
                    htmlContent = "<p>Body one for feed reading.</p>",
                ),
                "feed_open_2" to testNormalizedDocument(
                    remoteId = "feed_open_2",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article Two",
                    htmlContent = "<p>Body two for feed reading.</p>",
                ),
            ),
        )
        val laterBackend = FakeLaterBackend(docById = feedBackend.docById)
        val harness = createHarness(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            initialDocs = listOf(feed1, feed2),
        )
        advanceUntilIdle()

        // 1. Opening feed_open_1 marks it seen, keeps it in sessionSeenIds across Back
        harness.viewModel.openDocument(feed1)
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("feed_open_1"), harness.viewModel.uiState.value.route)
        assertTrue(harness.documentDao.getById("feed_open_1")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.any { it.second && "feed_open_1" in it.first })
        assertTrue("feed_open_1" in harness.viewModel.uiState.value.sessionSeenIds)

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertTrue("feed_open_1" in harness.viewModel.uiState.value.sessionSeenIds)

        // 2. Reopen and 1-tap Save to Later -> stays in ReaderScreen with location == LATER
        harness.viewModel.openDocument(harness.documentDao.getById("feed_open_1")!!)
        advanceUntilIdle()
        harness.viewModel.readerActions.saveActiveFeedArticleToLater()
        advanceUntilIdle()

        val afterSaveState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("feed_open_1"), afterSaveState.route)
        assertEquals(DocumentLocations.LATER, afterSaveState.activeDoc?.location)
        assertFalse(afterSaveState.activeDoc?.isFeed == true)
        assertFalse(afterSaveState.showOverlay)
        assertEquals(ConfirmAction.NONE, afterSaveState.confirmAction)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("feed_open_1")!!.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "feed_open_1" })
        assertEquals(1, afterSaveState.laterArticles.size)
        assertEquals(listOf("feed_open_2"), afterSaveState.feedUnseenArticles.map { it.id })

        // 3. Open feed_open_2 and 1-tap Mark Unseen -> returns immediately to Home with isSeen == false
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        harness.viewModel.openDocument(feed2)
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("feed_open_2")!!.isSeen)

        harness.viewModel.readerActions.markActiveFeedArticleUnseen()
        advanceUntilIdle()

        val afterUnseenState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, afterUnseenState.route)
        assertNull(afterUnseenState.activeDoc)
        assertFalse("feed_open_2" in afterUnseenState.sessionSeenIds)
        assertFalse(harness.documentDao.getById("feed_open_2")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.any { !it.second && "feed_open_2" in it.first })
        assertEquals(listOf("feed_open_2"), afterUnseenState.feedUnseenArticles.map { it.id })
    }


    @Test
    fun setArticlesPerPage_updatesMarkSeenBatchSizeAndPreservesPageAnchorsAcrossFeedLaterArchive() = runTest(testDispatcher) {
        val unseenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "feed_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Dyn $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val seenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "feed_seen_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Seen Dyn $idx",
                isSeen = true,
                feedPublishedAtMs = (200 - idx) * 1_000L,
            )
        }
        val laterDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "later_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later Dyn $idx",
                sortTimestampMs = (300 - idx) * 1_000L,
            )
        }
        val archiveDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "archive_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archive Dyn $idx",
                sortTimestampMs = (400 - idx) * 1_000L,
            )
        }
        val harness = createHarness(
            initialDocs = unseenDocs + seenDocs + laterDocs + archiveDocs,
        )
        advanceUntilIdle()

        assertEquals(ReaderViewModel.ARTICLES_PER_PAGE, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(ReaderViewModel.ARTICLES_PER_PAGE, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(15, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertEquals(4, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.feedArticlesPerPage))

        // Anchor preservation across Feed Unseen/Seen, Later, and Archive when resizing between 4 and 6 rows/page
        harness.viewModel.setFeedUnseenPage(2) // first visible item index = 8
        harness.viewModel.setFeedSeenPage(2) // first visible item index = 8
        harness.viewModel.setLaterPage(2) // first visible item index = 8
        harness.viewModel.setArchivePage(2) // first visible item index = 8
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage)
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(2, harness.viewModel.uiState.value.laterPage)
        assertEquals(2, harness.viewModel.uiState.value.archivePage)

        harness.viewModel.setFeedArticlesPerPage(6)
        harness.viewModel.setLaterArticlesPerPage(6)
        assertEquals(6, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(6, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(3, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.feedArticlesPerPage))
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage) // (2 * 4) / 6 = 1
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        assertEquals(1, harness.viewModel.uiState.value.archivePage)

        // Shrinks to MIN_ARTICLES_PER_PAGE (3) cleanly and clamps values below 3 to 3
        harness.viewModel.setFeedArticlesPerPage(3)
        harness.viewModel.setLaterArticlesPerPage(3)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(5, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.feedArticlesPerPage))
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage) // (1 * 6) / 3 = 2
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(2, harness.viewModel.uiState.value.laterPage)
        assertEquals(2, harness.viewModel.uiState.value.archivePage)

        harness.viewModel.setFeedArticlesPerPage(2)
        harness.viewModel.setLaterArticlesPerPage(2)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage) // (2 * 3) / 3 = 2
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(2, harness.viewModel.uiState.value.laterPage)
        assertEquals(2, harness.viewModel.uiState.value.archivePage)

        // Reset to fresh harness to verify exact 6-item mark-seen-on-flip and final-page flush
        val markFeedBackend = FakeFeedBackend()
        val markHarness = createHarness(
            feedBackend = markFeedBackend,
            initialDocs = unseenDocs,
        )
        advanceUntilIdle()

        markHarness.viewModel.setFeedArticlesPerPage(6)
        assertEquals(3, ReaderViewModel.homePageCount(15, markHarness.viewModel.uiState.value.feedArticlesPerPage))

        markHarness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()
        assertEquals(
            (1..6).map { "feed_dyn_$it" }.toSet(),
            markHarness.viewModel.uiState.value.sessionSeenIds,
        )
        for (i in 1..6) {
            assertTrue(markHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
        }
        assertFalse(markHarness.documentDao.getById("feed_dyn_7")!!.isSeen)

        markHarness.viewModel.setFeedUnseenPage(2)
        advanceUntilIdle()
        assertEquals(
            (1..12).map { "feed_dyn_$it" }.toSet(),
            markHarness.viewModel.uiState.value.sessionSeenIds,
        )

        markHarness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        assertTrue(markHarness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        val allSeenIds = markFeedBackend.bulkSetSeenCalls.filter { it.second }.flatMap { it.first }.toSet()
        for (i in 1..15) {
            assertTrue(markHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
            assertTrue("feed_dyn_$i" in allSeenIds)
        }

        // Verify exact 3-item mark-seen-on-flip and final-page flush at MIN_ARTICLES_PER_PAGE
        val markThreeBackend = FakeFeedBackend()
        val markThreeHarness = createHarness(
            feedBackend = markThreeBackend,
            initialDocs = unseenDocs,
        )
        advanceUntilIdle()

        markThreeHarness.viewModel.setFeedArticlesPerPage(3)
        assertEquals(5, ReaderViewModel.homePageCount(15, markThreeHarness.viewModel.uiState.value.feedArticlesPerPage))

        markThreeHarness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()
        assertEquals(
            (1..3).map { "feed_dyn_$it" }.toSet(),
            markThreeHarness.viewModel.uiState.value.sessionSeenIds,
        )
        for (i in 1..3) {
            assertTrue(markThreeHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
        }
        assertFalse(markThreeHarness.documentDao.getById("feed_dyn_4")!!.isSeen)

        markThreeHarness.viewModel.setFeedUnseenPage(2)
        advanceUntilIdle()
        markThreeHarness.viewModel.setFeedUnseenPage(3)
        advanceUntilIdle()
        markThreeHarness.viewModel.setFeedUnseenPage(4)
        advanceUntilIdle()
        markThreeHarness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        assertTrue(markThreeHarness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        val allThreeSeenIds = markThreeBackend.bulkSetSeenCalls.filter { it.second }.flatMap { it.first }.toSet()
        for (i in 1..15) {
            assertTrue(markThreeHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
            assertTrue("feed_dyn_$i" in allThreeSeenIds)
        }
    }


    @Test
    fun feedFinalPageAtomicTransitionMidLoadSaveToLaterSeenOpenAndConfirmReset() = runTest(testDispatcher) {
        val feed1 = ReaderDocumentEntity(
            id = "f_atomic_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Atomic Feed 1",
            isSeen = false,
            feedPublishedAtMs = 1_000L,
        )
        val feed2 = ReaderDocumentEntity(
            id = "f_atomic_2",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Atomic Feed 2",
            isSeen = false,
            feedPublishedAtMs = 2_000L,
        )
        val alreadySeen = ReaderDocumentEntity(
            id = "f_already_seen",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Already Seen Feed",
            isSeen = true,
            feedPublishedAtMs = 3_000L,
        )
        val longBody = (1..25).joinToString("") { "<p>Paragraph $it with enough words to span multiple pages cleanly.</p>" }
        val feedBackend = FakeFeedBackend(
            docById = mutableMapOf(
                "f_atomic_1" to testNormalizedDocument(
                    remoteId = "f_atomic_1",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Atomic Feed 1",
                    htmlContent = longBody,
                ),
                "f_already_seen" to testNormalizedDocument(
                    remoteId = "f_already_seen",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Already Seen Feed",
                    htmlContent = longBody,
                ),
            ),
        )
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = listOf(feed1, feed2, alreadySeen),
        )
        advanceUntilIdle()

        // 1. #18 (C-07): Opening an already-seen Feed article does NOT add to sessionSeenIds or emit bulkSetSeen!
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        harness.viewModel.openDocument(alreadySeen)
        advanceUntilIdle()
        assertFalse("Already-seen Feed article must not leak into sessionSeenIds", "f_already_seen" in harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(listOf("f_atomic_1", "f_atomic_2"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertTrue("Already-seen Feed article must not send redundant markArticlesSeen", feedBackend.bulkSetSeenCalls.isEmpty())

        // 2. #18 (C-09): Inline confirmAction (showOverlay == false) clears automatically on page turn
        harness.viewModel.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pageCount >= 2)
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.readerActions.nextReaderPage()
        assertEquals("Page turn while overlay hidden must clear confirmAction", ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        feedBackend.progressUpdates.clear()

        // 3. #10: advancePastFinalFeedUnseenPage emits ZERO intermediate non-empty feedUnseenArticles and flushes outbox ONCE
        harness.viewModel.selectFeedFilter(FeedFilter.UNSEEN)
        val observedUnseenSizes = ArrayList<Int>()
        val collectJob = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { state ->
                observedUnseenSizes.add(state.feedUnseenArticles.size)
            }
        }
        assertEquals(listOf(2), observedUnseenSizes)
        feedBackend.failBulkException = BackendException.TransientServer(503, "Temp offline")
        harness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        collectJob.cancel()

        val postClearIdx = observedUnseenSizes.indexOf(0)
        assertTrue("feedUnseenArticles must clear immediately to 0", postClearIdx >= 0)
        assertTrue(
            "Zero non-empty feedUnseenArticles frames allowed after optimistic clear: $observedUnseenSizes",
            observedUnseenSizes.subList(postClearIdx, observedUnseenSizes.size).all { it == 0 },
        )
        assertTrue(
            "Outbox must be flushed ONCE (attemptCount == 1, not 2)",
            harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.MARK_SEEN }.all { it.attemptCount == 1 },
        )
        feedBackend.failBulkException = null

        // 4. #11: Dwelling >400ms on final page of Feed article then tapping Mark Unseen resets readingProgress = 0f with zero UPDATE_PROGRESS sent
        harness.documentDao.upsert(feed1.copy(tabSlot = TabSlot.FEED.name, isSeen = false, readingProgress = 0f))
        advanceUntilIdle()
        harness.viewModel.openDocument(feed1)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val lastPage = harness.viewModel.uiState.value.paginatedDocument!!.pageCount - 1
        harness.viewModel.readerActions.goToReaderPage(lastPage)
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(1f, harness.documentDao.getById("f_atomic_1")!!.readingProgress, 0.001f)

        feedBackend.progressUpdates.clear()
        harness.viewModel.readerActions.markActiveFeedArticleUnseen()
        advanceUntilIdle()
        val unseenDoc = harness.documentDao.getById("f_atomic_1")!!
        assertFalse(unseenDoc.isSeen)
        assertEquals(0f, unseenDoc.readingProgress, 0.001f)
        assertEquals(0, feedBackend.progressUpdates.count { it.first == "f_atomic_1" })

        // 5. #9 (ViewModel): Tapping Save to Later mid-load (before openDocument finishes downloading/parsing) preserves location = LATER
        val uncachedFeed = ReaderDocumentEntity(
            id = "f_midload",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Mid-Load Save",
            isSeen = false,
            isDownloaded = false,
            feedPublishedAtMs = 4_000L,
        )
        feedBackend.docById["f_midload"] = testNormalizedDocument(
            remoteId = "f_midload",
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            title = "Mid-Load Save",
            htmlContent = "<p>Loaded after save tap.</p>",
        )
        harness.documentDao.upsert(uncachedFeed.copy(tabSlot = TabSlot.FEED.name))
        advanceUntilIdle()

        harness.viewModel.openDocument(uncachedFeed.copy(tabSlot = TabSlot.FEED.name))
        // Before advanceUntilIdle(), saveActiveFeedArticleToLater() runs while loadDocumentJob is still suspended!
        harness.viewModel.readerActions.saveActiveFeedArticleToLater()
        advanceUntilIdle()

        val midLoadState = harness.viewModel.uiState.value
        assertEquals(DocumentLocations.LATER, midLoadState.activeDoc?.location)
        assertTrue(midLoadState.activeDoc?.isSeen == true)
        assertFalse(midLoadState.isLoadingDocument)
        assertNotNull(midLoadState.parsedDocument)
    }


    @Test
    fun feedBackgroundStopFlushesPendingSeenUpdatesAndReFlipsEmitZeroDuplicates() = runTest(testDispatcher) {
        val feedDocs = (1..10).map { idx ->
            ReaderDocumentEntity(
                id = "feed_bg_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Bg $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
        )
        advanceUntilIdle()

        // 1. Flip 0 -> 1 starts 1,500ms debounce; onBackgroundStop() must flush immediately without waiting 1,500ms
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(200L)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("feed_bg_1", "feed_bg_2", "feed_bg_3", "feed_bg_4"), feedBackend.bulkSetSeenCalls[0].first)

        // 2. Flip 1 -> 2, wait for debounce flush, then Volume Up back (2 -> 1) and forward (1 -> 2):
        //    page-2 items (9..10) must stay unseen and re-flipping 1 -> 2 must emit zero duplicate bulkSetSeenCalls!
        harness.viewModel.setFeedUnseenPage(2)
        advanceTimeBy(1_500L)
        advanceUntilIdle()
        assertEquals(2, feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("feed_bg_5", "feed_bg_6", "feed_bg_7", "feed_bg_8"), feedBackend.bulkSetSeenCalls[1].first)
        assertFalse(harness.documentDao.getById("feed_bg_9")!!.isSeen)
        assertFalse(harness.documentDao.getById("feed_bg_10")!!.isSeen)

        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage)
        assertFalse(harness.documentDao.getById("feed_bg_9")!!.isSeen)
        assertFalse(harness.documentDao.getById("feed_bg_10")!!.isSeen)

        harness.viewModel.setFeedUnseenPage(2)
        advanceTimeBy(2_000L)
        advanceUntilIdle()
        assertEquals("Re-flipping already-seen page 1->2 must not duplicate bulkSetSeenCalls", 2, feedBackend.bulkSetSeenCalls.size)
        assertFalse(harness.documentDao.getById("feed_bg_9")!!.isSeen)
        assertFalse(harness.documentDao.getById("feed_bg_10")!!.isSeen)
    }


    @Test
    fun feedFilterSeen_supportsSelectionPageChangesAndVolumeKeyPaging() = runTest(testDispatcher) {
        val unseenDoc = ReaderDocumentEntity(
            id = "u_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen 1",
            isSeen = false,
            feedPublishedAtMs = 1_000L,
        )
        val seenDocs = (1..7).map { idx ->
            ReaderDocumentEntity(
                id = "s_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen $idx",
                isSeen = true,
                feedPublishedAtMs = (10 + idx) * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = listOf(unseenDoc) + seenDocs,
        )
        advanceUntilIdle()

        assertEquals(FeedFilter.UNSEEN, harness.viewModel.uiState.value.feedFilter)
        assertEquals(7, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)

        // Switching to FeedFilter.SEEN shows newest-first across 2 pages (4 + 3)
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        assertEquals(FeedFilter.SEEN, harness.viewModel.uiState.value.feedFilter)
        assertEquals("s_7", harness.viewModel.uiState.value.feedSeenArticles.first().id)

        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        // Clamped at final page
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)

        // Volume Up pages backward cleanly
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)

        // Direct setFeedSeenPage clamps within valid bounds
        harness.viewModel.setFeedSeenPage(99)
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        harness.viewModel.resetCurrentHomePageToZero()
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())
    }


    @Test
    fun archiveAndFeedSeenLoadMore_projectNextPageIntoUiState() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val archiveApiDocs = (1..10).map { idx ->
            val ts = now - idx * 60_000L
            testNormalizedDocument(
                remoteId = "arch_$idx",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.ARCHIVE,
                title = "Archive $idx",
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val feedSeenDocs = (1..10).map { idx ->
            val ts = now - idx * 3_600_000L
            testNormalizedDocument(
                remoteId = "fs_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Seen $idx",
                isSeen = true,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val laterBackend = FakeLaterBackend(archiveDocs = archiveApiDocs, archivePageSize = 5)
        val feedBackend = FakeFeedBackend(feedDocs = feedSeenDocs, feedPageSize = 5)
        val harness = createHarness(feedBackend = feedBackend, laterBackend = laterBackend, nowMs = { now })
        advanceUntilIdle()

        // Archive load-more projection
        harness.viewModel.selectHomeTab(HomeTab.LATER)
        harness.viewModel.syncTab(TabSlot.LATER)
        advanceUntilIdle()
        harness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        assertEquals(5, harness.viewModel.uiState.value.archiveArticles.size)
        harness.viewModel.setArchivePage(1)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(10, harness.viewModel.uiState.value.archiveArticles.size)
        assertEquals(2, harness.viewModel.uiState.value.archivePage)

        // Feed Seen load-more projection
        harness.viewModel.syncTab(TabSlot.FEED)
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.FEED)
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        assertEquals(5, harness.viewModel.uiState.value.feedSeenArticles.size)
        harness.viewModel.setFeedSeenPage(1)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(10, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
    }


    @Test
    fun markFeedArticlesSeenOnScroll_marksSessionSeenKeepsStableDebouncesFlushAndDeduplicates() = runTest(testDispatcher) {
        val feedDocs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "f_scroll_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Scroll $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
        )
        advanceUntilIdle()

        // 1. No-op when nonEInkMode == false
        assertFalse(harness.viewModel.uiState.value.nonEInkMode)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_1"))
        advanceTimeBy(2_000L)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertFalse(harness.documentDao.getById("f_scroll_1")!!.isSeen)
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        // Enable Non-E-Ink Mode
        harness.viewModel.appearanceActions.setNonEInkMode(true)
        advanceUntilIdle()

        // 2. Empty or unknown IDs are strict no-ops
        harness.viewModel.markFeedArticlesSeenOnScroll(emptyList())
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("missing_doc"))
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

        // 3. Scroll past items 1 & 2 (with duplicate in input): stays in feedUnseenArticles via sessionSeenIds
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_1", "f_scroll_2", "f_scroll_1"))
        assertEquals(setOf("f_scroll_1", "f_scroll_2"), harness.viewModel.uiState.value.sessionSeenIds)
        advanceTimeBy(200L)
        assertEquals(6, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertTrue(harness.documentDao.getById("f_scroll_1")!!.isSeen)
        assertTrue(harness.documentDao.getById("f_scroll_2")!!.isSeen)
        assertFalse(harness.documentDao.getById("f_scroll_3")!!.isSeen)
        assertTrue("Outbox flush should wait for 1500ms debounce", feedBackend.bulkSetSeenCalls.isEmpty())

        // 4. Re-calling with already session-seen IDs is a no-op (does not reset debounce or duplicate outbox)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_1", "f_scroll_2"))
        advanceTimeBy(1_300L)
        advanceUntilIdle()
        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("f_scroll_1", "f_scroll_2"), feedBackend.bulkSetSeenCalls[0].first)
        assertEquals(6, harness.viewModel.uiState.value.feedUnseenArticles.size)

        // 5. Switching tab or filter clears sessionSeenIds and removes seen items from feedUnseenArticles
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertEquals(
            listOf("f_scroll_3", "f_scroll_4", "f_scroll_5", "f_scroll_6"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )

        // Switching back to UNSEEN and then switching tabs also leaves only unseen items
        harness.viewModel.selectFeedFilter(FeedFilter.UNSEEN)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_3"))
        advanceUntilIdle()
        assertEquals(setOf("f_scroll_3"), harness.viewModel.uiState.value.sessionSeenIds)

        harness.viewModel.selectHomeTab(HomeTab.LATER)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertEquals(
            listOf("f_scroll_4", "f_scroll_5", "f_scroll_6"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )
    }

}
