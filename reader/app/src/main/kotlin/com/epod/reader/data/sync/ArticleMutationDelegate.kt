package com.epod.reader.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.backends.model.buildSaveUrlOutboxDocId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.AppPreferences

/**
 * Owns article-focused local-first mutations (seen/unseen, archive, move/save to later,
 * favorites, full-text extraction, per-feed auto-full-text, and public share links).
 */
internal class ArticleMutationDelegate(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val downloadManager: ContentDownloadManager,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val reconciler: CatalogReconciler,
    private val outboxProcessor: SyncOutboxProcessor,
    private val outboxDbMutex: Mutex,
    private val tabEpochs: Map<TabSlot, AtomicLong>,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean,
    private val markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean,
    private val updateTabStatus: (TabSlot, (TabSyncStatus) -> TabSyncStatus) -> Unit,
    private val flushOutboxIfIdleForTab: suspend (TabSlot, Long, AccountId) -> Boolean,
    private val onFeedUnseenConsumed: (() -> Unit)? = null,
    private val onOutboxPending: ((minLatencyMs: Long) -> Unit)? = null,
) {
    suspend fun markArticlesSeen(
        docIds: Collection<String>,
        flushImmediately: Boolean,
    ) {
        val callerEpoch = tabEpochs.getValue(TabSlot.FEED).get()
        val accountId = accountStore.bindingFor(TabSlot.FEED) ?: return
        val candidateIds = docIds.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (candidateIds.isEmpty() && !flushImmediately) return

        withContext(ioDispatcher) {
            var idsMarkedCount = 0
            val shouldFlush = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.FEED, callerEpoch, accountId)) return@withLock false
                var flushNeeded = false
                runInTransaction {
                    val tabOutbox = outboxDao.getOrderedForTab(TabSlot.FEED.name)
                    val pendingByDoc = tabOutbox.groupBy { it.docId }
                    val existingById = if (candidateIds.isNotEmpty()) {
                        documentDao.getByIds(candidateIds)
                            .filter { it.tabSlot == TabSlot.FEED.name }
                            .associateBy { it.id }
                    } else {
                        emptyMap()
                    }
                    val idsToMark = ArrayList<String>(candidateIds.size)
                    for (id in candidateIds) {
                        val existing = existingById[id] ?: continue
                        val hasPendingUnseen = pendingByDoc[id]?.any {
                            it.mutationType == MutationTypes.MARK_UNSEEN
                        } == true
                        if (!existing.isSeen || hasPendingUnseen) {
                            idsToMark.add(id)
                        }
                    }
                    if (idsToMark.isNotEmpty()) {
                        val now = nowMs()
                        documentDao.updateSeenState(idsToMark, isSeen = true, seenAtMs = now)
                        outboxDao.deleteByDocsAndTypesForTab(
                            tabSlot = TabSlot.FEED.name,
                            docIds = idsToMark,
                            types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                        )
                        outboxDao.insertAll(
                            idsToMark.map { id ->
                                OutboxMutationEntity(
                                    tabSlot = TabSlot.FEED.name,
                                    accountId = accountId.value,
                                    docId = id,
                                    mutationType = MutationTypes.MARK_SEEN,
                                    payloadJson = "{}",
                                    createdAtMs = now,
                                )
                            },
                        )
                        idsMarkedCount = idsToMark.size
                        flushNeeded = true
                    } else {
                        flushNeeded = tabOutbox.isNotEmpty()
                    }
                }
                flushNeeded
            }
            if (idsMarkedCount > 0) {
                onFeedUnseenConsumed?.invoke()
            }
            if (shouldFlush && !networkMonitor.isOnline) {
                onOutboxPending?.invoke(0L)
            }
            if (flushImmediately && shouldFlush) {
                flushOutboxIfIdleForTab(TabSlot.FEED, callerEpoch, accountId)
            }
        }
    }

    suspend fun markArticleUnseen(
        docId: String,
        flushImmediately: Boolean = true,
    ) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        val callerEpoch = tabEpochs.getValue(TabSlot.FEED).get()
        val accountId = accountStore.bindingFor(TabSlot.FEED) ?: return
        withContext(ioDispatcher) {
            val updated = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.FEED, callerEpoch, accountId)) return@withLock false
                val existing = documentDao.getById(cleanId) ?: return@withLock false
                if (existing.tabSlot != TabSlot.FEED.name) return@withLock false
                val now = nowMs()
                runInTransaction {
                    documentDao.upsert(
                        existing.copy(
                            isSeen = false,
                            seenAtMs = 0L,
                            readingProgress = 0f,
                        ),
                    )
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = TabSlot.FEED,
                        accountId = accountId,
                        docId = cleanId,
                        replaceTypes = listOf(
                            MutationTypes.MARK_SEEN,
                            MutationTypes.MARK_UNSEEN,
                            MutationTypes.UPDATE_PROGRESS,
                        ),
                        mutationType = MutationTypes.MARK_UNSEEN,
                        createdAtMs = now,
                    )
                }
                true
            }
            if (updated && !networkMonitor.isOnline) {
                onOutboxPending?.invoke(0L)
            }
            if (updated && flushImmediately) {
                flushOutboxIfIdleForTab(TabSlot.FEED, callerEpoch, accountId)
            }
        }
    }

    suspend fun archiveArticle(docId: String) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        withContext(ioDispatcher) {
            val target = outboxDbMutex.withLock {
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val tab = existing.resolvedTabSlot
                val accountId = AccountId(existing.accountId)
                val callerEpoch = tabEpochs.getValue(tab).get()
                if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withLock null
                val account = accountStore.accountFor(accountId) ?: return@withLock null
                if (!backendRegistry.capabilitiesFor(account, tab).supportsArchive) return@withLock null
                val now = nowMs()
                runInTransaction {
                    documentDao.upsert(
                        existing.copy(
                            location = DocumentLocations.ARCHIVE,
                            readingProgress = 1f,
                            isSeen = true,
                            seenAtMs = if (existing.isSeen && existing.seenAtMs > 0L) existing.seenAtMs else now,
                            isDownloaded = false,
                            localContentPath = null,
                            lastReadAtMs = now,
                            sortTimestampMs = maxOf(now, existing.addedAtMs),
                        ),
                    )
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = tab,
                        accountId = accountId,
                        docId = cleanId,
                        replaceTypes = listOf(
                            MutationTypes.UPDATE_PROGRESS,
                            MutationTypes.MOVE_TO_LATER,
                            MutationTypes.MARK_UNSEEN,
                        ),
                        mutationType = MutationTypes.ARCHIVE_ARTICLE,
                        createdAtMs = now,
                    )
                }
                Triple(tab, callerEpoch, accountId)
            } ?: return@withContext
            val (tab, callerEpoch, accountId) = target
            if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withContext
            downloadManager.pruneDocumentContent(cleanId, clearCover = false)
            flushOutboxIfIdleForTab(tab, callerEpoch, accountId)
        }
    }

    suspend fun moveArticleToLater(docId: String) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return
        val laterEpoch = tabEpochs.getValue(TabSlot.LATER).get()

        withContext(ioDispatcher) {
            var consumedFeedUnseen = false
            val updated = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.LATER, laterEpoch, laterAccountId)) return@withLock null
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val now = nowMs()
                val hasValidLocal = downloadManager.hasValidLocalContent(existing)
                val wasFeed = existing.location == DocumentLocations.FEED
                consumedFeedUnseen = wasFeed && !existing.isSeen
                val nextSeen = if (wasFeed) true else existing.isSeen
                val nextSeenAtMs = when {
                    !nextSeen -> 0L
                    existing.isSeen && existing.seenAtMs > 0L -> existing.seenAtMs
                    else -> now
                }
                val next = existing.copy(
                    tabSlot = TabSlot.LATER.name,
                    providerId = laterAccount.provider.id,
                    accountId = laterAccount.id.value,
                    location = DocumentLocations.LATER,
                    isSeen = nextSeen,
                    seenAtMs = nextSeenAtMs,
                    isDownloaded = hasValidLocal,
                    localContentPath = if (hasValidLocal) existing.localContentPath else null,
                    addedAtMs = existing.addedAtMs.takeIf { it > 0L } ?: now,
                    sortTimestampMs = maxOf(now, existing.addedAtMs),
                )
                runInTransaction {
                    documentDao.upsert(next)
                    if (wasFeed) {
                        outboxDao.deleteByDocAndTypes(
                            docId = cleanId,
                            types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                        )
                    }
                    outboxDao.rebindDocTabAndAccount(
                        docId = cleanId,
                        tabSlot = TabSlot.LATER.name,
                        accountId = laterAccountId.value,
                    )
                    if (wasFeed && !existing.isSeen) {
                        outboxProcessor.enqueueMutationLocked(
                            tabSlot = TabSlot.LATER,
                            accountId = laterAccountId,
                            docId = cleanId,
                            replaceTypes = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                            mutationType = MutationTypes.MARK_SEEN,
                            createdAtMs = now,
                        )
                    }
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = TabSlot.LATER,
                        accountId = laterAccountId,
                        docId = cleanId,
                        replaceTypes = listOf(MutationTypes.ARCHIVE_ARTICLE, MutationTypes.MOVE_TO_LATER),
                        mutationType = MutationTypes.MOVE_TO_LATER,
                        createdAtMs = now,
                    )
                }
                next
            } ?: return@withContext

            if (consumedFeedUnseen) {
                onFeedUnseenConsumed?.invoke()
            }
            if (isTabValid(TabSlot.LATER, laterEpoch, laterAccountId) &&
                !downloadManager.hasValidLocalContent(updated) &&
                networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
            ) {
                runCatching {
                    downloadManager.downloadArticle(updated)
                }.onFailure { if (it is CancellationException) throw it }
            }
            flushOutboxIfIdleForTab(TabSlot.LATER, laterEpoch, laterAccountId)
        }
    }

    suspend fun saveExternalUrlToLater(
        rawUrl: String,
        sourceDoc: ReaderDocumentEntity? = null,
    ): Boolean {
        val normalizedUrl = resolveExternalHttpUrl(rawUrl) ?: return false
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return false
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return false
        val laterCaps = backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER)
        if (!laterCaps.supportsSaveUrl) return false

        val callerEpoch = tabEpochs.getValue(TabSlot.LATER).get()
        if (!isTabBoundToAccount(TabSlot.LATER, callerEpoch, laterAccountId)) return false

        val syntheticDocId = buildSaveUrlOutboxDocId(laterAccountId, normalizedUrl)
        val payload = if (sourceDoc != null) {
            SaveUrlMutationPayload(
                url = normalizedUrl,
                sourceDocId = sourceDoc.id.trim().takeIf { it.isNotEmpty() },
                title = sourceDoc.title.trim().takeIf { it.isNotEmpty() },
                author = sourceDoc.author.trim().takeIf { it.isNotEmpty() },
                publishedAtMs = sourceDoc.feedPublishedAtMs.takeIf { it > 0L }
                    ?: sourceDoc.addedAtMs.takeIf { it > 0L },
                imageUrl = sourceDoc.coverUrl?.trim()?.takeIf { it.isNotEmpty() },
            )
        } else {
            SaveUrlMutationPayload(url = normalizedUrl)
        }
        val payloadJson = SharedJson.json.encodeToString(
            SaveUrlMutationPayload.serializer(),
            payload,
        )
        return withContext(ioDispatcher) {
            val updatedArticles = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.LATER, callerEpoch, laterAccountId)) return@withLock null
                val now = nowMs()
                val matchingLaterArticles = documentDao.getByTabAndAccount(
                    tabSlot = TabSlot.LATER.name,
                    accountId = laterAccount.id.value,
                ).filter {
                    it.isArticle && resolveExternalHttpUrl(it.sourceUrl) == normalizedUrl
                }
                if (matchingLaterArticles.isNotEmpty()) {
                    val updatedList = ArrayList<ReaderDocumentEntity>(matchingLaterArticles.size)
                    runInTransaction {
                        outboxDao.deleteByDocsAndTypesForTab(
                            tabSlot = TabSlot.LATER.name,
                            docIds = listOf(syntheticDocId),
                            types = listOf(MutationTypes.SAVE_URL_TO_LATER),
                        )
                        for (existing in matchingLaterArticles) {
                            if (existing.location == DocumentLocations.LATER) {
                                updatedList.add(existing)
                                continue
                            }
                            if (existing.location == DocumentLocations.ARCHIVE && laterCaps.supportsArchive) {
                                val hasValidLocal = downloadManager.hasValidLocalContent(existing)
                                val updated = existing.copy(
                                    location = DocumentLocations.LATER,
                                    isDownloaded = hasValidLocal,
                                    localContentPath = if (hasValidLocal) existing.localContentPath else null,
                                    sortTimestampMs = maxOf(now, existing.sortTimestampMs, existing.addedAtMs),
                                )
                                documentDao.upsert(updated)
                                outboxProcessor.enqueueMutationLocked(
                                    tabSlot = TabSlot.LATER,
                                    accountId = laterAccountId,
                                    docId = existing.id,
                                    replaceTypes = listOf(MutationTypes.ARCHIVE_ARTICLE, MutationTypes.MOVE_TO_LATER),
                                    mutationType = MutationTypes.MOVE_TO_LATER,
                                    createdAtMs = now,
                                )
                                updatedList.add(updated)
                            }
                        }
                    }
                    updatedList
                } else {
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = TabSlot.LATER,
                        accountId = laterAccountId,
                        docId = syntheticDocId,
                        replaceTypes = listOf(MutationTypes.SAVE_URL_TO_LATER),
                        mutationType = MutationTypes.SAVE_URL_TO_LATER,
                        payloadJson = payloadJson,
                        createdAtMs = now,
                    )
                    emptyList()
                }
            } ?: return@withContext false

            if (updatedArticles.isNotEmpty()) {
                for (updated in updatedArticles) {
                    if (isTabValid(TabSlot.LATER, callerEpoch, laterAccountId) &&
                        !downloadManager.hasValidLocalContent(updated) &&
                        networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                    ) {
                        runCatching {
                            downloadManager.downloadArticle(updated)
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                }
            }
            val flushOk = flushOutboxIfIdleForTab(TabSlot.LATER, callerEpoch, laterAccountId)
            if (updatedArticles.isNotEmpty()) true else flushOk
        }
    }

    suspend fun reconcileNewlySavedLaterDocument(
        savedRemoteId: String,
        savedDoc: NormalizedDocument?,
        account: AccountRecord,
        callerEpoch: Long,
    ) {
        if (!isTabValid(TabSlot.LATER, callerEpoch, account.id)) return
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
        val laterCaps = provider?.descriptor?.capabilitiesByTab?.get(TabSlot.LATER)
        val supportsRemoteProgressSync = laterCaps?.supportsRemoteProgressSync ?: true
        val supportsManualFullTextFetch = laterCaps?.supportsManualFullTextFetch ?: false
        val normalized = savedDoc ?: run {
            provider?.laterBackend()?.fetchArticleHtml(account, savedRemoteId)
        } ?: return

        if (!isTabValid(TabSlot.LATER, callerEpoch, account.id)) return

        val entity = outboxDbMutex.withLock {
            if (!isTabValid(TabSlot.LATER, callerEpoch, account.id)) return@withLock null
            val localId = buildLocalDocId(account, normalized.remoteId)
            val existing = documentDao.getById(localId)
            val pending = outboxDao.getByDocIds(listOf(localId))
            val next = reconciler.reconcileSingleArticle(
                account = account,
                tabSlot = TabSlot.LATER,
                remote = normalized.copy(location = NormalizedArticleLocation.LATER),
                local = existing,
                pending = pending,
                supportsRemoteProgressSync = supportsRemoteProgressSync,
                supportsManualFullTextFetch = supportsManualFullTextFetch,
            )
            documentDao.upsert(next)
            next
        } ?: return

        val canDownload = networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
        if (canDownload && isTabValid(TabSlot.LATER, callerEpoch, account.id)) {
            val inlineHtml = normalized.htmlContent?.takeIf { it.isNotBlank() }
            if (inlineHtml != null) {
                downloadManager.persistInlineArticleHtml(
                    doc = entity,
                    rawHtmlContent = inlineHtml,
                    isFullText = normalized.isFullTextContent,
                    downloadInlineImages = true,
                )
            } else if (normalized.htmlContent == null && !downloadManager.hasValidLocalContent(entity)) {
                downloadManager.downloadArticle(entity)
            }
        }
    }

    suspend fun fetchAndStoreFullArticle(docId: String): ReaderDocumentEntity? {
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !networkMonitor.isOnline) return null
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId) ?: return@withContext null
            val tabSlot = existing.resolvedTabSlot
            val accountId = AccountId(existing.accountId)
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) return@withContext null
            val account = accountStore.accountFor(accountId) ?: return@withContext null
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext null
            val caps = provider.descriptor.capabilitiesByTab[tabSlot] ?: return@withContext null
            if (!caps.supportsManualFullTextFetch) return@withContext null

            val extracted = try {
                when (tabSlot) {
                    TabSlot.FEED -> provider.feedBackend()?.fetchFullArticleHtml(
                        account = account,
                        remoteId = existing.remoteId,
                        cachedExtractedUrl = existing.extractedContentUrl,
                    )
                    TabSlot.LATER -> provider.laterBackend()?.fetchFullArticleHtml(
                        account = account,
                        remoteId = existing.remoteId,
                        cachedExtractedUrl = existing.extractedContentUrl,
                    )
                    TabSlot.BOOKS -> null
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                null
            } catch (_: Throwable) {
                null
            } ?: return@withContext null

            if (extracted.htmlContent.isBlank() || !isTabValid(tabSlot, callerEpoch, accountId)) {
                return@withContext null
            }

            downloadManager.writeFullTextArticle(existing, extracted)
        }
    }

    fun isFeedAutoFullTextEnabled(doc: ReaderDocumentEntity): Boolean? {
        if (doc.resolvedTabSlot != TabSlot.FEED) return null
        val feedId = doc.feedId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val accountId = doc.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId) ?: return null
        val account = accountStore.accountFor(accountId) ?: return null
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
            ?: return null
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED] ?: return null
        if (!caps.supportsPerFeedAutoFullText) return null
        return provider.feedBackend()?.isFeedAutoFullTextEnabled(account, feedId)
    }

    suspend fun setFeedAutoFullText(
        docId: String,
        enabled: Boolean,
    ): Boolean? {
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !networkMonitor.isOnline) return null
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId) ?: return@withContext null
            val tabSlot = existing.resolvedTabSlot
            if (tabSlot != TabSlot.FEED) return@withContext null
            val feedId = existing.feedId?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext null
            val accountId = existing.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId)
                ?: return@withContext null
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) return@withContext null
            val account = accountStore.accountFor(accountId) ?: return@withContext null
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext null
            val caps = provider.descriptor.capabilitiesByTab[tabSlot] ?: return@withContext null
            if (!caps.supportsPerFeedAutoFullText) return@withContext null
            val feedBackend = provider.feedBackend() ?: return@withContext null

            val updated = try {
                feedBackend.setFeedAutoFullText(
                    account = account,
                    feedId = feedId,
                    enabled = enabled,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                null
            } catch (_: Throwable) {
                null
            } ?: return@withContext null

            if (!isTabValid(tabSlot, callerEpoch, accountId)) return@withContext null
            updated
        }
    }

    fun cachedPublicShareLink(doc: ReaderDocumentEntity): String? {
        if (doc.resolvedTabSlot != TabSlot.FEED) return null
        val remoteId = doc.remoteId.trim().takeIf { it.isNotEmpty() } ?: return null
        val accountId = doc.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId) ?: return null
        val account = accountStore.accountFor(accountId) ?: return null
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
            ?: return null
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED] ?: return null
        if (!caps.supportsPublicShareLink) return null
        return provider.feedBackend()?.cachedPublicShareLink(account, remoteId)
    }

    suspend fun createPublicShareLink(docId: String): PublicShareActionResult {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return PublicShareActionResult.Failed("Article not found")
        if (!networkMonitor.isOnline) return PublicShareActionResult.Offline
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId)
                ?: return@withContext PublicShareActionResult.Failed("Article not found")
            val tabSlot = existing.resolvedTabSlot
            if (tabSlot != TabSlot.FEED) return@withContext PublicShareActionResult.Unsupported
            val remoteId = existing.remoteId.trim().takeIf { it.isNotEmpty() }
                ?: return@withContext PublicShareActionResult.Failed("Missing remote article ID")
            val accountId = existing.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId)
                ?: return@withContext PublicShareActionResult.Failed("Missing account")
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                val liveAccount = accountStore.accountFor(accountId)
                return@withContext if (isTabBoundToAccount(tabSlot, callerEpoch, accountId) &&
                    liveAccount?.needsReauth == true
                ) {
                    PublicShareActionResult.Unauthorized
                } else {
                    PublicShareActionResult.Failed("Feed account unavailable")
                }
            }
            val account = accountStore.accountFor(accountId)
                ?: return@withContext PublicShareActionResult.Failed("Feed account unavailable")
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext PublicShareActionResult.Unsupported
            val caps = provider.descriptor.capabilitiesByTab[tabSlot]
                ?: return@withContext PublicShareActionResult.Unsupported
            if (!caps.supportsPublicShareLink) return@withContext PublicShareActionResult.Unsupported
            val feedBackend = provider.feedBackend()
                ?: return@withContext PublicShareActionResult.Unsupported

            val sharedUrl = try {
                feedBackend.createPublicShareLink(
                    account = account,
                    remoteId = remoteId,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                return@withContext PublicShareActionResult.Unauthorized
            } catch (err: BackendException.PermanentProtocol) {
                return@withContext if (err.statusCode == 404 || err.statusCode == 405) {
                    PublicShareActionResult.Unsupported
                } else {
                    PublicShareActionResult.Failed(err.message)
                }
            } catch (err: Throwable) {
                return@withContext PublicShareActionResult.Failed(
                    err.message ?: "Failed to create public share link",
                )
            }

            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                return@withContext PublicShareActionResult.Failed("Feed account changed")
            }
            val cleanUrl = sharedUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext PublicShareActionResult.Unsupported
            PublicShareActionResult.Shared(cleanUrl)
        }
    }

    suspend fun revokePublicShareLink(docId: String): PublicShareActionResult {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return PublicShareActionResult.Failed("Article not found")
        if (!networkMonitor.isOnline) return PublicShareActionResult.Offline
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId)
                ?: return@withContext PublicShareActionResult.Failed("Article not found")
            val tabSlot = existing.resolvedTabSlot
            if (tabSlot != TabSlot.FEED) return@withContext PublicShareActionResult.Unsupported
            val remoteId = existing.remoteId.trim().takeIf { it.isNotEmpty() }
                ?: return@withContext PublicShareActionResult.Failed("Missing remote article ID")
            val accountId = existing.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId)
                ?: return@withContext PublicShareActionResult.Failed("Missing account")
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                val liveAccount = accountStore.accountFor(accountId)
                return@withContext if (isTabBoundToAccount(tabSlot, callerEpoch, accountId) &&
                    liveAccount?.needsReauth == true
                ) {
                    PublicShareActionResult.Unauthorized
                } else {
                    PublicShareActionResult.Failed("Feed account unavailable")
                }
            }
            val account = accountStore.accountFor(accountId)
                ?: return@withContext PublicShareActionResult.Failed("Feed account unavailable")
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext PublicShareActionResult.Unsupported
            val caps = provider.descriptor.capabilitiesByTab[tabSlot]
                ?: return@withContext PublicShareActionResult.Unsupported
            if (!caps.supportsPublicShareLink) return@withContext PublicShareActionResult.Unsupported
            val feedBackend = provider.feedBackend()
                ?: return@withContext PublicShareActionResult.Unsupported

            val revoked = try {
                feedBackend.revokePublicShareLink(
                    account = account,
                    remoteId = remoteId,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                return@withContext PublicShareActionResult.Unauthorized
            } catch (err: BackendException.PermanentProtocol) {
                return@withContext if (err.statusCode == 404 || err.statusCode == 405) {
                    PublicShareActionResult.Unsupported
                } else {
                    PublicShareActionResult.Failed(err.message)
                }
            } catch (err: Throwable) {
                return@withContext PublicShareActionResult.Failed(
                    err.message ?: "Failed to revoke public share link",
                )
            }

            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                return@withContext PublicShareActionResult.Failed("Feed account changed")
            }
            if (revoked) {
                PublicShareActionResult.Revoked
            } else {
                PublicShareActionResult.Unsupported
            }
        }
    }

    suspend fun setDocumentFavorite(docId: String, isFavorite: Boolean) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        withContext(ioDispatcher) {
            val target = outboxDbMutex.withLock {
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val tab = existing.resolvedTabSlot
                val accountId = AccountId(existing.accountId)
                val callerEpoch = tabEpochs.getValue(tab).get()
                if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withLock null
                val account = accountStore.accountFor(accountId) ?: return@withLock null
                if (!backendRegistry.capabilitiesFor(account, tab).supportsFavorites) return@withLock null

                val now = nowMs()
                runInTransaction {
                    documentDao.updateFavoriteState(
                        id = cleanId,
                        isFavorite = isFavorite,
                        tagsJson = existing.tagsJson,
                    )
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = tab,
                        accountId = accountId,
                        docId = cleanId,
                        replaceTypes = listOf(MutationTypes.SET_FAVORITE),
                        mutationType = MutationTypes.SET_FAVORITE,
                        payloadJson = SharedJson.json.encodeToString(
                            SetFavoriteMutationPayload.serializer(),
                            SetFavoriteMutationPayload(
                                isFavorite = isFavorite,
                                opaqueTagsJson = existing.tagsJson,
                            ),
                        ),
                        createdAtMs = now,
                    )
                }
                Triple(tab, callerEpoch, accountId)
            } ?: return@withContext
            flushOutboxIfIdleForTab(target.first, target.second, target.third)
        }
    }
}
