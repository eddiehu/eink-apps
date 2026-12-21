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
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.OpenTypeTableSniffer
import com.epod.eink.system.MuditaDisplayMode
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
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.resolveReaderMuditaDisplayMode
import com.epod.reader.resolveReaderStatusBarVisible
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.MutationTypes
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.SessionCheckpointStore
import com.epod.reader.data.SharedPrefsAppPreferences
import com.epod.reader.data.SyncCoordinator
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.ui.screens.READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
import com.epod.reader.ui.screens.READER_SETTINGS_GAP_COUNT
import com.epod.reader.ui.screens.TabConnectOption
import com.epod.reader.ui.screens.VisiblePageItemBounds
import com.epod.reader.ui.screens.buildTabConnectOptions
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.computeVisibleReaderPageIndex
import com.epod.reader.ui.screens.extractBatteryPercent
import com.epod.reader.ui.screens.resolveActiveTocIndex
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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


@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelAccountsTest : ReaderViewModelTestBase() {

    @Test
    fun startupOnHomeAndConnectSource_validatesTokenSavesBindsTabAndSyncs() = runTest(testDispatcher) {
        val accountStore = InMemoryAccountStore.empty()
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "art_1",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "First Essay",
                    author = "Ada",
                    sourceName = "Example",
                    wordCount = 440,
                    htmlContent = "<p>Hello Readwise world.</p>",
                    remoteUpdatedAtMs = DEFAULT_TEST_NOW_MS,
                ),
            ),
        )
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            authHandler = { submission ->
                val raw = (submission as AuthSubmission.Token).rawToken
                if (sanitizeToken(raw) == "good_tok") {
                    AuthVerificationResult.Success(
                        displayLabel = maskReadwiseToken("good_tok"),
                        serverHost = "readwise.io",
                        credentials = AuthCredentials.ReadwiseToken("good_tok", sha256Hex("good_tok")),
                    )
                } else {
                    AuthVerificationResult.Failure("Invalid Readwise access token", isUnauthorized = true)
                }
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        // Direct startup on Home even with 0 configured accounts; volume keys no-op on unconfigured tab
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.hasAnyConfiguredTab)
        assertFalse(harness.viewModel.onVolumeDownPressed())
        assertFalse(harness.viewModel.onVolumeUpPressed())

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            returnToAccounts = false,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)

        // Blank token
        harness.viewModel.updateConnectSourceToken("   ")
        harness.viewModel.submitConnectSource()
        assertEquals(
            "Enter an access token.",
            harness.viewModel.uiState.value.connectSourceState?.errorMessage,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)

        // Invalid token
        harness.viewModel.updateConnectSourceToken("bad_tok")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.errorMessage)
        assertFalse(accountStore.hasAnyConfiguredTab())

        // Valid token with prefix -> sanitized, saved, bound to LATER, navigated Home, synced
        harness.viewModel.updateConnectSourceToken("Token good_tok")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertTrue(accountStore.hasAnyConfiguredTab())
        val boundAccountId = accountStore.bindingFor(TabSlot.LATER)
        assertNotNull(boundAccountId)
        val creds = accountStore.accountFor(boundAccountId!!)?.credentials as AuthCredentials.ReadwiseToken
        assertEquals("good_tok", creds.token)
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertNull(harness.viewModel.uiState.value.connectSourceState)
        assertEquals(1, harness.viewModel.uiState.value.laterArticles.size)
        assertEquals("First Essay", harness.viewModel.uiState.value.laterArticles.first().title)
    }

    @Test
    fun darkAppIconSetting_defaultsWhiteTogglesAndSurvivesSignOut() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertFalse(harness.viewModel.uiState.value.darkAppIcon)

        harness.viewModel.setDarkAppIcon(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.darkAppIcon)
        assertTrue(harness.preferences.darkAppIconFlow.value)

        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.darkAppIcon)
        assertTrue(harness.preferences.darkAppIconFlow.value)

        harness.viewModel.setDarkAppIcon(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.darkAppIcon)
        assertFalse(harness.preferences.darkAppIconFlow.value)
        assertEquals(com.epod.eink.system.LauncherIconStyle.WHITE, harness.viewModel.uiState.value.launcherIconStyle)

        harness.viewModel.setLauncherIconStyle(com.epod.eink.system.LauncherIconStyle.BLUE)
        advanceUntilIdle()
        assertEquals(com.epod.eink.system.LauncherIconStyle.BLUE, harness.viewModel.uiState.value.launcherIconStyle)
        assertEquals(com.epod.eink.system.LauncherIconStyle.BLUE, harness.preferences.launcherIconStyleFlow.value)
        assertFalse(harness.viewModel.uiState.value.darkAppIcon)

        harness.viewModel.disconnectTab(TabSlot.FEED)
        advanceUntilIdle()
        assertEquals(com.epod.eink.system.LauncherIconStyle.BLUE, harness.viewModel.uiState.value.launcherIconStyle)
    }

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

        harness.viewModel.setLineHeightMultiplier(0.7f)
        advanceUntilIdle()
        assertEquals(
            0.7f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )
        assertEquals(0.7f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)

        harness.viewModel.setLineHeightMultiplier(0.8f)
        advanceUntilIdle()
        assertEquals(
            0.8f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )
        assertEquals(0.8f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)

        harness.viewModel.setLineHeightMultiplier(1.65f)
        advanceUntilIdle()
        assertEquals(
            1.7f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        harness.viewModel.setLineHeightMultiplier(2.5f)
        advanceUntilIdle()
        assertEquals(
            2.0f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        harness.viewModel.setLineHeightMultiplier(0.5f)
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

        harness.viewModel.setNonEInkMode(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.nonEInkMode)
        assertTrue(harness.preferences.nonEInkModeFlow.value)

        harness.viewModel.onScreenInteractiveChanged(false)
        assertFalse(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.onScreenInteractiveChanged(true)
        assertTrue(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.setNonEInkMode(false)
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
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Later starts at default PAGES_LEFT_IN_BOOK; Archive shares Later's mode
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Cycle Archive back to PAGES_LEFT_IN_BOOK so Feed, Later, and Books each hold distinct modes
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Books keeps its own 4-state mode (TIME_LEFT_IN_CHAPTER)
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode() // TIME_LEFT_IN_BOOK
        harness.viewModel.cycleFooterMetricMode() // PAGES_LEFT_IN_CHAPTER
        harness.viewModel.cycleFooterMetricMode() // TIME_LEFT_IN_CHAPTER
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)

        // Saving an open Feed doc to Later switches active footer mode to Later's persisted mode
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.saveActiveFeedArticleToLater()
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
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Later starts normalized to TIME_LEFT_IN_BOOK and cycles back to PAGES_LEFT_IN_BOOK
        harness.viewModel.openDocument(laterDoc)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Books cycles through all 4 modes
        harness.viewModel.openDocument(bookDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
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

        harness.viewModel.setReaderPaginationEnabled(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        harness.viewModel.setReaderPaginationEnabled(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // First tap on unpaginated book footer advances straight to TIME_LEFT_IN_CHAPTER, then cycles book/chapter time
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)

        // Turning pagination back on resumes the full 4-way book cycle
        harness.viewModel.setReaderPaginationEnabled(true)
        advanceUntilIdle()
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)

        // Later article with pagination off toggles between % only (PAGES_LEFT_IN_BOOK) and time left + %
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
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

        harness.viewModel.toggleCompactBookFooterShowClock()
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.compactBookFooterShowClock)
        assertTrue(prefs.compactBookFooterShowClockFlow.value)

        val recreatedHarness = createHarness(preferences = prefs)
        advanceUntilIdle()
        assertTrue(recreatedHarness.viewModel.uiState.value.compactBookFooterShowClock)

        recreatedHarness.viewModel.toggleCompactBookFooterShowClock()
        advanceUntilIdle()
        assertFalse(recreatedHarness.viewModel.uiState.value.compactBookFooterShowClock)
        assertFalse(prefs.compactBookFooterShowClockFlow.value)
    }

    @Test
    fun nightModeSetting_defaultsToAuto_updatesStateAndMigratesLegacyPrefs() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, harness.viewModel.uiState.value.nightModeSetting)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, harness.preferences.nightModeSettingFlow.value)

        harness.viewModel.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.ON)
        advanceUntilIdle()
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.ON, harness.viewModel.uiState.value.nightModeSetting)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.ON, harness.preferences.nightModeSettingFlow.value)

        harness.viewModel.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.OFF)
        advanceUntilIdle()
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.OFF, harness.viewModel.uiState.value.nightModeSetting)

        harness.viewModel.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.AUTO)
        advanceUntilIdle()
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, harness.viewModel.uiState.value.nightModeSetting)

        // SharedPrefsAppPreferences migrates legacy boolean night_mode and clears it on write
        val legacyPrefs = com.epod.eink.security.EphemeralMemorySharedPreferences().apply {
            edit().putBoolean("night_mode", true).commit()
        }
        val migrated = SharedPrefsAppPreferences(legacyPrefs)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.ON, migrated.nightModeSettingFlow.value)

        migrated.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.AUTO)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, migrated.nightModeSettingFlow.value)
        assertFalse(legacyPrefs.contains("night_mode"))
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, SharedPrefsAppPreferences(legacyPrefs).nightModeSettingFlow.value)
    }

    @Test
    fun colorThemes_defaultUpdateUiStateAndSurviveSignOut() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.LightColorTheme.WHITE, harness.viewModel.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.BLACK, harness.viewModel.uiState.value.darkColorTheme)

        harness.viewModel.setLightColorTheme(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY)
        harness.viewModel.setDarkColorTheme(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY)
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY, harness.viewModel.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY, harness.viewModel.uiState.value.darkColorTheme)
        assertEquals(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY, harness.preferences.lightColorThemeFlow.value)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY, harness.preferences.darkColorThemeFlow.value)

        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY, harness.viewModel.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY, harness.viewModel.uiState.value.darkColorTheme)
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
        harness.viewModel.setUiFontSelection(EInkFontSelection("hack", EInkFontWeight.REGULAR))
        harness.viewModel.setUiFontScalePercent(125)
        advanceUntilIdle()
        assertEquals(EInkFontSelection("hack", EInkFontWeight.REGULAR), harness.viewModel.uiState.value.uiFontSelection)
        assertEquals(125, harness.viewModel.uiState.value.uiFontScalePercent)
        assertEquals("literata", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, harness.viewModel.uiState.value.formatting.fontWeight)
        assertEquals(originalBookFontSizeSp, harness.viewModel.uiState.value.formatting.fontSizeSp)

        harness.viewModel.setUiFontScalePercent(40)
        advanceUntilIdle()
        assertEquals(EInkUiFontScale.MIN_PERCENT, harness.viewModel.uiState.value.uiFontScalePercent)
    }

    @Test
    fun customFontStore_warmRescanErrorAndClearUpdateStateFormattingAndRepaginate() = runTest(testDispatcher) {
        val customCacheDir = File(tempDir, "custom_fonts_cache").apply { mkdirs() }
        val fontFile = File(customCacheDir, "CustomSerif.ttf").apply {
            writeBytes(buildMinimalSfntBytes("Reader Custom Serif"))
        }
        val sniffed = OpenTypeTableSniffer.sniff(fontFile)!!
        File(customCacheDir, "manifest.tsv").writeText(
            "${sniffed.file.name}\t${sniffed.familyName}\t${sniffed.subfamilyName}\t${sniffed.category.storageKey}\t${sniffed.usWeightClass}\t${sniffed.isItalic}\t${sniffed.isVariableWght}\t\t\n",
        )
        val customPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putString(CustomFontStore.KEY_FOLDER_URI, "content://tree/reader_fonts")
                .putString(CustomFontStore.KEY_FOLDER_NAME, "ReaderFonts")
                .putLong(CustomFontStore.KEY_GENERATION, 1L)
                .apply()
        }
        val customFontStore = CustomFontStore(
            context = ContextWrapper(null),
            ioDispatcher = testDispatcher,
            fontCacheDir = customCacheDir,
            prefs = customPrefs,
        )
        val feedDoc = ReaderDocumentEntity(
            id = "feed_custom_font",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Custom Font Doc",
            isDownloaded = true,
            localContentPath = File(tempDir, "custom_font_doc.html").apply {
                writeText("<p>Paragraph one for custom font repagination check.</p>")
            }.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(feedDoc),
            customFontStore = customFontStore,
        )
        advanceUntilIdle()

        customFontStore.warmFromCache()
        advanceUntilIdle()

        val warmed = harness.viewModel.uiState.value
        assertEquals(1, warmed.userFonts.size)
        val userFontId = warmed.userFonts.single().id
        assertEquals("ReaderFonts", warmed.customFontFolderName)
        assertEquals(1L, warmed.customFontGeneration)

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection(userFontId, EInkFontWeight.REGULAR))
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 56)
        advanceUntilIdle()

        val withUserFont = harness.viewModel.uiState.value
        assertEquals(userFontId, withUserFont.formatting.fontId)
        assertEquals(1L, withUserFont.formatting.customFontGeneration)
        val initialPaginated = withUserFont.paginatedDocument
        assertNotNull(initialPaginated)

        // Rescan on stub ContentResolver fails root query -> preserves cached user font & folder name
        harness.viewModel.rescanCustomFontFolder()
        advanceUntilIdle()
        val afterFailedRescan = harness.viewModel.uiState.value
        assertFalse(afterFailedRescan.isScanningCustomFonts)
        assertEquals(1, afterFailedRescan.userFonts.size)
        assertEquals("ReaderFonts", afterFailedRescan.customFontFolderName)
        assertEquals(userFontId, afterFailedRescan.formatting.fontId)

        // Clearing folder empties userFonts, bumps generation, falls back formatting fontId, and repaginates
        harness.viewModel.clearCustomFontFolder()
        advanceUntilIdle()
        val afterClear = harness.viewModel.uiState.value
        assertTrue(afterClear.userFonts.isEmpty())
        assertNull(afterClear.customFontFolderName)
        assertEquals(2L, afterClear.customFontGeneration)
        assertEquals(EInkFontCatalog.DEFAULT_READING_FONT_ID, afterClear.formatting.fontId)
        assertEquals(2L, afterClear.formatting.customFontGeneration)
        assertNotNull(afterClear.paginatedDocument)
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
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 56)
        advanceUntilIdle()

        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)

        // 1-arg active-tab overload with Medium-supporting font ("bitter")
        val bitterMed = EInkFontSelection("bitter", EInkFontWeight.MEDIUM)
        harness.viewModel.setReadingFontSelection(bitterMed)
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
        harness.viewModel.setReadingFontSelection(ptMed)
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
        harness.viewModel.setReadingFontSelection(HomeTabKey.BOOKS, literataMed)
        advanceUntilIdle()

        assertEquals(literataMed, harness.preferences.readingFontSelectionsFlow.value[HomeTabKey.BOOKS])
        assertEquals("pt_serif", harness.viewModel.uiState.value.formatting.fontId)
    }

    @Test
    fun connectSourceReauth_readwiseTokenMismatchPromptsUserAndFeedbinGReaderLockIdentity() = runTest(testDispatcher) {
        val oldReadwise = InMemoryAccountStore.readwiseLegacyRecord(
            token = "old_tok_1234",
            id = AccountId("rw_1"),
            needsReauth = true,
        )
        val feedbinAcc = AccountRecord(
            id = AccountId("fb_1"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "reader@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("reader@example.com", "old_pass"),
            needsReauth = true,
        )
        val greaderAcc = AccountRecord(
            id = AccountId("gr_1"),
            provider = ProviderType.GREADER,
            displayLabel = "alice @ miniflux.example.com",
            serverHost = "miniflux.example.com",
            credentials = AuthCredentials.GReaderAuth(
                preset = GReaderPreset.MINIFLUX,
                serverBaseUrl = "https://miniflux.example.com",
                username = "alice",
                password = "old_api_password",
                authToken = "auth_tok",
            ),
            needsReauth = true,
        )
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(oldReadwise, feedbinAcc, greaderAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to feedbinAcc.id,
                    TabSlot.LATER to oldReadwise.id,
                    TabSlot.BOOKS to oldReadwise.id,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry(
            listOf(
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
                        capabilitiesByTab = mapOf(
                            TabSlot.LATER to laterBackend.capabilities,
                            TabSlot.BOOKS to booksBackend.capabilities,
                        ),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                    authHandler = { submission ->
                        val tok = (submission as AuthSubmission.Token).rawToken
                        AuthVerificationResult.Success(
                            displayLabel = maskReadwiseToken(tok),
                            serverHost = "readwise.io",
                            credentials = AuthCredentials.ReadwiseToken(tok, sha256Hex(tok)),
                        )
                    },
                ),
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.FEEDBIN,
                        displayName = "Feedbin",
                        supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                        authSpec = AuthSpec.BasicAuth("Email", "Password", "help"),
                        capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                ),
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.GREADER,
                        displayName = "Google Reader API",
                        supportedTabs = ProviderType.GREADER.supportedTabs,
                        authSpec = AuthSpec.GReaderLogin(GReaderPreset.entries, "help"),
                        capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                ),
            ),
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        // 1. Re-auth Readwise with a different token shows mismatch prompt
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = oldReadwise.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("new_rotated_tok_5678")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        val promptState = harness.viewModel.uiState.value.connectSourceState!!
        assertNotNull(promptState.readwiseMismatchPrompt)
        assertEquals(oldReadwise.id, promptState.readwiseMismatchPrompt!!.existingAccountId)
        assertTrue(harness.accountStore.accountFor(oldReadwise.id)!!.needsReauth)

        // Rotated token confirmation keeps existing AccountId and clears needsReauth
        harness.viewModel.confirmReadwiseRotatedTokenReauth()
        advanceUntilIdle()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)
        val updatedOld = harness.accountStore.accountFor(oldReadwise.id)!!
        assertFalse(updatedOld.needsReauth)
        val updatedReadwiseCreds = updatedOld.credentials as AuthCredentials.ReadwiseToken
        assertEquals("new_rotated_tok_5678", updatedReadwiseCreds.token)
        assertEquals(sha256Hex("new_rotated_tok_5678"), updatedReadwiseCreds.tokenSha256)

        // Different account confirmation creates a distinct AccountId and rebinds target tab without wiping BOOKS
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = oldReadwise.id,
        )
        harness.viewModel.updateConnectSourceToken("second_acct_9999")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)
        harness.viewModel.confirmReadwiseDifferentAccountReauth()
        advanceUntilIdle()
        val boundLaterId = harness.accountStore.bindingFor(TabSlot.LATER)!!
        assertTrue(boundLaterId != oldReadwise.id)
        assertEquals(oldReadwise.id, harness.accountStore.bindingFor(TabSlot.BOOKS))
        assertEquals(4, harness.accountStore.stateFlow.value.accounts.size)

        // 2. Feedbin and GReader re-auth pre-fill and lock identity fields
        harness.viewModel.openConnectSource(
            provider = ProviderType.FEEDBIN,
            targetTab = TabSlot.FEED,
            reauthAccountId = feedbinAcc.id,
        )
        val fbConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertTrue(fbConnect.isIdentityLocked)
        assertEquals("reader@example.com", fbConnect.email)
        harness.viewModel.updateConnectSourceEmail("hacker@example.com")
        assertEquals("reader@example.com", harness.viewModel.uiState.value.connectSourceState!!.email)

        harness.viewModel.openConnectSource(
            provider = ProviderType.GREADER,
            targetTab = TabSlot.FEED,
            reauthAccountId = greaderAcc.id,
        )
        val grConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertTrue(grConnect.isIdentityLocked)
        assertEquals(GReaderPreset.MINIFLUX, grConnect.gReaderPreset)
        assertEquals("https://miniflux.example.com", grConnect.serverUrl)
        assertEquals("alice", grConnect.username)
        harness.viewModel.selectConnectSourceGReaderPreset(GReaderPreset.FRESHRSS)
        harness.viewModel.updateConnectSourceServerUrl("https://other.example.com")
        harness.viewModel.updateConnectSourceUsername("bob")
        val grAfterLockedEdits = harness.viewModel.uiState.value.connectSourceState!!
        assertEquals(GReaderPreset.MINIFLUX, grAfterLockedEdits.gReaderPreset)
        assertEquals("https://miniflux.example.com", grAfterLockedEdits.serverUrl)
        assertEquals("alice", grAfterLockedEdits.username)
    }

    @Test
    fun accountsScreenHelpers_buildTabConnectOptions_andAccountLifecycleNavigation() = runTest(testDispatcher) {
        val readwiseDescriptor = BackendDescriptor(
            provider = ProviderType.READWISE,
            displayName = "Readwise",
            supportedTabs = ProviderType.READWISE.supportedTabs,
            authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
            capabilitiesByTab = mapOf(
                TabSlot.FEED to TEST_READWISE_FEED_CAPS,
                TabSlot.LATER to TEST_READWISE_LATER_CAPS,
                TabSlot.BOOKS to TEST_READWISE_BOOKS_CAPS,
            ),
        )
        assertEquals(
            listOf("Login to Readwise"),
            buildTabConnectOptions(
                tab = TabSlot.FEED,
                descriptorsForTab = listOf(readwiseDescriptor),
                accounts = emptyList(),
                includeLoginAnother = true,
            ).map { it.label },
        )

        val healthy = InMemoryAccountStore.readwiseLegacyRecord("tok_abcd", AccountId("rw_ok"), needsReauth = false)
        val expired = InMemoryAccountStore.readwiseLegacyRecord("tok_efgh", AccountId("rw_exp"), needsReauth = true)
        val options = buildTabConnectOptions(
            tab = TabSlot.FEED,
            descriptorsForTab = listOf(readwiseDescriptor),
            accounts = listOf(healthy, expired),
            includeLoginAnother = true,
        )
        assertEquals(
            listOf(
                "Use Readwise (${maskReadwiseToken("tok_abcd")})",
                "Re-sign in to Readwise (${maskReadwiseToken("tok_efgh")})",
                "Login to another Readwise account",
            ),
            options.map { it.label },
        )
        assertTrue((options[0] as TabConnectOption.UseAccount).isPrimary.not())

        // Back navigation from ConnectSource returns to Accounts when returnToAccounts = true
        val accountStore = InMemoryAccountStore.singleAccount(healthy, TabSlot.FEED)
        val harness = createHarness(accountStore = accountStore)
        advanceUntilIdle()
        assertEquals("Accounts (1)", harness.viewModel.uiState.value.accountsButtonLabel)

        harness.viewModel.openAccounts()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            returnToAccounts = true,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)

        harness.viewModel.useAccountForTab(TabSlot.LATER, healthy.id)
        advanceUntilIdle()
        assertEquals(healthy.id, harness.accountStore.bindingFor(TabSlot.LATER))

        harness.viewModel.disconnectTab(TabSlot.LATER)
        advanceUntilIdle()
        assertNull(harness.accountStore.bindingFor(TabSlot.LATER))

        harness.viewModel.signOutAccount(healthy.id)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.hasAnyConfiguredTab)
        assertEquals("Accounts", harness.viewModel.uiState.value.accountsButtonLabel)
    }

    @Test
    fun switchingBoundFeedTabToDifferentAccount_clearsSessionSeenIdsAndBumpsScrollResetGeneration() = runTest(testDispatcher) {
        val acc1 = InMemoryAccountStore.readwiseLegacyRecord("tok_feed_1", AccountId("rw_feed_1"))
        val accExisting = InMemoryAccountStore.readwiseLegacyRecord("tok_existing_4", AccountId("rw_existing_4"))
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(acc1, accExisting),
                tabBindings = mapOf(
                    TabSlot.FEED to acc1.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry(
            listOf(
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
                        capabilitiesByTab = mapOf(
                            TabSlot.FEED to feedBackend.capabilities,
                            TabSlot.LATER to laterBackend.capabilities,
                            TabSlot.BOOKS to booksBackend.capabilities,
                        ),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                    authHandler = { submission ->
                        val tok = (submission as AuthSubmission.Token).rawToken
                        AuthVerificationResult.Success(
                            displayLabel = maskReadwiseToken(tok),
                            serverHost = "readwise.io",
                            credentials = AuthCredentials.ReadwiseToken(tok, sha256Hex(tok)),
                        )
                    },
                ),
            ),
        )
        val initialFeedDocs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc1.id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
            initialDocs = initialFeedDocs,
        )
        advanceUntilIdle()

        // Populate sessionSeenIds on FEED
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeNewAccountReplace = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 1. New-account replace on bound FEED tab clears sessionSeenIds and bumps feedUnseenScrollResetGeneration
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.updateConnectSourceToken("tok_feed_new_2")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        val acc2Id = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(acc2Id != acc1.id)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeNewAccountReplace)

        // Populate sessionSeenIds again under acc2
        val acc2Docs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw2_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc2Id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch 2 Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        harness.documentDao.upsertAll(acc2Docs)
        advanceUntilIdle()
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeReauthSwitch = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 2. confirmReadwiseDifferentAccountReauth on bound FEED tab clears sessionSeenIds and bumps generation
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.FEED,
            reauthAccountId = acc2Id,
        )
        harness.viewModel.updateConnectSourceToken("tok_feed_diff_3")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)
        harness.viewModel.confirmReadwiseDifferentAccountReauth()
        advanceUntilIdle()
        val acc3Id = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(acc3Id != acc2Id)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeReauthSwitch)

        // Populate sessionSeenIds again under acc3, then switch FEED to matchingExisting accExisting
        val acc3Docs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw3_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc3Id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch 3 Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        harness.documentDao.upsertAll(acc3Docs)
        advanceUntilIdle()
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeMatchingSwitch = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 3. Matching-existing account switch on bound FEED tab clears sessionSeenIds and bumps generation
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.updateConnectSourceToken("tok_existing_4")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertEquals(accExisting.id, harness.accountStore.bindingFor(TabSlot.FEED))
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeMatchingSwitch)
    }

    @Test
    fun connectSource_cancelOrNavigateAwayMidAuth_abortsMutationsAndTracksAuthCommitSeqOnlyOnSuccess() = runTest(testDispatcher) {
        val accOld = InMemoryAccountStore.readwiseLegacyRecord("old_tok", AccountId("rw_old"))
        val accOther = InMemoryAccountStore.readwiseLegacyRecord("other_tok", AccountId("rw_other"))
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(accOld, accOther),
                tabBindings = mapOf(
                    TabSlot.FEED to accOld.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        var authEntered = CompletableDeferred<Unit>()
        var authResultGate = CompletableDeferred<AuthVerificationResult>()
        val registry = FakeBackendRegistry.readwiseOnly(feedBackend, laterBackend, booksBackend) {
            authEntered.complete(Unit)
            authResultGate.await()
        }
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 1. Navigate back mid-suspended authenticate(): cancels auth, keeps old binding, seq stays 0
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED, returnToAccounts = false)
        harness.viewModel.updateConnectSourceToken("new_tok_1")
        harness.viewModel.submitConnectSource()
        authEntered.await()

        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_1",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("new_tok_1", sha256Hex("new_tok_1")),
            ),
        )
        advanceUntilIdle()
        assertEquals(accOld.id, harness.accountStore.bindingFor(TabSlot.FEED))
        assertEquals(2, harness.accountStore.stateFlow.value.accounts.size)
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 2. Switching via useAccountForTab mid-auth cancels in-flight auth and bumps sessionId
        authEntered = CompletableDeferred()
        authResultGate = CompletableDeferred()
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.LATER, returnToAccounts = true)
        harness.viewModel.updateConnectSourceToken("new_tok_2")
        harness.viewModel.submitConnectSource()
        authEntered.await()

        harness.viewModel.useAccountForTab(TabSlot.LATER, accOther.id)
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_2",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("new_tok_2", sha256Hex("new_tok_2")),
            ),
        )
        advanceUntilIdle()
        assertEquals(accOther.id, harness.accountStore.bindingFor(TabSlot.LATER))
        assertEquals(2, harness.accountStore.stateFlow.value.accounts.size)
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 3. Re-opening ConnectSource mid-auth cancels old request and ignores stale result
        authEntered = CompletableDeferred()
        val staleGate = CompletableDeferred<AuthVerificationResult>()
        authResultGate = staleGate
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.BOOKS)
        harness.viewModel.updateConnectSourceToken("stale_tok")
        harness.viewModel.submitConnectSource()
        authEntered.await()

        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.BOOKS)
        staleGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••stale",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("stale_tok", sha256Hex("stale_tok")),
            ),
        )
        advanceUntilIdle()
        assertNull(harness.accountStore.bindingFor(TabSlot.BOOKS))
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 4. Failed auth leaves connectSourceAuthCommitSeq unchanged; successful auth increments it to 1L
        authResultGate = CompletableDeferred()
        harness.viewModel.updateConnectSourceToken("bad_tok")
        harness.viewModel.submitConnectSource()
        authResultGate.complete(AuthVerificationResult.Failure("Unauthorized", isUnauthorized = true))
        advanceUntilIdle()
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        authResultGate = CompletableDeferred()
        harness.viewModel.updateConnectSourceToken("good_books_tok")
        harness.viewModel.submitConnectSource()
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••_tok",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("good_books_tok", sha256Hex("good_books_tok")),
            ),
        )
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(1L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)
        assertNotNull(harness.accountStore.bindingFor(TabSlot.BOOKS))

        // 5. confirmReadwiseDifferentAccountReauth's post-commit syncTab runs independently of connectSourceJob
        //    so opening ConnectSource on another tab right after commit does not cancel FEED initial sync
        val syncEntered = CompletableDeferred<Unit>()
        val syncGate = CompletableDeferred<Unit>()
        feedBackend.feedDocs = listOf(
            testNormalizedDocument(
                remoteId = "post_diff_reauth_doc",
                title = "Post Reauth Sync Doc",
                location = NormalizedArticleLocation.FEED,
                publishedAtMs = DEFAULT_TEST_NOW_MS - 60_000L,
            ),
        )
        feedBackend.onSyncFeedHook = { _, _, _, _ ->
            syncEntered.complete(Unit)
            syncGate.await()
        }
        authResultGate = CompletableDeferred()
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.FEED,
            reauthAccountId = accOld.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("different_feed_tok_5")
        harness.viewModel.submitConnectSource()
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_5",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("different_feed_tok_5", sha256Hex("different_feed_tok_5")),
            ),
        )
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)

        harness.viewModel.confirmReadwiseDifferentAccountReauth()
        syncEntered.await()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)
        assertEquals(2L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // Immediately navigate into another ConnectSource flow (calls cancelActiveConnectSourceSession)
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.LATER)
        syncGate.complete(Unit)
        advanceUntilIdle()

        val switchedFeedAccId = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(switchedFeedAccId != accOld.id)
        val expectedLocalId = com.epod.reader.backends.model.buildLocalDocId(
            harness.accountStore.accountFor(switchedFeedAccId)!!,
            "post_diff_reauth_doc",
        )
        assertNotNull(
            "Initial syncTab for switched FEED account must not be cancelled by subsequent navigation",
            harness.documentDao.getById(expectedLocalId),
        )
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
        harness.viewModel.setMuditaKompaktMode(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.muditaKompaktMode)
        assertTrue(harness.preferences.muditaKompaktModeFlow.value)
        harness.viewModel.setMuditaKompaktMode(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.muditaKompaktMode)
        assertFalse(harness.preferences.muditaKompaktModeFlow.value)
        for (tab in HomeTabKey.entries) {
            assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.readerMuditaDisplayModes[tab])
        }
        assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        for (mode in MuditaDisplayMode.entries) {
            harness.viewModel.setMuditaDisplayMode(mode)
            advanceUntilIdle()
            assertEquals(mode, harness.viewModel.uiState.value.muditaDisplayMode)
            assertEquals(mode, harness.preferences.muditaDisplayModeFlow.value)
            assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)
        }

        harness.viewModel.setMuditaDisplayMode(MuditaDisplayMode.SPEED)
        harness.viewModel.setReaderMuditaDisplayMode(HomeTabKey.FEED, MuditaDisplayMode.AUTO)
        harness.viewModel.setReaderMuditaDisplayMode(HomeTabKey.LATER, MuditaDisplayMode.CONTRAST)
        harness.viewModel.setReaderMuditaDisplayMode(HomeTabKey.BOOKS, MuditaDisplayMode.CLEAR)
        advanceUntilIdle()

        assertEquals(MuditaDisplayMode.SPEED, harness.viewModel.uiState.value.muditaDisplayMode)
        assertEquals(MuditaDisplayMode.AUTO, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.CLEAR, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.FEED, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals(MuditaDisplayMode.AUTO, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        harness.viewModel.setActiveReaderMuditaDisplayMode(MuditaDisplayMode.QUALITY)
        advanceUntilIdle()
        assertEquals(MuditaDisplayMode.QUALITY, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)
        assertEquals(MuditaDisplayMode.QUALITY, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.CLEAR, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.LATER, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals(MuditaDisplayMode.CONTRAST, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        harness.viewModel.setActiveReaderMuditaDisplayMode(MuditaDisplayMode.SPEED)
        advanceUntilIdle()
        assertEquals(MuditaDisplayMode.SPEED, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)
        assertEquals(MuditaDisplayMode.SPEED, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.QUALITY, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CLEAR, harness.preferences.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.BOOKS, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals(MuditaDisplayMode.CLEAR, harness.viewModel.uiState.value.activeReaderMuditaDisplayMode)

        harness.viewModel.setActiveReaderMuditaDisplayMode(MuditaDisplayMode.CONTRAST)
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

    @Test
    fun concurrentSignOutAndUseAccountForTab_serializesCleanlyWithoutUncaughtErrorOrBindingRemovedAccount() = runTest(testDispatcher) {
        val feedbinAcc = AccountRecord(
            id = AccountId("fb_race"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "race@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("race@example.com", "pw"),
        )
        val rwAcc = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single()
        val store = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc, feedbinAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to rwAcc.id,
                    TabSlot.LATER to rwAcc.id,
                    TabSlot.BOOKS to rwAcc.id,
                ),
            ),
        )
        val harness = createHarness(accountStore = store)
        advanceUntilIdle()

        // Launch signOutAccount(feedbinAcc) and useAccountForTab(FEED, feedbinAcc) back-to-back without yielding
        harness.viewModel.signOutAccount(feedbinAcc.id)
        harness.viewModel.useAccountForTab(TabSlot.FEED, feedbinAcc.id)
        advanceUntilIdle()

        assertNull("Signed-out account must stay removed", store.accountFor(feedbinAcc.id))
        assertEquals(
            "FEED must remain bound to existing healthy Readwise account, not removed Feedbin account",
            rwAcc.id,
            store.bindingFor(TabSlot.FEED),
        )
    }

    @Test
    fun concurrentSignOutDuringReauth_doesNotResurrectRemovedAccount() = runTest(testDispatcher) {
        val rwAcc = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single().copy(needsReauth = true)
        val authStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseAuth = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to rwAcc.id,
                    TabSlot.LATER to rwAcc.id,
                    TabSlot.BOOKS to rwAcc.id,
                ),
            ),
        )
        val registry = FakeBackendRegistry.readwiseOnly(
            feedBackend = FakeFeedBackend(),
            laterBackend = FakeLaterBackend(),
            booksBackend = FakeBooksBackend(),
            authHandler = {
                authStarted.complete(Unit)
                releaseAuth.await()
                AuthVerificationResult.Success(
                    displayLabel = "Token ••••fresh",
                    serverHost = "readwise.io",
                    credentials = rwAcc.credentials,
                )
            },
        )
        val harness = createHarness(
            accountStore = store,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = rwAcc.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("fresh_tok_12345")
        harness.viewModel.submitConnectSource()
        testScheduler.runCurrent()
        assertTrue(authStarted.isCompleted)

        // Sign out account while reauth network verification is in flight
        harness.viewModel.signOutAccount(rwAcc.id)
        releaseAuth.complete(Unit)
        advanceUntilIdle()

        assertNull("Re-auth commit must NEVER resurrect an account removed by signOutAccount", store.accountFor(rwAcc.id))
        assertNull(store.bindingFor(TabSlot.LATER))
    }
}
