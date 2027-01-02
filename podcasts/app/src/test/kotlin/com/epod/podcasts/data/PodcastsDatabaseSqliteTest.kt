package com.epod.podcasts.data

import androidx.room.Room
import androidx.room.withTransaction
import com.epod.eink.testsqlite.JdbcSupportSQLiteOpenHelperFactory
import com.epod.eink.testsqlite.JdbcTestContext
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.UserPodcastEpisodeDto
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.podcasts.data.db.ArtworkCacheMetaEntity
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.MAX_PERSISTED_EPISODES_PER_SHOW
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastEpisodeEntity
import com.epod.podcasts.data.db.PodcastsDatabase
import com.epod.podcasts.data.db.PodcastsTypeConverters
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.RoomPodcastLocalStore
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.sync.UpNextReconciler

class PodcastsDatabaseSqliteTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = tempFolder.newFolder("podcasts_sqlite_test")
    }

    @Test
    fun `RoomPodcastLocalStore atomic queue replace, progress tx, pruning, chunked deletes, and type converters work on SQLite`() =
        runBlocking {
            val dbFile = File(tempDir, "podcasts.db")
            val executor = Executors.newSingleThreadExecutor()
            val db = Room.databaseBuilder(
                JdbcTestContext("com.epod.podcasts.test"),
                PodcastsDatabase::class.java,
                dbFile.absolutePath,
            )
                .openHelperFactory(JdbcSupportSQLiteOpenHelperFactory(dbFile))
                .setQueryExecutor(executor)
                .setTransactionExecutor(executor)
                .allowMainThreadQueries()
                .build()

            try {
                val store = RoomPodcastLocalStore(db)

                // 1. replaceQueueAtomically (>900 removed items chunked, preserves order & enum TypeConverters)
                val initialBulk = (1..950).map { i ->
                    QueuedEpisodeEntity(
                        uuid = "ep-bulk-$i",
                        queuePosition = i - 1,
                        podcastUuid = "pod-1",
                        title = "Bulk $i",
                        durationSec = 1800L,
                        downloadStatus = if (i % 2 == 0) DownloadStatus.DOWNLOADED else DownloadStatus.PENDING,
                    )
                }
                store.replaceQueue(initialBulk)
                assertEquals(950, store.getQueue().size)

                val keptTwo = listOf(
                    initialBulk[1].copy(queuePosition = 0),
                    initialBulk[0].copy(queuePosition = 1),
                )
                store.replaceQueue(keptTwo)
                val afterReplace = store.getQueue()
                assertEquals(listOf("ep-bulk-2", "ep-bulk-1"), afterReplace.map { it.uuid })
                assertEquals(DownloadStatus.DOWNLOADED, afterReplace[0].downloadStatus)
                assertEquals(DownloadStatus.PENDING, afterReplace[1].downloadStatus)

                // 2. recordPlaybackProgressTransaction atomically updates episode and deduplicates EPISODE_PROGRESS outbox row
                store.recordPlaybackProgressTransaction(
                    uuid = "ep-bulk-2",
                    positionMs = 125_000L,
                    durationMs = 2_000_000L,
                    modifiedAtMs = 5_000L,
                )
                store.recordPlaybackProgressTransaction(
                    uuid = "ep-bulk-2",
                    positionMs = 240_000L,
                    durationMs = 2_000_000L,
                    modifiedAtMs = 6_000L,
                )
                val updatedEp = store.getEpisode("ep-bulk-2")!!
                assertEquals(240_000L, updatedEp.playedUpToMs)
                assertEquals(2000L, updatedEp.durationSec)
                assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, updatedEp.playingStatus)

                val progressOutbox = store.getOutboxEntries()
                assertEquals(1, progressOutbox.size)
                assertEquals(OutboxActionType.EPISODE_PROGRESS, progressOutbox[0].type)
                assertEquals(240L, progressOutbox[0].positionSec)

                // 3. Chapters + show notes + pruneOrphanedMetadata
                store.replaceChapters(
                    "ep-bulk-2",
                    listOf(ChapterEntity("ep-bulk-2", 0, 0L, 60_000L, "Intro", source = ChapterSource.EMBEDDED_MP4)),
                )
                store.replaceChapters(
                    "ep-orphan",
                    listOf(ChapterEntity("ep-orphan", 0, 0L, 30_000L, "Gone", source = ChapterSource.EMBEDDED_ID3)),
                )
                store.saveShowNotes(
                    mapOf(
                        "ep-bulk-2" to "<p>Keep</p>",
                        "ep-orphan" to "<p>Drop</p>",
                    ),
                    fetchedAtMs = 1_000L,
                )
                store.pruneOrphanedMetadata(setOf("ep-bulk-2"))
                assertEquals(1, store.getChapters("ep-bulk-2").size)
                assertEquals(ChapterSource.EMBEDDED_MP4, store.getChapters("ep-bulk-2")[0].source)
                assertTrue(store.getChapters("ep-orphan").isEmpty())
                assertEquals("<p>Keep</p>", store.getShowNotes("ep-bulk-2"))
                assertNull(store.getShowNotes("ep-orphan"))

                // 4. Chunked deleteOutboxEntries (>900 IDs)
                val insertedIds = db.withTransaction {
                    (1..950).map { i ->
                        store.addOutboxEntry(
                            SyncOutboxEntity(
                                type = OutboxActionType.UP_NEXT_PLAY_NOW,
                                episodeUuid = "ep-$i",
                                podcastUuid = "pod-1",
                                clientModifiedMs = 10_000L + i,
                            ),
                        )
                    }
                }
                assertEquals(951, store.getOutboxEntries().size)
                store.deleteOutboxEntries(insertedIds)
                assertEquals(1, store.getOutboxEntries().size)

                // 5. TypeConverters sanity
                val converters = PodcastsTypeConverters()
                assertEquals(DownloadStatus.PENDING, converters.toDownloadStatus("UNKNOWN"))
                assertEquals(ChapterSource.PODCAST_INDEX_JSON, converters.toChapterSource("UNKNOWN"))
            } finally {
                db.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun `PodcastsDatabase MIGRATION_2_3 upgrades real v2 SQLite schema, supports feed CRUD, atomic progress, and logout wipe`() =
        runBlocking {
            val dbFile = File(tempDir, "podcasts_v2.db")
            // 1. Create authentic v2 schema directly via JDBC DriverManager and populate v2 rows
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE `queued_episodes` (
                            `uuid` TEXT NOT NULL,
                            `queuePosition` INTEGER NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `podcastTitle` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `enclosureUrl` TEXT NOT NULL,
                            `publishedIso` TEXT NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playedUpToMs` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `localModifiedAtMs` INTEGER NOT NULL,
                            `downloadStatus` TEXT NOT NULL,
                            `downloadProgressPct` INTEGER NOT NULL,
                            `localAudioPath` TEXT,
                            `artworkUrl` TEXT,
                            PRIMARY KEY(`uuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute("CREATE INDEX `index_queued_episodes_queuePosition` ON `queued_episodes` (`queuePosition`)")
                    st.execute(
                        """
                        CREATE TABLE `episode_show_notes` (
                            `episodeUuid` TEXT NOT NULL,
                            `html` TEXT NOT NULL,
                            `fetchedAtMs` INTEGER NOT NULL,
                            PRIMARY KEY(`episodeUuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        CREATE TABLE `sync_outbox` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `type` TEXT NOT NULL,
                            `episodeUuid` TEXT NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `title` TEXT,
                            `enclosureUrl` TEXT,
                            `publishedIso` TEXT,
                            `positionSec` INTEGER NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `clientModifiedMs` INTEGER NOT NULL
                        )
                        """.trimIndent(),
                    )
                    st.execute("CREATE INDEX `index_sync_outbox_episodeUuid` ON `sync_outbox` (`episodeUuid`)")
                    st.execute("CREATE INDEX `index_sync_outbox_clientModifiedMs` ON `sync_outbox` (`clientModifiedMs`)")
                    st.execute(
                        """
                        CREATE TABLE `episode_chapters` (
                            `episodeUuid` TEXT NOT NULL,
                            `chapterIndex` INTEGER NOT NULL,
                            `startTimeMs` INTEGER NOT NULL,
                            `endTimeMs` INTEGER,
                            `title` TEXT NOT NULL,
                            `url` TEXT,
                            `source` TEXT NOT NULL,
                            PRIMARY KEY(`episodeUuid`, `chapterIndex`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        INSERT INTO `queued_episodes` VALUES (
                            'ep-v2', 0, 'pod-v2', 'Legacy Show', 'Legacy Episode',
                            'https://cdn.example.com/v2.mp3', '2026-12-01T10:00:00Z',
                            1800, 90000, 2, 1000, 'DOWNLOADED', 100, '/tmp/v2.audio', NULL
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        INSERT INTO `sync_outbox` (`type`, `episodeUuid`, `podcastUuid`, `title`, `enclosureUrl`, `publishedIso`, `positionSec`, `durationSec`, `playingStatus`, `clientModifiedMs`)
                        VALUES ('UP_NEXT_PLAY_NOW', 'ep-v2', 'pod-v2', 'Legacy Episode', 'https://cdn.example.com/v2.mp3', '2026-12-01T10:00:00Z', 0, 1800, 2, 1000)
                        """.trimIndent(),
                    )
                    st.execute("PRAGMA user_version = 2")
                }
            }

            // 2. Open PodcastsDatabase v4 STRICTLY with MIGRATION_2_3 + MIGRATION_3_4 (no fallbackToDestructiveMigration!)
            val executor = Executors.newSingleThreadExecutor()
            val db = Room.databaseBuilder(
                JdbcTestContext("com.epod.podcasts.test"),
                PodcastsDatabase::class.java,
                dbFile.absolutePath,
            )
                .openHelperFactory(JdbcSupportSQLiteOpenHelperFactory(dbFile))
                .addMigrations(
                    PodcastsDatabase.MIGRATION_2_3,
                    PodcastsDatabase.MIGRATION_3_4,
                    PodcastsDatabase.MIGRATION_4_5,
                )
                .setQueryExecutor(executor)
                .setTransactionExecutor(executor)
                .allowMainThreadQueries()
                .build()

            try {
                val store = RoomPodcastLocalStore(db)
                // Existing v2 rows survive migration intact and Room schema validation passes
                val migratedQueue = store.getQueue()
                assertEquals(listOf("ep-v2"), migratedQueue.map { it.uuid })
                assertEquals(DownloadStatus.DOWNLOADED, migratedQueue.single().downloadStatus)
                assertEquals(1, store.getOutboxEntries().size)

                // Feed CRUD, reverse-chronological sort, and chunked replaceFeedAtomically (>900 deletes)
                val bulkFeed = (1..950).map { i ->
                    FeedEpisodeEntity(
                        uuid = "feed-$i",
                        podcastUuid = "pod-$i",
                        podcastTitle = "Show $i",
                        title = "Feed Ep $i",
                        publishedIso = "2026-12-01T00:00:00Z",
                        publishedEpochMs = 1_700_000_000_000L + i * 1_000L,
                        durationSec = 1200L,
                    )
                }
                store.replaceFeed(bulkFeed)
                val storedAll = store.getFeed()
                assertEquals(950, storedAll.size)
                assertEquals("feed-950", storedAll.first().uuid)
                assertEquals("feed-1", storedAll.last().uuid)

                // Replace with 2 episodes (deletes 948 in chunks > 900) plus matching ep-v2 row
                val keptFeed = listOf(
                    bulkFeed[9].copy(publishedEpochMs = 1_800_000_000_000L),
                    FeedEpisodeEntity(
                        uuid = "ep-v2",
                        podcastUuid = "pod-v2",
                        podcastTitle = "Legacy Show",
                        title = "Legacy Episode",
                        publishedEpochMs = 1_790_000_000_000L,
                        durationSec = 1800L,
                    ),
                )
                store.replaceFeed(keptFeed)
                assertEquals(listOf("feed-10", "ep-v2"), store.getFeed().map { it.uuid })

                // recordPlaybackProgressTransaction updates both queued_episodes and feed_episodes atomically
                store.recordPlaybackProgressTransaction(
                    uuid = "ep-v2",
                    positionMs = 300_000L,
                    durationMs = 1_800_000L,
                    modifiedAtMs = 9_999L,
                )
                val updatedFeedEp = store.getFeedEpisode("ep-v2")!!
                assertEquals(300_000L, updatedFeedEp.playedUpToMs)
                assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, updatedFeedEp.playingStatus)

                // No-op 0ms progress guard on NOT_PLAYED episode writes zero redundant outbox rows
                store.replaceQueue(
                    listOf(
                        QueuedEpisodeEntity(
                            uuid = "ep-fresh",
                            queuePosition = 0,
                            podcastUuid = "pod-fresh",
                            durationSec = 1200L,
                            playedUpToMs = 0L,
                            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                        ),
                    ),
                )
                val outboxBeforeNoOp = store.getOutboxEntries().size
                store.recordPlaybackProgressTransaction(
                    uuid = "ep-fresh",
                    positionMs = 0L,
                    durationMs = 1_200_000L,
                    modifiedAtMs = 10_000L,
                )
                assertEquals(outboxBeforeNoOp, store.getOutboxEntries().size)

                // clearAllUserData wipes feed_episodes and subscribed_podcasts as well
                store.replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-v2", "Legacy Show", "Host", syncedAtMs = 100L)),
                )
                assertEquals(1, store.getSubscribedPodcasts().size)
                store.clearAllUserData()
                assertTrue(store.getFeed().isEmpty())
                assertTrue(store.getQueue().isEmpty())
                assertTrue(store.getOutboxEntries().isEmpty())
                assertTrue(store.getSubscribedPodcasts().isEmpty())
            } finally {
                db.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun `PodcastsDatabase MIGRATION_3_4 upgrades v3 SQLite schema with subscribed_podcasts, sync_outbox payloadJson, and outbox type cleanup`() =
        runBlocking {
            val dbFile = File(tempDir, "podcasts_v3.db")
            // 1. Create authentic v3 schema directly via JDBC DriverManager and populate v3 rows
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE `queued_episodes` (
                            `uuid` TEXT NOT NULL,
                            `queuePosition` INTEGER NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `podcastTitle` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `enclosureUrl` TEXT NOT NULL,
                            `publishedIso` TEXT NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playedUpToMs` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `localModifiedAtMs` INTEGER NOT NULL,
                            `downloadStatus` TEXT NOT NULL,
                            `downloadProgressPct` INTEGER NOT NULL,
                            `localAudioPath` TEXT,
                            `artworkUrl` TEXT,
                            PRIMARY KEY(`uuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute("CREATE INDEX `index_queued_episodes_queuePosition` ON `queued_episodes` (`queuePosition`)")
                    st.execute(
                        """
                        CREATE TABLE `episode_show_notes` (
                            `episodeUuid` TEXT NOT NULL,
                            `html` TEXT NOT NULL,
                            `fetchedAtMs` INTEGER NOT NULL,
                            PRIMARY KEY(`episodeUuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        CREATE TABLE `sync_outbox` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `type` TEXT NOT NULL,
                            `episodeUuid` TEXT NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `title` TEXT,
                            `enclosureUrl` TEXT,
                            `publishedIso` TEXT,
                            `positionSec` INTEGER NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `clientModifiedMs` INTEGER NOT NULL
                        )
                        """.trimIndent(),
                    )
                    st.execute("CREATE INDEX `index_sync_outbox_episodeUuid` ON `sync_outbox` (`episodeUuid`)")
                    st.execute("CREATE INDEX `index_sync_outbox_clientModifiedMs` ON `sync_outbox` (`clientModifiedMs`)")
                    st.execute(
                        """
                        CREATE TABLE `episode_chapters` (
                            `episodeUuid` TEXT NOT NULL,
                            `chapterIndex` INTEGER NOT NULL,
                            `startTimeMs` INTEGER NOT NULL,
                            `endTimeMs` INTEGER,
                            `title` TEXT NOT NULL,
                            `url` TEXT,
                            `source` TEXT NOT NULL,
                            PRIMARY KEY(`episodeUuid`, `chapterIndex`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        CREATE TABLE `feed_episodes` (
                            `uuid` TEXT NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `podcastTitle` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `enclosureUrl` TEXT NOT NULL,
                            `publishedIso` TEXT NOT NULL,
                            `publishedEpochMs` INTEGER NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playedUpToMs` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `isArchived` INTEGER NOT NULL,
                            `artworkUrl` TEXT,
                            PRIMARY KEY(`uuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        "CREATE INDEX `index_feed_episodes_publishedEpochMs_uuid` ON `feed_episodes` (`publishedEpochMs`, `uuid`)",
                    )
                    st.execute(
                        """
                        INSERT INTO `queued_episodes` VALUES (
                            'ep-v3', 0, 'pod-v3', 'Show V3', 'Ep V3',
                            'https://cdn.example.com/v3.mp3', '2026-12-01T10:00:00Z',
                            1800, 0, 1, 1000, 'PENDING', 0, NULL, NULL
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        INSERT INTO `sync_outbox` (`type`, `episodeUuid`, `podcastUuid`, `title`, `enclosureUrl`, `publishedIso`, `positionSec`, `durationSec`, `playingStatus`, `clientModifiedMs`)
                        VALUES ('UP_NEXT_PLAY_NEXT', 'ep-v3', 'pod-v3', 'Ep V3', 'https://cdn.example.com/v3.mp3', '2026-12-01T10:00:00Z', 0, 1800, 1, 1000)
                        """.trimIndent(),
                    )
                    st.execute("PRAGMA user_version = 3")
                }
            }

            // 2. Open PodcastsDatabase v4 STRICTLY with MIGRATION_3_4 (no fallbackToDestructiveMigration!)
            val executor = Executors.newSingleThreadExecutor()
            val db = Room.databaseBuilder(
                JdbcTestContext("com.epod.podcasts.test"),
                PodcastsDatabase::class.java,
                dbFile.absolutePath,
            )
                .openHelperFactory(JdbcSupportSQLiteOpenHelperFactory(dbFile))
                .addMigrations(
                    PodcastsDatabase.MIGRATION_3_4,
                    PodcastsDatabase.MIGRATION_4_5,
                )
                .setQueryExecutor(executor)
                .setTransactionExecutor(executor)
                .allowMainThreadQueries()
                .build()

            try {
                val store = RoomPodcastLocalStore(db)
                // Existing v3 outbox row survives with payloadJson == null
                val migratedOutbox = store.getOutboxEntries()
                assertEquals(1, migratedOutbox.size)
                assertEquals(OutboxActionType.UP_NEXT_PLAY_NEXT, migratedOutbox[0].type)
                assertNull(migratedOutbox[0].payloadJson)

                // deleteOutboxByTypes + UP_NEXT_REPLACE with payloadJson
                store.deleteOutboxByTypes(UpNextReconciler.ALL_UP_NEXT_OUTBOX_TYPES)
                assertTrue(store.getOutboxEntries().isEmpty())

                val snapshotJson = """[{"uuid":"ep-v3","podcast":"pod-v3"}]"""
                store.addOutboxEntry(
                    SyncOutboxEntity(
                        type = OutboxActionType.UP_NEXT_REPLACE,
                        episodeUuid = "ep-v3",
                        podcastUuid = "pod-v3",
                        clientModifiedMs = 2_000L,
                        payloadJson = snapshotJson,
                    ),
                )
                val replaceEntry = store.getOutboxEntries().single()
                assertEquals(OutboxActionType.UP_NEXT_REPLACE, replaceEntry.type)
                assertEquals(snapshotJson, replaceEntry.payloadJson)

                // recordPlaybackProgressTransaction clears EPISODE_MARK_UNPLAYED along with EPISODE_PROGRESS
                store.addOutboxEntry(
                    SyncOutboxEntity(
                        type = OutboxActionType.EPISODE_MARK_UNPLAYED,
                        episodeUuid = "ep-v3",
                        podcastUuid = "pod-v3",
                        positionSec = 0L,
                        durationSec = 1800L,
                        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                        clientModifiedMs = 2_500L,
                    ),
                )
                store.recordPlaybackProgressTransaction(
                    uuid = "ep-v3",
                    positionMs = 60_000L,
                    durationMs = 1_800_000L,
                    modifiedAtMs = 3_000L,
                )
                val outboxAfterProgress = store.getOutboxEntries()
                assertTrue(outboxAfterProgress.none { it.type == OutboxActionType.EPISODE_MARK_UNPLAYED })
                assertTrue(outboxAfterProgress.any { it.type == OutboxActionType.EPISODE_PROGRESS && it.positionSec == 60L })
                assertTrue(outboxAfterProgress.any { it.type == OutboxActionType.UP_NEXT_REPLACE })

                // subscribed_podcasts chunked replace (>900 deletes) + case-insensitive alphabetical ordering
                val bulkPods = (1..950).map { i ->
                    SubscribedPodcastEntity(
                        uuid = "pod-$i",
                        title = "Podcast %04d".format(i),
                        author = "Author $i",
                        thumbnailUrl = "https://cdn.example.com/$i.jpg",
                        syncedAtMs = 4_000L,
                    )
                }
                store.replaceSubscribedPodcasts(bulkPods)
                assertEquals(950, store.getSubscribedPodcasts().size)

                store.replaceSubscribedPodcasts(
                    listOf(
                        SubscribedPodcastEntity("pod-b", "beta show", "B", syncedAtMs = 5_000L),
                        SubscribedPodcastEntity("pod-a", "Alpha Show", "A", syncedAtMs = 5_000L),
                    ),
                )
                assertEquals(listOf("pod-a", "pod-b"), store.getSubscribedPodcasts().map { it.uuid })

                // Re-replacing identical podcasts with newer syncedAtMs is a no-op preserving original syncedAtMs
                store.replaceSubscribedPodcasts(
                    listOf(
                        SubscribedPodcastEntity("pod-a", "Alpha Show", "A", syncedAtMs = 99_000L),
                        SubscribedPodcastEntity("pod-b", "beta show", "B", syncedAtMs = 99_000L),
                    ),
                )
                val afterNoOp = store.getSubscribedPodcasts()
                assertEquals(listOf("pod-a", "pod-b"), afterNoOp.map { it.uuid })
                assertEquals(listOf(5_000L, 5_000L), afterNoOp.map { it.syncedAtMs })

                // clearAllUserData wipes subscribed_podcasts too
                store.clearAllUserData()
                assertTrue(store.getSubscribedPodcasts().isEmpty())
            } finally {
                db.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun `PodcastsDatabase MIGRATION_4_5 preserves v4 data and supports catalog, episode, SWR diff, backfill keyset, 10k cap, prune, and wipe`() =
        runBlocking {
            val dbFile = File(tempDir, "podcasts_v4.db")
            // 1. Create authentic v4 SQLite schema and seed all 6 v4 tables
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE `queued_episodes` (
                            `uuid` TEXT NOT NULL,
                            `queuePosition` INTEGER NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `podcastTitle` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `enclosureUrl` TEXT NOT NULL,
                            `publishedIso` TEXT NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playedUpToMs` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `localModifiedAtMs` INTEGER NOT NULL,
                            `downloadStatus` TEXT NOT NULL,
                            `downloadProgressPct` INTEGER NOT NULL,
                            `localAudioPath` TEXT,
                            `artworkUrl` TEXT,
                            PRIMARY KEY(`uuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute("CREATE INDEX `index_queued_episodes_queuePosition` ON `queued_episodes` (`queuePosition`)")
                    st.execute(
                        """
                        CREATE TABLE `episode_show_notes` (
                            `episodeUuid` TEXT NOT NULL,
                            `html` TEXT NOT NULL,
                            `fetchedAtMs` INTEGER NOT NULL,
                            PRIMARY KEY(`episodeUuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        CREATE TABLE `sync_outbox` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `type` TEXT NOT NULL,
                            `episodeUuid` TEXT NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `title` TEXT,
                            `enclosureUrl` TEXT,
                            `publishedIso` TEXT,
                            `positionSec` INTEGER NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `clientModifiedMs` INTEGER NOT NULL,
                            `payloadJson` TEXT
                        )
                        """.trimIndent(),
                    )
                    st.execute("CREATE INDEX `index_sync_outbox_episodeUuid` ON `sync_outbox` (`episodeUuid`)")
                    st.execute("CREATE INDEX `index_sync_outbox_clientModifiedMs` ON `sync_outbox` (`clientModifiedMs`)")
                    st.execute(
                        """
                        CREATE TABLE `episode_chapters` (
                            `episodeUuid` TEXT NOT NULL,
                            `chapterIndex` INTEGER NOT NULL,
                            `startTimeMs` INTEGER NOT NULL,
                            `endTimeMs` INTEGER,
                            `title` TEXT NOT NULL,
                            `url` TEXT,
                            `source` TEXT NOT NULL,
                            PRIMARY KEY(`episodeUuid`, `chapterIndex`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        CREATE TABLE `feed_episodes` (
                            `uuid` TEXT NOT NULL,
                            `podcastUuid` TEXT NOT NULL,
                            `podcastTitle` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `enclosureUrl` TEXT NOT NULL,
                            `publishedIso` TEXT NOT NULL,
                            `publishedEpochMs` INTEGER NOT NULL,
                            `durationSec` INTEGER NOT NULL,
                            `playedUpToMs` INTEGER NOT NULL,
                            `playingStatus` INTEGER NOT NULL,
                            `isArchived` INTEGER NOT NULL,
                            `artworkUrl` TEXT,
                            PRIMARY KEY(`uuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute("CREATE INDEX `index_feed_episodes_publishedEpochMs_uuid` ON `feed_episodes` (`publishedEpochMs`, `uuid`)")
                    st.execute(
                        """
                        CREATE TABLE `subscribed_podcasts` (
                            `uuid` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `author` TEXT NOT NULL,
                            `thumbnailUrl` TEXT,
                            `syncedAtMs` INTEGER NOT NULL,
                            PRIMARY KEY(`uuid`)
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        INSERT INTO `queued_episodes` VALUES (
                            'ep-q1', 0, 'pod-1', 'Show 1', 'Ep Q1',
                            'https://cdn/q1.mp3', '2026-12-01T10:00:00Z',
                            1800, 120000, 2, 1000, 'DOWNLOADED', 100, '/tmp/q1.audio', NULL
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        INSERT INTO `feed_episodes` VALUES (
                            'ep-f1', 'pod-1', 'Show 1', 'Ep F1',
                            'https://cdn/f1.mp3', '2026-12-02T10:00:00Z',
                            1764669600000, 1500, 0, 1, 0, NULL
                        )
                        """.trimIndent(),
                    )
                    st.execute("INSERT INTO `subscribed_podcasts` VALUES ('pod-1', 'Show 1', 'Host 1', NULL, 2000)")
                    st.execute("INSERT INTO `episode_show_notes` VALUES ('ep-q1', '<p>Notes</p>', 3000)")
                    st.execute("INSERT INTO `episode_chapters` VALUES ('ep-q1', 0, 0, 60000, 'Intro', NULL, 'EMBEDDED_ID3')")
                    st.execute(
                        """
                        INSERT INTO `sync_outbox` (`type`, `episodeUuid`, `podcastUuid`, `title`, `enclosureUrl`, `publishedIso`, `positionSec`, `durationSec`, `playingStatus`, `clientModifiedMs`, `payloadJson`)
                        VALUES ('EPISODE_PROGRESS', 'ep-q1', 'pod-1', 'Ep Q1', 'https://cdn/q1.mp3', '2026-12-01T10:00:00Z', 120, 1800, 2, 4000, NULL)
                        """.trimIndent(),
                    )
                    st.execute("PRAGMA user_version = 4")
                }
            }

            // 2. Open PodcastsDatabase v5 STRICTLY with MIGRATION_4_5 (no destructive fallback!)
            val executor = Executors.newSingleThreadExecutor()
            val db = Room.databaseBuilder(
                JdbcTestContext("com.epod.podcasts.test"),
                PodcastsDatabase::class.java,
                dbFile.absolutePath,
            )
                .openHelperFactory(JdbcSupportSQLiteOpenHelperFactory(dbFile))
                .addMigrations(PodcastsDatabase.MIGRATION_4_5)
                .setQueryExecutor(executor)
                .setTransactionExecutor(executor)
                .allowMainThreadQueries()
                .build()

            try {
                val store = RoomPodcastLocalStore(db)
                // Existing v4 rows survive intact
                assertEquals(listOf("ep-q1"), store.getQueue().map { it.uuid })
                assertEquals(listOf("ep-f1"), store.getFeed().map { it.uuid })
                assertEquals(listOf("pod-1"), store.getSubscribedPodcasts().map { it.uuid })
                assertEquals("<p>Notes</p>", store.getShowNotes("ep-q1"))
                assertEquals(1, store.getChapters("ep-q1").size)
                assertEquals(1, store.getOutboxEntries().size)

                // 3. replacePodcastCatalog + user-state preservation on neutral CDN re-replace
                store.replacePodcastCatalog(
                    catalog = PodcastCatalogEntity(
                        podcastUuid = "pod-1",
                        title = "Show 1",
                        author = "Host 1",
                        description = "Desc",
                        catalogEtag = "\"etag-1\"",
                        catalogLastModified = "Mon, 01 Dec 2026 00:00:00 GMT",
                        catalogFetchedAtMs = 10_000L,
                        userStateFetchedAtMs = 11_000L,
                    ),
                    episodes = listOf(
                        PodcastEpisodeEntity(
                            uuid = "ep-q1",
                            podcastUuid = "pod-1",
                            title = "Ep Q1",
                            publishedEpochMs = 2000L,
                            durationSec = 1800L,
                            playedUpToMs = 450_000L,
                            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                            isArchived = true,
                            isStarred = true,
                        ),
                        PodcastEpisodeEntity(
                            uuid = "ep-old",
                            podcastUuid = "pod-1",
                            title = "Ep Old",
                            publishedEpochMs = 1000L,
                            durationSec = 900L,
                        ),
                    ),
                )
                // Neutral CDN re-replace (0L userStateFetchedAtMs, default user fields, durationSec=0) preserves user state + positive duration + userStateFetchedAtMs
                store.replacePodcastCatalog(
                    catalog = PodcastCatalogEntity(
                        podcastUuid = "pod-1",
                        title = "Show 1 Updated",
                        author = "Host 1",
                        description = "New Desc",
                        catalogEtag = "\"etag-2\"",
                        catalogFetchedAtMs = 20_000L,
                        userStateFetchedAtMs = 0L,
                    ),
                    episodes = listOf(
                        PodcastEpisodeEntity(
                            uuid = "ep-q1",
                            podcastUuid = "pod-1",
                            title = "Ep Q1 Renamed",
                            publishedEpochMs = 2000L,
                            durationSec = 0L,
                        ),
                        PodcastEpisodeEntity(
                            uuid = "ep-old",
                            podcastUuid = "pod-1",
                            title = "Ep Old",
                            publishedEpochMs = 1000L,
                            durationSec = 900L,
                        ),
                    ),
                )
                val catAfterReplace = store.getPodcastCatalog("pod-1")!!
                assertEquals("Show 1 Updated", catAfterReplace.title)
                assertEquals(11_000L, catAfterReplace.userStateFetchedAtMs)
                val epQ1After = store.getPodcastEpisodes("pod-1").first { it.uuid == "ep-q1" }
                assertEquals("Ep Q1 Renamed", epQ1After.title)
                assertEquals(1800L, epQ1After.durationSec)
                assertEquals(450_000L, epQ1After.playedUpToMs)
                assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, epQ1After.playingStatus)
                assertTrue(epQ1After.isArchived)
                assertTrue(epQ1After.isStarred)

                // 4. applyUserPodcastEpisodeStates diffs and returns true only when changed
                val changed1 = store.applyUserPodcastEpisodeStates(
                    podcastUuid = "pod-1",
                    statesByUuid = mapOf(
                        "ep-old" to UserPodcastEpisodeDto(
                            uuid = "ep-old",
                            duration = 900.0,
                            playedUpTo = 900.0,
                            playingStatus = EpisodePlayingStatus.COMPLETED.code,
                            isDeleted = false,
                            starred = true,
                        ),
                    ),
                    fetchedAtMs = 30_000L,
                )
                assertTrue(changed1)
                assertEquals(30_000L, store.getPodcastCatalog("pod-1")!!.userStateFetchedAtMs)
                val changed2 = store.applyUserPodcastEpisodeStates(
                    podcastUuid = "pod-1",
                    statesByUuid = mapOf(
                        "ep-old" to UserPodcastEpisodeDto(
                            uuid = "ep-old",
                            duration = 900.0,
                            playedUpTo = 900.0,
                            playingStatus = EpisodePlayingStatus.COMPLETED.code,
                            isDeleted = false,
                            starred = true,
                        ),
                    ),
                    fetchedAtMs = 35_000L,
                )
                assertFalse("Identical user state must return false", changed2)
                assertEquals(35_000L, store.getPodcastCatalog("pod-1")!!.userStateFetchedAtMs)

                // 5. upsertFeedReleasesIntoCachedCatalogs marks cached show dirty, inserts missing ep, syncs playback, skips uncached shows
                val affected = store.upsertFeedReleasesIntoCachedCatalogs(
                    listOf(
                        FeedEpisodeEntity(
                            uuid = "ep-new-from-feed",
                            podcastUuid = "pod-1",
                            title = "Brand New",
                            publishedEpochMs = 5000L,
                            durationSec = 600L,
                        ),
                        FeedEpisodeEntity(
                            uuid = "ep-uncached-show",
                            podcastUuid = "pod-never-cached",
                            title = "Ignored",
                            publishedEpochMs = 6000L,
                        ),
                    ),
                )
                assertEquals(setOf("pod-1"), affected)
                val dirtyCat = store.getPodcastCatalog("pod-1")!!
                assertTrue(dirtyCat.isDirty)
                assertEquals(5000L, dirtyCat.latestEpisodeEpochMs)
                assertNull(store.getPodcastCatalog("pod-never-cached"))
                assertTrue(store.getPodcastEpisodes("pod-1").any { it.uuid == "ep-new-from-feed" })

                // 6. touchPodcastCatalogChecked clears isDirty, updates timestamp, preserves existing non-null header when null passed
                store.touchPodcastCatalogChecked(
                    podcastUuid = "pod-1",
                    fetchedAtMs = 40_000L,
                    etag = null,
                    lastModified = "Tue, 02 Dec 2026 00:00:00 GMT",
                )
                val touchedCat = store.getPodcastCatalog("pod-1")!!
                assertFalse(touchedCat.isDirty)
                assertEquals(40_000L, touchedCat.catalogFetchedAtMs)
                assertEquals("\"etag-2\"", touchedCat.catalogEtag)
                assertEquals("Tue, 02 Dec 2026 00:00:00 GMT", touchedCat.catalogLastModified)

                // 7. recordPlaybackProgressTransaction updates podcast_episodes atomically too
                store.recordPlaybackProgressTransaction(
                    uuid = "ep-q1",
                    positionMs = 700_000L,
                    durationMs = 1_800_000L,
                    modifiedAtMs = 45_000L,
                )
                assertEquals(700_000L, store.getPodcastEpisodes("pod-1").first { it.uuid == "ep-q1" }.playedUpToMs)

                // 8. Keyset pagination getBackfillEpisodesPage with tie-breaking (publishedEpochMs DESC, uuid ASC)
                store.replacePodcastCatalog(
                    catalog = PodcastCatalogEntity(podcastUuid = "pod-2", title = "Show 2", catalogFetchedAtMs = 40_000L),
                    episodes = listOf(
                        PodcastEpisodeEntity(uuid = "ep-tie-a", podcastUuid = "pod-2", publishedEpochMs = 2000L),
                        PodcastEpisodeEntity(uuid = "ep-tie-z", podcastUuid = "pod-2", publishedEpochMs = 2000L),
                    ),
                )
                val page1 = store.getBackfillEpisodesPage(beforeEpochMs = null, beforeUuid = null, limit = 3)
                assertEquals(listOf("ep-new-from-feed", "ep-q1", "ep-tie-a"), page1.map { it.uuid })
                val page2 = store.getBackfillEpisodesPage(
                    beforeEpochMs = page1.last().publishedEpochMs,
                    beforeUuid = page1.last().uuid,
                    limit = 3,
                )
                assertEquals(listOf("ep-tie-z", "ep-old"), page2.map { it.uuid })

                // 9. Hard 10,000-episode sanity ceiling per show (keeps newest 10,000)
                val hugeEpisodes = (1..10_050).map { i ->
                    PodcastEpisodeEntity(
                        uuid = "ep-huge-%05d".format(i),
                        podcastUuid = "pod-huge",
                        title = "Huge $i",
                        publishedEpochMs = i.toLong() * 1_000L,
                    )
                }
                store.replacePodcastCatalog(
                    catalog = PodcastCatalogEntity(podcastUuid = "pod-huge", title = "Huge Show", catalogFetchedAtMs = 50_000L),
                    episodes = hugeEpisodes,
                )
                val persistedHuge = store.getPodcastEpisodes("pod-huge")
                assertEquals(MAX_PERSISTED_EPISODES_PER_SHOW, persistedHuge.size)
                assertEquals("ep-huge-10050", persistedHuge.first().uuid)
                assertEquals("ep-huge-00051", persistedHuge.last().uuid)

                // 10. Artwork cache meta CRUD + pruneOrphanedPodcastCatalogs + clearAllUserData
                store.upsertArtworkCacheMeta(ArtworkCacheMetaEntity("pod-1", etag = "\"a1\"", checkedAtMs = 50_000L))
                store.upsertArtworkCacheMeta(ArtworkCacheMetaEntity("pod-2", etag = "\"a2\"", checkedAtMs = 50_000L))
                assertNotNull(store.getArtworkCacheMeta("pod-1"))

                store.pruneOrphanedPodcastCatalogs(setOf("pod-1"))
                assertNotNull(store.getPodcastCatalog("pod-1"))
                assertNull(store.getPodcastCatalog("pod-2"))
                assertNull(store.getPodcastCatalog("pod-huge"))
                assertTrue(store.getPodcastEpisodes("pod-2").isEmpty())
                assertTrue(store.getPodcastEpisodes("pod-huge").isEmpty())
                assertNotNull(store.getArtworkCacheMeta("pod-1"))
                assertNull(store.getArtworkCacheMeta("pod-2"))

                store.clearAllUserData()
                assertTrue(store.getAllPodcastCatalogs().isEmpty())
                assertTrue(store.getPodcastEpisodes("pod-1").isEmpty())
                assertNull(store.getArtworkCacheMeta("pod-1"))
            } finally {
                db.close()
                executor.shutdownNow()
            }
        }
}
