package com.epod.reader.data

import androidx.room.Room
import com.epod.eink.testsqlite.JdbcSupportSQLiteOpenHelperFactory
import com.epod.eink.testsqlite.JdbcTestContext
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.xray.XRayBookIndexStatus
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.db.BookSeriesMetadataUpdate
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.InlineHtmlUpdate
import com.epod.reader.data.db.LocalCoverUpdate
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDatabase
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.ReadingSessionHistoryEntity
import com.epod.reader.data.db.TabAccountPair
import com.epod.reader.data.db.XRayAliasMergeRow
import com.epod.reader.data.db.XRayBlockEntity
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.db.XRayEntityAliasRow
import com.epod.reader.data.db.XRayEntityDeltaRow
import com.epod.reader.data.db.XRayEntityRow

class ReaderDatabaseSqliteTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = tempFolder.newFolder("reader_sqlite_test")
    }

    @After
    fun tearDown() {
        // Cleaned up by TemporaryFolder rule
    }

    private fun openReaderDatabase(dbFile: File): Pair<ReaderDatabase, java.util.concurrent.ExecutorService> {
        val executor = Executors.newSingleThreadExecutor()
        val db = Room.databaseBuilder(
            JdbcTestContext("com.epod.reader.test"),
            ReaderDatabase::class.java,
            dbFile.absolutePath,
        )
            .openHelperFactory(JdbcSupportSQLiteOpenHelperFactory(dbFile))
            .setQueryExecutor(executor)
            .setTransactionExecutor(executor)
            .allowMainThreadQueries()
            .addMigrations(
                ReaderDatabase.MIGRATION_1_2,
                ReaderDatabase.MIGRATION_2_3,
                ReaderDatabase.MIGRATION_3_4,
                ReaderDatabase.MIGRATION_4_5,
                ReaderDatabase.MIGRATION_5_6,
                ReaderDatabase.MIGRATION_6_7,
                ReaderDatabase.MIGRATION_7_8,
                ReaderDatabase.MIGRATION_8_9,
                ReaderDatabase.MIGRATION_9_10,
                ReaderDatabase.MIGRATION_10_11,
                ReaderDatabase.MIGRATION_11_12,
                ReaderDatabase.MIGRATION_12_13,
                ReaderDatabase.MIGRATION_13_14,
            )
            .build()
        return db to executor
    }

    @Test
    fun migrations_v1ThroughV8_preserveExistingDocumentsAndOutboxRows() = runBlocking {
        val dbFile = File(tempDir, "migrate_v1_v6.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_documents (
                        id TEXT NOT NULL PRIMARY KEY,
                        kind TEXT NOT NULL,
                        location TEXT NOT NULL,
                        readwiseBookId TEXT,
                        shelf TEXT,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        sourceName TEXT NOT NULL,
                        wordCount INTEGER NOT NULL,
                        readingMinutes INTEGER NOT NULL,
                        pageCount INTEGER NOT NULL,
                        coverUrl TEXT,
                        localCoverPath TEXT,
                        localContentPath TEXT,
                        isDownloaded INTEGER NOT NULL,
                        readingProgress REAL NOT NULL,
                        lastReadAtMs INTEGER NOT NULL,
                        remoteUpdatedAtMs INTEGER NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        sortTimestampMs INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS index_reader_documents_kind_location_sortTimestampMs ON reader_documents(kind, location, sortTimestampMs)")
                st.execute("CREATE INDEX IF NOT EXISTS index_reader_documents_readwiseBookId ON reader_documents(readwiseBookId)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        docId TEXT NOT NULL,
                        mutationType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS index_sync_outbox_docId ON sync_outbox(docId)")
                st.execute("CREATE INDEX IF NOT EXISTS index_sync_outbox_createdAtMs ON sync_outbox(createdAtMs)")
                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, kind, location, readwiseBookId, shelf, title, author, sourceName,
                        wordCount, readingMinutes, pageCount, coverUrl, localCoverPath, localContentPath,
                        isDownloaded, readingProgress, lastReadAtMs, remoteUpdatedAtMs, addedAtMs, sortTimestampMs
                    ) VALUES (
                        'doc_v1', 'BOOK', 'later', '42', 'currently_reading', 'V1 Book', 'Author', 'EPUB',
                        1200, 6, 40, NULL, '/covers/v1.png', '/epubs/v1.epub',
                        1, 0.35, 1000, 2000, 500, 1000
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO sync_outbox (docId, mutationType, payloadJson, createdAtMs, attemptCount)
                    VALUES ('doc_v1', 'UPDATE_PROGRESS', '{"readingProgress":0.35}', 1000, 1)
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 1")
            }
        }

        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val migrated = db.documentDao().getById("doc_v1")!!
            assertEquals("V1 Book", migrated.title)
            assertEquals("/covers/v1.png", migrated.localCoverPath)
            assertEquals(0, migrated.charCount)
            assertEquals("", migrated.summary)
            assertFalse(migrated.isSeen)
            assertEquals(0L, migrated.feedPublishedAtMs)
            assertNull(migrated.sourceUrl)
            assertFalse(migrated.isFavorite)
            assertEquals("[]", migrated.tagsJson)
            assertEquals("", migrated.seriesName)
            assertNull(migrated.seriesIndex)
            assertFalse(migrated.seriesMetadataScanned)
            assertEquals("BOOKS", migrated.tabSlot)
            assertEquals("readwise", migrated.providerId)
            assertEquals("readwise_legacy", migrated.accountId)
            assertEquals("doc_v1", migrated.remoteId)
            assertTrue(migrated.isFullTextFetched)

            val outbox = db.outboxDao().getAllOrdered()
            assertEquals(1, outbox.size)
            assertEquals("doc_v1", outbox[0].docId)
            assertEquals("BOOKS", outbox[0].tabSlot)
            assertEquals("readwise_legacy", outbox[0].accountId)
            assertEquals(1, outbox[0].attemptCount)
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun migration7To8_backfillsTabSlotsRemoteIdsAndOrphanedOutboxMutationTypes() = runBlocking {
        val dbFile = File(tempDir, "migrate_v7_v8.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_documents (
                        id TEXT NOT NULL PRIMARY KEY,
                        kind TEXT NOT NULL,
                        location TEXT NOT NULL,
                        readwiseBookId TEXT,
                        shelf TEXT,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        sourceName TEXT NOT NULL,
                        summary TEXT NOT NULL,
                        wordCount INTEGER NOT NULL,
                        readingMinutes INTEGER NOT NULL,
                        pageCount INTEGER NOT NULL,
                        charCount INTEGER NOT NULL,
                        coverUrl TEXT,
                        localCoverPath TEXT,
                        localContentPath TEXT,
                        isDownloaded INTEGER NOT NULL,
                        isSeen INTEGER NOT NULL,
                        readingProgress REAL NOT NULL,
                        lastReadAtMs INTEGER NOT NULL,
                        remoteUpdatedAtMs INTEGER NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        feedPublishedAtMs INTEGER NOT NULL,
                        sortTimestampMs INTEGER NOT NULL,
                        sourceUrl TEXT,
                        isFavorite INTEGER NOT NULL,
                        tagsJson TEXT NOT NULL,
                        seriesName TEXT NOT NULL,
                        seriesIndex REAL,
                        seriesMetadataScanned INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS index_reader_documents_kind_location_sortTimestampMs ON reader_documents(kind, location, sortTimestampMs)")
                st.execute("CREATE INDEX IF NOT EXISTS index_reader_documents_kind_location_feedPublishedAtMs_id ON reader_documents(kind, location, feedPublishedAtMs, id)")
                st.execute("CREATE INDEX IF NOT EXISTS index_reader_documents_readwiseBookId ON reader_documents(readwiseBookId)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        docId TEXT NOT NULL,
                        mutationType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS index_sync_outbox_docId ON sync_outbox(docId)")
                st.execute("CREATE INDEX IF NOT EXISTS index_sync_outbox_createdAtMs ON sync_outbox(createdAtMs)")

                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, kind, location, readwiseBookId, shelf, title, author, sourceName, summary,
                        wordCount, readingMinutes, pageCount, charCount, coverUrl, localCoverPath, localContentPath,
                        isDownloaded, isSeen, readingProgress, lastReadAtMs, remoteUpdatedAtMs, addedAtMs,
                        feedPublishedAtMs, sortTimestampMs, sourceUrl, isFavorite, tagsJson,
                        seriesName, seriesIndex, seriesMetadataScanned
                    ) VALUES
                        ('art_feed', 'ARTICLE', 'feed', NULL, NULL, 'Feed Story', 'A', 'RSS', '', 100, 1, 0, 500, NULL, NULL, NULL, 0, 0, 0.0, 0, 1000, 1000, 1000, 1000, 'https://ex.com/f', 0, '[]', '', NULL, 0),
                        ('art_later', 'ARTICLE', 'later', NULL, NULL, 'Later Story', 'B', 'Web', '', 200, 1, 0, 800, NULL, NULL, '/a/l.html', 1, 1, 0.2, 2000, 2000, 2000, 0, 2000, 'https://ex.com/l', 1, '["favorite"]', '', NULL, 0),
                        ('art_arch', 'ARTICLE', 'archive', NULL, NULL, 'Arch Story', 'C', 'Web', '', 300, 2, 0, 900, NULL, NULL, NULL, 0, 1, 1.0, 3000, 3000, 3000, 0, 3000, 'https://ex.com/a', 0, '[]', '', NULL, 0),
                        ('book_v7', 'BOOK', 'later', 'rw_42', 'currently_reading', 'V7 Book', 'D', 'EPUB', '', 5000, 25, 120, 20000, NULL, NULL, '/b/v7.epub', 1, 1, 0.4, 4000, 4000, 4000, 0, 4000, NULL, 0, '[]', 'Series', 1.0, 1)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO sync_outbox (docId, mutationType, payloadJson, createdAtMs, attemptCount) VALUES
                        ('art_feed', 'UPDATE_PROGRESS', '{"readingProgress":0.1}', 100, 0),
                        ('orphan_feed_seen', 'MARK_SEEN', '{}', 101, 0),
                        ('orphan_feed_unseen', 'MARK_UNSEEN', '{}', 102, 0),
                        ('orphan_book_fin', 'FINISH_BOOK', '{"readwiseBookId":"rw_9"}', 103, 0),
                        ('orphan_book_res', 'RESTART_BOOK', '{}', 104, 0),
                        ('orphan_book_stat', 'SET_BOOK_STATUS', '{"status":"READING"}', 105, 0),
                        ('orphan_book_sess', 'CREATE_BOOK_SESSION', '{}', 106, 0),
                        ('orphan_later_move', 'MOVE_TO_LATER', '{}', 107, 0),
                        ('orphan_later_arch', 'ARCHIVE_ARTICLE', '{}', 108, 0),
                        ('orphan_later_save', 'SAVE_URL_TO_LATER', '{"url":"https://ex.com"}', 109, 0),
                        ('orphan_other', 'SET_FAVORITE', '{"isFavorite":true}', 110, 0)
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 7")
            }
        }

        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            val outboxDao = db.outboxDao()

            val feed = docDao.getById("art_feed")!!
            val later = docDao.getById("art_later")!!
            val arch = docDao.getById("art_arch")!!
            val book = docDao.getById("book_v7")!!

            assertEquals("FEED", feed.tabSlot)
            assertEquals("LATER", later.tabSlot)
            assertEquals("LATER", arch.tabSlot)
            assertEquals("BOOKS", book.tabSlot)
            assertEquals("rw_42", book.remoteBookId)
            listOf(feed, later, arch, book).forEach { doc ->
                assertEquals("readwise", doc.providerId)
                assertEquals("readwise_legacy", doc.accountId)
                assertEquals(doc.id, doc.remoteId)
                assertTrue(doc.isFullTextFetched)
            }

            val outboxByDoc = outboxDao.getAllOrdered().associateBy { it.docId }
            assertEquals("FEED", outboxByDoc["art_feed"]?.tabSlot)
            assertEquals("FEED", outboxByDoc["orphan_feed_seen"]?.tabSlot)
            assertEquals("FEED", outboxByDoc["orphan_feed_unseen"]?.tabSlot)
            assertEquals("BOOKS", outboxByDoc["orphan_book_fin"]?.tabSlot)
            assertEquals("BOOKS", outboxByDoc["orphan_book_res"]?.tabSlot)
            assertEquals("BOOKS", outboxByDoc["orphan_book_stat"]?.tabSlot)
            assertEquals("BOOKS", outboxByDoc["orphan_book_sess"]?.tabSlot)
            assertEquals("LATER", outboxByDoc["orphan_later_move"]?.tabSlot)
            assertEquals("LATER", outboxByDoc["orphan_later_arch"]?.tabSlot)
            assertEquals("LATER", outboxByDoc["orphan_later_save"]?.tabSlot)
            assertEquals("LATER", outboxByDoc["orphan_other"]?.tabSlot)
            assertTrue(outboxByDoc.values.all { it.accountId == "readwise_legacy" })

            // New v8 DAO helpers
            val counts = outboxDao.countByTab().first().associate { it.tabSlot to it.count }
            assertEquals(3, counts["FEED"])
            assertEquals(4, counts["BOOKS"])
            assertEquals(4, counts["LATER"])

            assertEquals(1, docDao.getByTabAndAccount("FEED", "readwise_legacy").size)
            assertEquals(0, docDao.getByTabAndAccount("FEED", "other_account").size)
            assertEquals(
                setOf("orphan_feed_seen", "orphan_book_fin"),
                outboxDao.getByDocIds(listOf("orphan_feed_seen", "orphan_book_fin")).map { it.docId }.toSet(),
            )

            docDao.deleteOrphanedAccountRows(setOf("non_existent_account"))
            assertFalse(docDao.hasAnyDocuments())
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun documentDaoAndOutboxDao_queriesMutationsAndChunkingWorkAgainstSqlite() = runBlocking {
        val dbFile = File(tempDir, "reader_dao.db")
        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            val outboxDao = db.outboxDao()

            val activeLaterBook = ReaderDocumentEntity(
                id = "b_active_1",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "Active Book",
                localCoverPath = "/covers/active.png",
                addedAtMs = 5_000L,
                sortTimestampMs = 5_000L,
            )
            val finishedBook = ReaderDocumentEntity(
                id = "b_finished",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "finished",
                title = "Finished Book",
                sortTimestampMs = 9_000L,
            )
            val archivedBook = ReaderDocumentEntity(
                id = "b_archived",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                shelf = "currently_reading",
                title = "Archived Book",
                sortTimestampMs = 9_500L,
            )
            docDao.upsertAll(listOf(activeLaterBook, finishedBook, archivedBook))

            val books = docDao.observeBooks().first()
            assertEquals(listOf("b_archived", "b_finished", "b_active_1"), books.map { it.id })
            assertEquals(setOf("b_active_1", "b_finished", "b_archived"), docDao.getAllBookIds().toSet())
            assertEquals(listOf("b_archived", "b_finished"), docDao.getTopBookIds(2))

            // getPendingAutoDownloadCandidates includes finished books missing covers when coverUrl is non-empty,
            // and excludes finished books that already have localCoverPath or lack coverUrl.
            docDao.upsertAll(
                listOf(
                    ReaderDocumentEntity(
                        id = "b_fin_uncached_cover",
                        tabSlot = TabSlot.BOOKS.name,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.ARCHIVE,
                        shelf = "finished",
                        title = "Finished Missing Cover",
                        coverUrl = "https://covers.example.com/fin.jpg",
                        localCoverPath = null,
                        isDownloaded = false,
                    ),
                    ReaderDocumentEntity(
                        id = "b_fin_cached_cover",
                        tabSlot = TabSlot.BOOKS.name,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.ARCHIVE,
                        shelf = "finished",
                        title = "Finished Cached Cover",
                        coverUrl = "https://covers.example.com/fin2.jpg",
                        localCoverPath = "/covers/fin2.png",
                        isDownloaded = false,
                    ),
                    ReaderDocumentEntity(
                        id = "b_fin_no_cover",
                        tabSlot = TabSlot.BOOKS.name,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "finished",
                        title = "Finished No Cover",
                        coverUrl = null,
                        localCoverPath = null,
                        isDownloaded = false,
                    ),
                    ReaderDocumentEntity(
                        id = "b_fin_empty_cover",
                        tabSlot = TabSlot.BOOKS.name,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "finished",
                        title = "Finished Empty Cover",
                        coverUrl = "",
                        localCoverPath = null,
                        isDownloaded = false,
                    ),
                ),
            )
            val candidateIds = docDao.getPendingAutoDownloadCandidatesForTab(TabSlot.BOOKS.name).map { it.id }.toSet()
            assertTrue("b_fin_uncached_cover" in candidateIds)
            assertFalse("b_fin_cached_cover" in candidateIds)
            assertFalse("b_fin_no_cover" in candidateIds)
            assertFalse("b_fin_empty_cover" in candidateIds)

            // updateDownloadState: clearCover = false preserves existing localCoverPath when null is passed
            docDao.updateDownloadState(
                id = "b_active_1",
                isDownloaded = true,
                localContentPath = "/books/active.epub",
                localCoverPath = null,
                clearCover = false,
                charCount = 42_000,
            )
            val afterDl = docDao.getById("b_active_1")!!
            assertTrue(afterDl.isDownloaded)
            assertEquals("/covers/active.png", afterDl.localCoverPath)
            assertEquals(42_000, afterDl.charCount)

            // clearCover = true wipes localCoverPath
            docDao.updateDownloadState(
                id = "b_active_1",
                isDownloaded = true,
                localContentPath = "/books/active.epub",
                localCoverPath = null,
                clearCover = true,
                charCount = 0,
            )
            val afterClear = docDao.getById("b_active_1")!!
            assertNull(afterClear.localCoverPath)
            assertEquals(42_000, afterClear.charCount)

            // updateLocalProgress computes MAX(lastReadAtMs, addedAtMs)
            docDao.updateLocalProgress("b_active_1", readingProgress = 0.5f, lastReadAtMs = 2_000L)
            assertEquals(5_000L, docDao.getById("b_active_1")!!.sortTimestampMs)
            docDao.updateLocalProgress("b_active_1", readingProgress = 0.75f, lastReadAtMs = 12_000L)
            assertEquals(12_000L, docDao.getById("b_active_1")!!.sortTimestampMs)

            // Chunked getByIds (> 500 bind params) and OutboxDao insertAll + deleteByDocsAndTypes (> 500 docs)
            val bulkDocs = (1..620).map { i ->
                ReaderDocumentEntity(
                    id = "bulk_$i",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Article $i",
                )
            }
            docDao.upsertAll(bulkDocs)
            val fetchedBulk = docDao.getByIds(bulkDocs.map { it.id })
            assertEquals(620, fetchedBulk.size)

            val mutations = bulkDocs.mapIndexed { idx, d ->
                OutboxMutationEntity(
                    docId = d.id,
                    mutationType = if (idx % 2 == 0) MutationTypes.MARK_SEEN else MutationTypes.UPDATE_PROGRESS,
                    payloadJson = "{}",
                    createdAtMs = 1_000L + idx,
                )
            }
            outboxDao.insertAll(mutations)
            assertEquals(620, outboxDao.getAllOrdered().size)

            outboxDao.deleteByDocsAndTypes(
                docIds = bulkDocs.map { it.id },
                types = listOf(MutationTypes.MARK_SEEN),
            )
            val remaining = outboxDao.getAllOrdered()
            assertEquals(310, remaining.size)
            assertTrue(remaining.all { it.mutationType == MutationTypes.UPDATE_PROGRESS })

            // deleteByDocId removes all mutation types for target docId without affecting other docs
            outboxDao.insertAll(
                listOf(
                    OutboxMutationEntity(
                        docId = "doc_del",
                        mutationType = MutationTypes.UPDATE_PROGRESS,
                        payloadJson = """{"readingProgress":0.2}""",
                        createdAtMs = 5_000L,
                    ),
                    OutboxMutationEntity(
                        docId = "doc_del",
                        mutationType = MutationTypes.SET_BOOK_STATUS,
                        payloadJson = """{"status":"READING"}""",
                        createdAtMs = 5_100L,
                    ),
                    OutboxMutationEntity(
                        docId = "doc_keep",
                        mutationType = MutationTypes.SET_FAVORITE,
                        payloadJson = """{"isFavorite":true}""",
                        createdAtMs = 5_200L,
                    ),
                ),
            )
            outboxDao.deleteByDocId("doc_del")
            val afterDeleteByDoc = outboxDao.getAllOrdered()
            assertTrue(afterDeleteByDoc.none { it.docId == "doc_del" })
            assertEquals(1, afterDeleteByDoc.count { it.docId == "doc_keep" })

            outboxDao.rebindDocTabAndAccount("doc_keep", TabSlot.LATER.name, "readwise_later_2")
            val reboundRow = outboxDao.getOrderedForTab(TabSlot.LATER.name).single { it.docId == "doc_keep" }
            assertEquals("readwise_later_2", reboundRow.accountId)
            assertEquals(MutationTypes.SET_FAVORITE, reboundRow.mutationType)
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun v7SeriesColumnsAndDnfStatus_updateQueriesExcludeDnfFromAutoDownloadAndPreserveDnfProgress() = runBlocking {
        val dbFile = File(tempDir, "reader_v7_series_dnf.db")
        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()

            val wtrBook = ReaderDocumentEntity(
                id = "b_wtr",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "WTR Book",
                readingProgress = 0f,
                seriesMetadataScanned = false,
            )
            val wtrProgressBook = ReaderDocumentEntity(
                id = "b_wtr_progress",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "WTR With Progress",
                readingProgress = 0.42f,
                localCoverPath = "/covers/wtr_prog.png",
                seriesMetadataScanned = true,
            )
            val wtrMissingCoverBook = ReaderDocumentEntity(
                id = "b_wtr_cover",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "WTR Missing Cover",
                coverUrl = "https://covers.example.com/wtr.jpg",
                localCoverPath = null,
                readingProgress = 0f,
                seriesMetadataScanned = true,
            )
            val startedNullShelfBook = ReaderDocumentEntity(
                id = "b_started_null",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = null,
                title = "Started Null Shelf",
                readingProgress = 0.1f,
                seriesMetadataScanned = true,
            )
            val readingBook = ReaderDocumentEntity(
                id = "b_reading",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "Reading Book",
                readingProgress = 0.2f,
                seriesMetadataScanned = true,
            )
            val dnfBook = ReaderDocumentEntity(
                id = "b_dnf",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "did_not_finish",
                title = "DNF Book",
                readingProgress = 0.34f,
                localCoverPath = "/covers/dnf.png",
                isDownloaded = false,
                seriesMetadataScanned = false,
            )
            val archivedDnfBook = ReaderDocumentEntity(
                id = "b_dnf_arch",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                shelf = "did_not_finish",
                title = "Archived DNF Book",
                readingProgress = 0.42f,
                seriesMetadataScanned = true,
            )
            val finishedBook = ReaderDocumentEntity(
                id = "b_fin",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                shelf = "finished",
                title = "Finished Book",
                readingProgress = 0.75f,
                seriesMetadataScanned = true,
            )

            docDao.upsertAll(
                listOf(
                    wtrBook,
                    wtrProgressBook,
                    wtrMissingCoverBook,
                    startedNullShelfBook,
                    readingBook,
                    dnfBook,
                    archivedDnfBook,
                    finishedBook,
                ),
            )

            // Entity status & DNF progress invariants
            assertEquals(BookStatus.WANT_TO_READ, wtrBook.resolvedBookStatus)
            assertEquals(BookStatus.WANT_TO_READ, wtrProgressBook.resolvedBookStatus)
            assertEquals(BookStatus.READING, startedNullShelfBook.resolvedBookStatus)
            assertEquals(BookStatus.READING, readingBook.resolvedBookStatus)
            assertEquals(BookStatus.DID_NOT_FINISH, dnfBook.resolvedBookStatus)
            assertEquals(BookStatus.DID_NOT_FINISH, archivedDnfBook.resolvedBookStatus)
            assertTrue(archivedDnfBook.isDnfBook)
            assertFalse(archivedDnfBook.isFinishedBook)
            assertTrue(archivedDnfBook.isDoneBook)
            assertEquals(0.42f, archivedDnfBook.bookListProgress, 0.0001f)
            assertTrue(finishedBook.isFinishedBook)
            assertTrue(finishedBook.isDoneBook)
            assertEquals(1f, finishedBook.bookListProgress, 0.0001f)

            // Auto-download candidates match READING books (+ books missing covers) and exclude WTR (even with >0% progress) and DNF/Finished
            val candidateIds = docDao.getPendingAutoDownloadCandidatesForTab(TabSlot.BOOKS.name).map { it.id }.toSet()
            assertFalse("b_wtr" in candidateIds)
            assertFalse("b_wtr_progress" in candidateIds)
            assertTrue("b_wtr_cover" in candidateIds)
            assertTrue("b_started_null" in candidateIds)
            assertTrue("b_reading" in candidateIds)
            assertFalse("b_dnf" in candidateIds)
            assertFalse("b_dnf_arch" in candidateIds)
            assertFalse("b_fin" in candidateIds)

            // Unscanned book candidates & updateBookSeriesMetadata
            assertEquals(setOf("b_wtr", "b_dnf"), docDao.getUnscannedBookCandidates().map { it.id }.toSet())

            docDao.updateBookSeriesMetadata(
                id = "b_wtr",
                seriesName = "The Expanse",
                seriesIndex = 1.5f,
                seriesMetadataScanned = true,
            )
            val updatedWtr = docDao.getById("b_wtr")!!
            assertEquals("The Expanse", updatedWtr.seriesName)
            assertEquals(1.5f, updatedWtr.seriesIndex!!, 0.0001f)
            assertTrue(updatedWtr.seriesMetadataScanned)
            assertEquals(setOf("b_dnf"), docDao.getUnscannedBookCandidates().map { it.id }.toSet())
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun batchUpdateAndTargetedQueries_workCorrectlyOnRealSqlite() = runBlocking {
        val dbFile = File(tempDir, "reader_batch_queries.db")
        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            val outboxDao = db.outboxDao()

            val downloadedArt = ReaderDocumentEntity(
                id = "acc1:a1",
                tabSlot = TabSlot.FEED.name,
                accountId = "acc1",
                remoteId = "a1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Downloaded Article",
                isDownloaded = true,
                localContentPath = "/files/articles/a1.html",
            )
            val localOnlyPathArt = ReaderDocumentEntity(
                id = "acc1:a2",
                tabSlot = TabSlot.LATER.name,
                accountId = "acc1",
                remoteId = "a2",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Local Path Only",
                isDownloaded = false,
                localContentPath = "/files/articles/a2.html",
            )
            val undownloadedArt = ReaderDocumentEntity(
                id = "acc2:a3",
                tabSlot = TabSlot.LATER.name,
                accountId = "acc2",
                remoteId = "a3",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Pinned Unfetched Later",
                isDownloaded = false,
                localContentPath = null,
            )
            val readingBook = ReaderDocumentEntity(
                id = "acc3:b1",
                tabSlot = TabSlot.BOOKS.name,
                accountId = "acc3",
                remoteId = "b1",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "Reading Book",
                isDownloaded = true,
                localContentPath = "/files/books/b1.epub",
            )

            docDao.upsertAll(listOf(downloadedArt, localOnlyPathArt, undownloadedArt, readingBook))

            assertEquals(
                setOf("acc1:a1", "acc1:a2", "acc3:b1"),
                docDao.getDownloadedOrLocalDocs().map { it.id }.toSet(),
            )
            assertEquals(
                setOf("acc2:a3", "acc3:b1"),
                docDao.getPinnedDocIds().toSet(),
            )
            assertEquals(
                setOf(
                    TabAccountPair(TabSlot.FEED.name, "acc1"),
                    TabAccountPair(TabSlot.LATER.name, "acc1"),
                    TabAccountPair(TabSlot.LATER.name, "acc2"),
                    TabAccountPair(TabSlot.BOOKS.name, "acc3"),
                ),
                docDao.getDistinctTabAccountPairs().toSet(),
            )
            assertEquals(setOf("acc1:a1", "acc1:a2"), docDao.getIdsByAccountId("acc1").toSet())
            assertEquals(
                setOf("acc2:a3"),
                docDao.getIdsForTabNotMatchingAccount(TabSlot.LATER.name, "acc1").toSet(),
            )

            docDao.updateFullTextBatch(
                listOf(
                    InlineHtmlUpdate(
                        id = "acc2:a3",
                        localContentPath = "/files/articles/a3.html",
                        charCount = 1234,
                        isFullText = true,
                    ),
                ),
            )
            val updatedArt3 = docDao.getById("acc2:a3")!!
            assertTrue(updatedArt3.isDownloaded)
            assertTrue(updatedArt3.isFullTextFetched)
            assertEquals("/files/articles/a3.html", updatedArt3.localContentPath)
            assertEquals(1234, updatedArt3.charCount)

            docDao.updateLocalCoverPathsBatch(listOf(LocalCoverUpdate(id = "acc3:b1", localCoverPath = "/covers/b1.png")))
            docDao.updateBookSeriesMetadataBatch(
                listOf(
                    BookSeriesMetadataUpdate(
                        id = "acc3:b1",
                        seriesName = "Foundation",
                        seriesIndex = 1f,
                        seriesMetadataScanned = true,
                    ),
                ),
            )
            val updatedBook = docDao.getById("acc3:b1")!!
            assertEquals("/covers/b1.png", updatedBook.localCoverPath)
            assertEquals("Foundation", updatedBook.seriesName)
            assertEquals(1f, updatedBook.seriesIndex!!, 0.0001f)
            assertTrue(updatedBook.seriesMetadataScanned)

            val m1Id = outboxDao.insert(
                OutboxMutationEntity(
                    tabSlot = TabSlot.LATER.name,
                    accountId = "acc2",
                    docId = "acc2:a3",
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = "{}",
                    createdAtMs = 1000L,
                ),
            )
            val m2Id = outboxDao.insert(
                OutboxMutationEntity(
                    tabSlot = TabSlot.LATER.name,
                    accountId = "acc2",
                    docId = "acc2:a3",
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = "{}",
                    createdAtMs = 2000L,
                ),
            )
            assertEquals(m1Id, outboxDao.getById(m1Id)!!.id)
            assertTrue(outboxDao.hasNewerMutation(TabSlot.LATER.name, "acc2:a3", MutationTypes.SET_FAVORITE, m1Id))
            assertFalse(outboxDao.hasNewerMutation(TabSlot.LATER.name, "acc2:a3", MutationTypes.SET_FAVORITE, m2Id))
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun observeArticles_laterSortsByAddedAtDescRegardlessOfProgressWhileArchiveSortsBySortTimestampDesc() = runBlocking {
        val dbFile = File(tempDir, "reader_later_sort.db")
        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            docDao.upsertAll(
                listOf(
                    ReaderDocumentEntity(
                        id = "later_older_saved",
                        tabSlot = TabSlot.LATER.name,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Older Saved",
                        addedAtMs = 1_000L,
                        lastReadAtMs = 0L,
                        sortTimestampMs = 1_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "later_newer_saved",
                        tabSlot = TabSlot.LATER.name,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Newer Saved",
                        addedAtMs = 5_000L,
                        lastReadAtMs = 0L,
                        sortTimestampMs = 5_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "later_tie_b",
                        tabSlot = TabSlot.LATER.name,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Tie B",
                        addedAtMs = 3_000L,
                        sortTimestampMs = 3_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "later_tie_a",
                        tabSlot = TabSlot.LATER.name,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Tie A",
                        addedAtMs = 3_000L,
                        sortTimestampMs = 3_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "arch_older_saved_recent",
                        tabSlot = TabSlot.LATER.name,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.ARCHIVE,
                        title = "Archive Recent Read",
                        addedAtMs = 1_000L,
                        lastReadAtMs = 20_000L,
                        sortTimestampMs = 20_000L,
                    ),
                    ReaderDocumentEntity(
                        id = "arch_newer_saved_older_activity",
                        tabSlot = TabSlot.LATER.name,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.ARCHIVE,
                        title = "Archive Newer Saved",
                        addedAtMs = 8_000L,
                        lastReadAtMs = 8_000L,
                        sortTimestampMs = 8_000L,
                    ),
                ),
            )

            // Updating progress/lastReadAtMs raises sortTimestampMs on older-saved Later article,
            // yet Later must remain sorted strictly by addedAtMs DESC, id ASC.
            docDao.updateLocalProgress(
                id = "later_older_saved",
                readingProgress = 0.65f,
                lastReadAtMs = 50_000L,
            )
            assertEquals(50_000L, docDao.getById("later_older_saved")!!.sortTimestampMs)

            val laterIds = docDao.observeArticles(DocumentLocations.LATER).first().map { it.id }
            assertEquals(
                listOf("later_newer_saved", "later_tie_a", "later_tie_b", "later_older_saved"),
                laterIds,
            )

            // Archive preserves sortTimestampMs DESC, id ASC.
            val archiveIds = docDao.observeArticles(DocumentLocations.ARCHIVE).first().map { it.id }
            assertEquals(
                listOf("arch_older_saved_recent", "arch_newer_saved_older_activity"),
                archiveIds,
            )
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun migration_v8ToV9_backfillsSeenAtMsAndRssFeedUnseenOrderedAndUpdateSeenStateRespectSeenAtMs() = runBlocking {
        val dbFile = File(tempDir, "migrate_v8_v9.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_documents (
                        id TEXT NOT NULL PRIMARY KEY,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        providerId TEXT NOT NULL DEFAULT 'readwise',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        remoteId TEXT NOT NULL DEFAULT '',
                        kind TEXT NOT NULL,
                        location TEXT NOT NULL,
                        readwiseBookId TEXT,
                        shelf TEXT,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        sourceName TEXT NOT NULL,
                        summary TEXT NOT NULL DEFAULT '',
                        wordCount INTEGER NOT NULL,
                        readingMinutes INTEGER NOT NULL,
                        pageCount INTEGER NOT NULL,
                        charCount INTEGER NOT NULL DEFAULT 0,
                        coverUrl TEXT,
                        localCoverPath TEXT,
                        localContentPath TEXT,
                        isDownloaded INTEGER NOT NULL,
                        isSeen INTEGER NOT NULL DEFAULT 0,
                        readingProgress REAL NOT NULL,
                        lastReadAtMs INTEGER NOT NULL,
                        remoteUpdatedAtMs INTEGER NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        feedPublishedAtMs INTEGER NOT NULL DEFAULT 0,
                        sortTimestampMs INTEGER NOT NULL,
                        sourceUrl TEXT,
                        isFavorite INTEGER NOT NULL DEFAULT 0,
                        tagsJson TEXT NOT NULL DEFAULT '[]',
                        seriesName TEXT NOT NULL DEFAULT '',
                        seriesIndex REAL,
                        seriesMetadataScanned INTEGER NOT NULL DEFAULT 0,
                        isFullTextFetched INTEGER NOT NULL DEFAULT 1,
                        extractedContentUrl TEXT,
                        feedId TEXT,
                        feedHomeUrl TEXT,
                        sourceIconUrl TEXT
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        docId TEXT NOT NULL,
                        mutationType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_sortTimestampMs` ON `reader_documents` (`tabSlot`, `kind`, `location`, `sortTimestampMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id` ON `reader_documents` (`tabSlot`, `kind`, `location`, `feedPublishedAtMs`, `id`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_accountId` ON `reader_documents` (`tabSlot`, `accountId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_readwiseBookId` ON `reader_documents` (`readwiseBookId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_accountId_remoteId` ON `reader_documents` (`accountId`, `remoteId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_tabSlot_createdAtMs` ON `sync_outbox` (`tabSlot`, `createdAtMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_docId` ON `sync_outbox` (`docId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAtMs` ON `sync_outbox` (`createdAtMs`)")
                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, tabSlot, providerId, accountId, remoteId, kind, location, title, author, sourceName,
                        wordCount, readingMinutes, pageCount, isDownloaded, isSeen, readingProgress,
                        lastReadAtMs, remoteUpdatedAtMs, addedAtMs, feedPublishedAtMs, sortTimestampMs, isFullTextFetched
                    ) VALUES
                        ('v8_seen_old', 'FEED', 'feedbin', 'fb_1', '1', 'ARTICLE', 'feed', 'Seen Old', '', 'Feed', 100, 1, 0, 0, 1, 0.0, 5000, 3000, 3000, 7000, 5000, 1),
                        ('v8_unseen_new', 'FEED', 'feedbin', 'fb_1', '2', 'ARTICLE', 'feed', 'Unseen New', '', 'Feed', 100, 1, 0, 0, 0, 0.0, 0, 9000, 9000, 8000, 9000, 0),
                        ('v8_unseen_old_ft', 'FEED', 'greader', 'gr_1', '3', 'ARTICLE', 'feed', 'Unseen Old FT', '', 'Feed', 100, 1, 0, 0, 0, 0.0, 0, 2000, 2000, 1000, 2000, 1),
                        ('v8_unseen_rw', 'FEED', 'readwise', 'rw_1', '4', 'ARTICLE', 'feed', 'Readwise Unseen', '', 'RW', 100, 1, 0, 0, 0, 0.0, 0, 1000, 1000, 500, 1000, 1)
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 8")
            }
        }

        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            assertEquals(7_000L, docDao.getById("v8_seen_old")!!.seenAtMs)
            assertEquals(0L, docDao.getById("v8_unseen_new")!!.seenAtMs)

            // getRssFeedUnseenOrdered excludes readwise and orders isFullTextFetched DESC, feedPublishedAtMs ASC, id ASC
            assertEquals(
                listOf("v8_unseen_old_ft", "v8_unseen_new"),
                docDao.getRssFeedUnseenOrdered().map { it.id },
            )
            // Bounded account-scoped RSS backfill queries reuse Index #2, split isFullTextFetched, and filter Stage B downloads
            assertEquals(
                listOf("v8_unseen_new"),
                docDao.getRssFeedUnseenCandidates(TabSlot.FEED.name, "fb_1", limit = 10).map { it.id },
            )
            assertEquals(
                listOf("v8_unseen_old_ft"),
                docDao.getRssFeedUnseenCandidates(TabSlot.FEED.name, "gr_1", limit = 10).map { it.id },
            )
            assertEquals(
                emptyList<String>(),
                docDao.getRssFeedDownloadedUnseenCandidates(TabSlot.FEED.name, "fb_1", limit = 10).map { it.id },
            )
            docDao.updateFullTextState(
                id = "v8_unseen_new",
                isFullTextFetched = false,
                isDownloaded = true,
                localContentPath = "/tmp/v8_unseen_new.html",
                charCount = 120,
                wordCount = 20,
                readingMinutes = 1,
            )
            assertEquals(
                listOf("v8_unseen_new"),
                docDao.getRssFeedDownloadedUnseenCandidates(TabSlot.FEED.name, "fb_1", limit = 10).map { it.id },
            )
            assertEquals(
                listOf("1", "2"),
                docDao.getRemoteIdsForTabAndAccount("FEED", "fb_1").sorted(),
            )

            // updateSeenState preserves existing seenAtMs > 0 when marking seen, and resets to 0 when marking unseen
            docDao.updateSeenState(listOf("v8_seen_old", "v8_unseen_new"), isSeen = true, seenAtMs = 99_000L)
            assertEquals(7_000L, docDao.getById("v8_seen_old")!!.seenAtMs)
            assertEquals(99_000L, docDao.getById("v8_unseen_new")!!.seenAtMs)

            docDao.updateSeenState(listOf("v8_unseen_new"), isSeen = false, seenAtMs = 123L)
            val reverted = docDao.getById("v8_unseen_new")!!
            assertFalse(reverted.isSeen)
            assertEquals(0L, reverted.seenAtMs)
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun migration_v9ToV10_addsIsSavedToLaterDefaultFalseAndUpdateSavedToLaterPersistsTrue() = runBlocking {
        val dbFile = File(tempDir, "migrate_v9_v10.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_documents (
                        id TEXT NOT NULL PRIMARY KEY,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        providerId TEXT NOT NULL DEFAULT 'readwise',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        remoteId TEXT NOT NULL DEFAULT '',
                        kind TEXT NOT NULL,
                        location TEXT NOT NULL,
                        readwiseBookId TEXT,
                        shelf TEXT,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        sourceName TEXT NOT NULL,
                        summary TEXT NOT NULL DEFAULT '',
                        wordCount INTEGER NOT NULL,
                        readingMinutes INTEGER NOT NULL,
                        pageCount INTEGER NOT NULL,
                        charCount INTEGER NOT NULL DEFAULT 0,
                        coverUrl TEXT,
                        localCoverPath TEXT,
                        localContentPath TEXT,
                        isDownloaded INTEGER NOT NULL,
                        isSeen INTEGER NOT NULL DEFAULT 0,
                        seenAtMs INTEGER NOT NULL DEFAULT 0,
                        readingProgress REAL NOT NULL,
                        lastReadAtMs INTEGER NOT NULL,
                        remoteUpdatedAtMs INTEGER NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        feedPublishedAtMs INTEGER NOT NULL DEFAULT 0,
                        sortTimestampMs INTEGER NOT NULL,
                        sourceUrl TEXT,
                        isFavorite INTEGER NOT NULL DEFAULT 0,
                        tagsJson TEXT NOT NULL DEFAULT '[]',
                        seriesName TEXT NOT NULL DEFAULT '',
                        seriesIndex REAL,
                        seriesMetadataScanned INTEGER NOT NULL DEFAULT 0,
                        isFullTextFetched INTEGER NOT NULL DEFAULT 1,
                        extractedContentUrl TEXT,
                        feedId TEXT,
                        feedHomeUrl TEXT,
                        sourceIconUrl TEXT
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        docId TEXT NOT NULL,
                        mutationType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_sortTimestampMs` ON `reader_documents` (`tabSlot`, `kind`, `location`, `sortTimestampMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id` ON `reader_documents` (`tabSlot`, `kind`, `location`, `feedPublishedAtMs`, `id`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_accountId` ON `reader_documents` (`tabSlot`, `accountId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_readwiseBookId` ON `reader_documents` (`readwiseBookId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_accountId_remoteId` ON `reader_documents` (`accountId`, `remoteId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_tabSlot_createdAtMs` ON `sync_outbox` (`tabSlot`, `createdAtMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_docId` ON `sync_outbox` (`docId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAtMs` ON `sync_outbox` (`createdAtMs`)")
                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, tabSlot, providerId, accountId, remoteId, kind, location, title, author, sourceName,
                        wordCount, readingMinutes, pageCount, isDownloaded, isSeen, seenAtMs, readingProgress,
                        lastReadAtMs, remoteUpdatedAtMs, addedAtMs, feedPublishedAtMs, sortTimestampMs, sourceUrl, isFullTextFetched
                    ) VALUES
                        ('v9_feed', 'FEED', 'greader', 'gr_1', '1', 'ARTICLE', 'feed', 'Feed V9', 'Auth', 'Feed', 100, 1, 0, 1, 0, 0, 0.0, 0, 3000, 3000, 2000, 3000, 'https://ex.com/1', 1),
                        ('v9_later', 'LATER', 'readwise', 'rw_1', '2', 'ARTICLE', 'later', 'Later V9', 'Auth', 'Web', 200, 1, 0, 1, 1, 4000, 0.5, 4000, 4000, 4000, 0, 4000, 'https://ex.com/2', 1)
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 9")
            }
        }

        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            val migratedFeed = docDao.getById("v9_feed")!!
            val migratedLater = docDao.getById("v9_later")!!
            assertEquals("Feed V9", migratedFeed.title)
            assertFalse(migratedFeed.isSavedToLater)
            assertEquals("Later V9", migratedLater.title)
            assertFalse(migratedLater.isSavedToLater)

            docDao.updateSavedToLater("v9_feed", true)
            assertTrue(docDao.getById("v9_feed")!!.isSavedToLater)
            assertFalse(docDao.getById("v9_later")!!.isSavedToLater)
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun migration_v10ToV11_refreshesReadwiseIsFavoriteFromFavoriteTagRespectingGuards() = runBlocking {
        val dbFile = File(tempDir, "migrate_v10_v11.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_documents (
                        id TEXT NOT NULL PRIMARY KEY,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        providerId TEXT NOT NULL DEFAULT 'readwise',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        remoteId TEXT NOT NULL DEFAULT '',
                        kind TEXT NOT NULL,
                        location TEXT NOT NULL,
                        readwiseBookId TEXT,
                        shelf TEXT,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        sourceName TEXT NOT NULL,
                        summary TEXT NOT NULL DEFAULT '',
                        wordCount INTEGER NOT NULL,
                        readingMinutes INTEGER NOT NULL,
                        pageCount INTEGER NOT NULL,
                        charCount INTEGER NOT NULL DEFAULT 0,
                        coverUrl TEXT,
                        localCoverPath TEXT,
                        localContentPath TEXT,
                        isDownloaded INTEGER NOT NULL,
                        isSeen INTEGER NOT NULL DEFAULT 0,
                        seenAtMs INTEGER NOT NULL DEFAULT 0,
                        readingProgress REAL NOT NULL,
                        lastReadAtMs INTEGER NOT NULL,
                        remoteUpdatedAtMs INTEGER NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        feedPublishedAtMs INTEGER NOT NULL DEFAULT 0,
                        sortTimestampMs INTEGER NOT NULL,
                        sourceUrl TEXT,
                        isFavorite INTEGER NOT NULL DEFAULT 0,
                        tagsJson TEXT NOT NULL DEFAULT '[]',
                        seriesName TEXT NOT NULL DEFAULT '',
                        seriesIndex REAL,
                        seriesMetadataScanned INTEGER NOT NULL DEFAULT 0,
                        isFullTextFetched INTEGER NOT NULL DEFAULT 1,
                        extractedContentUrl TEXT,
                        feedId TEXT,
                        feedHomeUrl TEXT,
                        sourceIconUrl TEXT,
                        isSavedToLater INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        docId TEXT NOT NULL,
                        mutationType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_sortTimestampMs` ON `reader_documents` (`tabSlot`, `kind`, `location`, `sortTimestampMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id` ON `reader_documents` (`tabSlot`, `kind`, `location`, `feedPublishedAtMs`, `id`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_accountId` ON `reader_documents` (`tabSlot`, `accountId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_readwiseBookId` ON `reader_documents` (`readwiseBookId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_accountId_remoteId` ON `reader_documents` (`accountId`, `remoteId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_tabSlot_createdAtMs` ON `sync_outbox` (`tabSlot`, `createdAtMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_docId` ON `sync_outbox` (`docId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAtMs` ON `sync_outbox` (`createdAtMs`)")
                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, tabSlot, providerId, accountId, remoteId, kind, location, title, author, sourceName,
                        wordCount, readingMinutes, pageCount, isDownloaded, isSeen, seenAtMs, readingProgress,
                        lastReadAtMs, remoteUpdatedAtMs, addedAtMs, feedPublishedAtMs, sortTimestampMs,
                        isFavorite, tagsJson
                    ) VALUES
                        ('rw_fav_exact', 'LATER', 'readwise', 'rw_1', '1', 'ARTICLE', 'later', 'RW Exact', '', 'Web', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '["reading","favorite"]'),
                        ('rw_fav_case', 'BOOKS', 'readwise', 'rw_1', '2', 'BOOK', 'later', 'RW Case', '', 'EPUB', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '[" Favorite "]'),
                        ('rw_fav_outbox', 'LATER', 'readwise', 'rw_1', '3', 'ARTICLE', 'later', 'RW Outbox', '', 'Web', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '["favorite"]'),
                        ('rw_fav_other_outbox', 'LATER', 'readwise', 'rw_1', '4', 'ARTICLE', 'later', 'RW Other Outbox', '', 'Web', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '["favorite"]'),
                        ('rw_legacy_favorites', 'LATER', 'readwise', 'rw_1', '5', 'ARTICLE', 'later', 'RW Legacy', '', 'Web', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '["favorites"]'),
                        ('rw_other_tags', 'LATER', 'readwise', 'rw_1', '6', 'ARTICLE', 'later', 'RW Other', '', 'Web', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '["deep-work"]'),
                        ('rw_already_fav', 'LATER', 'readwise', 'rw_1', '7', 'ARTICLE', 'later', 'RW Already', '', 'Web', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 1, '["other"]'),
                        ('rw_malformed_json', 'LATER', 'readwise', 'rw_1', '8', 'ARTICLE', 'later', 'RW Malformed', '', 'Web', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '{not-json'),
                        ('fb_fav', 'FEED', 'feedbin', 'fb_1', '9', 'ARTICLE', 'feed', 'Feedbin', '', 'RSS', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '["favorite"]'),
                        ('gr_fav', 'FEED', 'greader', 'gr_1', '10', 'ARTICLE', 'feed', 'GReader', '', 'RSS', 100, 1, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 0, 1000, 0, '["favorite"]')
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO sync_outbox (tabSlot, accountId, docId, mutationType, payloadJson, createdAtMs, attemptCount) VALUES
                        ('LATER', 'rw_1', 'rw_fav_outbox', 'SET_FAVORITE', '{"isFavorite":false}', 1000, 0),
                        ('LATER', 'rw_1', 'rw_fav_other_outbox', 'ARCHIVE_ARTICLE', '{}', 1001, 0)
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 10")
            }
        }

        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            assertTrue(docDao.getById("rw_fav_exact")!!.isFavorite)
            assertTrue(docDao.getById("rw_fav_case")!!.isFavorite)
            assertFalse(docDao.getById("rw_fav_outbox")!!.isFavorite)
            assertTrue(docDao.getById("rw_fav_other_outbox")!!.isFavorite)
            assertFalse(docDao.getById("rw_legacy_favorites")!!.isFavorite)
            assertFalse(docDao.getById("rw_other_tags")!!.isFavorite)
            assertTrue(docDao.getById("rw_already_fav")!!.isFavorite)
            assertFalse(docDao.getById("rw_malformed_json")!!.isFavorite)
            assertFalse(docDao.getById("fb_fav")!!.isFavorite)
            assertFalse(docDao.getById("gr_fav")!!.isFavorite)
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun migration_v11ToV12_preservesExistingRowsAddsXRayAndSessionTablesAndDocumentUpsertDoesNotCascadeDelete() = runBlocking {
        val dbFile = File(tempDir, "migrate_v11_v12.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_documents (
                        id TEXT NOT NULL PRIMARY KEY,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        providerId TEXT NOT NULL DEFAULT 'readwise',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        remoteId TEXT NOT NULL DEFAULT '',
                        kind TEXT NOT NULL,
                        location TEXT NOT NULL,
                        readwiseBookId TEXT,
                        shelf TEXT,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        sourceName TEXT NOT NULL,
                        summary TEXT NOT NULL DEFAULT '',
                        wordCount INTEGER NOT NULL,
                        readingMinutes INTEGER NOT NULL,
                        pageCount INTEGER NOT NULL,
                        charCount INTEGER NOT NULL DEFAULT 0,
                        coverUrl TEXT,
                        localCoverPath TEXT,
                        localContentPath TEXT,
                        isDownloaded INTEGER NOT NULL,
                        isSeen INTEGER NOT NULL DEFAULT 0,
                        seenAtMs INTEGER NOT NULL DEFAULT 0,
                        readingProgress REAL NOT NULL,
                        lastReadAtMs INTEGER NOT NULL,
                        remoteUpdatedAtMs INTEGER NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        feedPublishedAtMs INTEGER NOT NULL DEFAULT 0,
                        sortTimestampMs INTEGER NOT NULL,
                        sourceUrl TEXT,
                        isFavorite INTEGER NOT NULL DEFAULT 0,
                        tagsJson TEXT NOT NULL DEFAULT '[]',
                        seriesName TEXT NOT NULL DEFAULT '',
                        seriesIndex REAL,
                        seriesMetadataScanned INTEGER NOT NULL DEFAULT 0,
                        isFullTextFetched INTEGER NOT NULL DEFAULT 1,
                        extractedContentUrl TEXT,
                        feedId TEXT,
                        feedHomeUrl TEXT,
                        sourceIconUrl TEXT,
                        isSavedToLater INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        docId TEXT NOT NULL,
                        mutationType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_sortTimestampMs` ON `reader_documents` (`tabSlot`, `kind`, `location`, `sortTimestampMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id` ON `reader_documents` (`tabSlot`, `kind`, `location`, `feedPublishedAtMs`, `id`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_accountId` ON `reader_documents` (`tabSlot`, `accountId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_readwiseBookId` ON `reader_documents` (`readwiseBookId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_accountId_remoteId` ON `reader_documents` (`accountId`, `remoteId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_tabSlot_createdAtMs` ON `sync_outbox` (`tabSlot`, `createdAtMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_docId` ON `sync_outbox` (`docId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAtMs` ON `sync_outbox` (`createdAtMs`)")
                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, tabSlot, providerId, accountId, remoteId, kind, location, title, author, sourceName,
                        wordCount, readingMinutes, pageCount, isDownloaded, isSeen, seenAtMs, readingProgress,
                        lastReadAtMs, remoteUpdatedAtMs, addedAtMs, feedPublishedAtMs, sortTimestampMs
                    ) VALUES
                        ('book_v11', 'BOOKS', 'readwise', 'rw_1', '100', 'BOOK', 'later', 'V11 Book', 'Author', 'EPUB', 50000, 200, 300, 1, 1, 1000, 0.25, 2000, 2000, 1000, 0, 2000)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO sync_outbox (tabSlot, accountId, docId, mutationType, payloadJson, createdAtMs, attemptCount)
                    VALUES ('BOOKS', 'rw_1', 'book_v11', 'UPDATE_PROGRESS', '{"readingProgress":0.25}', 2000, 0)
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 11")
            }
        }

        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val docDao = db.documentDao()
            val outboxDao = db.outboxDao()
            val xrayDao = db.xrayDao()
            val historyDao = db.readingSessionHistoryDao()

            // v11 rows preserved
            val migratedBook = docDao.getById("book_v11")!!
            assertEquals("V11 Book", migratedBook.title)
            assertEquals(1, outboxDao.getAllOrdered().size)

            // Populate all 6 xray_* tables and reading_session_history
            xrayDao.initializeBookIndex(
                state = XRayBookStateEntity(
                    docId = "book_v11",
                    contentHash = "sha256_hash",
                    modelId = "gemini-2.5-flash",
                    status = XRayBookIndexStatus.INDEXING.name,
                    totalBlocks = 2,
                    completedBlocks = 0,
                    estimatedTokens = 5_000,
                    updatedAtMs = 3_000L,
                ),
                blocks = listOf(
                    XRayBlockEntity("book_v11", 0, "Chapter 1", 0, 1_000),
                    XRayBlockEntity("book_v11", 1, "Chapter 2", 1_000, 2_000),
                ),
            )
            xrayDao.commitBlockResult(
                docId = "book_v11",
                blockIndex = 0,
                blockSummary = "Ch1 summary",
                storySoFar = "Story 1",
                newEntities = listOf(XRayEntityRow("book_v11", "kaladin", "CHARACTER", "Kaladin", 0)),
                newAliases = listOf(XRayEntityAliasRow("book_v11", "kaladin", "bridgeboy", "Bridgeboy", 0)),
                newDeltas = listOf(XRayEntityDeltaRow("book_v11", "kaladin", 0, "Bridgeman.", "Carries bridge.")),
                newMerges = listOf(XRayAliasMergeRow("book_v11", "bridgeboy_id", "kaladin", 0)),
                completedBlocks = 1,
                nextStatus = XRayBookIndexStatus.INDEXING.name,
                targetBlocks = null,
                updatedAtMs = 4_000L,
            )
            historyDao.insert(
                ReadingSessionHistoryEntity(
                    docId = "book_v11",
                    startTimeMs = 1_000L,
                    endTimeMs = 3_000L,
                    durationSeconds = 200,
                    startProgress = 0.10f,
                    endProgress = 0.25f,
                    startCharOffset = 200,
                    endCharOffset = 500,
                ),
            )

            // CRITICAL INVARIANT: ReaderDocumentDao.upsert (OnConflictStrategy.REPLACE) must NOT cascade-delete
            // xray_* or reading_session_history rows (even with SQLite foreign_keys enabled)!
            db.openHelper.writableDatabase.execSQL("PRAGMA foreign_keys = ON")
            docDao.upsert(migratedBook.copy(readingProgress = 0.40f, title = "V11 Book Updated"))

            assertEquals("V11 Book Updated", docDao.getById("book_v11")!!.title)
            assertEquals(1, xrayDao.getBookState("book_v11")!!.completedBlocks)
            assertEquals(2, xrayDao.getBlocks("book_v11").size)
            assertEquals(1, xrayDao.getEntities("book_v11").size)
            assertEquals(1, xrayDao.getAliases("book_v11").size)
            assertEquals(1, xrayDao.getDeltas("book_v11").size)
            assertEquals(1, xrayDao.getAliasMerges("book_v11").size)
            assertEquals(1, historyDao.getRecentForDoc("book_v11").size)
            assertTrue(xrayDao.getEstimatedTextBytes() > 0L)

            // Verify index_xray_entities_docId_firstBlockIndex_entityId exists after MIGRATION_11_12 and is used by query plan
            db.openHelper.readableDatabase.query(
                "SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'index_xray_entities_docId_firstBlockIndex_entityId'",
            ).use { cursor ->
                assertTrue("Expected index_xray_entities_docId_firstBlockIndex_entityId to exist", cursor.moveToFirst())
            }
            val planDetails = ArrayList<String>()
            db.openHelper.readableDatabase.query(
                "EXPLAIN QUERY PLAN SELECT * FROM xray_entities WHERE docId = 'book_v11' AND firstBlockIndex < 2 ORDER BY firstBlockIndex ASC, entityId ASC",
            ).use { cursor ->
                val detailIdx = cursor.getColumnIndex("detail").takeIf { it >= 0 } ?: (cursor.columnCount - 1)
                while (cursor.moveToNext()) {
                    planDetails.add(cursor.getString(detailIdx).orEmpty())
                }
            }
            assertTrue(
                "Expected query plan to use index_xray_entities_docId_firstBlockIndex_entityId, got: $planDetails",
                planDetails.any { it.contains("index_xray_entities_docId_firstBlockIndex_entityId") },
            )

            // Explicit transactional deleteBookXRay clears all 6 xray tables cleanly
            xrayDao.deleteBookXRay("book_v11")
            assertNull(xrayDao.getBookState("book_v11"))
            assertTrue(xrayDao.getBlocks("book_v11").isEmpty())
            assertTrue(xrayDao.getEntities("book_v11").isEmpty())
            assertTrue(xrayDao.getAliases("book_v11").isEmpty())
            assertTrue(xrayDao.getDeltas("book_v11").isEmpty())
            assertTrue(xrayDao.getAliasMerges("book_v11").isEmpty())
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun migration_v12ToV13_addsNullableTargetBlocksAndPreservesExistingXRayRowsWithoutCascade() = runBlocking {
        val dbFile = File(tempDir, "migrate_v12_v13.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_documents (
                        id TEXT NOT NULL PRIMARY KEY,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        providerId TEXT NOT NULL DEFAULT 'readwise',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        remoteId TEXT NOT NULL DEFAULT '',
                        kind TEXT NOT NULL,
                        location TEXT NOT NULL,
                        readwiseBookId TEXT,
                        shelf TEXT,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL,
                        sourceName TEXT NOT NULL,
                        summary TEXT NOT NULL DEFAULT '',
                        wordCount INTEGER NOT NULL,
                        readingMinutes INTEGER NOT NULL,
                        pageCount INTEGER NOT NULL,
                        charCount INTEGER NOT NULL DEFAULT 0,
                        coverUrl TEXT,
                        localCoverPath TEXT,
                        localContentPath TEXT,
                        isDownloaded INTEGER NOT NULL,
                        isSeen INTEGER NOT NULL DEFAULT 0,
                        seenAtMs INTEGER NOT NULL DEFAULT 0,
                        readingProgress REAL NOT NULL,
                        lastReadAtMs INTEGER NOT NULL,
                        remoteUpdatedAtMs INTEGER NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        feedPublishedAtMs INTEGER NOT NULL DEFAULT 0,
                        sortTimestampMs INTEGER NOT NULL,
                        sourceUrl TEXT,
                        isFavorite INTEGER NOT NULL DEFAULT 0,
                        tagsJson TEXT NOT NULL DEFAULT '[]',
                        seriesName TEXT NOT NULL DEFAULT '',
                        seriesIndex REAL,
                        seriesMetadataScanned INTEGER NOT NULL DEFAULT 0,
                        isFullTextFetched INTEGER NOT NULL DEFAULT 1,
                        extractedContentUrl TEXT,
                        feedId TEXT,
                        feedHomeUrl TEXT,
                        sourceIconUrl TEXT,
                        isSavedToLater INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sync_outbox (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        tabSlot TEXT NOT NULL DEFAULT 'LATER',
                        accountId TEXT NOT NULL DEFAULT 'readwise_legacy',
                        docId TEXT NOT NULL,
                        mutationType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        attemptCount INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_sortTimestampMs` ON `reader_documents` (`tabSlot`, `kind`, `location`, `sortTimestampMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id` ON `reader_documents` (`tabSlot`, `kind`, `location`, `feedPublishedAtMs`, `id`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_accountId` ON `reader_documents` (`tabSlot`, `accountId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_readwiseBookId` ON `reader_documents` (`readwiseBookId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_accountId_remoteId` ON `reader_documents` (`accountId`, `remoteId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_tabSlot_createdAtMs` ON `sync_outbox` (`tabSlot`, `createdAtMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_docId` ON `sync_outbox` (`docId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAtMs` ON `sync_outbox` (`createdAtMs`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_book_state` (
                        `docId` TEXT NOT NULL,
                        `contentHash` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `totalBlocks` INTEGER NOT NULL,
                        `completedBlocks` INTEGER NOT NULL,
                        `estimatedTokens` INTEGER NOT NULL,
                        `lastError` TEXT,
                        `updatedAtMs` INTEGER NOT NULL,
                        `requestedOnCellular` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`)
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_blocks` (
                        `docId` TEXT NOT NULL,
                        `blockIndex` INTEGER NOT NULL,
                        `title` TEXT NOT NULL,
                        `startCharOffset` INTEGER NOT NULL,
                        `endCharOffset` INTEGER NOT NULL,
                        `blockSummary` TEXT,
                        `storySoFar` TEXT,
                        `actIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `blockIndex`)
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entities` (
                        `docId` TEXT NOT NULL,
                        `entityId` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `canonicalName` TEXT NOT NULL,
                        `firstBlockIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_entities_docId_firstBlockIndex_entityId` ON `xray_entities` (`docId`, `firstBlockIndex`, `entityId`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entity_aliases` (
                        `docId` TEXT NOT NULL,
                        `entityId` TEXT NOT NULL,
                        `aliasLower` TEXT NOT NULL,
                        `alias` TEXT NOT NULL,
                        `firstBlockIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`, `aliasLower`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_entity_aliases_docId_firstBlockIndex` ON `xray_entity_aliases` (`docId`, `firstBlockIndex`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entity_deltas` (
                        `docId` TEXT NOT NULL,
                        `entityId` TEXT NOT NULL,
                        `blockIndex` INTEGER NOT NULL,
                        `bioSnapshot` TEXT NOT NULL,
                        `eventInBlock` TEXT NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`, `blockIndex`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_entity_deltas_docId_blockIndex` ON `xray_entity_deltas` (`docId`, `blockIndex`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_alias_merges` (
                        `docId` TEXT NOT NULL,
                        `sourceEntityId` TEXT NOT NULL,
                        `targetEntityId` TEXT NOT NULL,
                        `revealedAtBlock` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `sourceEntityId`, `targetEntityId`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_alias_merges_docId_revealedAtBlock` ON `xray_alias_merges` (`docId`, `revealedAtBlock`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `reading_session_history` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `docId` TEXT NOT NULL,
                        `startTimeMs` INTEGER NOT NULL,
                        `endTimeMs` INTEGER NOT NULL,
                        `durationSeconds` INTEGER NOT NULL,
                        `startProgress` REAL NOT NULL,
                        `endProgress` REAL NOT NULL,
                        `startCharOffset` INTEGER,
                        `endCharOffset` INTEGER
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reading_session_history_docId_endTimeMs` ON `reading_session_history` (`docId`, `endTimeMs`)")
                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, tabSlot, providerId, accountId, remoteId, kind, location, title, author, sourceName,
                        wordCount, readingMinutes, pageCount, isDownloaded, isSeen, seenAtMs, readingProgress,
                        lastReadAtMs, remoteUpdatedAtMs, addedAtMs, feedPublishedAtMs, sortTimestampMs
                    ) VALUES
                        ('book_v12', 'BOOKS', 'readwise', 'rw_1', '101', 'BOOK', 'later', 'V12 Book', 'Author', 'EPUB', 60000, 240, 320, 1, 1, 1000, 0.5, 2000, 2000, 1000, 0, 2000)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO xray_book_state (
                        docId, contentHash, modelId, status, totalBlocks, completedBlocks, estimatedTokens, lastError, updatedAtMs, requestedOnCellular
                    ) VALUES
                        ('book_v12', 'hash_v12', 'gemini-flash-latest', 'READY', 4, 4, 12000, NULL, 5000, 0)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO xray_blocks (docId, blockIndex, title, startCharOffset, endCharOffset, blockSummary, storySoFar, actIndex)
                    VALUES ('book_v12', 0, 'Chapter 1', 0, 1000, 'Ch1 summary', 'Story through ch1', 0)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO xray_entities (docId, entityId, category, canonicalName, firstBlockIndex)
                    VALUES ('book_v12', 'paul_atreides', 'CHARACTER', 'Paul Atreides', 0)
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 12")
            }
        }

        val (db, executor) = openReaderDatabase(dbFile)
        try {
            val xrayDao = db.xrayDao()
            val migratedState = xrayDao.getBookState("book_v12")!!
            assertEquals("READY", migratedState.status)
            assertEquals(4, migratedState.completedBlocks)
            assertNull("Existing v12 rows must default targetBlocks to NULL", migratedState.targetBlocks)
            assertEquals(1, xrayDao.getBlocks("book_v12").size)
            assertEquals("Story through ch1", xrayDao.getBlocks("book_v12").single().storySoFar)
            assertEquals(1, xrayDao.getEntities("book_v12").size)

            // Verify targetBlocks updates and nullable storySoFar commits cleanly on v13
            xrayDao.updateBookTargetBlocks("book_v12", targetBlocks = 8, updatedAtMs = 6_000L)
            assertEquals(8, xrayDao.getBookState("book_v12")!!.targetBlocks)

            xrayDao.insertBlocks(listOf(XRayBlockEntity("book_v12", 1, "Chapter 2", 1_000, 2_000)))
            xrayDao.commitBlockResult(
                docId = "book_v12",
                blockIndex = 1,
                blockSummary = "Ch2 summary",
                storySoFar = null,
                newEntities = emptyList(),
                newAliases = emptyList(),
                newDeltas = listOf(XRayEntityDeltaRow("book_v12", "paul_atreides", 1, "", "Leaves Caladan.")),
                newMerges = emptyList(),
                completedBlocks = 2,
                nextStatus = XRayBookIndexStatus.INDEXING.name,
                targetBlocks = 8,
                updatedAtMs = 7_000L,
            )
            assertNull(xrayDao.getBlocks("book_v12").single { it.blockIndex == 1 }.storySoFar)
            assertEquals("", xrayDao.getDeltas("book_v12").single { it.blockIndex == 1 }.bioSnapshot)
            assertEquals(8, xrayDao.getBookState("book_v12")!!.targetBlocks)
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }
}
