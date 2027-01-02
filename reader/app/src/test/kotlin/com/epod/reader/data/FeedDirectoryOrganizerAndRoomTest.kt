package com.epod.reader.data

import androidx.room.Room
import com.epod.eink.testsqlite.JdbcSupportSQLiteOpenHelperFactory
import com.epod.eink.testsqlite.JdbcTestContext
import com.epod.reader.backends.model.TabSlot
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.FeedDirectoryRow
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDatabase
import com.epod.reader.data.db.ReaderDocumentEntity

class FeedDirectoryOrganizerAndRoomTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun doc(
        id: String,
        feedId: String?,
        isSeen: Boolean = false,
        publishedAtMs: Long = 1_000L,
        sourceName: String = "Source",
    ) = ReaderDocumentEntity(
        id = id,
        tabSlot = TabSlot.FEED.name,
        providerId = "miniflux",
        accountId = "acc_1",
        remoteId = id,
        kind = DocumentKinds.ARTICLE,
        location = DocumentLocations.FEED,
        title = "Title $id",
        sourceName = sourceName,
        isSeen = isSeen,
        feedPublishedAtMs = publishedAtMs,
        feedId = feedId,
    )

    @Test
    fun buildRows_sortsFoldersAndFeedsAZ_deduplicatesMultiFolderAllCount_andAppliesHideRead() {
        val folders = listOf(
            FeedFolderEntity("acc_1", "f_z", "Zeta"),
            FeedFolderEntity("acc_1", "f_a", "Alpha"),
            FeedFolderEntity("acc_1", "f_empty", "Empty"),
        )
        val subs = listOf(
            FeedSubscriptionEntity("acc_1", "s2", title = "Bravo Feed"),
            FeedSubscriptionEntity("acc_1", "s1", title = "aardvark Feed"),
            FeedSubscriptionEntity("acc_1", "s3", title = "Uncat Read"),
            FeedSubscriptionEntity("acc_1", "s4", title = "Uncat Unread"),
        )
        val memberships = listOf(
            FeedFolderMembershipEntity("acc_1", "f_a", "s2"),
            FeedFolderMembershipEntity("acc_1", "f_a", "s1"),
            // Multi-folder membership for s1 (belongs to both Alpha and Zeta)
            FeedFolderMembershipEntity("acc_1", "f_z", "s1"),
        )
        val docs = listOf(
            doc("d1", feedId = "s1", isSeen = false),
            doc("d2", feedId = "s1", isSeen = false),
            doc("d3", feedId = "s2", isSeen = true),
            doc("d4", feedId = "s4", isSeen = false),
            doc("d5", feedId = "s4", isSeen = false), // will be session-seen
        )

        // Default collapsed: All + Alpha + Empty + Zeta + uncategorized (s3, s4)
        val collapsed = FeedDirectoryOrganizer.buildRows(
            folders = folders,
            subscriptions = subs,
            memberships = memberships,
            feedDocs = docs,
            sessionSeenIds = setOf("d5"),
            expandedFolderIds = emptySet(),
            hideReadFeeds = false,
        )
        assertEquals(
            listOf("all", "folder:f_a", "folder:f_empty", "folder:f_z", "feed:root:s3", "feed:root:s4"),
            collapsed.map { it.stableKey },
        )
        // All count is deduplicated (d1, d2, d4 = 3; NOT double-counting s1 across Alpha & Zeta, and excluding sessionSeen d5)
        assertEquals(3, (collapsed[0] as FeedDirectoryRow.AllRow).unreadCount)
        assertEquals(2, (collapsed[1] as FeedDirectoryRow.FolderRow).unreadCount)
        assertEquals(2, (collapsed[1] as FeedDirectoryRow.FolderRow).feedCount)
        assertEquals(0, (collapsed[2] as FeedDirectoryRow.FolderRow).unreadCount)
        assertEquals(2, (collapsed[3] as FeedDirectoryRow.FolderRow).unreadCount)

        // Expanded Alpha & Zeta: s1 appears under both with distinct stableKey, sorted A-Z inside Alpha
        val expanded = FeedDirectoryOrganizer.buildRows(
            folders = folders,
            subscriptions = subs,
            memberships = memberships,
            feedDocs = docs,
            sessionSeenIds = setOf("d5"),
            expandedFolderIds = setOf("f_a", "f_z"),
            hideReadFeeds = false,
        )
        assertEquals(
            listOf(
                "all",
                "folder:f_a",
                "feed:f_a:s1",
                "feed:f_a:s2",
                "folder:f_empty",
                "folder:f_z",
                "feed:f_z:s1",
                "feed:root:s3",
                "feed:root:s4",
            ),
            expanded.map { it.stableKey },
        )

        // hideReadFeeds=true hides 0-unread folders & feeds while keeping All row
        val unreadOnly = FeedDirectoryOrganizer.buildRows(
            folders = folders,
            subscriptions = subs,
            memberships = memberships,
            feedDocs = docs,
            sessionSeenIds = setOf("d5"),
            expandedFolderIds = setOf("f_a", "f_z"),
            hideReadFeeds = true,
        )
        assertEquals(
            listOf("all", "folder:f_a", "feed:f_a:s1", "folder:f_z", "feed:f_z:s1", "feed:root:s4"),
            unreadOnly.map { it.stableKey },
        )
    }

    @Test
    fun destinationFiltering_validation_storageRoundTrip_andOppositeComparators() {
        val folders = listOf(FeedFolderEntity("acc_1", "f1", "Tech"))
        val subs = listOf(
            FeedSubscriptionEntity("acc_1", "s1", title = "Blog A"),
            FeedSubscriptionEntity("acc_1", "s2", title = "Blog B"),
        )
        val memberships = listOf(FeedFolderMembershipEntity("acc_1", "f1", "s1"))
        val dOld = doc("d1", feedId = "s1", publishedAtMs = 1_000L)
        val dNew = doc("d2", feedId = "s1", publishedAtMs = 3_000L)
        val dOther = doc("d3", feedId = "s2", publishedAtMs = 2_000L)
        val allDocs = listOf(dOld, dNew, dOther)

        assertEquals(listOf("d1", "d2"), FeedDirectoryOrganizer.filterDocsForDestination(allDocs, FeedDestination.Folder("f1"), memberships).map { it.id })
        assertEquals(listOf("d3"), FeedDirectoryOrganizer.filterDocsForDestination(allDocs, FeedDestination.Feed("s2"), memberships).map { it.id })
        assertEquals(3, FeedDirectoryOrganizer.filterDocsForDestination(allDocs, FeedDestination.All, memberships).size)
        assertTrue(FeedDirectoryOrganizer.filterDocsForDestination(allDocs, FeedDestination.Directory, memberships).isEmpty())

        assertTrue(FeedDirectoryOrganizer.isDestinationValid(FeedDestination.Folder("f1"), folders, subs))
        assertFalse(FeedDirectoryOrganizer.isDestinationValid(FeedDestination.Folder("deleted"), folders, subs))
        assertTrue(FeedDirectoryOrganizer.isDestinationValid(FeedDestination.Feed("s2"), folders, subs))
        assertFalse(FeedDirectoryOrganizer.isDestinationValid(FeedDestination.Feed("unsub"), folders, subs))

        // Storage key round-trip
        for (dest in listOf(FeedDestination.Directory, FeedDestination.All, FeedDestination.Folder("user/-/label/Tech"), FeedDestination.Feed("feed/123"))) {
            assertEquals(dest, FeedDestination.fromStorageKey(dest.toStorageKey()))
        }

        // Unread & Read comparators always have opposite ordering
        assertEquals(listOf("d1", "d2"), listOf(dNew, dOld).sortedWith(FeedDirectoryOrganizer.unreadComparator(FeedSortOrder.OLDEST_FIRST)).map { it.id })
        assertEquals(listOf("d2", "d1"), listOf(dOld, dNew).sortedWith(FeedDirectoryOrganizer.readComparator(FeedSortOrder.OLDEST_FIRST)).map { it.id })
        assertEquals(listOf("d2", "d1"), listOf(dOld, dNew).sortedWith(FeedDirectoryOrganizer.unreadComparator(FeedSortOrder.NEWEST_FIRST)).map { it.id })
        assertEquals(listOf("d1", "d2"), listOf(dNew, dOld).sortedWith(FeedDirectoryOrganizer.readComparator(FeedSortOrder.NEWEST_FIRST)).map { it.id })
    }

    @Test
    fun migration13To14_createsFeedDirectoryTablesAndSupportsDaoCrudAndCleanup() = runBlocking {
        val dbFile = File(tempFolder.newFolder("room_v13_v14"), "reader_v13.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                // Minimal v13 schema required for Room validation on upgrade
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `reader_documents` (
                        `id` TEXT NOT NULL, `tabSlot` TEXT NOT NULL, `providerId` TEXT NOT NULL,
                        `accountId` TEXT NOT NULL, `remoteId` TEXT NOT NULL,
                        `kind` TEXT NOT NULL, `location` TEXT NOT NULL, `readwiseBookId` TEXT, `shelf` TEXT,
                        `title` TEXT NOT NULL, `author` TEXT NOT NULL, `sourceName` TEXT NOT NULL, `summary` TEXT NOT NULL,
                        `wordCount` INTEGER NOT NULL, `readingMinutes` INTEGER NOT NULL, `pageCount` INTEGER NOT NULL,
                        `charCount` INTEGER NOT NULL, `coverUrl` TEXT, `localCoverPath` TEXT, `localContentPath` TEXT,
                        `isDownloaded` INTEGER NOT NULL, `isFullTextFetched` INTEGER NOT NULL,
                        `isSeen` INTEGER NOT NULL, `seenAtMs` INTEGER NOT NULL, `readingProgress` REAL NOT NULL,
                        `lastReadAtMs` INTEGER NOT NULL, `remoteUpdatedAtMs` INTEGER NOT NULL, `addedAtMs` INTEGER NOT NULL,
                        `feedPublishedAtMs` INTEGER NOT NULL, `sortTimestampMs` INTEGER NOT NULL, `sourceUrl` TEXT,
                        `extractedContentUrl` TEXT, `isFavorite` INTEGER NOT NULL, `isSavedToLater` INTEGER NOT NULL,
                        `tagsJson` TEXT NOT NULL, `seriesName` TEXT NOT NULL, `seriesIndex` REAL,
                        `seriesMetadataScanned` INTEGER NOT NULL, `feedId` TEXT, `feedHomeUrl` TEXT, `sourceIconUrl` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_accountId` ON `reader_documents` (`tabSlot`, `accountId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_accountId_remoteId` ON `reader_documents` (`accountId`, `remoteId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id` ON `reader_documents` (`tabSlot`, `kind`, `location`, `feedPublishedAtMs`, `id`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_tabSlot_kind_location_sortTimestampMs` ON `reader_documents` (`tabSlot`, `kind`, `location`, `sortTimestampMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_reader_documents_readwiseBookId` ON `reader_documents` (`readwiseBookId`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_outbox` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `docId` TEXT NOT NULL,
                        `tabSlot` TEXT NOT NULL, `accountId` TEXT NOT NULL,
                        `mutationType` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `attemptCount` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_docId` ON `sync_outbox` (`docId`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAtMs` ON `sync_outbox` (`createdAtMs`)")
                st.execute("CREATE INDEX IF NOT EXISTS `index_sync_outbox_tabSlot_createdAtMs` ON `sync_outbox` (`tabSlot`, `createdAtMs`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_book_state` (
                        `docId` TEXT NOT NULL, `contentHash` TEXT NOT NULL, `modelId` TEXT NOT NULL, `status` TEXT NOT NULL,
                        `totalBlocks` INTEGER NOT NULL, `completedBlocks` INTEGER NOT NULL, `estimatedTokens` INTEGER NOT NULL,
                        `lastError` TEXT, `updatedAtMs` INTEGER NOT NULL, `requestedOnCellular` INTEGER NOT NULL, `targetBlocks` INTEGER DEFAULT NULL,
                        PRIMARY KEY(`docId`)
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_blocks` (
                        `docId` TEXT NOT NULL, `blockIndex` INTEGER NOT NULL, `title` TEXT NOT NULL,
                        `startCharOffset` INTEGER NOT NULL, `endCharOffset` INTEGER NOT NULL,
                        `blockSummary` TEXT, `storySoFar` TEXT, `actIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `blockIndex`)
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entities` (
                        `docId` TEXT NOT NULL, `entityId` TEXT NOT NULL, `category` TEXT NOT NULL,
                        `canonicalName` TEXT NOT NULL, `firstBlockIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_entities_docId_firstBlockIndex_entityId` ON `xray_entities` (`docId`, `firstBlockIndex`, `entityId`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entity_aliases` (
                        `docId` TEXT NOT NULL, `entityId` TEXT NOT NULL, `aliasLower` TEXT NOT NULL,
                        `alias` TEXT NOT NULL, `firstBlockIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`, `aliasLower`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_entity_aliases_docId_firstBlockIndex` ON `xray_entity_aliases` (`docId`, `firstBlockIndex`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entity_deltas` (
                        `docId` TEXT NOT NULL, `entityId` TEXT NOT NULL, `blockIndex` INTEGER NOT NULL,
                        `bioSnapshot` TEXT NOT NULL, `eventInBlock` TEXT NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`, `blockIndex`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_entity_deltas_docId_blockIndex` ON `xray_entity_deltas` (`docId`, `blockIndex`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_alias_merges` (
                        `docId` TEXT NOT NULL, `sourceEntityId` TEXT NOT NULL, `targetEntityId` TEXT NOT NULL,
                        `revealedAtBlock` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `sourceEntityId`, `targetEntityId`)
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_xray_alias_merges_docId_revealedAtBlock` ON `xray_alias_merges` (`docId`, `revealedAtBlock`)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS `reading_session_history` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `docId` TEXT NOT NULL,
                        `startTimeMs` INTEGER NOT NULL, `endTimeMs` INTEGER NOT NULL,
                        `durationSeconds` INTEGER NOT NULL, `startProgress` REAL NOT NULL,
                        `endProgress` REAL NOT NULL, `startCharOffset` INTEGER, `endCharOffset` INTEGER
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX IF NOT EXISTS `index_reading_session_history_docId_endTimeMs` ON `reading_session_history` (`docId`, `endTimeMs`)")
                st.execute(
                    """
                    INSERT INTO reader_documents (
                        id, tabSlot, providerId, accountId, remoteId, kind, location, title, author, sourceName, summary,
                        wordCount, readingMinutes, pageCount, charCount, isDownloaded, isFullTextFetched, isSeen, seenAtMs,
                        readingProgress, lastReadAtMs, remoteUpdatedAtMs, addedAtMs, feedPublishedAtMs, sortTimestampMs,
                        isFavorite, isSavedToLater, tagsJson, seriesName, seriesMetadataScanned, feedId
                    ) VALUES
                        ('feed_doc_1', 'FEED', 'miniflux', 'acc_1', 'r1', 'ARTICLE', 'feed', 'Story 1', '', 'Old Feed Name', '', 100, 1, 0, 500, 0, 0, 0, 0, 0.0, 0, 1000, 1000, 1000, 1000, 0, 0, '[]', '', 0, '10')
                    """.trimIndent(),
                )
                st.execute("PRAGMA user_version = 13")
            }
        }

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
            .addMigrations(ReaderDatabase.MIGRATION_13_14)
            .build()
        try {
            val dirDao = db.feedDirectoryDao()
            val docDao = db.documentDao()

            // Existing v13 document preserved
            assertEquals("Old Feed Name", docDao.getById("feed_doc_1")?.sourceName)

            // Replace directory for acc_1 and acc_2
            dirDao.replaceDirectoryForAccount(
                accountId = "acc_1",
                folders = listOf(FeedFolderEntity("acc_1", "cat_1", "Tech")),
                subscriptions = listOf(FeedSubscriptionEntity("acc_1", "10", title = "Old Feed Name", feedUrl = "https://a.example/rss")),
                memberships = listOf(FeedFolderMembershipEntity("acc_1", "cat_1", "10")),
            )
            dirDao.replaceDirectoryForAccount(
                accountId = "acc_2",
                folders = listOf(FeedFolderEntity("acc_2", "cat_2", "Orphan")),
                subscriptions = listOf(FeedSubscriptionEntity("acc_2", "20", title = "Orphan Feed")),
                memberships = listOf(FeedFolderMembershipEntity("acc_2", "cat_2", "20")),
            )
            assertEquals(listOf("cat_1"), dirDao.observeFolders("acc_1").first().map { it.folderId })
            assertEquals(listOf("10"), dirDao.observeSubscriptions("acc_1").first().map { it.feedId })
            assertEquals(1, dirDao.observeMemberships("acc_1").first().size)

            // Orphan cleanup removes acc_2, keeps acc_1
            dirDao.deleteOrphanedAccounts(setOf("acc_1"))
            assertTrue(dirDao.getFolders("acc_2").isEmpty())
            assertEquals(1, dirDao.getSubscriptions("acc_1").size)

            // Document DAO feed-scoped rename & delete helpers
            docDao.updateFeedSourceName("acc_1", "10", "Renamed Feed")
            assertEquals("Renamed Feed", docDao.getById("feed_doc_1")?.sourceName)
            assertEquals(listOf("feed_doc_1"), docDao.getFeedDocIdsByFeedId("acc_1", "10"))
            docDao.deleteFeedDocsByFeedId("acc_1", "10")
            assertTrue(docDao.getFeedDocIdsByFeedId("acc_1", "10").isEmpty())
        } finally {
            db.close()
            executor.shutdownNow()
        }
    }
}
