package com.epod.reader.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.isReaderSwipeBackEnabled
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.FootnoteDefinition
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ProvisionalBookPageEstimate
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TableCell
import com.epod.reader.engine.TableColumnAlign
import com.epod.reader.engine.TableRow
import com.epod.reader.engine.TocEntry
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayEntityCategory
import com.epod.reader.engine.XRayEntityTimelineEntry
import com.epod.reader.engine.charLength
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.PaginatedPagerSyncAction
import com.epod.reader.ui.screens.ReaderFootnoteBox
import com.epod.reader.ui.screens.ReaderFootnoteReturnPill
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.TocScreen
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.screens.computePaginatedSpreadCount
import com.epod.reader.ui.screens.previewSampleXRayState
import com.epod.reader.ui.screens.resolvePageIndexForSpread
import com.epod.reader.ui.screens.resolvePaginatedPagerSyncAction
import com.epod.reader.ui.screens.resolvePaginatedSpreadIndex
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
        assertEquals(AppRoute.Settings, resolveReaderPushParent(AppRoute.AppearanceSettings))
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

    @Test
    fun `paginated spread index mapping handles single-pane, even and odd dual-pane, and bounds`() {
        assertEquals(0, computePaginatedSpreadCount(pageCount = 0, isSpreadMode = false))
        assertEquals(0, computePaginatedSpreadCount(pageCount = 0, isSpreadMode = true))
        assertEquals(5, computePaginatedSpreadCount(pageCount = 5, isSpreadMode = false))
        assertEquals(3, computePaginatedSpreadCount(pageCount = 5, isSpreadMode = true))
        assertEquals(3, computePaginatedSpreadCount(pageCount = 6, isSpreadMode = true))

        // Single-pane mapping
        assertEquals(0, resolvePaginatedSpreadIndex(pageIndex = -1, pageCount = 5, isSpreadMode = false))
        assertEquals(3, resolvePaginatedSpreadIndex(pageIndex = 3, pageCount = 5, isSpreadMode = false))
        assertEquals(4, resolvePaginatedSpreadIndex(pageIndex = 99, pageCount = 5, isSpreadMode = false))
        assertEquals(3, resolvePageIndexForSpread(spreadIndex = 3, pageCount = 5, isSpreadMode = false))

        // Dual-pane mapping (always even-aligned)
        assertEquals(0, resolvePaginatedSpreadIndex(pageIndex = 0, pageCount = 5, isSpreadMode = true))
        assertEquals(0, resolvePaginatedSpreadIndex(pageIndex = 1, pageCount = 5, isSpreadMode = true))
        assertEquals(1, resolvePaginatedSpreadIndex(pageIndex = 2, pageCount = 5, isSpreadMode = true))
        assertEquals(1, resolvePaginatedSpreadIndex(pageIndex = 3, pageCount = 5, isSpreadMode = true))
        assertEquals(2, resolvePaginatedSpreadIndex(pageIndex = 4, pageCount = 5, isSpreadMode = true))
        assertEquals(0, resolvePageIndexForSpread(spreadIndex = 0, pageCount = 5, isSpreadMode = true))
        assertEquals(2, resolvePageIndexForSpread(spreadIndex = 1, pageCount = 5, isSpreadMode = true))
        assertEquals(4, resolvePageIndexForSpread(spreadIndex = 2, pageCount = 5, isSpreadMode = true))
        assertEquals(4, resolvePageIndexForSpread(spreadIndex = 9, pageCount = 5, isSpreadMode = true))
    }

    @Test
    fun `resolvePaginatedPagerSyncAction separates swipe commits, volume steps, and jump or repagination snaps`() {
        // User swipe already committed -> targetSpread == lastSyncedSpread -> NONE
        assertEquals(
            PaginatedPagerSyncAction.NONE,
            resolvePaginatedPagerSyncAction(
                targetSpread = 2,
                currentPagerSpread = 2,
                lastSyncedSpread = 2,
                readerJumpSeq = 1L,
                lastHandledJumpSeq = 1L,
                isScrollInProgress = false,
            ),
        )
        // Volume key step -> targetSpread != lastSyncedSpread, jumpSeq unchanged -> ANIMATE_TO_TARGET
        assertEquals(
            PaginatedPagerSyncAction.ANIMATE_TO_TARGET,
            resolvePaginatedPagerSyncAction(
                targetSpread = 3,
                currentPagerSpread = 2,
                lastSyncedSpread = 2,
                readerJumpSeq = 1L,
                lastHandledJumpSeq = 1L,
                isScrollInProgress = false,
            ),
        )
        // External update where pager is already on target -> NONE
        assertEquals(
            PaginatedPagerSyncAction.NONE,
            resolvePaginatedPagerSyncAction(
                targetSpread = 3,
                currentPagerSpread = 3,
                lastSyncedSpread = 2,
                readerJumpSeq = 1L,
                lastHandledJumpSeq = 1L,
                isScrollInProgress = false,
            ),
        )
        // readerJumpSeq incremented -> SNAP_TO_TARGET (even during active scroll)
        assertEquals(
            PaginatedPagerSyncAction.SNAP_TO_TARGET,
            resolvePaginatedPagerSyncAction(
                targetSpread = 4,
                currentPagerSpread = 1,
                lastSyncedSpread = 1,
                readerJumpSeq = 2L,
                lastHandledJumpSeq = 1L,
                isScrollInProgress = true,
            ),
        )
        // Repagination -> SNAP_TO_TARGET
        assertEquals(
            PaginatedPagerSyncAction.SNAP_TO_TARGET,
            resolvePaginatedPagerSyncAction(
                targetSpread = 2,
                currentPagerSpread = 1,
                lastSyncedSpread = 1,
                readerJumpSeq = 1L,
                lastHandledJumpSeq = 1L,
                isScrollInProgress = false,
                repaginated = true,
            ),
        )
    }

    @Test
    fun `paginated Non-E-Ink ReaderScreen supports HorizontalPager swipe, tap zones, volume step, jump snap, and overlay lock`() {
        val paginatedDoc = createSamplePaginatedDocument(pageCount = 5, dualPane = false)
        var currentPage by mutableIntStateOf(0)
        var readerJumpSeq by mutableLongStateOf(0L)
        var showOverlay by mutableStateOf(false)
        val goToCalls = mutableListOf<Int>()
        var prevCalls = 0
        var nextCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity(),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = paginatedDoc,
                    currentPage = currentPage,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = showOverlay,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    readerJumpSeq = readerJumpSeq,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = { prevCalls++ },
                    onNextPage = { nextCalls++ },
                    onGoToPage = { page ->
                        goToCalls += page
                        currentPage = page
                    },
                    onToggleOverlay = { showOverlay = !showOverlay },
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        val pager = composeRule.onNodeWithTag("reader_paginated_pager")
        pager.assertIsDisplayed()

        // 1. Horizontal swipe left advances page 0 -> 1 via onGoToPage
        pager.performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(1, currentPage)
        assertEquals(listOf(1), goToCalls)

        // 2. Tap right third (NEXT_PAGE) animates pager to page 2 without calling onNextPage
        pager.performTouchInput {
            click(Offset(width * 0.85f, height * 0.5f))
        }
        composeRule.waitForIdle()
        assertEquals(2, currentPage)
        assertEquals(listOf(1, 2), goToCalls)
        assertEquals(0, nextCalls)

        // 3. Tap left third (PREV_PAGE) animates pager back to page 1 without calling onPrevPage
        pager.performTouchInput {
            click(Offset(width * 0.15f, height * 0.5f))
        }
        composeRule.waitForIdle()
        assertEquals(1, currentPage)
        assertEquals(listOf(1, 2, 1), goToCalls)
        assertEquals(0, prevCalls)

        // 4. Volume-key step (currentPage updated with unchanged readerJumpSeq) animates without redundant onGoToPage
        val goToCountBeforeVolume = goToCalls.size
        currentPage = 2
        composeRule.waitForIdle()
        assertEquals(goToCountBeforeVolume, goToCalls.size)
        composeRule.onNodeWithContentDescription("Sample Page 3 Content").assertIsDisplayed()

        // 5. readerJumpSeq snap jumps directly to page 4 without redundant onGoToPage
        currentPage = 4
        readerJumpSeq = 1L
        composeRule.waitForIdle()
        assertEquals(goToCountBeforeVolume, goToCalls.size)
        composeRule.onNodeWithContentDescription("Sample Page 5 Content").assertIsDisplayed()

        // 6. Overlay open locks userScrollEnabled so horizontal swipe does not change pages
        showOverlay = true
        composeRule.waitForIdle()
        pager.performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(4, currentPage)
        assertEquals(goToCountBeforeVolume, goToCalls.size)
    }

    @Test
    fun `paginated Non-E-Ink dual-pane HorizontalPager commits even-aligned spread page indices`() {
        val paginatedDoc = createSamplePaginatedDocument(pageCount = 5, dualPane = true)
        var currentPage by mutableIntStateOf(0)
        val goToCalls = mutableListOf<Int>()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity(),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = paginatedDoc,
                    currentPage = currentPage,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    supportsDualPane = true,
                    isDualPane = true,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = {},
                    onNextPage = {},
                    onGoToPage = { page ->
                        goToCalls += page
                        currentPage = page
                    },
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        val pager = composeRule.onNodeWithTag("reader_paginated_pager")
        pager.assertIsDisplayed()

        pager.performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(2, currentPage)
        assertEquals(listOf(2), goToCalls)

        pager.performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(4, currentPage)
        assertEquals(listOf(2, 4), goToCalls)
    }

    @Test
    fun `E-Ink paginated ReaderScreen omits HorizontalPager and keeps discrete swipe fallback`() {
        val paginatedDoc = createSamplePaginatedDocument(pageCount = 3, dualPane = false)
        var nextCalls = 0
        var goToCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderScreen(
                    doc = sampleArticleEntity(),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = paginatedDoc,
                    currentPage = 0,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = false,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = {},
                    onNextPage = { nextCalls++ },
                    onGoToPage = { goToCalls++ },
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("reader_paginated_pager").assertDoesNotExist()
        composeRule.onRoot().performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(0, goToCalls)
        assertEquals(1, nextCalls)
    }

    @Test
    fun `isReaderSwipeBackEnabled disables swipe-back when paginated or any inner Reader modal, overlay, or anchor is active`() {
        val readerRoute = AppRoute.Reader("doc_1")
        val cleanContinuous = ReaderUiState(
            route = readerRoute,
            nonEInkMode = true,
            readerPaginationEnabled = false,
        )
        assertTrue(isReaderSwipeBackEnabled(AppRoute.Settings, cleanContinuous))
        assertTrue(isReaderSwipeBackEnabled(readerRoute, cleanContinuous))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(readerPaginationEnabled = true)))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(route = AppRoute.Toc("doc_1"))))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(activeFootnoteId = "fn1")))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(selectedLinkUrl = "https://example.com")))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(activeTableBlockIndex = 2)))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(activeImageAlt = ImageAltText(primary = "Diagram"))))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(confirmAction = ConfirmAction.ARCHIVE_ARTICLE)))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(showFormattingSheet = true)))
        assertFalse(isReaderSwipeBackEnabled(readerRoute, cleanContinuous.copy(showOverlay = true)))
        assertFalse(
            isReaderSwipeBackEnabled(
                readerRoute,
                cleanContinuous.copy(footnoteReturnAnchor = ReaderReturnAnchor(charOffset = 10, sourcePageNumber = 1)),
            ),
        )
    }

    @Test
    fun `paginated ReaderScreen repagination shrinking pageCount does not emit spurious onGoToPage`() {
        var paginatedDoc by mutableStateOf(createSamplePaginatedDocument(pageCount = 10, dualPane = false))
        var currentPage by mutableIntStateOf(8)
        val goToCalls = mutableListOf<Int>()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity(),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = paginatedDoc,
                    currentPage = currentPage,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = {},
                    onNextPage = {},
                    onGoToPage = { page ->
                        goToCalls += page
                        currentPage = page
                    },
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        // Shrink pageCount from 10 -> 5 with same contentStamp while anchored at page 3
        paginatedDoc = createSamplePaginatedDocument(pageCount = 5, dualPane = false)
        currentPage = 3
        composeRule.waitForIdle()

        assertTrue(
            "Expected no spurious onGoToPage(4) during repagination shrink, got $goToCalls",
            goToCalls.isEmpty(),
        )
    }

    @Test
    fun `continuous-scroll ReaderScreen FormattingSheet animates visibility from false to true`() {
        var showFormattingSheet by mutableStateOf(false)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity(),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = null,
                    currentPage = 0,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = false,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = showFormattingSheet,
                    confirmAction = ConfirmAction.NONE,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = {},
                    onNextPage = {},
                    onGoToPage = {},
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = { showFormattingSheet = !showFormattingSheet },
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Font: Literata").assertDoesNotExist()

        composeRule.mainClock.autoAdvance = false
        showFormattingSheet = true
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(60L)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Font: Literata").assertExists()

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Font: Literata").assertIsDisplayed()
    }

    @Test
    fun `ReaderScreen table modal open and exit gates ReaderFootnoteReturnPill on isTableModalMounted`() {
        val tableBlock = DocBlock.TableBlock(
            caption = RichText.plain("Benchmark Table"),
            columnCount = 2,
            columnAlignments = listOf(TableColumnAlign.START, TableColumnAlign.END),
            hasExplicitHeader = true,
            rows = listOf(
                TableRow(
                    isHeaderRow = true,
                    cells = listOf(
                        TableCell(RichText.plain("Metric"), isHeader = true),
                        TableCell(RichText.plain("Value"), isHeader = true),
                    ),
                ),
                TableRow(
                    cells = listOf(
                        TableCell(RichText.plain("Latency")),
                        TableCell(RichText.plain("12 ms")),
                    ),
                ),
            ),
        )
        val parsedWithTable = ParsedDocument(
            docId = "doc_pager",
            title = "Sample Paginated Article",
            author = "Author",
            blocks = listOf(
                DocBlock.Paragraph(RichText("Sample text content.")),
                tableBlock,
            ),
            toc = emptyList(),
            totalChars = 500,
        )
        val paginatedDoc = createSamplePaginatedDocument(pageCount = 2, dualPane = false)
        var activeTableBlockIndex by mutableStateOf<Int?>(1)
        val returnAnchor = ReaderReturnAnchor(charOffset = 42, sourcePageNumber = 3)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity(),
                    parsedDocument = parsedWithTable,
                    paginatedDocument = paginatedDoc,
                    currentPage = 0,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    footnoteReturnAnchor = returnAnchor,
                    activeTableBlockIndex = activeTableBlockIndex,
                    activeTableTitle = "Benchmark Table",
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = {},
                    onNextPage = {},
                    onGoToPage = {},
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    onDismissTableViewer = { activeTableBlockIndex = null },
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Benchmark Table").assertIsDisplayed()
        composeRule.onNodeWithText("Back to p. 3").assertDoesNotExist()

        // Closing table modal keeps it mounted during 160ms exit and withholds return pill until unmount completes
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithContentDescription("Close table viewer").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(null, activeTableBlockIndex)
        composeRule.onNodeWithText("Benchmark Table").assertExists()
        composeRule.onNodeWithText("Back to p. 3").assertDoesNotExist()

        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Benchmark Table").assertDoesNotExist()
        composeRule.onNodeWithText("Back to p. 3").assertIsDisplayed()
    }

    @Test
    fun `paginated Non-E-Ink HorizontalPager boundary taps on incomplete doc trigger onNextPage and onPrevPage`() {
        val midChapterPartial = createSamplePaginatedDocument(
            pageCount = 2,
            dualPane = false,
            startOffsetBase = 1_000,
            totalChars = 5_000,
            isFinalChapter = false,
            isComplete = false,
            provisionalEstimate = ProvisionalBookPageEstimate(pageOffset = 10, totalPages = 50),
        )
        var currentPage by mutableIntStateOf(1)
        var nextCalls = 0
        var prevCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity().copy(kind = DocumentKinds.BOOK),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = midChapterPartial,
                    currentPage = currentPage,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = { prevCalls++ },
                    onNextPage = { nextCalls++ },
                    onGoToPage = { currentPage = it },
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        // Tap right edge at last page of non-final partial chapter -> invokes onNextPage()
        composeRule.onNodeWithTag("reader_paginated_pager").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(right * 0.9f, centerY))
        }
        composeRule.waitForIdle()
        assertEquals(1, nextCalls)
        assertEquals(0, prevCalls)

        // Tap left edge -> animates to page 0 inside chapter without calling onPrevPage() yet
        composeRule.onNodeWithTag("reader_paginated_pager").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(right * 0.1f, centerY))
        }
        composeRule.waitForIdle()
        assertEquals(0, currentPage)
        assertEquals(0, prevCalls)

        // Tap left edge again at page 0 with startCharOffset > 0 -> invokes onPrevPage()
        composeRule.onNodeWithTag("reader_paginated_pager").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(right * 0.1f, centerY))
        }
        composeRule.waitForIdle()
        assertEquals(1, prevCalls)
    }

    @Test
    fun `paginated Non-E-Ink HorizontalPager boundary swipes on incomplete doc trigger onNextPage and onPrevPage`() {
        val midChapterPartial = createSamplePaginatedDocument(
            pageCount = 2,
            dualPane = false,
            startOffsetBase = 1_000,
            totalChars = 5_000,
            isFinalChapter = false,
            isComplete = false,
            provisionalEstimate = ProvisionalBookPageEstimate(pageOffset = 10, totalPages = 50),
        )
        var currentPage by mutableIntStateOf(1)
        var nextCalls = 0
        var prevCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity().copy(kind = DocumentKinds.BOOK),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = midChapterPartial,
                    currentPage = currentPage,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = { prevCalls++ },
                    onNextPage = { nextCalls++ },
                    onGoToPage = { currentPage = it },
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        // Swipe left at last page of non-final partial chapter -> overscroll invokes onNextPage() once
        composeRule.onNodeWithTag("reader_paginated_pager").performTouchInput {
            swipeLeft()
        }
        composeRule.waitForIdle()
        assertEquals(1, nextCalls)
        assertEquals(0, prevCalls)

        // Swipe right -> settles on page 0 inside chapter without calling onPrevPage() yet
        composeRule.onNodeWithTag("reader_paginated_pager").performTouchInput {
            swipeRight()
        }
        composeRule.waitForIdle()
        assertEquals(0, currentPage)
        assertEquals(0, prevCalls)

        // Swipe right again at spread 0 with startCharOffset > 0 -> overscroll invokes onPrevPage() once
        composeRule.onNodeWithTag("reader_paginated_pager").performTouchInput {
            swipeRight()
        }
        composeRule.waitForIdle()
        assertEquals(1, prevCalls)
    }

    @Test
    fun `paginated HorizontalPager active swipe settling during isComplete upgrade emits no stale onGoToPage`() {
        val partialDoc = createSamplePaginatedDocument(
            pageCount = 4,
            dualPane = false,
            startOffsetBase = 1_000,
            totalChars = 3_000,
            isFinalChapter = false,
            isComplete = false,
            provisionalEstimate = ProvisionalBookPageEstimate(pageOffset = 10, totalPages = 30),
        )
        val completeDoc = createSamplePaginatedDocument(
            pageCount = 20,
            dualPane = false,
            startOffsetBase = 0,
            totalChars = 2_000,
            isFinalChapter = true,
            isComplete = true,
        )
        var paginatedDoc by mutableStateOf(partialDoc)
        var currentPage by mutableIntStateOf(1)
        val goToCalls = mutableListOf<Int>()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    doc = sampleArticleEntity().copy(kind = DocumentKinds.BOOK),
                    parsedDocument = sampleParsedDocument(),
                    paginatedDocument = paginatedDoc,
                    currentPage = currentPage,
                    formatting = ReaderFormatting(),
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = true,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onViewportMeasured = { _, _, _, _, _, _ -> },
                    onPrevPage = {},
                    onNextPage = {},
                    onGoToPage = { page ->
                        goToCalls += page
                        currentPage = page
                    },
                    onToggleOverlay = {},
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        // Start a swipe animation without letting it settle, then upgrade partialDoc -> completeDoc
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("reader_paginated_pager").performTouchInput {
            swipeLeft(startX = right * 0.85f, endX = right * 0.25f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeByFrame()

        paginatedDoc = completeDoc
        currentPage = 11
        composeRule.mainClock.advanceTimeBy(400L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertTrue(
            "Expected no stale onGoToPage from settled partial swipe during completion upgrade, got $goToCalls",
            goToCalls.isEmpty(),
        )
        assertEquals(11, currentPage)
    }

    @Test
    fun `XRayEntityCardSheet hosted in EInkAnimatedBottomSheet dismisses on swipeDown without dismissing outer XRayScreen`() {
        val card = XRayEntityCard(
            entityId = "kaladin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin Stormblessed",
            aliases = listOf("Bridgeboy"),
            firstBlockIndex = 0,
            latestBio = "Former army surgeon turned spearman assigned to Bridge Four.",
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 1,
                    blockTitle = "Chapter 2: Honor Is Dead",
                    bioSnapshot = "",
                    eventInBlock = "Survived the chasm run.",
                ),
            ),
            lastSeenBlockIndex = 1,
        )
        var outerXRayOpen by mutableStateOf(true)
        var xrayState by mutableStateOf(
            previewSampleXRayState(XRayTab.INDEX).copy(selectedEntityCard = card),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkAnimatedBottomSheet(
                        visible = outerXRayOpen,
                        onDismiss = { outerXRayOpen = false },
                        swipeDismissEnabled = xrayState.selectedEntityCard == null &&
                            xrayState.cellularConfirmDocId == null,
                    ) {
                        XRayScreen(
                            bookId = "book_1",
                            bookTitle = "The Way of Kings",
                            xrayState = xrayState,
                            isOnline = true,
                            canRefineOnline = true,
                            onBack = { outerXRayOpen = false },
                            onOpenConfig = {},
                            onSelectTab = { xrayState = xrayState.copy(activeTab = it) },
                            onStepRecentBlock = {},
                            onRecapPageChange = {},
                            onRecapTotalPagesChange = {},
                            onSelectEntityFilter = {},
                            onSearchQueryChanged = {},
                            onIndexPageChange = {},
                            onIndexTotalPagesChange = {},
                            onOpenEntityCard = { xrayState = xrayState.copy(selectedEntityCard = it) },
                            onDismissEntityCard = { xrayState = xrayState.copy(selectedEntityCard = null) },
                            onPrepareOrResume = {},
                            onPauseIndexing = {},
                            onClearBookXRay = {},
                            onConfirmCellular = {},
                            onDismissCellularConfirm = {},
                            onRefineCurrentChapter = {},
                            nonEInkMode = true,
                            hostedInSheet = true,
                        )
                    }
                    EInkAnimatedBottomSheet(
                        value = xrayState.selectedEntityCard,
                        onDismiss = { xrayState = xrayState.copy(selectedEntityCard = null) },
                    ) { activeCard ->
                        XRayEntityCardSheet(
                            card = activeCard,
                            onDismiss = { xrayState = xrayState.copy(selectedEntityCard = null) },
                            hostedInSheet = true,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Kaladin Stormblessed").assertIsDisplayed()

        // Swipe down on inner entity card -> dismisses only the card, keeping outer XRayScreen open
        composeRule.onNodeWithText("Kaladin Stormblessed").performTouchInput {
            swipeDown(startY = centerY, endY = bottom + 400f, durationMillis = 150L)
        }
        composeRule.waitForIdle()
        assertNull(xrayState.selectedEntityCard)
        assertTrue("Outer XRayScreen must remain open after inner card swipe-down", outerXRayOpen)
        composeRule.onNodeWithText("Kaladin Stormblessed").assertDoesNotExist()
        composeRule.onNodeWithText("Chapters").assertIsDisplayed()
    }

    @Test
    fun `XRayScreen top-bar dropdown inside outer EInkPickerHost blocks XRayScreen swipe-down and dismisses only picker on scrim tap`() {
        val base = previewSampleXRayState(XRayTab.CHAPTERS)
        var xrayOpen by mutableStateOf(true)
        var xrayState by mutableStateOf(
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

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                val sheetPickerState = rememberEInkPickerState()
                EInkPickerHost(
                    pickerState = sheetPickerState,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        EInkAnimatedBottomSheet(
                            visible = xrayOpen,
                            onDismiss = { xrayOpen = false },
                            swipeDismissEnabled = xrayState.selectedEntityCard == null &&
                                xrayState.cellularConfirmDocId == null &&
                                sheetPickerState.activePicker == null,
                        ) {
                            XRayScreen(
                                bookId = "book_1",
                                bookTitle = "The Way of Kings",
                                xrayState = xrayState,
                                isOnline = true,
                                canRefineOnline = true,
                                onBack = { xrayOpen = false },
                                onOpenConfig = {},
                                onSelectTab = { xrayState = xrayState.copy(activeTab = it) },
                                onStepRecentBlock = {},
                                onRecapPageChange = {},
                                onRecapTotalPagesChange = {},
                                onSelectEntityFilter = {},
                                onSearchQueryChanged = {},
                                onIndexPageChange = {},
                                onIndexTotalPagesChange = {},
                                onOpenEntityCard = {},
                                onDismissEntityCard = {},
                                onPrepareOrResume = {},
                                onIndexFullBook = {},
                                onPauseIndexing = {},
                                onClearBookXRay = {},
                                onConfirmCellular = {},
                                onDismissCellularConfirm = {},
                                onRefineCurrentChapter = {},
                                nonEInkMode = true,
                                hostedInSheet = true,
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Open top-bar status dropdown
        composeRule.onNodeWithText("8/34").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Index Full Book").assertIsDisplayed()

        // 2. Tap outer top scrim (top 10% above 90% sheet) -> dismisses ONLY picker dropdown, keeping XRayScreen open
        composeRule.onRoot().performTouchInput {
            click(Offset(x = 12f, y = 12f))
        }
        composeRule.waitForIdle()
        assertTrue("Top scrim tap must dismiss only dropdown, not XRayScreen", xrayOpen)
        assertTrue(composeRule.onAllNodesWithText("Index Full Book").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("Chapters").assertIsDisplayed()

        // 3. Re-open dropdown and swipe down on the open menu -> must NOT dismiss XRayScreen
        composeRule.onNodeWithText("8/34").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Index Full Book").assertIsDisplayed().performTouchInput {
            swipeDown(startY = top + 4f, endY = bottom + 300f, durationMillis = 150L)
        }
        composeRule.waitForIdle()
        assertTrue("XRayScreen must stay open when swiping down while picker dropdown is open", xrayOpen)

        // Dismiss picker if still open, verify XRayScreen stays open, then swipe down on XRayScreen header to dismiss
        if (composeRule.onAllNodesWithText("Index Full Book").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onRoot().performTouchInput {
                click(Offset(x = 12f, y = 12f))
            }
            composeRule.waitForIdle()
        }
        assertTrue(xrayOpen)
        composeRule.onNodeWithText("The Way of Kings").performTouchInput {
            swipeDown(startY = centerY, endY = bottom + 400f, durationMillis = 150L)
        }
        composeRule.waitForIdle()
        assertFalse("XRayScreen should dismiss on swipe-down once picker is closed", xrayOpen)
    }

    @Test
    fun `long-timeline XRayEntityCardSheet in EInkAnimatedBottomSheet scrolls down and back up before swipe-down dismisses only card`() {
        val timeline = (15 downTo 1).map { ch ->
            com.epod.reader.engine.XRayEntityTimelineEntry(
                blockIndex = ch,
                blockTitle = "Chapter $ch: Battle Event $ch",
                bioSnapshot = "",
                eventInBlock = "Kaladin led Bridge Four through engagement $ch on the Shattered Plains.",
            )
        }
        val longCard = XRayEntityCard(
            entityId = "kaladin",
            category = com.epod.reader.engine.XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin Stormblessed",
            aliases = listOf("Bridgeboy"),
            firstBlockIndex = 1,
            latestBio = "Former army surgeon turned spearman assigned to Bridge Four.",
            timeline = timeline,
            lastSeenBlockIndex = 15,
        )
        var outerXRayOpen by mutableStateOf(true)
        var xrayState by mutableStateOf(
            previewSampleXRayState(XRayTab.INDEX).copy(selectedEntityCard = longCard),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkAnimatedBottomSheet(
                        visible = outerXRayOpen,
                        onDismiss = { outerXRayOpen = false },
                        swipeDismissEnabled = xrayState.selectedEntityCard == null &&
                            xrayState.cellularConfirmDocId == null,
                    ) {
                        XRayScreen(
                            bookId = "book_1",
                            bookTitle = "The Way of Kings",
                            xrayState = xrayState,
                            isOnline = true,
                            canRefineOnline = true,
                            onBack = { outerXRayOpen = false },
                            onOpenConfig = {},
                            onSelectTab = { xrayState = xrayState.copy(activeTab = it) },
                            onStepRecentBlock = {},
                            onRecapPageChange = {},
                            onRecapTotalPagesChange = {},
                            onSelectEntityFilter = {},
                            onSearchQueryChanged = {},
                            onIndexPageChange = {},
                            onIndexTotalPagesChange = {},
                            onOpenEntityCard = { xrayState = xrayState.copy(selectedEntityCard = it) },
                            onDismissEntityCard = { xrayState = xrayState.copy(selectedEntityCard = null) },
                            onPrepareOrResume = {},
                            onPauseIndexing = {},
                            onClearBookXRay = {},
                            onConfirmCellular = {},
                            onDismissCellularConfirm = {},
                            onRefineCurrentChapter = {},
                            nonEInkMode = true,
                            hostedInSheet = true,
                        )
                    }
                    EInkAnimatedBottomSheet(
                        value = xrayState.selectedEntityCard,
                        onDismiss = { xrayState = xrayState.copy(selectedEntityCard = null) },
                    ) { activeCard ->
                        XRayEntityCardSheet(
                            card = activeCard,
                            onDismiss = { xrayState = xrayState.copy(selectedEntityCard = null) },
                            hostedInSheet = true,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("SO FAR").assertIsDisplayed()

        // 1. Scroll down to bottom timeline entries without dismissing card
        composeRule.onNodeWithText("Chapter 1: Battle Event 1").performScrollTo().assertIsDisplayed()
        assertTrue(xrayState.selectedEntityCard != null)
        assertTrue(outerXRayOpen)

        // 2. Scroll back up to top of card
        composeRule.onNodeWithText("SO FAR").performScrollTo().assertIsDisplayed()

        // 3. Swipe down on header / top -> dismisses ONLY the card, keeping outer XRayScreen open
        composeRule.onNodeWithText("Kaladin Stormblessed").performTouchInput {
            swipeDown(startY = centerY, endY = bottom + 400f, durationMillis = 150L)
        }
        composeRule.waitForIdle()
        assertNull(xrayState.selectedEntityCard)
        assertTrue("Outer XRayScreen must remain open", outerXRayOpen)
        composeRule.onNodeWithText("Kaladin Stormblessed").assertDoesNotExist()
        composeRule.onNodeWithText("Chapters").assertIsDisplayed()
    }

    private fun sampleArticleEntity(): ReaderDocumentEntity = ReaderDocumentEntity(
        id = "doc_pager",
        kind = DocumentKinds.ARTICLE,
        location = DocumentLocations.LATER,
        title = "Sample Paginated Article",
        author = "Author",
    )

    private fun sampleParsedDocument(): ParsedDocument = ParsedDocument(
        docId = "doc_pager",
        title = "Sample Paginated Article",
        author = "Author",
        blocks = listOf(DocBlock.Paragraph(RichText("Sample text content."))),
        toc = emptyList(),
        totalChars = 500,
    )

    private fun createSamplePaginatedDocument(
        pageCount: Int,
        dualPane: Boolean,
        startOffsetBase: Int = 0,
        totalChars: Int = pageCount * 100,
        isFinalChapter: Boolean = true,
        isComplete: Boolean = true,
        provisionalEstimate: ProvisionalBookPageEstimate? = null,
    ): PaginatedDocument {
        val pages = List(pageCount) { index ->
            RenderedPage(
                pageIndex = index,
                items = listOf(
                    PageSlice.ImageSlice(
                        blockIndex = index,
                        xPx = 16,
                        yPx = 16,
                        widthPx = 120,
                        heightPx = 40,
                        src = "",
                        localPath = null,
                        alt = "Sample Page ${index + 1} Content",
                    ),
                ),
                startCharOffset = startOffsetBase + index * 100,
                endCharOffset = startOffsetBase + (index + 1) * 100,
                activeChapterTitle = "Chapter 1",
                isFinalPage = isFinalChapter && index == pageCount - 1,
                contentBottomPx = 600,
            )
        }
        return PaginatedDocument(
            docId = "doc_pager",
            totalChars = totalChars,
            pages = pages,
            layoutMetrics = PageLayoutMetrics(
                dualPane = dualPane,
                outerHorizontalMarginPx = 16,
                outerVerticalMarginPx = 16,
                centerGutterPx = if (dualPane) 24 else 0,
                paneWidthPx = if (dualPane) 200 else 448,
            ),
            contentStamp = 42,
            isComplete = isComplete,
            provisionalBookPageEstimate = provisionalEstimate,
        )
    }
}
