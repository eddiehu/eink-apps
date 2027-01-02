package com.epod.reader.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.epod.reader.backends.common.SharedJson

@Database(
    entities = [
        ReaderDocumentEntity::class,
        OutboxMutationEntity::class,
        XRayBookStateEntity::class,
        XRayBlockEntity::class,
        XRayEntityRow::class,
        XRayEntityAliasRow::class,
        XRayEntityDeltaRow::class,
        XRayAliasMergeRow::class,
        ReadingSessionHistoryEntity::class,
        FeedFolderEntity::class,
        FeedSubscriptionEntity::class,
        FeedFolderMembershipEntity::class,
    ],
    version = 14,
    exportSchema = false,
)
abstract class ReaderDatabase : RoomDatabase() {
    abstract fun documentDao(): ReaderDocumentDao
    abstract fun outboxDao(): OutboxDao
    abstract fun xrayDao(): XRayDao
    abstract fun readingSessionHistoryDao(): ReadingSessionHistoryDao
    abstract fun feedDirectoryDao(): FeedDirectoryDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN charCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN summary TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isSeen INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedPublishedAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_kind_location_isSeen_feedPublishedAtMs " +
                        "ON reader_documents(kind, location, isSeen, feedPublishedAtMs)",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_isSeen_feedPublishedAtMs")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_kind_location_feedPublishedAtMs_id " +
                        "ON reader_documents(kind, location, feedPublishedAtMs, id)",
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN sourceUrl TEXT")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN tagsJson TEXT NOT NULL DEFAULT '[]'")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seriesName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seriesIndex REAL")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seriesMetadataScanned INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN tabSlot TEXT NOT NULL DEFAULT 'LATER'")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN providerId TEXT NOT NULL DEFAULT 'readwise'")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN accountId TEXT NOT NULL DEFAULT 'readwise_legacy'")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN remoteId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isFullTextFetched INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN extractedContentUrl TEXT")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedId TEXT")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedHomeUrl TEXT")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN sourceIconUrl TEXT")

                db.execSQL(
                    """
                    UPDATE reader_documents
                    SET tabSlot = CASE
                        WHEN kind = 'BOOK' THEN 'BOOKS'
                        WHEN location = 'feed' THEN 'FEED'
                        ELSE 'LATER'
                    END,
                    remoteId = id
                    """.trimIndent(),
                )

                db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_sortTimestampMs")
                db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_feedPublishedAtMs_id")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_kind_location_sortTimestampMs " +
                        "ON reader_documents(tabSlot, kind, location, sortTimestampMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id " +
                        "ON reader_documents(tabSlot, kind, location, feedPublishedAtMs, id)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_accountId " +
                        "ON reader_documents(tabSlot, accountId)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_accountId_remoteId " +
                        "ON reader_documents(accountId, remoteId)",
                )

                db.execSQL("ALTER TABLE sync_outbox ADD COLUMN tabSlot TEXT NOT NULL DEFAULT 'LATER'")
                db.execSQL("ALTER TABLE sync_outbox ADD COLUMN accountId TEXT NOT NULL DEFAULT 'readwise_legacy'")
                db.execSQL(
                    """
                    UPDATE sync_outbox
                    SET tabSlot = COALESCE(
                        (SELECT d.tabSlot FROM reader_documents d WHERE d.id = sync_outbox.docId LIMIT 1),
                        CASE mutationType
                            WHEN 'MARK_SEEN' THEN 'FEED'
                            WHEN 'MARK_UNSEEN' THEN 'FEED'
                            WHEN 'FINISH_BOOK' THEN 'BOOKS'
                            WHEN 'RESTART_BOOK' THEN 'BOOKS'
                            WHEN 'SET_BOOK_STATUS' THEN 'BOOKS'
                            WHEN 'CREATE_BOOK_SESSION' THEN 'BOOKS'
                            WHEN 'MOVE_TO_LATER' THEN 'LATER'
                            WHEN 'ARCHIVE_ARTICLE' THEN 'LATER'
                            WHEN 'SAVE_URL_TO_LATER' THEN 'LATER'
                            ELSE 'LATER'
                        END
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_sync_outbox_tabSlot_createdAtMs " +
                        "ON sync_outbox(tabSlot, createdAtMs)",
                )
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seenAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    """
                    UPDATE reader_documents
                    SET seenAtMs = CASE
                        WHEN isSeen = 1 THEN MAX(lastReadAtMs, addedAtMs, feedPublishedAtMs)
                        ELSE 0
                    END
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isSavedToLater INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val idsToMarkFavorite = ArrayList<String>()
                db.query(
                    """
                    SELECT id, tagsJson
                    FROM reader_documents
                    WHERE providerId = 'readwise'
                      AND isFavorite = 0
                      AND tagsJson != '[]'
                      AND tagsJson != ''
                      AND id NOT IN (SELECT docId FROM sync_outbox WHERE mutationType = 'SET_FAVORITE')
                    """.trimIndent(),
                ).use { cursor ->
                    val idIdx = cursor.getColumnIndexOrThrow("id")
                    val tagsIdx = cursor.getColumnIndexOrThrow("tagsJson")
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(idIdx) ?: continue
                        val rawTags = cursor.getString(tagsIdx) ?: continue
                        val tags = runCatching {
                            SharedJson.json.decodeFromString<List<String>>(rawTags)
                        }.getOrNull() ?: continue
                        if (tags.any { it.trim().equals("favorite", ignoreCase = true) }) {
                            idsToMarkFavorite.add(id)
                        }
                    }
                }
                for (id in idsToMarkFavorite) {
                    db.execSQL("UPDATE reader_documents SET isFavorite = 1 WHERE id = ?", arrayOf(id))
                }
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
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
                db.execSQL(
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
                db.execSQL(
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
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_entities_docId_firstBlockIndex_entityId` " +
                        "ON `xray_entities` (`docId`, `firstBlockIndex`, `entityId`)",
                )
                db.execSQL(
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
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_entity_aliases_docId_firstBlockIndex` " +
                        "ON `xray_entity_aliases` (`docId`, `firstBlockIndex`)",
                )
                db.execSQL(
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
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_entity_deltas_docId_blockIndex` " +
                        "ON `xray_entity_deltas` (`docId`, `blockIndex`)",
                )
                db.execSQL(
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
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_alias_merges_docId_revealedAtBlock` " +
                        "ON `xray_alias_merges` (`docId`, `revealedAtBlock`)",
                )
                db.execSQL(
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
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_reading_session_history_docId_endTimeMs` " +
                        "ON `reading_session_history` (`docId`, `endTimeMs`)",
                )
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE xray_book_state ADD COLUMN targetBlocks INTEGER DEFAULT NULL")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feed_folders` (
                        `accountId` TEXT NOT NULL,
                        `folderId` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        PRIMARY KEY(`accountId`, `folderId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feed_subscriptions` (
                        `accountId` TEXT NOT NULL,
                        `feedId` TEXT NOT NULL,
                        `subscriptionId` TEXT,
                        `title` TEXT NOT NULL,
                        `feedUrl` TEXT,
                        `siteUrl` TEXT,
                        `iconUrl` TEXT,
                        PRIMARY KEY(`accountId`, `feedId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feed_folder_memberships` (
                        `accountId` TEXT NOT NULL,
                        `folderId` TEXT NOT NULL,
                        `feedId` TEXT NOT NULL,
                        PRIMARY KEY(`accountId`, `folderId`, `feedId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_feed_folder_memberships_accountId_feedId` " +
                        "ON `feed_folder_memberships` (`accountId`, `feedId`)",
                )
            }
        }

        fun build(context: Context): ReaderDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                ReaderDatabase::class.java,
                "epod_reader.db",
            )
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                    MIGRATION_13_14,
                )
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
