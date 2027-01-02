package com.epod.reader.data.db

import java.util.Locale

enum class FeedSortOrder(val label: String) {
    OLDEST_FIRST("Oldest First"),
    NEWEST_FIRST("Newest First");

    companion object {
        fun fromStorageKey(value: String?): FeedSortOrder = when (value?.trim()?.uppercase(Locale.US)) {
            "NEWEST_FIRST", "NEWEST" -> NEWEST_FIRST
            else -> OLDEST_FIRST
        }
    }
}

sealed interface FeedDestination {
    data object Directory : FeedDestination
    data object All : FeedDestination
    data class Folder(val folderId: String) : FeedDestination
    data class Feed(val feedId: String) : FeedDestination

    fun toStorageKey(): String = when (this) {
        Directory -> STORAGE_DIRECTORY
        All -> STORAGE_ALL
        is Folder -> "$STORAGE_FOLDER_PREFIX$folderId"
        is Feed -> "$STORAGE_FEED_PREFIX$feedId"
    }

    companion object {
        private const val STORAGE_DIRECTORY = "directory"
        private const val STORAGE_ALL = "all"
        private const val STORAGE_FOLDER_PREFIX = "folder:"
        private const val STORAGE_FEED_PREFIX = "feed:"

        fun fromStorageKey(raw: String?): FeedDestination {
            val trimmed = raw?.trim().orEmpty()
            return when {
                trimmed.isEmpty() || trimmed == STORAGE_DIRECTORY -> Directory
                trimmed == STORAGE_ALL -> All
                trimmed.startsWith(STORAGE_FOLDER_PREFIX) -> {
                    val id = trimmed.removePrefix(STORAGE_FOLDER_PREFIX).trim()
                    if (id.isNotEmpty()) Folder(id) else Directory
                }
                trimmed.startsWith(STORAGE_FEED_PREFIX) -> {
                    val id = trimmed.removePrefix(STORAGE_FEED_PREFIX).trim()
                    if (id.isNotEmpty()) Feed(id) else Directory
                }
                else -> Directory
            }
        }
    }
}

sealed interface FeedDirectoryRow {
    val stableKey: String

    data class AllRow(
        val unreadCount: Int,
    ) : FeedDirectoryRow {
        override val stableKey: String = "all"
    }

    data class FolderRow(
        val folder: FeedFolderEntity,
        val unreadCount: Int,
        val feedCount: Int,
        val isExpanded: Boolean,
    ) : FeedDirectoryRow {
        override val stableKey: String = "folder:${folder.folderId}"
    }

    data class FeedRow(
        val feed: FeedSubscriptionEntity,
        val unreadCount: Int,
        val parentFolderId: String?,
    ) : FeedDirectoryRow {
        override val stableKey: String = "feed:${parentFolderId ?: "root"}:${feed.feedId}"
    }
}

object FeedDirectoryOrganizer {
    private val FOLDER_COMPARATOR: Comparator<FeedFolderEntity> =
        compareBy<FeedFolderEntity>({ it.title.lowercase(Locale.US) }, { it.folderId })

    private val FEED_COMPARATOR: Comparator<FeedSubscriptionEntity> =
        compareBy<FeedSubscriptionEntity>({ it.title.lowercase(Locale.US) }, { it.feedId })

    fun buildRows(
        folders: List<FeedFolderEntity>,
        subscriptions: List<FeedSubscriptionEntity>,
        memberships: List<FeedFolderMembershipEntity>,
        feedDocs: List<ReaderDocumentEntity>,
        sessionSeenIds: Set<String> = emptySet(),
        expandedFolderIds: Set<String> = emptySet(),
        hideReadFeeds: Boolean = false,
    ): List<FeedDirectoryRow> {
        val unreadByFeedId = HashMap<String, Int>()
        var totalUnread = 0
        for (doc in feedDocs) {
            if (!doc.isSeen && doc.id !in sessionSeenIds) {
                totalUnread++
                val fid = doc.feedId?.trim()?.takeIf { it.isNotEmpty() }
                if (fid != null) {
                    unreadByFeedId[fid] = (unreadByFeedId[fid] ?: 0) + 1
                }
            }
        }

        val feedById = subscriptions.associateBy { it.feedId }
        val feedIdsByFolderId = HashMap<String, LinkedHashSet<String>>()
        val categorizedFeedIds = HashSet<String>()
        for (m in memberships) {
            if (m.feedId !in feedById) continue
            feedIdsByFolderId.getOrPut(m.folderId) { LinkedHashSet() }.add(m.feedId)
            categorizedFeedIds.add(m.feedId)
        }

        val rows = ArrayList<FeedDirectoryRow>(1 + folders.size + subscriptions.size)
        rows.add(FeedDirectoryRow.AllRow(unreadCount = totalUnread))

        val sortedFolders = folders.sortedWith(FOLDER_COMPARATOR)
        for (folder in sortedFolders) {
            val memberFeedIds = feedIdsByFolderId[folder.folderId].orEmpty()
            val memberFeeds = memberFeedIds.mapNotNull(feedById::get).sortedWith(FEED_COMPARATOR)
            var folderUnread = 0
            for (fid in memberFeedIds) {
                folderUnread += unreadByFeedId[fid] ?: 0
            }
            if (hideReadFeeds && folderUnread == 0) continue
            val isExpanded = folder.folderId in expandedFolderIds
            rows.add(
                FeedDirectoryRow.FolderRow(
                    folder = folder,
                    unreadCount = folderUnread,
                    feedCount = memberFeeds.size,
                    isExpanded = isExpanded,
                ),
            )
            if (isExpanded) {
                for (feed in memberFeeds) {
                    val count = unreadByFeedId[feed.feedId] ?: 0
                    if (hideReadFeeds && count == 0) continue
                    rows.add(
                        FeedDirectoryRow.FeedRow(
                            feed = feed,
                            unreadCount = count,
                            parentFolderId = folder.folderId,
                        ),
                    )
                }
            }
        }

        val uncategorizedFeeds = subscriptions
            .filter { it.feedId !in categorizedFeedIds }
            .sortedWith(FEED_COMPARATOR)
        for (feed in uncategorizedFeeds) {
            val count = unreadByFeedId[feed.feedId] ?: 0
            if (hideReadFeeds && count == 0) continue
            rows.add(
                FeedDirectoryRow.FeedRow(
                    feed = feed,
                    unreadCount = count,
                    parentFolderId = null,
                ),
            )
        }

        return rows
    }

    fun filterDocsForDestination(
        feedDocs: List<ReaderDocumentEntity>,
        destination: FeedDestination,
        memberships: List<FeedFolderMembershipEntity>,
    ): List<ReaderDocumentEntity> = when (destination) {
        FeedDestination.Directory -> emptyList()
        FeedDestination.All -> feedDocs
        is FeedDestination.Feed -> feedDocs.filter { it.feedId == destination.feedId }
        is FeedDestination.Folder -> {
            val folderFeedIds = memberships.asSequence()
                .filter { it.folderId == destination.folderId }
                .mapTo(HashSet()) { it.feedId }
            if (folderFeedIds.isEmpty()) {
                emptyList()
            } else {
                feedDocs.filter { it.feedId != null && it.feedId in folderFeedIds }
            }
        }
    }

    fun resolveDestinationTitle(
        destination: FeedDestination,
        folders: List<FeedFolderEntity>,
        subscriptions: List<FeedSubscriptionEntity>,
    ): String = when (destination) {
        FeedDestination.Directory -> "Feeds"
        FeedDestination.All -> "All"
        is FeedDestination.Folder -> folders.firstOrNull { it.folderId == destination.folderId }
            ?.title?.takeIf { it.isNotBlank() } ?: "Folder"
        is FeedDestination.Feed -> subscriptions.firstOrNull { it.feedId == destination.feedId }
            ?.title?.takeIf { it.isNotBlank() } ?: "Feed"
    }

    fun isDestinationValid(
        destination: FeedDestination,
        folders: List<FeedFolderEntity>,
        subscriptions: List<FeedSubscriptionEntity>,
    ): Boolean = when (destination) {
        FeedDestination.Directory, FeedDestination.All -> true
        is FeedDestination.Folder -> folders.any { it.folderId == destination.folderId }
        is FeedDestination.Feed -> subscriptions.any { it.feedId == destination.feedId }
    }

    fun unreadComparator(sortOrder: FeedSortOrder): Comparator<ReaderDocumentEntity> = when (sortOrder) {
        FeedSortOrder.OLDEST_FIRST -> compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id }
        FeedSortOrder.NEWEST_FIRST -> compareByDescending<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id }
    }

    fun readComparator(sortOrder: FeedSortOrder): Comparator<ReaderDocumentEntity> = when (sortOrder) {
        FeedSortOrder.OLDEST_FIRST -> compareByDescending<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id }
        FeedSortOrder.NEWEST_FIRST -> compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id }
    }
}
