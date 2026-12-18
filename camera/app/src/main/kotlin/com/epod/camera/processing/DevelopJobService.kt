package com.epod.camera.processing

import android.app.job.JobParameters
import android.app.job.JobService
import com.epod.camera.CameraApplication
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Persisted [JobService] that develops queued raw I420 captures oldest-first when the viewfinder
 * is closed. Yields and requests rescheduling (`needsReschedule = true`) if interrupted by the
 * system or by the user reopening the viewfinder.
 */
class DevelopJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopped = AtomicBoolean(false)
    @Volatile
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? CameraApplication ?: run {
            jobFinished(params, false)
            return false
        }
        stopped.set(false)
        val coordinator = app.container.developCoordinator
        activeJob = serviceScope.launch {
            var reschedule = false
            try {
                // Ensure recovered queue is visible after reboot/process restart.
                app.container.captureQueueStore.recoverAndRefresh()
                val result = coordinator.drainQueue(
                    allowForeground = false,
                    isStopped = { stopped.get() },
                )
                reschedule = result.needsReschedule || stopped.get()
            } catch (_: Throwable) {
                reschedule = app.container.captureQueueStore.pendingCount > 0
            } finally {
                if (!stopped.get()) {
                    jobFinished(params, reschedule)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped.set(true)
        activeJob?.cancel()
        activeJob = null
        return true
    }

    override fun onDestroy() {
        stopped.set(true)
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val JOB_ID = 41001
    }
}
