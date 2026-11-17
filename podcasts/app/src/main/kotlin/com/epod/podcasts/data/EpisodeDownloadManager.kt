package com.epod.podcasts.data

import com.epod.podcasts.api.PocketCastsApiClient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    private val httpClient: OkHttpClient,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onEpisodeDownloaded: (suspend (episodeUuid: String, audioFile: File) -> Unit)? = null,
) : EpisodeDownloadController {

    private val reconcileMutex = Mutex()
    private val cancelledUuids = ConcurrentHashMap.newKeySet<String>()
    private var downloadQueueJob: Job? = null

    @Volatile
    private var activeDownloadUuid: String? = null

    private val _storageStatsFlow = MutableStateFlow(computeStorageStats())
    override val storageStatsFlow: StateFlow<StorageStats> = _storageStatsFlow.asStateFlow()

    init {
        episodesDir.mkdirs()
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
                val allowedUuids = queue.mapTo(mutableSetOf()) { it.uuid }
                cancelledUuids.removeAll(allowedUuids)

                // 1. Immediate prune of any .audio / .part files not in Up Next queue
                pruneOrphanedFiles(allowedUuids)

                // 2. Sync DB status for episodes on disk and recover transient FAILED / orphaned DOWNLOADING states
                for (episode in queue) {
                    val audioFile = audioFileFor(episode.uuid)
                    if (audioFile.exists() && audioFile.length() > 0L) {
                        if (episode.downloadStatus != DownloadStatus.DOWNLOADED ||
                            episode.localAudioPath != audioFile.absolutePath
                        ) {
                            localStore.updateDownloadState(
                                uuid = episode.uuid,
                                status = DownloadStatus.DOWNLOADED,
                                progressPct = 100,
                                localAudioPath = audioFile.absolutePath,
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
                refreshStorageStats()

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
            cancelledUuids.removeAll(allowedUuids)
            pruneOrphanedFiles(allowedUuids)
        }
        drainPendingDownloads()
    }

    private suspend fun drainPendingDownloads() {
        val failedThisPass = mutableSetOf<String>()
        while (networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)) {
            currentCoroutineContext().ensureActive()
            val queue = localStore.getQueue().sortedBy { it.queuePosition }
            val nextTarget = queue.firstOrNull { ep ->
                ep.enclosureUrl.isNotBlank() &&
                    ep.uuid !in cancelledUuids &&
                    ep.uuid !in failedThisPass &&
                    !audioFileFor(ep.uuid).let { it.exists() && it.length() > 0L } &&
                    ep.downloadStatus != DownloadStatus.FAILED
            } ?: break

            val succeeded = downloadSingleEpisode(nextTarget)
            if (!succeeded) {
                failedThisPass.add(nextTarget.uuid)
            }
        }
        refreshStorageStats()
    }

    private suspend fun downloadSingleEpisode(episode: QueuedEpisodeEntity): Boolean {
        val uuid = episode.uuid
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
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val requestBuilder = Request.Builder()
                    .url(parsedUrl)
                    .header("User-Agent", PocketCastsApiClient.USER_AGENT)
                    .get()
                if (existingBytes > 0L) {
                    requestBuilder.header("Range", "bytes=$existingBytes-")
                }

                val retryWithoutRange = httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == 416 && existingBytes > 0L && attempt == 0) {
                        // Stale/complete .part offset rejected -> delete .part and immediately retry once from byte 0
                        partFile.delete()
                        return@use true
                    }
                    if (!response.isSuccessful) {
                        throw IOException("Download HTTP ${response.code}")
                    }

                    val isPartial = response.code == 206 && existingBytes > 0L
                    val body = response.body ?: throw IOException("Empty enclosure body")
                    val contentLength = body.contentLength()
                    val totalBytes = if (contentLength > 0L) {
                        if (isPartial) existingBytes + contentLength else contentLength
                    } else {
                        -1L
                    }

                    var bytesWritten = if (isPartial) existingBytes else 0L
                    var lastReportedStep = 0

                    FileOutputStream(partFile, isPartial).use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE_BYTES)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (uuid in cancelledUuids ||
                                    !networkMonitor.canDownload(appPreferences.wifiOnlyDownloadsFlow.value)
                                ) {
                                    throw CancellationException("Download paused or cancelled for $uuid")
                                }
                                val read = input.read(buffer)
                                if (read == -1) break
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
                            out.flush()
                            runCatching { out.fd.sync() }
                        }
                    }
                    false
                }

                if (retryWithoutRange) {
                    attempt++
                    continue
                }
                break
            }

            // Re-verify the episode wasn't removed/marked played while downloading
            val stillInQueue = localStore.getEpisode(uuid) != null && uuid !in cancelledUuids
            if (!stillInQueue) {
                partFile.delete()
                audioFile.delete()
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
                } else {
                    localStore.updateDownloadState(uuid, DownloadStatus.PENDING, 0, null)
                }
            }
            throw ce
        } catch (_: Exception) {
            localStore.updateDownloadState(uuid, DownloadStatus.FAILED, 0, null)
            false
        } finally {
            if (activeDownloadUuid == uuid) {
                activeDownloadUuid = null
            }
        }
    }

    private fun pruneOrphanedFiles(allowedUuids: Set<String>) {
        val allowedStems = allowedUuids.mapTo(mutableSetOf()) { SafeKey.toSafeFileStem(it) }
        val files = episodesDir.listFiles() ?: return
        for (file in files) {
            val name = file.name
            val stem = when {
                name.endsWith(AUDIO_SUFFIX) -> name.removeSuffix(AUDIO_SUFFIX)
                name.endsWith(PART_SUFFIX) -> name.removeSuffix(PART_SUFFIX)
                else -> null
            }
            if (stem == null || stem !in allowedStems) {
                file.delete()
            }
        }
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
                bytes += file.length()
                if (file.name.endsWith(AUDIO_SUFFIX) && file.length() > 0L) {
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
        private const val PROGRESS_STEP_PCT = 25
        private const val DEFAULT_BUFFER_SIZE_BYTES = 32 * 1024
    }
}
