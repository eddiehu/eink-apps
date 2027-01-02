package com.epod.podcasts.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface QueuedEpisodeDao {
    @Query("SELECT * FROM queued_episodes ORDER BY queuePosition ASC")
    fun observeQueue(): Flow<List<QueuedEpisodeEntity>>

    @Query("SELECT * FROM queued_episodes ORDER BY queuePosition ASC")
    suspend fun getQueue(): List<QueuedEpisodeEntity>

    @Query("SELECT * FROM queued_episodes WHERE uuid = :uuid LIMIT 1")
    suspend fun getByUuid(uuid: String): QueuedEpisodeEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(episodes: List<QueuedEpisodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(episode: QueuedEpisodeEntity)

    @Query("DELETE FROM queued_episodes WHERE uuid IN (:uuids)")
    suspend fun deleteByUuids(uuids: List<String>)

    @Query("DELETE FROM queued_episodes")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceQueueAtomically(episodes: List<QueuedEpisodeEntity>) {
        val normalized = episodes.mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
        val existing = getQueue()
        if (existing == normalized) {
            return
        }
        if (normalized.isEmpty()) {
            clearAll()
        } else {
            val keepSet = normalized.mapTo(HashSet(normalized.size)) { it.uuid }
            val removed = existing.map { it.uuid }.filter { it !in keepSet }
            for (chunk in removed.chunked(SQLITE_MAX_BIND_PARAMS)) {
                deleteByUuids(chunk)
            }
            upsertAll(normalized)
        }
    }

    @Query(
        """
        UPDATE queued_episodes
        SET playedUpToMs = :playedUpToMs,
            durationSec = CASE WHEN :durationSec > 0 THEN :durationSec ELSE durationSec END,
            playingStatus = :playingStatus,
            localModifiedAtMs = :modifiedAtMs
        WHERE uuid = :uuid
        """,
    )
    suspend fun updatePlaybackProgress(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
        modifiedAtMs: Long,
    )

    @Query(
        """
        UPDATE queued_episodes
        SET downloadStatus = :status,
            downloadProgressPct = :progressPct,
            localAudioPath = :localAudioPath
        WHERE uuid = :uuid
        """,
    )
    suspend fun updateDownloadState(
        uuid: String,
        status: DownloadStatus,
        progressPct: Int,
        localAudioPath: String?,
    )
}

@Dao
interface SyncOutboxDao {
    @Query("SELECT * FROM sync_outbox ORDER BY clientModifiedMs ASC, id ASC")
    suspend fun getAllOrdered(): List<SyncOutboxEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: SyncOutboxEntity): Long

    @Query("DELETE FROM sync_outbox WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM sync_outbox WHERE episodeUuid = :episodeUuid AND type IN (:types)")
    suspend fun deleteByEpisodeAndTypes(episodeUuid: String, types: List<OutboxActionType>)

    @Query("DELETE FROM sync_outbox WHERE type IN (:types)")
    suspend fun deleteByTypes(types: List<OutboxActionType>)

    @Query("DELETE FROM sync_outbox")
    suspend fun clearAll()
}

@Dao
interface ChapterDao {
    @Query("SELECT * FROM episode_chapters WHERE episodeUuid = :episodeUuid ORDER BY chapterIndex ASC")
    fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM episode_chapters WHERE episodeUuid = :episodeUuid ORDER BY chapterIndex ASC")
    suspend fun getChapters(episodeUuid: String): List<ChapterEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(chapters: List<ChapterEntity>)

    @Query("SELECT DISTINCT episodeUuid FROM episode_chapters")
    suspend fun getDistinctEpisodeUuids(): List<String>

    @Query("DELETE FROM episode_chapters WHERE episodeUuid = :episodeUuid")
    suspend fun deleteForEpisode(episodeUuid: String)

    @Query("DELETE FROM episode_chapters WHERE episodeUuid IN (:uuids)")
    suspend fun deleteByEpisodeUuids(uuids: List<String>)

    @Query("DELETE FROM episode_chapters")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>) {
        deleteForEpisode(episodeUuid)
        if (chapters.isNotEmpty()) {
            insertAll(chapters)
        }
    }
}

@Dao
interface EpisodeShowNotesDao {
    @Query("SELECT * FROM episode_show_notes WHERE episodeUuid = :episodeUuid LIMIT 1")
    suspend fun getByEpisodeUuid(episodeUuid: String): EpisodeShowNotesEntity?

    @Query("SELECT episodeUuid FROM episode_show_notes")
    suspend fun getAllEpisodeUuids(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<EpisodeShowNotesEntity>)

    @Query("DELETE FROM episode_show_notes WHERE episodeUuid IN (:uuids)")
    suspend fun deleteByEpisodeUuids(uuids: List<String>)

    @Query("DELETE FROM episode_show_notes")
    suspend fun clearAll()
}

@Dao
interface FeedEpisodeDao {
    @Query("SELECT * FROM feed_episodes ORDER BY publishedEpochMs DESC, uuid ASC")
    fun observeFeed(): Flow<List<FeedEpisodeEntity>>

    @Query("SELECT * FROM feed_episodes ORDER BY publishedEpochMs DESC, uuid ASC")
    suspend fun getFeed(): List<FeedEpisodeEntity>

    @Query("SELECT * FROM feed_episodes WHERE uuid = :uuid LIMIT 1")
    suspend fun getByUuid(uuid: String): FeedEpisodeEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(episodes: List<FeedEpisodeEntity>)

    @Query("DELETE FROM feed_episodes WHERE uuid IN (:uuids)")
    suspend fun deleteByUuids(uuids: List<String>)

    @Query("DELETE FROM feed_episodes")
    suspend fun clearAll()

    @Query(
        """
        UPDATE feed_episodes
        SET playedUpToMs = :playedUpToMs,
            durationSec = CASE WHEN :durationSec > 0 THEN :durationSec ELSE durationSec END,
            playingStatus = :playingStatus
        WHERE uuid = :uuid
        """,
    )
    suspend fun updatePlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    )

    @Transaction
    suspend fun replaceFeedAtomically(episodes: List<FeedEpisodeEntity>) {
        val sorted = episodes
            .distinctBy { it.uuid }
            .sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
        val existing = getFeed()
        if (existing == sorted) return
        if (sorted.isEmpty()) {
            clearAll()
        } else {
            val keepSet = sorted.mapTo(HashSet(sorted.size)) { it.uuid }
            val removed = existing.map { it.uuid }.filter { it !in keepSet }
            for (chunk in removed.chunked(SQLITE_MAX_BIND_PARAMS)) {
                deleteByUuids(chunk)
            }
            upsertAll(sorted)
        }
    }
}

@Dao
interface SubscribedPodcastDao {
    @Query("SELECT * FROM subscribed_podcasts ORDER BY title COLLATE NOCASE ASC, uuid ASC")
    fun observeAll(): Flow<List<SubscribedPodcastEntity>>

    @Query("SELECT * FROM subscribed_podcasts ORDER BY title COLLATE NOCASE ASC, uuid ASC")
    suspend fun getAll(): List<SubscribedPodcastEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(podcasts: List<SubscribedPodcastEntity>)

    @Query("DELETE FROM subscribed_podcasts WHERE uuid IN (:uuids)")
    suspend fun deleteByUuids(uuids: List<String>)

    @Query("DELETE FROM subscribed_podcasts")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAllAtomically(podcasts: List<SubscribedPodcastEntity>) {
        val normalized = podcasts
            .filter { it.uuid.isNotBlank() }
            .distinctBy { it.uuid }
            .sortedWith(compareBy<SubscribedPodcastEntity>({ it.title.lowercase() }, { it.uuid }))
        val existing = getAll()
        if (existing.size == normalized.size) {
            val existingByUuid = HashMap<String, SubscribedPodcastEntity>((existing.size * 2).coerceAtLeast(8))
            for (item in existing) {
                existingByUuid[item.uuid] = item
            }
            val unchanged = normalized.all { next ->
                val prev = existingByUuid[next.uuid]
                prev != null &&
                    prev.title == next.title &&
                    prev.author == next.author &&
                    prev.thumbnailUrl == next.thumbnailUrl
            }
            if (unchanged) return
        }
        if (normalized.isEmpty()) {
            clearAll()
        } else {
            val keepSet = normalized.mapTo(HashSet(normalized.size)) { it.uuid }
            val removed = existing.map { it.uuid }.filter { it !in keepSet }
            for (chunk in removed.chunked(SQLITE_MAX_BIND_PARAMS)) {
                deleteByUuids(chunk)
            }
            upsertAll(normalized)
        }
    }
}

@Dao
interface PodcastCatalogDao {
    @Query("SELECT * FROM podcast_catalogs WHERE podcastUuid = :podcastUuid LIMIT 1")
    suspend fun getByUuid(podcastUuid: String): PodcastCatalogEntity?

    @Query("SELECT * FROM podcast_catalogs")
    suspend fun getAll(): List<PodcastCatalogEntity>

    @Query("SELECT podcastUuid FROM podcast_catalogs")
    suspend fun getAllPodcastUuids(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(catalog: PodcastCatalogEntity)

    @Query(
        """
        UPDATE podcast_catalogs
        SET catalogFetchedAtMs = :fetchedAtMs,
            catalogEtag = COALESCE(:etag, catalogEtag),
            catalogLastModified = COALESCE(:lastModified, catalogLastModified),
            isDirty = 0
        WHERE podcastUuid = :podcastUuid
        """,
    )
    suspend fun touchChecked(
        podcastUuid: String,
        fetchedAtMs: Long,
        etag: String?,
        lastModified: String?,
    )

    @Query("UPDATE podcast_catalogs SET userStateFetchedAtMs = :fetchedAtMs WHERE podcastUuid = :podcastUuid")
    suspend fun updateUserStateFetchedAt(podcastUuid: String, fetchedAtMs: Long)

    @Query(
        """
        UPDATE podcast_catalogs
        SET latestEpisodeEpochMs = CASE WHEN :latestEpisodeEpochMs > latestEpisodeEpochMs THEN :latestEpisodeEpochMs ELSE latestEpisodeEpochMs END,
            isDirty = 1
        WHERE podcastUuid = :podcastUuid
        """,
    )
    suspend fun markDirtyAndBumpLatest(podcastUuid: String, latestEpisodeEpochMs: Long)

    @Query("DELETE FROM podcast_catalogs WHERE podcastUuid IN (:podcastUuids)")
    suspend fun deleteByPodcastUuids(podcastUuids: List<String>)

    @Query("DELETE FROM podcast_catalogs")
    suspend fun clearAll()
}

@Dao
interface PodcastEpisodeDao {
    @Query("SELECT * FROM podcast_episodes WHERE podcastUuid = :podcastUuid ORDER BY publishedEpochMs DESC, uuid ASC")
    suspend fun getByPodcastUuid(podcastUuid: String): List<PodcastEpisodeEntity>

    @Query("SELECT * FROM podcast_episodes WHERE uuid = :uuid LIMIT 1")
    suspend fun getByUuid(uuid: String): PodcastEpisodeEntity?

    @Query("SELECT DISTINCT podcastUuid FROM podcast_episodes")
    suspend fun getDistinctPodcastUuids(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(episodes: List<PodcastEpisodeEntity>)

    @Query("DELETE FROM podcast_episodes WHERE uuid IN (:uuids)")
    suspend fun deleteByUuids(uuids: List<String>)

    @Query("DELETE FROM podcast_episodes WHERE podcastUuid IN (:podcastUuids)")
    suspend fun deleteByPodcastUuids(podcastUuids: List<String>)

    @Query("DELETE FROM podcast_episodes WHERE podcastUuid = :podcastUuid")
    suspend fun deleteForPodcast(podcastUuid: String)

    @Query("DELETE FROM podcast_episodes")
    suspend fun clearAll()

    @Query(
        """
        UPDATE podcast_episodes
        SET playedUpToMs = :playedUpToMs,
            durationSec = CASE WHEN :durationSec > 0 THEN :durationSec ELSE durationSec END,
            playingStatus = :playingStatus
        WHERE uuid = :uuid
        """,
    )
    suspend fun updatePlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    )

    @Query(
        """
        SELECT * FROM podcast_episodes
        ORDER BY publishedEpochMs DESC, uuid ASC
        LIMIT :limit
        """,
    )
    suspend fun getBackfillFirstPage(limit: Int): List<PodcastEpisodeEntity>

    @Query(
        """
        SELECT * FROM podcast_episodes
        WHERE publishedEpochMs < :beforeEpochMs
           OR (publishedEpochMs = :beforeEpochMs AND uuid > :beforeUuid)
        ORDER BY publishedEpochMs DESC, uuid ASC
        LIMIT :limit
        """,
    )
    suspend fun getBackfillPageAfter(
        beforeEpochMs: Long,
        beforeUuid: String,
        limit: Int,
    ): List<PodcastEpisodeEntity>
}

@Dao
interface ArtworkCacheMetaDao {
    @Query("SELECT * FROM artwork_cache_meta WHERE podcastUuid = :podcastUuid LIMIT 1")
    suspend fun getByUuid(podcastUuid: String): ArtworkCacheMetaEntity?

    @Query("SELECT podcastUuid FROM artwork_cache_meta")
    suspend fun getAllPodcastUuids(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(meta: ArtworkCacheMetaEntity)

    @Query("DELETE FROM artwork_cache_meta WHERE podcastUuid IN (:podcastUuids)")
    suspend fun deleteByPodcastUuids(podcastUuids: List<String>)

    @Query("DELETE FROM artwork_cache_meta")
    suspend fun clearAll()
}

internal const val SQLITE_MAX_BIND_PARAMS = 900

@Database(
    entities = [
        QueuedEpisodeEntity::class,
        EpisodeShowNotesEntity::class,
        SyncOutboxEntity::class,
        ChapterEntity::class,
        FeedEpisodeEntity::class,
        SubscribedPodcastEntity::class,
        PodcastCatalogEntity::class,
        PodcastEpisodeEntity::class,
        ArtworkCacheMetaEntity::class,
    ],
    version = 5,
    exportSchema = false,
)
@TypeConverters(PodcastsTypeConverters::class)
abstract class PodcastsDatabase : RoomDatabase() {
    abstract fun queuedEpisodeDao(): QueuedEpisodeDao
    abstract fun syncOutboxDao(): SyncOutboxDao
    abstract fun chapterDao(): ChapterDao
    abstract fun episodeShowNotesDao(): EpisodeShowNotesDao
    abstract fun feedEpisodeDao(): FeedEpisodeDao
    abstract fun subscribedPodcastDao(): SubscribedPodcastDao
    abstract fun podcastCatalogDao(): PodcastCatalogDao
    abstract fun podcastEpisodeDao(): PodcastEpisodeDao
    abstract fun artworkCacheMetaDao(): ArtworkCacheMetaDao

    companion object {
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feed_episodes` (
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
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_feed_episodes_publishedEpochMs_uuid` ON `feed_episodes` (`publishedEpochMs`, `uuid`)",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `subscribed_podcasts` (
                        `uuid` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `author` TEXT NOT NULL,
                        `thumbnailUrl` TEXT,
                        `syncedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`uuid`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("ALTER TABLE `sync_outbox` ADD COLUMN `payloadJson` TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `podcast_catalogs` (
                        `podcastUuid` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `author` TEXT NOT NULL,
                        `description` TEXT NOT NULL,
                        `artworkUrl` TEXT,
                        `latestEpisodeEpochMs` INTEGER NOT NULL,
                        `catalogEtag` TEXT,
                        `catalogLastModified` TEXT,
                        `catalogFetchedAtMs` INTEGER NOT NULL,
                        `userStateFetchedAtMs` INTEGER NOT NULL,
                        `isDirty` INTEGER NOT NULL,
                        PRIMARY KEY(`podcastUuid`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `podcast_episodes` (
                        `uuid` TEXT NOT NULL,
                        `podcastUuid` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `enclosureUrl` TEXT NOT NULL,
                        `publishedIso` TEXT NOT NULL,
                        `publishedEpochMs` INTEGER NOT NULL,
                        `durationSec` INTEGER NOT NULL,
                        `playedUpToMs` INTEGER NOT NULL,
                        `playingStatus` INTEGER NOT NULL,
                        `isArchived` INTEGER NOT NULL,
                        `isStarred` INTEGER NOT NULL,
                        PRIMARY KEY(`uuid`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_podcast_episodes_podcastUuid_publishedEpochMs_uuid` ON `podcast_episodes` (`podcastUuid`, `publishedEpochMs`, `uuid`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_podcast_episodes_publishedEpochMs_uuid` ON `podcast_episodes` (`publishedEpochMs`, `uuid`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `artwork_cache_meta` (
                        `podcastUuid` TEXT NOT NULL,
                        `etag` TEXT,
                        `lastModified` TEXT,
                        `checkedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`podcastUuid`)
                    )
                    """.trimIndent(),
                )
            }
        }

        fun build(context: Context): PodcastsDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                PodcastsDatabase::class.java,
                "epod_podcasts.db",
            )
                .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
