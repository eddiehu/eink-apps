package com.epod.reader.ui

import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.HomeScrollPosition
import com.epod.reader.ui.home.HomeSlice
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelLaterLibraryTest : ReaderViewModelTestBase() {

    @Test
    fun homePagination_handlesTabSwitchingAndVolumeKeyPageTurns() = runTest(testDispatcher) {
        val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
        val initialLater = (1..8).map { idx ->
            ReaderDocumentEntity(
                id = "later_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later Article $idx",
                sortTimestampMs = 1000L - idx,
            )
        }
        val initialArchive = (1..7).map { idx ->
            ReaderDocumentEntity(
                id = "arch_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archived Article $idx",
                sortTimestampMs = 1000L - idx,
            )
        }
        val initialBooks = (1..5).map { idx ->
            ReaderDocumentEntity(
                id = "book_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "Book $idx",
                sortTimestampMs = 1000L - idx,
            )
        }
        val harness = createHarness(
            accountStore = accountStore,
            initialDocs = initialLater + initialArchive + initialBooks,
        )
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(HomeTab.FEED, harness.viewModel.uiState.value.selectedTab)
        harness.viewModel.selectHomeTab(HomeTab.LATER)
        assertEquals(8, harness.viewModel.uiState.value.laterArticles.size)
        assertEquals(0, harness.viewModel.uiState.value.laterPage)

        // Volume Down advances Later page (8 items -> 2 pages of 4)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        // Clamped at max page
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.laterPage)

        // Switch to Archive filter (7 items -> 2 pages)
        harness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        assertEquals(0, harness.viewModel.uiState.value.archivePage)
        harness.viewModel.onVolumeDownPressed()
        assertEquals(1, harness.viewModel.uiState.value.archivePage)
        harness.viewModel.resetCurrentHomePageToZero()
        assertEquals(0, harness.viewModel.uiState.value.archivePage)

        // Switch to Books tab (5 books -> 2 pages of 2x2)
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.onVolumeDownPressed()
        assertEquals(1, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.onVolumeUpPressed()
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
    }


    @Test
    fun nonEInkMode_preservesHomeScrollPositionAcrossArticleOpenAndBack() = runTest(testDispatcher) {
        val feedDocs = (1..20).map { idx ->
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
                "feed_13" to testNormalizedDocument(
                    remoteId = "feed_13",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article 13",
                    htmlContent = "<p>Article body</p>",
                ),
            ),
        )
        val preferences = InMemoryAppPreferences().apply { setNonEInkMode(true) }
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = preferences,
        )
        advanceUntilIdle()

        val initialGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.FEED_UNSEEN)
        harness.viewModel.markFeedArticlesSeenOnScroll(feedDocs.take(12).map { it.id })
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.FEED_UNSEEN,
            firstVisibleItemIndex = 12,
            firstVisibleItemScrollOffset = 48,
            generation = initialGen,
        )
        assertEquals(
            HomeScrollPosition(12, 48),
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )

        // Open article 13 and return to Home -> scroll position is retained
        harness.viewModel.openDocument(feedDocs[12])
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("feed_13"), harness.viewModel.uiState.value.route)

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(
            HomeScrollPosition(12, 48),
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )
        assertEquals(initialGen, harness.viewModel.getHomeScrollGeneration(HomeSlice.FEED_UNSEEN))

        // Open Settings and go back -> scroll position is still retained
        harness.viewModel.openSettings()
        harness.viewModel.navigateBack()
        assertEquals(
            HomeScrollPosition(12, 48),
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )

        // Switching Feed filter clears sessionSeenIds and resets FEED_UNSEEN scroll; stale dispose write is ignored
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        val newGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.FEED_UNSEEN)
        assertTrue(newGen > initialGen)
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN))

        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.FEED_UNSEEN,
            firstVisibleItemIndex = 12,
            firstVisibleItemScrollOffset = 48,
            generation = initialGen,
        )
        assertEquals(
            "Stale DisposableEffect onDispose write must not overwrite reset scroll position",
            HomeScrollPosition.ZERO,
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )

        // Clamp helper protects against list shrinkage
        assertEquals(
            HomeScrollPosition(4, 0),
            HomeScrollPosition(12, 48).clampForItemCount(5),
        )
        assertEquals(
            HomeScrollPosition.ZERO,
            HomeScrollPosition(12, 48).clampForItemCount(0),
        )
    }


    @Test
    fun resolveContinueReadingLaterArticle_resolvesOnlyActiveLastReadArticleWithNoFallback() {
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(emptyList(), "any"))

        val feedArticle = ReaderDocumentEntity(
            id = "feed_art",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Item",
            lastReadAtMs = 900_000L,
            readingProgress = 0.9f,
            addedAtMs = 900_000L,
        )
        val archiveArticle = ReaderDocumentEntity(
            id = "arch_art",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archived Item",
            lastReadAtMs = 950_000L,
            readingProgress = 1.0f,
            addedAtMs = 950_000L,
        )
        val laterSlotBook = ReaderDocumentEntity(
            id = "later_book",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Item",
            lastReadAtMs = 999_000L,
            readingProgress = 0.8f,
            addedAtMs = 999_000L,
        )
        val unreadLater = ReaderDocumentEntity(
            id = "later_unread",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Unread Later",
            lastReadAtMs = 0L,
            readingProgress = 0f,
            addedAtMs = 800_000L,
        )
        val inProgressLater = ReaderDocumentEntity(
            id = "later_in_progress",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "In Progress Later",
            lastReadAtMs = 500_000L,
            readingProgress = 0.6f,
            addedAtMs = 700_000L,
        )

        val poolWithInProgress = listOf(feedArticle, archiveArticle, laterSlotBook, unreadLater, inProgressLater)

        // Null, blank, missing, and non-active-Later IDs return null even when other in-progress Later articles exist
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, null))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "   "))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "feed_art"))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "arch_art"))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "later_book"))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "missing"))

        // Persisted ID (including padded whitespace) selects active Later article even with 0 progress & lastReadAtMs == 0
        assertEquals(
            "later_unread",
            HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "  later_unread ")?.id,
        )
        assertEquals(
            "later_in_progress",
            HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "later_in_progress")?.id,
        )
    }


    @Test
    fun laterTab_sortsByDateSavedAndTracksContinueReadingLifecycle() = runTest(testDispatcher) {
        val bodyHtml = (1..30).joinToString("") { "<p>Paragraph $it of a multi-page later essay for progress testing.</p>" }
        fun writeHtml(name: String): String = File(tempDir, "$name.html").apply {
            writeText(bodyHtml)
        }.absolutePath

        var now = 1_000_000L
        val prefs = InMemoryAppPreferences()
        val laterNewest = ReaderDocumentEntity(
            id = "later_newest",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Newest Saved",
            localContentPath = writeHtml("later_newest"),
            isDownloaded = true,
            addedAtMs = 30_000L,
            sortTimestampMs = 30_000L,
        )
        val laterMiddle = ReaderDocumentEntity(
            id = "later_middle",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Middle Saved",
            localContentPath = writeHtml("later_middle"),
            isDownloaded = true,
            addedAtMs = 20_000L,
            sortTimestampMs = 20_000L,
        )
        val laterOldest = ReaderDocumentEntity(
            id = "later_oldest",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Oldest Saved",
            localContentPath = writeHtml("later_oldest"),
            isDownloaded = true,
            addedAtMs = 10_000L,
            sortTimestampMs = 10_000L,
        )
        val archiveDoc = ReaderDocumentEntity(
            id = "arch_1",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archived Item",
            localContentPath = writeHtml("arch_1"),
            isDownloaded = true,
            addedAtMs = 5_000L,
            sortTimestampMs = 50_000L,
        )
        val feedDoc = ReaderDocumentEntity(
            id = "feed_1",
            tabSlot = TabSlot.FEED.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Item To Save",
            localContentPath = writeHtml("feed_1"),
            isDownloaded = true,
            isSeen = false,
            addedAtMs = 40_000L,
            feedPublishedAtMs = 40_000L,
            sortTimestampMs = 40_000L,
        )

        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val initialDocs = listOf(laterOldest, laterNewest, laterMiddle, archiveDoc, feedDoc)
        val harness = createHarness(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            initialDocs = initialDocs,
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()

        // 1. Initial Later sort is addedAtMs DESC and Continue Reading starts empty
        assertEquals(
            listOf("later_newest", "later_middle", "later_oldest"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )
        assertNull(harness.viewModel.uiState.value.continueReadingLaterArticle)
        assertNull(prefs.lastReadLaterArticleIdFlow.value)

        // 2. Opening later_oldest, reading ahead, and closing back to Home updates Continue Reading and pins later_oldest first
        now += 5_000L
        harness.viewModel.openDocument(laterOldest)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pageCount >= 2)
        harness.viewModel.readerActions.goToReaderPage(1)
        advanceTimeBy(500L)
        val expectedOldestProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(expectedOldestProgress > 0f)
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )
        assertEquals("later_oldest", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_oldest", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            expectedOldestProgress,
            harness.viewModel.uiState.value.continueReadingLaterArticle!!.readingProgress,
            0.0001f,
        )

        // 3. Restarting ViewModel with persisted preferences + DB preserves continueReadingLaterArticle and pinned-first ordering
        val restartedHarness = createHarness(
            initialDocs = harness.documentDao.getAll(),
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()
        assertEquals("later_oldest", restartedHarness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            restartedHarness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 4. Opening Feed or Archive article leaves lastReadLaterArticleId and Later pinning untouched
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals("later_oldest", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_oldest", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals("later_oldest", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_oldest", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 5. Opening later_middle switches Continue Reading to later_middle and restores later_oldest to date-saved order
        now += 5_000L
        harness.viewModel.openDocument(laterMiddle)
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(
            listOf("later_middle", "later_newest", "later_oldest"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )
        assertEquals("later_middle", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_middle", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)

        // 6. Archiving later_middle removes it immediately on Frame 0, clears persisted ID, and clears Continue Reading without falling back to later_oldest
        harness.viewModel.openDocument(laterMiddle)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.readerActions.confirmPendingAction()
        val frame0ArchiveState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, frame0ArchiveState.route)
        assertEquals(listOf("later_newest", "later_oldest"), frame0ArchiveState.laterArticles.map { it.id })
        assertNull(prefs.lastReadLaterArticleIdFlow.value)
        assertNull(frame0ArchiveState.continueReadingLaterArticle)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.continueReadingLaterArticle)
        assertEquals(listOf("later_newest", "later_oldest"), harness.viewModel.uiState.value.laterArticles.map { it.id })

        val afterArchiveRestart = createHarness(
            initialDocs = harness.documentDao.getAll(),
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()
        assertNull(afterArchiveRestart.viewModel.uiState.value.continueReadingLaterArticle)
        assertEquals(
            listOf("later_newest", "later_oldest"),
            afterArchiveRestart.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 7. Saving an open Feed article in-place to Later sets lastReadLaterArticleId, Continue Reading, and pins it first
        now += 5_000L
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.saveActiveFeedArticleToLater()
        advanceUntilIdle()
        assertEquals("feed_1", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("feed_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(
            listOf("feed_1", "later_newest", "later_oldest"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 8. Deleted uncached Later article (404 on open) evicts itself and clears/falls back Continue Reading
        val laterDeleted = ReaderDocumentEntity(
            id = "later_deleted",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Deleted Later Article",
            isDownloaded = false,
            addedAtMs = 35_000L,
            sortTimestampMs = 35_000L,
        )
        val deletedPrefs = InMemoryAppPreferences().apply {
            setLastReadLaterArticleId("later_deleted")
        }
        val failingHarness = createHarness(
            laterBackend = FakeLaterBackend(deletedRemoteIds = mutableSetOf("later_deleted")),
            initialDocs = listOf(laterDeleted, laterOldest.copy(lastReadAtMs = 1_001_000L)),
            nowMs = { now },
            preferences = deletedPrefs,
            networkOnline = true,
        )
        advanceUntilIdle()
        assertEquals("later_deleted", failingHarness.viewModel.uiState.value.continueReadingLaterArticle?.id)

        failingHarness.viewModel.openDocument(laterDeleted)
        advanceUntilIdle()
        val postDeleteState = failingHarness.viewModel.uiState.value
        assertEquals(AppRoute.Home, postDeleteState.route)
        assertEquals(listOf("later_oldest"), postDeleteState.laterArticles.map { it.id })
        assertNull(deletedPrefs.lastReadLaterArticleIdFlow.value)
        assertNull(postDeleteState.lastReadLaterArticleId)
        assertNull(postDeleteState.continueReadingLaterArticle)

        // 9. Remotely archiving the current Continue Reading Later article in Room clears continueReadingLaterArticle without falling back
        val remoteArchivePrefs = InMemoryAppPreferences(lastReadLaterArticleId = "later_middle")
        val remoteHarness = createHarness(
            initialDocs = listOf(
                laterNewest,
                laterMiddle.copy(lastReadAtMs = 1_002_000L, readingProgress = 0.5f),
                laterOldest.copy(lastReadAtMs = 1_001_000L, readingProgress = 0.3f),
            ),
            nowMs = { now },
            preferences = remoteArchivePrefs,
        )
        advanceUntilIdle()
        assertEquals("later_middle", remoteHarness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        remoteHarness.documentDao.upsert(
            laterMiddle.copy(
                location = DocumentLocations.ARCHIVE,
                readingProgress = 1f,
                lastReadAtMs = 1_003_000L,
            ),
        )
        advanceUntilIdle()
        assertNull(remoteHarness.viewModel.uiState.value.continueReadingLaterArticle)
        assertEquals(
            listOf("later_newest", "later_oldest"),
            remoteHarness.viewModel.uiState.value.laterArticles.map { it.id },
        )
    }


    @Test
    fun crossTabPageSizesRemainIndependentAndThreePerPageClampAndPrefetchWork() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val dayMs = 86_400_000L

        // 1. Cross-tab page sizes: changing Later (4 <-> 3) never drifts Feed pages, and vice versa
        val unseenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_unseen_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "XT Unseen $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val seenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_seen_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "XT Seen $idx",
                isSeen = true,
                feedPublishedAtMs = (200 - idx) * 1_000L,
            )
        }
        val laterDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_later_$idx",
                tabSlot = TabSlot.LATER.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "XT Later $idx",
                addedAtMs = (300 - idx) * 1_000L,
                sortTimestampMs = (300 - idx) * 1_000L,
            )
        }
        val archiveDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_arch_$idx",
                tabSlot = TabSlot.LATER.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "XT Archive $idx",
                sortTimestampMs = (400 - idx) * 1_000L,
            )
        }
        val xtHarness = createHarness(
            initialDocs = unseenDocs + seenDocs + laterDocs + archiveDocs,
        )
        advanceUntilIdle()

        xtHarness.viewModel.setFeedSeenPage(2)
        xtHarness.viewModel.setFeedUnseenPage(1)
        xtHarness.viewModel.setLaterPage(1)
        xtHarness.viewModel.setArchivePage(1)
        advanceUntilIdle()

        // Switching Later 4 -> 3 -> 4 must not move Feed pages or mutate feedArticlesPerPage
        xtHarness.viewModel.setLaterArticlesPerPage(3)
        assertEquals(3, xtHarness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(4, xtHarness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(1, xtHarness.viewModel.uiState.value.feedUnseenPage)
        assertEquals(2, xtHarness.viewModel.uiState.value.feedSeenPage)

        // Setting Later page to 2 (3/page) while toggling Feed 4 -> 3 -> 4 must not move Later/Archive pages
        xtHarness.viewModel.setLaterPage(2)
        xtHarness.viewModel.setArchivePage(2)
        xtHarness.viewModel.setFeedArticlesPerPage(3)
        xtHarness.viewModel.setFeedArticlesPerPage(4)
        assertEquals(2, xtHarness.viewModel.uiState.value.laterPage)
        assertEquals(2, xtHarness.viewModel.uiState.value.archivePage)
        assertEquals(3, xtHarness.viewModel.uiState.value.laterArticlesPerPage)

        // 2. ConfirmAction.ARCHIVE_ARTICLE clamps laterPage 1 -> 0 when 4 items shrink to 3 at 3 rows/page
        val fourLaterDocs = (1..4).map { idx ->
            ReaderDocumentEntity(
                id = "arch3_later_$idx",
                tabSlot = TabSlot.LATER.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Arch3 Later $idx",
                addedAtMs = (100 - idx) * 1_000L,
                sortTimestampMs = (100 - idx) * 1_000L,
            )
        }
        val archClampHarness = createHarness(
            laterBackend = FakeLaterBackend(
                docById = mutableMapOf(
                    "arch3_later_4" to testNormalizedDocument(
                        remoteId = "arch3_later_4",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Arch3 Later 4",
                        htmlContent = "<p>Article body for archiving.</p>",
                    ),
                ),
            ),
            initialDocs = fourLaterDocs,
        )
        advanceUntilIdle()
        archClampHarness.viewModel.setLaterArticlesPerPage(3)
        archClampHarness.viewModel.setLaterPage(1)
        assertEquals(1, archClampHarness.viewModel.uiState.value.laterPage)
        archClampHarness.viewModel.openDocument(fourLaterDocs[3])
        advanceUntilIdle()
        archClampHarness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        archClampHarness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(3, archClampHarness.viewModel.uiState.value.laterArticles.size)
        assertEquals(0, archClampHarness.viewModel.uiState.value.laterPage)

        // 3. Archive & Feed Seen final-page detection and advancePastFinal*Page at 3 rows/page
        val apiArchiveDocs = (1..8).map { idx ->
            val ts = now - idx * 60_000L
            testNormalizedDocument(
                remoteId = "arch3_item_$idx",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.ARCHIVE,
                title = "Archive3 $idx",
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val apiFeedSeenDocs = (1..8).map { idx ->
            val ts = now - (idx + 5) * dayMs
            testNormalizedDocument(
                remoteId = "seen3_item_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "FeedSeen3 $idx",
                isSeen = true,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val prefetchHarness = createHarness(
            feedBackend = FakeFeedBackend(feedDocs = apiFeedSeenDocs, feedPageSize = 4),
            laterBackend = FakeLaterBackend(archiveDocs = apiArchiveDocs, archivePageSize = 4),
            nowMs = { now },
        )
        advanceUntilIdle()
        prefetchHarness.viewModel.setFeedArticlesPerPage(3)
        prefetchHarness.viewModel.setLaterArticlesPerPage(3)

        // Archive: 4 loaded items at 3/page = pages 0..1
        prefetchHarness.viewModel.selectHomeTab(HomeTab.LATER)
        prefetchHarness.viewModel.syncTab(TabSlot.LATER)
        advanceUntilIdle()
        prefetchHarness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        assertEquals(4, prefetchHarness.viewModel.uiState.value.archiveArticles.size)
        assertFalse(HomePaginationHelper.isAtFinalArchivePage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.setArchivePage(1)
        assertTrue(HomePaginationHelper.isAtFinalArchivePage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.advancePastFinalArchivePage()
        advanceUntilIdle()
        assertEquals(8, prefetchHarness.viewModel.uiState.value.archiveArticles.size)
        assertEquals(2, prefetchHarness.viewModel.uiState.value.archivePage)

        // Feed Seen: 4 loaded items at 3/page = pages 0..1
        prefetchHarness.viewModel.selectHomeTab(HomeTab.FEED)
        prefetchHarness.viewModel.syncTab(TabSlot.FEED)
        advanceUntilIdle()
        prefetchHarness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        assertEquals(4, prefetchHarness.viewModel.uiState.value.feedSeenArticles.size)
        assertFalse(HomePaginationHelper.isAtFinalFeedSeenPage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.setFeedSeenPage(1)
        assertTrue(HomePaginationHelper.isAtFinalFeedSeenPage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.advancePastFinalFeedSeenPage()
        advanceUntilIdle()
        assertEquals(8, prefetchHarness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(2, prefetchHarness.viewModel.uiState.value.feedSeenPage)
    }


    @Test
    fun orderLaterArticles_pinsActiveContinueReadingAndRestoresDateSavedOrder() {
        assertTrue(HomePaginationHelper.orderLaterArticles(emptyList(), null).isEmpty())

        val artA = ReaderDocumentEntity(
            id = "art_a",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "A",
            addedAtMs = 10_000L,
        )
        val artB = artA.copy(id = "art_b", title = "B", addedAtMs = 30_000L)
        val artC = artA.copy(id = "art_c", title = "C", addedAtMs = 20_000L)
        val artTie1 = artA.copy(id = "art_tie_1", title = "Tie 1", addedAtMs = 20_000L)
        val archived = artA.copy(id = "arch", location = DocumentLocations.ARCHIVE, addedAtMs = 99_000L)
        val book = artA.copy(id = "book", kind = DocumentKinds.BOOK, addedAtMs = 99_000L)

        // Single-item list returned unchanged
        assertEquals(listOf(artA), HomePaginationHelper.orderLaterArticles(listOf(artA), artA))

        // Pinning artA puts it first; remaining items sorted by addedAtMs DESC, id ASC
        val pinnedA = HomePaginationHelper.orderLaterArticles(listOf(artB, artTie1, artA, artC), artA)
        assertEquals(listOf("art_a", "art_b", "art_c", "art_tie_1"), pinnedA.map { it.id })

        // Unpinning (null or non-Later/archived/book target) restores previously pinned artA to addedAtMs DESC order
        assertEquals(
            listOf("art_b", "art_c", "art_tie_1", "art_a"),
            HomePaginationHelper.orderLaterArticles(pinnedA, null).map { it.id },
        )
        assertEquals(
            listOf("art_b", "art_c", "art_tie_1", "art_a"),
            HomePaginationHelper.orderLaterArticles(pinnedA, archived).map { it.id },
        )
        assertEquals(
            listOf("art_b", "art_c", "art_tie_1", "art_a"),
            HomePaginationHelper.orderLaterArticles(pinnedA, book).map { it.id },
        )

        // Switching pinned article to artC moves artC to 0 and restores artA cleanly
        val pinnedC = HomePaginationHelper.orderLaterArticles(pinnedA, artC)
        assertEquals(listOf("art_c", "art_b", "art_tie_1", "art_a"), pinnedC.map { it.id })
    }


    @Test
    fun reconnectSync_handlesOfflineDeferralNetworkErrorAutoRetryCooldownOutboxFlushAndBackgroundStop() = runTest(testDispatcher) {
        val baseEpochMs = 1_763_500_000_000L
        val clock: () -> Long = { baseEpochMs + testScheduler.currentTime }

        // 1. Offline onForegroundStart() marks deferred sync without consuming cooldown -> reconnect false->true runs sync after 1500ms debounce
        val feedBackend1 = FakeFeedBackend()
        val laterBackend1 = FakeLaterBackend()
        val booksBackend1 = FakeBooksBackend()
        val harness1 = createHarness(
            feedBackend = feedBackend1,
            laterBackend = laterBackend1,
            booksBackend = booksBackend1,
            nowMs = clock,
            networkOnline = false,
        )
        advanceUntilIdle()

        harness1.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(0, feedBackend1.syncCalls.size)
        assertEquals(0, laterBackend1.syncCalls.size)
        assertEquals(0, booksBackend1.syncCalls.size)

        harness1.networkMonitor.setState(isConnected = true)
        advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS - 1L)
        runCurrent()
        assertEquals("Must debounce reconnect sync for 1,500ms", 0, feedBackend1.syncCalls.size)

        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals(1, feedBackend1.syncCalls.size)
        assertEquals(1, laterBackend1.syncCalls.size)
        assertEquals(1, booksBackend1.syncCalls.size)

        // Subsequent onForegroundStart() within 5m cooldown does not redundantly sync
        harness1.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(1, feedBackend1.syncCalls.size)

        // 2. BackendException.Network during syncNow marks deferred sync (does NOT set needsReauth) -> reconnect false->true auto-retries within cooldown
        feedBackend1.failSyncException = BackendException.Network("Unable to resolve host \"readwise.io\"")
        harness1.viewModel.syncNow()
        advanceUntilIdle()
        assertEquals(2, feedBackend1.syncCalls.size)
        assertFalse(harness1.accountStore.accountFor(InMemoryAccountStore.LEGACY_ACCOUNT_ID)!!.needsReauth)
        assertFalse(harness1.viewModel.uiState.value.tabStatusBySlot[TabSlot.FEED]?.needsReauth == true)
        assertTrue(harness1.viewModel.uiState.value.syncError.orEmpty().contains("Unable to resolve host"))

        feedBackend1.failSyncException = null
        harness1.networkMonitor.setState(isConnected = false)
        runCurrent()
        harness1.networkMonitor.setState(isConnected = true)
        advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS)
        advanceUntilIdle()
        assertEquals("Expected deferred sync after BackendException.Network to auto-retry within cooldown", 3, feedBackend1.syncCalls.size)
        assertNull(harness1.viewModel.uiState.value.syncError)

        // 3. Offline local mutation queued within 5m cooldown flushes outbox automatically on reconnect while foregrounded (no redundant full sync)
        val laterHtml = File(tempDir, "reconnect_later.html").apply { writeText("<p>Body</p>") }
        val laterDoc = ReaderDocumentEntity(
            id = "later_rec_1",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Offline Archive Test",
            localContentPath = laterHtml.absolutePath,
            isDownloaded = true,
        )
        harness1.documentDao.upsert(laterDoc)
        advanceUntilIdle()

        harness1.networkMonitor.setState(isConnected = false)
        runCurrent()
        harness1.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        harness1.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness1.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertTrue(laterBackend1.archivedCalls.isEmpty())
        assertTrue(harness1.outboxDao.getAllOrdered().any { it.docId == "later_rec_1" })

        harness1.networkMonitor.setState(isConnected = true)
        advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS)
        advanceUntilIdle()
        assertTrue("Expected offline queued archive to flush on reconnect", "later_rec_1" in laterBackend1.archivedCalls)
        assertTrue(harness1.outboxDao.getAllOrdered().isEmpty())
        assertEquals("Outbox flush within cooldown must not trigger full sync", 3, feedBackend1.syncCalls.size)

        // 4. Reconnect false->true while backgrounded (onBackgroundStop) triggers ZERO syncs until next onForegroundStart()
        val feedBackendBg = FakeFeedBackend()
        val harnessBg = createHarness(
            feedBackend = feedBackendBg,
            nowMs = clock,
            networkOnline = false,
        )
        advanceUntilIdle()

        harnessBg.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(0, feedBackendBg.syncCalls.size)

        // First test cancelling an in-flight debounce timer when onBackgroundStop() arrives mid-debounce
        harnessBg.networkMonitor.setState(isConnected = true)
        advanceTimeBy(500L)
        harnessBg.viewModel.onBackgroundStop()
        advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertEquals(0, feedBackendBg.syncCalls.size)

        // Now test false -> true reconnect entirely while backgrounded
        harnessBg.networkMonitor.setState(isConnected = false)
        runCurrent()
        harnessBg.networkMonitor.setState(isConnected = true)
        advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertEquals("Backgrounded reconnect must trigger zero sync calls", 0, feedBackendBg.syncCalls.size)

        // Next onForegroundStart() while online executes the deferred sync immediately
        harnessBg.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(1, feedBackendBg.syncCalls.size)
    }


    @Test
    fun homeToastMessage_autoClearsAndClearsOnOpenDocument() = runTest(testDispatcher) {
        val doc = ReaderDocumentEntity(
            id = "toast_doc",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Toast Story",
            localContentPath = File(tempDir, "toast.html").apply { writeText("<p>Toast</p>") }.absolutePath,
            isDownloaded = true,
        )
        val harness = createHarness(initialDocs = listOf(doc))
        advanceUntilIdle()

        harness.viewModel.toggleFeedArticleSeen(doc)
        runCurrent()
        assertEquals("Marked read", harness.viewModel.uiState.value.homeToastMessage)

        advanceTimeBy(1_800L)
        runCurrent()
        assertNull(harness.viewModel.uiState.value.homeToastMessage)

        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedUnseenArticles.single())
        runCurrent()
        assertEquals("Marked unread", harness.viewModel.uiState.value.homeToastMessage)

        harness.viewModel.openDocument(doc)
        runCurrent()
        assertNull(harness.viewModel.uiState.value.homeToastMessage)
    }

}
