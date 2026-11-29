package com.epod.reader.data

import android.graphics.Bitmap
import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.OkHttpAssetDownloader
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testGReaderAccount
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FaviconCacheRepositoryTest {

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

    private fun articleDoc(
        id: String = "art_1",
        providerId: String = ProviderType.FEEDBIN.id,
        accountId: String = "acc_1",
        location: String = DocumentLocations.FEED,
        sourceIconUrl: String? = null,
        feedHomeUrl: String? = null,
        sourceUrl: String? = "https://example.com/$id",
        sourceName: String = "Example",
    ) = ReaderDocumentEntity(
        id = id,
        tabSlot = if (location == DocumentLocations.FEED) TabSlot.FEED.name else TabSlot.LATER.name,
        providerId = providerId,
        accountId = accountId,
        kind = DocumentKinds.ARTICLE,
        location = location,
        title = "Title $id",
        sourceName = sourceName,
        sourceUrl = sourceUrl,
        feedHomeUrl = feedHomeUrl,
        sourceIconUrl = sourceIconUrl,
    )

    @Test
    fun tier1ToTier2FallbackWithMockWebServer_ignoresBooksAndValidatesDdgGlobeFilter() = runTest {
        val tempDir = Files.createTempDirectory("fav_mws").toFile()
        val server = MockWebServer()
        try {
            server.start()
            val ddgGlobePng = makeDistinctPng(100)
            val realSitePng = makeDistinctPng(200)
            val tier1IconPng = makeDistinctPng(300)
            val probeCalls = AtomicInteger(0)

            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    return when (request.path) {
                        "/ip3/nxdomain.invalid.ico" -> {
                            probeCalls.incrementAndGet()
                            MockResponse().setResponseCode(200).setBody(Buffer().write(ddgGlobePng))
                        }
                        "/ip3/missing-globe.com.ico" -> {
                            MockResponse().setResponseCode(200).setBody(Buffer().write(ddgGlobePng))
                        }
                        "/ip3/realsite.com.ico" -> {
                            MockResponse().setResponseCode(200).setBody(Buffer().write(realSitePng))
                        }
                        "/tier1.png" -> {
                            MockResponse().setResponseCode(200).setBody(Buffer().write(tier1IconPng))
                        }
                        "/tier1-gone.png" -> {
                            MockResponse().setResponseCode(410)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val serverRootUrl = server.url("/").toString().trimEnd('/')
            val greaderAcc = AccountRecord(
                id = AccountId("gr_mws"),
                provider = ProviderType.GREADER,
                displayLabel = "MockWebServer GReader",
                serverHost = server.hostName,
                credentials = AuthCredentials.GReaderAuth(
                    preset = GReaderPreset.FRESHRSS,
                    serverBaseUrl = serverRootUrl,
                    username = "u",
                    password = "p",
                    authToken = "tok",
                ),
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(greaderAcc),
                    tabBindings = mapOf(TabSlot.FEED to greaderAcc.id),
                ),
            )

            val client = OkHttpClient.Builder()
                .addNetworkInterceptor(
                    StrictTransportGuardInterceptor(
                        isLocalCleartextOriginAllowed = accountStore::isLocalCleartextOriginAllowed,
                        allowLoopbackHttpForTest = true,
                    ),
                )
                .build()
            val downloader = OkHttpAssetDownloader(
                callFactory = client,
                ioDispatcher = Dispatchers.IO,
            )
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val decoder = deterministicDecoder()
            var now = DEFAULT_TEST_NOW_MS

            val repo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = accountStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO,
                nowMs = { now },
                ddgBaseUrl = serverRootUrl,
                bitmapDecoder = decoder,
            )

            // Books are ignored cleanly
            val book = articleDoc(id = "book_1", sourceUrl = "https://realsite.com/book")
                .copy(kind = DocumentKinds.BOOK)
            assertNull(repo.getOrLoadFavicon(book))
            assertNull(repo.peekCachedBitmap(book))

            // Tier 1 hit succeeds on same-origin GReader MockWebServer without touching DDG
            val docTier1 = articleDoc(
                id = "d_tier1",
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                sourceIconUrl = server.url("/tier1.png").toString(),
                sourceUrl = "https://realsite.com/post",
            )
            val bmp1 = repo.getOrLoadFavicon(docTier1)
            assertNotNull(bmp1)
            assertSame(bmp1, repo.peekCachedBitmap(docTier1))
            assertEquals(0, probeCalls.get())

            // Tier 1 410 Gone writes .fail and falls through to Tier 2 DDG realsite.com
            val docFallback = articleDoc(
                id = "d_fallback",
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                sourceIconUrl = server.url("/tier1-gone.png").toString(),
                sourceUrl = "https://realsite.com/another",
            )
            val bmp2 = repo.getOrLoadFavicon(docFallback)
            assertNotNull(bmp2)
            assertNotSame(bmp1, bmp2)
            assertEquals(1, probeCalls.get())
            assertEquals(sha256Hex(ddgGlobePng), prefs.getDdgDefaultFaviconSha256())
            assertEquals(now, prefs.getDdgDefaultFaviconCheckedAtMs())
            assertTrue(SafeKey.resolveChildFile(favDir, "greader:gr_mws:${server.url("/tier1-gone.png")}", ".fail").exists())
            // peekCachedBitmap hits tier2 in RAM since tier1 is knownFailedTier1Keys
            assertSame(bmp2, repo.peekCachedBitmap(docFallback))

            // DDG default globe match is rejected and writes .fail for missing-globe.com without re-probing
            val docGlobe = articleDoc(
                id = "d_globe",
                sourceUrl = "https://missing-globe.com/post",
            )
            assertNull(repo.getOrLoadFavicon(docGlobe))
            assertEquals(1, probeCalls.get())
            assertTrue(SafeKey.resolveChildFile(favDir, "ddg:missing-globe.com", ".fail").exists())
        } finally {
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun greaderLocalOriginIsolationAuthHandlingAnd401CooldownClearing() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_greader").toFile()
        try {
            val greaderAcc = AccountRecord(
                id = AccountId("gr_local"),
                provider = ProviderType.GREADER,
                displayLabel = "Local FreshRSS",
                serverHost = "192.168.1.10",
                credentials = AuthCredentials.GReaderAuth(
                    preset = GReaderPreset.FRESHRSS,
                    serverBaseUrl = "http://192.168.1.10:8080/api/greader.php",
                    username = "u",
                    password = "p",
                    authToken = "tok1",
                ),
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(greaderAcc),
                    tabBindings = mapOf(TabSlot.FEED to greaderAcc.id),
                ),
            )
            val sameOriginIcon = "http://192.168.1.10:8080/i/feed.png"
            val otherLanIcon = "http://192.168.1.99:8080/i/evil.png"
            val publicIcon = "https://icons.duckduckgo.com/ip3/stratechery.com.ico"
            val globeUrl = "https://icons.duckduckgo.com/ip3/nxdomain.invalid.ico"

            val localPng = makeDistinctPng(11)
            val ddgPng = makeDistinctPng(12)
            val globePng = makeDistinctPng(13)

            val downloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    sameOriginIcon to localPng,
                    otherLanIcon to makeDistinctPng(99),
                    publicIcon to ddgPng,
                    globeUrl to globePng,
                ),
            )
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            var now = DEFAULT_TEST_NOW_MS

            val repo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = accountStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = deterministicDecoder(),
            )

            // Cross-origin LAN icon is NEVER fetched (falls back to Tier 2 DDG)
            val evilDoc = articleDoc(
                id = "evil",
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                sourceIconUrl = otherLanIcon,
                sourceUrl = "https://stratechery.com/p1",
            )
            val ddgBmp = repo.getOrLoadFavicon(evilDoc)
            assertNotNull(ddgBmp)
            assertFalse(downloader.lastFetchIncludeAuthByUrl.containsKey(otherLanIcon))
            assertEquals(false, downloader.lastFetchIncludeAuthByUrl[publicIcon])

            // Same-origin GReader icon sends auth on Tier 1; 401 uses 60s transient cooldown (no .fail, no needsReauth)
            downloader.failDownloadStatusByUrl[sameOriginIcon] = 401
            val localDoc = articleDoc(
                id = "local_ok",
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                sourceIconUrl = sameOriginIcon,
                sourceUrl = "https://stratechery.com/p2",
            )
            // Falls back to Tier 2 (already cached ddgBmp) during Tier 1 401 cooldown!
            val fallbackDuring401 = repo.getOrLoadFavicon(localDoc)
            assertSame(ddgBmp, fallbackDuring401)
            assertEquals(true, downloader.lastFetchIncludeAuthByUrl[sameOriginIcon])
            assertTrue(accountStore.markNeedsReauthCalls.isEmpty())
            assertFalse(SafeKey.resolveChildFile(favDir, "greader:gr_local:$sameOriginIcon", ".fail").exists())
            // peekCachedBitmap hits Tier 2 RAM immediately during 60s Tier 1 transient cooldown
            assertSame(ddgBmp, repo.peekCachedBitmap(localDoc))

            // Fix 401 remotely: still blocked until cooldown expires OR clearGReaderAuthCooldowns runs
            downloader.failDownloadStatusByUrl.remove(sameOriginIcon)
            assertSame(ddgBmp, repo.getOrLoadFavicon(localDoc))

            repo.clearGReaderAuthCooldowns(greaderAcc.id)
            val recoveredLocalBmp = repo.getOrLoadFavicon(localDoc)
            assertNotNull(recoveredLocalBmp)
            assertNotSame(ddgBmp, recoveredLocalBmp)

            // Removing account prevents Tier 1 unauthenticated network probes for remaining docs
            accountStore.removeAccount(greaderAcc.id)
            val anotherLocalUrl = "http://192.168.1.10:8080/i/after_signout.png"
            downloader.binaryAssets[anotherLocalUrl] = makeDistinctPng(77)
            val postSignoutDoc = articleDoc(
                id = "after_signout",
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                sourceIconUrl = anotherLocalUrl,
                sourceUrl = "https://stratechery.com/p3",
            )
            assertSame(ddgBmp, repo.getOrLoadFavicon(postSignoutDoc))
            assertFalse(downloader.lastFetchIncludeAuthByUrl.containsKey(anotherLocalUrl))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ddgProbe_singleFlightValidatesPayloadRespectsBackoffAndPreservesValidHashOnFailure() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_probe").toFile()
        try {
            val globeUrl = "https://icons.duckduckgo.com/ip3/nxdomain.invalid.ico"
            val globePng = makeDistinctPng(501)
            val siteAPng = makeDistinctPng(502)
            val siteBPng = makeDistinctPng(503)
            val probeRequests = AtomicInteger(0)
            val probeGate = CompletableDeferred<Unit>()
            var probeResponse: () -> ByteArray = { globePng }

            val delegateDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    "https://icons.duckduckgo.com/ip3/a.com.ico" to siteAPng,
                    "https://icons.duckduckgo.com/ip3/b.com.ico" to siteBPng,
                ),
            )
            val gatingDownloader = object : AssetDownloader by delegateDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    if (url == globeUrl) {
                        probeRequests.incrementAndGet()
                        probeGate.await()
                        return probeResponse()
                    }
                    return delegateDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
                }
            }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            var now = DEFAULT_TEST_NOW_MS

            val repo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = gatingDownloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = deterministicDecoder(),
            )

            // 1. Concurrent DDG lookups share a single probe flight
            val aJob = async { repo.getOrLoadFavicon(articleDoc("a", sourceUrl = "https://a.com/1")) }
            val bJob = async { repo.getOrLoadFavicon(articleDoc("b", sourceUrl = "https://b.com/1")) }
            runCurrent()
            assertEquals(1, probeRequests.get())
            probeGate.complete(Unit)
            assertNotNull(aJob.await())
            assertNotNull(bJob.await())
            assertEquals(1, probeRequests.get())
            val storedSha = sha256Hex(globePng)
            assertEquals(storedSha, prefs.getDdgDefaultFaviconSha256())

            // 2. Advance past 30d TTL and return HTML error on probe -> 24h backoff, existing SHA-256 preserved!
            now += FaviconCacheRepository.DDG_DEFAULT_GLOBE_TTL_MS + 1_000L
            probeResponse = { "<!DOCTYPE html><html>error</html>".toByteArray(StandardCharsets.UTF_8) }
            delegateDownloader.binaryAssets["https://icons.duckduckgo.com/ip3/c.com.ico"] = siteAPng
            assertNotNull(repo.getOrLoadFavicon(articleDoc("c", sourceUrl = "https://c.com/1")))
            assertEquals(2, probeRequests.get())
            assertEquals(storedSha, prefs.getDdgDefaultFaviconSha256())

            // Within 24h backoff, probe is NOT retried, and stale SHA-256 still rejects matching globe!
            now += 60_000L
            delegateDownloader.binaryAssets["https://icons.duckduckgo.com/ip3/d.com.ico"] = globePng
            assertNull(repo.getOrLoadFavicon(articleDoc("d", sourceUrl = "https://d.com/1")))
            assertEquals(2, probeRequests.get())
            assertEquals(storedSha, prefs.getDdgDefaultFaviconSha256())

            // After 24h backoff expires and probe recovers, SHA-256 refreshes
            now += FaviconCacheRepository.INVALID_PROBE_BACKOFF_MS
            val newGlobePng = makeDistinctPng(599)
            probeResponse = { newGlobePng }
            delegateDownloader.binaryAssets["https://icons.duckduckgo.com/ip3/e.com.ico"] = siteBPng
            assertNotNull(repo.getOrLoadFavicon(articleDoc("e", sourceUrl = "https://e.com/1")))
            assertEquals(3, probeRequests.get())
            assertEquals(sha256Hex(newGlobePng), prefs.getDdgDefaultFaviconSha256())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun permanentVsTransientFailures_reconnectClearsCooldownAndSiblingFallbackWorksOffline() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_failures").toFile()
        try {
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            var now = DEFAULT_TEST_NOW_MS
            var isColorMode = false

            val url410 = "https://cdn.example.com/gone.png"
            val url503 = "https://cdn.example.com/flaky503.png"
            val url429 = "https://cdn.example.com/rate429.png"
            val urlIo = "https://cdn.example.com/io.png"
            val urlOk = "https://cdn.example.com/ok.png"
            val okPng = makeDistinctPng(701)

            val ioFailuresRemaining = AtomicInteger(1)
            val baseDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(urlOk to okPng),
                failDownloadStatusByUrl = mutableMapOf(
                    url410 to 410,
                    url503 to 503,
                ),
            )
            val customDownloader = object : AssetDownloader by baseDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    if (url == url429) {
                        throw BackendException.RateLimited(12_000L, "Slow down")
                    }
                    if (url == urlIo && ioFailuresRemaining.getAndDecrement() > 0) {
                        throw IOException("Timeout")
                    }
                    return if (url == urlIo) okPng else baseDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
                }
            }

            val repo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = customDownloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                colorModeProvider = { isColorMode },
                bitmapDecoder = deterministicDecoder(),
            )

            // 410 writes 24h .fail marker; offline, 503, 429, IOException NEVER write .fail markers
            assertNull(repo.getOrLoadFavicon(articleDoc("d410", sourceIconUrl = url410, sourceUrl = null)))
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$url410", ".fail").exists())

            assertNull(repo.getOrLoadFavicon(articleDoc("d503", sourceIconUrl = url503, sourceUrl = null)))
            assertNull(repo.getOrLoadFavicon(articleDoc("d429", sourceIconUrl = url429, sourceUrl = null)))
            assertNull(repo.getOrLoadFavicon(articleDoc("dio", sourceIconUrl = urlIo, sourceUrl = null)))
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$url503", ".fail").exists())
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$url429", ".fail").exists())
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$urlIo", ".fail").exists())

            // Offline reconnect edge clears 60s transient cooldown immediately
            net.setState(isConnected = false)
            assertNull(repo.getOrLoadFavicon(articleDoc("dio2", sourceIconUrl = urlIo, sourceUrl = null)))
            net.setState(isConnected = true)
            assertNotNull(repo.getOrLoadFavicon(articleDoc("dio3", sourceIconUrl = urlIo, sourceUrl = null)))

            // .fail marker expires after 24h and retries cleanly
            baseDownloader.failDownloadStatusByUrl.remove(url410)
            baseDownloader.binaryAssets[url410] = okPng
            assertNull(repo.getOrLoadFavicon(articleDoc("d410_cached_fail", sourceIconUrl = url410, sourceUrl = null)))
            now += FaviconCacheRepository.FAILURE_MARKER_TTL_MS
            assertNotNull(repo.getOrLoadFavicon(articleDoc("d410_expired_fail", sourceIconUrl = url410, sourceUrl = null)))

            // Offline sibling fallback: cache in E-Ink mode (.mono.png), switch to Color mode offline -> serves sibling without writing .color_icon.png or RAM!
            val okDoc = articleDoc("dok", sourceIconUrl = urlOk, sourceUrl = null)
            val monoBmp = repo.getOrLoadFavicon(okDoc)
            assertNotNull(monoBmp)
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$urlOk", ".mono.png").exists())

            isColorMode = true
            net.setState(isConnected = false)
            val fallbackColorBmp = repo.getOrLoadFavicon(okDoc)
            assertNotNull(fallbackColorBmp)
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$urlOk", ".color_icon.png").exists())
            // Did not pollute active mode RAM cache
            assertNull(repo.peekCachedBitmap(okDoc))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cancellationIsolation_clearCacheGenerationAndDiskLruEvictionAndEpochPruning() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_conc").toFile()
        val qcScope = CoroutineScope(ioDispatcher + SupervisorJob())
        try {
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            var now = DEFAULT_TEST_NOW_MS

            val iconUrl = "https://cdn.example.com/slow.png"
            val slowPng = makeDistinctPng(801)
            val fetchStarted = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            val fetchCount = AtomicInteger(0)

            val blockingDownloader = object : AssetDownloader by FakeAssetDownloader() {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    if (url == iconUrl) {
                        fetchCount.incrementAndGet()
                        fetchStarted.complete(Unit)
                        allowFinish.await()
                        return slowPng
                    }
                    throw BackendException.PermanentProtocol(404, "Missing: $url")
                }
            }

            val repo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = blockingDownloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = deterministicDecoder(),
            )

            // 1. Two waiters share one flight; cancelling waiter 1 does NOT cancel waiter 2
            val docSlow = articleDoc("slow", sourceIconUrl = iconUrl, sourceUrl = null)
            val waiter1 = launch { repo.getOrLoadFavicon(docSlow) }
            val waiter2 = async { repo.getOrLoadFavicon(docSlow) }
            runCurrent()
            fetchStarted.await()
            waiter1.cancel()
            runCurrent()
            allowFinish.complete(Unit)
            val result2 = waiter2.await()
            assertNotNull(result2)
            assertEquals(1, fetchCount.get())

            // Immediate cancellation right after start does not leak inFlight
            val quickCancelUrl = "https://cdn.example.com/quick_cancel.png"
            val qcGate = CompletableDeferred<Unit>()
            val qcDownloader = object : AssetDownloader by FakeAssetDownloader() {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    qcGate.await()
                    return slowPng
                }
            }
            val repoQc = FaviconCacheRepository(
                faviconsDir = File(tempDir, "fav_qc").apply { mkdirs() },
                assetDownloader = qcDownloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = qcScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = deterministicDecoder(),
            )
            val docQc = articleDoc("qc", sourceIconUrl = quickCancelUrl, sourceUrl = null)
            val qcJob = launch { repoQc.getOrLoadFavicon(docQc) }
            runCurrent()
            qcJob.cancel()
            qcGate.complete(Unit)
            advanceUntilIdle()
            assertNotNull(repoQc.peekCachedBitmap(docQc))

            // 2. clearCache increments cacheGeneration and blocks in-flight resurrection
            val resGate = CompletableDeferred<Unit>()
            val resStarted = CompletableDeferred<Unit>()
            val resUrl = "https://cdn.example.com/resurrect.png"
            val resRepo = FaviconCacheRepository(
                faviconsDir = File(tempDir, "fav_res").apply { mkdirs() },
                assetDownloader = object : AssetDownloader by FakeAssetDownloader() {
                    override suspend fun fetchRawBytes(
                        url: String,
                        maxBytes: Int,
                        account: AccountRecord?,
                        includeAccountAuthIfSameOrigin: Boolean,
                    ): ByteArray {
                        resStarted.complete(Unit)
                        resGate.await()
                        return slowPng
                    }
                },
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = deterministicDecoder(),
            )
            val docRes = articleDoc("res", sourceIconUrl = resUrl, sourceUrl = null)
            val initialVer = resRepo.cacheVersionFlow.value
            val resJob = async { resRepo.getOrLoadFavicon(docRes) }
            runCurrent()
            resStarted.await()
            resRepo.clearCache()
            resGate.complete(Unit)
            assertNull(resJob.await())
            assertNull(resRepo.peekCachedBitmap(docRes))
            assertFalse(File(tempDir, "fav_res").listFiles().orEmpty().any { it.isFile })
            assertTrue(resRepo.cacheVersionFlow.value > initialVer)

            // 3. Disk LRU cap <= 1,000 files & preserveEpochAfter under frozen nowMs
            val lruDir = File(tempDir, "fav_lru").apply { mkdirs() }
            val assets = HashMap<String, ByteArray>()
            val lruDocs = ArrayList<ReaderDocumentEntity>(1005)
            for (i in 0 until 1005) {
                val u = "https://cdn.example.com/lru_$i.png"
                assets[u] = makeDistinctPng(1000 + i)
                lruDocs.add(articleDoc("lru_$i", sourceIconUrl = u, sourceUrl = null))
            }
            val lruRepo = FaviconCacheRepository(
                faviconsDir = lruDir,
                assetDownloader = FakeAssetDownloader(binaryAssets = assets),
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now }, // frozen clock!
                bitmapDecoder = deterministicDecoder(),
            )
            for (i in 0 until 1005) {
                if (i == 1000) {
                    // Snapshot writeEpoch at 1,000 before remaining 5 writes under frozen nowMs
                    val snapEpoch = lruRepo.currentWriteEpoch()
                    for (j in 1000 until 1005) {
                        assertNotNull(lruRepo.getOrLoadFavicon(lruDocs[j]))
                    }
                    val activeFiles = lruDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") }
                    assertEquals(FaviconCacheRepository.MAX_FAVICON_DISK_FILES, activeFiles.size)
                    // Keep only lru_500 via activeSafeStems; lru_1000..1004 survive via preserveEpochAfter!
                    val keepStem = setOf(SafeKey.toSafeFileStem("url:https://cdn.example.com/lru_500.png"))
                    lruRepo.pruneOrphanedFavicons(activeSafeStems = keepStem, preserveEpochAfter = snapEpoch)
                    val postPruneFiles = lruDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") }
                    assertEquals(6, postPruneFiles.size)
                    assertNotNull(lruRepo.peekCachedBitmap(lruDocs[500]))
                    assertNotNull(lruRepo.peekCachedBitmap(lruDocs[1004]))
                    assertNull(lruRepo.peekCachedBitmap(lruDocs[10]))
                    break
                }
                assertNotNull(lruRepo.getOrLoadFavicon(lruDocs[i]))
            }
        } finally {
            qcScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
