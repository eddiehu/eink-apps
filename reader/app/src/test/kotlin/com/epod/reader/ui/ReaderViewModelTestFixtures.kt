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
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.FaviconCacheRepository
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
import com.epod.reader.ui.screens.countReaderBottomBarActions
import com.epod.reader.ui.screens.extractBatteryPercent
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.resolveReaderBottomBarButtonSpacingDp
import com.epod.reader.ui.screens.shouldShowFetchFullArticle
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.FakeNetworkMonitor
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
abstract class ReaderViewModelTestBase {

    protected val testDispatcher = StandardTestDispatcher()
    protected lateinit var tempDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempDir = Files.createTempDirectory("reader_vm_test").toFile()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    protected fun buildMinimalSfntBytes(familyName: String): ByteArray {
        val nameRecords = listOf(1 to familyName, 2 to "Regular")
        val strBuf = java.io.ByteArrayOutputStream()
        val offsets = nameRecords.map { (_, v) ->
            val b = v.toByteArray(java.nio.charset.StandardCharsets.UTF_16BE)
            val pair = strBuf.size() to b.size
            strBuf.write(b)
            pair
        }
        val nameTable = java.io.ByteArrayOutputStream().apply {
            write(0); write(0)
            write((nameRecords.size ushr 8) and 0xFF); write(nameRecords.size and 0xFF)
            val hdr = 6 + nameRecords.size * 12
            write((hdr ushr 8) and 0xFF); write(hdr and 0xFF)
            nameRecords.forEachIndexed { idx, (id, _) ->
                val (off, len) = offsets[idx]
                write(0); write(3); write(0); write(1); write(0x04); write(0x09)
                write((id ushr 8) and 0xFF); write(id and 0xFF)
                write((len ushr 8) and 0xFF); write(len and 0xFF)
                write((off ushr 8) and 0xFF); write(off and 0xFF)
            }
            write(strBuf.toByteArray())
        }.toByteArray()
        val os2Table = ByteArray(78).apply {
            this[4] = 1; this[5] = 0x90.toByte() // 400
            this[62] = 0; this[63] = 0x40
        }
        val tables = linkedMapOf("name" to nameTable, "OS/2" to os2Table)
        val out = java.io.ByteArrayOutputStream()
        out.write(0x00); out.write(0x01); out.write(0x00); out.write(0x00)
        out.write(0); out.write(tables.size); out.write(0); out.write(16); out.write(0); out.write(0); out.write(0); out.write(0)
        var off = 12 + tables.size * 16
        for ((tag, data) in tables) {
            out.write(tag.toByteArray(java.nio.charset.StandardCharsets.ISO_8859_1))
            out.write(0); out.write(0); out.write(0); out.write(0)
            out.write((off ushr 24) and 0xFF); out.write((off ushr 16) and 0xFF); out.write((off ushr 8) and 0xFF); out.write(off and 0xFF)
            out.write((data.size ushr 24) and 0xFF); out.write((data.size ushr 16) and 0xFF); out.write((data.size ushr 8) and 0xFF); out.write(data.size and 0xFF)
            off += data.size
        }
        for ((_, data) in tables) out.write(data)
        return out.toByteArray()
    }

    protected fun buildMinimalEpubBytes(): ByteArray =
        ReaderTestFixtures.minimalEpubBytes(
            title = "Offline Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Downloaded cleanly.</p></body></html>"),
            includeNav = false,
        )

    protected data class Harness(
        val viewModel: ReaderViewModel,
        val accountStore: InMemoryAccountStore,
        val feedBackend: FakeFeedBackend,
        val laterBackend: FakeLaterBackend,
        val booksBackend: FakeBooksBackend,
        val assetDownloader: FakeAssetDownloader,
        val documentDao: InMemoryReaderDocumentDao,
        val outboxDao: InMemoryOutboxDao,
        val preferences: InMemoryAppPreferences,
        val downloadManager: ContentDownloadManager,
        val networkMonitor: FakeNetworkMonitor,
        val faviconCacheRepository: FaviconCacheRepository? = null,
    )

    protected fun createHarness(
        accountStore: InMemoryAccountStore = InMemoryAccountStore.readwiseLegacy("tok"),
        feedBackend: FakeFeedBackend = FakeFeedBackend(),
        laterBackend: FakeLaterBackend = FakeLaterBackend(docById = feedBackend.docById),
        booksBackend: FakeBooksBackend = FakeBooksBackend(docById = feedBackend.docById),
        assetDownloader: FakeAssetDownloader = FakeAssetDownloader(),
        backendRegistry: FakeBackendRegistry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
        ),
        initialDocs: List<ReaderDocumentEntity> = emptyList(),
        nowMs: () -> Long = { DEFAULT_TEST_NOW_MS },
        sessionTracker: ReadingSessionTracker = ReadingSessionTracker(nowMs = nowMs),
        preferences: InMemoryAppPreferences = InMemoryAppPreferences(),
        networkOnline: Boolean = true,
        customFontStore: CustomFontStore? = null,
        faviconCacheRepository: FaviconCacheRepository? = null,
    ): Harness {
        val normalizedInitialDocs = initialDocs.map { doc ->
            val inferredTab = when {
                doc.kind == DocumentKinds.BOOK -> TabSlot.BOOKS.name
                doc.location == DocumentLocations.FEED -> TabSlot.FEED.name
                else -> TabSlot.LATER.name
            }
            if (doc.tabSlot == TabSlot.LATER.name && inferredTab != TabSlot.LATER.name) {
                doc.copy(tabSlot = inferredTab)
            } else {
                doc
            }
        }
        val syncHarness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = testDispatcher,
            accountStore = accountStore,
            documentDao = InMemoryReaderDocumentDao(normalizedInitialDocs),
            outboxDao = InMemoryOutboxDao(),
            preferences = preferences,
            networkMonitor = FakeNetworkMonitor(
                NetworkState(isConnected = networkOnline, isUnmeteredWifi = networkOnline),
            ),
            assetDownloader = assetDownloader,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = backendRegistry,
            nowMs = nowMs,
            sessionTracker = sessionTracker,
            faviconCacheRepository = faviconCacheRepository,
        )
        val pageLayoutEngine = PageLayoutEngine(measurer = DeterministicTestMeasurer())

        val vm = ReaderViewModel(
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            outboxDao = syncHarness.outboxDao,
            preferences = preferences,
            documentDao = syncHarness.documentDao,
            syncCoordinator = syncHarness.syncCoordinator,
            downloadManager = syncHarness.downloadManager,
            artworkRepository = syncHarness.artworkRepository,
            sessionTracker = sessionTracker,
            pageLayoutEngine = pageLayoutEngine,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            nowMs = nowMs,
            customFontStore = customFontStore,
            networkMonitor = syncHarness.networkMonitor,
            faviconCacheRepository = faviconCacheRepository,
        )
        return Harness(
            viewModel = vm,
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            assetDownloader = assetDownloader,
            documentDao = syncHarness.documentDao,
            outboxDao = syncHarness.outboxDao,
            preferences = preferences,
            downloadManager = syncHarness.downloadManager,
            networkMonitor = syncHarness.networkMonitor,
            faviconCacheRepository = faviconCacheRepository,
        )
    }
}
