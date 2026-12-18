package com.epod.camera.processing

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.data.MediaStoreGalleryRepository
import com.epod.camera.model.QueuedShotMeta
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tracks strictly whether the **viewfinder/camera** is currently open (NOT Settings or Gallery).
 * Background development yields before every shot whenever [isViewfinderOpen] is `true`.
 */
class ForegroundViewfinderGuard {
    private val open = AtomicBoolean(false)

    val isViewfinderOpen: Boolean
        get() = open.get()

    fun onViewfinderOpened() {
        open.set(true)
    }

    fun onViewfinderClosed() {
        open.set(false)
    }
}

interface DevelopJobScheduler {
    fun schedule()
    fun cancel()
}

class AndroidDevelopJobScheduler(
    private val context: Context,
) : DevelopJobScheduler {
    private val appContext = context.applicationContext

    override fun schedule() {
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val component = ComponentName(appContext, DevelopJobService::class.java)
        val info = JobInfo.Builder(DevelopJobService.JOB_ID, component)
            .setPersisted(true)
            .setOverrideDeadline(0L)
            .build()
        runCatching { scheduler.schedule(info) }
    }

    override fun cancel() {
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        runCatching { scheduler.cancel(DevelopJobService.JOB_ID) }
    }
}

data class DrainResult(
    val developedCount: Int,
    val droppedCount: Int,
    val interruptedByForeground: Boolean,
    val interruptedByStop: Boolean,
    val hadTransientFailure: Boolean,
    val remainingPending: Int,
) {
    val needsReschedule: Boolean
        get() = remainingPending > 0 && (interruptedByForeground || interruptedByStop || hadTransientFailure)
}

/**
 * Process-wide coordinator serializing background and manual ("Develop now") film development.
 *
 * - Single [Mutex] prevents concurrent GL/CPU runs.
 * - [ForegroundViewfinderGuard] prevents background runs from contending with an open viewfinder.
 * - [cancelledShotIds] tombstone set is checked before start and immediately before `MediaStore`
 *   commit (and cleaned up if triggered concurrently) so a shot deleted mid-develop is never
 *   resurrected.
 */
class DevelopCoordinator(
    private val queueStore: CaptureQueueStore,
    private val galleryRepository: MediaStoreGalleryRepository,
    private val developer: ShotDeveloper,
    val viewfinderGuard: ForegroundViewfinderGuard,
    private val jobScheduler: DevelopJobScheduler,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val shouldArchiveRaw: () -> Boolean = { false },
    private val onArchiveRaw: (QueuedShotMeta, File) -> Unit = { _, _ -> },
) {
    private val developMutex = Mutex()
    private val tombstoneLock = Any()
    private val cancelledShotIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val sweptTempDir = AtomicBoolean(false)

    private val _isDevelopingFlow = MutableStateFlow(false)
    val isDevelopingFlow: StateFlow<Boolean> = _isDevelopingFlow.asStateFlow()

    /**
     * Marks [shotId] as cancelled (tombstone) and deletes it from the queue (`.json` first).
     * If [shotId] is currently mid-develop, the coordinator will discard its output before commit.
     */
    fun cancelAndDelete(shotId: String) {
        synchronized(tombstoneLock) {
            cancelledShotIds.add(shotId)
        }
        queueStore.deleteShot(shotId)
    }

    fun onViewfinderResumed() {
        viewfinderGuard.onViewfinderOpened()
        jobScheduler.cancel()
    }

    fun onViewfinderPaused() {
        viewfinderGuard.onViewfinderClosed()
    }

    fun onAppStopped() {
        viewfinderGuard.onViewfinderClosed()
        if (queueStore.pendingCount > 0) {
            jobScheduler.schedule()
        }
    }

    /** Triggers immediate development (e.g. from Settings "Develop now") with `allowForeground = true`. */
    fun developNow(): Job {
        jobScheduler.cancel()
        return scope.launch(ioDispatcher) {
            drainQueue(allowForeground = true)
        }
    }

    suspend fun drainQueue(
        allowForeground: Boolean,
        isStopped: () -> Boolean = { false },
    ): DrainResult = developMutex.withLock {
        _isDevelopingFlow.value = true
        var developed = 0
        var dropped = 0
        var interruptedFg = false
        var interruptedStop = false
        var hadTransient = false

        try {
            if (sweptTempDir.compareAndSet(false, true)) {
                runCatching { developer.sweepTempFiles() }
            }
            while (true) {
                if (isStopped()) {
                    interruptedStop = true
                    break
                }
                if (!allowForeground && viewfinderGuard.isViewfinderOpen) {
                    interruptedFg = true
                    break
                }
                val meta = queueStore.oldestPending() ?: break
                val shotId = meta.id

                if (consumeCancellation(shotId)) {
                    queueStore.deleteShot(shotId)
                    dropped++
                    continue
                }

                val i420File = runCatching { queueStore.i420FileFor(shotId) }.getOrNull()
                if (i420File == null || !i420File.isFile || i420File.length() != meta.i420Bytes) {
                    queueStore.deleteShot(shotId)
                    dropped++
                    continue
                }

                var tempFile: File? = null
                try {
                    tempFile = developer.developToTempJpeg(meta, i420File)

                    // Re-check tombstone immediately before committing to MediaStore.
                    val cancelledBeforeCommit = synchronized(tombstoneLock) {
                        shotId in cancelledShotIds
                    }
                    if (cancelledBeforeCommit) {
                        consumeCancellation(shotId)
                        queueStore.deleteShot(shotId)
                        dropped++
                        continue
                    }

                    val committedUri = galleryRepository.commitDevelopedJpeg(meta, tempFile)

                    // If user deleted the shot while commit was in flight, roll back the committed row.
                    if (consumeCancellation(shotId)) {
                        runCatching { galleryRepository.deleteDeveloped(committedUri) }
                        queueStore.deleteShot(shotId)
                        dropped++
                        continue
                    }

                    if (shouldArchiveRaw()) {
                        runCatching { onArchiveRaw(meta, i420File) }
                    }

                    queueStore.deleteShot(shotId)
                    developed++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    val keptForRetry = queueStore.recordTransientFailure(shotId)
                    if (keptForRetry) {
                        hadTransient = true
                        break
                    } else {
                        dropped++
                    }
                } finally {
                    runCatching { tempFile?.delete() }
                }
            }
        } finally {
            _isDevelopingFlow.value = false
        }

        DrainResult(
            developedCount = developed,
            droppedCount = dropped,
            interruptedByForeground = interruptedFg,
            interruptedByStop = interruptedStop,
            hadTransientFailure = hadTransient,
            remainingPending = queueStore.pendingCount,
        )
    }

    private fun consumeCancellation(shotId: String): Boolean = synchronized(tombstoneLock) {
        cancelledShotIds.remove(shotId)
    }
}
