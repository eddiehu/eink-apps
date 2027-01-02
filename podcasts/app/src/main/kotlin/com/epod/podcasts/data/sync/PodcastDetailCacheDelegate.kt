package com.epod.podcasts.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastDetailData
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.PodcastEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns podcast show detail RAM/SQLite SWR caches, catalog hydration, offline fallback,
 * live local overlays, and [detailMutationVersionFlow].
 *
 * Lock ordering invariant: `syncMutex -> localMutationMutex -> podcastDetailCacheLock`.
 * Never acquire [localMutationMutex] while holding [podcastDetailCacheLock].
 */
internal class PodcastDetailCacheDelegate(
    private val api: PocketCastsApi,
    private val authStore: AuthStore,
    private val localStore: PodcastLocalStore,
    private val networkMonitor: NetworkMonitor,
    private val ioDispatcher: CoroutineDispatcher,
    private val clockMs: () -> Long,
    private val localMutationMutex: Mutex,
    private val currentSessionEpoch: () -> Long,
    private val isSessionValidForMutation: (expectedEpoch: Long, expectedSessionUuid: String?) -> Boolean,
    private val cachedPodcastTitleProvider: (String) -> String?,
    private val activeRecentlyCompleted: (uuid: String, referenceMs: Long) -> Pair<Long, Long>?,
    private val isWithinReplayGrace: (uuid: String, referenceMs: Long) -> Boolean,
    private val patchFeedBackfillPlaybackState: (
        episodeUuid: String,
        playedUpToMs: Long,
        playingStatus: Int,
        durationSec: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ) -> Unit,
) {
    private val _detailMutationVersionFlow = MutableStateFlow(0L)
    val detailMutationVersionFlow: StateFlow<Long> = _detailMutationVersionFlow.asStateFlow()

    private val podcastDetailCacheLock = Any()
    private val persistedLatestEpisodeEpochByPodcast = HashMap<String, Long>()
    private val podcastCatalogCache = LinkedHashMap<String, CachedPodcastCatalog>(16, 0.75f, true)
    private val userEpisodeStateCache = LinkedHashMap<String, CachedUserPodcastState>(16, 0.75f, true)

    fun bumpDetailMutationVersion() {
        _detailMutationVersionFlow.update { it + 1L }
    }

    fun hasCachedState(): Boolean = synchronized(podcastDetailCacheLock) {
        persistedLatestEpisodeEpochByPodcast.isNotEmpty() ||
            podcastCatalogCache.isNotEmpty() ||
            userEpisodeStateCache.isNotEmpty()
    }

    fun onCatalogsUpdatedFromFeed(
        affectedPodcastUuids: Set<String>,
        feedEntities: List<FeedEpisodeEntity>,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ) {
        synchronized(podcastDetailCacheLock) {
            for (podUuid in affectedPodcastUuids) {
                podcastCatalogCache.remove(podUuid)
            }
            if (isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                for (ep in feedEntities) {
                    val podUuid = ep.podcastUuid.trim()
                    if (podUuid in affectedPodcastUuids && ep.publishedEpochMs > 0L) {
                        val prev = persistedLatestEpisodeEpochByPodcast[podUuid] ?: 0L
                        if (ep.publishedEpochMs > prev) {
                            persistedLatestEpisodeEpochByPodcast[podUuid] = ep.publishedEpochMs
                        }
                    }
                }
            }
        }
    }

    fun evictPodcastCatalog(podcastUuid: String) {
        synchronized(podcastDetailCacheLock) {
            podcastCatalogCache.remove(podcastUuid)
        }
    }

    fun retainActivePodcasts(activePodcastUuids: Set<String>) {
        synchronized(podcastDetailCacheLock) {
            persistedLatestEpisodeEpochByPodcast.keys.retainAll(activePodcastUuids)
            podcastCatalogCache.keys.retainAll(activePodcastUuids)
            userEpisodeStateCache.keys.retainAll(activePodcastUuids)
        }
    }

    fun recordPersistedLatestEpisodeEpochIfValid(
        podcastUuid: String,
        epochMs: Long,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ) {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty() || epochMs <= 0L) return
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) return
            val prev = persistedLatestEpisodeEpochByPodcast[cleanUuid] ?: 0L
            if (epochMs > prev) {
                persistedLatestEpisodeEpochByPodcast[cleanUuid] = epochMs
            }
        }
    }

    fun recordPersistedLatestEpisodeEpochsIfValid(
        entries: Iterable<Pair<String, Long>>,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ) {
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) return
            for ((rawUuid, epochMs) in entries) {
                val cleanUuid = rawUuid.trim()
                if (cleanUuid.isNotEmpty() && epochMs > 0L) {
                    val prev = persistedLatestEpisodeEpochByPodcast[cleanUuid] ?: 0L
                    if (epochMs > prev) {
                        persistedLatestEpisodeEpochByPodcast[cleanUuid] = epochMs
                    }
                }
            }
        }
    }

    fun clearPersistedLatestEpisodeEpochs() {
        synchronized(podcastDetailCacheLock) {
            persistedLatestEpisodeEpochByPodcast.clear()
        }
    }

    fun clearPodcastDetailCache() {
        synchronized(podcastDetailCacheLock) {
            podcastCatalogCache.clear()
            userEpisodeStateCache.clear()
        }
    }

    fun latestCachedEpisodeEpochMsByPodcast(): Map<String, Long> =
        synchronized(podcastDetailCacheLock) {
            val out = LinkedHashMap<String, Long>(
                persistedLatestEpisodeEpochByPodcast.size + SyncCoordinator.MAX_RAM_PODCAST_CATALOG_ENTRIES,
            )
            for ((podUuid, epochMs) in persistedLatestEpisodeEpochByPodcast) {
                if (epochMs > 0L) {
                    out[podUuid] = epochMs
                }
            }
            for ((podUuid, catalog) in podcastCatalogCache) {
                if (catalog.latestEpisodeEpochMs > 0L) {
                    val prev = out[podUuid] ?: 0L
                    if (catalog.latestEpisodeEpochMs > prev) {
                        out[podUuid] = catalog.latestEpisodeEpochMs
                    }
                }
            }
            out
        }

    fun buildCachedPodcastCatalogFromEntities(
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
        fallbackArtUrl: String? = null,
        ramLoadedAtMs: Long,
        ownerUserUuid: String,
        sessionEpoch: Long,
    ): CachedPodcastCatalog {
        val cleanUuid = catalog.podcastUuid.trim()
        val showTitle = catalog.title.trim().takeIf { it.isNotEmpty() }
            ?: fallbackTitle.trim().takeIf { it.isNotEmpty() }
            ?: cachedPodcastTitleProvider(cleanUuid).orEmpty()
        val showAuthor = catalog.author.trim().takeIf { it.isNotEmpty() }
            ?: fallbackAuthor.trim()
        val artUrl = catalog.artworkUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackArtUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: api.podcastArtworkUrl(cleanUuid)
        val detailEpisodes = episodes.map { ep ->
            PodcastDetailEpisode(
                uuid = ep.uuid,
                podcastUuid = cleanUuid,
                podcastTitle = showTitle,
                title = ep.title,
                enclosureUrl = ep.enclosureUrl,
                publishedIso = ep.publishedIso,
                publishedEpochMs = ep.publishedEpochMs,
                durationSec = ep.durationSec,
                playedUpToMs = ep.playedUpToMs,
                playingStatus = ep.playingStatus,
                isArchived = ep.isArchived,
                isStarred = ep.isStarred,
                artworkUrl = artUrl,
            )
        }
        val latestEpoch = maxOf(
            catalog.latestEpisodeEpochMs,
            detailEpisodes.maxOfOrNull { it.publishedEpochMs } ?: 0L,
        )
        return CachedPodcastCatalog(
            podcastUuid = cleanUuid,
            title = showTitle,
            author = showAuthor,
            description = catalog.description,
            artworkUrl = artUrl,
            episodes = detailEpisodes,
            latestEpisodeEpochMs = latestEpoch,
            catalogEtag = catalog.catalogEtag,
            catalogLastModified = catalog.catalogLastModified,
            diskFetchedAtMs = catalog.catalogFetchedAtMs,
            userStateFetchedAtMs = catalog.userStateFetchedAtMs,
            isDirty = catalog.isDirty,
            ramLoadedAtMs = ramLoadedAtMs,
            ownerUserUuid = ownerUserUuid,
            sessionEpoch = sessionEpoch,
        )
    }

    fun getCachedPodcastCatalog(
        podcastUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        nowMs: Long = clockMs(),
        allowStale: Boolean = false,
    ): CachedPodcastCatalog? {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return null
        return synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@synchronized null
            }
            val entry = podcastCatalogCache[cleanUuid] ?: return@synchronized null
            if (entry.ownerUserUuid != expectedSessionUuid || entry.sessionEpoch != expectedEpoch) {
                return@synchronized null
            }
            if (!allowStale && (nowMs - entry.ramLoadedAtMs) >= SyncCoordinator.RAM_PODCAST_CATALOG_TTL_MS) {
                return@synchronized null
            }
            entry
        }
    }

    fun putCachedPodcastCatalog(catalog: CachedPodcastCatalog) {
        val cleanUuid = catalog.podcastUuid.trim()
        if (cleanUuid.isEmpty()) return
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(catalog.sessionEpoch, catalog.ownerUserUuid)) {
                return
            }
            podcastCatalogCache[cleanUuid] = catalog
            while (podcastCatalogCache.size > SyncCoordinator.MAX_RAM_PODCAST_CATALOG_ENTRIES) {
                val eldest = podcastCatalogCache.entries.firstOrNull()?.key ?: break
                podcastCatalogCache.remove(eldest)
            }
        }
    }

    fun getCachedUserPodcastState(
        podcastUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        nowMs: Long = clockMs(),
        allowStale: Boolean = false,
    ): CachedUserPodcastState? {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return null
        return synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@synchronized null
            }
            val entry = userEpisodeStateCache[cleanUuid] ?: return@synchronized null
            if (entry.ownerUserUuid != expectedSessionUuid || entry.sessionEpoch != expectedEpoch) {
                return@synchronized null
            }
            if (!allowStale && (!entry.isFromServer || (nowMs - entry.fetchedAtMs) >= SyncCoordinator.RAM_USER_EPISODE_STATE_TTL_MS)) {
                return@synchronized null
            }
            entry
        }
    }

    fun putCachedUserPodcastState(
        podcastUuid: String,
        response: PodcastEpisodesResponse,
        fetchedAtMs: Long,
        expectedEpoch: Long,
        expectedSessionUuid: String,
    ): CachedUserPodcastState? {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return null
        val byUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
        for (ep in response.episodes.orEmpty()) {
            val epUuid = ep.uuid.trim()
            if (epUuid.isNotEmpty()) {
                byUuid[epUuid] = ep
            }
        }
        val entry = CachedUserPodcastState(
            episodesByUuid = byUuid,
            fetchedAtMs = fetchedAtMs,
            ownerUserUuid = expectedSessionUuid,
            sessionEpoch = expectedEpoch,
            isFromServer = true,
        )
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return null
            }
            userEpisodeStateCache[cleanUuid] = entry
            while (userEpisodeStateCache.size > SyncCoordinator.MAX_RAM_USER_EPISODE_STATE_ENTRIES) {
                val eldest = userEpisodeStateCache.entries.firstOrNull()?.key ?: break
                userEpisodeStateCache.remove(eldest)
            }
        }
        return entry
    }

    fun patchCachedPodcastDetailEpisode(
        podcastUuid: String,
        episodeUuid: String,
        playedUpToMs: Long,
        playingStatus: Int,
        durationSec: Long,
    ) {
        val cleanPod = podcastUuid.trim()
        val cleanEp = episodeUuid.trim()
        if (cleanPod.isEmpty() || cleanEp.isEmpty()) return
        val session = authStore.currentSession
        val sessionUuid = session?.uuid?.takeIf { it.isNotBlank() }
        val currentEpoch = currentSessionEpoch()
        var sessionValid = false
        if (sessionUuid != null) {
            synchronized(podcastDetailCacheLock) {
                if (isSessionValidForMutation(currentEpoch, sessionUuid)) {
                    sessionValid = true
                    val existing = userEpisodeStateCache[cleanPod]?.takeIf {
                        it.ownerUserUuid == sessionUuid && it.sessionEpoch == currentEpoch
                    }
                    val existingEp = existing?.episodesByUuid?.get(cleanEp)
                    val resolvedDurSec = durationSec.takeIf { it > 0L }
                        ?: existingEp?.durationSecOrNull
                        ?: 0L
                    val updatedDto = UserPodcastEpisodeDto(
                        uuid = cleanEp,
                        duration = resolvedDurSec.takeIf { it > 0L }?.toDouble() ?: existingEp?.duration,
                        playingStatus = playingStatus,
                        playedUpTo = playedUpToMs.coerceAtLeast(0L) / 1000.0,
                        isDeleted = existingEp?.isDeleted,
                        starred = existingEp?.starred,
                    )
                    val updatedMap = LinkedHashMap<String, UserPodcastEpisodeDto>(
                        (existing?.episodesByUuid?.size ?: 0) + 1,
                    )
                    if (existing != null) {
                        updatedMap.putAll(existing.episodesByUuid)
                    }
                    updatedMap[cleanEp] = updatedDto
                    userEpisodeStateCache[cleanPod] = if (existing != null) {
                        existing.copy(episodesByUuid = updatedMap)
                    } else {
                        CachedUserPodcastState(
                            episodesByUuid = updatedMap,
                            fetchedAtMs = 0L,
                            ownerUserUuid = sessionUuid,
                            sessionEpoch = currentEpoch,
                            isFromServer = false,
                        )
                    }
                    while (userEpisodeStateCache.size > SyncCoordinator.MAX_RAM_USER_EPISODE_STATE_ENTRIES) {
                        val eldest = userEpisodeStateCache.entries.firstOrNull()?.key ?: break
                        userEpisodeStateCache.remove(eldest)
                    }

                    // Keep RAM catalog entry coherent when present.
                    val cachedCatalog = podcastCatalogCache[cleanPod]?.takeIf {
                        it.ownerUserUuid == sessionUuid && it.sessionEpoch == currentEpoch
                    }
                    if (cachedCatalog != null) {
                        val idx = cachedCatalog.episodes.indexOfFirst { it.uuid == cleanEp }
                        if (idx >= 0) {
                            val ep = cachedCatalog.episodes[idx]
                            val nextDur = durationSec.takeIf { it > 0L } ?: ep.durationSec
                            val updatedEp = ep.copy(
                                playedUpToMs = playedUpToMs,
                                playingStatus = playingStatus,
                                durationSec = nextDur,
                            )
                            if (updatedEp != ep) {
                                val nextList = ArrayList(cachedCatalog.episodes)
                                nextList[idx] = updatedEp
                                podcastCatalogCache[cleanPod] = cachedCatalog.copy(episodes = nextList)
                            }
                        }
                    }
                }
            }
        }
        if (sessionValid && sessionUuid != null && isSessionValidForMutation(currentEpoch, sessionUuid)) {
            patchFeedBackfillPlaybackState(
                cleanEp,
                playedUpToMs,
                playingStatus,
                durationSec,
                currentEpoch,
                sessionUuid,
            )
        }
    }

    suspend fun reapplyCachedPodcastDetailOverlays(
        podcastUuid: String,
        fallbackDetail: PodcastDetailData? = null,
    ): PodcastDetailData? {
        val cached = fetchPodcastDetail(podcastUuid = podcastUuid, forceRefresh = false, allowNetwork = false)
        if (cached != null) return cached
        val cleanUuid = podcastUuid.trim()
        if (fallbackDetail == null ||
            cleanUuid.isEmpty() ||
            fallbackDetail.podcastUuid != cleanUuid ||
            fallbackDetail.isFromOfflineFallback ||
            fallbackDetail.episodes.isEmpty()
        ) {
            return null
        }
        return withContext(ioDispatcher) {
            val initialSession = authStore.currentSession
            if (!authStore.isLoggedIn || initialSession == null) {
                return@withContext null
            }
            val expectedEpoch = currentSessionEpoch()
            val expectedSessionUuid = initialSession.uuid
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withContext null
            }
            val userState = getCachedUserPodcastState(
                podcastUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                nowMs = clockMs(),
                allowStale = true,
            )
            localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock null
                }
                val joined = joinCatalogWithUserState(
                    catalogEpisodes = fallbackDetail.episodes,
                    userState = userState,
                )
                val overlaid = applyLiveOverlaysToPodcastDetail(
                    episodes = joined,
                    sortOrder = fallbackDetail.sortOrder,
                )
                fallbackDetail.copy(episodes = overlaid)
            }
        }
    }

    suspend fun getCachedPodcastDetailInstant(podcastUuid: String): PodcastDetailData? =
        withContext(ioDispatcher) {
            val cleanUuid = podcastUuid.trim()
            val initialSession = authStore.currentSession
            if (cleanUuid.isEmpty() || !authStore.isLoggedIn || initialSession == null) {
                return@withContext null
            }
            val expectedEpoch = currentSessionEpoch()
            val expectedSessionUuid = initialSession.uuid
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withContext null
            }
            val catalog = loadCatalogFromRamOrSqlite(
                cleanUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                preferRam = true,
            ) ?: return@withContext null
            val userState = getCachedUserPodcastState(
                podcastUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                nowMs = clockMs(),
                allowStale = true,
            )
            localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock null
                }
                buildDetailDataFromCatalogLocked(catalog = catalog, userState = userState)
            }
        }

    suspend fun revalidatePodcastDetailIfStale(
        podcastUuid: String,
        forceRefresh: Boolean = false,
    ): PodcastDetailData? = withContext(ioDispatcher) {
        val cleanUuid = podcastUuid.trim()
        val initialSession = authStore.currentSession
        if (cleanUuid.isEmpty() || !authStore.isLoggedIn || initialSession == null) {
            return@withContext null
        }
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid
        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }

        val existingCatalog = localStore.getPodcastCatalog(cleanUuid)
        val nowMs = clockMs()
        val needsCatalog = forceRefresh ||
            existingCatalog == null ||
            existingCatalog.isDirty ||
            existingCatalog.catalogFetchedAtMs <= 0L ||
            (nowMs - existingCatalog.catalogFetchedAtMs) >= SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS
        val needsUserState = forceRefresh ||
            existingCatalog == null ||
            existingCatalog.userStateFetchedAtMs <= 0L ||
            (nowMs - existingCatalog.userStateFetchedAtMs) >= SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS

        if (!forceRefresh && !needsCatalog && !needsUserState) {
            return@withContext null
        }

        if (!networkMonitor.isOnline) {
            return@withContext if (existingCatalog == null) {
                fetchPodcastDetail(cleanUuid, forceRefresh = false, allowNetwork = true)
            } else {
                null
            }
        }

        val (fetchedMetaResult, fetchedUserResp) = coroutineScope {
            val metaDeferred = if (needsCatalog) {
                async {
                    val sendEtag = if (!forceRefresh) existingCatalog?.catalogEtag else null
                    val sendLastModified = if (!forceRefresh) existingCatalog?.catalogLastModified else null
                    runCatching {
                        api.fetchPodcastMetadataConditional(
                            podcastUuid = cleanUuid,
                            etag = sendEtag,
                            lastModified = sendLastModified,
                        )
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                }
            } else {
                null
            }
            val userDeferred = if (needsUserState) {
                async {
                    runCatching { api.fetchUserPodcastEpisodesResponse(cleanUuid) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                }
            } else {
                null
            }
            metaDeferred?.await() to userDeferred?.await()
        }

        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }

        val fetchedAtMs = clockMs()
        localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }

            var catalogChanged = false
            var userStateChanged = false
            val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }

            when (fetchedMetaResult) {
                is ConditionalFetchResult.NotModified -> {
                    if (existingCatalog != null) {
                        localStore.touchPodcastCatalogChecked(
                            podcastUuid = cleanUuid,
                            fetchedAtMs = fetchedAtMs,
                            etag = fetchedMetaResult.etag,
                            lastModified = fetchedMetaResult.lastModified,
                        )
                        synchronized(podcastDetailCacheLock) {
                            val ramEntry = podcastCatalogCache[cleanUuid]
                            if (ramEntry != null &&
                                ramEntry.ownerUserUuid == expectedSessionUuid &&
                                ramEntry.sessionEpoch == expectedEpoch
                            ) {
                                podcastCatalogCache[cleanUuid] = ramEntry.copy(
                                    diskFetchedAtMs = fetchedAtMs,
                                    isDirty = false,
                                    catalogEtag = fetchedMetaResult.etag?.takeIf { it.isNotBlank() }
                                        ?: ramEntry.catalogEtag,
                                    catalogLastModified = fetchedMetaResult.lastModified?.takeIf { it.isNotBlank() }
                                        ?: ramEntry.catalogLastModified,
                                    ramLoadedAtMs = fetchedAtMs,
                                )
                            }
                        }
                    }
                }
                is ConditionalFetchResult.Modified -> {
                    val (catalogEntity, episodeEntities) = FeedBackfillHelper.buildPersistedCatalogEntities(
                        podcastUuid = cleanUuid,
                        meta = fetchedMetaResult.value,
                        fallbackTitle = subscribed?.title.orEmpty(),
                        fallbackAuthor = subscribed?.author.orEmpty(),
                        fallbackArtUrl = subscribed?.thumbnailUrl,
                        artworkUrlProvider = { api.podcastArtworkUrl(it) },
                        etag = fetchedMetaResult.etag,
                        lastModified = fetchedMetaResult.lastModified,
                        fetchedAtMs = fetchedAtMs,
                    )
                    localStore.replacePodcastCatalog(catalogEntity, episodeEntities)
                    recordPersistedLatestEpisodeEpochIfValid(
                        podcastUuid = cleanUuid,
                        epochMs = catalogEntity.latestEpisodeEpochMs,
                        expectedEpoch = expectedEpoch,
                        expectedSessionUuid = expectedSessionUuid,
                    )
                    catalogChanged = true
                }
                null -> Unit
            }

            var cachedUserState: CachedUserPodcastState? = null
            if (fetchedUserResp != null) {
                val statesByUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
                for (ep in fetchedUserResp.episodes.orEmpty()) {
                    val clean = ep.uuid.trim()
                    if (clean.isNotEmpty()) statesByUuid[clean] = ep
                }
                if (localStore.applyUserPodcastEpisodeStates(cleanUuid, statesByUuid, fetchedAtMs)) {
                    userStateChanged = true
                }
                cachedUserState = putCachedUserPodcastState(
                    podcastUuid = cleanUuid,
                    response = fetchedUserResp,
                    fetchedAtMs = fetchedAtMs,
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
            }

            if (catalogChanged || userStateChanged) {
                synchronized(podcastDetailCacheLock) {
                    podcastCatalogCache.remove(cleanUuid)
                }
            }

            val refreshAttemptedAndCompletelyFailed = forceRefresh &&
                fetchedMetaResult == null &&
                fetchedUserResp == null

            if (catalogChanged || userStateChanged || (forceRefresh && !refreshAttemptedAndCompletelyFailed) || existingCatalog == null) {
                val persistedCatalog = localStore.getPodcastCatalog(cleanUuid)
                if (persistedCatalog != null) {
                    val persistedEpisodes = localStore.getPodcastEpisodes(cleanUuid)
                    val loaded = buildCachedPodcastCatalogFromEntities(
                        catalog = persistedCatalog,
                        episodes = persistedEpisodes,
                        fallbackTitle = subscribed?.title.orEmpty(),
                        fallbackAuthor = subscribed?.author.orEmpty(),
                        fallbackArtUrl = subscribed?.thumbnailUrl,
                        ramLoadedAtMs = fetchedAtMs,
                        ownerUserUuid = expectedSessionUuid,
                        sessionEpoch = expectedEpoch,
                    )
                    putCachedPodcastCatalog(loaded)
                    if (catalogChanged || userStateChanged) {
                        _detailMutationVersionFlow.update { it + 1L }
                    }
                    return@withLock buildDetailDataFromCatalogLocked(
                        catalog = loaded,
                        userState = cachedUserState ?: getCachedUserPodcastState(
                            podcastUuid = cleanUuid,
                            expectedEpoch = expectedEpoch,
                            expectedSessionUuid = expectedSessionUuid,
                            nowMs = fetchedAtMs,
                            allowStale = true,
                        ),
                    )
                }
                val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: api.podcastArtworkUrl(cleanUuid)
                return@withLock buildOfflinePodcastDetailFallback(
                    podcastUuid = cleanUuid,
                    subscribed = subscribed,
                    artUrl = artUrl,
                )
            }
            null
        }
    }

    suspend fun fetchPodcastDetail(
        podcastUuid: String,
        forceRefresh: Boolean = false,
        allowNetwork: Boolean = true,
    ): PodcastDetailData? = withContext(ioDispatcher) {
        val cleanUuid = podcastUuid.trim()
        val initialSession = authStore.currentSession
        if (cleanUuid.isEmpty() || !authStore.isLoggedIn || initialSession == null) {
            return@withContext null
        }
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid
        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }

        if (!allowNetwork) {
            return@withContext getCachedPodcastDetailInstant(cleanUuid)
        }

        if (forceRefresh) {
            val hasPersistedCatalog = localStore.getPodcastCatalog(cleanUuid) != null
            if (networkMonitor.isOnline) {
                return@withContext revalidatePodcastDetailIfStale(cleanUuid, forceRefresh = true)
            }
            if (hasPersistedCatalog) {
                // Offline forced refresh: report refresh failure (null) so UI keeps its persisted catalog and can toast.
                return@withContext null
            }
            return@withContext localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock null
                }
                val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
                val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: api.podcastArtworkUrl(cleanUuid)
                buildOfflinePodcastDetailFallback(
                    podcastUuid = cleanUuid,
                    subscribed = subscribed,
                    artUrl = artUrl,
                )
            }
        }

        val existingCatalog = localStore.getPodcastCatalog(cleanUuid)
        if (existingCatalog != null) {
            val nowMs = clockMs()
            val needsCatalog = existingCatalog.isDirty ||
                existingCatalog.catalogFetchedAtMs <= 0L ||
                (nowMs - existingCatalog.catalogFetchedAtMs) >= SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS
            val needsUserState = existingCatalog.userStateFetchedAtMs <= 0L ||
                (nowMs - existingCatalog.userStateFetchedAtMs) >= SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS
            if ((!needsCatalog && !needsUserState) || !networkMonitor.isOnline) {
                return@withContext getCachedPodcastDetailInstant(cleanUuid)
            }
            val refreshed = revalidatePodcastDetailIfStale(cleanUuid, forceRefresh = false)
            return@withContext refreshed ?: getCachedPodcastDetailInstant(cleanUuid)
        }

        if (networkMonitor.isOnline) {
            return@withContext revalidatePodcastDetailIfStale(cleanUuid, forceRefresh = false)
        }

        localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
            val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: api.podcastArtworkUrl(cleanUuid)
            buildOfflinePodcastDetailFallback(
                podcastUuid = cleanUuid,
                subscribed = subscribed,
                artUrl = artUrl,
            )
        }
    }

    private suspend fun buildDetailDataFromCatalogLocked(
        catalog: CachedPodcastCatalog,
        userState: CachedUserPodcastState?,
    ): PodcastDetailData {
        val cleanUuid = catalog.podcastUuid
        val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
        val artUrl = catalog.artworkUrl?.takeIf { it.isNotBlank() }
            ?: subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: api.podcastArtworkUrl(cleanUuid)
        val shouldApplyRamUserState = userState != null &&
            (!userState.isFromServer || userState.fetchedAtMs > catalog.userStateFetchedAtMs)
        val joined = if (shouldApplyRamUserState) {
            joinCatalogWithUserState(
                catalogEpisodes = catalog.episodes,
                userState = userState,
            )
        } else {
            catalog.episodes
        }
        val overlaid = applyLiveOverlaysToPodcastDetail(
            episodes = joined,
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
        )
        val resolvedTitle = catalog.title.ifBlank { subscribed?.title.orEmpty() }
        val resolvedAuthor = catalog.author.ifBlank { subscribed?.author.orEmpty() }
        return PodcastDetailData(
            podcastUuid = cleanUuid,
            title = resolvedTitle,
            author = resolvedAuthor,
            description = catalog.description,
            artworkUrl = artUrl,
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
            episodes = overlaid,
            isFromOfflineFallback = false,
        )
    }

    private suspend fun loadCatalogFromRamOrSqlite(
        cleanUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        preferRam: Boolean = true,
    ): CachedPodcastCatalog? {
        val nowMs = clockMs()
        if (preferRam) {
            getCachedPodcastCatalog(
                podcastUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                nowMs = nowMs,
                allowStale = false,
            )?.let { return it }
        }
        val persistedCatalog = localStore.getPodcastCatalog(cleanUuid) ?: return null
        val persistedEpisodes = localStore.getPodcastEpisodes(cleanUuid)
        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return null
        }
        val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
        val loaded = buildCachedPodcastCatalogFromEntities(
            catalog = persistedCatalog,
            episodes = persistedEpisodes,
            fallbackTitle = subscribed?.title.orEmpty(),
            fallbackAuthor = subscribed?.author.orEmpty(),
            fallbackArtUrl = subscribed?.thumbnailUrl,
            ramLoadedAtMs = clockMs(),
            ownerUserUuid = expectedSessionUuid,
            sessionEpoch = expectedEpoch,
        )
        recordPersistedLatestEpisodeEpochIfValid(
            podcastUuid = cleanUuid,
            epochMs = loaded.latestEpisodeEpochMs,
            expectedEpoch = expectedEpoch,
            expectedSessionUuid = expectedSessionUuid,
        )
        putCachedPodcastCatalog(loaded)
        return loaded
    }

    private fun joinCatalogWithUserState(
        catalogEpisodes: List<PodcastDetailEpisode>,
        userState: CachedUserPodcastState?,
    ): List<PodcastDetailEpisode> {
        val byUuid = userState?.episodesByUuid
        if (byUuid.isNullOrEmpty()) return catalogEpisodes
        return catalogEpisodes.map { ep ->
            val state = byUuid[ep.uuid] ?: return@map ep
            val durationSec = state.durationSecOrNull?.takeIf { it > 0L } ?: ep.durationSec
            val playedUpToMs = state.playedUpToMsOrNull ?: ep.playedUpToMs
            val playingStatus = EpisodePlayingStatus.fromCode(state.playingStatus).code
            ep.copy(
                durationSec = durationSec,
                playedUpToMs = playedUpToMs,
                playingStatus = playingStatus,
                isArchived = state.isDeleted ?: ep.isArchived,
                isStarred = state.starred ?: ep.isStarred,
            )
        }
    }

    private suspend fun buildOfflinePodcastDetailFallback(
        podcastUuid: String,
        subscribed: SubscribedPodcastEntity?,
        artUrl: String,
    ): PodcastDetailData? {
        val matchingQueue = localStore.getQueue().filter { it.podcastUuid == podcastUuid }
        val matchingFeed = localStore.getFeed().filter { it.podcastUuid == podcastUuid }
        if (subscribed == null && matchingQueue.isEmpty() && matchingFeed.isEmpty()) {
            return null
        }
        val showTitle = subscribed?.title?.takeIf { it.isNotBlank() }
            ?: matchingQueue.firstOrNull { it.podcastTitle.isNotBlank() }?.podcastTitle
            ?: matchingFeed.firstOrNull { it.podcastTitle.isNotBlank() }?.podcastTitle
            ?: cachedPodcastTitleProvider(podcastUuid).orEmpty()
        val showAuthor = subscribed?.author.orEmpty()

        val feedByUuid = matchingFeed.associateBy { it.uuid }
        val merged = LinkedHashMap<String, PodcastDetailEpisode>()
        for (q in matchingQueue) {
            val f = feedByUuid[q.uuid]
            val pubIso = q.publishedIso.ifBlank { f?.publishedIso.orEmpty() }
            val pubEpoch = f?.publishedEpochMs?.takeIf { it > 0L } ?: parsePublishedEpochMs(pubIso)
            merged[q.uuid] = PodcastDetailEpisode(
                uuid = q.uuid,
                podcastUuid = podcastUuid,
                podcastTitle = q.podcastTitle.ifBlank { showTitle },
                title = q.title.ifBlank { f?.title.orEmpty() },
                enclosureUrl = q.enclosureUrl.ifBlank { f?.enclosureUrl.orEmpty() },
                publishedIso = pubIso,
                publishedEpochMs = pubEpoch,
                durationSec = q.durationSec.takeIf { it > 0L } ?: f?.durationSec ?: 0L,
                playedUpToMs = q.playedUpToMs,
                playingStatus = q.playingStatus,
                isArchived = f?.isArchived ?: false,
                artworkUrl = q.artworkUrl ?: f?.artworkUrl ?: artUrl,
            )
        }
        for (f in matchingFeed) {
            if (f.uuid in merged) continue
            merged[f.uuid] = PodcastDetailEpisode(
                uuid = f.uuid,
                podcastUuid = podcastUuid,
                podcastTitle = f.podcastTitle.ifBlank { showTitle },
                title = f.title,
                enclosureUrl = f.enclosureUrl,
                publishedIso = f.publishedIso,
                publishedEpochMs = f.publishedEpochMs,
                durationSec = f.durationSec,
                playedUpToMs = f.playedUpToMs,
                playingStatus = f.playingStatus,
                isArchived = f.isArchived,
                artworkUrl = f.artworkUrl ?: artUrl,
            )
        }
        val overlaid = applyLiveOverlaysToPodcastDetail(
            episodes = merged.values.toList(),
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
        )
        return PodcastDetailData(
            podcastUuid = podcastUuid,
            title = showTitle,
            author = showAuthor,
            description = "",
            artworkUrl = artUrl,
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
            episodes = overlaid,
            isFromOfflineFallback = true,
        )
    }

    private suspend fun applyLiveOverlaysToPodcastDetail(
        episodes: List<PodcastDetailEpisode>,
        sortOrder: PodcastEpisodesSortOrder,
    ): List<PodcastDetailEpisode> {
        val nowMs = clockMs()
        val liveQueueByUuid = localStore.getQueue().associateBy { it.uuid }
        val liveFeedByUuid = localStore.getFeed().associateBy { it.uuid }
        val latestOutboxByUuid = LinkedHashMap<String, SyncOutboxEntity>()
        for (entry in localStore.getOutboxEntries()) {
            if (entry.type == OutboxActionType.EPISODE_PROGRESS ||
                entry.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                entry.type == OutboxActionType.EPISODE_MARK_UNPLAYED
            ) {
                latestOutboxByUuid[entry.episodeUuid] = entry
            }
        }

        val updated = episodes.map { ep ->
            val pending = latestOutboxByUuid[ep.uuid]
            val queued = liveQueueByUuid[ep.uuid]
            val feed = liveFeedByUuid[ep.uuid]
            val completedEntry = activeRecentlyCompleted(ep.uuid, nowMs)
            val replayedGrace = isWithinReplayGrace(ep.uuid, nowMs)

            val resolvedDurationSec = listOf(
                pending?.durationSec ?: 0L,
                completedEntry?.second ?: 0L,
                queued?.durationSec ?: 0L,
                feed?.durationSec ?: 0L,
                ep.durationSec,
            ).firstOrNull { it > 0L } ?: 0L

            val (playedUpToMs, playingStatus) = when {
                pending != null -> when (pending.type) {
                    OutboxActionType.EPISODE_MARK_PLAYED ->
                        (resolvedDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                    OutboxActionType.EPISODE_MARK_UNPLAYED ->
                        0L to EpisodePlayingStatus.NOT_PLAYED.code
                    else ->
                        (pending.positionSec.coerceAtLeast(0L) * 1000L) to
                            EpisodePlayingStatus.fromCode(pending.playingStatus).code
                }
                completedEntry != null ->
                    (resolvedDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                queued != null ->
                    queued.playedUpToMs to queued.playingStatus
                replayedGrace ->
                    if (feed != null && feed.playingStatus != EpisodePlayingStatus.COMPLETED.code) {
                        feed.playedUpToMs to feed.playingStatus
                    } else {
                        0L to EpisodePlayingStatus.NOT_PLAYED.code
                    }
                feed != null ->
                    feed.playedUpToMs to feed.playingStatus
                else -> ep.playedUpToMs to ep.playingStatus
            }

            ep.copy(
                durationSec = resolvedDurationSec,
                playedUpToMs = playedUpToMs,
                playingStatus = playingStatus,
            )
        }
        return sortPodcastDetailEpisodes(updated, sortOrder)
    }

    private fun sortPodcastDetailEpisodes(
        episodes: List<PodcastDetailEpisode>,
        sortOrder: PodcastEpisodesSortOrder,
    ): List<PodcastDetailEpisode> {
        val comparator = when (sortOrder) {
            PodcastEpisodesSortOrder.TITLE_ASC ->
                compareBy<PodcastDetailEpisode>({ it.title.lowercase() }, { it.uuid })
            PodcastEpisodesSortOrder.TITLE_DESC ->
                compareByDescending<PodcastDetailEpisode>({ it.title.lowercase() }).thenBy { it.uuid }
            PodcastEpisodesSortOrder.DATE_OLDEST ->
                compareBy<PodcastDetailEpisode>({ it.publishedEpochMs }, { it.uuid })
            PodcastEpisodesSortOrder.DATE_NEWEST ->
                compareByDescending<PodcastDetailEpisode>({ it.publishedEpochMs }).thenBy { it.uuid }
            PodcastEpisodesSortOrder.LENGTH_ASC ->
                compareBy<PodcastDetailEpisode>({ it.durationSec }, { it.uuid })
            PodcastEpisodesSortOrder.LENGTH_DESC ->
                compareByDescending<PodcastDetailEpisode>({ it.durationSec }).thenBy { it.uuid }
        }
        return episodes.sortedWith(comparator)
    }
}
