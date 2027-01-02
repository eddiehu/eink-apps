package com.epod.reader.data.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import com.epod.reader.ReaderApplication
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class PendingOutboxJobSpec(
    val jobId: Int,
    val serviceComponent: String,
    val isPeriodic: Boolean,
    val requiresAnyNetwork: Boolean,
    val isPersisted: Boolean,
    val minLatencyMillis: Long,
    val backoffInitialMillis: Long,
    val backoffPolicy: Int,
)

internal interface OutboxJobSchedulerOps {
    fun getPendingJob(jobId: Int): PendingOutboxJobSpec?
    fun scheduleOneShotJob(spec: PendingOutboxJobSpec): Int
    fun cancel(jobId: Int)
}

object OutboxFlushScheduler {
    const val JOB_ID = 4102
    const val DEFAULT_SAFETY_LATENCY_MS = 15_000L
    const val BACKOFF_INITIAL_MS = 30_000L

    private val activeServiceRuns = AtomicInteger(0)
    private val rescheduleRequestedDuringRun = AtomicBoolean(false)

    internal val isServiceRunning: Boolean
        get() = activeServiceRuns.get() > 0

    internal fun beginServiceRun() {
        if (activeServiceRuns.incrementAndGet() == 1) {
            rescheduleRequestedDuringRun.set(false)
        }
    }

    internal fun endServiceRun(): Boolean {
        val remaining = activeServiceRuns.updateAndGet { current -> if (current > 0) current - 1 else 0 }
        return if (remaining == 0) rescheduleRequestedDuringRun.getAndSet(false) else false
    }

    fun schedule(context: Context, minLatencyMs: Long = 0L) {
        if (isServiceRunning) {
            rescheduleRequestedDuringRun.set(true)
            return
        }
        runCatching {
            val appContext = context.applicationContext
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(appContext, OutboxFlushJobService::class.java)
            schedule(
                serviceComponent = component.flattenToString(),
                ops = AndroidOutboxJobSchedulerOps(scheduler, component),
                minLatencyMs = minLatencyMs,
            )
        }
    }

    internal fun schedule(
        serviceComponent: String,
        ops: OutboxJobSchedulerOps,
        minLatencyMs: Long = 0L,
    ) {
        if (isServiceRunning) {
            rescheduleRequestedDuringRun.set(true)
            return
        }
        val safeLatencyMs = minLatencyMs.coerceAtLeast(0L)
        val target = PendingOutboxJobSpec(
            jobId = JOB_ID,
            serviceComponent = serviceComponent,
            isPeriodic = false,
            requiresAnyNetwork = true,
            isPersisted = true,
            minLatencyMillis = safeLatencyMs,
            backoffInitialMillis = BACKOFF_INITIAL_MS,
            backoffPolicy = JobInfo.BACKOFF_POLICY_EXPONENTIAL,
        )
        val existing = ops.getPendingJob(JOB_ID)
        if (existing != null &&
            !existing.isPeriodic &&
            existing.serviceComponent == target.serviceComponent &&
            existing.requiresAnyNetwork == target.requiresAnyNetwork &&
            existing.isPersisted == target.isPersisted &&
            existing.backoffInitialMillis == target.backoffInitialMillis &&
            existing.backoffPolicy == target.backoffPolicy &&
            existing.minLatencyMillis <= target.minLatencyMillis
        ) {
            return
        }
        ops.scheduleOneShotJob(target)
    }

    fun cancel(context: Context, force: Boolean = false) {
        if (!force && isServiceRunning) return
        runCatching {
            val appContext = context.applicationContext
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
            cancel(
                ops = AndroidOutboxJobSchedulerOps(scheduler, ComponentName(appContext, OutboxFlushJobService::class.java)),
                force = force,
            )
        }
    }

    internal fun cancel(ops: OutboxJobSchedulerOps, force: Boolean = false) {
        if (!force && isServiceRunning) return
        if (force) {
            rescheduleRequestedDuringRun.set(false)
        }
        ops.cancel(JOB_ID)
    }

    private class AndroidOutboxJobSchedulerOps(
        private val scheduler: JobScheduler,
        private val component: ComponentName,
    ) : OutboxJobSchedulerOps {
        override fun getPendingJob(jobId: Int): PendingOutboxJobSpec? {
            val existing = scheduler.getPendingJob(jobId) ?: return null
            val hasAnyNet =
                existing.requiredNetwork?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            return PendingOutboxJobSpec(
                jobId = existing.id,
                serviceComponent = existing.service.flattenToString(),
                isPeriodic = existing.isPeriodic,
                requiresAnyNetwork = hasAnyNet,
                isPersisted = existing.isPersisted,
                minLatencyMillis = existing.minLatencyMillis,
                backoffInitialMillis = existing.initialBackoffMillis,
                backoffPolicy = existing.backoffPolicy,
            )
        }

        override fun scheduleOneShotJob(spec: PendingOutboxJobSpec): Int {
            val builder = JobInfo.Builder(spec.jobId, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(spec.isPersisted)
                .setBackoffCriteria(spec.backoffInitialMillis, spec.backoffPolicy)
            if (spec.minLatencyMillis > 0L) {
                builder.setMinimumLatency(spec.minLatencyMillis)
            }
            return scheduler.schedule(builder.build())
        }

        override fun cancel(jobId: Int) {
            scheduler.cancel(jobId)
        }
    }
}

class OutboxFlushJobService : JobService() {
    private var activeFlushJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobParams = params ?: return false
        val container = (application as? ReaderApplication)?.container ?: return false
        launchFlushJob(
            scope = container.appScope,
            dispatcher = Dispatchers.IO,
            awaitCoreReady = { container.isCoreReadyFlow.first { it } },
            hasConfiguredTab = { container.accountStore.hasAnyConfiguredTab() },
            cancelJob = { OutboxFlushScheduler.cancel(applicationContext, force = true) },
            flushFn = { container.syncCoordinator.flushOutbox(manageBackgroundJob = false) },
            hasPendingRetryableOutboxFn = { container.syncCoordinator.hasPendingRetryableOutbox() },
            onFinished = { wantsReschedule ->
                runCatching { jobFinished(jobParams, wantsReschedule) }
            },
        )
        return true
    }

    internal fun launchFlushJob(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        awaitCoreReady: suspend () -> Unit = {},
        hasConfiguredTab: () -> Boolean,
        cancelJob: () -> Unit,
        flushFn: suspend () -> Boolean,
        hasPendingRetryableOutboxFn: suspend () -> Boolean,
        onFinished: (wantsReschedule: Boolean) -> Unit,
    ): Job {
        activeFlushJob?.cancel()
        val job = scope.launch(dispatcher) {
            var wantsReschedule = false
            OutboxFlushScheduler.beginServiceRun()
            try {
                awaitCoreReady()
                if (!hasConfiguredTab()) {
                    cancelJob()
                } else {
                    flushFn()
                    wantsReschedule = hasPendingRetryableOutboxFn()
                }
            } finally {
                val requestedDuringRun = OutboxFlushScheduler.endServiceRun()
                if (requestedDuringRun && !wantsReschedule && hasConfiguredTab()) {
                    wantsReschedule = runCatching { hasPendingRetryableOutboxFn() }.getOrDefault(true)
                }
                onFinished(wantsReschedule)
            }
        }
        activeFlushJob = job
        return job
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        val wasRunning = activeFlushJob?.isActive == true
        activeFlushJob?.cancel()
        activeFlushJob = null
        return wasRunning
    }

    override fun onDestroy() {
        activeFlushJob?.cancel()
        activeFlushJob = null
        super.onDestroy()
    }
}
