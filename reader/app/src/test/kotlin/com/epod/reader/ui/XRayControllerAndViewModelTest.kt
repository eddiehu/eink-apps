package com.epod.reader.ui

import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.AndroidXRayCredentialStore
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.XRayAvailableModel
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.data.XRayDao
import com.epod.reader.data.XRayIndexRepository
import com.epod.reader.data.XRayLlmBlockResult
import com.epod.reader.data.XRayLlmEntityDelta
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.data.XRayModelPresetKind
import com.epod.reader.data.XRayThinkingLevel
import com.epod.reader.engine.EpubParser
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayChunker
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayEntityCategory
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.isReaderSwipeBackEnabled
import com.epod.reader.resolveReaderMuditaDisplayMode
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeXRayLlmClient
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.InMemoryReadingSessionHistoryDao
import com.epod.reader.testutil.InMemoryXRayDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.RecordingXRaySchedulerPort
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.TestSyncHarness
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class XRayControllerAndViewModelTest {

    @Test
    fun `SessionController pauses on XRay and WordLookup, records local sessions without remote support, and triggers auto-index`() {
        val tempDir = Files.createTempDirectory("xray_ui_session_test").toFile()
        try {
            val testDispatcher = StandardTestDispatcher()
            runTest(testDispatcher) {
                var now = 1_000L
                val prefs = InMemoryAppPreferences().apply {
                    setXRayAutoIndexOnWifi(true)
                }
                val docDao = InMemoryReaderDocumentDao()
                val outboxDao = InMemoryOutboxDao()
                val harness = TestSyncHarness(
                    tempDir = tempDir,
                    ioDispatcher = testDispatcher,
                    preferences = prefs,
                    documentDao = docDao,
                    outboxDao = outboxDao,
                    booksBackend = FakeBooksBackend(
                        capabilities = TEST_READWISE_BOOKS_CAPS.copy(supportsReadingSessions = false),
                    ),
                    nowMs = { now },
                )
                val completedSessions = mutableListOf<com.epod.reader.data.CompletedBookSession>()
                val tracker = ReadingSessionTracker(
                    nowMs = { now },
                    onSessionCompleted = { completedSessions += it },
                )
                val paceTracker = ReadingPaceTracker(nowMs = { now })
                var autoIndexArgs: Triple<String, Long, Float>? = null

                val controller = ReaderSessionController(
                    scope = this,
                    appScope = this,
                    preferences = prefs,
                    syncCoordinator = harness.syncCoordinator,
                    sessionTracker = tracker,
                    readingPaceTracker = paceTracker,
                    onAutoIndexThresholdMet = { docId, elapsedMs, delta ->
                        autoIndexArgs = Triple(docId, elapsedMs, delta)
                    },
                )

                val book = ReaderDocumentEntity(
                    id = "book_local_sess",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Local Session Book",
                    readingProgress = 0.10f,
                    pageCount = 100,
                    isDownloaded = true,
                )
                val baseState = ReaderUiState(
                    route = AppRoute.Reader(book.id),
                    activeDoc = book,
                    anchoredProgress = 0.10f,
                )

                assertTrue(controller.isReaderPageActivelyVisible(baseState))
                assertFalse(
                    controller.isReaderPageActivelyVisible(
                        baseState.copy(
                            wordLookupSheet = WordLookupSheetState(
                                docId = book.id,
                                tappedWord = "Kaladin",
                                expandedPhrase = "Kaladin",
                                globalCharOffset = 100,
                            ),
                        ),
                    ),
                )
                assertFalse(controller.isReaderPageActivelyVisible(baseState.copy(route = AppRoute.XRay(book.id))))

                // Even with supportsReadingSessions = false, local session tracking & charOffset forwarding run
                controller.onDocumentOpened(
                    doc = book,
                    previousDoc = null,
                    wasInDocumentSession = false,
                    previousAnchoredProgress = 0f,
                )
                assertEquals(book.id, tracker.activeDocId)

                now += 130_000L // > 2m
                controller.onPageChanged(
                    doc = book,
                    previousPage = 0,
                    clampedPage = 1,
                    newProgress = 0.12f,
                    spreadChars = 800,
                    dualPane = false,
                    recordPaceSample = true,
                    isActivelyVisible = true,
                    currentCharOffset = 4_200,
                )
                assertNotNull(autoIndexArgs)
                assertEquals(book.id, autoIndexArgs?.first)

                now += 35_000L // 90s (capped page 1) + 35s (page 2) = 125s >= 120s minimum session duration
                controller.onPageChanged(
                    doc = book,
                    previousPage = 1,
                    clampedPage = 2,
                    newProgress = 0.14f,
                    spreadChars = 800,
                    dualPane = false,
                    recordPaceSample = true,
                    isActivelyVisible = true,
                    currentCharOffset = 5_000,
                )
                controller.closeDocumentSessionAndFlush(book, progress = 0.14f, charOffset = 5_000)
                advanceUntilIdle()

                assertEquals(1, completedSessions.size)
                assertEquals(5_000, completedSessions.first().endCharOffset)
                // Remote outbox stays empty because supportsReadingSessions = false
                assertTrue(outboxDao.getAllOrdered().isEmpty())
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `overlay, swipe-back, Mudita display mode, and BackHandler stack order integrate WordLookup and XRay`() {
        val readerRoute = AppRoute.Reader("book_1")
        val cleanContinuous = ReaderUiState(
            route = readerRoute,
            nonEInkMode = true,
            readerPaginationEnabled = false,
        )
        val lookupState = cleanContinuous.copy(
            wordLookupSheet = WordLookupSheetState(
                docId = "book_1",
                tappedWord = "Shardblade",
                expandedPhrase = "Shardblade",
                globalCharOffset = 900,
            ),
        )
        assertFalse(isReaderSwipeBackEnabled(readerRoute, lookupState))
        assertTrue(hasActiveReaderOverlay(lookupState))
        assertEquals(
            MuditaDisplayMode.SPEED,
            resolveReaderMuditaDisplayMode(
                route = AppRoute.XRay("book_1"),
                appDisplayMode = MuditaDisplayMode.CLEAR,
                activeReadingTabKey = HomeTabKey.BOOKS,
                readerDisplayModes = mapOf(HomeTabKey.BOOKS to MuditaDisplayMode.QUALITY),
            ),
        )

        // BackHandler stack: WordLookupSheet dismisses BEFORE footnoteReturnAnchor,
        // XRayEntityCardSheet dismisses BEFORE XRayScreen, and openXRay clears showOverlay = false.
        val tempDir = Files.createTempDirectory("xray_vm_nav_test").toFile()
        val testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                val epubFile = File(tempDir, "nav_book.epub")
                val bodyPara = "Kaladin stood on the plateau watching the storm gather over Roshar."
                val filler = (1..24).joinToString(" ") { "Paragraph $it on the Shattered Plains." }
                ReaderTestFixtures.writeMinimalEpub(
                    dest = epubFile,
                    title = "Nav Book",
                    chapters = listOf(
                        "Chapter 1" to """
                            <html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                              <p>$bodyPara<sup><a href="ch2.xhtml#fn1">1</a></sup></p>
                              <p>$filler</p>
                            </body></html>
                        """.trimIndent(),
                        "Chapter 2" to """
                            <html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                              <p>Bridge Four gathered at the chasm.</p>
                              <div class="footnotes"><ol><li id="fn1"><p>Bridge Four squad note.</p></li></ol></div>
                            </body></html>
                        """.trimIndent(),
                    ),
                )
                val harness = TestSyncHarness(
                    tempDir = tempDir,
                    ioDispatcher = testDispatcher,
                )
                val book = ReaderDocumentEntity(
                    id = "book_nav",
                    tabSlot = TabSlot.BOOKS.name,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Nav Book",
                    isDownloaded = true,
                    localContentPath = epubFile.absolutePath,
                )
                harness.documentDao.upsert(book)
                val vm = ReaderViewModel(
                    accountStore = harness.accountStore,
                    backendRegistry = harness.backendRegistry,
                    outboxDao = harness.outboxDao,
                    preferences = harness.preferences,
                    documentDao = harness.documentDao,
                    syncCoordinator = harness.syncCoordinator,
                    downloadManager = harness.downloadManager,
                    artworkRepository = harness.artworkRepository,
                    sessionTracker = ReadingSessionTracker(),
                    pageLayoutEngine = PageLayoutEngine(DeterministicTestMeasurer()),
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                    networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                )
                vm.openDocument(book)
                advanceUntilIdle()
                vm.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.parsedDocument)

                vm.setReaderOverlayVisible(true)
                assertTrue(vm.uiState.value.showOverlay)
                vm.openXRay(book.id)
                advanceUntilIdle()
                assertFalse(vm.uiState.value.showOverlay)
                assertEquals(AppRoute.XRay(book.id), vm.uiState.value.route)

                val card = XRayEntityCard(
                    entityId = "e1",
                    category = XRayEntityCategory.CHARACTER,
                    canonicalName = "Kaladin",
                    aliases = emptyList(),
                    firstBlockIndex = 0,
                    latestBio = "Spearman",
                    timeline = emptyList(),
                    lastSeenBlockIndex = 0,
                )
                vm.openXRayEntityCard(card)
                assertNotNull(vm.uiState.value.xrayState.selectedEntityCard)
                vm.navigateBack()
                assertNull(vm.uiState.value.xrayState.selectedEntityCard)
                assertEquals(AppRoute.XRay(book.id), vm.uiState.value.route)
                vm.navigateBack()
                assertEquals(AppRoute.Reader(book.id), vm.uiState.value.route)

                // Jump to footnote in chapter 2 so footnoteReturnAnchor is active
                val fnId = vm.uiState.value.parsedDocument!!.footnotes.keys.first()
                vm.openFootnote(fnId)
                vm.jumpToActiveFootnote()
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.footnoteReturnAnchor)

                // Long-press on word opens non-null WordLookupSheet while keeping footnoteReturnAnchor
                vm.onBookWordLongPressed(
                    PageWordHit("Kaladin", "Kaladin", 0, 0, 7, 10),
                )
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.wordLookupSheet)
                assertNotNull(vm.uiState.value.footnoteReturnAnchor)

                // 1st Back clears WordLookupSheet while preserving footnoteReturnAnchor
                vm.navigateBack()
                advanceUntilIdle()
                assertNull(vm.uiState.value.wordLookupSheet)
                assertNotNull(vm.uiState.value.footnoteReturnAnchor)
                assertEquals(AppRoute.Reader(book.id), vm.uiState.value.route)

                // 2nd Back clears footnoteReturnAnchor and returns to pre-jump page
                vm.navigateBack()
                advanceUntilIdle()
                assertNull(vm.uiState.value.footnoteReturnAnchor)
                assertEquals(AppRoute.Reader(book.id), vm.uiState.value.route)
            }
        } finally {
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ReaderViewModel X-Ray config validates key, clears draftKey, opens keystore off-Main, cancels on clear, and pops to caller`() {
        val tempDir = Files.createTempDirectory("xray_vm_config_test").toFile()
        val testDispatcher = StandardTestDispatcher()
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "xray-io-check") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                val mainThread = Thread.currentThread()
                val keystoreOpenedLatch = CountDownLatch(1)
                var prefsOpenedOnThread: Thread? = null
                val offMainStore = AndroidXRayCredentialStore {
                    prefsOpenedOnThread = Thread.currentThread()
                    keystoreOpenedLatch.countDown()
                    EphemeralMemorySharedPreferences()
                }
                val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                val refineGate = CompletableDeferred<String>()
                var listModelsCalls = 0
                val llm = FakeXRayLlmClient(
                    onListModels = {
                        listModelsCalls++
                        listOf(
                            XRayAvailableModel("gemini-3.1-pro-preview", "Gemini 3.1 Pro Preview"),
                            XRayAvailableModel("gemini-2.5-flash", "Gemini 2.5 Flash"),
                        )
                    },
                    onTestConnection = { _, _ -> "gemini-3.1-pro-preview" },
                    onRefineRecap = { _, _ -> refineGate.await() },
                )
                val harness = TestSyncHarness(
                    tempDir = tempDir,
                    ioDispatcher = testDispatcher,
                    accountStore = InMemoryAccountStore.singleAccount(
                        InMemoryAccountStore.readwiseLegacyRecord(),
                        TabSlot.BOOKS,
                    ),
                    booksBackend = FakeBooksBackend(),
                )
                val xrayDao = InMemoryXRayDao()
                val sessionDao = InMemoryReadingSessionHistoryDao()
                val scheduler = RecordingXRaySchedulerPort()
                val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                val coreReady = MutableStateFlow(false)

                val repo = XRayIndexRepository(
                    documentDao = harness.documentDao,
                    xrayDao = xrayDao,
                    sessionHistoryDao = sessionDao,
                    credentialStore = store,
                    preferences = harness.preferences,
                    llmClient = llm,
                    networkMonitor = net,
                    scheduler = scheduler,
                    parseBookTextOnly = { null },
                    ioDispatcher = testDispatcher,
                )

                val epubFile = File(tempDir, "cfg_book.epub")
                val ch1Prose = (1..160).joinToString(" ") { "AlphaKaladinWord$it." }
                ReaderTestFixtures.writeMinimalEpub(
                    dest = epubFile,
                    title = "Config Book",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><p>$ch1Prose</p></body></html>",
                        "Chapter 2" to "<html><body><p>Beta Shallan prose.</p></body></html>",
                    ),
                )
                val book = ReaderDocumentEntity(
                    id = "book_cfg",
                    tabSlot = TabSlot.BOOKS.name,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Config Book",
                    isDownloaded = true,
                    localContentPath = epubFile.absolutePath,
                )
                harness.documentDao.upsert(book)

                // #5: Keystore/EncryptedSharedPreferences does not open until coreReady and opens on ioDispatcher
                val offMainVm = ReaderViewModel(
                    accountStore = harness.accountStore,
                    backendRegistry = harness.backendRegistry,
                    outboxDao = harness.outboxDao,
                    preferences = harness.preferences,
                    documentDao = harness.documentDao,
                    syncCoordinator = harness.syncCoordinator,
                    downloadManager = harness.downloadManager,
                    artworkRepository = harness.artworkRepository,
                    sessionTracker = ReadingSessionTracker(),
                    pageLayoutEngine = PageLayoutEngine(DeterministicTestMeasurer()),
                    ioDispatcher = ioDispatcher,
                    defaultDispatcher = testDispatcher,
                    isCoreReadyFlow = coreReady,
                    networkMonitor = net,
                    xrayCredentialStoreProvider = { offMainStore },
                    xrayIndexRepositoryProvider = { repo },
                )
                assertNull(prefsOpenedOnThread)
                coreReady.value = true
                advanceUntilIdle()
                assertTrue(keystoreOpenedLatch.await(3, TimeUnit.SECONDS))
                assertNotNull(prefsOpenedOnThread)
                assertNotEquals(mainThread, prefsOpenedOnThread)
                assertTrue(prefsOpenedOnThread!!.name.startsWith("xray-io-check"))
                androidx.lifecycle.ViewModelStore().apply {
                    put("offMainVm", offMainVm)
                    clear()
                }

                val vm = ReaderViewModel(
                    accountStore = harness.accountStore,
                    backendRegistry = harness.backendRegistry,
                    outboxDao = harness.outboxDao,
                    preferences = harness.preferences,
                    documentDao = harness.documentDao,
                    syncCoordinator = harness.syncCoordinator,
                    downloadManager = harness.downloadManager,
                    artworkRepository = harness.artworkRepository,
                    sessionTracker = ReadingSessionTracker(),
                    pageLayoutEngine = PageLayoutEngine(DeterministicTestMeasurer()),
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                    isCoreReadyFlow = MutableStateFlow(true),
                    networkMonitor = net,
                    xrayCredentialStoreProvider = { store },
                    xrayIndexRepositoryProvider = { repo },
                )
                advanceUntilIdle()

                // #1 & #11: Invalid key char rejection without echoing key; valid save clears configDraftKey
                vm.openSettings()
                vm.openXRayConfig()
                assertEquals(AppRoute.XRayConfig(AppRoute.Settings), vm.uiState.value.route)

                vm.updateXRayConfigDraftKey("AIzaSy\u200BBadKey")
                vm.saveXRayApiKey()
                val errStatus = vm.uiState.value.xrayState.configTestStatus as XRayConfigTestStatus.Error
                assertFalse(errStatus.message.contains("AIzaSy"))
                assertFalse(errStatus.message.contains('\u200B'))
                assertFalse(vm.uiState.value.xrayState.hasApiKey)

                // Loading models before saving a key fails with clear guidance
                vm.updateXRayConfigDraftKey("AIzaSyDraftOnlyKey")
                vm.loadXRayAvailableModels()
                assertEquals(
                    "Save your API key first to load models.",
                    vm.uiState.value.xrayState.modelsLoadError,
                )
                assertEquals(0, listModelsCalls)

                vm.updateXRayConfigDraftKey("AIzaSyValidKey_12345")
                vm.saveXRayApiKey()
                advanceUntilIdle()
                assertTrue(vm.uiState.value.xrayState.hasApiKey)
                assertEquals("", vm.uiState.value.xrayState.configDraftKey)
                assertNull(vm.uiState.value.xrayState.modelsLoadError)

                // Load live models -> cached on repeat call -> selecting model updates summary -> key change invalidates cache
                vm.loadXRayAvailableModels()
                advanceUntilIdle()
                assertEquals(2, vm.uiState.value.xrayState.availableModels.size)
                assertEquals(1, listModelsCalls)
                vm.loadXRayAvailableModels()
                advanceUntilIdle()
                assertEquals(1, listModelsCalls)

                assertTrue(vm.selectXRayModelId("gemini-3.1-pro-preview"))
                assertEquals("gemini-3.1-pro-preview", vm.uiState.value.xrayState.modelId)
                assertEquals("gemini-3.1-pro-preview", vm.uiState.value.xrayState.formatConfigSummary())

                // Test API key surfaces resolved modelVersion as "Verified · <modelVersion>"
                vm.testXRayApiKey()
                advanceUntilIdle()
                assertEquals(
                    XRayConfigTestStatus.Success("Verified \u00B7 gemini-3.1-pro-preview"),
                    vm.uiState.value.xrayState.configTestStatus,
                )

                vm.updateXRayConfigDraftKey("AIzaSyReplacedKey_67890")
                vm.saveXRayApiKey()
                advanceUntilIdle()
                assertTrue(vm.uiState.value.xrayState.availableModels.isEmpty())

                // #11 & #13: Back from XRayConfig clears draft key, resets status, and returns to exact caller route
                vm.updateXRayConfigDraftKey("temp_draft")
                vm.navigateBack()
                assertEquals(AppRoute.Settings, vm.uiState.value.route)
                assertEquals("", vm.uiState.value.xrayState.configDraftKey)
                assertEquals(XRayConfigTestStatus.Idle, vm.uiState.value.xrayState.configTestStatus)

                // #13: Open XRayConfig from Home -> returns to Home; from XRay(docId) -> returns to XRay(docId)
                vm.navigateBack()
                assertEquals(AppRoute.Home, vm.uiState.value.route)
                vm.openXRayConfig()
                assertEquals(AppRoute.XRayConfig(AppRoute.Home), vm.uiState.value.route)
                assertFalse(vm.uiState.value.route.isDocumentSessionRoute())
                vm.navigateBack()
                assertEquals(AppRoute.Home, vm.uiState.value.route)

                vm.openDocument(book)
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.parsedDocument)
                vm.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                vm.openXRay(book.id)
                advanceUntilIdle()
                vm.openXRayConfig()
                assertEquals(AppRoute.XRayConfig(AppRoute.XRay(book.id)), vm.uiState.value.route)
                assertTrue(vm.uiState.value.route.isDocumentSessionRoute())
                vm.navigateBack()
                assertEquals(AppRoute.XRay(book.id), vm.uiState.value.route)

                // #2: clearApiKey cancels in-flight refineChapterJob and calls repo.cancelForApiKeyCleared()
                xrayDao.upsertBookState(
                    XRayBookStateEntity(
                        docId = book.id,
                        contentHash = XRayChunker.computeContentHash(vm.uiState.value.parsedDocument!!),
                        modelId = XRayModelCatalog.FLASH_MODEL_ID,
                        status = XRayBookIndexStatus.INDEXING.name,
                        totalBlocks = 2,
                        completedBlocks = 1,
                        estimatedTokens = 100,
                        updatedAtMs = 1L,
                    ),
                )
                repo.enqueueBookIndex(book.id, allowCellular = false)
                vm.nextReaderPage()
                advanceUntilIdle()
                vm.openXRay(book.id)
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.xrayState.recapSnapshot)
                assertTrue(vm.uiState.value.xrayState.recapSnapshot!!.leftPageStartCharOffset > 0)
                vm.refineXRayCurrentChapterRecap()
                advanceUntilIdle()
                assertTrue(vm.uiState.value.xrayState.isRefiningCurrentChapter)

                vm.clearXRayApiKey()
                advanceUntilIdle()
                assertFalse(vm.uiState.value.xrayState.hasApiKey)
                assertFalse(vm.uiState.value.xrayState.isRefiningCurrentChapter)
                assertEquals(XRayBookIndexStatus.PAUSED, xrayDao.getBookState(book.id)?.resolvedStatus)
            }
        } finally {
            Dispatchers.resetMain()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ReaderViewModel X-Ray handles contentHash staleness, dual-pane chapter anchor, refinement scoping, volume keys, and Books disconnect`() {
        val tempDir = Files.createTempDirectory("xray_vm_full_test").toFile()
        val testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                store.setGeminiApiKey("AIzaSyFullIntegrationKey12345")
                val refineCalls = ArrayList<Pair<String, String>>()
                val bookAGate = CompletableDeferred<String>()
                var useBookAGate = false
                val llm = FakeXRayLlmClient(
                    onIndexBlock = { idx, title, _, _, _, _ ->
                        XRayLlmBlockResult(
                            blockSummary = "Summary $title ($idx)",
                            storySoFar = "Story $idx",
                            entityDeltas = listOf(
                                XRayLlmEntityDelta(
                                    entityId = "kaladin",
                                    name = "Kaladin",
                                    category = XRayEntityCategory.CHARACTER,
                                    bioSnapshot = "Squad leader",
                                    eventInBlock = "Marched in $title",
                                ),
                            ),
                        )
                    },
                    onRefineRecap = { label, excerpt ->
                        refineCalls += label to excerpt
                        if (useBookAGate) bookAGate.await() else "Refined[$label]: $excerpt"
                    },
                )
                val xrayDao = InMemoryXRayDao()
                val sessionDao = InMemoryReadingSessionHistoryDao()
                val scheduler = RecordingXRaySchedulerPort()
                val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                var repoRef: XRayIndexRepository? = null
                val harness = TestSyncHarness(
                    tempDir = tempDir,
                    ioDispatcher = testDispatcher,
                    accountStore = InMemoryAccountStore.singleAccount(
                        InMemoryAccountStore.readwiseLegacyRecord(),
                        TabSlot.BOOKS,
                    ),
                    booksBackend = FakeBooksBackend(),
                    onBooksDisconnected = { repoRef?.cancelAndClearForBooksDisconnect() },
                )
                val repo = XRayIndexRepository(
                    documentDao = harness.documentDao,
                    xrayDao = xrayDao,
                    sessionHistoryDao = sessionDao,
                    credentialStore = store,
                    preferences = harness.preferences,
                    llmClient = llm,
                    networkMonitor = net,
                    scheduler = scheduler,
                    parseBookTextOnly = { doc ->
                        harness.downloadManager.loadParsedDocument(doc, 1000f)
                    },
                    ioDispatcher = testDispatcher,
                )
                repoRef = repo

                val epubA = File(tempDir, "book_a.epub")
                val ch1Prose = (1..250).joinToString(" ") { "ChapterOneAlphaWord$it." }
                val ch2Prose = (1..250).joinToString(" ") { "ChapterTwoBetaWord$it." }
                ReaderTestFixtures.writeMinimalEpub(
                    dest = epubA,
                    title = "Book A",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><p>$ch1Prose</p></body></html>",
                        "Chapter 2" to "<html><body><p>$ch2Prose</p></body></html>",
                    ),
                )
                val epubB = File(tempDir, "book_b.epub")
                val part1Prose = (1..170).joinToString(" ") { "BookBPartOneText$it." }
                val part2Prose = (1..170).joinToString(" ") { "BookBPartTwoText$it." }
                ReaderTestFixtures.writeMinimalEpub(
                    dest = epubB,
                    title = "Book B",
                    chapters = listOf(
                        "Part 1" to "<html><body><p>$part1Prose</p></body></html>",
                        "Part 2" to "<html><body><p>$part2Prose</p></body></html>",
                    ),
                    includeNav = false,
                )

                val bookA = ReaderDocumentEntity(
                    id = "book_a",
                    tabSlot = TabSlot.BOOKS.name,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Book A",
                    isDownloaded = true,
                    localContentPath = epubA.absolutePath,
                )
                val bookB = ReaderDocumentEntity(
                    id = "book_b",
                    tabSlot = TabSlot.BOOKS.name,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Book B",
                    isDownloaded = true,
                    localContentPath = epubB.absolutePath,
                )
                harness.documentDao.upsert(bookA)
                harness.documentDao.upsert(bookB)

                val vm = ReaderViewModel(
                    accountStore = harness.accountStore,
                    backendRegistry = harness.backendRegistry,
                    outboxDao = harness.outboxDao,
                    preferences = harness.preferences,
                    documentDao = harness.documentDao,
                    syncCoordinator = harness.syncCoordinator,
                    downloadManager = harness.downloadManager,
                    artworkRepository = harness.artworkRepository,
                    sessionTracker = ReadingSessionTracker(),
                    pageLayoutEngine = PageLayoutEngine(DeterministicTestMeasurer()),
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                    networkMonitor = net,
                    xrayCredentialStoreProvider = { store },
                    xrayIndexRepositoryProvider = { repoRef },
                )
                advanceUntilIdle()

                // Index Book A v1
                repo.enqueueBookIndex(bookA.id, allowCellular = false)
                repo.processPendingBooks()
                assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState(bookA.id)?.resolvedStatus)
                val v1Hash = xrayDao.getBookState(bookA.id)!!.contentHash

                // #6: Replace EPUB A on disk -> contentHash mismatch marks snapshot stale & prepareOrResumeXRay forces reindex
                ReaderTestFixtures.writeMinimalEpub(
                    dest = epubA,
                    title = "Book A",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><p>$ch1Prose UpdatedTextV2.</p></body></html>",
                        "Chapter 2" to "<html><body><p>$ch2Prose</p></body></html>",
                    ),
                )
                vm.openDocument(bookA)
                advanceUntilIdle()
                vm.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                vm.openXRay(bookA.id)
                advanceUntilIdle()

                assertTrue(vm.uiState.value.xrayState.recapSnapshot?.isStale == true)
                assertTrue(vm.uiState.value.xrayState.visibleEntities.isEmpty())

                vm.prepareOrResumeXRay(bookA.id, allowCellular = false)
                advanceUntilIdle()
                repo.processPendingBooks()
                advanceUntilIdle()
                val v2Hash = xrayDao.getBookState(bookA.id)!!.contentHash
                assertNotEquals(v1Hash, v2Hash)
                assertFalse(vm.uiState.value.xrayState.recapSnapshot?.isStale ?: true)

                // #7: Dual-pane spread across Chapter 1 -> Chapter 2 anchors strictly to left page start (< right page!)
                vm.navigateBack() // back to Reader
                vm.setDualPane(true)
                vm.paginateReaderViewport(1200, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                val dualPaginated = vm.uiState.value.paginatedDocument!!
                val ch2Start = vm.uiState.value.parsedDocument!!.globalCharOffset(
                    vm.uiState.value.parsedDocument!!.toc[1].blockIndex,
                    0,
                )
                // Pick a spread where left page is in Chapter 1 (< ch2Start) and right page crosses into Chapter 2
                val leftPageInCh1 = dualPaginated.pages.indexOfLast {
                    it.pageIndex % 2 == 0 && it.startCharOffset > 0 && it.startCharOffset < ch2Start
                }
                assertTrue("Expected a dual-pane left page in Ch 1 > 0", leftPageInCh1 >= 2)
                vm.goToReaderPage(leftPageInCh1)
                advanceUntilIdle()
                val expectedLeftAnchor = vm.uiState.value.paginatedDocument!!.pages[leftPageInCh1].startCharOffset
                vm.openXRay(bookA.id)
                advanceUntilIdle()
                refineCalls.clear()
                vm.refineXRayCurrentChapterRecap()
                advanceUntilIdle()
                assertEquals(1, refineCalls.size)
                assertEquals("Chapter 1", refineCalls.first().first)
                assertFalse(
                    "Left-page anchor must never leak Chapter 2 text",
                    refineCalls.first().second.contains("ChapterTwoBetaWord"),
                )
                assertEquals(expectedLeftAnchor, vm.uiState.value.xrayState.currentChapterRefinedCharOffset)
                assertEquals(bookA.id, vm.uiState.value.xrayState.currentChapterRefinedDocId)

                // #8: Advancing pages mid-chapter clears cached match when charOffset changes
                vm.navigateBack()
                vm.nextReaderPage()
                advanceUntilIdle()
                vm.openXRay(bookA.id)
                advanceUntilIdle()
                val nextSnap = vm.uiState.value.xrayState.recapSnapshot!!
                assertNotEquals(expectedLeftAnchor, nextSnap.leftPageStartCharOffset)
                assertNotEquals(
                    vm.uiState.value.xrayState.currentChapterRefinedCharOffset,
                    nextSnap.leftPageStartCharOffset,
                )

                // #8: Stale in-flight refinement from Book A does not overwrite Book B after switching books
                useBookAGate = true
                vm.refineXRayCurrentChapterRecap()
                advanceUntilIdle()
                vm.openDocument(bookB)
                advanceUntilIdle()
                assertNull(vm.uiState.value.xrayState.currentChapterRefinedText)
                bookAGate.complete("Leaked Book A")
                advanceUntilIdle()
                assertNull(vm.uiState.value.xrayState.currentChapterRefinedText)

                // #7 (TOC-less EPUB): chapterStartOffset uses active uncompleted X-Ray block's startCharOffset, not 0
                repo.enqueueBookIndex(bookB.id, allowCellular = false)
                repo.processPendingBooks()
                advanceUntilIdle()
                vm.setDualPane(false)
                vm.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                val bBlocks = xrayDao.getBlocks(bookB.id)
                assertTrue("Expected >= 2 blocks for TOC-less Book B, got ${bBlocks.size}", bBlocks.size >= 2)
                val bBlock1Start = bBlocks[1].startCharOffset
                val bPageInBlock1 = vm.uiState.value.paginatedDocument!!.pages.indexOfFirst {
                    it.startCharOffset > bBlock1Start
                }.coerceAtLeast(1)
                vm.goToReaderPage(bPageInBlock1)
                advanceUntilIdle()
                vm.openXRay(bookB.id)
                advanceUntilIdle()
                useBookAGate = false
                refineCalls.clear()
                vm.refineXRayCurrentChapterRecap()
                advanceUntilIdle()
                assertEquals(1, refineCalls.size)
                assertFalse(
                    "TOC-less refinement must not fall back to offset 0",
                    refineCalls.first().second.contains("BookBPartOneText"),
                )
                assertTrue(refineCalls.first().second.contains("BookBPartTwoText"))

                // Volume-key paging on AppRoute.XRay (Recap + Index)
                vm.setXRayRecapTotalPages(3)
                assertTrue(vm.onVolumeDownPressed())
                assertEquals(1, vm.uiState.value.xrayState.recapPage)
                assertTrue(vm.onVolumeUpPressed())
                assertEquals(0, vm.uiState.value.xrayState.recapPage)
                vm.selectXRayTab(XRayTab.INDEX)
                vm.setXRayIndexTotalPages(2)
                assertTrue(vm.onVolumeDownPressed())
                assertEquals(1, vm.uiState.value.xrayState.indexPage)

                // Disconnect Books tab clears X-Ray state and returns to Home
                vm.disconnectTab(TabSlot.BOOKS)
                advanceUntilIdle()
                assertEquals(AppRoute.Home, vm.uiState.value.route)
                assertTrue(vm.uiState.value.xrayState.bookStatesByDocId.isEmpty())
                assertNull(vm.uiState.value.xrayState.recapSnapshot)
                assertTrue(vm.uiState.value.xrayState.visibleEntities.isEmpty())
                assertNull(xrayDao.getBookState(bookA.id))
            }
        } finally {
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `XRayController switching model while testApiKey is in-flight prevents stale ping from overwriting Idle status`() {
        val testDispatcher = StandardTestDispatcher()
        runTest(testDispatcher) {
            val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            try {
                val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                store.setGeminiApiKey("AIzaSyRaceTestKey123456")
                val prefs = InMemoryAppPreferences()
                val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                val firstPingStarted = CompletableDeferred<Unit>()
                val firstPingGate = CompletableDeferred<String>()
                val secondPingStarted = CompletableDeferred<Unit>()
                val secondPingGate = CompletableDeferred<String>()
                var secondPingReturned = false
                var pingCall = 0
                val llm = FakeXRayLlmClient(
                    onTestConnection = { _, _ ->
                        pingCall++
                        if (pingCall == 1) {
                            firstPingStarted.complete(Unit)
                            firstPingGate.await()
                        } else {
                            secondPingStarted.complete(Unit)
                            // NonCancellable verifies modelId/generation guard even if result lands after switch
                            val result = withContext(NonCancellable) {
                                secondPingGate.await()
                            }
                            secondPingReturned = true
                            result
                        }
                    },
                )
                val repo = XRayIndexRepository(
                    documentDao = InMemoryReaderDocumentDao(),
                    xrayDao = InMemoryXRayDao(),
                    sessionHistoryDao = InMemoryReadingSessionHistoryDao(),
                    credentialStore = store,
                    preferences = prefs,
                    llmClient = llm,
                    networkMonitor = net,
                    scheduler = RecordingXRaySchedulerPort(),
                    parseBookTextOnly = { null },
                    ioDispatcher = testDispatcher,
                )
                var state = ReaderUiState(
                    xrayState = XRayUiState(
                        hasApiKey = true,
                        modelId = XRayModelCatalog.FLASH_MODEL_ID,
                        isOnline = true,
                    ),
                )
                val controller = XRayController(
                    scope = controllerScope,
                    preferences = prefs,
                    networkMonitor = net,
                    credentialStoreProvider = { store },
                    repositoryProvider = { repo },
                    currentState = { state },
                    updateState = { transform -> state = transform(state) },
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                )

                // 1. Switch preset while cancellable testApiKey() is in-flight
                controller.testApiKey()
                runCurrent()
                assertTrue(firstPingStarted.isCompleted)
                assertEquals(XRayConfigTestStatus.Testing, state.xrayState.configTestStatus)

                controller.selectModelPreset(XRayModelPresetKind.PRO)
                assertEquals(XRayModelCatalog.PRO_MODEL_ID, state.xrayState.modelId)
                assertEquals(XRayConfigTestStatus.Idle, state.xrayState.configTestStatus)

                firstPingGate.complete("gemini-3-flash-preview")
                advanceUntilIdle()
                assertEquals(XRayConfigTestStatus.Idle, state.xrayState.configTestStatus)

                // 2. Switch model via selectModelId while a non-cancellable ping finishes late
                controller.testApiKey()
                runCurrent()
                assertTrue(secondPingStarted.isCompleted)
                assertEquals(XRayConfigTestStatus.Testing, state.xrayState.configTestStatus)

                assertTrue(controller.selectModelId("gemini-3.1-pro-preview"))
                assertEquals("gemini-3.1-pro-preview", state.xrayState.modelId)
                assertEquals(XRayConfigTestStatus.Idle, state.xrayState.configTestStatus)

                secondPingGate.complete("gemini-3-pro-preview")
                advanceUntilIdle()
                assertTrue(secondPingReturned)
                assertEquals(XRayConfigTestStatus.Idle, state.xrayState.configTestStatus)
            } finally {
                controllerScope.cancel()
            }
        }
    }

    @Test
    fun `XRayController saving a new key while clearApiKey is suspended prevents stale clear from overwriting saved key`() {
        val testDispatcher = StandardTestDispatcher()
        runTest(testDispatcher) {
            val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            try {
                val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                store.setGeminiApiKey("AIzaSyInitialKey123456")
                val prefs = InMemoryAppPreferences()
                val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                val clearSuspended = CompletableDeferred<Unit>()
                val releaseClear = CompletableDeferred<Unit>()
                var clearDaoReturned = false
                val baseDao = InMemoryXRayDao()
                val blockingDao = object : XRayDao by baseDao {
                    override suspend fun getPendingBookStates(): List<XRayBookStateEntity> {
                        clearSuspended.complete(Unit)
                        withContext(NonCancellable) {
                            releaseClear.await()
                        }
                        clearDaoReturned = true
                        return baseDao.getPendingBookStates()
                    }
                }
                val repo = XRayIndexRepository(
                    documentDao = InMemoryReaderDocumentDao(),
                    xrayDao = blockingDao,
                    sessionHistoryDao = InMemoryReadingSessionHistoryDao(),
                    credentialStore = store,
                    preferences = prefs,
                    llmClient = FakeXRayLlmClient(),
                    networkMonitor = net,
                    scheduler = RecordingXRaySchedulerPort(),
                    parseBookTextOnly = { null },
                    ioDispatcher = testDispatcher,
                )
                var state = ReaderUiState(
                    xrayState = XRayUiState(
                        hasApiKey = true,
                        isOnline = true,
                    ),
                )
                val controller = XRayController(
                    scope = controllerScope,
                    preferences = prefs,
                    networkMonitor = net,
                    credentialStoreProvider = { store },
                    repositoryProvider = { repo },
                    currentState = { state },
                    updateState = { transform -> state = transform(state) },
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                )
                controller.startObservingAfterCoreReady(MutableStateFlow(true))
                runCurrent()

                controller.clearApiKey()
                runCurrent()
                assertTrue(clearSuspended.isCompleted)

                // User saves a replacement key while clearApiKey() is still suspended in cancelForApiKeyCleared()
                controller.updateConfigDraftKey("AIzaSyReplacementKey9999")
                controller.saveApiKey()
                runCurrent()
                assertTrue(state.xrayState.hasApiKey)
                assertEquals(XRayConfigTestStatus.Success("API key saved"), state.xrayState.configTestStatus)
                assertEquals("AIzaSyReplacementKey9999", store.getGeminiApiKey())

                // Old clear resumes and completes — must NOT overwrite hasApiKey or saved status
                releaseClear.complete(Unit)
                advanceUntilIdle()
                assertTrue(clearDaoReturned)
                assertTrue(state.xrayState.hasApiKey)
                assertEquals(XRayConfigTestStatus.Success("API key saved"), state.xrayState.configTestStatus)
                assertEquals("AIzaSyReplacementKey9999", store.getGeminiApiKey())
            } finally {
                controllerScope.cancel()
            }
        }
    }

    @Test
    fun `XRayController clearing or changing key while loadAvailableModels is in-flight ignores stale models and never wedges loading`() {
        val testDispatcher = StandardTestDispatcher()
        runTest(testDispatcher) {
            val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            try {
                val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                store.setGeminiApiKey("AIzaSyFirstKey12345678")
                val prefs = InMemoryAppPreferences()
                val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                var currentStarted = CompletableDeferred<Unit>()
                var currentGate = CompletableDeferred<List<XRayAvailableModel>>()
                var listModelsReturnedCount = 0
                val llm = FakeXRayLlmClient(
                    onListModels = {
                        val started = currentStarted
                        val gate = currentGate
                        started.complete(Unit)
                        val result = withContext(NonCancellable) {
                            gate.await()
                        }
                        listModelsReturnedCount++
                        result
                    },
                )
                val repo = XRayIndexRepository(
                    documentDao = InMemoryReaderDocumentDao(),
                    xrayDao = InMemoryXRayDao(),
                    sessionHistoryDao = InMemoryReadingSessionHistoryDao(),
                    credentialStore = store,
                    preferences = prefs,
                    llmClient = llm,
                    networkMonitor = net,
                    scheduler = RecordingXRaySchedulerPort(),
                    parseBookTextOnly = { null },
                    ioDispatcher = testDispatcher,
                )
                var state = ReaderUiState(
                    xrayState = XRayUiState(
                        hasApiKey = true,
                        isOnline = true,
                    ),
                )
                var storeAvailable = true
                val controller = XRayController(
                    scope = controllerScope,
                    preferences = prefs,
                    networkMonitor = net,
                    credentialStoreProvider = { if (storeAvailable) store else null },
                    repositoryProvider = { repo },
                    currentState = { state },
                    updateState = { transform -> state = transform(state) },
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                )
                controller.startObservingAfterCoreReady(MutableStateFlow(true))
                runCurrent()

                // 1. Replace key while loadAvailableModels() is in-flight
                controller.loadAvailableModels()
                runCurrent()
                assertTrue(currentStarted.isCompleted)
                assertTrue(state.xrayState.isLoadingModels)

                val firstGate = currentGate
                controller.updateConfigDraftKey("AIzaSySecondKey87654321")
                controller.saveApiKey()
                assertFalse(state.xrayState.isLoadingModels)
                runCurrent()
                assertTrue(state.xrayState.hasApiKey)

                firstGate.complete(listOf(XRayAvailableModel("gemini-stale-key-1", "Stale Key 1")))
                advanceUntilIdle()
                assertEquals(1, listModelsReturnedCount)
                assertTrue(state.xrayState.availableModels.isEmpty())
                assertFalse(state.xrayState.isLoadingModels)

                // 2. Clear key while loadAvailableModels() is in-flight
                currentStarted = CompletableDeferred()
                currentGate = CompletableDeferred()
                controller.loadAvailableModels(forceRefresh = true)
                runCurrent()
                assertTrue(currentStarted.isCompleted)
                assertTrue(state.xrayState.isLoadingModels)

                val secondGate = currentGate
                controller.clearApiKey()
                assertFalse(state.xrayState.isLoadingModels)
                runCurrent()
                assertFalse(state.xrayState.hasApiKey)

                secondGate.complete(listOf(XRayAvailableModel("gemini-stale-cleared", "Stale Cleared")))
                advanceUntilIdle()
                assertEquals(2, listModelsReturnedCount)
                assertTrue(state.xrayState.availableModels.isEmpty())
                assertFalse(state.xrayState.isLoadingModels)
                assertFalse(state.xrayState.hasApiKey)

                // 3. External hasKeyFlow=false while loadAvailableModels() is in-flight
                controller.updateConfigDraftKey("AIzaSyThirdKey11223344")
                controller.saveApiKey()
                advanceUntilIdle()
                assertTrue(state.xrayState.hasApiKey)

                currentStarted = CompletableDeferred()
                currentGate = CompletableDeferred()
                controller.loadAvailableModels(forceRefresh = true)
                runCurrent()
                assertTrue(currentStarted.isCompleted)
                assertTrue(state.xrayState.isLoadingModels)

                val thirdGate = currentGate
                store.clearGeminiApiKey()
                runCurrent()
                assertFalse(state.xrayState.hasApiKey)
                assertFalse(state.xrayState.isLoadingModels)

                thirdGate.complete(listOf(XRayAvailableModel("gemini-stale-flow", "Stale Flow")))
                advanceUntilIdle()
                assertEquals(3, listModelsReturnedCount)
                assertTrue(state.xrayState.availableModels.isEmpty())
                assertFalse(state.xrayState.isLoadingModels)

                // 4. Null credentialStoreProvider during saveApiKey() never leaves isLoadingModels wedged true
                store.setGeminiApiKey("AIzaSyFourthKey55667788")
                runCurrent()
                currentStarted = CompletableDeferred()
                currentGate = CompletableDeferred()
                controller.loadAvailableModels(forceRefresh = true)
                runCurrent()
                assertTrue(state.xrayState.isLoadingModels)

                storeAvailable = false
                controller.updateConfigDraftKey("AIzaSyFifthKey99001122")
                controller.saveApiKey()
                assertFalse(state.xrayState.isLoadingModels)
                currentGate.complete(emptyList())
                advanceUntilIdle()
                assertEquals(4, listModelsReturnedCount)
                assertFalse(state.xrayState.isLoadingModels)
                assertEquals(
                    XRayConfigTestStatus.Error("Credential store unavailable."),
                    state.xrayState.configTestStatus,
                )
            } finally {
                controllerScope.cancel()
            }
        }
    }

    @Test
    fun `XRayController handles thinking level, cellular isFullBook, initial 8-block prepare, and rolling top-ups`() {
        val tempDir = Files.createTempDirectory("xray_controller_rolling_test").toFile()
        val testDispatcher = StandardTestDispatcher()
        try {
            runTest(testDispatcher) {
                val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
                try {
                    val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                    store.setGeminiApiKey("AIzaSyRollingTestKey12345")
                    val prefs = InMemoryAppPreferences().apply {
                        setXRayAutoIndexOnWifi(true)
                    }
                    val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
                    val llm = FakeXRayLlmClient()
                    val docDao = InMemoryReaderDocumentDao()
                    val xrayDao = InMemoryXRayDao()
                    val sessionDao = InMemoryReadingSessionHistoryDao()
                    val scheduler = RecordingXRaySchedulerPort()

                    val epubFile = File(tempDir, "rolling_book.epub")
                    val chapters = (1..14).map { idx ->
                        val prose = (1..90).joinToString(" ") { "Chapter${idx}Word$it." }
                        "Chapter $idx" to "<html><body><h1>Chapter $idx</h1><p>$prose</p></body></html>"
                    }
                    ReaderTestFixtures.writeMinimalEpub(
                        dest = epubFile,
                        title = "Rolling Book",
                        chapters = chapters,
                    )
                    val book = ReaderDocumentEntity(
                        id = "book_rolling",
                        tabSlot = TabSlot.BOOKS.name,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "currently_reading",
                        title = "Rolling Book",
                        isDownloaded = true,
                        localContentPath = epubFile.absolutePath,
                    )
                    docDao.upsert(book)

                    val parsed = EpubParser.parse(
                        docId = book.id,
                        epubFile = epubFile,
                        assetCacheRootDir = File(tempDir, "assets"),
                        fallbackTitle = book.title,
                        fallbackAuthor = null,
                        extractImages = false,
                        parseCss = false,
                    ).document
                    val pages = parsed.blocks.indices.map { i ->
                        val start = parsed.blockStartOffsets[i]
                        val end = if (i + 1 < parsed.blocks.size) parsed.blockStartOffsets[i + 1] else parsed.totalChars
                        RenderedPage(
                            pageIndex = i,
                            items = emptyList(),
                            startCharOffset = start,
                            endCharOffset = end,
                            activeChapterTitle = null,
                            isFinalPage = i == parsed.blocks.lastIndex,
                            contentBottomPx = 100,
                        )
                    }
                    val paginated = PaginatedDocument(
                        docId = book.id,
                        pages = pages,
                        totalChars = parsed.totalChars,
                        layoutMetrics = PageLayoutMetrics(
                            dualPane = false,
                            outerHorizontalMarginPx = 20,
                            outerVerticalMarginPx = 20,
                            centerGutterPx = 0,
                            paneWidthPx = 440,
                            outerBottomMarginPx = 20,
                        ),
                    )

                    val repo = XRayIndexRepository(
                        documentDao = docDao,
                        xrayDao = xrayDao,
                        sessionHistoryDao = sessionDao,
                        credentialStore = store,
                        preferences = prefs,
                        llmClient = llm,
                        networkMonitor = net,
                        scheduler = scheduler,
                        parseBookTextOnly = { parsed },
                        ioDispatcher = testDispatcher,
                    )

                    var state = ReaderUiState(
                        route = AppRoute.Reader(book.id),
                        activeDoc = book,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentReaderPage = 0,
                        xrayState = XRayUiState(
                            hasApiKey = true,
                            modelId = "gemini-4-carbon",
                            isOnline = true,
                        ),
                    )
                    val controller = XRayController(
                        scope = controllerScope,
                        preferences = prefs,
                        networkMonitor = net,
                        credentialStoreProvider = { store },
                        repositoryProvider = { repo },
                        currentState = { state },
                        updateState = { transform -> state = transform(state) },
                        ioDispatcher = testDispatcher,
                        defaultDispatcher = testDispatcher,
                    )
                    controller.startObservingAfterCoreReady(MutableStateFlow(true))
                    runCurrent()

                    // 1. selectThinkingLevel updates prefs + passes thinkingLevel to testConnection for custom Select model
                    assertTrue(controller.selectModelId("gemini-4-carbon"))
                    controller.selectThinkingLevel(XRayThinkingLevel.HIGH)
                    assertEquals(XRayThinkingLevel.HIGH, prefs.xrayThinkingLevelFlow.value)
                    assertEquals(XRayThinkingLevel.HIGH, state.xrayState.thinkingLevel)
                    controller.testApiKey()
                    advanceUntilIdle()
                    assertEquals(listOf(XRayThinkingLevel.HIGH), llm.observedThinkingLevels)

                    // 2. Cellular prompt preserves isFullBook = false vs true
                    controller.prepareOrResumeXRay(book.id)
                    assertEquals(book.id, state.xrayState.cellularConfirmDocId)
                    assertFalse(state.xrayState.cellularConfirmIsFullBook)
                    controller.confirmCellular(book.id, allowCellular = true)
                    advanceUntilIdle()
                    val firstState = xrayDao.getBookState(book.id)!!
                    assertEquals(8, firstState.targetBlocks)
                    assertTrue(firstState.requestedOnCellular)

                    // Run initial 8-block window to READY
                    repo.processPendingBooks()
                    advanceUntilIdle()
                    val readyWindow = xrayDao.getBookState(book.id)!!
                    assertEquals(XRayBookIndexStatus.READY, readyWindow.resolvedStatus)
                    assertEquals(8, readyWindow.completedBlocks)
                    assertEquals(14, readyWindow.totalBlocks)
                    assertEquals(8, readyWindow.targetBlocks)

                    // 3. Auto-top-up triggers when reader advances within 3 blocks of completedBlocks (even after initial auto-index ran)
                    net.setState(isConnected = true, isUnmeteredWifi = true)
                    controller.clearBookXRay(book.id)
                    advanceUntilIdle()
                    controller.maybeCheckAutoIndex(book.id, 130_000L, 0.05f)
                    advanceUntilIdle()
                    repo.processPendingBooks()
                    advanceUntilIdle()
                    assertEquals(8, xrayDao.getBookState(book.id)?.completedBlocks)

                    // Advance reader to block 6 (within 3 blocks of 8) -> triggers rolling top-up!
                    val block6Start = xrayDao.getBlocks(book.id)[6].startCharOffset
                    val pageNearBlock6 = pages.indexOfFirst { it.startCharOffset >= block6Start }.coerceAtLeast(0)
                    state = state.copy(currentReaderPage = pageNearBlock6)
                    controller.maybeCheckAutoIndex(book.id, 135_000L, 0.45f)
                    advanceUntilIdle()
                    val toppedUpState = xrayDao.getBookState(book.id)!!
                    assertEquals(XRayBookIndexStatus.QUEUED, toppedUpState.resolvedStatus)
                    assertNull(toppedUpState.targetBlocks) // 6 + 8 >= 14 -> expands to full book

                    // 4. Reset to partial 8/14 and verify cellular confirm preserves isFullBook = true when Index Full Book tapped on metered network
                    controller.clearBookXRay(book.id)
                    advanceUntilIdle()
                    state = state.copy(currentReaderPage = 0)
                    net.setState(isConnected = true, isUnmeteredWifi = false)
                    controller.prepareOrResumeXRay(book.id, allowCellular = false)
                    advanceUntilIdle()
                    net.setState(isConnected = true, isUnmeteredWifi = true)
                    repo.processPendingBooks()
                    advanceUntilIdle()
                    assertEquals(8, xrayDao.getBookState(book.id)?.completedBlocks)

                    // Switch to metered (requestedOnCellular == false) and tap Index Full Book
                    net.setState(isConnected = true, isUnmeteredWifi = false)
                    controller.indexFullBook(book.id)
                    assertEquals(book.id, state.xrayState.cellularConfirmDocId)
                    assertTrue(state.xrayState.cellularConfirmIsFullBook)
                    controller.confirmCellular(book.id, allowCellular = true)
                    advanceUntilIdle()
                    val fullQueued = xrayDao.getBookState(book.id)!!
                    assertEquals(XRayBookIndexStatus.QUEUED, fullQueued.resolvedStatus)
                    assertNull(fullQueued.targetBlocks)
                    assertTrue(fullQueued.requestedOnCellular)

                    // 5. Manually prepared rolling-window book tops up on openXRay even when autoIndexOnWifi = false
                    controller.clearBookXRay(book.id)
                    advanceUntilIdle()
                    prefs.setXRayAutoIndexOnWifi(false)
                    state = state.copy(currentReaderPage = 0)
                    net.setState(isConnected = true, isUnmeteredWifi = true)
                    controller.prepareOrResumeXRay(book.id, allowCellular = false)
                    advanceUntilIdle()
                    repo.processPendingBooks()
                    advanceUntilIdle()
                    assertEquals(8, xrayDao.getBookState(book.id)?.completedBlocks)

                    state = state.copy(currentReaderPage = pageNearBlock6)
                    controller.openXRay(book.id)
                    advanceUntilIdle()
                    val openToppedUp = xrayDao.getBookState(book.id)!!
                    assertEquals(XRayBookIndexStatus.QUEUED, openToppedUp.resolvedStatus)
                    assertNull(openToppedUp.targetBlocks)
                } finally {
                    controllerScope.cancel()
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ReaderSessionController triggers rolling top-up immediately on resume and TOC jump while keeping 120s gate for unindexed books`() {
        val tempDir = Files.createTempDirectory("xray_session_rolling_topup_test").toFile()
        val testDispatcher = StandardTestDispatcher()
        try {
            runTest(testDispatcher) {
                val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
                try {
                    var now = 10_000L
                    val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                    store.setGeminiApiKey("AIzaSySessionRollingKey12345678")
                    val prefs = InMemoryAppPreferences().apply {
                        setXRayAutoIndexOnWifi(true)
                    }
                    val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                    val llm = FakeXRayLlmClient()
                    val docDao = InMemoryReaderDocumentDao()
                    val xrayDao = InMemoryXRayDao()
                    val sessionDao = InMemoryReadingSessionHistoryDao()
                    val outboxDao = InMemoryOutboxDao()
                    val scheduler = RecordingXRaySchedulerPort()

                    val epubFile = File(tempDir, "session_rolling_book.epub")
                    val chapters = (1..14).map { idx ->
                        val prose = (1..90).joinToString(" ") { "Chapter${idx}Word$it." }
                        "Chapter $idx" to "<html><body><h1>Chapter $idx</h1><p>$prose</p></body></html>"
                    }
                    ReaderTestFixtures.writeMinimalEpub(
                        dest = epubFile,
                        title = "Session Rolling Book",
                        chapters = chapters,
                    )
                    val book = ReaderDocumentEntity(
                        id = "book_sess_rolling",
                        tabSlot = TabSlot.BOOKS.name,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "currently_reading",
                        title = "Session Rolling Book",
                        isDownloaded = true,
                        localContentPath = epubFile.absolutePath,
                    )
                    docDao.upsert(book)

                    val parsed = EpubParser.parse(
                        docId = book.id,
                        epubFile = epubFile,
                        assetCacheRootDir = File(tempDir, "assets"),
                        fallbackTitle = book.title,
                        fallbackAuthor = null,
                        extractImages = false,
                        parseCss = false,
                    ).document
                    val pages = parsed.blocks.indices.map { i ->
                        val start = parsed.blockStartOffsets[i]
                        val end = if (i + 1 < parsed.blocks.size) parsed.blockStartOffsets[i + 1] else parsed.totalChars
                        RenderedPage(
                            pageIndex = i,
                            items = emptyList(),
                            startCharOffset = start,
                            endCharOffset = end,
                            activeChapterTitle = null,
                            isFinalPage = i == parsed.blocks.lastIndex,
                            contentBottomPx = 100,
                        )
                    }
                    val paginated = PaginatedDocument(
                        docId = book.id,
                        pages = pages,
                        totalChars = parsed.totalChars,
                        layoutMetrics = PageLayoutMetrics(
                            dualPane = false,
                            outerHorizontalMarginPx = 20,
                            outerVerticalMarginPx = 20,
                            centerGutterPx = 0,
                            paneWidthPx = 440,
                            outerBottomMarginPx = 20,
                        ),
                    )
                    val repo = XRayIndexRepository(
                        documentDao = docDao,
                        xrayDao = xrayDao,
                        sessionHistoryDao = sessionDao,
                        credentialStore = store,
                        preferences = prefs,
                        llmClient = llm,
                        networkMonitor = net,
                        scheduler = scheduler,
                        parseBookTextOnly = { parsed },
                        ioDispatcher = testDispatcher,
                    )
                    var state = ReaderUiState(
                        route = AppRoute.Reader(book.id),
                        activeDoc = book,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentReaderPage = 0,
                        xrayState = XRayUiState(hasApiKey = true, isOnline = true),
                    )
                    val xrayController = XRayController(
                        scope = controllerScope,
                        preferences = prefs,
                        networkMonitor = net,
                        credentialStoreProvider = { store },
                        repositoryProvider = { repo },
                        currentState = { state },
                        updateState = { transform -> state = transform(state) },
                        ioDispatcher = testDispatcher,
                        defaultDispatcher = testDispatcher,
                    )
                    xrayController.startObservingAfterCoreReady(MutableStateFlow(true))
                    runCurrent()

                    val harness = TestSyncHarness(
                        tempDir = tempDir,
                        ioDispatcher = testDispatcher,
                        preferences = prefs,
                        documentDao = docDao,
                        outboxDao = outboxDao,
                        booksBackend = FakeBooksBackend(capabilities = TEST_READWISE_BOOKS_CAPS),
                        nowMs = { now },
                    )
                    val tracker = ReadingSessionTracker(nowMs = { now })
                    val paceTracker = ReadingPaceTracker(nowMs = { now })
                    val sessionController = ReaderSessionController(
                        scope = controllerScope,
                        appScope = controllerScope,
                        preferences = prefs,
                        syncCoordinator = harness.syncCoordinator,
                        sessionTracker = tracker,
                        readingPaceTracker = paceTracker,
                        onAutoIndexThresholdMet = { docId, elapsedMs, progressDelta ->
                            xrayController.maybeCheckAutoIndex(docId, elapsedMs, progressDelta)
                        },
                    )

                    // 1. Brand-new NOT_INDEXED book: onPaginationDisplayed & TOC jump with elapsedMs=0, progressDelta=0f must NOT auto-index
                    sessionController.onDocumentOpened(
                        doc = book,
                        previousDoc = null,
                        wasInDocumentSession = false,
                        previousAnchoredProgress = 0f,
                    )
                    sessionController.onPaginationDisplayed(
                        parsedDocId = book.id,
                        activeDoc = book,
                        resolvedPage = 0,
                        spreadChars = 500,
                        state = state,
                    )
                    advanceUntilIdle()
                    assertNull("NOT_INDEXED book must NOT auto-index at 0s / 0%", xrayDao.getBookState(book.id))

                    // TOC jump on brand-new book with 0 elapsed time resets session delta to 0f -> still NOT auto-indexed
                    sessionController.onPageChanged(
                        doc = book,
                        previousPage = 0,
                        clampedPage = 10,
                        newProgress = 0.40f,
                        spreadChars = 500,
                        dualPane = false,
                        recordPaceSample = false,
                        isActivelyVisible = true,
                        forceJump = true,
                        currentCharOffset = pages[10].startCharOffset,
                    )
                    advanceUntilIdle()
                    assertNull("NOT_INDEXED book must NOT auto-index on instant TOC jump", xrayDao.getBookState(book.id))

                    // Crossing 120s threshold triggers initial 8-block rolling window
                    now += 130_000L
                    sessionController.onPageChanged(
                        doc = book,
                        previousPage = 10,
                        clampedPage = 11,
                        newProgress = 0.42f,
                        spreadChars = 500,
                        dualPane = false,
                        recordPaceSample = true,
                        isActivelyVisible = true,
                        currentCharOffset = pages[11].startCharOffset,
                    )
                    advanceUntilIdle()
                    // Re-seed clean 0..7 window so we can test resume + TOC jump to block 6
                    xrayController.clearBookXRay(book.id)
                    docDao.updateLocalProgress(book.id, 0f, now)
                    advanceUntilIdle()
                    repo.enqueueBookIndex(book.id, allowCellular = false, rollingFromCharOffset = 0)
                    repo.processPendingBooks()
                    advanceUntilIdle()
                    assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState(book.id)?.resolvedStatus)
                    assertEquals(8, xrayDao.getBookState(book.id)?.completedBlocks)
                    assertEquals(8, xrayDao.getBookState(book.id)?.targetBlocks)

                    val block6Start = xrayDao.getBlocks(book.id)[6].startCharOffset
                    val pageNearBlock6 = pages.indexOfFirst { it.startCharOffset >= block6Start }.coerceAtLeast(0)

                    // 2. Book resume at block 6 via onPaginationDisplayed with elapsedMs=0, progressDelta=0f MUST top up immediately!
                    sessionController.closeDocumentSessionAndFlush(book, progress = 0.42f)
                    state = state.copy(currentReaderPage = pageNearBlock6, anchoredProgress = 0.45f)
                    sessionController.onDocumentOpened(
                        doc = book.copy(readingProgress = 0.45f),
                        previousDoc = null,
                        wasInDocumentSession = false,
                        previousAnchoredProgress = 0f,
                    )
                    assertEquals(0L, tracker.activeSessionElapsedMs())
                    assertEquals(0f, tracker.activeSessionProgressDelta())
                    sessionController.onPaginationDisplayed(
                        parsedDocId = book.id,
                        activeDoc = book,
                        resolvedPage = pageNearBlock6,
                        spreadChars = 500,
                        state = state,
                    )
                    advanceUntilIdle()
                    val resumedTopUp = xrayDao.getBookState(book.id)!!
                    assertEquals(XRayBookIndexStatus.QUEUED, resumedTopUp.resolvedStatus)
                    assertNull(resumedTopUp.targetBlocks)

                    // 3. Reset to READY (8/14) at page 0, then TOC jump to block 6 (forceJump=true, elapsedMs=0, progressDelta=0f) MUST top up immediately!
                    xrayDao.updateBookProgress(
                        docId = book.id,
                        completedBlocks = 8,
                        status = XRayBookIndexStatus.READY.name,
                        targetBlocks = 8,
                        lastError = null,
                        updatedAtMs = now,
                    )
                    advanceUntilIdle()
                    xrayController.setAutoIndexOnWifi(true) // clears rollingTopUpAttempts for fresh check
                    sessionController.closeDocumentSessionAndFlush(book, progress = 0f)
                    state = state.copy(currentReaderPage = 0, anchoredProgress = 0f)
                    sessionController.onDocumentOpened(
                        doc = book.copy(readingProgress = 0f),
                        previousDoc = null,
                        wasInDocumentSession = false,
                        previousAnchoredProgress = 0f,
                    )
                    state = state.copy(currentReaderPage = pageNearBlock6, anchoredProgress = 0.45f)
                    sessionController.onPageChanged(
                        doc = book,
                        previousPage = 0,
                        clampedPage = pageNearBlock6,
                        newProgress = 0.45f,
                        spreadChars = 500,
                        dualPane = false,
                        recordPaceSample = false,
                        isActivelyVisible = true,
                        forceJump = true,
                        currentCharOffset = pages[pageNearBlock6].startCharOffset,
                    )
                    advanceUntilIdle()
                    val jumpedTopUp = xrayDao.getBookState(book.id)!!
                    assertEquals(XRayBookIndexStatus.QUEUED, jumpedTopUp.resolvedStatus)
                    assertNull(jumpedTopUp.targetBlocks)
                } finally {
                    controllerScope.cancel()
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `XRayController cancels tracked rollingTopUpJob on lifecycle tear-down and blocks cellular auto-index top-up`() {
        val tempDir = Files.createTempDirectory("xray_controller_topup_cancel_test").toFile()
        val testDispatcher = StandardTestDispatcher()
        try {
            runTest(testDispatcher) {
                val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
                try {
                    val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }
                    store.setGeminiApiKey("AIzaSyTopUpCancelKey1234567890A")
                    val prefs = InMemoryAppPreferences().apply {
                        setXRayAutoIndexOnWifi(true)
                    }
                    val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                    val baseDocDao = InMemoryReaderDocumentDao()
                    val baseXRayDao = InMemoryXRayDao()
                    val sessionDao = InMemoryReadingSessionHistoryDao()
                    val scheduler = RecordingXRaySchedulerPort()

                    var topUpDocGate: CompletableDeferred<Unit>? = null
                    var topUpDocStarted: CompletableDeferred<Unit>? = null
                    val docDao = object : ReaderDocumentDao by baseDocDao {
                        override suspend fun getById(id: String): ReaderDocumentEntity? {
                            topUpDocStarted?.complete(Unit)
                            topUpDocGate?.await()
                            return baseDocDao.getById(id)
                        }
                    }

                    val epubFile = File(tempDir, "cancel_rolling.epub")
                    val chapters = (1..14).map { idx ->
                        val prose = (1..90).joinToString(" ") { "Chapter${idx}Word$it." }
                        "Chapter $idx" to "<html><body><h1>Chapter $idx</h1><p>$prose</p></body></html>"
                    }
                    ReaderTestFixtures.writeMinimalEpub(
                        dest = epubFile,
                        title = "Cancel Rolling",
                        chapters = chapters,
                    )
                    val book = ReaderDocumentEntity(
                        id = "book_topup_cancel",
                        tabSlot = TabSlot.BOOKS.name,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "currently_reading",
                        title = "Cancel Rolling",
                        isDownloaded = true,
                        localContentPath = epubFile.absolutePath,
                    )
                    docDao.upsert(book)

                    val parsed = EpubParser.parse(
                        docId = book.id,
                        epubFile = epubFile,
                        assetCacheRootDir = File(tempDir, "assets"),
                        fallbackTitle = book.title,
                        fallbackAuthor = null,
                        extractImages = false,
                        parseCss = false,
                    ).document
                    val pages = parsed.blocks.indices.map { i ->
                        val start = parsed.blockStartOffsets[i]
                        val end = if (i + 1 < parsed.blocks.size) parsed.blockStartOffsets[i + 1] else parsed.totalChars
                        RenderedPage(
                            pageIndex = i,
                            items = emptyList(),
                            startCharOffset = start,
                            endCharOffset = end,
                            activeChapterTitle = null,
                            isFinalPage = i == parsed.blocks.lastIndex,
                            contentBottomPx = 100,
                        )
                    }
                    val paginated = PaginatedDocument(
                        docId = book.id,
                        pages = pages,
                        totalChars = parsed.totalChars,
                        layoutMetrics = PageLayoutMetrics(false, 20, 20, 0, 440, 20),
                    )
                    val repo = XRayIndexRepository(
                        documentDao = docDao,
                        xrayDao = baseXRayDao,
                        sessionHistoryDao = sessionDao,
                        credentialStore = store,
                        preferences = prefs,
                        llmClient = FakeXRayLlmClient(),
                        networkMonitor = net,
                        scheduler = scheduler,
                        parseBookTextOnly = { parsed },
                        ioDispatcher = testDispatcher,
                    )

                    // Prepare partial READY (8/14) with requestedOnCellular = true
                    repo.enqueueBookIndex(book.id, allowCellular = true, rollingFromCharOffset = 0)
                    repo.processPendingBooks()
                    val blocks = baseXRayDao.getBlocks(book.id)
                    val pageNearBlock6 = pages.indexOfFirst { it.startCharOffset >= blocks[6].startCharOffset }.coerceAtLeast(0)

                    var state = ReaderUiState(
                        route = AppRoute.Reader(book.id),
                        activeDoc = book,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentReaderPage = pageNearBlock6,
                        xrayState = XRayUiState(hasApiKey = true, isOnline = true),
                    )
                    val controller = XRayController(
                        scope = controllerScope,
                        preferences = prefs,
                        networkMonitor = net,
                        credentialStoreProvider = { store },
                        repositoryProvider = { repo },
                        currentState = { state },
                        updateState = { transform -> state = transform(state) },
                        ioDispatcher = testDispatcher,
                        defaultDispatcher = testDispatcher,
                    )
                    controller.startObservingAfterCoreReady(MutableStateFlow(true))
                    runCurrent()

                    // Metered cellular auto-index check must NOT top up even when requestedOnCellular == true
                    net.setState(isConnected = true, isUnmeteredWifi = false)
                    controller.maybeCheckAutoIndex(book.id, 150_000L, 0.05f)
                    advanceUntilIdle()
                    assertEquals(XRayBookIndexStatus.READY, baseXRayDao.getBookState(book.id)!!.resolvedStatus)
                    assertEquals(8, baseXRayDao.getBookState(book.id)!!.targetBlocks)

                    // Switch back to Wi-Fi and verify openXRay's rollingTopUpJob is cancelled by cancelActiveBookJobs()
                    net.setState(isConnected = true, isUnmeteredWifi = true)
                    topUpDocStarted = CompletableDeferred()
                    topUpDocGate = CompletableDeferred()
                    controller.openXRay(book.id)
                    runCurrent()
                    assertTrue(topUpDocStarted!!.isCompleted)

                    controller.cancelActiveBookJobs()
                    topUpDocGate!!.complete(Unit)
                    advanceUntilIdle()
                    assertEquals(
                        "Cancelled rollingTopUpJob must not transition READY -> QUEUED",
                        XRayBookIndexStatus.READY,
                        baseXRayDao.getBookState(book.id)!!.resolvedStatus,
                    )
                    assertEquals(8, baseXRayDao.getBookState(book.id)!!.targetBlocks)

                    // Also verify clearApiKey() cancels an in-flight rollingTopUpJob cleanly
                    topUpDocStarted = CompletableDeferred()
                    topUpDocGate = CompletableDeferred()
                    controller.openXRay(book.id)
                    runCurrent()
                    assertTrue(topUpDocStarted!!.isCompleted)

                    controller.clearApiKey()
                    topUpDocGate!!.complete(Unit)
                    advanceUntilIdle()
                    assertEquals(
                        "rollingTopUpJob cancelled by clearApiKey must not transition READY -> QUEUED",
                        XRayBookIndexStatus.READY,
                        baseXRayDao.getBookState(book.id)!!.resolvedStatus,
                    )
                    assertEquals(8, baseXRayDao.getBookState(book.id)!!.targetBlocks)
                } finally {
                    controllerScope.cancel()
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
