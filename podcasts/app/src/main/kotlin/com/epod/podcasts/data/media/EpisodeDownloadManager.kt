package com.epod.podcasts.data.media

import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.PocketCastsApiClient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueuedEpisodeEntity

data class StorageStats(
    val downloadedEpisodeCount: Int,
    val totalBytes: Long,
) {
    val totalMegabytes: Float
        get() = totalBytes.toFloat() / (1024f * 1024f)
}

interface EpisodeDownloadController {
    val storageStatsFlow: StateFlow<StorageStats>
    suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>)
    suspend fun deleteEpisodeFiles(episodeUuid: String)
    suspend fun deleteAllDownloads()
    suspend fun invalidateCorruptLocalAudio(episodeUuid: String) {
        deleteEpisodeFiles(episodeUuid)
    }
    fun getLocalAudioFileIfReady(episodeUuid: String): File?
    fun refreshStorageStats(): StorageStats
}

class EpisodeDownloadManager(
    private val episodesDir: File,
    private val localStore: PodcastLocalStore,
    private val appPreferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    httpClientProvider: () -> OkHttpClient,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onEpisodeDownloaded: (suspend (episodeUuid: String, audioFile: File) -> Unit)? = null,
    internal val maxEpisodeAudioBytes: Long = MAX_EPISODE_AUDIO_BYTES,
    internal val maxTotalAudioCacheBytes: Long = MAX_TOTAL_AUDIO_CACHE_BYTES,
    internal val minFreeSpaceBytes: Long = MIN_FREE_SPACE_BYTES,
    private val usableSpaceBytesProvider: () -> Long = { episodesDir.apply { mkdirs() }.usableSpace },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : EpisodeDownloadController {

    constructor(
        episodesDir: File,
        localStore: PodcastLocalStore,
        appPreferences: AppPreferences,
        networkMonitor: NetworkMonitor,
        httpClient: OkHttpClient,
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onEpisodeDownloaded: (suspend (episodeUuid: String, audioFile: File) -> Unit)? = null,
        maxEpisodeAudioBytes: Long = MAX_EPISODE_AUDIO_BYTES,
        maxTotalAudioCacheBytes: Long = MAX_TOTAL_AUDIO_CACHE_BYTES,
        minFreeSpaceBytes: Long = MIN_FREE_SPACE_BYTES,
        usableSpaceBytesProvider: () -> Long = { episodesDir.apply { mkdirs() }.usableSpace },
        clockMs: () -> Long = { System.currentTimeMillis() },
    ) : this(
        episodesDir = episodesDir,
        localStore = localStore,
        appPreferences = appPreferences,
        networkMonitor = networkMonitor,
        httpClientProvider = { httpClient },
        scope = scope,
        ioDispatcher = ioDispatcher,
        onEpisodeDownloaded = onEpisodeDownloaded,
        maxEpisodeAudioBytes = maxEpisodeAudioBytes,
        maxTotalAudioCacheBytes = maxTotalAudioCacheBytes,
        minFreeSpaceBytes = minFreeSpaceBytes,
        usableSpaceBytesProvider = usableSpaceBytesProvider,
        clockMs = clockMs,
    )

    private val httpClient: OkHttpClient by lazy { httpClientProvider() }

    private data class DownloadFailureState(
        val attempts: Int,
        val nextRetryAtMs: Long,
        val permanent: Boolean,
    )

    private data class PartMeta(
        val validator: String? = null,
        val expectedTotalBytes: Long = -1L,
    )

    private class DownloadHttpException(val code: Int) : IOException("Download HTTP $code")

    private class ActiveDownloadHandle(
        val uuid: String,
        val cancelled: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        @Volatile var call: okhttp3.Call? = null,
    )

    private data class PendingDownloadStateUpdate(
        val uuid: String,
        val status: DownloadStatus,
        val progressPct: Int,
        val localAudioPath: String?,
    )

    private enum class DownloadAttemptResult {
        COMPLETED_OR_SKIPPED,
        CANCELLED_AND_REQUEUED,
        FAILED_OR_PAUSED,
    }

    private val reconcileMutex = Mutex()
    private val cancelledUuids = ConcurrentHashMap.newKeySet<String>()
    private val failureStateByUuid = ConcurrentHashMap<String, DownloadFailureState>()
    private var downloadQueueJob: Job? = null
    private var drainRerunRequested: Boolean = false
    private var lastReconciledPolicy: Pair<NetworkState, Boolean>? = null

    private val activeDownloadLock = Any()

    @Volatile
    private var activeDownloadHandle: ActiveDownloadHandle? = null

    private val activeDownloadUuid: String?
        get() = activeDownloadHandle?.uuid

    private fun cancelActiveDownloadIf(predicate: (String) -> Boolean) {
        val callToCancel = synchronized(activeDownloadLock) {
            val handle = activeDownloadHandle
            if (handle != null && predicate(handle.uuid)) {
                handle.cancelled.set(true)
                handle.call
            } else {
                null
            }
        }
        callToCancel?.cancel()
    }

    private val _storageStatsFlow = MutableStateFlow(StorageStats(0, 0L))
    override val storageStatsFlow: StateFlow<StorageStats> = _storageStatsFlow.asStateFlow()

    init {
        scope.launch(ioDispatcher) {
            episodesDir.mkdirs()
            refreshStorageStats()
        }
        // Resume or pause automatic downloads whenever connectivity or Wi-Fi-only preference changes.
        scope.launch(ioDispatcher) {
            combine(
                networkMonitor.networkStateFlow,
                appPreferences.wifiOnlyDownloadsFlow,
            ) { networkState, wifiOnly ->
                networkState to wifiOnly
            }.distinctUntilChanged().collect { policy ->
                reconcileMutex.withLock {
                    if (lastReconciledPolicy == policy) {
                        return@withLock
                    }
                    val queue = localStore.getQueue()
                    if (queue.isNotEmpty()) {
                        reconcileWithQueueLocked(queue)
                    } else {
                        lastReconciledPolicy = policy
                    }
                }
            }
        }
    }

    override fun getLocalAudioFileIfReady(episodeUuid: String): File? {
        val file = runCatching { audioFileFor(episodeUuid) }.getOrNull() ?: return null
        return if (file.exists() && file.length() > 0L) file else null
    }

    override suspend fun deleteEpisodeFiles(episodeUuid: String) = withContext(ioDispatcher) {
        cancelledUuids.add(episodeUuid)
        cancelActiveDownloadIf { it == episodeUuid }
        failureStateByUuid.remove(episodeUuid)
        runCatching { audioFileFor(episodeUuid).delete() }
        runCatching { partFileFor(episodeUuid).delete() }
        runCatching { partMetaFileFor(episodeUuid).delete() }
        refreshStorageStats()
        Unit
    }

    override suspend fun invalidateCorruptLocalAudio(episodeUuid: String) = withContext(ioDispatcher) {
        failureStateByUuid.remove(episodeUuid)
        runCatching { audioFileFor(episodeUuid).delete() }
        runCatching { partFileFor(episodeUuid).delete() }
        runCatching { partMetaFileFor(episodeUuid).delete() }
        localStore.updateDownloadState(
            uuid = episodeUuid,
            status = DownloadStatus.PENDING,
            progressPct = 0,
            localAudioPath = null,
        )
        refreshStorageStats()
        Unit
    }

    override suspend fun deleteAllDownloads() = withContext(ioDispatcher) {
        val jobToCancel = reconcileMutex.withLock {
            drainRerunRequested = false
            val job = downloadQueueJob
            downloadQueueJob = null
            job
        }
        jobToCancel?.cancelAndJoin()
        reconcileMutex.withLock {
            cancelledUuids.clear()
            failureStateByUuid.clear()
            episodesDir.listFiles()?.forEach { it.delete() }
            refreshStorageStats()
        }
        Unit
    }

    fun resetFailureBackoff(episodeUuid: String) {
        failureStateByUuid.remove(episodeUuid)
    }

    private fun recordFailure(episodeUuid: String, permanent: Boolean) {
        val now = clockMs()
        val prev = failureStateByUuid[episodeUuid]
        val nextAttempts = (prev?.attempts ?: 0) + 1
        val delayMs = if (permanent) {
            PERMANENT_FAILURE_QUARANTINE_MS
        } else {
            val shift = (nextAttempts - 1).coerceIn(0, 6)
            (INITIAL_RETRY_BACKOFF_MS shl shift).coerceAtMost(MAX_RETRY_BACKOFF_MS)
        }
        failureStateByUuid[episodeUuid] = DownloadFailureState(
            attempts = nextAttempts,
            nextRetryAtMs = now + delayMs,
            permanent = permanent,
        )
    }

    private fun isEligibleForRetry(episodeUuid: String): Boolean {
        val state = failureStateByUuid[episodeUuid] ?: return true
        return clockMs() >= state.nextRetryAtMs
    }

    override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) {
        withContext(ioDispatcher) {
            reconcileMutex.withLock {
                reconcileWithQueueLocked(queue)
            }
        }
    }

    private suspend fun reconcileWithQueueLocked(queue: List<QueuedEpisodeEntity>) {
        episodesDir.mkdirs()
        val stemByUuid = LinkedHashMap<String, String>(queue.size)
        val allowedStems = HashSet<String>(queue.size)
        val allowedUuids = HashSet<String>(queue.size)
        for (episode in queue) {
            allowedUuids.add(episode.uuid)
            val stem = SafeKey.toSafeFileStem(episode.uuid)
            stemByUuid[episode.uuid] = stem
            allowedStems.add(stem)
        }
        cancelledUuids.removeAll(allowedUuids)
        failureStateByUuid.keys.retainAll(allowedUuids)
        activeDownloadUuid?.takeIf { it !in allowedUuids }?.let(cancelledUuids::add)
        cancelActiveDownloadIf { it !in allowedUuids }

        // 1. Single directory snapshot: prune orphaned files and index ready .audio files + storage stats
        val (readyAudioByStem, snapshotStats) = pruneAndSnapshotDirectory(allowedStems)

        // 2. Sync DB status for episodes on disk and recover transient FAILED / orphaned DOWNLOADING states
        val pendingUpdates = ArrayList<PendingDownloadStateUpdate>()
        for (episode in queue) {
            val readyAudioFile = readyAudioByStem[stemByUuid[episode.uuid]]
            if (readyAudioFile != null) {
                failureStateByUuid.remove(episode.uuid)
                if (episode.downloadStatus != DownloadStatus.DOWNLOADED ||
                    episode.localAudioPath != readyAudioFile.absolutePath
                ) {
                    pendingUpdates.add(
                        PendingDownloadStateUpdate(
                            uuid = episode.uuid,
                            status = DownloadStatus.DOWNLOADED,
                            progressPct = 100,
                            localAudioPath = readyAudioFile.absolutePath,
                        ),
                    )
                }
            } else if (
                episode.downloadStatus == DownloadStatus.DOWNLOADED ||
                (episode.downloadStatus == DownloadStatus.FAILED && isEligibleForRetry(episode.uuid)) ||
                (episode.downloadStatus == DownloadStatus.DOWNLOADING && activeDownloadUuid != episode.uuid)
            ) {
                pendingUpdates.add(
                    PendingDownloadStateUpdate(
                        uuid = episode.uuid,
                        status = DownloadStatus.PENDING,
                        progressPct = 0,
                        localAudioPath = null,
                    ),
                )
            }
        }
        if (pendingUpdates.isNotEmpty()) {
            localStore.withTransaction {
                for (update in pendingUpdates) {
                    localStore.updateDownloadState(
                        uuid = update.uuid,
                        status = update.status,
                        progressPct = update.progressPct,
                        localAudioPath = update.localAudioPath,
                    )
                }
            }
        }
        _storageStatsFlow.value = snapshotStats

        // 3. Kick off sequential queue-order download worker if network policy permits
        val currentNetworkState = networkMonitor.networkStateFlow.value
        val currentWifiOnly = appPreferences.wifiOnlyDownloadsFlow.value
        lastReconciledPolicy = currentNetworkState to currentWifiOnly
        if (!networkMonitor.canDownload(currentWifiOnly)) {
            drainRerunRequested = false
            downloadQueueJob?.cancel()
            return
        }

        if (downloadQueueJob?.isActive == true) {
            drainRerunRequested = true
        } else {
            drainRerunRequested = false
            downloadQueueJob = scope.launch(ioDispatcher) {
                runDownloadQueueLoop()
            }
        }
    }

    /**
     * Runs a deterministic synchronous pass over the current queue (useful for unit tests and foreground workers).
     */
    suspend fun downloadPendingNow() = withContext(ioDispatcher) {
        val queue = localStore.getQueue()
        reconcileMutex.withLock {
            episodesDir.mkdirs()
            val allowedUuids = queue.mapTo(mutableSetOf()) { it.uuid }
            val allowedStems = allowedUuids.mapTo(mutableSetOf()) { SafeKey.toSafeFileStem(it) }
            cancelledUuids.removeAll(allowedUuids)
            activeDownloadUuid?.takeIf { it !in allowedUuids }?.let(cancelledUuids::add)
            cancelActiveDownloadIf { it !in allowedUuids }
            val (_, stats) = pruneAndSnapshotDirectory(allowedStems)
            _storageStatsFlow.value = stats
        }
        drainPendingDownloads()
    }

    private suspend fun runDownloadQueueLoop() {
        val currentJob = currentCoroutineContext()[Job]
        while (true) {
            drainPendingDownloads()
            val shouldRerun = reconcileMutex.withLock {
                if (drainRerunRequested && networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)) {
                    drainRerunRequested = false
                    true
                } else {
                    drainRerunRequested = false
                    if (downloadQueueJob === currentJob) {
                        downloadQueueJob = null
                    }
                    false
                }
            }
            if (!shouldRerun) break
        }
    }

    private suspend fun drainPendingDownloads() {
        val attemptedThisPass = mutableSetOf<String>()
        val requeuedRetriesByUuid = HashMap<String, Int>()
        while (networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)) {
            currentCoroutineContext().ensureActive()
            val queue = localStore.getQueue().sortedBy { it.queuePosition }
            val nextTarget = queue.firstOrNull { ep ->
                ep.enclosureUrl.isNotBlank() &&
                    ep.uuid !in cancelledUuids &&
                    ep.uuid !in attemptedThisPass &&
                    !audioFileFor(ep.uuid).let { it.exists() && it.length() > 0L } &&
                    ep.downloadStatus != DownloadStatus.FAILED
            } ?: break

            val usableBytes = usableSpaceBytesProvider()
            if (usableBytes < minFreeSpaceBytes) {
                break
            }
            val isTopEpisode = queue.firstOrNull()?.uuid == nextTarget.uuid
            if (!isTopEpisode && computeStorageStats().totalBytes >= maxTotalAudioCacheBytes) {
                break
            }

            attemptedThisPass.add(nextTarget.uuid)
            val attemptResult = downloadSingleEpisode(nextTarget)
            if (attemptResult == DownloadAttemptResult.CANCELLED_AND_REQUEUED) {
                val retries = (requeuedRetriesByUuid[nextTarget.uuid] ?: 0) + 1
                requeuedRetriesByUuid[nextTarget.uuid] = retries
                if (retries <= 2) {
                    attemptedThisPass.remove(nextTarget.uuid)
                }
            }
        }
        refreshStorageStats()
    }

    private enum class StreamAttemptOutcome {
        COMPLETED,
        RETRY_WITHOUT_RANGE,
        CANCELLED_EPISODE,
        PAUSED_BY_NETWORK,
        EXCEEDED_MAX_BYTES,
    }

    private suspend fun downloadSingleEpisode(episode: QueuedEpisodeEntity): DownloadAttemptResult {
        val uuid = episode.uuid
        episodesDir.mkdirs()
        val audioFile = audioFileFor(uuid)
        val partFile = partFileFor(uuid)
        val partMetaFile = partMetaFileFor(uuid)

        if (audioFile.exists() && audioFile.length() > 0L) {
            failureStateByUuid.remove(uuid)
            localStore.updateDownloadState(uuid, DownloadStatus.DOWNLOADED, 100, audioFile.absolutePath)
            return DownloadAttemptResult.COMPLETED_OR_SKIPPED
        }

        val parsedUrl = episode.enclosureUrl.trim().toHttpUrlOrNull()
        if (parsedUrl == null) {
            recordFailure(uuid, permanent = true)
            localStore.updateDownloadState(uuid, DownloadStatus.FAILED, 0, null)
            return DownloadAttemptResult.FAILED_OR_PAUSED
        }

        val attemptHandle = ActiveDownloadHandle(uuid)
        synchronized(activeDownloadLock) {
            activeDownloadHandle = attemptHandle
        }
        localStore.updateDownloadState(uuid, DownloadStatus.DOWNLOADING, 0, null)

        fun isAttemptCancelled(): Boolean = attemptHandle.cancelled.get() || uuid in cancelledUuids

        suspend fun cleanupCancelledAttempt(): DownloadAttemptResult {
            val wasRequeuedAfterCancel = attemptHandle.cancelled.get() && uuid !in cancelledUuids
            partFile.delete()
            partMetaFile.delete()
            audioFile.delete()
            val stillInQueue = localStore.getEpisode(uuid) != null
            if (!stillInQueue) {
                cancelledUuids.remove(uuid)
            }
            if (stillInQueue) {
                localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                if (wasRequeuedAfterCancel) {
                    return DownloadAttemptResult.CANCELLED_AND_REQUEUED
                }
            }
            return DownloadAttemptResult.COMPLETED_OR_SKIPPED
        }

        return try {
            var attempt = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                if (isAttemptCancelled()) {
                    return cleanupCancelledAttempt()
                }
                if (!networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)) {
                    localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                    return DownloadAttemptResult.FAILED_OR_PAUSED
                }

                var existingBytes = if (partFile.exists()) partFile.length() else 0L
                if (existingBytes > maxEpisodeAudioBytes) {
                    partFile.delete()
                    partMetaFile.delete()
                    existingBytes = 0L
                }
                val savedPartMeta = if (existingBytes > 0L) readPartMeta(partMetaFile) else null

                val requestBuilder = Request.Builder()
                    .url(parsedUrl)
                    .header("User-Agent", PocketCastsApiClient.USER_AGENT)
                    .get()
                if (existingBytes > 0L) {
                    requestBuilder.header("Range", "bytes=$existingBytes-")
                    savedPartMeta?.validator?.takeIf { it.isNotBlank() }?.let { validator ->
                        requestBuilder.header("If-Range", validator)
                    }
                }

                val call = httpClient.newCall(requestBuilder.build())
                val preCancelled = synchronized(activeDownloadLock) {
                    if (isAttemptCancelled()) {
                        attemptHandle.cancelled.set(true)
                        true
                    } else {
                        attemptHandle.call = call
                        false
                    }
                }
                if (preCancelled) {
                    return cleanupCancelledAttempt()
                }
                @OptIn(InternalCoroutinesApi::class)
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) { cause ->
                    if (cause != null) {
                        call.cancel()
                    }
                }
                val outcome = try {
                    call.execute().use { response ->
                        if (isAttemptCancelled()) {
                            return@use StreamAttemptOutcome.CANCELLED_EPISODE
                        }
                        if (response.code == 416 && existingBytes > 0L && attempt == 0) {
                            // Stale/complete .part offset rejected -> delete .part and immediately retry once from byte 0
                            partFile.delete()
                            partMetaFile.delete()
                            return@use StreamAttemptOutcome.RETRY_WITHOUT_RANGE
                        }
                        if (!response.isSuccessful) {
                            throw DownloadHttpException(response.code)
                        }

                        val contentType = response.header("Content-Type").orEmpty().lowercase()
                        if (contentType.startsWith("text/html") || contentType.startsWith("application/xhtml")) {
                            partFile.delete()
                            partMetaFile.delete()
                            throw IOException("Rejected non-audio HTML enclosure response")
                        }

                        val isPartial = response.code == 206 && existingBytes > 0L
                        val body = response.body ?: throw IOException("Empty enclosure body")
                        val contentLength = body.contentLength()
                        if (contentLength > maxEpisodeAudioBytes) {
                            return@use StreamAttemptOutcome.EXCEEDED_MAX_BYTES
                        }

                        val contentRangeTotal: Long = if (isPartial) {
                            val parsedRange = parseContentRange(response.header("Content-Range"))
                            val startMatches = parsedRange != null && parsedRange.first == existingBytes
                            val totalMatches = parsedRange == null ||
                                parsedRange.second <= 0L ||
                                savedPartMeta == null ||
                                savedPartMeta.expectedTotalBytes <= 0L ||
                                parsedRange.second == savedPartMeta.expectedTotalBytes
                            if (!startMatches || !totalMatches) {
                                partFile.delete()
                                partMetaFile.delete()
                                if (attempt == 0) {
                                    return@use StreamAttemptOutcome.RETRY_WITHOUT_RANGE
                                }
                                throw IOException("Invalid or mismatched Content-Range on 206 resume")
                            }
                            parsedRange!!.second
                        } else {
                            -1L
                        }

                        val totalBytes = when {
                            contentRangeTotal > 0L -> contentRangeTotal
                            contentLength > 0L -> if (isPartial) existingBytes + contentLength else contentLength
                            else -> -1L
                        }
                        if (totalBytes > maxEpisodeAudioBytes) {
                            return@use StreamAttemptOutcome.EXCEEDED_MAX_BYTES
                        }

                        val validator = response.header("ETag")
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }
                            ?: response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: if (isPartial) savedPartMeta?.validator else null
                        if (validator != null || totalBytes > 0L) {
                            writePartMeta(partMetaFile, PartMeta(validator = validator, expectedTotalBytes = totalBytes))
                        } else if (!isPartial) {
                            partMetaFile.delete()
                        }

                        var bytesWritten = if (isPartial) existingBytes else 0L
                        var lastReportedStep = 0
                        var streamOutcome = StreamAttemptOutcome.COMPLETED

                        FileOutputStream(partFile, isPartial).use { out ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE_BYTES)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    if (isAttemptCancelled()) {
                                        streamOutcome = StreamAttemptOutcome.CANCELLED_EPISODE
                                        break
                                    }
                                    if (!networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)) {
                                        streamOutcome = StreamAttemptOutcome.PAUSED_BY_NETWORK
                                        break
                                    }
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    if (bytesWritten + read > maxEpisodeAudioBytes) {
                                        streamOutcome = StreamAttemptOutcome.EXCEEDED_MAX_BYTES
                                        break
                                    }
                                    out.write(buffer, 0, read)
                                    bytesWritten += read

                                    if (totalBytes > 0L && bytesWritten < totalBytes) {
                                        val pct = ((bytesWritten * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                        val coarseStep = pct / PROGRESS_STEP_PCT
                                        if (coarseStep != lastReportedStep) {
                                            lastReportedStep = coarseStep
                                            localStore.updateDownloadState(
                                                uuid = uuid,
                                                status = DownloadStatus.DOWNLOADING,
                                                progressPct = coarseStep * PROGRESS_STEP_PCT,
                                                localAudioPath = null,
                                            )
                                        }
                                    }
                                }
                                if (streamOutcome == StreamAttemptOutcome.COMPLETED) {
                                    out.flush()
                                    runCatching { out.fd.sync() }
                                }
                            }
                        }
                        if (streamOutcome == StreamAttemptOutcome.COMPLETED && isAttemptCancelled()) {
                            streamOutcome = StreamAttemptOutcome.CANCELLED_EPISODE
                        }
                        if (streamOutcome == StreamAttemptOutcome.COMPLETED) {
                            if (bytesWritten <= 0L || partFile.length() <= 0L) {
                                partFile.delete()
                                partMetaFile.delete()
                                throw IOException("Downloaded enclosure is empty")
                            }
                            if (totalBytes > 0L && bytesWritten != totalBytes) {
                                partFile.delete()
                                partMetaFile.delete()
                                throw IOException("Truncated download: wrote $bytesWritten of $totalBytes bytes")
                            }
                            if (looksLikeHtmlOrXmlError(partFile)) {
                                partFile.delete()
                                partMetaFile.delete()
                                throw IOException("Downloaded enclosure appears to be HTML/XML rather than audio")
                            }
                        }
                        streamOutcome
                    }
                } catch (io: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (isAttemptCancelled()) {
                        StreamAttemptOutcome.CANCELLED_EPISODE
                    } else {
                        throw io
                    }
                } finally {
                    cancelHandle?.dispose()
                    synchronized(activeDownloadLock) {
                        if (attemptHandle.call === call) {
                            attemptHandle.call = null
                        }
                    }
                }

                when (outcome) {
                    StreamAttemptOutcome.RETRY_WITHOUT_RANGE -> {
                        attempt++
                        continue
                    }
                    StreamAttemptOutcome.CANCELLED_EPISODE -> {
                        return cleanupCancelledAttempt()
                    }
                    StreamAttemptOutcome.PAUSED_BY_NETWORK -> {
                        localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                        return DownloadAttemptResult.FAILED_OR_PAUSED
                    }
                    StreamAttemptOutcome.EXCEEDED_MAX_BYTES -> {
                        partFile.delete()
                        partMetaFile.delete()
                        recordFailure(uuid, permanent = true)
                        localStore.updateDownloadState(uuid, DownloadStatus.FAILED, 0, null)
                        return DownloadAttemptResult.FAILED_OR_PAUSED
                    }
                    StreamAttemptOutcome.COMPLETED -> break
                }
            }

            // Re-verify the episode wasn't removed/marked played while downloading
            val stillInQueue = localStore.getEpisode(uuid) != null && !isAttemptCancelled()
            if (!stillInQueue) {
                return cleanupCancelledAttempt()
            }

            if (audioFile.exists()) {
                audioFile.delete()
            }
            if (!partFile.renameTo(audioFile)) {
                partFile.copyTo(audioFile, overwrite = true)
                partFile.delete()
            }
            partMetaFile.delete()
            failureStateByUuid.remove(uuid)

            localStore.updateDownloadState(
                uuid = uuid,
                status = DownloadStatus.DOWNLOADED,
                progressPct = 100,
                localAudioPath = audioFile.absolutePath,
            )
            refreshStorageStats()
            onEpisodeDownloaded?.invoke(uuid, audioFile)
            DownloadAttemptResult.COMPLETED_OR_SKIPPED
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                if (isAttemptCancelled()) {
                    partFile.delete()
                    partMetaFile.delete()
                    audioFile.delete()
                    if (localStore.getEpisode(uuid) == null) {
                        cancelledUuids.remove(uuid)
                    }
                } else {
                    localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                }
            }
            throw ce
        } catch (err: Exception) {
            if (isAttemptCancelled()) {
                cleanupCancelledAttempt()
            } else {
                val permanent = err is DownloadHttpException && err.code in PERMANENT_HTTP_FAILURE_CODES
                recordFailure(uuid, permanent = permanent)
                localStore.updateDownloadState(uuid, DownloadStatus.FAILED, 0, null)
                DownloadAttemptResult.FAILED_OR_PAUSED
            }
        } finally {
            synchronized(activeDownloadLock) {
                if (activeDownloadHandle === attemptHandle) {
                    activeDownloadHandle = null
                }
            }
        }
    }

    private fun pruneAndSnapshotDirectory(allowedStems: Set<String>): Pair<Map<String, File>, StorageStats> {
        val files = episodesDir.listFiles() ?: return emptyMap<String, File>() to StorageStats(0, 0L)
        val readyAudioByStem = HashMap<String, File>()
        var downloadedCount = 0
        var totalBytes = 0L
        for (file in files) {
            val name = file.name
            val stem = when {
                name.endsWith(AUDIO_SUFFIX) -> name.removeSuffix(AUDIO_SUFFIX)
                name.endsWith(PART_META_SUFFIX) -> name.removeSuffix(PART_META_SUFFIX)
                name.endsWith(PART_SUFFIX) -> name.removeSuffix(PART_SUFFIX)
                else -> null
            }
            if (stem == null || stem !in allowedStems || !file.isFile) {
                file.delete()
            } else {
                val len = file.length()
                totalBytes += len
                if (name.endsWith(AUDIO_SUFFIX) && len > 0L) {
                    downloadedCount++
                    readyAudioByStem[stem] = file
                }
            }
        }
        return readyAudioByStem to StorageStats(
            downloadedEpisodeCount = downloadedCount,
            totalBytes = totalBytes,
        )
    }

    override fun refreshStorageStats(): StorageStats {
        val stats = computeStorageStats()
        _storageStatsFlow.value = stats
        return stats
    }

    private fun computeStorageStats(): StorageStats {
        val files = episodesDir.listFiles().orEmpty()
        var downloadedCount = 0
        var bytes = 0L
        for (file in files) {
            if (file.isFile) {
                val len = file.length()
                bytes += len
                if (file.name.endsWith(AUDIO_SUFFIX) && len > 0L) {
                    downloadedCount++
                }
            }
        }
        return StorageStats(
            downloadedEpisodeCount = downloadedCount,
            totalBytes = bytes,
        )
    }

    fun audioFileFor(uuid: String): File =
        SafeKey.resolveChildFile(episodesDir, uuid, AUDIO_SUFFIX)

    fun partFileFor(uuid: String): File =
        SafeKey.resolveChildFile(episodesDir, uuid, PART_SUFFIX)

    fun partMetaFileFor(uuid: String): File =
        SafeKey.resolveChildFile(episodesDir, uuid, PART_META_SUFFIX)

    private fun readPartMeta(file: File): PartMeta? {
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            var validator: String? = null
            var expectedTotalBytes = -1L
            file.readLines(Charsets.UTF_8).forEach { line ->
                when {
                    line.startsWith("validator=") -> validator = line.removePrefix("validator=").trim().takeIf { it.isNotEmpty() }
                    line.startsWith("total=") -> expectedTotalBytes = line.removePrefix("total=").trim().toLongOrNull() ?: -1L
                }
            }
            PartMeta(validator = validator, expectedTotalBytes = expectedTotalBytes)
        }.getOrNull()
    }

    private fun writePartMeta(file: File, meta: PartMeta) {
        runCatching {
            val content = buildString {
                if (!meta.validator.isNullOrBlank()) {
                    append("validator=").append(meta.validator.replace('\n', ' ').replace('\r', ' ')).append('\n')
                }
                if (meta.expectedTotalBytes > 0L) {
                    append("total=").append(meta.expectedTotalBytes).append('\n')
                }
            }
            if (content.isNotEmpty()) {
                file.writeText(content, Charsets.UTF_8)
            }
        }
    }

    companion object {
        const val AUDIO_SUFFIX = ".audio"
        const val PART_SUFFIX = ".part"
        const val PART_META_SUFFIX = ".part.meta"
        const val MAX_EPISODE_AUDIO_BYTES = 1_536L * 1024L * 1024L
        const val MAX_TOTAL_AUDIO_CACHE_BYTES = 2L * 1024L * 1024L * 1024L
        const val MIN_FREE_SPACE_BYTES = 512L * 1024L * 1024L
        internal const val INITIAL_RETRY_BACKOFF_MS = 30_000L
        internal const val MAX_RETRY_BACKOFF_MS = 30 * 60_000L
        internal const val PERMANENT_FAILURE_QUARANTINE_MS = 24 * 60 * 60_000L
        private val PERMANENT_HTTP_FAILURE_CODES = setOf(403, 404, 410)
        private const val PROGRESS_STEP_PCT = 25
        private const val DEFAULT_BUFFER_SIZE_BYTES = 32 * 1024
        private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)

        internal fun parseContentRange(header: String?): Pair<Long, Long>? {
            val match = header?.trim()?.let { CONTENT_RANGE_REGEX.matchEntire(it) } ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            if (end < start) return null
            val totalStr = match.groupValues[3]
            val total = if (totalStr == "*") -1L else (totalStr.toLongOrNull() ?: return null)
            if (total in 0L..end) return null
            return start to total
        }

        internal fun looksLikeHtmlOrXmlError(file: File): Boolean {
            if (!file.exists() || !file.isFile) return false
            val head = ByteArray(64)
            val n = runCatching {
                file.inputStream().use { it.read(head) }
            }.getOrDefault(0)
            if (n <= 0) return false
            val prefix = String(head, 0, n, Charsets.ISO_8859_1).trimStart().lowercase()
            return prefix.startsWith("<!doctype html") ||
                prefix.startsWith("<html") ||
                prefix.startsWith("<?xml") ||
                prefix.startsWith("<error") ||
                prefix.startsWith("<head") ||
                prefix.startsWith("<body")
        }
    }
}
