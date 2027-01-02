package com.epod.podcasts.testutil

import androidx.media3.common.C
import androidx.media3.common.Player
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.test.InMemoryAppearancePrefs
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastDto
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.playback.MediaPlayerAdapter
import com.epod.podcasts.playback.PlayerMediaRequest
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.ArtworkCacheMetaEntity
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.EpisodeShowNotesEntity
import com.epod.podcasts.data.db.FEED_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.MAX_PERSISTED_EPISODES_PER_SHOW
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.ShowNotesParser
import com.epod.podcasts.data.media.StorageStats
import com.epod.podcasts.data.sync.PlaybackSyncBridge


class InMemoryPodcastLocalStore : PodcastLocalStore {
    private val mutex = Mutex()
    private val queueState = MutableStateFlow<List<QueuedEpisodeEntity>>(emptyList())
    private val feedState = MutableStateFlow<List<FeedEpisodeEntity>>(emptyList())
    private val subscribedPodcastsState = MutableStateFlow<List<SubscribedPodcastEntity>>(emptyList())
    private val outboxState = MutableStateFlow<List<SyncOutboxEntity>>(emptyList())
    private val chaptersState = MutableStateFlow<Map<String, List<ChapterEntity>>>(emptyMap())
    private val showNotesMap = LinkedHashMap<String, EpisodeShowNotesEntity>()
    private val podcastCatalogsMap = LinkedHashMap<String, PodcastCatalogEntity>()
    private val podcastEpisodesMap = LinkedHashMap<String, PodcastEpisodeEntity>()
    private val artworkCacheMetaMap = LinkedHashMap<String, ArtworkCacheMetaEntity>()
    private var nextOutboxId = 1L
    var transactionCount: Int = 0
        private set

    override suspend fun <T> withTransaction(block: suspend () -> T): T {
        transactionCount++
        return block()
    }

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
        val isNoOpProgress = clampedPosMs == 0L &&
            existing.playedUpToMs == 0L &&
            existing.playingStatus == EpisodePlayingStatus.NOT_PLAYED.code &&
            durationSec == existing.durationSec
        if (isNoOpProgress) {
            return@withLock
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
        feedState.value = feedState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    playedUpToMs = clampedPosMs,
                    durationSec = if (durationSec > 0L) durationSec else ep.durationSec,
                    playingStatus = status,
                )
            } else {
                ep
            }
        }
        podcastEpisodesMap[uuid]?.let { existingCatalogEp ->
            podcastEpisodesMap[uuid] = existingCatalogEp.copy(
                playedUpToMs = clampedPosMs,
                durationSec = if (durationSec > 0L) durationSec else existingCatalogEp.durationSec,
                playingStatus = status,
            )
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
                it.episodeUuid == uuid &&
                    (it.type == OutboxActionType.EPISODE_PROGRESS || it.type == OutboxActionType.EPISODE_MARK_UNPLAYED)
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
                html = ShowNotesParser.capHtml(html),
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

    override suspend fun deleteOutboxByTypes(types: List<OutboxActionType>) = mutex.withLock {
        val typeSet = types.toSet()
        outboxState.value = outboxState.value.filterNot { it.type in typeSet }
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
        feedState.value = emptyList()
        subscribedPodcastsState.value = emptyList()
        outboxState.value = emptyList()
        chaptersState.value = emptyMap()
        showNotesMap.clear()
        podcastCatalogsMap.clear()
        podcastEpisodesMap.clear()
        artworkCacheMetaMap.clear()
    }

    override fun observeFeed(): Flow<List<FeedEpisodeEntity>> = feedState

    override suspend fun getFeed(): List<FeedEpisodeEntity> = mutex.withLock {
        feedState.value.sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
    }

    override suspend fun getFeedEpisode(uuid: String): FeedEpisodeEntity? = mutex.withLock {
        feedState.value.firstOrNull { it.uuid == uuid }
    }

    override suspend fun replaceFeed(episodes: List<FeedEpisodeEntity>) = mutex.withLock {
        val sorted = episodes
            .distinctBy { it.uuid }
            .sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
        if (feedState.value != sorted) {
            feedState.value = sorted
        }
    }

    override suspend fun updateFeedPlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    ) = mutex.withLock {
        feedState.value = feedState.value.map { ep ->
            if (ep.uuid == uuid) {
                ep.copy(
                    playedUpToMs = playedUpToMs,
                    durationSec = if (durationSec > 0L) durationSec else ep.durationSec,
                    playingStatus = playingStatus,
                )
            } else {
                ep
            }
        }
    }

    override fun observeSubscribedPodcasts(): Flow<List<SubscribedPodcastEntity>> =
        subscribedPodcastsState

    override suspend fun getSubscribedPodcasts(): List<SubscribedPodcastEntity> = mutex.withLock {
        subscribedPodcastsState.value
    }

    override suspend fun replaceSubscribedPodcasts(podcasts: List<SubscribedPodcastEntity>) = mutex.withLock {
        val normalized = podcasts
            .filter { it.uuid.isNotBlank() }
            .distinctBy { it.uuid }
            .sortedWith(compareBy<SubscribedPodcastEntity>({ it.title.lowercase() }, { it.uuid }))
        if (subscribedPodcastsState.value != normalized) {
            subscribedPodcastsState.value = normalized
        }
    }

    override suspend fun getPodcastCatalog(podcastUuid: String): PodcastCatalogEntity? = mutex.withLock {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) null else podcastCatalogsMap[clean]
    }

    override suspend fun getAllPodcastCatalogs(): List<PodcastCatalogEntity> = mutex.withLock {
        podcastCatalogsMap.values.toList()
    }

    override suspend fun getPodcastEpisodes(podcastUuid: String): List<PodcastEpisodeEntity> = mutex.withLock {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) {
            emptyList()
        } else {
            podcastEpisodesMap.values
                .filter { it.podcastUuid == clean }
                .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
        }
    }

    override suspend fun replacePodcastCatalog(
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
    ) = mutex.withLock {
        val cleanPodUuid = catalog.podcastUuid.trim()
        if (cleanPodUuid.isEmpty()) return@withLock
        val existingCatalog = podcastCatalogsMap[cleanPodUuid]
        val existingForShow = podcastEpisodesMap.values.filter { it.podcastUuid == cleanPodUuid }
        val existingByUuid = existingForShow.associateBy { it.uuid }

        val normalizedIncoming = episodes
            .asSequence()
            .filter { it.uuid.isNotBlank() }
            .map { ep -> ep.copy(uuid = ep.uuid.trim(), podcastUuid = cleanPodUuid) }
            .distinctBy { it.uuid }
            .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
            .take(MAX_PERSISTED_EPISODES_PER_SHOW)
            .toList()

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

        val keepSet = mergedEpisodes.mapTo(HashSet(mergedEpisodes.size)) { it.uuid }
        for (old in existingForShow) {
            if (old.uuid !in keepSet) {
                podcastEpisodesMap.remove(old.uuid)
            }
        }
        for (ep in mergedEpisodes) {
            podcastEpisodesMap[ep.uuid] = ep
        }

        val resolvedLatestEpochMs = mergedEpisodes.maxOfOrNull { it.publishedEpochMs }
            ?: catalog.latestEpisodeEpochMs
        val resolvedUserStateFetchedAtMs = if (catalog.userStateFetchedAtMs > 0L) {
            catalog.userStateFetchedAtMs
        } else {
            existingCatalog?.userStateFetchedAtMs ?: 0L
        }
        podcastCatalogsMap[cleanPodUuid] = catalog.copy(
            podcastUuid = cleanPodUuid,
            latestEpisodeEpochMs = resolvedLatestEpochMs,
            userStateFetchedAtMs = resolvedUserStateFetchedAtMs,
        )
    }

    override suspend fun touchPodcastCatalogChecked(
        podcastUuid: String,
        fetchedAtMs: Long,
        etag: String?,
        lastModified: String?,
    ) = mutex.withLock {
        val clean = podcastUuid.trim()
        val existing = podcastCatalogsMap[clean] ?: return@withLock
        podcastCatalogsMap[clean] = existing.copy(
            catalogFetchedAtMs = fetchedAtMs,
            catalogEtag = etag?.trim()?.takeIf { it.isNotEmpty() } ?: existing.catalogEtag,
            catalogLastModified = lastModified?.trim()?.takeIf { it.isNotEmpty() } ?: existing.catalogLastModified,
            isDirty = false,
        )
    }

    override suspend fun upsertFeedReleasesIntoCachedCatalogs(
        feedEpisodes: List<FeedEpisodeEntity>,
    ): Set<String> = mutex.withLock {
        if (feedEpisodes.isEmpty() || podcastCatalogsMap.isEmpty()) return@withLock emptySet()
        val affected = LinkedHashSet<String>()
        val grouped = LinkedHashMap<String, MutableList<FeedEpisodeEntity>>()
        for (ep in feedEpisodes) {
            val podUuid = ep.podcastUuid.trim()
            val epUuid = ep.uuid.trim()
            if (podUuid.isNotEmpty() && epUuid.isNotEmpty()) {
                grouped.getOrPut(podUuid) { ArrayList() }.add(ep)
            }
        }
        for ((podUuid, podFeedEps) in grouped) {
            val catalog = podcastCatalogsMap[podUuid] ?: continue
            var hasMissingOrNewer = false
            var anyChanged = false
            var maxEpochMs = catalog.latestEpisodeEpochMs

            for (feedEp in podFeedEps) {
                val epUuid = feedEp.uuid.trim()
                val existing = podcastEpisodesMap[epUuid]?.takeIf { it.podcastUuid == podUuid }
                if (existing == null) {
                    hasMissingOrNewer = true
                    anyChanged = true
                    if (feedEp.publishedEpochMs > maxEpochMs) maxEpochMs = feedEp.publishedEpochMs
                    podcastEpisodesMap[epUuid] = PodcastEpisodeEntity(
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
                } else {
                    if (feedEp.publishedEpochMs > catalog.latestEpisodeEpochMs) {
                        hasMissingOrNewer = true
                        if (feedEp.publishedEpochMs > maxEpochMs) maxEpochMs = feedEp.publishedEpochMs
                    }
                    val nextDur = if (feedEp.durationSec > 0L) feedEp.durationSec else existing.durationSec
                    val updated = existing.copy(
                        durationSec = nextDur,
                        playedUpToMs = feedEp.playedUpToMs,
                        playingStatus = feedEp.playingStatus,
                        isArchived = feedEp.isArchived,
                    )
                    if (updated != existing) {
                        podcastEpisodesMap[epUuid] = updated
                        anyChanged = true
                    }
                }
            }

            if (anyChanged) {
                val showEps = podcastEpisodesMap.values
                    .filter { it.podcastUuid == podUuid }
                    .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
                if (showEps.size > MAX_PERSISTED_EPISODES_PER_SHOW) {
                    for (overflow in showEps.drop(MAX_PERSISTED_EPISODES_PER_SHOW)) {
                        podcastEpisodesMap.remove(overflow.uuid)
                    }
                }
            }

            if (hasMissingOrNewer) {
                podcastCatalogsMap[podUuid] = catalog.copy(
                    latestEpisodeEpochMs = maxOf(catalog.latestEpisodeEpochMs, maxEpochMs),
                    isDirty = true,
                )
                affected.add(podUuid)
            } else if (anyChanged) {
                affected.add(podUuid)
            }
        }
        affected
    }

    override suspend fun applyUserPodcastEpisodeStates(
        podcastUuid: String,
        statesByUuid: Map<String, UserPodcastEpisodeDto>,
        fetchedAtMs: Long,
    ): Boolean = mutex.withLock {
        val cleanPodUuid = podcastUuid.trim()
        if (cleanPodUuid.isEmpty()) return@withLock false
        var changed = false
        for ((epUuid, ep) in podcastEpisodesMap.entries.toList()) {
            if (ep.podcastUuid != cleanPodUuid) continue
            val dto = statesByUuid[epUuid] ?: continue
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
                podcastEpisodesMap[epUuid] = updated
                changed = true
            }
        }
        podcastCatalogsMap[cleanPodUuid]?.let { existing ->
            podcastCatalogsMap[cleanPodUuid] = existing.copy(userStateFetchedAtMs = fetchedAtMs)
        }
        changed
    }

    override suspend fun updateCatalogEpisodePlaybackState(
        uuid: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
    ) = mutex.withLock {
        val clean = uuid.trim()
        val existing = podcastEpisodesMap[clean] ?: return@withLock
        podcastEpisodesMap[clean] = existing.copy(
            playedUpToMs = playedUpToMs,
            durationSec = if (durationSec > 0L) durationSec else existing.durationSec,
            playingStatus = playingStatus,
        )
    }

    override suspend fun getBackfillEpisodesPage(
        beforeEpochMs: Long?,
        beforeUuid: String?,
        limit: Int,
    ): List<PodcastEpisodeEntity> = mutex.withLock {
        if (limit <= 0) return@withLock emptyList()
        podcastEpisodesMap.values
            .asSequence()
            .filter { ep ->
                if (beforeEpochMs == null || beforeUuid == null) {
                    true
                } else {
                    ep.publishedEpochMs < beforeEpochMs ||
                        (ep.publishedEpochMs == beforeEpochMs && ep.uuid > beforeUuid)
                }
            }
            .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
            .take(limit)
            .toList()
    }

    override suspend fun pruneOrphanedPodcastCatalogs(activePodcastUuids: Set<String>) {
        mutex.withLock {
            if (activePodcastUuids.isEmpty()) {
                podcastCatalogsMap.clear()
                podcastEpisodesMap.clear()
                artworkCacheMetaMap.clear()
            } else {
                podcastCatalogsMap.keys.retainAll(activePodcastUuids)
                podcastEpisodesMap.entries.removeAll { it.value.podcastUuid !in activePodcastUuids }
                artworkCacheMetaMap.keys.retainAll(activePodcastUuids)
            }
        }
    }

    override suspend fun getArtworkCacheMeta(podcastUuid: String): ArtworkCacheMetaEntity? = mutex.withLock {
        val clean = podcastUuid.trim()
        if (clean.isEmpty()) null else artworkCacheMetaMap[clean]
    }

    override suspend fun upsertArtworkCacheMeta(meta: ArtworkCacheMetaEntity) = mutex.withLock {
        val clean = meta.podcastUuid.trim()
        if (clean.isNotEmpty()) {
            artworkCacheMetaMap[clean] = if (meta.podcastUuid == clean) meta else meta.copy(podcastUuid = clean)
        }
    }

    override suspend fun clearArtworkCacheMeta() = mutex.withLock {
        artworkCacheMetaMap.clear()
    }
}
