package com.epod.reader.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.PreparedInlineArticleFiles
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.RssFeedBackfillRow
import com.epod.reader.data.prefs.AppPreferences

internal data class RssOfflineCacheConfig(
    val maxHtmlDocs: Int = SyncCacheAndAutoDownloadHelper.MAX_CACHED_RSS_FEED_HTML_DOCS,
    val htmlLowWater: Int = SyncCacheAndAutoDownloadHelper.RSS_FEED_UNSEEN_HTML_LOW_WATER,
    val maxImageDocs: Int = SyncCacheAndAutoDownloadHelper.MAX_PREFETCHED_RSS_FEED_IMAGE_DOCS,
    val imageLowWater: Int = SyncCacheAndAutoDownloadHelper.RSS_FEED_UNSEEN_IMAGE_LOW_WATER,
    val seenTtlMs: Long = SyncCacheAndAutoDownloadHelper.RSS_FEED_CACHE_TTL_MS,
    val htmlCommitChunk: Int = DEFAULT_HTML_COMMIT_CHUNK,
) {
    companion object {
        const val DEFAULT_HTML_COMMIT_CHUNK = 100
        val DEFAULT = RssOfflineCacheConfig()
    }
}

/**
 * Owns RSS Feed offline Stage A (1,000 unseen HTML top-up) and Stage B (300 unseen mode-matched
 * image prefetch on unmetered Wi-Fi) scheduling, coalescing, job cancellation, and pipelined
 * execution for [SyncCoordinator].
 */
internal class RssFeedOfflineBackfillDelegate(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val documentDao: ReaderDocumentDao,
    private val downloadManager: ContentDownloadManager,
    private val artworkRepository: MonochromeArtworkRepository,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val cacheHelper: SyncCacheAndAutoDownloadHelper,
    private val outboxDbMutex: Mutex,
    private val tabEpochs: Map<TabSlot, AtomicLong>,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean,
    private val prefetchScope: CoroutineScope?,
    private val cacheConfig: RssOfflineCacheConfig = RssOfflineCacheConfig.DEFAULT,
) {
    private val feedPrefetchMutex = Mutex()
    private val feedBackfillGeneration = AtomicLong(0L)
    private val activeFeedBackfillLock = Any()
    private val activeFeedBackfillJobs = HashSet<Job>()
    private var activeLaunchedJob: Job? = null
    private var pendingTrigger: SyncCoordinator.FeedBackfillTrigger? = null

    fun onFeedUnseenConsumed() = launchRssFeedBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)

    fun onColorModeChanged() = launchRssFeedBackfill(SyncCoordinator.FeedBackfillTrigger.MODE_SWITCH)

    fun onWifiReconnected() = launchRssFeedBackfill(SyncCoordinator.FeedBackfillTrigger.WIFI_RECONNECT)

    fun isRssFeedBound(): Boolean {
        val accId = accountStore.bindingFor(TabSlot.FEED) ?: return false
        val acc = accountStore.accountFor(accId) ?: return false
        return acc.provider != ProviderType.READWISE && !acc.needsReauth
    }

    internal fun bumpFeedBackfillGenerationForTest() {
        feedBackfillGeneration.incrementAndGet()
    }

    fun invalidateFeedBackfill(): List<Job> {
        feedBackfillGeneration.incrementAndGet()
        val jobsToCancel = synchronized(activeFeedBackfillLock) {
            pendingTrigger = null
            activeLaunchedJob = null
            activeFeedBackfillJobs.toList()
        }
        for (job in jobsToCancel) {
            job.cancel()
        }
        return jobsToCancel
    }

    suspend fun invalidateFeedBackfillAndJoin() {
        val jobs = invalidateFeedBackfill()
        for (job in jobs) {
            job.join()
        }
    }

    private fun triggerPriority(trigger: SyncCoordinator.FeedBackfillTrigger): Int = when (trigger) {
        SyncCoordinator.FeedBackfillTrigger.THRESHOLD -> 1
        SyncCoordinator.FeedBackfillTrigger.WIFI_RECONNECT -> 2
        SyncCoordinator.FeedBackfillTrigger.MODE_SWITCH -> 3
        SyncCoordinator.FeedBackfillTrigger.SYNC -> 4
    }

    fun launchRssFeedBackfill(trigger: SyncCoordinator.FeedBackfillTrigger) {
        val scope = prefetchScope ?: return
        if (!isRssFeedBound()) return
        if (trigger == SyncCoordinator.FeedBackfillTrigger.WIFI_RECONNECT ||
            trigger == SyncCoordinator.FeedBackfillTrigger.MODE_SWITCH
        ) {
            val net = networkMonitor.networkStateFlow.value
            if (!net.isConnected || !net.isUnmeteredWifi) return
        }
        val launchContext = if (scope.coroutineContext[ContinuationInterceptor] != null) {
            EmptyCoroutineContext
        } else {
            ioDispatcher
        }
        var jobToStart: Job? = null
        synchronized(activeFeedBackfillLock) {
            val existing = activeLaunchedJob
            if (existing != null && existing.isActive) {
                val cur = pendingTrigger
                if (cur == null || triggerPriority(trigger) > triggerPriority(cur)) {
                    pendingTrigger = trigger
                }
                return
            }
            lateinit var job: Job
            job = scope.launch(launchContext, start = CoroutineStart.LAZY) {
                try {
                    var nextTrigger: SyncCoordinator.FeedBackfillTrigger? = trigger
                    while (nextTrigger != null) {
                        val currentTrigger = nextTrigger
                        runRssFeedOfflineBackfill(currentTrigger)
                        nextTrigger = synchronized(activeFeedBackfillLock) {
                            if (!isRssFeedBound()) {
                                pendingTrigger = null
                                null
                            } else {
                                pendingTrigger.also { pendingTrigger = null }
                            }
                        }
                    }
                } finally {
                    synchronized(activeFeedBackfillLock) {
                        if (activeLaunchedJob === job) {
                            activeLaunchedJob = null
                        }
                        activeFeedBackfillJobs.remove(job)
                    }
                }
            }
            activeLaunchedJob = job
            activeFeedBackfillJobs.add(job)
            jobToStart = job
        }
        val job = jobToStart ?: return
        if (!isRssFeedBound()) {
            synchronized(activeFeedBackfillLock) {
                if (activeLaunchedJob === job) {
                    activeLaunchedJob = null
                }
                activeFeedBackfillJobs.remove(job)
            }
            job.cancel()
            return
        }
        job.start()
    }

    suspend fun runRssFeedOfflineBackfill(
        trigger: SyncCoordinator.FeedBackfillTrigger,
        deadlineEpochMs: Long? = null,
    ): Boolean = withContext(ioDispatcher) {
        val callerJob = currentCoroutineContext()[Job]
        if (callerJob != null) {
            synchronized(activeFeedBackfillLock) {
                activeFeedBackfillJobs.add(callerJob)
            }
        }
        try {
            feedPrefetchMutex.withLock {
                val startEpoch = tabEpochs.getValue(TabSlot.FEED).get()
                val startGen = feedBackfillGeneration.get()
                val accountId = accountStore.bindingFor(TabSlot.FEED) ?: return@withLock true
                val account = accountStore.accountFor(accountId) ?: return@withLock true
                if (account.provider == ProviderType.READWISE || account.needsReauth) return@withLock true
                val feedBackend = runCatching {
                    backendRegistry.providerFor(account.provider).feedBackend()
                }.getOrNull() ?: return@withLock true

                fun isBackfillValid(): Boolean =
                    feedBackfillGeneration.get() == startGen &&
                        isTabValid(TabSlot.FEED, startEpoch, accountId)

                fun isWithinDeadline(): Boolean =
                    deadlineEpochMs == null || nowMs() < deadlineEpochMs

                var completedWithinDeadline = true

                // Stage A: Unseen HTML top-up (up to 1,000 oldest-first; respects wifiOnlyDownloadsFlow)
                if (trigger != SyncCoordinator.FeedBackfillTrigger.MODE_SWITCH &&
                    isBackfillValid() &&
                    networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                ) {
                    if (!isWithinDeadline()) {
                        return@withLock false
                    }
                    val targetHtmlWindow = outboxDbMutex.withLock {
                        documentDao.getRssFeedUnseenCandidates(
                            tabSlot = TabSlot.FEED.name,
                            accountId = accountId.value,
                            limit = cacheConfig.maxHtmlDocs,
                        )
                    }

                    val shouldRunStageA = if (trigger == SyncCoordinator.FeedBackfillTrigger.THRESHOLD) {
                        val fastCachedHtmlCount = targetHtmlWindow.count {
                            it.isDownloaded && !it.localContentPath.isNullOrBlank()
                        }
                        fastCachedHtmlCount < cacheConfig.htmlLowWater
                    } else {
                        true
                    }

                    if (shouldRunStageA) {
                        val missingHtmlDocs = targetHtmlWindow.filter {
                            !(it.isDownloaded && downloadManager.hasValidLocalContentPath(it.localContentPath))
                        }
                        for (chunk in missingHtmlDocs.chunked(cacheConfig.htmlCommitChunk.coerceAtLeast(1))) {
                            currentCoroutineContext().ensureActive()
                            if (!isWithinDeadline()) {
                                completedWithinDeadline = false
                                break
                            }
                            if (!isBackfillValid() ||
                                !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                            ) {
                                break
                            }
                            val remoteByLocalEntity = chunk.associateBy { it.remoteId }
                            val fetchedDocs = try {
                                feedBackend.fetchArticlesHtmlByIds(account, chunk.map { it.remoteId })
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: BackendException.Unauthorized) {
                                if (isBackfillValid() &&
                                    accountStore.accountFor(account.id)?.credentials == account.credentials
                                ) {
                                    accountStore.markNeedsReauth(account.id, true)
                                }
                                break
                            } catch (_: Throwable) {
                                break
                            }
                            if (!isBackfillValid()) break

                            val prepared = ArrayList<PreparedInlineArticleFiles>(fetchedDocs.size)
                            for (remoteDoc in fetchedDocs) {
                                val rawHtml = remoteDoc.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                                val localRow = remoteByLocalEntity[remoteDoc.remoteId] ?: continue
                                val files = runCatching {
                                    downloadManager.prepareRawInlineHtmlFile(
                                        doc = localRow.toMinimalEntity(account),
                                        rawHtmlContent = rawHtml,
                                        isFullText = remoteDoc.isFullTextContent,
                                        skipIfAlreadyDownloaded = true,
                                        requireExistingRow = true,
                                    )
                                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                                if (files != null) {
                                    prepared.add(files)
                                }
                            }
                            if (prepared.isEmpty()) continue

                            val commitOutcome = cacheHelper.commitPreparedInlineHtmlBatch(
                                prepared = prepared,
                                stillValid = ::isBackfillValid,
                                allowCommit = { live, item ->
                                    live.tabSlot == TabSlot.FEED.name &&
                                        live.location == DocumentLocations.FEED &&
                                        !(live.isFullTextFetched && !item.isFullText)
                                },
                                shouldRejectForDelete = { live ->
                                    live == null || live.location == DocumentLocations.ARCHIVE || !live.isDownloaded
                                },
                                charCountSelector = { live, item -> maxOf(item.charCount, live.charCount) },
                            )
                            cacheHelper.rollbackRejectedInlineHtmlFiles(commitOutcome.rejectedDocIds) { live ->
                                isTabBoundToAccount(TabSlot.FEED, startEpoch, accountId) &&
                                    (live == null || !live.isDownloaded)
                            }
                        }
                    }
                }

                if (!completedWithinDeadline) return@withLock false

                // Stage B: 300-doc mode-matched image prefetch (strictly unmetered Wi-Fi)
                fun isUnmeteredWifiOnline(): Boolean {
                    val net = networkMonitor.networkStateFlow.value
                    return net.isConnected && net.isUnmeteredWifi
                }
                if (!isBackfillValid() || !isUnmeteredWifiOnline()) return@withLock true
                if (!isWithinDeadline()) return@withLock false

                val colorMode = artworkRepository.isColorMode
                val unseenForImages = outboxDbMutex.withLock {
                    documentDao.getRssFeedDownloadedUnseenCandidates(
                        tabSlot = TabSlot.FEED.name,
                        accountId = accountId.value,
                        limit = cacheConfig.maxImageDocs,
                    )
                }

                if (trigger == SyncCoordinator.FeedBackfillTrigger.THRESHOLD) {
                    var prefetchedCount = 0
                    for (row in unseenForImages) {
                        if (downloadManager.hasFeedImagePrefetchMarker(row.id, colorMode)) {
                            prefetchedCount++
                            if (prefetchedCount >= cacheConfig.imageLowWater) {
                                return@withLock true
                            }
                        }
                    }
                }

                val candidates = unseenForImages.filter { row ->
                    !downloadManager.hasFeedImagePrefetchMarker(row.id, colorMode)
                }
                if (candidates.isEmpty()) return@withLock true

                val deadlineExceeded = AtomicBoolean(false)
                val nextIndex = AtomicInteger(0)
                val sharedImageSemaphore = Semaphore(ContentDownloadManager.DEFAULT_FEED_PREFETCH_CONCURRENCY)
                val workerCount = minOf(STAGE_B_ARTICLE_CONCURRENCY, candidates.size)

                coroutineScope {
                    repeat(workerCount) {
                        launch {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (!isBackfillValid() ||
                                    !isUnmeteredWifiOnline() ||
                                    artworkRepository.isColorMode != colorMode
                                ) {
                                    break
                                }
                                if (!isWithinDeadline()) {
                                    deadlineExceeded.set(true)
                                    break
                                }
                                val idx = nextIndex.getAndIncrement()
                                if (idx >= candidates.size) break
                                val row = candidates[idx]
                                if (!downloadManager.hasValidLocalContentPath(row.localContentPath)) continue
                                if (downloadManager.hasFeedImagePrefetchMarker(row.id, colorMode)) continue
                                try {
                                    downloadManager.prefetchFeedArticleImages(
                                        doc = row.toMinimalEntity(account),
                                        colorMode = colorMode,
                                        sharedPermitSemaphore = sharedImageSemaphore,
                                    ) {
                                        if (!isWithinDeadline()) {
                                            deadlineExceeded.set(true)
                                            false
                                        } else {
                                            isBackfillValid() &&
                                                isUnmeteredWifiOnline() &&
                                                artworkRepository.isColorMode == colorMode
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    // Best-effort per-article prefetch
                                }
                            }
                        }
                    }
                }
                !deadlineExceeded.get()
            }
        } finally {
            if (callerJob != null) {
                synchronized(activeFeedBackfillLock) {
                    activeFeedBackfillJobs.remove(callerJob)
                }
            }
        }
    }

    private fun RssFeedBackfillRow.toMinimalEntity(account: AccountRecord): ReaderDocumentEntity =
        ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.FEED.name,
            providerId = account.provider.id,
            accountId = account.id.value,
            remoteId = remoteId,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "",
            isDownloaded = isDownloaded,
            localContentPath = localContentPath,
            feedPublishedAtMs = feedPublishedAtMs,
            sourceUrl = sourceUrl,
            isFullTextFetched = isFullTextFetched,
        )

    companion object {
        private const val STAGE_B_ARTICLE_CONCURRENCY = 4
    }
}
