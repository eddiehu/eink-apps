package com.epod.reader.backends.miniflux

import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.validateFeedSubscribeUrl
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.DiscoveredFeed
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.NormalizedFeed
import com.epod.reader.backends.model.NormalizedFeedFolder
import com.epod.reader.backends.model.SubscribeFeedResult
import kotlinx.coroutines.CancellationException

internal class MinifluxDirectoryAndManagementDelegate(
    private val apiClient: MinifluxApiClient,
) {
    suspend fun fetchFeedDirectory(account: AccountRecord): FeedDirectorySnapshot {
        val feeds = apiClient.fetchFeeds(account)
        val categories = apiClient.fetchCategories(account)
        return buildFeedDirectorySnapshot(feeds = feeds, categories = categories)
    }

    suspend fun subscribeFeed(
        account: AccountRecord,
        feedUrl: String,
        folderIds: List<String> = emptyList(),
        newFolderTitles: List<String> = emptyList(),
    ): SubscribeFeedResult {
        val cleanUrl = validateFeedSubscribeUrl(feedUrl)
            ?: throw BackendException.PermanentProtocol(400, "Enter a valid http(s) feed URL.")

        val discovered = runCatching { apiClient.discoverFeeds(account, cleanUrl) }
            .onFailure { if (it is CancellationException || it is BackendException.Unauthorized) throw it }
            .getOrDefault(emptyList())
            .mapNotNull { item ->
                val url = validateFeedSubscribeUrl(item.url) ?: return@mapNotNull null
                val title = PlainTextSanitizer.sanitizeSourceName(item.title).ifBlank { url }
                DiscoveredFeed(feedUrl = url, title = title)
            }
            .distinctBy { it.feedUrl }

        val targetFeedUrl = when {
            discovered.size > 1 -> {
                val exactMatch = discovered.firstOrNull { it.feedUrl.equals(cleanUrl, ignoreCase = true) }
                exactMatch?.feedUrl ?: return SubscribeFeedResult.MultipleChoices(discovered)
            }
            discovered.size == 1 -> discovered.first().feedUrl
            else -> cleanUrl
        }

        val resolvedCategoryId = resolveOrCreateMinifluxCategoryId(
            account = account,
            folderIds = folderIds,
            newFolderTitles = newFolderTitles,
        )
        val createdFeedId = apiClient.createFeed(
            account = account,
            feedUrl = targetFeedUrl,
            categoryId = resolvedCategoryId,
        )
        val snapshot = fetchFeedDirectory(account)
        val createdFeed = snapshot.feeds.firstOrNull { it.feedId == createdFeedId.toString() }
            ?: NormalizedFeed(
                feedId = createdFeedId.toString(),
                title = targetFeedUrl,
                feedUrl = targetFeedUrl,
                folderIds = listOfNotNull(resolvedCategoryId?.toString()),
            )
        return SubscribeFeedResult.Subscribed(feed = createdFeed, directorySnapshot = snapshot)
    }

    suspend fun unsubscribeFeed(
        account: AccountRecord,
        feedId: String,
    ): FeedDirectorySnapshot {
        val numericFeedId = feedId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux feed ID.")
        apiClient.deleteFeed(account, numericFeedId)
        return fetchFeedDirectory(account)
    }

    suspend fun updateFeed(
        account: AccountRecord,
        feedId: String,
        newTitle: String? = null,
        targetFolderIds: List<String>? = null,
        newFolderTitles: List<String> = emptyList(),
    ): FeedDirectorySnapshot {
        val numericFeedId = feedId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux feed ID.")
        val cleanTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedCategoryId = if (targetFolderIds != null || newFolderTitles.isNotEmpty()) {
            resolveOrCreateMinifluxCategoryId(
                account = account,
                folderIds = targetFolderIds.orEmpty(),
                newFolderTitles = newFolderTitles,
            )
        } else {
            null
        }
        if (cleanTitle != null || resolvedCategoryId != null) {
            apiClient.updateFeedMetadata(
                account = account,
                feedId = numericFeedId,
                title = cleanTitle,
                categoryId = resolvedCategoryId,
            )
        }
        return fetchFeedDirectory(account)
    }

    suspend fun createFolder(
        account: AccountRecord,
        title: String,
    ): NormalizedFeedFolder {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Folder name cannot be empty.")
        }
        val created = apiClient.createCategory(account, cleanTitle)
        return NormalizedFeedFolder(
            folderId = created.id.toString(),
            title = PlainTextSanitizer.sanitizeSourceName(created.title).ifBlank { cleanTitle },
        )
    }

    suspend fun renameFolder(
        account: AccountRecord,
        folderId: String,
        newTitle: String,
    ): FeedDirectorySnapshot {
        val categoryId = folderId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux folder ID.")
        val cleanTitle = newTitle.trim()
        if (cleanTitle.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Folder name cannot be empty.")
        }
        apiClient.updateCategory(account, categoryId, cleanTitle)
        return fetchFeedDirectory(account)
    }

    suspend fun deleteFolder(
        account: AccountRecord,
        folderId: String,
        moveFeedsToFolderId: String? = null,
    ): FeedDirectorySnapshot {
        val categoryId = folderId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux folder ID.")
        val targetMoveId = moveFeedsToFolderId?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        if (targetMoveId != null && targetMoveId == categoryId) {
            throw BackendException.PermanentProtocol(400, "Choose a different folder to move feeds into.")
        }
        if (targetMoveId != null) {
            val feedsInCategory = apiClient.fetchFeeds(account)
                .filter { it.id > 0L && it.category?.id == categoryId }
            for (feed in feedsInCategory) {
                apiClient.updateFeedMetadata(account = account, feedId = feed.id, categoryId = targetMoveId)
            }
        }
        apiClient.deleteCategory(account, categoryId)
        return fetchFeedDirectory(account)
    }

    fun buildFeedDirectorySnapshot(
        feeds: List<MinifluxFeedDto>,
        categories: List<MinifluxCategoryDto>,
    ): FeedDirectorySnapshot {
        val hiddenCategoryIds = categories
            .filter { it.id > 0L && it.hideGlobally }
            .mapTo(HashSet()) { it.id }
        val folderById = LinkedHashMap<String, NormalizedFeedFolder>()
        for (cat in categories) {
            if (cat.id <= 0L || cat.hideGlobally) continue
            val idStr = cat.id.toString()
            val title = PlainTextSanitizer.sanitizeSourceName(cat.title).ifBlank { "Folder" }
            folderById[idStr] = NormalizedFeedFolder(folderId = idStr, title = title)
        }
        val normalizedFeeds = ArrayList<NormalizedFeed>(feeds.size)
        for (feed in feeds) {
            if (feed.id <= 0L) continue
            val cat = feed.category
            if (feed.hideGlobally || cat?.hideGlobally == true || (cat != null && cat.id in hiddenCategoryIds)) {
                continue
            }
            val folderIds = if (cat != null && cat.id > 0L) {
                val catIdStr = cat.id.toString()
                if (catIdStr !in folderById) {
                    val catTitle = PlainTextSanitizer.sanitizeSourceName(cat.title).ifBlank { "Folder" }
                    folderById[catIdStr] = NormalizedFeedFolder(folderId = catIdStr, title = catTitle)
                }
                listOf(catIdStr)
            } else {
                emptyList()
            }
            val title = PlainTextSanitizer.sanitizeSourceName(feed.title).ifBlank { "Feed" }
            normalizedFeeds.add(
                NormalizedFeed(
                    feedId = feed.id.toString(),
                    title = title,
                    feedUrl = PlainTextSanitizer.sanitizeHttpUrl(feed.feedUrl),
                    homeUrl = PlainTextSanitizer.sanitizeHttpUrl(feed.siteUrl),
                    iconUrl = null,
                    folderIds = folderIds,
                ),
            )
        }
        return FeedDirectorySnapshot(
            folders = folderById.values.toList(),
            feeds = normalizedFeeds,
        )
    }

    private suspend fun resolveOrCreateMinifluxCategoryId(
        account: AccountRecord,
        folderIds: List<String>,
        newFolderTitles: List<String>,
    ): Long? {
        val newTitle = newFolderTitles.firstOrNull { it.trim().isNotEmpty() }?.trim()
        if (newTitle != null) {
            val existing = apiClient.fetchCategories(account)
                .firstOrNull { !it.hideGlobally && it.title.trim().equals(newTitle, ignoreCase = true) }
            if (existing != null && existing.id > 0L) return existing.id
            val created = apiClient.createCategory(account, newTitle)
            if (created.id > 0L) return created.id
        }
        val explicitId = folderIds.firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        if (explicitId != null) return explicitId
        return apiClient.fetchCategories(account)
            .firstOrNull { !it.hideGlobally && it.id > 0L }
            ?.id
    }
}
