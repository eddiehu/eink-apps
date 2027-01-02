package com.epod.reader.data

import com.epod.eink.storage.SafeKey
import com.epod.eink.test.allocateTestBitmap
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.DeviceScreenMetricsPx
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.content.isSupportedHttpMediaUrl
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

@OptIn(ExperimentalCoroutinesApi::class)
class ContentInlineImagePrefetchTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveCachedInlineImageFile_prefersActiveFullThenActivePreviewThenOppositeFullThenOppositePreview() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_resolve_hierarchy")
        var colorMode = false
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = FakeAssetDownloader(),
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = MonochromeArtworkRepository(
                coversDir = File(filesDir, "covers").apply { mkdirs() },
                assetDownloader = FakeAssetDownloader(),
                ioDispatcher = ioDispatcher,
                colorModeProvider = { colorMode },
            ),
            ioDispatcher = ioDispatcher,
        )

        val docId = "fb_1:img_order"
        val url = "https://cdn.test/photo.png"
        dm.articleImagesDir(docId).mkdirs()
        val monoFull = dm.articleInlineImageFile(docId, url, colorMode = false).apply { writeBytes(byteArrayOf(1)) }
        val monoPrev = dm.articleInlinePreviewImageFile(docId, url, colorMode = false).apply { writeBytes(byteArrayOf(2)) }
        val colorFull = dm.articleInlineImageFile(docId, url, colorMode = true).apply { writeBytes(byteArrayOf(3)) }
        val colorPrev = dm.articleInlinePreviewImageFile(docId, url, colorMode = true).apply { writeBytes(byteArrayOf(4)) }

        assertEquals(monoFull, dm.resolveCachedInlineImageFile(docId, url))
        monoFull.delete()
        assertEquals(monoPrev, dm.resolveCachedInlineImageFile(docId, url))
        monoPrev.delete()
        assertEquals(colorFull, dm.resolveCachedInlineImageFile(docId, url))
        colorFull.delete()
        assertEquals(colorPrev, dm.resolveCachedInlineImageFile(docId, url))
        colorPrev.delete()
        assertNull(dm.resolveCachedInlineImageFile(docId, url))
    }


    @Test
    fun prefetchFeedArticleImages_writesModeMatchedPreviewsOrFinalDeletesOppositeSiblingsAndEnforcesCaps() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_prefetch_images")
        var colorMode = false
        var metrics = DeviceScreenMetricsPx(1080, 2400)
        var wifiUpgrade = true
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val bigPng = ReaderTestFixtures.makeValidPngHeader(1200, 900)
        val smallPng = ReaderTestFixtures.makeValidPngHeader(320, 200)
        val bigUrl = "https://cdn.test/big.png"
        val smallUrl = "https://cdn.test/small.png"
        val trackerUrl = "https://cdn.test/pixel.gif"

        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                bigUrl to bigPng,
                smallUrl to smallPng,
                trackerUrl to smallPng,
            ),
        )
        val recordedCompressedSizes = ArrayList<Triple<Int, Int, Int>>()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { colorMode },
            imageTranscoder = { raw, w, h -> recordedCompressedSizes.add(Triple(w, h, 100)); raw },
            colorImageTranscoder = { raw, w, h -> recordedCompressedSizes.add(Triple(w, h, 100)); raw },
            compressedMonoTranscoder = { raw, w, h, q -> recordedCompressedSizes.add(Triple(w, h, q)); raw },
            compressedColorTranscoder = { raw, w, h, q -> recordedCompressedSizes.add(Triple(w, h, q)); raw },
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
            screenMetricsProvider = { metrics },
            canUpgradeFeedImagesOnWifi = { wifiUpgrade },
        )

        val docId = "fb_1:art_1"
        val htmlFile = dm.articleHtmlFile(docId).apply {
            parentFile?.mkdirs()
            writeText(
                """
                <img src="$bigUrl" width="1200" height="900">
                <img src="$smallUrl" width="320" height="200">
                <img src="$trackerUrl" width="1" height="1">
                """.trimIndent(),
            )
        }
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "art_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Images",
            charCount = 77,
            isFullTextFetched = false,
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        docDao.upsert(doc)

        // prepareRawInlineHtmlFile preserves charCount and writes atomically without HtmlBlockParser
        val rawPrep = dm.prepareRawInlineHtmlFile(doc, htmlFile.readText(), isFullText = false)
        assertNotNull(rawPrep)
        assertEquals(77, rawPrep!!.charCount)

        // Seed an opposite-mode file to verify deletion on write
        val staleColor = dm.articleInlineImageFile(docId, bigUrl, colorMode = true).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(9, 9))
        }

        // 1. 1080p phone mono prefetch: big -> .sm.v2.png (480x720 Q80), small -> .v2.png (1080x1620 Q80), tracker skipped
        assertTrue(dm.prefetchFeedArticleImages(doc, colorMode = false))
        assertTrue(dm.hasFeedImagePrefetchMarker(docId, colorMode = false))
        assertFalse(staleColor.exists())
        assertTrue(dm.articleInlinePreviewImageFile(docId, bigUrl, colorMode = false).exists())
        assertFalse(dm.articleInlineImageFile(docId, bigUrl, colorMode = false).exists())
        assertTrue(dm.articleInlineImageFile(docId, smallUrl, colorMode = false).exists())
        assertFalse(dm.articleInlinePreviewImageFile(docId, trackerUrl, colorMode = false).exists())
        assertFalse(dm.articleInlineImageFile(docId, trackerUrl, colorMode = false).exists())
        assertTrue(recordedCompressedSizes.any { it == Triple(480, 720, 80) })
        assertTrue(recordedCompressedSizes.any { it == Triple(1080, 1620, 80) })

        // 2. Cellular (wifiUpgrade=false) backfill must NOT delete/upgrade existing .sm.v2.png preview
        wifiUpgrade = false
        assertFalse(dm.backfillMissingInlineImages(doc))
        assertTrue(dm.articleInlinePreviewImageFile(docId, bigUrl, colorMode = false).exists())

        // 3. Failed Wi-Fi upgrade preserves .sm.v2.png preview; succeeding Wi-Fi upgrade writes .v2.png then deletes .sm.v2.png
        wifiUpgrade = true
        assetDownloader.binaryAssets.remove(bigUrl)
        assetDownloader.binaryAssets[bigUrl] = byteArrayOf(0) // invalid bytes -> transcoder returns null
        val failingArtworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers2").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
            imageTranscoder = { raw, _, _ -> if (raw.size <= 1) null else raw },
        )
        val dmFailUpgrade = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = failingArtworkRepo,
            ioDispatcher = ioDispatcher,
            screenMetricsProvider = { metrics },
            canUpgradeFeedImagesOnWifi = { true },
        )
        assertFalse(dmFailUpgrade.backfillMissingInlineImages(doc))
        assertTrue(dm.articleInlinePreviewImageFile(docId, bigUrl, colorMode = false).exists())
        assertTrue(dm.articleInlineFailMarkerFile(docId, bigUrl).exists())

        dm.articleInlineFailMarkerFile(docId, bigUrl).delete()
        assetDownloader.binaryAssets[bigUrl] = bigPng
        assertTrue(dm.backfillMissingInlineImages(doc))
        assertTrue(dm.articleInlineImageFile(docId, bigUrl, colorMode = false).exists())
        assertFalse(dm.articleInlinePreviewImageFile(docId, bigUrl, colorMode = false).exists())

        // 4. Readwise Feed excluded from prefetchFeedArticleImages; Kompakt prefetches .sm.* and upgrades on Wi-Fi open; deleteArticleImagesOnly keeps HTML
        val rwDoc = doc.copy(id = "rw_1:r1", providerId = ProviderType.READWISE.id)
        assertFalse(dm.prefetchFeedArticleImages(rwDoc, colorMode = false))

        metrics = DeviceScreenMetricsPx.KOMPAKT_DEFAULT
        val kId = "fb_1:kompakt_doc"
        val kHtml = dm.articleHtmlFile(kId).apply { writeText("""<img src="$bigUrl" width="1200" height="900">""") }
        val kDoc = doc.copy(id = kId, remoteId = "kompakt_doc", localContentPath = kHtml.absolutePath)
        assertTrue(dm.prefetchFeedArticleImages(kDoc, colorMode = false))
        assertTrue(dm.articleInlinePreviewImageFile(kId, bigUrl, colorMode = false).exists())
        assertFalse(dm.articleInlineImageFile(kId, bigUrl, colorMode = false).exists())
        assertTrue(dm.backfillMissingInlineImages(kDoc))
        assertTrue(dm.articleInlineImageFile(kId, bigUrl, colorMode = false).exists())
        assertFalse(dm.articleInlinePreviewImageFile(kId, bigUrl, colorMode = false).exists())

        dm.deleteArticleImagesOnly(kId)
        assertFalse(dm.articleImagesDir(kId).exists())
        assertTrue(kHtml.exists())
    }


    @Test
    fun monochromeArtworkRepository_decodeLocalFileBitmapPrefersFullResOverPreviewAndDoesNotCacheOppositeFallback() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("repo_decode_priority")
        val fullMonoBmp = allocateTestBitmap()
        val previewMonoBmp = allocateTestBitmap()
        val previewColorBmp = allocateTestBitmap()
        val fullMonoBytes = byteArrayOf(1, 1, 1)
        val previewMonoBytes = byteArrayOf(2, 2, 2)
        val previewColorBytes = byteArrayOf(3, 3, 3)

        var colorMode = false
        val repo = MonochromeArtworkRepository(
            coversDir = File(tempDir, "covers").apply { mkdirs() },
            assetDownloader = FakeAssetDownloader(),
            ioDispatcher = ioDispatcher,
            colorModeProvider = { colorMode },
            bitmapDecoder = { bytes ->
                when {
                    bytes.contentEquals(fullMonoBytes) -> fullMonoBmp
                    bytes.contentEquals(previewMonoBytes) -> previewMonoBmp
                    bytes.contentEquals(previewColorBytes) -> previewColorBmp
                    else -> null
                }
            },
        )
        val imgDir = File(tempDir, "article_images/doc_1").apply { mkdirs() }
        val stem = SafeKey.toSafeFileStem("https://cdn.test/photo.png")
        val previewMonoFile = File(imgDir, "$stem.sm.v2.png")
        val fullMonoFile = File(imgDir, "$stem.v2.png")
        val previewColorFile = File(imgDir, "$stem.sm.color.png")

        // 1. Offline opposite-mode fallback (.sm.color.png when mono) returns bitmap WITHOUT poisoning memoryBitmapCache
        previewColorFile.writeBytes(previewColorBytes)
        assertSame(previewColorBmp, repo.decodeLocalFileBitmap(previewMonoFile.absolutePath))
        assertNull(repo.peekLocalFileBitmap(previewMonoFile.absolutePath))

        // 2. Writing .sm.v2.png decodes mono preview & populates mono memory cache
        previewMonoFile.writeBytes(previewMonoBytes)
        assertSame(previewMonoBmp, repo.decodeLocalFileBitmap(previewMonoFile.absolutePath))
        assertSame(previewMonoBmp, repo.peekLocalFileBitmap(previewMonoFile.absolutePath))

        // 3. Clearing RAM cache and adding upgraded .v2.png resolves full-res even when called with .sm.v2.png path!
        repo.clearCache()
        fullMonoFile.writeBytes(fullMonoBytes)
        assertSame(fullMonoBmp, repo.decodeLocalFileBitmap(previewMonoFile.absolutePath))
        assertNotSame(previewMonoBmp, repo.decodeLocalFileBitmap(previewMonoFile.absolutePath))
    }


    @Test
    fun prefetchFeedArticleImages_enforces20ImageCap4MbRawCapAndAnimatedGifFrame0Marker() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_prefetch_caps_gif")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val smallPng = ReaderTestFixtures.makeValidPngHeader(600, 400)
        val assets = HashMap<String, ByteArray>()
        val imgTags25 = (1..25).joinToString("\n") { i ->
            val url = "https://cdn.test/img_$i.png"
            assets[url] = smallPng
            """<img src="$url" width="600" height="400">"""
        }

        val largePayload = smallPng + ByteArray(950_000) // ~950 KB each -> 4 fit inside 4 MiB (3.8M <= 4.19M), 5th exceeds!
        val largeUrls = (1..5).map { "https://cdn.test/big_$it.png" }.onEach { assets[it] = largePayload }
        val largeTags5 = largeUrls.joinToString("\n") { url -> """<img src="$url" width="600" height="400">""" }

        val gifUrl = "https://cdn.test/anim.gif"
        val gifBytes = ReaderTestFixtures.makeValidGif89a(width = 800, height = 600, frameCount = 2)
        assets[gifUrl] = gifBytes

        val assetDownloader = FakeAssetDownloader(binaryAssets = assets)
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
            compressedMonoTranscoder = { raw, _, _, _ -> raw },
            compressedColorTranscoder = { raw, _, _, _ -> raw },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            screenMetricsProvider = { DeviceScreenMetricsPx(1080, 2400) },
        )

        // 1. 20-image cap
        val doc25Id = "fb_1:cap20"
        val html25 = dm.articleHtmlFile(doc25Id).apply { parentFile?.mkdirs(); writeText(imgTags25) }
        val doc25 = ReaderDocumentEntity(
            id = doc25Id,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "cap20",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Cap 20",
            isDownloaded = true,
            localContentPath = html25.absolutePath,
        )
        assertTrue(dm.prefetchFeedArticleImages(doc25, colorMode = false))
        assertEquals(20, assetDownloader.streamedBytesReadByUrl.size)
        assertTrue(dm.articleInlinePreviewImageFile(doc25Id, "https://cdn.test/img_20.png", colorMode = false).exists())
        assertFalse(dm.articleInlinePreviewImageFile(doc25Id, "https://cdn.test/img_21.png", colorMode = false).exists())

        // 2. 4 MB raw byte cap (4 * ~1.05 MB fits; 5th skipped cleanly without failure marker)
        assetDownloader.streamedBytesReadByUrl.clear()
        val doc4MbId = "fb_1:cap4mb"
        val html4Mb = dm.articleHtmlFile(doc4MbId).apply { writeText(largeTags5) }
        assertTrue(dm.prefetchFeedArticleImages(doc25.copy(id = doc4MbId, remoteId = "cap4mb", localContentPath = html4Mb.absolutePath), colorMode = false, concurrency = 1))
        val savedBigCount = largeUrls.count { url ->
            dm.articleInlinePreviewImageFile(doc4MbId, url, colorMode = false).exists()
        }
        assertEquals(4, savedBigCount)
        assertFalse(dm.articleInlineFailMarkerFile(doc4MbId, largeUrls.last()).exists())

        // 3. Animated GIF Frame-0 extraction + .anim marker
        val docGifId = "fb_1:gif0"
        val htmlGif = dm.articleHtmlFile(docGifId).apply { writeText("""<img src="$gifUrl" width="800" height="600">""") }
        assertTrue(dm.prefetchFeedArticleImages(doc25.copy(id = docGifId, remoteId = "gif0", localContentPath = htmlGif.absolutePath), colorMode = false))
        assertTrue(dm.articleInlinePreviewImageFile(docGifId, gifUrl, colorMode = false).exists())
        assertTrue(dm.articleInlineAnimatedMarkerFile(docGifId, gifUrl).exists())
    }


    @Test
    fun prefetchFeedArticleImages_enforcesConcurrent4WayByteBudgetAndSeparatesBudgetFromHttpOrCorruptFailures() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_concurrent_budget_fail")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val smallPng = ReaderTestFixtures.makeValidPngHeader(800, 600)
        // 4 * 900 KB = 3.6 MB; 5th image is 900 KB (> remaining ~594 KB under 4 MiB)
        val chunk900Kb = smallPng + ByteArray(900_000)
        val assets = HashMap<String, ByteArray>()
        val urls = (1..5).map { "https://cdn.test/conc_$it.png" }
        for (u in urls) assets[u] = chunk900Kb

        val assetDownloader = FakeAssetDownloader(binaryAssets = assets)
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
            compressedMonoTranscoder = { raw, _, _, _ -> raw },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            screenMetricsProvider = { DeviceScreenMetricsPx(1080, 2400) },
        )

        // 1. Concurrent 4-way prefetch strictly obeys 4 MiB raw budget without writing .fail for budget cut
        val docId = "fb_1:conc_budget"
        val html = dm.articleHtmlFile(docId).apply {
            parentFile?.mkdirs()
            writeText(urls.joinToString("\n") { """<img src="$it" width="800" height="600">""" })
        }
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "conc_budget",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Concurrent Budget",
            isDownloaded = true,
            localContentPath = html.absolutePath,
        )
        assertTrue(dm.prefetchFeedArticleImages(doc, colorMode = false, concurrency = 4))
        val savedCount = urls.count { dm.articleInlinePreviewImageFile(docId, it, colorMode = false).exists() }
        assertEquals(4, savedCount)
        assertTrue(assetDownloader.streamedBytesReadByUrl.values.sum() <= ContentDownloadManager.DEFAULT_FEED_PREFETCH_MAX_RAW_BYTES)
        for (u in urls) {
            assertFalse("Budget exhaustion must never write .fail marker", dm.articleInlineFailMarkerFile(docId, u).exists())
        }

        // 2. Non-budget HTTP 404 & corrupt image on image #2 MUST write .fail even when budgetBefore < maxRawBytes
        val okUrl = "https://cdn.test/ok_first.png"
        val missing404Url = "https://cdn.test/missing_404.png"
        val corruptUrl = "https://cdn.test/corrupt_bytes.png"
        assets[okUrl] = smallPng
        assets[corruptUrl] = byteArrayOf(1, 2, 3, 4) // non-image corrupt payload
        val failAwareRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers2").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
            compressedMonoTranscoder = { raw, _, _, _ ->
                if (raw.size <= 16) null else raw
            },
        )
        val dmFail = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = failAwareRepo,
            ioDispatcher = ioDispatcher,
            screenMetricsProvider = { DeviceScreenMetricsPx(1080, 2400) },
        )
        val docErrId = "fb_1:err_markers"
        val htmlErr = dmFail.articleHtmlFile(docErrId).apply {
            writeText("""<img src="$okUrl"><img src="$missing404Url"><img src="$corruptUrl">""")
        }
        assertTrue(
            dmFail.prefetchFeedArticleImages(
                doc.copy(id = docErrId, remoteId = "err_markers", localContentPath = htmlErr.absolutePath),
                colorMode = false,
                concurrency = 1,
            ),
        )
        assertFalse(dmFail.articleInlineFailMarkerFile(docErrId, okUrl).exists())
        assertTrue(dmFail.articleInlineFailMarkerFile(docErrId, missing404Url).exists())
        assertTrue(dmFail.articleInlineFailMarkerFile(docErrId, corruptUrl).exists())
    }


    @Test
    fun prefetchFeedArticleImages_zeroImageRssWritesActiveMarkerAndDeletesOppositeMarker() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_zero_img_prefetch")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
        )
        val docId = "fb_1:zero_img"
        val htmlFile = dm.articleHtmlFile(docId).apply {
            parentFile?.mkdirs()
            writeText("<p>Text only article without any images</p>")
        }
        val oppositeMarker = dm.feedImagePrefetchMarkerFile(docId, colorMode = true).apply {
            parentFile?.mkdirs()
            writeText("1")
        }
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "zero_img",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Text Only",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )

        assertTrue(dm.prefetchFeedArticleImages(doc, colorMode = false))
        assertTrue(dm.hasFeedImagePrefetchMarker(docId, colorMode = false))
        assertFalse(oppositeMarker.exists())
        assertTrue(assetDownloader.streamedBytesReadByUrl.isEmpty())
    }


    @Test
    fun prefetchFeedArticleImages_preExistingFilesWithoutMarkerCleanOppositeSiblingsWithoutDownloading() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_preexisting_cleanup")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            screenMetricsProvider = { DeviceScreenMetricsPx(824, 1648) }, // upgradeOnOpenNeeded = true
        )
        val imgUrl = "https://cdn.test/already_cached.png"

        // 1. Pre-existing full-res (.v2.png) without marker cleans preview + opposite siblings without network
        val fullDocId = "fb_1:pre_full"
        val fullHtml = dm.articleHtmlFile(fullDocId).apply {
            parentFile?.mkdirs()
            writeText("""<img src="$imgUrl" width="824" height="1236">""")
        }
        val activeFull = dm.articleInlineImageFile(fullDocId, imgUrl, colorMode = false).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val stalePreview = dm.articleInlinePreviewImageFile(fullDocId, imgUrl, colorMode = false).apply { writeBytes(byteArrayOf(4)) }
        val staleOppFull = dm.articleInlineImageFile(fullDocId, imgUrl, colorMode = true).apply { writeBytes(byteArrayOf(5)) }
        val staleOppPreview = dm.articleInlinePreviewImageFile(fullDocId, imgUrl, colorMode = true).apply { writeBytes(byteArrayOf(6)) }
        val staleOppMarker = dm.feedImagePrefetchMarkerFile(fullDocId, colorMode = true).apply { writeText("1") }
        val fullDoc = ReaderDocumentEntity(
            id = fullDocId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "pre_full",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Pre Full",
            isDownloaded = true,
            localContentPath = fullHtml.absolutePath,
        )
        assertTrue(dm.prefetchFeedArticleImages(fullDoc, colorMode = false))
        assertTrue(activeFull.exists())
        assertFalse(stalePreview.exists())
        assertFalse(staleOppFull.exists())
        assertFalse(staleOppPreview.exists())
        assertFalse(staleOppMarker.exists())
        assertTrue(dm.hasFeedImagePrefetchMarker(fullDocId, colorMode = false))

        // 2. Pre-existing preview (.sm.v2.png) when upgradeOnOpenNeeded = true keeps preview and cleans opposite siblings without network
        val prevDocId = "fb_1:pre_prev"
        val prevHtml = dm.articleHtmlFile(prevDocId).apply {
            parentFile?.mkdirs()
            writeText("""<img src="$imgUrl" width="824" height="1236">""")
        }
        val activePreview = dm.articleInlinePreviewImageFile(prevDocId, imgUrl, colorMode = false).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(7, 8))
        }
        val oppFull2 = dm.articleInlineImageFile(prevDocId, imgUrl, colorMode = true).apply { writeBytes(byteArrayOf(9)) }
        val oppPrev2 = dm.articleInlinePreviewImageFile(prevDocId, imgUrl, colorMode = true).apply { writeBytes(byteArrayOf(10)) }
        val oppMarker2 = dm.feedImagePrefetchMarkerFile(prevDocId, colorMode = true).apply { writeText("1") }
        assertTrue(dm.prefetchFeedArticleImages(fullDoc.copy(id = prevDocId, remoteId = "pre_prev", localContentPath = prevHtml.absolutePath), colorMode = false))
        assertTrue(activePreview.exists())
        assertFalse(oppFull2.exists())
        assertFalse(oppPrev2.exists())
        assertFalse(oppMarker2.exists())
        assertTrue(dm.hasFeedImagePrefetchMarker(prevDocId, colorMode = false))
        assertTrue(assetDownloader.streamedBytesReadByUrl.isEmpty())
    }


    @Test
    fun prefetchFeedArticleImages_existingMarkerReturnsEarlyWithoutReadingHtmlOrNetwork() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_marker_early_return")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val imgUrl = "https://cdn.test/never_fetched.png"
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(600, 400)),
        )
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
        )
        val docId = "fb_1:early_marker"
        val htmlFile = dm.articleHtmlFile(docId).apply {
            parentFile?.mkdirs()
            writeText("""<img src="$imgUrl" width="600" height="400">""")
        }
        dm.feedImagePrefetchMarkerFile(docId, colorMode = false).apply {
            parentFile?.mkdirs()
            writeText("1")
        }
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "early_marker",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Early Marker",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )

        assertTrue(dm.prefetchFeedArticleImages(doc, colorMode = false))
        assertTrue(assetDownloader.streamedBytesReadByUrl.isEmpty())
        assertFalse(dm.articleInlineImageFile(docId, imgUrl, colorMode = false).exists())
        assertFalse(dm.articleInlinePreviewImageFile(docId, imgUrl, colorMode = false).exists())
    }


    @Test
    fun artworkRepository_switchesMonoVsColorCoversAndPrunesBothSuffixes() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("artwork_mono_color")
        var colorMode = false
        val coverUrl = "https://covers.example.com/dual_cover.jpg"
        val artwork = MonochromeArtworkRepository(
            coversDir = File(tempDir, "covers"),
            assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(coverUrl to ReaderTestFixtures.makeValidPngHeader(80, 120))),
            ioDispatcher = ioDispatcher,
            colorModeProvider = { colorMode },
            imageTranscoder = { raw, _, _ -> raw },
            colorImageTranscoder = { raw, _, _ -> raw + byteArrayOf(0x01) },
        )
        val monoFile = artwork.getOrFetchCoverFile("b_dual", coverUrl)!!
        assertTrue(monoFile.name.endsWith(".v2.png"))
        colorMode = true
        val colorFile = artwork.getOrFetchCoverFile("b_dual", coverUrl)!!
        assertTrue(colorFile.name.endsWith(".color.png"))
        assertTrue(monoFile.exists())
        artwork.pruneOrphanedCovers(emptySet())
        assertFalse(monoFile.exists())
        assertFalse(colorFile.exists())
    }


    @Test
    fun isSupportedHttpMediaUrl_acceptsHttpHttpsAndRejectsControlCharsAndNonHttp() {
        assertTrue(isSupportedHttpMediaUrl("http://example.com/a.jpg"))
        assertTrue(isSupportedHttpMediaUrl("HTTPS://cdn.example.com/img.png?w=600"))

        assertFalse(isSupportedHttpMediaUrl("ftp://example.com/a.jpg"))
        assertFalse(isSupportedHttpMediaUrl("javascript:alert(1)"))
        assertFalse(isSupportedHttpMediaUrl("file:///sdcard/a.png"))
        assertFalse(isSupportedHttpMediaUrl("http://"))
        assertFalse(isSupportedHttpMediaUrl("https://example.com/${"a".repeat(2050)}"))

        for (code in 0x00..0x1F) {
            val ch = code.toChar()
            assertFalse(
                "Control char 0x${code.toString(16)} must be rejected",
                isSupportedHttpMediaUrl("https://example.com/a${ch}b.png"),
            )
        }
        assertFalse(isSupportedHttpMediaUrl("https://example.com/a\u007Fb.png"))
    }


    @Test
    fun inlineImages_resolveProtocolRelativeAndSiteRelativeViaSourceUrlAndBypassLegacyFailMarkers() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_xkcd_rel_and_fail2")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }

        val protoUrl = "https://imgs.xkcd.com/comics/internet_friends.png"
        val siteRelUrl = "https://xkcd.com/comics/bonus_panel.png"
        val pngBytes = ReaderTestFixtures.makeValidPngHeader(1_480, 24_866)
        val bonusBytes = ReaderTestFixtures.makeValidPngHeader(400, 300)

        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                protoUrl to pngBytes,
                siteRelUrl to bonusBytes,
            ),
        )
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
        )
        val docDao = InMemoryReaderDocumentDao()
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "xkcd_3338" to com.epod.reader.testutil.testNormalizedDocument(
                    remoteId = "xkcd_3338",
                    tabSlot = TabSlot.LATER,
                    sourceUrl = "https://xkcd.com/3338/",
                    htmlContent = """
                        <img src="//imgs.xkcd.com/comics/internet_friends.png" alt="Internet Friends">
                        <img src="/comics/bonus_panel.png" alt="Bonus">
                    """.trimIndent(),
                ),
            ),
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { tab, _ ->
                com.epod.reader.data.content.ResolvedTabBackend(
                    account = acc,
                    laterBackend = if (tab == TabSlot.LATER) laterBackend else null,
                )
            },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS },
        )

        // 1. Legacy .fail marker is ignored on backfill and deleted when download succeeds under .fail2 regime
        val legacyDoc = ReaderDocumentEntity(
            id = "legacy_rel",
            tabSlot = TabSlot.LATER.name,
            accountId = acc.id.value,
            remoteId = "legacy_rel",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Legacy Relative Comic",
            sourceUrl = "https://xkcd.com/3338/",
            isDownloaded = true,
            localContentPath = dm.articleHtmlFile("legacy_rel").apply {
                parentFile?.mkdirs()
                writeText("""<img src="//imgs.xkcd.com/comics/internet_friends.png"><img src="/comics/bonus_panel.png">""")
            }.absolutePath,
        )
        docDao.upsert(legacyDoc)
        val legacyFailFile = SafeKey.resolveChildFile(
            dm.articleImagesDir("legacy_rel"),
            protoUrl,
            ContentDownloadManager.LEGACY_INLINE_FAIL_MARKER_SUFFIX,
        ).apply {
            parentFile?.mkdirs()
            SafeKey.writeTextAtomically(this, DEFAULT_TEST_NOW_MS.toString())
        }
        assertTrue(dm.backfillMissingInlineImages(legacyDoc))
        assertFalse("Legacy .fail marker must be cleaned up on successful retry", legacyFailFile.exists())
        assertTrue(dm.articleInlineImageFile("legacy_rel", protoUrl).exists())
        assertTrue(dm.articleInlineImageFile("legacy_rel", siteRelUrl).exists())

        // 2. End-to-end downloadDocument resolves protocol-relative + site-relative images using fetched sourceUrl
        val xkcdDoc = ReaderDocumentEntity(
            id = "xkcd_3338",
            tabSlot = TabSlot.LATER.name,
            accountId = acc.id.value,
            remoteId = "xkcd_3338",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Internet Friends",
            sourceUrl = null,
            isDownloaded = false,
        )
        docDao.upsert(xkcdDoc)
        val downloaded = dm.downloadDocument(xkcdDoc, downloadInlineImages = true)!!
        assertEquals("https://xkcd.com/3338/", downloaded.sourceUrl)
        assertTrue(dm.articleInlineImageFile(downloaded.id, protoUrl).exists())
        assertTrue(dm.articleInlineImageFile(downloaded.id, siteRelUrl).exists())

        val parsed = dm.loadParsedDocument(downloaded)
        val imgs = parsed.blocks.filterIsInstance<com.epod.reader.engine.model.DocBlock.ImageBlock>()
        assertEquals(listOf(protoUrl, siteRelUrl), imgs.map { it.src })
        assertTrue(imgs.all { !it.localPath.isNullOrBlank() })
    }


    @Test
    fun resolveArticleImageForDisplay_classifiesNotCachedDownloadFailedCapAndInvalidWhilePreservingResolveCachedNull() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_display_reasons")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS },
        )

        val docId = "display_doc"
        val notCachedUrl = "https://cdn.example.com/pending.png"
        val failedGifUrl = "https://cdn.example.com/broken.gif"
        val invalidUrl = "data:image/png;base64,AAAA"

        // Fresh .fail2 marker for failedGifUrl
        dm.articleInlineFailMarkerFile(docId, failedGifUrl).apply {
            parentFile?.mkdirs()
            SafeKey.writeTextAtomically(this, DEFAULT_TEST_NOW_MS.toString())
        }

        // resolveCachedArticleImage MUST still return null when uncached or invalid
        assertNull(dm.resolveCachedArticleImage(docId, notCachedUrl))
        assertNull(dm.resolveCachedArticleImage(docId, failedGifUrl))
        assertNull(dm.resolveCachedArticleImage(docId, invalidUrl))

        val seenUrls = HashSet<String>()
        val notCached = dm.resolveArticleImageForDisplay(docId, notCachedUrl, seenUrls)
        assertNull(notCached.localPath)
        assertEquals(com.epod.reader.engine.model.ImageUnavailableReason.NOT_CACHED, notCached.unavailableReason)

        val failed = dm.resolveArticleImageForDisplay(docId, failedGifUrl, seenUrls)
        assertNull(failed.localPath)
        assertTrue(failed.isAnimated)
        assertEquals(com.epod.reader.engine.model.ImageUnavailableReason.DOWNLOAD_FAILED, failed.unavailableReason)
        assertTrue(dm.hasFreshInlineFailureMarkers(docId))

        val invalid = dm.resolveArticleImageForDisplay(docId, invalidUrl, seenUrls)
        assertNull(invalid.localPath)
        assertEquals(com.epod.reader.engine.model.ImageUnavailableReason.UNAVAILABLE, invalid.unavailableReason)

        // Exceeding MAX_INLINE_IMAGES_PER_ARTICLE marks trailing images as UNAVAILABLE
        val cappedSeen = (1..ContentDownloadManager.MAX_INLINE_IMAGES_PER_ARTICLE)
            .mapTo(HashSet()) { "https://cdn.example.com/$it.png" }
        val overCap = dm.resolveArticleImageForDisplay(docId, "https://cdn.example.com/over_cap.png", cappedSeen)
        assertNull(overCap.localPath)
        assertEquals(com.epod.reader.engine.model.ImageUnavailableReason.UNAVAILABLE, overCap.unavailableReason)

        // Expired .fail2 marker falls back to NOT_CACHED and hasFreshInlineFailureMarkers returns false
        val expiredDocId = "expired_fail_doc"
        val expiredFailUrl = "https://cdn.example.com/expired.png"
        dm.articleInlineFailMarkerFile(expiredDocId, expiredFailUrl).apply {
            parentFile?.mkdirs()
            SafeKey.writeTextAtomically(
                this,
                (DEFAULT_TEST_NOW_MS - ContentDownloadManager.FAILURE_MARKER_TTL_MS - 1L).toString(),
            )
        }
        assertFalse(dm.hasFreshInlineFailureMarkers(expiredDocId))
        val expiredResolved = dm.resolveArticleImageForDisplay(expiredDocId, expiredFailUrl, HashSet())
        assertNull(expiredResolved.localPath)
        assertEquals(com.epod.reader.engine.model.ImageUnavailableReason.NOT_CACHED, expiredResolved.unavailableReason)

        // Cached images (localPath != null) count toward seenRemoteUrls for MAX_INLINE_IMAGES_PER_ARTICLE
        val capDocId = "cached_cap_doc"
        val capSeen = HashSet<String>()
        val pngBytes = ReaderTestFixtures.makeValidPngHeader(12, 12)
        for (i in 1..ContentDownloadManager.MAX_INLINE_IMAGES_PER_ARTICLE) {
            val cachedUrl = "https://cdn.example.com/cached_$i.png"
            dm.articleInlineImageFile(capDocId, cachedUrl).apply {
                parentFile?.mkdirs()
                writeBytes(pngBytes)
            }
            val resolved = dm.resolveArticleImageForDisplay(capDocId, cachedUrl, capSeen)
            assertNotNull(resolved.localPath)
        }
        assertEquals(ContentDownloadManager.MAX_INLINE_IMAGES_PER_ARTICLE, capSeen.size)
        val afterCachedCap = dm.resolveArticleImageForDisplay(capDocId, "https://cdn.example.com/extra_uncached.png", capSeen)
        assertNull(afterCachedCap.localPath)
        assertEquals(com.epod.reader.engine.model.ImageUnavailableReason.UNAVAILABLE, afterCachedCap.unavailableReason)
    }

}
