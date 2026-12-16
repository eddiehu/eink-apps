package com.epod.podcasts.data

import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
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
 * once per session into a bounded in-memory pool ([maxPoolEpisodes]) and reveals pages of
 * [pageSize] episodes on demand as the user scrolls past the end of `user/new_releases`.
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
    private val clockMs: () -> Long,
    private val maxPoolEpisodes: Int = SyncCoordinator.FEED_BACKFILL_MAX_POOL_EPISODES,
    private val pageSize: Int = SyncCoordinator.FEED_BACKFILL_PAGE_SIZE,
    private val concurrency: Int = SyncCoordinator.FEED_BACKFILL_CONCURRENCY,
) {
    private val stateLock = Any()
    private var generation: Long = 0L
    private var activeJob: Job? = null
    private var poolBuilt: Boolean = false
    private var pool: List<FeedEpisodeEntity> = emptyList()
    private var poolIndexByUuid: Map<String, Int> = emptyMap()
    private var revealedCount: Int = 0

    private val _stateFlow = MutableStateFlow(FeedBackfillState())
    val stateFlow: StateFlow<FeedBackfillState> = _stateFlow.asStateFlow()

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
            // Single-flight guard: ignore concurrent requests while a fetch is already running.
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

            // Step A: Fast page slice from already-built in-memory session pool (zero network calls).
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
                val safePageSize = pageSize.coerceAtLeast(1)
                revealedCount = minOf(revealedCount + safePageSize, pool.size)
                _stateFlow.value = FeedBackfillState(
                    revealedEpisodes = pool.take(revealedCount),
                    isLoading = false,
                    hasMore = revealedCount < pool.size,
                    errorMessage = null,
                )
                return@synchronized null
            }

            // Step B: One-time per-session CDN fan-out.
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
            pool = emptyList()
            poolIndexByUuid = emptyMap()
            revealedCount = 0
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
    ) {
        if (episodeUuid.isBlank()) return
        synchronized(stateLock) {
            val idx = poolIndexByUuid[episodeUuid] ?: return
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
                commitPoolIfCurrent(
                    expectedGeneration = expectedGeneration,
                    expectedSessionEpoch = expectedSessionEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                    sortedPool = emptyList(),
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
                            val showTitle = pod.title.ifBlank { dto.title?.trim().orEmpty() }
                            val artworkUrl = api.podcastArtworkUrl(podUuid)
                            val rawEpisodes = dto.episodes.orEmpty()
                            if (rawEpisodes.isEmpty() || safePoolCap == 0) {
                                return@withPermit
                            }
                            synchronized(mergeLock) {
                                for (ep in rawEpisodes) {
                                    val epUuid = ep.uuid.trim()
                                    if (epUuid.isEmpty() || epUuid in baseUuids || epUuid in inHeapUuids) {
                                        continue
                                    }
                                    val publishedIso = ep.published?.trim().orEmpty()
                                    val entity = FeedEpisodeEntity(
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
            val overlaid = applyLiveLocalPlaybackState(rawSorted)
            commitPoolIfCurrent(
                expectedGeneration = expectedGeneration,
                expectedSessionEpoch = expectedSessionEpoch,
                expectedSessionUuid = expectedSessionUuid,
                sortedPool = overlaid,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
        } finally {
            synchronized(stateLock) {
                if (generation == expectedGeneration) {
                    activeJob = null
                    if (_stateFlow.value.isLoading) {
                        _stateFlow.value = _stateFlow.value.copy(isLoading = false)
                    }
                }
            }
        }
    }

    private suspend fun applyLiveLocalPlaybackState(
        episodes: List<FeedEpisodeEntity>,
    ): List<FeedEpisodeEntity> {
        if (episodes.isEmpty()) return episodes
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
        return episodes.map { ep ->
            val pending = latestOutboxByUuid[ep.uuid]
            val queued = liveQueueByUuid[ep.uuid]
            val completedEntry = activeRecentlyCompleted(ep.uuid, nowMs)
            if (pending == null && queued == null && completedEntry == null) {
                ep
            } else {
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
                    else -> ep.playedUpToMs to ep.playingStatus
                }
                ep.copy(
                    durationSec = resolvedDurationSec,
                    playedUpToMs = playedUpToMs,
                    playingStatus = playingStatus,
                )
            }
        }
    }

    private fun commitPoolIfCurrent(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
        sortedPool: List<FeedEpisodeEntity>,
    ) {
        synchronized(stateLock) {
            if (generation != expectedGeneration ||
                !isSessionValid(expectedSessionEpoch, expectedSessionUuid)
            ) {
                return
            }
            val safePageSize = pageSize.coerceAtLeast(1)
            val indexMap = HashMap<String, Int>(sortedPool.size * 2)
            sortedPool.forEachIndexed { idx, ep -> indexMap[ep.uuid] = idx }
            pool = sortedPool
            poolIndexByUuid = indexMap
            poolBuilt = true
            revealedCount = minOf(safePageSize, sortedPool.size)
            activeJob = null
            _stateFlow.value = FeedBackfillState(
                revealedEpisodes = sortedPool.take(revealedCount),
                isLoading = false,
                hasMore = revealedCount < sortedPool.size,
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
