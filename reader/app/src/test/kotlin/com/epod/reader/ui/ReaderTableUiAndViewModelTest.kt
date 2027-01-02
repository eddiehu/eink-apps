package com.epod.reader.ui

import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.RelativeRectPx
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.TableRenderMode
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedDocument
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.findPageTapHit
import com.epod.reader.ui.screens.ReaderTapAction
import com.epod.reader.ui.screens.computeContinuousScrollPageMetrics
import com.epod.reader.ui.screens.computeTableViewerBannerReserveDp
import com.epod.reader.ui.screens.computeTableViewerHeaderReserveDp
import com.epod.reader.ui.screens.formatViewerColumnLabel
import com.epod.reader.ui.screens.resolvePaginatedReaderTapDecision
import com.epod.reader.ui.screens.shouldShowReaderOverlayDismissScrim
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.reader.ReaderSessionController
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderUiState

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderTableUiAndViewModelTest : ReaderViewModelTestBase() {

    private fun buildTableSlice(
        blockIndex: Int = 2,
        yPx: Int = 40,
        heightPx: Int = 180,
        renderMode: TableRenderMode = TableRenderMode.STACKED_CARDS,
        isContinuation: Boolean = false,
        repeatedHeaderRowCount: Int = 0,
        repeatedHeaderHeightPx: Int = 0,
        expandBarHeightPx: Int = 34,
        ruleWidthPx: Int = 2,
        expandButtonRectPx: RelativeRectPx? = RelativeRectPx(left = 180, top = 6, right = 290, bottom = 32),
    ): PageSlice.TableSlice = PageSlice.TableSlice(
        blockIndex = blockIndex,
        xPx = 14,
        yPx = yPx,
        widthPx = 292,
        heightPx = heightPx,
        renderMode = renderMode,
        virtualWidthPx = 292,
        columnCount = 4,
        columnWidthsPx = listOf(70, 70, 70, 70),
        columnOffsetsPx = listOf(2, 74, 146, 218),
        ruleWidthPx = ruleWidthPx,
        headerDividerHeightPx = ruleWidthPx * 2,
        isWideTable = renderMode != TableRenderMode.GRID,
        isContinuation = isContinuation,
        repeatedHeaderRowCount = repeatedHeaderRowCount,
        repeatedHeaderHeightPx = repeatedHeaderHeightPx,
        rows = emptyList(),
        expandButtonRectPx = expandButtonRectPx,
        expandBarHeightPx = expandBarHeightPx,
        expandButtonLabel = if (expandButtonRectPx != null) "View table" else null,
        expandHeaderMetaText = if (expandButtonRectPx != null) "4 rows · 4 cols" else null,
    )

    @Test
    fun findPageTapHit_andResolvePaginatedDecision_routeTableViewerAndBlockWhileOpen() {
        val slice = buildTableSlice(blockIndex = 3, yPx = 40)
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(slice),
            startCharOffset = 0,
            endCharOffset = 100,
            activeChapterTitle = null,
            isFinalPage = true,
            contentBottomPx = 220,
        )
        val metrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 14,
            outerVerticalMarginPx = 16,
            centerGutterPx = 0,
            paneWidthPx = 292,
            outerBottomMarginPx = 16,
        )

        // Direct hit inside expand pill (and slightly outside within 40.dp symmetric vertical hit height)
        val exactHit = findPageTapHit(page = page, tapX = 240f, tapY = 58f, density = 1.5f)
        assertEquals(PageTapHit.TableViewer(blockIndex = 3), exactHit)

        val paddedSlopHit = findPageTapHit(page = page, tapX = 240f, tapY = 35f, density = 1.5f)
        assertEquals(PageTapHit.TableViewer(blockIndex = 3), paddedSlopHit)

        // Higher display density (>=2x) expands the 40.dp symmetric vertical hit height proportionally
        // Pill midpoint is (46 + 72) / 2 = 59f; at density=1.5f, halfH=30px -> miss at y=105 (offset +46px);
        // at density=3.0f, halfH=60px -> hit! (slice height extended to cover tapY)
        val tallSlice = buildTableSlice(blockIndex = 3, yPx = 40, heightPx = 220)
        val tallPage = page.copy(items = listOf(tallSlice), contentBottomPx = 260)
        assertNull(findPageTapHit(page = tallPage, tapX = 240f, tapY = 105f, density = 1.5f))
        val highDensityDecision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 105f,
            viewportWidthPx = 320,
            metrics = metrics,
            leftPage = tallPage,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
            density = 3.0f,
        )
        assertEquals(ReaderTapAction.OPEN_TABLE_VIEWER, highDensityDecision.action)
        assertEquals(3, highDensityDecision.tableBlockIndex)

        // ExternalLink tap never intercepts table expand button
        assertNull(
            findPageTapHit(
                page = page,
                tapX = 240f,
                tapY = 58f,
                includeFootnotesAndBacklinks = false,
                includeTableViewer = false,
            ),
        )

        val decision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 58f,
            viewportWidthPx = 320,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_TABLE_VIEWER, decision.action)
        assertEquals(3, decision.tableBlockIndex)

        // While table viewer modal is open, underlying reader taps collapse to TOGGLE_OVERLAY / ignore page turn
        val blockedDecision = resolvePaginatedReaderTapDecision(
            tapX = 300f,
            tapY = 200f,
            viewportWidthPx = 320,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
            showTableViewer = true,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, blockedDecision.action)
    }

    @Test
    fun shouldShowReaderOverlayDismissScrim_andContinuousMetrics_handleTablesCleanly() {
        assertFalse(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = true,
                showFormattingSheet = true,
                confirmAction = ConfirmAction.NONE,
                isPaginated = true,
                showTableViewer = true,
            ),
        )
        assertTrue(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = true,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                isPaginated = true,
                showTableViewer = false,
            ),
        )

        val gridSlice0 = buildTableSlice(
            blockIndex = 1,
            yPx = 30,
            heightPx = 300,
            renderMode = TableRenderMode.GRID,
            isContinuation = false,
            expandBarHeightPx = 0,
            expandButtonRectPx = null,
        )
        val gridSlice1RepeatedHdr = buildTableSlice(
            blockIndex = 1,
            yPx = 20,
            heightPx = 260,
            renderMode = TableRenderMode.GRID,
            isContinuation = true,
            repeatedHeaderRowCount = 1,
            repeatedHeaderHeightPx = 44,
            expandBarHeightPx = 0,
            expandButtonRectPx = null,
        )
        val gridSlice2NoRepeatedHdr = buildTableSlice(
            blockIndex = 1,
            yPx = 20,
            heightPx = 200,
            renderMode = TableRenderMode.GRID,
            isContinuation = true,
            repeatedHeaderRowCount = 0,
            repeatedHeaderHeightPx = 0,
            expandBarHeightPx = 0,
            ruleWidthPx = 2,
            expandButtonRectPx = null,
        )
        val stackedCont = buildTableSlice(
            blockIndex = 2,
            yPx = 25,
            heightPx = 210,
            renderMode = TableRenderMode.STACKED_CARDS,
            isContinuation = true,
            repeatedHeaderRowCount = 0,
            repeatedHeaderHeightPx = 34,
            expandBarHeightPx = 34,
        )

        val metrics = computeContinuousScrollPageMetrics(
            pages = listOf(
                RenderedPage(0, listOf(gridSlice0), 0, 10, null, false, 330),
                RenderedPage(1, listOf(gridSlice1RepeatedHdr), 10, 20, null, false, 280),
                RenderedPage(2, listOf(gridSlice2NoRepeatedHdr), 20, 30, null, false, 220),
                RenderedPage(3, listOf(stackedCont), 30, 40, null, true, 235),
            ),
            outerVerticalMarginPx = 16,
            paragraphGapPx = 12,
        )

        // Page 1 trims repeated header height + top gap = 0
        assertEquals(0, metrics[1].topGapPx)
        assertEquals(20 + 44, metrics[1].trimTopPx)

        // Page 2 trims shared top rule seam + top gap = 0
        assertEquals(0, metrics[2].topGapPx)
        assertEquals(20 + 2, metrics[2].trimTopPx)

        // Page 3 starts a new block (block 2) and preserves expandBar on STACKED_CARDS
        assertEquals(12, metrics[3].topGapPx)
        assertEquals(25, metrics[3].trimTopPx)
    }

    @Test
    fun formatViewerColumnLabel_formatsStandardPinnedAndSingleColumnRanges() {
        assertEquals("Cols 1\u20133 \u00B7 1/3", formatViewerColumnLabel(listOf(0, 1, 2), isPinnedFirstCol = false, colPage = 0, totalColPages = 3))
        assertEquals("Cols 1+4\u20135 \u00B7 2/3", formatViewerColumnLabel(listOf(0, 3, 4), isPinnedFirstCol = true, colPage = 1, totalColPages = 3))
        assertEquals("Cols 1+6 \u00B7 3/3", formatViewerColumnLabel(listOf(0, 5), isPinnedFirstCol = true, colPage = 2, totalColPages = 3))
    }

    @Test
    fun readerViewModel_tableViewerLifecycleVolumeKeysNavigationAndSessionPause() = runTest(testDispatcher) {
        val html = """
            <html><body>
              <p>Intro text before table.</p>
              <table>
                <caption>Latency Comparison</caption>
                <thead><tr><th>Device</th><th>C1</th><th>C2</th><th>C3</th><th>C4</th><th>C5</th></tr></thead>
                <tbody>
                  <tr><td>Kompakt</td><td>10</td><td>20</td><td>30</td><td>40</td><td>50</td></tr>
                  <tr><td>Palma</td><td>12</td><td>22</td><td>32</td><td>42</td><td>52</td></tr>
                </tbody>
              </table>
            </body></html>
        """.trimIndent()
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "tbl_doc" to testNormalizedDocument(
                    remoteId = "tbl_doc",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Table Article",
                    author = "Dana",
                    htmlContent = html,
                ),
            ),
        )
        val entity = ReaderDocumentEntity(
            id = "tbl_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Table Article",
            author = "Dana",
            isDownloaded = false,
            readingProgress = 0f,
        )
        val harness = createHarness(laterBackend = laterBackend, initialDocs = listOf(entity))
        val vm = harness.viewModel
        advanceUntilIdle()

        vm.openDocument(entity)
        advanceUntilIdle()

        vm.readerActions.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 48,
        )
        advanceUntilIdle()

        val parsed = vm.uiState.value.parsedDocument
        assertNotNull(parsed)
        val tableIdx = parsed!!.blocks.indexOfFirst { it is DocBlock.TableBlock }
        assertTrue("Expected TableBlock in parsed blocks", tableIdx >= 0)

        // Paginated E-Ink mode emits STACKED_CARDS for wide 6-col table
        val initialTableSlice = vm.uiState.value.paginatedDocument!!.pages
            .flatMap { it.items }
            .filterIsInstance<PageSlice.TableSlice>()
            .first()
        assertEquals(TableRenderMode.STACKED_CARDS, initialTableSlice.renderMode)

        // Open viewer & verify reading session tracking pauses
        vm.readerActions.openTableViewer(tableIdx)
        assertEquals(tableIdx, vm.uiState.value.activeTableBlockIndex)
        assertEquals("Latency Comparison", vm.uiState.value.activeTableTitle)
        assertTrue(vm.uiState.value.activeTablePinFirstColumn)

        vm.readerActions.setTableViewerPageBounds(totalColPages = 3, totalRowPages = 2)
        val pageBeforeVolume = vm.uiState.value.currentReaderPage

        // Volume down steps rowPage (0->1), then wraps to colPage 1 rowPage 0
        assertTrue(vm.onVolumeDownPressed())
        assertEquals(0, vm.uiState.value.activeTableColPage)
        assertEquals(1, vm.uiState.value.activeTableRowPage)

        assertTrue(vm.onVolumeDownPressed())
        assertEquals(1, vm.uiState.value.activeTableColPage)
        assertEquals(0, vm.uiState.value.activeTableRowPage)
        assertEquals(pageBeforeVolume, vm.uiState.value.currentReaderPage)

        // Volume up steps back cleanly
        assertTrue(vm.onVolumeUpPressed())
        assertEquals(0, vm.uiState.value.activeTableColPage)

        // Pin toggle flips state and resets colPage to 0
        vm.readerActions.setActiveTableColPage(2)
        assertEquals(2, vm.uiState.value.activeTableColPage)
        vm.readerActions.toggleTablePinFirstColumn()
        assertFalse(vm.uiState.value.activeTablePinFirstColumn)
        assertEquals(0, vm.uiState.value.activeTableColPage)

        // openLinkActionSheet layers above table viewer; Back pops link sheet first, then viewer
        vm.readerActions.openLinkActionSheet("https://example.com/details")
        assertEquals("https://example.com/details", vm.uiState.value.selectedLinkUrl)
        assertEquals(tableIdx, vm.uiState.value.activeTableBlockIndex)

        vm.navigateBack()
        assertNull(vm.uiState.value.selectedLinkUrl)
        assertEquals(tableIdx, vm.uiState.value.activeTableBlockIndex)

        vm.navigateBack()
        assertNull(vm.uiState.value.activeTableBlockIndex)
        assertEquals(AppRoute.Reader("tbl_doc"), vm.uiState.value.route)

        // Toggling Non-E-Ink mode clears table modal & switches wide tables to WIDE_SCROLL_GRID in scroll mode
        vm.readerActions.openTableViewer(tableIdx)
        vm.appearanceActions.setNonEInkMode(true)
        advanceUntilIdle()

        assertNull(vm.uiState.value.activeTableBlockIndex)
        assertTrue(vm.uiState.value.nonEInkMode)
        val wideScrollSlice = vm.uiState.value.paginatedDocument!!.pages
            .flatMap { it.items }
            .filterIsInstance<PageSlice.TableSlice>()
            .first()
        assertEquals(TableRenderMode.WIDE_SCROLL_GRID, wideScrollSlice.renderMode)

        // ReaderSessionController explicitly pauses reading-pace visibility while activeTableBlockIndex != null
        val syncHarness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = testDispatcher,
            accountStore = InMemoryAccountStore.readwiseLegacy("tok"),
            documentDao = InMemoryReaderDocumentDao(),
            outboxDao = InMemoryOutboxDao(),
            preferences = InMemoryAppPreferences(),
        )
        val controller = ReaderSessionController(
            scope = backgroundScope,
            appScope = backgroundScope,
            preferences = syncHarness.preferences,
            syncCoordinator = syncHarness.syncCoordinator,
            sessionTracker = ReadingSessionTracker(),
            readingPaceTracker = ReadingPaceTracker(),
        )
        val baseReaderState = ReaderUiState(
            route = AppRoute.Reader("tbl_doc"),
            activeDoc = entity,
            activeTableBlockIndex = null,
        )
        assertTrue(controller.isReaderPageActivelyVisible(baseReaderState))
        assertFalse(controller.isReaderPageActivelyVisible(baseReaderState.copy(activeTableBlockIndex = tableIdx)))
    }

    @Test
    fun computeTableViewerBannerReserveDp_preservesBaseAndScalesWithUiFontScale() {
        assertEquals(0f, computeTableViewerBannerReserveDp(hasCaption = false, isTruncated = false, fontScale = 1.4f), 0.001f)
        assertEquals(34f, computeTableViewerBannerReserveDp(hasCaption = true, isTruncated = false, fontScale = 1.0f), 0.001f)
        assertEquals(24f, computeTableViewerBannerReserveDp(hasCaption = false, isTruncated = true, fontScale = 1.0f), 0.001f)
        assertEquals(58f, computeTableViewerBannerReserveDp(hasCaption = true, isTruncated = true, fontScale = 1.0f), 0.001f)
        assertEquals(58f, computeTableViewerBannerReserveDp(hasCaption = true, isTruncated = true, fontScale = Float.NaN), 0.001f)

        val scaled140 = computeTableViewerBannerReserveDp(hasCaption = true, isTruncated = true, fontScale = 1.4f)
        assertEquals(82.8f, scaled140, 0.01f)
        val scaled200 = computeTableViewerBannerReserveDp(hasCaption = true, isTruncated = true, fontScale = 2.0f)
        assertEquals(120f, scaled200, 0.01f)
    }

    @Test
    fun computeTableViewerHeaderReserveDp_preservesBaseAndScalesWithFontScale() {
        assertEquals(52f, computeTableViewerHeaderReserveDp(fontScale = 1.0f), 0.001f)
        assertEquals(52f, computeTableViewerHeaderReserveDp(fontScale = Float.NaN), 0.001f)
        assertEquals(61.6f, computeTableViewerHeaderReserveDp(fontScale = 1.4f), 0.01f)
        assertEquals(76f, computeTableViewerHeaderReserveDp(fontScale = 2.0f), 0.01f)
    }
}
