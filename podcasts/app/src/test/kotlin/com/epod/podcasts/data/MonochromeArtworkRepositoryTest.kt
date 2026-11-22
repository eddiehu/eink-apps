package com.epod.podcasts.data

import android.graphics.Bitmap
import com.epod.podcasts.testutil.FakePocketCastsApi
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MonochromeArtworkRepositoryTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("epod-artwork-repo-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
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

        // Coming back online fetches and caches color artwork cleanly
        online = true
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

    private fun allocateTestBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, Bitmap::class.java) as Bitmap
    }
}
