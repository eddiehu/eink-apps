package com.epod.reader.backends.model

import kotlinx.serialization.Serializable

@Serializable
enum class NormalizedArticleLocation {
    FEED,
    LATER,
    ARCHIVE;

    fun toDbLocation(): String = name.lowercase()
}

@Serializable
enum class NormalizedBookShelf {
    WANT_TO_READ,
    CURRENTLY_READING,
    FINISHED,
    DID_NOT_FINISH,
}

data class NormalizedFeedFolder(
    val folderId: String,
    val title: String,
)

data class NormalizedFeed(
    val feedId: String,
    val title: String,
    val subscriptionId: String? = null,
    val feedUrl: String? = null,
    val homeUrl: String? = null,
    val iconUrl: String? = null,
    val folderIds: List<String> = emptyList(),
)

data class FeedDirectorySnapshot(
    val folders: List<NormalizedFeedFolder> = emptyList(),
    val feeds: List<NormalizedFeed> = emptyList(),
)

data class DiscoveredFeed(
    val feedUrl: String,
    val title: String,
)

sealed interface SubscribeFeedResult {
    data class Subscribed(
        val feed: NormalizedFeed,
        val directorySnapshot: FeedDirectorySnapshot? = null,
    ) : SubscribeFeedResult

    data class MultipleChoices(
        val candidates: List<DiscoveredFeed>,
    ) : SubscribeFeedResult
}

data class NormalizedDocument(
    val remoteId: String,
    val tabSlot: TabSlot,
    val location: NormalizedArticleLocation,
    val title: String,
    val author: String = "",
    val sourceName: String = "",
    val summary: String = "",
    val wordCount: Int = 0,
    val readingMinutes: Int = 0,
    val coverUrl: String? = null,
    val sourceUrl: String? = null,
    val htmlContent: String? = null,
    val isFullTextContent: Boolean = false,
    val extractedContentUrl: String? = null,
    val isSeen: Boolean = false,
    val seenAtMs: Long = 0L,
    val readingProgress: Float = 0f,
    val isFavorite: Boolean = false,
    val remoteUpdatedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val publishedAtMs: Long = 0L,
    val lastMovedAtMs: Long = 0L,
    val opaqueTagsJson: String = "[]",
    val feedId: String? = null,
    val feedHomeUrl: String? = null,
    val sourceIconUrl: String? = null,
)

data class NormalizedBook(
    val remoteDocId: String,
    val remoteBookId: String? = null,
    val shelf: NormalizedBookShelf? = null,
    val location: NormalizedArticleLocation,
    val title: String,
    val author: String = "",
    val wordCount: Int = 0,
    val readingMinutes: Int = 0,
    val pageCount: Int = 0,
    val coverUrl: String? = null,
    val rawDownloadUrl: String? = null,
    val readingProgress: Float = 0f,
    val isFavorite: Boolean = false,
    val remoteUpdatedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val lastActivityAtMs: Long = 0L,
    val opaqueTagsJson: String = "[]",
)

data class BookSessionRecord(
    val remoteDocId: String,
    val remoteBookId: String?,
    val title: String,
    val author: String?,
    val startTimeIso: String,
    val endTimeIso: String,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val postToFeed: Boolean,
)

data class BackendSyncResult<T>(
    val items: List<T>,
    val deletedOrMovedOutRemoteIds: Set<String> = emptySet(),
    val authoritativeLocations: Set<NormalizedArticleLocation> = emptySet(),
    val truncatedLocations: Set<NormalizedArticleLocation> = emptySet(),
    val isAuthoritativeBookSnapshot: Boolean = false,
    val isTruncatedBookSnapshot: Boolean = false,
    val includesAllRawBookUrls: Boolean = false,
    val nextHistoryCursor: String? = null,
    val historyInitialized: Boolean = false,
    val historyExhausted: Boolean = false,
    val updatedExtrasJson: String? = null,
    val syncWatermarkIsoOrMs: String? = null,
    val authoritativeUnreadRemoteIds: Set<String>? = null,
    val authoritativeStarredRemoteIds: Set<String>? = null,
    val feedDirectory: FeedDirectorySnapshot? = null,
)

data class RemotePageBatch<T>(
    val items: List<T>,
    val nextCursor: String?,
    val reportedTotal: Int = 0,
)

data class SavedRemoteDoc(
    val remoteId: String,
    val canonicalUrl: String?,
    val document: NormalizedDocument? = null,
    val updatedExtrasJson: String? = null,
)

data class SaveUrlMetadata(
    val title: String? = null,
    val author: String? = null,
    val publishedAtMs: Long? = null,
    val imageUrl: String? = null,
    val html: String? = null,
    val shouldCleanHtml: Boolean = false,
)

data class ExtractedArticleContent(
    val htmlContent: String,
    val title: String? = null,
    val author: String? = null,
    val sourceUrl: String? = null,
    val wordCount: Int? = null,
    val freshExtractedContentUrl: String? = null,
)

data class RemoteProgressState(
    val readingProgress: Float,
    val remoteUpdatedAtMs: Long,
)

data class BulkMutationOutcome(
    val succeededRemoteIds: Set<String> = emptySet(),
    val permanentFailedRemoteIds: Set<String> = emptySet(),
    val transientFailedRemoteIds: Set<String> = emptySet(),
)

@Serializable
data class TabSyncState(
    val accountId: String,
    val lastSyncEpochMs: Long = 0L,
    val lastFullSyncEpochMs: Long = 0L,
    val lastSyncWatermark: String? = null,
    val historyCursor: String? = null,
    val historyPaginationInitialized: Boolean = false,
    val historyExhausted: Boolean = false,
    val oldestFeedCutoffMs: Long = 0L,
    val backfillCompleted: Boolean = false,
    val providerExtrasJson: String = "{}",
)

sealed class BackendException(
    val statusCode: Int?,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class Unauthorized(statusCode: Int = 401, message: String) : BackendException(statusCode, message)
    class RateLimited(val retryAfterMs: Long?, message: String) : BackendException(429, message)
    class Deleted(val remoteId: String, message: String) : BackendException(404, message)
    class Network(message: String, cause: Throwable? = null) : BackendException(null, message, cause)
    class PermanentProtocol(statusCode: Int, message: String) : BackendException(statusCode, message)
    class TransientServer(statusCode: Int, message: String) : BackendException(statusCode, message)
}
