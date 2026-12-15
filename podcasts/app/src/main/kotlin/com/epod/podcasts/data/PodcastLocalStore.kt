package com.epod.podcasts.data

import androidx.room.withTransaction
import com.epod.podcasts.api.EpisodePlayingStatus
import kotlinx.coroutines.flow.Flow

/**
 * Clean persistence facade backed by Room SQLite in production (`RoomPodcastLocalStore`)
 * and test doubles in JVM unit tests.
 */
interface PodcastLocalStore {
    suspend fun <T> withTransaction(block: suspend () -> T): T
    fun observeQueue(): Flow<List<QueuedEpisodeEntity>>
    suspend fun getQueue(): List<QueuedEpisodeEntity>
    suspend fun getEpisode(uuid: String): QueuedEpisodeEntity?
    suspend fun replaceQueue(episodes: List<QueuedEpisodeEntity>)
    suspend fun upsertEpisode(episode: QueuedEpisodeEntity)
    suspend fun recordPlaybackProgressTransaction(
        uuid: String,
        positionMs: Long,
        durationMs: Long,
        modifiedAtMs: Long,
    )
    suspend fun updateDownloadState(
        uuid: String,
        status: DownloadStatus,
        progressPct: Int,
        localAudioPath: String?,
    )

    suspend fun getShowNotes(episodeUuid: String): String?
    suspend fun saveShowNotes(notesByEpisodeUuid: Map<String, String>, fetchedAtMs: Long = System.currentTimeMillis())

    suspend fun getOutboxEntries(): List<SyncOutboxEntity>
    suspend fun addOutboxEntry(entry: SyncOutboxEntity): Long
    suspend fun deleteOutboxEntries(ids: List<Long>)
    suspend fun deleteOutboxForEpisode(episodeUuid: String, types: List<OutboxActionType>)
    suspend fun deleteOutboxByTypes(types: List<OutboxActionType>)

    fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>>
    suspend fun getChapters(episodeUuid: String): List<ChapterEntity>
    suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>)

    suspend fun pruneOrphanedMetadata(activeEpisodeUuids: Set<String>)
    suspend fun clearAllUserData()

    fun observeFeed(): Flow<List<FeedEpisodeEntity>>
    suspend fun getFeed(): List<FeedEpisodeEntity>
    suspend fun getFeedEpisode(uuid: String): FeedEpisodeEntity?
    suspend fun replaceFeed(episodes: List<FeedEpisodeEntity>)
    suspend fun updateFeedPlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    )

    fun observeSubscribedPodcasts(): Flow<List<SubscribedPodcastEntity>>
    suspend fun getSubscribedPodcasts(): List<SubscribedPodcastEntity>
    suspend fun replaceSubscribedPodcasts(podcasts: List<SubscribedPodcastEntity>)
}

class RoomPodcastLocalStore(
    private val database: PodcastsDatabase,
) : PodcastLocalStore {
    private val queueDao = database.queuedEpisodeDao()
    private val outboxDao = database.syncOutboxDao()
    private val chapterDao = database.chapterDao()
    private val showNotesDao = database.episodeShowNotesDao()
    private val feedDao = database.feedEpisodeDao()
    private val subscribedPodcastDao = database.subscribedPodcastDao()

    override suspend fun <T> withTransaction(block: suspend () -> T): T =
        database.withTransaction(block)

    override fun observeQueue(): Flow<List<QueuedEpisodeEntity>> = queueDao.observeQueue()

    override suspend fun getQueue(): List<QueuedEpisodeEntity> = queueDao.getQueue()

    override suspend fun getEpisode(uuid: String): QueuedEpisodeEntity? = queueDao.getByUuid(uuid)

    override suspend fun replaceQueue(episodes: List<QueuedEpisodeEntity>) {
        queueDao.replaceQueueAtomically(episodes)
    }

    override suspend fun upsertEpisode(episode: QueuedEpisodeEntity) {
        queueDao.upsert(episode)
    }

    override suspend fun recordPlaybackProgressTransaction(
        uuid: String,
        positionMs: Long,
        durationMs: Long,
        modifiedAtMs: Long,
    ) {
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        database.withTransaction {
            val existing = queueDao.getByUuid(uuid) ?: return@withTransaction
            val durationSec = if (durationMs > 0L) durationMs / 1000L else existing.durationSec
            val status = if (clampedPosMs > 0L) {
                EpisodePlayingStatus.IN_PROGRESS.code
            } else {
                existing.playingStatus
            }
            val isNoOpProgress = clampedPosMs == 0L &&
                existing.playedUpToMs == 0L &&
                existing.playingStatus == EpisodePlayingStatus.NOT_PLAYED.code &&
                durationSec == existing.durationSec
            if (isNoOpProgress) {
                return@withTransaction
            }
            queueDao.updatePlaybackProgress(
                uuid = uuid,
                playedUpToMs = clampedPosMs,
                durationSec = durationSec,
                playingStatus = status,
                modifiedAtMs = modifiedAtMs,
            )
            feedDao.updatePlaybackState(
                uuid = uuid,
                playedUpToMs = clampedPosMs,
                durationSec = durationSec,
                playingStatus = status,
            )
            outboxDao.deleteByEpisodeAndTypes(
                uuid,
                listOf(OutboxActionType.EPISODE_PROGRESS, OutboxActionType.EPISODE_MARK_UNPLAYED),
            )
            outboxDao.insert(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = uuid,
                    podcastUuid = existing.podcastUuid,
                    title = existing.title,
                    enclosureUrl = existing.enclosureUrl,
                    publishedIso = existing.publishedIso,
                    positionSec = clampedPosMs / 1000L,
                    durationSec = durationSec,
                    playingStatus = status,
                    clientModifiedMs = modifiedAtMs,
                ),
            )
        }
    }

    override suspend fun updateDownloadState(
        uuid: String,
        status: DownloadStatus,
        progressPct: Int,
        localAudioPath: String?,
    ) {
        queueDao.updateDownloadState(
            uuid = uuid,
            status = status,
            progressPct = progressPct,
            localAudioPath = localAudioPath,
        )
    }

    override suspend fun getShowNotes(episodeUuid: String): String? {
        return showNotesDao.getByEpisodeUuid(episodeUuid)?.html
    }

    override suspend fun saveShowNotes(notesByEpisodeUuid: Map<String, String>, fetchedAtMs: Long) {
        if (notesByEpisodeUuid.isEmpty()) return
        val entities = notesByEpisodeUuid.map { (uuid, html) ->
            EpisodeShowNotesEntity(
                episodeUuid = uuid,
                html = ShowNotesParser.capHtml(html),
                fetchedAtMs = fetchedAtMs,
            )
        }
        showNotesDao.upsertAll(entities)
    }

    override suspend fun getOutboxEntries(): List<SyncOutboxEntity> = outboxDao.getAllOrdered()

    override suspend fun addOutboxEntry(entry: SyncOutboxEntity): Long = outboxDao.insert(entry)

    override suspend fun deleteOutboxEntries(ids: List<Long>) {
        if (ids.isEmpty()) return
        database.withTransaction {
            for (chunk in ids.chunked(SQLITE_MAX_BIND_PARAMS)) {
                outboxDao.deleteByIds(chunk)
            }
        }
    }

    override suspend fun deleteOutboxForEpisode(episodeUuid: String, types: List<OutboxActionType>) {
        if (types.isNotEmpty()) {
            outboxDao.deleteByEpisodeAndTypes(episodeUuid, types)
        }
    }

    override suspend fun deleteOutboxByTypes(types: List<OutboxActionType>) {
        if (types.isNotEmpty()) {
            outboxDao.deleteByTypes(types)
        }
    }

    override fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>> =
        chapterDao.observeChapters(episodeUuid)

    override suspend fun getChapters(episodeUuid: String): List<ChapterEntity> =
        chapterDao.getChapters(episodeUuid)

    override suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>) {
        chapterDao.replaceChapters(episodeUuid, chapters)
    }

    override suspend fun pruneOrphanedMetadata(activeEpisodeUuids: Set<String>) {
        database.withTransaction {
            if (activeEpisodeUuids.isEmpty()) {
                chapterDao.clearAll()
                showNotesDao.clearAll()
            } else {
                val staleChapterUuids = chapterDao.getDistinctEpisodeUuids()
                    .filter { it !in activeEpisodeUuids }
                for (chunk in staleChapterUuids.chunked(SQLITE_MAX_BIND_PARAMS)) {
                    chapterDao.deleteByEpisodeUuids(chunk)
                }

                val staleShowNotesUuids = showNotesDao.getAllEpisodeUuids()
                    .filter { it !in activeEpisodeUuids }
                for (chunk in staleShowNotesUuids.chunked(SQLITE_MAX_BIND_PARAMS)) {
                    showNotesDao.deleteByEpisodeUuids(chunk)
                }
            }
        }
    }

    override suspend fun clearAllUserData() {
        database.withTransaction {
            queueDao.clearAll()
            outboxDao.clearAll()
            chapterDao.clearAll()
            showNotesDao.clearAll()
            feedDao.clearAll()
            subscribedPodcastDao.clearAll()
        }
    }

    override fun observeFeed(): Flow<List<FeedEpisodeEntity>> = feedDao.observeFeed()

    override suspend fun getFeed(): List<FeedEpisodeEntity> = feedDao.getFeed()

    override suspend fun getFeedEpisode(uuid: String): FeedEpisodeEntity? = feedDao.getByUuid(uuid)

    override suspend fun replaceFeed(episodes: List<FeedEpisodeEntity>) {
        feedDao.replaceFeedAtomically(episodes)
    }

    override suspend fun updateFeedPlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    ) {
        feedDao.updatePlaybackState(
            uuid = uuid,
            playedUpToMs = playedUpToMs,
            durationSec = durationSec,
            playingStatus = playingStatus,
        )
    }

    override fun observeSubscribedPodcasts(): Flow<List<SubscribedPodcastEntity>> =
        subscribedPodcastDao.observeAll()

    override suspend fun getSubscribedPodcasts(): List<SubscribedPodcastEntity> =
        subscribedPodcastDao.getAll()

    override suspend fun replaceSubscribedPodcasts(podcasts: List<SubscribedPodcastEntity>) {
        subscribedPodcastDao.replaceAllAtomically(podcasts)
    }
}
