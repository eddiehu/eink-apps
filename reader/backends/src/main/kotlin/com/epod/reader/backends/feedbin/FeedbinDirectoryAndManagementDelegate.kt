package com.epod.reader.backends.feedbin

import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.validateFeedSubscribeUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.DiscoveredFeed
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.NormalizedFeed
import com.epod.reader.backends.model.NormalizedFeedFolder
import com.epod.reader.backends.model.SubscribeFeedResult

internal class FeedbinDirectoryAndManagementDelegate(
    private val apiClient: FeedbinApiClient,
    private val readPagesFeedId: (AccountId) -> Long?,
) {
    suspend fun fetchFeedDirectory(account: AccountRecord): FeedDirectorySnapshot {
        val knownPagesFeedId = readPagesFeedId(account.id)
        val subscriptions = apiClient.listSubscriptions(account)
        val iconIndex = buildFeedbinIconIndex(apiClient.listIcons(account))
        val taggings = apiClient.listTaggings(account)
        return buildFeedDirectorySnapshot(
            subscriptions = subscriptions,
            taggings = taggings,
            iconIndex = iconIndex,
            pagesFeedId = knownPagesFeedId,
        )
    }

    suspend fun subscribeFeed(
        account: AccountRecord,
        feedUrl: String,
        folderIds: List<String> = emptyList(),
        newFolderTitles: List<String> = emptyList(),
    ): SubscribeFeedResult {
        val result = apiClient.createSubscription(account, feedUrl)
        return when (result) {
            is FeedbinCreateSubscriptionResult.MultipleChoices -> {
                val choices = result.choices.mapNotNull { choice ->
                    val cleanUrl = validateFeedSubscribeUrl(choice.feedUrl) ?: return@mapNotNull null
                    val title = PlainTextSanitizer.sanitizeSourceName(choice.title).ifBlank { cleanUrl }
                    DiscoveredFeed(feedUrl = cleanUrl, title = title)
                }.distinctBy { it.feedUrl }
                SubscribeFeedResult.MultipleChoices(choices)
            }
            is FeedbinCreateSubscriptionResult.Created -> {
                val sub = result.subscription
                val desiredTags = (folderIds + newFolderTitles)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                for (tagName in desiredTags) {
                    apiClient.createTagging(account = account, feedId = sub.feedId, name = tagName)
                }
                val snapshot = fetchFeedDirectory(account)
                val normalizedFeed = snapshot.feeds.firstOrNull { it.feedId == sub.feedId.toString() }
                    ?: NormalizedFeed(
                        feedId = sub.feedId.toString(),
                        subscriptionId = sub.id.toString(),
                        title = PlainTextSanitizer.sanitizeSourceName(sub.title).ifBlank { "Feed" },
                        feedUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.feedUrl),
                        homeUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.siteUrl),
                        folderIds = desiredTags,
                    )
                SubscribeFeedResult.Subscribed(feed = normalizedFeed, directorySnapshot = snapshot)
            }
        }
    }

    suspend fun unsubscribeFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String? = null,
    ): FeedDirectorySnapshot {
        val resolvedSubId = resolveSubscriptionId(account, feedId, subscriptionId)
        apiClient.deleteSubscription(account, resolvedSubId)
        return fetchFeedDirectory(account)
    }

    suspend fun updateFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String? = null,
        newTitle: String? = null,
        targetFolderIds: List<String>? = null,
        newFolderTitles: List<String> = emptyList(),
    ): FeedDirectorySnapshot {
        val numericFeedId = feedId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin feed ID.")
        val cleanTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanTitle != null) {
            val resolvedSubId = resolveSubscriptionId(account, feedId, subscriptionId)
            apiClient.updateSubscriptionTitle(account, resolvedSubId, cleanTitle)
        }
        if (targetFolderIds != null || newFolderTitles.isNotEmpty()) {
            val desiredTags = (targetFolderIds.orEmpty() + newFolderTitles)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toCollection(LinkedHashSet())
            val existingTaggings = apiClient.listTaggings(account).filter { it.feedId == numericFeedId }
            val existingNames = existingTaggings.mapTo(HashSet()) { it.name.trim() }
            for (tagging in existingTaggings) {
                if (tagging.name.trim() !in desiredTags) {
                    apiClient.deleteTagging(account, tagging.id)
                }
            }
            for (tagName in desiredTags) {
                if (tagName !in existingNames) {
                    apiClient.createTagging(account, numericFeedId, tagName)
                }
            }
        }
        return fetchFeedDirectory(account)
    }

    suspend fun renameFolder(
        account: AccountRecord,
        folderId: String,
        newTitle: String,
    ): FeedDirectorySnapshot {
        val oldName = folderId.trim()
        val cleanNew = newTitle.trim()
        if (oldName.isEmpty() || cleanNew.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Folder name cannot be empty.")
        }
        if (oldName != cleanNew) {
            apiClient.renameTag(account = account, oldName = oldName, newName = cleanNew)
        }
        return fetchFeedDirectory(account)
    }

    suspend fun deleteFolder(
        account: AccountRecord,
        folderId: String,
    ): FeedDirectorySnapshot {
        val name = folderId.trim()
        if (name.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Invalid folder name.")
        }
        apiClient.deleteTag(account = account, name = name)
        return fetchFeedDirectory(account)
    }

    fun buildFeedDirectorySnapshot(
        subscriptions: List<FeedbinSubscriptionDto>,
        taggings: List<FeedbinTaggingDto>,
        iconIndex: FeedbinIconIndex,
        pagesFeedId: Long?,
    ): FeedDirectorySnapshot {
        val visibleSubs = subscriptions.filter { it.feedId != pagesFeedId }
        val visibleFeedIds = visibleSubs.mapTo(HashSet(visibleSubs.size)) { it.feedId }
        val tagsByFeedId = HashMap<Long, LinkedHashSet<String>>()
        val folderNames = LinkedHashSet<String>()
        for (tagging in taggings) {
            if (tagging.feedId !in visibleFeedIds) continue
            val cleanName = tagging.name.trim()
            if (cleanName.isEmpty()) continue
            folderNames.add(cleanName)
            tagsByFeedId.getOrPut(tagging.feedId) { LinkedHashSet() }.add(cleanName)
        }
        val folders = folderNames.map { name ->
            NormalizedFeedFolder(folderId = name, title = name)
        }
        val feeds = visibleSubs.map { sub ->
            val feedUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.feedUrl)
            val homeUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.siteUrl)
            val title = PlainTextSanitizer.sanitizeSourceName(sub.title).ifBlank { "Feed" }
            NormalizedFeed(
                feedId = sub.feedId.toString(),
                subscriptionId = sub.id.toString(),
                title = title,
                feedUrl = feedUrl,
                homeUrl = homeUrl,
                iconUrl = iconIndex.resolveForUrls(homeUrl, feedUrl),
                folderIds = tagsByFeedId[sub.feedId]?.toList().orEmpty(),
            )
        }
        return FeedDirectorySnapshot(folders = folders, feeds = feeds)
    }

    private suspend fun resolveSubscriptionId(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String?,
    ): Long {
        subscriptionId?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        val numericFeedId = feedId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin feed ID.")
        val sub = apiClient.listSubscriptions(account).firstOrNull { it.feedId == numericFeedId }
            ?: throw BackendException.PermanentProtocol(404, "Feedbin subscription not found.")
        return sub.id
    }
}
