package com.epod.podcasts.data

import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.UserPodcastEpisodeDto
import java.util.Collections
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
    val artworkUrl: String? = null,
    val episodes: List<PodcastDetailEpisode>,
    val latestEpisodeEpochMs: Long,
    val catalogEtag: String? = null,
    val catalogLastModified: String? = null,
    val diskFetchedAtMs: Long,
    val userStateFetchedAtMs: Long = 0L,
    val isDirty: Boolean = false,
    val ramLoadedAtMs: Long,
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
 * UI-observable state for SQLite-backed infinite Feed backfill.
 * `feed_episodes` stays capped to `/user/new_releases`; older pages stream from `podcast_episodes`.
 */
data class FeedBackfillState(
    val revealedEpisodes: List<FeedEpisodeEntity> = emptyList(),
    val isLoading: Boolean = false,
    val hasMore: Boolean = true,
    val errorMessage: String? = null,
)

/**
 * Pure feed merger combining Room's authoritative `user/new_releases` rows with SQLite-backed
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
 * SQLite-backed infinite Feed backfill coordinator.
 *
 * Fetches missing subscribed show catalogs from Pocket Casts' unauthenticated CDN once and persists
 * them to Room (`podcast_catalogs` + `podcast_episodes`), then serves keyset-paginated slices of
 * [pageSize] episodes directly from SQLite (zero large in-memory episode pool, full offline support)
 * with render-priority lazy per-show play-state hydration and silent background SWR for stale shows.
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
    private val persistCatalogFromBackfill: suspend (
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
        expectedEpoch: Long,
        expectedSessionUuid: String,
    ) -> Boolean = { catalog, episodes, expectedEpoch, expectedSessionUuid ->
        if (isSessionValid(expectedEpoch, expectedSessionUuid)) {
            localStore.replacePodcastCatalog(catalog, episodes)
            true
        } else {
            false
        }
    },
    private val persistUserStateFromBackfill: suspend (
        podcastUuid: String,
        response: PodcastEpisodesResponse,
        fetchedAtMs: Long,
        expectedEpoch: Long,
        expectedSessionUuid: String,
    ) -> Boolean = { podcastUuid, response, fetchedAtMs, expectedEpoch, expectedSessionUuid ->
        if (isSessionValid(expectedEpoch, expectedSessionUuid)) {
            val statesByUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
            for (ep in response.episodes.orEmpty()) {
                val clean = ep.uuid.trim()
                if (clean.isNotEmpty()) statesByUuid[clean] = ep
            }
            localStore.applyUserPodcastEpisodeStates(podcastUuid, statesByUuid, fetchedAtMs)
        } else {
            false
        }
    },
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
    private var resetGeneration: Long = 0L
    private var patchVersion: Long = 0L
    private var activeJob: Job? = null
    private val backgroundSwrJobs = ArrayList<Job>()
    private var revealedEpisodes: List<FeedEpisodeEntity> = emptyList()
    private val revealedUuids = HashSet<String>()
    private var cursorEpochMs: Long? = null
    private var cursorUuid: String? = null
    private val attemptedMissingShowUuids = HashSet<String>()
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
            // Single-flight guard: ignore concurrent requests while a fetch or page load is running.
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
            if (retry) {
                attemptedMissingShowUuids.clear()
            }

            val launchGen = ++generation
            val launchResetGen = resetGeneration
            _stateFlow.value = current.copy(
                isLoading = true,
                errorMessage = null,
            )
            val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                runLoadMorePage(
                    expectedGeneration = launchGen,
                    expectedResetGeneration = launchResetGen,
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
        val jobsToCancel: List<Job> = synchronized(stateLock) {
            generation++
            resetGeneration++
            val jobs = ArrayList<Job>(backgroundSwrJobs.size + 1)
            activeJob?.let(jobs::add)
            activeJob = null
            jobs.addAll(backgroundSwrJobs)
            backgroundSwrJobs.clear()
            revealedEpisodes = emptyList()
            revealedUuids.clear()
            cursorEpochMs = null
            cursorUuid = null
            attemptedMissingShowUuids.clear()
            localPatchByUuid.clear()
            _stateFlow.value = FeedBackfillState()
            jobs
        }
        for (job in jobsToCancel) {
            job.cancel()
        }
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
            val hasActiveJob = activeJob?.isActive == true || backgroundSwrJobs.any { it.isActive }
            val isRevealed = episodeUuid in revealedUuids
            if (!hasActiveJob && !isRevealed) {
                return
            }
            val nextVersion = ++patchVersion
            if (hasActiveJob) {
                localPatchByUuid[episodeUuid] = LocalEpisodePatch(
                    playedUpToMs = playedUpToMs,
                    playingStatus = playingStatus,
                    durationSec = durationSec,
                    version = nextVersion,
                )
            }
            if (!isRevealed) return
            val idx = revealedEpisodes.indexOfFirst { it.uuid == episodeUuid }
            if (idx < 0) return
            val existing = revealedEpisodes[idx]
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
            val nextRevealed = ArrayList(revealedEpisodes)
            nextRevealed[idx] = updated
            revealedEpisodes = nextRevealed
            _stateFlow.value = _stateFlow.value.copy(
                revealedEpisodes = nextRevealed,
            )
        }
    }

    private fun isGenerationCurrent(expectedGeneration: Long): Boolean =
        synchronized(stateLock) { generation == expectedGeneration }

    private fun isResetGenerationCurrent(expectedResetGeneration: Long): Boolean =
        synchronized(stateLock) { resetGeneration == expectedResetGeneration }

    private fun isStillValid(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ): Boolean = isGenerationCurrent(expectedGeneration) &&
        isSessionValid(expectedSessionEpoch, expectedSessionUuid)

    private fun isSwrStillValid(
        expectedResetGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ): Boolean = isResetGenerationCurrent(expectedResetGeneration) &&
        isSessionValid(expectedSessionEpoch, expectedSessionUuid)

    private suspend fun runLoadMorePage(
        expectedGeneration: Long,
        expectedResetGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ) {
        try {
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            // Step 1: Ensure subscribed podcasts list is loaded.
            var podcasts = currentSubscribedPodcasts()
            if (podcasts.isEmpty()) {
                podcasts = localStore.getSubscribedPodcasts()
            }
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }
            if (podcasts.isEmpty()) {
                if (!networkMonitor.isOnline) {
                    commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                    return
                }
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
                commitPageIfCurrent(
                    expectedGeneration = expectedGeneration,
                    expectedSessionEpoch = expectedSessionEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                    pageEpisodes = emptyList(),
                    hasMore = false,
                    nextCursorEpochMs = cursorEpochMs,
                    nextCursorUuid = cursorUuid,
                    patchVersionAtOverlay = synchronized(stateLock) { patchVersion },
                )
                return
            }

            // Step 2: Check which subscribed shows are NOT yet in podcast_catalogs in SQLite.
            val subscribedByUuid = LinkedHashMap<String, SubscribedPodcastEntity>(podcasts.size * 2)
            for (pod in podcasts) {
                val clean = pod.uuid.trim()
                if (clean.isNotEmpty() && clean !in subscribedByUuid) {
                    subscribedByUuid[clean] = pod
                }
            }
            val existingCatalogsByUuid = localStore.getAllPodcastCatalogs().associateBy { it.podcastUuid }
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            val previouslyAttempted = synchronized(stateLock) { HashSet(attemptedMissingShowUuids) }
            val missingShows = subscribedByUuid.values.filter { pod ->
                val clean = pod.uuid.trim()
                clean !in existingCatalogsByUuid && clean !in previouslyAttempted
            }
            val hasSubscribedCatalogs = existingCatalogsByUuid.keys.any { it in subscribedByUuid }

            // Offline with zero persisted subscribed catalogs -> fail fast so user gets retryable error.
            if (!networkMonitor.isOnline && !hasSubscribedCatalogs) {
                commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                return
            }

            // Step 3: If online and there are uncached subscribed shows, fetch ONLY those missing shows from CDN.
            val failedCount = AtomicInteger(0)
            if (networkMonitor.isOnline && missingShows.isNotEmpty()) {
                val succeededCount = AtomicInteger(0)
                val succeededShowUuids = Collections.synchronizedSet(HashSet<String>())
                val semaphore = Semaphore(concurrency.coerceAtLeast(1))
                coroutineScope {
                    for (pod in missingShows) {
                        val podUuid = pod.uuid.trim()
                        launch {
                            semaphore.withPermit {
                                if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                                    return@withPermit
                                }
                                val result = try {
                                    api.fetchPodcastMetadataConditional(
                                        podcastUuid = podUuid,
                                        etag = null,
                                        lastModified = null,
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Exception) {
                                    failedCount.incrementAndGet()
                                    return@withPermit
                                }
                                if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                                    return@withPermit
                                }
                                val modified = result as? ConditionalFetchResult.Modified<PodcastCacheInfoDto>
                                if (modified == null) {
                                    failedCount.incrementAndGet()
                                    return@withPermit
                                }
                                val (catalogEntity, episodeEntities) = buildPersistedCatalogEntities(
                                    podcastUuid = podUuid,
                                    meta = modified.value,
                                    fallbackTitle = pod.title,
                                    fallbackAuthor = pod.author,
                                    fallbackArtUrl = pod.thumbnailUrl,
                                    artworkUrlProvider = { api.podcastArtworkUrl(it) },
                                    etag = modified.etag,
                                    lastModified = modified.lastModified,
                                    fetchedAtMs = clockMs(),
                                )
                                val persisted = persistCatalogFromBackfill(
                                    catalogEntity,
                                    episodeEntities,
                                    expectedSessionEpoch,
                                    expectedSessionUuid,
                                )
                                if (persisted) {
                                    succeededCount.incrementAndGet()
                                    succeededShowUuids.add(podUuid)
                                }
                            }
                        }
                    }
                }
                if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                    return
                }
                if (!hasSubscribedCatalogs && succeededCount.get() == 0 && failedCount.get() > 0) {
                    commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                    return
                }
                if (succeededShowUuids.isNotEmpty()) {
                    synchronized(stateLock) {
                        if (generation == expectedGeneration) {
                            attemptedMissingShowUuids.addAll(succeededShowUuids)
                        }
                    }
                }
            }

            // Step 4: Keyset-paginated SQLite query excluding feed_episodes and already-revealed UUIDs.
            val feedUuids = HashSet<String>().apply {
                for (ep in localStore.getFeed()) {
                    val clean = ep.uuid.trim()
                    if (clean.isNotEmpty()) add(clean)
                }
            }
            val catalogsByUuid = localStore.getAllPodcastCatalogs().associateBy { it.podcastUuid }
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            val (initialRevealedUuids, initialCursorEpoch, initialCursorUuid) = synchronized(stateLock) {
                Triple(HashSet(revealedUuids), cursorEpochMs, cursorUuid)
            }
            val seenUuids = initialRevealedUuids
            var scanCursorEpoch = initialCursorEpoch
            var scanCursorUuid = initialCursorUuid
            val safePageSize = pageSize.coerceAtLeast(1)
            val collected = ArrayList<FeedEpisodeEntity>(safePageSize)
            var foundMoreAfterPage = false
            var exhaustedDb = false

            while (true) {
                if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                    return
                }
                val chunkLimit = maxOf((safePageSize - collected.size) + 1, 64)
                val chunk = localStore.getBackfillEpisodesPage(
                    beforeEpochMs = scanCursorEpoch,
                    beforeUuid = scanCursorUuid,
                    limit = chunkLimit,
                )
                if (chunk.size < chunkLimit) {
                    exhaustedDb = true
                }
                if (chunk.isEmpty()) {
                    exhaustedDb = true
                    break
                }

                for (row in chunk) {
                    val epUuid = row.uuid.trim()
                    val podUuid = row.podcastUuid.trim()
                    val isEligible = epUuid.isNotEmpty() &&
                        podUuid.isNotEmpty() &&
                        podUuid in subscribedByUuid &&
                        epUuid !in feedUuids &&
                        epUuid !in seenUuids

                    if (collected.size < safePageSize) {
                        scanCursorEpoch = row.publishedEpochMs
                        scanCursorUuid = row.uuid
                        if (isEligible) {
                            seenUuids.add(epUuid)
                            val showTitle = subscribedByUuid[podUuid]?.title?.takeIf { it.isNotBlank() }
                                ?: catalogsByUuid[podUuid]?.title.orEmpty()
                            collected.add(
                                FeedEpisodeEntity(
                                    uuid = epUuid,
                                    podcastUuid = podUuid,
                                    podcastTitle = showTitle,
                                    title = row.title,
                                    enclosureUrl = row.enclosureUrl,
                                    publishedIso = row.publishedIso,
                                    publishedEpochMs = row.publishedEpochMs,
                                    durationSec = row.durationSec,
                                    playedUpToMs = row.playedUpToMs,
                                    playingStatus = row.playingStatus,
                                    isArchived = row.isArchived,
                                    artworkUrl = api.podcastArtworkUrl(podUuid),
                                ),
                            )
                        }
                    } else {
                        if (isEligible) {
                            foundMoreAfterPage = true
                            break
                        } else {
                            // Advance cursor past skipped rows so the next page doesn't rescan them.
                            scanCursorEpoch = row.publishedEpochMs
                            scanCursorUuid = row.uuid
                        }
                    }
                }

                if (collected.size >= safePageSize) {
                    if (foundMoreAfterPage || exhaustedDb) break
                } else if (exhaustedDb) {
                    break
                }
            }

            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            if (collected.isEmpty() && !foundMoreAfterPage && (failedCount.get() > 0 || (!networkMonitor.isOnline && missingShows.isNotEmpty()))) {
                commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                return
            }

            // Step 5: Render-priority lazy play-state hydration for ONLY unique shows in this slice.
            val uniqueSliceShows = collected.mapNotNullTo(LinkedHashSet()) {
                it.podcastUuid.trim().takeIf(String::isNotEmpty)
            }
            val nowMs = clockMs()
            val neverHydratedShows = ArrayList<String>()
            val staleShows = ArrayList<String>()
            for (podUuid in uniqueSliceShows) {
                val userStateFetchedAt = catalogsByUuid[podUuid]?.userStateFetchedAtMs ?: 0L
                when {
                    userStateFetchedAt <= 0L -> neverHydratedShows.add(podUuid)
                    (nowMs - userStateFetchedAt) >= SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS ->
                        staleShows.add(podUuid)
                    // Fresh shows (< 20m): zero network calls!
                }
            }

            val patchVersionAtOverlay = synchronized(stateLock) { patchVersion }
            val hydratedResponses = if (neverHydratedShows.isNotEmpty() && networkMonitor.isOnline) {
                hydrateShowsUserState(
                    podcastUuids = neverHydratedShows,
                    expectedGeneration = expectedGeneration,
                    expectedSessionEpoch = expectedSessionEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
            } else {
                emptyMap()
            }
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            val withHydratedUserState = if (hydratedResponses.isEmpty()) {
                collected
            } else {
                collected.map { ep ->
                    val byUuid = hydratedResponses[ep.podcastUuid]
                    applyUserStateMapToFeedEpisode(ep, byUuid)
                }
            }
            val overlaidSlice = applyLiveLocalPlaybackState(withHydratedUserState)
            if (!isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)) {
                return
            }

            val committed = commitPageIfCurrent(
                expectedGeneration = expectedGeneration,
                expectedSessionEpoch = expectedSessionEpoch,
                expectedSessionUuid = expectedSessionUuid,
                pageEpisodes = overlaidSlice,
                hasMore = foundMoreAfterPage,
                nextCursorEpochMs = scanCursorEpoch,
                nextCursorUuid = scanCursorUuid,
                patchVersionAtOverlay = patchVersionAtOverlay,
            )

            // Silent background SWR for stale shows (already revealed immediately from SQLite!).
            if (committed && staleShows.isNotEmpty() && networkMonitor.isOnline) {
                launchStaleShowsBackgroundSwr(
                    staleShows = staleShows,
                    expectedResetGeneration = expectedResetGeneration,
                    expectedSessionEpoch = expectedSessionEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            commitErrorIfCurrent(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
        } finally {
            synchronized(stateLock) {
                if (generation == expectedGeneration) {
                    activeJob = null
                    if (backgroundSwrJobs.none { it.isActive }) {
                        localPatchByUuid.clear()
                    }
                    if (_stateFlow.value.isLoading) {
                        _stateFlow.value = _stateFlow.value.copy(isLoading = false)
                    }
                }
            }
        }
    }

    private suspend fun hydrateShowsUserState(
        podcastUuids: List<String>,
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ): Map<String, Map<String, UserPodcastEpisodeDto>> {
        if (podcastUuids.isEmpty() || !networkMonitor.isOnline) return emptyMap()
        val fetchLock = Any()
        val resolvedByPodcast = HashMap<String, Map<String, UserPodcastEpisodeDto>>(podcastUuids.size * 2)
        val semaphore = Semaphore(userStateHydrationConcurrency.coerceAtLeast(1))
        coroutineScope {
            for (podUuid in podcastUuids) {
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
                            // Degrade gracefully when a show's user-state fetch fails.
                            return@withPermit
                        }
                        if (resp == null ||
                            !authStore.isLoggedIn ||
                            !isStillValid(expectedGeneration, expectedSessionEpoch, expectedSessionUuid)
                        ) {
                            return@withPermit
                        }
                        persistUserStateFromBackfill(
                            podUuid,
                            resp,
                            clockMs(),
                            expectedSessionEpoch,
                            expectedSessionUuid,
                        )
                        val byUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
                        for (ep in resp.episodes.orEmpty()) {
                            val clean = ep.uuid.trim()
                            if (clean.isNotEmpty()) byUuid[clean] = ep
                        }
                        synchronized(fetchLock) {
                            resolvedByPodcast[podUuid] = byUuid
                        }
                    }
                }
            }
        }
        return resolvedByPodcast
    }

    private fun launchStaleShowsBackgroundSwr(
        staleShows: List<String>,
        expectedResetGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ) {
        lateinit var job: Job
        job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                val semaphore = Semaphore(userStateHydrationConcurrency.coerceAtLeast(1))
                coroutineScope {
                    for (podUuid in staleShows) {
                        launch {
                            semaphore.withPermit {
                                if (!authStore.isLoggedIn ||
                                    !networkMonitor.isOnline ||
                                    !isSwrStillValid(expectedResetGeneration, expectedSessionEpoch, expectedSessionUuid)
                                ) {
                                    return@withPermit
                                }
                                val patchVersionBeforeFetch = synchronized(stateLock) { patchVersion }
                                val resp = try {
                                    api.fetchUserPodcastEpisodesResponse(podUuid)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    return@withPermit
                                }
                                if (resp == null ||
                                    !authStore.isLoggedIn ||
                                    !isSwrStillValid(expectedResetGeneration, expectedSessionEpoch, expectedSessionUuid)
                                ) {
                                    return@withPermit
                                }
                                val changed = persistUserStateFromBackfill(
                                    podUuid,
                                    resp,
                                    clockMs(),
                                    expectedSessionEpoch,
                                    expectedSessionUuid,
                                )
                                if (!changed ||
                                    !isSwrStillValid(expectedResetGeneration, expectedSessionEpoch, expectedSessionUuid)
                                ) {
                                    return@withPermit
                                }
                                val byUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
                                for (ep in resp.episodes.orEmpty()) {
                                    val clean = ep.uuid.trim()
                                    if (clean.isNotEmpty()) byUuid[clean] = ep
                                }
                                val matchingRevealed = synchronized(stateLock) {
                                    if (resetGeneration != expectedResetGeneration ||
                                        !isSessionValid(expectedSessionEpoch, expectedSessionUuid)
                                    ) {
                                        return@withPermit
                                    }
                                    revealedEpisodes.filter { it.podcastUuid == podUuid }
                                }
                                if (matchingRevealed.isEmpty()) return@withPermit
                                val updatedCandidates = matchingRevealed.map { ep ->
                                    applyUserStateMapToFeedEpisode(ep, byUuid)
                                }
                                val overlaidCandidates = applyLiveLocalPlaybackState(updatedCandidates)
                                val overlaidByUuid = overlaidCandidates.associateBy { it.uuid }
                                synchronized(stateLock) {
                                    if (resetGeneration != expectedResetGeneration ||
                                        !isSessionValid(expectedSessionEpoch, expectedSessionUuid)
                                    ) {
                                        return@synchronized
                                    }
                                    var mutated = false
                                    val nextRevealed = revealedEpisodes.map { ep ->
                                        val candidate = overlaidByUuid[ep.uuid] ?: return@map ep
                                        val patch = localPatchByUuid[ep.uuid]
                                        val finalEp = if (patch != null && patch.version > patchVersionBeforeFetch) {
                                            candidate.copy(
                                                playedUpToMs = patch.playedUpToMs,
                                                playingStatus = patch.playingStatus,
                                                durationSec = patch.durationSec.takeIf { it > 0L } ?: candidate.durationSec,
                                            )
                                        } else {
                                            candidate
                                        }
                                        if (finalEp != ep) mutated = true
                                        finalEp
                                    }
                                    if (mutated) {
                                        revealedEpisodes = nextRevealed
                                        _stateFlow.value = _stateFlow.value.copy(
                                            revealedEpisodes = nextRevealed,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Silent background SWR never disrupts revealed episodes.
            } finally {
                synchronized(stateLock) {
                    backgroundSwrJobs.removeAll { it === job || !it.isActive }
                    if (activeJob?.isActive != true && backgroundSwrJobs.isEmpty()) {
                        localPatchByUuid.clear()
                    }
                }
            }
        }
        val shouldStart = synchronized(stateLock) {
            if (resetGeneration == expectedResetGeneration &&
                isSessionValid(expectedSessionEpoch, expectedSessionUuid)
            ) {
                backgroundSwrJobs.add(job)
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            job.start()
        } else {
            job.cancel()
        }
    }

    private fun applyUserStateMapToFeedEpisode(
        ep: FeedEpisodeEntity,
        byUuid: Map<String, UserPodcastEpisodeDto>?,
    ): FeedEpisodeEntity {
        val dto = byUuid?.get(ep.uuid) ?: return ep
        val durationSec = dto.durationSecOrNull?.takeIf { it > 0L } ?: ep.durationSec
        val playedUpToMs = dto.playedUpToMsOrNull ?: ep.playedUpToMs
        val playingStatus = EpisodePlayingStatus.fromCode(dto.playingStatus).code
        val isArchived = dto.isDeleted ?: ep.isArchived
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
            val replayedGrace = isWithinReplayGrace(ep.uuid, nowMs)
            if (pending == null && queued == null && completedEntry == null && !replayedGrace) {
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
    }

    private fun commitPageIfCurrent(
        expectedGeneration: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
        pageEpisodes: List<FeedEpisodeEntity>,
        hasMore: Boolean,
        nextCursorEpochMs: Long?,
        nextCursorUuid: String?,
        patchVersionAtOverlay: Long,
    ): Boolean {
        return synchronized(stateLock) {
            if (generation != expectedGeneration ||
                !isSessionValid(expectedSessionEpoch, expectedSessionUuid)
            ) {
                return@synchronized false
            }
            val commitPatchVersion = patchVersion
            val patchedPage = if (localPatchByUuid.isEmpty()) {
                pageEpisodes
            } else {
                pageEpisodes.map { ep ->
                    val patch = localPatchByUuid[ep.uuid]
                    if (patch == null || patch.version <= patchVersionAtOverlay) {
                        ep
                    } else {
                        ep.copy(
                            playedUpToMs = patch.playedUpToMs,
                            playingStatus = patch.playingStatus,
                            durationSec = patch.durationSec.takeIf { it > 0L } ?: ep.durationSec,
                        )
                    }
                }
            }
            if (backgroundSwrJobs.none { it.isActive }) {
                localPatchByUuid.entries.removeAll { it.value.version <= commitPatchVersion }
            }

            val combined = ArrayList<FeedEpisodeEntity>(revealedEpisodes.size + patchedPage.size)
            combined.addAll(revealedEpisodes)
            for (ep in patchedPage) {
                if (revealedUuids.add(ep.uuid)) {
                    combined.add(ep)
                }
            }
            revealedEpisodes = combined
            cursorEpochMs = nextCursorEpochMs
            cursorUuid = nextCursorUuid
            activeJob = null
            _stateFlow.value = FeedBackfillState(
                revealedEpisodes = combined,
                isLoading = false,
                hasMore = hasMore,
                errorMessage = null,
            )
            true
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
            if (backgroundSwrJobs.none { it.isActive }) {
                localPatchByUuid.clear()
            }
            _stateFlow.value = _stateFlow.value.copy(
                isLoading = false,
                hasMore = true,
                errorMessage = ERROR_LOAD_FAILED,
            )
        }
    }

    companion object {
        const val ERROR_LOAD_FAILED = "Couldn't load older episodes."

        internal fun buildPersistedCatalogEntities(
            podcastUuid: String,
            meta: PodcastCacheInfoDto,
            fallbackTitle: String = "",
            fallbackAuthor: String = "",
            fallbackArtUrl: String? = null,
            artworkUrlProvider: (String) -> String,
            etag: String? = null,
            lastModified: String? = null,
            fetchedAtMs: Long,
        ): Pair<PodcastCatalogEntity, List<PodcastEpisodeEntity>> {
            val cleanUuid = podcastUuid.trim()
            val showTitle = meta.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackTitle.trim()
            val showAuthor = meta.author?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackAuthor.trim()
            val showDescription = meta.description?.trim().orEmpty()
            val artUrl = fallbackArtUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: artworkUrlProvider(cleanUuid)
            val episodes = meta.episodes.orEmpty()
                .asSequence()
                .mapNotNull { ep ->
                    val epUuid = ep.uuid.trim()
                    if (epUuid.isEmpty()) return@mapNotNull null
                    val publishedIso = ep.published?.trim().orEmpty()
                    PodcastEpisodeEntity(
                        uuid = epUuid,
                        podcastUuid = cleanUuid,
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
                        isStarred = false,
                    )
                }
                .distinctBy { it.uuid }
                .sortedWith(PODCAST_EPISODE_REVERSE_CHRONO_COMPARATOR)
                .take(MAX_PERSISTED_EPISODES_PER_SHOW)
                .toList()
            val latestEpochMs = episodes.maxOfOrNull { it.publishedEpochMs } ?: 0L
            val catalog = PodcastCatalogEntity(
                podcastUuid = cleanUuid,
                title = showTitle,
                author = showAuthor,
                description = showDescription,
                artworkUrl = artUrl,
                latestEpisodeEpochMs = latestEpochMs,
                catalogEtag = etag?.trim()?.takeIf { it.isNotEmpty() },
                catalogLastModified = lastModified?.trim()?.takeIf { it.isNotEmpty() },
                catalogFetchedAtMs = fetchedAtMs,
                userStateFetchedAtMs = 0L,
                isDirty = false,
            )
            return catalog to episodes
        }
    }
}
