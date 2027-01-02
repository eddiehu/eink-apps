package com.epod.reader.ui

import com.epod.eink.ui.components.EInkButtonTone
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.ui.screens.buildFeedInlineActions
import com.epod.reader.ui.screens.buildLaterInlineActions
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.home.FavoriteMutationQueue
import com.epod.reader.ui.home.FeedSeenController
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.ReaderUiState

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFeedActionsAndMarkAllTest : ReaderViewModelTestBase() {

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
