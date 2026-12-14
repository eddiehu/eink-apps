package com.epod.reader.data

import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.backends.model.buildSaveUrlOutboxDocId
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TEST_READWISE_LATER_CAPS
import com.epod.reader.testutil.testGReaderAccount
import com.epod.reader.testutil.testNormalizedDocument
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.backends.readwise.maskReadwiseToken
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SaveToLaterFlowTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(
        harness: TestSyncHarness,
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        defaultDispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): ReaderViewModel = ReaderViewModel(
        accountStore = harness.accountStore,
        backendRegistry = harness.backendRegistry,
        outboxDao = harness.outboxDao,
        preferences = harness.preferences,
        documentDao = harness.documentDao,
        syncCoordinator = harness.syncCoordinator,
        downloadManager = harness.downloadManager,
        artworkRepository = harness.artworkRepository,
        sessionTracker = harness.sessionTracker,
        pageLayoutEngine = PageLayoutEngine(DeterministicTestMeasurer()),
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        nowMs = harness.nowMs,
    )

    @Test
    fun unconfiguredLaterTab_showsToastAndDoesNotMutateActiveDocSessionSeenOrOutbox() = runTest(testDispatcher) {
        val dispatcher = testDispatcher
        val tempDir = Files.createTempDirectory("save_later_unconfigured").toFile()
        try {
            val greaderAcc = testGReaderAccount("greader_feed")
            val accountStore = InMemoryAccountStore.singleAccount(greaderAcc, TabSlot.FEED)
            val feedDocId = buildLocalDocId(greaderAcc, "post_1")
            val htmlFile = tempDir.resolve("post_1.html").apply {
                writeText("<p>Hello <a href=\"https://example.org/linked\">Link</a></p>")
            }
            val feedEntity = ReaderDocumentEntity(
                id = feedDocId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                remoteId = "post_1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Story",
                sourceUrl = "https://blog.example.com/post-1",
                isDownloaded = true,
                localContentPath = htmlFile.absolutePath,
                isSeen = false,
            )
            val docDao = InMemoryReaderDocumentDao(listOf(feedEntity))
            val feedBackend = FakeFeedBackend()
            val laterBackend = FakeLaterBackend()
            val booksBackend = FakeBooksBackend()
            val greaderProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.GREADER,
                    displayName = ProviderType.GREADER.displayName,
                    supportedTabs = ProviderType.GREADER.supportedTabs,
                    authSpec = AuthSpec.GReaderLogin(helperText = "GReader test login"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                ),
                feed = feedBackend,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = dispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                booksBackend = booksBackend,
                backendRegistry = FakeBackendRegistry(listOf(greaderProvider)),
            )

            // SyncCoordinator rejects external URL when Later is unbound
            assertFalse(harness.syncCoordinator.saveExternalUrlToLater("https://example.org/linked"))
            assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

            val vm = createViewModel(harness, dispatcher, dispatcher)
            vm.openDocument(feedEntity)
            advanceUntilIdle()

            // Unconfigured Later toast via Save Active Feed Article
            vm.toggleReaderOverlay()
            vm.saveActiveFeedArticleToLater()
            var state = vm.uiState.value
            assertEquals(ReaderViewModel.UNCONFIGURED_LATER_TOAST, state.readerToastMessage)
            assertFalse(state.showOverlay)
            assertEquals(DocumentLocations.FEED, state.activeDoc?.location)
            assertEquals(TabSlot.FEED.name, state.activeDoc?.tabSlot)
            assertFalse(state.activeDoc?.isSavedToLater == true)
            assertFalse(docDao.getById(feedDocId)!!.isSavedToLater)
            assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

            // Unconfigured Later toast via Link Action Sheet
            vm.dismissReaderToast()
            vm.openLinkActionSheet("https://example.org/linked")
            vm.saveLinkUrlToLater("https://example.org/linked")
            state = vm.uiState.value
            assertEquals(ReaderViewModel.UNCONFIGURED_LATER_TOAST, state.readerToastMessage)
            assertNull(state.selectedLinkUrl)
            assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

            // Unconfigured tab hardware volume keys must no-op immediately and return false
            vm.closeReaderToHome()
            vm.selectHomeTab(HomeTab.LATER)
            advanceUntilIdle()
            assertFalse(vm.onVolumeUpPressed())
            assertFalse(vm.onVolumeDownPressed())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun crossBackendFeedToLater_preservesFeedDocSavesExternalUrlStrictlyScopedToLaterAccount() = runTest(testDispatcher) {
        val dispatcher = testDispatcher
        val tempDir = Files.createTempDirectory("save_later_cross_backend").toFile()
        try {
            val greaderAcc = testGReaderAccount("greader_1")
            val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord(
                token = "rw_tok",
                id = AccountId("rw_later"),
                useBareLocalIds = false,
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(greaderAcc, readwiseAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to greaderAcc.id,
                        TabSlot.LATER to readwiseAcc.id,
                        TabSlot.BOOKS to null,
                    ),
                ),
            )
            val feedDocId = buildLocalDocId(greaderAcc, "rss_1")
            val feedEntity = ReaderDocumentEntity(
                id = feedDocId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                remoteId = "rss_1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Cross Backend Feed Story",
                sourceUrl = "https://news.example.com/story-1",
                isDownloaded = true,
                isFullTextFetched = false,
                isSeen = false,
            )
            // Orphan/other account row matching same URL in LATER must be ignored by strict accountId scoping!
            val foreignLaterRow = ReaderDocumentEntity(
                id = "foreign_later_row",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                accountId = "other_account",
                remoteId = "x1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Old Account Match",
                sourceUrl = "https://news.example.com/story-1",
            )
            val docDao = InMemoryReaderDocumentDao(listOf(feedEntity, foreignLaterRow))
            val outboxDao = InMemoryOutboxDao()
            val feedBackend = FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                ),
                fullArticleById = mutableMapOf(
                    "rss_1" to ExtractedArticleContent(
                        htmlContent = "<p>Full extracted article body with more depth.</p>",
                        wordCount = 8,
                    ),
                ),
            )
            val savedRemoteDoc = testNormalizedDocument(
                remoteId = "rw_saved_1",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.LATER,
                title = "Cross Backend Feed Story",
                sourceUrl = "https://news.example.com/story-1",
                htmlContent = "<p>Saved copy in Readwise</p>",
            )
            val laterBackend = FakeLaterBackend(
                laterDocs = listOf(savedRemoteDoc),
                docById = mutableMapOf("rw_saved_1" to savedRemoteDoc),
                saveUrlHandler = { url ->
                    SavedRemoteDoc(
                        remoteId = "rw_saved_1",
                        canonicalUrl = url,
                    )
                },
            )
            val booksBackend = FakeBooksBackend()
            val readwiseDesc = FakeBackendRegistry.readwiseOnly(feedBackend, laterBackend, booksBackend)
                .providerFor(ProviderType.READWISE).descriptor
            val greaderProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.GREADER,
                    displayName = ProviderType.GREADER.displayName,
                    supportedTabs = ProviderType.GREADER.supportedTabs,
                    authSpec = AuthSpec.GReaderLogin(helperText = "GReader test login"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                ),
                feed = feedBackend,
            )
            val readwiseProvider = FakeBackendProvider(
                descriptor = readwiseDesc,
                feed = feedBackend,
                later = laterBackend,
                books = booksBackend,
            )

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = dispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                booksBackend = booksBackend,
                backendRegistry = FakeBackendRegistry(listOf(greaderProvider, readwiseProvider)),
            )
            val htmlFile = harness.downloadManager.articleHtmlFile(feedDocId).apply {
                parentFile?.mkdirs()
                writeText("<p>Summary snippet</p>")
            }
            docDao.upsert(feedEntity.copy(localContentPath = htmlFile.absolutePath))

            val vm = createViewModel(harness, dispatcher, dispatcher)
            vm.openDocument(docDao.getById(feedDocId)!!)
            advanceUntilIdle()

            // Cross-backend Save Active Feed Article keeps activeDoc on FEED and saves URL to Readwise LATER
            vm.toggleReaderOverlay()
            vm.saveActiveFeedArticleToLater()
            advanceUntilIdle()

            val activeAfterSave = vm.uiState.value.activeDoc!!
            assertEquals(TabSlot.FEED.name, activeAfterSave.tabSlot)
            assertEquals(DocumentLocations.FEED, activeAfterSave.location)
            assertTrue(activeAfterSave.isSeen)
            assertTrue(activeAfterSave.isSavedToLater)
            assertTrue(docDao.getById(feedDocId)!!.isSavedToLater)
            assertEquals(listOf("rss_1" to true), feedBackend.bulkSetSeenCalls.map { it.first.single() to it.second })
            assertEquals(listOf("https://news.example.com/story-1"), laterBackend.savedUrls)
            assertTrue(laterBackend.movedToLaterCalls.isEmpty())

            // Closing Reader and reopening from DB preserves isSavedToLater == true
            vm.closeReaderToHome()
            advanceUntilIdle()
            vm.openDocument(docDao.getById(feedDocId)!!)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.activeDoc!!.isSavedToLater)

            val savedLocalId = buildLocalDocId(readwiseAcc, "rw_saved_1")
            val reconciledLater = docDao.getById(savedLocalId)!!
            assertEquals(TabSlot.LATER.name, reconciledLater.tabSlot)
            assertEquals(readwiseAcc.id.value, reconciledLater.accountId)

            // Offline check & transient failure check before successful full-article fetch
            val initialHtmlCopy = htmlFile.readText()
            harness.networkMonitor.setState(isConnected = false)
            vm.fetchFullArticleForActiveDoc()
            advanceTimeBy(100L)
            runCurrent()
            assertEquals("Offline — showing saved feed excerpt", vm.uiState.value.readerToastMessage)
            assertTrue(feedBackend.fetchFullArticleCalls.isEmpty())
            assertEquals(initialHtmlCopy, htmlFile.readText())
            assertFalse(docDao.getById(feedDocId)!!.isFullTextFetched)
            advanceUntilIdle()

            harness.networkMonitor.setState(isConnected = true)
            feedBackend.failFetchIds.add("rss_1")
            vm.fetchFullArticleForActiveDoc()
            advanceTimeBy(100L)
            runCurrent()
            assertEquals("Full article unavailable — keeping feed copy", vm.uiState.value.readerToastMessage)
            assertEquals(initialHtmlCopy, htmlFile.readText())
            assertFalse(docDao.getById(feedDocId)!!.isFullTextFetched)
            advanceUntilIdle()
            feedBackend.failFetchIds.remove("rss_1")

            // Manual Fetch Full Article replaces active Reader content & resets to start
            vm.goToReaderPage(0)
            vm.fetchFullArticleForActiveDoc()
            advanceTimeBy(100L)
            runCurrent()
            val afterFullText = docDao.getById(feedDocId)!!
            assertTrue(afterFullText.isFullTextFetched)
            assertEquals("Full article loaded", vm.uiState.value.readerToastMessage)
            assertEquals(0, vm.uiState.value.currentReaderPage)
            assertEquals(0f, vm.uiState.value.anchoredProgress, 0.0001f)
            advanceUntilIdle()
            assertNull(vm.uiState.value.readerToastMessage)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun feedbinFeedToFeedbinPagesLater_persistsInlinePageHtmlAndKeepsFeedArticleInFeed() = runTest(testDispatcher) {
        val dispatcher = testDispatcher
        val tempDir = Files.createTempDirectory("save_later_feedbin_pages").toFile()
        try {
            val feedbinAcc = com.epod.reader.backends.model.AccountRecord(
                id = AccountId("fb_shared"),
                provider = ProviderType.FEEDBIN,
                displayLabel = "fb@example.com",
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
                useBareLocalIds = false,
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(feedbinAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to feedbinAcc.id,
                        TabSlot.LATER to feedbinAcc.id,
                        TabSlot.BOOKS to null,
                    ),
                ),
            )
            val feedDocId = buildLocalDocId(feedbinAcc, "1001")
            val feedEntity = ReaderDocumentEntity(
                id = feedDocId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.FEEDBIN.id,
                accountId = feedbinAcc.id.value,
                remoteId = "1001",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feedbin RSS Entry",
                sourceUrl = "https://blog.example.com/feedbin-entry",
                isDownloaded = true,
                isFullTextFetched = false,
                isSeen = false,
            )
            val docDao = InMemoryReaderDocumentDao(listOf(feedEntity))
            val feedBackend = FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    canMoveFromFeedInPlace = false,
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                ),
            )
            val pageDoc = testNormalizedDocument(
                remoteId = "9001",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.LATER,
                title = "Saved Feedbin Page",
                sourceUrl = "https://blog.example.com/feedbin-entry",
                htmlContent = "<p>Inline Feedbin Page body from POST /v2/pages.json</p>",
                isFullTextContent = false,
            )
            var fetchArticleCalls = 0
            val laterBackend = object : FakeLaterBackend(
                capabilities = BackendCapabilities(
                    supportsRemoteProgressSync = false,
                    canMoveFromFeedInPlace = false,
                    supportsManualFullTextFetch = true,
                    supportsReadingSessions = false,
                    supportsLoadMoreHistory = true,
                    supportsArchive = true,
                    supportsFavorites = true,
                    supportsFavicons = false,
                    supportsSaveUrl = true,
                ),
                saveUrlHandler = { url ->
                    SavedRemoteDoc(
                        remoteId = "9001",
                        canonicalUrl = url,
                        document = pageDoc,
                    )
                },
            ) {
                override suspend fun fetchArticleHtml(
                    account: com.epod.reader.backends.model.AccountRecord,
                    remoteId: String,
                ): com.epod.reader.backends.model.NormalizedDocument? {
                    fetchArticleCalls++
                    return super.fetchArticleHtml(account, remoteId)
                }
            }
            val feedbinProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.FEEDBIN,
                    displayName = "Feedbin",
                    supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                    authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
                    capabilitiesByTab = mapOf(
                        TabSlot.FEED to feedBackend.capabilities,
                        TabSlot.LATER to laterBackend.capabilities,
                    ),
                ),
                feed = feedBackend,
                later = laterBackend,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = dispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider)),
            )
            harness.downloadManager.articleHtmlFile(feedDocId).apply {
                parentFile?.mkdirs()
                writeText("<p>Feedbin RSS excerpt</p>")
            }

            val vm = createViewModel(harness, dispatcher, dispatcher)
            vm.openDocument(feedEntity)
            advanceUntilIdle()

            vm.toggleReaderOverlay()
            vm.saveActiveFeedArticleToLater()
            advanceUntilIdle()

            // Even with same Feedbin account bound to FEED & LATER, canMoveFromFeedInPlace=false keeps Feed article in FEED
            val activeAfter = vm.uiState.value.activeDoc!!
            assertEquals(TabSlot.FEED.name, activeAfter.tabSlot)
            assertEquals(DocumentLocations.FEED, activeAfter.location)
            assertTrue(activeAfter.isSeen)
            assertEquals(listOf("1001" to true), feedBackend.bulkSetSeenCalls.map { it.first.single() to it.second })
            assertEquals(listOf("https://blog.example.com/feedbin-entry"), laterBackend.savedUrls)
            assertTrue(laterBackend.movedToLaterCalls.isEmpty())

            // Inline SavedRemoteDoc.document persisted to LATER + disk HTML without extra fetchArticleHtml call
            val pageLocalId = buildLocalDocId(feedbinAcc, "9001")
            val savedLater = docDao.getById(pageLocalId)!!
            assertEquals(TabSlot.LATER.name, savedLater.tabSlot)
            assertEquals(DocumentLocations.LATER, savedLater.location)
            assertTrue(savedLater.isDownloaded)
            assertFalse(savedLater.isFullTextFetched)
            assertEquals(
                "<p>Inline Feedbin Page body from POST /v2/pages.json</p>",
                harness.downloadManager.articleHtmlFile(pageLocalId).readText(),
            )
            assertEquals(0, fetchArticleCalls)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun homeSaveFeedArticleToLater_coversInPlacePinPreservationCrossBackendSeenGuardAndValidation() = runTest(testDispatcher) {
        val dispatcher = testDispatcher
        val tempDir = Files.createTempDirectory("home_save_later").toFile()
        try {
            // 1. Same-account Readwise in-place move from Home preserves Continue Reading pin, removes from Feed, clamps page
            val rwPrefs = InMemoryAppPreferences()
            val rwAcc = InMemoryAccountStore.readwiseLegacyRecord("rw_tok")
            val feedItems = (1..5).map { idx ->
                ReaderDocumentEntity(
                    id = "rw_feed_$idx",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.READWISE.id,
                    accountId = rwAcc.id.value,
                    remoteId = "rw_feed_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "RW Feed $idx",
                    feedPublishedAtMs = idx * 1_000L,
                )
            }
            val existingContinueLater = ReaderDocumentEntity(
                id = "existing_later_pin",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                accountId = rwAcc.id.value,
                remoteId = "existing_later_pin",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Existing Pinned Later",
                addedAtMs = 1_000L,
            )
            val rwFeedBackend = FakeFeedBackend()
            val rwLaterBackend = FakeLaterBackend()
            val rwBooksBackend = FakeBooksBackend()
            val rwHarness = TestSyncHarness(
                tempDir = tempDir.resolve("rw").apply { mkdirs() },
                ioDispatcher = dispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(rwAcc),
                        tabBindings = mapOf(
                            TabSlot.FEED to rwAcc.id,
                            TabSlot.LATER to rwAcc.id,
                            TabSlot.BOOKS to rwAcc.id,
                        ),
                    ),
                ),
                documentDao = InMemoryReaderDocumentDao(feedItems + existingContinueLater),
                preferences = rwPrefs,
                feedBackend = rwFeedBackend,
                laterBackend = rwLaterBackend,
                booksBackend = rwBooksBackend,
            )
            rwPrefs.setLastReadLaterArticleId("existing_later_pin")
            val rwVm = createViewModel(rwHarness, dispatcher, dispatcher)
            advanceUntilIdle()

            rwVm.setFeedUnseenPage(1) // page 1 holds rw_feed_5
            runCurrent()
            assertEquals(1, rwVm.uiState.value.feedUnseenPage)

            rwVm.saveFeedArticleToLater(feedItems.last())
            runCurrent()
            assertEquals("Saved", rwVm.uiState.value.homeToastMessage)
            assertEquals(0, rwVm.uiState.value.feedUnseenPage)
            assertEquals("existing_later_pin", rwPrefs.lastReadLaterArticleIdFlow.value)
            assertEquals("existing_later_pin", rwVm.uiState.value.continueReadingLaterArticle?.id)
            assertFalse("rw_feed_5" in rwVm.uiState.value.feedUnseenArticles.map { it.id })
            advanceUntilIdle()
            assertEquals(DocumentLocations.LATER, rwHarness.documentDao.getById("rw_feed_5")!!.location)
            assertEquals("existing_later_pin", rwVm.uiState.value.continueReadingLaterArticle?.id)

            // 2. Cross-backend: GReader FEED -> Readwise LATER: unseen marks seen in-place, already-seen never leaks to sessionSeenIds
            val greaderAcc = testGReaderAccount("gr_home")
            val crossRwAcc = InMemoryAccountStore.readwiseLegacyRecord("cross_tok", AccountId("cross_rw"), useBareLocalIds = false)
            val grUnseen = ReaderDocumentEntity(
                id = buildLocalDocId(greaderAcc, "gr_u1"),
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                remoteId = "gr_u1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "GR Unseen",
                sourceUrl = "https://example.com/unseen",
                isSeen = false,
            )
            val grSeen = ReaderDocumentEntity(
                id = buildLocalDocId(greaderAcc, "gr_s1"),
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                remoteId = "gr_s1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "GR Seen",
                sourceUrl = "https://example.com/seen",
                isSeen = true,
            )
            val grInvalidUrl = ReaderDocumentEntity(
                id = buildLocalDocId(greaderAcc, "gr_bad"),
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                remoteId = "gr_bad",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "GR Bad URL",
                sourceUrl = "   ",
                isSeen = false,
            )
            val crossFeedBackend = FakeFeedBackend()
            val crossLaterBackend = FakeLaterBackend()
            val grProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.GREADER,
                    displayName = ProviderType.GREADER.displayName,
                    supportedTabs = ProviderType.GREADER.supportedTabs,
                    authSpec = AuthSpec.GReaderLogin(helperText = "GR"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to TEST_READWISE_FEED_CAPS),
                ),
                feed = crossFeedBackend,
            )
            val rwProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.READWISE,
                    displayName = ProviderType.READWISE.displayName,
                    supportedTabs = ProviderType.READWISE.supportedTabs,
                    authSpec = AuthSpec.TokenAuth(helperText = "RW"),
                    capabilitiesByTab = mapOf(
                        TabSlot.FEED to TEST_READWISE_FEED_CAPS,
                        TabSlot.LATER to TEST_READWISE_LATER_CAPS,
                    ),
                ),
                feed = crossFeedBackend,
                later = crossLaterBackend,
            )
            val crossHarness = TestSyncHarness(
                tempDir = tempDir.resolve("cross").apply { mkdirs() },
                ioDispatcher = dispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(greaderAcc, crossRwAcc),
                        tabBindings = mapOf(
                            TabSlot.FEED to greaderAcc.id,
                            TabSlot.LATER to crossRwAcc.id,
                        ),
                    ),
                ),
                documentDao = InMemoryReaderDocumentDao(listOf(grUnseen, grSeen, grInvalidUrl)),
                feedBackend = crossFeedBackend,
                laterBackend = crossLaterBackend,
                backendRegistry = FakeBackendRegistry(listOf(grProvider, rwProvider)),
            )
            val crossVm = createViewModel(crossHarness, dispatcher, dispatcher)
            advanceUntilIdle()

            crossVm.saveFeedArticleToLater(grUnseen)
            runCurrent()
            assertEquals("Saved", crossVm.uiState.value.homeToastMessage)
            assertTrue(grUnseen.id in crossVm.uiState.value.sessionSeenIds)
            assertTrue(crossVm.uiState.value.feedUnseenArticles.first { it.id == grUnseen.id }.isSavedToLater)
            advanceUntilIdle()
            assertTrue(crossHarness.documentDao.getById(grUnseen.id)!!.isSavedToLater)
            assertTrue("https://example.com/unseen" in crossLaterBackend.savedUrls)
            assertTrue(crossFeedBackend.bulkSetSeenCalls.any { it.second && "gr_u1" in it.first })

            // Opening the article saved from Home shows isSavedToLater == true in Reader
            crossVm.openDocument(crossHarness.documentDao.getById(grUnseen.id)!!)
            advanceUntilIdle()
            assertTrue(crossVm.uiState.value.activeDoc!!.isSavedToLater)
            crossVm.closeReaderToHome()
            advanceUntilIdle()

            crossFeedBackend.bulkSetSeenCalls.clear()
            crossVm.saveFeedArticleToLater(grSeen)
            advanceUntilIdle()
            assertTrue(crossHarness.documentDao.getById(grSeen.id)!!.isSavedToLater)
            assertFalse("Already-seen item must not enter sessionSeenIds", grSeen.id in crossVm.uiState.value.sessionSeenIds)
            assertTrue(crossFeedBackend.bulkSetSeenCalls.isEmpty())
            assertTrue("https://example.com/seen" in crossLaterBackend.savedUrls)

            // Invalid/blank URL shows toast and does not queue or mark isSavedToLater
            val savedBeforeBad = crossLaterBackend.savedUrls.size
            crossVm.saveFeedArticleToLater(grInvalidUrl)
            runCurrent()
            assertEquals("No article URL available to save.", crossVm.uiState.value.homeToastMessage)
            advanceUntilIdle()
            assertEquals(savedBeforeBad, crossLaterBackend.savedUrls.size)
            assertFalse(crossHarness.documentDao.getById(grInvalidUrl.id)!!.isSavedToLater)

            // 3. Unconfigured Later tab shows UNCONFIGURED_LATER_TOAST without mutation
            crossHarness.accountStore.unbindTab(TabSlot.LATER)
            advanceUntilIdle()
            val feedCountBeforeUnconfigured = crossFeedBackend.bulkSetSeenCalls.size
            crossVm.saveFeedArticleToLater(grInvalidUrl.copy(sourceUrl = "https://example.com/ok"))
            runCurrent()
            assertEquals(ReaderViewModel.UNCONFIGURED_LATER_TOAST, crossVm.uiState.value.homeToastMessage)
            advanceUntilIdle()
            assertEquals(feedCountBeforeUnconfigured, crossFeedBackend.bulkSetSeenCalls.size)
            assertFalse(crossHarness.documentDao.getById(grInvalidUrl.id)!!.isSavedToLater)

            // 4. supportsSaveUrl = false shows provider unsupported toast without mutation
            val noSaveUrlProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.READWISE,
                    displayName = ProviderType.READWISE.displayName,
                    supportedTabs = ProviderType.READWISE.supportedTabs,
                    authSpec = AuthSpec.TokenAuth(helperText = "RW"),
                    capabilitiesByTab = mapOf(
                        TabSlot.LATER to TEST_READWISE_LATER_CAPS.copy(supportsSaveUrl = false),
                    ),
                ),
                later = crossLaterBackend,
            )
            crossHarness.accountStore.bindTab(TabSlot.LATER, crossRwAcc.id)
            val noSaveHarness = TestSyncHarness(
                tempDir = tempDir.resolve("nosave").apply { mkdirs() },
                ioDispatcher = dispatcher,
                accountStore = crossHarness.accountStore,
                documentDao = InMemoryReaderDocumentDao(listOf(grUnseen.copy(isSeen = false))),
                feedBackend = crossFeedBackend,
                laterBackend = crossLaterBackend,
                backendRegistry = FakeBackendRegistry(listOf(grProvider, noSaveUrlProvider)),
            )
            val noSaveVm = createViewModel(noSaveHarness, dispatcher, dispatcher)
            advanceUntilIdle()
            noSaveVm.saveFeedArticleToLater(grUnseen)
            runCurrent()
            assertEquals("Readwise does not support saving URLs.", noSaveVm.uiState.value.homeToastMessage)
            advanceUntilIdle()
            assertFalse(noSaveHarness.documentDao.getById(grUnseen.id)!!.isSeen)
            assertFalse(noSaveHarness.documentDao.getById(grUnseen.id)!!.isSavedToLater)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun crossBackendSaveToLater_forwardsMetadataAlwaysAndGatesHtmlStrictlyOnFullTextAndValidFile() = runTest(testDispatcher) {
        val dispatcher = testDispatcher
        val tempDir = Files.createTempDirectory("save_later_metadata_gate").toFile()
        try {
            val feedbinAcc = AccountRecord(
                id = AccountId("fb_feed"),
                provider = ProviderType.FEEDBIN,
                displayLabel = "fb@example.com",
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
                useBareLocalIds = false,
            )
            val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord(
                token = "rw_tok",
                id = AccountId("rw_later"),
                useBareLocalIds = false,
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(feedbinAcc, readwiseAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to feedbinAcc.id,
                        TabSlot.LATER to readwiseAcc.id,
                    ),
                ),
            )
            val excerptDocId = buildLocalDocId(feedbinAcc, "fb_excerpt")
            val fullDocId = buildLocalDocId(feedbinAcc, "fb_full")
            val missingFileDocId = buildLocalDocId(feedbinAcc, "fb_missing")

            val feedBackend = FakeFeedBackend()
            val laterBackend = FakeLaterBackend()
            val fbProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.FEEDBIN,
                    displayName = "Feedbin",
                    supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                    authSpec = AuthSpec.BasicAuth(helperText = "FB"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to TEST_READWISE_FEED_CAPS.copy(canMoveFromFeedInPlace = false)),
                ),
                feed = feedBackend,
            )
            val rwProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.READWISE,
                    displayName = ProviderType.READWISE.displayName,
                    supportedTabs = ProviderType.READWISE.supportedTabs,
                    authSpec = AuthSpec.TokenAuth(helperText = "RW"),
                    capabilitiesByTab = mapOf(TabSlot.LATER to TEST_READWISE_LATER_CAPS),
                ),
                later = laterBackend,
            )
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = dispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                backendRegistry = FakeBackendRegistry(listOf(fbProvider, rwProvider)),
            )

            val excerptFile = harness.downloadManager.articleHtmlFile(excerptDocId).apply {
                parentFile?.mkdirs()
                writeText("<p>RSS Excerpt only</p>")
            }
            val fullFile = harness.downloadManager.articleHtmlFile(fullDocId).apply {
                parentFile?.mkdirs()
                writeText("<article><p>Full extracted body</p></article>")
            }
            val missingFile = harness.downloadManager.articleHtmlFile(missingFileDocId)

            val excerptEntity = ReaderDocumentEntity(
                id = excerptDocId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.FEEDBIN.id,
                accountId = feedbinAcc.id.value,
                remoteId = "fb_excerpt",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Excerpt Story",
                author = "Alice",
                coverUrl = "https://cdn.example.com/excerpt.png",
                feedPublishedAtMs = 1_700_000_000_000L,
                sourceUrl = "https://example.com/excerpt",
                isDownloaded = true,
                localContentPath = excerptFile.absolutePath,
                isFullTextFetched = false,
            )
            val fullEntity = ReaderDocumentEntity(
                id = fullDocId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.FEEDBIN.id,
                accountId = feedbinAcc.id.value,
                remoteId = "fb_full",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Full Story",
                author = "Bob",
                coverUrl = "https://cdn.example.com/full.png",
                feedPublishedAtMs = 0L,
                addedAtMs = 1_705_000_000_000L,
                sourceUrl = "https://example.com/full",
                isDownloaded = true,
                localContentPath = fullFile.absolutePath,
                isFullTextFetched = true,
            )
            val missingFileEntity = ReaderDocumentEntity(
                id = missingFileDocId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.FEEDBIN.id,
                accountId = feedbinAcc.id.value,
                remoteId = "fb_missing",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Missing Local File Story",
                author = "Carol",
                coverUrl = "https://cdn.example.com/missing.png",
                feedPublishedAtMs = 1_706_000_000_000L,
                sourceUrl = "https://example.com/missing",
                isDownloaded = true,
                localContentPath = missingFile.absolutePath,
                isFullTextFetched = true,
            )
            docDao.upsertAll(listOf(excerptEntity, fullEntity, missingFileEntity))

            val vm = createViewModel(harness, dispatcher, dispatcher)
            advanceUntilIdle()

            // 1. RSS excerpt (isFullTextFetched=false): forwards metadata, omits html & shouldCleanHtml=false
            vm.saveFeedArticleToLater(excerptEntity)
            advanceUntilIdle()
            val excerptCall = laterBackend.saveUrlCalls.last()
            assertEquals("https://example.com/excerpt", excerptCall.url)
            assertEquals(
                SaveUrlMetadata(
                    title = "Excerpt Story",
                    author = "Alice",
                    publishedAtMs = 1_700_000_000_000L,
                    imageUrl = "https://cdn.example.com/excerpt.png",
                    html = null,
                    shouldCleanHtml = false,
                ),
                excerptCall.metadata,
            )

            // 2. Full text fetched + valid local HTML via ReaderDocumentOpenHelper: forwards metadata + html + shouldCleanHtml=true
            vm.openDocument(fullEntity)
            advanceUntilIdle()
            vm.saveActiveFeedArticleToLater()
            advanceUntilIdle()
            val fullCall = laterBackend.saveUrlCalls.last()
            assertEquals("https://example.com/full", fullCall.url)
            assertEquals(
                SaveUrlMetadata(
                    title = "Full Story",
                    author = "Bob",
                    publishedAtMs = 1_705_000_000_000L,
                    imageUrl = "https://cdn.example.com/full.png",
                    html = "<article><p>Full extracted body</p></article>",
                    shouldCleanHtml = true,
                ),
                fullCall.metadata,
            )

            // 3. Inline link save while viewing full-text article: metadata MUST be null (no parent cross-contamination)
            vm.openLinkActionSheet("https://external.example.com/inline-link")
            vm.saveLinkUrlToLater("https://external.example.com/inline-link")
            advanceUntilIdle()
            val inlineCall = laterBackend.saveUrlCalls.last()
            assertEquals("https://external.example.com/inline-link", inlineCall.url)
            assertNull(inlineCall.metadata)
            vm.closeReaderToHome()
            advanceUntilIdle()

            // 4. Full text flag true but missing local file on disk: gracefully falls back to metadata-only
            vm.saveFeedArticleToLater(missingFileEntity)
            advanceUntilIdle()
            val missingCall = laterBackend.saveUrlCalls.last()
            assertEquals("https://example.com/missing", missingCall.url)
            assertEquals(
                SaveUrlMetadata(
                    title = "Missing Local File Story",
                    author = "Carol",
                    publishedAtMs = 1_706_000_000_000L,
                    imageUrl = "https://cdn.example.com/missing.png",
                    html = null,
                    shouldCleanHtml = false,
                ),
                missingCall.metadata,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
