package com.epod.podcasts.data.db

import androidx.room.withTransaction
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.UserPodcastEpisodeDto
import kotlinx.coroutines.flow.Flow
import com.epod.podcasts.data.media.ShowNotesParser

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

    suspend fun getPodcastCatalog(podcastUuid: String): PodcastCatalogEntity?
    suspend fun getAllPodcastCatalogs(): List<PodcastCatalogEntity>
    suspend fun getPodcastEpisodes(podcastUuid: String): List<PodcastEpisodeEntity>
    suspend fun replacePodcastCatalog(
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
    )
    suspend fun touchPodcastCatalogChecked(
        podcastUuid: String,
        fetchedAtMs: Long,
        etag: String?,
        lastModified: String?,
    )
    suspend fun upsertFeedReleasesIntoCachedCatalogs(feedEpisodes: List<FeedEpisodeEntity>): Set<String>
    suspend fun applyUserPodcastEpisodeStates(
        podcastUuid: String,
        statesByUuid: Map<String, UserPodcastEpisodeDto>,
        fetchedAtMs: Long,
    ): Boolean
    suspend fun updateCatalogEpisodePlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    )
    suspend fun getBackfillEpisodesPage(
        beforeEpochMs: Long?,
        beforeUuid: String?,
        limit: Int,
    ): List<PodcastEpisodeEntity>
    suspend fun pruneOrphanedPodcastCatalogs(activePodcastUuids: Set<String>)

    suspend fun getArtworkCacheMeta(podcastUuid: String): ArtworkCacheMetaEntity?
    suspend fun upsertArtworkCacheMeta(meta: ArtworkCacheMetaEntity)
    suspend fun clearArtworkCacheMeta()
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
    private val podcastCatalogDao = database.podcastCatalogDao()
    private val podcastEpisodeDao = database.podcastEpisodeDao()
    private val artworkCacheMetaDao = database.artworkCacheMetaDao()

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
            podcastEpisodeDao.updatePlaybackState(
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
            podcastCatalogDao.clearAll()
            podcastEpisodeDao.clearAll()
            artworkCacheMetaDao.clearAll()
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

    override suspend fun getPodcastCatalog(podcastUuid: String): PodcastCatalogEntity? {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) return null
        return podcastCatalogDao.getByUuid(clean)
    }

    override suspend fun getAllPodcastCatalogs(): List<PodcastCatalogEntity> =
        podcastCatalogDao.getAll()

    override suspend fun getPodcastEpisodes(podcastUuid: String): List<PodcastEpisodeEntity> {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) return emptyList()
        return podcastEpisodeDao.getByPodcastUuid(clean)
    }

    override suspend fun replacePodcastCatalog(
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
    ) {
        val cleanPodUuid = catalog.podcastUuid.trim()
        if (cleanPodUuid.isEmpty()) return
        val normalizedIncoming = episodes
            .asSequence()
            .filter { it.uuid.isNotBlank() }
            .map { ep ->
                val cleanUuid = ep.uuid.trim()
                if (ep.uuid == cleanUuid && ep.podcastUuid == cleanPodUuid) {
                    ep
                } else {
                    ep.copy(uuid = cleanUuid, podcastUuid = cleanPodUuid)
                }
            }
            .distinctBy { it.uuid }
            .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
            .take(MAX_PERSISTED_EPISODES_PER_SHOW)
            .toList()

        database.withTransaction {
            val existingCatalog = podcastCatalogDao.getByUuid(cleanPodUuid)
            val existingEpisodes = podcastEpisodeDao.getByPodcastUuid(cleanPodUuid)
            val existingByUuid = HashMap<String, PodcastEpisodeEntity>((existingEpisodes.size * 2).coerceAtLeast(16))
            for (ep in existingEpisodes) {
                existingByUuid[ep.uuid] = ep
            }

            val mergedEpisodes = normalizedIncoming.map { inc ->
                val prev = existingByUuid[inc.uuid]
                if (prev == null) {
                    inc
                } else {
                    val incomingHasUserState = inc.playedUpToMs > 0L ||
                        inc.playingStatus != EpisodePlayingStatus.NOT_PLAYED.code ||
                        inc.isArchived ||
                        inc.isStarred
                    val resolvedDurationSec = if (inc.durationSec > 0L) inc.durationSec else prev.durationSec
                    if (incomingHasUserState) {
                        inc.copy(durationSec = resolvedDurationSec)
                    } else {
                        inc.copy(
                            durationSec = resolvedDurationSec,
                            playedUpToMs = prev.playedUpToMs,
                            playingStatus = prev.playingStatus,
                            isArchived = prev.isArchived,
                            isStarred = prev.isStarred,
                        )
                    }
                }
            }

            if (mergedEpisodes.isEmpty()) {
                if (existingEpisodes.isNotEmpty()) {
                    podcastEpisodeDao.deleteForPodcast(cleanPodUuid)
                }
            } else {
                val keepSet = mergedEpisodes.mapTo(HashSet(mergedEpisodes.size)) { it.uuid }
                val removed = existingEpisodes.map { it.uuid }.filter { it !in keepSet }
                for (chunk in removed.chunked(SQLITE_MAX_BIND_PARAMS)) {
                    podcastEpisodeDao.deleteByUuids(chunk)
                }
                val changedOrNew = mergedEpisodes.filter { ep -> existingByUuid[ep.uuid] != ep }
                if (changedOrNew.isNotEmpty()) {
                    podcastEpisodeDao.upsertAll(changedOrNew)
                }
            }

            val resolvedLatestEpochMs = mergedEpisodes.maxOfOrNull { it.publishedEpochMs }
                ?: catalog.latestEpisodeEpochMs
            val resolvedUserStateFetchedAtMs = if (catalog.userStateFetchedAtMs > 0L) {
                catalog.userStateFetchedAtMs
            } else {
                existingCatalog?.userStateFetchedAtMs ?: 0L
            }
            podcastCatalogDao.upsert(
                catalog.copy(
                    podcastUuid = cleanPodUuid,
                    latestEpisodeEpochMs = resolvedLatestEpochMs,
                    userStateFetchedAtMs = resolvedUserStateFetchedAtMs,
                ),
            )
        }
    }

    override suspend fun touchPodcastCatalogChecked(
        podcastUuid: String,
        fetchedAtMs: Long,
        etag: String?,
        lastModified: String?,
    ) {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) return
        podcastCatalogDao.touchChecked(
            podcastUuid = clean,
            fetchedAtMs = fetchedAtMs,
            etag = etag?.trim()?.takeIf { it.isNotEmpty() },
            lastModified = lastModified?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    override suspend fun upsertFeedReleasesIntoCachedCatalogs(
        feedEpisodes: List<FeedEpisodeEntity>,
    ): Set<String> {
        if (feedEpisodes.isEmpty()) return emptySet()
        val groupedByPodcast = LinkedHashMap<String, MutableList<FeedEpisodeEntity>>()
        for (ep in feedEpisodes) {
            val podUuid = ep.podcastUuid.trim()
            val epUuid = ep.uuid.trim()
            if (podUuid.isNotEmpty() && epUuid.isNotEmpty()) {
                groupedByPodcast.getOrPut(podUuid) { ArrayList() }.add(ep)
            }
        }
        if (groupedByPodcast.isEmpty()) return emptySet()

        return database.withTransaction {
            val existingCatalogsByUuid = podcastCatalogDao.getAll().associateBy { it.podcastUuid }
            if (existingCatalogsByUuid.isEmpty()) return@withTransaction emptySet()

            val affected = LinkedHashSet<String>()
            for ((podUuid, podFeedEps) in groupedByPodcast) {
                val catalog = existingCatalogsByUuid[podUuid] ?: continue
                val existingEps = podcastEpisodeDao.getByPodcastUuid(podUuid)
                val existingByUuid = HashMap<String, PodcastEpisodeEntity>((existingEps.size * 2).coerceAtLeast(16))
                for (ep in existingEps) {
                    existingByUuid[ep.uuid] = ep
                }

                val toUpsert = ArrayList<PodcastEpisodeEntity>()
                var newlyAddedCount = 0
                var hasMissingOrNewer = false
                var maxEpochMs = catalog.latestEpisodeEpochMs

                for (feedEp in podFeedEps) {
                    val epUuid = feedEp.uuid.trim()
                    val existing = existingByUuid[epUuid]
                    if (existing == null) {
                        hasMissingOrNewer = true
                        if (feedEp.publishedEpochMs > maxEpochMs) {
                            maxEpochMs = feedEp.publishedEpochMs
                        }
                        val inserted = PodcastEpisodeEntity(
                            uuid = epUuid,
                            podcastUuid = podUuid,
                            title = feedEp.title,
                            enclosureUrl = feedEp.enclosureUrl,
                            publishedIso = feedEp.publishedIso,
                            publishedEpochMs = feedEp.publishedEpochMs,
                            durationSec = feedEp.durationSec,
                            playedUpToMs = feedEp.playedUpToMs,
                            playingStatus = feedEp.playingStatus,
                            isArchived = feedEp.isArchived,
                            isStarred = false,
                        )
                        existingByUuid[epUuid] = inserted
                        toUpsert.add(inserted)
                        newlyAddedCount++
                    } else {
                        if (feedEp.publishedEpochMs > catalog.latestEpisodeEpochMs) {
                            hasMissingOrNewer = true
                            if (feedEp.publishedEpochMs > maxEpochMs) {
                                maxEpochMs = feedEp.publishedEpochMs
                            }
                        }
                        val nextDurationSec = if (feedEp.durationSec > 0L) feedEp.durationSec else existing.durationSec
                        val updated = existing.copy(
                            durationSec = nextDurationSec,
                            playedUpToMs = feedEp.playedUpToMs,
                            playingStatus = feedEp.playingStatus,
                            isArchived = feedEp.isArchived,
                        )
                        if (updated != existing) {
                            existingByUuid[epUuid] = updated
                            toUpsert.add(updated)
                        }
                    }
                }

                if (toUpsert.isNotEmpty()) {
                    podcastEpisodeDao.upsertAll(toUpsert)
                    if (existingEps.size + newlyAddedCount > MAX_PERSISTED_EPISODES_PER_SHOW) {
                        val allNow = podcastEpisodeDao.getByPodcastUuid(podUuid)
                        if (allNow.size > MAX_PERSISTED_EPISODES_PER_SHOW) {
                            val overflowUuids = allNow.drop(MAX_PERSISTED_EPISODES_PER_SHOW).map { it.uuid }
                            for (chunk in overflowUuids.chunked(SQLITE_MAX_BIND_PARAMS)) {
                                podcastEpisodeDao.deleteByUuids(chunk)
                            }
                        }
                    }
                }

                if (hasMissingOrNewer) {
                    podcastCatalogDao.markDirtyAndBumpLatest(podUuid, maxEpochMs)
                    affected.add(podUuid)
                } else if (toUpsert.isNotEmpty()) {
                    affected.add(podUuid)
                }
            }
            affected
        }
    }

    override suspend fun applyUserPodcastEpisodeStates(
        podcastUuid: String,
        statesByUuid: Map<String, UserPodcastEpisodeDto>,
        fetchedAtMs: Long,
    ): Boolean {
        val cleanPodUuid = podcastUuid.trim()
        if (cleanPodUuid.isEmpty()) return false
        return database.withTransaction {
            val existingCatalog = podcastCatalogDao.getByUuid(cleanPodUuid)
            val existingEpisodes = podcastEpisodeDao.getByPodcastUuid(cleanPodUuid)
            val changed = ArrayList<PodcastEpisodeEntity>()
            if (statesByUuid.isNotEmpty() && existingEpisodes.isNotEmpty()) {
                for (ep in existingEpisodes) {
                    val dto = statesByUuid[ep.uuid] ?: continue
                    val nextDurationSec = dto.durationSecOrNull?.takeIf { it > 0L } ?: ep.durationSec
                    val nextPlayedUpToMs = dto.playedUpToMsOrNull ?: ep.playedUpToMs
                    val nextPlayingStatus = EpisodePlayingStatus.fromCode(dto.playingStatus).code
                    val nextIsArchived = dto.isDeleted ?: ep.isArchived
                    val nextIsStarred = dto.starred ?: ep.isStarred
                    val updated = ep.copy(
                        durationSec = nextDurationSec,
                        playedUpToMs = nextPlayedUpToMs,
                        playingStatus = nextPlayingStatus,
                        isArchived = nextIsArchived,
                        isStarred = nextIsStarred,
                    )
                    if (updated != ep) {
                        changed.add(updated)
                    }
                }
            }
            if (changed.isNotEmpty()) {
                podcastEpisodeDao.upsertAll(changed)
            }
            if (existingCatalog != null) {
                podcastCatalogDao.updateUserStateFetchedAt(cleanPodUuid, fetchedAtMs)
            }
            changed.isNotEmpty()
        }
    }

    override suspend fun updateCatalogEpisodePlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    ) {
        val clean = uuid.trim()
        if (clean.isEmpty()) return
        podcastEpisodeDao.updatePlaybackState(
            uuid = clean,
            playedUpToMs = playedUpToMs,
            durationSec = durationSec,
            playingStatus = playingStatus,
        )
    }

    override suspend fun getBackfillEpisodesPage(
        beforeEpochMs: Long?,
        beforeUuid: String?,
        limit: Int,
    ): List<PodcastEpisodeEntity> {
        if (limit <= 0) return emptyList()
        return if (beforeEpochMs == null || beforeUuid == null) {
            podcastEpisodeDao.getBackfillFirstPage(limit)
        } else {
            podcastEpisodeDao.getBackfillPageAfter(
                beforeEpochMs = beforeEpochMs,
                beforeUuid = beforeUuid,
                limit = limit,
            )
        }
    }

    override suspend fun pruneOrphanedPodcastCatalogs(activePodcastUuids: Set<String>) {
        database.withTransaction {
            if (activePodcastUuids.isEmpty()) {
                podcastCatalogDao.clearAll()
                podcastEpisodeDao.clearAll()
                artworkCacheMetaDao.clearAll()
            } else {
                val staleCatalogUuids = podcastCatalogDao.getAllPodcastUuids()
                    .filter { it !in activePodcastUuids }
                for (chunk in staleCatalogUuids.chunked(SQLITE_MAX_BIND_PARAMS)) {
                    podcastCatalogDao.deleteByPodcastUuids(chunk)
                }

                val staleEpisodePodUuids = podcastEpisodeDao.getDistinctPodcastUuids()
                    .filter { it !in activePodcastUuids }
                for (chunk in staleEpisodePodUuids.chunked(SQLITE_MAX_BIND_PARAMS)) {
                    podcastEpisodeDao.deleteByPodcastUuids(chunk)
                }

                val staleArtworkMetaUuids = artworkCacheMetaDao.getAllPodcastUuids()
                    .filter { it !in activePodcastUuids }
                for (chunk in staleArtworkMetaUuids.chunked(SQLITE_MAX_BIND_PARAMS)) {
                    artworkCacheMetaDao.deleteByPodcastUuids(chunk)
                }
            }
        }
    }

    override suspend fun getArtworkCacheMeta(podcastUuid: String): ArtworkCacheMetaEntity? {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) return null
        return artworkCacheMetaDao.getByUuid(clean)
    }

    override suspend fun upsertArtworkCacheMeta(meta: ArtworkCacheMetaEntity) {
        val clean = meta.podcastUuid.trim()
        if (clean.isEmpty()) return
        artworkCacheMetaDao.upsert(if (meta.podcastUuid == clean) meta else meta.copy(podcastUuid = clean))
    }

    override suspend fun clearArtworkCacheMeta() {
        artworkCacheMetaDao.clearAll()
    }
}
