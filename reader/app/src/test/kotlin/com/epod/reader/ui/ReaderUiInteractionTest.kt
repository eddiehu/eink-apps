package com.epod.reader.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.data.BookStatus
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TableCell
import com.epod.reader.engine.TableColumnAlign
import com.epod.reader.engine.TableRow
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.FinalPageInlineActionBar
import com.epod.reader.ui.screens.ReaderFootnoteReturnPill
import com.epod.reader.ui.screens.ReaderTableViewerSheet
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderUiInteractionTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `ReaderFootnoteReturnPill preserves divider and close button at 140pct and 200pct font scales`() {
        var returnClicks = 0
        var dismissClicks = 0
        var uiFontScalePercent by mutableIntStateOf(140)
        var systemFontScale by mutableFloatStateOf(1.0f)

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = systemFontScale),
            ) {
                EInkTheme(nightMode = false, uiFontScalePercent = uiFontScalePercent) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        ReaderFootnoteReturnPill(
                            returnAnchor = ReaderReturnAnchor(charOffset = 42, sourcePageNumber = 123456),
                            onReturnToText = { returnClicks++ },
                            onDismissReturn = { dismissClicks++ },
                        )
                    }
                }
            }
        }

        // 140% UI font scale
        val closeNode = composeRule.onNodeWithContentDescription("Stay at note")
        closeNode.assertIsDisplayed()
        val closeBounds140 = closeNode.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >=33.dp close button width at 140%, got ${closeBounds140.right - closeBounds140.left}",
            (closeBounds140.right - closeBounds140.left) >= 33.dp,
        )
        assertTrue("Expected pill to respect 280dp max width at 140%", closeBounds140.right <= 281.dp)

        composeRule.onNodeWithContentDescription("Back to p. 123456").performClick()
        closeNode.performClick()
        assertEquals(1, returnClicks)
        assertEquals(1, dismissClicks)

        // 200% system font scale
        uiFontScalePercent = 100
        systemFontScale = 2.0f
        composeRule.waitForIdle()

        closeNode.assertIsDisplayed()
        val closeBounds200 = closeNode.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >=33.dp close button width at 200%, got ${closeBounds200.right - closeBounds200.left}",
            (closeBounds200.right - closeBounds200.left) >= 33.dp,
        )
        assertTrue("Expected pill to respect 280dp max width at 200%", closeBounds200.right <= 281.dp)
        closeNode.performClick()
        assertEquals(2, dismissClicks)
    }

    @Test
    fun `BookDetailsSheet stacks status and download buttons vertically on Kompakt at 140pct font scale`() {
        var selectedStatus by mutableStateOf(BookStatus.READING)
        var removedCount = 0

        val book = ReaderDocumentEntity(
            id = "b1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            isDownloaded = true,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                BookDetailsSheet(
                    book = book,
                    isDownloading = false,
                    onSetStatus = { _, s -> selectedStatus = s },
                    onToggleFavorite = {},
                    onOpenBook = {},
                    onDownloadBook = {},
                    onRemoveDownload = { removedCount++ },
                    onDismiss = {},
                )
            }
        }

        val dnfNode = composeRule.onNodeWithText("Did Not Finish")
        val finishedNode = composeRule.onNodeWithText("Finished")
        val openNode = composeRule.onNodeWithText("Open Book")
        val removeNode = composeRule.onNodeWithText("Remove Download")

        dnfNode.assertIsDisplayed()
        removeNode.assertIsDisplayed()

        // Stacked buttons span full sheet inner width (~296dp on 320dp Kompakt) and stack vertically
        val finishedBounds = finishedNode.getUnclippedBoundsInRoot()
        val dnfBounds = dnfNode.getUnclippedBoundsInRoot()
        val openBounds = openNode.getUnclippedBoundsInRoot()
        val removeBounds = removeNode.getUnclippedBoundsInRoot()

        assertTrue("Expected Finished button to span full width", (finishedBounds.right - finishedBounds.left) >= 240.dp)
        assertTrue("Expected DNF button below Finished", dnfBounds.top >= finishedBounds.bottom)
        assertTrue("Expected Remove Download below Open Book", removeBounds.top >= openBounds.bottom)

        dnfNode.performClick()
        removeNode.performClick()
        assertEquals(BookStatus.DID_NOT_FINISH, selectedStatus)
        assertEquals(1, removedCount)
    }

    @Test
    fun `ReaderTopOverlayBar Aa button expands cleanly without clipping at 140pct font scale`() {
        var toggleFormattingCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                ReaderTopOverlayBar(
                    doc = ReaderDocumentEntity(
                        id = "a1",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Sample Article",
                    ),
                    hasToc = true,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onBack = {},
                    onToggleFormatting = { toggleFormattingCount++ },
                )
            }
        }

        val aaButton = composeRule.onNodeWithContentDescription("Formatting options")
        aaButton.assertIsDisplayed()
        val bounds = aaButton.getUnclippedBoundsInRoot()
        assertTrue((bounds.right - bounds.left) >= 36.dp)
        assertTrue((bounds.bottom - bounds.top) >= 36.dp)
        aaButton.performClick()
        assertEquals(1, toggleFormattingCount)
    }

    @Test
    fun `ReaderTableViewerSheet tonal Pinned toggle and pager controls respond interactively`() {
        var pinFirstColumn by mutableStateOf(true)
        var colPage by mutableIntStateOf(0)
        var dismissed = 0

        val wideTable = DocBlock.TableBlock(
            caption = RichText.plain("Benchmark Matrix"),
            columnCount = 5,
            columnAlignments = List(5) { TableColumnAlign.START },
            hasExplicitHeader = true,
            rows = listOf(
                TableRow(
                    isHeaderRow = true,
                    cells = listOf("Name", "C1", "C2", "C3", "C4").map { TableCell(RichText.plain(it), isHeader = true) },
                ),
                TableRow(
                    cells = listOf("Row1", "10", "20", "30", "40").map { TableCell(RichText.plain(it)) },
                ),
            ),
        )

        composeRule.setContent {
            EInkTheme(nightMode = true, nonEInkMode = true) {
                val density = LocalDensity.current
                ReaderTableViewerSheet(
                    table = wideTable,
                    titleLabel = "Benchmark Matrix",
                    colPage = colPage,
                    rowPage = 0,
                    pinFirstColumn = pinFirstColumn,
                    nonEInkMode = true,
                    formatting = ReaderFormatting(),
                    userFonts = emptyList(),
                    horizontalCutoutInset = 0.dp,
                    canOpenExternalUrls = true,
                    allowLinkActionSheetWithoutBrowser = true,
                    onColPageChange = { colPage = it },
                    onRowPageChange = {},
                    onTogglePinFirstColumn = { pinFirstColumn = !pinFirstColumn },
                    onReportPageBounds = { _, _ -> },
                    onOpenFootnote = {},
                    onJumpToBacklink = { _, _ -> },
                    onOpenLink = {},
                    onDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithText("Pinned").assertIsDisplayed().performClick()
        assertEquals(false, pinFirstColumn)
        composeRule.onNodeWithText("Pin 1").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Close table viewer").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun `ReaderTopOverlayBar exposes Share and Save to Later without Open in browser or Fetch full article`() {
        var shareClicks = 0
        var saveToLaterClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderTopOverlayBar(
                    doc = ReaderDocumentEntity(
                        id = "feed_share",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Article",
                        sourceUrl = "https://example.com/feed",
                    ),
                    hasToc = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onBack = {},
                    onSaveFeedToLater = { saveToLaterClicks++ },
                    onShare = { shareClicks++ },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Open original article in browser").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Fetch full article").assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Save to Later").assertIsDisplayed().performClick()
        assertEquals(1, saveToLaterClicks)

        composeRule.onNodeWithContentDescription("Share article").assertIsDisplayed().performClick()
        assertEquals(1, shareClicks)
    }

    @Test
    fun `FinalPageInlineActionBar renders inline Fetch full article above Favorite row and toggles fetching state`() {
        var isFetching by mutableStateOf(false)
        var fetchClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                FinalPageInlineActionBar(
                    doc = ReaderDocumentEntity(
                        id = "feed_final_fetch",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Article",
                    ),
                    onCompleteAction = {},
                    onMarkFeedUnseen = {},
                    showFetchFullArticle = true,
                    isFetchingFullArticle = isFetching,
                    onFetchFullArticle = { fetchClicks++ },
                )
            }
        }

        val fetchButton = composeRule.onNodeWithContentDescription("Fetch full article")
        fetchButton.assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Fetch full article").assertIsDisplayed()
        val fetchBounds = fetchButton.getUnclippedBoundsInRoot()
        val favoriteBounds = composeRule.onNodeWithContentDescription("Add to favorites").getUnclippedBoundsInRoot()
        assertTrue("Expected Fetch full article above Favorite row", fetchBounds.bottom <= favoriteBounds.top)

        fetchButton.performClick()
        assertEquals(1, fetchClicks)

        isFetching = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Fetching full article…").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Fetch full article").assertIsNotEnabled()
    }
}
