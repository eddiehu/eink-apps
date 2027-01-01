package com.epod.reader.backends.feedbin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType

internal val FEEDBIN_JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

@Serializable
internal data class FeedbinSubscriptionDto(
    val id: Long,
    @SerialName("feed_id") val feedId: Long,
    val title: String? = null,
    @SerialName("feed_url") val feedUrl: String? = null,
    @SerialName("site_url") val siteUrl: String? = null,
)

@Serializable
internal data class FeedbinFeedDto(
    val id: Long,
    val title: String? = null,
    @SerialName("feed_url") val feedUrl: String? = null,
    @SerialName("site_url") val siteUrl: String? = null,
)

@Serializable
internal data class FeedbinIconDto(
    val host: String,
    val url: String,
)

@Serializable
internal data class FeedbinTaggingDto(
    val id: Long,
    @SerialName("feed_id") val feedId: Long,
    val name: String,
)

@Serializable
internal data class FeedbinDiscoveredFeedDto(
    @SerialName("feed_url") val feedUrl: String,
    val title: String? = null,
)

@Serializable
internal data class FeedbinCreateSubscriptionRequest(
    @SerialName("feed_url") val feedUrl: String,
)

@Serializable
internal data class FeedbinUpdateSubscriptionRequest(
    val title: String,
)

@Serializable
internal data class FeedbinCreateTaggingRequest(
    @SerialName("feed_id") val feedId: Long,
    val name: String,
)

@Serializable
internal data class FeedbinRenameTagRequest(
    @SerialName("old_name") val oldName: String,
    @SerialName("new_name") val newName: String,
)

@Serializable
internal data class FeedbinDeleteTagRequest(
    val name: String,
)

@Serializable
internal data class FeedbinEntryDto(
    val id: Long,
    @SerialName("feed_id") val feedId: Long,
    val title: String? = null,
    val author: String? = null,
    val summary: String? = null,
    val content: String? = null,
    val url: String? = null,
    @SerialName("extracted_content_url") val extractedContentUrl: String? = null,
    @SerialName("published") val publishedIso: String? = null,
    @SerialName("created_at") val createdAtIso: String? = null,
)

@Serializable
internal data class FeedbinExtractedContentDto(
    val title: String? = null,
    val content: String? = null,
    val author: String? = null,
    val url: String? = null,
    val domain: String? = null,
    @SerialName("word_count") val wordCount: Int? = null,
    @SerialName("date_published") val datePublishedIso: String? = null,
)

@Serializable
internal data class FeedbinUnreadRequest(
    @SerialName("unread_entries") val unreadEntries: List<Long>,
)

@Serializable
internal data class FeedbinStarredRequest(
    @SerialName("starred_entries") val starredEntries: List<Long>,
)

@Serializable
internal data class FeedbinCreatePageRequest(
    val url: String,
)

@Serializable
internal data class FeedbinAccountExtras(
    @SerialName("pages_feed_id") val pagesFeedId: Long? = null,
    @SerialName("is_authoritative") val isAuthoritative: Boolean = false,
)

@Serializable
internal data class FeedbinTabSyncExtras(
    val initialized: Boolean = false,
    val lastUnreadIds: Set<Long> = emptySet(),
    val lastStarredIds: Set<Long> = emptySet(),
    val unreadFloorId: Long? = null,
    val starredFloorId: Long? = null,
)
