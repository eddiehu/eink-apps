package com.epod.reader.data.sync

import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.PreparedInlineArticleFiles
import com.epod.reader.data.db.BookSeriesMetadataUpdate
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.InlineHtmlUpdate
import com.epod.reader.data.db.LocalCoverUpdate
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.AppPreferences

/**
 * Handles chunked inline HTML persistence, partitioned unpinned cache eviction, auto-downloads,
 * batched book cover/series metadata writes, and Readwise cycle hints for [SyncCoordinator].
 */
internal class SyncCacheAndAutoDownloadHelper(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val tabSyncStateStore: com.epod.reader.backends.auth.TabSyncStateStore,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val downloadManager: ContentDownloadManager,
    private val artworkRepository: MonochromeArtworkRepository,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val outboxProcessor: SyncOutboxProcessor,
    private val outboxDbMutex: Mutex,
    private val cacheEvictionMutex: Mutex,
    private val tabSyncMutexes: Map<TabSlot, Mutex>,
    private val nowMs: () -> Long,
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean = isTabValid,
    private val markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean = { tab, epoch, acc ->
        if (isTabValid(tab, epoch, acc.id) &&
            accountStore.accountFor(acc.id)?.credentials == acc.credentials
        ) {
            accountStore.markNeedsReauth(acc.id, true)
            true
        } else {
            false
        }
    },
    private val updateTabStatus: (TabSlot, (TabSyncStatus) -> TabSyncStatus) -> Unit,
    private val purgeRemoteDeletedDocument: suspend (String, TabSlot, Long, AccountId) -> Unit,
    private val cacheConfig: RssOfflineCacheConfig = RssOfflineCacheConfig.DEFAULT,
    private val onOutboxPending: ((minLatencyMs: Long) -> Unit)? = null,
    private val onOutboxEmpty: (() -> Unit)? = null,
) {
    internal data class InlineHtmlCommitOutcome(
        val committedIds: List<String>,
        val rejectedDocIds: List<String>,
    )

    private data class InlineHtmlWorkItem(
        val entity: ReaderDocumentEntity,
        val rawHtml: String,
        val isFullText: Boolean,
        val downloadInlineImages: Boolean,
    )

    fun isPinnedDocument(doc: ReaderDocumentEntity): Boolean = when (doc.kind) {
        DocumentKinds.ARTICLE -> doc.location == DocumentLocations.LATER
        DocumentKinds.BOOK -> doc.resolvedBookStatus == BookStatus.READING
        else -> false
    }

    fun isRssFeedHtmlBudgetDoc(doc: ReaderDocumentEntity): Boolean =
        doc.tabSlot == TabSlot.FEED.name &&
            doc.providerId != ProviderType.READWISE.id

    fun effectiveRssSeenBaselineMs(doc: ReaderDocumentEntity): Long =
        doc.seenAtMs.takeIf { it > 0L }
            ?: maxOf(doc.lastReadAtMs, doc.addedAtMs, doc.feedPublishedAtMs)

    fun computeAllowedRssFeedHtmlIds(
        upserts: List<ReaderDocumentEntity>,
        existingById: Map<String, ReaderDocumentEntity>,
        removedIds: Collection<String>,
        preloadedIds: Set<String>,
        syncStartedMs: Long,
    ): Set<String> {
        val rssTtlCutoffMs = syncStartedMs - cacheConfig.seenTtlMs
        val removedSet = removedIds.toHashSet()
        val upsertIds = upserts.mapTo(HashSet(upserts.size)) { it.id }
        val unseenCandidates = ArrayList<ReaderDocumentEntity>()
        val allowedSeenIds = HashSet<String>()

        fun considerDoc(doc: ReaderDocumentEntity, hasCandidateContent: Boolean) {
            if (!isRssFeedHtmlBudgetDoc(doc) || isPinnedDocument(doc) || !hasCandidateContent) return
            if (doc.isSeen) {
                if (effectiveRssSeenBaselineMs(doc) >= rssTtlCutoffMs) {
                    allowedSeenIds.add(doc.id)
                }
            } else {
                unseenCandidates.add(doc)
            }
        }

        for (doc in existingById.values) {
            if (doc.id !in removedSet && doc.id !in upsertIds) {
                considerDoc(doc, hasCandidateContent = doc.isDownloaded || !doc.localContentPath.isNullOrBlank())
            }
        }
        for (doc in upserts) {
            considerDoc(
                doc,
                hasCandidateContent = doc.id in preloadedIds || doc.isDownloaded || !doc.localContentPath.isNullOrBlank(),
            )
        }

        val allowedUnseenIds = unseenCandidates
            .sortedWith(RSS_UNSEEN_ORDER_COMPARATOR)
            .take(cacheConfig.maxHtmlDocs)
            .mapTo(HashSet()) { it.id }
        return allowedUnseenIds + allowedSeenIds
    }

    internal suspend fun commitPreparedInlineHtmlBatchLocked(
        prepared: List<PreparedInlineArticleFiles>,
        stillValid: () -> Boolean,
        allowCommit: (live: ReaderDocumentEntity, item: PreparedInlineArticleFiles) -> Boolean,
        shouldRejectForDelete: (live: ReaderDocumentEntity?) -> Boolean,
        charCountSelector: (live: ReaderDocumentEntity, item: PreparedInlineArticleFiles) -> Int,
    ): InlineHtmlCommitOutcome {
        if (prepared.isEmpty()) {
            return InlineHtmlCommitOutcome(emptyList(), emptyList())
        }
        if (!stillValid()) {
            return InlineHtmlCommitOutcome(emptyList(), prepared.map { it.docId })
        }
        val liveById = documentDao.getByIds(prepared.map { it.docId }).associateBy { it.id }
        val batchUpdates = ArrayList<InlineHtmlUpdate>(prepared.size)
        val rejectedIds = ArrayList<String>()
        for (item in prepared) {
            val liveRow = liveById[item.docId]
            if (liveRow != null && allowCommit(liveRow, item)) {
                batchUpdates.add(
                    InlineHtmlUpdate(
                        id = item.docId,
                        isFullText = liveRow.isFullTextFetched || item.isFullText,
                        localContentPath = item.htmlFile.absolutePath,
                        charCount = charCountSelector(liveRow, item),
                    ),
                )
            } else if (shouldRejectForDelete(liveRow)) {
                rejectedIds.add(item.docId)
            }
        }
        if (batchUpdates.isNotEmpty()) {
            documentDao.updateFullTextBatch(batchUpdates)
        }
        return InlineHtmlCommitOutcome(
            committedIds = batchUpdates.map { it.id },
            rejectedDocIds = rejectedIds,
        )
    }

    internal suspend fun commitPreparedInlineHtmlBatch(
        prepared: List<PreparedInlineArticleFiles>,
        stillValid: () -> Boolean,
        allowCommit: (live: ReaderDocumentEntity, item: PreparedInlineArticleFiles) -> Boolean,
        shouldRejectForDelete: (live: ReaderDocumentEntity?) -> Boolean,
        charCountSelector: (live: ReaderDocumentEntity, item: PreparedInlineArticleFiles) -> Int,
    ): InlineHtmlCommitOutcome {
        if (prepared.isEmpty()) {
            return InlineHtmlCommitOutcome(emptyList(), emptyList())
        }
        return outboxDbMutex.withLock {
            var outcome = InlineHtmlCommitOutcome(emptyList(), emptyList())
            runInTransaction {
                outcome = commitPreparedInlineHtmlBatchLocked(
                    prepared = prepared,
                    stillValid = stillValid,
                    allowCommit = allowCommit,
                    shouldRejectForDelete = shouldRejectForDelete,
                    charCountSelector = charCountSelector,
                )
            }
            outcome
        }
    }

    internal suspend fun rollbackRejectedInlineHtmlFiles(
        rejectedIds: Collection<String>,
        shouldDeleteLive: suspend (ReaderDocumentEntity?) -> Boolean,
    ) {
        for (rejectedId in rejectedIds) {
            downloadManager.deleteDocumentLocalFilesIf(rejectedId) {
                outboxDbMutex.withLock {
                    shouldDeleteLive(documentDao.getById(rejectedId))
                }
            }
        }
    }

    suspend fun persistPreloadedInlineHtmlBatch(
        tab: TabSlot,
        callerEpoch: Long,
        accountId: AccountId,
        entities: List<ReaderDocumentEntity>,
        existingById: Map<String, ReaderDocumentEntity>,
        removedIds: Collection<String>,
        preloadedHtmlById: Map<String, String>,
        preloadedInlineFlagsById: Map<String, Boolean>,
        canAutoDownload: Boolean,
        syncStartedMs: Long,
        applyRssFeedBudgetSlice: Boolean,
    ): Set<String> {
        if (preloadedHtmlById.isEmpty() || entities.isEmpty()) return emptySet()

        val rssTtlCutoffMs = syncStartedMs - cacheConfig.seenTtlMs
        val allowedRssFeedIds: Set<String>? = if (tab == TabSlot.FEED && applyRssFeedBudgetSlice) {
            computeAllowedRssFeedHtmlIds(
                upserts = entities,
                existingById = existingById,
                removedIds = removedIds,
                preloadedIds = preloadedHtmlById.keys,
                syncStartedMs = syncStartedMs,
            )
        } else {
            null
        }

        val workItems = ArrayList<InlineHtmlWorkItem>()
        for (entity in entities) {
            if (entity.location == DocumentLocations.ARCHIVE) continue
            val rawHtml = preloadedHtmlById[entity.id] ?: continue
            val existingLocal = existingById[entity.id]
            val isFullText = preloadedInlineFlagsById[entity.id] == true
            if (existingLocal?.isFullTextFetched == true && !isFullText) {
                continue
            }
            val isRssDoc = isRssFeedHtmlBudgetDoc(entity)
            if (isRssDoc && !isPinnedDocument(entity)) {
                if (entity.isSeen && effectiveRssSeenBaselineMs(entity) < rssTtlCutoffMs) {
                    continue
                }
                if (allowedRssFeedIds != null && entity.id !in allowedRssFeedIds) {
                    continue
                }
            }
            if (existingLocal != null &&
                existingLocal.isDownloaded &&
                downloadManager.hasValidLocalContent(existingLocal) &&
                !(isFullText && !existingLocal.isFullTextFetched) &&
                (isRssDoc || entity.location == DocumentLocations.LATER || existingLocal.remoteUpdatedAtMs >= entity.remoteUpdatedAtMs)
            ) {
                continue
            }
            workItems.add(
                InlineHtmlWorkItem(
                    entity = entity,
                    rawHtml = rawHtml,
                    isFullText = isFullText,
                    downloadInlineImages = (tab == TabSlot.LATER && entity.location == DocumentLocations.LATER && canAutoDownload),
                ),
            )
        }
        if (workItems.isEmpty()) return emptySet()

        val persistedIds = HashSet<String>()
        for (chunk in workItems.chunked(INLINE_HTML_BATCH_SIZE)) {
            if (!isTabValid(tab, callerEpoch, accountId)) break
            val expectedTabGen = downloadManager.currentTabGeneration(tab)

            // Guard before file I/O so stale/archived/already-fulltext rows are never overwritten on disk.
            val preLiveById = outboxDbMutex.withLock {
                if (!isTabValid(tab, callerEpoch, accountId)) return@withLock null
                documentDao.getByIds(chunk.map { it.entity.id }).associateBy { it.id }
            } ?: break

            val prepared = ArrayList<PreparedInlineArticleFiles>(chunk.size)
            for (item in chunk) {
                if (!isTabValid(tab, callerEpoch, accountId) ||
                    !downloadManager.isTabGenerationValid(tab, expectedTabGen)
                ) {
                    break
                }
                val preLive = preLiveById[item.entity.id]
                if (preLive == null ||
                    preLive.location == DocumentLocations.ARCHIVE ||
                    (preLive.isFullTextFetched && !item.isFullText)
                ) {
                    continue
                }
                val files = runCatching {
                    if (tab == TabSlot.FEED && isRssFeedHtmlBudgetDoc(item.entity)) {
                        downloadManager.prepareRawInlineHtmlFile(
                            doc = item.entity,
                            rawHtmlContent = item.rawHtml,
                            isFullText = item.isFullText,
                        )
                    } else {
                        downloadManager.prepareInlineArticleFiles(
                            doc = item.entity,
                            rawHtmlContent = item.rawHtml,
                            isFullText = item.isFullText,
                            downloadInlineImages = item.downloadInlineImages,
                        )
                    }
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                if (files != null) {
                    prepared.add(files)
                }
            }
            if (prepared.isEmpty()) continue

            val commitOutcome = commitPreparedInlineHtmlBatch(
                prepared = prepared,
                stillValid = {
                    isTabValid(tab, callerEpoch, accountId) &&
                        downloadManager.isTabGenerationValid(tab, expectedTabGen)
                },
                allowCommit = { liveRow, item ->
                    liveRow.location != DocumentLocations.ARCHIVE &&
                        !(liveRow.isFullTextFetched && !item.isFullText)
                },
                shouldRejectForDelete = { liveRow ->
                    liveRow == null || liveRow.location == DocumentLocations.ARCHIVE
                },
                charCountSelector = { _, item -> item.charCount },
            )
            persistedIds.addAll(commitOutcome.committedIds)
            rollbackRejectedInlineHtmlFiles(commitOutcome.rejectedDocIds) { cur ->
                cur == null || cur.location == DocumentLocations.ARCHIVE || !cur.isDownloaded
            }
        }
        return persistedIds
    }

    suspend fun evictStaleOrExcessUnpinnedCache(syncStartedMs: Long) {
        cacheEvictionMutex.withLock {
            val unpinned = outboxDbMutex.withLock {
                documentDao.getDownloadedOrLocalDocs().filterNot(::isPinnedDocument)
            }
            if (unpinned.isEmpty()) return@withLock

            val candidatesToPrune = ArrayList<String>()

            // Partition 1: RSS-inline FEED articles (Feedbin / GReader):
            //  - Unseen docs: indefinite TTL, ordered oldest-first (isFullTextFetched DESC, feedPublishedAtMs ASC, id ASC), capped at 1,000 HTML (+ ~300 images)
            //  - Seen docs: 3d TTL from seenAtMs independently of the 1,000 unseen slots
            val rssTtlCutoffMs = syncStartedMs - cacheConfig.seenTtlMs
            val rssDocs = unpinned.filter(::isRssFeedHtmlBudgetDoc)
            val rssUnseenDocs = rssDocs
                .filter { !it.isSeen }
                .sortedWith(RSS_UNSEEN_ORDER_COMPARATOR)
            for ((index, doc) in rssUnseenDocs.withIndex()) {
                if (index >= cacheConfig.maxHtmlDocs) {
                    candidatesToPrune.add(doc.id)
                }
            }
            for (doc in rssDocs) {
                if (doc.isSeen && effectiveRssSeenBaselineMs(doc) < rssTtlCutoffMs) {
                    candidatesToPrune.add(doc.id)
                }
            }

            // Partition 2: LATER (ARCHIVE) + BOOKS (!READING) + Readwise FEED -> 25 docs / 7d TTL
            val standardTtlCutoffMs = syncStartedMs - UNPINNED_CACHE_TTL_MS
            val standardDocs = unpinned.filterNot(::isRssFeedHtmlBudgetDoc)
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { maxOf(it.lastReadAtMs, it.addedAtMs) }
                        .thenBy { it.id },
                )
            for ((index, doc) in standardDocs.withIndex()) {
                val activityMs = maxOf(doc.lastReadAtMs, doc.addedAtMs)
                if (index >= MAX_UNPINNED_CACHED_DOCS || activityMs < standardTtlCutoffMs) {
                    candidatesToPrune.add(doc.id)
                }
            }

            val prunedSet = candidatesToPrune.toHashSet()
            val survivingUnseenRss = rssUnseenDocs.filter { it.id !in prunedSet }
            val imageOnlyToPrune = ArrayList<String>()
            val existingImageStems = downloadManager.existingArticleImageDirStems()
            if (existingImageStems.isNotEmpty() && survivingUnseenRss.size > cacheConfig.maxImageDocs) {
                for ((index, doc) in survivingUnseenRss.withIndex()) {
                    if (index >= cacheConfig.maxImageDocs &&
                        doc.lastReadAtMs == 0L &&
                        SafeKey.toSafeFileStem(doc.id) in existingImageStems
                    ) {
                        imageOnlyToPrune.add(doc.id)
                    }
                }
            }

            for (chunk in candidatesToPrune.distinct().chunked(EVICTION_BATCH_SIZE)) {
                val stillUnpinnedIds = outboxDbMutex.withLock {
                    documentDao.getByIds(chunk)
                        .filter { !isPinnedDocument(it) }
                        .map { it.id }
                }
                if (stillUnpinnedIds.isEmpty()) continue
                for (docId in stillUnpinnedIds) {
                    downloadManager.deleteDocumentLocalFilesIf(docId) {
                        outboxDbMutex.withLock {
                            val live = documentDao.getById(docId)
                            live == null || !isPinnedDocument(live)
                        }
                    }
                }
                outboxDbMutex.withLock {
                    val recheckedIds = documentDao.getByIds(stillUnpinnedIds)
                        .filter { !isPinnedDocument(it) }
                        .map { it.id }
                    if (recheckedIds.isNotEmpty()) {
                        documentDao.resetUnpinnedDownloadStateByIds(recheckedIds)
                    }
                }
            }

            if (imageOnlyToPrune.isNotEmpty()) {
                for (chunk in imageOnlyToPrune.distinct().chunked(EVICTION_BATCH_SIZE)) {
                    val safeDocIds = outboxDbMutex.withLock {
                        documentDao.getByIds(chunk)
                            .filter { !isPinnedDocument(it) && !it.isSeen && it.lastReadAtMs == 0L }
                            .map { it.id }
                    }
                    for (docId in safeDocIds) {
                        downloadManager.deleteArticleImagesOnly(docId)
                    }
                }
            }
        }
    }

    suspend fun runTabAutoDownloads(
        tab: TabSlot,
        providerDisplayName: String,
        accountId: AccountId,
        entities: List<ReaderDocumentEntity>,
        preloadedHtmlById: Map<String, String>,
        preloadedRawUrlById: Map<String, String>,
        prefetchedUnscannedBooks: List<ReaderDocumentEntity>?,
        isInitialSync: Boolean,
        callerEpoch: Long,
    ) {
        val uniqueEntities = entities.distinctBy { it.id }
        val pendingArticles = ArrayList<ReaderDocumentEntity>()
        val pendingBookDownloads = ArrayList<ReaderDocumentEntity>()

        for (entity in uniqueEntities) {
            when (entity.kind) {
                DocumentKinds.ARTICLE -> {
                    if (entity.location == DocumentLocations.LATER &&
                        !downloadManager.hasValidLocalContent(entity)
                    ) {
                        pendingArticles.add(entity)
                    }
                }
                DocumentKinds.BOOK -> {
                    val needsCover = entity.localCoverPath == null && !entity.coverUrl.isNullOrBlank()
                    val needsEpub = entity.resolvedBookStatus == BookStatus.READING &&
                        !downloadManager.hasValidLocalContent(entity)
                    if (needsCover || needsEpub) {
                        pendingBookDownloads.add(entity)
                    }
                }
            }
        }
        if (tab == TabSlot.LATER && pendingArticles.size > 1) {
            pendingArticles.sortWith(
                compareByDescending<ReaderDocumentEntity> { it.addedAtMs }
                    .thenBy { it.id },
            )
        }

        val downloadedBookIds = HashSet<String>()
        val purgedBookIds = HashSet<String>()
        val totalDownloadWork = pendingArticles.size + pendingBookDownloads.size
        if (totalDownloadWork > 0) {
            var completedWork = 0
            val downloadLabel = if (tab == TabSlot.BOOKS) {
                "Downloading $providerDisplayName books…"
            } else {
                "Downloading ${tab.label} articles…"
            }

            updateTabStatus(tab) {
                it.copy(
                    syncProgress = SyncProgress(
                        active = true,
                        isInitialSync = isInitialSync,
                        message = downloadLabel,
                        completed = 0,
                        total = totalDownloadWork,
                    ),
                )
            }

            for (article in pendingArticles) {
                if (!isTabValid(tab, callerEpoch, accountId) ||
                    !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                ) {
                    return
                }
                val preloadedHtml = preloadedHtmlById[article.id]
                val accountSnapshot = accountStore.accountFor(accountId)
                var shouldAbortRemoteArticleDownloads = false
                try {
                    downloadManager.downloadArticle(
                        doc = article,
                        preloadedHtml = preloadedHtml,
                    )
                } catch (err: CancellationException) {
                    throw err
                } catch (_: BackendException.RateLimited) {
                    if (preloadedHtml == null) shouldAbortRemoteArticleDownloads = true
                } catch (_: BackendException.Unauthorized) {
                    if (preloadedHtml == null) {
                        if (accountSnapshot != null) {
                            markNeedsReauthIfCurrent(tab, callerEpoch, accountSnapshot)
                        }
                        shouldAbortRemoteArticleDownloads = true
                    }
                } catch (_: Throwable) {
                    // Skip individual article failure (e.g., 413/404) and continue remaining items.
                }
                if (shouldAbortRemoteArticleDownloads) break
                completedWork++
                updateTabStatus(tab) {
                    it.copy(
                        syncProgress = SyncProgress(
                            active = true,
                            isInitialSync = isInitialSync,
                            message = downloadLabel,
                            completed = completedWork,
                            total = totalDownloadWork,
                        ),
                    )
                }
            }

            val pendingCoverUpdates = ArrayList<LocalCoverUpdate>()
            var abortedBookRemoteCalls = false
            suspend fun flushPendingCoverUpdates() {
                if (pendingCoverUpdates.isEmpty()) return
                val snapshot = pendingCoverUpdates.toList()
                pendingCoverUpdates.clear()
                outboxDbMutex.withLock {
                    if (isTabValid(tab, callerEpoch, accountId)) {
                        runInTransaction {
                            documentDao.updateLocalCoverPathsBatch(snapshot)
                        }
                    }
                }
            }

            try {
                for (book in pendingBookDownloads) {
                    if (!isTabValid(tab, callerEpoch, accountId) ||
                        !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                    ) {
                        return
                    }
                    var bookPurged = false
                    val willDownloadEpub = book.resolvedBookStatus == BookStatus.READING &&
                        !downloadManager.hasValidLocalContent(book)
                    if (book.localCoverPath == null && !book.coverUrl.isNullOrBlank()) {
                        runCatching {
                            val coverFile = artworkRepository.getOrFetchCoverFile(
                                cacheKey = book.id,
                                remoteUrl = book.coverUrl,
                            )
                            if (coverFile != null && !willDownloadEpub && isTabValid(tab, callerEpoch, accountId)) {
                                pendingCoverUpdates.add(
                                    LocalCoverUpdate(
                                        id = book.id,
                                        localCoverPath = coverFile.absolutePath,
                                    ),
                                )
                            }
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                    if (pendingCoverUpdates.size >= METADATA_BATCH_SIZE) {
                        flushPendingCoverUpdates()
                    }
                    var shouldAbortRemoteBookDownloads = false
                    if (willDownloadEpub) {
                        val accountSnapshot = accountStore.accountFor(accountId)
                        val downloaded = try {
                            downloadManager.downloadDocument(
                                doc = book,
                                preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                            )
                        } catch (err: CancellationException) {
                            throw err
                        } catch (_: BackendException.Unauthorized) {
                            if (accountSnapshot != null) {
                                markNeedsReauthIfCurrent(tab, callerEpoch, accountSnapshot)
                            }
                            shouldAbortRemoteBookDownloads = true
                            null
                        } catch (_: BackendException.RateLimited) {
                            shouldAbortRemoteBookDownloads = true
                            null
                        } catch (_: BackendException.Deleted) {
                            purgeRemoteDeletedDocument(book.id, TabSlot.BOOKS, callerEpoch, accountId)
                            purgedBookIds.add(book.id)
                            bookPurged = true
                            null
                        } catch (_: Throwable) {
                            null
                        }
                        if (shouldAbortRemoteBookDownloads) {
                            abortedBookRemoteCalls = true
                            break
                        }
                        if (!bookPurged && downloaded?.seriesMetadataScanned == true) {
                            downloadedBookIds.add(book.id)
                        }
                    }
                    completedWork++
                    updateTabStatus(tab) {
                        it.copy(
                            syncProgress = SyncProgress(
                                active = true,
                                isInitialSync = isInitialSync,
                                message = downloadLabel,
                                completed = completedWork,
                                total = totalDownloadWork,
                            ),
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    flushPendingCoverUpdates()
                }
            }
            if (abortedBookRemoteCalls) return
        }

        if (tab == TabSlot.BOOKS) {
            val unscanned = prefetchedUnscannedBooks ?: documentDao.getUnscannedBookCandidates()
            val pendingSeriesScans = (uniqueEntities + unscanned)
                .distinctBy { it.id }
                .filter { entity ->
                    entity.isBook &&
                        !entity.seriesMetadataScanned &&
                        entity.id !in downloadedBookIds &&
                        entity.id !in purgedBookIds
                }
            if (pendingSeriesScans.isNotEmpty()) {
                var scannedWork = 0
                val totalScanWork = pendingSeriesScans.size
                val seriesLabel = "Scanning book series…"
                updateTabStatus(tab) {
                    it.copy(
                        syncProgress = SyncProgress(
                            active = true,
                            isInitialSync = isInitialSync,
                            message = seriesLabel,
                            completed = 0,
                            total = totalScanWork,
                        ),
                    )
                }
                val liveById = documentDao.getByIds(pendingSeriesScans.map { it.id }).associateBy { it.id }
                val pendingSeriesUpdates = ArrayList<BookSeriesMetadataUpdate>()
                suspend fun flushPendingSeriesUpdates() {
                    if (pendingSeriesUpdates.isEmpty()) return
                    val snapshot = pendingSeriesUpdates.toList()
                    pendingSeriesUpdates.clear()
                    outboxDbMutex.withLock {
                        if (isTabValid(tab, callerEpoch, accountId)) {
                            runInTransaction {
                                documentDao.updateBookSeriesMetadataBatch(snapshot)
                            }
                        }
                    }
                }

                try {
                    for (book in pendingSeriesScans) {
                        if (!isTabValid(tab, callerEpoch, accountId) ||
                            !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                        ) {
                            return
                        }
                        val current = liveById[book.id]
                        var shouldAbortRemoteSeriesScans = false
                        if (current != null && !current.seriesMetadataScanned) {
                            val seriesUpdate = if (downloadManager.hasValidLocalContent(current)) {
                                runCatching {
                                    downloadManager.scanLocalBookSeriesMetadataForBatch(current)
                                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                            } else {
                                val accountSnapshot = accountStore.accountFor(accountId)
                                try {
                                    downloadManager.sniffRemoteBookSeriesMetadataForBatch(
                                        doc = current,
                                        preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                                    )
                                } catch (err: CancellationException) {
                                    throw err
                                } catch (_: BackendException.Unauthorized) {
                                    if (accountSnapshot != null) {
                                        markNeedsReauthIfCurrent(tab, callerEpoch, accountSnapshot)
                                    }
                                    shouldAbortRemoteSeriesScans = true
                                    null
                                } catch (_: BackendException.RateLimited) {
                                    shouldAbortRemoteSeriesScans = true
                                    null
                                } catch (_: BackendException.Deleted) {
                                    purgeRemoteDeletedDocument(current.id, TabSlot.BOOKS, callerEpoch, accountId)
                                    null
                                } catch (_: Throwable) {
                                    null
                                }
                            }
                            if (shouldAbortRemoteSeriesScans) break
                            if (seriesUpdate != null) {
                                pendingSeriesUpdates.add(seriesUpdate)
                            }
                            if (pendingSeriesUpdates.size >= METADATA_BATCH_SIZE) {
                                flushPendingSeriesUpdates()
                            }
                        }
                        scannedWork++
                        updateTabStatus(tab) {
                            it.copy(
                                syncProgress = SyncProgress(
                                    active = true,
                                    isInitialSync = isInitialSync,
                                    message = seriesLabel,
                                    completed = scannedWork,
                                    total = totalScanWork,
                                ),
                            )
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        flushPendingSeriesUpdates()
                    }
                }
            }
        }
    }

    suspend fun flushOutboxIfIdleForTab(
        tab: TabSlot,
        callerEpoch: Long,
        accountId: AccountId,
    ): Boolean {
        if (!isTabValid(tab, callerEpoch, accountId)) return false
        if (!networkMonitor.isOnline) {
            onOutboxPending?.invoke(0L)
            return true
        }
        onOutboxPending?.invoke(OutboxFlushScheduler.DEFAULT_SAFETY_LATENCY_MS)
        if (tabSyncMutexes.getValue(tab).isLocked) return true
        val outcome = outboxProcessor.flushPendingOutboxForTab(tab)
        if (outcome.unauthorized) {
            if (isTabBoundToAccount(tab, callerEpoch, accountId)) {
                updateTabStatus(tab) {
                    it.copy(needsReauth = true, errorMessage = outcome.lastErrorMessage)
                }
            }
        }
        val remainingEmpty = outboxDbMutex.withLock { outboxDao.getAllOrdered().isEmpty() }
        if (remainingEmpty) {
            onOutboxEmpty?.invoke()
        } else if (!outcome.allSucceeded && !outcome.unauthorized) {
            onOutboxPending?.invoke(0L)
        }
        return outcome.allSucceeded
    }

    suspend fun computeReadwiseCycleHints(
        boundTabs: List<TabSlot>,
        forceFullSync: Boolean,
        reconcileBooksCatalog: Boolean,
    ): Pair<Map<AccountId, String>, Boolean> {
        val watermarksByAccount = HashMap<AccountId, Pair<Long, String>>()
        var booksRunningDelta = false

        for (tab in boundTabs) {
            val accId = accountStore.bindingFor(tab) ?: continue
            val acc = accountStore.accountFor(accId) ?: continue
            if (acc.provider != ProviderType.READWISE || acc.needsReauth) continue

            val tabForcedFull = forceFullSync || (tab == TabSlot.BOOKS && reconcileBooksCatalog)
            if (!tabForcedFull) {
                if (tab == TabSlot.BOOKS) {
                    booksRunningDelta = true
                }
                val st = tabSyncStateStore.get(tab) ?: continue
                val wm = st.lastSyncWatermark?.takeIf { it.isNotBlank() } ?: continue
                val parsedMs = IsoTimestamps.parseEpochMs(wm)
                val existing = watermarksByAccount[accId]
                if (existing == null || (parsedMs > 0L && (existing.first <= 0L || parsedMs < existing.first))) {
                    watermarksByAccount[accId] = parsedMs to wm
                }
            }
        }

        val hasUnscannedBooks = if (booksRunningDelta) {
            documentDao.getUnscannedBookCandidates().isNotEmpty()
        } else {
            false
        }
        return watermarksByAccount.mapValues { it.value.second } to hasUnscannedBooks
    }

    fun computeCanLoadMore(tab: TabSlot, state: TabSyncState?): Boolean {
        val accId = accountStore.bindingFor(tab) ?: return false
        val acc = accountStore.accountFor(accId) ?: return false
        val supports = backendRegistry.capabilitiesFor(acc, tab).supportsLoadMoreHistory
        if (!supports) return false
        return when (tab) {
            TabSlot.FEED -> !(state?.historyExhausted ?: false)
            TabSlot.LATER -> state != null &&
                (
                    state.historyPaginationInitialized ||
                        !state.lastSyncWatermark.isNullOrBlank() ||
                        state.lastFullSyncEpochMs > 0L
                    ) &&
                !state.historyExhausted
            TabSlot.BOOKS -> false
        }
    }

    fun minPositiveTimestamp(a: Long, b: Long): Long = when {
        a > 0L && b > 0L -> minOf(a, b)
        a > 0L -> a
        b > 0L -> b
        else -> Long.MAX_VALUE
    }

    companion object {
        const val FEED_SYNC_WINDOW_MS = 30L * 24L * 3_600_000L
        const val UNPINNED_CACHE_TTL_MS = 7L * 24L * 3_600_000L
        const val MAX_UNPINNED_CACHED_DOCS = 25
        const val RSS_FEED_CACHE_TTL_MS = 3L * 24L * 3_600_000L
        const val MAX_CACHED_RSS_FEED_HTML_DOCS = 1_000
        const val RSS_FEED_UNSEEN_HTML_LOW_WATER = 800
        const val MAX_PREFETCHED_RSS_FEED_IMAGE_DOCS = 300
        const val RSS_FEED_UNSEEN_IMAGE_LOW_WATER = 200
        private const val INLINE_HTML_BATCH_SIZE = 32
        private const val METADATA_BATCH_SIZE = 25
        private const val EVICTION_BATCH_SIZE = 500

        internal val RSS_UNSEEN_ORDER_COMPARATOR =
            compareByDescending<ReaderDocumentEntity> { it.isFullTextFetched }
                .thenBy { it.feedPublishedAtMs }
                .thenBy { it.id }
    }
}
