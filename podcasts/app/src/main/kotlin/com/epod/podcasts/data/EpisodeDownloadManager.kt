package com.epod.podcasts.data

import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkMonitor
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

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
    )

    private val httpClient: OkHttpClient by lazy { httpClientProvider() }

    private val reconcileMutex = Mutex()
    private val cancelledUuids = ConcurrentHashMap.newKeySet<String>()
    private var downloadQueueJob: Job? = null

    @Volatile
    private var activeDownloadUuid: String? = null

    private val _storageStatsFlow = MutableStateFlow(StorageStats(0, 0L))
    override val storageStatsFlow: StateFlow<StorageStats> = _storageStatsFlow.asStateFlow()

    init {
        scope.launch(ioDispatcher) {
            episodesDir.mkdirs()
            refreshStorageStats()
        }
        // Resume or pause automatic downloads whenever connectivity or Wi-Fi-only preference changes.
        scope.launch(ioDispatcher) {
            networkMonitor.networkStateFlow.collect {
                val queue = localStore.getQueue()
                if (queue.isNotEmpty()) {
                    reconcileWithQueue(queue)
                }
            }
        }
        scope.launch(ioDispatcher) {
            appPreferences.wifiOnlyDownloadsFlow.collect {
                val queue = localStore.getQueue()
                if (queue.isNotEmpty()) {
                    reconcileWithQueue(queue)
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
        runCatching { audioFileFor(episodeUuid).delete() }
        runCatching { partFileFor(episodeUuid).delete() }
        refreshStorageStats()
        Unit
    }

    override suspend fun deleteAllDownloads() = withContext(ioDispatcher) {
        val jobToCancel = reconcileMutex.withLock {
            val job = downloadQueueJob
            downloadQueueJob = null
            job
        }
        jobToCancel?.cancelAndJoin()
        reconcileMutex.withLock {
            episodesDir.listFiles()?.forEach { it.delete() }
            refreshStorageStats()
        }
        Unit
    }

    override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) {
        withContext(ioDispatcher) {
            reconcileMutex.withLock {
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
                activeDownloadUuid?.takeIf { it !in allowedUuids }?.let(cancelledUuids::add)

                // 1. Single directory snapshot: prune orphaned files and index ready .audio files + storage stats
                val (readyAudioByStem, snapshotStats) = pruneAndSnapshotDirectory(allowedStems)

                // 2. Sync DB status for episodes on disk and recover transient FAILED / orphaned DOWNLOADING states
                for (episode in queue) {
                    val readyAudioFile = readyAudioByStem[stemByUuid[episode.uuid]]
                    if (readyAudioFile != null) {
                        if (episode.downloadStatus != DownloadStatus.DOWNLOADED ||
                            episode.localAudioPath != readyAudioFile.absolutePath
                        ) {
                            localStore.updateDownloadState(
                                uuid = episode.uuid,
                                status = DownloadStatus.DOWNLOADED,
                                progressPct = 100,
                                localAudioPath = readyAudioFile.absolutePath,
                            )
                        }
                    } else if (
                        episode.downloadStatus == DownloadStatus.DOWNLOADED ||
                        episode.downloadStatus == DownloadStatus.FAILED ||
                        (episode.downloadStatus == DownloadStatus.DOWNLOADING && activeDownloadUuid != episode.uuid)
                    ) {
                        localStore.updateDownloadState(
                            uuid = episode.uuid,
                            status = DownloadStatus.PENDING,
                            progressPct = 0,
                            localAudioPath = null,
                        )
                    }
                }
                _storageStatsFlow.value = snapshotStats

                // 3. Kick off sequential queue-order download worker if network policy permits
                if (!networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)) {
                    downloadQueueJob?.cancel()
                    return@withLock
                }

                if (downloadQueueJob?.isActive != true) {
                    downloadQueueJob = scope.launch(ioDispatcher) {
                        drainPendingDownloads()
                    }
                }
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
            val (_, stats) = pruneAndSnapshotDirectory(allowedStems)
            _storageStatsFlow.value = stats
        }
        drainPendingDownloads()
    }

    private suspend fun drainPendingDownloads() {
        val attemptedThisPass = mutableSetOf<String>()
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
            downloadSingleEpisode(nextTarget)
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

    private suspend fun downloadSingleEpisode(episode: QueuedEpisodeEntity): Boolean {
        val uuid = episode.uuid
        episodesDir.mkdirs()
        val audioFile = audioFileFor(uuid)
        val partFile = partFileFor(uuid)

        if (audioFile.exists() && audioFile.length() > 0L) {
            localStore.updateDownloadState(uuid, DownloadStatus.DOWNLOADED, 100, audioFile.absolutePath)
            return true
        }

        val parsedUrl = episode.enclosureUrl.trim().toHttpUrlOrNull()
        if (parsedUrl == null) {
            localStore.updateDownloadState(uuid, DownloadStatus.FAILED, 0, null)
            return false
        }

        activeDownloadUuid = uuid
        localStore.updateDownloadState(uuid, DownloadStatus.DOWNLOADING, 0, null)

        return try {
            var attempt = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                if (uuid in cancelledUuids) {
                    partFile.delete()
                    audioFile.delete()
                    cancelledUuids.remove(uuid)
                    if (localStore.getEpisode(uuid) != null) {
                        localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                    }
                    return true
                }
                if (!networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)) {
                    localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                    return false
                }

                var existingBytes = if (partFile.exists()) partFile.length() else 0L
                if (existingBytes > maxEpisodeAudioBytes) {
                    partFile.delete()
                    existingBytes = 0L
                }

                val requestBuilder = Request.Builder()
                    .url(parsedUrl)
                    .header("User-Agent", PocketCastsApiClient.USER_AGENT)
                    .get()
                if (existingBytes > 0L) {
                    requestBuilder.header("Range", "bytes=$existingBytes-")
                }

                val call = httpClient.newCall(requestBuilder.build())
                @OptIn(InternalCoroutinesApi::class)
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) { cause ->
                    if (cause != null) {
                        call.cancel()
                    }
                }
                val outcome = try {
                    call.execute().use { response ->
                        if (response.code == 416 && existingBytes > 0L && attempt == 0) {
                            // Stale/complete .part offset rejected -> delete .part and immediately retry once from byte 0
                            partFile.delete()
                            return@use StreamAttemptOutcome.RETRY_WITHOUT_RANGE
                        }
                        if (!response.isSuccessful) {
                            throw IOException("Download HTTP ${response.code}")
                        }

                        val isPartial = response.code == 206 && existingBytes > 0L
                        val body = response.body ?: throw IOException("Empty enclosure body")
                        val contentLength = body.contentLength()
                        if (contentLength > maxEpisodeAudioBytes) {
                            return@use StreamAttemptOutcome.EXCEEDED_MAX_BYTES
                        }
                        val totalBytes = if (contentLength > 0L) {
                            if (isPartial) existingBytes + contentLength else contentLength
                        } else {
                            -1L
                        }
                        if (totalBytes > maxEpisodeAudioBytes) {
                            return@use StreamAttemptOutcome.EXCEEDED_MAX_BYTES
                        }

                        var bytesWritten = if (isPartial) existingBytes else 0L
                        var lastReportedStep = 0
                        var streamOutcome = StreamAttemptOutcome.COMPLETED

                        FileOutputStream(partFile, isPartial).use { out ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE_BYTES)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    if (uuid in cancelledUuids) {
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
                        if (streamOutcome == StreamAttemptOutcome.COMPLETED &&
                            (bytesWritten <= 0L || partFile.length() <= 0L)
                        ) {
                            partFile.delete()
                            throw IOException("Downloaded enclosure is empty")
                        }
                        streamOutcome
                    }
                } catch (io: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw io
                } finally {
                    cancelHandle?.dispose()
                }

                when (outcome) {
                    StreamAttemptOutcome.RETRY_WITHOUT_RANGE -> {
                        attempt++
                        continue
                    }
                    StreamAttemptOutcome.CANCELLED_EPISODE -> {
                        partFile.delete()
                        audioFile.delete()
                        cancelledUuids.remove(uuid)
                        if (localStore.getEpisode(uuid) != null) {
                            localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                        }
                        return true
                    }
                    StreamAttemptOutcome.PAUSED_BY_NETWORK -> {
                        localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                        return false
                    }
                    StreamAttemptOutcome.EXCEEDED_MAX_BYTES -> {
                        partFile.delete()
                        localStore.updateDownloadState(uuid, DownloadStatus.FAILED, 0, null)
                        return false
                    }
                    StreamAttemptOutcome.COMPLETED -> break
                }
            }

            // Re-verify the episode wasn't removed/marked played while downloading
            val stillInQueue = localStore.getEpisode(uuid) != null && uuid !in cancelledUuids
            if (!stillInQueue) {
                partFile.delete()
                audioFile.delete()
                cancelledUuids.remove(uuid)
                return true
            }

            if (audioFile.exists()) {
                audioFile.delete()
            }
            if (!partFile.renameTo(audioFile)) {
                partFile.copyTo(audioFile, overwrite = true)
                partFile.delete()
            }

            localStore.updateDownloadState(
                uuid = uuid,
                status = DownloadStatus.DOWNLOADED,
                progressPct = 100,
                localAudioPath = audioFile.absolutePath,
            )
            refreshStorageStats()
            onEpisodeDownloaded?.invoke(uuid, audioFile)
            true
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                if (uuid in cancelledUuids) {
                    partFile.delete()
                    audioFile.delete()
                    cancelledUuids.remove(uuid)
                } else {
                    localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                }
            }
            throw ce
        } catch (_: Exception) {
            if (uuid in cancelledUuids) {
                partFile.delete()
                audioFile.delete()
                cancelledUuids.remove(uuid)
                if (localStore.getEpisode(uuid) != null) {
                    localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                }
                true
            } else {
                localStore.updateDownloadState(uuid, DownloadStatus.FAILED, 0, null)
                false
            }
        } finally {
            if (activeDownloadUuid == uuid) {
                activeDownloadUuid = null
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

    companion object {
        const val AUDIO_SUFFIX = ".audio"
        const val PART_SUFFIX = ".part"
        const val MAX_EPISODE_AUDIO_BYTES = 1_536L * 1024L * 1024L
        const val MAX_TOTAL_AUDIO_CACHE_BYTES = 2L * 1024L * 1024L * 1024L
        const val MIN_FREE_SPACE_BYTES = 512L * 1024L * 1024L
        private const val PROGRESS_STEP_PCT = 25
        private const val DEFAULT_BUFFER_SIZE_BYTES = 32 * 1024
    }
}
