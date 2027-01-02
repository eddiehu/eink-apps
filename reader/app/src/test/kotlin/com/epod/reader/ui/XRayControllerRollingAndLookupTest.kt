package com.epod.reader.ui

import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmEntityDelta
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.testutil.FakeXRayLlmClient
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.InMemoryReadingSessionHistoryDao
import com.epod.reader.testutil.InMemoryXRayDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.RecordingXRaySchedulerPort
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.XRayUiState
import com.epod.reader.ui.xray.XRayController

@OptIn(ExperimentalCoroutinesApi::class)
class XRayControllerRollingAndLookupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
