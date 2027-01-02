package com.epod.reader.data

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkState
import com.epod.eink.test.allocateTestBitmap
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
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
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

@OptIn(ExperimentalCoroutinesApi::class)
class ContentDownloadManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun persistInlineArticleHtml_writesOfflineRssWithoutImageFetchAndUpdatesState() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_inline_rss")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        val imgUrl = "https://cdn.example.com/rss-hero.png"
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(120, 80)),
        )
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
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
        )

        val doc = ReaderDocumentEntity(
            id = "feedbin_1:42",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "feedbin_1",
            remoteId = "42",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "RSS Story",
            isFullTextFetched = false,
        )
        docDao.upsert(doc)

        val rssHtml = """<p>Short RSS excerpt.</p><p><img src="$imgUrl" alt="Hero"/></p>"""
        val persisted = dm.persistInlineArticleHtml(
            doc = doc,
            rawHtmlContent = rssHtml,
            isFullText = false,
            downloadInlineImages = false,
        )
        assertNotNull(persisted)
        assertTrue(persisted!!.isDownloaded)
        assertFalse(persisted.isFullTextFetched)
        val htmlFile = dm.articleHtmlFile(doc.id)
        assertTrue(htmlFile.exists())
        assertEquals(rssHtml, htmlFile.readText())
        assertTrue(
            "FEED inline RSS caching must not eagerly download inline images",
            assetDownloader.streamedBytesReadByUrl.isEmpty(),
        )
        assertFalse(dm.articleInlineImageFile(doc.id, imgUrl).exists())

        // Later item with downloadInlineImages = true DOES fetch inline images
        val laterDoc = doc.copy(
            id = "feedbin_1:page_99",
            tabSlot = TabSlot.LATER.name,
            remoteId = "page_99",
            location = DocumentLocations.LATER,
        )
        docDao.upsert(laterDoc)
        val laterPersisted = dm.persistInlineArticleHtml(
            doc = laterDoc,
            rawHtmlContent = rssHtml,
            isFullText = false,
            downloadInlineImages = true,
        )
        assertNotNull(laterPersisted)
        assertTrue(laterPersisted!!.isDownloaded)
        assertFalse(laterPersisted.isFullTextFetched)
        assertTrue((assetDownloader.streamedBytesReadByUrl[imgUrl] ?: 0L) > 0L)
        assertTrue(dm.articleInlineImageFile(laterDoc.id, imgUrl).exists())
    }

    @Test
    fun writeFullTextArticle_overwritesHtmlClearsStaleImageFailMarkersAndIgnoresBlankHtml() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_full_text")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        val imgUrl = "https://cdn.example.com/full-body-photo.png"
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(200, 120)),
        )
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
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
        )

        val docId = "feedbin_1:77"
        val htmlFile = dm.articleHtmlFile(docId).apply {
            parentFile?.mkdirs()
            writeText("<p>Original RSS excerpt copy.</p>")
        }
        val failMarker = dm.articleInlineFailMarkerFile(docId, imgUrl).apply {
            parentFile?.mkdirs()
            SafeKey.writeTextAtomically(this, DEFAULT_TEST_NOW_MS.toString())
        }
        val legacyFailMarker = SafeKey.resolveChildFile(
            dm.articleImagesDir(docId),
            imgUrl,
            ContentDownloadManager.LEGACY_INLINE_FAIL_MARKER_SUFFIX,
        ).apply {
            SafeKey.writeTextAtomically(this, DEFAULT_TEST_NOW_MS.toString())
        }
        assertTrue(failMarker.exists())
        assertTrue(legacyFailMarker.exists())

        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "feedbin_1",
            remoteId = "77",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Initial Title",
            author = "",
            sourceUrl = "https://example.com/old",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
            isFullTextFetched = false,
        )
        docDao.upsert(doc)

        // Blank extraction leaves existing RSS HTML and isFullTextFetched untouched
        assertNull(
            dm.writeFullTextArticle(
                doc = doc,
                extracted = ExtractedArticleContent(htmlContent = "   "),
            ),
        )
        assertEquals("<p>Original RSS excerpt copy.</p>", htmlFile.readText())
        assertFalse(docDao.getById(docId)!!.isFullTextFetched)

        // Valid full-text extraction clears stale .fail marker, fetches inline images, overwrites HTML, and updates metadata
        val fullHtml = "<article><p>Complete full text body with rich detail.</p><img src=\"$imgUrl\"/></article>"
        val updated = dm.writeFullTextArticle(
            doc = doc,
            extracted = ExtractedArticleContent(
                htmlContent = fullHtml,
                title = "Extracted Title",
                author = "Jane Author",
                sourceUrl = "https://example.com/canonical-full",
                wordCount = 660,
            ),
        )
        assertNotNull(updated)
        assertTrue(updated!!.isFullTextFetched)
        assertTrue(updated.isDownloaded)
        assertEquals(fullHtml, htmlFile.readText())
        assertFalse("Stale inline .fail2 marker must be cleared on full-text fetch", failMarker.exists())
        assertFalse("Legacy inline .fail marker must be cleared on full-text fetch", legacyFailMarker.exists())
        assertTrue("New inline image in full-text HTML must be cached", dm.articleInlineImageFile(docId, imgUrl).exists())
        assertEquals("Extracted Title", updated.title)
        assertEquals("Jane Author", updated.author)
        assertEquals("https://example.com/canonical-full", updated.sourceUrl)
        assertEquals(660, updated.wordCount)
        assertEquals(3, updated.readingMinutes)
    }

    @Test
    fun syncCoordinator_fetchAndStoreFullArticle_handlesOfflineFailureAndOnlineUpgradeCleanly() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_fetch_full_e2e")
        val fbAcc = AccountRecord(
            id = AccountId("fb_e2e"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "fb@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
        )
        val docId = buildLocalDocId(fbAcc, "entry_88")
        val feedBackend = FakeFeedBackend(
            capabilities = TEST_READWISE_FEED_CAPS.copy(
                supportsManualFullTextFetch = true,
                supportsRemoteProgressSync = false,
            ),
            fullArticleById = mutableMapOf(
                "entry_88" to ExtractedArticleContent(
                    htmlContent = "<article><p>Upgraded full article content from Mercury.</p></article>",
                    wordCount = 440,
                ),
            ),
        )
        val fbProvider = FakeBackendProvider(
            descriptor = BackendDescriptor(
                provider = ProviderType.FEEDBIN,
                displayName = "Feedbin",
                supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
                capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
            ),
            feed = feedBackend,
        )
        val docDao = InMemoryReaderDocumentDao()
        val networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(fbAcc),
                    tabBindings = mapOf(TabSlot.FEED to fbAcc.id),
                ),
            ),
            documentDao = docDao,
            outboxDao = InMemoryOutboxDao(),
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            networkMonitor = networkMonitor,
            feedBackend = feedBackend,
            backendRegistry = FakeBackendRegistry(listOf(fbProvider)),
        )

        val htmlFile = harness.downloadManager.articleHtmlFile(docId).apply {
            parentFile?.mkdirs()
            writeText("<p>Saved RSS feed copy.</p>")
        }
        docDao.upsert(
            ReaderDocumentEntity(
                id = docId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.FEEDBIN.id,
                accountId = fbAcc.id.value,
                remoteId = "entry_88",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Entry 88",
                extractedContentUrl = "https://extract.feedbin.com/parser/sig",
                isDownloaded = true,
                localContentPath = htmlFile.absolutePath,
                isFullTextFetched = false,
            ),
        )

        // 1. Offline -> returns null without touching network, disk, or DB
        networkMonitor.setState(isConnected = false)
        assertNull(harness.syncCoordinator.fetchAndStoreFullArticle(docId))
        assertTrue(feedBackend.fetchFullArticleCalls.isEmpty())
        assertEquals("<p>Saved RSS feed copy.</p>", htmlFile.readText())
        assertFalse(docDao.getById(docId)!!.isFullTextFetched)

        // 2. Network/protocol failure -> keeps existing RSS HTML and isFullTextFetched = false
        networkMonitor.setState(isConnected = true)
        feedBackend.failFetchIds.add("entry_88")
        assertNull(harness.syncCoordinator.fetchAndStoreFullArticle(docId))
        assertEquals(listOf("entry_88" to "https://extract.feedbin.com/parser/sig"), feedBackend.fetchFullArticleCalls)
        assertEquals("<p>Saved RSS feed copy.</p>", htmlFile.readText())
        assertFalse(docDao.getById(docId)!!.isFullTextFetched)

        // 3. Online success -> overwrites HTML on disk and sets isFullTextFetched = true
        feedBackend.failFetchIds.remove("entry_88")
        val upgraded = harness.syncCoordinator.fetchAndStoreFullArticle(docId)
        assertNotNull(upgraded)
        assertTrue(upgraded!!.isFullTextFetched)
        assertEquals("<article><p>Upgraded full article content from Mercury.</p></article>", htmlFile.readText())
    }

    @Test
    fun persistInlineArticleHtml_rechecksLiveRowForFullTextUpgrade_andWriteFullTextIgnoresDeletedRow() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_live_row_guards")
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
        val docDao = InMemoryReaderDocumentDao()
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
        )

        val docId = "feedbin_1:91"
        val staleSnapshot = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "feedbin_1",
            remoteId = "91",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Concurrent Race Story",
            isFullTextFetched = false,
        )
        docDao.upsert(staleSnapshot)

        // Concurrent full-text fetch upgrades live DB row and writes full-text HTML
        val upgraded = dm.writeFullTextArticle(
            doc = staleSnapshot,
            extracted = ExtractedArticleContent(htmlContent = "<article><p>Upgraded full body</p></article>"),
        )
        assertNotNull(upgraded)
        assertTrue(upgraded!!.isFullTextFetched)

        // Stale pre-reconcile persistInlineArticleHtml(isFullText = false) MUST NOT clobber upgraded HTML or flag
        val afterStaleInline = dm.persistInlineArticleHtml(
            doc = staleSnapshot,
            rawHtmlContent = "<p>Stale RSS excerpt</p>",
            isFullText = false,
            downloadInlineImages = false,
        )
        assertNotNull(afterStaleInline)
        assertTrue(afterStaleInline!!.isFullTextFetched)
        assertEquals("<article><p>Upgraded full body</p></article>", dm.articleHtmlFile(docId).readText())

        // Deleting row before writeFullTextArticle prevents resurrecting disk HTML or Room row
        val deletedId = "feedbin_1:92"
        val deletedDoc = staleSnapshot.copy(id = deletedId, remoteId = "92")
        assertNull(
            dm.writeFullTextArticle(
                doc = deletedDoc,
                extracted = ExtractedArticleContent(htmlContent = "<article><p>Should not write</p></article>"),
            ),
        )
        assertFalse(dm.articleHtmlFile(deletedId).exists())
        assertNull(docDao.getById(deletedId))
    }

    @Test
    fun deleteDocumentLocalFiles_removesDiskArtifactsEvenAfterDbRowDeleted() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_delete_files_only")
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
        )

        val docId = "acc_1:orphan_doc"
        val html = dm.articleHtmlFile(docId).apply { parentFile?.mkdirs(); writeText("<p>hi</p>") }
        val imgDir = dm.articleImagesDir(docId).apply { mkdirs(); File(this, "img.png").writeBytes(byteArrayOf(1, 2)) }
        val epub = dm.bookEpubFile(docId).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(3, 4)) }
        val epubAssets = SafeKey.resolveChildDir(dm.epubAssetsCacheDir, docId).apply {
            mkdirs()
            File(this, "cover.png").writeBytes(byteArrayOf(5))
        }

        assertTrue(html.exists())
        assertTrue(imgDir.exists())
        assertTrue(epub.exists())
        assertTrue(epubAssets.exists())

        dm.deleteDocumentLocalFiles(docId)

        assertFalse(html.exists())
        assertFalse(imgDir.exists())
        assertFalse(epub.exists())
        assertFalse(epubAssets.exists())
    }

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
    fun writeFullTextArticle_usesDeviceTargetDimsDeletesRssPreview_andBackfillLocksOnlyDiskMutations() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_ft_dims_and_backfill_lock")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val imgUrl = "https://cdn.test/upgrade_me.png"
        val png = ReaderTestFixtures.makeValidPngHeader(1080, 720)
        val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png))
        val recordedDims = ArrayList<Pair<Int, Int>>()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
            imageTranscoder = { raw, w, h -> recordedDims.add(w to h); raw },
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
            screenMetricsProvider = { DeviceScreenMetricsPx(824, 1648) }, // full-res floor 1080x1620
            canAutoBackfill = { true },
            canUpgradeFeedImagesOnWifi = { true },
        )

        val docId = "fb_1:ft_dims"
        val previewFile = dm.articleInlinePreviewImageFile(docId, imgUrl, colorMode = false).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(7, 7))
        }
        val htmlFile = dm.articleHtmlFile(docId).apply {
            parentFile?.mkdirs()
            writeText("""<p>Excerpt</p><img src="$imgUrl">""")
        }
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "ft_dims",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "FT Dims",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        docDao.upsert(doc)

        // 1. writeFullTextArticle uses 1080x1620 full-res floor & deletes .sm.* preview on success
        val upgraded = dm.writeFullTextArticle(
            doc = doc,
            extracted = ExtractedArticleContent(htmlContent = """<article><img src="$imgUrl"></article>"""),
        )
        assertNotNull(upgraded)
        assertTrue(recordedDims.contains(1080 to 1620))
        assertTrue(dm.articleInlineImageFile(docId, imgUrl, colorMode = false).exists())
        assertFalse("writeFullTextArticle must delete .sm.* preview on RSS feed upgrade", previewFile.exists())

        // 2. backfillMissingInlineImages aborts cleanly if contentFile disappears before locked disk commit
        val doc2Id = "fb_1:backfill_race"
        val html2 = dm.articleHtmlFile(doc2Id).apply { writeText("""<img src="$imgUrl">""") }
        val raceDownloader = object : FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png)) {
            override suspend fun <T> streamRemoteAsset(
                url: String,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
                block: (java.io.InputStream) -> T,
            ): T {
                // Simulate deleteDocumentLocalFiles deleting the HTML mid-network
                html2.delete()
                return super.streamRemoteAsset(url, account, includeAccountAuthIfSameOrigin, acceptHeader, block)
            }
        }
        val dmRace = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = raceDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            screenMetricsProvider = { DeviceScreenMetricsPx(824, 1648) },
        )
        val doc2 = doc.copy(id = doc2Id, remoteId = "backfill_race", localContentPath = html2.absolutePath)
        assertFalse(dmRace.backfillMissingInlineImages(doc2))
        assertFalse(dmRace.articleInlineImageFile(doc2Id, imgUrl, colorMode = false).exists())
        assertFalse(dmRace.articleInlineFailMarkerFile(doc2Id, imgUrl).exists())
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
    fun prepareRawInlineHtmlFile_requireExistingRowAndPrepareInlineArticleFiles_postFetchAbort() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_prepare_live_guards")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val imgUrl = "https://cdn.test/mid_fetch.png"
        val png = ReaderTestFixtures.makeValidPngHeader(400, 300)
        val docDao = InMemoryReaderDocumentDao()

        val missingDoc = ReaderDocumentEntity(
            id = "fb_1:missing_row",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "missing_row",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Missing",
        )
        val deletedId = "rw_1:deleted_mid_fetch"
        val archivedId = "rw_1:archived_mid_fetch"
        val deletedDoc = ReaderDocumentEntity(
            id = deletedId,
            tabSlot = TabSlot.LATER.name,
            providerId = ProviderType.READWISE.id,
            accountId = "rw_1",
            remoteId = "deleted_mid_fetch",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Deleted Mid-Fetch",
        )
        val archivedDoc = deletedDoc.copy(
            id = archivedId,
            remoteId = "archived_mid_fetch",
            title = "Archived Mid-Fetch",
        )
        docDao.upsertAll(listOf(deletedDoc, archivedDoc))

        var activeAction: (suspend () -> Unit)? = null
        val mutatingDownloader = object : FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png)) {
            override suspend fun <T> streamRemoteAsset(
                url: String,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
                block: (java.io.InputStream) -> T,
            ): T {
                activeAction?.invoke()
                return super.streamRemoteAsset(url, account, includeAccountAuthIfSameOrigin, acceptHeader, block)
            }
        }
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = mutatingDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { false },
            imageTranscoder = { raw, _, _ -> raw },
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = mutatingDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
        )

        // 1. prepareRawInlineHtmlFile(requireExistingRow = true) returns null for missing row
        assertNull(
            dm.prepareRawInlineHtmlFile(
                doc = missingDoc,
                rawHtmlContent = "<p>Missing</p>",
                isFullText = false,
                requireExistingRow = true,
            ),
        )
        assertFalse(dm.articleHtmlFile(missingDoc.id).exists())

        // 2. prepareInlineArticleFiles aborts cleanly if row is deleted during image fetch
        activeAction = {
            docDao.deleteByIds(listOf(deletedId))
        }
        assertNull(
            dm.prepareInlineArticleFiles(
                doc = deletedDoc,
                rawHtmlContent = """<p>Body</p><img src="$imgUrl">""",
                isFullText = true,
                downloadInlineImages = true,
            ),
        )
        assertFalse(dm.articleHtmlFile(deletedId).exists())

        // 3. prepareInlineArticleFiles aborts cleanly if row is archived during image fetch
        activeAction = {
            docDao.upsert(archivedDoc.copy(location = DocumentLocations.ARCHIVE))
        }
        assertNull(
            dm.prepareInlineArticleFiles(
                doc = archivedDoc,
                rawHtmlContent = """<p>Body</p><img src="$imgUrl">""",
                isFullText = true,
                downloadInlineImages = true,
            ),
        )
        assertFalse(dm.articleHtmlFile(archivedId).exists())
    }

    @Test
    fun deleteDocumentLocalFilesIf_skipsShouldDeleteWhenNoLocalFilesExistAndInvokesWhenPresent() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_delete_if_shortcircuit")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = File(filesDir, "covers").apply { mkdirs() },
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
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

        // 1. No local files -> shouldDelete must NOT be called
        var calledForEmpty = 0
        dm.deleteDocumentLocalFilesIf("doc_no_files") {
            calledForEmpty++
            true
        }
        assertEquals(0, calledForEmpty)

        // 2. Local file exists -> shouldDelete IS called and file is deleted
        val existingFile = dm.articleHtmlFile("doc_with_file").apply {
            parentFile?.mkdirs()
            writeText("<p>cached</p>")
        }
        assertTrue(existingFile.exists())
        var calledForPresent = 0
        dm.deleteDocumentLocalFilesIf("doc_with_file") {
            calledForPresent++
            true
        }
        assertEquals(1, calledForPresent)
        assertFalse(existingFile.exists())
    }

    @Test
    fun loadParsedDocument_bookEpubCacheHitsBackfillsAndEvictsAcrossAllInvalidationTriggers() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_book_parse_cache")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        var colorMode = false
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { colorMode },
            imageTranscoder = { raw, _, _ -> raw },
            colorImageTranscoder = { raw, _, _ -> raw },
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
        )

        fun writeSampleBookEpub(dest: File, title: String, withInlineImage: Boolean) {
            dest.parentFile?.mkdirs()
            val pngBytes = ReaderTestFixtures.makeValidPngHeader(120, 180)
            val imgTag = if (withInlineImage) """<p><img src="img.png" alt="Figure"/></p>""" else ""
            val entries = linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>$title</dc:title>
                        <dc:creator>Test Author</dc:creator>
                        <meta name="cover" content="cover-img"/>
                        <meta name="calibre:series" content="Foundation"/>
                        <meta name="calibre:series_index" content="2"/>
                      </metadata>
                      <manifest>
                        <item id="cover-img" href="cover.png" media-type="image/png"/>
                        <item id="inline-img" href="img.png" media-type="image/png"/>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/cover.png" to pngBytes,
                "OEBPS/img.png" to pngBytes,
                "OEBPS/ch1.xhtml" to """
                    <html><body><h1>$title</h1><p>Opening paragraph of $title.</p>$imgTag</body></html>
                """.trimIndent().toByteArray(),
            )
            ReaderTestFixtures.writeZip(dest, entries)
        }

        fun makeBookEntity(
            id: String,
            epubFile: File,
            localCoverPath: String? = "existing_cover",
            seriesScanned: Boolean = true,
        ) = ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = "rw_1",
            remoteId = id,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book $id",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            localCoverPath = localCoverPath,
            seriesMetadataScanned = seriesScanned,
        )

        val bookAFile = dm.bookEpubFile("book_a")
        val bookBFile = dm.bookEpubFile("book_b")
        val bookCFile = dm.bookEpubFile("book_c")
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        writeSampleBookEpub(bookBFile, "Book B", withInlineImage = false)
        writeSampleBookEpub(bookCFile, "Book C", withInlineImage = false)

        val bookAScanned = makeBookEntity("book_a", bookAFile, localCoverPath = "preexisting", seriesScanned = true)
        val bookB = makeBookEntity("book_b", bookBFile)
        val bookC = makeBookEntity("book_c", bookCFile)
        docDao.upsert(bookAScanned)
        docDao.upsert(bookB)
        docDao.upsert(bookC)

        // 1. First load parses & caches; second load with missing cover/series hits cache AND backfills DB
        val parsedA1 = dm.loadParsedDocument(bookAScanned)
        val bookANeedingBackfill = bookAScanned.copy(localCoverPath = null, seriesMetadataScanned = false)
        docDao.upsert(bookANeedingBackfill)
        val parsedA2 = dm.loadParsedDocument(bookANeedingBackfill)
        assertSame("Second load of identical EPUB must hit in-memory LRU cache", parsedA1, parsedA2)
        val updatedRow = docDao.getById("book_a")!!
        assertNotNull("Cover path should backfill on cache hit", updatedRow.localCoverPath)
        assertTrue("Series metadata should backfill on cache hit", updatedRow.seriesMetadataScanned)
        assertEquals("Foundation", updatedRow.seriesName)
        assertEquals(2f, updatedRow.seriesIndex)

        // 2. isColorMode toggle keys cache separately
        colorMode = true
        val parsedAColor = dm.loadParsedDocument(bookAScanned)
        assertNotSame("Color mode toggle must miss mono cache entry", parsedA1, parsedAColor)
        colorMode = false
        assertSame("Mono cache entry remains warm in 2-entry LRU", parsedA1, dm.loadParsedDocument(bookAScanned))

        // 3. Purging epubAssetsCacheDir for an image-bearing book invalidates cache hit
        SafeKey.resolveChildDir(dm.epubAssetsCacheDir, "book_a").deleteRecursively()
        val parsedAAfterPurge = dm.loadParsedDocument(bookAScanned)
        assertNotSame("Purged epubAssetsCacheDir must force re-parse", parsedA1, parsedAAfterPurge)

        // 4. File mtime change invalidates cache entry
        bookAFile.setLastModified(bookAFile.lastModified() + 5_000L)
        val parsedAAfterMtime = dm.loadParsedDocument(bookAScanned)
        assertNotSame("Modified file mtime must force re-parse", parsedAAfterPurge, parsedAAfterMtime)

        // 5. invalidateTabDownloads(BOOKS) clears cache
        dm.invalidateTabDownloads(TabSlot.BOOKS)
        val parsedAAfterTabInv = dm.loadParsedDocument(bookAScanned)
        assertNotSame("invalidateTabDownloads(BOOKS) must clear book parse cache", parsedAAfterMtime, parsedAAfterTabInv)

        // 6. clearUnpinnedCache keeps pinned book cached and evicts unpinned book
        val parsedB1 = dm.loadParsedDocument(bookB)
        dm.clearUnpinnedCache(pinnedDocIds = setOf("book_a"))
        assertSame("Pinned book stays in parse cache", parsedAAfterTabInv, dm.loadParsedDocument(bookAScanned))
        // Re-write book B on disk and reload -> must be a cache miss
        writeSampleBookEpub(bookBFile, "Book B", withInlineImage = false)
        docDao.upsert(bookB)
        assertNotSame("Unpinned book must be evicted from parse cache", parsedB1, dm.loadParsedDocument(bookB))

        // 7. 2-entry LRU evicts eldest when 3rd book is parsed
        writeSampleBookEpub(bookCFile, "Book C", withInlineImage = false)
        docDao.upsert(bookC)
        val parsedAForLru = dm.loadParsedDocument(bookAScanned)
        val parsedBForLru = dm.loadParsedDocument(bookB)
        dm.loadParsedDocument(bookC)
        assertSame(parsedBForLru, dm.loadParsedDocument(bookB))
        assertNotSame("Eldest book_a should have been evicted by 2-entry LRU", parsedAForLru, dm.loadParsedDocument(bookAScanned))

        // 8. pruneDocumentContent, deleteDocumentLocalFiles, and clearAllLocalFiles evict cached entries
        val parsedABeforePrune = dm.loadParsedDocument(bookAScanned)
        dm.pruneDocumentContent("book_a")
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        docDao.upsert(bookAScanned)
        val parsedAAfterPrune = dm.loadParsedDocument(bookAScanned)
        assertNotSame("pruneDocumentContent must evict parse cache", parsedABeforePrune, parsedAAfterPrune)

        dm.deleteDocumentLocalFiles("book_a")
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        val parsedAAfterDelete = dm.loadParsedDocument(bookAScanned)
        assertNotSame("deleteDocumentLocalFiles must evict parse cache", parsedAAfterPrune, parsedAAfterDelete)

        dm.clearAllLocalFiles()
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        val parsedAAfterClearAll = dm.loadParsedDocument(bookAScanned)
        assertNotSame("clearAllLocalFiles must evict parse cache", parsedAAfterDelete, parsedAAfterClearAll)
    }

    @Test
    fun loadParsedDocument_accountIsolationMidParseInvalidationTrimMemoryCharCapAndRedownloadEviction() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_book_cache_hardening")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
            colorImageTranscoder = { raw, _, _ -> raw },
        )
        val docDao = InMemoryReaderDocumentDao()
        var parseHook: (() -> Unit)? = null
        var parseCalls = 0
        lateinit var dm: ContentDownloadManager
        dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            maxParsedBookCacheChars = 150L,
            epubParser = { docId, epubFile, assetCacheRootDir, fallbackTitle, fallbackAuthor, preferredImageSuffix, isCancelled ->
                parseCalls++
                parseHook?.invoke()
                EpubParser.parse(
                    docId = docId,
                    epubFile = epubFile,
                    assetCacheRootDir = assetCacheRootDir,
                    fallbackTitle = fallbackTitle,
                    fallbackAuthor = fallbackAuthor,
                    preferredImageSuffix = preferredImageSuffix,
                    isCancelled = isCancelled,
                )
            },
        )

        fun writeBookEpub(dest: File, title: String, body: String) {
            dest.parentFile?.mkdirs()
            val entries = linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>$title</dc:title>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/ch1.xhtml" to "<html><body><p>$body</p></body></html>".toByteArray(),
            )
            ReaderTestFixtures.writeZip(dest, entries)
        }

        fun makeBook(id: String, accountId: String, epubFile: File) = ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = accountId,
            remoteId = id,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book $id",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            localCoverPath = "preexisting",
            seriesMetadataScanned = true,
        )

        val bookAFile = dm.bookEpubFile("book_a")
        val bookBFile = dm.bookEpubFile("book_b")
        writeBookEpub(bookAFile, "Book A", "A".repeat(100))
        writeBookEpub(bookBFile, "Book B", "B".repeat(100))

        val bookAAcct1 = makeBook("book_a", "acct_1", bookAFile)
        val bookAAcct2 = makeBook("book_a", "acct_2", bookAFile)
        val bookB = makeBook("book_b", "acct_1", bookBFile)
        docDao.upsert(bookAAcct1)
        docDao.upsert(bookB)

        // 1. Cross-account accountId isolates parsedBookCache keys
        val parsedAcct1 = dm.loadParsedDocument(bookAAcct1)
        docDao.upsert(bookAAcct2)
        val parsedAcct2 = dm.loadParsedDocument(bookAAcct2)
        assertNotSame("Different accountId must not share parsedBookCache entry", parsedAcct1, parsedAcct2)

        // 2. Char budget (150L) retains most-recent entry and evicts older entry when combined > budget
        docDao.upsert(bookAAcct1)
        val cachedA = dm.loadParsedDocument(bookAAcct1)
        val cachedB = dm.loadParsedDocument(bookB)
        assertSame("Most-recent book B must remain cached", cachedB, dm.loadParsedDocument(bookB))
        val reloadedA = dm.loadParsedDocument(bookAAcct1)
        assertNotSame("Older book A should be evicted when combined chars exceed 150", cachedA, reloadedA)

        // 3. Single oversized book (> 150 chars) still stays cached as the 1 most-recent entry
        val giantFile = dm.bookEpubFile("book_giant")
        writeBookEpub(giantFile, "Giant", "G".repeat(250))
        val bookGiant = makeBook("book_giant", "acct_1", giantFile)
        docDao.upsert(bookGiant)
        val parsedGiant = dm.loadParsedDocument(bookGiant)
        assertSame("Single oversized book must stay cached", parsedGiant, dm.loadParsedDocument(bookGiant))

        // 4. trimMemory below TRIM_MEMORY_RUNNING_LOW preserves cache; >= TRIM_MEMORY_RUNNING_LOW clears it
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertSame("TRIM_MEMORY_RUNNING_MODERATE must not clear parsedBookCache", parsedGiant, dm.loadParsedDocument(bookGiant))
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        val parsedGiantAfterTrim = dm.loadParsedDocument(bookGiant)
        assertNotSame("TRIM_MEMORY_RUNNING_LOW must clear parsedBookCache", parsedGiant, parsedGiantAfterTrim)

        // 5. Mid-parse trimMemory / eviction bumps epoch and skips stale cache insertion
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        parseHook = {
            parseHook = null
            dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        }
        val midTrimParsed = dm.loadParsedDocument(bookGiant)
        val afterMidTrimParsed = dm.loadParsedDocument(bookGiant)
        assertNotSame("Mid-parse trimMemory must prevent caching stale parse result", midTrimParsed, afterMidTrimParsed)

        // 6. Mid-parse tab invalidation prevents caching stale result & throws CancellationException
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        val callsBeforeInv = parseCalls
        parseHook = {
            parseHook = null
            dm.invalidateTabDownloads(TabSlot.BOOKS)
        }
        var caughtInvCancel = false
        try {
            dm.loadParsedDocument(bookGiant)
        } catch (_: CancellationException) {
            caughtInvCancel = true
        }
        assertTrue("Mid-parse invalidateTabDownloads must cancel", caughtInvCancel)
        assertEquals(callsBeforeInv + 1, parseCalls)
        dm.loadParsedDocument(bookGiant)
        assertEquals("Stale invalidated parse must not have been cached", callsBeforeInv + 2, parseCalls)

        // 7. Mid-parse coroutine cancellation throws CancellationException and does not cache
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        var cancelJob: Job? = null
        var caughtCoroutineCancel = false
        parseHook = {
            parseHook = null
            cancelJob?.cancel(CancellationException("User left reader mid-parse"))
        }
        cancelJob = launch(ioDispatcher) {
            try {
                dm.loadParsedDocument(bookGiant)
            } catch (_: CancellationException) {
                caughtCoroutineCancel = true
            }
        }
        advanceUntilIdle()
        assertTrue("Mid-parse coroutine cancel must throw CancellationException", caughtCoroutineCancel)
        val callsBeforeReload = parseCalls
        dm.loadParsedDocument(bookGiant)
        assertEquals("Cancelled parse must not populate cache", callsBeforeReload + 1, parseCalls)

        // 8. downloadBookEpub re-download evicts stale parsedBookCache entry
        val redownloadUrl = "https://cdn.example.com/book_redownload.epub"
        val freshEpubFile = File(tempDir, "fresh.epub")
        writeBookEpub(freshEpubFile, "Fresh Edition", "Updated content after re-download.")
        assetDownloader.binaryAssets[redownloadUrl] = freshEpubFile.readBytes()

        val cachedBeforeRedownload = dm.loadParsedDocument(bookAAcct1)
        val uncachedRow = bookAAcct1.copy(isDownloaded = false, localContentPath = null)
        docDao.upsert(uncachedRow)
        val redownloaded = dm.downloadBookEpub(uncachedRow, preloadedRawSourceUrl = redownloadUrl)
        assertNotNull(redownloaded)
        val parsedAfterRedownload = dm.loadParsedDocument(redownloaded!!)
        assertNotSame("downloadBookEpub must evict stale parsedBookCache entry", cachedBeforeRedownload, parsedAfterRedownload)
        assertEquals("Fresh Edition", parsedAfterRedownload.title)
    }

    @Test
    fun sniffRemoteBookSeriesMetadata_rethrowsAuthAndRateLimitFromUrlRefreshAndRateLimitFromRangeNotS3401() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_series_sniff_errors")
        val docDao = InMemoryReaderDocumentDao()
        val assetDownloader = FakeAssetDownloader()
        val booksBackend = FakeBooksBackend()
        val account = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single()
        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = assetDownloader,
            resolveBackend = { tab, _ ->
                if (tab == TabSlot.BOOKS) ResolvedTabBackend(account = account, booksBackend = booksBackend) else null
            },
            documentDao = docDao,
            artworkRepository = MonochromeArtworkRepository(File(tempDir, "covers"), assetDownloader, ioDispatcher),
            ioDispatcher = ioDispatcher,
        )

        val book = ReaderDocumentEntity(
            id = "rw_book_sniff",
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = "book_sniff",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Sniff Book",
            seriesMetadataScanned = false,
        )
        docDao.upsert(book)

        // 1. Unauthorized from booksBackend.refreshBookDownloadUrl must propagate (not be swallowed)
        booksBackend.refreshUrlHandler = { throw BackendException.Unauthorized(401, "Token expired") }
        val unauthErr = runCatching { dm.sniffRemoteBookSeriesMetadata(book) }.exceptionOrNull()
        assertTrue("Expected Unauthorized to propagate, got $unauthErr", unauthErr is BackendException.Unauthorized)

        // 2. RateLimited from booksBackend.refreshBookDownloadUrl must propagate
        booksBackend.refreshUrlHandler = { throw BackendException.RateLimited(30_000L, "Slow down") }
        val rateErr = runCatching { dm.sniffRemoteBookSeriesMetadata(book) }.exceptionOrNull()
        assertTrue("Expected RateLimited to propagate, got $rateErr", rateErr is BackendException.RateLimited)

        // 3. RateLimited from Range request on preloaded URL must propagate
        booksBackend.refreshUrlHandler = null
        val rateUrl = "https://s3.example.com/rate_limited.epub"
        assetDownloader.fetchRangeHandler = { url, _, _, _, _ ->
            when (url) {
                rateUrl -> throw BackendException.RateLimited(10_000L, "Rate limited")
                else -> throw BackendException.Unauthorized(401, "S3 401")
            }
        }
        val rangeRateErr = runCatching {
            dm.sniffRemoteBookSeriesMetadata(book, preloadedRawSourceUrl = rateUrl)
        }.exceptionOrNull()
        assertTrue("Expected Range 429 to propagate as RateLimited, got $rangeRateErr", rangeRateErr is BackendException.RateLimited)

        // 4. Unauthorized (401) from unauthenticated S3 presigned Range request must NOT propagate as Unauthorized
        val s3UnauthUrl = "https://s3.example.com/s3_401.epub"
        val s3Result = runCatching {
            dm.sniffRemoteBookSeriesMetadata(book, preloadedRawSourceUrl = s3UnauthUrl)
        }
        assertTrue("S3 401 on Range request must NOT throw Unauthorized: ${s3Result.exceptionOrNull()}", s3Result.isSuccess)
        assertNull(s3Result.getOrNull())
    }

    @Test
    fun getOrFetchAnimatedMediaFile_rejectsOversizedAnimatedGifDimensionsBeforeCaching() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_anim_dim_cap")
        val docDao = InMemoryReaderDocumentDao()
        val assetDownloader = FakeAssetDownloader()
        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = MonochromeArtworkRepository(File(tempDir, "covers"), assetDownloader, ioDispatcher),
            ioDispatcher = ioDispatcher,
        )

        // Build a minimal animated GIF89a with 2 graphic control extension frames and 3000x3000 dimensions (> 2048 dim & > 4M px)
        val hugeGif = byteArrayOf(
            'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
            (3000 and 0xFF).toByte(), ((3000 ushr 8) and 0xFF).toByte(),
            (3000 and 0xFF).toByte(), ((3000 ushr 8) and 0xFF).toByte(),
            0x00, 0x00, 0x00,
            // Frame 1 GCE + Image Descriptor
            0x21, 0xF9.toByte(), 0x04, 0x00, 0x05, 0x00, 0x00, 0x00,
            0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00,
            // Frame 2 GCE + Image Descriptor
            0x21, 0xF9.toByte(), 0x04, 0x00, 0x05, 0x00, 0x00, 0x00,
            0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00,
            0x3B,
        )
        val url = "https://cdn.example.com/pixelbomb.gif"
        assetDownloader.binaryAssets[url] = hugeGif

        val fetched = dm.getOrFetchAnimatedMediaFile(src = url, localPath = null)
        assertNull("Animated GIF exceeding 2048px / 4M px ceiling must be rejected", fetched)
    }

    @Test
    fun networkIoRunsOutsideMutexForStripe_andConcurrentSameBookDownloadCoalescesSafely() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_lock_free_network")
        val docDao = InMemoryReaderDocumentDao()
        val baseDownloader = FakeAssetDownloader()
        val account = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single()

        // Find two distinct doc IDs that collide on the exact same mutexFor(docId) 64-stripe
        val idA = "stripe_doc_0"
        val stripeA = (idA.hashCode() and 0x7FFFFFFF) % 64
        val idB = (1..500).map { "stripe_doc_$it" }.first { (it.hashCode() and 0x7FFFFFFF) % 64 == stripeA }

        val slowHtmlStarted = CompletableDeferred<Unit>()
        val releaseSlowHtml = CompletableDeferred<Unit>()
        val slowFeedBackend = object : FakeFeedBackend() {
            override suspend fun fetchArticleHtml(
                account: AccountRecord,
                remoteId: String,
            ): com.epod.reader.backends.model.NormalizedDocument {
                if (remoteId == idA) {
                    slowHtmlStarted.complete(Unit)
                    releaseSlowHtml.await()
                }
                return com.epod.reader.testutil.testNormalizedDocument(
                    remoteId = remoteId,
                    tabSlot = TabSlot.FEED,
                    location = com.epod.reader.backends.model.NormalizedArticleLocation.FEED,
                    title = "Title $remoteId",
                    htmlContent = "<p>Body $remoteId <img src=\"https://cdn.example.com/img_$remoteId.png\"/></p>",
                )
            }
        }

        // Prepare EPUB bytes and a gated downloader for same-book concurrency test
        val epubBytesFile = File(tempDir, "sample_coalesce.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubBytesFile,
            title = "Coalesced Book",
            chapters = listOf("Ch 1" to "<html><body><p>Hello world</p></body></html>"),
        )
        val epubUrl = "https://cdn.example.com/coalesce.epub"
        baseDownloader.binaryAssets[epubUrl] = epubBytesFile.readBytes()

        val epubTransferStarted = CompletableDeferred<Unit>()
        val releaseEpubTransfer = CompletableDeferred<Unit>()
        var epubDownloadCalls = 0
        val gatedDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
            override suspend fun downloadToFile(
                url: String,
                destFile: File,
                resumePartFile: File,
                maxBytes: Long,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
            ): File {
                if (url == epubUrl) {
                    epubDownloadCalls++
                    epubTransferStarted.complete(Unit)
                    releaseEpubTransfer.await()
                }
                return baseDownloader.downloadToFile(
                    url = url,
                    destFile = destFile,
                    resumePartFile = resumePartFile,
                    maxBytes = maxBytes,
                    account = account,
                    includeAccountAuthIfSameOrigin = includeAccountAuthIfSameOrigin,
                    acceptHeader = acceptHeader,
                )
            }
        }

        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = gatedDownloader,
            resolveBackend = { tab, _ ->
                when (tab) {
                    TabSlot.FEED -> ResolvedTabBackend(account = account, feedBackend = slowFeedBackend)
                    TabSlot.BOOKS -> ResolvedTabBackend(account = account, booksBackend = FakeBooksBackend())
                    else -> null
                }
            },
            documentDao = docDao,
            artworkRepository = MonochromeArtworkRepository(File(tempDir, "covers"), gatedDownloader, ioDispatcher),
            ioDispatcher = ioDispatcher,
        )

        val docA = ReaderDocumentEntity(
            id = idA,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = idA,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Doc A",
        )
        val docB = docA.copy(id = idB, remoteId = idB, title = "Doc B")
        docDao.upsert(docA)
        docDao.upsert(docB)

        // 1. Slow download on docA must NOT block docB even though both hash to the same 64-stripe mutex!
        // Also downloadInlineImages = false returns HTML immediately without waiting for inline images.
        val jobA = async { dm.downloadArticle(docA, downloadInlineImages = false) }
        testScheduler.runCurrent()
        assertTrue("Expected docA remote fetch to start", slowHtmlStarted.isCompleted)

        val resultB = dm.downloadArticle(docB, downloadInlineImages = false)
        assertNotNull("docB on same mutex stripe must complete while docA is stalled on network", resultB)
        assertTrue(resultB!!.isDownloaded)
        assertEquals(0, baseDownloader.streamedBytesReadByUrl.size)

        releaseSlowHtml.complete(Unit)
        val resultA = jobA.await()
        assertNotNull(resultA)
        assertTrue(resultA!!.isDownloaded)

        // 2. Concurrent downloadBookEpub for the SAME book coalesces safely via per-book transfer lock (only 1 transfer)
        val bookDoc = ReaderDocumentEntity(
            id = "book_coalesce",
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = "book_coalesce",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Coalesced Book",
        )
        docDao.upsert(bookDoc)

        val dl1 = async { dm.downloadBookEpub(bookDoc, preloadedRawSourceUrl = epubUrl) }
        testScheduler.runCurrent()
        assertTrue(epubTransferStarted.isCompleted)

        val dl2 = async { dm.downloadBookEpub(bookDoc, preloadedRawSourceUrl = epubUrl) }
        testScheduler.runCurrent()
        assertEquals("Second concurrent download of same book must wait on per-book lock", 1, epubDownloadCalls)

        releaseEpubTransfer.complete(Unit)
        val r1 = dl1.await()
        val r2 = dl2.await()
        assertNotNull(r1)
        assertNotNull(r2)
        assertTrue(r1!!.isDownloaded)
        assertTrue(r2!!.isDownloaded)
        assertEquals("Second caller must observe downloaded book and skip redundant transfer", 1, epubDownloadCalls)
    }

    @Test
    fun midFlightPruneClearCacheAndRowDeletion_abortDownloadsWithoutResurrectingOrOrphaningFiles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_midflight_races")
        val docDao = InMemoryReaderDocumentDao()
        val baseDownloader = FakeAssetDownloader()
        val account = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single()

        val epubSourceFile = File(tempDir, "race_sample.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubSourceFile,
            title = "Race Book",
            chapters = listOf("Ch 1" to "<html><body><p>Race book content</p></body></html>"),
        )
        val epubBytes = epubSourceFile.readBytes()
        val imgBytes = ReaderTestFixtures.makeValidPngHeader(120, 80)

        var epubStarted = CompletableDeferred<Unit>()
        var releaseEpub = CompletableDeferred<Unit>()
        var articleStarted = CompletableDeferred<Unit>()
        var releaseArticle = CompletableDeferred<Unit>()

        val gatedFeedBackend = object : FakeFeedBackend() {
            override suspend fun fetchArticleHtml(
                account: AccountRecord,
                remoteId: String,
            ): com.epod.reader.backends.model.NormalizedDocument {
                articleStarted.complete(Unit)
                releaseArticle.await()
                val imgUrl = "https://cdn.example.com/race_img_$remoteId.png"
                baseDownloader.binaryAssets[imgUrl] = imgBytes
                return com.epod.reader.testutil.testNormalizedDocument(
                    remoteId = remoteId,
                    tabSlot = TabSlot.FEED,
                    location = com.epod.reader.backends.model.NormalizedArticleLocation.FEED,
                    title = "Race Article $remoteId",
                    htmlContent = "<p>Article $remoteId</p><img src=\"$imgUrl\"/>",
                )
            }
        }

        val gatedDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
            override suspend fun downloadToFile(
                url: String,
                destFile: File,
                resumePartFile: File,
                maxBytes: Long,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
            ): File {
                epubStarted.complete(Unit)
                releaseEpub.await()
                return baseDownloader.downloadToFile(
                    url = url,
                    destFile = destFile,
                    resumePartFile = resumePartFile,
                    maxBytes = maxBytes,
                    account = account,
                    includeAccountAuthIfSameOrigin = includeAccountAuthIfSameOrigin,
                    acceptHeader = acceptHeader,
                )
            }
        }

        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = gatedDownloader,
            resolveBackend = { tab, _ ->
                when (tab) {
                    TabSlot.FEED -> ResolvedTabBackend(account = account, feedBackend = gatedFeedBackend)
                    TabSlot.BOOKS -> ResolvedTabBackend(account = account, booksBackend = FakeBooksBackend())
                    else -> null
                }
            },
            documentDao = docDao,
            artworkRepository = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers").apply { mkdirs() },
                assetDownloader = gatedDownloader,
                ioDispatcher = ioDispatcher,
                imageTranscoder = { raw, _, _ -> raw },
            ),
            ioDispatcher = ioDispatcher,
        )

        fun assertNoBookFilesOnDisk(docId: String) {
            val epub = dm.bookEpubFile(docId)
            assertFalse("EPUB must not exist for $docId", epub.exists())
            assertFalse("Staged EPUB must not exist for $docId", File(dm.booksDir, "${epub.name}.staged").exists())
            assertFalse("Part EPUB must not exist for $docId", dm.bookEpubPartFile(docId).exists())
            assertFalse("EPUB assets dir must not exist for $docId", SafeKey.resolveChildDir(dm.epubAssetsCacheDir, docId).exists())
        }

        fun assertNoArticleFilesOnDisk(docId: String) {
            val html = dm.articleHtmlFile(docId)
            assertFalse("HTML must not exist for $docId", html.exists())
            assertFalse("Temp HTML must not exist for $docId", File(dm.articlesDir, "${html.name}.tmp").exists())
            assertFalse("Inline image dir must not exist for $docId", dm.articleImagesDir(docId).exists())
        }

        fun newBook(id: String) = ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = id,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book $id",
        )

        fun newArticle(id: String) = ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = id,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Article $id",
        )

        // 1a. pruneDocumentContent racing mid-flight with downloadBookEpub
        val bookPrune = newBook("book_prune_race")
        val urlPrune = "https://cdn.example.com/book_prune_race.epub"
        baseDownloader.binaryAssets[urlPrune] = epubBytes
        docDao.upsert(bookPrune)
        epubStarted = CompletableDeferred()
        releaseEpub = CompletableDeferred()
        val bookPruneJob = async { dm.downloadBookEpub(bookPrune, preloadedRawSourceUrl = urlPrune) }
        testScheduler.runCurrent()
        assertTrue(epubStarted.isCompleted)
        dm.pruneDocumentContent(bookPrune.id)
        releaseEpub.complete(Unit)
        assertNull("pruneDocumentContent mid-flight must abort downloadBookEpub", bookPruneJob.await())
        assertFalse(docDao.getById(bookPrune.id)!!.isDownloaded)
        assertNoBookFilesOnDisk(bookPrune.id)

        // 1b. pruneDocumentContent racing mid-flight with downloadArticle
        val artPrune = newArticle("art_prune_race")
        docDao.upsert(artPrune)
        articleStarted = CompletableDeferred()
        releaseArticle = CompletableDeferred()
        val artPruneJob = async { dm.downloadArticle(artPrune, downloadInlineImages = true) }
        testScheduler.runCurrent()
        assertTrue(articleStarted.isCompleted)
        dm.pruneDocumentContent(artPrune.id)
        releaseArticle.complete(Unit)
        assertNull("pruneDocumentContent mid-flight must abort downloadArticle", artPruneJob.await())
        assertFalse(docDao.getById(artPrune.id)!!.isDownloaded)
        assertNoArticleFilesOnDisk(artPrune.id)

        // 2a. clearUnpinnedCache(emptySet()) racing mid-flight with downloadBookEpub
        val bookClear = newBook("book_clear_race")
        val urlClear = "https://cdn.example.com/book_clear_race.epub"
        baseDownloader.binaryAssets[urlClear] = epubBytes
        docDao.upsert(bookClear)
        epubStarted = CompletableDeferred()
        releaseEpub = CompletableDeferred()
        val bookClearJob = async { dm.downloadBookEpub(bookClear, preloadedRawSourceUrl = urlClear) }
        testScheduler.runCurrent()
        assertTrue(epubStarted.isCompleted)
        dm.clearUnpinnedCache(emptySet())
        releaseEpub.complete(Unit)
        assertNull("clearUnpinnedCache mid-flight must abort downloadBookEpub", bookClearJob.await())
        assertFalse(docDao.getById(bookClear.id)!!.isDownloaded)
        assertNoBookFilesOnDisk(bookClear.id)

        // 2b. clearUnpinnedCache(emptySet()) racing mid-flight with downloadArticle
        val artClear = newArticle("art_clear_race")
        docDao.upsert(artClear)
        articleStarted = CompletableDeferred()
        releaseArticle = CompletableDeferred()
        val artClearJob = async { dm.downloadArticle(artClear, downloadInlineImages = true) }
        testScheduler.runCurrent()
        assertTrue(articleStarted.isCompleted)
        dm.clearUnpinnedCache(emptySet())
        releaseArticle.complete(Unit)
        assertNull("clearUnpinnedCache mid-flight must abort downloadArticle", artClearJob.await())
        assertFalse(docDao.getById(artClear.id)!!.isDownloaded)
        assertNoArticleFilesOnDisk(artClear.id)

        // 3a. Room row deleted mid-flight (+ deleteDocumentLocalFilesIf) during downloadBookEpub
        val bookDel = newBook("book_del_race")
        val urlDel = "https://cdn.example.com/book_del_race.epub"
        baseDownloader.binaryAssets[urlDel] = epubBytes
        docDao.upsert(bookDel)
        epubStarted = CompletableDeferred()
        releaseEpub = CompletableDeferred()
        val bookDelJob = async { dm.downloadBookEpub(bookDel, preloadedRawSourceUrl = urlDel) }
        testScheduler.runCurrent()
        assertTrue(epubStarted.isCompleted)
        docDao.deleteByIdsBatch(listOf(bookDel.id))
        dm.deleteDocumentLocalFilesIf(bookDel.id) { docDao.getById(bookDel.id) == null }
        releaseEpub.complete(Unit)
        assertNull("Deleting Room row mid-flight must abort downloadBookEpub", bookDelJob.await())
        assertNull(docDao.getById(bookDel.id))
        assertNoBookFilesOnDisk(bookDel.id)

        // 3b. Room row deleted mid-flight WITHOUT deleteDocumentLocalFilesIf during downloadBookEpub (verifies hadExistingRow guard)
        val bookDelRowOnly = newBook("book_del_row_only")
        val urlDelRowOnly = "https://cdn.example.com/book_del_row_only.epub"
        baseDownloader.binaryAssets[urlDelRowOnly] = epubBytes
        docDao.upsert(bookDelRowOnly)
        epubStarted = CompletableDeferred()
        releaseEpub = CompletableDeferred()
        val bookDelRowOnlyJob = async { dm.downloadBookEpub(bookDelRowOnly, preloadedRawSourceUrl = urlDelRowOnly) }
        testScheduler.runCurrent()
        assertTrue(epubStarted.isCompleted)
        docDao.deleteByIdsBatch(listOf(bookDelRowOnly.id))
        releaseEpub.complete(Unit)
        assertNull("Deleting Room row alone mid-flight must abort downloadBookEpub", bookDelRowOnlyJob.await())
        assertNull(docDao.getById(bookDelRowOnly.id))
        assertNoBookFilesOnDisk(bookDelRowOnly.id)

        // 3c. Room row deleted mid-flight (+ deleteDocumentLocalFilesIf) during downloadArticle
        val artDel = newArticle("art_del_race")
        docDao.upsert(artDel)
        articleStarted = CompletableDeferred()
        releaseArticle = CompletableDeferred()
        val artDelJob = async { dm.downloadArticle(artDel, downloadInlineImages = true) }
        testScheduler.runCurrent()
        assertTrue(articleStarted.isCompleted)
        docDao.deleteByIdsBatch(listOf(artDel.id))
        dm.deleteDocumentLocalFilesIf(artDel.id) { docDao.getById(artDel.id) == null }
        releaseArticle.complete(Unit)
        assertNull("Deleting Room row mid-flight must abort downloadArticle", artDelJob.await())
        assertNull(docDao.getById(artDel.id))
        assertNoArticleFilesOnDisk(artDel.id)

        // 3d. Room row deleted mid-flight WITHOUT deleteDocumentLocalFilesIf during downloadArticle (verifies hadExistingRow + inline image cleanup)
        val artDelRowOnly = newArticle("art_del_row_only")
        docDao.upsert(artDelRowOnly)
        articleStarted = CompletableDeferred()
        releaseArticle = CompletableDeferred()
        val artDelRowOnlyJob = async { dm.downloadArticle(artDelRowOnly, downloadInlineImages = true) }
        testScheduler.runCurrent()
        assertTrue(articleStarted.isCompleted)
        docDao.deleteByIdsBatch(listOf(artDelRowOnly.id))
        releaseArticle.complete(Unit)
        assertNull("Deleting Room row alone mid-flight must abort downloadArticle", artDelRowOnlyJob.await())
        assertNull(docDao.getById(artDelRowOnly.id))
        assertNoArticleFilesOnDisk(artDelRowOnly.id)
    }

    @Test
    fun animatedMedia_streamsGifFirstFrameCapsTotalCacheHandlesFallbackMarkersAndCorruptPart() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("anim_cache_and_fallback")
        var now = 1_700_800_000_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val largeGif = ReaderTestFixtures.makeValidGif89a(width = 40, height = 40, frameCount = 2, extraFrame1PaddingSubBlocks = 250)
        val animGif = ReaderTestFixtures.makeValidGif89a(12, 12, frameCount = 2)
        val animWebp = ReaderTestFixtures.makeValidWebpVp8x(12, 12, animated = true)
        val staticPng = ReaderTestFixtures.makeValidPngHeader(12, 12)
        val hugeGifUrl = "https://cdn.example.com/huge_anim.gif"
        val anim1Url = "https://cdn.example.com/a1.gif"
        val anim2Url = "https://cdn.example.com/a2.gif"
        val staticThumbUrl = "https://readwise-assets.s3.amazonaws.com/still_thumb.png"
        val substackGifUrl = "https://substackcdn.com/image/fetch/\$s_!He7O!,f_auto,q_auto:good,fl_progressive:steep/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fclip_550x367.gif"
        val substackWebpUrl = "https://substackcdn.com/image/fetch/\$s_!He7O!,f_webp,q_auto:good,fl_lossy/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fclip_550x367.gif"
        val directSubstackWebpOnly = "https://substackcdn.com/image/fetch/\$s_!Abc!,f_auto/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fwebp_only.gif"
        val directWebpRewritten = "https://substackcdn.com/image/fetch/\$s_!Abc!,f_webp,fl_lossy/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fwebp_only.gif"
        val transientUrl = "https://cdn.example.com/transient.gif"
        val permMissingUrl = "https://cdn.example.com/perm_404.gif"
        val resumeRetryUrl = "https://cdn.example.com/resume_retry.gif"

        val baseDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                hugeGifUrl to largeGif,
                anim1Url to animGif,
                anim2Url to animGif,
                staticThumbUrl to staticPng,
                substackGifUrl to animGif,
                directWebpRewritten to animWebp,
                directSubstackWebpOnly to animGif,
                transientUrl to animGif,
                resumeRetryUrl to animGif,
            ),
            failDownloadStatusByUrl = mutableMapOf(substackWebpUrl to 404, permMissingUrl to 404),
        )
        var throwIoOnceForUrl: String? = null
        var corruptedPartAttempted = false
        val flakyDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
            override suspend fun downloadToFile(
                url: String,
                destFile: File,
                resumePartFile: File,
                maxBytes: Long,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
            ): File {
                if (throwIoOnceForUrl == url) {
                    throwIoOnceForUrl = null
                    throw BackendException.Network("Temporary connection reset", IOException("reset"))
                }
                if (resumePartFile.exists() && resumePartFile.length() > 0L && !corruptedPartAttempted) {
                    corruptedPartAttempted = true
                    destFile.parentFile?.mkdirs()
                    destFile.writeBytes("CORRUPT".toByteArray(StandardCharsets.UTF_8))
                    return destFile
                }
                return baseDownloader.downloadToFile(url, destFile, resumePartFile, maxBytes, account, includeAccountAuthIfSameOrigin, acceptHeader)
            }
        }
        val dao = InMemoryReaderDocumentDao()
        val artwork = MonochromeArtworkRepository(
            coversDir = File(tempDir, "covers"),
            assetDownloader = flakyDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
            colorImageTranscoder = { raw, _, _ -> raw },
        )
        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = flakyDownloader,
            resolveBackend = { _, _ -> ResolvedTabBackend(account = acc) },
            documentDao = dao,
            artworkRepository = artwork,
            ioDispatcher = ioDispatcher,
            maxAnimatedCacheTotalBytes = 150L,
            nowMs = { now },
        )

        // 1. Huge GIF streams fewer than full file bytes during inline backfill
        val htmlFile = dm.articleHtmlFile("art_gif").apply {
            parentFile?.mkdirs()
            writeText("""<p>See <img src="$hugeGifUrl"></p>""")
        }
        val doc = ReaderDocumentEntity(
            id = "art_gif", tabSlot = TabSlot.LATER.name, accountId = acc.id.value,
            kind = DocumentKinds.ARTICLE, location = DocumentLocations.LATER,
            title = "GIF Article", isDownloaded = true, localContentPath = htmlFile.absolutePath,
        )
        dao.upsert(doc)
        assertTrue(dm.backfillMissingInlineImages(doc))
        assertTrue((baseDownloader.streamedBytesReadByUrl[hugeGifUrl] ?: Long.MAX_VALUE) < largeGif.size.toLong())

        // 2. Legacy .animfail marker purged + fallbackAnimatedUrl succeeds; Substack f_webp preferred
        dm.animatedMediaCacheDir.mkdirs()
        val legacyMarker = SafeKey.resolveChildFile(dm.animatedMediaCacheDir, substackGifUrl, ".animfail").apply { writeText(now.toString()) }
        val resolvedFallback = dm.getOrFetchAnimatedMediaFile(staticThumbUrl, localPath = null, fallbackAnimatedUrl = substackGifUrl)
        assertNotNull(resolvedFallback)
        assertFalse(legacyMarker.exists())
        assertTrue(resolvedFallback!!.readBytes().contentEquals(animGif))
        assertTrue(dm.getOrFetchAnimatedMediaFile(directSubstackWebpOnly, localPath = null)!!.readBytes().contentEquals(animWebp))

        // 3. Transient network error skips .animfail2 and retries; permanent 404 writes .animfail2
        throwIoOnceForUrl = transientUrl
        assertNull(dm.getOrFetchAnimatedMediaFile(transientUrl, localPath = null))
        assertFalse(SafeKey.resolveChildFile(dm.animatedMediaCacheDir, transientUrl, ".animfail2").exists())
        assertNotNull(dm.getOrFetchAnimatedMediaFile(transientUrl, localPath = null))
        assertNull(dm.getOrFetchAnimatedMediaFile(permMissingUrl, localPath = null))
        assertTrue(SafeKey.resolveChildFile(dm.animatedMediaCacheDir, permMissingUrl, ".animfail2").exists())

        // 4. Corrupted .animbin.part deletes part and retries cleanly from byte 0
        SafeKey.resolveChildFile(dm.animatedMediaCacheDir, resumeRetryUrl, ".animbin.part").writeBytes("BAD_PART".toByteArray(StandardCharsets.UTF_8))
        val cleanRetry = dm.getOrFetchAnimatedMediaFile(resumeRetryUrl, localPath = null)
        assertTrue(corruptedPartAttempted)
        assertTrue(cleanRetry!!.readBytes().contentEquals(animGif))

        // 5. Animated cache 150B budget evicts oldest sibling
        val f1 = dm.getOrFetchAnimatedMediaFile(anim1Url, localPath = null)!!
        now += 1_000L
        val f2 = dm.getOrFetchAnimatedMediaFile(anim2Url, localPath = null)!!
        assertFalse(f1.exists())
        assertTrue(f2.exists())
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
    fun seriesSniffClassification_marksPermanentFailuresScannedPreservesTransientAndHandlesDeleted() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("series_sniff_classification")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val noOpfZipBytes = ByteArrayOutputStream().also { out ->
            ReaderTestFixtures.writeZip(out, mapOf("mimetype" to "application/epub+zip".toByteArray(StandardCharsets.UTF_8)))
        }.toByteArray()
        val urlCorrupt = "https://s3.example.com/corrupt.epub"
        val urlOversized200 = "https://s3.example.com/oversized200.epub"
        val url410 = "https://s3.example.com/gone410.epub"
        val url503 = "https://s3.example.com/flaky503.epub"
        val urlIo = "https://s3.example.com/neterr.epub"
        val url403Expired = "https://s3.example.com/expired403.epub"
        val booksBackend = FakeBooksBackend(
            rawDownloadUrlByDocId = mutableMapOf(
                "b_null_url" to null,
                "b_410_post_refresh" to url410,
                "b_503" to url503,
                "b_io" to urlIo,
                "b_403_no_refresh_url" to null,
            ),
            deletedRemoteIds = mutableSetOf("b_deleted"),
            failFetchIds = mutableSetOf("b_refresh_503"),
        )
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(urlCorrupt to "not-a-zip".toByteArray(StandardCharsets.UTF_8)),
            serveRangeFromBinaryAssets = true,
            fetchRangeHandler = { url, rangeHeader, maxBytes, account, includeAuth ->
                when (url) {
                    urlOversized200 -> null
                    url410 -> throw BackendException.PermanentProtocol(410, "Gone")
                    url503 -> throw BackendException.TransientServer(503, "Unavailable")
                    urlIo -> throw IOException("Connection reset")
                    url403Expired -> throw BackendException.PermanentProtocol(403, "Expired")
                    else -> FakeAssetDownloader(
                        binaryAssets = mutableMapOf(urlCorrupt to "not-a-zip".toByteArray(StandardCharsets.UTF_8)),
                        serveRangeFromBinaryAssets = true,
                    ).fetchRangeBytes(url, rangeHeader, maxBytes, account, includeAuth)
                }
            },
        )
        val localNoOpfFile = File(tempDir, "local_noopf.epub").apply { writeBytes(noOpfZipBytes) }
        fun bookDoc(id: String, seriesName: String = "KeepSeries", seriesIndex: Float? = 4f, localPath: String? = null) =
            ReaderDocumentEntity(
                id = id, tabSlot = TabSlot.BOOKS.name, accountId = acc.id.value, remoteId = id,
                kind = DocumentKinds.BOOK, location = DocumentLocations.LATER, shelf = "want_to_read", title = id,
                seriesName = seriesName, seriesIndex = seriesIndex, seriesMetadataScanned = false,
                isDownloaded = localPath != null, localContentPath = localPath,
            )
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                bookDoc("b_null_url"), bookDoc("b_blank_preloaded"), bookDoc("b_corrupt_zip"),
                bookDoc("b_oversized_200"), bookDoc("b_410_post_refresh"), bookDoc("b_403_no_refresh_url"),
                bookDoc("b_local_no_opf", localPath = localNoOpfFile.absolutePath),
                bookDoc("b_503", seriesName = "", seriesIndex = null),
                bookDoc("b_io", seriesName = "", seriesIndex = null),
                bookDoc("b_refresh_503", seriesName = "", seriesIndex = null),
                bookDoc("b_deleted", seriesName = "", seriesIndex = null),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir, ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
            documentDao = docDao, preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            assetDownloader = assetDownloader, booksBackend = booksBackend,
        )

        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_null_url")!!))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_blank_preloaded")!!, preloadedRawSourceUrl = "   "))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_corrupt_zip")!!, preloadedRawSourceUrl = urlCorrupt))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_oversized_200")!!, preloadedRawSourceUrl = urlOversized200))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_410_post_refresh")!!, preloadedRawSourceUrl = url403Expired))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_403_no_refresh_url")!!, preloadedRawSourceUrl = url403Expired))
        assertNull(harness.downloadManager.scanLocalBookSeriesMetadata(docDao.getById("b_local_no_opf")!!))
        for (permId in listOf("b_null_url", "b_blank_preloaded", "b_corrupt_zip", "b_oversized_200", "b_410_post_refresh", "b_403_no_refresh_url", "b_local_no_opf")) {
            val entity = docDao.getById(permId)!!
            assertTrue(entity.seriesMetadataScanned)
            assertEquals("KeepSeries", entity.seriesName)
            assertEquals(4f, entity.seriesIndex!!, 0.001f)
        }
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_503")!!))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_io")!!))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_refresh_503")!!))
        for (transId in listOf("b_503", "b_io", "b_refresh_503")) {
            assertFalse(docDao.getById(transId)!!.seriesMetadataScanned)
        }
        assertTrue(runCatching { harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_deleted")!!) }.exceptionOrNull() is BackendException.Deleted)
    }

    @Test
    fun downloadBookEpub_skipsMeteredWifiOnlyRefreshes403WithoutAuthAndRejectsCorruptZip() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val expiredUrl = "https://s3.example.com/books/expired.epub"
        val freshUrl = "https://s3.example.com/books/fresh.epub"
        val corruptUrl = "https://s3.example.com/books/corrupt.epub"
        val book = ReaderDocumentEntity(
            id = "b_1", tabSlot = TabSlot.BOOKS.name, accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "b_1", kind = DocumentKinds.BOOK, location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf, title = "Good EPUB",
        )
        val docDao = InMemoryReaderDocumentDao(listOf(book))
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(freshUrl to ReaderTestFixtures.minimalEpubBytes("Good EPUB"), corruptUrl to "not-a-zip".toByteArray()),
            failDownloadStatusByUrl = mutableMapOf(expiredUrl to 403),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(testNormalizedBook(remoteDocId = "b_1", shelf = NormalizedBookShelf.CURRENTLY_READING, rawDownloadUrl = freshUrl)),
            rawDownloadUrlByDocId = mutableMapOf("b_1" to freshUrl),
        )
        val harness = TestSyncHarness(
            tempDir = tempFolder.newFolder("dm_wifi_403_corrupt"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
            documentDao = docDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = true),
            networkMonitor = network,
            assetDownloader = assetDownloader,
            booksBackend = booksBackend,
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
        assertFalse("Metered wifiOnly must skip EPUB download", docDao.getById("b_1")!!.isDownloaded)

        network.setState(isConnected = true, isUnmeteredWifi = true)
        val downloaded = harness.downloadManager.downloadBookEpub(book, preloadedRawSourceUrl = expiredUrl)
        assertTrue(downloaded!!.isDownloaded)
        assertEquals(listOf("b_1"), booksBackend.refreshedUrlDocIds)
        assertEquals(false, assetDownloader.lastFetchIncludeAuthByUrl[freshUrl])

        val corruptErr = runCatching {
            harness.downloadManager.downloadBookEpub(book.copy(id = "b_corrupt", remoteId = "b_corrupt", isDownloaded = false, localContentPath = null), preloadedRawSourceUrl = corruptUrl)
        }.exceptionOrNull()
        assertTrue(corruptErr is IllegalStateException)
        assertFalse(harness.downloadManager.bookEpubFile("b_corrupt").exists())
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
