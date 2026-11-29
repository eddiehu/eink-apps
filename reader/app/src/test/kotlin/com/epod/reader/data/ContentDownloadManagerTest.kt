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
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TestSyncHarness
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContentDownloadManagerTest {

    @Test
    fun persistInlineArticleHtml_writesOfflineRssWithoutImageFetchAndUpdatesState() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("cdm_inline_rss").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun writeFullTextArticle_overwritesHtmlClearsStaleImageFailMarkersAndIgnoresBlankHtml() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("cdm_full_text").toFile()
        try {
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
            )

            val docId = "feedbin_1:77"
            val htmlFile = dm.articleHtmlFile(docId).apply {
                parentFile?.mkdirs()
                writeText("<p>Original RSS excerpt copy.</p>")
            }
            val failMarker = dm.articleInlineFailMarkerFile(docId, imgUrl).apply {
                parentFile?.mkdirs()
                SafeKey.writeTextAtomically(this, System.currentTimeMillis().toString())
            }
            assertTrue(failMarker.exists())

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
            assertFalse("Stale inline .fail marker must be cleared on full-text fetch", failMarker.exists())
            assertTrue("New inline image in full-text HTML must be cached", dm.articleInlineImageFile(docId, imgUrl).exists())
            assertEquals("Extracted Title", updated.title)
            assertEquals("Jane Author", updated.author)
            assertEquals("https://example.com/canonical-full", updated.sourceUrl)
            assertEquals(660, updated.wordCount)
            assertEquals(3, updated.readingMinutes)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_fetchAndStoreFullArticle_handlesOfflineFailureAndOnlineUpgradeCleanly() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("cdm_fetch_full_e2e").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun persistInlineArticleHtml_rechecksLiveRowForFullTextUpgrade_andWriteFullTextIgnoresDeletedRow() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("cdm_live_row_guards").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deleteDocumentLocalFiles_removesDiskArtifactsEvenAfterDbRowDeleted() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("cdm_delete_files_only").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
