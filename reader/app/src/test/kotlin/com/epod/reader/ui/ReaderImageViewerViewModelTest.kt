package com.epod.reader.ui

import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.isReaderSwipeBackEnabled
import com.epod.reader.resolveReaderStatusBarVisible
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedDocument
import com.epod.reader.ui.screens.shouldShowReaderOverlayDismissScrim
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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
class ReaderImageViewerViewModelTest : ReaderViewModelTestBase() {

    @Test
    fun readerViewModel_imageViewerLifecycleBackVolumeKeysAndSessionVisibility() = runTest(testDispatcher) {
        val html = """
            <html><body>
              <p>Intro paragraph before comic.</p>
              <img src="https://example.com/comic.png" alt="Comic description" title="Comic Punchline" />
              <p>Trailing paragraph.</p>
            </body></html>
        """.trimIndent()
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "img_doc" to testNormalizedDocument(
                    remoteId = "img_doc",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Comic Article",
                    author = "Dana",
                    htmlContent = html,
                ),
            ),
        )
        val entity = ReaderDocumentEntity(
            id = "img_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Comic Article",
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
        val imageIdx = parsed!!.blocks.indexOfFirst { it is DocBlock.ImageBlock }
        assertTrue("Expected ImageBlock in parsed blocks", imageIdx >= 0)

        // Open image viewer
        vm.readerActions.openImageViewer(imageIdx)
        val opened = vm.uiState.value
        assertEquals(imageIdx, opened.activeImageBlockIndex)
        assertEquals("Comic Punchline", opened.activeImageTitle)
        assertTrue(hasActiveReaderOverlay(opened))
        assertFalse(isReaderSwipeBackEnabled(AppRoute.Reader("img_doc"), opened))
        assertFalse(resolveReaderStatusBarVisible(opened, effectiveShowOverlay = false, pushNavRoute = AppRoute.Reader("img_doc"), readerTopBarVisible = false))
        assertFalse(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = true,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                isPaginated = true,
                showImageViewer = true,
            ),
        )

        // Volume keys step rowPage / colPage without turning the underlying reader page
        vm.readerActions.setImageViewerPageBounds(totalColPages = 2, totalRowPages = 3)
        val readerPageBefore = vm.uiState.value.currentReaderPage

        assertTrue(vm.onVolumeDownPressed())
        assertEquals(0, vm.uiState.value.activeImageColPage)
        assertEquals(1, vm.uiState.value.activeImageRowPage)
        assertEquals(readerPageBefore, vm.uiState.value.currentReaderPage)

        assertTrue(vm.onVolumeDownPressed())
        assertTrue(vm.onVolumeDownPressed())
        assertEquals(1, vm.uiState.value.activeImageColPage)
        assertEquals(0, vm.uiState.value.activeImageRowPage)

        assertTrue(vm.onVolumeUpPressed())
        assertEquals(0, vm.uiState.value.activeImageColPage)
        assertEquals(2, vm.uiState.value.activeImageRowPage)

        // Additional Volume Up decrements row inside col 0
        assertTrue(vm.onVolumeUpPressed())
        assertEquals(0, vm.uiState.value.activeImageColPage)
        assertEquals(1, vm.uiState.value.activeImageRowPage)

        // Back dismisses image viewer while staying in Reader
        vm.navigateBack()
        assertNull(vm.uiState.value.activeImageBlockIndex)
        assertEquals(0, vm.uiState.value.activeImageRowPage)
        assertEquals(0, vm.uiState.value.activeImageColPage)
        assertEquals(AppRoute.Reader("img_doc"), vm.uiState.value.route)

        // ReaderSessionController pauses reading-pace visibility while activeImageBlockIndex != null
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
            route = AppRoute.Reader("img_doc"),
            activeDoc = entity,
            activeImageBlockIndex = null,
        )
        assertTrue(controller.isReaderPageActivelyVisible(baseReaderState))
        assertFalse(controller.isReaderPageActivelyVisible(baseReaderState.copy(activeImageBlockIndex = imageIdx)))
    }

    @Test
    fun openDocument_tracksIsDownloadingImagesDuringBackfillAndRefreshesFailureMarkers() = runTest(testDispatcher) {
        val failingImgUrl = "https://example.com/broken_image.png"
        val html = """
            <html><body>
              <p>Article with missing image.</p>
              <img src="$failingImgUrl" alt="Broken chart" />
            </body></html>
        """.trimIndent()
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "img_fail_doc" to testNormalizedDocument(
                    remoteId = "img_fail_doc",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Image Backfill Test",
                    author = "Dana",
                    htmlContent = html,
                ),
            ),
        )
        val imgGate = CompletableDeferred<Unit>()
        val assetDownloader = FakeAssetDownloader(
            failDownloadStatusByUrl = mutableMapOf(failingImgUrl to 404),
            onStreamHook = { url ->
                if (url == failingImgUrl) {
                    imgGate.await()
                }
            },
        )
        val entity = ReaderDocumentEntity(
            id = "img_fail_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Image Backfill Test",
            author = "Dana",
            isDownloaded = false,
            readingProgress = 0f,
        )
        val harness = createHarness(
            laterBackend = laterBackend,
            assetDownloader = assetDownloader,
            initialDocs = listOf(entity),
        )
        val vm = harness.viewModel
        advanceUntilIdle()

        assertTrue(vm.uiState.value.readerImageLoadContext.isOnline)
        assertFalse(vm.uiState.value.readerImageLoadContext.isWifiOnlyBlocked)

        vm.openDocument(entity)
        runCurrent()

        // While backfill is waiting on imgGate, isDownloadingImages is true and parsedDocument has NOT_CACHED
        assertTrue(vm.uiState.value.isDownloadingImages)
        assertTrue(vm.uiState.value.readerImageLoadContext.isDownloadingImages)
        val inFlightImg = vm.uiState.value.parsedDocument!!
            .blocks
            .filterIsInstance<DocBlock.ImageBlock>()
            .single()
        assertEquals(ImageUnavailableReason.NOT_CACHED, inFlightImg.unavailableReason)

        // Release download -> 404 writes .fail2 marker -> clears isDownloadingImages & reloads parsedDocument
        imgGate.complete(Unit)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isDownloadingImages)
        val postFailImg = vm.uiState.value.parsedDocument!!
            .blocks
            .filterIsInstance<DocBlock.ImageBlock>()
            .single()
        assertNull(postFailImg.localPath)
        assertEquals(ImageUnavailableReason.DOWNLOAD_FAILED, postFailImg.unavailableReason)

        // Network transitions update readerImageLoadContext (cellular Wi-Fi-only -> offline)
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = false)
        runCurrent()
        assertTrue(vm.uiState.value.readerImageLoadContext.isOnline)
        assertTrue(vm.uiState.value.readerImageLoadContext.isWifiOnlyBlocked)

        harness.networkMonitor.setState(isConnected = false, isUnmeteredWifi = false)
        runCurrent()
        assertFalse(vm.uiState.value.readerImageLoadContext.isOnline)
        assertFalse(vm.uiState.value.readerImageLoadContext.isWifiOnlyBlocked)
    }

    @Test
    fun overlappingBackfillAndReload_keepsIsDownloadingImagesUntilLastJobRefreshesDoc() = runTest(testDispatcher) {
        val imgUrl = "https://example.com/overlap.png"
        val html = "<p>Body</p><img src=\"$imgUrl\" alt=\"Overlap alt\"/>"
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "overlap_doc" to testNormalizedDocument(
                    remoteId = "overlap_doc",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Overlap Doc",
                    author = "Dana",
                    htmlContent = html,
                ),
            ),
        )
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        var streamCalls = 0
        val assetDownloader = FakeAssetDownloader(
            failDownloadStatusByUrl = mutableMapOf(imgUrl to 404),
            onStreamHook = { url ->
                if (url == imgUrl) {
                    streamCalls++
                    if (streamCalls == 1) firstGate.await() else secondGate.await()
                }
            },
        )
        val entity = ReaderDocumentEntity(
            id = "overlap_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Overlap Doc",
            author = "Dana",
            isDownloaded = false,
        )
        val harness = createHarness(
            laterBackend = laterBackend,
            assetDownloader = assetDownloader,
            initialDocs = listOf(entity),
        )
        val vm = harness.viewModel
        advanceUntilIdle()

        vm.openDocument(entity)
        runCurrent()
        assertTrue(vm.uiState.value.isDownloadingImages)
        assertEquals(1, streamCalls)

        // Trigger overlapping reloadActiveDocumentImagesIfOpen() via setNonEInkMode while first backfill is in-flight
        vm.appearanceActions.setNonEInkMode(true)
        runCurrent()
        assertTrue(vm.uiState.value.isDownloadingImages)
        assertEquals(2, streamCalls)

        // Complete first backfill while reloadActiveDocumentImagesIfOpen() is still waiting on secondGate
        firstGate.complete(Unit)
        runCurrent()
        assertTrue(
            "isDownloadingImages must stay true while overlapping reload job is active",
            vm.uiState.value.isDownloadingImages,
        )

        // Complete second backfill -> clears isDownloadingImages and refreshes parsedDocument
        secondGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isDownloadingImages)
        val refreshedImg = vm.uiState.value.parsedDocument!!.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        assertEquals(ImageUnavailableReason.DOWNLOAD_FAILED, refreshedImg.unavailableReason)
    }

    @Test
    fun reloadActiveDocumentImagesViaSetNonEInkMode_tracksIsDownloadingImagesAndRefreshesDoc() = runTest(testDispatcher) {
        val imgUrl = "https://example.com/reload_img.png"
        val html = "<p>Cached article</p><img src=\"$imgUrl\" alt=\"Reload alt\"/>"
        val gate = CompletableDeferred<Unit>()
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(120, 80)),
            onStreamHook = { url ->
                if (url == imgUrl) gate.await()
            },
        )
        var initialEntity = ReaderDocumentEntity(
            id = "reload_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Reload Doc",
            author = "Dana",
            isDownloaded = true,
        )
        val harness = createHarness(
            assetDownloader = assetDownloader,
            initialDocs = listOf(initialEntity),
        )
        val htmlFile = harness.downloadManager.articleHtmlFile("reload_doc").apply {
            parentFile?.mkdirs()
            writeText(html)
        }
        initialEntity = initialEntity.copy(localContentPath = htmlFile.absolutePath)
        harness.documentDao.upsert(initialEntity)

        // Open while offline first so initial backfill does not run
        harness.networkMonitor.setState(isConnected = false, isUnmeteredWifi = false)
        val vm = harness.viewModel
        advanceUntilIdle()

        vm.openDocument(initialEntity)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isDownloadingImages)
        assertNull(vm.uiState.value.parsedDocument!!.blocks.filterIsInstance<DocBlock.ImageBlock>().single().localPath)

        // Go back online and toggle non-E-Ink mode -> triggers reloadActiveDocumentImagesIfOpen()
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = true)
        vm.appearanceActions.setNonEInkMode(true)
        runCurrent()
        assertTrue(vm.uiState.value.isDownloadingImages)

        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isDownloadingImages)
        val refreshedImg = vm.uiState.value.parsedDocument!!.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        assertNotNull(refreshedImg.localPath)
    }

    @Test
    fun cachedArticleOnMeteredCellularWithWifiOnly_doesNotAutoBackfillAndMarksWifiOnlyBlocked() = runTest(testDispatcher) {
        val imgUrl = "https://example.com/wifi_blocked.png"
        val html = "<p>Cached article</p><img src=\"$imgUrl\" alt=\"Wifi alt\"/>"
        var streamCalled = false
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(80, 60)),
            onStreamHook = { streamCalled = true },
        )
        val entity = ReaderDocumentEntity(
            id = "wifi_blocked_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Wifi Blocked Doc",
            author = "Dana",
            isDownloaded = true,
        )
        val harness = createHarness(
            assetDownloader = assetDownloader,
            initialDocs = listOf(entity),
            downloadManagerOverride = { syncHarness ->
                ContentDownloadManager(
                    filesRootDir = syncHarness.filesDir,
                    cacheRootDir = syncHarness.cacheDir,
                    assetDownloader = assetDownloader,
                    resolveBackend = { tab, accountId ->
                        val acc = syncHarness.accountStore.accountFor(accountId) ?: return@ContentDownloadManager null
                        ResolvedTabBackend(
                            account = acc,
                            feedBackend = if (tab == TabSlot.FEED) syncHarness.feedBackend else null,
                            laterBackend = if (tab == TabSlot.LATER) syncHarness.laterBackend else null,
                            booksBackend = if (tab == TabSlot.BOOKS) syncHarness.booksBackend else null,
                        )
                    },
                    documentDao = syncHarness.documentDao,
                    artworkRepository = syncHarness.artworkRepository,
                    ioDispatcher = testDispatcher,
                    canAutoBackfill = {
                        syncHarness.networkMonitor.canDownload(
                            wifiOnly = syncHarness.preferences.wifiOnlyDownloadsFlow.value,
                        )
                    },
                )
            },
        )
        val htmlFile = harness.downloadManager.articleHtmlFile("wifi_blocked_doc").apply {
            parentFile?.mkdirs()
            writeText(html)
        }
        val readyEntity = entity.copy(localContentPath = htmlFile.absolutePath)
        harness.documentDao.upsert(readyEntity)
        harness.preferences.setWifiOnlyDownloads(true)
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = false)

        val vm = harness.viewModel
        advanceUntilIdle()
        vm.openDocument(readyEntity)
        advanceUntilIdle()

        assertFalse(streamCalled)
        assertFalse(vm.uiState.value.isDownloadingImages)
        assertTrue(vm.uiState.value.readerImageLoadContext.isOnline)
        assertTrue(vm.uiState.value.readerImageLoadContext.isWifiOnlyBlocked)
    }

    @Test
    fun openingBook_setsIsLocalBookAndKeepsIsDownloadingImagesFalse() = runTest(testDispatcher) {
        val epubBytes = ReaderTestFixtures.minimalEpubBytes(
            title = "Local Book",
            chapters = listOf("Ch1" to "<html><body><p>Hello</p><img src=\"images/missing.png\"/></body></html>"),
            includeNav = false,
        )
        val bookEntity = ReaderDocumentEntity(
            id = "local_book_doc",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Local Book",
            author = "Dana",
            isDownloaded = true,
        )
        val harness = createHarness(initialDocs = listOf(bookEntity))
        val epubFile = harness.downloadManager.bookEpubFile("local_book_doc").apply {
            parentFile?.mkdirs()
            writeBytes(epubBytes)
        }
        val readyBook = bookEntity.copy(localContentPath = epubFile.absolutePath)
        harness.documentDao.upsert(readyBook)

        val vm = harness.viewModel
        advanceUntilIdle()
        vm.openDocument(readyBook)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.readerImageLoadContext.isLocalBook)
        assertFalse(vm.uiState.value.isDownloadingImages)
        assertFalse(vm.uiState.value.readerImageLoadContext.isDownloadingImages)
        val img = vm.uiState.value.parsedDocument!!.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        assertEquals(ImageUnavailableReason.UNAVAILABLE, img.unavailableReason)
    }
}
