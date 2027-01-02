package com.epod.reader.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.DiscoveredFeed
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.NormalizedFeed
import com.epod.reader.backends.model.NormalizedFeedFolder
import com.epod.reader.backends.model.SubscribeFeedResult
import com.epod.reader.backends.model.TabSlot
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao

sealed interface FeedSubscribeActionResult {
    data class Subscribed(val feed: NormalizedFeed) : FeedSubscribeActionResult
    data class MultipleChoices(val candidates: List<DiscoveredFeed>) : FeedSubscribeActionResult
    data object Offline : FeedSubscribeActionResult
    data object Unsupported : FeedSubscribeActionResult
    data object Unauthorized : FeedSubscribeActionResult
    data class Failed(val message: String) : FeedSubscribeActionResult
}

sealed interface FeedManagementActionResult {
    data object Success : FeedManagementActionResult
    data object Offline : FeedManagementActionResult
    data object Unsupported : FeedManagementActionResult
    data object Unauthorized : FeedManagementActionResult
    data class Failed(val message: String) : FeedManagementActionResult
}

sealed interface FeedFolderCreateResult {
    data class Created(val folder: NormalizedFeedFolder) : FeedFolderCreateResult
    data object Offline : FeedFolderCreateResult
    data object Unsupported : FeedFolderCreateResult
    data object Unauthorized : FeedFolderCreateResult
    data class Failed(val message: String) : FeedFolderCreateResult
}

internal class FeedManagementDelegate(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val feedDirectoryDao: FeedDirectoryDao?,
    private val downloadManager: ContentDownloadManager,
    private val networkMonitor: NetworkMonitor,
    private val feedSyncMutex: Mutex,
    private val outboxDbMutex: Mutex,
    private val ioDispatcher: CoroutineDispatcher,
    private val currentFeedEpoch: () -> Long,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean,
    private val onSubscribedTriggerSync: () -> Unit,
) {
    private data class ResolvedFeedContext(
        val account: AccountRecord,
        val capabilities: BackendCapabilities,
        val feedBackend: FeedBackend,
        val startEpoch: Long,
    )

    private fun resolveContext(): ResolvedFeedContext? {
        val startEpoch = currentFeedEpoch()
        val accountId = accountStore.bindingFor(TabSlot.FEED) ?: return null
        if (!isTabValid(TabSlot.FEED, startEpoch, accountId)) return null
        val account = accountStore.accountFor(accountId) ?: return null
        val caps = backendRegistry.capabilitiesFor(account, TabSlot.FEED)
        if (!caps.supportsFeedManagement) return null
        val feedBackend = runCatching {
            backendRegistry.providerFor(account.provider).feedBackend()
        }.getOrNull() ?: return null
        return ResolvedFeedContext(
            account = account,
            capabilities = caps,
            feedBackend = feedBackend,
            startEpoch = startEpoch,
        )
    }

    private suspend fun <T> executeLockedAction(
        offline: T,
        unsupported: T,
        unauthorized: T,
        failed: (String) -> T,
        defaultErrorMessage: String,
        requireCapability: (BackendCapabilities) -> Boolean = { true },
        block: suspend (ResolvedFeedContext) -> T,
    ): T {
        if (!networkMonitor.isOnline) return offline
        return feedSyncMutex.withLock {
            val ctx = resolveContext() ?: return@withLock unsupported
            if (!requireCapability(ctx.capabilities)) return@withLock unsupported
            try {
                block(ctx)
            } catch (err: CancellationException) {
                throw err
            } catch (_: BackendException.Unauthorized) {
                markNeedsReauthIfCurrent(TabSlot.FEED, ctx.startEpoch, ctx.account)
                unauthorized
            } catch (_: BackendException.Network) {
                offline
            } catch (_: IOException) {
                offline
            } catch (err: BackendException) {
                failed(err.message.ifBlank { defaultErrorMessage })
            } catch (err: Throwable) {
                failed(err.message?.ifBlank { defaultErrorMessage } ?: defaultErrorMessage)
            }
        }
    }

    suspend fun subscribeFeed(
        feedUrl: String,
        folderIds: List<String> = emptyList(),
        newFolderTitles: List<String> = emptyList(),
    ): FeedSubscribeActionResult = withContext(ioDispatcher) {
        val result = executeLockedAction(
            offline = FeedSubscribeActionResult.Offline,
            unsupported = FeedSubscribeActionResult.Unsupported,
            unauthorized = FeedSubscribeActionResult.Unauthorized,
            failed = FeedSubscribeActionResult::Failed,
            defaultErrorMessage = "Unable to subscribe to feed.",
        ) { ctx ->
            when (
                val outcome = ctx.feedBackend.subscribeFeed(
                    account = ctx.account,
                    feedUrl = feedUrl,
                    folderIds = folderIds,
                    newFolderTitles = newFolderTitles,
                )
            ) {
                is SubscribeFeedResult.MultipleChoices -> {
                    FeedSubscribeActionResult.MultipleChoices(outcome.candidates)
                }
                is SubscribeFeedResult.Subscribed -> {
                    outboxDbMutex.withLock {
                        if (isTabValid(TabSlot.FEED, ctx.startEpoch, ctx.account.id)) {
                            val snapshot = outcome.directorySnapshot
                            if (snapshot != null) {
                                persistFeedDirectorySnapshotLocked(feedDirectoryDao, ctx.account.id.value, snapshot)
                            }
                        }
                    }
                    FeedSubscribeActionResult.Subscribed(outcome.feed)
                }
            }
        }
        if (result is FeedSubscribeActionResult.Subscribed) {
            onSubscribedTriggerSync()
        }
        result
    }

    suspend fun unsubscribeFeed(
        feedId: String,
        subscriptionId: String? = null,
    ): FeedManagementActionResult = withContext(ioDispatcher) {
        var deletedDocIds: List<String> = emptyList()
        val result = executeLockedAction(
            offline = FeedManagementActionResult.Offline,
            unsupported = FeedManagementActionResult.Unsupported,
            unauthorized = FeedManagementActionResult.Unauthorized,
            failed = FeedManagementActionResult::Failed,
            defaultErrorMessage = "Unable to unsubscribe.",
        ) { ctx ->
            val snapshot = ctx.feedBackend.unsubscribeFeed(
                account = ctx.account,
                feedId = feedId,
                subscriptionId = subscriptionId,
            )
            deletedDocIds = outboxDbMutex.withLock {
                if (!isTabValid(TabSlot.FEED, ctx.startEpoch, ctx.account.id)) {
                    return@withLock emptyList()
                }
                if (snapshot != null) {
                    persistFeedDirectorySnapshotLocked(feedDirectoryDao, ctx.account.id.value, snapshot)
                }
                val docIds = documentDao.getFeedDocIdsByFeedId(ctx.account.id.value, feedId)
                if (docIds.isNotEmpty()) {
                    documentDao.deleteFeedDocsByFeedId(ctx.account.id.value, feedId)
                    for (docId in docIds) {
                        outboxDao.deleteByDocId(docId)
                    }
                }
                docIds
            }
            FeedManagementActionResult.Success
        }
        for (docId in deletedDocIds) {
            downloadManager.deleteDocumentLocalFilesIf(docId) {
                outboxDbMutex.withLock { documentDao.getById(docId) == null }
            }
        }
        result
    }

    suspend fun updateFeed(
        feedId: String,
        subscriptionId: String? = null,
        newTitle: String? = null,
        targetFolderIds: List<String>? = null,
        newFolderTitles: List<String> = emptyList(),
    ): FeedManagementActionResult = withContext(ioDispatcher) {
        executeLockedAction(
            offline = FeedManagementActionResult.Offline,
            unsupported = FeedManagementActionResult.Unsupported,
            unauthorized = FeedManagementActionResult.Unauthorized,
            failed = FeedManagementActionResult::Failed,
            defaultErrorMessage = "Unable to update feed.",
        ) { ctx ->
            val snapshot = ctx.feedBackend.updateFeed(
                account = ctx.account,
                feedId = feedId,
                subscriptionId = subscriptionId,
                newTitle = newTitle,
                targetFolderIds = targetFolderIds,
                newFolderTitles = newFolderTitles,
            )
            val cleanTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() }
            outboxDbMutex.withLock {
                if (isTabValid(TabSlot.FEED, ctx.startEpoch, ctx.account.id)) {
                    if (snapshot != null) {
                        persistFeedDirectorySnapshotLocked(feedDirectoryDao, ctx.account.id.value, snapshot)
                    }
                    if (cleanTitle != null) {
                        documentDao.updateFeedSourceName(ctx.account.id.value, feedId, cleanTitle)
                    }
                }
            }
            FeedManagementActionResult.Success
        }
    }

    suspend fun createFolder(title: String): FeedFolderCreateResult = withContext(ioDispatcher) {
        executeLockedAction(
            offline = FeedFolderCreateResult.Offline,
            unsupported = FeedFolderCreateResult.Unsupported,
            unauthorized = FeedFolderCreateResult.Unauthorized,
            failed = FeedFolderCreateResult::Failed,
            defaultErrorMessage = "Unable to create folder.",
            requireCapability = { it.supportsStandaloneFolderCreation },
        ) { ctx ->
            val created = ctx.feedBackend.createFolder(ctx.account, title)
            outboxDbMutex.withLock {
                if (isTabValid(TabSlot.FEED, ctx.startEpoch, ctx.account.id)) {
                    feedDirectoryDao?.upsertFolders(
                        listOf(
                            FeedFolderEntity(
                                accountId = ctx.account.id.value,
                                folderId = created.folderId,
                                title = created.title,
                            ),
                        ),
                    )
                }
            }
            FeedFolderCreateResult.Created(created)
        }
    }

    suspend fun renameFolder(
        folderId: String,
        newTitle: String,
    ): FeedManagementActionResult = withContext(ioDispatcher) {
        executeLockedAction(
            offline = FeedManagementActionResult.Offline,
            unsupported = FeedManagementActionResult.Unsupported,
            unauthorized = FeedManagementActionResult.Unauthorized,
            failed = FeedManagementActionResult::Failed,
            defaultErrorMessage = "Unable to rename folder.",
        ) { ctx ->
            val snapshot = ctx.feedBackend.renameFolder(
                account = ctx.account,
                folderId = folderId,
                newTitle = newTitle,
            )
            outboxDbMutex.withLock {
                if (isTabValid(TabSlot.FEED, ctx.startEpoch, ctx.account.id) && snapshot != null) {
                    persistFeedDirectorySnapshotLocked(feedDirectoryDao, ctx.account.id.value, snapshot)
                }
            }
            FeedManagementActionResult.Success
        }
    }

    suspend fun deleteFolder(
        folderId: String,
        moveFeedsToFolderId: String? = null,
    ): FeedManagementActionResult = withContext(ioDispatcher) {
        executeLockedAction(
            offline = FeedManagementActionResult.Offline,
            unsupported = FeedManagementActionResult.Unsupported,
            unauthorized = FeedManagementActionResult.Unauthorized,
            failed = FeedManagementActionResult::Failed,
            defaultErrorMessage = "Unable to delete folder.",
        ) { ctx ->
            val snapshot = ctx.feedBackend.deleteFolder(
                account = ctx.account,
                folderId = folderId,
                moveFeedsToFolderId = moveFeedsToFolderId,
            )
            outboxDbMutex.withLock {
                if (isTabValid(TabSlot.FEED, ctx.startEpoch, ctx.account.id) && snapshot != null) {
                    persistFeedDirectorySnapshotLocked(feedDirectoryDao, ctx.account.id.value, snapshot)
                }
            }
            FeedManagementActionResult.Success
        }
    }
}

internal suspend fun persistFeedDirectorySnapshotLocked(
    feedDirectoryDao: FeedDirectoryDao?,
    accountId: String,
    snapshot: FeedDirectorySnapshot,
) {
    if (feedDirectoryDao == null) return
    val folderEntities = snapshot.folders.map { folder ->
        FeedFolderEntity(
            accountId = accountId,
            folderId = folder.folderId,
            title = folder.title,
        )
    }
    val validFolderIds = folderEntities.mapTo(HashSet(folderEntities.size)) { it.folderId }
    val subscriptionEntities = snapshot.feeds.map { feed ->
        FeedSubscriptionEntity(
            accountId = accountId,
            feedId = feed.feedId,
            subscriptionId = feed.subscriptionId,
            title = feed.title,
            feedUrl = feed.feedUrl,
            siteUrl = feed.homeUrl,
            iconUrl = feed.iconUrl,
        )
    }
    val membershipEntities = ArrayList<FeedFolderMembershipEntity>()
    for (feed in snapshot.feeds) {
        for (folderId in feed.folderIds) {
            if (folderId in validFolderIds) {
                membershipEntities.add(
                    FeedFolderMembershipEntity(
                        accountId = accountId,
                        folderId = folderId,
                        feedId = feed.feedId,
                    ),
                )
            }
        }
    }
    feedDirectoryDao.replaceDirectoryForAccount(
        accountId = accountId,
        folders = folderEntities,
        subscriptions = subscriptionEntities,
        memberships = membershipEntities,
    )
}
