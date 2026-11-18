package com.epod.podcasts.data

import androidx.room.withTransaction
import com.epod.podcasts.api.EpisodePlayingStatus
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

    fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>>
    suspend fun getChapters(episodeUuid: String): List<ChapterEntity>
    suspend fun replaceChapters(episodeUuid: String, chapters: List<ChapterEntity>)

    suspend fun pruneOrphanedMetadata(activeEpisodeUuids: Set<String>)
    suspend fun clearAllUserData()
}

class RoomPodcastLocalStore(
    private val database: PodcastsDatabase,
) : PodcastLocalStore {
    private val queueDao = database.queuedEpisodeDao()
    private val outboxDao = database.syncOutboxDao()
    private val chapterDao = database.chapterDao()
    private val showNotesDao = database.episodeShowNotesDao()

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
            queueDao.updatePlaybackProgress(
                uuid = uuid,
                playedUpToMs = clampedPosMs,
                durationSec = durationSec,
                playingStatus = status,
                modifiedAtMs = modifiedAtMs,
            )
            outboxDao.deleteByEpisodeAndTypes(uuid, listOf(OutboxActionType.EPISODE_PROGRESS))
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
                html = html,
                fetchedAtMs = fetchedAtMs,
            )
        }
        showNotesDao.upsertAll(entities)
    }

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

    override suspend fun pruneOrphanedMetadata(activeEpisodeUuids: Set<String>) {
        database.withTransaction {
            if (activeEpisodeUuids.isEmpty()) {
                chapterDao.clearAll()
                showNotesDao.clearAll()
            } else {
                val staleChapterUuids = chapterDao.getDistinctEpisodeUuids()
                    .filter { it !in activeEpisodeUuids }
                for (chunk in staleChapterUuids.chunked(MAX_SQL_BIND_VARS)) {
                    chapterDao.deleteByEpisodeUuids(chunk)
                }

                val staleShowNotesUuids = showNotesDao.getAllEpisodeUuids()
                    .filter { it !in activeEpisodeUuids }
                for (chunk in staleShowNotesUuids.chunked(MAX_SQL_BIND_VARS)) {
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
        }
    }

    companion object {
        private const val MAX_SQL_BIND_VARS = 900
    }
}

class InMemoryPodcastLocalStore : PodcastLocalStore {
    private val mutex = Mutex()
    private val queueState = MutableStateFlow<List<QueuedEpisodeEntity>>(emptyList())
    private val outboxState = MutableStateFlow<List<SyncOutboxEntity>>(emptyList())
    private val chaptersState = MutableStateFlow<Map<String, List<ChapterEntity>>>(emptyMap())
    private val showNotesMap = LinkedHashMap<String, EpisodeShowNotesEntity>()
    private var nextOutboxId = 1L

    override fun observeQueue(): Flow<List<QueuedEpisodeEntity>> = queueState

    override suspend fun getQueue(): List<QueuedEpisodeEntity> = mutex.withLock {
        queueState.value.sortedBy { it.queuePosition }
    }

    override suspend fun getEpisode(uuid: String): QueuedEpisodeEntity? = mutex.withLock {
        queueState.value.firstOrNull { it.uuid == uuid }
    }

    override suspend fun replaceQueue(episodes: List<QueuedEpisodeEntity>) = mutex.withLock {
        val normalized = episodes.mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
        if (queueState.value != normalized) {
            queueState.value = normalized
        }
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

    override suspend fun recordPlaybackProgressTransaction(
        uuid: String,
        positionMs: Long,
        durationMs: Long,
        modifiedAtMs: Long,
    ) = mutex.withLock {
        val existing = queueState.value.firstOrNull { it.uuid == uuid } ?: return@withLock
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        val durationSec = if (durationMs > 0L) durationMs / 1000L else existing.durationSec
        val status = if (clampedPosMs > 0L) {
            EpisodePlayingStatus.IN_PROGRESS.code
        } else {
            existing.playingStatus
        }
        queueState.value = queueState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    playedUpToMs = clampedPosMs,
                    durationSec = durationSec,
                    playingStatus = status,
                    localModifiedAtMs = modifiedAtMs,
                )
            } else {
                ep
            }
        }
        val assigned = SyncOutboxEntity(
            id = nextOutboxId++,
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
        )
        outboxState.value = (
            outboxState.value.filterNot {
                it.episodeUuid == uuid && it.type == OutboxActionType.EPISODE_PROGRESS
            } + assigned
            ).sortedWith(compareBy<SyncOutboxEntity> { it.clientModifiedMs }.thenBy { it.id })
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

    override suspend fun getShowNotes(episodeUuid: String): String? = mutex.withLock {
        showNotesMap[episodeUuid]?.html
    }

    override suspend fun saveShowNotes(notesByEpisodeUuid: Map<String, String>, fetchedAtMs: Long) = mutex.withLock {
        for ((uuid, html) in notesByEpisodeUuid) {
            showNotesMap[uuid] = EpisodeShowNotesEntity(
                episodeUuid = uuid,
                html = html,
                fetchedAtMs = fetchedAtMs,
            )
        }
    }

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

    override suspend fun pruneOrphanedMetadata(activeEpisodeUuids: Set<String>) = mutex.withLock {
        chaptersState.value = chaptersState.value.filterKeys { it in activeEpisodeUuids }
        val iter = showNotesMap.keys.iterator()
        while (iter.hasNext()) {
            if (iter.next() !in activeEpisodeUuids) {
                iter.remove()
            }
        }
    }

    override suspend fun clearAllUserData() = mutex.withLock {
        queueState.value = emptyList()
        outboxState.value = emptyList()
        chaptersState.value = emptyMap()
        showNotesMap.clear()
    }
}
