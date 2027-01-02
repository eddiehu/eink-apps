package com.epod.reader.ui

import android.content.ContextWrapper
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.SETTINGS_MAX_SECTION_SPACING_DP
import com.epod.eink.ui.components.SETTINGS_MIN_SECTION_SPACING_DP
import com.epod.eink.ui.components.computeSettingsVerticalRhythm
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.OpenTypeTableSniffer
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.SessionCheckpointStore
import com.epod.reader.data.prefs.SharedPrefsAppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.screens.READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
import com.epod.reader.ui.screens.READER_SETTINGS_GAP_COUNT
import com.epod.reader.ui.screens.TabConnectOption
import com.epod.reader.ui.screens.VisiblePageItemBounds
import com.epod.reader.ui.screens.buildFeedInlineActions
import com.epod.reader.ui.screens.buildLaterInlineActions
import com.epod.reader.ui.screens.buildTabConnectOptions
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.computeVisibleReaderPageIndex
import com.epod.reader.ui.screens.extractBatteryPercent
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.shouldShowFetchFullArticle
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.KOMPAKT_TEST_VIEWPORTS
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TEST_READWISE_LATER_CAPS
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.epod.reader.ui.home.FavoriteMutationQueue
import com.epod.reader.ui.home.FeedSeenController
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.ReaderUiState


@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFeedTabTest : ReaderViewModelTestBase() {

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

    @Test
    fun markAllFeedUnseenSeen_marksRemainingItemsClearsWithoutFlickerAndFlushesOnce() = runTest(testDispatcher) {
        val feedDocs = (1..4).map { idx ->
            ReaderDocumentEntity(
                id = "f_all_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed All $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = prefs,
        )
        advanceUntilIdle()

        // Scroll past item 1 first (pending 1.5s debounce)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_all_1"))
        advanceTimeBy(200L)
        assertEquals(setOf("f_all_1"), harness.viewModel.uiState.value.sessionSeenIds)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        // Fail flush once to verify outbox is flushed exactly ONCE (attemptCount == 1)
        val observedUnseenSizes = ArrayList<Int>()
        val collectJob = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { state ->
                observedUnseenSizes.add(state.feedUnseenArticles.size)
            }
        }
        feedBackend.failBulkException = BackendException.TransientServer(503, "Temp offline")
        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        collectJob.cancel()

        val postClearIdx = observedUnseenSizes.indexOf(0)
        assertTrue("feedUnseenArticles must clear immediately to 0", postClearIdx >= 0)
        assertTrue(
            "Zero non-empty feedUnseenArticles frames allowed after optimistic clear: $observedUnseenSizes",
            observedUnseenSizes.subList(postClearIdx, observedUnseenSizes.size).all { it == 0 },
        )
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        for (idx in 1..4) {
            assertTrue("Expected f_all_$idx marked seen in DB", harness.documentDao.getById("f_all_$idx")!!.isSeen)
        }
        val markSeenOutbox = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.MARK_SEEN }
        assertTrue(markSeenOutbox.isNotEmpty())
        assertTrue(
            "Outbox must be flushed ONCE (attemptCount == 1, not 2)",
            markSeenOutbox.all { it.attemptCount == 1 },
        )

        // Calling markAllFeedUnseenSeen() when already empty is a clean no-op
        feedBackend.failBulkException = null
        feedBackend.bulkSetSeenCalls.clear()
        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())
    }

    @Test
    fun markAllFeedUnseenSeen_whenAllItemsAlreadySessionSeen_clearsUiWithoutFlickerAndFlushesOnce() = runTest(testDispatcher) {
        val feedDocs = (1..3).map { idx ->
            ReaderDocumentEntity(
                id = "f_ss_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Session Seen $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = prefs,
        )
        advanceUntilIdle()

        // Mark all items via scroll first -> remainingIds in markAllFeedUnseenSeen() will be empty
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_ss_1", "f_ss_2", "f_ss_3"))
        advanceTimeBy(200L)
        assertEquals(setOf("f_ss_1", "f_ss_2", "f_ss_3"), harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(3, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        val observedUnseenSizes = ArrayList<Int>()
        val collectJob = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { state ->
                observedUnseenSizes.add(state.feedUnseenArticles.size)
            }
        }
        feedBackend.failBulkException = BackendException.TransientServer(503, "Temp offline")
        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        collectJob.cancel()

        val postClearIdx = observedUnseenSizes.indexOf(0)
        assertTrue("feedUnseenArticles must clear immediately to 0", postClearIdx >= 0)
        assertTrue(
            "Zero non-empty feedUnseenArticles frames allowed after optimistic clear: $observedUnseenSizes",
            observedUnseenSizes.subList(postClearIdx, observedUnseenSizes.size).all { it == 0 },
        )
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        val markSeenOutbox = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.MARK_SEEN }
        assertEquals(3, markSeenOutbox.size)
        assertTrue(
            "Outbox must be flushed ONCE (attemptCount == 1)",
            markSeenOutbox.all { it.attemptCount == 1 },
        )
    }

    @Test
    fun markAllFeedUnseenSeen_thenRevertedToUnseenBySyncOrUnmark_reappearsInFeedUnseen() = runTest(testDispatcher) {
        val feedDocs = (1..2).map { idx ->
            ReaderDocumentEntity(
                id = "f_rev_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Revert $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val harness = createHarness(
            initialDocs = feedDocs,
            preferences = prefs,
        )
        advanceUntilIdle()

        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        assertTrue(harness.documentDao.getById("f_rev_1")!!.isSeen)
        assertTrue(harness.documentDao.getById("f_rev_2")!!.isSeen)

        // Simulate a remote sync or unmark reverting f_rev_1 back to isSeen = false
        harness.documentDao.updateSeenStateBatch(listOf("f_rev_1"), isSeen = false, seenAtMs = 0L)
        advanceUntilIdle()
        assertEquals(
            listOf("f_rev_1"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )
    }

    @Test
    fun markAllFeedUnseenSeen_whenMarkArticlesSeenThrowsNonCancellation_doesNotCrashAndRestoresList() = runTest(testDispatcher) {
        val feedDocs = (1..3).map { idx ->
            ReaderDocumentEntity(
                id = "f_err_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Error $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        var shouldFailSeenWrite = true
        val failingDao = object : InMemoryReaderDocumentDao(feedDocs.map { it.copy(tabSlot = TabSlot.FEED.name) }) {
            override suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean, seenAtMs: Long) {
                if (shouldFailSeenWrite && isSeen) {
                    throw IllegalStateException("Simulated DB failure")
                }
                super.updateSeenStateBatch(ids, isSeen, seenAtMs)
            }
        }
        val harness = createHarness(
            preferences = InMemoryAppPreferences(nonEInkMode = true),
            documentDaoOverride = failingDao,
        )
        val vm = harness.viewModel
        advanceUntilIdle()

        assertEquals(3, vm.uiState.value.feedUnseenArticles.size)

        vm.markAllFeedUnseenSeen()
        advanceUntilIdle()

        // Must not crash and must restore feedUnseenArticles
        assertEquals(
            listOf("f_err_1", "f_err_2", "f_err_3"),
            vm.uiState.value.feedUnseenArticles.map { it.id },
        )

        // Once DB recovers, retrying markAllFeedUnseenSeen succeeds cleanly
        shouldFailSeenWrite = false
        vm.markAllFeedUnseenSeen()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.feedUnseenArticles.isEmpty())
        assertEquals(1, harness.feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("f_err_1", "f_err_2", "f_err_3"), harness.feedBackend.bulkSetSeenCalls[0].first)
    }

    @Test
    fun advancePastFinalFeedUnseenPage_preservesUnvisitedNewerUnseenItemsAndOpenDocumentSerializesWithSignOut() = runTest(testDispatcher) {
        val initialFeed = (1..5).map { idx ->
            ReaderDocumentEntity(
                id = "f_p_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val accountStore = InMemoryAccountStore.readwiseLegacy("tok_a")
        val feedBackend = FakeFeedBackend()
        val backendRegistry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = FakeLaterBackend(),
            booksBackend = FakeBooksBackend(),
            authHandler = { submission ->
                val raw = (submission as AuthSubmission.Token).rawToken
                AuthVerificationResult.Success(
                    displayLabel = maskReadwiseToken(raw),
                    serverHost = "readwise.io",
                    credentials = AuthCredentials.ReadwiseToken(raw, sha256Hex(raw)),
                )
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            backendRegistry = backendRegistry,
            initialDocs = initialFeed,
        )
        advanceUntilIdle()

        // Flip page 0 -> page 1 (marks f_p_1..f_p_4 in sessionSeenIds; page 1 has f_p_5)
        harness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()

        // While user is reading page 1, an older-timestamped unseen item arrives at index 0 (< startIdx)
        harness.documentDao.upsert(
            ReaderDocumentEntity(
                id = "f_new_unvisited",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                tabSlot = TabSlot.FEED.name,
                title = "Newly Synced Unvisited",
                isSeen = false,
                feedPublishedAtMs = 500L,
            ),
        )
        advanceUntilIdle()
        assertEquals(6, harness.viewModel.uiState.value.feedUnseenArticles.size)

        // Advancing past final page marks final page items without suppressing unvisited f_new_unvisited!
        harness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        assertEquals(
            listOf("f_new_unvisited"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )
        assertEquals(0, harness.viewModel.uiState.value.feedUnseenPage)

        // Opening f_new_unvisited then immediately signing out cancels serialized feed-seen write cleanly
        // and subsequent connect source (tok_b) serializes through SyncCoordinator without Account A leakage
        harness.viewModel.openDocument(harness.documentDao.getById("f_new_unvisited")!!)
        harness.viewModel.accountActions.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.accountActions.updateConnectSourceToken("tok_b")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()

        assertTrue(harness.viewModel.uiState.value.isTabConfigured(TabSlot.FEED))
        val boundCreds = harness.viewModel.uiState.value.boundAccountFor(TabSlot.FEED)?.credentials
            as AuthCredentials.ReadwiseToken
        assertEquals("tok_b", boundCreds.token)
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
    }

    @Test
    fun eInkMode_preservesFeedAndLaterPagesAcrossArticleOpenAndBack() = runTest(testDispatcher) {
        val feedDocs = (1..12).map { idx ->
            ReaderDocumentEntity(
                id = "feed_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Article $idx",
                isSeen = false,
                feedPublishedAtMs = 100_000L - idx * 1_000L,
                sortTimestampMs = 100_000L - idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend(
            docById = mutableMapOf(
                "feed_9" to testNormalizedDocument(
                    remoteId = "feed_9",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article 9",
                    htmlContent = "<p>E-Ink article body</p>",
                ),
            ),
        )
        val preferences = InMemoryAppPreferences().apply { setNonEInkMode(false) }
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = preferences,
        )
        advanceUntilIdle()

        // Turn to page 2 (items 9..12 at 4 items/page)
        harness.viewModel.setFeedUnseenPage(1)
        harness.viewModel.setFeedUnseenPage(2)
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage)

        // Open article on page 2 and go back -> stays on page 2
        harness.viewModel.openDocument(feedDocs[8])
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("feed_9"), harness.viewModel.uiState.value.route)

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage)
    }

    @Test
    fun saveActiveFeedArticleToLater_clearsFormattingSheetAndAllowsImmediateBackToHome() = runTest(testDispatcher) {
        val feedDoc = ReaderDocumentEntity(
            id = "feed_fmt_save",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Formatting Test",
            isSeen = false,
            isDownloaded = true,
            localContentPath = File(tempDir, "feed_fmt.html").apply { writeText("<p>Feed body</p>") }.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(feedDoc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()

        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)

        harness.viewModel.readerActions.saveActiveFeedArticleToLater()
        advanceUntilIdle()

        val afterSave = harness.viewModel.uiState.value
        assertFalse(afterSave.showOverlay)
        assertFalse(afterSave.showFormattingSheet)
        assertEquals(DocumentLocations.LATER, afterSave.activeDoc?.location)

        // Single navigateBack() must immediately return to Home without being swallowed by hidden formatting sheet
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
    }

    @Test
    fun buildFeedInlineActions_andBuildLaterInlineActions_coverLabelsTonesAndCapabilities() {
        val unseenFeedDoc = ReaderDocumentEntity(
            id = "f1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen Feed",
            isSeen = false,
        )
        val seenFeedActions = buildFeedInlineActions(
            doc = unseenFeedDoc,
            isEffectivelySeen = true,
            onToggleSeen = {},
            onSaveToLater = {},
        )
        assertEquals(listOf("mark_unseen", "save_to_later"), seenFeedActions.map { it.id })
        assertEquals(listOf("Mark Unread", "Save"), seenFeedActions.map { it.label })
        assertEquals(listOf(EInkButtonTone.NEUTRAL, EInkButtonTone.PRIMARY), seenFeedActions.map { it.tone })
        assertTrue(seenFeedActions.all { it.icon != null })

        val unseenFeedActions = buildFeedInlineActions(
            doc = unseenFeedDoc,
            isEffectivelySeen = false,
            onToggleSeen = {},
            onSaveToLater = {},
        )
        assertEquals(listOf("mark_seen", "save_to_later"), unseenFeedActions.map { it.id })
        assertEquals(listOf("Mark Read", "Save"), unseenFeedActions.map { it.label })
        assertTrue(unseenFeedActions.all { it.icon != null })

        val laterUnfav = ReaderDocumentEntity(
            id = "l1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later",
            isFavorite = false,
        )
        val laterActions = buildLaterInlineActions(
            doc = laterUnfav,
            supportsArchive = true,
            supportsFavorites = true,
            onToggleArchive = {},
            onToggleFavorite = {},
        )
        assertEquals(listOf("archive", "favorite"), laterActions.map { it.id })
        assertEquals(listOf("Archive", "Favorite"), laterActions.map { it.label })
        assertEquals(listOf(EInkButtonTone.PRIMARY, EInkButtonTone.NEUTRAL), laterActions.map { it.tone })
        assertTrue(laterActions.all { it.enabled && it.icon != null })

        val archiveFavDisabled = buildLaterInlineActions(
            doc = laterUnfav.copy(location = DocumentLocations.ARCHIVE, isFavorite = true),
            supportsArchive = false,
            supportsFavorites = false,
            onToggleArchive = {},
            onToggleFavorite = {},
        )
        assertEquals(listOf("move_to_later", "remove_favorite"), archiveFavDisabled.map { it.id })
        assertEquals(listOf("Move to Saved", "Remove Favorite"), archiveFavDisabled.map { it.label })
        assertFalse(archiveFavDisabled[0].enabled)
        assertFalse(archiveFavDisabled[1].enabled)
        assertTrue(archiveFavDisabled.all { it.icon != null })
    }

    @Test
    fun toggleFeedArticleSeen_supportsUnseenAndSeenTabsDebounceAndRapidSerialization() = runTest(testDispatcher) {
        val feedUnseen1 = ReaderDocumentEntity(
            id = "feed_u1",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen 1",
            feedPublishedAtMs = 1_000L,
            isSeen = false,
        )
        val feedUnseen2 = ReaderDocumentEntity(
            id = "feed_u2",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen 2",
            feedPublishedAtMs = 2_000L,
            isSeen = false,
        )
        val seenDocs = (1..5).map { idx ->
            ReaderDocumentEntity(
                id = "feed_s$idx",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen $idx",
                feedPublishedAtMs = (100 - idx) * 1_000L,
                readingProgress = 1f,
                isSeen = true,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = listOf(feedUnseen1, feedUnseen2) + seenDocs,
        )
        advanceUntilIdle()

        // 1. Mark unseen -> seen: stays in sessionSeenIds on Unseen tab + 1.5s debounced bulk flush
        harness.viewModel.toggleFeedArticleSeen(feedUnseen1)
        runCurrent()
        assertEquals("Marked read", harness.viewModel.uiState.value.homeToastMessage)
        assertTrue("feed_u1" in harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(listOf("feed_u1", "feed_u2"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertTrue(harness.documentDao.getById("feed_u1")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        advanceTimeBy(1_499L)
        runCurrent()
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(listOf("feed_u1") to true), feedBackend.bulkSetSeenCalls)

        // 2. Toggle session-seen item back to unseen -> zero-flicker retention in feedUnseenArticles, isSeen = false
        val sessionMarkedDoc = harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u1" }
        harness.viewModel.toggleFeedArticleSeen(sessionMarkedDoc)
        runCurrent()
        assertEquals("Marked unread", harness.viewModel.uiState.value.homeToastMessage)
        assertFalse("feed_u1" in harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(listOf("feed_u1", "feed_u2"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertFalse(harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u1" }.isSeen)
        advanceTimeBy(1_500L)
        runCurrent()
        assertFalse(harness.documentDao.getById("feed_u1")!!.isSeen)
        assertEquals(false, feedBackend.bulkSetSeenCalls.last().second)

        // 3. On Seen tab (5 items -> page 1 holds feed_s5): mark feed_s5 unseen -> leaves Seen, enters Unseen, clamps page 1 -> 0
        feedBackend.bulkSetSeenCalls.clear()
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        harness.viewModel.setFeedSeenPage(1)
        runCurrent()
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)

        harness.viewModel.toggleFeedArticleSeen(seenDocs.last())
        runCurrent()
        assertEquals("Marked unread", harness.viewModel.uiState.value.homeToastMessage)
        assertFalse("feed_s5" in harness.viewModel.uiState.value.feedSeenArticles.map { it.id })
        assertTrue("feed_s5" in harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)

        advanceUntilIdle()
        assertFalse(harness.documentDao.getById("feed_s5")!!.isSeen)
        assertEquals(listOf(listOf("feed_s5") to false), feedBackend.bulkSetSeenCalls)

        // 4. Rapid Seen -> Unseen -> Seen serialization ends consistently seen in DB + remote
        feedBackend.bulkSetSeenCalls.clear()
        harness.viewModel.selectFeedFilter(FeedFilter.UNSEEN)
        runCurrent()
        harness.viewModel.toggleFeedArticleSeen(feedUnseen2)
        runCurrent()
        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u2" })
        runCurrent()
        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u2" })
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("feed_u2")!!.isSeen)
        assertEquals(true, feedBackend.bulkSetSeenCalls.last().second)

        // 5. Disconnect FEED clears pendingUnseenIds without stale leak when reconnecting
        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedSeenArticles.first())
        harness.viewModel.accountActions.disconnectTab(TabSlot.FEED)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
    }

    @Test
    fun favoriteMutationQueue_and_feedSeenController_handleImmediateDispatchSafely() = runTest(testDispatcher) {
        val unconfined = UnconfinedTestDispatcher(testScheduler)
        val queueScope = kotlinx.coroutines.CoroutineScope(unconfined + kotlinx.coroutines.SupervisorJob())
        try {
            val laterDoc = ReaderDocumentEntity(
                id = "imm_later_1",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Immediate Later Article",
                isFavorite = false,
            )
            val bookDoc = ReaderDocumentEntity(
                id = "imm_book_1",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "Immediate Book",
                isFavorite = false,
            )
            val laterBackend = FakeLaterBackend()
            val bookGate = CompletableDeferred<Unit>()
            val booksBackend = object : FakeBooksBackend() {
                override suspend fun setFavorite(
                    account: AccountRecord,
                    remoteDocId: String,
                    isFavorite: Boolean,
                    knownOpaqueTagsJson: String,
                ): String? {
                    if (remoteDocId == bookDoc.id) {
                        bookGate.await()
                    }
                    return super.setFavorite(account, remoteDocId, isFavorite, knownOpaqueTagsJson)
                }
            }
            val syncHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = unconfined,
                accountStore = InMemoryAccountStore.readwiseLegacy("tok"),
                documentDao = InMemoryReaderDocumentDao(listOf(laterDoc, bookDoc)),
                laterBackend = laterBackend,
                booksBackend = booksBackend,
            )
            val queue = FavoriteMutationQueue(
                scope = queueScope,
                syncCoordinator = syncHarness.syncCoordinator,
                documentDao = syncHarness.documentDao,
                ioDispatcher = unconfined,
            )
            val drainedIds = mutableListOf<String>()

            // Immediate enqueueToggle must persist to Room & remote (previously dropped when favoritePersistJob === myJob failed)
            val nextFav = queue.enqueueToggle(laterDoc) { id, _ -> drainedIds += id }
            assertTrue(nextFav)
            assertTrue(syncHarness.documentDao.getById(laterDoc.id)!!.isFavorite)
            assertEquals(listOf(Triple(laterDoc.id, true, "[]")), laterBackend.favoriteCalls)
            assertEquals(listOf(laterDoc.id), drainedIds)

            // cancelForTab restarting a remaining queued tab on an immediate dispatcher must also drain
            queue.enqueueToggle(bookDoc) { _, _ -> }
            queue.enqueueToggle(laterDoc.copy(isFavorite = true)) { id, _ -> drainedIds += id }
            queue.cancelForTab(TabSlot.BOOKS)
            bookGate.complete(Unit)
            assertFalse(syncHarness.documentDao.getById(laterDoc.id)!!.isFavorite)
            assertEquals(listOf(laterDoc.id, laterDoc.id), drainedIds)

            // FeedSeenController.markSingleArticleUnseen on immediate dispatcher when sync returns synchronously
            val unboundFeedAccountStore = InMemoryAccountStore()
            val unboundHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = unconfined,
                accountStore = unboundFeedAccountStore,
            )
            val feedController = FeedSeenController(
                scope = queueScope,
                syncCoordinator = unboundHarness.syncCoordinator,
            )
            // Must not throw UninitializedPropertyAccessException on immediate completion (no binding / flushImmediately = true)
            feedController.markSingleArticleUnseen(docId = "feed_missing", flushImmediately = true)
            assertTrue("feed_missing" in feedController.pendingUnseenIdsFlow.value)
        } finally {
            queueScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun tabStatusProjection_stripsSyncProgressCountsFromUiState_whileCurrentTabSyncProgressExposesLiveCounts() = runTest(testDispatcher) {
        val meta1 = testNormalizedDocument(
            remoteId = "lat_1",
            tabSlot = TabSlot.LATER,
            title = "Later 1",
            htmlContent = null,
        )
        val meta2 = testNormalizedDocument(
            remoteId = "lat_2",
            tabSlot = TabSlot.LATER,
            title = "Later 2",
            htmlContent = null,
        )
        val meta3 = testNormalizedDocument(
            remoteId = "lat_3",
            tabSlot = TabSlot.LATER,
            title = "Later 3",
            htmlContent = null,
        )

        val progressTick1Reached = CompletableDeferred<Unit>()
        val progressTick1Release = CompletableDeferred<Unit>()
        val progressTick2Reached = CompletableDeferred<Unit>()
        val progressTick2Release = CompletableDeferred<Unit>()
        val secondFetchEntered = CompletableDeferred<Unit>()
        val secondFetchRelease = CompletableDeferred<Unit>()

        val laterBackend = object : FakeLaterBackend(
            laterDocs = listOf(meta1, meta2, meta3),
            docById = mutableMapOf(
                "lat_1" to meta1.copy(htmlContent = "<p>Body 1</p>"),
                "lat_2" to meta2.copy(htmlContent = "<p>Body 2</p>"),
                "lat_3" to meta3.copy(htmlContent = "<p>Body 3</p>"),
            ),
            onFetchDocumentHook = { remoteId ->
                if (remoteId == "lat_2") {
                    secondFetchEntered.complete(Unit)
                    secondFetchRelease.await()
                }
            },
        ) {
            override suspend fun syncLaterAndArchive(
                account: AccountRecord,
                syncState: TabSyncState?,
                forceFullSync: Boolean,
                includeHtmlContent: Boolean,
                syncCycleId: String?,
                sharedMinWatermark: String?,
                includeRawBookUrlsInDelta: Boolean,
                onProgress: ((loaded: Int, total: Int) -> Unit)?,
            ): BackendSyncResult<com.epod.reader.backends.model.NormalizedDocument> {
                onProgress?.invoke(1, 3)
                progressTick1Reached.complete(Unit)
                progressTick1Release.await()

                onProgress?.invoke(2, 3)
                progressTick2Reached.complete(Unit)
                progressTick2Release.await()

                return super.syncLaterAndArchive(
                    account = account,
                    syncState = syncState,
                    forceFullSync = forceFullSync,
                    includeHtmlContent = includeHtmlContent,
                    syncCycleId = syncCycleId,
                    sharedMinWatermark = sharedMinWatermark,
                    includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
                    onProgress = onProgress,
                )
            }
        }

        val harness = createHarness(laterBackend = laterBackend)
        advanceUntilIdle()

        val uiStateEmissions = mutableListOf<ReaderUiState>()
        val collectorJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { uiStateEmissions.add(it) }
        }
        try {
            harness.viewModel.syncTab(TabSlot.LATER, forceFull = true)
            runCurrent()
            progressTick1Reached.await()

            // Phase 1 (count-only onProgress tick 1/3 -> 2/3): uiState strips counts and does not re-emit
            val projectedAtTick1 = harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]
            assertEquals(true, projectedAtTick1?.syncProgress?.active)
            assertEquals(0, projectedAtTick1?.syncProgress?.completed)
            assertEquals(0, projectedAtTick1?.syncProgress?.total)
            val liveAtTick1 = harness.viewModel.currentTabSyncProgress(TabSlot.LATER)
            assertTrue(liveAtTick1.active)
            assertEquals(1, liveAtTick1.completed)
            assertEquals(3, liveAtTick1.total)

            val emissionsBeforeTick2 = uiStateEmissions.size
            progressTick1Release.complete(Unit)
            runCurrent()
            progressTick2Reached.await()

            assertEquals(emissionsBeforeTick2, uiStateEmissions.size)
            val liveAtTick2 = harness.viewModel.currentTabSyncProgress(TabSlot.LATER)
            assertTrue(liveAtTick2.active)
            assertEquals(2, liveAtTick2.completed)
            assertEquals(3, liveAtTick2.total)
            assertEquals(0, harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]?.syncProgress?.completed)
            assertEquals(0, harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]?.syncProgress?.total)

            // Phase 2 (mid-auto-download blocked inside fetchArticleHtml for lat_2 after lat_1 finishes)
            progressTick2Release.complete(Unit)
            runCurrent()
            secondFetchEntered.await()

            val projectedMidDownload = harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]
            assertEquals(true, projectedMidDownload?.syncProgress?.active)
            assertEquals(0, projectedMidDownload?.syncProgress?.completed)
            assertEquals(0, projectedMidDownload?.syncProgress?.total)

            val liveMidDownload = harness.viewModel.currentTabSyncProgress(TabSlot.LATER)
            assertTrue(liveMidDownload.active)
            assertTrue("Expected completed > 0, got ${liveMidDownload.completed}", liveMidDownload.completed > 0)
            assertTrue("Expected total > 0, got ${liveMidDownload.total}", liveMidDownload.total > 0)

            secondFetchRelease.complete(Unit)
            advanceUntilIdle()
            assertFalse(harness.viewModel.currentTabSyncProgress(TabSlot.LATER).active)
        } finally {
            progressTick1Release.complete(Unit)
            progressTick2Release.complete(Unit)
            secondFetchRelease.complete(Unit)
            collectorJob.cancel()
        }
    }
}
