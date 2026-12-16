package com.epod.podcasts.data

import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.UserPodcastEpisodeDto
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class CachedPodcastCatalog(
    val podcastUuid: String,
    val title: String,
    val author: String,
    val description: String,
    val episodes: List<PodcastDetailEpisode>,
    val latestEpisodeEpochMs: Long,
    val fetchedAtMs: Long,
    val ownerUserUuid: String,
    val sessionEpoch: Long,
)

internal data class CachedUserPodcastState(
    val episodesByUuid: Map<String, UserPodcastEpisodeDto>,
    val fetchedAtMs: Long,
    val ownerUserUuid: String,
    val sessionEpoch: Long,
    val isFromServer: Boolean = true,
)

/**
 * UI-observable state for ephemeral, in-memory CDN feed backfill.
 * Backfill episodes are never persisted to SQLite (`feed_episodes` stays capped to `/user/new_releases`).
 */
data class FeedBackfillState(
    val revealedEpisodes: List<FeedEpisodeEntity> = emptyList(),
    val isLoading: Boolean = false,
    val hasMore: Boolean = true,
    val errorMessage: String? = null,
)

/**
 * Pure feed merger combining Room's authoritative `user/new_releases` rows with in-memory CDN
 * backfill episodes. Room rows always win on UUID collisions and the output is strictly ordered
 * by [FEED_REVERSE_CHRONO_COMPARATOR].
 */
fun mergeFeedWithBackfill(
    roomFeed: List<FeedEpisodeEntity>,
    backfillEpisodes: List<FeedEpisodeEntity>,
): List<FeedEpisodeEntity> {
    if (backfillEpisodes.isEmpty()) return roomFeed
    if (roomFeed.isEmpty()) {
        return backfillEpisodes
            .filter { it.uuid.isNotBlank() }
            .distinctBy { it.uuid }
            .sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
    }
    val merged = LinkedHashMap<String, FeedEpisodeEntity>(roomFeed.size + backfillEpisodes.size)
    for (ep in roomFeed) {
        if (ep.uuid.isNotBlank() && ep.uuid !in merged) {
            merged[ep.uuid] = ep
        }
    }
    for (ep in backfillEpisodes) {
        if (ep.uuid.isNotBlank() && ep.uuid !in merged) {
            merged[ep.uuid] = ep
        }
    }
    return merged.values.sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
}

/**
 * Session-scoped, zero-SQLite CDN feed backfill coordinator.
 *
 * Fetches full per-podcast catalogs from Pocket Casts' unauthenticated CDN (`cache.pocketcasts.com`)
 * once per session into a bounded in-memory pool ([maxPoolEpisodes]), sharing parsed catalogs with
 * [SyncCoordinator]'s session catalog cache, and reveals pages of [pageSize] episodes on demand
 * with lazy per-show Pocket Casts play-status hydration before publishing each slice.
 */
internal class FeedBackfillHelper(
    private val api: PocketCastsApi,
    private val authStore: AuthStore,
    private val localStore: PodcastLocalStore,
    private val networkMonitor: NetworkMonitor,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val currentSubscribedPodcasts: () -> List<SubscribedPodcastEntity>,
    private val syncSubscribedPodcastsIfEmpty: suspend () -> Result<List<SubscribedPodcastEntity>>,
    private val currentSessionEpoch: () -> Long,
    private val isSessionValid: (expectedEpoch: Long, expectedSessionUuid: String?) -> Boolean,
    private val activeRecentlyCompleted: (uuid: String, referenceMs: Long) -> Pair<Long, Long>?,
    private val isWithinReplayGrace: (uuid: String, referenceMs: Long) -> Boolean = { _, _ -> false },
    private val clockMs: () -> Long,
    private val getFreshPodcastCatalog: (podcastUuid: String, expectedEpoch: Long, expectedSessionUuid: String) -> CachedPodcastCatalog? = { _, _, _ -> null },
    private val putCachedPodcastCatalog: (catalog: CachedPodcastCatalog) -> Unit = {},
    private val buildCachedPodcastCatalog: ((podcastUuid: String, meta: PodcastCacheInfoDto, fallbackTitle: String, fallbackAuthor: String, fallbackArtUrl: String?, fetchedAtMs: Long, ownerUserUuid: String, sessionEpoch: Long) -> CachedPodcastCatalog)? = null,
    private val getFreshUserPodcastState: (podcastUuid: String, expectedEpoch: Long, expectedSessionUuid: String) -> CachedUserPodcastState? = { _, _, _ -> null },
    private val getAnyUserPodcastState: (podcastUuid: String, expectedEpoch: Long, expectedSessionUuid: String) -> CachedUserPodcastState? = { _, _, _ -> null },
    private val putCachedUserPodcastState: (podcastUuid: String, response: PodcastEpisodesResponse, fetchedAtMs: Long, expectedEpoch: Long, expectedSessionUuid: String) -> CachedUserPodcastState? = { _, _, _, _, _ -> null },
    private val maxPoolEpisodes: Int = SyncCoordinator.FEED_BACKFILL_MAX_POOL_EPISODES,
    private val pageSize: Int = SyncCoordinator.FEED_BACKFILL_PAGE_SIZE,
    private val concurrency: Int = SyncCoordinator.FEED_BACKFILL_CONCURRENCY,
    private val userStateHydrationConcurrency: Int = SyncCoordinator.FEED_BACKFILL_USER_STATE_CONCURRENCY,
) {
    private data class LocalEpisodePatch(
        val playedUpToMs: Long,
        val playingStatus: Int,
        val durationSec: Long,
        val version: Long,
    )

    private val stateLock = Any()
    private var generation: Long = 0L
    private var patchVersion: Long = 0L
    private var activeJob: Job? = null
    private var poolBuilt: Boolean = false
    private var poolBuiltAtMs: Long = 0L
    private var pool: List<FeedEpisodeEntity> = emptyList()
    private var poolIndexByUuid: Map<String, Int> = emptyMap()
    private var revealedCount: Int = 0
    private val unrevealedLocalOverlayUuids = HashSet<String>()
    private val localPatchByUuid = HashMap<String, LocalEpisodePatch>()

    private val _stateFlow = MutableStateFlow(FeedBackfillState())
    val stateFlow: StateFlow<FeedBackfillState> = _stateFlow.asStateFlow()

    fun hasPendingLocalPatches(): Boolean = synchronized(stateLock) {
        localPatchByUuid.isNotEmpty()
    }

    fun loadMore(retry: Boolean = false) {
        val session = authStore.currentSession
        if (!authStore.isLoggedIn || session == null || session.uuid.isBlank()) {
            return
        }
        val expectedSessionEpoch = currentSessionEpoch()
        val expectedSessionUuid = session.uuid

        val jobToStart: Job? = synchronized(stateLock) {
            if (!isSessionValid(expectedSessionEpoch, expectedSessionUuid)) {
                return@synchronized null
            }
            val current = _stateFlow.value
            // Single-flight guard: ignore concurrent requests while a fetch or slice hydration is running.
            if (current.isLoading || activeJob?.isActive == true) {
                return@synchronized null
            }
            // Latch errors and exhaustion until explicit manual retry or reset.
            if (current.errorMessage != null && !retry) {
                return@synchronized null
            }
            if (!current.hasMore && !retry) {
                return@synchronized null
            }

            // Step A: Slice from already-built in-memory session pool, lazily hydrating uncached shows.
            if (poolBuilt) {
                if (revealedCount >= pool.size) {
                    _stateFlow.value = FeedBackfillState(
                        revealedEpisodes = pool,
                        isLoading = false,
                        hasMore = false,
                        errorMessage = null,
                    )
                    return@synchronized null
                }
                val startIdx = revealedCount
                val safePageSize = pageSize.coerceAtLeast(1)
                val targetRevealedCount = minOf(startIdx + safePageSize, pool.size)
                val slice = pool.subList(startIdx, targetRevealedCount)
                val uniquePodcasts = slice.mapNotNullTo(LinkedHashSet()) {
                    it.podcastUuid.trim().takeIf(String::isNotEmpty)
                }
                val missingUserStatePodcasts = uniquePodcasts.filter { podUuid ->
                    getFreshUserPodcastState(podUuid, expectedSessionEpoch, expectedSessionUuid) == null
                }

                // Synchronous/instant slice when every show in this page already has fresh user state (or offline).
                if (missingUserStatePodcasts.isEmpty() || !networkMonitor.isOnline) {
                    var nextPool: ArrayList<FeedEpisodeEntity>? = null
                    for (idx in startIdx until targetRevealedCount) {
                        val ep = pool[idx]
                        val consumedPatch = localPatchByUuid.remove(ep.uuid)
                        val hadPoolOverlay = unrevealedLocalOverlayUuids.remove(ep.uuid)
                        if (consumedPatch != null) {
                            continue
                        }
                        val userState = getAnyUserPodcastState(
                            ep.podcastUuid,
                            expectedSessionEpoch,
                            expectedSessionUuid,
                        )
                        if (hadPoolOverlay &&
                            (userState == null || !userState.isFromServer || userState.fetchedAtMs <= poolBuiltAtMs)
                        ) {
                            continue
                        }
                        val updated = applyUserStateToFeedEpisode(ep, userState)
                        if (updated != ep) {
                            val mutable = nextPool ?: ArrayList(pool).also { nextPool = it }
                            mutable[idx] = updated
                        }
                    }
                    if (nextPool != null) {
                        pool = nextPool!!
                    }
                    revealedCount = targetRevealedCount
                    _stateFlow.value = FeedBackfillState(
                        revealedEpisodes = pool.take(revealedCount),
                        isLoading = false,
                        hasMore = revealedCount < pool.size,
                        errorMessage = null,
                    )
                    return@synchronized null
                }

                val launchGen = ++generation
                val sliceSnapshot = slice.toList()
                _stateFlow.value = current.copy(
                    isLoading = true,
                    errorMessage = null,
                )
                val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                    runSliceHydration(
                        expectedGeneration = launchGen,
                        expectedSessionEpoch = expectedSessionEpoch,
                        expectedSessionUuid = expectedSessionUuid,
                        startIdx = startIdx,
                        targetRevealedCount = targetRevealedCount,
                        sliceSnapshot = sliceSnapshot,
                    )
                }
                activeJob = job
                return@synchronized job
            }

            // Step B: One-time per-session CDN fan-out + initial slice play-status hydration.
            val launchGen = ++generation
            _stateFlow.value = current.copy(
                isLoading = true,
                errorMessage = null,
            )
            val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                runBackfillFetch(
                    expectedGeneration = launchGen,
                    expectedSessionEpoch = expectedSessionEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
            }
            activeJob = job
            job
        }
        jobToStart?.start()
    }

    fun reset() {
        val jobToCancel: Job? = synchronized(stateLock) {
            generation++
            val prev = activeJob
            activeJob = null
            poolBuilt = false
            poolBuiltAtMs = 0L
            pool = emptyList()
            poolIndexByUuid = emptyMap()
            revealedCount = 0
            unrevealedLocalOverlayUuids.clear()
            localPatchByUuid.clear()
            _stateFlow.value = FeedBackfillState()
            prev
        }
        jobToCancel?.cancel()
    }

    fun patchEpisodePlaybackState(
        episodeUuid: String,
        playedUpToMs: Long,
        playingStatus: Int,
        durationSec: Long,
        expectedSessionEpoch: Long? = null,
        expectedSessionUuid: String? = null,
    ) {
        if (episodeUuid.isBlank()) return
        synchronized(stateLock) {
            if (expectedSessionEpoch != null && !isSessionValid(expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            val idx = poolIndexByUuid[episodeUuid]
            val hasActiveJob = activeJob?.isActive == true
            // Do not accumulate stale pre-backfill patches before a pool is built or a job is running.
            if (!hasActiveJob && idx == null) {
                return
            }
            val nextVersion = ++patchVersion
            if (hasActiveJob || (idx != null && idx >= revealedCount)) {
                localPatchByUuid[episodeUuid] = LocalEpisodePatch(
                    playedUpToMs = playedUpToMs,
                    playingStatus = playingStatus,
                    durationSec = durationSec,
                    version = nextVersion,
                )
            }
            if (idx == null) return
            val existing = pool.getOrNull(idx) ?: return
            val resolvedDurationSec = durationSec.takeIf { it > 0L } ?: existing.durationSec
            if (existing.playedUpToMs == playedUpToMs &&
                existing.playingStatus == playingStatus &&
                existing.durationSec == resolvedDurationSec
            ) {
                return
            }
            val updated = existing.copy(
                playedUpToMs = playedUpToMs,
                playingStatus = playingStatus,
                durationSec = resolvedDurationSec,
            )
            val nextPool = ArrayList(pool)
            nextPool[idx] = updated
            pool = nextPool
            if (idx < revealedCount) {
                _stateFlow.value = _stateFlow.value.copy(
                    revealedEpisodes = nextPool.take(revealedCount),
                )
            }
        }
    }

    private fun isGenerationCurrent(expectedGeneration: Long): Boolean =
        synchronized(stateLock) { generation == expectedGeneration }

    private fun isStillValid(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ): Boolean = isGenerationCurrent(expectedGeneration) &&
        isSessionValid(expectedSessionEpoch, expectedSessionUuid)

    private suspend fun runSliceHydration(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
        startIdx: Int,
        targetRevealedCount: Int,
        sliceSnapshot: List<FeedEpisodeEntity>,
    ) {
        try {
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            val patchVersionAtOverlay = synchronized(stateLock) { patchVersion }
            val userStatesByPodcast = hydrateMissingUserStates(
                slice = sliceSnapshot,
                expectedGeneration = expectedGeneration,
                expectedSessionEpoch = expectedSessionEpoch,
                expectedSessionUuid = expectedSessionUuid,
            )
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            val userApplied = sliceSnapshot.map { ep ->
                val state = userStatesByPodcast[ep.podcastUuid]
                    ?: getAnyUserPodcastState(ep.podcastUuid, expectedSessionEpoch, expectedSessionUuid)
                applyUserStateToFeedEpisode(ep, state)
            }
            val (overlaidSlice, _) = applyLiveLocalPlaybackState(userApplied)
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            synchronized(stateLock) {
                if (generation != expectedGeneration ||
                    !isSessionValid(expectedSessionEpoch, expectedSessionUuid) ||
                    !poolBuilt ||
                    targetRevealedCount > pool.size
                ) {
                    return
                }
                val commitPatchVersion = patchVersion
                val nextPool = ArrayList(pool)
                for (offset in overlaidSlice.indices) {
                    val idx = startIdx + offset
                    var ep = overlaidSlice[offset]
                    val patch = localPatchByUuid[ep.uuid]
                    if (patch != null && patch.version > patchVersionAtOverlay) {
                        ep = ep.copy(
                            playedUpToMs = patch.playedUpToMs,
                            playingStatus = patch.playingStatus,
                            durationSec = patch.durationSec.takeIf { it > 0L } ?: ep.durationSec,
                        )
                    }
                    nextPool[idx] = ep
                    unrevealedLocalOverlayUuids.remove(ep.uuid)
                }
                // Prune patches covered by this commit (except future unrevealed pool episodes).
                localPatchByUuid.entries.removeAll { (uuid, patch) ->
                    if (patch.version > commitPatchVersion) {
                        false
                    } else {
                        val idx = poolIndexByUuid[uuid]
                        idx == null || idx < targetRevealedCount
                    }
                }
                pool = nextPool
                revealedCount = targetRevealedCount
                activeJob = null
                _stateFlow.value = FeedBackfillState(
                    revealedEpisodes = nextPool.take(revealedCount),
                    isLoading = false,
                    hasMore = revealedCount < nextPool.size,
                    errorMessage = null,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            synchronized(stateLock) {
                if (generation == expectedGeneration &&
                    isSessionValid(expectedSessionEpoch, expectedSessionUuid) &&
                    poolBuilt &&
                    targetRevealedCount <= pool.size
                ) {
                    val commitPatchVersion = patchVersion
                    for (idx in startIdx until targetRevealedCount) {
                        unrevealedLocalOverlayUuids.remove(pool[idx].uuid)
                    }
                    localPatchByUuid.entries.removeAll { (uuid, patch) ->
                        if (patch.version > commitPatchVersion) {
                            false
                        } else {
                            val idx = poolIndexByUuid[uuid]
                            idx == null || idx < targetRevealedCount
                        }
                    }
                    revealedCount = targetRevealedCount
                    activeJob = null
                    _stateFlow.value = FeedBackfillState(
                        revealedEpisodes = pool.take(revealedCount),
                        isLoading = false,
                        hasMore = revealedCount < pool.size,
                        errorMessage = null,
                    )
                }
            }
        } finally {
            synchronized(stateLock) {
                if (generation == expectedGeneration) {
                    activeJob = null
                    if (!poolBuilt) {
                        localPatchByUuid.clear()
                    }
                    if (_stateFlow.value.isLoading) {
                        _stateFlow.value = _stateFlow.value.copy(isLoading = false)
                    }
                }
            }
        }
    }

    private suspend fun runBackfillFetch(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ) {
        try {
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            if (!networkMonitor.isOnline) {
                commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                return
            }

            var podcasts = currentSubscribedPodcasts()
            if (podcasts.isEmpty()) {
                podcasts = localStore.getSubscribedPodcasts()
            }
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            if (podcasts.isEmpty()) {
                val syncResult = syncSubscribedPodcastsIfEmpty()
                if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                    return
                }
                podcasts = localStore.getSubscribedPodcasts()
                if (podcasts.isEmpty() && syncResult.isFailure) {
                    commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                    return
                }
            }
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            if (podcasts.isEmpty()) {
                val emptyPatchVersion = synchronized(stateLock) { patchVersion }
                commitPoolIfCurrent(
                    expectedGeneration = expectedGeneration,
                    expectedSessionEpoch = expectedSessionEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                    sortedPool = emptyList(),
                    protectedUuids = emptySet(),
                    patchVersionAtOverlay = emptyPatchVersion,
                )
                return
            }

            val baseUuids = HashSet<String>().apply {
                for (ep in localStore.getFeed()) {
                    val clean = ep.uuid.trim()
                    if (clean.isNotEmpty()) add(clean)
                }
            }
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            val safePoolCap = maxPoolEpisodes.coerceAtLeast(0)
            val mergeLock = Any()
            val worstFirstComparator = FEED_REVERSE_CHRONO_COMPARATOR.reversed()
            val heap = PriorityQueue<FeedEpisodeEntity>(
                minOf(safePoolCap.coerceAtLeast(1), 256),
                worstFirstComparator,
            )
            val inHeapUuids = HashSet<String>()
            val succeededCount = AtomicInteger(0)
            val failedCount = AtomicInteger(0)
            val semaphore = Semaphore(concurrency.coerceAtLeast(1))

            coroutineScope {
                for (pod in podcasts) {
                    val podUuid = pod.uuid.trim()
                    if (podUuid.isEmpty()) continue
                    launch {
                        semaphore.withPermit {
                            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                                return@withPermit
                            }
                            val cachedCatalog = getFreshPodcastCatalog(
                                podUuid,
                                expectedSessionEpoch,
                                expectedSessionUuid,
                            )
                            val showTitle: String
                            val artworkUrl = api.podcastArtworkUrl(podUuid)
                            val candidateEpisodes: List<FeedEpisodeEntity>
                            if (cachedCatalog != null) {
                                succeededCount.incrementAndGet()
                                if (cachedCatalog.episodes.isEmpty() || safePoolCap == 0) {
                                    return@withPermit
                                }
                                showTitle = pod.title.ifBlank { cachedCatalog.title }
                                candidateEpisodes = cachedCatalog.episodes.map { ep ->
                                    FeedEpisodeEntity(
                                        uuid = ep.uuid,
                                        podcastUuid = podUuid,
                                        podcastTitle = showTitle,
                                        title = ep.title,
                                        enclosureUrl = ep.enclosureUrl,
                                        publishedIso = ep.publishedIso,
                                        publishedEpochMs = ep.publishedEpochMs,
                                        durationSec = ep.durationSec,
                                        playedUpToMs = 0L,
                                        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                                        isArchived = false,
                                        artworkUrl = artworkUrl,
                                    )
                                }
                            } else {
                                val dto = try {
                                    api.fetchPodcastMetadata(podUuid, episodeUuid = null)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Exception) {
                                    failedCount.incrementAndGet()
                                    return@withPermit
                                }
                                if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                                    return@withPermit
                                }
                                if (dto == null) {
                                    failedCount.incrementAndGet()
                                    return@withPermit
                                }
                                succeededCount.incrementAndGet()
                                val builtCatalog = buildCachedPodcastCatalog?.invoke(
                                    podUuid,
                                    dto,
                                    pod.title,
                                    pod.author,
                                    pod.thumbnailUrl,
                                    clockMs(),
                                    expectedSessionUuid,
                                    expectedSessionEpoch,
                                )
                                if (builtCatalog != null) {
                                    putCachedPodcastCatalog(builtCatalog)
                                    if (builtCatalog.episodes.isEmpty() || safePoolCap == 0) {
                                        return@withPermit
                                    }
                                    showTitle = pod.title.ifBlank { builtCatalog.title }
                                    candidateEpisodes = builtCatalog.episodes.map { ep ->
                                        FeedEpisodeEntity(
                                            uuid = ep.uuid,
                                            podcastUuid = podUuid,
                                            podcastTitle = showTitle,
                                            title = ep.title,
                                            enclosureUrl = ep.enclosureUrl,
                                            publishedIso = ep.publishedIso,
                                            publishedEpochMs = ep.publishedEpochMs,
                                            durationSec = ep.durationSec,
                                            playedUpToMs = 0L,
                                            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                                            isArchived = false,
                                            artworkUrl = artworkUrl,
                                        )
                                    }
                                } else {
                                    showTitle = pod.title.ifBlank { dto.title?.trim().orEmpty() }
                                    val rawEpisodes = dto.episodes.orEmpty()
                                    if (rawEpisodes.isEmpty() || safePoolCap == 0) {
                                        return@withPermit
                                    }
                                    candidateEpisodes = rawEpisodes.mapNotNull { ep ->
                                        val epUuid = ep.uuid.trim()
                                        if (epUuid.isEmpty()) return@mapNotNull null
                                        val publishedIso = ep.published?.trim().orEmpty()
                                        FeedEpisodeEntity(
                                            uuid = epUuid,
                                            podcastUuid = podUuid,
                                            podcastTitle = showTitle,
                                            title = ep.title?.trim().orEmpty(),
                                            enclosureUrl = ep.url?.trim().orEmpty(),
                                            publishedIso = publishedIso,
                                            publishedEpochMs = parsePublishedEpochMs(publishedIso),
                                            durationSec = ep.duration
                                                ?.takeIf { it.isFinite() && it >= 0.0 }
                                                ?.toLong()
                                                ?: 0L,
                                            playedUpToMs = 0L,
                                            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                                            isArchived = false,
                                            artworkUrl = artworkUrl,
                                        )
                                    }
                                }
                            }
                            synchronized(mergeLock) {
                                for (entity in candidateEpisodes) {
                                    val epUuid = entity.uuid
                                    if (epUuid.isEmpty() || epUuid in baseUuids || epUuid in inHeapUuids) {
                                        continue
                                    }
                                    if (heap.size < safePoolCap) {
                                        heap.add(entity)
                                        inHeapUuids.add(epUuid)
                                    } else {
                                        val worst = heap.peek()
                                        if (worst != null && FEED_REVERSE_CHRONO_COMPARATOR.compare(entity, worst) < 0) {
                                            val evicted = heap.poll()
                                            if (evicted != null) {
                                                inHeapUuids.remove(evicted.uuid)
                                            }
                                            heap.add(entity)
                                            inHeapUuids.add(epUuid)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            if (succeededCount.get() == 0 && failedCount.get() > 0) {
                commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                return
            }

            val rawSorted = synchronized(mergeLock) {
                heap.sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
            }
            val safePageSize = pageSize.coerceAtLeast(1)
            val initialRevealCount = minOf(safePageSize, rawSorted.size)
            val initialSlice = rawSorted.subList(0, initialRevealCount)
            val patchVersionAtOverlay = synchronized(stateLock) { patchVersion }
            val userStatesByPodcast = hydrateMissingUserStates(
                slice = initialSlice,
                expectedGeneration = expectedGeneration,
                expectedSessionEpoch = expectedSessionEpoch,
                expectedSessionUuid = expectedSessionUuid,
            )
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            val withInitialUserState = if (initialRevealCount > 0) {
                ArrayList<FeedEpisodeEntity>(rawSorted.size).apply {
                    for (idx in rawSorted.indices) {
                        val ep = rawSorted[idx]
                        if (idx < initialRevealCount) {
                            val state = userStatesByPodcast[ep.podcastUuid]
                                ?: getAnyUserPodcastState(ep.podcastUuid, expectedSessionEpoch, expectedSessionUuid)
                            add(applyUserStateToFeedEpisode(ep, state))
                        } else {
                            add(ep)
                        }
                    }
                }
            } else {
                rawSorted
            }
            val (overlaid, protectedUuids) = applyLiveLocalPlaybackState(withInitialUserState)
            commitPoolIfCurrent(
                expectedGeneration = expectedGeneration,
                expectedSessionEpoch = expectedSessionEpoch,
                expectedSessionUuid = expectedSessionUuid,
                sortedPool = overlaid,
                protectedUuids = protectedUuids,
                patchVersionAtOverlay = patchVersionAtOverlay,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
        } finally {
            synchronized(stateLock) {
                if (generation == expectedGeneration) {
                    activeJob = null
                    if (!poolBuilt) {
                        localPatchByUuid.clear()
                    }
                    if (_stateFlow.value.isLoading) {
                        _stateFlow.value = _stateFlow.value.copy(isLoading = false)
                    }
                }
            }
        }
    }

    private suspend fun hydrateMissingUserStates(
        slice: List<FeedEpisodeEntity>,
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ): Map<String, CachedUserPodcastState> {
        if (slice.isEmpty()) return emptyMap()
        val uniquePodcasts = slice.mapNotNullTo(LinkedHashSet()) {
            it.podcastUuid.trim().takeIf(String::isNotEmpty)
        }
        if (uniquePodcasts.isEmpty()) return emptyMap()

        val resolvedByPodcast = HashMap<String, CachedUserPodcastState>(uniquePodcasts.size * 2)
        val toFetch = ArrayList<String>()
        for (podUuid in uniquePodcasts) {
            val cached = getFreshUserPodcastState(podUuid, expectedSessionEpoch, expectedSessionUuid)
            if (cached != null) {
                resolvedByPodcast[podUuid] = cached
            } else {
                toFetch.add(podUuid)
            }
        }
        if (toFetch.isEmpty() || !networkMonitor.isOnline) {
            return resolvedByPodcast
        }

        val fetchLock = Any()
        val semaphore = Semaphore(userStateHydrationConcurrency.coerceAtLeast(1))
        coroutineScope {
            for (podUuid in toFetch) {
                launch {
                    semaphore.withPermit {
                        if (!authStore.isLoggedIn ||
                            !isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                        ) {
                            return@withPermit
                        }
                        val resp = try {
                            api.fetchUserPodcastEpisodesResponse(podUuid)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // Degrade gracefully to CDN-only when a show's user-state fetch fails.
                            return@withPermit
                        }
                        if (resp == null ||
                            !authStore.isLoggedIn ||
                            !isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                        ) {
                            return@withPermit
                        }
                        val cached = putCachedUserPodcastState(
                            podUuid,
                            resp,
                            clockMs(),
                            expectedSessionEpoch,
                            expectedSessionUuid,
                        )
                        if (cached != null) {
                            synchronized(fetchLock) {
                                resolvedByPodcast[podUuid] = cached
                            }
                        }
                    }
                }
            }
        }
        return resolvedByPodcast
    }

    private fun applyUserStateToFeedEpisode(
        ep: FeedEpisodeEntity,
        userState: CachedUserPodcastState?,
    ): FeedEpisodeEntity {
        val dto = userState?.episodesByUuid?.get(ep.uuid) ?: return ep
        val durationSec = dto.durationSecOrNull?.takeIf { it > 0L } ?: ep.durationSec
        val playedUpToMs = dto.playedUpToMsOrNull ?: ep.playedUpToMs
        val playingStatus = EpisodePlayingStatus.fromCode(dto.playingStatus).code
        val isArchived = dto.isDeleted == true
        if (ep.durationSec == durationSec &&
            ep.playedUpToMs == playedUpToMs &&
            ep.playingStatus == playingStatus &&
            ep.isArchived == isArchived
        ) {
            return ep
        }
        return ep.copy(
            durationSec = durationSec,
            playedUpToMs = playedUpToMs,
            playingStatus = playingStatus,
            isArchived = isArchived,
        )
    }

    private suspend fun applyLiveLocalPlaybackState(
        episodes: List<FeedEpisodeEntity>,
    ): Pair<List<FeedEpisodeEntity>, Set<String>> {
        if (episodes.isEmpty()) return episodes to emptySet()
        val nowMs = clockMs()
        val liveQueueByUuid = localStore.getQueue().associateBy { it.uuid }
        val latestOutboxByUuid = LinkedHashMap<String, SyncOutboxEntity>()
        for (entry in localStore.getOutboxEntries()) {
            if (entry.type == OutboxActionType.EPISODE_PROGRESS ||
                entry.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                entry.type == OutboxActionType.EPISODE_MARK_UNPLAYED
            ) {
                latestOutboxByUuid[entry.episodeUuid] = entry
            }
        }
        val protectedUuids = HashSet<String>()
        val mapped = episodes.map { ep ->
            val pending = latestOutboxByUuid[ep.uuid]
            val queued = liveQueueByUuid[ep.uuid]
            val completedEntry = activeRecentlyCompleted(ep.uuid, nowMs)
            val replayedGrace = isWithinReplayGrace(ep.uuid, nowMs)
            if (pending == null && queued == null && completedEntry == null && !replayedGrace) {
                ep
            } else {
                protectedUuids.add(ep.uuid)
                val resolvedDurationSec = listOf(
                    pending?.durationSec ?: 0L,
                    completedEntry?.second ?: 0L,
                    queued?.durationSec ?: 0L,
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
                        0L to EpisodePlayingStatus.NOT_PLAYED.code
                    else -> ep.playedUpToMs to ep.playingStatus
                }
                ep.copy(
                    durationSec = resolvedDurationSec,
                    playedUpToMs = playedUpToMs,
                    playingStatus = playingStatus,
                )
            }
        }
        return mapped to protectedUuids
    }

    private fun commitPoolIfCurrent(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
        sortedPool: List<FeedEpisodeEntity>,
        protectedUuids: Set<String>,
        patchVersionAtOverlay: Long,
    ) {
        synchronized(stateLock) {
            if (generation != expectedGeneration ||
                !isSessionValid(expectedSessionEpoch, expectedSessionUuid)
            ) {
                return
            }
            val commitPatchVersion = patchVersion
            val safePageSize = pageSize.coerceAtLeast(1)
            val concurrentlyPatchedUuids = HashSet<String>()
            val patchedPool = if (localPatchByUuid.isEmpty()) {
                sortedPool
            } else {
                sortedPool.map { ep ->
                    val patch = localPatchByUuid[ep.uuid]
                    if (patch == null || patch.version <= patchVersionAtOverlay) {
                        ep
                    } else {
                        concurrentlyPatchedUuids.add(ep.uuid)
                        ep.copy(
                            playedUpToMs = patch.playedUpToMs,
                            playingStatus = patch.playingStatus,
                            durationSec = patch.durationSec.takeIf { it > 0L } ?: ep.durationSec,
                        )
                    }
                }
            }
            // Single-flight: no other job is active, so prune all patches covered by this commit.
            localPatchByUuid.entries.removeAll { it.value.version <= commitPatchVersion }
            val indexMap = HashMap<String, Int>(patchedPool.size * 2)
            patchedPool.forEachIndexed { idx, ep -> indexMap[ep.uuid] = idx }
            val initialRevealed = minOf(safePageSize, patchedPool.size)
            unrevealedLocalOverlayUuids.clear()
            if (protectedUuids.isNotEmpty() || concurrentlyPatchedUuids.isNotEmpty()) {
                for (idx in initialRevealed until patchedPool.size) {
                    val uuid = patchedPool[idx].uuid
                    if (uuid in protectedUuids || uuid in concurrentlyPatchedUuids) {
                        unrevealedLocalOverlayUuids.add(uuid)
                    }
                }
            }
            poolBuiltAtMs = clockMs()
            pool = patchedPool
            poolIndexByUuid = indexMap
            poolBuilt = true
            revealedCount = initialRevealed
            activeJob = null
            _stateFlow.value = FeedBackfillState(
                revealedEpisodes = patchedPool.take(revealedCount),
                isLoading = false,
                hasMore = revealedCount < patchedPool.size,
                errorMessage = null,
            )
        }
    }

    private fun commitErrorIfCurrent(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ) {
        synchronized(stateLock) {
            if (generation != expectedGeneration ||
                !isSessionValid(expectedSessionEpoch, expectedSessionUuid)
            ) {
                return
            }
            activeJob = null
            if (!poolBuilt) {
                localPatchByUuid.clear()
            }
            _stateFlow.value = FeedBackfillState(
                revealedEpisodes = emptyList(),
                isLoading = false,
                hasMore = true,
                errorMessage = ERROR_LOAD_FAILED,
            )
        }
    }

    companion object {
        const val ERROR_LOAD_FAILED = "Couldn't load older episodes."
    }
}
