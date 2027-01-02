package com.epod.reader.ui

import android.app.Application
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.components.IndexingProgressRingGlyph
import com.epod.reader.ui.screens.formatXRayHeaderBadge
import com.epod.reader.ui.screens.previewSampleXRayState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.state.XRayTab

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class XRayScreenUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true)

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

}
