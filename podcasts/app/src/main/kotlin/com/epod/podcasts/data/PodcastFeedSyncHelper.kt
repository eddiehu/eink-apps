package com.epod.podcasts.data

import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Encapsulates Pocket Casts New Releases feed sync, subscribed podcast title resolution,
 * and reconciliation with live local queue/outbox/recently-completed playback state.
 */
internal class PodcastFeedSyncHelper(
    private val api: PocketCastsApi,
    private val authStore: AuthStore,
    private val localStore: PodcastLocalStore,
    private val localMutationMutex: Mutex,
    private val isFeedSyncingFlow: MutableStateFlow<Boolean>,
    private val clockMs: () -> Long,
    private val cachedPodcastMetadataTitle: (podcastUuid: String) -> String?,
    private val playbackBridgeProvider: () -> PlaybackSyncBridge?,
    private val activeRecentlyCompleted: (uuid: String, referenceMs: Long) -> Pair<Long, Long>?,
    private val clearRecentlyCompleted: (uuid: String) -> Unit,
    private val isWithinReplayGrace: (uuid: String, referenceMs: Long) -> Boolean,
) {
    private var lastFeedSyncEpochMs: Long = 0L
    private var lastPodcastListFetchEpochMs: Long = 0L
    private val subscribedPodcastTitlesCache = mutableMapOf<String, String>()

    fun resetCaches() {
        lastFeedSyncEpochMs = 0L
        lastPodcastListFetchEpochMs = 0L
        subscribedPodcastTitlesCache.clear()
    }

    fun isFeedStale(nowMs: Long): Boolean =
        lastFeedSyncEpochMs <= 0L || (nowMs - lastFeedSyncEpochMs) >= SyncCoordinator.FEED_SYNC_TTL_MS

    suspend fun syncFeedIfNeeded(
        syncStartedMs: Long,
        force: Boolean,
        flushedOutbox: FlushedOutboxSnapshot = FlushedOutboxSnapshot(),
    ) {
        val nowMs = clockMs()
        if (!force && !isFeedStale(nowMs)) return

        isFeedSyncingFlow.value = true
        try {
            val rawReleases = api.fetchNewReleases()
            val validReleases = rawReleases
                .filter { it.uuid.isNotBlank() && it.isDeleted != true }
                .distinctBy { it.uuid }

            val currentFeed = localStore.getFeed()
            val existingQueue = localStore.getQueue()
            val queueTitlesByPodcast = existingQueue
                .filter { it.podcastUuid.isNotBlank() && it.podcastTitle.isNotBlank() }
                .associate { it.podcastUuid to it.podcastTitle }
            val existingFeedByUuid = currentFeed.associateBy { it.uuid }

            fun resolveTitle(dto: NewReleaseEpisodeDto, podcastUuid: String): String {
                return dto.podcastTitle?.trim()?.takeIf { it.isNotEmpty() }
                    ?: subscribedPodcastTitlesCache[podcastUuid]
                    ?: queueTitlesByPodcast[podcastUuid]
                    ?: cachedPodcastMetadataTitle(podcastUuid)
                    ?: ""
            }

            val needsSubscribedPodcastList = validReleases.any { dto ->
                val podUuid = dto.resolvedPodcastUuid
                podUuid.isNotBlank() && resolveTitle(dto, podUuid).isBlank()
            }
            val listCheckMs = clockMs()
            if (needsSubscribedPodcastList &&
                (lastPodcastListFetchEpochMs <= 0L || (listCheckMs - lastPodcastListFetchEpochMs) >= SyncCoordinator.FEED_SYNC_TTL_MS)
            ) {
                val podcasts = runCatching { api.fetchSubscribedPodcasts() }
                    .onFailure { err ->
                        if (err is CancellationException) throw err
                        if (!authStore.isLoggedIn) throw err
                    }
                    .getOrNull()
                if (podcasts != null) {
                    lastPodcastListFetchEpochMs = listCheckMs
                    for (pod in podcasts) {
                        val pUuid = pod.uuid.trim()
                        val pTitle = pod.title?.trim().orEmpty()
                        if (pUuid.isNotEmpty() && pTitle.isNotEmpty()) {
                            subscribedPodcastTitlesCache[pUuid] = pTitle
                        }
                    }
                }
            }

            val playbackBridge = playbackBridgeProvider()
            localMutationMutex.withLock {
                val liveQueueByUuid = localStore.getQueue().associateBy { it.uuid }
                val outbox = localStore.getOutboxEntries()
                val pendingMarkPlayedByUuid = outbox
                    .filter { it.type == OutboxActionType.EPISODE_MARK_PLAYED }
                    .associateBy { it.episodeUuid }
                val pendingProgressByUuid = outbox
                    .filter { it.type == OutboxActionType.EPISODE_PROGRESS }
                    .associateBy { it.episodeUuid }

                val entities = validReleases.map { dto ->
                    val podcastUuid = dto.resolvedPodcastUuid
                    val resolvedTitle = resolveTitle(dto, podcastUuid)
                        .ifBlank { existingFeedByUuid[dto.uuid]?.podcastTitle.orEmpty() }
                    val publishedIso = dto.published?.trim().orEmpty()
                    val publishedEpochMs = parsePublishedEpochMs(publishedIso)
                    val dtoDurationSec = dto.duration?.takeIf { it.isFinite() && it >= 0.0 }?.toLong() ?: 0L
                    val dtoPlayedUpToMs = dto.playedUpTo
                        ?.takeIf { it.isFinite() && it >= 0.0 }
                        ?.let { (it * 1000.0).toLong() }
                        ?: 0L
                    val dtoPlayingStatus = EpisodePlayingStatus.fromCode(dto.playingStatus).code

                    val liveQueued = liveQueueByUuid[dto.uuid]
                    val pendingMarkPlayed = pendingMarkPlayedByUuid[dto.uuid]
                    val pendingProgress = pendingProgressByUuid[dto.uuid]
                    val isPendingPlayed = pendingMarkPlayed != null
                    val flushedProgress = flushedOutbox.uncompletedProgressByUuid[dto.uuid]
                    val flushedCompletedDuration = flushedOutbox.completedDurationsByUuid[dto.uuid]
                    val activeRecentlyCompleted = activeRecentlyCompleted(dto.uuid, syncStartedMs)

                    if (dtoPlayingStatus == EpisodePlayingStatus.COMPLETED.code) {
                        clearRecentlyCompleted(dto.uuid)
                    }

                    val finalDurationSec = listOf(
                        pendingMarkPlayed?.durationSec ?: 0L,
                        pendingProgress?.durationSec ?: 0L,
                        flushedCompletedDuration ?: 0L,
                        activeRecentlyCompleted?.second ?: 0L,
                        flushedProgress?.durationSec ?: 0L,
                        liveQueued?.durationSec ?: 0L,
                        dtoDurationSec,
                    ).firstOrNull { it > 0L } ?: 0L

                    val (finalPlayedUpToMs, finalStatus) = when {
                        isPendingPlayed -> (finalDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                        pendingProgress != null -> {
                            val posMs = (pendingProgress.positionSec.coerceAtLeast(0L)) * 1000L
                            val st = EpisodePlayingStatus.fromCode(pendingProgress.playingStatus).code
                            posMs to st
                        }
                        flushedCompletedDuration != null || activeRecentlyCompleted != null -> {
                            (finalDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                        }
                        flushedProgress != null -> {
                            if (liveQueued != null &&
                                (
                                    liveQueued.localModifiedAtMs >= flushedProgress.clientModifiedMs ||
                                        playbackBridge?.isActivelyPlaying(dto.uuid) == true
                                    )
                            ) {
                                liveQueued.playedUpToMs to liveQueued.playingStatus
                            } else {
                                val posMs = (flushedProgress.positionSec.coerceAtLeast(0L)) * 1000L
                                val st = EpisodePlayingStatus.fromCode(flushedProgress.playingStatus).code
                                posMs to st
                            }
                        }
                        liveQueued != null &&
                            (
                                isWithinReplayGrace(liveQueued.uuid, syncStartedMs) ||
                                    liveQueued.localModifiedAtMs > syncStartedMs ||
                                    playbackBridge?.isActivelyPlaying(dto.uuid) == true
                                ) -> {
                            liveQueued.playedUpToMs to liveQueued.playingStatus
                        }
                        else -> dtoPlayedUpToMs to dtoPlayingStatus
                    }

                    FeedEpisodeEntity(
                        uuid = dto.uuid,
                        podcastUuid = podcastUuid,
                        podcastTitle = resolvedTitle,
                        title = dto.title?.trim().orEmpty(),
                        enclosureUrl = dto.url?.trim().orEmpty(),
                        publishedIso = publishedIso,
                        publishedEpochMs = publishedEpochMs,
                        durationSec = finalDurationSec,
                        playedUpToMs = finalPlayedUpToMs,
                        playingStatus = finalStatus,
                        isArchived = dto.archived == true,
                        artworkUrl = podcastUuid.takeIf { it.isNotBlank() }?.let { api.podcastArtworkUrl(it) },
                    )
                }
                    .distinctBy { it.uuid }
                    .sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
                    .take(SyncCoordinator.MAX_FEED_EPISODES)

                localStore.replaceFeed(entities)
            }
            lastFeedSyncEpochMs = clockMs()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!authStore.isLoggedIn) throw t
        } finally {
            isFeedSyncingFlow.value = false
        }
    }
}
