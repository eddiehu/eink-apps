package com.epod.reader.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.FootnoteDefinition
import com.epod.reader.engine.charLength
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TocEntry
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.ReaderFootnoteBox
import com.epod.reader.ui.screens.ReaderFootnoteReturnPill
import com.epod.reader.ui.screens.TocScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderMotionNavigationTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `resolveReaderPushParent maps all routes accurately`() {
        assertNull(resolveReaderPushParent(AppRoute.Home))
        assertTrue(isReaderRootRoute(AppRoute.Home))

        assertEquals(AppRoute.Home, resolveReaderPushParent(AppRoute.Reader("doc_1")))
        assertEquals(AppRoute.Home, resolveReaderPushParent(AppRoute.Settings))
        assertEquals(AppRoute.Settings, resolveReaderPushParent(AppRoute.Accounts))
        assertEquals(AppRoute.Settings, resolveReaderPushParent(AppRoute.UiFontPicker))
        assertEquals(AppRoute.Settings, resolveReaderPushParent(AppRoute.DevSettings))
        assertEquals(
            AppRoute.Accounts,
            resolveReaderPushParent(AppRoute.ConnectSource(ProviderType.READWISE, returnToAccounts = true)),
        )
        assertEquals(
            AppRoute.Home,
            resolveReaderPushParent(AppRoute.ConnectSource(ProviderType.FEEDBIN, returnToAccounts = false)),
        )
        assertFalse(isReaderRootRoute(AppRoute.Settings))
    }

    @Test
    fun `AppRoute Toc keeps isImmersiveReader true and isPaginatedScreen false in Non-E-Ink mode`() {
        val tocNonEInk = ReaderUiState(
            route = AppRoute.Toc("doc_1"),
            nonEInkMode = true,
        )
        assertTrue(tocNonEInk.isImmersiveReader)
        assertFalse(tocNonEInk.isPaginatedScreen)

        val tocEInk = ReaderUiState(
            route = AppRoute.Toc("doc_1"),
            nonEInkMode = false,
        )
        assertFalse(tocEInk.isImmersiveReader)
        assertTrue(tocEInk.isPaginatedScreen)
    }

    @Test
    fun `TocScreen in Non-E-Ink sheet mode hides page indicator and scrolls to active chapter`() {
        val blocks = (1..25).map { idx ->
            DocBlock.Paragraph(RichText("Paragraph $idx ".repeat(6).trim()))
        }
        val entries = (1..25).map { idx ->
            TocEntry(
                title = "Chapter $idx",
                blockIndex = idx - 1,
                charOffset = 0,
                depth = 0,
            )
        }
        val parsed = ParsedDocument(
            docId = "doc_1",
            title = "Sample Book",
            author = "Author",
            blocks = blocks,
            toc = entries,
            totalChars = blocks.sumOf { it.charLength() },
        )
        val targetOffset = parsed.globalCharOffset(20, 0)
        var selectedTitle: String? = null

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkAnimatedBottomSheet(
                    visible = true,
                    onDismiss = {},
                ) {
                    TocScreen(
                        toc = entries,
                        parsedDocument = parsed,
                        currentCharOffset = targetOffset,
                        tocPage = 0,
                        tocTotalPages = 4,
                        onBack = {},
                        onTocPageChange = {},
                        onTocTotalPagesChange = {},
                        onSelectEntry = { selectedTitle = it.title },
                        nonEInkMode = true,
                        hostedInSheet = true,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Page counter pill is hidden in Non-E-Ink scrollable mode
        composeRule.onNodeWithText("1 / 4").assertDoesNotExist()
        // Active chapter far down the list is scrolled into view
        composeRule.onNodeWithText("Chapter 21").assertIsDisplayed()
        composeRule.onNodeWithText("Chapter 21").performClick()
        composeRule.waitForIdle()
        assertEquals("Chapter 21", selectedTitle)
    }

    @Test
    fun `ReaderFootnoteReturnPill waits for footnote sheet exit animation completion`() {
        val sampleFootnote = FootnoteDefinition(
            id = "fn1",
            label = "1",
            paragraphs = listOf(RichText("Footnote explanation text.")),
        )
        var activeFootnote by mutableStateOf<FootnoteDefinition?>(sampleFootnote)
        var returnAnchor by mutableStateOf<ReaderReturnAnchor?>(
            ReaderReturnAnchor(charOffset = 42, sourcePageNumber = 3),
        )
        var isFootnoteMounted by mutableStateOf(true)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (returnAnchor != null && activeFootnote == null && !isFootnoteMounted) {
                        ReaderFootnoteReturnPill(
                            returnAnchor = returnAnchor!!,
                            onReturnToText = {},
                            onDismissReturn = {},
                        )
                    }
                    EInkAnimatedBottomSheet(
                        value = activeFootnote,
                        onDismiss = { activeFootnote = null },
                        onMountedChanged = { isFootnoteMounted = it },
                    ) { footnote ->
                        ReaderFootnoteBox(
                            footnote = footnote,
                            currentPage = 0,
                            nonEInkMode = true,
                            formatting = ReaderFormatting(),
                            readingFontSelection = com.epod.eink.ui.font.EInkFontSelection(),
                            userFonts = emptyList(),
                            onPageChange = {},
                            onTotalPagesChanged = {},
                            onJumpToNote = {},
                            onClickExternalUrl = {},
                            onDismiss = { activeFootnote = null },
                            hostedInSheet = true,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.mainClock.autoAdvance = false
        activeFootnote = null
        composeRule.mainClock.advanceTimeByFrame()
        // Still exiting: return pill must wait
        composeRule.onNodeWithText("Back to p. 3").assertDoesNotExist()

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        // Exit complete: return pill now visible
        composeRule.onNodeWithText("Back to p. 3").assertIsDisplayed()
    }

    @Test
    fun `FormattingSheet disables swipe-down dismiss when compact font picker sub-sheet is open`() {
        var sheetVisible by mutableStateOf(true)
        var canSwipeDismiss by mutableStateOf(true)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPickerHost {
                    Box(modifier = Modifier.fillMaxSize()) {
                        EInkAnimatedBottomSheet(
                            visible = sheetVisible,
                            onDismiss = { sheetVisible = false },
                            scrimColor = androidx.compose.ui.graphics.Color.Transparent,
                            dismissOnScrimTap = false,
                            swipeDismissEnabled = canSwipeDismiss,
                            canSwipeDismiss = { canSwipeDismiss },
                            fullScreenOverlay = false,
                            applyWindowInsets = false,
                        ) {
                            FormattingSheet(
                                formatting = ReaderFormatting(),
                                nightModeSetting = NightModeSetting.OFF,
                                nonEInkMode = true,
                                onSetFontSizeSp = {},
                                onSetLineHeightMultiplier = {},
                                onSetHorizontalMarginDp = {},
                                onSetVerticalMarginDp = {},
                                onSetJustified = {},
                                onSetNightModeSetting = {},
                                fontPickerMaxSheetHeight = 320.dp,
                                onSwipeDismissAllowedChanged = { canSwipeDismiss = it },
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertTrue(canSwipeDismiss)

        // Open compact font picker sub-sheet
        composeRule.onNodeWithContentDescription("Font: Literata").performClick()
        composeRule.waitForIdle()
        assertFalse(canSwipeDismiss)

        // Swiping down on sub-sheet must NOT dismiss FormattingSheet
        composeRule.onNodeWithText("Font (Feed)").performTouchInput {
            swipeDown(startY = 10f, endY = 180f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertTrue(sheetVisible)
    }
}
