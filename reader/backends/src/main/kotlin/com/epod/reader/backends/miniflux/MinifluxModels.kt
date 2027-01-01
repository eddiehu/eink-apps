package com.epod.reader.backends.miniflux

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class MinifluxUserDto(
    val id: Long = 0L,
    val username: String = "",
)

@Serializable
internal data class MinifluxCategoryDto(
    val id: Long = 0L,
    val title: String = "",
    @SerialName("hide_globally")
    val hideGlobally: Boolean = false,
)

@Serializable
internal data class MinifluxFeedDto(
    val id: Long = 0L,
    val title: String = "",
    @SerialName("site_url")
    val siteUrl: String? = null,
    @SerialName("feed_url")
    val feedUrl: String? = null,
    val crawler: Boolean = false,
    @SerialName("hide_globally")
    val hideGlobally: Boolean = false,
    val category: MinifluxCategoryDto? = null,
)

@Serializable
internal data class MinifluxDiscoverRequest(
    val url: String,
)

@Serializable
internal data class MinifluxDiscoverResultDto(
    val url: String = "",
    val title: String = "",
    val type: String = "",
)

@Serializable
internal data class MinifluxCreateFeedRequest(
    @SerialName("feed_url")
    val feedUrl: String,
    @SerialName("category_id")
    val categoryId: Long? = null,
)

@Serializable
internal data class MinifluxCreateFeedResponseDto(
    @SerialName("feed_id")
    val feedId: Long = 0L,
)

@Serializable
internal data class MinifluxUpdateFeedMetadataRequest(
    val title: String? = null,
    @SerialName("category_id")
    val categoryId: Long? = null,
)

@Serializable
internal data class MinifluxCategoryTitleRequest(
    val title: String,
)

@Serializable
internal data class MinifluxEntryDto(
    val id: Long = 0L,
    @SerialName("feed_id")
    val feedId: Long = 0L,
    val status: String = "unread",
    val title: String = "",
    val url: String? = null,
    val author: String? = null,
    val content: String? = null,
    @SerialName("published_at")
    val publishedAt: String? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("changed_at")
    val changedAt: String? = null,
    val starred: Boolean = false,
    @SerialName("reading_time")
    val readingTime: Int = 0,
    @SerialName("share_code")
    val shareCode: String? = null,
    val feed: MinifluxFeedDto? = null,
)

@Serializable
internal data class MinifluxShareEntryResponseDto(
    @SerialName("share_code")
    val shareCode: String = "",
)

@Serializable
internal data class MinifluxEntriesResponseDto(
    val total: Int = 0,
    val entries: List<MinifluxEntryDto> = emptyList(),
)

@Serializable
internal data class MinifluxFetchContentResponseDto(
    val content: String? = null,
    @SerialName("reading_time")
    val readingTime: Int = 0,
)

@Serializable
internal data class MinifluxUpdateEntriesRequest(
    @SerialName("entry_ids")
    val entryIds: List<Long>,
    val status: String? = null,
    val starred: Boolean? = null,
)

@Serializable
internal data class MinifluxUpdateFeedRequest(
    val crawler: Boolean,
)

@Serializable
internal data class MinifluxTabSyncExtras(
    val initialized: Boolean = false,
    val lastChangedAtSec: Long = 0L,
    val lastMaxEntryId: Long = 0L,
    val lastUnreadIds: Set<Long> = emptySet(),
    val lastStarredIds: Set<Long> = emptySet(),
    val unreadIdsComplete: Boolean = false,
    val starredIdsComplete: Boolean = false,
    val needsFullResync: Boolean = false,
    val minChangedAfterSec: Long = 0L,
)

@Serializable
internal data class MinifluxAccountExtras(
    val feedCrawlerKnown: Boolean = false,
    val crawlerFeedIds: Set<String> = emptySet(),
    val sharedEntryCodes: Map<String, String> = emptyMap(),
)

private const val MAX_MINIFLUX_SHARE_CODE_LENGTH = 512

internal fun sanitizeMinifluxShareCode(raw: String?): String? {
    val clean = raw?.trim() ?: return null
    if (clean.isEmpty() || clean.length > MAX_MINIFLUX_SHARE_CODE_LENGTH) return null
    if (clean == "." || clean == "..") return null
    for (ch in clean) {
        if (ch.isWhitespace() || ch.isISOControl() || ch == '/' || ch == '\\' || ch == '?' || ch == '#') {
            return null
        }
    }
    return clean
}
