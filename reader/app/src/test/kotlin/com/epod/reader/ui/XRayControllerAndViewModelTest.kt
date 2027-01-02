package com.epod.reader.ui

import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.xray.XRayAvailableModel
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmEntityDelta
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayModelPresetKind
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayChunker
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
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
import kotlinx.coroutines.test.TestDispatcher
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.ui.reader.ReaderSessionController
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.WordLookupSheetState
import com.epod.reader.ui.state.XRayConfigTestStatus
import com.epod.reader.ui.state.XRayTab
import com.epod.reader.ui.state.XRayUiState
import com.epod.reader.ui.reader.isDocumentSessionRoute
import com.epod.reader.ui.xray.XRayController

@OptIn(ExperimentalCoroutinesApi::class)
class XRayControllerAndViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `SessionController pauses on XRay and WordLookup, records local sessions without remote support, and triggers auto-index`() {
        val tempDir = tempFolder.newFolder("xray_ui_session_test")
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
            val completedSessions = mutableListOf<com.epod.reader.data.prefs.CompletedBookSession>()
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
        val tempDir = tempFolder.newFolder("xray_vm_nav_test")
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
                val vm = harness.createReaderViewModel(
                    ioDispatcher = testDispatcher,
                    sessionTracker = ReadingSessionTracker(),
                    networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                )
                vm.openDocument(book)
                advanceUntilIdle()
                vm.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.parsedDocument)

                vm.readerActions.setReaderOverlayVisible(true)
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
                vm.xrayActions.openEntityCard(card)
                assertNotNull(vm.uiState.value.xrayState.selectedEntityCard)
                vm.navigateBack()
                assertNull(vm.uiState.value.xrayState.selectedEntityCard)
                assertEquals(AppRoute.XRay(book.id), vm.uiState.value.route)
                vm.navigateBack()
                assertEquals(AppRoute.Reader(book.id), vm.uiState.value.route)

                // Jump to footnote in chapter 2 so footnoteReturnAnchor is active
                val fnId = vm.uiState.value.parsedDocument!!.footnotes.keys.first()
                vm.readerActions.openFootnote(fnId)
                vm.readerActions.jumpToActiveFootnote()
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.footnoteReturnAnchor)

                // Long-press on word opens non-null WordLookupSheet while keeping footnoteReturnAnchor
                vm.xrayActions.onBookWordLongPressed(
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
        }
    }

    @Test
    fun `ReaderViewModel X-Ray config validates key, clears draftKey, opens keystore off-Main, cancels on clear, and pops to caller`() {
        val tempDir = tempFolder.newFolder("xray_vm_config_test")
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
                val offMainVm = harness.createReaderViewModel(
                    ioDispatcher = ioDispatcher,
                    defaultDispatcher = testDispatcher,
                    sessionTracker = ReadingSessionTracker(),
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

                val vm = harness.createReaderViewModel(
                    ioDispatcher = testDispatcher,
                    sessionTracker = ReadingSessionTracker(),
                    networkMonitor = net,
                    xrayCredentialStoreProvider = { store },
                    xrayIndexRepositoryProvider = { repo },
                )
                advanceUntilIdle()

                // #1 & #11: Invalid key char rejection without echoing key; valid save clears configDraftKey
                vm.openSettings()
                vm.openXRayConfig()
                assertEquals(AppRoute.XRayConfig(AppRoute.Settings), vm.uiState.value.route)

                vm.xrayActions.updateConfigDraftKey("AIzaSy\u200BBadKey")
                vm.xrayActions.saveApiKey()
                val errStatus = vm.uiState.value.xrayState.configTestStatus as XRayConfigTestStatus.Error
                assertFalse(errStatus.message.contains("AIzaSy"))
                assertFalse(errStatus.message.contains('\u200B'))
                assertFalse(vm.uiState.value.xrayState.hasApiKey)

                // Loading models before saving a key fails with clear guidance
                vm.xrayActions.updateConfigDraftKey("AIzaSyDraftOnlyKey")
                vm.xrayActions.loadAvailableModels()
                assertEquals(
                    "Save your API key first to load models.",
                    vm.uiState.value.xrayState.modelsLoadError,
                )
                assertEquals(0, listModelsCalls)

                vm.xrayActions.updateConfigDraftKey("AIzaSyValidKey_12345")
                vm.xrayActions.saveApiKey()
                advanceUntilIdle()
                assertTrue(vm.uiState.value.xrayState.hasApiKey)
                assertEquals("", vm.uiState.value.xrayState.configDraftKey)
                assertNull(vm.uiState.value.xrayState.modelsLoadError)

                // Load live models -> cached on repeat call -> selecting model updates summary -> key change invalidates cache
                vm.xrayActions.loadAvailableModels()
                advanceUntilIdle()
                assertEquals(2, vm.uiState.value.xrayState.availableModels.size)
                assertEquals(1, listModelsCalls)
                vm.xrayActions.loadAvailableModels()
                advanceUntilIdle()
                assertEquals(1, listModelsCalls)

                assertTrue(vm.xrayActions.selectModelId("gemini-3.1-pro-preview"))
                assertEquals("gemini-3.1-pro-preview", vm.uiState.value.xrayState.modelId)
                assertEquals("gemini-3.1-pro-preview", vm.uiState.value.xrayState.formatConfigSummary())

                // Test API key surfaces resolved modelVersion as "Verified · <modelVersion>"
                vm.xrayActions.testApiKey()
                advanceUntilIdle()
                assertEquals(
                    XRayConfigTestStatus.Success("Verified \u00B7 gemini-3.1-pro-preview"),
                    vm.uiState.value.xrayState.configTestStatus,
                )

                vm.xrayActions.updateConfigDraftKey("AIzaSyReplacedKey_67890")
                vm.xrayActions.saveApiKey()
                advanceUntilIdle()
                assertTrue(vm.uiState.value.xrayState.availableModels.isEmpty())

                // #11 & #13: Back from XRayConfig clears draft key, resets status, and returns to exact caller route
                vm.xrayActions.updateConfigDraftKey("temp_draft")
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
                vm.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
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
                vm.readerActions.nextReaderPage()
                advanceUntilIdle()
                vm.openXRay(book.id)
                advanceUntilIdle()
                assertNotNull(vm.uiState.value.xrayState.recapSnapshot)
                assertTrue(vm.uiState.value.xrayState.recapSnapshot!!.leftPageStartCharOffset > 0)
                vm.xrayActions.refineCurrentChapterRecap()
                advanceUntilIdle()
                assertTrue(vm.uiState.value.xrayState.isRefiningCurrentChapter)

                vm.xrayActions.clearApiKey()
                advanceUntilIdle()
                assertFalse(vm.uiState.value.xrayState.hasApiKey)
                assertFalse(vm.uiState.value.xrayState.isRefiningCurrentChapter)
                assertEquals(XRayBookIndexStatus.PAUSED, xrayDao.getBookState(book.id)?.resolvedStatus)
            }
        } finally {
            Dispatchers.resetMain()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun `ReaderViewModel X-Ray handles contentHash staleness, dual-pane chapter anchor, refinement scoping, volume keys, and Books disconnect`() {
        val tempDir = tempFolder.newFolder("xray_vm_full_test")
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

                val vm = harness.createReaderViewModel(
                    ioDispatcher = testDispatcher,
                    sessionTracker = ReadingSessionTracker(),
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
                vm.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                vm.openXRay(bookA.id)
                advanceUntilIdle()

                assertTrue(vm.uiState.value.xrayState.recapSnapshot?.isStale == true)
                assertTrue(vm.uiState.value.xrayState.visibleEntities.isEmpty())

                vm.xrayActions.prepareOrResumeXRay(bookA.id, allowCellular = false)
                advanceUntilIdle()
                repo.processPendingBooks()
                advanceUntilIdle()
                val v2Hash = xrayDao.getBookState(bookA.id)!!.contentHash
                assertNotEquals(v1Hash, v2Hash)
                assertFalse(vm.uiState.value.xrayState.recapSnapshot?.isStale ?: true)

                // #7: Dual-pane spread across Chapter 1 -> Chapter 2 anchors strictly to left page start (< right page!)
                vm.navigateBack() // back to Reader
                vm.appearanceActions.setDualPane(true)
                vm.readerActions.paginateReaderViewport(1200, 700, 1.5f, 1.5f, 84)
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
                vm.readerActions.goToReaderPage(leftPageInCh1)
                advanceUntilIdle()
                val expectedLeftAnchor = vm.uiState.value.paginatedDocument!!.pages[leftPageInCh1].startCharOffset
                vm.openXRay(bookA.id)
                advanceUntilIdle()
                refineCalls.clear()
                vm.xrayActions.refineCurrentChapterRecap()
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
                vm.readerActions.nextReaderPage()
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
                vm.xrayActions.refineCurrentChapterRecap()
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
                vm.appearanceActions.setDualPane(false)
                vm.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
                advanceUntilIdle()
                val bBlocks = xrayDao.getBlocks(bookB.id)
                assertTrue("Expected >= 2 blocks for TOC-less Book B, got ${bBlocks.size}", bBlocks.size >= 2)
                val bBlock1Start = bBlocks[1].startCharOffset
                val bPageInBlock1 = vm.uiState.value.paginatedDocument!!.pages.indexOfFirst {
                    it.startCharOffset > bBlock1Start
                }.coerceAtLeast(1)
                vm.readerActions.goToReaderPage(bPageInBlock1)
                advanceUntilIdle()
                vm.openXRay(bookB.id)
                advanceUntilIdle()
                useBookAGate = false
                refineCalls.clear()
                vm.xrayActions.refineCurrentChapterRecap()
                advanceUntilIdle()
                assertEquals(1, refineCalls.size)
                assertFalse(
                    "TOC-less refinement must not fall back to offset 0",
                    refineCalls.first().second.contains("BookBPartOneText"),
                )
                assertTrue(refineCalls.first().second.contains("BookBPartTwoText"))

                // Volume-key paging on AppRoute.XRay (Recap + Index)
                vm.xrayActions.setRecapTotalPages(3)
                assertTrue(vm.onVolumeDownPressed())
                assertEquals(1, vm.uiState.value.xrayState.recapPage)
                assertTrue(vm.onVolumeUpPressed())
                assertEquals(0, vm.uiState.value.xrayState.recapPage)
                vm.xrayActions.selectXRayTab(XRayTab.INDEX)
                vm.xrayActions.setIndexTotalPages(2)
                assertTrue(vm.onVolumeDownPressed())
                assertEquals(1, vm.uiState.value.xrayState.indexPage)

                // Disconnect Books tab clears X-Ray state and returns to Home
                vm.accountActions.disconnectTab(TabSlot.BOOKS)
                advanceUntilIdle()
                assertEquals(AppRoute.Home, vm.uiState.value.route)
                assertTrue(vm.uiState.value.xrayState.bookStatesByDocId.isEmpty())
                assertNull(vm.uiState.value.xrayState.recapSnapshot)
                assertTrue(vm.uiState.value.xrayState.visibleEntities.isEmpty())
                assertNull(xrayDao.getBookState(bookA.id))
            }
        } finally {
            Dispatchers.resetMain()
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

    private data class RollingXRayFixture(
        val book: ReaderDocumentEntity,
        val parsed: ParsedDocument,
        val paginated: PaginatedDocument,
        val repo: XRayIndexRepository,
        val baseXRayDao: InMemoryXRayDao,
        val scheduler: RecordingXRaySchedulerPort,
    )

    private fun createRollingXRayFixture(
        tempDir: File,
        testDispatcher: TestDispatcher,
        store: AndroidXRayCredentialStore,
        prefs: InMemoryAppPreferences,
        net: FakeNetworkMonitor,
        llm: FakeXRayLlmClient = FakeXRayLlmClient(),
        docDao: ReaderDocumentDao,
        baseDocDao: InMemoryReaderDocumentDao,
    ): RollingXRayFixture {
        val epubFile = File(tempDir, "rolling_book.epub")
        val chapters = (1..14).map { idx ->
            val prose = (1..90).joinToString(" ") { "Chapter${idx}Word$it." }
            "Chapter $idx" to "<html><body><h1>Chapter $idx</h1><p>$prose</p></body></html>"
        }
        ReaderTestFixtures.writeMinimalEpub(dest = epubFile, title = "Rolling Book", chapters = chapters)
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
        kotlinx.coroutines.runBlocking { baseDocDao.upsert(book) }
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
            RenderedPage(i, emptyList(), start, end, null, i == parsed.blocks.lastIndex, 100)
        }
        val paginated = PaginatedDocument(
            docId = book.id,
            pages = pages,
            totalChars = parsed.totalChars,
            layoutMetrics = PageLayoutMetrics(false, 20, 20, 0, 440, 20),
        )
        val baseXRayDao = InMemoryXRayDao()
        val scheduler = RecordingXRaySchedulerPort()
        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = baseXRayDao,
            sessionHistoryDao = InMemoryReadingSessionHistoryDao(),
            credentialStore = store,
            preferences = prefs,
            llmClient = llm,
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { parsed },
            ioDispatcher = testDispatcher,
        )
        return RollingXRayFixture(book, parsed, paginated, repo, baseXRayDao, scheduler)
    }

    @Test
    fun `XRayController wires thinking level, cellular confirm isFullBook flag, and auto-index trigger`() {
        val tempDir = tempFolder.newFolder("xray_controller_wiring_test")
        val testDispatcher = StandardTestDispatcher()
        try {
            runTest(testDispatcher) {
                val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
                try {
                    val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }.apply {
                        setGeminiApiKey("AIzaSyRollingTestKey12345")
                    }
                    val prefs = InMemoryAppPreferences().apply { setXRayAutoIndexOnWifi(true) }
                    val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
                    val llm = FakeXRayLlmClient()
                    val docDao = InMemoryReaderDocumentDao()
                    val fx = createRollingXRayFixture(tempDir, testDispatcher, store, prefs, net, llm, docDao, docDao)
                    var state = ReaderUiState(
                        route = AppRoute.Reader(fx.book.id),
                        activeDoc = fx.book,
                        parsedDocument = fx.parsed,
                        paginatedDocument = fx.paginated,
                        currentReaderPage = 0,
                        xrayState = XRayUiState(hasApiKey = true, modelId = "gemini-4-carbon", isOnline = true),
                    )
                    val controller = XRayController(
                        scope = controllerScope,
                        preferences = prefs,
                        networkMonitor = net,
                        credentialStoreProvider = { store },
                        repositoryProvider = { fx.repo },
                        currentState = { state },
                        updateState = { state = it(state) },
                        ioDispatcher = testDispatcher,
                        defaultDispatcher = testDispatcher,
                    )
                    controller.startObservingAfterCoreReady(MutableStateFlow(true))
                    runCurrent()

                    assertTrue(controller.selectModelId("gemini-4-carbon"))
                    controller.selectThinkingLevel(XRayThinkingLevel.HIGH)
                    assertEquals(XRayThinkingLevel.HIGH, prefs.xrayThinkingLevelFlow.value)
                    controller.testApiKey()
                    advanceUntilIdle()
                    assertEquals(listOf(XRayThinkingLevel.HIGH), llm.observedThinkingLevels)

                    // Cellular confirm preserves isFullBook = false vs true
                    controller.prepareOrResumeXRay(fx.book.id)
                    assertEquals(fx.book.id, state.xrayState.cellularConfirmDocId)
                    assertFalse(state.xrayState.cellularConfirmIsFullBook)
                    controller.dismissCellularConfirm()
                    controller.indexFullBook(fx.book.id)
                    assertTrue(state.xrayState.cellularConfirmIsFullBook)
                    controller.confirmCellular(fx.book.id, allowCellular = true)
                    advanceUntilIdle()
                    assertNull(fx.baseXRayDao.getBookState(fx.book.id)!!.targetBlocks)

                    // Auto-index trigger on Wi-Fi queues book via repository
                    controller.clearBookXRay(fx.book.id)
                    advanceUntilIdle()
                    net.setState(isConnected = true, isUnmeteredWifi = true)
                    controller.maybeCheckAutoIndex(fx.book.id, 130_000L, 0.05f)
                    advanceUntilIdle()
                    assertNotNull(fx.baseXRayDao.getBookState(fx.book.id))
                } finally {
                    controllerScope.cancel()
                }
            }
        } finally {
        }
    }

    @Test
    fun `XRayController cancels tracked rollingTopUpJob on lifecycle tear-down and clearApiKey`() {
        val tempDir = tempFolder.newFolder("xray_controller_topup_cancel_test")
        val testDispatcher = StandardTestDispatcher()
        try {
            runTest(testDispatcher) {
                val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
                try {
                    val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }.apply {
                        setGeminiApiKey("AIzaSyTopUpCancelKey1234567890A")
                    }
                    val prefs = InMemoryAppPreferences().apply { setXRayAutoIndexOnWifi(true) }
                    val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                    val baseDocDao = InMemoryReaderDocumentDao()
                    var topUpDocGate: CompletableDeferred<Unit>? = null
                    var topUpDocStarted: CompletableDeferred<Unit>? = null
                    val docDao = object : ReaderDocumentDao by baseDocDao {
                        override suspend fun getById(id: String): ReaderDocumentEntity? {
                            topUpDocStarted?.complete(Unit)
                            topUpDocGate?.await()
                            return baseDocDao.getById(id)
                        }
                    }
                    val fx = createRollingXRayFixture(tempDir, testDispatcher, store, prefs, net, docDao = docDao, baseDocDao = baseDocDao)
                    fx.repo.enqueueBookIndex(fx.book.id, allowCellular = true, rollingFromCharOffset = 0)
                    fx.repo.processPendingBooks()
                    val blocks = fx.baseXRayDao.getBlocks(fx.book.id)
                    val pageNearBlock6 = fx.paginated.pages.indexOfFirst { it.startCharOffset >= blocks[6].startCharOffset }.coerceAtLeast(0)

                    var state = ReaderUiState(
                        route = AppRoute.Reader(fx.book.id),
                        activeDoc = fx.book,
                        parsedDocument = fx.parsed,
                        paginatedDocument = fx.paginated,
                        currentReaderPage = pageNearBlock6,
                        xrayState = XRayUiState(hasApiKey = true, isOnline = true),
                    )
                    val controller = XRayController(
                        scope = controllerScope,
                        preferences = prefs,
                        networkMonitor = net,
                        credentialStoreProvider = { store },
                        repositoryProvider = { fx.repo },
                        currentState = { state },
                        updateState = { state = it(state) },
                        ioDispatcher = testDispatcher,
                        defaultDispatcher = testDispatcher,
                    )
                    controller.startObservingAfterCoreReady(MutableStateFlow(true))
                    runCurrent()

                    topUpDocStarted = CompletableDeferred()
                    topUpDocGate = CompletableDeferred()
                    controller.openXRay(fx.book.id)
                    runCurrent()
                    assertTrue(topUpDocStarted!!.isCompleted)
                    controller.cancelActiveBookJobs()
                    topUpDocGate!!.complete(Unit)
                    advanceUntilIdle()
                    assertEquals(XRayBookIndexStatus.READY, fx.baseXRayDao.getBookState(fx.book.id)!!.resolvedStatus)
                    assertEquals(8, fx.baseXRayDao.getBookState(fx.book.id)!!.targetBlocks)

                    topUpDocStarted = CompletableDeferred()
                    topUpDocGate = CompletableDeferred()
                    controller.openXRay(fx.book.id)
                    runCurrent()
                    assertTrue(topUpDocStarted!!.isCompleted)
                    controller.clearApiKey()
                    topUpDocGate!!.complete(Unit)
                    advanceUntilIdle()
                    assertEquals(XRayBookIndexStatus.READY, fx.baseXRayDao.getBookState(fx.book.id)!!.resolvedStatus)
                    assertEquals(8, fx.baseXRayDao.getBookState(fx.book.id)!!.targetBlocks)
                } finally {
                    controllerScope.cancel()
                }
            }
        } finally {
        }
    }

    @Test
    fun `XRayController word long-press resolves in-world title plus surname via prior-mention co-occurrence`() {
        val testDispatcher = StandardTestDispatcher()
        runTest(testDispatcher) {
            val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            try {
                val ch1Prose = "Well. This is Thale Pavitar, Kol. He is the jari of the court of Yarrow—a role akin to a priest. " +
                    (1..90).joinToString(" ") { "CourtWord$it." }
                val ch2Prose = "The first was Jari Pavitar, swaggering just like when I met him at the prison. " +
                    (1..90).joinToString(" ") { "HallWord$it." }
                val blocks = listOf(
                    DocBlock.Heading(1, RichText.plain("Chapter 1")),
                    DocBlock.Paragraph(RichText.plain(ch1Prose)),
                    DocBlock.Heading(1, RichText.plain("Chapter 2")),
                    DocBlock.Paragraph(RichText.plain(ch2Prose)),
                )
                val parsed = ParsedDocument.create(
                    docId = "book_pavitar",
                    title = "Yarrow Court",
                    author = "Author",
                    blocks = blocks,
                    toc = listOf(TocEntry("Chapter 1", 0, 0), TocEntry("Chapter 2", 2, 0)),
                )
                val doc = ReaderDocumentEntity(
                    id = "book_pavitar",
                    tabSlot = TabSlot.BOOKS.name,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Yarrow Court",
                    author = "Author",
                    isDownloaded = true,
                    charCount = parsed.totalChars,
                )
                val docDao = InMemoryReaderDocumentDao().apply { upsertAll(listOf(doc)) }
                val xrayDao = InMemoryXRayDao()
                val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }.apply {
                    setGeminiApiKey("AIzaSyPavitarLookupKey1234567890")
                }
                val prefs = InMemoryAppPreferences()
                val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                var includeJariConcept = false
                val llm = FakeXRayLlmClient(
                    onIndexBlock = { blockIdx, _, _, _, _, _ ->
                        XRayLlmBlockResult(
                            blockSummary = "Summary $blockIdx.",
                            storySoFar = null,
                            entityDeltas = if (blockIdx == 0) {
                                buildList {
                                    if (includeJariConcept) {
                                        add(
                                            XRayLlmEntityDelta(
                                                entityId = "jari_concept",
                                                name = "Jari",
                                                category = XRayEntityCategory.CONCEPT,
                                                bioSnapshot = "Court priest role in Yarrow.",
                                                eventInBlock = "Mentioned as court office.",
                                            ),
                                        )
                                    }
                                    add(
                                        XRayLlmEntityDelta(
                                            entityId = "thale_pavitar",
                                            name = "Thale Pavitar",
                                            category = XRayEntityCategory.CHARACTER,
                                            aliases = listOf("Pavitar"),
                                            bioSnapshot = "Priest of the court of Yarrow.",
                                            eventInBlock = "Meets Kol at court.",
                                        ),
                                    )
                                }
                            } else {
                                emptyList()
                            },
                            aliasMerges = emptyList(),
                        )
                    },
                )
                val repo = XRayIndexRepository(
                    documentDao = docDao,
                    xrayDao = xrayDao,
                    sessionHistoryDao = InMemoryReadingSessionHistoryDao(),
                    credentialStore = store,
                    preferences = prefs,
                    llmClient = llm,
                    networkMonitor = net,
                    scheduler = RecordingXRaySchedulerPort(),
                    parseBookTextOnly = { parsed },
                    ioDispatcher = testDispatcher,
                )
                repo.enqueueBookIndex(doc.id, allowCellular = true, targetBlocks = 1)
                repo.processPendingBooks()

                val jariLocalStart = ch2Prose.indexOf("Jari")
                val jariGlobalOffset = parsed.globalCharOffset(3, jariLocalStart)
                val ch2Page = RenderedPage(0, emptyList(), parsed.blockStartOffsets[3], parsed.totalChars, "Chapter 2", true, 100)
                val paginated = PaginatedDocument(
                    docId = doc.id,
                    pages = listOf(ch2Page),
                    totalChars = parsed.totalChars,
                    layoutMetrics = PageLayoutMetrics(false, 20, 20, 0, 440, 20),
                )
                var state = ReaderUiState(
                    route = AppRoute.Reader(doc.id),
                    activeDoc = doc,
                    parsedDocument = parsed,
                    paginatedDocument = paginated,
                    currentReaderPage = 0,
                )
                val controller = XRayController(
                    scope = controllerScope,
                    preferences = prefs,
                    networkMonitor = net,
                    credentialStoreProvider = { store },
                    repositoryProvider = { repo },
                    currentState = { state },
                    updateState = { state = it(state) },
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                )

                controller.onBookWordLongPressed(
                    PageWordHit("Jari", "Jari Pavitar", 3, jariLocalStart, jariLocalStart + 4, jariGlobalOffset),
                )
                advanceUntilIdle()

                val sheet = state.wordLookupSheet
                assertNotNull(sheet)
                assertEquals("thale_pavitar", sheet!!.matchedEntity?.entityId)
                assertEquals("Thale Pavitar", sheet.matchedEntity?.canonicalName)
                assertEquals(listOf("thale_pavitar"), sheet.matchedEntities.map { it.entityId })

                // When both Jari (Concept) and Thale Pavitar (without "jari" in bio) exist, both populate matchedEntities
                includeJariConcept = true
                repo.enqueueBookIndex(doc.id, allowCellular = true, forceReindex = true, targetBlocks = 1)
                repo.processPendingBooks()
                controller.onBookWordLongPressed(
                    PageWordHit("Jari", "Jari Pavitar", 3, jariLocalStart, jariLocalStart + 4, jariGlobalOffset),
                )
                advanceUntilIdle()
                val multiSheet = state.wordLookupSheet
                assertNotNull(multiSheet)
                assertEquals("jari_concept", multiSheet!!.matchedEntity?.entityId)
                assertEquals(listOf("jari_concept", "thale_pavitar"), multiSheet.matchedEntities.map { it.entityId })
            } finally {
                controllerScope.cancel()
            }
        }
    }

    @Test
    fun `metered network propagates isUnmeteredWifi false and prepareOrResumeXRay allowCellular true upgrades queued rolling and full books preserving targetBlocks`() {
        val tempDir = tempFolder.newFolder("xray_metered_wifi_test")
        val testDispatcher = StandardTestDispatcher()
        runTest(testDispatcher) {
            val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            try {
                val store = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }.apply {
                    setGeminiApiKey("AIzaSyMeteredWifiKey1234567890")
                }
                val prefs = InMemoryAppPreferences()
                val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
                val docDao = InMemoryReaderDocumentDao()
                val fx = createRollingXRayFixture(tempDir, testDispatcher, store, prefs, net, docDao = docDao, baseDocDao = docDao)
                var state = ReaderUiState(
                    route = AppRoute.Reader(fx.book.id),
                    activeDoc = fx.book,
                    parsedDocument = fx.parsed,
                    paginatedDocument = fx.paginated,
                    currentReaderPage = 0,
                    xrayState = XRayUiState(hasApiKey = true, isOnline = true, isUnmeteredWifi = true),
                )
                val controller = XRayController(
                    scope = controllerScope,
                    preferences = prefs,
                    networkMonitor = net,
                    credentialStoreProvider = { store },
                    repositoryProvider = { fx.repo },
                    currentState = { state },
                    updateState = { state = it(state) },
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                )
                controller.startObservingAfterCoreReady(MutableStateFlow(true))
                runCurrent()

                // Metered network propagates isUnmeteredWifi = false to XRayUiState
                assertTrue(state.xrayState.isOnline)
                assertFalse(state.xrayState.isUnmeteredWifi)

                // openXRay also reflects metered network state
                controller.openXRay(fx.book.id)
                advanceUntilIdle()
                assertTrue(state.xrayState.isOnline)
                assertFalse(state.xrayState.isUnmeteredWifi)

                // prepareOrResumeXRay without explicit allowCellular prompts confirmation on metered network
                controller.prepareOrResumeXRay(fx.book.id)
                assertEquals(fx.book.id, state.xrayState.cellularConfirmDocId)
                assertFalse(state.xrayState.cellularConfirmIsFullBook)

                // Queuing Wi-Fi Only stores requestedOnCellular = false and schedules unmetered job
                controller.confirmCellular(fx.book.id, allowCellular = false)
                advanceUntilIdle()
                val queuedRolling = fx.baseXRayDao.getBookState(fx.book.id)!!
                assertEquals(XRayBookIndexStatus.QUEUED, queuedRolling.resolvedStatus)
                assertFalse(queuedRolling.requestedOnCellular)
                assertEquals(8, queuedRolling.targetBlocks)
                assertTrue(fx.scheduler.scheduleCalls.last().requiresUnmetered)

                // Upgrading rolling-window queued book with allowCellular = true sets requestedOnCellular = true,
                // reschedules with requiresUnmetered = false, and preserves targetBlocks = 8
                controller.prepareOrResumeXRay(fx.book.id, allowCellular = true)
                advanceUntilIdle()
                val upgradedRolling = fx.baseXRayDao.getBookState(fx.book.id)!!
                assertEquals(XRayBookIndexStatus.QUEUED, upgradedRolling.resolvedStatus)
                assertTrue(upgradedRolling.requestedOnCellular)
                assertEquals(8, upgradedRolling.targetBlocks)
                assertFalse(fx.scheduler.scheduleCalls.last().requiresUnmetered)

                // Reset and queue full-book on Wi-Fi Only (targetBlocks == null, requestedOnCellular = false),
                // then upgrade via prepareOrResumeXRay(allowCellular = true) and verify targetBlocks remains null
                controller.clearBookXRay(fx.book.id)
                advanceUntilIdle()
                controller.indexFullBook(fx.book.id, allowCellular = false)
                advanceUntilIdle()
                val queuedFull = fx.baseXRayDao.getBookState(fx.book.id)!!
                assertEquals(XRayBookIndexStatus.QUEUED, queuedFull.resolvedStatus)
                assertFalse(queuedFull.requestedOnCellular)
                assertNull(queuedFull.targetBlocks)
                assertTrue(fx.scheduler.scheduleCalls.last().requiresUnmetered)

                controller.prepareOrResumeXRay(fx.book.id, allowCellular = true)
                advanceUntilIdle()
                val upgradedFull = fx.baseXRayDao.getBookState(fx.book.id)!!
                assertEquals(XRayBookIndexStatus.QUEUED, upgradedFull.resolvedStatus)
                assertTrue(upgradedFull.requestedOnCellular)
                assertNull(upgradedFull.targetBlocks)
                assertFalse(fx.scheduler.scheduleCalls.last().requiresUnmetered)
            } finally {
                controllerScope.cancel()
            }
        }
    }
}
