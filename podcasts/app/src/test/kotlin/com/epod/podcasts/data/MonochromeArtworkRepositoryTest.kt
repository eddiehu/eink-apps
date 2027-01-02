package com.epod.podcasts.data

import android.graphics.Bitmap
import com.epod.eink.system.NetworkState
import com.epod.eink.test.allocateTestBitmap
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.testutil.FakePocketCastsApi
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.podcasts.data.db.ArtworkCacheMetaEntity
import com.epod.podcasts.data.media.ArtworkCacheMetadataStore
import com.epod.podcasts.data.media.MonochromeArtworkRepository

class MonochromeArtworkRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = tempFolder.newFolder("epod-artwork-repo-test")
    }

    @Test
    fun `MAX_ARTWORK_DIMENSION_PX is 960 and getArtworkBitmap caches in RAM and warms from disk`() = runTest {
        assertEquals(960, MonochromeArtworkRepository.MAX_ARTWORK_DIMENSION_PX)

        val dispatcher = StandardTestDispatcher(testScheduler)
        val bmp = allocateTestBitmap()
        var decodeCalls = 0
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = { byteArrayOf(10, 20, 30) }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { raw -> raw + byteArrayOf(1) },
            bitmapDecoder = {
                decodeCalls++
                bmp
            },
        )

        assertNull(repo.peekCachedBitmapOrNull("pod-1"))
        val loaded = repo.getArtworkBitmap("pod-1")
        assertSame(bmp, loaded)
        assertSame(bmp, repo.peekCachedBitmapOrNull("pod-1"))
        assertEquals(1, decodeCalls)
        assertEquals(1, api.rawBytesCallCount)

        // Second lookup hits RAM bitmap cache without hitting disk or network
        val cached = repo.getArtworkBitmap("pod-1")
        assertSame(bmp, cached)
        assertEquals(1, decodeCalls)
        assertEquals(1, api.rawBytesCallCount)

        // Fresh repository warms RAM caches from disk without any network call
        val coldApi = FakePocketCastsApi().apply {
            onFetchRawBytes = { error("Network must not be called during disk warmup") }
        }
        val warmedBmp = allocateTestBitmap()
        val warmRepo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = coldApi,
            ioDispatcher = dispatcher,
            bitmapDecoder = { warmedBmp },
        )
        assertSame(warmedBmp, warmRepo.warmDiskCachedBitmapIfPresent("pod-1"))
        assertSame(warmedBmp, warmRepo.peekCachedBitmapOrNull("pod-1"))
        assertNotNull(warmRepo.getCachedPngBytesOrNull("pod-1"))
    }

    @Test
    fun `getArtworkBitmap offline sibling fallback does not poison active mode cache`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var colorMode = false
        var online = true
        val monoBmp = allocateTestBitmap()
        val colorBmp = allocateTestBitmap()
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = {
                if (online) byteArrayOf(1, 2, 3) else throw IOException("offline")
            }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = api,
            ioDispatcher = dispatcher,
            colorModeProvider = { colorMode },
            imageTranscoder = { raw -> raw + byteArrayOf(1) },
            colorImageTranscoder = { raw -> raw + byteArrayOf(2) },
            bitmapDecoder = { bytes ->
                if (bytes.lastOrNull() == 2.toByte()) colorBmp else monoBmp
            },
        )

        assertSame(monoBmp, repo.getArtworkBitmap("pod-sib"))

        // Switch to color mode while offline -> falls back to mono bytes without writing .color.png or caching bitmap
        colorMode = true
        online = false
        assertSame(monoBmp, repo.getArtworkBitmap("pod-sib"))
        assertNull(repo.peekCachedBitmapOrNull("pod-sib"))
        assertNull(repo.getCachedPngBytesOrNull("pod-sib"))
        assertFalse(repo.cachedFileFor("pod-sib", colorMode = true).exists())

        // Coming back online clears cooldowns and fetches/caches color artwork cleanly
        online = true
        repo.clearFailureCooldowns()
        assertSame(colorBmp, repo.getArtworkBitmap("pod-sib"))
        assertSame(colorBmp, repo.peekCachedBitmapOrNull("pod-sib"))
        assertTrue(repo.cachedFileFor("pod-sib", colorMode = true).exists())
    }

    @Test
    fun `getArtworkPngBytes tries 960, 480, fallbackUrl, 200 in order and clearCache wipes RAM and disk`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val attemptedUrls = mutableListOf<String>()
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = { url ->
                attemptedUrls.add(url)
                if (url == "https://cdn.example.com/custom-cover.jpg") {
                    byteArrayOf(9, 8, 7)
                } else {
                    throw IOException("404")
                }
            }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
            bitmapDecoder = { allocateTestBitmap() },
        )

        val bytes = repo.getArtworkPngBytes(
            podcastUuid = "pod-fb",
            fallbackUrl = "https://cdn.example.com/custom-cover.jpg",
        )
        assertArrayEquals(byteArrayOf(9, 8, 7), bytes)
        assertEquals(
            listOf(
                "https://static.pocketcasts.com/discover/images/webp/960/pod-fb.webp",
                "https://static.pocketcasts.com/discover/images/webp/480/pod-fb.webp",
                "https://cdn.example.com/custom-cover.jpg",
            ),
            attemptedUrls,
        )
        assertNotNull(repo.getArtworkBitmap("pod-fb"))
        assertNotNull(repo.peekCachedBitmapOrNull("pod-fb"))
        assertTrue(repo.cachedFileFor("pod-fb").exists())

        repo.clearCache()
        assertNull(repo.peekCachedBitmapOrNull("pod-fb"))
        assertNull(repo.getCachedPngBytesOrNull("pod-fb"))
        assertFalse(repo.cachedFileFor("pod-fb").exists())
    }

    @Test
    fun `rethrows CancellationException, invalidates in-flight fetches on clearCache, and bounds disk reads`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        // 1. CancellationException from network fetch must propagate rather than being swallowed
        val cancelApi = FakePocketCastsApi().apply {
            onFetchRawBytes = { throw kotlinx.coroutines.CancellationException("cancelled") }
        }
        val cancelRepo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = cancelApi,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
            bitmapDecoder = { allocateTestBitmap() },
        )
        var caughtCancellation = false
        try {
            cancelRepo.getArtworkPngBytes("pod-cancel")
        } catch (_: kotlinx.coroutines.CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException must be rethrown", caughtCancellation)

        // 2. clearCache() increments artworkGeneration so an in-flight fetch cannot repopulate disk/RAM
        val fetchGate = kotlinx.coroutines.CompletableDeferred<ByteArray>()
        val gatedApi = FakePocketCastsApi().apply {
            onFetchRawBytes = { fetchGate.await() }
        }
        val gatedRepo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = gatedApi,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
            bitmapDecoder = { allocateTestBitmap() },
        )
        val inflight = async { gatedRepo.getArtworkBitmap("pod-race") }
        testScheduler.runCurrent()
        val clearJob = async { gatedRepo.clearCache() }
        testScheduler.runCurrent()
        fetchGate.complete(byteArrayOf(1, 2, 3, 4))
        assertNull(inflight.await())
        clearJob.await()
        assertNull(gatedRepo.peekCachedBitmapOrNull("pod-race"))
        assertFalse(gatedRepo.cachedFileFor("pod-race").exists())

        // 3. Oversized corrupt file on disk (> MAX_IMAGE_DOWNLOAD_BYTES) is ignored during warmup
        val hugeFile = gatedRepo.cachedFileFor("pod-huge")
        hugeFile.parentFile?.mkdirs()
        java.io.RandomAccessFile(hugeFile, "rw").use { raf ->
            raf.setLength(MonochromeArtworkRepository.MAX_IMAGE_DOWNLOAD_BYTES.toLong() + 1L)
        }
        assertNull(gatedRepo.warmDiskCachedBitmapIfPresent("pod-huge"))
    }

    @Test
    fun `getArtworkPngBytes falls back to 400 jpg when webp URLs fail or fail transcoding`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val attemptedUrls = mutableListOf<String>()
        val validJpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = { url ->
                attemptedUrls.add(url)
                when {
                    url.endsWith("/400/pod-jpg.jpg") -> validJpgBytes
                    url.endsWith("/960/pod-jpg.webp") -> byteArrayOf(0, 1, 2) // fails transcoder
                    else -> throw IOException("404")
                }
            }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { raw -> if (raw.contentEquals(validJpgBytes)) raw else null },
            bitmapDecoder = { allocateTestBitmap() },
        )

        val bytes = repo.getArtworkPngBytes(podcastUuid = "pod-jpg")
        assertArrayEquals(validJpgBytes, bytes)
        assertEquals(
            listOf(
                "https://static.pocketcasts.com/discover/images/webp/960/pod-jpg.webp",
                "https://static.pocketcasts.com/discover/images/webp/480/pod-jpg.webp",
                "https://static.pocketcasts.com/discover/images/webp/200/pod-jpg.webp",
                "https://static.pocketcasts.com/discover/images/400/pod-jpg.jpg",
            ),
            attemptedUrls,
        )
        assertTrue(repo.hasCachedArtworkForCurrentMode("pod-jpg"))
    }

    @Test
    fun `getArtworkBitmap evicts corrupt cached disk entry and recovers in a single re-fetch`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val corruptBytes = byteArrayOf(1, 2, 3, 4)
        val validBytes = byteArrayOf(5, 6, 7, 8)
        val recoveredBmp = allocateTestBitmap()
        var returnValid = true
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = {
                if (returnValid) validBytes else corruptBytes
            }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
            bitmapDecoder = { bytes -> if (bytes.contentEquals(validBytes)) recoveredBmp else null },
        )

        // 1. Seed corrupt cached file on disk -> getArtworkBitmap evicts it and re-fetches once
        val cachedFile = repo.cachedFileFor("pod-corrupt", colorMode = false)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(corruptBytes)
        assertTrue(repo.hasCachedArtworkForCurrentMode("pod-corrupt"))

        val loaded = repo.getArtworkBitmap("pod-corrupt")
        assertSame(recoveredBmp, loaded)
        assertEquals(1, api.rawBytesCallCount)
        assertSame(recoveredBmp, repo.peekCachedBitmapOrNull("pod-corrupt"))
        assertArrayEquals(validBytes, cachedFile.readBytes())

        // 2. If network also returns undecodable bytes, re-fetch stops after the single pass and returns null
        returnValid = false
        val unrecoverableFile = repo.cachedFileFor("pod-bad-net", colorMode = false)
        unrecoverableFile.writeBytes(corruptBytes)
        val beforeCalls = api.rawBytesCallCount
        assertNull(repo.getArtworkBitmap("pod-bad-net"))
        assertEquals(beforeCalls + 1, api.rawBytesCallCount)

        // 3. Evicting corrupt active-mode (.color.png) while offline preserves valid sibling (.v2.png) for fallback
        var activeColorMode = true
        val monoValidBytes = byteArrayOf(7, 7, 7, 7)
        val monoBmp = allocateTestBitmap()
        val offlineFailingApi = FakePocketCastsApi().apply {
            onFetchRawBytes = { throw IOException("offline") }
        }
        val siblingRepo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = offlineFailingApi,
            colorModeProvider = { activeColorMode },
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
            bitmapDecoder = { bytes -> if (bytes.contentEquals(monoValidBytes)) monoBmp else null },
        )
        val monoFile = siblingRepo.cachedFileFor("pod-sibling", colorMode = false)
        val colorFile = siblingRepo.cachedFileFor("pod-sibling", colorMode = true)
        monoFile.writeBytes(monoValidBytes)
        colorFile.writeBytes(corruptBytes)

        val fallbackBmp = siblingRepo.getArtworkBitmap("pod-sibling")
        assertSame(monoBmp, fallbackBmp)
        assertFalse(colorFile.exists())
        assertTrue(monoFile.exists())
        assertArrayEquals(monoValidBytes, monoFile.readBytes())
    }

    @Test
    fun `getMediaMetadataArtworkBytes compresses oversized artwork and enforces 256KB cap`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val largeBytes = ByteArray(300 * 1024) { 0x11 }
        val smallBytes = ByteArray(32 * 1024) { 0x22 }
        var compressorShouldFit = true
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = { url ->
                if ("pod-small" in url) smallBytes else largeBytes
            }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tempDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
            bitmapDecoder = { allocateTestBitmap() },
            metadataCompressor = { _, _ ->
                if (compressorShouldFit) ByteArray(24 * 1024) { 0x33 } else ByteArray(280 * 1024) { 0x44 }
            },
        )

        val smallMeta = repo.getMediaMetadataArtworkBytes("pod-small")
        assertArrayEquals(smallBytes, smallMeta)

        val compressedMeta = repo.getMediaMetadataArtworkBytes("pod-large")
        assertEquals(24 * 1024, compressedMeta?.size)

        compressorShouldFit = false
        assertNull(repo.getMediaMetadataArtworkBytes("pod-large"))
    }

    @Test
    fun `failure cooldown throttles transient 5m and permanent 24h 404 failures, clears on reconnect and clearCache, and supports 480px Kompakt cap and trimMemory`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 1_000_000L
            val requestedUrls = mutableListOf<String>()
            var mode = "404"
            val bmp = allocateTestBitmap()
            val api = FakePocketCastsApi().apply {
                onFetchRawBytes = { url ->
                    requestedUrls.add(url)
                    when (mode) {
                        "404" -> throw IOException("Failed to fetch $url: HTTP 404")
                        "500" -> throw IOException("Failed to fetch $url: HTTP 500")
                        else -> byteArrayOf(1, 2, 3, 4)
                    }
                }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                maxArtworkDimensionPx = MonochromeArtworkRepository.KOMPAKT_ARTWORK_DIMENSION_PX,
                clockMs = { nowMs },
                imageTranscoder = { it },
                bitmapDecoder = { bmp },
            )

            // 1. Kompakt 480px cap requests 480 first (skipping 960) and applies 24h cooldown on all-404
            assertNull(repo.getArtworkPngBytes("pod-404"))
            assertTrue(requestedUrls.none { "/960/" in it })
            assertTrue(requestedUrls.first().contains("/480/"))
            assertTrue(repo.isInFailureCooldown("pod-404"))

            val callsAfter404 = api.rawBytesCallCount
            nowMs += MonochromeArtworkRepository.TRANSIENT_FAILURE_COOLDOWN_MS + 1_000L
            assertNull(repo.getArtworkPngBytes("pod-404"))
            assertEquals("24h 404 cooldown must still suppress fetch after 5m", callsAfter404, api.rawBytesCallCount)

            // 2. Transient 500 applies 5m cooldown and retries after 5m
            mode = "500"
            assertNull(repo.getArtworkPngBytes("pod-500"))
            val callsAfter500 = api.rawBytesCallCount
            assertNull(repo.getArtworkPngBytes("pod-500"))
            assertEquals("5m transient cooldown must suppress immediate retry", callsAfter500, api.rawBytesCallCount)

            mode = "ok"
            nowMs += MonochromeArtworkRepository.TRANSIENT_FAILURE_COOLDOWN_MS + 1_000L
            assertNotNull(repo.getArtworkBitmap("pod-500"))
            assertNotNull(repo.peekCachedBitmapOrNull("pod-500"))
            assertNotNull(repo.getCachedPngBytesOrNull("pod-500"))

            // 3. trimMemory clears RAM bitmap & metadata PNG caches at TRIM_MEMORY_RUNNING_LOW
            repo.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            assertNull(repo.peekCachedBitmapOrNull("pod-500"))
            assertNull(repo.getCachedPngBytesOrNull("pod-500"))

            // 4. clearFailureCooldowns / clearCache allows immediate retry for pod-404
            repo.clearFailureCooldowns()
            assertFalse(repo.isInFailureCooldown("pod-404"))
            assertNotNull(repo.getArtworkPngBytes("pod-404"))
        }

    @Test
    fun `getThumbnailBitmap caches 200px sm files separately from full-res and pruneOrphanedArtwork preserves active thumb keys`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var colorMode = false
            val requestedUrls = mutableListOf<String>()
            val fullBmp = allocateTestBitmap()
            val thumbMonoBmp = allocateTestBitmap()
            val thumbColorBmp = allocateTestBitmap()
            val api = FakePocketCastsApi().apply {
                onFetchRawBytes = { url ->
                    requestedUrls.add(url)
                    byteArrayOf(4, 5, 6)
                }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                colorModeProvider = { colorMode },
                imageTranscoder = { raw -> raw + byteArrayOf(10) },
                colorImageTranscoder = { raw -> raw + byteArrayOf(11) },
                bitmapDecoder = { fullBmp },
                thumbnailImageTranscoder = { raw -> raw + byteArrayOf(20) },
                thumbnailColorImageTranscoder = { raw -> raw + byteArrayOf(21) },
                thumbnailBitmapDecoder = { bytes ->
                    if (bytes.lastOrNull() == 21.toByte()) thumbColorBmp else thumbMonoBmp
                },
            )

            // 1. Thumbnail fetch requests 200px URL first and writes .sm.v2.png without touching full-res cache
            assertFalse(repo.hasCachedThumbnailForCurrentMode("pod-keep"))
            assertSame(thumbMonoBmp, repo.getThumbnailBitmap("pod-keep"))
            assertEquals(
                listOf("https://static.pocketcasts.com/discover/images/webp/200/pod-keep.webp"),
                requestedUrls,
            )
            assertTrue(repo.hasCachedThumbnailForCurrentMode("pod-keep"))
            assertFalse(repo.hasCachedArtworkForCurrentMode("pod-keep"))
            assertSame(thumbMonoBmp, repo.peekCachedThumbnailOrNull("pod-keep"))
            assertNull(repo.peekCachedBitmapOrNull("pod-keep"))
            assertTrue(repo.cachedFileFor("pod-keep", colorMode = false, isPreview = true).name.endsWith(".sm.v2.png"))

            // 2. Also populate full-res for pod-keep and thumbnail for pod-orphan
            assertSame(fullBmp, repo.getArtworkBitmap("pod-keep"))
            assertSame(thumbMonoBmp, repo.getThumbnailBitmap("pod-orphan"))
            colorMode = true
            assertSame(thumbColorBmp, repo.getThumbnailBitmap("pod-keep"))
            assertTrue(repo.cachedFileFor("pod-keep", colorMode = true, isPreview = true).exists())

            // 3. pruneOrphanedArtwork retains active full + .sm.* disk files AND "thumb:" RAM keys, drops orphan
            repo.pruneOrphanedArtwork(setOf("pod-keep"))
            assertSame(thumbColorBmp, repo.peekCachedThumbnailOrNull("pod-keep"))
            colorMode = false
            assertSame(thumbMonoBmp, repo.peekCachedThumbnailOrNull("pod-keep"))
            assertSame(fullBmp, repo.peekCachedBitmapOrNull("pod-keep"))
            assertNull(repo.peekCachedThumbnailOrNull("pod-orphan"))
            assertTrue(repo.cachedFileFor("pod-keep", colorMode = false, isPreview = true).exists())
            assertTrue(repo.cachedFileFor("pod-keep", colorMode = true, isPreview = true).exists())
            assertTrue(repo.cachedFileFor("pod-keep", colorMode = false, isPreview = false).exists())
            assertFalse(repo.cachedFileFor("pod-orphan", colorMode = false, isPreview = true).exists())
        }

    @Test
    fun `thumbnail semaphore bounds concurrent fetches and sign-out or clearCache blocks artwork resurrection`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val bmp = allocateTestBitmap()
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val firstWaveEntered = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            var loggedIn = true
            var fetchCount = 0

            val api = FakePocketCastsApi().apply {
                onFetchRawBytes = { url ->
                    fetchCount++
                    val now = inFlight.incrementAndGet()
                    maxConcurrent.accumulateAndGet(now, ::maxOf)
                    if (now >= MonochromeArtworkRepository.MAX_CONCURRENT_THUMBNAIL_LOADS) {
                        firstWaveEntered.complete(Unit)
                    }
                    try {
                        releaseGate.await()
                        byteArrayOf(1, 2, 3, url.length.toByte())
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                isLoggedInProvider = { loggedIn },
                thumbnailImageTranscoder = { raw -> raw },
                thumbnailBitmapDecoder = { bmp },
                imageTranscoder = { raw -> raw },
                bitmapDecoder = { bmp },
            )

            // 1. 10 concurrent thumbnail fetches must be bounded by MAX_CONCURRENT_THUMBNAIL_LOADS (4)
            val jobs = (1..10).map { idx ->
                async(dispatcher) {
                    repo.getThumbnailBitmap("pod-sem-$idx")
                }
            }
            firstWaveEntered.await()
            assertEquals(MonochromeArtworkRepository.MAX_CONCURRENT_THUMBNAIL_LOADS, maxConcurrent.get())
            assertEquals(MonochromeArtworkRepository.MAX_CONCURRENT_THUMBNAIL_LOADS, inFlight.get())
            releaseGate.complete(Unit)
            val results = jobs.awaitAll()
            assertTrue(results.all { it === bmp })
            assertTrue(maxConcurrent.get() <= MonochromeArtworkRepository.MAX_CONCURRENT_THUMBNAIL_LOADS)

            // 2. Logged-out calls return null with zero network calls
            loggedIn = false
            val callsBeforeLoggedOut = fetchCount
            assertNull(repo.getThumbnailBitmap("pod-logged-out"))
            assertNull(repo.getArtworkBitmap("pod-logged-out"))
            assertNull(repo.getArtworkPngBytes("pod-logged-out"))
            assertEquals(callsBeforeLoggedOut, fetchCount)

            // 3. Concurrent clearCache() during in-flight fetch blocks both disk and RAM resurrection
            loggedIn = true
            val raceEntered = CompletableDeferred<Unit>()
            val raceRelease = CompletableDeferred<Unit>()
            api.onFetchRawBytes = {
                raceEntered.complete(Unit)
                raceRelease.await()
                byteArrayOf(9, 8, 7)
            }
            val inFlightThumb = async(dispatcher) {
                repo.getThumbnailBitmap("pod-race-clear")
            }
            raceEntered.await()
            repo.clearCache()
            raceRelease.complete(Unit)
            assertNull(inFlightThumb.await())
            assertNull(repo.peekCachedThumbnailOrNull("pod-race-clear"))
            assertFalse(repo.cachedFileFor("pod-race-clear", colorMode = false, isPreview = true).exists())
        }

    @Test
    fun `hi-DPI 480px config fetches webp 480 first, writes sm480 files, falls back to 200px, and prunes legacy sm files`() =
        runTest {
            assertEquals(480, MonochromeArtworkRepository.HI_DPI_THUMBNAIL_ARTWORK_DIMENSION_PX)
            assertEquals(128 * 1024 * 1024, MonochromeArtworkRepository.HI_DPI_MEMORY_BITMAP_CACHE_BYTES)
            assertEquals(4 * 1024 * 1024, com.epod.eink.artwork.MonochromeArtworkCache.DEFAULT_MEMORY_BITMAP_CACHE_BYTES)
            assertEquals(200, MonochromeArtworkRepository.THUMBNAIL_ARTWORK_DIMENSION_PX)
            assertEquals("sm", MonochromeArtworkRepository.defaultPreviewSuffixTag(200))
            assertEquals("sm480", MonochromeArtworkRepository.defaultPreviewSuffixTag(480))

            val dispatcher = StandardTestDispatcher(testScheduler)
            var colorMode = true
            val requestedUrls = mutableListOf<String>()
            val hiResThumbBmp = allocateTestBitmap()
            val fallbackThumbBmp = allocateTestBitmap()

            val api = FakePocketCastsApi().apply {
                onFetchRawBytes = { url ->
                    requestedUrls.add(url)
                    when {
                        "pod-fallback" in url && !url.endsWith("/200/pod-fallback.webp") ->
                            throw IOException("HTTP 404")
                        "pod-fallback" in url -> byteArrayOf(7, 8, 9)
                        else -> byteArrayOf(1, 2, 3)
                    }
                }
            }

            val repo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                colorModeProvider = { colorMode },
                maxArtworkDimensionPx = MonochromeArtworkRepository.MAX_ARTWORK_DIMENSION_PX,
                thumbnailArtworkDimensionPx = MonochromeArtworkRepository.HI_DPI_THUMBNAIL_ARTWORK_DIMENSION_PX,
                maxMemoryBitmapBytes = MonochromeArtworkRepository.HI_DPI_MEMORY_BITMAP_CACHE_BYTES,
                imageTranscoder = { raw -> raw + byteArrayOf(10) },
                colorImageTranscoder = { raw -> raw + byteArrayOf(11) },
                bitmapDecoder = { hiResThumbBmp },
                thumbnailImageTranscoder = { raw -> raw + byteArrayOf(20) },
                thumbnailColorImageTranscoder = { raw -> raw + byteArrayOf(21) },
                thumbnailBitmapDecoder = { bytes ->
                    if (bytes.startsWith(byteArrayOf(7, 8, 9))) fallbackThumbBmp else hiResThumbBmp
                },
            )

            // 1. Hi-DPI config requests webp/480 first, writes .sm480.color.png, and caches in RAM
            assertSame(hiResThumbBmp, repo.getThumbnailBitmap("pod-keep"))
            assertEquals(
                listOf("https://static.pocketcasts.com/discover/images/webp/480/pod-keep.webp"),
                requestedUrls,
            )
            assertSame(hiResThumbBmp, repo.peekCachedThumbnailOrNull("pod-keep"))
            val colorThumbFile = repo.cachedFileFor("pod-keep", colorMode = true, isPreview = true)
            assertTrue(colorThumbFile.name.endsWith(".sm480.color.png"))
            assertTrue(colorThumbFile.exists())

            // Mono mode writes .sm480.v2.png
            colorMode = false
            assertSame(hiResThumbBmp, repo.getThumbnailBitmap("pod-keep"))
            val monoThumbFile = repo.cachedFileFor("pod-keep", colorMode = false, isPreview = true)
            assertTrue(monoThumbFile.name.endsWith(".sm480.v2.png"))
            assertTrue(monoThumbFile.exists())

            // Full-res color file is preserved alongside .sm480.*
            colorMode = true
            assertSame(hiResThumbBmp, repo.getArtworkBitmap("pod-keep"))
            val fullColorFile = repo.cachedFileFor("pod-keep", colorMode = true, isPreview = false)
            assertTrue(fullColorFile.name.endsWith(".color.png"))
            assertTrue(fullColorFile.exists())

            // 2. Fallback order when 480px URLs fail -> falls back to 200px webp
            requestedUrls.clear()
            assertSame(fallbackThumbBmp, repo.getThumbnailBitmap("pod-fallback"))
            assertEquals(
                listOf(
                    "https://static.pocketcasts.com/discover/images/webp/480/pod-fallback.webp",
                    "https://static.pocketcasts.com/discover/images/400/pod-fallback.jpg",
                    "https://static.pocketcasts.com/discover/images/webp/200/pod-fallback.webp",
                ),
                requestedUrls,
            )

            // 3. pruneOrphanedArtwork(setOf("pod-keep")) deletes legacy .sm.* files while preserving .sm480.color.png & .color.png
            val legacySmColor = File(tempDir, "pod-keep.sm.color.png").apply { writeBytes(byteArrayOf(5, 5)) }
            val legacySmMono = File(tempDir, "pod-keep.sm.v2.png").apply { writeBytes(byteArrayOf(6, 6)) }
            repo.pruneOrphanedArtwork(setOf("pod-keep"))

            assertFalse(legacySmColor.exists())
            assertFalse(legacySmMono.exists())
            assertTrue(colorThumbFile.exists())
            assertTrue(fullColorFile.exists())
            assertFalse(repo.cachedFileFor("pod-fallback", colorMode = true, isPreview = true).exists())
        }

    @Test
    fun `resolveMemoryBitmapCacheBytes preserves 4 MiB on Kompakt and scales hi-DPI budget by heap and device RAM tier`() {
        val mib = 1024L * 1024L
        val gib = 1024L * 1024L * 1024L
        // Kompakt (<= 480px) always 4 MiB regardless of RAM/heap
        assertEquals(
            4 * 1024 * 1024,
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 480,
                maxHeapBytes = 512L * mib,
                totalDeviceRamBytes = 8L * gib,
            ),
        )
        // isLowRamDevice always pins to 16 MiB
        assertEquals(
            16 * 1024 * 1024,
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 1080,
                maxHeapBytes = 512L * mib,
                totalDeviceRamBytes = 3L * gib,
                isLowRamDevice = true,
            ),
        )
        // < 4 GiB device RAM caps hi-DPI LRU at 32 MiB
        assertEquals(
            32 * 1024 * 1024,
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 1080,
                maxHeapBytes = 512L * mib,
                totalDeviceRamBytes = 3L * gib,
            ),
        )
        // 4..6 GiB device RAM caps hi-DPI LRU at 64 MiB
        assertEquals(
            64 * 1024 * 1024,
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 1080,
                maxHeapBytes = 512L * mib,
                totalDeviceRamBytes = 4L * gib,
            ),
        )
        // >= 6 GiB (or unknown 0L) caps hi-DPI LRU at 128 MiB while scaling by heap/3
        assertEquals(
            ((128L * mib) / 3L).toInt(),
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 1080,
                maxHeapBytes = 128L * mib,
                totalDeviceRamBytes = 8L * gib,
            ),
        )
        assertEquals(
            ((256L * mib) / 3L).toInt(),
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 1080,
                maxHeapBytes = 256L * mib,
            ),
        )
        assertEquals(
            128 * 1024 * 1024,
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 1080,
                maxHeapBytes = 512L * mib,
                totalDeviceRamBytes = 6L * gib,
            ),
        )
        assertEquals(
            16 * 1024 * 1024,
            MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
                minDisplayDimPx = 1080,
                maxHeapBytes = 32L * mib,
            ),
        )
    }

    @Test
    fun `revalidateArtworkIfStale honors 7d TTL, handles 304 vs 200 replacement with artworkVersionFlow bump, force bypass, and clearCache wipe`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 10_000_000L
            val metaMap = LinkedHashMap<String, ArtworkCacheMetaEntity>()
            val metadataStore = object : ArtworkCacheMetadataStore {
                override suspend fun get(podcastUuid: String): ArtworkCacheMetaEntity? = metaMap[podcastUuid]
                override suspend fun upsert(meta: ArtworkCacheMetaEntity) {
                    metaMap[meta.podcastUuid] = meta
                }
                override suspend fun clear() {
                    metaMap.clear()
                }
            }
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bmpV1 = allocateTestBitmap()
            val bmpV2 = allocateTestBitmap()
            var nextConditionalResult: ConditionalFetchResult<ByteArray> = ConditionalFetchResult.Modified(
                value = byteArrayOf(1, 1, 1),
                etag = "\"art-v1\"",
                lastModified = "Mon, 01 Dec 2026 00:00:00 GMT",
            )
            val api = FakePocketCastsApi().apply {
                onFetchRawBytesConditional = { _, _, _ -> nextConditionalResult }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
                imageTranscoder = { raw -> raw + byteArrayOf(10) },
                thumbnailImageTranscoder = { raw -> raw + byteArrayOf(20) },
                bitmapDecoder = { bytes -> if (bytes.firstOrNull() == 2.toByte()) bmpV2 else bmpV1 },
                thumbnailBitmapDecoder = { bytes -> if (bytes.firstOrNull() == 2.toByte()) bmpV2 else bmpV1 },
                metadataStore = metadataStore,
                networkMonitor = network,
            )

            // 1. Revalidating uncached show returns false with 0 network calls
            assertFalse(repo.revalidateArtworkIfStale("pod-1"))
            assertEquals(0, api.rawBytesCallCount)

            // 2. Initial full + thumb fetch stores ETag/Last-Modified/checkedAtMs
            assertSame(bmpV1, repo.getArtworkBitmap("pod-1"))
            assertSame(bmpV1, repo.getThumbnailBitmap("pod-1"))
            assertEquals("\"art-v1\"", metaMap["pod-1"]?.etag)
            assertEquals(nowMs, metaMap["pod-1"]?.checkedAtMs)
            val callsAfterInitial = api.rawBytesCallCount

            // 3. Within 7d TTL, revalidateArtworkIfStale(force=false) makes 0 network calls
            nowMs += MonochromeArtworkRepository.ARTWORK_REVALIDATE_TTL_MS - 1_000L
            assertFalse(repo.revalidateArtworkIfStale("pod-1", force = false))
            assertEquals(callsAfterInitial, api.rawBytesCallCount)

            // 4. After 7d TTL: 304 NotModified updates checkedAtMs without modifying files or bumping artworkVersionFlow
            nowMs += 2_000L
            nextConditionalResult = ConditionalFetchResult.NotModified(
                etag = "\"art-v1\"",
                lastModified = "Tue, 08 Dec 2026 00:00:00 GMT",
            )
            assertFalse(repo.revalidateArtworkIfStale("pod-1", force = false))
            assertEquals(callsAfterInitial + 1, api.rawBytesCallCount)
            assertEquals("\"art-v1\"", api.conditionalRawBytesCalls.last().second)
            assertEquals(nowMs, metaMap["pod-1"]?.checkedAtMs)
            assertEquals("Tue, 08 Dec 2026 00:00:00 GMT", metaMap["pod-1"]?.lastModified)
            assertEquals(0L, repo.artworkVersionFlow.value)

            // 5. force=true bypasses 7d TTL; 200 Modified replaces BOTH full & thumb files, evicts RAM, and bumps artworkVersionFlow
            nextConditionalResult = ConditionalFetchResult.Modified(
                value = byteArrayOf(2, 2, 2),
                etag = "\"art-v2\"",
                lastModified = "Wed, 09 Dec 2026 00:00:00 GMT",
            )
            assertTrue(repo.revalidateArtworkIfStale("pod-1", force = true))
            assertEquals(1L, repo.artworkVersionFlow.value)
            assertEquals("\"art-v2\"", metaMap["pod-1"]?.etag)
            assertArrayEquals(byteArrayOf(2, 2, 2, 10), repo.cachedFileFor("pod-1", isPreview = false).readBytes())
            assertArrayEquals(byteArrayOf(2, 2, 2, 20), repo.cachedFileFor("pod-1", isPreview = true).readBytes())
            assertNull("Stale full bitmap must be evicted from RAM", repo.peekCachedBitmapOrNull("pod-1"))
            assertNull("Stale thumb bitmap must be evicted from RAM", repo.peekCachedThumbnailOrNull("pod-1"))
            assertSame(bmpV2, repo.getArtworkBitmap("pod-1"))

            // 6. Offline skips revalidation cleanly
            network.setState(isConnected = false)
            val callsBeforeOffline = api.rawBytesCallCount
            assertFalse(repo.revalidateArtworkIfStale("pod-1", force = true))
            assertEquals(callsBeforeOffline, api.rawBytesCallCount)

            // 7. clearCache clears metadataStore as well
            repo.clearCache()
            assertTrue(metaMap.isEmpty())
        }

    @Test
    fun `revalidateArtworkIfStale HTTP 200 removes stale sibling mode disk files and avoids clobbering ETag or checkedAtMs on sibling fetches`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 20_000_000L
            var colorMode = false
            val metaMap = LinkedHashMap<String, ArtworkCacheMetaEntity>()
            val metadataStore = object : ArtworkCacheMetadataStore {
                override suspend fun get(podcastUuid: String): ArtworkCacheMetaEntity? = metaMap[podcastUuid]
                override suspend fun upsert(meta: ArtworkCacheMetaEntity) {
                    metaMap[meta.podcastUuid] = meta
                }
                override suspend fun clear() {
                    metaMap.clear()
                }
            }
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bmpV1 = allocateTestBitmap()
            val bmpV2 = allocateTestBitmap()
            var currentResult: ConditionalFetchResult<ByteArray> = ConditionalFetchResult.Modified(
                value = byteArrayOf(1, 1, 1),
                etag = "\"full-v1\"",
                lastModified = "Mon, 01 Dec 2026 00:00:00 GMT",
            )
            val api = FakePocketCastsApi().apply {
                onFetchRawBytesConditional = { url, _, _ ->
                    // Simulate thumbnails returning a different/shorter ETag than full-res
                    if ("/200/" in url && currentResult is ConditionalFetchResult.Modified) {
                        ConditionalFetchResult.Modified(
                            value = (currentResult as ConditionalFetchResult.Modified).value,
                            etag = "\"thumb-etag\"",
                            lastModified = null,
                        )
                    } else {
                        currentResult
                    }
                }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                colorModeProvider = { colorMode },
                clockMs = { nowMs },
                imageTranscoder = { raw -> raw + byteArrayOf(10) },
                colorImageTranscoder = { raw -> raw + byteArrayOf(11) },
                thumbnailImageTranscoder = { raw -> raw + byteArrayOf(20) },
                thumbnailColorImageTranscoder = { raw -> raw + byteArrayOf(21) },
                bitmapDecoder = { bytes -> if (bytes.firstOrNull() == 2.toByte()) bmpV2 else bmpV1 },
                thumbnailBitmapDecoder = { bytes -> if (bytes.firstOrNull() == 2.toByte()) bmpV2 else bmpV1 },
                metadataStore = metadataStore,
                networkMonitor = network,
            )

            // 1. Fetch mono full -> stores full ETag + checkedAtMs
            assertSame(bmpV1, repo.getArtworkBitmap("pod-sib-swr"))
            assertEquals("\"full-v1\"", metaMap["pod-sib-swr"]?.etag)
            val initialCheckedAt = metaMap["pod-sib-swr"]?.checkedAtMs
            assertEquals(nowMs, initialCheckedAt)

            // 2. Advance clock and fetch mono thumb + color full + color thumb -> must NOT clobber full ETag or bump checkedAtMs!
            nowMs += 60_000L
            assertSame(bmpV1, repo.getThumbnailBitmap("pod-sib-swr"))
            colorMode = true
            assertSame(bmpV1, repo.getArtworkBitmap("pod-sib-swr"))
            assertSame(bmpV1, repo.getThumbnailBitmap("pod-sib-swr"))
            assertEquals("\"full-v1\"", metaMap["pod-sib-swr"]?.etag)
            assertEquals(initialCheckedAt, metaMap["pod-sib-swr"]?.checkedAtMs)
            assertTrue(repo.cachedFileFor("pod-sib-swr", colorMode = false, isPreview = false).exists())
            assertTrue(repo.cachedFileFor("pod-sib-swr", colorMode = false, isPreview = true).exists())
            assertTrue(repo.cachedFileFor("pod-sib-swr", colorMode = true, isPreview = false).exists())
            assertTrue(repo.cachedFileFor("pod-sib-swr", colorMode = true, isPreview = true).exists())

            // 3. Switch back to mono mode and revalidate with HTTP 200 Modified (v2)
            colorMode = false
            nowMs += 60_000L
            currentResult = ConditionalFetchResult.Modified(
                value = byteArrayOf(2, 2, 2),
                etag = "\"full-v2\"",
                lastModified = "Tue, 02 Dec 2026 00:00:00 GMT",
            )
            assertTrue(repo.revalidateArtworkIfStale("pod-sib-swr", force = true))

            // Mono full + thumb updated to v2; color (!modeNow) full + thumb MUST be deleted from disk & RAM!
            assertArrayEquals(byteArrayOf(2, 2, 2, 10), repo.cachedFileFor("pod-sib-swr", colorMode = false, isPreview = false).readBytes())
            assertArrayEquals(byteArrayOf(2, 2, 2, 20), repo.cachedFileFor("pod-sib-swr", colorMode = false, isPreview = true).readBytes())
            assertFalse(
                "Stale sibling-mode (!modeNow) full disk file must be removed on 200 Modified",
                repo.cachedFileFor("pod-sib-swr", colorMode = true, isPreview = false).exists(),
            )
            assertFalse(
                "Stale sibling-mode (!modeNow) thumbnail disk file must be removed on 200 Modified",
                repo.cachedFileFor("pod-sib-swr", colorMode = true, isPreview = true).exists(),
            )
            colorMode = true
            assertNull("Stale sibling-mode RAM full bitmap must be evicted", repo.peekCachedBitmapOrNull("pod-sib-swr"))
            assertNull("Stale sibling-mode RAM thumb bitmap must be evicted", repo.peekCachedThumbnailOrNull("pod-sib-swr"))
            // Switching to color mode now fetches fresh v2 artwork instead of serving stuck v1!
            assertSame(bmpV2, repo.getArtworkBitmap("pod-sib-swr"))
            assertArrayEquals(byteArrayOf(2, 2, 2, 11), repo.cachedFileFor("pod-sib-swr", colorMode = true, isPreview = false).readBytes())
        }

    @Test
    fun `concurrent clearCache prevents artwork_cache_meta resurrection`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val metaMap = LinkedHashMap<String, ArtworkCacheMetaEntity>()
            val metadataStore = object : ArtworkCacheMetadataStore {
                override suspend fun get(podcastUuid: String): ArtworkCacheMetaEntity? = metaMap[podcastUuid]
                override suspend fun upsert(meta: ArtworkCacheMetaEntity) {
                    metaMap[meta.podcastUuid] = meta
                }
                override suspend fun clear() {
                    metaMap.clear()
                }
            }
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val fetchEntered = CompletableDeferred<Unit>()
            val fetchRelease = CompletableDeferred<ConditionalFetchResult<ByteArray>>()
            val api = FakePocketCastsApi().apply {
                onFetchRawBytesConditional = { _, _, _ ->
                    fetchEntered.complete(Unit)
                    fetchRelease.await()
                }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
                bitmapDecoder = { allocateTestBitmap() },
                metadataStore = metadataStore,
                networkMonitor = network,
            )

            // 1. In-flight getArtworkBitmap raced by clearCache() must NOT resurrect artwork_cache_meta
            val inFlightFetch = async(dispatcher) {
                repo.getArtworkBitmap("pod-meta-race")
            }
            fetchEntered.await()
            repo.clearCache()
            fetchRelease.complete(
                ConditionalFetchResult.Modified(
                    value = byteArrayOf(1, 2, 3),
                    etag = "\"leaked-v1\"",
                ),
            )
            assertNull(inFlightFetch.await())
            assertTrue("artwork_cache_meta must remain empty after concurrent clearCache", metaMap.isEmpty())
            assertFalse(repo.cachedFileFor("pod-meta-race").exists())

            // 2. Seed cached artwork, then race revalidateArtworkIfStale (304) with clearCache() -> zero resurrection!
            val seedFile = repo.cachedFileFor("pod-reval-race", colorMode = false, isPreview = false)
            seedFile.parentFile?.mkdirs()
            seedFile.writeBytes(byteArrayOf(5, 6, 7))
            val revalEntered = CompletableDeferred<Unit>()
            val revalRelease = CompletableDeferred<ConditionalFetchResult<ByteArray>>()
            api.onFetchRawBytesConditional = { _, _, _ ->
                revalEntered.complete(Unit)
                revalRelease.await()
            }
            val inFlightReval = async(dispatcher) {
                repo.revalidateArtworkIfStale("pod-reval-race", force = true)
            }
            revalEntered.await()
            repo.clearCache()
            revalRelease.complete(ConditionalFetchResult.NotModified(etag = "\"leaked-304\""))
            assertFalse(inFlightReval.await())
            assertTrue("artwork_cache_meta must not be resurrected by stale 304 after clearCache", metaMap.isEmpty())
        }

    @Test
    fun `MonochromeArtworkRepository requests 960px first and prunes legacy v1 png cache files`() = runTest {
        val tmpDir = tempFolder.newFolder("art_v2_cache_test")
        val requestedUrls = mutableListOf<String>()
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = { url ->
                requestedUrls.add(url)
                byteArrayOf(1, 2, 3, 4)
            }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tmpDir,
            api = api,
            imageTranscoder = { raw -> raw },
        )
        // Pre-populate legacy .png file on disk (same safe stem as pod-1)
        val v2File = repo.cachedFileFor("pod-1")
        assertTrue(v2File.name.endsWith(".v2.png"))
        val legacyV1File = File(tmpDir, v2File.name.removeSuffix(".v2.png") + ".png").apply {
            writeBytes(byteArrayOf(9, 9))
        }

        // Legacy .png file must NOT satisfy v2 lookup; 960px URL is fetched first
        val fetched = repo.getArtworkPngBytes("pod-1")
        assertEquals(listOf(1.toByte(), 2, 3, 4), fetched?.toList())
        assertEquals(
            listOf("https://static.pocketcasts.com/discover/images/webp/960/pod-1.webp"),
            requestedUrls,
        )
        assertTrue(v2File.exists())

        // Pruning cleans up legacy .png files while keeping active .v2.png files
        repo.pruneOrphanedArtwork(setOf("pod-1"))
        assertTrue(v2File.exists())
        assertTrue(!legacyV1File.exists())
    }

    @Test
    fun `MonochromeArtworkRepository isolates color and mono caches and prunes both suffixes`() = runTest {
        val tmpDir = tempFolder.newFolder("art_color_cache_test")
        var isColorMode = false
        var online = true
        val api = FakePocketCastsApi().apply {
            onFetchRawBytes = {
                if (online) byteArrayOf(7, 8, 9) else throw java.io.IOException("offline")
            }
        }
        val repo = MonochromeArtworkRepository(
            artworkDir = tmpDir,
            api = api,
            colorModeProvider = { isColorMode },
            imageTranscoder = { raw -> raw + byteArrayOf(0x01) },
            colorImageTranscoder = { raw -> raw + byteArrayOf(0x02) },
        )

        // 1. Monochrome mode stores .v2.png
        val monoBytes = repo.getArtworkPngBytes("pod-1")
        assertEquals(listOf<Byte>(7, 8, 9, 1), monoBytes?.toList())
        val monoFile = repo.cachedFileFor("pod-1", colorMode = false)
        assertTrue(monoFile.name.endsWith(".v2.png"))
        assertTrue(monoFile.exists())

        // 2. Toggle color mode while offline falls back to .v2.png without creating .color.png
        isColorMode = true
        online = false
        val colorFile = repo.cachedFileFor("pod-1", colorMode = true)
        assertTrue(colorFile.name.endsWith(".color.png"))
        val fallbackBytes = repo.getArtworkPngBytes("pod-1")
        assertEquals(listOf<Byte>(7, 8, 9, 1), fallbackBytes?.toList())
        assertTrue(!colorFile.exists())

        // 3. Back online: color mode clears failure cooldown and fetches/stores .color.png separately in RAM and disk
        online = true
        repo.clearFailureCooldowns()
        val colorBytes = repo.getArtworkPngBytes("pod-1")
        assertEquals(listOf<Byte>(7, 8, 9, 2), colorBytes?.toList())
        assertTrue(colorFile.exists())
        assertEquals(listOf<Byte>(7, 8, 9, 2), repo.getCachedPngBytesOrNull("pod-1")?.toList())

        isColorMode = false
        assertEquals(listOf<Byte>(7, 8, 9, 1), repo.getCachedPngBytesOrNull("pod-1")?.toList())

        // 4. Orphan pruning retains both .v2.png and .color.png for active pod-1 and removes both for pod-orphan
        val orphanMono = repo.cachedFileFor("pod-orphan", colorMode = false).apply { writeBytes(byteArrayOf(1)) }
        val orphanColor = repo.cachedFileFor("pod-orphan", colorMode = true).apply { writeBytes(byteArrayOf(2)) }
        repo.pruneOrphanedArtwork(setOf("pod-1"))
        assertTrue(monoFile.exists())
        assertTrue(colorFile.exists())
        assertTrue(!orphanMono.exists())
        assertTrue(!orphanColor.exists())
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}
