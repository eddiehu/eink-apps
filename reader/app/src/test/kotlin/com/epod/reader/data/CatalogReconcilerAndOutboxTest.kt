package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.reader.api.RangeBytesResult
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReaderSaveUrlResponse
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseTags
import com.epod.reader.api.ReadwiseTimestamps
import com.epod.reader.api.RemoteDocumentDeletedException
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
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
            // Keep book_fav resolvable via fetchDocumentById so auto-download treats it as existing remotely without raw_source_url
            api.docById["book_fav"] = api.epubDocs.single()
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

    @Test
    fun syncAll_reconcileBooksCatalogPrunesDeletedBooksWithin24hWhilePreservingOutboxAndIncrementalArticles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("books_reconcile_manual_test").toFile()
        try {
            val now = 1_760_000_000_000L
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                lastFullSyncEpochMs = now - 3_600_000L,
                hasCompletedFeedBackfill = true,
                hasCompletedTagsBackfill = true,
            )
            val initialDocs = listOf(
                ReaderDocumentEntity(
                    id = "art_later_keep",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Later Article",
                ),
                ReaderDocumentEntity(
                    id = "book_keep",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    readwiseBookId = "rw_keep",
                    title = "Book Keep",
                    seriesMetadataScanned = true,
                ),
                ReaderDocumentEntity(
                    id = "book_deleted_later",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "Deleted Later Ghost",
                    seriesMetadataScanned = true,
                ),
                ReaderDocumentEntity(
                    id = "book_deleted_done",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.ARCHIVE,
                    shelf = "finished",
                    readwiseBookId = "rw_done_ghost",
                    title = "Deleted Done Ghost",
                    readingProgress = 1f,
                    seriesMetadataScanned = true,
                ),
                ReaderDocumentEntity(
                    id = "book_deleted_pending",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Deleted Pending Outbox",
                    seriesMetadataScanned = true,
                ),
            )
            val docDao = InMemoryReaderDocumentDao(initialDocs)
            val outboxDao = InMemoryOutboxDao()
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 1L,
                    docId = "book_deleted_pending",
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = """{"isFavorite":true,"fallbackTags":[]}""",
                    createdAtMs = now - 1_000L,
                ),
            )

            val api = FakeReaderApi(
                validToken = "valid_token",
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "book_keep",
                        title = "Book Keep",
                        category = "epub",
                        location = "later",
                        updatedAt = ReadwiseTimestamps.formatEpochMs(now - 7_200_000L),
                    ),
                ),
                failFetchIds = mutableSetOf("book_deleted_pending"),
            )
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(id = "rw_keep", title = "Book Keep", shelf = "currently_reading", readerDocId = "book_keep"),
                    // Unmatched MCP book matching deleted book must NOT resurrect deleted EPUB row on full EPUB sweep
                    ReadwiseBook(id = "rw_done_ghost", title = "Deleted Done Ghost", shelf = "finished"),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )

            val deletedLaterEpub = harness.downloadManager.bookEpubFile("book_deleted_later").apply {
                parentFile?.mkdirs()
                writeBytes(ReaderTestFixtures.minimalEpubBytes(title = "Deleted Later Ghost"))
            }
            val deletedLaterCover = File(harness.coversDir, "book_deleted_later.v2.png").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
            }
            val deletedDoneCover = File(harness.coversDir, "book_deleted_done.v2.png").apply {
                writeBytes(byteArrayOf(4, 5, 6))
            }
            val keepCover = File(harness.coversDir, "book_keep.v2.png").apply {
                writeBytes(byteArrayOf(7, 8, 9))
            }
            val keepEpub = harness.downloadManager.bookEpubFile("book_keep").apply {
                writeBytes(ReaderTestFixtures.minimalEpubBytes(title = "Book Keep"))
            }
            docDao.upsert(initialDocs[1].copy(isDownloaded = true, localContentPath = keepEpub.absolutePath, localCoverPath = keepCover.absolutePath))
            docDao.upsert(initialDocs[2].copy(isDownloaded = true, localContentPath = deletedLaterEpub.absolutePath, localCoverPath = deletedLaterCover.absolutePath))
            docDao.upsert(initialDocs[3].copy(localCoverPath = deletedDoneCover.absolutePath))

            // Incremental sync with reconcileBooksCatalog = true prunes deleted active + done books within 24h
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = true))

            assertTrue("Incremental books reconcile must NOT sweep location=later articles", api.listCalls.none { it.location == DocumentLocations.LATER })
            assertTrue(api.listCalls.any { it.category == "epub" })
            assertNotNull("Incremental Later article must stay preserved", docDao.getById("art_later_keep"))
            assertNotNull(docDao.getById("book_keep"))
            assertNotNull("Book with pending outbox mutation must stay preserved", docDao.getById("book_deleted_pending"))
            assertNull("Deleted active ghost book must be pruned", docDao.getById("book_deleted_later"))
            assertNull("Deleted done ghost book must be pruned", docDao.getById("book_deleted_done"))
            assertFalse(deletedLaterEpub.exists())
            assertFalse(deletedLaterCover.exists())
            assertFalse(deletedDoneCover.exists())
            assertTrue(keepCover.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_incrementalNewEpubInDeltaAutomaticallySweepsAndPrunesOldDuplicate() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("books_reupload_dedupe_test").toFile()
        try {
            val now = 1_760_000_000_000L
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                lastFullSyncEpochMs = now - 3_600_000L,
                hasCompletedFeedBackfill = true,
                hasCompletedTagsBackfill = true,
            )
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "old_dup_id",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "want_to_read",
                        title = "Wind and Truth",
                        author = "Brandon Sanderson",
                        seriesMetadataScanned = true,
                    ),
                    ReaderDocumentEntity(
                        id = "other_book_id",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "want_to_read",
                        title = "Other Book",
                        seriesMetadataScanned = true,
                    ),
                ),
            )
            val api = FakeReaderApi(
                validToken = "valid_token",
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "other_book_id",
                        title = "Other Book",
                        category = "epub",
                        location = "later",
                        updatedAt = ReadwiseTimestamps.formatEpochMs(now - 7_200_000L),
                    ),
                    ReaderApiDocument(
                        id = "new_reupload_id",
                        title = "Wind and Truth",
                        author = "Brandon Sanderson",
                        category = "epub",
                        location = "later",
                        updatedAt = ReadwiseTimestamps.formatEpochMs(now - 60_000L),
                    ),
                ),
            )
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(id = "rw_wind", title = "Wind and Truth", author = "Brandon Sanderson", shelf = "want_to_read"),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = docDao,
                preferences = prefs,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )
            val oldCover = File(harness.coversDir, "old_dup_id.v2.png").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
            }
            val oldEpub = harness.downloadManager.bookEpubFile("old_dup_id").apply {
                parentFile?.mkdirs()
                writeBytes(ReaderTestFixtures.minimalEpubBytes(title = "Wind and Truth"))
            }
            docDao.upsert(docDao.getById("old_dup_id")!!.copy(isDownloaded = true, localContentPath = oldEpub.absolutePath, localCoverPath = oldCover.absolutePath))

            // Incremental sync WITHOUT reconcileBooksCatalog=true detects new_reupload_id in delta and sweeps EPUBs
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = false))
            assertTrue(api.listCalls.any { it.category == "epub" })
            assertNull("Deleted duplicate old book must be pruned when re-uploaded EPUB arrives", docDao.getById("old_dup_id"))
            assertNotNull(docDao.getById("new_reupload_id"))
            assertNotNull(docDao.getById("other_book_id"))
            assertFalse(oldEpub.exists())
            assertFalse(oldCover.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_truncatedBooksCatalogPreservesUnseenLocalBooks() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("books_truncated_test").toFile()
        try {
            val now = 1_760_000_000_000L
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                lastFullSyncEpochMs = now - 3_600_000L,
                hasCompletedFeedBackfill = true,
                hasCompletedTagsBackfill = true,
            )
            val epubs = (1..52).map { idx ->
                ReaderApiDocument(
                    id = "epub_$idx",
                    title = "Book $idx",
                    category = "epub",
                    location = "later",
                    updatedAt = ReadwiseTimestamps.formatEpochMs(now - 7_200_000L),
                )
            }
            val tailBook = ReaderDocumentEntity(
                id = "epub_52",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Book 52",
                seriesMetadataScanned = true,
            )
            val docDao = InMemoryReaderDocumentDao(listOf(tailBook))
            val api = FakeReaderApi(
                validToken = "valid_token",
                epubDocs = epubs,
                epubPageSize = 1,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = docDao,
                preferences = prefs,
                readerApi = api,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = true))
            assertNotNull("Truncated incremental EPUB sweep must preserve unseen tail book", docDao.getById("epub_52"))
            assertEquals(51, docDao.getAllBookIds().size) // 50 swept + epub_52 preserved

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))
            assertNotNull("Truncated full sync EPUB sweep must preserve unseen tail book", docDao.getById("epub_52"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun downloadDocumentNowAndAutoDownloads_purgeConfirmed404GhostWhileKeepingBlankUrlBook() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("ghost_download_purge_test").toFile()
        try {
            val now = 1_760_000_000_000L
            val validEpubBytes = ReaderTestFixtures.minimalEpubBytes(title = "Valid Reading Book")
            val validUrl = "https://s3.example.com/valid_book.epub"
            val expired403Url = "https://s3.example.com/expired_deleted.epub"

            val ghost404 = ReaderDocumentEntity(
                id = "book_404_ghost",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Ghost 404 Book",
            )
            val blankUrlBook = ReaderDocumentEntity(
                id = "book_blank_url",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Blank URL Book",
            )
            val expired403Ghost = ReaderDocumentEntity(
                id = "book_expired_403_ghost",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "Expired 403 Ghost",
            )
            val validReading = ReaderDocumentEntity(
                id = "book_valid_reading",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "Valid Reading Book",
                seriesMetadataScanned = true,
            )

            val docDao = InMemoryReaderDocumentDao(listOf(ghost404, blankUrlBook, validReading))
            val outboxDao = InMemoryOutboxDao()
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 1L,
                    docId = "book_404_ghost",
                    mutationType = MutationTypes.UPDATE_PROGRESS,
                    payloadJson = """{"readingProgress":0.25}""",
                    createdAtMs = now - 500L,
                ),
            )
            val api = FakeReaderApi(
                validToken = "valid_token",
                docById = mutableMapOf(
                    "book_blank_url" to ReaderApiDocument(
                        id = "book_blank_url",
                        title = "Blank URL Book",
                        category = "epub",
                        location = "later",
                        rawSourceUrl = "   ",
                    ),
                    "book_valid_reading" to ReaderApiDocument(
                        id = "book_valid_reading",
                        title = "Valid Reading Book",
                        category = "epub",
                        location = "later",
                        rawSourceUrl = validUrl,
                    ),
                ),
                binaryAssets = mutableMapOf(validUrl to validEpubBytes),
                failDownloadStatusByUrl = mutableMapOf(expired403Url to 403),
            )
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                lastFullSyncEpochMs = now - 3_600_000L,
                hasCompletedFeedBackfill = true,
                hasCompletedTagsBackfill = true,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                readerApi = api,
                nowMs = { now },
            )
            val ghostCover = File(harness.coversDir, "book_404_ghost.v2.png").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
            }

            // 1. Confirmed 404 (fetchDocumentById == null) throws RemoteDocumentDeletedException and purges row, outbox & cover
            val deletedErr = runCatching { harness.syncCoordinator.downloadDocumentNow("book_404_ghost") }.exceptionOrNull()
            assertTrue("Expected RemoteDocumentDeletedException, got $deletedErr", deletedErr is RemoteDocumentDeletedException)
            assertEquals(404, (deletedErr as ReadwiseApiException).statusCode)
            assertNull(docDao.getById("book_404_ghost"))
            assertTrue(outboxDao.getAllOrdered().none { it.docId == "book_404_ghost" })
            assertFalse(ghostCover.exists())

            // 2. Existing doc with blank rawSourceUrl throws plain 404 ReadwiseApiException and preserves SQLite row
            val blankErr = runCatching { harness.syncCoordinator.downloadDocumentNow("book_blank_url") }.exceptionOrNull()
            assertTrue(blankErr is ReadwiseApiException)
            assertFalse(blankErr is RemoteDocumentDeletedException)
            assertEquals(404, (blankErr as ReadwiseApiException).statusCode)
            assertNotNull("Book existing remotely with blank rawSourceUrl must NOT be purged", docDao.getById("book_blank_url"))

            // 3. Expired pre-signed URL (403) followed by fetchDocumentById == null throws RemoteDocumentDeletedException
            val refresh403Err = runCatching {
                harness.downloadManager.downloadBookEpub(expired403Ghost, preloadedRawSourceUrl = expired403Url)
            }.exceptionOrNull()
            assertTrue(refresh403Err is RemoteDocumentDeletedException)

            // 4. runAutoDownloads during syncAll purges deleted READING book and continues downloading other books
            val autoDeleteGhost = ReaderDocumentEntity(
                id = "auto_404_ghost",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "Auto 404 Ghost",
            )
            docDao.upsert(autoDeleteGhost)
            val autoGhostCover = File(harness.coversDir, "auto_404_ghost.v2.png").apply {
                writeBytes(byteArrayOf(9, 8, 7))
            }
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = false))
            assertNull("Auto-download 404 ghost must be purged", docDao.getById("auto_404_ghost"))
            assertFalse(autoGhostCover.exists())
            assertTrue("Sibling READING book must still finish auto-downloading", docDao.getById("book_valid_reading")!!.isDownloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_mcpTransitionsArchivedBooksToWantToReadAndReadingResolvingLaterAndAutoDownload() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("mcp_unarchive_transition_test").toFile()
        try {
            val t1Ms = 1_760_000_000_000L
            val t2Ms = t1Ms + 60_000L
            val t3Ms = t2Ms + 60_000L
            val t1Iso = ReadwiseTimestamps.formatEpochMs(t1Ms)
            val t2Iso = ReadwiseTimestamps.formatEpochMs(t2Ms)
            val t3Iso = ReadwiseTimestamps.formatEpochMs(t3Ms)

            val incEpubUrl = "https://s3.example.com/inc_fin.epub"
            val fullEpubUrl = "https://s3.example.com/full_fin.epub"
            val validEpubBytes = ReaderTestFixtures.minimalEpubBytes(title = "Unarchived Book")

            val incDnfBook = ReaderDocumentEntity(
                id = "inc_dnf",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                readwiseBookId = "rw_inc_dnf",
                shelf = "did_not_finish",
                title = "Incremental DNF",
                readingProgress = 0.42f,
                lastReadAtMs = t1Ms,
                remoteUpdatedAtMs = t1Ms,
                seriesMetadataScanned = true,
            )
            val incFinBook = ReaderDocumentEntity(
                id = "inc_fin",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                readwiseBookId = "rw_inc_fin",
                shelf = "finished",
                title = "Incremental Finished",
                readingProgress = 1f,
                lastReadAtMs = t1Ms,
                remoteUpdatedAtMs = t1Ms,
                seriesMetadataScanned = true,
            )
            val fullDnfBook = ReaderDocumentEntity(
                id = "full_dnf",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                readwiseBookId = "rw_full_dnf",
                shelf = "did_not_finish",
                title = "Full DNF",
                readingProgress = 0.33f,
                lastReadAtMs = t1Ms,
                remoteUpdatedAtMs = t1Ms,
                seriesMetadataScanned = true,
            )
            val fullFinBook = ReaderDocumentEntity(
                id = "full_fin",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                readwiseBookId = "rw_full_fin",
                shelf = "finished",
                title = "Full Finished",
                readingProgress = 1f,
                lastReadAtMs = t1Ms,
                remoteUpdatedAtMs = t1Ms,
                seriesMetadataScanned = true,
            )

            val docDao = InMemoryReaderDocumentDao(listOf(incDnfBook, incFinBook, fullDnfBook, fullFinBook))
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = t1Iso,
                lastFullSyncEpochMs = t1Ms,
                hasCompletedFeedBackfill = true,
                hasCompletedTagsBackfill = true,
            )
            val api = FakeReaderApi(
                validToken = "valid_token",
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "full_dnf",
                        title = "Full DNF",
                        category = "epub",
                        location = DocumentLocations.ARCHIVE,
                        readingProgress = 0.33f,
                        updatedAt = t1Iso,
                    ),
                    ReaderApiDocument(
                        id = "full_fin",
                        title = "Full Finished",
                        category = "epub",
                        location = DocumentLocations.ARCHIVE,
                        readingProgress = 1f,
                        rawSourceUrl = fullEpubUrl,
                        updatedAt = t1Iso,
                    ),
                ),
                docById = mutableMapOf(
                    "inc_fin" to ReaderApiDocument(
                        id = "inc_fin",
                        title = "Incremental Finished",
                        category = "epub",
                        location = DocumentLocations.ARCHIVE,
                        rawSourceUrl = incEpubUrl,
                        updatedAt = t1Iso,
                    ),
                ),
                binaryAssets = mutableMapOf(
                    incEpubUrl to validEpubBytes,
                    fullEpubUrl to validEpubBytes,
                ),
            )
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "rw_inc_dnf",
                        title = "Incremental DNF",
                        shelf = "want_to_read",
                        readerDocId = "inc_dnf",
                        progress = 0.42f,
                        updatedAt = t2Iso,
                    ),
                    ReadwiseBook(
                        id = "rw_inc_fin",
                        title = "Incremental Finished",
                        shelf = "currently_reading",
                        readerDocId = "inc_fin",
                        progress = 0.25f,
                        updatedAt = t2Iso,
                    ),
                    ReadwiseBook(
                        id = "rw_full_dnf",
                        title = "Full DNF",
                        shelf = "did_not_finish",
                        readerDocId = "full_dnf",
                        progress = 0.33f,
                        updatedAt = t1Iso,
                    ),
                    ReadwiseBook(
                        id = "rw_full_fin",
                        title = "Full Finished",
                        shelf = "finished",
                        readerDocId = "full_fin",
                        progress = 1f,
                        updatedAt = t1Iso,
                    ),
                ),
            )

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = docDao,
                preferences = prefs,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { t2Ms },
            )

            // 1. Incremental MCP-only delta (no EPUBs returned from Reader delta) transitions DNF->WTR & Finished->READING
            // Keep api.epubDocs temporarily empty for incremental delta, while docById still supplies download URL
            val savedFullEpubs = api.epubDocs
            api.epubDocs = emptyList()
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = false))

            val afterIncDnf = docDao.getById("inc_dnf")!!
            assertEquals(DocumentLocations.LATER, afterIncDnf.location)
            assertEquals("want_to_read", afterIncDnf.shelf)
            assertEquals(BookStatus.WANT_TO_READ, afterIncDnf.resolvedBookStatus)
            assertEquals(0.42f, afterIncDnf.readingProgress, 0.0001f)
            assertFalse(afterIncDnf.isDownloaded)

            val afterIncFin = docDao.getById("inc_fin")!!
            assertEquals(DocumentLocations.LATER, afterIncFin.location)
            assertEquals("currently_reading", afterIncFin.shelf)
            assertEquals(BookStatus.READING, afterIncFin.resolvedBookStatus)
            assertEquals(0.25f, afterIncFin.readingProgress, 0.0001f)
            assertTrue("Transitioning Finished -> READING via MCP delta must auto-download EPUB", afterIncFin.isDownloaded)

            // 2. Full sync where Reader EPUB still says archive at t1 while MCP says WTR/READING with bookUpdatedMs > epubUpdatedMs
            api.epubDocs = savedFullEpubs + listOf(
                ReaderApiDocument(
                    id = "inc_dnf",
                    title = "Incremental DNF",
                    category = "epub",
                    location = DocumentLocations.ARCHIVE,
                    readingProgress = 0.42f,
                    updatedAt = t1Iso,
                ),
                ReaderApiDocument(
                    id = "inc_fin",
                    title = "Incremental Finished",
                    category = "epub",
                    location = DocumentLocations.ARCHIVE,
                    readingProgress = 1f,
                    rawSourceUrl = incEpubUrl,
                    updatedAt = t1Iso,
                ),
            )
            mcp.initialBooks[2] = mcp.initialBooks[2].copy(
                shelf = "want_to_read",
                progress = 0.33f,
                updatedAt = t3Iso,
            )
            mcp.initialBooks[3] = mcp.initialBooks[3].copy(
                shelf = "currently_reading",
                progress = 0.15f,
                updatedAt = t3Iso,
            )
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))

            val afterFullDnf = docDao.getById("full_dnf")!!
            assertEquals(DocumentLocations.LATER, afterFullDnf.location)
            assertEquals("want_to_read", afterFullDnf.shelf)
            assertEquals(BookStatus.WANT_TO_READ, afterFullDnf.resolvedBookStatus)
            assertEquals(0.33f, afterFullDnf.readingProgress, 0.0001f)
            assertFalse(afterFullDnf.isDownloaded)

            val afterFullFin = docDao.getById("full_fin")!!
            assertEquals(DocumentLocations.LATER, afterFullFin.location)
            assertEquals("currently_reading", afterFullFin.shelf)
            assertEquals(BookStatus.READING, afterFullFin.resolvedBookStatus)
            assertEquals(0.15f, afterFullFin.readingProgress, 0.0001f)
            assertTrue("Transitioning Finished -> READING on full sync must auto-download EPUB", afterFullFin.isDownloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun flushOutbox_partialSetBookStatusRetryAfterNewerProgressSendsLatestLocalProgress() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("partial_book_status_retry_test").toFile()
        try {
            val now = 1_760_000_000_000L
            val book = ReaderDocumentEntity(
                id = "b_retry",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                readwiseBookId = "rw_retry",
                shelf = "want_to_read",
                title = "Retry Book",
                author = "Tester",
                readingProgress = 0f,
                addedAtMs = now - 10_000L,
                sortTimestampMs = now - 10_000L,
            )
            val api = FakeReaderApi(validToken = "valid_token")
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "rw_retry",
                        title = "Retry Book",
                        author = "Tester",
                        shelf = "want_to_read",
                    ),
                ),
            ).apply {
                failUpdateBookException = IOException("Transient MCP 503")
            }
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = InMemoryReaderDocumentDao(listOf(book)),
                networkMonitor = network,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )

            // 1. SET_BOOK_STATUS(READING, targetProgress=0f, resetProgress=false) succeeds on readerApi, fails on booksMcpApi
            harness.syncCoordinator.setBookStatus("b_retry", BookStatus.READING, preserveProgressOverride = true)
            assertEquals(1, harness.outboxDao.getAllOrdered().size)
            assertEquals(MutationTypes.SET_BOOK_STATUS, harness.outboxDao.getAllOrdered().single().mutationType)
            assertEquals(0f, api.updatedProgress["b_retry"]!!, 0.0001f)

            // 2. While offline, user reads further to 0.45f -> UPDATE_PROGRESS(0.45f) is queued after failed SET_BOOK_STATUS
            api.updates.clear()
            api.updatedProgress.clear()
            mcp.failUpdateBookException = null
            network.setState(isConnected = false)
            harness.syncCoordinator.recordReadingProgress("b_retry", 0.45f, enqueueSync = true)
            assertEquals(2, harness.outboxDao.getAllOrdered().size)

            // 3. Reconnect & flush: retry of SET_BOOK_STATUS must send 0.45f (not stale 0f)
            network.setState(isConnected = true, isUnmeteredWifi = true)
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
            val retryProgressWrites = api.updates.filter { it.first == "b_retry" && it.second != null }.map { it.second!! }
            assertTrue("Expected progress writes during retry flush", retryProgressWrites.isNotEmpty())
            assertTrue(
                "Retry flush must not clobber newer 0.45f progress with 0f: $retryProgressWrites",
                retryProgressWrites.all { kotlin.math.abs(it - 0.45f) < 0.0001f },
            )
            assertEquals("currently_reading", mcp.updatedShelvesByBookId["rw_retry"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun saveExternalUrlToLater_queuesOfflineDeduplicatesAndOptimisticallyMovesLocalArticleToLater() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("save_url_offline_test").toFile()
        try {
            var now = 1_760_100_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val api = FakeReaderApi(validToken = "valid_token")
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )

            val cachedHtmlFile = harness.downloadManager.articleHtmlFile("arch_cached").apply {
                parentFile?.mkdirs()
                writeText("<p>Cached content</p>")
            }
            val missingHtmlFile = harness.downloadManager.articleHtmlFile("arch_missing")

            docDao.upsertAll(
                listOf(
                    ReaderDocumentEntity(
                        id = "feed_match",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Post",
                        sourceUrl = "https://blog.example.com/post?a=1",
                        isSeen = false,
                        addedAtMs = 1_000L,
                        sortTimestampMs = 1_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "arch_cached",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.ARCHIVE,
                        title = "Archived Cached",
                        sourceUrl = "https://arch.example.com/cached",
                        isDownloaded = true,
                        localContentPath = cachedHtmlFile.absolutePath,
                        addedAtMs = 2_000L,
                        sortTimestampMs = 2_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "arch_missing",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.ARCHIVE,
                        title = "Archived Missing File",
                        sourceUrl = "https://arch.example.com/missing",
                        isDownloaded = true,
                        localContentPath = missingHtmlFile.absolutePath,
                        addedAtMs = 3_000L,
                        sortTimestampMs = 3_000L,
                    ),
                ),
            )

            // Invalid URLs return false and enqueue nothing
            assertFalse(harness.syncCoordinator.saveExternalUrlToLater("javascript:alert(1)"))
            assertFalse(harness.syncCoordinator.saveExternalUrlToLater("  "))
            assertFalse(harness.syncCoordinator.saveExternalUrlToLater("https://example.com:0/post"))
            assertFalse(harness.syncCoordinator.saveExternalUrlToLater("https://example.com:99999/post"))
            assertTrue(outboxDao.getAllOrdered().isEmpty())

            // Pre-existing stale SAVE_URL_TO_LATER row for a locally matched article is removed
            val expectedBlogSaveDocId = SyncCoordinator.buildSaveUrlOutboxDocId("https://blog.example.com/post?a=1")
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = expectedBlogSaveDocId,
                    mutationType = MutationTypes.SAVE_URL_TO_LATER,
                    payloadJson = """{"url":"https://blog.example.com/post?a=1"}""",
                    createdAtMs = now - 10_000L,
                ),
            )

            // Matching local unseen Feed article enqueues MARK_SEEN + MOVE_TO_LATER under existing.id (never SAVE_URL_TO_LATER)
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("  https://blog.example.com/post?a=1  "))
            now += 5_000L
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://blog.example.com/post?a=1"))

            assertTrue(
                "Stale SAVE_URL_TO_LATER row must be removed when local article matches",
                outboxDao.getAllOrdered().none { it.docId == expectedBlogSaveDocId },
            )
            val feedRows = outboxDao.getAllOrdered().filter { it.docId == "feed_match" }
            assertEquals(listOf(MutationTypes.MARK_SEEN, MutationTypes.MOVE_TO_LATER), feedRows.map { it.mutationType })
            assertEquals(now - 5_000L, feedRows.first { it.mutationType == MutationTypes.MARK_SEEN }.createdAtMs)
            assertEquals(now, feedRows.first { it.mutationType == MutationTypes.MOVE_TO_LATER }.createdAtMs)

            val movedFeed = docDao.getById("feed_match")!!
            assertEquals(DocumentLocations.LATER, movedFeed.location)
            assertTrue(movedFeed.isSeen)
            assertEquals(now, movedFeed.sortTimestampMs)

            // Archive items preserve valid local content only when file exists on disk and enqueue MOVE_TO_LATER under existing.id
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://arch.example.com/cached"))
            val movedCached = docDao.getById("arch_cached")!!
            assertEquals(DocumentLocations.LATER, movedCached.location)
            assertTrue(movedCached.isDownloaded)
            assertEquals(cachedHtmlFile.absolutePath, movedCached.localContentPath)
            assertEquals(
                listOf(MutationTypes.MOVE_TO_LATER),
                outboxDao.getAllOrdered().filter { it.docId == "arch_cached" }.map { it.mutationType },
            )

            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://arch.example.com/missing"))
            val movedMissing = docDao.getById("arch_missing")!!
            assertEquals(DocumentLocations.LATER, movedMissing.location)
            assertFalse(movedMissing.isDownloaded)
            assertNull(movedMissing.localContentPath)
            assertEquals(
                listOf(MutationTypes.MOVE_TO_LATER),
                outboxDao.getAllOrdered().filter { it.docId == "arch_missing" }.map { it.mutationType },
            )

            // Unmatched URL still enqueues SAVE_URL_TO_LATER under synthetic save_url:... docId and deduplicates
            val unmatchedUrl = "https://unmatched.example.com/post"
            val expectedUnmatchedDocId = SyncCoordinator.buildSaveUrlOutboxDocId(unmatchedUrl)
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater(unmatchedUrl))
            val unmatchedRows = outboxDao.getAllOrdered().filter { it.docId == expectedUnmatchedDocId }
            assertEquals(1, unmatchedRows.size)
            assertEquals(MutationTypes.SAVE_URL_TO_LATER, unmatchedRows.single().mutationType)

            // Phase 1 outbox deduplication drops older duplicate SAVE_URL_TO_LATER rows for same docId
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = expectedUnmatchedDocId,
                    mutationType = MutationTypes.SAVE_URL_TO_LATER,
                    payloadJson = """{"url":"$unmatchedUrl"}""",
                    createdAtMs = now + 10_000L,
                ),
            )
            assertEquals(2, outboxDao.getAllOrdered().count { it.docId == expectedUnmatchedDocId })

            api.docById["doc_unmatched"] = ReaderApiDocument(
                id = "doc_unmatched",
                title = "Unmatched Post",
                sourceUrl = unmatchedUrl,
                category = "article",
                location = "later",
                htmlContent = "<p>Fetched post</p>",
            )
            api.saveDocumentUrlHandler = { _, _ ->
                ReaderSaveUrlResponse(id = "doc_unmatched", url = "https://read.readwise.io/read/doc_unmatched")
            }

            network.setState(isConnected = true, isUnmeteredWifi = true)
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertEquals(listOf(unmatchedUrl to DocumentLocations.LATER), api.savedUrls)
            assertEquals(DocumentLocations.LATER, api.updatedLocations["feed_match"])
            assertEquals(true, api.updatedSeen["feed_match"])
            assertEquals(DocumentLocations.LATER, api.updatedLocations["arch_cached"])
            assertEquals(DocumentLocations.LATER, api.updatedLocations["arch_missing"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun saveExternalUrlToLater_onlineFlushReconcilesLaterRespectsAntiStubGuardAndHandles4xx5xx() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("save_url_online_test").toFile()
        try {
            val now = 1_760_200_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val api = FakeReaderApi(validToken = "valid_token")
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )

            // 1. Null/blank htmlContent (Readwise still scraping) reconciles to Later with isDownloaded == false (never caches stub HTML)
            api.saveDocumentUrlHandler = { url, _ ->
                when (url) {
                    "https://new.example.com/scraping" -> ReaderSaveUrlResponse(
                        id = "doc_scraping",
                        url = "https://read.readwise.io/read/doc_scraping",
                    )
                    "https://new.example.com/ready" -> ReaderSaveUrlResponse(
                        id = "doc_ready",
                        url = "https://read.readwise.io/read/doc_ready",
                    )
                    else -> ReaderSaveUrlResponse(
                        id = "doc_fetch_fail",
                        url = "https://read.readwise.io/read/doc_fetch_fail",
                    )
                }
            }
            api.docById["doc_scraping"] = ReaderApiDocument(
                id = "doc_scraping",
                title = "Still Scraping",
                sourceUrl = "https://new.example.com/scraping",
                summary = "Only a summary",
                category = "article",
                location = "later",
                htmlContent = null,
            )

            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://new.example.com/scraping"))
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            val scrapingDoc = docDao.getById("doc_scraping")
            assertNotNull(scrapingDoc)
            assertEquals(DocumentLocations.LATER, scrapingDoc!!.location)
            assertFalse("Must NOT mark stub HTML as downloaded when htmlContent is null", scrapingDoc.isDownloaded)
            assertNull(scrapingDoc.localContentPath)
            assertFalse(harness.downloadManager.articleHtmlFile("doc_scraping").exists())

            // 2. Non-blank htmlContent reconciles to Later AND downloads/caches HTML locally
            api.docById["doc_ready"] = ReaderApiDocument(
                id = "doc_ready",
                title = "Ready Article",
                sourceUrl = "https://new.example.com/ready",
                category = "article",
                location = "later",
                htmlContent = "<p>Full body text</p>",
            )

            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://new.example.com/ready"))
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            val readyDoc = docDao.getById("doc_ready")
            assertNotNull(readyDoc)
            assertEquals(DocumentLocations.LATER, readyDoc!!.location)
            assertTrue("Must download article when htmlContent is present", readyDoc.isDownloaded)
            assertNotNull(readyDoc.localContentPath)
            assertTrue(harness.downloadManager.articleHtmlFile("doc_ready").readText().contains("Full body text"))

            // 3. Post-save fetchDocumentById failure does NOT keep outbox row or re-POST on subsequent flush
            api.failFetchIds.add("doc_fetch_fail")
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://new.example.com/fetch-fail"))
            assertTrue("Outbox row must be deleted immediately after saveDocumentUrl succeeds", outboxDao.getAllOrdered().isEmpty())
            val callsBeforeExtraFlush = api.savedUrls.size
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertEquals("Must not re-POST after saveDocumentUrl succeeded", callsBeforeExtraFlush, api.savedUrls.size)

            // 4. Permanent 4xx drops outbox mutation immediately
            api.failSaveUrlException = ReadwiseApiException(422, "Unprocessable URL")
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://bad.example.com/422"))
            assertTrue("Permanent 422 must drop outbox mutation immediately", outboxDao.getAllOrdered().isEmpty())
            assertTrue(harness.syncCoordinator.lastSyncErrorFlow.value.orEmpty().contains("Unprocessable URL"))

            // 5. Transient 5xx retains outbox row with attemptCount == 1 and succeeds on retry
            api.failSaveUrlException = ReadwiseApiException(503, "Service Unavailable")
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://retry.example.com/503"))
            val pendingRetry = outboxDao.getAllOrdered()
            assertEquals(1, pendingRetry.size)
            assertEquals(1, pendingRetry.single().attemptCount)
            assertEquals(MutationTypes.SAVE_URL_TO_LATER, pendingRetry.single().mutationType)

            api.failSaveUrlException = null
            api.saveDocumentUrlHandler = { _, _ ->
                ReaderSaveUrlResponse(id = "doc_retried", url = "https://read.readwise.io/read/doc_retried")
            }
            api.docById["doc_retried"] = ReaderApiDocument(
                id = "doc_retried",
                title = "Retried Success",
                sourceUrl = "https://retry.example.com/503",
                category = "article",
                location = "later",
                htmlContent = "<p>Recovered</p>",
            )
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertNull(harness.syncCoordinator.lastSyncErrorFlow.value)
            val retriedDoc = docDao.getById("doc_retried")
            assertNotNull(retriedDoc)
            assertEquals(DocumentLocations.LATER, retriedDoc!!.location)
            assertTrue(retriedDoc.isDownloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun saveExternalUrlToLater_followedByArchiveArticle_supersedesMoveToLaterAndNeverResurrectsOnRetry() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("save_then_archive_test").toFile()
        try {
            var now = 1_760_300_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "feed_doc",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Doc",
                        sourceUrl = "https://example.com/feed-doc",
                        isSeen = false,
                        addedAtMs = 1_000L,
                        sortTimestampMs = 1_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "arch_doc",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.ARCHIVE,
                        title = "Archive Doc",
                        sourceUrl = "https://example.com/arch-doc",
                        isSeen = true,
                        addedAtMs = 2_000L,
                        sortTimestampMs = 2_000L,
                    ),
                ),
            )
            val outboxDao = InMemoryOutboxDao()
            val api = FakeReaderApi(validToken = "valid_token")
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )

            // 1. Offline saveExternalUrlToLater on FEED and ARCHIVE articles -> enqueues MOVE_TO_LATER
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://example.com/feed-doc"))
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://example.com/arch-doc"))
            assertEquals(DocumentLocations.LATER, docDao.getById("feed_doc")!!.location)
            assertEquals(DocumentLocations.LATER, docDao.getById("arch_doc")!!.location)

            // 2. Offline archiveArticle supersedes MOVE_TO_LATER with ARCHIVE_ARTICLE
            now += 1_000L
            harness.syncCoordinator.archiveArticle("feed_doc")
            harness.syncCoordinator.archiveArticle("arch_doc")
            val pending = outboxDao.getAllOrdered()
            assertTrue("MOVE_TO_LATER must be superseded by ARCHIVE_ARTICLE", pending.none { it.mutationType == MutationTypes.MOVE_TO_LATER })
            assertTrue("SAVE_URL_TO_LATER must not exist", pending.none { it.mutationType == MutationTypes.SAVE_URL_TO_LATER })
            assertEquals(
                listOf(MutationTypes.MARK_SEEN, MutationTypes.ARCHIVE_ARTICLE),
                pending.filter { it.docId == "feed_doc" }.map { it.mutationType },
            )
            assertEquals(
                listOf(MutationTypes.ARCHIVE_ARTICLE),
                pending.filter { it.docId == "arch_doc" }.map { it.mutationType },
            )

            // 3. Reconnect with transient 503 on updateDocument, then recover and flush
            network.setState(isConnected = true, isUnmeteredWifi = true)
            api.failUpdateException = ReadwiseApiException(503, "Transient update error")
            assertFalse(harness.syncCoordinator.flushOutbox())
            assertEquals(
                listOf("feed_doc", "arch_doc"),
                outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.ARCHIVE_ARTICLE }.map { it.docId },
            )
            assertTrue(outboxDao.getAllOrdered().all { it.mutationType == MutationTypes.ARCHIVE_ARTICLE && it.attemptCount == 1 })

            api.failUpdateException = null
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertTrue(api.savedUrls.isEmpty())
            assertTrue(
                "Must never send location='later' after archiveArticle superseded MOVE_TO_LATER",
                api.updates.none { it.third == DocumentLocations.LATER },
            )
            assertEquals(DocumentLocations.ARCHIVE, api.updatedLocations["feed_doc"])
            assertEquals(DocumentLocations.ARCHIVE, api.updatedLocations["arch_doc"])
            assertEquals(DocumentLocations.ARCHIVE, docDao.getById("feed_doc")!!.location)
            assertEquals(DocumentLocations.ARCHIVE, docDao.getById("arch_doc")!!.location)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun saveExternalUrlToLater_pendingMoveToLaterSurvivesTransientPreSyncFailureWithoutPruningLocalHtml() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("save_url_sync_survive_test").toFile()
        try {
            val now = 1_760_400_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(now - 60_000L),
                lastFullSyncEpochMs = now - 60_000L,
                hasCompletedFeedBackfill = true,
                hasCompletedTagsBackfill = true,
            )
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val api = FakeReaderApi(
                validToken = "valid_token",
                archiveDocs = listOf(
                    ReaderApiDocument(
                        id = "arch_keep",
                        title = "Archived Keep",
                        sourceUrl = "https://arch.example.com/keep",
                        category = "article",
                        location = "archive",
                        savedAt = "2025-01-01T00:00:00Z",
                        updatedAt = "2025-01-02T00:00:00Z",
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
                nowMs = { now },
            )
            val cachedHtmlFile = harness.downloadManager.articleHtmlFile("arch_keep").apply {
                parentFile?.mkdirs()
                writeText("<p>Preserved offline HTML</p>")
            }
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "arch_keep",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Archived Keep",
                    sourceUrl = "https://arch.example.com/keep",
                    isDownloaded = true,
                    localContentPath = cachedHtmlFile.absolutePath,
                    addedAtMs = 1_000L,
                    sortTimestampMs = 1_000L,
                ),
            )

            // Fail updateDocument transiently so MOVE_TO_LATER stays pending across syncAll()
            api.failUpdateException = ReadwiseApiException(503, "Service Unavailable")
            assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://arch.example.com/keep"))
            assertEquals(
                listOf(MutationTypes.MOVE_TO_LATER),
                outboxDao.getAllOrdered().map { it.mutationType },
            )

            // syncAll() pre-sync flush fails with 503 and reconciler sees remote location="archive",
            // but pending MOVE_TO_LATER under "arch_keep" keeps location=LATER and preserves local HTML
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))
            val afterSync = docDao.getById("arch_keep")!!
            assertEquals(DocumentLocations.LATER, afterSync.location)
            assertTrue("Local HTML download flag must remain true", afterSync.isDownloaded)
            assertEquals(cachedHtmlFile.absolutePath, afterSync.localContentPath)
            assertTrue("Local HTML file must not be pruned", cachedHtmlFile.exists())
            assertEquals(
                listOf(MutationTypes.MOVE_TO_LATER),
                outboxDao.getAllOrdered().map { it.mutationType },
            )

            // Once server recovers, flushOutbox sends location="later" and clears outbox
            api.failUpdateException = null
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertEquals(DocumentLocations.LATER, api.updatedLocations["arch_keep"])
            assertTrue(api.savedUrls.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun reconcileNewlySavedLaterDocument_abortsSafelyWithoutMutatingDbOrFilesWhenSignOutInvalidatesEpochMidFlight() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("save_url_midflight_signout_test").toFile()
        try {
            val now = 1_760_500_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val backingDocDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val api = FakeReaderApi(validToken = "valid_token")
            val fetchEntered = CompletableDeferred<Unit>()
            val allowFetchReturn = CompletableDeferred<Unit>()

            api.saveDocumentUrlHandler = { _, _ ->
                ReaderSaveUrlResponse(id = "doc_signout", url = "https://read.readwise.io/read/doc_signout")
            }
            api.docById["doc_signout"] = ReaderApiDocument(
                id = "doc_signout",
                title = "Midflight Signout",
                sourceUrl = "https://new.example.com/signout",
                category = "article",
                location = "later",
                htmlContent = "<p>Should not be saved after sign-out</p>",
            )
            api.onFetchDocumentHook = { docId ->
                if (docId == "doc_signout") {
                    fetchEntered.complete(Unit)
                    allowFetchReturn.await()
                }
            }

            var trackUpserts = false
            val persistedIds = LinkedHashSet<String>()
            val upsertsAfterSignOut = ArrayList<String>()
            val spyDocDao = object : ReaderDocumentDao by backingDocDao {
                override suspend fun upsert(entity: ReaderDocumentEntity) {
                    persistedIds.add(entity.id)
                    if (trackUpserts) upsertsAfterSignOut.add(entity.id)
                    backingDocDao.upsert(entity)
                }

                override suspend fun upsertAll(entities: List<ReaderDocumentEntity>) {
                    entities.forEach { persistedIds.add(it.id) }
                    if (trackUpserts) upsertsAfterSignOut.addAll(entities.map { it.id })
                    backingDocDao.upsertAll(entities)
                }

                override suspend fun clearAll() {
                    persistedIds.clear()
                    backingDocDao.clearAll()
                }
            }

            var docPresentDuringSignOutCallback = false
            var htmlExistsDuringSignOutCallback = false
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = backingDocDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )
            val coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = api,
                booksMcpApi = harness.mcpApi,
                documentDao = spyDocDao,
                outboxDao = outboxDao,
                downloadManager = harness.downloadManager,
                artworkRepository = harness.artworkRepository,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = harness.sessionTracker,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                onSignOutCallback = {
                    docPresentDuringSignOutCallback = "doc_signout" in persistedIds
                    htmlExistsDuringSignOutCallback = harness.downloadManager.articleHtmlFile("doc_signout").exists()
                },
            )

            val saveJob = launch {
                assertTrue(coordinator.saveExternalUrlToLater("https://new.example.com/signout"))
            }
            fetchEntered.await()

            // Trigger signOutAndClearLocalData() while fetchDocumentById is suspended mid-flight
            trackUpserts = true
            val signOutJob = launch {
                coordinator.signOutAndClearLocalData()
            }
            runCurrent()

            allowFetchReturn.complete(Unit)
            saveJob.join()
            signOutJob.join()

            assertTrue(
                "reconcileNewlySavedLaterDocument must not upsert after sign-out invalidated epoch: $upsertsAfterSignOut",
                upsertsAfterSignOut.isEmpty(),
            )
            assertFalse(docPresentDuringSignOutCallback)
            assertFalse(htmlExistsDuringSignOutCallback)
            assertTrue(backingDocDao.getAll().isEmpty())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertFalse(harness.downloadManager.articleHtmlFile("doc_signout").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun flushOutbox_dropsMalformedSaveUrlToLaterPayloadPermanentlyOnFirstAttempt() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("save_url_malformed_outbox_test").toFile()
        try {
            val now = 1_760_600_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val outboxDao = InMemoryOutboxDao()
            val api = FakeReaderApi(validToken = "valid_token")
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                outboxDao = outboxDao,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )

            outboxDao.insert(
                OutboxMutationEntity(
                    docId = "save_url:malformed",
                    mutationType = MutationTypes.SAVE_URL_TO_LATER,
                    payloadJson = """{"url":"https://example.com:99999/bad"}""",
                    createdAtMs = now,
                ),
            )

            assertFalse(harness.syncCoordinator.flushOutbox())
            assertTrue(
                "Malformed SAVE_URL_TO_LATER payload must be dropped permanently on first flush",
                outboxDao.getAllOrdered().isEmpty(),
            )
            assertTrue(api.savedUrls.isEmpty())
            assertTrue(harness.syncCoordinator.lastSyncErrorFlow.value.orEmpty().contains("Invalid"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
