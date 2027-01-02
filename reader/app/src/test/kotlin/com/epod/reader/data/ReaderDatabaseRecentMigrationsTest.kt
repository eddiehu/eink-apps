package com.epod.reader.data

import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.xray.XRayBookIndexStatus
import java.io.File
import java.sql.DriverManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.data.db.ReadingSessionHistoryEntity
import com.epod.reader.data.db.XRayAliasMergeRow
import com.epod.reader.data.db.XRayBlockEntity
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.db.XRayEntityAliasRow
import com.epod.reader.data.db.XRayEntityDeltaRow
import com.epod.reader.data.db.XRayEntityRow

class ReaderDatabaseRecentMigrationsTest : ReaderDatabaseSqliteTestBase() {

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
