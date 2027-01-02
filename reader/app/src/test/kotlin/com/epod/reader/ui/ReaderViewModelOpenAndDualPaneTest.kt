package com.epod.reader.ui

import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.SharedPrefsAppPreferences
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.time.Instant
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
import com.epod.reader.ui.state.AppRoute

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelOpenAndDualPaneTest : ReaderViewModelTestBase() {

    @Test
    fun openDocument_downloadsUncachedArchiveArticleOnTapAndPaginates() = runTest(testDispatcher) {
        val longParagraph = List(45) { "Sentence $it inside an archived Readwise article for reflow." }
            .joinToString(" ")
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "arch_1" to testNormalizedDocument(
                    remoteId = "arch_1",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.ARCHIVE,
                    title = "Deep Dive",
                    author = "Grace",
                    htmlContent = "<h1>Heading</h1><p>$longParagraph</p>",
                ),
            ),
        )
        val archEntity = ReaderDocumentEntity(
            id = "arch_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Deep Dive",
            author = "Grace",
            isDownloaded = false,
            readingProgress = 0.5f,
        )
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(archEntity),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(archEntity)
        advanceUntilIdle()

        val state = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("arch_1"), state.route)
        assertFalse(state.isDownloadingDocument)
        assertFalse(state.isLoadingDocument)
        assertNull(state.documentLoadError)
        assertNotNull(state.parsedDocument)
        assertTrue(state.activeDoc?.isDownloaded == true)

        harness.viewModel.readerActions.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 700,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 84,
        )
        advanceUntilIdle()

        val paginatedState = harness.viewModel.uiState.value
        val paginated = paginatedState.paginatedDocument
        assertNotNull(paginated)
        assertTrue(paginated!!.pageCount > 1)
        // Anchored near 50%
        assertTrue(paginatedState.currentReaderPage > 0)

        // Tap right / Volume down turns page and persists progress
        val beforePage = paginatedState.currentReaderPage
        if (beforePage < paginated.pageCount - 1) {
            harness.viewModel.readerActions.nextReaderPage()
            advanceUntilIdle()
            assertEquals(beforePage + 1, harness.viewModel.uiState.value.currentReaderPage)
        }
    }


    @Test
    fun openDocument_reportsErrorWhenOfflineAndSucceedsOnRetry() = runTest(testDispatcher) {
        val booksBackend = FakeBooksBackend(
            failFetchIds = mutableSetOf("offline_book"),
            docById = mutableMapOf(
                "offline_book" to testNormalizedDocument(
                    remoteId = "offline_book",
                    tabSlot = TabSlot.BOOKS,
                    title = "Offline Book",
                    sourceUrl = "https://example.com/book.epub",
                ),
            ),
        )
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf("https://example.com/book.epub" to buildMinimalEpubBytes()),
        )
        val unstartedBook = ReaderDocumentEntity(
            id = "offline_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Offline Book",
            isDownloaded = false,
            readingProgress = 0f,
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            assetDownloader = assetDownloader,
            initialDocs = listOf(unstartedBook),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(unstartedBook)
        advanceUntilIdle()

        assertNotNull(harness.viewModel.uiState.value.documentLoadError)
        assertNull(harness.viewModel.uiState.value.parsedDocument)

        // Allow fetch & retry
        booksBackend.failFetchIds.remove("offline_book")
        harness.viewModel.readerActions.retryOpenActiveDocument()
        advanceUntilIdle()

        assertNull(harness.viewModel.uiState.value.documentLoadError)
        assertNotNull(harness.viewModel.uiState.value.parsedDocument)
        assertTrue(harness.viewModel.uiState.value.activeDoc?.isDownloaded == true)
    }


    @Test
    fun openDocument_displaysUnbackfilledArticleImmediatelyAndRepaginatesWhenBackfillCompletes() = runTest(testDispatcher) {
        val imgUrl = "https://cdn.example.com/deferred_diagram.png"
        val htmlFile = File(tempDir, "lazy_article.html").apply {
            writeText("""<p>Immediate article body before remote inline diagram.</p><img src="$imgUrl" alt="Diagram"/>""")
        }
        val article = ReaderDocumentEntity(
            id = "art_lazy_inline",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Lazy Inline Article",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )

        val backfillGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val baseDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                imgUrl to ReaderTestFixtures.makeValidPngHeader(width = 600, height = 200),
            ),
        )
        val gatedDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
            override suspend fun <T> streamRemoteAsset(
                url: String,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
                block: (java.io.InputStream) -> T,
            ): T {
                if (url == imgUrl) {
                    backfillGate.await()
                }
                return baseDownloader.streamRemoteAsset(url, account, includeAccountAuthIfSameOrigin, acceptHeader, block)
            }
        }

        val harness = createHarness(
            assetDownloader = baseDownloader,
            initialDocs = listOf(article),
            downloadManagerOverride = { syncHarness ->
                com.epod.reader.data.content.ContentDownloadManager(
                    filesRootDir = syncHarness.filesDir,
                    cacheRootDir = syncHarness.cacheDir,
                    assetDownloader = gatedDownloader,
                    resolveBackend = { _, accountId ->
                        val acc = syncHarness.accountStore.accountFor(accountId) ?: return@ContentDownloadManager null
                        com.epod.reader.data.content.ResolvedTabBackend(acc, syncHarness.feedBackend, syncHarness.laterBackend, syncHarness.booksBackend)
                    },
                    documentDao = syncHarness.documentDao,
                    artworkRepository = syncHarness.artworkRepository,
                    ioDispatcher = testDispatcher,
                )
            },
        )
        testScheduler.runCurrent()

        harness.viewModel.openDocument(article)
        testScheduler.runCurrent()

        // 1. While backfillGate is still suspended, parsedDocument is already displayed and ready to paginate!
        val initialState = harness.viewModel.uiState.value
        assertFalse(initialState.isLoadingDocument)
        assertFalse(initialState.isDownloadingDocument)
        assertNull(initialState.documentLoadError)
        assertNotNull(initialState.parsedDocument)
        val initialImgBlock = initialState.parsedDocument!!.blocks
            .filterIsInstance<com.epod.reader.engine.model.DocBlock.ImageBlock>().single()
        assertNull(initialImgBlock.localPath)

        harness.viewModel.readerActions.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 700,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 84,
        )
        testScheduler.runCurrent()

        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)
        val initialSlice = initialPaginated!!.pages.flatMap { it.items }
            .filterIsInstance<com.epod.reader.engine.model.PageSlice.ImageSlice>().single()
        assertNull(initialSlice.localPath)

        // 2. Release backfillGate: ViewModel automatically refreshes parsedDocument AND re-paginates using saved viewport!
        backfillGate.complete(Unit)
        advanceUntilIdle()

        val refreshedState = harness.viewModel.uiState.value
        val refreshedImgBlock = refreshedState.parsedDocument!!.blocks
            .filterIsInstance<com.epod.reader.engine.model.DocBlock.ImageBlock>().single()
        assertNotNull(refreshedImgBlock.localPath)
        assertEquals(600, refreshedImgBlock.intrinsicWidth)
        assertEquals(200, refreshedImgBlock.intrinsicHeight)

        val refreshedSlice = refreshedState.paginatedDocument!!.pages.flatMap { it.items }
            .filterIsInstance<com.epod.reader.engine.model.PageSlice.ImageSlice>().single()
        assertEquals(refreshedImgBlock.localPath, refreshedSlice.localPath)
        assertFalse("3:1 backfilled aspect ratio must update paginated slice height from 4:3 placeholder", initialSlice.heightPx == refreshedSlice.heightPx)
    }


    @Test
    fun openDocument_prependsArticleHeaderOnPageZeroForArticlesAndLeavesBooksUntouched() = runTest(testDispatcher) {
        val nov18_2026Ms = Instant.parse("2026-11-18T12:00:00Z").toEpochMilli()
        val articleHtml = File(tempDir, "article_with_dup_h1.html").apply {
            writeText(
                """
                <h1>Reader Header Feature</h1>
                <p>First real body paragraph after header.</p>
                <h2>Details</h2>
                <p>Second body paragraph.</p>
                """.trimIndent(),
            )
        }
        val epubFile = File(tempDir, "plain_book.epub").apply {
            writeBytes(buildMinimalEpubBytes())
        }

        val article = ReaderDocumentEntity(
            id = "art_header_vm",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Reader Header Feature",
            sourceName = "Tech Blog",
            author = "Jane Doe",
            charCount = 6_400,
            feedPublishedAtMs = nov18_2026Ms,
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val book = ReaderDocumentEntity(
            id = "book_no_header_vm",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Offline Book",
            sourceName = "Library",
            author = "Author",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        val harness = createHarness(
            initialDocs = listOf(article, book),
            nowMs = { nov18_2026Ms + 86_400_000L },
        )
        testScheduler.runCurrent()

        harness.viewModel.openDocument(article)
        advanceUntilIdle()

        val articleParsed = harness.viewModel.uiState.value.parsedDocument!!
        assertEquals(
            com.epod.reader.engine.model.DocBlock.Heading(1, com.epod.reader.engine.model.RichText.plain("Reader Header Feature")),
            articleParsed.blocks[0],
        )
        assertTrue(articleParsed.blocks[1] is com.epod.reader.engine.model.DocBlock.ArticleMeta)
        val expectedMeta = com.epod.reader.ui.components.EInkFormatters.formatReaderArticleHeaderMeta(
            doc = article,
            charsPerMinute = harness.viewModel.uiState.value.readingCharsPerMinute,
            nowEpochMs = nov18_2026Ms + 86_400_000L,
        )
        assertEquals(
            expectedMeta,
            (articleParsed.blocks[1] as com.epod.reader.engine.model.DocBlock.ArticleMeta).text.plainText,
        )
        assertEquals(com.epod.reader.engine.model.DocBlock.ArticleHeaderRule, articleParsed.blocks[2])
        assertEquals(
            "First real body paragraph after header.",
            (articleParsed.blocks[3] as com.epod.reader.engine.model.DocBlock.Paragraph).text.plainText,
        )

        harness.viewModel.readerActions.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 700,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 0,
        )
        testScheduler.runCurrent()

        val page0Items = harness.viewModel.uiState.value.paginatedDocument!!.pages[0].items
        val page0Text = page0Items.filterIsInstance<com.epod.reader.engine.model.PageSlice.TextSlice>()
        val page0Rules = page0Items.filterIsInstance<com.epod.reader.engine.model.PageSlice.RuleSlice>()
        assertEquals("Reader Header Feature", page0Text[0].plainTextSlice)
        assertTrue(page0Text[0].isHeading)
        assertEquals(expectedMeta, page0Text[1].plainTextSlice)
        assertEquals(1, page0Rules.size)
        assertEquals(2, page0Rules[0].heightPx)
        assertEquals("First real body paragraph after header.", page0Text[2].plainTextSlice)

        // Books must NOT receive article header blocks
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        val bookParsed = harness.viewModel.uiState.value.parsedDocument!!
        assertTrue(bookParsed.blocks.none { it is com.epod.reader.engine.model.DocBlock.ArticleMeta })
        assertTrue(bookParsed.blocks.none { it is com.epod.reader.engine.model.DocBlock.ArticleHeaderRule })
    }


    @Test
    fun openDocument_backfillsMissingSourceUrlForDownloadedLegacyArticle() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "legacy_no_src.html").apply {
            writeText("""<p>Read <a href="/details">details</a>.</p>""")
        }
        val legacyDoc = ReaderDocumentEntity(
            id = "art_legacy_src",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Legacy Article",
            sourceName = "Example",
            sourceUrl = null,
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val harness = createHarness(
            laterBackend = FakeLaterBackend(
                docById = mutableMapOf(
                    "art_legacy_src" to testNormalizedDocument(
                        remoteId = "art_legacy_src",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        sourceUrl = "https://example.com/articles/legacy",
                        title = "Legacy Article",
                    ),
                ),
            ),
            initialDocs = listOf(legacyDoc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(legacyDoc)
        advanceUntilIdle()

        val state = harness.viewModel.uiState.value
        assertEquals("https://example.com/articles/legacy", state.activeDoc?.sourceUrl)
        assertEquals("https://example.com/articles/legacy", harness.documentDao.getById("art_legacy_src")?.sourceUrl)
        val headerHeading = state.parsedDocument?.blocks?.firstOrNull() as? com.epod.reader.engine.model.DocBlock.Heading
        assertEquals("https://example.com/articles/legacy", headerHeading?.linkUrl)
        val bodyPara = state.parsedDocument?.blocks?.filterIsInstance<com.epod.reader.engine.model.DocBlock.Paragraph>()?.single()
        assertEquals(
            listOf(com.epod.reader.engine.model.InlineLinkSpan(5, 12, "https://example.com/details")),
            bodyPara?.text?.links,
        )
    }


    @Test
    fun readerPagination_persistsPerTabIndependentlyAndControlsPaginatedScreen() = runTest(testDispatcher) {
        val backingPrefs = EphemeralMemorySharedPreferences()
        val sharedPrefs = SharedPrefsAppPreferences(backingPrefs)
        assertFalse(sharedPrefs.isReaderPaginationEnabled(HomeTabKey.FEED))
        assertFalse(sharedPrefs.isReaderPaginationEnabled(HomeTabKey.LATER))
        assertFalse(sharedPrefs.isReaderPaginationEnabled(HomeTabKey.BOOKS))

        sharedPrefs.setReaderPaginationEnabled(HomeTabKey.FEED, true)
        sharedPrefs.setReaderPaginationEnabled(HomeTabKey.BOOKS, true)

        val reloadedPrefs = SharedPrefsAppPreferences(backingPrefs)
        assertTrue(reloadedPrefs.isReaderPaginationEnabled(HomeTabKey.FEED))
        assertFalse(reloadedPrefs.isReaderPaginationEnabled(HomeTabKey.LATER))
        assertTrue(reloadedPrefs.isReaderPaginationEnabled(HomeTabKey.BOOKS))

        val feedHtml = File(tempDir, "feed_pag.html").apply {
            writeText("<html><body><p>Feed item body.</p></body></html>")
        }
        val laterHtml = File(tempDir, "later_pag.html").apply {
            writeText("<html><body><p>Later item body.</p></body></html>")
        }
        val epubFile = File(tempDir, "book_pag.epub").apply {
            writeBytes(buildMinimalEpubBytes())
        }
        val feedDoc = ReaderDocumentEntity(
            id = "feed_pag_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Pag",
            localContentPath = feedHtml.absolutePath,
            isDownloaded = true,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_pag_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Pag",
            localContentPath = laterHtml.absolutePath,
            isDownloaded = true,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_pag_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Pag",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val harness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, bookDoc),
        )
        advanceUntilIdle()

        // E-Ink mode: Home and Reader are always paginated
        assertTrue(harness.viewModel.uiState.value.isPaginatedScreen)
        harness.viewModel.appearanceActions.setNonEInkMode(true)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)

        // Open Feed doc -> pagination defaults to false in Non-E-Ink mode
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.readerPaginationEnabled)
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)

        // Enable pagination for Feed -> only Feed changes
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(true)
        assertTrue(harness.viewModel.uiState.value.readerPaginationEnabled)
        assertTrue(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertTrue(harness.viewModel.uiState.value.isPaginatedScreen)
        assertTrue(harness.preferences.isReaderPaginationEnabled(HomeTabKey.FEED))
        assertFalse(harness.preferences.isReaderPaginationEnabled(HomeTabKey.LATER))
        assertFalse(harness.preferences.isReaderPaginationEnabled(HomeTabKey.BOOKS))

        // Open Later doc -> still false
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.readerPaginationEnabled)
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)

        // Open Book -> false, Toc is scrollable sheet (not paginated) in Non-E-Ink mode, Book toggle persists independently
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.readerPaginationEnabled)
        harness.viewModel.readerActions.openToc()
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        harness.viewModel.navigateBack()
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(true)
        assertTrue(harness.preferences.isReaderPaginationEnabled(HomeTabKey.BOOKS))
        assertFalse(harness.preferences.isReaderPaginationEnabled(HomeTabKey.LATER))

        // Turning off Non-E-Ink mode makes Later effective pagination true again
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        harness.viewModel.appearanceActions.setNonEInkMode(false)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertTrue(harness.viewModel.uiState.value.isPaginatedScreen)
    }


    @Test
    fun nonEInkPaginationAndNonEInkModeToggle_updatesDualPaneLayoutMetricsAndStepping() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "toggle_pagination.html").apply {
            val body = (1..90).joinToString("") { idx ->
                "<p>Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda.</p>"
            }
            writeText("<html><body><h1>Toggle Test</h1>$body</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "toggle_doc_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Toggle Test",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val prefs = InMemoryAppPreferences().apply {
            setNonEInkMode(true)
        }
        val harness = createHarness(
            initialDocs = listOf(doc),
            preferences = prefs,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()

        // EXPANDED_LANDSCAPE with nonEInkMode=true & paginationEnabled=false -> single-pane scroll metrics
        harness.viewModel.readerActions.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()
        assertEquals(DisplayConfigBucket.EXPANDED_LANDSCAPE, harness.viewModel.uiState.value.activeConfigBucket)
        assertTrue(harness.viewModel.uiState.value.formatting.dualPane)
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertFalse(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)

        // Stepping in single-pane mode moves by 1
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)

        // Enabling pagination in EXPANDED_LANDSCAPE immediately repaginates into dual-pane
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage % 2)
        val dualStart = harness.viewModel.uiState.value.currentReaderPage
        if (harness.viewModel.uiState.value.paginatedDocument!!.pageCount > dualStart + 2) {
            harness.viewModel.readerActions.nextReaderPage()
            advanceUntilIdle()
            assertEquals(dualStart + 2, harness.viewModel.uiState.value.currentReaderPage)
        }

        // Disabling pagination flips layoutMetrics.dualPane back to false and steps by 1
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertFalse(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)
        val beforeSingleStep = harness.viewModel.uiState.value.currentReaderPage
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(beforeSingleStep + 1, harness.viewModel.uiState.value.currentReaderPage)

        // Disabling nonEInkMode while paginationEnabled=false immediately activates dual-pane layoutMetrics
        harness.viewModel.appearanceActions.setNonEInkMode(false)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)
    }


    @Test
    fun openWithSavedProgressIntoDualPane_andFoldBackFromOddFinalSpread_preservesAlignmentAndAnchor() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "saved_progress_dual.html").apply {
            val body = (1..75).joinToString("") { idx ->
                "<p>Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu.</p>"
            }
            writeText("<html><body><h1>Saved Progress Dual</h1>$body</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "saved_prog_dual_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Saved Progress Dual",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
            readingProgress = 0.55f,
        )
        val harness = createHarness(
            initialDocs = listOf(doc),
        )
        advanceUntilIdle()

        // Open directly into EXPANDED_LANDSCAPE (anchoredCharOffset == null)
        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()

        val initialState = harness.viewModel.uiState.value
        assertTrue(initialState.isEffectiveDualPane)
        assertTrue(initialState.currentReaderPage > 0)
        assertEquals(0, initialState.currentReaderPage % 2)

        // Find a font size that yields an odd pageCount >= 3 so the final spread has no right page
        var dualPaginated = initialState.paginatedDocument!!
        for (candidateSize in listOf(14, 16, 18, 20, 22, 24, 26)) {
            if (dualPaginated.pageCount >= 3 && dualPaginated.pageCount % 2 == 1) break
            harness.viewModel.appearanceActions.setFontSizeSp(candidateSize)
            advanceUntilIdle()
            harness.viewModel.readerActions.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
            advanceUntilIdle()
            dualPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        }
        assertTrue("Expected odd dual-pane pageCount >= 3, got ${dualPaginated.pageCount}", dualPaginated.pageCount >= 3 && dualPaginated.pageCount % 2 == 1)

        val lastSpreadStart = dualPaginated.pageCount - 1
        harness.viewModel.readerActions.goToReaderPage(lastSpreadStart)
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(1f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
        val expectedAnchorChar = dualPaginated.pages[lastSpreadStart].startCharOffset

        // Fold back into COMPACT_PORTRAIT from the odd final spread
        harness.viewModel.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val foldedState = harness.viewModel.uiState.value
        assertFalse(foldedState.isEffectiveDualPane)
        val foldedPaginated = foldedState.paginatedDocument!!
        assertFalse(foldedPaginated.layoutMetrics.dualPane)
        val landedPage = foldedPaginated.pages[foldedState.currentReaderPage]
        assertTrue(
            "Expected expectedAnchorChar ($expectedAnchorChar) in [${landedPage.startCharOffset}, ${landedPage.endCharOffset}]",
            expectedAnchorChar in landedPage.startCharOffset..landedPage.endCharOffset,
        )
    }


    @Test
    fun dualPaneSpreadNavigation_anchorsProgressToSpreadStartAndOneOnFinalSpread() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "dual_progress_sync.html").apply {
            val paras = (1..60).joinToString("") { idx ->
                "<p>Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron.</p>"
            }
            writeText("<html><body>$paras</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "dual_prog_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Dual Progress",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
            readingProgress = 0f,
        )
        val harness = createHarness(initialDocs = listOf(doc))
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()

        val initial = harness.viewModel.uiState.value
        assertTrue(initial.isEffectiveDualPane)
        val dualPaginated = initial.paginatedDocument!!
        assertTrue("Expected >= 5 pages for multiple spreads, got ${dualPaginated.pageCount}", dualPaginated.pageCount >= 5)
        assertEquals(0, initial.currentReaderPage)
        assertEquals(0f, initial.anchoredProgress, 0.0001f)

        // Advance to spread 2..3 -> anchoredProgress uses spread start (page 2), not end of page 3
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val spread2State = harness.viewModel.uiState.value
        assertEquals(2, spread2State.currentReaderPage)
        assertEquals(
            dualPaginated.progressForPage(2, dualPane = true),
            spread2State.anchoredProgress,
            0.0001f,
        )
        assertEquals(
            dualPaginated.pages[2].startCharOffset.toFloat() / dualPaginated.totalChars.toFloat(),
            spread2State.anchoredProgress,
            0.0001f,
        )

        // Jump to final spread -> anchoredProgress is 1f
        val lastSpreadStart = (dualPaginated.pageCount - 1).let { it - (it % 2) }
        harness.viewModel.readerActions.goToReaderPage(lastSpreadStart)
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(1f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
    }


    @Test
    fun paginateReaderViewport_deduplicatesIdenticalRequests() = runTest {
        val htmlFile = File(tempDir, "dedup_pag.html").apply {
            writeText("<html><body><p>Hello deduplication world across a simple paragraph.</p></body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "dedup_pag_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Dedup Pag",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val recordingMeasurer = com.epod.reader.testutil.RecordingParagraphMeasurer()
        val vm = createHarness(
            initialDocs = listOf(doc.copy(tabSlot = TabSlot.LATER.name)),
            measurer = recordingMeasurer,
        ).viewModel
        advanceUntilIdle()

        vm.openDocument(doc)
        advanceUntilIdle()

        vm.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        // Call again immediately with identical parameters while in-flight
        vm.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val afterFirst = recordingMeasurer.callCount
        assertTrue(afterFirst > 0)

        // Calling again after completion with identical parameters must be a no-op
        vm.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(afterFirst, recordingMeasurer.callCount)
    }

}
