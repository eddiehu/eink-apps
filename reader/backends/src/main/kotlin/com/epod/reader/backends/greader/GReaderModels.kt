package com.epod.reader.backends.greader

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class GReaderClientLoginJson(
    @SerialName("Auth") val auth: String? = null,
    @SerialName("Error") val error: String? = null,
)

@Serializable
internal data class GReaderSubscriptionListDto(
    val subscriptions: List<GReaderSubscriptionDto> = emptyList(),
)

@Serializable
internal data class GReaderCategoryDto(
    val id: String,
    val label: String? = null,
)

@Serializable
internal data class GReaderSubscriptionDto(
    val id: String,
    val title: String? = null,
    val url: String? = null,
    @SerialName("htmlUrl") val htmlUrl: String? = null,
    @SerialName("iconUrl") val iconUrl: String? = null,
    val categories: List<GReaderCategoryDto> = emptyList(),
)

@Serializable
internal data class GReaderQuickAddResponseDto(
    val query: String? = null,
    val numResults: Int = 0,
    val streamId: String? = null,
    val streamName: String? = null,
    val error: String? = null,
)

@Serializable
internal data class GReaderItemIdsResponseDto(
    val itemRefs: List<GReaderItemRefDto> = emptyList(),
    val continuation: String? = null,
)

@Serializable
internal data class GReaderItemRefDto(
    val id: String,
    val timestampUsec: String? = null,
)

@Serializable
internal data class GReaderStreamContentsDto(
    val items: List<GReaderItemDto> = emptyList(),
    val continuation: String? = null,
)

@Serializable
internal data class GReaderItemDto(
    val id: String,
    val title: String? = null,
    val author: String? = null,
    val published: Long? = null,
    val crawlTimeMsec: String? = null,
    val timestampUsec: String? = null,
    val categories: List<String> = emptyList(),
    val summary: GReaderContentBodyDto? = null,
    val content: GReaderContentBodyDto? = null,
    val canonical: List<GReaderLinkDto> = emptyList(),
    val alternate: List<GReaderLinkDto> = emptyList(),
    val origin: GReaderOriginDto? = null,
)

@Serializable
internal data class GReaderContentBodyDto(
    val content: String? = null,
)

@Serializable
internal data class GReaderLinkDto(
    val href: String? = null,
)

@Serializable
internal data class GReaderOriginDto(
    val streamId: String? = null,
    val title: String? = null,
    val htmlUrl: String? = null,
)

@Serializable
internal data class GReaderTabSyncExtras(
    val initialized: Boolean = false,
    val lastUnreadIds: Set<String> = emptySet(),
    val lastStarredIds: Set<String> = emptySet(),
)
