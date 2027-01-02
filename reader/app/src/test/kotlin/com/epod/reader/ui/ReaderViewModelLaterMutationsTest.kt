package com.epod.reader.ui

import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.ui.screens.shouldShowFetchFullArticle
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TEST_READWISE_LATER_CAPS
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceTimeBy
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
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.ConfirmAction

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelLaterMutationsTest : ReaderViewModelTestBase() {

    @Test
    fun twoStepConfirmation_archivesArticleAndMarksBookFinished() = runTest(testDispatcher) {
        val articleHtmlFile = File(tempDir, "art.html").apply {
            writeText("<p>Short article body.</p>")
        }
        val epubFile = File(tempDir, "fin.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Done Book",
            chapters = listOf("Chapter 1" to "<html><body><p>End of book.</p></body></html>"),
            includeNav = false,
        )

        val article = ReaderDocumentEntity(
            id = "art_fin",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Short Article",
            localContentPath = articleHtmlFile.absolutePath,
            isDownloaded = true,
        )
        val book = ReaderDocumentEntity(
            id = "book_fin",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_fin",
            title = "Done Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(article, book),
        )
        advanceUntilIdle()

        // 1. Open article, request confirm, cancel, then request & confirm Archive
        harness.viewModel.openDocument(article)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.cancelConfirmAction()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)

        harness.viewModel.readerActions.requestConfirmAction()
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("art_fin")?.location)
        assertTrue("art_fin" in laterBackend.archivedCalls)

        // 2. Open book, request confirm & finish
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.FINISH_BOOK, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val finishedBook = harness.documentDao.getById("book_fin")!!
        assertEquals("finished", finishedBook.shelf)
        assertTrue(finishedBook.isFinishedBook)
        assertEquals(1f, finishedBook.bookListProgress, 0.001f)
        assertEquals(listOf("book_fin"), harness.viewModel.uiState.value.books.map { it.id })
        assertEquals(NormalizedBookShelf.FINISHED, booksBackend.setBookStatusCalls.single { it.remoteBookId == "rw_fin" }.shelf)
    }


    @Test
    fun confirmPendingAction_withoutPriorRequestExecutesDefaultActionDirectly() = runTest(testDispatcher) {
        val laterHtmlFile = File(tempDir, "direct_later.html").apply {
            writeText("<html><body><p>Direct archive body.</p></body></html>")
        }
        val archivedHtmlFile = File(tempDir, "direct_archived.html").apply {
            writeText("<html><body><p>Direct move to later body.</p></body></html>")
        }
        val epubFile = File(tempDir, "direct_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Direct Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Finished chapter text.</p></body></html>"),
            includeNav = false,
        )

        val laterArticle = ReaderDocumentEntity(
            id = "art_direct_later",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Direct Later Article",
            localContentPath = laterHtmlFile.absolutePath,
            isDownloaded = true,
        )
        val archivedArticle = ReaderDocumentEntity(
            id = "art_direct_arch",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Direct Archived Article",
            localContentPath = archivedHtmlFile.absolutePath,
            isDownloaded = true,
        )
        val book = ReaderDocumentEntity(
            id = "book_direct_fin",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_direct_fin",
            title = "Direct Finish Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(laterArticle, archivedArticle, book),
        )
        advanceUntilIdle()

        // 1. Later article archives directly without requestConfirmAction()
        harness.viewModel.openDocument(laterArticle)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("art_direct_later")?.location)
        assertTrue("art_direct_later" in laterBackend.archivedCalls)

        // 2. Archived article moves to Later directly without requestConfirmAction()
        harness.viewModel.openDocument(archivedArticle)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("art_direct_arch")?.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "art_direct_arch" })

        // 3. Book finishes directly without requestConfirmAction()
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals("finished", harness.documentDao.getById("book_direct_fin")?.shelf)
        assertEquals(NormalizedBookShelf.FINISHED, booksBackend.setBookStatusCalls.single { it.remoteBookId == "rw_direct_fin" }.shelf)
    }


    @Test
    fun navigationHierarchy_moveToLater_cancelledDebounceAndSignOut() = runTest(testDispatcher) {
        val longBody = (1..80).joinToString(" ") { "DebounceWord$it" }
        val laterHtml = File(tempDir, "later_nav.html").apply {
            writeText("<p>$longBody</p>")
        }
        val archivedHtml = File(tempDir, "arch_nav.html").apply {
            writeText("<p>Archived body.</p>")
        }
        val epubFile = File(tempDir, "nav_book.epub").apply {
            writeBytes(buildMinimalEpubBytes())
        }

        val laterDoc = ReaderDocumentEntity(
            id = "art_nav_later",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Nav",
            localContentPath = laterHtml.absolutePath,
            isDownloaded = true,
        )
        val archivedDoc = ReaderDocumentEntity(
            id = "art_nav_arch",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Arch Nav",
            localContentPath = archivedHtml.absolutePath,
            isDownloaded = true,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_nav",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Nav",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
        val laterBackend = FakeLaterBackend()
        val harness = createHarness(
            accountStore = accountStore,
            laterBackend = laterBackend,
            initialDocs = listOf(laterDoc, archivedDoc, bookDoc),
        )
        advanceUntilIdle()

        // 1. Settings -> UiFontPicker -> Settings -> DevSettings -> navigateBack() -> Settings -> Home
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.openSettings()
        assertEquals(AppRoute.Settings, harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.openUiFontPicker()
        assertEquals(AppRoute.UiFontPicker, harness.viewModel.uiState.value.route)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Settings, harness.viewModel.uiState.value.route)
        harness.viewModel.openDevSettings()
        assertEquals(AppRoute.DevSettings, harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Settings, harness.viewModel.uiState.value.route)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 2. Reader overlay/formatting/confirm navigateBack hierarchy + status bar visibility
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.hideReaderOverlay()
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.toggleReaderOverlay()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.FINISH_BOOK, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        harness.viewModel.navigateBack() // Dismiss ConfirmAction
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack() // Dismiss FormattingSheet
        assertFalse(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack() // With only overlay visible, Back closes Reader -> Home directly
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertNull(harness.viewModel.uiState.value.activeDoc)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 2b. Toggling overlay on and pressing Back exits Reader in one step; active footnoteReturnAnchor intercepts first
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        val footnoteHtml = File(tempDir, "fn_overlay_back.html").apply {
            writeText(
                "<p>Intro paragraph with footnote marker<sup id=\"fnr1\"><a href=\"#fn1\">1</a></sup>.</p>" +
                    (1..18).joinToString("") { "<p>Filler paragraph $it pushing the footnote definition onto another page.</p>" } +
                    "<div class=\"footnotes\"><ol><li id=\"fn1\"><p>1. Footnote target content. <a href=\"#fnr1\">&#8617;</a></p></li></ol></div>",
            )
        }
        val footnoteDoc = ReaderDocumentEntity(
            id = "art_nav_fn",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Footnote Nav",
            localContentPath = footnoteHtml.absolutePath,
            isDownloaded = true,
        )
        harness.documentDao.upsertAll(listOf(footnoteDoc))
        harness.viewModel.openDocument(footnoteDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.readerActions.openFootnote("fn1")
        harness.viewModel.readerActions.jumpToActiveFootnote()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.navigateBack() // Returns from footnote jump instead of closing Reader
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("art_nav_fn"), harness.viewModel.uiState.value.route)
        assertNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        harness.viewModel.navigateBack() // Even if overlay remained visible, next Back closes Reader -> Home
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 3. 400ms debounced goToReaderPage cancelled cleanly on confirmPendingAction (#17)
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(320, 480, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)
        harness.viewModel.readerActions.goToReaderPage(0)
        harness.viewModel.readerActions.nextReaderPage()
        // Confirm archive before 400ms debounce fires -> must cancel debounce and leave readingProgress = 1f
        advanceTimeBy(150L)
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val archivedLater = harness.documentDao.getById("art_nav_later")!!
        assertEquals(DocumentLocations.ARCHIVE, archivedLater.location)
        assertEquals(1f, archivedLater.readingProgress, 0.0001f)

        // 4. ConfirmAction.MOVE_TO_LATER moves archived article back to Later
        harness.viewModel.openDocument(archivedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.MOVE_TO_LATER, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("art_nav_arch")?.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "art_nav_arch" })

        // 5. signOutAccount clears account, DB, and stays on Home with unbound tabs
        harness.viewModel.accountActions.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()
        assertFalse(accountStore.hasAnyConfiguredTab())
        assertTrue(accountStore.accountsFlow.value.isEmpty())
        assertTrue(harness.documentDao.getAll().isEmpty())
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
    }


    @Test
    fun toggleActiveDocumentFavorite_updatesStateImmediatelyWithoutConfirmAndPersistsTags() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "fav_article.html").apply {
            writeText("<html><body><p>Favorite test article.</p></body></html>")
        }
        val epubFile = File(tempDir, "fav_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Fav Book",
            chapters = listOf("Ch1" to "<html><body><p>Book chapter.</p></body></html>"),
            includeNav = false,
        )
        val favArticle = ReaderDocumentEntity(
            id = "art_fav",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Favorite Article",
            localContentPath = articleHtml.absolutePath,
            isDownloaded = true,
            isFavorite = true,
            tagsJson = """["favorite","reading"]""",
        )
        val plainBook = ReaderDocumentEntity(
            id = "book_plain",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Fav Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            isFavorite = false,
            tagsJson = """["philosophy"]""",
        )
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(favArticle, plainBook),
        )
        advanceUntilIdle()

        // 1. Opening a favorite doc exposes activeDoc.isFavorite == true immediately
        harness.viewModel.openDocument(favArticle)
        assertTrue(harness.viewModel.uiState.value.activeDoc?.isFavorite == true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc?.isFavorite == true)

        // 2. Toggling favorite sets isFavorite = false immediately without confirmAction or changing showOverlay
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        advanceUntilIdle()

        assertFalse(harness.documentDao.getById("art_fav")!!.isFavorite)
        assertEquals(Triple("art_fav", false, """["favorite","reading"]"""), laterBackend.favoriteCalls[0])

        // 3. Toggling again re-adds favorite
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        advanceUntilIdle()

        assertTrue(harness.documentDao.getById("art_fav")!!.isFavorite)
        assertEquals(true, laterBackend.favoriteCalls[1].second)

        // 4. Works identically for books
        harness.viewModel.openDocument(plainBook)
        assertFalse(harness.viewModel.uiState.value.activeDoc?.isFavorite == true)
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        advanceUntilIdle()

        assertTrue(harness.documentDao.getById("book_plain")!!.isFavorite)
        assertEquals(Triple("book_plain", true, """["philosophy"]"""), booksBackend.favoriteCalls.single())
    }


    @Test
    fun toggleActiveDocumentFavorite_serializesRapidTogglesAndClearsOverrideAfterRemoteTagMerge() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "rapid_fav.html").apply {
            writeText("<html><body><p>Rapid favorite test.</p></body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "art_rapid",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Rapid Article",
            localContentPath = articleHtml.absolutePath,
            isDownloaded = true,
            isFavorite = false,
            tagsJson = """["reading"]""",
        )
        val firstFetchGate = CompletableDeferred<Unit>()
        var fetchCalls = 0
        val laterBackend = object : FakeLaterBackend(
            docById = mutableMapOf(
                "art_rapid" to testNormalizedDocument(
                    remoteId = "art_rapid",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Rapid Article",
                    opaqueTagsJson = """["reading","deep-work"]""",
                ),
            ),
        ) {
            override suspend fun setFavorite(
                account: AccountRecord,
                remoteId: String,
                isFavorite: Boolean,
                knownOpaqueTagsJson: String,
            ): String {
                if (remoteId == "art_rapid") {
                    fetchCalls++
                    if (fetchCalls == 1) {
                        firstFetchGate.await()
                    }
                }
                super.setFavorite(account, remoteId, isFavorite, knownOpaqueTagsJson)
                return if (isFavorite) """["reading","deep-work","favorite"]""" else """["reading","deep-work"]"""
            }
        }
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(doc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)

        // 1. Rapid double-toggle while first network flush is suspended: false -> true -> false
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        testDispatcher.scheduler.runCurrent()

        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        testDispatcher.scheduler.runCurrent()

        firstFetchGate.complete(Unit)
        advanceUntilIdle()

        // Final state must be false (matching tap 2) and include remote-merged "deep-work" tag
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertFalse(harness.documentDao.getById("art_rapid")!!.isFavorite)
        assertEquals("""["reading","deep-work"]""", harness.viewModel.uiState.value.activeDoc!!.tagsJson)

        // 2. Toggle ON -> remote merges "deep-work" + "favorite" -> override must clear so later remote updates take effect
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals("""["reading","deep-work","favorite"]""", harness.viewModel.uiState.value.activeDoc!!.tagsJson)

        // Simulate subsequent remote sync removing "favorite" -> activeDoc must update to false (not stuck on override!)
        harness.documentDao.updateFavoriteState(
            id = "art_rapid",
            isFavorite = false,
            tagsJson = """["reading","deep-work"]""",
        )
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)

        // 3. Toggle ON -> close and reopen same doc immediately -> openDocument preserves optimistic favorite state
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        harness.viewModel.readerActions.closeReaderToHome()
        harness.viewModel.openDocument(doc) // passing stale doc(isFavorite = false)
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
    }


    @Test
    fun saveToLaterUnconfiguredToastAndFetchFullArticleFlow() = runTest(testDispatcher) {
        val healthyFeed = InMemoryAccountStore.readwiseLegacyRecord("tok_feed", AccountId("rw_feed"))
        val accountStore = InMemoryAccountStore.singleAccount(healthyFeed, TabSlot.FEED)
        val feedBackend = FakeFeedBackend(
            capabilities = TEST_READWISE_FEED_CAPS.copy(supportsManualFullTextFetch = true),
            fullArticleById = mutableMapOf(
                "art_feed_full" to ExtractedArticleContent(
                    htmlContent = "<p>Fetched complete article content for offline reading.</p>",
                    freshExtractedContentUrl = "https://example.com/full",
                ),
            ),
        )
        val feedHtml = File(tempDir, "short_feed.html").apply { writeText("<p>Summary snippet.</p>") }
        val feedDoc = ReaderDocumentEntity(
            id = "art_feed_full",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            tabSlot = TabSlot.FEED.name,
            accountId = healthyFeed.id.value,
            remoteId = "art_feed_full",
            title = "Snippet Feed Article",
            sourceName = "Blog",
            sourceUrl = "https://example.com/post",
            isDownloaded = true,
            localContentPath = feedHtml.absolutePath,
            isFullTextFetched = false,
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            initialDocs = listOf(feedDoc),
        )
        advanceUntilIdle()

        // 1. Save to Later with unconfigured Later tab emits dedicated toast
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/reference")
        harness.viewModel.readerActions.saveLinkUrlToLater("https://example.com/reference")
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(ReaderViewModel.UNCONFIGURED_LATER_TOAST, harness.viewModel.uiState.value.readerToastMessage)
        harness.viewModel.dismissReaderToast()
        assertNull(harness.viewModel.uiState.value.readerToastMessage)

        // 2. Fetch Full Article button visibility & full-article reload
        val supportedCaps = harness.viewModel.uiState.value.capabilitiesFor(TabSlot.FEED)
        assertTrue(shouldShowFetchFullArticle(harness.viewModel.uiState.value.activeDoc, supportedCaps))
        assertFalse(
            shouldShowFetchFullArticle(
                feedDoc.copy(kind = DocumentKinds.BOOK),
                supportedCaps,
            ),
        )
        assertFalse(
            shouldShowFetchFullArticle(
                feedDoc,
                supportedCaps.copy(supportsManualFullTextFetch = false),
            ),
        )

        harness.viewModel.readerActions.paginateReaderViewport(420, 640, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)

        harness.viewModel.readerActions.fetchFullArticleForActiveDoc()
        advanceTimeBy(100L)
        runCurrent()
        val afterFetch = harness.viewModel.uiState.value
        assertFalse(afterFetch.isFetchingFullArticle)
        assertTrue(afterFetch.activeDoc?.isFullTextFetched == true)
        assertTrue(
            "Button must stay available after full text is fetched so users can re-fetch",
            shouldShowFetchFullArticle(afterFetch.activeDoc, supportedCaps),
        )
        assertEquals("Full article loaded", afterFetch.readerToastMessage)
        assertEquals(0, afterFetch.currentReaderPage)
        assertEquals(0f, afterFetch.anchoredProgress, 0.0001f)
        assertEquals(listOf("art_feed_full" to null), feedBackend.fetchFullArticleCalls)
        val bodyText = afterFetch.parsedDocument?.blocks?.joinToString("\n") {
            (it as? com.epod.reader.engine.model.DocBlock.Paragraph)?.text?.plainText.orEmpty()
        }.orEmpty()
        assertTrue("Expected full text in parsedDocument, got: $bodyText", "Fetched complete article content" in bodyText)
        assertTrue(
            "PageLayoutEngine cache must be evicted & re-paginated for fetched content",
            afterFetch.paginatedDocument !== initialPaginated,
        )
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.readerToastMessage)

        // 3. Re-fetching an already-full-text article replaces local content and repaginates
        feedBackend.fullArticleById["art_feed_full"] = ExtractedArticleContent(
            htmlContent = "<article><p>Re-fetched rewritten article body.</p></article>",
            wordCount = 5,
        )
        harness.viewModel.readerActions.fetchFullArticleForActiveDoc()
        advanceTimeBy(100L)
        runCurrent()
        val afterRefetch = harness.viewModel.uiState.value
        assertFalse(afterRefetch.isFetchingFullArticle)
        assertTrue(afterRefetch.activeDoc?.isFullTextFetched == true)
        assertTrue(shouldShowFetchFullArticle(afterRefetch.activeDoc, supportedCaps))
        assertEquals("Full article loaded", afterRefetch.readerToastMessage)
        assertEquals(
            listOf("art_feed_full" to null, "art_feed_full" to null),
            feedBackend.fetchFullArticleCalls,
        )
        val refetchedBodyText = afterRefetch.parsedDocument?.blocks?.joinToString("\n") {
            (it as? com.epod.reader.engine.model.DocBlock.Paragraph)?.text?.plainText.orEmpty()
        }.orEmpty()
        assertTrue(
            "Expected re-fetched content in parsedDocument, got: $refetchedBodyText",
            "Re-fetched rewritten article body" in refetchedBodyText,
        )
        assertTrue(
            "PageLayoutEngine cache must be evicted & re-paginated on re-fetch",
            afterRefetch.paginatedDocument !== afterFetch.paginatedDocument,
        )
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.readerToastMessage)
    }


    @Test
    fun toggleLaterArticleArchive_togglesArchiveAndRestoresWithPinPreservationAndSerialization() = runTest(testDispatcher) {
        val later1 = ReaderDocumentEntity(
            id = "lat_1",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Pinned Later Article",
            addedAtMs = 5_000L,
            localContentPath = File(tempDir, "lat_1.html").apply { writeText("<p>Later 1</p>") }.absolutePath,
            isDownloaded = true,
        )
        val laterOthers = (2..5).map { idx ->
            ReaderDocumentEntity(
                id = "lat_$idx",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later Article $idx",
                addedAtMs = (5 - idx) * 1_000L,
            )
        }
        val archOther = ReaderDocumentEntity(
            id = "arch_existing",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Old Archived",
            addedAtMs = 100L,
            sortTimestampMs = 100L,
        )
        val laterBackend = FakeLaterBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(later1) + laterOthers + listOf(archOther),
        )
        harness.preferences.setLastReadLaterArticleId("lat_1")
        advanceUntilIdle()

        // Move to page 1 (5th item = lat_5); archiving lat_5 clamps laterPage 1 -> 0 and preserves Continue pin lat_1
        harness.viewModel.setLaterPage(1)
        runCurrent()
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        assertEquals("lat_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)

        harness.viewModel.toggleLaterArticleArchive(laterOthers.last())
        runCurrent()
        assertEquals("Archived", harness.viewModel.uiState.value.homeToastMessage)
        assertEquals(0, harness.viewModel.uiState.value.laterPage)
        assertFalse("lat_5" in harness.viewModel.uiState.value.laterArticles.map { it.id })
        assertTrue("lat_5" in harness.viewModel.uiState.value.archiveArticles.map { it.id })
        assertEquals("lat_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        advanceUntilIdle()
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("lat_5")!!.location)
        assertTrue("lat_5" in laterBackend.archivedCalls)

        // Archive -> Later restores to Later WITHOUT hijacking Continue Reading pin
        harness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        harness.viewModel.toggleLaterArticleArchive(harness.viewModel.uiState.value.archiveArticles.first { it.id == "lat_5" })
        runCurrent()
        assertEquals("Moved to Saved", harness.viewModel.uiState.value.homeToastMessage)
        assertEquals("lat_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals("lat_1", harness.viewModel.uiState.value.laterArticles.first().id)
        assertTrue("lat_5" in harness.viewModel.uiState.value.laterArticles.map { it.id })
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("lat_5")!!.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "lat_5" })

        // Archiving the pinned Continue Reading article itself clears lastReadLaterArticleId and prunes local file
        harness.viewModel.toggleLaterArticleArchive(later1)
        advanceUntilIdle()
        assertNull(harness.preferences.lastReadLaterArticleIdFlow.value)
        assertNull(harness.viewModel.uiState.value.continueReadingLaterArticle)
        assertFalse(harness.documentDao.getById("lat_1")!!.isDownloaded)

        // Rapid Archive -> Move to Later serialization on same docId preserves final state
        val rapidTarget = harness.viewModel.uiState.value.laterArticles.first { it.id == "lat_2" }
        harness.viewModel.toggleLaterArticleArchive(rapidTarget)
        harness.viewModel.toggleLaterArticleArchive(harness.viewModel.uiState.value.archiveArticles.first { it.id == "lat_2" })
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("lat_2")!!.location)

        // Capability guard: supportsArchive = false is a strict no-op
        val noArchiveLater = FakeLaterBackend(
            capabilities = TEST_READWISE_LATER_CAPS.copy(supportsArchive = false),
        )
        val noArchHarness = createHarness(
            laterBackend = noArchiveLater,
            initialDocs = listOf(later1.copy(localContentPath = null, isDownloaded = false)),
        )
        advanceUntilIdle()
        noArchHarness.viewModel.toggleLaterArticleArchive(later1)
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, noArchHarness.documentDao.getById("lat_1")!!.location)
        assertTrue(noArchiveLater.archivedCalls.isEmpty())
    }


    @Test
    fun toggleLaterArticleFavorite_updatesLaterAndArchiveOptimisticallySupportsMultiDocAndDisconnectIsolation() = runTest(testDispatcher) {
        val laterA = ReaderDocumentEntity(
            id = "fav_a",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Favorite A",
            addedAtMs = 3_000L,
            isFavorite = false,
            tagsJson = """["reading"]""",
        )
        val laterB = ReaderDocumentEntity(
            id = "fav_b",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Favorite B",
            addedAtMs = 2_000L,
            isFavorite = false,
        )
        val archC = ReaderDocumentEntity(
            id = "fav_arch_c",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archive Favorite C",
            addedAtMs = 1_000L,
            sortTimestampMs = 1_000L,
            isFavorite = true,
        )
        val bookD = ReaderDocumentEntity(
            id = "book_d",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book D",
            isFavorite = false,
        )
        val bookFavoriteGate = CompletableDeferred<Unit>()
        val laterGate = CompletableDeferred<Unit>()
        var gateLaterFav = false
        val laterBackend = object : FakeLaterBackend() {
            override suspend fun setFavorite(
                account: AccountRecord,
                remoteId: String,
                isFavorite: Boolean,
                knownOpaqueTagsJson: String,
            ): String? {
                if (gateLaterFav) {
                    laterGate.await()
                }
                return super.setFavorite(account, remoteId, isFavorite, knownOpaqueTagsJson)
            }
        }
        val booksBackend = object : FakeBooksBackend() {
            override suspend fun setFavorite(
                account: AccountRecord,
                remoteDocId: String,
                isFavorite: Boolean,
                knownOpaqueTagsJson: String,
            ): String? {
                bookFavoriteGate.await()
                return super.setFavorite(account, remoteDocId, isFavorite, knownOpaqueTagsJson)
            }
        }
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(laterA, laterB, archC, bookD),
        )
        harness.preferences.setLastReadLaterArticleId("fav_a")
        advanceUntilIdle()

        // 1. Pinned Continue Reading article favorite toggle & Archive unfavorite
        harness.viewModel.toggleLaterArticleFavorite(laterA)
        runCurrent()
        assertEquals("Favorited", harness.viewModel.uiState.value.homeToastMessage)
        assertTrue(harness.viewModel.uiState.value.continueReadingLaterArticle!!.isFavorite)
        assertTrue(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_a" }.isFavorite)

        harness.viewModel.toggleLaterArticleFavorite(archC)
        runCurrent()
        assertEquals("Removed from favorites", harness.viewModel.uiState.value.homeToastMessage)
        assertFalse(harness.viewModel.uiState.value.archiveArticles.first { it.id == "fav_arch_c" }.isFavorite)

        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("fav_a")!!.isFavorite)
        assertFalse(harness.documentDao.getById("fav_arch_c")!!.isFavorite)

        // 2. Concurrent multi-doc toggles (fav_a & fav_b) both preserve optimistic overrides without clobbering, and opening fav_a preserves optimistic favorite
        gateLaterFav = true
        harness.viewModel.toggleLaterArticleFavorite(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_a" }) // true -> false
        harness.viewModel.toggleLaterArticleFavorite(laterB) // false -> true
        runCurrent()
        assertFalse(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_a" }.isFavorite)
        assertTrue(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_b" }.isFavorite)

        // Passing stale fav_a snapshot (with old isFavorite = true) preserves optimistic false in Reader activeDoc
        harness.viewModel.openDocument(laterA.copy(isFavorite = true))
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        harness.viewModel.readerActions.closeReaderToHome()

        laterGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(harness.documentDao.getById("fav_a")!!.isFavorite)
        assertTrue(harness.documentDao.getById("fav_b")!!.isFavorite)

        // 3. Disconnecting TabSlot.LATER cancels only Later overrides while keeping queued Books favorite intact
        gateLaterFav = false
        harness.viewModel.openDocument(bookD)
        runCurrent()
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        harness.viewModel.readerActions.closeReaderToHome()
        harness.viewModel.toggleLaterArticleFavorite(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_b" })
        runCurrent()

        harness.viewModel.accountActions.disconnectTab(TabSlot.LATER)
        bookFavoriteGate.complete(Unit)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.laterArticles.isEmpty())
        assertTrue("Books favorite queued before LATER disconnect must still persist", harness.documentDao.getById("book_d")!!.isFavorite)

        // 4. Capability guard: supportsFavorites = false is a strict no-op
        val noFavLater = FakeLaterBackend(
            capabilities = TEST_READWISE_LATER_CAPS.copy(supportsFavorites = false),
        )
        val noFavHarness = createHarness(
            laterBackend = noFavLater,
            initialDocs = listOf(laterB),
        )
        advanceUntilIdle()
        noFavHarness.viewModel.toggleLaterArticleFavorite(laterB)
        advanceUntilIdle()
        assertFalse(noFavHarness.documentDao.getById("fav_b")!!.isFavorite)
        assertTrue(noFavLater.favoriteCalls.isEmpty())
    }

}
