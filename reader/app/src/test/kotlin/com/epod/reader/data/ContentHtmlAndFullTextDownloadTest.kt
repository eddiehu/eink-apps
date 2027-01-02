package com.epod.reader.data

import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TestSyncHarness
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.DeviceScreenMetricsPx
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

@OptIn(ExperimentalCoroutinesApi::class)
class ContentHtmlAndFullTextDownloadTest {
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

}
