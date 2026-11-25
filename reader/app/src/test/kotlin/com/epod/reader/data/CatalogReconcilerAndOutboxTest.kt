package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.reader.api.RangeBytesResult
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseTags
import com.epod.reader.api.ReadwiseTimestamps
import com.epod.reader.testutil.FakeBooksMcpApi
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.FakeReaderApi
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryAuthStore
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TestSyncHarness
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogReconcilerAndOutboxTest {

    @Test
    fun catalogReconcilerAndDownloadManager_persistSanitizedSourceUrlWithFallbacks() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("source_url_test").toFile()
        try {
            val now = 1_750_200_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val api = FakeReaderApi(
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "art_direct_src",
                        url = "https://read.readwise.io/read/art_direct_src",
                        sourceUrl = "https://blog.example.com/direct",
                        title = "Direct Source",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Body 1</p>",
                        updatedAt = "2025-06-16T10:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "art_fallback_url",
                        url = "https://read.readwise.io/read/art_fallback_url",
                        sourceUrl = "javascript:alert(1)",
                        title = "Fallback URL",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Body 2</p>",
                        updatedAt = "2025-06-16T10:00:00Z",
                    ),
                ),
                docById = mutableMapOf(
                    "art_backfill_src" to ReaderApiDocument(
                        id = "art_backfill_src",
                        url = "https://read.readwise.io/read/art_backfill_src",
                        sourceUrl = "https://example.org/original-post",
                        title = "Backfilled Source",
                        category = "article",
                        location = "archive",
                        htmlContent = "<p>Fetched body</p>",
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                preferences = prefs,
                readerApi = api,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncAll())
            assertEquals("https://blog.example.com/direct", docDao.getById("art_direct_src")?.sourceUrl)
            assertEquals("https://read.readwise.io/read/art_fallback_url", docDao.getById("art_fallback_url")?.sourceUrl)

            // Subsequent sync where remote omits sourceUrl retains local sourceUrl
            api.laterDocs = listOf(
                api.laterDocs[0].copy(
                    sourceUrl = null,
                    url = "https://read.readwise.io/read/art_direct_src",
                    updatedAt = "2025-06-17T10:00:00Z",
                ),
            )
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))
            assertEquals("https://blog.example.com/direct", docDao.getById("art_direct_src")?.sourceUrl)

            // downloadDocument on an existing entity with blank sourceUrl persists fetched sourceUrl
            val legacyEntity = ReaderDocumentEntity(
                id = "art_backfill_src",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Backfilled Source",
                sourceUrl = null,
                isDownloaded = false,
            )
            docDao.upsert(legacyEntity)
            val downloaded = harness.downloadManager.downloadDocument(legacyEntity)
            assertNotNull(downloaded)
            assertEquals("https://example.org/original-post", downloaded?.sourceUrl)
            assertEquals("https://example.org/original-post", docDao.getById("art_backfill_src")?.sourceUrl)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAndOutbox_reconcileFavoriteTagsBackfillDeduplicateAndMergeRemoteTags() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("favorites_sync_test").toFile()
        try {
            var now = 1_760_000_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                lastFullSyncEpochMs = now - 3_600_000L,
                hasCompletedFeedBackfill = true,
                hasCompletedTagsBackfill = false,
            )
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val favTagsJsonObj = ReadwiseJson.parseToJsonElement(
                """{"favorites":{"name":"favorites"},"reading":{"name":"reading"}}""",
            )
            val epubTagsJsonArr = ReadwiseJson.parseToJsonElement(
                """["Favorites","philosophy"]""",
            )
            val api = FakeReaderApi(
                feedDocs = listOf(
                    ReaderApiDocument(
                        id = "feed_fav",
                        title = "Fav Feed",
                        category = "rss",
                        location = "feed",
                        publishedDate = JsonPrimitive(now - 1_000L),
                        tags = favTagsJsonObj,
                    ),
                ),
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "later_plain",
                        title = "Plain Later",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Body</p>",
                        tags = ReadwiseJson.parseToJsonElement("""["reading"]"""),
                    ),
                ),
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "book_fav",
                        title = "Meditations",
                        author = "Marcus Aurelius",
                        category = "epub",
                        location = "later",
                        tags = epubTagsJsonArr,
                    ),
                ),
            )
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "101",
                        title = "Meditations",
                        author = "Marcus Aurelius",
                        shelf = "currently_reading",
                        readerDocId = "book_fav",
                        updatedAt = "2026-11-20T10:00:00Z",
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )

            // 1. hasCompletedTagsBackfill = false forces a full sweep even with recent lastFullSyncEpochMs
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
            assertTrue(prefs.hasCompletedTagsBackfill)
            assertTrue(api.listCalls.any { it.location == DocumentLocations.FEED })

            val syncedFeed = docDao.getById("feed_fav")!!
            assertTrue(syncedFeed.isFavorite)
            assertEquals(listOf("favorites", "reading"), ReadwiseTags.decodeTagsJson(syncedFeed.tagsJson))

            val syncedLater = docDao.getById("later_plain")!!
            assertFalse(syncedLater.isFavorite)
            assertEquals(listOf("reading"), ReadwiseTags.decodeTagsJson(syncedLater.tagsJson))

            val syncedBook = docDao.getById("book_fav")!!
            assertTrue(syncedBook.isFavorite)
            assertEquals(listOf("Favorites", "philosophy"), ReadwiseTags.decodeTagsJson(syncedBook.tagsJson))

            // 2. Incremental MCP book update where syntheticEpub has tags == null preserves local book favorite & tagsJson
            mcp.initialBooks[0] = mcp.initialBooks[0].copy(
                progress = 0.55f,
                updatedAt = "2026-11-21T10:00:00Z",
            )
            api.epubDocs = emptyList()
            api.feedDocs = emptyList()
            api.laterDocs = emptyList()
            now += 60_000L
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
            val afterMcpSyncBook = docDao.getById("book_fav")!!
            assertTrue(afterMcpSyncBook.isFavorite)
            assertEquals(listOf("Favorites", "philosophy"), ReadwiseTags.decodeTagsJson(afterMcpSyncBook.tagsJson))

            // 3. Offline rapid toggles deduplicate in outbox and survive mid-flight CatalogReconciler sync
            network.setState(isConnected = false)
            now += 1_000L
            harness.syncCoordinator.setDocumentFavorite("later_plain", true)
            now += 1_000L
            harness.syncCoordinator.setDocumentFavorite("later_plain", false)
            now += 1_000L
            harness.syncCoordinator.setDocumentFavorite("later_plain", true)
            assertEquals(1, outboxDao.getAllOrdered().count { it.docId == "later_plain" && it.mutationType == MutationTypes.SET_FAVORITE })
            assertTrue(docDao.getById("later_plain")!!.isFavorite)

            // Reconnect: remote doc has a tag added on another device ("deep-work"); flush merges it before PATCH and updates Room
            api.docById["later_plain"] = ReaderApiDocument(
                id = "later_plain",
                title = "Plain Later",
                category = "article",
                location = "later",
                tags = ReadwiseJson.parseToJsonElement("""["reading","deep-work"]"""),
            )
            network.setState(isConnected = true, isUnmeteredWifi = true)
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertEquals(listOf("reading", "deep-work", "favorites"), api.updatedTags["later_plain"])
            assertEquals(0, outboxDao.getAllOrdered().size)
            val mergedLocal = docDao.getById("later_plain")!!
            assertTrue(mergedLocal.isFavorite)
            assertEquals(listOf("reading", "deep-work", "favorites"), ReadwiseTags.decodeTagsJson(mergedLocal.tagsJson))

            // 4. Mid-flight sync reconciliation preserves pending SET_FAVORITE against stale remote tags
            network.setState(isConnected = false)
            harness.syncCoordinator.setDocumentFavorite("feed_fav", false)
            assertFalse(docDao.getById("feed_fav")!!.isFavorite)

            val pendingByDoc = outboxDao.getAllOrdered().groupBy { it.docId }
            val reconciler = CatalogReconciler(downloadManager = harness.downloadManager, nowMs = { now })
            val batch = reconciler.reconcileCatalogBatch(
                remoteArticles = listOf(
                    ReaderApiDocument(
                        id = "feed_fav",
                        title = "Fav Feed",
                        category = "rss",
                        location = "feed",
                        tags = favTagsJsonObj,
                    ),
                ),
                remoteEpubs = emptyList(),
                mcpBooks = null,
                existingById = docDao.getAll().associateBy { it.id },
                pendingMutationsByDoc = pendingByDoc,
                feedCutoffMs = 0L,
            )
            val reconciledFeed = batch.upserts.single { it.id == "feed_fav" }
            assertFalse(reconciledFeed.isFavorite)
            assertEquals(listOf("reading"), ReadwiseTags.decodeTagsJson(reconciledFeed.tagsJson))

            // 5. Removing the last tag ("favorites") sends emptyList()
            api.docById["solo_fav"] = ReaderApiDocument(
                id = "solo_fav",
                title = "Solo Fav",
                category = "article",
                location = "later",
                tags = ReadwiseJson.parseToJsonElement("""["favorites"]"""),
            )
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "solo_fav",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Solo Fav",
                    isFavorite = true,
                    tagsJson = """["favorites"]""",
                ),
            )
            network.setState(isConnected = true, isUnmeteredWifi = true)
            harness.syncCoordinator.setDocumentFavorite("solo_fav", false)
            assertEquals(emptyList<String>(), api.updatedTags["solo_fav"])
            assertFalse(docDao.getById("solo_fav")!!.isFavorite)
            assertEquals("[]", docDao.getById("solo_fav")!!.tagsJson)

            // 6. Transient fetchDocumentById failure retries safely without calling updateDocument
            api.tagUpdateCalls.clear()
            api.updatedTags.remove("later_plain")
            api.docById["later_plain"] = ReaderApiDocument(
                id = "later_plain",
                title = "Plain Later",
                category = "article",
                location = "later",
                tags = ReadwiseJson.parseToJsonElement("""["reading","other-device-tag","favorites"]"""),
            )
            api.failFetchIds.add("later_plain")
            harness.syncCoordinator.setDocumentFavorite("later_plain", false)
            assertTrue("updateDocument must NOT be called when fetchDocumentById fails transiently", api.tagUpdateCalls.isEmpty())
            val queuedAfter503 = outboxDao.getAllOrdered().single { it.docId == "later_plain" && it.mutationType == MutationTypes.SET_FAVORITE }
            assertEquals(1, queuedAfter503.attemptCount)

            // IOException on fetchDocumentById also retries without calling updateDocument
            api.failFetchIds.remove("later_plain")
            api.onFetchDocumentHook = { docId ->
                if (docId == "later_plain") throw IOException("Timeout")
            }
            assertFalse(harness.syncCoordinator.flushOutbox())
            assertTrue("updateDocument must NOT be called on IOException", api.tagUpdateCalls.isEmpty())
            val queuedAfterIo = outboxDao.getAllOrdered().single { it.docId == "later_plain" && it.mutationType == MutationTypes.SET_FAVORITE }
            assertEquals(2, queuedAfterIo.attemptCount)

            // Once fetchDocumentById recovers, flush merges remote tags and updates Room
            api.onFetchDocumentHook = null
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertEquals(listOf("reading", "other-device-tag"), api.updatedTags["later_plain"])
            assertEquals(0, outboxDao.getAllOrdered().size)
            val recoveredDoc = docDao.getById("later_plain")!!
            assertFalse(recoveredDoc.isFavorite)
            assertEquals(listOf("reading", "other-device-tag"), ReadwiseTags.decodeTagsJson(recoveredDoc.tagsJson))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun flushOutbox_preservesNewerUpdateProgressAfterOlderArchiveMutation() = runTest {
        val tempDir = Files.createTempDirectory("outbox_order_test").toFile()
        try {
            val api = FakeReaderApi(validToken = "tok")
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "doc_order_1",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Order Test",
                    ),
                ),
            )
            val outboxDao = InMemoryOutboxDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                authStore = InMemoryAuthStore("tok"),
                documentDao = docDao,
                outboxDao = outboxDao,
                readerApi = api,
            )

            // Enqueue older ARCHIVE_ARTICLE (id=2), then newer UPDATE_PROGRESS (id=3)
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 2L,
                    docId = "doc_order_1",
                    mutationType = MutationTypes.ARCHIVE_ARTICLE,
                    payloadJson = "{}",
                    createdAtMs = 1_000L,
                ),
            )
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 3L,
                    docId = "doc_order_1",
                    mutationType = MutationTypes.UPDATE_PROGRESS,
                    payloadJson = """{"readingProgress":0.42}""",
                    createdAtMs = 2_000L,
                ),
            )

            assertTrue(harness.syncCoordinator.flushOutbox())
            assertEquals(0, outboxDao.getAllOrdered().size)
            assertEquals(
                "Newer UPDATE_PROGRESS after older ARCHIVE_ARTICLE must not be dropped",
                0.42f,
                api.updatedProgress["doc_order_1"]!!,
                0.001f,
            )

            // SET_FAVORITE falls back to local tagsJson when fetchDocumentById returns null,
            // and falls back to payload.fallbackTags when local tagsJson is empty.
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "fav_local_fb",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Local Fallback",
                    tagsJson = """["local-tag"]""",
                ),
            )
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 10L,
                    docId = "fav_local_fb",
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = """{"isFavorite":true,"fallbackTags":["payload-tag"]}""",
                    createdAtMs = 3_000L,
                ),
            )
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 11L,
                    docId = "fav_payload_fb",
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = """{"isFavorite":true,"fallbackTags":["payload-only"]}""",
                    createdAtMs = 3_100L,
                ),
            )
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertEquals(listOf("local-tag", "favorites"), api.updatedTags["fav_local_fb"])
            assertEquals(listOf("payload-only", "favorites"), api.updatedTags["fav_payload_fb"])
            assertTrue(docDao.getById("fav_local_fb")!!.isFavorite)

            // Permanent HTTP 404 drops outbox mutation immediately without retrying
            api.onFetchDocumentHook = { docId ->
                if (docId == "fav_404") throw ReadwiseApiException(404, "Gone")
            }
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 12L,
                    docId = "fav_404",
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = """{"isFavorite":false,"fallbackTags":["favorites"]}""",
                    createdAtMs = 4_000L,
                ),
            )
            assertFalse(harness.syncCoordinator.flushOutbox())
            assertTrue("404 SET_FAVORITE must be dropped immediately", outboxDao.getAllOrdered().isEmpty())
            assertFalse(api.updatedTags.containsKey("fav_404"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun setBookStatus_syncsAllFourStatusesPreservesDnfProgressPrunesEpubAndReconciles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("book_status_sync_test").toFile()
        try {
            val now = 1_760_000_000_000L
            val initialBook = ReaderDocumentEntity(
                id = "b_status",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                readwiseBookId = "rw_book_77",
                shelf = "currently_reading",
                title = "Dune Messiah",
                author = "Frank Herbert",
                pageCount = 250,
                readingProgress = 0.42f,
                seriesName = "Dune",
                seriesIndex = 2f,
                seriesMetadataScanned = true,
                lastReadAtMs = now - 5_000L,
                addedAtMs = now - 20_000L,
                sortTimestampMs = now - 5_000L,
            )
            val api = FakeReaderApi(validToken = "valid_token")
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "rw_book_77",
                        title = "Dune Messiah",
                        author = "Frank Herbert",
                        shelf = "currently_reading",
                        progress = 0.42f,
                        updatedAt = "2026-11-20T10:00:00Z",
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = InMemoryReaderDocumentDao(listOf(initialBook)),
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )
            val epubFile = harness.downloadManager.bookEpubFile("b_status")
            epubFile.parentFile?.mkdirs()
            epubFile.writeBytes(ReaderTestFixtures.minimalEpubBytes(title = "Dune Messiah"))
            val coverFile = File(harness.coversDir, "b_status.v2.png")
            coverFile.parentFile?.mkdirs()
            coverFile.writeBytes(byteArrayOf(1, 2, 3))
            harness.documentDao.upsert(
                initialBook.copy(
                    isDownloaded = true,
                    localContentPath = epubFile.absolutePath,
                    localCoverPath = coverFile.absolutePath,
                ),
            )

            // 1. Mark DNF -> preserves 42% progress, moves to archive/did_not_finish, prunes EPUB, keeps cover
            val dnfEntity = harness.syncCoordinator.setBookStatus("b_status", BookStatus.DID_NOT_FINISH)
            assertNotNull(dnfEntity)
            assertEquals("did_not_finish", dnfEntity!!.shelf)
            assertEquals(DocumentLocations.ARCHIVE, dnfEntity.location)
            assertEquals(0.42f, dnfEntity.readingProgress, 0.0001f)
            assertEquals(0.42f, dnfEntity.bookListProgress, 0.0001f)
            assertTrue(dnfEntity.isDnfBook)
            assertTrue(dnfEntity.isDoneBook)
            assertFalse(dnfEntity.isFinishedBook)
            assertEquals(BookStatus.DID_NOT_FINISH, dnfEntity.resolvedBookStatus)
            assertFalse("DNF must prune cached EPUB", epubFile.exists())
            assertTrue("DNF must keep cover artwork", coverFile.exists())

            assertTrue(harness.syncCoordinator.flushOutbox())
            assertEquals(DocumentLocations.ARCHIVE, api.updatedLocations["b_status"])
            assertEquals(0.42f, api.updatedProgress["b_status"]!!, 0.0001f)
            assertEquals("did_not_finish", mcp.updatedShelvesByBookId["rw_book_77"])

            // Remote sync preserves DNF, 42% progress, and scanned series metadata
            api.epubDocs = listOf(
                ReaderApiDocument(
                    id = "b_status",
                    title = "Dune Messiah",
                    author = "Frank Herbert",
                    category = "epub",
                    location = "archive",
                    readingProgress = 0.42f,
                    updatedAt = "2026-11-22T12:00:00Z",
                ),
            )
            mcp.initialBooks[0] = mcp.initialBooks[0].copy(
                shelf = "did_not_finish",
                progress = 0.42f,
                updatedAt = "2026-11-22T12:00:00Z",
            )
            assertTrue(harness.syncCoordinator.syncAll())
            val afterSync = harness.documentDao.getById("b_status")!!
            assertEquals(BookStatus.DID_NOT_FINISH, afterSync.resolvedBookStatus)
            assertEquals(0.42f, afterSync.readingProgress, 0.0001f)
            assertEquals("Dune", afterSync.seriesName)
            assertEquals(2f, afterSync.seriesIndex!!, 0.001f)
            assertTrue(afterSync.seriesMetadataScanned)

            // 2. Move DNF (42%) to Want to Read -> preserves 42% bookmark and resolves to WANT_TO_READ
            val wtrFromDnf = harness.syncCoordinator.setBookStatus("b_status", BookStatus.WANT_TO_READ)!!
            assertEquals("want_to_read", wtrFromDnf.shelf)
            assertEquals(DocumentLocations.LATER, wtrFromDnf.location)
            assertEquals(0.42f, wtrFromDnf.readingProgress, 0.0001f)
            assertEquals(BookStatus.WANT_TO_READ, wtrFromDnf.resolvedBookStatus)

            // 3. Move Want to Read (42%) -> Reading -> preserves 42%, then Reading (42%) -> Want to Read preserves 42%
            val readingEntity = harness.syncCoordinator.setBookStatus("b_status", BookStatus.READING)!!
            assertEquals("currently_reading", readingEntity.shelf)
            assertEquals(0.42f, readingEntity.readingProgress, 0.0001f)
            assertEquals(BookStatus.READING, readingEntity.resolvedBookStatus)

            val wtrFromReading = harness.syncCoordinator.setBookStatus("b_status", BookStatus.WANT_TO_READ)!!
            assertEquals("want_to_read", wtrFromReading.shelf)
            assertEquals(0.42f, wtrFromReading.readingProgress, 0.0001f)
            assertEquals(BookStatus.WANT_TO_READ, wtrFromReading.resolvedBookStatus)

            // 4. Mark Finished -> 1f progress, finished, archive; then Finished -> Want to Read resets 100% -> 0%
            val finishedEntity = harness.syncCoordinator.setBookStatus("b_status", BookStatus.FINISHED)!!
            assertEquals("finished", finishedEntity.shelf)
            assertEquals(DocumentLocations.ARCHIVE, finishedEntity.location)
            assertEquals(1f, finishedEntity.readingProgress, 0.0001f)
            assertEquals(BookStatus.FINISHED, finishedEntity.resolvedBookStatus)

            val wtrFromFinished = harness.syncCoordinator.setBookStatus("b_status", BookStatus.WANT_TO_READ)!!
            assertEquals("want_to_read", wtrFromFinished.shelf)
            assertEquals(DocumentLocations.LATER, wtrFromFinished.location)
            assertEquals(0f, wtrFromFinished.readingProgress, 0.0001f)
            assertEquals(BookStatus.WANT_TO_READ, wtrFromFinished.resolvedBookStatus)

            // 5. removeBookDownload deletes cached EPUB while keeping metadata & cover
            val epubFile2 = harness.downloadManager.bookEpubFile("b_dl")
            epubFile2.writeBytes(ReaderTestFixtures.minimalEpubBytes(title = "Download Removable"))
            harness.documentDao.upsert(
                ReaderDocumentEntity(
                    id = "b_dl",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Download Removable",
                    readingProgress = 0.25f,
                    isDownloaded = true,
                    localContentPath = epubFile2.absolutePath,
                    localCoverPath = coverFile.absolutePath,
                ),
            )
            harness.syncCoordinator.removeBookDownload("b_dl")
            assertFalse(epubFile2.exists())
            val afterRemove = harness.documentDao.getById("b_dl")!!
            assertFalse(afterRemove.isDownloaded)
            assertNull(afterRemove.localContentPath)
            assertEquals(0.25f, afterRemove.readingProgress, 0.0001f)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun outboxDedupe_preservesNewerProgressAfterReset_keepsProgressBeforeNonTerminalStatus_andSupportsLegacyMutations() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("book_outbox_dedupe_test").toFile()
        try {
            val api = FakeReaderApi(validToken = "valid_token")
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(id = "rw_1", title = "One", shelf = "want_to_read"),
                    ReadwiseBook(id = "rw_2", title = "Two", shelf = "finished"),
                ),
            )
            val doc1 = ReaderDocumentEntity(
                id = "doc_1",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                readwiseBookId = "rw_1",
                title = "One",
                readingProgress = 0.35f,
            )
            val doc2 = ReaderDocumentEntity(
                id = "doc_2",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                readwiseBookId = "rw_2",
                shelf = "finished",
                title = "Two",
                readingProgress = 1f,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = InMemoryReaderDocumentDao(listOf(doc1, doc2)),
                readerApi = api,
                mcpApi = mcp,
            )

            // Sequence on doc_1:
            // id=1: UPDATE_PROGRESS(0.10)  (superseded by id=2 SET_BOOK_STATUS FINISHED)
            // id=2: SET_BOOK_STATUS(FINISHED)
            // id=3: SET_BOOK_STATUS(READING, targetProgress=0.0, resetProgress=true)
            // id=4: UPDATE_PROGRESS(0.35)  (NEWER than id=3 -> MUST be preserved!)
            // id=5: SET_BOOK_STATUS(READING, targetProgress=0.35, resetProgress=false) -> non-terminal, must NOT kill id=4!
            val statusFinishedPayload = ReadwiseJson.encodeToString(
                SetBookStatusMutationPayload.serializer(),
                SetBookStatusMutationPayload(status = BookStatus.FINISHED, targetProgress = 1f, resetProgress = true, readwiseBookId = "rw_1", title = "One"),
            )
            val statusRestartPayload = ReadwiseJson.encodeToString(
                SetBookStatusMutationPayload.serializer(),
                SetBookStatusMutationPayload(status = BookStatus.READING, targetProgress = 0f, resetProgress = true, readwiseBookId = "rw_1", title = "One"),
            )
            val statusPreservePayload = ReadwiseJson.encodeToString(
                SetBookStatusMutationPayload.serializer(),
                SetBookStatusMutationPayload(status = BookStatus.READING, targetProgress = 0.35f, resetProgress = false, readwiseBookId = "rw_1", title = "One"),
            )
            harness.outboxDao.insert(OutboxMutationEntity(id = 1L, docId = "doc_1", mutationType = MutationTypes.UPDATE_PROGRESS, payloadJson = """{"readingProgress":0.10}""", createdAtMs = 1_000L))
            harness.outboxDao.insert(OutboxMutationEntity(id = 2L, docId = "doc_1", mutationType = MutationTypes.SET_BOOK_STATUS, payloadJson = statusFinishedPayload, createdAtMs = 2_000L))
            harness.outboxDao.insert(OutboxMutationEntity(id = 3L, docId = "doc_1", mutationType = MutationTypes.SET_BOOK_STATUS, payloadJson = statusRestartPayload, createdAtMs = 3_000L))
            harness.outboxDao.insert(OutboxMutationEntity(id = 4L, docId = "doc_1", mutationType = MutationTypes.UPDATE_PROGRESS, payloadJson = """{"readingProgress":0.35}""", createdAtMs = 4_000L))
            harness.outboxDao.insert(OutboxMutationEntity(id = 5L, docId = "doc_1", mutationType = MutationTypes.SET_BOOK_STATUS, payloadJson = statusPreservePayload, createdAtMs = 5_000L))

            // Legacy FINISH_BOOK on doc_2 still executes cleanly
            harness.outboxDao.insert(
                OutboxMutationEntity(
                    id = 10L,
                    docId = "doc_2",
                    mutationType = MutationTypes.FINISH_BOOK,
                    payloadJson = """{"readwiseBookId":"rw_2","title":"Two","author":"","pageCount":10}""",
                    createdAtMs = 6_000L,
                ),
            )

            assertTrue(harness.syncCoordinator.flushOutbox())
            assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
            val doc1ProgressUpdates = api.updates.filter { it.first == "doc_1" && it.second != null }.map { it.second!! }
            assertFalse("Older progress 0.10 before reset must be superseded", doc1ProgressUpdates.any { kotlin.math.abs(it - 0.10f) < 0.01f })
            assertTrue("Newer progress 0.35 after reset must be preserved and uploaded", doc1ProgressUpdates.any { kotlin.math.abs(it - 0.35f) < 0.01f })
            assertEquals("finished", mcp.updatedShelvesByBookId["rw_2"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_scansLocalEpubSeriesAndSniffsUnscanned0PercentBookWith403Refresh() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("book_series_sync_scan_test").toFile()
        try {
            val localEpubBytes = ReaderTestFixtures.minimalEpubBytes(
                title = "The Final Empire",
                seriesName = "Mistborn",
                seriesIndex = 1f,
                useEpub3Series = false,
            )
            val remoteEpubBytes = ReaderTestFixtures.minimalEpubBytes(
                title = "Words of Radiance",
                seriesName = "Stormlight Archive",
                seriesIndex = 2f,
                useEpub3Series = true,
            )
            val expiredUrl = "https://s3.example.com/expired.epub"
            val freshUrl = "https://s3.example.com/fresh.epub"

            val localBook = ReaderDocumentEntity(
                id = "b_local",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "The Final Empire",
                readingProgress = 0.25f,
                seriesMetadataScanned = false,
            )
            val api = FakeReaderApi(
                validToken = "valid_token",
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "b_local",
                        title = "The Final Empire",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.25f,
                        updatedAt = "2026-11-20T09:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "b_remote_0",
                        title = "Words of Radiance",
                        category = "epub",
                        location = "later",
                        readingProgress = 0f,
                        rawSourceUrl = expiredUrl,
                        updatedAt = "2026-11-20T09:00:00Z",
                    ),
                ),
                binaryAssets = mutableMapOf(
                    freshUrl to remoteEpubBytes,
                ),
                serveRangeFromBinaryAssets = true,
            )
            // First hit to expiredUrl returns 403; fetchDocumentById returns freshUrl
            var expiredCalls = 0
            api.fetchRangeHandler = { url, rangeHeader, maxBytes, includeAuth ->
                api.rangeRequests.add(Triple(url, rangeHeader, includeAuth))
                if (url == expiredUrl) {
                    expiredCalls++
                    api.docById["b_remote_0"] = api.epubDocs[1].copy(rawSourceUrl = freshUrl)
                    throw ReadwiseApiException(403, "Expired URL")
                }
                val bytes = api.binaryAssets[url] ?: error("Unexpected url $url")
                if (rangeHeader.startsWith("bytes=-")) {
                    val suffix = rangeHeader.removePrefix("bytes=-").toInt()
                    val start = (bytes.size - suffix).coerceAtLeast(0)
                    RangeBytesResult(206, bytes.copyOfRange(start, bytes.size), bytes.size.toLong())
                } else {
                    val (s, e) = rangeHeader.removePrefix("bytes=").split("-").map { it.toInt() }
                    val endInc = minOf(e, bytes.lastIndex)
                    RangeBytesResult(206, bytes.copyOfRange(s, endInc + 1), bytes.size.toLong())
                }
            }

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = InMemoryReaderDocumentDao(listOf(localBook)),
                readerApi = api,
            )
            val localFile = harness.downloadManager.bookEpubFile("b_local")
            localFile.parentFile?.mkdirs()
            localFile.writeBytes(localEpubBytes)
            harness.documentDao.upsert(localBook.copy(isDownloaded = true, localContentPath = localFile.absolutePath))

            // Metered network: syncAll scans local downloaded EPUB offline/metered, while skipping remote Range sniff
            harness.preferences.setWifiOnlyDownloads(true)
            harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = false)

            assertTrue(harness.syncCoordinator.syncAll())
            val scannedLocal = harness.documentDao.getById("b_local")!!
            assertTrue(scannedLocal.seriesMetadataScanned)
            assertEquals("Mistborn", scannedLocal.seriesName)
            assertEquals(1f, scannedLocal.seriesIndex!!, 0.001f)
            assertFalse(harness.documentDao.getById("b_remote_0")!!.seriesMetadataScanned)

            // Unmetered Wi-Fi: syncAll sniffs 0% unread EPUB via Range (+ 1x 403 URL refresh) without full EPUB download
            harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = true)
            assertTrue(harness.syncCoordinator.syncAll())

            val scannedRemote = harness.documentDao.getById("b_remote_0")!!
            assertTrue(scannedRemote.seriesMetadataScanned)
            assertEquals("Stormlight Archive", scannedRemote.seriesName)
            assertEquals(2f, scannedRemote.seriesIndex!!, 0.001f)
            assertFalse("Remote Range sniff must NOT download full EPUB into books/", scannedRemote.isDownloaded)
            assertEquals(1, expiredCalls)
            assertTrue("All range calls must omit Readwise auth", api.rangeRequests.all { !it.third })
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
