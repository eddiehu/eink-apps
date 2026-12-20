package com.epod.reader.ui

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.data.BookStatus
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.XRayBlockSummary
import com.epod.reader.data.XRayBookIndexStatus
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.data.XRayCacheStats
import com.epod.reader.data.XRayEntityCard
import com.epod.reader.data.XRayEntityCategory
import com.epod.reader.data.XRayEntityTimelineEntry
import com.epod.reader.data.XRayMentionExcerpt
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.data.XRayModelPresetKind
import com.epod.reader.data.XRayRecapSnapshot
import com.epod.reader.data.XRaySessionRecapRange
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.RichText
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.isReaderSwipeBackEnabled
import com.epod.reader.resolveReaderMuditaDisplayMode
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.PaginatedLongPressHit
import com.epod.reader.ui.screens.READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
import com.epod.reader.ui.screens.READER_SETTINGS_GAP_COUNT
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import com.epod.reader.ui.screens.SettingsScreen
import com.epod.reader.ui.screens.WordLookupSheet
import com.epod.reader.ui.screens.XRayConfigScreen
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.previewSampleXRayState
import com.epod.reader.ui.screens.resolvePaginatedReaderLongPressHit
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class XRayUiInteractionTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `XRayConfigScreen supports key entry, save, test, model presets, custom validation, and clear confirmation`() {
        var apiKeyInput by mutableStateOf("")
        var savedKeyCalled = 0
        var clearedKeyCalled = 0
        var testKeyCalled = 0
        var modelId by mutableStateOf(XRayModelCatalog.FLASH_MODEL_ID)
        var autoWifi by mutableStateOf(false)
        var testStatus by mutableStateOf<XRayConfigTestStatus>(XRayConfigTestStatus.Idle)
        var clearedAllCalled = 0
        val appliedCustom = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                XRayConfigScreen(
                    hasApiKey = false,
                    apiKeyInput = apiKeyInput,
                    modelId = modelId,
                    autoIndexOnWifi = autoWifi,
                    testStatus = testStatus,
                    cacheStats = XRayCacheStats(2, 1, 16, 40, 24_576L),
                    isClearingAllData = false,
                    onApiKeyInputChanged = { apiKeyInput = it },
                    onSaveApiKey = {
                        savedKeyCalled++
                        testStatus = XRayConfigTestStatus.Success("API key saved")
                    },
                    onClearApiKey = {
                        clearedKeyCalled++
                        apiKeyInput = ""
                    },
                    onTestApiKey = {
                        testKeyCalled++
                        testStatus = XRayConfigTestStatus.Success("Connection verified")
                    },
                    onSelectModelPreset = { preset ->
                        modelId = when (preset) {
                            XRayModelPresetKind.FLASH -> XRayModelCatalog.FLASH_MODEL_ID
                            XRayModelPresetKind.PRO -> XRayModelCatalog.PRO_MODEL_ID
                            XRayModelPresetKind.CUSTOM -> modelId
                        }
                    },
                    onApplyCustomModelId = { custom ->
                        appliedCustom += custom
                        modelId = custom
                        true
                    },
                    onSetAutoIndexOnWifi = { autoWifi = it },
                    onClearAllData = { clearedAllCalled++ },
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Gemini API Key").performTextInput("AIzaTestKey1234567890")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals(1, savedKeyCalled)
        composeRule.onNodeWithText("API key saved").assertIsDisplayed()

        composeRule.onNodeWithText("Test Key").performClick()
        assertEquals(1, testKeyCalled)
        composeRule.onNodeWithText("Connection verified").assertIsDisplayed()

        composeRule.onNodeWithText("Pro").performClick()
        assertEquals(XRayModelCatalog.PRO_MODEL_ID, modelId)

        composeRule.onNodeWithText("Custom").performClick()
        composeRule.onNodeWithContentDescription("Custom Gemini model ID").performTextInput("../bad")
        composeRule.onNodeWithText("Apply").performClick()
        assertTrue(appliedCustom.isEmpty())
        composeRule.onNodeWithText("Invalid model ID (1–64 chars: a-z, 0-9, ., _, -).").assertIsDisplayed()

        composeRule.onNodeWithText("Clear All X-Ray Data").performScrollTo().performClick()
        composeRule.onNodeWithText("Clear all X-Ray data?").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Yes").performScrollTo().performClick()
        assertEquals(1, clearedAllCalled)

        composeRule.onNodeWithText("Clear").performScrollTo().performClick()
        assertEquals(1, clearedKeyCalled)
    }

    @Test
    fun `XRayScreen renders Recap modes, Recent stepper, disabled online buttons when behind cutoff, and Index filters`() {
        var state by mutableStateOf(
            previewSampleXRayState(XRayTab.RECAP).copy(
                recapSnapshot = previewSampleXRayState(XRayTab.RECAP).recapSnapshot!!.copy(
                    completedBlocks = 1,
                    cutoffBlockExclusive = 3,
                    effectiveCutoff = 1,
                ),
            ),
        )
        var openedCard: XRayEntityCard? = null
        var refinedSessionCalls = 0
        var preparedDocId: String? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                XRayScreen(
                    bookId = "book_1",
                    bookTitle = "The Way of Kings",
                    xrayState = state,
                    isOnline = true,
                    canRefineOnline = true,
                    onBack = {},
                    onOpenConfig = {},
                    onSelectTab = { state = state.copy(activeTab = it) },
                    onSelectRecapMode = { state = state.copy(recapMode = it, recapPage = 0) },
                    onStepRecentBlock = { delta ->
                        val blocks = state.recapSnapshot?.recentBlocks.orEmpty()
                        val idx = blocks.indexOfFirst { it.blockIndex == state.selectedRecentBlockIndex }
                            .coerceAtLeast(0)
                        val next = (idx + delta).coerceIn(0, blocks.lastIndex)
                        state = state.copy(selectedRecentBlockIndex = blocks[next].blockIndex)
                    },
                    onRecapPageChange = { state = state.copy(recapPage = it) },
                    onRecapTotalPagesChange = { state = state.copy(recapTotalPages = it) },
                    onSelectEntityFilter = { state = state.copy(entityFilter = it, indexPage = 0) },
                    onSearchQueryChanged = { state = state.copy(entitySearchQuery = it, indexPage = 0) },
                    onIndexPageChange = { state = state.copy(indexPage = it) },
                    onIndexTotalPagesChange = { state = state.copy(indexTotalPages = it) },
                    onOpenEntityCard = {
                        openedCard = it
                        state = state.copy(selectedEntityCard = it)
                    },
                    onDismissEntityCard = { state = state.copy(selectedEntityCard = null) },
                    onPrepareOrResume = { preparedDocId = it },
                    onPauseIndexing = {},
                    onClearBookXRay = {},
                    onConfirmCellular = {},
                    onDismissCellularConfirm = {},
                    onRefineCurrentChapter = {},
                    onRefineExactSession = {
                        refinedSessionCalls++
                        state = state.copy(
                            exactSessionRefinedText = "Kaladin rallied Bridge Four during the chasm run.",
                            exactSessionRefinedSessionId = 1L,
                        )
                    },
                )
            }
        }

        // Last Session + Refine exact session single-frame render
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Refine exact session").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Refine exact session").assertIsEnabled().performClick()
        assertEquals(1, refinedSessionCalls)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Kaladin rallied Bridge Four during the chasm run.").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Kaladin rallied Bridge Four during the chasm run.").assertIsDisplayed()

        // Switch to Recent -> "Include current chapter" disabled because completedBlocks (1) < cutoffBlockExclusive (3)
        composeRule.onNodeWithText("Recent").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Include current chapter").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Include current chapter").assertIsNotEnabled()
        composeRule.onNodeWithText("Prev").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Chapter 1: Stormblessed").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Chapter 1: Stormblessed").assertIsDisplayed()

        // Switch to Index -> On This Page chips, category filters, search, and EntityCard opening
        composeRule.onNodeWithText("Index").performClick()
        composeRule.onNodeWithText("ON THIS PAGE").assertIsDisplayed()
        composeRule.onNodeWithText("Places").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Shattered Plains").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Shattered Plains").assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodesWithText("Luminous energy infused into spheres during highstorms; powers fabrials and Surgebinding.")
                .fetchSemanticsNodes().size,
        )

        composeRule.onNodeWithText("All").performClick()
        composeRule.onNodeWithContentDescription("Search X-Ray index").performTextInput("Kal")
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Former army surgeon turned spearman", substring = true)
                .fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithText("Slave assigned to Bridge Four", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("X-Ray entry: Kaladin").performClick()
        assertEquals("kaladin", openedCard?.entityId)
        composeRule.onNodeWithText("SO FAR").assertIsDisplayed()
        composeRule.onNodeWithText("TIMELINE").assertIsDisplayed()
        assertNull(preparedDocId)
    }

    @Test
    fun `XRayScreen shows Book updated re-index badge when stale and cellular dialog when triggered`() {
        val base = previewSampleXRayState(XRayTab.RECAP)
        var state by mutableStateOf(
            base.copy(
                recapSnapshot = base.recapSnapshot!!.copy(
                    status = XRayBookIndexStatus.STALE,
                    isStale = true,
                    effectiveCutoff = 0,
                ),
            ),
        )
        var cellularChoice: Boolean? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                XRayScreen(
                    bookId = "book_1",
                    bookTitle = "The Way of Kings",
                    xrayState = state,
                    isOnline = true,
                    canRefineOnline = true,
                    onBack = {},
                    onOpenConfig = {},
                    onSelectTab = {},
                    onSelectRecapMode = {},
                    onStepRecentBlock = {},
                    onRecapPageChange = {},
                    onRecapTotalPagesChange = {},
                    onSelectEntityFilter = {},
                    onSearchQueryChanged = {},
                    onIndexPageChange = {},
                    onIndexTotalPagesChange = {},
                    onOpenEntityCard = {},
                    onDismissEntityCard = {},
                    onPrepareOrResume = { docId ->
                        state = state.copy(cellularConfirmDocId = docId)
                    },
                    onPauseIndexing = {},
                    onClearBookXRay = {},
                    onConfirmCellular = { allow ->
                        cellularChoice = allow
                        state = state.copy(cellularConfirmDocId = null)
                    },
                    onDismissCellularConfirm = { state = state.copy(cellularConfirmDocId = null) },
                    onRefineCurrentChapter = {},
                    onRefineExactSession = {},
                )
            }
        }

        composeRule.onNodeWithText("Book updated — re-index").assertIsDisplayed()
        composeRule.onNodeWithText("Re-index").performClick()
        composeRule.onNodeWithText("Use cellular data?").assertIsDisplayed()
        composeRule.onNodeWithText("Use Cellular").performClick()
        assertEquals(true, cellularChoice)
    }

    @Test
    fun `Long press on ReaderPageCanvas prioritizes ImageAlt over WordHit and routes dual-pane word lookup`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val parsed = ParsedDocument.create(
            docId = "book_lp",
            title = "Way of Kings",
            author = "Brandon Sanderson",
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "map.png",
                    alt = "Map of Roshar",
                    title = "Roshar Map",
                    intrinsicWidth = 300,
                    intrinsicHeight = 120,
                ),
                DocBlock.Paragraph(
                    RichText.plain("Kaladin stood on the plateau watching the storm."),
                ),
            ),
        )
        val paginated = engine.paginate(
            doc = parsed,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(fontSizeSp = 18),
            density = 1.5f,
            scaledDensity = 1.5f,
            dualPane = false,
        )
        val page = paginated.pages.first()
        val imgSlice = page.items.filterIsInstance<PageSlice.ImageSlice>().first()
        val textSlice = page.items.filterIsInstance<PageSlice.TextSlice>().first()
        val metrics = paginated.layoutMetrics

        // 1. Long-press inside image slice returns ImageAlt (even when book word lookup is enabled)
        val imgHit = resolvePaginatedReaderLongPressHit(
            tapX = imgSlice.xPx + imgSlice.widthPx / 2f,
            tapY = imgSlice.yPx + imgSlice.heightPx / 2f,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            parsedDoc = parsed,
            isBook = true,
            showOverlay = false,
        )
        assertTrue(imgHit is PaginatedLongPressHit.ImageAlt)

        // 2. Long-press on first word ("Kaladin") returns BookWord with exact globalCharOffset
        val wordHit = resolvePaginatedReaderLongPressHit(
            tapX = textSlice.xPx + 20f,
            tapY = textSlice.yPx + 16f,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            parsedDoc = parsed,
            isBook = true,
            showOverlay = false,
        )
        assertTrue("Expected BookWord hit, got $wordHit", wordHit is PaginatedLongPressHit.BookWord)
        val bw = (wordHit as PaginatedLongPressHit.BookWord).wordHit
        assertEquals("Kaladin", bw.tappedWord)

        // 3. Dual-pane right-pane hit routes through resolveDualPaneTapTarget
        val dualMetrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 30,
            outerVerticalMarginPx = 20,
            centerGutterPx = 40,
            paneWidthPx = 400,
            outerBottomMarginPx = 20,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = listOf(textSlice),
            startCharOffset = parsed.blockStartOffsets[textSlice.blockIndex],
            endCharOffset = parsed.totalChars,
            activeChapterTitle = null,
            isFinalPage = false,
            contentBottomPx = 200,
        )
        val rightPaneTapX = dualMetrics.outerHorizontalMarginPx +
            dualMetrics.paneWidthPx +
            dualMetrics.centerGutterPx +
            textSlice.xPx + 20f
        val dualHit = resolvePaginatedReaderLongPressHit(
            tapX = rightPaneTapX,
            tapY = textSlice.yPx + 16f,
            metrics = dualMetrics,
            leftPage = RenderedPage(
                pageIndex = 0,
                items = emptyList(),
                startCharOffset = 0,
                endCharOffset = 0,
                activeChapterTitle = null,
                isFinalPage = false,
                contentBottomPx = 0,
            ),
            rightPage = rightPage,
            parsedDoc = parsed,
            isBook = true,
            showOverlay = false,
        )
        assertTrue(dualHit is PaginatedLongPressHit.BookWord)
        assertEquals("Kaladin", (dualHit as PaginatedLongPressHit.BookWord).wordHit.tappedWord)
    }

    @Test
    fun `WordLookupSheet displays offline prior-mention excerpts and online Explain with AI`() {
        var explainCalls = 0
        var sheetState by mutableStateOf(
            WordLookupSheetState(
                docId = "book_1",
                tappedWord = "Highstorm",
                expandedPhrase = "Highstorm",
                globalCharOffset = 2000,
                priorExcerpts = listOf(
                    XRayMentionExcerpt(
                        blockIndex = 0,
                        globalCharOffset = 350,
                        chapterTitle = "Prologue",
                        snippet = "The Highstorm swept across the Shattered Plains.",
                        matchStartInSnippet = 4,
                        matchEndInSnippet = 13,
                    ),
                ),
                hasApiKey = true,
                isOnline = true,
            ),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                WordLookupSheet(
                    state = sheetState,
                    onExplainOnline = {
                        explainCalls++
                        sheetState = sheetState.copy(
                            onlineExplanation = "A continent-sweeping magical tempest on Roshar.",
                        )
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Highstorm").assertIsDisplayed()
        composeRule.onNodeWithText("Prologue").assertIsDisplayed()
        composeRule.onNodeWithText("Explain with AI").assertIsEnabled().performClick()
        assertEquals(1, explainCalls)
        composeRule.onNodeWithText("A continent-sweeping magical tempest on Roshar.").assertIsDisplayed()
    }

    @Test
    fun `ReaderTopOverlayBar 5-action book bar does not truncate Finished or Reading at 100pct and fits 320dp at 140pct and 200pct`() {
        var shelf by mutableStateOf("finished")
        var uiFontScalePercent by mutableIntStateOf(100)
        var systemFontScale by mutableFloatStateOf(1.0f)

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = systemFontScale),
            ) {
                EInkTheme(nightMode = false, uiFontScalePercent = uiFontScalePercent) {
                    EInkPickerHost {
                        ReaderTopOverlayBar(
                            doc = ReaderDocumentEntity(
                                id = "book_5_actions",
                                kind = DocumentKinds.BOOK,
                                location = if (shelf == "finished") DocumentLocations.ARCHIVE else DocumentLocations.LATER,
                                shelf = shelf,
                                title = "Leviathan Wakes",
                                isFavorite = true,
                            ),
                            hasToc = true,
                            showFormattingSheet = false,
                            confirmAction = ConfirmAction.NONE,
                            onBack = {},
                            onOpenXRay = {},
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithContentDescription("AI X-Ray").assertIsDisplayed()
        composeRule.onNodeWithText("Finished").assertIsDisplayed()
        val finishedNode = composeRule.onNodeWithContentDescription("Book status: Finished")
        val finishedBounds100 = finishedNode.getUnclippedBoundsInRoot()
        assertTrue(finishedBounds100.right <= 320.5.dp)

        shelf = "currently_reading"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Reading").assertIsDisplayed()
        val readingBounds100 = composeRule.onNodeWithContentDescription("Book status: Reading").getUnclippedBoundsInRoot()
        assertTrue(readingBounds100.right <= 320.5.dp)

        shelf = "finished"
        uiFontScalePercent = 140
        composeRule.waitForIdle()
        val finishedBounds140 = composeRule.onNodeWithContentDescription("Book status: Finished").getUnclippedBoundsInRoot()
        assertTrue("Expected <= 320dp at 140%, got ${finishedBounds140.right}", finishedBounds140.right <= 320.5.dp)

        uiFontScalePercent = 100
        systemFontScale = 2.0f
        composeRule.waitForIdle()
        val finishedBounds200 = composeRule.onNodeWithContentDescription("Book status: Finished").getUnclippedBoundsInRoot()
        assertTrue("Expected <= 320dp at 200%, got ${finishedBounds200.right}", finishedBounds200.right <= 320.5.dp)
    }

    @Test
    fun `BookDetailsSheet shows compact Offline X-Ray row and cellular dialog when triggered`() {
        var prepareCalls = 0
        var showConfirm by mutableStateOf(false)
        var confirmedAllowCellular: Boolean? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                BookDetailsSheet(
                    book = ReaderDocumentEntity(
                        id = "book_details_xray",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "currently_reading",
                        title = "Leviathan Wakes",
                        author = "James S. A. Corey",
                        isDownloaded = true,
                    ),
                    isDownloading = false,
                    onSetStatus = { _, _ -> },
                    onToggleFavorite = {},
                    onOpenBook = {},
                    onDownloadBook = {},
                    onRemoveDownload = {},
                    onDismiss = {},
                    xrayHasApiKey = true,
                    showXRayCellularConfirm = showConfirm,
                    onPrepareOrResumeXRay = {
                        prepareCalls++
                        showConfirm = true
                    },
                    onConfirmXRayCellular = { _, allow ->
                        confirmedAllowCellular = allow
                        showConfirm = false
                    },
                    onDismissXRayCellularConfirm = { showConfirm = false },
                )
            }
        }

        composeRule.onNodeWithText("Offline X-Ray").assertIsDisplayed()
        composeRule.onNodeWithText("Prepare").performClick()
        assertEquals(1, prepareCalls)
        composeRule.onNodeWithText("Use cellular data?").assertIsDisplayed()
        composeRule.onNodeWithText("Wi-Fi Only").performClick()
        assertEquals(false, confirmedAllowCellular)
    }

    @Test
    fun `SettingsScreen renders AI X-RAY row and exposes updated height and gap constants`() {
        var openedXRayConfig = 0
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                SettingsScreen(
                    nightModeSetting = com.epod.eink.ui.theme.NightModeSetting.OFF,
                    wifiOnlyDownloads = true,
                    postSessionsToFeed = true,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetWifiOnlyDownloads = {},
                    onSetPostSessionsToFeed = {},
                    onOpenDevSettings = {},
                    xRaySummary = "Configured · Flash",
                    onOpenXRayConfig = { openedXRayConfig++ },
                    showPostToFeed = true,
                )
            }
        }

        composeRule.onNodeWithText("AI X-RAY").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("AI X-Ray: Configured · Flash").performClick()
        assertEquals(1, openedXRayConfig)

        assertEquals(342f, READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP, 0.001f)
        assertEquals(11, READER_SETTINGS_GAP_COUNT)
        assertEquals(342f, computeReaderSettingsEstimatedContentHeightDp(true), 0.001f)
        assertEquals(306f, computeReaderSettingsEstimatedContentHeightDp(false), 0.001f)
        assertEquals(11, computeReaderSettingsGapCount(true))
        assertEquals(10, computeReaderSettingsGapCount(false))
    }

    @Test
    fun `SessionController pauses on XRay and WordLookup, records local sessions without remote support, and triggers auto-index`() {
        val tempDir = Files.createTempDirectory("xray_ui_session_test").toFile()
        try {
            val testDispatcher = StandardTestDispatcher()
            runTest(testDispatcher) {
                var now = 1_000L
                val prefs = InMemoryAppPreferences().apply {
                    setXRayEnabled(true)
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
                    supportsReadingSessions = { false },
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
        try {
            val testDispatcher = StandardTestDispatcher()
            runTest(testDispatcher) {
                val harness = TestSyncHarness(
                    tempDir = tempDir,
                    ioDispatcher = testDispatcher,
                )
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
                    pageLayoutEngine = PageLayoutEngine(AndroidStaticLayoutMeasurer(ApplicationProvider.getApplicationContext())),
                    ioDispatcher = testDispatcher,
                    defaultDispatcher = testDispatcher,
                    networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                )
                val book = ReaderDocumentEntity(
                    id = "book_nav",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Nav Book",
                )
                vm.openDocument(book)
                advanceUntilIdle()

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

                vm.onBookWordLongPressed(
                    PageWordHit("Kaladin", "Kaladin", 0, 0, 7, 100),
                )
                advanceUntilIdle()
                // Even if footnoteReturnAnchor were present, navigateBack clears wordLookupSheet first
                vm.navigateBack()
                assertNull(vm.uiState.value.wordLookupSheet)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
