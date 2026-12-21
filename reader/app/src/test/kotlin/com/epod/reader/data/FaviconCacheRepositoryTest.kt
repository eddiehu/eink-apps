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
import com.epod.eink.testutil.FakeNetworkMonitor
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
    fun tier1ToTier2FallbackWithMockWebServer_ignoresBooksAndValidatesGoogleGlobeFilter() = runTest {
        val tempDir = Files.createTempDirectory("fav_mws").toFile()
        val server = MockWebServer()
        var client: OkHttpClient? = null
        try {
            server.start()
            val googleGlobePng = makeDistinctPng(100)
            val realSitePng = makeDistinctPng(200)
            val tier1IconPng = makeDistinctPng(300)
            val probeCalls = AtomicInteger(0)

            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    return when (request.path) {
                        "/s2/favicons?domain=nxdomain.invalid&sz=64" -> {
                            probeCalls.incrementAndGet()
                            MockResponse().setResponseCode(200).setBody(Buffer().write(googleGlobePng))
                        }
                        "/s2/favicons?domain=missing-globe.com&sz=64" -> {
                            MockResponse().setResponseCode(200).setBody(Buffer().write(googleGlobePng))
                        }
                        "/s2/favicons?domain=realsite.com&sz=64" -> {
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

            val okClient = OkHttpClient.Builder()
                .addNetworkInterceptor(
                    StrictTransportGuardInterceptor(
                        isLocalCleartextOriginAllowed = accountStore::isLocalCleartextOriginAllowed,
                        allowLoopbackHttpForTest = true,
                    ),
                )
                .build()
            client = okClient
            val downloader = OkHttpAssetDownloader(
                callFactory = okClient,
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
                googleFaviconBaseUrl = serverRootUrl,
                bitmapDecoder = decoder,
            )

            // Books are ignored cleanly
            val book = articleDoc(id = "book_1", sourceUrl = "https://realsite.com/book")
                .copy(kind = DocumentKinds.BOOK)
            assertNull(repo.getOrLoadFavicon(book))
            assertNull(repo.peekCachedBitmap(book))

            // Tier 1 hit succeeds on same-origin GReader MockWebServer without touching Google Favicons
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

            // Tier 1 410 Gone writes .fail and falls through to Tier 2 Google Favicons realsite.com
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
            assertEquals(sha256Hex(googleGlobePng), prefs.getGoogleDefaultFaviconSha256())
            assertEquals(now, prefs.getGoogleDefaultFaviconCheckedAtMs())
            assertTrue(SafeKey.resolveChildFile(favDir, "greader:gr_mws:${server.url("/tier1-gone.png")}", ".fail").exists())
            // peekCachedBitmap hits tier2 in RAM since tier1 is knownFailedTier1Keys
            assertSame(bmp2, repo.peekCachedBitmap(docFallback))

            // Google default globe match is rejected and writes .fail for missing-globe.com without re-probing
            val docGlobe = articleDoc(
                id = "d_globe",
                sourceUrl = "https://missing-globe.com/post",
            )
            assertNull(repo.getOrLoadFavicon(docGlobe))
            assertEquals(1, probeCalls.get())
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:missing-globe.com", ".fail").exists())
        } finally {
            client?.dispatcher?.executorService?.shutdown()
            client?.connectionPool?.evictAll()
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
            val publicIcon = "https://www.google.com/s2/favicons?domain=stratechery.com&sz=64"
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"

            val localPng = makeDistinctPng(11)
            val googlePng = makeDistinctPng(12)
            val globePng = makeDistinctPng(13)

            val downloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    sameOriginIcon to localPng,
                    otherLanIcon to makeDistinctPng(99),
                    publicIcon to googlePng,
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

            // Cross-origin LAN icon is NEVER fetched (falls back to Tier 2 Google)
            val evilDoc = articleDoc(
                id = "evil",
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                sourceIconUrl = otherLanIcon,
                sourceUrl = "https://stratechery.com/p1",
            )
            val googleBmp = repo.getOrLoadFavicon(evilDoc)
            assertNotNull(googleBmp)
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
            // Falls back to Tier 2 (already cached googleBmp) during Tier 1 401 cooldown!
            val fallbackDuring401 = repo.getOrLoadFavicon(localDoc)
            assertSame(googleBmp, fallbackDuring401)
            assertEquals(true, downloader.lastFetchIncludeAuthByUrl[sameOriginIcon])
            assertTrue(accountStore.markNeedsReauthCalls.isEmpty())
            assertFalse(SafeKey.resolveChildFile(favDir, "greader:gr_local:$sameOriginIcon", ".fail").exists())
            // peekCachedBitmap hits Tier 2 RAM immediately during 60s Tier 1 transient cooldown
            assertSame(googleBmp, repo.peekCachedBitmap(localDoc))

            // Fix 401 remotely: still blocked until cooldown expires OR clearGReaderAuthCooldowns runs
            downloader.failDownloadStatusByUrl.remove(sameOriginIcon)
            assertSame(googleBmp, repo.getOrLoadFavicon(localDoc))

            repo.clearGReaderAuthCooldowns(greaderAcc.id)
            val recoveredLocalBmp = repo.getOrLoadFavicon(localDoc)
            assertNotNull(recoveredLocalBmp)
            assertNotSame(googleBmp, recoveredLocalBmp)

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
            assertSame(googleBmp, repo.getOrLoadFavicon(postSignoutDoc))
            assertFalse(downloader.lastFetchIncludeAuthByUrl.containsKey(anotherLocalUrl))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun googleProbe_singleFlightValidatesPayloadRespectsBackoffAndPreservesValidHashOnFailure() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_probe").toFile()
        try {
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"
            val globePng = makeDistinctPng(501)
            val siteAPng = makeDistinctPng(502)
            val siteBPng = makeDistinctPng(503)
            val probeRequests = AtomicInteger(0)
            val probeGate = CompletableDeferred<Unit>()
            var probeResponse: () -> ByteArray = { globePng }

            val delegateDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    "https://www.google.com/s2/favicons?domain=a.com&sz=64" to siteAPng,
                    "https://www.google.com/s2/favicons?domain=b.com&sz=64" to siteBPng,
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

            // 1. Concurrent Google lookups share a single probe flight
            val aJob = async { repo.getOrLoadFavicon(articleDoc("a", sourceUrl = "https://a.com/1")) }
            val bJob = async { repo.getOrLoadFavicon(articleDoc("b", sourceUrl = "https://b.com/1")) }
            runCurrent()
            assertEquals(1, probeRequests.get())
            probeGate.complete(Unit)
            assertNotNull(aJob.await())
            assertNotNull(bJob.await())
            assertEquals(1, probeRequests.get())
            val storedSha = sha256Hex(globePng)
            assertEquals(storedSha, prefs.getGoogleDefaultFaviconSha256())

            // 2. Advance past 30d TTL and return HTML error on probe -> 24h backoff, existing SHA-256 preserved!
            now += FaviconCacheRepository.GOOGLE_DEFAULT_GLOBE_TTL_MS + 1_000L
            probeResponse = { "<!DOCTYPE html><html>error</html>".toByteArray(StandardCharsets.UTF_8) }
            delegateDownloader.binaryAssets["https://www.google.com/s2/favicons?domain=c.com&sz=64"] = siteAPng
            assertNotNull(repo.getOrLoadFavicon(articleDoc("c", sourceUrl = "https://c.com/1")))
            assertEquals(2, probeRequests.get())
            assertEquals(storedSha, prefs.getGoogleDefaultFaviconSha256())

            // Within 24h backoff, probe is NOT retried, and stale SHA-256 still rejects matching globe!
            now += 60_000L
            delegateDownloader.binaryAssets["https://www.google.com/s2/favicons?domain=d.com&sz=64"] = globePng
            assertNull(repo.getOrLoadFavicon(articleDoc("d", sourceUrl = "https://d.com/1")))
            assertEquals(2, probeRequests.get())
            assertEquals(storedSha, prefs.getGoogleDefaultFaviconSha256())

            // After 24h backoff expires and probe recovers, SHA-256 refreshes
            now += FaviconCacheRepository.INVALID_PROBE_BACKOFF_MS
            val newGlobePng = makeDistinctPng(599)
            probeResponse = { newGlobePng }
            delegateDownloader.binaryAssets["https://www.google.com/s2/favicons?domain=e.com&sz=64"] = siteBPng
            assertNotNull(repo.getOrLoadFavicon(articleDoc("e", sourceUrl = "https://e.com/1")))
            assertEquals(3, probeRequests.get())
            assertEquals(sha256Hex(newGlobePng), prefs.getGoogleDefaultFaviconSha256())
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

            // Reverse offline sibling fallback: cache in Color mode (.color_icon.png), switch to E-Ink offline -> transcodes to mono over #FFFFFF before decode
            val urlColorFirst = "https://cdn.example.com/color_first.png"
            val colorFirstRaw = makeDistinctPng(702)
            val transcodedMonoSentinel = makeDistinctPng(703)
            var repo2ColorMode = true
            val monoTranscodeSiblingCalls = AtomicInteger(0)
            var decodedBytesInMonoFallback: ByteArray? = null
            baseDownloader.binaryAssets[urlColorFirst] = colorFirstRaw
            net.setState(isConnected = true)
            val repo2 = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = customDownloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                colorModeProvider = { repo2ColorMode },
                faviconTranscoder = { raw, color ->
                    if (!color && raw.contentEquals(colorFirstRaw)) {
                        monoTranscodeSiblingCalls.incrementAndGet()
                        transcodedMonoSentinel
                    } else {
                        FaviconImageTranscoder.transcodeToFaviconPng(raw, color)
                    }
                },
                bitmapDecoder = { bytes, color ->
                    if (!color) {
                        decodedBytesInMonoFallback = bytes
                    }
                    allocateTestBitmap()
                },
            )
            val colorDoc = articleDoc("dcolor", sourceIconUrl = urlColorFirst, sourceUrl = null)
            assertNotNull(repo2.getOrLoadFavicon(colorDoc))
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$urlColorFirst", ".color_icon.png").exists())

            repo2ColorMode = false
            net.setState(isConnected = false)
            val offlineMonoFromColor = repo2.getOrLoadFavicon(colorDoc)
            assertNotNull(offlineMonoFromColor)
            assertFalse(offlineMonoFromColor!!.needsLightPlateOnDark)
            assertEquals(1, monoTranscodeSiblingCalls.get())
            assertTrue(decodedBytesInMonoFallback.contentEquals(transcodedMonoSentinel))
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$urlColorFirst", ".mono.png").exists())
            assertNull(repo2.peekCachedBitmap(colorDoc))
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
            val quickCancelFailUrl = "https://cdn.example.com/quick_cancel_fail.png"
            val qcGate = CompletableDeferred<Unit>()
            val qcFailGate = CompletableDeferred<Unit>()
            val qcFailFetchCount = AtomicInteger(0)
            val qcDownloader = object : AssetDownloader by FakeAssetDownloader() {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    if (url == quickCancelFailUrl) {
                        val attempt = qcFailFetchCount.incrementAndGet()
                        if (attempt == 1) {
                            qcFailGate.await()
                            throw IOException("Quick cancel transient failure")
                        }
                        return slowPng
                    }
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
            assertEquals(0, repoQc.inFlightCountForTest())
            assertNotNull(repoQc.peekCachedBitmap(docQc))

            // Quick cancellation on a failing URL cleans up inFlight and allows subsequent fetch to re-dispatch
            val docQcFail = articleDoc("qc_fail", sourceIconUrl = quickCancelFailUrl, sourceUrl = null)
            val qcFailJob = launch { repoQc.getOrLoadFavicon(docQcFail) }
            runCurrent()
            qcFailJob.cancel()
            qcFailGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(0, repoQc.inFlightCountForTest())
            assertEquals(1, qcFailFetchCount.get())
            assertNull(repoQc.peekCachedBitmap(docQcFail))

            now += FaviconCacheRepository.TRANSIENT_COOLDOWN_MS + 1L
            assertNotNull(repoQc.getOrLoadFavicon(docQcFail))
            assertEquals(2, qcFailFetchCount.get())
            assertEquals(0, repoQc.inFlightCountForTest())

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

            // 3. Disk LRU cap <= maxDiskFiles (default 1,000) & preserveEpochAfter under frozen nowMs
            assertEquals(1_000, FaviconCacheRepository.MAX_FAVICON_DISK_FILES)
            val lruDir = File(tempDir, "fav_lru").apply { mkdirs() }
            val assets = HashMap<String, ByteArray>()
            val lruDocs = ArrayList<ReaderDocumentEntity>(12)
            for (i in 0 until 12) {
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
                maxDiskFiles = 8,
            )
            for (i in 0 until 12) {
                if (i == 8) {
                    // Snapshot writeEpoch at 8 before remaining 4 writes under frozen nowMs
                    val snapEpoch = lruRepo.currentWriteEpoch()
                    for (j in 8 until 12) {
                        assertNotNull(lruRepo.getOrLoadFavicon(lruDocs[j]))
                    }
                    val activeFiles = lruDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") }
                    assertEquals(8, activeFiles.size)
                    // Keep only lru_4 via activeSafeStems; lru_8..11 survive via preserveEpochAfter!
                    val keepStem = setOf(SafeKey.toSafeFileStem("url:https://cdn.example.com/lru_4.png"))
                    lruRepo.pruneOrphanedFavicons(activeSafeStems = keepStem, preserveEpochAfter = snapEpoch)
                    val postPruneFiles = lruDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") }
                    assertEquals(5, postPruneFiles.size)
                    assertNotNull(lruRepo.peekCachedBitmap(lruDocs[4]))
                    assertNotNull(lruRepo.peekCachedBitmap(lruDocs[11]))
                    assertNull(lruRepo.peekCachedBitmap(lruDocs[0]))
                    break
                }
                assertNotNull(lruRepo.getOrLoadFavicon(lruDocs[i]))
            }
        } finally {
            qcScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun warmDiskHitTouchesStaleMtime_andCorruptDiskFileDeletesAndRefetches() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_disk_warm").toFile()
        try {
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            var now = DEFAULT_TEST_NOW_MS
            val warmUrl = "https://cdn.example.com/warm.png"
            val warmPng = makeDistinctPng(901)
            val fetchCounts = HashMap<String, Int>()
            val downloader = object : AssetDownloader by FakeAssetDownloader(
                binaryAssets = mutableMapOf(warmUrl to warmPng),
            ) {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    fetchCounts[url] = (fetchCounts[url] ?: 0) + 1
                    return warmPng
                }
            }
            val decoder = deterministicDecoder()

            val repo1 = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = decoder,
            )
            val doc = articleDoc("warm_1", sourceIconUrl = warmUrl, sourceUrl = null)
            assertNotNull(repo1.getOrLoadFavicon(doc))
            assertEquals(1, fetchCounts[warmUrl])

            val activeFile = SafeKey.resolveChildFile(favDir, "url:$warmUrl", ".mono.png")
            assertTrue(activeFile.exists())
            val staleTime = now - FaviconCacheRepository.LRU_TOUCH_THROTTLE_MS - 10_000L
            assertTrue(activeFile.setLastModified(staleTime))

            // Fresh repository instance hits disk .mono.png with zero network fetches and updates stale mtime
            val repo2 = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = decoder,
            )
            assertNull(repo2.peekCachedBitmap(doc))
            val diskBmp = repo2.getOrLoadFavicon(doc)
            assertNotNull(diskBmp)
            assertEquals(1, fetchCounts[warmUrl])
            assertTrue(activeFile.lastModified() >= now - 1_000L)
            assertSame(diskBmp, repo2.peekCachedBitmap(doc))

            // Corrupt disk .mono.png on a fresh repository instance auto-deletes and re-fetches remotely
            SafeKey.writeBytesAtomically(activeFile, "not-a-valid-png".toByteArray(StandardCharsets.UTF_8))
            val repo3 = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = decoder,
            )
            val repairedBmp = repo3.getOrLoadFavicon(doc)
            assertNotNull(repairedBmp)
            assertEquals(2, fetchCounts[warmUrl])
            assertTrue(activeFile.exists())
            assertSame(repairedBmp, repo3.peekCachedBitmap(doc))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun googleProbe_404IoExceptionAndNullTranscoderRespectBackoffWithoutOverwritingValidSha() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_probe_err").toFile()
        try {
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            var now = DEFAULT_TEST_NOW_MS
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"
            val validGlobe = makeDistinctPng(910)
            val validSha = sha256Hex(validGlobe)
            prefs.setGoogleDefaultFaviconCache(validSha, now)

            val probeRequests = AtomicInteger(0)
            var probeBehavior: () -> ByteArray = { validGlobe }
            var allowTranscode = true

            val baseDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    "https://www.google.com/s2/favicons?domain=site1.com&sz=64" to makeDistinctPng(911),
                    "https://www.google.com/s2/favicons?domain=site2.com&sz=64" to makeDistinctPng(912),
                    "https://www.google.com/s2/favicons?domain=site3.com&sz=64" to makeDistinctPng(913),
                    "https://www.google.com/s2/favicons?domain=site4.com&sz=64" to makeDistinctPng(914),
                    "https://www.google.com/s2/favicons?domain=site5.com&sz=64" to makeDistinctPng(915),
                    "https://www.google.com/s2/favicons?domain=site6.com&sz=64" to makeDistinctPng(916),
                ),
            )
            val customDownloader = object : AssetDownloader by baseDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    if (url == globeUrl) {
                        probeRequests.incrementAndGet()
                        return probeBehavior()
                    }
                    return baseDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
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
                faviconTranscoder = { bytes, color ->
                    if (!allowTranscode) null else FaviconImageTranscoder.transcodeToFaviconPng(bytes, color)
                },
                bitmapDecoder = deterministicDecoder(),
            )

            // 1. Advance past 30d TTL and simulate HTTP 404 -> 24h backoff, valid SHA-256 preserved
            now += FaviconCacheRepository.GOOGLE_DEFAULT_GLOBE_TTL_MS + 1_000L
            probeBehavior = { throw BackendException.PermanentProtocol(404, "Not found") }
            assertNotNull(repo.getOrLoadFavicon(articleDoc("s1", sourceUrl = "https://site1.com/a")))
            assertEquals(1, probeRequests.get())
            assertEquals(validSha, prefs.getGoogleDefaultFaviconSha256())

            // Within 24h backoff, probe is suppressed
            now += 60_000L
            assertNotNull(repo.getOrLoadFavicon(articleDoc("s2", sourceUrl = "https://site2.com/a")))
            assertEquals(1, probeRequests.get())

            // 2. After 24h backoff expires, simulate IOException -> 60s backoff
            now += FaviconCacheRepository.INVALID_PROBE_BACKOFF_MS
            probeBehavior = { throw IOException("Timed out") }
            assertNotNull(repo.getOrLoadFavicon(articleDoc("s3", sourceUrl = "https://site3.com/a")))
            assertEquals(2, probeRequests.get())
            assertEquals(validSha, prefs.getGoogleDefaultFaviconSha256())

            now += 30_000L
            assertNotNull(repo.getOrLoadFavicon(articleDoc("s4", sourceUrl = "https://site4.com/a")))
            assertEquals(2, probeRequests.get())

            // 3. After 60s backoff expires, probe returns bytes where faviconTranscoder returns null -> 24h backoff
            now += 30_000L
            allowTranscode = false
            probeBehavior = { makeDistinctPng(919) }
            assertNull(repo.getOrLoadFavicon(articleDoc("s5", sourceUrl = "https://site5.com/a")))
            assertEquals(3, probeRequests.get())
            assertEquals(validSha, prefs.getGoogleDefaultFaviconSha256())

            now += 60_000L
            allowTranscode = true
            assertNotNull(repo.getOrLoadFavicon(articleDoc("s6", sourceUrl = "https://site6.com/a")))
            assertEquals(3, probeRequests.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun offlineFreshUrl429RetryAfterHtmlSvgTier2FallbackExpiredFailEvictionAndOrphanMapCleanup() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_edge_cases").toFile()
        try {
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            var now = DEFAULT_TEST_NOW_MS

            val offlineFreshUrl = "https://cdn.example.com/offline_fresh.png"
            val url429 = "https://cdn.example.com/retry429.png"
            val htmlTier1Url = "https://cdn.example.com/html_icon.png"
            val svgTier1Url = "https://cdn.example.com/svg_icon.svg"
            val goneFailUrl = "https://cdn.example.com/gone_fail.png"
            val gone410Tier1 = "https://cdn.example.com/gone_t1.png"
            val flaky503Url = "https://cdn.example.com/flaky_503.png"
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"
            val tier2HostA = "https://www.google.com/s2/favicons?domain=htmlfallback.com&sz=64"
            val tier2HostB = "https://www.google.com/s2/favicons?domain=svgfallback.com&sz=64"
            val tier2HostC = "https://www.google.com/s2/favicons?domain=prunekept.com&sz=64"

            val okPng = makeDistinctPng(950)
            val hostAPng = makeDistinctPng(951)
            val hostBPng = makeDistinctPng(952)
            val hostCPng = makeDistinctPng(953)
            val fetchCounts = HashMap<String, Int>()
            var fail429 = true
            var fail503 = true

            val baseDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    globeUrl to makeDistinctPng(999),
                    tier2HostA to hostAPng,
                    tier2HostB to hostBPng,
                    tier2HostC to hostCPng,
                    htmlTier1Url to "<!DOCTYPE html><html>not-an-icon</html>".toByteArray(StandardCharsets.UTF_8),
                    svgTier1Url to "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".toByteArray(StandardCharsets.UTF_8),
                ),
                failDownloadStatusByUrl = mutableMapOf(
                    goneFailUrl to 410,
                    gone410Tier1 to 410,
                ),
            )
            val customDownloader = object : AssetDownloader by baseDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    fetchCounts[url] = (fetchCounts[url] ?: 0) + 1
                    if (url == url429) {
                        if (fail429) throw BackendException.RateLimited(12_000L, "Slow down")
                        return okPng
                    }
                    if (url == flaky503Url) {
                        if (fail503) throw BackendException.TransientServer(503, "Busy")
                        return okPng
                    }
                    return baseDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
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
                bitmapDecoder = deterministicDecoder(),
            )

            // 1. Offline fetch on a clean URL never in transient cooldown writes 0 .fail markers and 0 network fetches
            net.setState(isConnected = false)
            assertNull(repo.getOrLoadFavicon(articleDoc("off_fresh", sourceIconUrl = offlineFreshUrl, sourceUrl = null)))
            assertEquals(0, fetchCounts[offlineFreshUrl] ?: 0)
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$offlineFreshUrl", ".fail").exists())
            net.setState(isConnected = true)

            // 2. 429 retryAfterMs suppresses before expiry and retries after expiry
            val doc429 = articleDoc("d429", sourceIconUrl = url429, sourceUrl = null)
            assertNull(repo.getOrLoadFavicon(doc429))
            assertEquals(1, fetchCounts[url429])
            fail429 = false
            now += 11_999L
            assertNull(repo.getOrLoadFavicon(doc429))
            assertEquals(1, fetchCounts[url429])
            now += 1L
            assertNotNull(repo.getOrLoadFavicon(doc429))
            assertEquals(2, fetchCounts[url429])

            // 3. 200 OK HTML and SVG payloads write .fail for Tier 1 and fall back to Tier 2
            val docHtml = articleDoc("dhtml", sourceIconUrl = htmlTier1Url, sourceUrl = "https://htmlfallback.com/post")
            assertNotNull(repo.getOrLoadFavicon(docHtml))
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$htmlTier1Url", ".fail").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:htmlfallback.com", ".mono.png").exists())

            val docSvg = articleDoc("dsvg", sourceIconUrl = svgTier1Url, sourceUrl = "https://svgfallback.com/post")
            assertNotNull(repo.getOrLoadFavicon(docSvg))
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$svgTier1Url", ".fail").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:svgfallback.com", ".mono.png").exists())

            // 4. pruneOrphanedFavicons removes deleted stems from knownFailedTier1Keys & transientCooldownUntilMs
            val docTier1FailKeepTier2 = articleDoc(
                "prune_t1",
                sourceIconUrl = gone410Tier1,
                sourceUrl = "https://prunekept.com/post",
            )
            assertNotNull(repo.getOrLoadFavicon(docTier1FailKeepTier2))
            // Tier 2 bitmap is peekable while Tier 1 key is in knownFailedTier1Keys
            assertNotNull(repo.peekCachedBitmap(docTier1FailKeepTier2))

            val doc503 = articleDoc("d503", sourceIconUrl = flaky503Url, sourceUrl = null)
            assertNull(repo.getOrLoadFavicon(doc503))
            assertEquals(1, fetchCounts[flaky503Url])

            val keptTier2Stem = SafeKey.toSafeFileStem("gfav:prunekept.com")
            repo.pruneOrphanedFavicons(activeSafeStems = setOf(keptTier2Stem))
            // knownFailedTier1Keys cleared for pruned Tier 1 stem -> Tier 2 no longer peekable via Tier 1 failure!
            assertNull(repo.peekCachedBitmap(docTier1FailKeepTier2))
            // transientCooldownUntilMs cleared for pruned 503 stem -> immediate retry succeeds without advancing clock!
            fail503 = false
            assertNotNull(repo.getOrLoadFavicon(doc503))
            assertEquals(2, fetchCounts[flaky503Url])

            // 5. enforceDiskLimitLocked evicts expired .fail markers before live PNGs
            val evictDir = File(tempDir, "fav_evict_fail").apply { mkdirs() }
            var evictNow = DEFAULT_TEST_NOW_MS
            val live1Url = "https://cdn.example.com/live1.png"
            val live2Url = "https://cdn.example.com/live2.png"
            val live3Url = "https://cdn.example.com/live3.png"
            val fail1Url = "https://cdn.example.com/expired_fail1.png"
            val fail2Url = "https://cdn.example.com/expired_fail2.png"
            val evictRepo = FaviconCacheRepository(
                faviconsDir = evictDir,
                assetDownloader = FakeAssetDownloader(
                    binaryAssets = mutableMapOf(
                        live1Url to makeDistinctPng(970),
                        live2Url to makeDistinctPng(971),
                        live3Url to makeDistinctPng(972),
                    ),
                    failDownloadStatusByUrl = mutableMapOf(
                        fail1Url to 410,
                        fail2Url to 410,
                    ),
                ),
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { evictNow },
                bitmapDecoder = deterministicDecoder(),
                maxDiskFiles = 3,
            )
            // Create 2 .fail markers at t=0, then advance past 24h TTL before writing 3 live PNGs
            assertNull(evictRepo.getOrLoadFavicon(articleDoc("ef1", sourceIconUrl = fail1Url, sourceUrl = null)))
            assertNull(evictRepo.getOrLoadFavicon(articleDoc("ef2", sourceIconUrl = fail2Url, sourceUrl = null)))
            evictNow += FaviconCacheRepository.FAILURE_MARKER_TTL_MS + 1_000L
            assertNotNull(evictRepo.getOrLoadFavicon(articleDoc("el1", sourceIconUrl = live1Url, sourceUrl = null)))
            assertNotNull(evictRepo.getOrLoadFavicon(articleDoc("el2", sourceIconUrl = live2Url, sourceUrl = null)))
            assertNotNull(evictRepo.getOrLoadFavicon(articleDoc("el3", sourceIconUrl = live3Url, sourceUrl = null)))

            assertFalse(SafeKey.resolveChildFile(evictDir, "url:$fail1Url", ".fail").exists())
            assertFalse(SafeKey.resolveChildFile(evictDir, "url:$fail2Url", ".fail").exists())
            assertTrue(SafeKey.resolveChildFile(evictDir, "url:$live1Url", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(evictDir, "url:$live2Url", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(evictDir, "url:$live3Url", ".mono.png").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun darkPlateDetector_runsOffMainInColorModeAndAlwaysFalseInEInkMode() = runTest {
        assertEquals(1024 * 1024, FaviconCacheRepository.MAX_FAVICON_MEMORY_BYTES)

        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_dark_plate").toFile()
        try {
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val darkIconUrl = "https://cdn.example.com/dark-silhouette.png"
            val opaqueIconUrl = "https://cdn.example.com/opaque.png"
            val darkPng = makeDistinctPng(1201, 64, 64)
            val opaquePng = makeDistinctPng(1202, 64, 64)

            val darkBitmap = allocateTestBitmap()
            val opaqueBitmap = allocateTestBitmap()
            val detectorCalls = AtomicInteger(0)
            var isColorMode = false

            val downloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    darkIconUrl to darkPng,
                    opaqueIconUrl to opaquePng,
                ),
            )
            val decoder: (ByteArray, Boolean) -> Bitmap? = { bytes, _ ->
                when {
                    bytes.contentEquals(darkPng) -> darkBitmap
                    bytes.contentEquals(opaquePng) -> opaqueBitmap
                    else -> null
                }
            }
            val detector: (Bitmap) -> Boolean = { bmp ->
                detectorCalls.incrementAndGet()
                bmp === darkBitmap
            }

            val repo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { DEFAULT_TEST_NOW_MS },
                colorModeProvider = { isColorMode },
                bitmapDecoder = decoder,
                darkPlateDetector = detector,
            )

            val darkDoc = articleDoc("dark_1", sourceIconUrl = darkIconUrl, sourceUrl = null)
            val opaqueDoc = articleDoc("opaque_1", sourceIconUrl = opaqueIconUrl, sourceUrl = null)

            // 1. E-Ink mode (colorMode = false): detector is skipped and needsLightPlateOnDark is always false
            val eInkDark = repo.getOrLoadFavicon(darkDoc)
            assertNotNull(eInkDark)
            assertSame(darkBitmap, eInkDark!!.bitmap)
            assertFalse(eInkDark.needsLightPlateOnDark)
            assertEquals(0, detectorCalls.get())

            // Offline sibling fallback from .mono.png in color mode evaluates detector
            isColorMode = true
            net.setState(isConnected = false)
            val siblingDark = repo.getOrLoadFavicon(darkDoc)
            assertNotNull(siblingDark)
            assertTrue(siblingDark!!.needsLightPlateOnDark)
            assertEquals(1, detectorCalls.get())

            // 2. Online color mode: network fetch evaluates detector once and caches FaviconBitmap in RAM
            net.setState(isConnected = true)
            val colorDark = repo.getOrLoadFavicon(darkDoc)
            assertNotNull(colorDark)
            assertTrue(colorDark!!.needsLightPlateOnDark)
            assertSame(colorDark, repo.peekCachedBitmap(darkDoc))
            assertEquals(2, detectorCalls.get())

            val colorOpaque = repo.getOrLoadFavicon(opaqueDoc)
            assertNotNull(colorOpaque)
            assertFalse(colorOpaque!!.needsLightPlateOnDark)
            assertEquals(3, detectorCalls.get())

            // 3. Fresh repository disk hit in color mode re-evaluates detector off-Main
            val diskRepo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { DEFAULT_TEST_NOW_MS },
                colorModeProvider = { true },
                bitmapDecoder = decoder,
                darkPlateDetector = detector,
            )
            val diskDark = diskRepo.getOrLoadFavicon(darkDoc)
            assertNotNull(diskDark)
            assertTrue(diskDark!!.needsLightPlateOnDark)
            assertEquals(4, detectorCalls.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun memoryCachedFailAndTransientCooldownShortCircuitSkipsDiskFailReReadsAndNetwork() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("fav_mem_shortcircuit").toFile()
        try {
            val favDir = File(tempDir, "favicons").apply { mkdirs() }
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            var now = DEFAULT_TEST_NOW_MS

            val tier1GoneUrl = "https://cdn.example.com/gone_short.png"
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"
            val tier2GlobeUrl = "https://www.google.com/s2/favicons?domain=shortfail.com&sz=64"
            val transientUrl = "https://cdn.example.com/transient_short.png"
            val globePng = makeDistinctPng(1301)
            val transientPng = makeDistinctPng(1302)
            val fetchCounts = HashMap<String, Int>()
            var failTransient = true

            val baseDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    globeUrl to globePng,
                    tier2GlobeUrl to globePng,
                ),
                failDownloadStatusByUrl = mutableMapOf(
                    tier1GoneUrl to 410,
                ),
            )
            val countingDownloader = object : AssetDownloader by baseDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    fetchCounts[url] = (fetchCounts[url] ?: 0) + 1
                    if (url == transientUrl) {
                        if (failTransient) throw BackendException.TransientServer(503, "Busy")
                        return transientPng
                    }
                    return baseDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
                }
            }

            val repo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = countingDownloader,
                accountStore = InMemoryAccountStore.empty(),
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                bitmapDecoder = deterministicDecoder(),
            )

            // 1. Permanent 410 Tier 1 + Google default-globe Tier 2 populate knownFailedKeys + .fail files
            val permDoc = articleDoc(
                "perm_short",
                sourceIconUrl = tier1GoneUrl,
                sourceUrl = "https://shortfail.com/article",
            )
            assertNull(repo.getOrLoadFavicon(permDoc))
            assertEquals(1, fetchCounts[tier1GoneUrl])
            assertEquals(1, fetchCounts[tier2GlobeUrl])
            val tier1FailFile = SafeKey.resolveChildFile(favDir, "url:$tier1GoneUrl", ".fail")
            val tier2FailFile = SafeKey.resolveChildFile(favDir, "gfav:shortfail.com", ".fail")
            assertTrue(tier1FailFile.exists())
            assertTrue(tier2FailFile.exists())

            // Delete disk .fail markers directly (without clearFailureMarkers): memory knownFailedKeys still
            // short-circuits repeated lookups with zero disk .fail reliance and zero network fetches.
            assertTrue(tier1FailFile.delete())
            assertTrue(tier2FailFile.delete())
            assertNull(repo.getOrLoadFavicon(permDoc))
            assertNull(repo.loadFaviconsForPage(listOf(permDoc))[permDoc.id])
            assertEquals(1, fetchCounts[tier1GoneUrl])
            assertEquals(1, fetchCounts[tier2GlobeUrl])

            // clearFailureMarkers() invalidates in-memory knownFailedKeys & failStateGeneration cleanly
            repo.clearFailureMarkers()
            assertNull(repo.getOrLoadFavicon(permDoc))
            assertEquals(2, fetchCounts[tier1GoneUrl])
            assertEquals(2, fetchCounts[tier2GlobeUrl])

            // 2. Transient 503 with no sibling populates transientCooldownUntilMs + transientNoSiblingModeMask
            val transientDoc = articleDoc("trans_short", sourceIconUrl = transientUrl, sourceUrl = null)
            assertNull(repo.getOrLoadFavicon(transientDoc))
            assertEquals(1, fetchCounts[transientUrl])

            // Even if server recovers (and even if a sibling file appeared on disk), short-circuit within cooldown
            failTransient = false
            now += 10_000L
            assertNull(repo.getOrLoadFavicon(transientDoc))
            assertEquals(1, fetchCounts[transientUrl])

            // After 60s transient cooldown expires, fetch runs and succeeds
            now += FaviconCacheRepository.TRANSIENT_COOLDOWN_MS
            assertNotNull(repo.getOrLoadFavicon(transientDoc))
            assertEquals(2, fetchCounts[transientUrl])
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
