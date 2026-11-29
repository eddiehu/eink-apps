package com.epod.podcasts.data

import androidx.room.Room
import androidx.room.withTransaction
import com.epod.eink.testsqlite.JdbcSupportSQLiteOpenHelperFactory
import com.epod.eink.testsqlite.JdbcTestContext
import com.epod.podcasts.api.EpisodePlayingStatus
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PodcastsDatabaseSqliteTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("podcasts_sqlite_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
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
}
