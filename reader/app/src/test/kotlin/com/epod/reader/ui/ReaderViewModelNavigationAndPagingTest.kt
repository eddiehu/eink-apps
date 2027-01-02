package com.epod.reader.ui

import android.content.ContextWrapper
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.components.SETTINGS_MAX_SECTION_SPACING_DP
import com.epod.eink.ui.components.SETTINGS_MIN_SECTION_SPACING_DP
import com.epod.eink.ui.components.computeSettingsVerticalRhythm
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.OpenTypeTableSniffer
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.SessionCheckpointStore
import com.epod.reader.data.prefs.SharedPrefsAppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.ui.screens.READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
import com.epod.reader.ui.screens.READER_SETTINGS_GAP_COUNT
import com.epod.reader.ui.screens.TabConnectOption
import com.epod.reader.ui.screens.VisiblePageItemBounds
import com.epod.reader.ui.screens.buildTabConnectOptions
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.READER_TOP_BAR_BUTTON_SIZE_DP
import com.epod.reader.ui.screens.computeVisibleReaderPageIndex
import com.epod.reader.ui.screens.countReaderTopBarActions
import com.epod.reader.ui.screens.extractBatteryPercent
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.resolveFinalPageActionBarHeightDp
import com.epod.reader.ui.screens.resolveFinalPageFooterReserveDp
import com.epod.reader.ui.screens.resolveReaderTopBarActionSpacingDp
import com.epod.reader.ui.screens.resolveShareableArticleUrl
import com.epod.reader.ui.screens.shouldShowFetchFullArticle
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.KOMPAKT_TEST_VIEWPORTS
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TEST_READWISE_LATER_CAPS
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.epod.reader.ui.state.AppRoute



@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelNavigationAndPagingTest : ReaderViewModelTestBase() {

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

    @Test
    fun progressivePagination_partialTurnPageAndCompletionReanchorsWithoutJumpOrPaceLoss() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Body = (1..14).joinToString("") { "<p>Chapter one paragraph $it with plenty of words to span multiple pages cleanly.</p>" }
        val ch2Body = (1..16).joinToString("") { "<p>Chapter two paragraph $it with plenty of words to span multiple pages cleanly.</p>" }
        val ch3Body = (1..12).joinToString("") { "<p>Chapter three paragraph $it with plenty of words to finish the book cleanly.</p>" }
        val epubFile = File(tempDir, "prog_reanchor.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Progressive Reanchor Book",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Body</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Body</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Body</body></html>",
                    ),
                ),
            )
        }
        val book = ReaderDocumentEntity(
            id = "prog_reanchor_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Progressive Reanchor Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0.42f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { now },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()

        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialState = vm.uiState.value
        val partial = partialState.paginatedDocument!!
        assertFalse("Expected initial partial pagination", partial.isComplete)
        assertNotNull(partial.provisionalBookPageEstimate)
        assertTrue(partial.pages.first().startCharOffset > 0)

        // Turn a page within the partial chapter after 20s dwell -> updates pace
        val initialCpm = vm.uiState.value.readingCharsPerMinute
        val partialPageBefore = vm.uiState.value.currentReaderPage
        now += 20_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        val partialPageAfter = vm.uiState.value.currentReaderPage
        assertEquals(partialPageBefore + 1, partialPageAfter)
        val anchoredStartChar = partial.pages[partialPageAfter].startCharOffset
        val cpmAfterPartialTurn = vm.uiState.value.readingCharsPerMinute
        assertTrue("Expected EWMA pace update on partial page turn", cpmAfterPartialTurn != initialCpm)

        // Accumulate 10s on the current page BEFORE background pagination finishes
        now += 10_000L
        val progressBeforeComplete = vm.uiState.value.anchoredProgress

        // Release background chapters -> complete doc arrives and re-indexes currentReaderPage cleanly
        gate.releaseAll()
        testScheduler.runCurrent()

        val completeState = vm.uiState.value
        val complete = completeState.paginatedDocument!!
        assertTrue(complete.isComplete)
        assertNull(complete.provisionalBookPageEstimate)
        assertEquals(
            "Completion must re-anchor exact page of anchoredCharOffset without jump",
            complete.pageIndexForCharOffset(anchoredStartChar),
            completeState.currentReaderPage,
        )
        assertTrue("Global page index should shift past chapter 1", completeState.currentReaderPage > partialPageAfter)
        assertEquals(progressBeforeComplete, completeState.anchoredProgress, 1e-6f)

        // Dwell another 10s and turn page -> preserved activeMs (20s total) updates EWMA pace
        now += 10_000L
        val reindexedPage = completeState.currentReaderPage
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        assertEquals(reindexedPage + 1, vm.uiState.value.currentReaderPage)
        assertTrue(
            "Expected ReadingPaceTracker to preserve activeMs across reindex and update CPM",
            vm.uiState.value.readingCharsPerMinute != cpmAfterPartialTurn,
        )
    }

    @Test
    fun progressivePagination_boundaryNextPrevAndWtrAutoPromoteAcrossSinglePageChapters() = runTest(testDispatcher) {
        val now = 1_800_000_000_000L
        val epubFile = File(tempDir, "prog_1p_chapters.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Short Chapters Book",
                    chapters = listOf(
                        "Cover" to "<html><body><h1>Cover</h1><p>Short single page cover chapter.</p></body></html>",
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>Short single page chapter one.</p></body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>Final single page chapter two.</p></body></html>",
                    ),
                ),
            )
        }
        val wtrBook = ReaderDocumentEntity(
            id = "prog_wtr_1p",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            title = "Short Chapters Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val booksBackend = FakeBooksBackend()
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(wtrBook),
            nowMs = { now },
            gateDispatcher = gate,
            booksBackend = booksBackend,
        )
        testScheduler.runCurrent()

        vm.openDocument(wtrBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partial0 = vm.uiState.value.paginatedDocument!!
        assertFalse(partial0.isComplete)
        assertEquals(1, partial0.pageCount)
        assertFalse(partial0.pages.last().isFinalPage)
        assertTrue(partial0.progressForPage(0) < 1f)

        // Forward boundary on 1-page Cover chapter -> promotes WTR -> READING and retargets to Chapter 1
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partial0) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partial1 = vm.uiState.value.paginatedDocument!!
        assertTrue(partial1 !== partial0)
        assertFalse(partial1.isComplete)
        assertEquals(0, vm.uiState.value.currentReaderPage)
        assertEquals(BookStatus.READING, vm.uiState.value.activeDoc?.resolvedBookStatus)
        assertTrue(vm.uiState.value.anchoredProgress > 0f)
        assertTrue(partial1.pages.first().startCharOffset > 0)

        // Backward boundary on Chapter 1 -> retargets back to Cover chapter
        vm.readerActions.prevReaderPage()
        gate.armForNextPartial(partial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialBack = vm.uiState.value.paginatedDocument!!
        assertTrue(partialBack !== partial1)
        assertEquals(0, partialBack.pages.first().startCharOffset)
        assertEquals(partialBack.pageCount - 1, vm.uiState.value.currentReaderPage)

        // Step forward twice to reach final Chapter 2 (isFinalPage = true)
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partialBack) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partial1Again = vm.uiState.value.paginatedDocument!!
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partial1Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialFinal = vm.uiState.value.paginatedDocument!!
        assertTrue(partialFinal.pages.last().isFinalPage)
        assertEquals(1f, partialFinal.progressForPage(partialFinal.pageCount - 1), 1e-6f)

        // Also verify dual-pane boundary navigation while !isComplete (even page count)
        val dualCh1 = (1..20).joinToString("") { "<p>Dual pane ch1 para $it with words to make two pages.</p>" }
        val dualCh2 = (1..20).joinToString("") { "<p>Dual pane ch2 para $it with words to make two pages.</p>" }
        val dualEpub = File(tempDir, "prog_dual.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Dual Progressive",
                    chapters = listOf(
                        "Part 1" to "<html><body><h1>Part 1</h1>$dualCh1</body></html>",
                        "Part 2" to "<html><body><h1>Part 2</h1>$dualCh2</body></html>",
                    ),
                ),
            )
        }
        val dualBook = wtrBook.copy(
            id = "prog_dual_book",
            shelf = BookStatus.READING.mcpShelf,
            localContentPath = dualEpub.absolutePath,
        )
        gate.releaseAll()
        vm.appearanceActions.setNonEInkMode(true)
        vm.appearanceActions.setReaderPaginationEnabled(true)
        vm.appearanceActions.setDualPane(true)
        vm.openDocument(dualBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        testScheduler.runCurrent()

        val dualPartial0 = vm.uiState.value.paginatedDocument!!
        assertFalse(dualPartial0.isComplete)
        assertTrue(vm.uiState.value.isEffectiveDualPane)
        // Advance to last spread of Part 1
        while (vm.uiState.value.currentReaderPage + 2 < dualPartial0.pageCount) {
            vm.readerActions.nextReaderPage()
            testScheduler.runCurrent()
        }
        assertTrue(vm.uiState.value.paginatedDocument === dualPartial0)
        // One more nextReaderPage at last spread crosses to Part 2
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(dualPartial0) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val dualPartial1 = vm.uiState.value.paginatedDocument!!
        assertTrue(dualPartial1 !== dualPartial0)
        assertTrue(dualPartial1.pages.first().startCharOffset > 0)
        assertEquals(0, vm.uiState.value.currentReaderPage)

        // prevReaderPage at spread 0 steps back to Part 1's last spread (even-aligned)
        vm.readerActions.prevReaderPage()
        gate.armForNextPartial(dualPartial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val dualBack = vm.uiState.value.paginatedDocument!!
        assertEquals(0, dualBack.pages.first().startCharOffset)
        assertEquals(0, vm.uiState.value.currentReaderPage % 2)
        gate.releaseAll()
    }

    @Test
    fun progressivePagination_outOfChapterTocFootnoteBacklinkReturnAndFormattingCancel() = runTest(testDispatcher) {
        val ch1Filler = List(18) { "<p>Chapter 1 filler $it for spacing across pages cleanly.</p>" }.joinToString("")
        val ch2Filler = List(18) { "<p>Chapter 2 filler $it for spacing across pages cleanly.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_jumps.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                        "META-INF/container.xml" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                              <rootfiles>
                                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                              </rootfiles>
                            </container>
                        """.trimIndent().toByteArray(),
                        "OEBPS/content.opf" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Jumps Book</dc:title></metadata>
                              <manifest>
                                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                                <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                                <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                                <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                              </manifest>
                              <spine toc="ncx"><itemref idref="ch1"/><itemref idref="ch2"/><itemref idref="notes"/></spine>
                            </package>
                        """.trimIndent().toByteArray(),
                        "OEBPS/toc.ncx" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                              <navMap>
                                <navPoint id="p1" playOrder="1"><navLabel><text>Ch 1</text></navLabel><content src="xhtml/ch1.xhtml"/></navPoint>
                                <navPoint id="p2" playOrder="2"><navLabel><text>Ch 2</text></navLabel><content src="xhtml/ch2.xhtml"/></navPoint>
                                <navPoint id="p3" playOrder="3"><navLabel><text>Notes</text></navLabel><content src="xhtml/notes.xhtml"/></navPoint>
                              </navMap>
                            </ncx>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/ch1.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Ch 1</h1>
                              <p>Reference here<a id="ref1" href="notes.xhtml#n1">1</a>.</p>
                              $ch1Filler
                            </body></html>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/ch2.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Ch 2</h1>
                              $ch2Filler
                            </body></html>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/notes.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Notes</h1>
                              <ol class="footnotes">
                                <li id="n1"><p>Endnote text <a href="ch1.xhtml#ref1">&#8617;</a></p></li>
                              </ol>
                            </body></html>
                        """.trimIndent().toByteArray(),
            ),
        )
        val book = ReaderDocumentEntity(
            id = "prog_jumps_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Jumps Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { 1_800_000_000_000L },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        val parsed = vm.uiState.value.parsedDocument!!
        val ch1EndOffset = partialCh1.pages.last().endCharOffset
        val ch2Toc = parsed.toc.first { it.title == "Ch 2" }
        assertEquals(
            "Expected Ch 2 TOC entry to start exactly at Ch 1 last.endCharOffset",
            ch1EndOffset,
            parsed.globalCharOffset(ch2Toc.blockIndex, ch2Toc.charOffset),
        )

        // 1. jumpToTocEntry at exact pages.last().endCharOffset must re-target to Ch 2 (half-open interval)
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh2 !== partialCh1)
        assertEquals(ch1EndOffset, partialCh2.pages.first().startCharOffset)
        assertTrue(vm.uiState.value.anchoredProgress > 0f)

        // Jump back to Ch 1 TOC
        val ch1Toc = parsed.toc.first { it.title == "Ch 1" }
        vm.readerActions.jumpToTocEntry(ch1Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh1Again = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialCh1Again.pages.first().startCharOffset)

        // 2. Open footnote & jumpToActiveFootnote out-of-chapter while !isComplete
        val fnId = "oebps/xhtml/notes.xhtml#n1"
        val preJumpProgress = vm.uiState.value.anchoredProgress
        val expectedSourcePage = (partialCh1Again.provisionalBookPageEstimate?.pageOffset ?: 0) +
            vm.uiState.value.currentReaderPage + 1
        vm.readerActions.openFootnote(fnId)
        vm.readerActions.jumpToActiveFootnote()
        gate.armForNextPartial(partialCh1Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialNotes = vm.uiState.value.paginatedDocument!!
        assertTrue(partialNotes !== partialCh1Again)
        assertEquals(expectedSourcePage, vm.uiState.value.footnoteReturnAnchor?.sourcePageNumber)
        assertEquals(preJumpProgress, vm.uiState.value.anchoredProgress, 1e-6f)

        // 3. returnFromFootnoteJump out-of-chapter returns to Ch 1 preserving preJumpProgress
        vm.readerActions.returnFromFootnoteJump()
        gate.armForNextPartial(partialNotes) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialReturned = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialReturned.pages.first().startCharOffset)
        assertNull(vm.uiState.value.footnoteReturnAnchor)
        assertEquals(preJumpProgress, vm.uiState.value.anchoredProgress, 1e-6f)

        // 4. Jump to footnote again, dismiss return anchor, then jumpToBacklink out-of-chapter to Ch 1
        vm.readerActions.openFootnote(fnId)
        vm.readerActions.jumpToActiveFootnote()
        gate.armForNextPartial(partialReturned) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialNotes2 = vm.uiState.value.paginatedDocument!!
        vm.readerActions.dismissFootnoteReturnAnchor()
        val noteBlockIdx = parsed.footnotes.getValue(fnId).targetBlockIndex!!
        val noteBlock = parsed.blocks[noteBlockIdx] as com.epod.reader.engine.model.DocBlock.ListItem
        val backlink = noteBlock.text.backlinks.single()
        vm.readerActions.jumpToBacklink(backlink.targetBlockIndex, backlink.targetCharOffset)
        gate.armForNextPartial(partialNotes2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialBacklink = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialBacklink.pages.first().startCharOffset)
        assertNull(vm.uiState.value.footnoteReturnAnchor)

        // 5. Formatting change cancels background pass and re-layouts current chapter immediately
        vm.appearanceActions.setFontSizeSp(22)
        gate.armForNextPartial(partialBacklink) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialLargerFont = vm.uiState.value.paginatedDocument!!
        assertTrue(partialLargerFont !== partialBacklink)
        assertFalse(partialLargerFont.isComplete)
        assertEquals(22, vm.uiState.value.formatting.fontSizeSp)

        gate.releaseAll()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.paginatedDocument!!.isComplete)
    }

    @Test
    fun progressivePagination_outOfWindowTocJumpPromotesWtrSplitsSessionAndPersistsProgress() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Filler = List(18) { "<p>Chapter 1 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val ch2Filler = List(18) { "<p>Chapter 2 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val ch3Filler = List(18) { "<p>Chapter 3 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_wtr_toc_session.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "WTR TOC Session Book",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Filler</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Filler</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Filler</body></html>",
                    ),
                ),
            )
        }
        val wtrBook = ReaderDocumentEntity(
            id = "prog_wtr_toc_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            remoteBookId = "rw_wtr_toc_book",
            title = "WTR TOC Session Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val booksBackend = FakeBooksBackend()
        val sessionTracker = ReadingSessionTracker(nowMs = { now })
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, documentDao, preferences) = createProgressiveVm(
            initialDocs = listOf(wtrBook),
            nowMs = { now },
            gateDispatcher = gate,
            booksBackend = booksBackend,
            sessionTracker = sessionTracker,
        )
        testScheduler.runCurrent()

        vm.openDocument(wtrBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        assertTrue(partialCh1.pageCount >= 3)
        assertEquals(BookStatus.WANT_TO_READ, vm.uiState.value.activeDoc?.resolvedBookStatus)

        // 1. Out-of-window forward TOC jump on WANT_TO_READ book while !isComplete promotes to READING & sets lastReadBookId
        val parsed = vm.uiState.value.parsedDocument!!
        val ch2Toc = parsed.toc.first { it.title == "Chapter 2" }
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh2.isComplete)
        assertEquals(BookStatus.READING, vm.uiState.value.activeDoc?.resolvedBookStatus)
        assertEquals(wtrBook.id, vm.uiState.value.lastReadBookId)
        assertEquals(wtrBook.id, preferences.lastReadBookIdFlow.value)
        assertEquals(BookStatus.READING, documentDao.getById(wtrBook.id)?.resolvedBookStatus)
        val expectedCh2Progress = vm.uiState.value.anchoredProgress
        assertTrue(expectedCh2Progress > 0f)

        // Advance past 15_000L progress persist debounce -> readingProgress persisted in Room
        advanceTimeBy(15_100L)
        testScheduler.runCurrent()
        assertEquals(
            expectedCh2Progress,
            documentDao.getById(wtrBook.id)!!.readingProgress,
            1e-5f,
        )

        // 2. Accumulate a qualifying reading session (2 forward turns, 140s active), then jump out-of-window to Chapter 3
        now += 70_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        now += 70_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        assertTrue("Expected zero recorded sessions before jump", booksBackend.recordedSessions.isEmpty())

        val ch3Toc = parsed.toc.first { it.title == "Chapter 3" }
        vm.readerActions.jumpToTocEntry(ch3Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        // forceJump = true split and completed the pre-jump session even though clampedPage == previousPage in retargetJumpOutOfWindow
        assertEquals(1, booksBackend.recordedSessions.size)
        assertEquals("rw_wtr_toc_book", booksBackend.recordedSessions[0].remoteBookId)
        val expectedCh3Progress = vm.uiState.value.anchoredProgress
        assertTrue(expectedCh3Progress > expectedCh2Progress)

        advanceTimeBy(15_100L)
        testScheduler.runCurrent()
        assertEquals(
            expectedCh3Progress,
            documentDao.getById(wtrBook.id)!!.readingProgress,
            1e-5f,
        )
        gate.releaseAll()
        testScheduler.runCurrent()
    }

    @Test
    fun progressivePagination_prePartialTocJumpAndRetargetAcrossChapterBoundaryBranches() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Filler = List(18) { "<p>Chapter 1 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val ch2Filler = List(4) { "<p>Chapter 2 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val ch3Filler = List(18) { "<p>Chapter 3 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_pre_partial_and_boundary.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Boundary Branches Book</dc:title></metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch3" href="xhtml/ch3.xhtml" media-type="application/xhtml+xml"/>
                        <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx"><itemref idref="ch1"/><itemref idref="ch2"/><itemref idref="ch3"/><itemref idref="notes"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/toc.ncx" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="p1" playOrder="1"><navLabel><text>Ch 1</text></navLabel><content src="xhtml/ch1.xhtml"/></navPoint>
                        <navPoint id="p2" playOrder="2"><navLabel><text>Ch 2</text></navLabel><content src="xhtml/ch2.xhtml"/></navPoint>
                        <navPoint id="p3" playOrder="3"><navLabel><text>Ch 3</text></navLabel><content src="xhtml/ch3.xhtml"/></navPoint>
                        <navPoint id="p4" playOrder="4"><navLabel><text>Notes</text></navLabel><content src="xhtml/notes.xhtml"/></navPoint>
                      </navMap>
                    </ncx>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 1</h1>
                      <p>Footnote reference<a id="ref1" href="notes.xhtml#n1">1</a>.</p>
                      $ch1Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch2.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 2</h1>
                      $ch2Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch3.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 3</h1>
                      $ch3Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/notes.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Notes</h1>
                      <ol class="footnotes">
                        <li id="n1"><p>Endnote text <a href="ch1.xhtml#ref1">&#8617;</a></p></li>
                      </ol>
                    </body></html>
                """.trimIndent().toByteArray(),
            ),
        )
        val book = ReaderDocumentEntity(
            id = "prog_pre_partial_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Boundary Branches Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { now },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()

        // 1. Start pagination WITHOUT running/releasing partial -> paginatedDocument == null && paginateJob?.isActive == true
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        assertNull(vm.uiState.value.paginatedDocument)

        val parsed = vm.uiState.value.parsedDocument!!
        val ch2Toc = parsed.toc.first { it.title == "Ch 2" }
        val ch2Offset = parsed.globalCharOffset(ch2Toc.blockIndex, ch2Toc.charOffset)

        // jumpToTocEntry before first partial arrives cancels active job and targets Ch 2 directly
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh2.isComplete)
        assertEquals(AppRoute.Reader(book.id), vm.uiState.value.route)
        assertEquals(ch2Offset, partialCh2.pages.first().startCharOffset)

        // 2. retargetAcrossChapterBoundary with footnoteReturnAnchor != null & showOverlay == true
        val ch1Toc = parsed.toc.first { it.title == "Ch 1" }
        vm.readerActions.jumpToTocEntry(ch1Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh1 = vm.uiState.value.paginatedDocument!!

        val preFootnoteProgress = vm.uiState.value.anchoredProgress
        val cpmBeforeFootnote = vm.uiState.value.readingCharsPerMinute
        vm.readerActions.openFootnote("oebps/xhtml/notes.xhtml#n1")
        vm.readerActions.jumpToActiveFootnote()
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialNotes = vm.uiState.value.paginatedDocument!!
        assertNotNull(vm.uiState.value.footnoteReturnAnchor)

        // Advance to end of Notes (or prev across boundary to Ch 3) with overlay visible
        vm.readerActions.toggleReaderOverlay()
        assertTrue(vm.uiState.value.showOverlay)
        now += 20_000L
        vm.readerActions.prevReaderPage() // boundary backward from Notes -> Ch 3 while footnoteReturnAnchor != null
        gate.armForNextPartial(partialNotes) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh3FromFootnote = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh3FromFootnote !== partialNotes)
        assertFalse("Expected showOverlay dismissed on retargetAcrossChapterBoundary", vm.uiState.value.showOverlay)
        assertEquals(preFootnoteProgress, vm.uiState.value.anchoredProgress, 1e-6f)
        assertEquals(cpmBeforeFootnote, vm.uiState.value.readingCharsPerMinute)

        // 3. Dismiss return anchor, return to Ch 2, dwell 20s on last page with overlay open -> boundary step updates CPM (paceUpdated == true)
        vm.readerActions.dismissFootnoteReturnAnchor()
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh3FromFootnote) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh2Again = vm.uiState.value.paginatedDocument!!

        // Walk to last page of Ch 2, dwell 65s while actively reading, open overlay, then cross boundary -> chrome dismissed + paceUpdated == true
        while (vm.uiState.value.currentReaderPage < partialCh2Again.pageCount - 1) {
            now += 15_000L
            vm.readerActions.nextReaderPage()
            testScheduler.runCurrent()
        }
        val cpmBeforeBoundaryTurn = vm.uiState.value.readingCharsPerMinute
        now += 20_000L
        vm.readerActions.toggleReaderOverlay()
        assertTrue(vm.uiState.value.showOverlay)
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partialCh2Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh3 = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh3 !== partialCh2Again)
        assertFalse("Expected showOverlay dismissed on boundary turn", vm.uiState.value.showOverlay)
        assertTrue(
            "Expected retargetAcrossChapterBoundary with elapsed nowMs to update CPM ($cpmBeforeBoundaryTurn -> ${vm.uiState.value.readingCharsPerMinute})",
            vm.uiState.value.readingCharsPerMinute != cpmBeforeBoundaryTurn,
        )

        gate.releaseAll()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.paginatedDocument!!.isComplete)
    }

    @Test
    fun `prevChapter and nextChapter retarget across chapter boundaries even when currentReaderPage is not at boundary`() = runTest(testDispatcher) {
        val ch1Body = (1..20).joinToString("") { "<p>Chapter 1 paragraph $it with enough text to span multiple pages.</p>" }
        val ch2Body = (1..20).joinToString("") { "<p>Chapter 2 paragraph $it with enough text to span multiple pages.</p>" }
        val ch3Body = (1..20).joinToString("") { "<p>Chapter 3 paragraph $it with enough text to span multiple pages.</p>" }
        val epubFile = File(tempDir, "chapter_buttons_midpage.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Midpage Chapter Jump",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Body</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Body</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Body</body></html>",
                    ),
                ),
            )
        }
        val book = ReaderDocumentEntity(
            id = "midpage_ch_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Midpage Chapter Jump",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { 1_700_000_000_000L },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partial1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partial1.isComplete)
        assertTrue("Expected multi-page Chapter 1, was ${partial1.pageCount}", partial1.pageCount >= 2)
        // Navigate to page 0 (not last page), then invoke nextChapter() directly
        vm.readerActions.goToReaderPage(0)
        testScheduler.runCurrent()
        assertEquals(0, vm.uiState.value.currentReaderPage)

        vm.readerActions.nextChapter()
        gate.armForNextPartial(partial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partial2 = vm.uiState.value.paginatedDocument!!
        assertTrue(partial2 !== partial1)
        assertFalse(partial2.isComplete)
        assertTrue(partial2.pages.first().startCharOffset > 0)
        assertTrue("Expected multi-page Chapter 2, was ${partial2.pageCount}", partial2.pageCount >= 2)

        // Move to last page of Chapter 2 (not page 0), then invoke prevChapter() directly
        vm.readerActions.goToReaderPage(partial2.pageCount - 1)
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.currentReaderPage > 0)

        vm.readerActions.prevChapter()
        gate.armForNextPartial(partial2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val backToCh1 = vm.uiState.value.paginatedDocument!!
        assertTrue(backToCh1 !== partial2)
        assertEquals(0, backToCh1.pages.first().startCharOffset)

        gate.releaseAll()
        testScheduler.runCurrent()
    }
}
