package com.epod.reader.ui

import android.graphics.Bitmap
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.FaviconCacheRepository
import com.epod.reader.data.FaviconImageTranscoder
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.ui.components.EInkFormatters
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFaviconTest : ReaderViewModelTestBase() {

    private fun allocateTestBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private fun makeDistinctPng(seed: Int, width: Int = 32, height: Int = 32): ByteArray {
        val base = ReaderTestFixtures.makeValidPngHeader(width, height)
        return base + byteArrayOf(
            (seed ushr 24).toByte(),
            (seed ushr 16).toByte(),
            (seed ushr 8).toByte(),
            seed.toByte(),
        )
    }

    private fun deterministicDecoder(): (ByteArray, Boolean) -> Bitmap? {
        val cache = ConcurrentHashMap<String, Bitmap>()
        return { bytes, colorMode ->
            if (!FaviconImageTranscoder.isLikelySupportedPayload(bytes)) {
                null
            } else {
                val key = "${sha256Hex(bytes)}:$colorMode"
                cache.getOrPut(key) { allocateTestBitmap() }
            }
        }
    }

    private class CountingAssetDownloader(
        private val delegate: FakeAssetDownloader = FakeAssetDownloader(),
    ) : AssetDownloader by delegate {
        val rawFetchCounts = ConcurrentHashMap<String, AtomicInteger>()
        val binaryAssets: MutableMap<String, ByteArray> get() = delegate.binaryAssets

        fun fake(): FakeAssetDownloader = delegate

        override suspend fun fetchRawBytes(
            url: String,
            maxBytes: Int,
            account: AccountRecord?,
            includeAccountAuthIfSameOrigin: Boolean,
        ): ByteArray {
            rawFetchCounts.computeIfAbsent(url) { AtomicInteger(0) }.incrementAndGet()
            return delegate.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
        }
    }

    private fun TestScope.createFaviconRepo(
        accountStore: InMemoryAccountStore = InMemoryAccountStore.readwiseLegacy("tok"),
        preferences: InMemoryAppPreferences = InMemoryAppPreferences(),
        assetDownloader: AssetDownloader = FakeAssetDownloader(),
        networkOnline: Boolean = true,
    ): FaviconCacheRepository {
        val faviconsDir = File(tempDir, "files/favicons").apply { mkdirs() }
        return FaviconCacheRepository(
            faviconsDir = faviconsDir,
            assetDownloader = assetDownloader,
            accountStore = accountStore,
            appPreferences = preferences,
            networkMonitor = FakeNetworkMonitor(
                NetworkState(isConnected = networkOnline, isUnmeteredWifi = networkOnline),
            ),
            scope = backgroundScope,
            ioDispatcher = testDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS },
            colorModeProvider = { preferences.nonEInkModeFlow.value },
            bitmapDecoder = deterministicDecoder(),
        )
    }

    private fun articleDoc(
        id: String,
        location: String = DocumentLocations.FEED,
        sourceIconUrl: String? = null,
        feedHomeUrl: String? = null,
        sourceUrl: String? = "https://example.com/$id",
        sourceName: String = "Example",
    ) = ReaderDocumentEntity(
        id = id,
        tabSlot = if (location == DocumentLocations.FEED) TabSlot.FEED.name else TabSlot.LATER.name,
        providerId = ProviderType.FEEDBIN.id,
        accountId = "acc_1",
        kind = DocumentKinds.ARTICLE,
        location = location,
        title = "Title $id",
        sourceName = sourceName,
        sourceUrl = sourceUrl,
        feedHomeUrl = feedHomeUrl,
        sourceIconUrl = sourceIconUrl,
    )

    @Test
    fun peekCachedFavicon_hitsRamSynchronously_ignoresBooks_andCacheVersionFlowDrivesUiState() =
        runTest(testDispatcher) {
            val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
            val preferences = InMemoryAppPreferences()
            val assetDownloader = CountingAssetDownloader()
            val iconUrl = "https://cdn.example.org/icon.png"
            assetDownloader.binaryAssets[iconUrl] = makeDistinctPng(101)

            val repo = createFaviconRepo(
                accountStore = accountStore,
                preferences = preferences,
                assetDownloader = assetDownloader,
            )
            val article = articleDoc(id = "art_1", sourceIconUrl = iconUrl)
            val book = ReaderDocumentEntity(
                id = "book_1",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "Book",
                sourceIconUrl = iconUrl,
                sourceUrl = "https://cdn.example.org/book",
            )
            val harness = createHarness(
                accountStore = accountStore,
                preferences = preferences,
                assetDownloader = assetDownloader.fake(),
                initialDocs = listOf(article, book),
                faviconCacheRepository = repo,
            )
            advanceUntilIdle()

            assertEquals(0, harness.viewModel.uiState.value.faviconCacheVersion)
            assertNull(harness.viewModel.peekCachedFavicon(article))
            assertNull(harness.viewModel.peekCachedFavicon(book))

            val loaded = harness.viewModel.loadFaviconBitmap(article)
            advanceUntilIdle()

            assertNotNull(loaded)
            assertFalse(loaded!!.needsLightPlateOnDark)
            assertEquals(1, assetDownloader.rawFetchCounts[iconUrl]?.get() ?: 0)
            assertEquals(1, harness.viewModel.uiState.value.faviconCacheVersion)

            // Subsequent peek returns the exact RAM FaviconBitmap with zero network or disk I/O
            assetDownloader.binaryAssets.clear()
            val peeked = harness.viewModel.peekCachedFavicon(article)
            assertSame(loaded, peeked)
            assertEquals(1, assetDownloader.rawFetchCounts[iconUrl]?.get() ?: 0)

            // Books are always ignored
            assertNull(harness.viewModel.loadFaviconBitmap(book))
            assertNull(harness.viewModel.peekCachedFavicon(book))
            assertEquals(1, assetDownloader.rawFetchCounts[iconUrl]?.get() ?: 0)
        }

    @Test
    fun loadFaviconsForPage_deduplicatesSharedBatchKeys_andExcludesBooks() =
        runTest(testDispatcher) {
            val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
            val preferences = InMemoryAppPreferences()
            val assetDownloader = CountingAssetDownloader()
            val sharedUrl = "https://shared.example.org/favicon.png"
            val otherUrl = "https://other.example.org/favicon.png"
            assetDownloader.binaryAssets[sharedUrl] = makeDistinctPng(201)
            assetDownloader.binaryAssets[otherUrl] = makeDistinctPng(202)

            val repo = createFaviconRepo(
                accountStore = accountStore,
                preferences = preferences,
                assetDownloader = assetDownloader,
            )
            val harness = createHarness(
                accountStore = accountStore,
                preferences = preferences,
                assetDownloader = assetDownloader.fake(),
                faviconCacheRepository = repo,
            )
            advanceUntilIdle()

            val docA = articleDoc(
                id = "a1",
                sourceIconUrl = sharedUrl,
                feedHomeUrl = "https://shared.example.org",
            )
            val docB = articleDoc(
                id = "a2",
                sourceIconUrl = sharedUrl,
                feedHomeUrl = "https://shared.example.org",
                sourceUrl = "https://shared.example.org/second-post",
            )
            val docC = articleDoc(
                id = "a3",
                sourceIconUrl = otherUrl,
                feedHomeUrl = "https://other.example.org",
            )
            val book = ReaderDocumentEntity(
                id = "b1",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "Book",
                sourceIconUrl = otherUrl,
            )

            val pageResult = harness.viewModel.loadFaviconsForPage(listOf(docA, docB, docC, book))
            advanceUntilIdle()

            assertEquals(setOf("a1", "a2", "a3"), pageResult.keys)
            assertFalse("b1" in pageResult)
            assertNotNull(pageResult["a1"])
            assertSame(pageResult["a1"], pageResult["a2"])
            assertNotNull(pageResult["a3"])
            assertEquals(1, assetDownloader.rawFetchCounts[sharedUrl]?.get() ?: 0)
            assertEquals(1, assetDownloader.rawFetchCounts[otherUrl]?.get() ?: 0)
        }

    @Test
    fun devSettings_storageStatsAndClearUnpinnedCache_updatesFaviconBytesCleanly() =
        runTest(testDispatcher) {
            val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
            val preferences = InMemoryAppPreferences()
            val assetDownloader = FakeAssetDownloader()
            val feedIconUrl = "https://feed-only.example.org/icon.png"
            val laterIconUrl = "https://later-pinned.example.org/icon.png"
            assetDownloader.binaryAssets[feedIconUrl] = makeDistinctPng(301)
            assetDownloader.binaryAssets[laterIconUrl] = makeDistinctPng(302)

            val feedArticle = articleDoc(
                id = "feed_1",
                location = DocumentLocations.FEED,
                sourceIconUrl = feedIconUrl,
                feedHomeUrl = "https://feed-only.example.org",
            )
            val laterArticle = articleDoc(
                id = "later_1",
                location = DocumentLocations.LATER,
                sourceIconUrl = laterIconUrl,
                feedHomeUrl = "https://later-pinned.example.org",
            )

            val repo = createFaviconRepo(
                accountStore = accountStore,
                preferences = preferences,
                assetDownloader = assetDownloader,
            )
            val harness = createHarness(
                accountStore = accountStore,
                preferences = preferences,
                assetDownloader = assetDownloader,
                initialDocs = listOf(feedArticle, laterArticle),
                faviconCacheRepository = repo,
            )
            advanceUntilIdle()

            assertNotNull(harness.viewModel.loadFaviconBitmap(feedArticle))
            assertNotNull(harness.viewModel.loadFaviconBitmap(laterArticle))

            harness.viewModel.refreshStorageStats()
            advanceUntilIdle()
            val statsBefore = harness.viewModel.uiState.value.storageStats
            assertTrue(statsBefore.faviconBytes > 0L)
            assertTrue(EInkFormatters.formatStorageSummary(statsBefore).contains("icons"))

            // Clearing unpinned cache prunes Feed/Archive icons while preserving pinned Later icons
            harness.viewModel.clearUnpinnedCache()
            advanceUntilIdle()
            val statsAfter = harness.viewModel.uiState.value.storageStats
            assertTrue(statsAfter.faviconBytes in 1L until statsBefore.faviconBytes)
            assertNull(harness.viewModel.peekCachedFavicon(feedArticle))
            assertNotNull(harness.viewModel.peekCachedFavicon(laterArticle))

            // Removing the pinned Later document and clearing unpinned cache drains faviconBytes to 0
            harness.documentDao.deleteByIdsBatch(listOf(laterArticle.id))
            harness.viewModel.clearUnpinnedCache()
            advanceUntilIdle()
            val statsFinal = harness.viewModel.uiState.value.storageStats
            assertEquals(0L, statsFinal.faviconBytes)
            assertFalse(EInkFormatters.formatStorageSummary(statsFinal).contains("icons"))
        }
}
