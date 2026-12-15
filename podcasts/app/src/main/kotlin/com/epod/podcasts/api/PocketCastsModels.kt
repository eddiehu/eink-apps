package com.epod.podcasts.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object PocketCastsConstants {
    const val DEFAULT_API_BASE_URL = "https://api.pocketcasts.com"
    const val DEFAULT_CACHE_BASE_URL = "https://cache.pocketcasts.com"
    const val DEFAULT_STATIC_BASE_URL = "https://static.pocketcasts.com"

    const val SCOPE_MOBILE = "mobile"
    const val SYNC_API_VERSION = "2"

    /**
     * Exact action codes from upstream `au.com.shiftyjelly.pocketcasts.models.entity.UpNextChange`.
     * - ACTION_PLAY_NOW (1): Moves/inserts episode at index 0, bumping previous index 0 down to index 1.
     * - ACTION_PLAY_NEXT (2): Moves/inserts episode at index 1 (immediately after Now Playing).
     * - ACTION_PLAY_LAST (3): Appends/moves episode to the end of Up Next.
     * - ACTION_REMOVE (4): Removes episode from Up Next.
     * - ACTION_REPLACE (5): Replaces the entire Up Next list with `UpNextChangeDto.episodes`.
     */
    const val UP_NEXT_ACTION_PLAY_NOW = 1
    const val UP_NEXT_ACTION_PLAY_NEXT = 2
    const val UP_NEXT_ACTION_PLAY_LAST = 3
    const val UP_NEXT_ACTION_REMOVE = 4
    const val UP_NEXT_ACTION_REPLACE = 5
}

/**
 * Pocket Casts per-podcast `episodesSortOrder` codes returned by `/user/podcast/episodes`.
 */
enum class PodcastEpisodesSortOrder(val code: Int) {
    TITLE_ASC(1),
    TITLE_DESC(2),
    DATE_OLDEST(3),
    DATE_NEWEST(4),
    LENGTH_ASC(5),
    LENGTH_DESC(6),
    ;

    companion object {
        fun fromCode(code: Int?): PodcastEpisodesSortOrder =
            entries.firstOrNull { it.code == code } ?: DATE_NEWEST
    }
}

enum class EpisodePlayingStatus(val code: Int) {
    NOT_PLAYED(1),
    IN_PROGRESS(2),
    COMPLETED(3),
    ;

    companion object {
        fun fromCode(code: Int?): EpisodePlayingStatus = when (code) {
            1 -> NOT_PLAYED
            2 -> IN_PROGRESS
            3 -> COMPLETED
            else -> NOT_PLAYED
        }
    }
}

@Serializable
data class LoginPocketCastsRequest(
    val email: String,
    val password: String,
    val scope: String = PocketCastsConstants.SCOPE_MOBILE,
)

@Serializable
data class LoginTokenRequest(
    @SerialName("grant_type") val grantType: String = "refresh_token",
    @SerialName("refresh_token") val refreshToken: String,
)

@Serializable
data class LoginTokenResponse(
    val email: String = "",
    val uuid: String = "",
    val isNew: Boolean = false,
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String = "Bearer",
    val expiresIn: Int = 0,
)

@Serializable
data class ApiErrorResponse(
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
    val message: String? = null,
    val messageId: String? = null,
)

@Serializable
data class UpNextSyncRequest(
    val deviceTime: Long,
    val version: String = PocketCastsConstants.SYNC_API_VERSION,
    val upNext: UpNextPayload,
)

@Serializable
data class UpNextPayload(
    val serverModified: Long,
    val changes: List<UpNextChangeDto>,
)

@Serializable
data class UpNextChangeDto(
    val action: Int,
    val modified: Long,
    val uuid: String? = null,
    val title: String? = null,
    val url: String? = null,
    val published: String? = null,
    val podcast: String? = null,
    val episodes: List<UpNextChangeEpisodeDto>? = null,
)

@Serializable
data class UpNextChangeEpisodeDto(
    val uuid: String,
    val title: String? = null,
    val url: String? = null,
    val podcast: String? = null,
    val published: String? = null,
)

@Serializable
data class UpNextSyncResponse(
    val serverModified: Long = 0L,
    val episodes: List<UpNextEpisodeDto>? = null,
) {
    fun hasChanged(existingServerModified: Long): Boolean {
        return serverModified != 0L && serverModified != existingServerModified
    }
}

@Serializable
data class UpNextEpisodeDto(
    val uuid: String,
    val title: String? = null,
    val url: String? = null,
    val podcast: String? = null,
    val published: String? = null,
)

/**
 * Matches upstream `EpisodeSyncRequest` posted to `/sync/update_episode`.
 * `position` and `duration` are in whole seconds.
 */
@Serializable
data class EpisodeSyncRequest(
    val uuid: String,
    val podcast: String,
    val position: Long,
    val duration: Long,
    val status: Int,
)

@Serializable
data class PodcastEpisodesRequest(
    @SerialName("uuid") val podcastUuid: String,
)

@Serializable
data class NewReleasesResponse(
    val total: Int? = null,
    val episodes: List<NewReleaseEpisodeDto>? = null,
)

@Serializable
data class NewReleaseEpisodeDto(
    val uuid: String = "",
    val podcastUuid: String? = null,
    @SerialName("podcast") val podcast: String? = null,
    val podcastTitle: String? = null,
    val title: String? = null,
    val url: String? = null,
    val published: String? = null,
    val duration: Double? = null,
    val playedUpTo: Double? = null,
    val playingStatus: Int? = null,
    val isDeleted: Boolean? = null,
    val archived: Boolean? = null,
) {
    val resolvedPodcastUuid: String
        get() = podcastUuid?.trim()?.takeIf { it.isNotEmpty() }
            ?: podcast?.trim()?.takeIf { it.isNotEmpty() }
            .orEmpty()
}

@Serializable
data class PodcastListRequest(
    val v: Int = 1,
)

@Serializable
data class PodcastListResponse(
    val podcasts: List<UserPodcastDto>? = null,
)

@Serializable
data class UserPodcastDto(
    val uuid: String = "",
    val title: String? = null,
    val author: String? = null,
    val thumbnailUrl: String? = null,
)

@Serializable
data class PodcastEpisodesResponse(
    val episodesSortOrder: Int? = null,
    val autoStartFrom: Int? = null,
    val subscribed: Boolean? = null,
    val episodes: List<UserPodcastEpisodeDto>? = null,
)

@Serializable
data class UserPodcastEpisodeDto(
    val uuid: String,
    val duration: Double? = null,
    val playingStatus: Int? = null,
    val playedUpTo: Double? = null,
    val isDeleted: Boolean? = null,
    val starred: Boolean? = null,
) {
    val durationSecOrNull: Long?
        get() = duration?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()

    val playedUpToMsOrNull: Long?
        get() = playedUpTo?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).toLong() }
}

fun normalizeServerTimestampMs(raw: Long): Long = when {
    raw <= 0L -> 0L
    raw in 1_000_000_000L..99_999_999_999L -> raw * 1000L
    else -> raw
}

@Serializable
data class PodcastCacheResponse(
    val podcast: PodcastCacheInfoDto? = null,
)

@Serializable
data class PodcastCacheInfoDto(
    val uuid: String,
    val title: String? = null,
    val author: String? = null,
    val description: String? = null,
    val episodes: List<PodcastCacheEpisodeDto>? = null,
)

@Serializable
data class PodcastCacheEpisodeDto(
    val uuid: String,
    val title: String? = null,
    val url: String? = null,
    @SerialName("file_type") val fileType: String? = null,
    @SerialName("file_size") val fileSize: Long? = null,
    val duration: Double? = null,
    val published: String? = null,
)

@Serializable
data class ShowNotesResponse(
    val podcast: ShowNotesPodcastDto? = null,
) {
    fun findEpisode(episodeUuid: String): ShowNotesEpisodeDto? {
        return podcast?.episodes?.firstOrNull { it.uuid == episodeUuid }
    }
}

@Serializable
data class ShowNotesPodcastDto(
    val uuid: String = "",
    val episodes: List<ShowNotesEpisodeDto>? = null,
)

@Serializable
data class ShowNotesEpisodeDto(
    val uuid: String,
    @SerialName("show_notes") val showNotes: String? = null,
    val image: String? = null,
    val chapters: List<PodcastIndexChapterDto>? = null,
    @SerialName("chapters_url") val chaptersUrl: String? = null,
)

@Serializable
data class RawChaptersResponse(
    val chapters: List<PodcastIndexChapterDto>? = null,
)

@Serializable
data class PodcastIndexChapterDto(
    val startTime: Double,
    val endTime: Double? = null,
    val title: String? = null,
    @SerialName("img") val image: String? = null,
    val url: String? = null,
    @SerialName("toc") val toc: Boolean? = null,
)

sealed interface UpNextSyncResult {
    data class Success(val response: UpNextSyncResponse) : UpNextSyncResult
    data object NotModified : UpNextSyncResult
}

class PocketCastsApiException(
    val statusCode: Int,
    override val message: String,
    val errorBody: String? = null,
) : Exception("HTTP $statusCode: $message")
