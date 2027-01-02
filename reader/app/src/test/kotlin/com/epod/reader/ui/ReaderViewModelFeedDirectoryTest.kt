package com.epod.reader.ui

import com.epod.eink.system.NetworkState
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.DiscoveredFeed
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.NormalizedFeed
import com.epod.reader.backends.model.NormalizedFeedFolder
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.SubscribeFeedResult
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryRow
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryFeedDirectoryDao
import com.epod.reader.testutil.testMinifluxDescriptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.FeedManageSheetState
import com.epod.reader.ui.state.FeedMarkReadConfirmTarget

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFeedDirectoryTest : ReaderViewModelTestBase() {

    private val rssFeedCaps = BackendCapabilities(
        supportsFeedDirectory = true,
        supportsFeedFolders = true,
        supportsMultipleFoldersPerFeed = false,
        supportsStandaloneFolderCreation = true,
        supportsFeedManagement = true,
    )

    private fun minifluxAccount(id: String = "mf_1") = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.MINIFLUX,
        displayLabel = "alice",
        serverHost = "miniflux.example",
        credentials = AuthCredentials.MinifluxAuth("https://miniflux.example", "alice", "tok"),
    )

    private fun createRssHarness(
        feedBackend: FakeFeedBackend = FakeFeedBackend(capabilities = rssFeedCaps),
        initialDocs: List<ReaderDocumentEntity> = emptyList(),
        folders: List<FeedFolderEntity> = emptyList(),
        subs: List<FeedSubscriptionEntity> = emptyList(),
        memberships: List<FeedFolderMembershipEntity> = emptyList(),
        preferences: InMemoryAppPreferences = InMemoryAppPreferences(),
        networkOnline: Boolean = true,
    ): Harness {
        val acc = minifluxAccount()
        val store = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(acc),
                tabBindings = mapOf(TabSlot.FEED to acc.id),
            ),
        )
        val descriptor = testMinifluxDescriptor(capabilities = rssFeedCaps)
        val registry = FakeBackendRegistry(
            providers = listOf(
                FakeBackendProvider(
                    descriptor = descriptor,
                    feed = feedBackend,
                ),
            ),
        )
        return createHarness(
            accountStore = store,
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = initialDocs,
            feedDirectoryDaoOverride = InMemoryFeedDirectoryDao(
                initialFolders = folders,
                initialSubscriptions = subs,
                initialMemberships = memberships,
            ),
            preferences = preferences,
            networkOnline = networkOnline,
        )
    }

    private fun feedDoc(
        id: String,
        feedId: String,
        isSeen: Boolean = false,
        publishedAtMs: Long = 1_000L,
    ) = ReaderDocumentEntity(
        id = id,
        tabSlot = TabSlot.FEED.name,
        providerId = ProviderType.MINIFLUX.id,
        accountId = "mf_1",
        remoteId = id,
        kind = DocumentKinds.ARTICLE,
        location = DocumentLocations.FEED,
        title = "Article $id",
        sourceName = "Feed $feedId",
        isSeen = isSeen,
        feedPublishedAtMs = publishedAtMs,
        feedId = feedId,
    )

    @Test
    fun lastUsedViewPersistsAcrossRestarts_andFallsBackOnlyAfterDirectoryLoadsIfDeleted() = runTest(testDispatcher) {
        val folders = listOf(FeedFolderEntity("mf_1", "cat_1", "Tech"))
        val subs = listOf(
            FeedSubscriptionEntity("mf_1", "f1", title = "Blog One"),
            FeedSubscriptionEntity("mf_1", "f2", title = "Blog Two"),
        )
        val memberships = listOf(FeedFolderMembershipEntity("mf_1", "cat_1", "f1"))
        val docs = listOf(
            feedDoc("a1", "f1", isSeen = false, publishedAtMs = 1_000L),
            feedDoc("a2", "f1", isSeen = true, publishedAtMs = 2_000L),
            feedDoc("a3", "f2", isSeen = false, publishedAtMs = 3_000L),
        )
        val prefs = InMemoryAppPreferences()

        // 1. Open Folder(cat_1) -> defaults to Unread, switch to Read -> both persisted
        val h1 = createRssHarness(initialDocs = docs, folders = folders, subs = subs, memberships = memberships, preferences = prefs)
        advanceUntilIdle()
        assertEquals(FeedDestination.Directory, h1.viewModel.uiState.value.feedDestination)

        h1.viewModel.feedDirectoryActions.openFeedDestination(FeedDestination.Folder("cat_1"))
        runCurrent()
        assertEquals(FeedDestination.Folder("cat_1"), h1.viewModel.uiState.value.feedDestination)
        assertEquals(FeedFilter.UNSEEN, h1.viewModel.uiState.value.feedFilter)
        assertEquals(listOf("a1"), h1.viewModel.uiState.value.feedUnseenArticles.map { it.id })

        h1.viewModel.selectFeedFilter(FeedFilter.SEEN)
        runCurrent()
        assertEquals(FeedDestination.Folder("cat_1"), prefs.feedDestinationFlow.value)
        assertTrue(prefs.feedShowReadFlow.value)

        // 2. Recreate ViewModel with same prefs & DB: restores Folder(cat_1) + SEEN
        val h2 = createRssHarness(initialDocs = docs, folders = folders, subs = subs, memberships = memberships, preferences = prefs)
        // Before DB flows emit (cold-start race check), destination must NOT have been wiped to Directory
        assertEquals(FeedDestination.Folder("cat_1"), h2.viewModel.uiState.value.feedDestination)
        assertFalse(h2.viewModel.uiState.value.feedDirectoryLoaded)
        advanceUntilIdle()
        assertTrue(h2.viewModel.uiState.value.feedDirectoryLoaded)
        assertEquals(FeedDestination.Folder("cat_1"), h2.viewModel.uiState.value.feedDestination)
        assertEquals(FeedFilter.SEEN, h2.viewModel.uiState.value.feedFilter)
        assertEquals(listOf("a2"), h2.viewModel.uiState.value.feedSeenArticles.map { it.id })

        // 3. Recreate ViewModel when cat_1 was deleted remotely: falls back to Directory after load
        val h3 = createRssHarness(initialDocs = docs, folders = emptyList(), subs = subs, memberships = emptyList(), preferences = prefs)
        assertEquals(FeedDestination.Folder("cat_1"), h3.viewModel.uiState.value.feedDestination)
        advanceUntilIdle()
        assertEquals(FeedDestination.Directory, h3.viewModel.uiState.value.feedDestination)
        assertEquals(FeedDestination.Directory, prefs.feedDestinationFlow.value)
    }

    @Test
    fun sortOrderFlipsUnreadAndReadOppositely_andAutoMarkReadToggleGatesFlipScrollAndSwipeEnd() = runTest(testDispatcher) {
        val docs = (1..6).map { i ->
            feedDoc("u$i", "f1", isSeen = false, publishedAtMs = i * 1_000L)
        } + listOf(
            feedDoc("r1", "f1", isSeen = true, publishedAtMs = 100L),
            feedDoc("r2", "f1", isSeen = true, publishedAtMs = 200L),
        )
        val subs = listOf(FeedSubscriptionEntity("mf_1", "f1", title = "Blog One"))
        val prefs = InMemoryAppPreferences()
        val harness = createRssHarness(initialDocs = docs, subs = subs, preferences = prefs)
        advanceUntilIdle()

        harness.viewModel.feedDirectoryActions.openFeedDestination(FeedDestination.All)
        runCurrent()
        // Default OLDEST_FIRST: unread oldest first, read newest first
        assertEquals(listOf("u1", "u2", "u3", "u4", "u5", "u6"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertEquals(listOf("r2", "r1"), harness.viewModel.uiState.value.feedSeenArticles.map { it.id })

        // Switch to NEWEST_FIRST: unread newest first, read oldest first
        harness.viewModel.feedDirectoryActions.selectFeedSortOrder(FeedSortOrder.NEWEST_FIRST)
        runCurrent()
        assertEquals(listOf("u6", "u5", "u4", "u3", "u2", "u1"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertEquals(listOf("r1", "r2"), harness.viewModel.uiState.value.feedSeenArticles.map { it.id })
        assertEquals(FeedSortOrder.NEWEST_FIRST, prefs.feedSortOrderFlow.value)

        // Disable auto-mark-read: page flip, scroll auto-mark, and swipe-past-end must NOT mark articles read
        harness.viewModel.feedDirectoryActions.setFeedAutoMarkRead(false)
        runCurrent()
        assertFalse(prefs.feedAutoMarkReadFlow.value)

        harness.viewModel.setFeedUnseenPage(1)
        runCurrent()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())

        harness.viewModel.advancePastFinalFeedUnseenPage()
        runCurrent()
        assertEquals(6, harness.viewModel.uiState.value.feedUnseenArticles.size)

        harness.viewModel.appearanceActions.setNonEInkMode(true)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("u6", "u5"))
        runCurrent()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())

        // Explicit Mark All Read still works even when autoMarkRead is OFF
        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
    }

    @Test
    fun scopedDirectoryMarkRead_marksOnlyTargetScopeAndPreservesOtherFeeds() = runTest(testDispatcher) {
        val folders = listOf(FeedFolderEntity("mf_1", "cat_1", "Tech"))
        val subs = listOf(
            FeedSubscriptionEntity("mf_1", "f1", title = "Blog One"),
            FeedSubscriptionEntity("mf_1", "f2", title = "Blog Two"),
        )
        val memberships = listOf(FeedFolderMembershipEntity("mf_1", "cat_1", "f1"))
        val docs = listOf(
            feedDoc("d1", "f1", isSeen = false),
            feedDoc("d2", "f2", isSeen = false),
        )
        val harness = createRssHarness(initialDocs = docs, folders = folders, subs = subs, memberships = memberships)
        advanceUntilIdle()

        harness.viewModel.feedDirectoryActions.requestMarkDirectoryScopeRead(
            FeedMarkReadConfirmTarget.Folder(
                folderId = "cat_1",
                title = "Tech",
                unreadCount = 1,
            ),
        )
        assertNotNull(harness.viewModel.uiState.value.feedMarkReadConfirm)

        harness.viewModel.feedDirectoryActions.confirmMarkDirectoryScopeRead()
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.feedMarkReadConfirm)
        assertTrue(harness.documentDao.getById("d1")!!.isSeen)
        assertFalse(harness.documentDao.getById("d2")!!.isSeen)
        val allRow = harness.viewModel.uiState.value.feedDirectoryRows.first() as FeedDirectoryRow.AllRow
        assertEquals(1, allRow.unreadCount)
    }

    @Test
    fun onlineOnlyFeedManagement_handlesDiscoverySubscribeUnsubscribeCleanupAndOfflineGuard() = runTest(testDispatcher) {
        val subs = listOf(FeedSubscriptionEntity("mf_1", "f1", title = "Blog One", feedUrl = "https://one.example/rss"))
        val docs = listOf(feedDoc("d1", "f1", isSeen = false))
        val feedBackend = FakeFeedBackend(capabilities = rssFeedCaps)
        feedBackend.subscribeFeedHandler = { url, _, _ ->
            if (url == "https://site.example") {
                SubscribeFeedResult.MultipleChoices(
                    listOf(
                        DiscoveredFeed("https://site.example/rss.xml", "Site RSS"),
                        DiscoveredFeed("https://site.example/atom.xml", "Site Atom"),
                    ),
                )
            } else {
                SubscribeFeedResult.Subscribed(
                    feed = NormalizedFeed("f_new", title = "Site RSS", feedUrl = url),
                    directorySnapshot = FeedDirectorySnapshot(
                        feeds = listOf(
                            NormalizedFeed("f1", title = "Blog One", feedUrl = "https://one.example/rss"),
                            NormalizedFeed("f_new", title = "Site RSS", feedUrl = url),
                        ),
                    ),
                )
            }
        }
        feedBackend.unsubscribeFeedHandler = { _, _ ->
            FeedDirectorySnapshot(
                feeds = listOf(NormalizedFeed("f_new", title = "Site RSS", feedUrl = "https://site.example/rss.xml")),
            )
        }

        val harness = createRssHarness(feedBackend = feedBackend, initialDocs = docs, subs = subs)
        advanceUntilIdle()

        // 1. Offline guard blocks opening management sheet with toast
        harness.networkMonitor.setState(isConnected = false, isUnmeteredWifi = false)
        runCurrent()
        harness.viewModel.feedDirectoryActions.openAddFeedOrFolderEntry()
        assertNull(harness.viewModel.uiState.value.feedManageSheet)
        assertTrue(harness.viewModel.uiState.value.homeToastMessage.orEmpty().contains("internet", ignoreCase = true))

        // 2. Online discovery -> MultipleChoices -> pick candidate -> Subscribed
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = true)
        runCurrent()
        harness.viewModel.feedDirectoryActions.openAddFeedSheet()
        harness.viewModel.feedDirectoryActions.updateManageSheet { sheet ->
            (sheet as FeedManageSheetState.AddFeed).copy(urlDraft = "https://site.example")
        }
        harness.viewModel.feedDirectoryActions.submitAddFeed()
        advanceUntilIdle()
        val afterDiscover = harness.viewModel.uiState.value.feedManageSheet as FeedManageSheetState.AddFeed
        assertEquals(2, afterDiscover.discoveredChoices.size)

        harness.viewModel.feedDirectoryActions.submitAddFeed(overrideUrl = "https://site.example/rss.xml")
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.feedManageSheet)
        assertTrue(harness.feedDirectoryDao.getSubscriptions("mf_1").any { it.feedId == "f_new" })

        // 3. Unsubscribe deletes local docs for f1 and updates directory
        harness.viewModel.feedDirectoryActions.openEditFeedSheet(subs.single())
        harness.viewModel.feedDirectoryActions.submitUnsubscribeFeed()
        advanceUntilIdle()
        assertNull(harness.documentDao.getById("d1"))
        assertFalse(harness.feedDirectoryDao.getSubscriptions("mf_1").any { it.feedId == "f1" })
    }

    @Test
    fun readwiseFeedBackend_staysFlatWithoutDirectory_andSupportsSortAndAutoMarkRead() = runTest(testDispatcher) {
        val docs = listOf(
            ReaderDocumentEntity(
                id = "rw_1",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Older",
                isSeen = false,
                feedPublishedAtMs = 1_000L,
            ),
            ReaderDocumentEntity(
                id = "rw_2",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Newer",
                isSeen = false,
                feedPublishedAtMs = 2_000L,
            ),
        )
        val harness = createHarness(initialDocs = docs)
        advanceUntilIdle()

        assertFalse(harness.viewModel.uiState.value.feedCapabilities.supportsFeedDirectory)
        assertTrue(harness.viewModel.uiState.value.feedDirectoryRows.isEmpty())
        assertEquals(listOf("rw_1", "rw_2"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })

        harness.viewModel.feedDirectoryActions.selectFeedSortOrder(FeedSortOrder.NEWEST_FIRST)
        runCurrent()
        assertEquals(listOf("rw_2", "rw_1"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
    }

    @Test
    fun optimisticMarkAllRead_keepsDirectoryCountZeroOnImmediateBack_andDisconnectClearsDirectoryAndNavState() = runTest(testDispatcher) {
        val folders = listOf(FeedFolderEntity("mf_1", "cat_1", "Tech"))
        val subs = listOf(FeedSubscriptionEntity("mf_1", "f1", title = "Blog One"))
        val memberships = listOf(FeedFolderMembershipEntity("mf_1", "cat_1", "f1"))
        val docs = listOf(feedDoc("d1", "f1", isSeen = false))
        val prefs = InMemoryAppPreferences()
        val harness = createRssHarness(
            initialDocs = docs,
            folders = folders,
            subs = subs,
            memberships = memberships,
            preferences = prefs,
        )
        advanceUntilIdle()

        // Open Feed(f1), mark all read optimistically, then immediately navigate back to Directory before Room commits
        harness.viewModel.feedDirectoryActions.openFeedDestination(FeedDestination.Feed("f1"))
        runCurrent()
        harness.viewModel.markAllFeedUnseenSeen()
        // Immediately navigate back BEFORE advancing IO/DB coroutines
        harness.viewModel.feedDirectoryActions.navigateBackToFeedDirectory()
        val allRowBeforeCommit = harness.viewModel.uiState.value.feedDirectoryRows.first() as FeedDirectoryRow.AllRow
        assertEquals(0, allRowBeforeCommit.unreadCount)
        advanceUntilIdle()

        // Deleting sole Miniflux folder containing feeds is blocked with an error message
        harness.viewModel.feedDirectoryActions.openEditFolderSheet(folders.single(), feedCount = 1)
        harness.viewModel.feedDirectoryActions.submitDeleteFolder()
        val sheetAfterBlockedDelete = harness.viewModel.uiState.value.feedManageSheet as FeedManageSheetState.EditFolder
        assertNotNull(sheetAfterBlockedDelete.errorMessage)

        // Disconnect Feed tab clears directory tables and persisted nav state
        prefs.setFeedDestination(FeedDestination.Feed("f1"))
        prefs.setFeedShowRead(true)
        prefs.setFeedExpandedFolderIds(setOf("cat_1"))
        harness.viewModel.accountActions.disconnectTab(TabSlot.FEED)
        advanceUntilIdle()
        assertTrue(harness.feedDirectoryDao.getFolders("mf_1").isEmpty())
        assertTrue(harness.feedDirectoryDao.getSubscriptions("mf_1").isEmpty())
        assertTrue(harness.feedDirectoryDao.getMemberships("mf_1").isEmpty())
        assertEquals(FeedDestination.Directory, prefs.feedDestinationFlow.value)
        assertFalse(prefs.feedShowReadFlow.value)
        assertTrue(prefs.feedExpandedFolderIdsFlow.value.isEmpty())
    }

    @Test
    fun submitAddFeed_rejectsNonHttpAndMalformedUrlsWithoutCallingBackend() = runTest(testDispatcher) {
        var backendCalls = 0
        val receivedUrls = mutableListOf<String>()
        val feedBackend = FakeFeedBackend(capabilities = rssFeedCaps).apply {
            subscribeFeedHandler = { url, _, _ ->
                backendCalls++
                receivedUrls += url
                SubscribeFeedResult.Subscribed(
                    feed = NormalizedFeed("f_new", title = "Example", feedUrl = url),
                    directorySnapshot = FeedDirectorySnapshot(
                        feeds = listOf(NormalizedFeed("f_new", title = "Example", feedUrl = url)),
                    ),
                )
            }
        }
        val harness = createRssHarness(feedBackend = feedBackend)
        advanceUntilIdle()

        harness.viewModel.feedDirectoryActions.openAddFeedSheet()
        for (badInput in listOf("ftp://example.com/rss", "https:///path", "https:////example.com", "///example.com/rss")) {
            harness.viewModel.feedDirectoryActions.updateManageSheet { sheet ->
                (sheet as FeedManageSheetState.AddFeed).copy(urlDraft = badInput, errorMessage = null)
            }
            harness.viewModel.feedDirectoryActions.submitAddFeed()
            advanceUntilIdle()
            val sheet = harness.viewModel.uiState.value.feedManageSheet as FeedManageSheetState.AddFeed
            assertFalse("Sheet must not be submitting for $badInput", sheet.isSubmitting)
            assertEquals("Enter a valid http(s) feed URL.", sheet.errorMessage)
        }
        assertEquals(0, backendCalls)

        // Protocol-relative //example.com/rss normalizes cleanly to https://example.com/rss
        harness.viewModel.feedDirectoryActions.updateManageSheet { sheet ->
            (sheet as FeedManageSheetState.AddFeed).copy(urlDraft = "//example.com/rss", errorMessage = null)
        }
        harness.viewModel.feedDirectoryActions.submitAddFeed()
        advanceUntilIdle()
        assertEquals(listOf("https://example.com/rss"), receivedUrls)
    }

    @Test
    fun feedManagement_mapsBackendNetworkExceptionToOfflineUiMessage() = runTest(testDispatcher) {
        val folders = listOf(
            FeedFolderEntity("mf_1", "cat_1", "Tech"),
            FeedFolderEntity("mf_1", "cat_2", "News"),
        )
        val feedBackend = FakeFeedBackend(capabilities = rssFeedCaps).apply {
            subscribeFeedHandler = { _, _, _ ->
                throw BackendException.Network("Simulated socket timeout")
            }
            deleteFolderHandler = { _, _ ->
                throw BackendException.Network("Simulated DNS failure")
            }
        }
        val harness = createRssHarness(feedBackend = feedBackend, folders = folders)
        advanceUntilIdle()

        // 1. subscribeFeed BackendException.Network -> offline UI message
        harness.viewModel.feedDirectoryActions.openAddFeedSheet()
        harness.viewModel.feedDirectoryActions.updateManageSheet { sheet ->
            (sheet as FeedManageSheetState.AddFeed).copy(urlDraft = "https://site.example/rss")
        }
        harness.viewModel.feedDirectoryActions.submitAddFeed()
        advanceUntilIdle()
        val addSheet = harness.viewModel.uiState.value.feedManageSheet as FeedManageSheetState.AddFeed
        assertFalse(addSheet.isSubmitting)
        assertTrue(
            "Expected offline message, got: ${addSheet.errorMessage}",
            addSheet.errorMessage.orEmpty().contains("Offline", ignoreCase = true),
        )
        assertFalse(addSheet.errorMessage.orEmpty().contains("Simulated socket timeout"))

        // 2. deleteFolder BackendException.Network -> offline UI message
        harness.viewModel.feedDirectoryActions.dismissManageSheet()
        harness.viewModel.feedDirectoryActions.openEditFolderSheet(folders[0], feedCount = 0)
        harness.viewModel.feedDirectoryActions.submitDeleteFolder()
        advanceUntilIdle()
        val editFolderSheet = harness.viewModel.uiState.value.feedManageSheet as FeedManageSheetState.EditFolder
        assertFalse(editFolderSheet.isSubmitting)
        assertTrue(
            "Expected offline message, got: ${editFolderSheet.errorMessage}",
            editFolderSheet.errorMessage.orEmpty().contains("Offline", ignoreCase = true),
        )
        assertFalse(editFolderSheet.errorMessage.orEmpty().contains("Simulated DNS failure"))
    }

    @Test
    fun confirmMarkDirectoryScopeRead_optimisticallyUpdatesBadgesIncludesPendingUnseenAndUnionsConsecutiveScopes() = runTest(testDispatcher) {
        val folders = listOf(
            FeedFolderEntity("mf_1", "cat_1", "Tech"),
            FeedFolderEntity("mf_1", "cat_2", "Design"),
        )
        val subs = listOf(
            FeedSubscriptionEntity("mf_1", "f1", title = "Blog One"),
            FeedSubscriptionEntity("mf_1", "f2", title = "Blog Two"),
            FeedSubscriptionEntity("mf_1", "f3", title = "Blog Three"),
        )
        val memberships = listOf(
            FeedFolderMembershipEntity("mf_1", "cat_1", "f1"),
            FeedFolderMembershipEntity("mf_1", "cat_2", "f2"),
        )
        val docs = listOf(
            feedDoc("d1", "f1", isSeen = false, publishedAtMs = 1_000L),
            feedDoc("d2", "f2", isSeen = false, publishedAtMs = 2_000L),
            feedDoc("d3", "f3", isSeen = true, publishedAtMs = 3_000L),
        )
        val harness = createRssHarness(
            initialDocs = docs,
            folders = folders,
            subs = subs,
            memberships = memberships,
        )
        advanceUntilIdle()

        // Open Feed(f3), mark d3 unseen optimistically (enters pendingUnseenIds), and return to Directory before IO runs
        harness.viewModel.feedDirectoryActions.openFeedDestination(FeedDestination.Feed("f3"))
        runCurrent()
        harness.viewModel.toggleFeedArticleSeen(docs[2])
        harness.viewModel.feedDirectoryActions.navigateBackToFeedDirectory()
        assertTrue(harness.documentDao.getById("d3")!!.isSeen) // DB write not yet run
        val initialAll = harness.viewModel.uiState.value.feedDirectoryRows.first() as FeedDirectoryRow.AllRow
        assertEquals(3, initialAll.unreadCount) // d1 + d2 + pending-unseen d3

        // 1. Confirm mark-read on folder cat_1 BEFORE advancing IO coroutines
        harness.viewModel.feedDirectoryActions.requestMarkDirectoryScopeRead(
            FeedMarkReadConfirmTarget.Folder(folderId = "cat_1", title = "Tech", unreadCount = 1),
        )
        harness.viewModel.feedDirectoryActions.confirmMarkDirectoryScopeRead()
        val rowsAfterFirst = harness.viewModel.uiState.value.feedDirectoryRows
        val folder1AfterFirst = rowsAfterFirst.filterIsInstance<FeedDirectoryRow.FolderRow>().first { it.folder.folderId == "cat_1" }
        val allAfterFirst = rowsAfterFirst.first() as FeedDirectoryRow.AllRow
        assertEquals(0, folder1AfterFirst.unreadCount)
        assertEquals(2, allAfterFirst.unreadCount) // d2 + pending-unseen d3 remain

        // 2. Immediately confirm mark-read on folder cat_2 BEFORE advancing IO -> union preserves cat_1 suppression
        harness.viewModel.feedDirectoryActions.requestMarkDirectoryScopeRead(
            FeedMarkReadConfirmTarget.Folder(folderId = "cat_2", title = "Design", unreadCount = 1),
        )
        harness.viewModel.feedDirectoryActions.confirmMarkDirectoryScopeRead()
        val rowsAfterSecond = harness.viewModel.uiState.value.feedDirectoryRows
        val folder1AfterSecond = rowsAfterSecond.filterIsInstance<FeedDirectoryRow.FolderRow>().first { it.folder.folderId == "cat_1" }
        val folder2AfterSecond = rowsAfterSecond.filterIsInstance<FeedDirectoryRow.FolderRow>().first { it.folder.folderId == "cat_2" }
        val allAfterSecond = rowsAfterSecond.first() as FeedDirectoryRow.AllRow
        assertEquals(0, folder1AfterSecond.unreadCount)
        assertEquals(0, folder2AfterSecond.unreadCount)
        assertEquals(1, allAfterSecond.unreadCount) // only pending-unseen d3 remains

        // 3. Immediately confirm mark-read on feed f3 (whose only unread item d3 is in pendingUnseenIds)
        harness.viewModel.feedDirectoryActions.requestMarkDirectoryScopeRead(
            FeedMarkReadConfirmTarget.Feed(feedId = "f3", title = "Blog Three", unreadCount = 1),
        )
        harness.viewModel.feedDirectoryActions.confirmMarkDirectoryScopeRead()
        val rowsAfterThird = harness.viewModel.uiState.value.feedDirectoryRows
        val feed3AfterThird = rowsAfterThird.filterIsInstance<FeedDirectoryRow.FeedRow>().first { it.feed.feedId == "f3" }
        val allAfterThird = rowsAfterThird.first() as FeedDirectoryRow.AllRow
        assertEquals(0, feed3AfterThird.unreadCount)
        assertEquals(0, allAfterThird.unreadCount)

        // Advance IO: all three docs committed seen and badges remain 0
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("d1")!!.isSeen)
        assertTrue(harness.documentDao.getById("d2")!!.isSeen)
        assertTrue(harness.documentDao.getById("d3")!!.isSeen)
        val finalAll = harness.viewModel.uiState.value.feedDirectoryRows.first() as FeedDirectoryRow.AllRow
        assertEquals(0, finalAll.unreadCount)
    }
}
