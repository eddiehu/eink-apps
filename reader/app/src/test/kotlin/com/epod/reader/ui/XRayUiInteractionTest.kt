package com.epod.reader.ui

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.eink.testutil.prewarmBundledEInkFontsOnce
import androidx.compose.ui.platform.testTag
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.xray.XRayAvailableModel
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.xray.XRayCacheStats
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmEntityDelta
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayModelPresetKind
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.xray.XRayBlockSummary
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayChunker
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayEntityTimelineEntry
import com.epod.reader.engine.xray.XRayMentionExcerpt
import com.epod.reader.engine.xray.XRayRecapSnapshot
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.isReaderSwipeBackEnabled
import com.epod.reader.resolveReaderMuditaDisplayMode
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
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.PaginatedLongPressHit
import com.epod.reader.ui.screens.READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
import com.epod.reader.ui.screens.READER_SETTINGS_GAP_COUNT
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import com.epod.reader.ui.screens.SettingsScreen
import com.epod.reader.ui.screens.WordLookupSheet
import com.epod.reader.ui.screens.XRayCellularConfirmDialog
import com.epod.reader.ui.screens.XRayConfigScreen
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.components.IndexingProgressRingGlyph
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.formatXRayHeaderBadge
import com.epod.reader.ui.screens.previewSampleXRayState
import com.epod.reader.ui.screens.resolvePaginatedReaderLongPressHit
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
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
import kotlinx.coroutines.test.TestScope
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.WordLookupSheetState
import com.epod.reader.ui.state.XRayConfigTestStatus
import com.epod.reader.ui.state.XRayTab

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class XRayUiInteractionTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true)

    @Test
    fun `XRayConfigScreen supports key entry, save, test, presets, live model dropdown, auto-index copy, and clear confirmation`() {
        var apiKeyInput by mutableStateOf("")
        var hasApiKey by mutableStateOf(false)
        var savedKeyCalled = 0
        var clearedKeyCalled = 0
        var testKeyCalled = 0
        var loadModelsCalls = 0
        var modelId by mutableStateOf(XRayModelCatalog.FLASH_MODEL_ID)
        var autoWifi by mutableStateOf(false)
        var testStatus by mutableStateOf<XRayConfigTestStatus>(XRayConfigTestStatus.Idle)
        var availableModels by mutableStateOf<List<XRayAvailableModel>>(emptyList())
        var isLoadingModels by mutableStateOf(false)
        var modelsLoadError by mutableStateOf<String?>(null)
        var clearedAllCalled = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                XRayConfigScreen(
                    hasApiKey = hasApiKey,
                    apiKeyInput = apiKeyInput,
                    modelId = modelId,
                    autoIndexOnWifi = autoWifi,
                    testStatus = testStatus,
                    cacheStats = XRayCacheStats(2, 1, 16, 40, 24_576L),
                    isClearingAllData = false,
                    availableModels = availableModels,
                    isLoadingModels = isLoadingModels,
                    modelsLoadError = modelsLoadError,
                    onApiKeyInputChanged = { apiKeyInput = it },
                    onSaveApiKey = {
                        savedKeyCalled++
                        hasApiKey = true
                        apiKeyInput = ""
                        modelsLoadError = null
                        testStatus = XRayConfigTestStatus.Success("API key saved")
                    },
                    onClearApiKey = {
                        clearedKeyCalled++
                        hasApiKey = false
                        apiKeyInput = ""
                        availableModels = emptyList()
                    },
                    onTestApiKey = {
                        testKeyCalled++
                        testStatus = XRayConfigTestStatus.Success("Verified \u00B7 gemini-3-flash-preview")
                    },
                    onSelectModelPreset = { preset ->
                        modelId = when (preset) {
                            XRayModelPresetKind.FLASH -> XRayModelCatalog.FLASH_MODEL_ID
                            XRayModelPresetKind.PRO -> XRayModelCatalog.PRO_MODEL_ID
                            XRayModelPresetKind.SELECTED -> modelId
                        }
                    },
                    onSelectModelId = { selected ->
                        modelId = selected
                    },
                    onLoadAvailableModels = {
                        loadModelsCalls++
                        if (!hasApiKey) {
                            modelsLoadError = "Save your API key first to load models."
                        } else {
                            modelsLoadError = null
                            isLoadingModels = true
                        }
                    },
                    onSetAutoIndexOnWifi = { autoWifi = it },
                    onClearAllData = { clearedAllCalled++ },
                    onBack = {},
                )
            }
        }

        // Renamed Auto-Index toggle & description (no Wi-Fi/2m/1% copy)
        composeRule.onNodeWithText("AUTO-INDEX").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Automatically prepare X-Ray index when reading a new book")
            .performScrollTo()
            .assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("AUTO-INDEX ON WI-FI").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithText("Custom").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithText("Enter your Gemini API key", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Tapping Select before saving API key shows inline error
        composeRule.onNodeWithText("Select").performScrollTo().performClick()
        assertEquals(1, loadModelsCalls)
        composeRule.onNodeWithText("Save your API key first to load models.").assertIsDisplayed()

        // Enter & save API key -> transitions cleanly to Saved State
        composeRule.onNodeWithText("Save").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithText("Test Key").assertIsNotEnabled()
        composeRule.onNodeWithText("Clear").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Gemini API Key").performScrollTo()
            .performTextInput("AIzaTestKey1234567890")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(1, savedKeyCalled)
        composeRule.onNodeWithText("API key saved").assertIsDisplayed()
        composeRule.onNodeWithText("\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022").assertIsDisplayed()
        composeRule.onNodeWithText("Saved").assertIsDisplayed()
        composeRule.onNodeWithText("Replace").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Show").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithText("Test Key").performClick()
        assertEquals(1, testKeyCalled)
        composeRule.onNodeWithText("Verified \u00B7 gemini-3-flash-preview").assertIsDisplayed()

        // Switch presets Flash <-> Pro (gemini-4-helium / gemini-4-neon)
        composeRule.onNodeWithText("Pro").performScrollTo().performClick()
        assertEquals(XRayModelCatalog.PRO_MODEL_ID, modelId)
        composeRule.onNodeWithText("Active: ${XRayModelCatalog.PRO_MODEL_ID}").assertIsDisplayed()

        // Tap Select -> enters Loading... -> finishes -> auto-opens dropdown -> pick live model
        composeRule.onNodeWithText("Select").performScrollTo().performClick()
        assertEquals(2, loadModelsCalls)
        composeRule.onNodeWithText("Loading…").assertIsDisplayed()

        availableModels = listOf(
            XRayAvailableModel("gemini-3.1-pro-preview", "Gemini 3.1 Pro Preview"),
            XRayAvailableModel("gemini-2.5-flash", "Gemini 2.5 Flash"),
        )
        isLoadingModels = false
        composeRule.waitForIdle()

        composeRule.onNodeWithText("gemini-3.1-pro-preview").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals("gemini-3.1-pro-preview", modelId)
        composeRule.onNodeWithText("Active: gemini-3.1-pro-preview").assertIsDisplayed()

        composeRule.onNodeWithText("Clear All X-Ray Data").performScrollTo().performClick()
        composeRule.onNodeWithText("Clear all X-Ray data?").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Yes").performScrollTo().performClick()
        assertEquals(1, clearedAllCalled)

        composeRule.onNodeWithText("Clear").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(1, clearedKeyCalled)
        // Clearing saved key returns to empty entry state with Show button visible
        composeRule.onNodeWithText("Show").performScrollTo().assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Replace").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `XRayConfigScreen shows THINKING selector only for custom Select model and updates level`() {
        var modelId by mutableStateOf(XRayModelCatalog.FLASH_MODEL_ID)
        var thinkingLevel by mutableStateOf(XRayThinkingLevel.AUTO)
        val prefs = InMemoryAppPreferences()

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                XRayConfigScreen(
                    hasApiKey = true,
                    apiKeyInput = "",
                    modelId = modelId,
                    autoIndexOnWifi = true,
                    testStatus = XRayConfigTestStatus.Idle,
                    cacheStats = XRayCacheStats(1, 1, 8, 20, 4_096L),
                    isClearingAllData = false,
                    thinkingLevel = thinkingLevel,
                    onSelectThinkingLevel = { level ->
                        thinkingLevel = level
                        prefs.setXRayThinkingLevel(level)
                    },
                    onApiKeyInputChanged = {},
                    onSaveApiKey = {},
                    onClearApiKey = {},
                    onTestApiKey = {},
                    onSelectModelPreset = { preset ->
                        modelId = when (preset) {
                            XRayModelPresetKind.FLASH -> XRayModelCatalog.FLASH_MODEL_ID
                            XRayModelPresetKind.PRO -> XRayModelCatalog.PRO_MODEL_ID
                            XRayModelPresetKind.SELECTED -> modelId
                        }
                    },
                    onSelectModelId = { modelId = it },
                    onSetAutoIndexOnWifi = {},
                    onClearAllData = {},
                    onBack = {},
                )
            }
        }

        // Hidden on Flash (gemini-4-helium)
        assertTrue(composeRule.onAllNodesWithText("THINKING").fetchSemanticsNodes().isEmpty())

        // Hidden on Pro (gemini-4-neon)
        modelId = XRayModelCatalog.PRO_MODEL_ID
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("THINKING").fetchSemanticsNodes().isEmpty())

        // Visible & interactive on custom Select model
        modelId = "gemini-4-carbon"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("THINKING").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Auto").assertIsDisplayed()
        composeRule.onNodeWithText("Low").assertIsDisplayed()
        composeRule.onNodeWithText("Med").assertIsDisplayed()
        composeRule.onNodeWithText("High").assertIsDisplayed()

        composeRule.onNodeWithText("High").performClick()
        composeRule.waitForIdle()
        assertEquals(XRayThinkingLevel.HIGH, thinkingLevel)
        assertEquals(XRayThinkingLevel.HIGH, prefs.xrayThinkingLevelFlow.value)

        composeRule.onNodeWithText("Med").performClick()
        composeRule.waitForIdle()
        assertEquals(XRayThinkingLevel.MEDIUM, thinkingLevel)
        assertEquals(XRayThinkingLevel.MEDIUM, prefs.xrayThinkingLevelFlow.value)
    }

    @Test
    fun `XRayScreen and BookDetailsSheet expose top-bar status menu and Index Full Book when partial or active rolling window`() {
        val base = previewSampleXRayState(XRayTab.CHAPTERS)
        var state by mutableStateOf(
            base.copy(
                bookStatesByDocId = mapOf(
                    "book_1" to XRayBookStateEntity(
                        docId = "book_1",
                        contentHash = "abc",
                        modelId = XRayModelCatalog.FLASH_MODEL_ID,
                        status = XRayBookIndexStatus.READY.name,
                        totalBlocks = 34,
                        completedBlocks = 8,
                        estimatedTokens = 90_000,
                        updatedAtMs = 1_000L,
                        targetBlocks = 8,
                    ),
                ),
                recapSnapshot = base.recapSnapshot!!.copy(
                    status = XRayBookIndexStatus.READY,
                    totalBlocks = 34,
                    completedBlocks = 8,
                    targetBlocks = 8,
                    effectiveCutoff = 2,
                ),
            ),
        )
        var fullBookCalls = 0
        var pauseCalls = 0
        var clearCalls = 0
        var detailsBookState by mutableStateOf(state.bookStatesByDocId["book_1"]!!)
        var detailsFullBookCalls = 0
        var showDetails by mutableStateOf(false)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                if (!showDetails) {
                    XRayScreen(
                        bookId = "book_1",
                        bookTitle = "The Way of Kings",
                        xrayState = state,
                        isOnline = true,
                        canRefineOnline = true,
                        onBack = { showDetails = true },
                        onOpenConfig = {},
                        onSelectTab = {},
                        onStepRecentBlock = {},
                        onRecapPageChange = {},
                        onRecapTotalPagesChange = {},
                        onSearchQueryChanged = {},
                        onIndexPageChange = {},
                        onIndexTotalPagesChange = {},
                        onOpenEntityCard = {},
                        onDismissEntityCard = {},
                        onPrepareOrResume = {},
                        onIndexFullBook = { fullBookCalls++ },
                        onPauseIndexing = { pauseCalls++ },
                        onClearBookXRay = { clearCalls++ },
                        onConfirmCellular = {},
                        onDismissCellularConfirm = {},
                        onRefineCurrentChapter = {},
                    )
                } else {
                    BookDetailsSheet(
                        book = ReaderDocumentEntity(
                            id = "book_1",
                            kind = DocumentKinds.BOOK,
                            location = DocumentLocations.LATER,
                            shelf = "currently_reading",
                            title = "The Way of Kings",
                            isDownloaded = true,
                        ),
                        isDownloading = false,
                        onSetStatus = { _, _ -> },
                        onToggleFavorite = {},
                        onOpenBook = {},
                        onDownloadBook = {},
                        onRemoveDownload = {},
                        onDismiss = {},
                        xrayBookState = detailsBookState,
                        xrayHasApiKey = true,
                        onPrepareOrResumeXRay = {},
                        onIndexFullBookXRay = { detailsFullBookCalls++ },
                    )
                }
            }
        }

        // Partial READY (8/34): zero inline status row or inline Index Full Book button; opens via top-bar "8/34" button
        assertTrue(composeRule.onAllNodesWithText("Indexed 8/34 · Ch. 2").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Index Full Book").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("8/34").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Index Full Book").assertIsDisplayed()
        composeRule.onNodeWithText("Clear X-Ray").assertIsDisplayed()
        composeRule.onNodeWithText("Index Full Book").performClick()
        composeRule.waitForIdle()
        assertEquals(1, fullBookCalls)

        // Active rolling window (3/8 of 34): shows "3/8" top-bar button with Index Full Book + Pause Indexing in menu
        state = state.copy(
            recapSnapshot = state.recapSnapshot!!.copy(
                status = XRayBookIndexStatus.INDEXING,
                completedBlocks = 3,
                targetBlocks = 8,
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3/8").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Index Full Book").assertIsDisplayed()
        composeRule.onNodeWithText("Pause Indexing").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, pauseCalls)

        // Full-book INDEXING snapshot (targetBlocks == null) with stale bookState.targetBlocks == 8
        // must NOT fall back via Elvis to 8, must show "3/34", and must omit "Index Full Book" from menu
        val fullBookIndexingSnapshot = state.recapSnapshot!!.copy(
            status = XRayBookIndexStatus.INDEXING,
            completedBlocks = 3,
            totalBlocks = 34,
            targetBlocks = null,
            effectiveCutoff = 0,
        )
        assertEquals(
            "Indexing 3/34",
            formatXRayHeaderBadge(fullBookIndexingSnapshot, state.bookStatesByDocId["book_1"]),
        )
        state = state.copy(recapSnapshot = fullBookIndexingSnapshot)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3/34").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Pause Indexing").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Index Full Book").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("3/8").fetchSemanticsNodes().isEmpty())

        // Dismiss menu before transitioning
        composeRule.onNodeWithContentDescription("X-Ray indexing status").performClick()
        composeRule.waitForIdle()

        // Full book READY (34/34): shows 3-dot icon button, menu has Clear X-Ray (no Index Full Book), and Clear prompts inline
        state = state.copy(
            recapSnapshot = state.recapSnapshot!!.copy(
                status = XRayBookIndexStatus.READY,
                completedBlocks = 34,
                totalBlocks = 34,
                targetBlocks = null,
            ),
        )
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("34/34").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithContentDescription("X-Ray indexing options").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Index Full Book").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("Clear X-Ray").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Clear book X-Ray cache?").assertIsDisplayed()
        composeRule.onNodeWithText("Yes").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, clearCalls)

        // Switch to BookDetailsSheet and verify partial vs full READY
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Indexed 8/34").assertIsDisplayed()
        composeRule.onNodeWithText("Index Full Book").assertIsDisplayed().performClick()
        assertEquals(1, detailsFullBookCalls)

        detailsBookState = detailsBookState.copy(completedBlocks = 34, targetBlocks = null)
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Index Full Book").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("Indexed").assertIsDisplayed()
    }

    @Test
    fun `XRayConfigScreen saved key state supports Replace, Cancel, validation error retention, and Save return`() {
        var hasApiKey by mutableStateOf(true)
        var apiKeyInput by mutableStateOf("")
        var testStatus by mutableStateOf<XRayConfigTestStatus>(XRayConfigTestStatus.Idle)
        var savedKeys = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                XRayConfigScreen(
                    hasApiKey = hasApiKey,
                    apiKeyInput = apiKeyInput,
                    modelId = XRayModelCatalog.FLASH_MODEL_ID,
                    autoIndexOnWifi = true,
                    testStatus = testStatus,
                    cacheStats = XRayCacheStats(0, 0, 0, 0, 0L),
                    isClearingAllData = false,
                    onApiKeyInputChanged = { apiKeyInput = it },
                    onSaveApiKey = {
                        if (apiKeyInput.contains(" ")) {
                            testStatus = XRayConfigTestStatus.Error("Invalid key format")
                        } else {
                            savedKeys += apiKeyInput
                            hasApiKey = true
                            apiKeyInput = ""
                            testStatus = XRayConfigTestStatus.Success("API key saved")
                        }
                    },
                    onClearApiKey = {
                        hasApiKey = false
                        apiKeyInput = ""
                        testStatus = XRayConfigTestStatus.Idle
                    },
                    onTestApiKey = {
                        testStatus = XRayConfigTestStatus.Success("Verified \u00B7 gemini-3-flash-preview")
                    },
                    onSelectModelPreset = {},
                    onSelectModelId = {},
                    onSetAutoIndexOnWifi = {},
                    onClearAllData = {},
                    onBack = {},
                )
            }
        }

        // Starts in Saved State: masked dots + Saved + Replace / Test Key / Clear, no Show button
        composeRule.onNodeWithText("\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022").assertIsDisplayed()
        composeRule.onNodeWithText("Saved").assertIsDisplayed()
        composeRule.onNodeWithText("Replace").assertIsDisplayed()
        composeRule.onNodeWithText("Test Key").assertIsEnabled()
        composeRule.onNodeWithText("Clear").assertIsEnabled()
        assertTrue(composeRule.onAllNodesWithText("Show").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Save").fetchSemanticsNodes().isEmpty())

        // Tap Replace -> switches to password field + Show + Save (disabled) / Cancel
        composeRule.onNodeWithText("Replace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Gemini API Key").assertIsDisplayed()
        composeRule.onNodeWithText("Show").assertIsDisplayed()
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        composeRule.onNodeWithText("Cancel").assertIsEnabled()
        assertTrue(composeRule.onAllNodesWithText("Replace").fetchSemanticsNodes().isEmpty())

        // Type draft then Cancel -> clears draft and returns cleanly to Saved State
        composeRule.onNodeWithContentDescription("Gemini API Key").performTextInput("AIzaDraftKey")
        composeRule.waitForIdle()
        assertEquals("AIzaDraftKey", apiKeyInput)
        composeRule.onNodeWithText("Save").assertIsEnabled()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        assertEquals("", apiKeyInput)
        composeRule.onNodeWithText("Saved").assertIsDisplayed()
        composeRule.onNodeWithText("Replace").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Show").fetchSemanticsNodes().isEmpty())

        // Tap Replace -> submit invalid key -> stays in Replace mode showing error
        composeRule.onNodeWithText("Replace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Gemini API Key").performTextInput("bad key")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Invalid key format").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        assertTrue(savedKeys.isEmpty())

        // Cancel, re-open Replace, enter valid key, Save -> returns to Saved State with status message
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Replace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Gemini API Key").performTextInput("AIzaValidReplacement")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("AIzaValidReplacement"), savedKeys)
        assertEquals("", apiKeyInput)
        composeRule.onNodeWithText("\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022").assertIsDisplayed()
        composeRule.onNodeWithText("Saved").assertIsDisplayed()
        composeRule.onNodeWithText("Replace").assertIsDisplayed()
        composeRule.onNodeWithText("API key saved").assertIsDisplayed()
    }

    @Test
    fun `XRayScreen renders single Chapters-Recap-Index bar, Chapters stepper, selectable prose, and Index filters`() {
        var state by mutableStateOf(
            previewSampleXRayState(XRayTab.CHAPTERS).copy(
                recapSnapshot = previewSampleXRayState(XRayTab.CHAPTERS).recapSnapshot!!.copy(
                    completedBlocks = 1,
                    cutoffBlockExclusive = 3,
                    effectiveCutoff = 1,
                ),
            ),
        )
        var openedCard: XRayEntityCard? = null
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
                    onSelectTab = { tab ->
                        val switched = tab != state.activeTab
                        state = state.copy(
                            activeTab = tab,
                            recapPage = if (switched && tab != XRayTab.INDEX) 0 else state.recapPage,
                            indexPage = if (switched && tab == XRayTab.INDEX) 0 else state.indexPage,
                        )
                    },
                    onStepRecentBlock = { delta ->
                        val blocks = state.recapSnapshot?.recentBlocks.orEmpty()
                        val idx = blocks.indexOfFirst { it.blockIndex == state.selectedRecentBlockIndex }
                            .coerceAtLeast(0)
                        val next = (idx + delta).coerceIn(0, blocks.lastIndex)
                        state = state.copy(selectedRecentBlockIndex = blocks[next].blockIndex)
                    },
                    onRecapPageChange = { state = state.copy(recapPage = it) },
                    onRecapTotalPagesChange = { state = state.copy(recapTotalPages = it) },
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
                )
            }
        }

        val inSelectionContainer = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.Focused))

        // Single segmented bar (Chapters | Recap | Index), zero Last Session / Recent / Story So Far bar
        composeRule.onNodeWithText("Chapters").assertIsDisplayed()
        composeRule.onNodeWithText("Recap").assertIsDisplayed()
        composeRule.onNodeWithText("Index").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Last Session").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Story So Far").fetchSemanticsNodes().isEmpty())

        // Chapters defaults to most recent completed chapter in stepper (no duplicate heading in body, no "2 / 2" counter);
        // Include current chapter disabled behind cutoff
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Include current chapter").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, composeRule.onAllNodesWithText("Chapter 2: Honor Is Dead").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("Chapter 2: Honor Is Dead").assertIsDisplayed()
        composeRule.onNodeWithText("Assigned to Bridge Four under Gaz", substring = true)
            .assertIsDisplayed()
            .assert(inSelectionContainer)
        assertTrue(composeRule.onAllNodesWithText("2 / 2").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Prev").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("Include current chapter").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Next chapter").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Previous chapter").assertIsEnabled().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Kaladin is transported in a slave wagon", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(1, composeRule.onAllNodesWithText("Chapter 1: Stormblessed").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("Chapter 1: Stormblessed").assertIsDisplayed()
        composeRule.onNodeWithText("Kaladin is transported in a slave wagon", substring = true)
            .assertIsDisplayed()
            .assert(inSelectionContainer)
        composeRule.onNodeWithContentDescription("Previous chapter").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Next chapter").assertIsEnabled()

        // Switch to Recap -> shows Up through + Story So Far with selectable text and zero chapter stepper
        composeRule.onNodeWithText("Recap").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Up through Chapter 2: Honor Is Dead").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Up through Chapter 2: Honor Is Dead").assertIsDisplayed().assert(inSelectionContainer)
        assertTrue(composeRule.onAllNodesWithContentDescription("Previous chapter").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithContentDescription("Next chapter").fetchSemanticsNodes().isEmpty())

        // Switch to Index -> compact search, no ON THIS PAGE strip or filter toggles, ON PAGE pills sorted first, category keyword & name search, and EntityCard opening with selectable text
        composeRule.onNodeWithText("Index").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Shattered Plains").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(composeRule.onAllNodesWithText("ON THIS PAGE").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("All").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("People", ignoreCase = false).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Lore", ignoreCase = false).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Places", ignoreCase = false).fetchSemanticsNodes().isEmpty())

        assertEquals(2, composeRule.onAllNodesWithText("ON PAGE").fetchSemanticsNodes().size)
        val kaladinTop = composeRule.onNodeWithText("Kaladin").getBoundsInRoot().top
        val stormlightTop = composeRule.onNodeWithText("Stormlight").getBoundsInRoot().top
        val shatteredPlainsTop = composeRule.onNodeWithText("Shattered Plains").getBoundsInRoot().top
        assertTrue("Expected on-page Kaladin above off-page Shattered Plains", kaladinTop < shatteredPlainsTop)
        assertTrue("Expected on-page Stormlight above off-page Shattered Plains", stormlightTop < shatteredPlainsTop)

        composeRule.onNodeWithContentDescription("Search X-Ray index").performTextInput("places")
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Stormlight").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Shattered Plains").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Search X-Ray index").performTextReplacement("Kal")
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Shattered Plains").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Slave assigned to Bridge Four", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("X-Ray entry: Kaladin").performClick()
        assertEquals("kaladin", openedCard?.entityId)
        composeRule.onNodeWithText("SO FAR").assertIsDisplayed().assert(inSelectionContainer)
        composeRule.onNodeWithText("TIMELINE").assertIsDisplayed().assert(inSelectionContainer)
        composeRule.onNodeWithText("Also: Bridgeboy").assertIsDisplayed().assert(inSelectionContainer)
        assertNull(preparedDocId)
    }

    @Test
    fun `XRayScreen shows Book updated re-index badge when stale and cellular dialog when triggered`() {
        val base = previewSampleXRayState(XRayTab.CHAPTERS)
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
                    onStepRecentBlock = {},
                    onRecapPageChange = {},
                    onRecapTotalPagesChange = {},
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
                )
            }
        }

        composeRule.onNodeWithText("Book updated — re-index").assertIsDisplayed()
        composeRule.onNodeWithText("Re-index").performClick()
        composeRule.onNodeWithText("Use metered connection?").assertIsDisplayed()
        composeRule.onNodeWithText("Index Now").performClick()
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

        fun assertSingleLineNoOverflow(label: String) {
            val node = composeRule.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode()
            val results = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
            val layout = results.first()
            val maxW = layout.layoutInput.constraints.maxWidth.toFloat()
            val textW = layout.multiParagraph.maxIntrinsicWidth
            assertTrue(
                "Expected '$label' not to overflow width (textW=$textW, maxW=$maxW)",
                textW <= maxW + 0.5f,
            )
            assertFalse("Expected no vertical overflow on '$label'", layout.didOverflowHeight)
            assertEquals("Expected single line on '$label'", 1, layout.lineCount)
        }

        composeRule.onNodeWithContentDescription("AI X-Ray").assertIsDisplayed()
        assertSingleLineNoOverflow("Finished")
        val finishedNode = composeRule.onNodeWithContentDescription("Book status: Finished")
        val finishedBounds100 = finishedNode.getUnclippedBoundsInRoot()
        assertTrue(finishedBounds100.right <= 320.5.dp)

        shelf = "currently_reading"
        composeRule.waitForIdle()
        assertSingleLineNoOverflow("Reading")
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
        composeRule.onNodeWithText("Use metered connection?").assertIsDisplayed()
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
    }

    @Test
    fun `XRayScreen shows NOT_INDEXED setup prompt, offline hints, compact Index with ON PAGE badges, and paginates long recaps across pages`() {
        val longParagraph1 = (1..120).joinToString(" ") { "Stormlight sentence $it illuminates the Shattered Plains." }
        val longParagraph2 = (121..240).joinToString(" ") { "TrailingBridgeFour sentence $it marches forward." }
        val base = previewSampleXRayState(XRayTab.RECAP)
        var state by mutableStateOf(
            base.copy(
                recapSnapshot = base.recapSnapshot!!.copy(
                    status = XRayBookIndexStatus.NOT_INDEXED,
                    totalBlocks = 0,
                    completedBlocks = 0,
                    cutoffBlockExclusive = 0,
                    effectiveCutoff = 0,
                ),
            ),
        )
        var isOnline by mutableStateOf(true)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                XRayScreen(
                    bookId = "book_1",
                    bookTitle = "The Way of Kings",
                    xrayState = state,
                    isOnline = isOnline,
                    canRefineOnline = true,
                    onBack = {},
                    onOpenConfig = {},
                    onSelectTab = { state = state.copy(activeTab = it) },
                    onStepRecentBlock = {},
                    onRecapPageChange = { state = state.copy(recapPage = it) },
                    onRecapTotalPagesChange = { state = state.copy(recapTotalPages = it) },
                    onSearchQueryChanged = { state = state.copy(entitySearchQuery = it, indexPage = 0) },
                    onIndexPageChange = { state = state.copy(indexPage = it) },
                    onIndexTotalPagesChange = { state = state.copy(indexTotalPages = it) },
                    onOpenEntityCard = {},
                    onDismissEntityCard = {},
                    onPrepareOrResume = {},
                    onPauseIndexing = {},
                    onClearBookXRay = {},
                    onConfirmCellular = {},
                    onDismissCellularConfirm = {},
                    onRefineCurrentChapter = {},
                    nonEInkMode = false,
                )
            }
        }

        // #15: NOT_INDEXED displays setup prompt and does not enable Include current chapter
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(
                "Prepare X-Ray above to generate spoiler-free chapter summaries and story recaps.",
            ).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, composeRule.onAllNodesWithText("Include current chapter").fetchSemanticsNodes().size)

        // #12: Offline disables online refinement buttons and shows offline hint
        state = base.copy(activeTab = XRayTab.RECAP)
        isOnline = false
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Offline — connect to include current chapter.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Include current chapter").assertIsNotEnabled()

        // #10: Long multi-paragraph Story So Far recap splits across >= 2 E-Ink pages and displays trailing text on page 2+
        isOnline = true
        state = base.copy(
            activeTab = XRayTab.RECAP,
            recapPage = 0,
            recapSnapshot = base.recapSnapshot!!.copy(
                storySoFar = "$longParagraph1\n\n$longParagraph2",
            ),
        )
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.waitForIdle()
            state.recapTotalPages >= 2
        }
        assertTrue("Expected >= 2 recap pages, got ${state.recapTotalPages}", state.recapTotalPages >= 2)
        var foundTrailing = false
        for (p in 1 until state.recapTotalPages) {
            state = state.copy(recapPage = p)
            composeRule.waitForIdle()
            if (composeRule.onAllNodesWithText("TrailingBridgeFour", substring = true).fetchSemanticsNodes().isNotEmpty()) {
                composeRule.onNodeWithText("TrailingBridgeFour", substring = true).assertIsDisplayed()
                foundTrailing = true
                break
            }
        }
        assertTrue("Expected TrailingBridgeFour on page 2+ (totalPages=${state.recapTotalPages})", foundTrailing)

        // #21: Compact Index renders inline ON PAGE pills without header chips or filter toggles, and search filters cleanly
        state = base.copy(activeTab = XRayTab.INDEX)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("ON PAGE").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(composeRule.onAllNodesWithText("ON THIS PAGE").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithContentDescription("Search X-Ray index").performTextInput("Kal")
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Shattered Plains").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Kaladin").assertIsDisplayed()
        composeRule.onNodeWithText("ON PAGE").assertIsDisplayed()
    }

    @Test
    fun `XRayConfigScreen reserves status slot height so test status transitions cause zero vertical layout jump`() {
        var testStatus by mutableStateOf<XRayConfigTestStatus>(XRayConfigTestStatus.Idle)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                XRayConfigScreen(
                    hasApiKey = true,
                    apiKeyInput = "",
                    modelId = XRayModelCatalog.PRO_MODEL_ID,
                    autoIndexOnWifi = true,
                    testStatus = testStatus,
                    cacheStats = XRayCacheStats(1, 1, 10, 20, 8_192L),
                    isClearingAllData = false,
                    onApiKeyInputChanged = {},
                    onSaveApiKey = {},
                    onClearApiKey = {},
                    onTestApiKey = {},
                    onSelectModelPreset = {},
                    onSelectModelId = {},
                    onSetAutoIndexOnWifi = {},
                    onClearAllData = {},
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()
        val modelHeaderTopIdle = composeRule.onNodeWithText("GEMINI MODEL").getBoundsInRoot().top

        testStatus = XRayConfigTestStatus.Testing
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Testing Gemini connection…").assertIsDisplayed()
        val modelHeaderTopTesting = composeRule.onNodeWithText("GEMINI MODEL").getBoundsInRoot().top
        assertEquals(
            "GEMINI MODEL must not shift vertically when Testing status appears",
            modelHeaderTopIdle,
            modelHeaderTopTesting,
        )

        testStatus = XRayConfigTestStatus.Success("Verified \u00B7 gemini-3.1-pro-preview")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Verified \u00B7 gemini-3.1-pro-preview").assertIsDisplayed()
        val modelHeaderTopSuccess = composeRule.onNodeWithText("GEMINI MODEL").getBoundsInRoot().top
        assertEquals(
            "GEMINI MODEL must not shift vertically when Verified status appears",
            modelHeaderTopIdle,
            modelHeaderTopSuccess,
        )
    }

    @Test
    fun `XRayScreen shows Close X-Ray downward chevron in Non-E-Ink sheet and Back arrow in Strict E-Ink`() {
        var nonEInkMode by mutableStateOf(true)
        var hostedInSheet by mutableStateOf(true)
        var backClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                XRayScreen(
                    bookId = "book_1",
                    bookTitle = "The Way of Kings",
                    xrayState = previewSampleXRayState(XRayTab.RECAP),
                    isOnline = true,
                    canRefineOnline = true,
                    onBack = { backClicks++ },
                    onOpenConfig = {},
                    onSelectTab = {},
                    onStepRecentBlock = {},
                    onRecapPageChange = {},
                    onRecapTotalPagesChange = {},
                    onSearchQueryChanged = {},
                    onIndexPageChange = {},
                    onIndexTotalPagesChange = {},
                    onOpenEntityCard = {},
                    onDismissEntityCard = {},
                    onPrepareOrResume = {},
                    onPauseIndexing = {},
                    onClearBookXRay = {},
                    onConfirmCellular = {},
                    onDismissCellularConfirm = {},
                    onRefineCurrentChapter = {},
                    nonEInkMode = nonEInkMode,
                    hostedInSheet = hostedInSheet,
                )
            }
        }

        // Non-E-Ink bottom sheet uses "Close X-Ray" downward chevron with >= 40.dp hit target
        val closeNode = composeRule.onNodeWithContentDescription("Close X-Ray")
        closeNode.assertIsDisplayed()
        val closeBounds = closeNode.getBoundsInRoot()
        assertTrue(
            "Close X-Ray height should be >= 40.dp, was ${closeBounds.bottom - closeBounds.top}",
            (closeBounds.bottom - closeBounds.top) >= 39.5.dp,
        )
        closeNode.performClick()
        assertEquals(1, backClicks)

        // Strict E-Ink push route keeps standard "Back" arrow affordance
        nonEInkMode = false
        hostedInSheet = false
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed().performClick()
        assertEquals(2, backClicks)
    }

    @Config(qualifiers = "w704dp-h533dp-hdpi")
    @Test
    fun `hosted XRayScreen and XRayEntityCardSheet center horizontally and clear symmetric cutouts on wide 704dp screen`() {
        var showEntityCard by mutableStateOf(false)
        val sampleState = previewSampleXRayState(XRayTab.CHAPTERS)
        val card = sampleState.visibleEntities.first()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.size(width = 704.dp, height = 533.dp)) {
                    EInkAnimatedBottomSheet(
                        visible = true,
                        onDismiss = {},
                    ) {
                        XRayScreen(
                            bookId = "book_1",
                            bookTitle = "The Way of Kings",
                            xrayState = sampleState,
                            isOnline = true,
                            canRefineOnline = true,
                            onBack = {},
                            onOpenConfig = {},
                            onSelectTab = {},
                            onStepRecentBlock = {},
                            onRecapPageChange = {},
                            onRecapTotalPagesChange = {},
                            onSearchQueryChanged = {},
                            onIndexPageChange = {},
                            onIndexTotalPagesChange = {},
                            onOpenEntityCard = {},
                            onDismissEntityCard = {},
                            onPrepareOrResume = {},
                            onPauseIndexing = {},
                            onClearBookXRay = {},
                            onConfirmCellular = {},
                            onDismissCellularConfirm = {},
                            onRefineCurrentChapter = {},
                            appliedHorizontalCutoutDp = 40.dp,
                            nonEInkMode = true,
                            hostedInSheet = true,
                            modifier = Modifier.testTag("hosted_xray_sheet"),
                        )
                    }
                    EInkAnimatedBottomSheet(
                        value = if (showEntityCard) card else null,
                        onDismiss = {},
                    ) { activeCard ->
                        XRayEntityCardSheet(
                            card = activeCard,
                            onDismiss = {},
                            horizontalCutoutInset = 40.dp,
                            hostedInSheet = true,
                            modifier = Modifier.testTag("hosted_entity_sheet"),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 704dp viewport with 40dp horizontal cutout -> XRayScreen Chapters toggle clears 40dp on left and right and centers
        val chaptersBounds = composeRule.onNodeWithText("Chapters").getUnclippedBoundsInRoot()
        assertTrue("Expected Chapters left >= 40.dp, was ${chaptersBounds.left}", chaptersBounds.left >= 40.dp)
        val xrayTabLeft = chaptersBounds.left
        val indexBounds = composeRule.onNodeWithText("Index").getUnclippedBoundsInRoot()
        val xrayTabRightGap = 704.dp - indexBounds.right
        assertTrue(
            "Expected symmetric centering on 704dp (left=$xrayTabLeft, right=$xrayTabRightGap)",
            kotlin.math.abs(xrayTabLeft.value - xrayTabRightGap.value) <= 2f,
        )

        // Show entity card -> verify entity card header clears 40dp on both left and right and is horizontally centered
        showEntityCard = true
        composeRule.waitForIdle()
        val closeBounds = composeRule.onNodeWithContentDescription("Close X-Ray card").getUnclippedBoundsInRoot()
        val badgeBounds = composeRule.onNodeWithText("PEOPLE").getUnclippedBoundsInRoot()
        val headerLeftEdge = badgeBounds.left - 6.dp // XRayCategoryBadge has 6.dp inner horizontal padding
        assertTrue("Expected sheet left >= 40.dp, was $headerLeftEdge", headerLeftEdge >= 40.dp)
        assertTrue("Expected close right <= 664.dp, was ${closeBounds.right}", closeBounds.right <= 664.dp)
        val leftGap = headerLeftEdge
        val rightGap = 704.dp - closeBounds.right
        assertTrue(
            "Expected symmetric centering for XRayEntityCardSheet (left=$leftGap, right=$rightGap)",
            kotlin.math.abs(leftGap.value - rightGap.value) <= 2f,
        )
    }

    @Test
    fun `WordLookupSheet multi-entity pill switcher switches cards and steps overflowing pill pages in E-Ink mode`() {
        val matches = listOf(
            XRayEntityCard(
                entityId = "dalinar",
                category = XRayEntityCategory.CHARACTER,
                canonicalName = "Dalinar Kholin",
                aliases = emptyList(),
                firstBlockIndex = 0,
                latestBio = "Highprince DalinarBioText leading the coalition.",
                timeline = emptyList(),
                lastSeenBlockIndex = 3,
            ),
            XRayEntityCard(
                entityId = "adolin",
                category = XRayEntityCategory.CHARACTER,
                canonicalName = "Adolin Kholin",
                aliases = emptyList(),
                firstBlockIndex = 0,
                latestBio = "Duelist AdolinBioText.",
                timeline = emptyList(),
                lastSeenBlockIndex = 3,
            ),
            XRayEntityCard(
                entityId = "jasnah",
                category = XRayEntityCategory.CHARACTER,
                canonicalName = "Jasnah Kholin",
                aliases = emptyList(),
                firstBlockIndex = 0,
                latestBio = "Scholar JasnahBioText.",
                timeline = emptyList(),
                lastSeenBlockIndex = 3,
            ),
            XRayEntityCard(
                entityId = "navani",
                category = XRayEntityCategory.CHARACTER,
                canonicalName = "Navani Kholin",
                aliases = emptyList(),
                firstBlockIndex = 0,
                latestBio = "Artifabrian NavaniBioText.",
                timeline = emptyList(),
                lastSeenBlockIndex = 3,
            ),
        )
        val sheetState = WordLookupSheetState(
            docId = "book_1",
            tappedWord = "Kholin",
            expandedPhrase = "Highprince Kholin",
            globalCharOffset = 1500,
            matchedEntity = matches.first(),
            matchedEntities = matches,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                WordLookupSheet(
                    state = sheetState,
                    onExplainOnline = {},
                    onDismiss = {},
                    nonEInkMode = false,
                )
            }
        }
        composeRule.waitForIdle()

        // Initially displays first card and overflowing pill chevrons ("Previous matches" disabled, "Next matches" enabled)
        composeRule.onNodeWithText("Highprince DalinarBioText leading the coalition.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Previous matches").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Next matches").assertIsEnabled()

        // Clicking visible second pill switches displayed card
        composeRule.onNodeWithText("Adolin Kholin").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Duelist AdolinBioText.").assertIsDisplayed()

        // Step to next pill page via > chevron and select a pill on page 2
        composeRule.onNodeWithContentDescription("Next matches").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Previous matches").assertIsEnabled()
        val lastCardName = matches.last().canonicalName
        composeRule.onNodeWithText(lastCardName).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Artifabrian NavaniBioText.").assertIsDisplayed()
    }

    @Test
    fun `XRayScreen and BookDetailsSheet display actionable waiting-for-Wi-Fi and offline states`() {
        val base = previewSampleXRayState(XRayTab.CHAPTERS)
        val queuedState = XRayBookStateEntity(
            docId = "book_1",
            contentHash = "abc",
            modelId = XRayModelCatalog.FLASH_MODEL_ID,
            status = XRayBookIndexStatus.QUEUED.name,
            totalBlocks = 0,
            completedBlocks = 0,
            estimatedTokens = 0,
            updatedAtMs = 1_000L,
            requestedOnCellular = false,
            targetBlocks = 8,
        )
        var xrayState by mutableStateOf(
            base.copy(
                isOnline = true,
                isUnmeteredWifi = false,
                bookStatesByDocId = mapOf("book_1" to queuedState),
                recapSnapshot = base.recapSnapshot!!.copy(
                    status = XRayBookIndexStatus.QUEUED,
                    completedBlocks = 0,
                    totalBlocks = 0,
                    targetBlocks = 8,
                    effectiveCutoff = 0,
                ),
            ),
        )
        var isOnline by mutableStateOf(true)
        var showDetails by mutableStateOf(false)
        var detailsBookState by mutableStateOf(queuedState)
        var detailsUnmetered by mutableStateOf(false)
        val meteredNowCalls = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                if (!showDetails) {
                    XRayScreen(
                        bookId = "book_1",
                        bookTitle = "The Way of Kings",
                        xrayState = xrayState,
                        isOnline = isOnline,
                        canRefineOnline = true,
                        onBack = { showDetails = true },
                        onOpenConfig = {},
                        onSelectTab = {},
                        onStepRecentBlock = {},
                        onRecapPageChange = {},
                        onRecapTotalPagesChange = {},
                        onSearchQueryChanged = {},
                        onIndexPageChange = {},
                        onIndexTotalPagesChange = {},
                        onOpenEntityCard = {},
                        onDismissEntityCard = {},
                        onPrepareOrResume = {},
                        onIndexNowOnMetered = { meteredNowCalls += it },
                        onPauseIndexing = {},
                        onClearBookXRay = {},
                        onConfirmCellular = {},
                        onDismissCellularConfirm = {},
                        onRefineCurrentChapter = {},
                    )
                } else {
                    BookDetailsSheet(
                        book = ReaderDocumentEntity(
                            id = "book_1",
                            kind = DocumentKinds.BOOK,
                            location = DocumentLocations.LATER,
                            shelf = "currently_reading",
                            title = "The Way of Kings",
                            isDownloaded = true,
                        ),
                        isDownloading = false,
                        onSetStatus = { _, _ -> },
                        onToggleFavorite = {},
                        onOpenBook = {},
                        onDownloadBook = {},
                        onRemoveDownload = {},
                        onDismiss = {},
                        xrayBookState = detailsBookState,
                        xrayHasApiKey = true,
                        onPrepareOrResumeXRay = {},
                        onPauseXRay = {},
                        isOnline = isOnline,
                        isUnmeteredWifi = detailsUnmetered,
                        onIndexNowOnMetered = { meteredNowCalls += it },
                    )
                }
            }
        }

        // 1. Metered Wi-Fi waiting banner + "Queued" pill + "Index Now" button & top-bar menu item
        composeRule.onNodeWithText("Waiting for unmetered Wi-Fi").assertIsDisplayed()
        composeRule.onNodeWithText("Connected network is metered").assertIsDisplayed()
        composeRule.onNodeWithText("Queued").assertIsDisplayed()
        composeRule.onNodeWithText("Index Now").assertIsDisplayed().performClick()
        assertEquals(listOf("book_1"), meteredNowCalls)

        composeRule.onNodeWithText("Queued").performClick()
        composeRule.waitForIdle()
        // Both header CTA and picker menu item show "Index Now" while menu is open
        assertEquals(2, composeRule.onAllNodesWithText("Index Now").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("Pause Indexing").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("X-Ray indexing status").performClick()
        composeRule.waitForIdle()

        // 2. Partial progress on metered Wi-Fi shows "Waiting for Wi-Fi (3/8)" and "3/8" pill
        xrayState = xrayState.copy(
            bookStatesByDocId = mapOf(
                "book_1" to queuedState.copy(completedBlocks = 3, totalBlocks = 34, targetBlocks = 8),
            ),
            recapSnapshot = xrayState.recapSnapshot!!.copy(
                completedBlocks = 3,
                totalBlocks = 34,
                targetBlocks = 8,
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Waiting for Wi-Fi (3/8)").assertIsDisplayed()
        composeRule.onNodeWithText("3/8").assertIsDisplayed()

        // 3. Offline state shows "Offline" pill, offline banner, and no "Index Now" button
        isOnline = false
        xrayState = xrayState.copy(
            isOnline = false,
            bookStatesByDocId = mapOf("book_1" to queuedState),
            recapSnapshot = xrayState.recapSnapshot!!.copy(
                completedBlocks = 0,
                totalBlocks = 0,
                targetBlocks = 8,
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Offline").assertIsDisplayed()
        composeRule.onNodeWithText("Offline — waiting to index").assertIsDisplayed()
        composeRule.onNodeWithText("Connect to resume indexing").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Index Now").fetchSemanticsNodes().isEmpty())

        // 4. BookDetailsSheet waiting-for-Wi-Fi + "Index Now" vs offline
        isOnline = true
        showDetails = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Waiting for Wi-Fi").assertIsDisplayed()
        composeRule.onNodeWithText("Pause").assertIsDisplayed()
        composeRule.onNodeWithText("Index Now").assertIsDisplayed().performClick()
        assertEquals(listOf("book_1", "book_1"), meteredNowCalls)

        isOnline = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Offline · queued").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Index Now").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `XRayScreen top bar does not duplicate bottom pager counter and IndexingProgressRingGlyph renders 0, partial, and 1`() {
        val longRecap = (1..180).joinToString(" ") { "Stormlight recap sentence $it echoes across the plateau." }
        val base = previewSampleXRayState(XRayTab.RECAP)
        var state by mutableStateOf(
            base.copy(
                recapPage = 0,
                recapSnapshot = base.recapSnapshot!!.copy(
                    status = XRayBookIndexStatus.INDEXING,
                    completedBlocks = 3,
                    totalBlocks = 12,
                    targetBlocks = 8,
                    storySoFar = longRecap,
                ),
            ),
        )
        var showGlyphSamples by mutableStateOf(false)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                if (!showGlyphSamples) {
                    XRayScreen(
                        bookId = "book_1",
                        bookTitle = "The Way of Kings",
                        xrayState = state,
                        isOnline = true,
                        canRefineOnline = true,
                        onBack = {},
                        onOpenConfig = {},
                        onSelectTab = {},
                        onStepRecentBlock = {},
                        onRecapPageChange = { state = state.copy(recapPage = it) },
                        onRecapTotalPagesChange = { state = state.copy(recapTotalPages = it) },
                        onSearchQueryChanged = {},
                        onIndexPageChange = {},
                        onIndexTotalPagesChange = {},
                        onOpenEntityCard = {},
                        onDismissEntityCard = {},
                        onPrepareOrResume = {},
                        onPauseIndexing = {},
                        onClearBookXRay = {},
                        onConfirmCellular = {},
                        onDismissCellularConfirm = {},
                        onRefineCurrentChapter = {},
                        nonEInkMode = false,
                    )
                } else {
                    Row {
                        IndexingProgressRingGlyph(
                            progress = 0f,
                            color = EInkTheme.colors.ink,
                            modifier = Modifier
                                .size(13.dp)
                                .semantics { contentDescription = "ring_0" },
                        )
                        IndexingProgressRingGlyph(
                            progress = 0.01f,
                            color = EInkTheme.colors.ink,
                            modifier = Modifier
                                .size(13.dp)
                                .semantics { contentDescription = "ring_min" },
                        )
                        IndexingProgressRingGlyph(
                            progress = 0.5f,
                            color = EInkTheme.colors.ink,
                            modifier = Modifier
                                .size(13.dp)
                                .semantics { contentDescription = "ring_half" },
                        )
                        IndexingProgressRingGlyph(
                            progress = 1f,
                            color = EInkTheme.colors.ink,
                            modifier = Modifier
                                .size(13.dp)
                                .semantics { contentDescription = "ring_full" },
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.waitForIdle()
            state.recapTotalPages >= 2
        }
        val expectedCounter = "1 / ${state.recapTotalPages}"
        val counterNodes = composeRule.onAllNodesWithText(expectedCounter).fetchSemanticsNodes()
        assertEquals(
            "Expected exactly 1 pager counter node ($expectedCounter) in bottom EInkPagerBar, got ${counterNodes.size}",
            1,
            counterNodes.size,
        )
        composeRule.onNodeWithText("3/8").assertIsDisplayed()

        showGlyphSamples = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("ring_0").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("ring_min").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("ring_half").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("ring_full").assertIsDisplayed()
    }

    @Test
    fun `XRayCellularConfirmDialog does not intercept Back when LocalEInkRouteActive is false`() {
        var routeActive by mutableStateOf(false)
        var dialogCancels = 0
        var outerBacks = 0
        var backDispatcher: OnBackPressedDispatcher? = null

        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            EInkTheme(nightMode = false, nonEInkMode = false) {
                BackHandler(enabled = true) { outerBacks++ }
                CompositionLocalProvider(LocalEInkRouteActive provides routeActive) {
                    XRayCellularConfirmDialog(
                        onUseCellular = {},
                        onQueueWifiOnly = {},
                        onCancel = { dialogCancels++ },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertNotNull(backDispatcher)

        composeRule.runOnIdle { backDispatcher!!.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(0, dialogCancels)
        assertEquals(1, outerBacks)

        routeActive = true
        composeRule.waitForIdle()
        composeRule.runOnIdle { backDispatcher!!.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(1, dialogCancels)
        assertEquals(1, outerBacks)
    }
}
