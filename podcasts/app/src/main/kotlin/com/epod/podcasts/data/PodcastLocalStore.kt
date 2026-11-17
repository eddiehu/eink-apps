package com.epod.podcasts.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Clean persistence facade backed by Room SQLite in production (`RoomPodcastLocalStore`)
 * and `InMemoryPodcastLocalStore` in fast JVM unit tests.
 */
interface PodcastLocalStore {
    fun observeQueue(): Flow<List<QueuedEpisodeEntity>>
    suspend fun getQueue(): List<QueuedEpisodeEntity>
    suspend fun getEpisode(uuid: String): QueuedEpisodeEntity?
    suspend fun replaceQueue(episodes: List<QueuedEpisodeEntity>)
    suspend fun upsertEpisode(episode: QueuedEpisodeEntity)
    suspend fun updatePlaybackProgress(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
        modifiedAtMs: Long,
    )
    suspend fun updateDownloadState(
        uuid: String,
        status: DownloadStatus,
        progressPct: Int,
        localAudioPath: String?,
    )
    suspend fun updateShowNotes(uuid: String, html: String?)

    fun observeOutboxCount(): Flow<Int>
    suspend fun getOutboxEntries(): List<SyncOutboxEntity>
    suspend fun addOutboxEntry(entry: SyncOutboxEntity): Long
    suspend fun deleteOutboxEntries(ids: List<Long>)
    suspend fun deleteOutboxForEpisode(episodeUuid: String, types: List<OutboxActionType>)

    fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>>
    suspend fun getChapters(episodeUuid: String): List<ChapterEntity>
    suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>)

    suspend fun clearAllUserData()
}

class RoomPodcastLocalStore(
    private val database: PodcastsDatabase,
) : PodcastLocalStore {
    private val queueDao = database.queuedEpisodeDao()
    private val outboxDao = database.syncOutboxDao()
    private val chapterDao = database.chapterDao()

    override fun observeQueue(): Flow<List<QueuedEpisodeEntity>> = queueDao.observeQueue()

    override suspend fun getQueue(): List<QueuedEpisodeEntity> = queueDao.getQueue()

    override suspend fun getEpisode(uuid: String): QueuedEpisodeEntity? = queueDao.getByUuid(uuid)

    override suspend fun replaceQueue(episodes: List<QueuedEpisodeEntity>) {
        queueDao.replaceQueueAtomically(episodes)
    }

    override suspend fun upsertEpisode(episode: QueuedEpisodeEntity) {
        queueDao.upsert(episode)
    }

    override suspend fun updatePlaybackProgress(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
        modifiedAtMs: Long,
    ) {
        queueDao.updatePlaybackProgress(
            uuid = uuid,
            playedUpToMs = playedUpToMs,
            durationSec = durationSec,
            playingStatus = playingStatus,
            modifiedAtMs = modifiedAtMs,
        )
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

    override suspend fun updateShowNotes(uuid: String, html: String?) {
        queueDao.updateShowNotes(uuid, html)
    }

    override fun observeOutboxCount(): Flow<Int> = outboxDao.observeCount()

    override suspend fun getOutboxEntries(): List<SyncOutboxEntity> = outboxDao.getAllOrdered()

    override suspend fun addOutboxEntry(entry: SyncOutboxEntity): Long = outboxDao.insert(entry)

    override suspend fun deleteOutboxEntries(ids: List<Long>) {
        if (ids.isNotEmpty()) {
            outboxDao.deleteByIds(ids)
        }
    }

    override suspend fun deleteOutboxForEpisode(episodeUuid: String, types: List<OutboxActionType>) {
        if (types.isNotEmpty()) {
            outboxDao.deleteByEpisodeAndTypes(episodeUuid, types)
        }
    }

    override fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>> =
        chapterDao.observeChapters(episodeUuid)

    override suspend fun getChapters(episodeUuid: String): List<ChapterEntity> =
        chapterDao.getChapters(episodeUuid)

    override suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>) {
        chapterDao.replaceChapters(episodeUuid, chapters)
    }

    override suspend fun clearAllUserData() {
        queueDao.clearAll()
        outboxDao.clearAll()
        chapterDao.clearAll()
    }
}

class InMemoryPodcastLocalStore : PodcastLocalStore {
    private val mutex = Mutex()
    private val queueState = MutableStateFlow<List<QueuedEpisodeEntity>>(emptyList())
    private val outboxState = MutableStateFlow<List<SyncOutboxEntity>>(emptyList())
    private val chaptersState = MutableStateFlow<Map<String, List<ChapterEntity>>>(emptyMap())
    private var nextOutboxId = 1L

    override fun observeQueue(): Flow<List<QueuedEpisodeEntity>> = queueState

    override suspend fun getQueue(): List<QueuedEpisodeEntity> = mutex.withLock {
        queueState.value.sortedBy { it.queuePosition }
    }

    override suspend fun getEpisode(uuid: String): QueuedEpisodeEntity? = mutex.withLock {
        queueState.value.firstOrNull { it.uuid == uuid }
    }

    override suspend fun replaceQueue(episodes: List<QueuedEpisodeEntity>) = mutex.withLock {
        queueState.value = episodes.mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
    }

    override suspend fun upsertEpisode(episode: QueuedEpisodeEntity) = mutex.withLock {
        val current = queueState.value.toMutableList()
        val existingIdx = current.indexOfFirst { it.uuid == episode.uuid }
        if (existingIdx >= 0) {
            current[existingIdx] = episode
        } else {
            current.add(episode)
        }
        queueState.value = current.sortedBy { it.queuePosition }
    }

    override suspend fun updatePlaybackProgress(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
        modifiedAtMs: Long,
    ) = mutex.withLock {
        queueState.value = queueState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    playedUpToMs = playedUpToMs,
                    durationSec = if (durationSec > 0L) durationSec else ep.durationSec,
                    playingStatus = playingStatus,
                    localModifiedAtMs = modifiedAtMs,
                )
            } else {
                ep
            }
        }
    }

    override suspend fun updateDownloadState(
        uuid: String,
        status: DownloadStatus,
        progressPct: Int,
        localAudioPath: String?,
    ) = mutex.withLock {
        queueState.value = queueState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    downloadStatus = status,
                    downloadProgressPct = progressPct,
                    localAudioPath = localAudioPath,
                )
            } else {
                ep
            }
        }
    }

    override suspend fun updateShowNotes(uuid: String, html: String?) = mutex.withLock {
        queueState.value = queueState.value.map { ep ->
            if (ep.uuid == uuid) ep.copy(showNotesHtml = html) else ep
        }
    }

    override fun observeOutboxCount(): Flow<Int> = outboxState.map { it.size }

    override suspend fun getOutboxEntries(): List<SyncOutboxEntity> = mutex.withLock {
        outboxState.value.sortedWith(compareBy<SyncOutboxEntity> { it.clientModifiedMs }.thenBy { it.id })
    }

    override suspend fun addOutboxEntry(entry: SyncOutboxEntity): Long = mutex.withLock {
        val id = if (entry.id == 0L) nextOutboxId++ else entry.id
        val assigned = entry.copy(id = id)
        outboxState.value = (outboxState.value.filterNot { it.id == id } + assigned)
            .sortedWith(compareBy<SyncOutboxEntity> { it.clientModifiedMs }.thenBy { it.id })
        id
    }

    override suspend fun deleteOutboxEntries(ids: List<Long>) = mutex.withLock {
        val set = ids.toSet()
        outboxState.value = outboxState.value.filterNot { it.id in set }
    }

    override suspend fun deleteOutboxForEpisode(episodeUuid: String, types: List<OutboxActionType>) =
        mutex.withLock {
            val typeSet = types.toSet()
            outboxState.value = outboxState.value.filterNot {
                it.episodeUuid == episodeUuid && it.type in typeSet
            }
        }

    override fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>> =
        chaptersState.map { it[episodeUuid].orEmpty() }

    override suspend fun getChapters(episodeUuid: String): List<ChapterEntity> = mutex.withLock {
        chaptersState.value[episodeUuid].orEmpty()
    }

    override suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>) = mutex.withLock {
        val updated = chaptersState.value.toMutableMap()
        updated[episodeUuid] = chapters.sortedBy { it.chapterIndex }
        chaptersState.value = updated
    }

    override suspend fun clearAllUserData() = mutex.withLock {
        queueState.value = emptyList()
        outboxState.value = emptyList()
        chaptersState.value = emptyMap()
    }
}
