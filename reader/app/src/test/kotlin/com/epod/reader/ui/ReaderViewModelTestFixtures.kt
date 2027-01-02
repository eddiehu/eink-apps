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
import com.epod.eink.ui.font.buildMinimalSfnt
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
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.SessionCheckpointStore
import com.epod.reader.data.prefs.SharedPrefsAppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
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
import com.epod.reader.testutil.InMemoryFeedDirectoryDao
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
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder


@OptIn(ExperimentalCoroutinesApi::class)
abstract class ReaderViewModelTestBase {

    @get:Rule
    val tempFolder = TemporaryFolder()

    protected val testDispatcher = StandardTestDispatcher()
    protected lateinit var tempDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempDir = tempFolder.newFolder("reader_vm_test")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected fun buildMinimalSfntBytes(familyName: String): ByteArray =
        buildMinimalSfnt(family1 = familyName, subfamily2 = "Regular", usWeightClass = 400)

    protected fun buildMinimalEpubBytes(): ByteArray =
        ReaderTestFixtures.minimalEpubBytes(
            title = "Offline Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Downloaded cleanly.</p></body></html>"),
            includeNav = false,
        )

    internal data class Harness(
        val viewModel: ReaderViewModel,
        val accountStore: InMemoryAccountStore,
        val feedBackend: FakeFeedBackend,
        val laterBackend: FakeLaterBackend,
        val booksBackend: FakeBooksBackend,
        val assetDownloader: FakeAssetDownloader,
        val documentDao: InMemoryReaderDocumentDao,
        val outboxDao: InMemoryOutboxDao,
        val feedDirectoryDao: InMemoryFeedDirectoryDao = InMemoryFeedDirectoryDao(),
        val preferences: InMemoryAppPreferences,
        val downloadManager: ContentDownloadManager,
        val networkMonitor: FakeNetworkMonitor,
        val faviconCacheRepository: FaviconCacheRepository? = null,
        val syncHarness: TestSyncHarness? = null,
    )

    internal fun createHarness(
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
        viewModelPreferences: AppPreferences = preferences,
        networkOnline: Boolean = true,
        customFontStore: CustomFontStore? = null,
        faviconCacheRepository: FaviconCacheRepository? = null,
        documentDaoOverride: InMemoryReaderDocumentDao? = null,
        feedDirectoryDaoOverride: InMemoryFeedDirectoryDao? = null,
        xrayCredentialStoreProvider: (() -> AndroidXRayCredentialStore?)? = null,
        xrayIndexRepositoryProvider: (() -> XRayIndexRepository?)? = null,
        ioDispatcher: CoroutineDispatcher = testDispatcher,
        defaultDispatcher: CoroutineDispatcher = testDispatcher,
        measurer: ParagraphMeasurer = DeterministicTestMeasurer(),
        downloadManagerOverride: ((TestSyncHarness) -> ContentDownloadManager)? = null,
        isCoreReadyFlow: StateFlow<Boolean> = MutableStateFlow(true),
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
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = documentDaoOverride ?: InMemoryReaderDocumentDao(normalizedInitialDocs),
            outboxDao = InMemoryOutboxDao(),
            feedDirectoryDao = feedDirectoryDaoOverride ?: InMemoryFeedDirectoryDao(),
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
        val vm = syncHarness.createReaderViewModel(
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher,
            preferences = viewModelPreferences,
            measurer = measurer,
            customFontStore = customFontStore,
            faviconCacheRepository = faviconCacheRepository,
            downloadManager = downloadManagerOverride?.invoke(syncHarness) ?: syncHarness.downloadManager,
            isCoreReadyFlow = isCoreReadyFlow,
            xrayCredentialStoreProvider = xrayCredentialStoreProvider,
            xrayIndexRepositoryProvider = xrayIndexRepositoryProvider,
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
            feedDirectoryDao = syncHarness.feedDirectoryDao,
            preferences = preferences,
            downloadManager = syncHarness.downloadManager,
            networkMonitor = syncHarness.networkMonitor,
            faviconCacheRepository = faviconCacheRepository,
            syncHarness = syncHarness,
        )
    }
}

internal fun TestSyncHarness.createReaderViewModel(
    ioDispatcher: CoroutineDispatcher,
    defaultDispatcher: CoroutineDispatcher = ioDispatcher,
    preferences: AppPreferences = this.preferences,
    measurer: ParagraphMeasurer = DeterministicTestMeasurer(),
    customFontStore: CustomFontStore? = null,
    faviconCacheRepository: FaviconCacheRepository? = this.faviconCacheRepository,
    downloadManager: ContentDownloadManager = this.downloadManager,
    sessionTracker: ReadingSessionTracker = this.sessionTracker,
    isCoreReadyFlow: StateFlow<Boolean> = MutableStateFlow(true),
    networkMonitor: FakeNetworkMonitor = this.networkMonitor,
    xrayCredentialStoreProvider: (() -> AndroidXRayCredentialStore?)? = null,
    xrayIndexRepositoryProvider: (() -> XRayIndexRepository?)? = null,
): ReaderViewModel = ReaderViewModel(
    accountStore = accountStore,
    backendRegistry = backendRegistry,
    outboxDao = outboxDao,
    preferences = preferences,
    documentDao = documentDao,
    syncCoordinator = syncCoordinator,
    downloadManager = downloadManager,
    artworkRepository = artworkRepository,
    sessionTracker = sessionTracker,
    pageLayoutEngine = PageLayoutEngine(measurer = measurer),
    ioDispatcher = ioDispatcher,
    defaultDispatcher = defaultDispatcher,
    nowMs = nowMs,
    customFontStore = customFontStore,
    networkMonitor = networkMonitor,
    faviconCacheRepository = faviconCacheRepository,
    isCoreReadyFlow = isCoreReadyFlow,
    xrayCredentialStoreProvider = xrayCredentialStoreProvider,
    xrayIndexRepositoryProvider = xrayIndexRepositoryProvider,
    feedDirectoryDao = feedDirectoryDao,
)

internal class ProgressiveGateDispatcher(
    private val delegate: CoroutineDispatcher,
) : CoroutineDispatcher() {
    private val lock = Any()
    private val pending = ArrayDeque<Runnable>()
    private var pausePredicate: (() -> Boolean)? = null

    fun armForNextPartial(
        previousPartial: PaginatedDocument?,
        paginatedProvider: () -> PaginatedDocument?,
    ) {
        val toFlush = synchronized(lock) {
            pausePredicate = {
                val cur = paginatedProvider()
                cur != null && cur !== previousPartial && !cur.isComplete
            }
            val list = pending.toList()
            pending.clear()
            list
        }
        for (r in toFlush) {
            delegate.dispatch(kotlin.coroutines.EmptyCoroutineContext, r)
        }
    }

    fun releaseAll() {
        val toFlush = synchronized(lock) {
            pausePredicate = null
            val list = pending.toList()
            pending.clear()
            list
        }
        for (r in toFlush) {
            delegate.dispatch(kotlin.coroutines.EmptyCoroutineContext, r)
        }
    }

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        val held = synchronized(lock) {
            val pred = pausePredicate
            if (pred != null && pred()) {
                pending.addLast(block)
                true
            } else {
                false
            }
        }
        if (!held) {
            delegate.dispatch(context, block)
        }
    }
}

internal fun ReaderViewModelTestBase.createProgressiveVm(
    initialDocs: List<ReaderDocumentEntity>,
    nowMs: () -> Long,
    gateDispatcher: ProgressiveGateDispatcher,
    booksBackend: FakeBooksBackend = FakeBooksBackend(),
    sessionTracker: ReadingSessionTracker = ReadingSessionTracker(nowMs = nowMs),
): Triple<ReaderViewModel, InMemoryReaderDocumentDao, InMemoryAppPreferences> {
    val harness = createHarness(
        initialDocs = initialDocs,
        booksBackend = booksBackend,
        nowMs = nowMs,
        sessionTracker = sessionTracker,
        defaultDispatcher = gateDispatcher,
    )
    return Triple(harness.viewModel, harness.documentDao, harness.preferences)
}
