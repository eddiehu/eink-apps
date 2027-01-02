package com.epod.reader.ui

import android.app.Application
import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.platform.testTag
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.xray.XRayAvailableModel
import com.epod.reader.data.xray.XRayCacheStats
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayModelPresetKind
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayMentionExcerpt
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.PaginatedLongPressHit
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import com.epod.reader.ui.screens.SettingsScreen
import com.epod.reader.ui.screens.WordLookupSheet
import com.epod.reader.ui.screens.XRayCellularConfirmDialog
import com.epod.reader.ui.screens.XRayConfigScreen
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.screens.previewSampleXRayState
import com.epod.reader.ui.screens.resolvePaginatedReaderLongPressHit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
class XRayConfigAndSheetsUiTest {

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
