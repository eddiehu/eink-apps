package com.epod.reader.data

import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.test.allocateTestBitmap
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.DocBlock
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testMinifluxAccount
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ViewerHighResImageCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun writeZipEntries(dest: File, entries: Map<String, ByteArray?>): File {
        dest.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (bytes != null) {
                    zos.write(bytes)
                }
                zos.closeEntry()
            }
        }
        return dest
    }

    private fun bookDoc(id: String, epubFile: File): ReaderDocumentEntity =
        ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = "rw_1",
            remoteId = id,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Test Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

    private fun articleDoc(id: String): ReaderDocumentEntity =
        ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = id,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Test Article",
            isDownloaded = true,
        )

    @Test
    fun epubViewerImage_upgradesLargeAssetOfflineSkipsSmallWithNoopAndRejectsZipSlipOrPixelBomb() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("viewer_epub_test")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        val inlineDir = File(cacheDir, "epub_assets/book_1").apply { mkdirs() }

        val hiResPng = ReaderTestFixtures.makeValidPngHeader(2_400, 1_800) + ByteArray(256) { 1 }
        val smallPng = ReaderTestFixtures.makeValidPngHeader(800, 600) + ByteArray(64) { 2 }
        val bombPng = ReaderTestFixtures.makeValidPngHeader(7_000, 7_000) + ByteArray(64) { 3 } // 49MP > 48MP
        val epubFile = writeZipEntries(
            dest = File(filesDir, "books/book_1.epub"),
            entries = mapOf(
                "OEBPS/images/hires.png" to hiResPng,
                "OEBPS/images/small.png" to smallPng,
                "OEBPS/images/bomb.png" to bombPng,
                "OEBPS/images/dir/" to null,
            ),
        )

        val existingHiResInline = File(inlineDir, "hires.v2.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(1_080, 810))
        }
        val existingSmallInline = File(inlineDir, "small.v2.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(800, 600))
        }

        val transcodeCalls = AtomicInteger(0)
        val recordedTargetBounds = mutableListOf<Pair<Int, Int>>()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = FakeAssetDownloader(), // zero network assets -> proves offline
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, maxW, maxH ->
                transcodeCalls.incrementAndGet()
                recordedTargetBounds += maxW to maxH
                ReaderTestFixtures.makeValidPngHeader(maxW, maxH) + ByteArray(raw.size.coerceAtMost(128))
            },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = FakeAssetDownloader(),
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS },
        )
        val doc = bookDoc("book_1", epubFile)

        // 1. >1080px EPUB image upgrades offline and caches result
        val hiResBlock = DocBlock.ImageBlock(
            src = "OEBPS/images/hires.png",
            localPath = existingHiResInline.absolutePath,
            intrinsicWidth = 1_080,
            intrinsicHeight = 810,
        )
        val upgraded = dm.getOrFetchViewerHighResImage(doc, hiResBlock)
        assertNotNull(upgraded)
        assertEquals(2_400, upgraded!!.widthPx)
        assertEquals(1_800, upgraded.heightPx)
        assertTrue(File(upgraded.localPath).exists())
        assertEquals(1, transcodeCalls.get())
        assertEquals(listOf(2_400 to 1_800), recordedTargetBounds)

        // Repeat open hits disk cache without re-extracting or re-transcoding
        val cachedHit = dm.getOrFetchViewerHighResImage(doc, hiResBlock)
        assertEquals(upgraded, cachedHit)
        assertEquals(1, transcodeCalls.get())

        // 2. <=1080px EPUB image matching inline full-res skips upgrade & writes .vnoop.m marker
        val smallBlock = DocBlock.ImageBlock(
            src = "OEBPS/images/small.png",
            localPath = existingSmallInline.absolutePath,
            intrinsicWidth = 800,
            intrinsicHeight = 600,
        )
        assertNull(dm.getOrFetchViewerHighResImage(doc, smallBlock))
        assertEquals(1, transcodeCalls.get())
        val smallNoop = dm.viewerNoopMarkerFile("epub:book_1:OEBPS/images/small.png", colorMode = false)
        assertTrue("Expected .vnoop.m marker for already-original EPUB image", smallNoop.exists())
        // Deleting the epub and re-calling still short-circuits via .vnoop.m without error
        assertNull(dm.getOrFetchViewerHighResImage(doc, smallBlock))

        // 3. Zip-slip, leading slash, encoded traversal, missing entry, directory entry, and pixel-bomb all return null
        val invalidSrcs = listOf(
            "../OEBPS/images/hires.png",
            "OEBPS/../../secret.png",
            "OEBPS/%2e%2e/images/hires.png",
            "/OEBPS/images/hires.png",
            "OEBPS/images/missing.png",
            "OEBPS/images/dir/",
            "OEBPS/images/bomb.png",
        )
        for (badSrc in invalidSrcs) {
            assertNull(
                "Expected null for invalid/unsafe EPUB image src=$badSrc",
                dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = badSrc)),
            )
        }
        assertEquals(1, transcodeCalls.get())
    }

    @Test
    fun articleViewerImage_upgradesLargeAndSmPreviewMarksNoopServesOfflineAndSeparatesTransientVsPermanentErrors() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("viewer_article_test")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        val inlineDir = File(filesDir, "article_images/art_1").apply { mkdirs() }

        val hiResUrl = "https://cdn.example.com/photo-hires.png"
        val smPreviewUrl = "https://cdn.example.com/photo-small-preview.png"
        val alreadyOrigUrl = "https://cdn.example.com/logo-800.png"
        val transientUrl = "https://cdn.example.com/flaky.png"
        val notFoundUrl = "https://cdn.example.com/missing-404.png"
        val forbiddenUrl = "https://cdn.example.com/denied-403.png"

        val streamCallsByUrl = mutableMapOf<String, Int>()
        var failTransient = true
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                hiResUrl to (ReaderTestFixtures.makeValidPngHeader(2_800, 2_100) + ByteArray(200) { 1 }),
                smPreviewUrl to (ReaderTestFixtures.makeValidPngHeader(800, 600) + ByteArray(100) { 2 }),
                alreadyOrigUrl to (ReaderTestFixtures.makeValidPngHeader(800, 600) + ByteArray(100) { 3 }),
                transientUrl to (ReaderTestFixtures.makeValidPngHeader(2_000, 1_500) + ByteArray(100) { 4 }),
            ),
            onStreamHook = { url ->
                streamCallsByUrl[url] = (streamCallsByUrl[url] ?: 0) + 1
                when (url) {
                    transientUrl -> if (failTransient) throw IOException("Offline / timeout")
                    forbiddenUrl -> throw BackendException.Unauthorized(403, "403 forbidden")
                }
            },
        )

        var colorMode = false
        val recordedColorQualities = mutableListOf<Int>()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { colorMode },
            imageTranscoder = { _, maxW, maxH ->
                ReaderTestFixtures.makeValidPngHeader(maxW, maxH) + ByteArray(64)
            },
            compressedColorTranscoder = { _, maxW, maxH, quality ->
                recordedColorQualities += quality
                ReaderTestFixtures.makeValidPngHeader(maxW, maxH) + ByteArray(64)
            },
        )
        var now = DEFAULT_TEST_NOW_MS
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            nowMs = { now },
        )
        val doc = articleDoc("art_1")

        // 1. >1080px image upgrades and then serves from disk offline on repeat open
        val hiResInline = File(inlineDir, "hires.v2.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(1_080, 810))
        }
        val hiResBlock = DocBlock.ImageBlock(
            src = hiResUrl,
            localPath = hiResInline.absolutePath,
            intrinsicWidth = 1_080,
            intrinsicHeight = 810,
        )
        val upgradedHiRes = dm.getOrFetchViewerHighResImage(doc, hiResBlock)
        assertNotNull(upgradedHiRes)
        assertEquals(2_800, upgradedHiRes!!.widthPx)
        assertEquals(2_100, upgradedHiRes.heightPx)
        assertEquals(1, streamCallsByUrl[hiResUrl])

        // Remove remote asset to simulate offline -> repeat open hits local viewer cache
        assetDownloader.binaryAssets.remove(hiResUrl)
        val offlineHit = dm.getOrFetchViewerHighResImage(doc, hiResBlock)
        assertEquals(upgradedHiRes, offlineHit)
        assertEquals(1, streamCallsByUrl[hiResUrl])

        // 2. .sm.* preview MUST upgrade even when source <= 1080px (and uses Q92 in color mode!)
        colorMode = true
        val smPreviewFile = File(inlineDir, "smallprev.sm.color.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(800, 600))
        }
        val upgradedSm = dm.getOrFetchViewerHighResImage(
            doc,
            DocBlock.ImageBlock(
                src = smPreviewUrl,
                localPath = smPreviewFile.absolutePath,
                intrinsicWidth = 800,
                intrinsicHeight = 600,
            ),
        )
        assertNotNull("Expected .sm.* preview to upgrade even when <=1080px", upgradedSm)
        assertEquals(800, upgradedSm!!.widthPx)
        assertEquals(600, upgradedSm.heightPx)
        assertEquals(listOf(MonochromeLuminanceConverter.VIEWER_COLOR_JPEG_QUALITY), recordedColorQualities)
        colorMode = false

        // 3. Source <= existing full-res writes .vnoop.m and skips future fetches
        val origInline = File(inlineDir, "logo.v2.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(800, 600))
        }
        val origBlock = DocBlock.ImageBlock(
            src = alreadyOrigUrl,
            localPath = origInline.absolutePath,
            intrinsicWidth = 800,
            intrinsicHeight = 600,
        )
        assertNull(dm.getOrFetchViewerHighResImage(doc, origBlock))
        assertEquals(1, streamCallsByUrl[alreadyOrigUrl])
        assertTrue(dm.viewerNoopMarkerFile("url:$alreadyOrigUrl", colorMode = false).exists())
        // Repeat open does NOT hit network
        assertNull(dm.getOrFetchViewerHighResImage(doc, origBlock))
        assertEquals(1, streamCallsByUrl[alreadyOrigUrl])

        // 4. Transient IOException does NOT write .vfail; retry when back online succeeds
        val transientBlock = DocBlock.ImageBlock(src = transientUrl)
        assertNull(dm.getOrFetchViewerHighResImage(doc, transientBlock))
        assertFalse(dm.viewerFailMarkerFile("url:$transientUrl").exists())
        failTransient = false
        val recovered = dm.getOrFetchViewerHighResImage(doc, transientBlock)
        assertNotNull(recovered)
        assertEquals(2_000, recovered!!.widthPx)
        assertEquals(1_500, recovered.heightPx)

        // 5. Permanent 404 & 403 write .vfail markers and suppress repeat fetches within TTL
        assertNull(dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = notFoundUrl)))
        assertTrue(dm.viewerFailMarkerFile("url:$notFoundUrl").exists())
        assertEquals(1, streamCallsByUrl[notFoundUrl])
        assertNull(dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = notFoundUrl)))
        assertEquals(1, streamCallsByUrl[notFoundUrl])

        assertNull(dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = forbiddenUrl)))
        assertTrue(dm.viewerFailMarkerFile("url:$forbiddenUrl").exists())
        assertEquals(1, streamCallsByUrl[forbiddenUrl])
        assertNull(dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = forbiddenUrl)))
        assertEquals(1, streamCallsByUrl[forbiddenUrl])
    }

    @Test
    fun viewerHighResCache_respectsGenerationInvalidationPrunesLruAndIntegratesWithClearAndStorageStats() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("viewer_lru_gen_test")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }

        val urlA = "https://cdn.example.com/a.png"
        val urlB = "https://cdn.example.com/b.png"
        val urlC = "https://cdn.example.com/c.png"
        val urlRaced = "https://cdn.example.com/raced.png"

        val enteredRaced = CompletableDeferred<Unit>()
        val releaseRaced = CompletableDeferred<Unit>()
        val payload2k = ReaderTestFixtures.makeValidPngHeader(2_000, 1_500) + ByteArray(400) { 7 }

        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                urlA to payload2k,
                urlB to payload2k,
                urlC to payload2k,
                urlRaced to payload2k,
            ),
            onStreamHook = { url ->
                if (url == urlRaced) {
                    enteredRaced.complete(Unit)
                    releaseRaced.await()
                }
            },
        )

        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            // Each cached file is exactly 500 bytes so 2 files = 1000 bytes <= 1100 cap, 3rd evicts oldest
            imageTranscoder = { _, maxW, maxH ->
                val header = ReaderTestFixtures.makeValidPngHeader(maxW, maxH)
                header + ByteArray(500 - header.size) { 5 }
            },
        )
        var now = DEFAULT_TEST_NOW_MS
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            maxViewerCacheTotalBytes = 1_100L,
            nowMs = { now },
        )
        val doc = articleDoc("art_lru")

        // 1. Populate A (t=0) and B (t=+10s)
        val resA = dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = urlA))
        assertNotNull(resA)
        now += 10_000L
        val resB = dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = urlB))
        assertNotNull(resB)

        // Touch A (t=+20s) so B becomes the LRU victim
        now += 10_000L
        assertEquals(resA, dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = urlA)))

        // Storage stats include viewerImagesCacheDir under articleBytes (2 * 500 = 1000 bytes)
        val statsBeforeEvict = dm.computeStorageStats()
        assertEquals(1_000L, statsBeforeEvict.articleBytes)

        // Populate C (t=+30s): total 1500 > 1100 cap -> B evicted, A and C retained
        now += 10_000L
        val resC = dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = urlC))
        assertNotNull(resC)
        assertTrue("Touched A should survive LRU eviction", File(resA!!.localPath).exists())
        assertFalse("Untouched oldest B should be evicted by LRU", File(resB!!.localPath).exists())
        assertTrue("Newly written C must be kept", File(resC!!.localPath).exists())

        // 2. Generation invalidation: clearAllLocalFiles() during in-flight fetch prevents resurrection
        val racedJob = async {
            dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = urlRaced))
        }
        testScheduler.runCurrent()
        assertTrue("In-flight fetch should have entered network stream", enteredRaced.isCompleted)

        dm.clearAllLocalFiles()
        releaseRaced.complete(Unit)
        assertNull("Stale in-flight viewer fetch must return null after clearAllLocalFiles", racedJob.await())
        assertEquals(
            "viewerImagesCacheDir must remain empty after clearAllLocalFiles + stale completion",
            0,
            dm.viewerImagesCacheDir.listFiles()?.size ?: 0,
        )
        assertEquals(0L, dm.computeStorageStats().articleBytes)
    }

    @Test
    fun monochromeArtworkRepository_decodeLocalFileBitmapCustomBoundsUsesDistinctRamKeyAndClampsToMaxDecodeDim() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("repo_custom_bounds_test")
        val imgFile = File(tempDir, "hero.v2.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(2_400, 1_800))
        }

        val defaultBmp = allocateTestBitmap()
        val viewerBmp = allocateTestBitmap()
        val defaultCalls = AtomicInteger(0)
        val sizedCalls = mutableListOf<Pair<Int, Int>>()

        val repo = MonochromeArtworkRepository(
            coversDir = File(tempDir, "covers").apply { mkdirs() },
            assetDownloader = FakeAssetDownloader(),
            ioDispatcher = ioDispatcher,
            bitmapDecoder = {
                defaultCalls.incrementAndGet()
                defaultBmp
            },
            sizedBitmapDecoder = { _, maxW, maxH ->
                sizedCalls += maxW to maxH
                viewerBmp
            },
        )

        // Default decode uses bitmapDecoder and default RAM key
        assertSame(defaultBmp, repo.decodeLocalFileBitmap(imgFile.absolutePath))
        assertSame(defaultBmp, repo.peekLocalFileBitmap(imgFile.absolutePath))
        assertEquals(1, defaultCalls.get())
        assertTrue(sizedCalls.isEmpty())

        // Viewer decode (2048x2048) misses default key, calls sizedBitmapDecoder, and caches separately
        assertNull(repo.peekLocalFileBitmap(imgFile.absolutePath, maxWidthPx = 2_048, maxHeightPx = 2_048))
        assertSame(viewerBmp, repo.decodeLocalFileBitmap(imgFile.absolutePath, maxWidthPx = 2_048, maxHeightPx = 2_048))
        assertSame(viewerBmp, repo.peekLocalFileBitmap(imgFile.absolutePath, maxWidthPx = 2_048, maxHeightPx = 2_048))
        assertEquals(listOf(2_048 to 2_048), sizedCalls)

        // Oversized bounds clamp to MAX_INLINE_DECODE_DIM_PX (2048) and hit the same clamped RAM key
        assertSame(viewerBmp, repo.peekLocalFileBitmap(imgFile.absolutePath, maxWidthPx = 4_096, maxHeightPx = 4_096))
        assertSame(viewerBmp, repo.decodeLocalFileBitmap(imgFile.absolutePath, maxWidthPx = 4_096, maxHeightPx = 4_096))
        assertEquals(1, sizedCalls.size)

        // Default and viewer cache entries coexist without colliding
        assertSame(defaultBmp, repo.peekLocalFileBitmap(imgFile.absolutePath))
        assertNotSame(defaultBmp, repo.peekLocalFileBitmap(imgFile.absolutePath, 2_048, 2_048))

        // pruneOrphanedCovers preserves both "file:" RAM keys
        repo.pruneOrphanedCovers(emptySet())
        assertSame(defaultBmp, repo.peekLocalFileBitmap(imgFile.absolutePath))
        assertSame(viewerBmp, repo.peekLocalFileBitmap(imgFile.absolutePath, 2_048, 2_048))
    }

    @Test
    fun articleViewerImage_attachesLocalOriginAccountWithoutSameOriginAuthForMiniflux() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("viewer_miniflux_account_test")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }

        val imgUrl = "http://miniflux.lan:8080/media/chart.png"
        val minifluxAccount = testMinifluxAccount(serverBaseUrl = "http://miniflux.lan:8080")
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                imgUrl to (ReaderTestFixtures.makeValidPngHeader(2_000, 1_200) + ByteArray(64)),
            ),
        )
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { _, maxW, maxH -> ReaderTestFixtures.makeValidPngHeader(maxW, maxH) + ByteArray(64) },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, id ->
                if (id == minifluxAccount.id) ResolvedTabBackend(account = minifluxAccount) else null
            },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
        )
        val doc = ReaderDocumentEntity(
            id = "mf_1:42",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = minifluxAccount.id.value,
            remoteId = "42",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Miniflux Post",
        )

        val result = dm.getOrFetchViewerHighResImage(doc, DocBlock.ImageBlock(src = imgUrl))
        assertNotNull(result)
        assertEquals(minifluxAccount, assetDownloader.lastFetchAccountByUrl[imgUrl])
        assertEquals(false, assetDownloader.lastFetchIncludeAuthByUrl[imgUrl])
    }
}
