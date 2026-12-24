package com.epod.reader.ui

import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ImageUnavailableReason
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.isReaderSwipeBackEnabled
import com.epod.reader.resolveReaderStatusBarVisible
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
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

        vm.paginateReaderViewport(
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
        vm.openImageViewer(imageIdx)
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
        vm.setImageViewerPageBounds(totalColPages = 2, totalRowPages = 3)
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
}
