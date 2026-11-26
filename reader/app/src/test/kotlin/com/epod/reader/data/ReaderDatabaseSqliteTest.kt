package com.epod.reader.data

import androidx.room.Room
import com.epod.reader.testutil.JdbcSupportSQLiteOpenHelperFactory
import com.epod.reader.testutil.JdbcTestContext
import java.io.File
import java.nio.file.Files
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
import org.junit.Test

class ReaderDatabaseSqliteTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("reader_sqlite_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun openReaderDatabase(dbFile: File): Pair<ReaderDatabase, java.util.concurrent.ExecutorService> {
        val executor = Executors.newSingleThreadExecutor()
        val db = Room.databaseBuilder(
            JdbcTestContext(),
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
            )
            .build()
        return db to executor
    }

    @Test
    fun migrations_v1ThroughV7_preserveExistingDocumentsAndOutboxRows() = runBlocking {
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

            val outbox = db.outboxDao().getAllOrdered()
            assertEquals(1, outbox.size)
            assertEquals("doc_v1", outbox[0].docId)
            assertEquals(1, outbox[0].attemptCount)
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
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "finished",
                title = "Finished Book",
                sortTimestampMs = 9_000L,
            )
            val archivedBook = ReaderDocumentEntity(
                id = "b_archived",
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
            val candidateIds = docDao.getPendingAutoDownloadCandidates().map { it.id }.toSet()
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
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "WTR Book",
                readingProgress = 0f,
                seriesMetadataScanned = false,
            )
            val wtrProgressBook = ReaderDocumentEntity(
                id = "b_wtr_progress",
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
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = null,
                title = "Started Null Shelf",
                readingProgress = 0.1f,
                seriesMetadataScanned = true,
            )
            val readingBook = ReaderDocumentEntity(
                id = "b_reading",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "currently_reading",
                title = "Reading Book",
                readingProgress = 0.2f,
                seriesMetadataScanned = true,
            )
            val dnfBook = ReaderDocumentEntity(
                id = "b_dnf",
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
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                shelf = "did_not_finish",
                title = "Archived DNF Book",
                readingProgress = 0.42f,
                seriesMetadataScanned = true,
            )
            val finishedBook = ReaderDocumentEntity(
                id = "b_fin",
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
            val candidateIds = docDao.getPendingAutoDownloadCandidates().map { it.id }.toSet()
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
}
