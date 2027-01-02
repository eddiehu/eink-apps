package com.epod.reader.ui

import android.content.ContextWrapper
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.OpenTypeTableSniffer
import com.epod.eink.system.MuditaDisplayMode
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.resolveReaderMuditaDisplayMode
import com.epod.reader.resolveReaderStatusBarVisible
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.ReaderTestFixtures
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderReturnAnchor
import com.epod.reader.ui.state.ReaderShareSheetState
import com.epod.reader.ui.state.ReaderUiState

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFormattingAndFontsTest : ReaderViewModelTestBase() {

    @Test
    fun lineSpacingFormatting_stepsTenthsBetween0_7And2_0ClampsNormalizesLegacyAndUpdatesFlow() = runTest(testDispatcher) {
        assertEquals(0.7f, ReaderFormatting.MIN_LINE_HEIGHT, 0.0001f)
        assertEquals(2.0f, ReaderFormatting.MAX_LINE_HEIGHT, 0.0001f)
        assertEquals(0.1f, ReaderFormatting.LINE_HEIGHT_STEP, 0.0001f)
        assertEquals(1.2f, ReaderFormatting.DEFAULT_LINE_HEIGHT, 0.0001f)

        // Clamping, non-finite fallback, and legacy step normalization
        assertEquals(0.7f, ReaderFormatting.normalizeLineHeight(0.5f), 0.0001f)
        assertEquals(0.7f, ReaderFormatting.normalizeLineHeight(0.7f), 0.0001f)
        assertEquals(0.8f, ReaderFormatting.normalizeLineHeight(0.8f), 0.0001f)
        assertEquals(0.9f, ReaderFormatting.normalizeLineHeight(0.9f), 0.0001f)
        assertEquals(2.0f, ReaderFormatting.normalizeLineHeight(2.5f), 0.0001f)
        assertEquals(1.2f, ReaderFormatting.normalizeLineHeight(Float.NaN), 0.0001f)
        assertEquals(1.2f, ReaderFormatting.normalizeLineHeight(Float.POSITIVE_INFINITY), 0.0001f)
        assertEquals(1.4f, ReaderFormatting.normalizeLineHeight(1.35f), 0.0001f)
        assertEquals(1.7f, ReaderFormatting.normalizeLineHeight(1.65f), 0.0001f)
        assertEquals(1.0f, ReaderFormatting.normalizeLineHeight(1.04f), 0.0001f)

        assertEquals("0.7x", ReaderFormatting.formatLineHeight(0.7f))
        assertEquals("0.8x", ReaderFormatting.formatLineHeight(0.8f))
        assertEquals("0.9x", ReaderFormatting.formatLineHeight(0.9f))
        assertEquals("1.0x", ReaderFormatting.formatLineHeight(1.0f))
        assertEquals("1.2x", ReaderFormatting.formatLineHeight(1.2f))
        assertEquals("1.4x", ReaderFormatting.formatLineHeight(1.35f))
        assertEquals("2.0x", ReaderFormatting.formatLineHeight(2.0f))

        // Full 0.1x stepping sequence 0.7 -> 2.0 and back 2.0 -> 0.7
        val expectedUp = listOf(0.7f, 0.8f, 0.9f, 1.0f, 1.1f, 1.2f, 1.3f, 1.4f, 1.5f, 1.6f, 1.7f, 1.8f, 1.9f, 2.0f)
        var current = 0.7f
        val steppedUp = mutableListOf(current)
        repeat(13) {
            current = ReaderFormatting.stepLineHeight(current, 1)
            steppedUp.add(current)
        }
        assertEquals(expectedUp.size, steppedUp.size)
        for (i in expectedUp.indices) {
            assertEquals(expectedUp[i], steppedUp[i], 0.0001f)
            assertEquals(String.format(java.util.Locale.US, "%.1fx", expectedUp[i]), ReaderFormatting.formatLineHeight(steppedUp[i]))
        }
        assertEquals(2.0f, ReaderFormatting.stepLineHeight(2.0f, 1), 0.0001f)

        val steppedDown = mutableListOf(current)
        repeat(13) {
            current = ReaderFormatting.stepLineHeight(current, -1)
            steppedDown.add(current)
        }
        val expectedDown = expectedUp.reversed()
        for (i in expectedDown.indices) {
            assertEquals(expectedDown[i], steppedDown[i], 0.0001f)
        }
        assertEquals(0.9f, ReaderFormatting.stepLineHeight(1.0f, -1), 0.0001f)
        assertEquals(0.8f, ReaderFormatting.stepLineHeight(0.9f, -1), 0.0001f)
        assertEquals(0.7f, ReaderFormatting.stepLineHeight(0.8f, -1), 0.0001f)
        assertEquals(0.7f, ReaderFormatting.stepLineHeight(0.7f, -1), 0.0001f)

        // Legacy preference value (1.35f) normalizes on init and through ViewModel/preferences flow
        val prefs = InMemoryAppPreferences(lineHeightMultiplier = 1.35f)
        assertEquals(
            1.4f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        val harness = createHarness(preferences = prefs)
        advanceUntilIdle()
        assertEquals(1.4f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)

        harness.viewModel.appearanceActions.setLineHeightMultiplier(0.7f)
        advanceUntilIdle()
        assertEquals(
            0.7f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )
        assertEquals(0.7f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)

        harness.viewModel.appearanceActions.setLineHeightMultiplier(0.8f)
        advanceUntilIdle()
        assertEquals(
            0.8f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )
        assertEquals(0.8f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)

        harness.viewModel.appearanceActions.setLineHeightMultiplier(1.65f)
        advanceUntilIdle()
        assertEquals(
            1.7f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        harness.viewModel.appearanceActions.setLineHeightMultiplier(2.5f)
        advanceUntilIdle()
        assertEquals(
            2.0f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        harness.viewModel.appearanceActions.setLineHeightMultiplier(0.5f)
        advanceUntilIdle()
        assertEquals(
            0.7f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )
        assertEquals(0.7f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)
    }


    @Test
    fun nonEInkModeAndScreenInteractive_updatesUiStateAndPersistsPreference() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertFalse(harness.viewModel.uiState.value.nonEInkMode)
        assertFalse(harness.preferences.nonEInkModeFlow.value)
        assertTrue(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.appearanceActions.setNonEInkMode(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.nonEInkMode)
        assertTrue(harness.preferences.nonEInkModeFlow.value)

        harness.viewModel.onScreenInteractiveChanged(false)
        assertFalse(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.onScreenInteractiveChanged(true)
        assertTrue(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.appearanceActions.setNonEInkMode(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.nonEInkMode)
        assertFalse(harness.preferences.nonEInkModeFlow.value)
    }


    @Test
    fun footerMetricMode_persistsIndependentlyPerItemTypeAndRestoresAcrossViewModelRecreation() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "footer_mode_article.html").apply {
            writeText("<html><body><p>Short article body for footer mode test.</p></body></html>")
        }
        val epubFile = File(tempDir, "footer_mode_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Footer Mode Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Book body.</p></body></html>"),
            includeNav = false,
        )

        val feedDoc = ReaderDocumentEntity(
            id = "feed_footer_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Item",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_footer_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Item",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val archiveDoc = ReaderDocumentEntity(
            id = "arch_footer_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archive Item",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_footer_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Item",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        val sharedPrefs = InMemoryAppPreferences()
        val harness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, archiveDoc, bookDoc),
            preferences = sharedPrefs,
        )
        advanceUntilIdle()

        // Feed cycles independently to TIME_LEFT_IN_BOOK
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Later starts at default PAGES_LEFT_IN_BOOK; Archive shares Later's mode
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Cycle Archive back to PAGES_LEFT_IN_BOOK so Feed, Later, and Books each hold distinct modes
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Books keeps its own 4-state mode (TIME_LEFT_IN_CHAPTER)
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode() // TIME_LEFT_IN_BOOK
        harness.viewModel.appearanceActions.cycleFooterMetricMode() // PAGES_LEFT_IN_CHAPTER
        harness.viewModel.appearanceActions.cycleFooterMetricMode() // TIME_LEFT_IN_CHAPTER
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)

        // Saving an open Feed doc to Later switches active footer mode to Later's persisted mode
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.readerActions.saveActiveFeedArticleToLater()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Recreating ReaderViewModel with the same preferences restores all 3 item-type modes
        val recreatedHarness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, archiveDoc, bookDoc),
            preferences = sharedPrefs,
        )
        advanceUntilIdle()

        recreatedHarness.viewModel.openDocument(feedDoc)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, recreatedHarness.viewModel.uiState.value.footerMetricMode)

        recreatedHarness.viewModel.openDocument(laterDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, recreatedHarness.viewModel.uiState.value.footerMetricMode)

        recreatedHarness.viewModel.openDocument(archiveDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, recreatedHarness.viewModel.uiState.value.footerMetricMode)

        recreatedHarness.viewModel.openDocument(bookDoc)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, recreatedHarness.viewModel.uiState.value.footerMetricMode)
    }


    @Test
    fun footerMetricMode_normalizesChapterModesForNonBooksAndCyclesFourModesForBooks() = runTest(testDispatcher) {
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER.normalized(isBook = false))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.normalized(isBook = false))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER.normalized(isBook = true))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.normalized(isBook = true))

        val prefs = InMemoryAppPreferences()
        prefs.setFooterMetricMode(HomeTabKey.FEED, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER)
        prefs.setFooterMetricMode(HomeTabKey.LATER, ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, prefs.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, prefs.footerMetricMode(HomeTabKey.LATER))

        val articleHtml = File(tempDir, "norm_article.html").apply {
            writeText("<html><body><p>Body.</p></body></html>")
        }
        val epubFile = File(tempDir, "norm_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Norm Book",
            chapters = listOf("Ch1" to "<html><body><p>Chapter 1.</p></body></html>"),
            includeNav = false,
        )

        val feedDoc = ReaderDocumentEntity(
            id = "feed_norm",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_norm",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_norm",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        val harness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, bookDoc),
            preferences = prefs,
        )
        advanceUntilIdle()

        // Feed alternates strictly between the 2 non-book modes
        harness.viewModel.openDocument(feedDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Later starts normalized to TIME_LEFT_IN_BOOK and cycles back to PAGES_LEFT_IN_BOOK
        harness.viewModel.openDocument(laterDoc)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Books cycles through all 4 modes
        harness.viewModel.openDocument(bookDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
    }


    @Test
    fun footerMetricMode_skipsPageModesWhenPaginationIsOffInNonEInkMode() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "unpaginated_article.html").apply {
            writeText("<html><body><p>Body.</p></body></html>")
        }
        val epubFile = File(tempDir, "unpaginated_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Unpaginated Book",
            chapters = listOf("Ch1" to "<html><body><p>Chapter 1.</p></body></html>"),
            includeNav = false,
        )

        val laterDoc = ReaderDocumentEntity(
            id = "later_unpaginated",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_unpaginated",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val harness = createHarness(
            initialDocs = listOf(laterDoc, bookDoc),
            preferences = prefs,
        )
        advanceUntilIdle()

        // Book starts with pagination off while preserving stored PAGES_LEFT_IN_BOOK across pagination toggles
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        harness.viewModel.appearanceActions.setReaderPaginationEnabled(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        harness.viewModel.appearanceActions.setReaderPaginationEnabled(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // First tap on unpaginated book footer advances straight to TIME_LEFT_IN_CHAPTER, then cycles book/chapter time
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)

        // Turning pagination back on resumes the full 4-way book cycle
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(true)
        advanceUntilIdle()
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)

        // Later article with pagination off toggles between % only (PAGES_LEFT_IN_BOOK) and time left + %
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.appearanceActions.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
    }


    @Test
    fun toggleCompactBookFooterShowClock_togglesStateAndPersistsAcrossViewModelRecreation() = runTest(testDispatcher) {
        val prefs = InMemoryAppPreferences()
        val harness = createHarness(preferences = prefs)
        advanceUntilIdle()

        assertFalse(harness.viewModel.uiState.value.compactBookFooterShowClock)
        assertFalse(prefs.compactBookFooterShowClockFlow.value)

        harness.viewModel.appearanceActions.toggleCompactBookFooterShowClock()
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.compactBookFooterShowClock)
        assertTrue(prefs.compactBookFooterShowClockFlow.value)

        val recreatedHarness = createHarness(preferences = prefs)
        advanceUntilIdle()
        assertTrue(recreatedHarness.viewModel.uiState.value.compactBookFooterShowClock)

        recreatedHarness.viewModel.appearanceActions.toggleCompactBookFooterShowClock()
        advanceUntilIdle()
        assertFalse(recreatedHarness.viewModel.uiState.value.compactBookFooterShowClock)
        assertFalse(prefs.compactBookFooterShowClockFlow.value)
    }


    @Test
    fun readingFontScope_resolvesPerHomeTabKeyIndependentlyOfUiFont() = runTest(testDispatcher) {
        val feedUnseen = ReaderDocumentEntity(
            id = "feed_unseen",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Unseen",
            isSeen = false,
            isDownloaded = true,
            localContentPath = File(tempDir, "fu.html").apply { writeText("<p>Feed unseen</p>") }.absolutePath,
        )
        val feedSeen = ReaderDocumentEntity(
            id = "feed_seen",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Seen",
            isSeen = true,
            isDownloaded = true,
            localContentPath = File(tempDir, "fs.html").apply { writeText("<p>Feed seen</p>") }.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later",
            isDownloaded = true,
            localContentPath = File(tempDir, "later.html").apply { writeText("<p>Later</p>") }.absolutePath,
        )
        val archiveDoc = ReaderDocumentEntity(
            id = "archive_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archive",
            isDownloaded = true,
            localContentPath = File(tempDir, "archive.html").apply { writeText("<p>Archive</p>") }.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_doc",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
            isDownloaded = true,
            localContentPath = File(tempDir, "book.epub").apply { writeBytes(buildMinimalEpubBytes()) }.absolutePath,
        )

        val prefs = InMemoryAppPreferences()
        prefs.setUiFontSelection(EInkFontSelection("jost", EInkFontWeight.MEDIUM))
        prefs.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection("bitter", EInkFontWeight.MEDIUM))
        prefs.setReadingFontSelection(HomeTabKey.LATER, EInkFontSelection("jost", EInkFontWeight.REGULAR))
        prefs.setReadingFontSelection(HomeTabKey.BOOKS, EInkFontSelection("literata", EInkFontWeight.MEDIUM))

        val harness = createHarness(
            initialDocs = listOf(feedUnseen, feedSeen, laterDoc, archiveDoc, bookDoc),
            preferences = prefs,
        )
        advanceUntilIdle()

        assertEquals(EInkFontSelection("jost", EInkFontWeight.MEDIUM), harness.viewModel.uiState.value.uiFontSelection)

        harness.viewModel.openDocument(feedUnseen)
        advanceUntilIdle()
        assertEquals(HomeTabKey.FEED, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("bitter", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, harness.viewModel.uiState.value.formatting.fontWeight)

        harness.viewModel.openDocument(feedSeen)
        advanceUntilIdle()
        assertEquals(HomeTabKey.FEED, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("bitter", harness.viewModel.uiState.value.formatting.fontId)

        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.LATER, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("jost", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.REGULAR, harness.viewModel.uiState.value.formatting.fontWeight)

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.LATER, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("jost", harness.viewModel.uiState.value.formatting.fontId)

        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.BOOKS, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("literata", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, harness.viewModel.uiState.value.formatting.fontWeight)

        // Changing UI font leaves active book reading formatting intact
        val originalBookFontSizeSp = harness.viewModel.uiState.value.formatting.fontSizeSp
        harness.viewModel.appearanceActions.setUiFontSelection(EInkFontSelection("hack", EInkFontWeight.REGULAR))
        harness.viewModel.appearanceActions.setUiFontScalePercent(125)
        advanceUntilIdle()
        assertEquals(EInkFontSelection("hack", EInkFontWeight.REGULAR), harness.viewModel.uiState.value.uiFontSelection)
        assertEquals(125, harness.viewModel.uiState.value.uiFontScalePercent)
        assertEquals("literata", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, harness.viewModel.uiState.value.formatting.fontWeight)
        assertEquals(originalBookFontSizeSp, harness.viewModel.uiState.value.formatting.fontSizeSp)

        harness.viewModel.appearanceActions.setUiFontScalePercent(40)
        advanceUntilIdle()
        assertEquals(EInkUiFontScale.MIN_PERCENT, harness.viewModel.uiState.value.uiFontScalePercent)
    }


    @Test
    fun customFontStore_clearFallsBackAndRepaginates() = runTest(testDispatcher) {
        val customCacheDir = File(tempDir, "custom_fonts_cache").apply { mkdirs() }
        val fontFile = File(customCacheDir, "CustomSerif.ttf").apply {
            writeBytes(buildMinimalSfntBytes("Reader Custom Serif"))
        }
        val sniffed = OpenTypeTableSniffer.sniff(fontFile)!!
        File(customCacheDir, "manifest.tsv").writeText(
            "${sniffed.file.name}\t${sniffed.familyName}\t${sniffed.subfamilyName}\t${sniffed.category.storageKey}\t${sniffed.usWeightClass}\t${sniffed.isItalic}\t${sniffed.isVariableWght}\t\t\n",
        )
        val customPrefs = EphemeralMemorySharedPreferences().apply {
            edit().putString(CustomFontStore.KEY_FOLDER_NAME, "ReaderFonts").putLong(CustomFontStore.KEY_GENERATION, 1L).apply()
        }
        val customFontStore = CustomFontStore(ContextWrapper(null), testDispatcher, customCacheDir, customPrefs)
        val feedDoc = ReaderDocumentEntity(
            id = "feed_custom_font", kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED,
            title = "Custom Font Doc", isDownloaded = true,
            localContentPath = File(tempDir, "custom_font_doc.html").apply { writeText("<p>Paragraph one.</p>") }.absolutePath,
        )
        val harness = createHarness(initialDocs = listOf(feedDoc), customFontStore = customFontStore)
        customFontStore.warmFromCache()
        advanceUntilIdle()
        val userFontId = harness.viewModel.uiState.value.userFonts.single().id
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.appearanceActions.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection(userFontId, EInkFontWeight.REGULAR))
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 56)
        advanceUntilIdle()
        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        harness.viewModel.appearanceActions.clearCustomFontFolder()
        advanceUntilIdle()
        val afterClear = harness.viewModel.uiState.value
        assertTrue(afterClear.userFonts.isEmpty())
        assertEquals(EInkFontCatalog.DEFAULT_READING_FONT_ID, afterClear.formatting.fontId)
        assertFalse(afterClear.paginatedDocument === initialPaginated)
    }


    @Test
    fun setReadingFontSelection_updatesFormattingClamps400OnlyWeightRoutesTabsAndRepaginates() = runTest(testDispatcher) {
        val feedDoc = ReaderDocumentEntity(
            id = "feed_font_setter",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Font Setter",
            isDownloaded = true,
            localContentPath = File(tempDir, "feed_font_setter.html").apply {
                writeText("<p>Testing direct ViewModel reading font setter.</p>")
            }.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(feedDoc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 56)
        advanceUntilIdle()

        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)

        // 1-arg active-tab overload with Medium-supporting font ("bitter")
        val bitterMed = EInkFontSelection("bitter", EInkFontWeight.MEDIUM)
        harness.viewModel.appearanceActions.setReadingFontSelection(bitterMed)
        advanceUntilIdle()

        val afterBitter = harness.viewModel.uiState.value
        assertEquals(bitterMed, afterBitter.activeReadingFontSelection)
        assertEquals("bitter", afterBitter.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, afterBitter.formatting.fontWeight)
        assertEquals(bitterMed, harness.preferences.readingFontSelectionsFlow.value[HomeTabKey.FEED])
        assertNotNull(afterBitter.paginatedDocument)
        assertFalse(afterBitter.paginatedDocument === initialPaginated)

        // 400-only font ("pt_serif") with MEDIUM clamps formatting.fontWeight to REGULAR and repaginates
        val afterBitterPaginated = afterBitter.paginatedDocument
        val ptMed = EInkFontSelection("pt_serif", EInkFontWeight.MEDIUM)
        harness.viewModel.appearanceActions.setReadingFontSelection(ptMed)
        advanceUntilIdle()

        val afterPt = harness.viewModel.uiState.value
        assertEquals(ptMed, afterPt.activeReadingFontSelection)
        assertEquals("pt_serif", afterPt.formatting.fontId)
        assertEquals(EInkFontWeight.REGULAR, afterPt.formatting.fontWeight)
        assertEquals(ptMed, harness.preferences.readingFontSelectionsFlow.value[HomeTabKey.FEED])
        assertNotNull(afterPt.paginatedDocument)
        assertFalse(afterPt.paginatedDocument === afterBitterPaginated)

        // 2-arg explicit-tab overload updates BOOKS without altering active FEED formatting
        val literataMed = EInkFontSelection("literata", EInkFontWeight.MEDIUM)
        harness.viewModel.appearanceActions.setReadingFontSelection(HomeTabKey.BOOKS, literataMed)
        advanceUntilIdle()

        assertEquals(literataMed, harness.preferences.readingFontSelectionsFlow.value[HomeTabKey.BOOKS])
        assertEquals("pt_serif", harness.viewModel.uiState.value.formatting.fontId)

        // Updating widthPercent on a width-capable font updates formatting.fontWidthPercent and repaginates
        val notoDefault = EInkFontSelection("noto_serif", EInkFontWeight.REGULAR, widthPercent = null)
        harness.viewModel.appearanceActions.setReadingFontSelection(notoDefault)
        advanceUntilIdle()
        val afterNotoDefault = harness.viewModel.uiState.value
        assertEquals("noto_serif", afterNotoDefault.formatting.fontId)
        assertEquals(100, afterNotoDefault.formatting.fontWidthPercent)
        val notoDefaultPaginated = afterNotoDefault.paginatedDocument

        val notoNarrow = EInkFontSelection("noto_serif", EInkFontWeight.REGULAR, widthPercent = 80)
        harness.viewModel.appearanceActions.setReadingFontSelection(notoNarrow)
        advanceUntilIdle()
        val afterNotoNarrow = harness.viewModel.uiState.value
        assertEquals(notoNarrow, afterNotoNarrow.activeReadingFontSelection)
        assertEquals(80, afterNotoNarrow.formatting.fontWidthPercent)
        assertFalse(afterNotoNarrow.paginatedDocument === notoDefaultPaginated)

        // Out-of-bounds width clamps to Noto Serif min (65) and switching to non-width font resolves null
        harness.viewModel.appearanceActions.setReadingFontSelection(EInkFontSelection("noto_serif", EInkFontWeight.REGULAR, widthPercent = 40))
        advanceUntilIdle()
        assertEquals(65, harness.viewModel.uiState.value.formatting.fontWidthPercent)

        harness.viewModel.appearanceActions.setReadingFontSelection(EInkFontSelection("literata", EInkFontWeight.REGULAR, widthPercent = 80))
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.formatting.fontWidthPercent)
    }


    @Test
    fun setMuditaDisplayModes_trackFeedLaterBooksIndependentlyAndResolveByRoute() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "display_mode_article.html").apply {
            writeText("<html><body><p>Article body for display mode test.</p></body></html>")
        }
        val epubFile = File(tempDir, "display_mode_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Display Mode Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Book body.</p></body></html>"),
            includeNav = false,
        )
        val feedDoc = ReaderDocumentEntity(
            id = "feed_mode_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Article",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_mode_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Article",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_mode_doc",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Doc",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )
        val harness = createHarness(initialDocs = listOf(feedDoc, laterDoc, bookDoc))
        advanceUntilIdle()

        assertEquals(MuditaDisplayMode.CLEAR, harness.viewModel.uiState.value.muditaDisplayMode)
        assertFalse(harness.viewModel.uiState.value.muditaKompaktMode)
        harness.viewModel.appearanceActions.setMuditaKompaktMode(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.muditaKompaktMode)
        assertTrue(harness.preferences.muditaKompaktModeFlow.value)
        harness.viewModel.appearanceActions.setMuditaKompaktMode(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.muditaKompaktMode)
        assertFalse(harness.preferences.muditaKompaktModeFlow.value)
        for (tab in HomeTabKey.entries) {
            assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.readerMuditaDisplayModes[tab])
        }
        assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        for (mode in MuditaDisplayMode.entries) {
            harness.viewModel.appearanceActions.setMuditaDisplayMode(mode)
            advanceUntilIdle()
            assertEquals(mode, harness.viewModel.uiState.value.muditaDisplayMode)
            assertEquals(mode, harness.preferences.muditaDisplayModeFlow.value)
            assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)
        }

        harness.viewModel.appearanceActions.setMuditaDisplayMode(MuditaDisplayMode.SPEED)
        harness.viewModel.appearanceActions.setReaderMuditaDisplayMode(HomeTabKey.FEED, MuditaDisplayMode.AUTO)
        harness.viewModel.appearanceActions.setReaderMuditaDisplayMode(HomeTabKey.LATER, MuditaDisplayMode.CONTRAST)
        harness.viewModel.appearanceActions.setReaderMuditaDisplayMode(HomeTabKey.BOOKS, MuditaDisplayMode.CLEAR)
        advanceUntilIdle()

        assertEquals(MuditaDisplayMode.SPEED, harness.viewModel.uiState.value.muditaDisplayMode)
        assertEquals(MuditaDisplayMode.AUTO, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.CLEAR, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.FEED, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals(MuditaDisplayMode.AUTO, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        harness.viewModel.appearanceActions.setActiveReaderMuditaDisplayMode(MuditaDisplayMode.QUALITY)
        advanceUntilIdle()
        assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)
        assertEquals(MuditaDisplayMode.QUALITY, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.CLEAR, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.LATER, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals(MuditaDisplayMode.CONTRAST, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        harness.viewModel.appearanceActions.setActiveReaderMuditaDisplayMode(MuditaDisplayMode.SPEED)
        advanceUntilIdle()
        assertEquals(MuditaDisplayMode.SPEED, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)
        assertEquals(MuditaDisplayMode.SPEED, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.QUALITY, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CLEAR, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.BOOKS, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals(MuditaDisplayMode.CLEAR, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        harness.viewModel.appearanceActions.setActiveReaderMuditaDisplayMode(MuditaDisplayMode.CONTRAST)
        advanceUntilIdle()
        assertEquals(MuditaDisplayMode.CONTRAST, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)
        assertEquals(MuditaDisplayMode.CONTRAST, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))
        assertEquals(MuditaDisplayMode.SPEED, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.QUALITY, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.FEED))

        val appMode = MuditaDisplayMode.CLEAR
        val readerModes = mapOf(
            HomeTabKey.FEED to MuditaDisplayMode.SPEED,
            HomeTabKey.LATER to MuditaDisplayMode.AUTO,
            HomeTabKey.BOOKS to MuditaDisplayMode.QUALITY,
        )
        assertEquals(
            MuditaDisplayMode.SPEED,
            resolveReaderMuditaDisplayMode(AppRoute.Reader("feed"), appMode, HomeTabKey.FEED, readerModes),
        )
        assertEquals(
            MuditaDisplayMode.AUTO,
            resolveReaderMuditaDisplayMode(AppRoute.Reader("later"), appMode, HomeTabKey.LATER, readerModes),
        )
        assertEquals(
            MuditaDisplayMode.QUALITY,
            resolveReaderMuditaDisplayMode(AppRoute.Reader("book"), appMode, HomeTabKey.BOOKS, readerModes),
        )
        for (nonReaderRoute in listOf(
            AppRoute.Home,
            AppRoute.Toc("doc-1"),
            AppRoute.Settings,
            AppRoute.Accounts,
            AppRoute.ConnectSource(ProviderType.READWISE),
            AppRoute.UiFontPicker,
            AppRoute.DevSettings,
        )) {
            assertEquals(
                appMode,
                resolveReaderMuditaDisplayMode(nonReaderRoute, appMode, HomeTabKey.BOOKS, readerModes),
            )
            assertEquals(
                appMode,
                resolveReaderMuditaDisplayMode(
                    route = nonReaderRoute,
                    appDisplayMode = appMode,
                    activeReadingTabKey = HomeTabKey.BOOKS,
                    readerDisplayModes = readerModes,
                    hasActiveReaderOverlay = true,
                ),
            )
        }

        val overlayTestModes = mapOf(
            HomeTabKey.FEED to MuditaDisplayMode.AUTO,
            HomeTabKey.LATER to MuditaDisplayMode.CONTRAST,
            HomeTabKey.BOOKS to MuditaDisplayMode.QUALITY,
        )
        assertEquals(
            MuditaDisplayMode.SPEED,
            resolveReaderMuditaDisplayMode(
                route = AppRoute.Reader("book"),
                appDisplayMode = MuditaDisplayMode.CLEAR,
                activeReadingTabKey = HomeTabKey.BOOKS,
                readerDisplayModes = overlayTestModes,
                hasActiveReaderOverlay = true,
            ),
        )
        assertEquals(
            MuditaDisplayMode.SPEED,
            resolveReaderMuditaDisplayMode(
                route = AppRoute.Reader("clear"),
                appDisplayMode = MuditaDisplayMode.QUALITY,
                activeReadingTabKey = HomeTabKey.BOOKS,
                readerDisplayModes = mapOf(HomeTabKey.BOOKS to MuditaDisplayMode.CLEAR),
                hasActiveReaderOverlay = true,
            ),
        )
        assertEquals(
            MuditaDisplayMode.SPEED,
            resolveReaderMuditaDisplayMode(
                route = AppRoute.Reader("speed"),
                appDisplayMode = MuditaDisplayMode.CLEAR,
                activeReadingTabKey = HomeTabKey.BOOKS,
                readerDisplayModes = mapOf(HomeTabKey.BOOKS to MuditaDisplayMode.SPEED),
                hasActiveReaderOverlay = true,
            ),
        )
        assertEquals(
            MuditaDisplayMode.CONTRAST,
            resolveReaderMuditaDisplayMode(
                route = AppRoute.Reader("later"),
                appDisplayMode = MuditaDisplayMode.CLEAR,
                activeReadingTabKey = HomeTabKey.LATER,
                readerDisplayModes = overlayTestModes,
                hasActiveReaderOverlay = true,
            ),
        )
        assertEquals(
            MuditaDisplayMode.AUTO,
            resolveReaderMuditaDisplayMode(
                route = AppRoute.Reader("feed"),
                appDisplayMode = MuditaDisplayMode.CLEAR,
                activeReadingTabKey = HomeTabKey.FEED,
                readerDisplayModes = overlayTestModes,
                hasActiveReaderOverlay = true,
            ),
        )
    }


    @Test
    fun hasActiveReaderOverlay_tracksSevenOverlayFieldsExcludesReturnAnchorAndNonReaderRoutes() {
        val baseReaderState = ReaderUiState(route = AppRoute.Reader("doc-1"))
        assertFalse(hasActiveReaderOverlay(baseReaderState))
        assertFalse(
            hasActiveReaderOverlay(
                baseReaderState.copy(footnoteReturnAnchor = ReaderReturnAnchor(charOffset = 42)),
            ),
        )

        val activeOverlayStates = listOf(
            baseReaderState.copy(showOverlay = true),
            baseReaderState.copy(showFormattingSheet = true),
            baseReaderState.copy(confirmAction = ConfirmAction.ARCHIVE_ARTICLE),
            baseReaderState.copy(selectedLinkUrl = "https://example.com"),
            baseReaderState.copy(
                shareSheetState = ReaderShareSheetState(
                    docId = "doc-1",
                    title = "Article",
                    originalUrl = "https://example.com",
                    publicShareUrl = null,
                ),
            ),
            baseReaderState.copy(activeFootnoteId = "fn-1"),
            baseReaderState.copy(activeTableBlockIndex = 0),
            baseReaderState.copy(activeImageAlt = ImageAltText(primary = "Alt description")),
        )
        for (state in activeOverlayStates) {
            assertTrue(hasActiveReaderOverlay(state))
        }

        for (nonReaderRoute in listOf(
            AppRoute.Home,
            AppRoute.Toc("doc-1"),
            AppRoute.Settings,
            AppRoute.Accounts,
            AppRoute.ConnectSource(ProviderType.READWISE),
            AppRoute.UiFontPicker,
            AppRoute.DevSettings,
        )) {
            assertFalse(hasActiveReaderOverlay(baseReaderState.copy(route = nonReaderRoute, showOverlay = true)))
        }
    }


    @Test
    fun resolveReaderStatusBarVisible_usesGatedOverlayVisibilityAndPreservesNonImmersiveRoutes() {
        val readerRoute = AppRoute.Reader("doc-1")
        // Pending overlay open: raw state.showOverlay is true, but gated snapshot is still false.
        assertFalse(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = readerRoute, showOverlay = true),
                effectiveShowOverlay = false,
                pushNavRoute = readerRoute,
                readerTopBarVisible = false,
            ),
        )
        // Once display mode gate completes, effectiveShowOverlay becomes true -> show status bar.
        assertTrue(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = readerRoute, showOverlay = true),
                effectiveShowOverlay = true,
                pushNavRoute = readerRoute,
                readerTopBarVisible = false,
            ),
        )
        // Pending overlay dismiss: raw state.showOverlay is false, gated snapshot still true -> stays visible until gate finishes.
        assertTrue(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = readerRoute, showOverlay = false),
                effectiveShowOverlay = true,
                pushNavRoute = readerRoute,
                readerTopBarVisible = false,
            ),
        )
        // Scroll-mode top bar at top of article still shows status bar.
        assertTrue(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = readerRoute, showOverlay = false),
                effectiveShowOverlay = false,
                pushNavRoute = readerRoute,
                readerTopBarVisible = true,
            ),
        )
        // Non-immersive routes (e.g. Home, E-Ink TOC) always show status bar.
        assertTrue(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = AppRoute.Home, showOverlay = false),
                effectiveShowOverlay = false,
                pushNavRoute = AppRoute.Home,
                readerTopBarVisible = false,
            ),
        )
        assertTrue(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = AppRoute.Toc("doc-1"), nonEInkMode = false, showOverlay = false),
                effectiveShowOverlay = false,
                pushNavRoute = AppRoute.Toc("doc-1"),
                readerTopBarVisible = false,
            ),
        )
        // Non-E-Ink TOC sheet stays immersive unless overlay or top bar is visible.
        assertFalse(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = AppRoute.Toc("doc-1"), nonEInkMode = true, showOverlay = false),
                effectiveShowOverlay = false,
                pushNavRoute = readerRoute,
                readerTopBarVisible = false,
            ),
        )
        // Table viewer modal hides status bar even when continuous-scroll top bar was visible.
        assertFalse(
            resolveReaderStatusBarVisible(
                state = ReaderUiState(route = readerRoute, showOverlay = false, activeTableBlockIndex = 0),
                effectiveShowOverlay = false,
                pushNavRoute = readerRoute,
                readerTopBarVisible = true,
            ),
        )
    }

}
