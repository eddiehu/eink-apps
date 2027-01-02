package com.epod.reader.data

import com.epod.eink.test.allocateTestBitmap
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.DeviceScreenMetricsPx
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

@OptIn(ExperimentalCoroutinesApi::class)
class TallImageCachingAndRegionDecodeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun prefetchAndFullResDownload_preserveTallComicResolutionWithPixelBudget() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("tall_prefetch_test")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }

        val xkcdUrl = "https://imgs.xkcd.com/comics/tall_comic.png"
        val wideStripUrl = "https://cdn.example.com/wide_tall_strip.png"
        val normalUrl = "https://cdn.example.com/normal_photo.png"

        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                xkcdUrl to ReaderTestFixtures.makeValidPngHeader(357, 6000),
                wideStripUrl to ReaderTestFixtures.makeValidPngHeader(2000, 12_000),
                normalUrl to ReaderTestFixtures.makeValidPngHeader(1200, 900),
            ),
        )

        val recordedCompressedBounds = mutableListOf<Pair<Int, Int>>()
        val recordedFullBounds = mutableListOf<Pair<Int, Int>>()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, maxW, maxH ->
                recordedFullBounds += maxW to maxH
                raw
            },
            compressedMonoTranscoder = { raw, maxW, maxH, _ ->
                recordedCompressedBounds += maxW to maxH
                raw
            },
        )

        val docDao = InMemoryReaderDocumentDao()
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS },
            screenMetricsProvider = { DeviceScreenMetricsPx(1080, 2400) },
        )

        // 1. Feed prefetch on 1080p phone: 357x6000 xkcd is saved as FINAL (.v2.png) with tall bounds >= 6000
        val feedDoc = ReaderDocumentEntity(
            id = "feedbin_1:xkcd_tall",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "feedbin_1",
            remoteId = "xkcd_tall",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Tall Comic",
            isFullTextFetched = false,
        )
        docDao.upsert(feedDoc)
        val feedHtml = """<p><img src="$xkcdUrl" alt="xkcd"/><img src="$wideStripUrl" alt="wide"/></p>"""
        assertNotNull(dm.persistInlineArticleHtml(feedDoc, feedHtml, isFullText = false, downloadInlineImages = false))
        val storedFeedDoc = docDao.getById(feedDoc.id)!!

        assertTrue(dm.prefetchFeedArticleImages(storedFeedDoc, colorMode = false, concurrency = 1))
        val xkcdFullFile = dm.articleInlineImageFile(feedDoc.id, xkcdUrl)
        assertTrue("357x6000 xkcd must be saved as final full-res file on prefetch", xkcdFullFile.exists())
        val wideFullFile = dm.articleInlineImageFile(feedDoc.id, wideStripUrl)
        assertFalse("2000x12000 strip on 1080p phone should prefetch as preview first", wideFullFile.exists())
        assertEquals(2, recordedCompressedBounds.size)
        assertEquals(1080, recordedCompressedBounds[0].first)
        assertTrue("xkcd target height must allow >= 6000px", recordedCompressedBounds[0].second >= 6000)
        assertEquals(480, recordedCompressedBounds[1].first)
        assertEquals((2_500_000L / 480L).toInt(), recordedCompressedBounds[1].second)

        // 2. Full-res inline download on Later article passes tall-aware bounds for tall strip and base bounds for normal photo
        val laterDoc = feedDoc.copy(
            id = "feedbin_1:later_tall",
            tabSlot = TabSlot.LATER.name,
            remoteId = "later_tall",
            location = DocumentLocations.LATER,
        )
        docDao.upsert(laterDoc)
        val laterHtml = """<p><img src="$wideStripUrl"/><img src="$normalUrl"/></p>"""
        assertNotNull(dm.persistInlineArticleHtml(laterDoc, laterHtml, isFullText = false, downloadInlineImages = true))
        assertEquals(2, recordedFullBounds.size)
        val wideTarget = recordedFullBounds.first { it.second > 1620 }
        val normalTarget = recordedFullBounds.first { it.second == 1620 }
        assertEquals(1080, wideTarget.first)
        assertEquals((8_000_000L / 1080L).toInt(), wideTarget.second)
        assertEquals(1080, normalTarget.first)
        assertEquals(1620, normalTarget.second)
    }

    @Test
    fun transcodeLocalImageInPlaceOrSibling_appliesTallAwareTargetBounds() {
        val tempDir = tempFolder.newFolder("epub_tall_local")
        val coversDir = File(tempDir, "covers").apply { mkdirs() }
        val epubDir = File(tempDir, "epub").apply { mkdirs() }
        val rawTall = File(epubDir, "comic.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(357, 6000))
        }

        val captured = mutableListOf<Pair<Int, Int>>()
        val repo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = FakeAssetDownloader(),
            imageTranscoder = { raw, maxW, maxH ->
                captured += maxW to maxH
                raw
            },
        )
        val sibling = repo.transcodeLocalImageInPlaceOrSibling(rawTall)
        assertNotNull(sibling)
        assertEquals(1, captured.size)
        assertEquals(MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX, captured[0].first)
        assertTrue("Expected tall EPUB bound >= 6000, got ${captured[0].second}", captured[0].second >= 6000)
    }

    @Test
    fun decodeLocalFileRegionBitmap_cachesByModeAndRectResolvesSiblingAndHonorsClearAndPrune() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("region_decode_repo")
        val coversDir = File(tempDir, "covers").apply { mkdirs() }
        val imgDir = File(tempDir, "imgs").apply { mkdirs() }
        val monoFile = File(imgDir, "comic.v2.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val colorFile = File(imgDir, "comic.color.png").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }

        var colorMode = false
        val decodeCalls = mutableListOf<Triple<String, Int, Int>>()
        val monoBmp0 = allocateTestBitmap()
        val monoBmp1 = allocateTestBitmap()
        val colorBmp0 = allocateTestBitmap()

        val repo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = FakeAssetDownloader(),
            ioDispatcher = ioDispatcher,
            colorModeProvider = { colorMode },
            regionBitmapDecoder = { file, _, srcTop, _, srcH, _, _, _, _ ->
                decodeCalls += Triple(file.name, srcTop, srcH)
                when {
                    file.name == colorFile.name -> colorBmp0
                    srcTop == 0 -> monoBmp0
                    else -> monoBmp1
                }
            },
        )

        // Invalid dimensions safely return null
        assertNull(repo.peekLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 0, 100, 480, 800))
        assertNull(repo.decodeLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 0, 480, 800))

        // First decode misses RAM cache, hits region decoder, populates RAM cache
        assertNull(repo.peekLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 700, 480, 800))
        val r0 = repo.decodeLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 700, 480, 800)
        assertSame(monoBmp0, r0)
        assertSame(monoBmp0, repo.peekLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 700, 480, 800))

        // Second decode for identical region hits RAM cache (no extra decode call)
        assertSame(monoBmp0, repo.decodeLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 700, 480, 800))
        assertEquals(1, decodeCalls.size)

        // Different srcTop caches independently
        val r1 = repo.decodeLocalFileRegionBitmap(monoFile.absolutePath, 0, 700, 357, 700, 480, 800)
        assertSame(monoBmp1, r1)
        assertEquals(2, decodeCalls.size)

        // Switching to color mode resolves sibling .color.png even when passed .v2.png path
        colorMode = true
        val c0 = repo.decodeLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 700, 480, 800)
        assertSame(colorBmp0, c0)
        assertEquals(Triple("comic.color.png", 0, 700), decodeCalls.last())

        // pruneOrphanedCovers retains region: keys
        repo.pruneOrphanedCovers(emptySet())
        assertSame(colorBmp0, repo.peekLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 700, 480, 800))

        // clearCache evicts all region entries
        repo.clearCache()
        assertNull(repo.peekLocalFileRegionBitmap(monoFile.absolutePath, 0, 0, 357, 700, 480, 800))
    }

    @Test
    fun resolveExistingImageFile_andExpectedDimsRegionDecode_handlePreviewUpgradeAndSiblingMismatch() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("region_sibling_upgrade")
        val coversDir = File(tempDir, "covers").apply { mkdirs() }
        val imgDir = File(tempDir, "imgs").apply { mkdirs() }

        // Simulate preview file deleted after background upgrade to full-res .v2.png
        val deletedPreviewPath = File(imgDir, "xkcd.sm.v2.png").absolutePath
        val upgradedFullFile = File(imgDir, "xkcd.v2.png").apply {
            writeBytes(ReaderTestFixtures.makeValidPngHeader(357, 6000))
        }
        assertEquals(
            upgradedFullFile.absolutePath,
            MonochromeArtworkRepository.resolveExistingImageFile(deletedPreviewPath, colorMode = false)?.absolutePath,
        )
        // Also resolves across modes when color sibling does not exist yet
        assertEquals(
            upgradedFullFile.absolutePath,
            MonochromeArtworkRepository.resolveExistingImageFile(deletedPreviewPath, colorMode = true)?.absolutePath,
        )
        // Missing image without any sibling returns null
        assertNull(MonochromeArtworkRepository.resolveExistingImageFile(File(imgDir, "missing.v2.png").absolutePath))

        val capturedExpected = mutableListOf<Triple<String, Int, Int>>()
        val bmpPreviewSpace = allocateTestBitmap()
        val bmpFullSpace = allocateTestBitmap()
        val repo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = FakeAssetDownloader(),
            ioDispatcher = ioDispatcher,
            regionBitmapDecoder = { file, _, _, _, _, _, _, expW, expH ->
                capturedExpected += Triple(file.name, expW, expH)
                if (expH == 3000) bmpPreviewSpace else bmpFullSpace
            },
        )

        val decodedFromStalePreviewPath = repo.decodeLocalFileRegionBitmap(
            filePath = deletedPreviewPath,
            srcLeft = 0,
            srcTop = 500,
            srcWidth = 178,
            srcHeight = 500,
            maxOutWidthPx = 480,
            maxOutHeightPx = 800,
            expectedSrcWidthPx = 178,
            expectedSrcHeightPx = 3000,
        )
        assertSame(bmpPreviewSpace, decodedFromStalePreviewPath)
        assertEquals(Triple("xkcd.v2.png", 178, 3000), capturedExpected.single())
        assertSame(
            bmpPreviewSpace,
            repo.peekLocalFileRegionBitmap(
                filePath = deletedPreviewPath,
                srcLeft = 0,
                srcTop = 500,
                srcWidth = 178,
                srcHeight = 500,
                maxOutWidthPx = 480,
                maxOutHeightPx = 800,
                expectedSrcWidthPx = 178,
                expectedSrcHeightPx = 3000,
            ),
        )
        // Distinct expectedSrcWidth/Height uses distinct RAM cache key
        assertNull(
            repo.peekLocalFileRegionBitmap(
                filePath = deletedPreviewPath,
                srcLeft = 0,
                srcTop = 500,
                srcWidth = 178,
                srcHeight = 500,
                maxOutWidthPx = 480,
                maxOutHeightPx = 800,
                expectedSrcWidthPx = 357,
                expectedSrcHeightPx = 6000,
            ),
        )
        val decodedFullSpace = repo.decodeLocalFileRegionBitmap(
            filePath = deletedPreviewPath,
            srcLeft = 0,
            srcTop = 500,
            srcWidth = 178,
            srcHeight = 500,
            maxOutWidthPx = 480,
            maxOutHeightPx = 800,
            expectedSrcWidthPx = 357,
            expectedSrcHeightPx = 6000,
        )
        assertSame(bmpFullSpace, decodedFullSpace)
        assertEquals(Triple("xkcd.v2.png", 357, 6000), capturedExpected.last())
    }
}
