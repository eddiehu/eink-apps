package com.epod.podcasts.data.sync

import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.data.db.FEED_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailEpisode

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
