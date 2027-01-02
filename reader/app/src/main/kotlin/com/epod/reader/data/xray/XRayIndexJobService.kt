package com.epod.reader.data.xray

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PersistableBundle
import com.epod.reader.ReaderApplication
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PendingXRayJobSpec(
    val jobId: Int,
    val serviceComponent: String,
    val requiresUnmetered: Boolean,
    val requiresBatteryNotLow: Boolean,
    val isPersisted: Boolean,
    val backoffInitialMillis: Long,
    val backoffPolicy: Int,
)

internal interface XRayJobSchedulerOps {
    fun getPendingJob(jobId: Int): PendingXRayJobSpec?
    fun scheduleOneShotJob(spec: PendingXRayJobSpec): Int
    fun cancel(jobId: Int)
}

interface XRayIndexSchedulerPort {
    fun schedule(requiresUnmetered: Boolean, requiresBatteryNotLow: Boolean)
    fun cancel(force: Boolean = false)
}

data class XRayPendingScheduleTarget(
    val hasPendingWork: Boolean,
    val requiresUnmetered: Boolean,
    val requiresBatteryNotLow: Boolean,
)

data class XRayBatchRunOutcome(
    val processedAny: Boolean = false,
    val hitTransientFailure: Boolean = false,
    val hitPermanentFailure: Boolean = false,
    val hitSoftDeadline: Boolean = false,
    val skippedDueToMeteredNetwork: Boolean = false,
)

object XRayIndexScheduler {
    const val JOB_ID = 4103
    const val BACKOFF_INITIAL_MS = 60_000L
    const val SOFT_EXECUTION_DEADLINE_MS = 8 * 60_000L
    internal const val EXTRA_REQUIRES_UNMETERED = "xray_requires_unmetered"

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

    fun forContext(context: Context): XRayIndexSchedulerPort {
        val appContext = context.applicationContext
        return object : XRayIndexSchedulerPort {
            override fun schedule(requiresUnmetered: Boolean, requiresBatteryNotLow: Boolean) {
                schedule(appContext, requiresUnmetered, requiresBatteryNotLow)
            }

            override fun cancel(force: Boolean) {
                cancel(appContext, force = force)
            }
        }
    }

    fun schedule(
        context: Context,
        requiresUnmetered: Boolean,
        requiresBatteryNotLow: Boolean = requiresUnmetered,
    ) {
        if (isServiceRunning) {
            rescheduleRequestedDuringRun.set(true)
            return
        }
        runCatching {
            val appContext = context.applicationContext
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(appContext, XRayIndexJobService::class.java)
            schedule(
                serviceComponent = component.flattenToString(),
                ops = AndroidXRayJobSchedulerOps(scheduler, component),
                requiresUnmetered = requiresUnmetered,
                requiresBatteryNotLow = requiresBatteryNotLow,
            )
        }
    }

    internal fun schedule(
        serviceComponent: String,
        ops: XRayJobSchedulerOps,
        requiresUnmetered: Boolean,
        requiresBatteryNotLow: Boolean = requiresUnmetered,
    ) {
        if (isServiceRunning) {
            rescheduleRequestedDuringRun.set(true)
            return
        }
        val target = PendingXRayJobSpec(
            jobId = JOB_ID,
            serviceComponent = serviceComponent,
            requiresUnmetered = requiresUnmetered,
            requiresBatteryNotLow = requiresBatteryNotLow,
            isPersisted = true,
            backoffInitialMillis = BACKOFF_INITIAL_MS,
            backoffPolicy = JobInfo.BACKOFF_POLICY_EXPONENTIAL,
        )
        val existing = ops.getPendingJob(JOB_ID)
        if (existing != null &&
            existing.serviceComponent == target.serviceComponent &&
            existing.requiresUnmetered == target.requiresUnmetered &&
            existing.requiresBatteryNotLow == target.requiresBatteryNotLow &&
            existing.isPersisted == target.isPersisted &&
            existing.backoffInitialMillis == target.backoffInitialMillis &&
            existing.backoffPolicy == target.backoffPolicy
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
                ops = AndroidXRayJobSchedulerOps(
                    scheduler = scheduler,
                    component = ComponentName(appContext, XRayIndexJobService::class.java),
                ),
                force = force,
            )
        }
    }

    internal fun cancel(ops: XRayJobSchedulerOps, force: Boolean = false) {
        if (!force && isServiceRunning) return
        if (force) {
            rescheduleRequestedDuringRun.set(false)
        }
        ops.cancel(JOB_ID)
    }

    private class AndroidXRayJobSchedulerOps(
        private val scheduler: JobScheduler,
        private val component: ComponentName,
    ) : XRayJobSchedulerOps {
        override fun getPendingJob(jobId: Int): PendingXRayJobSpec? {
            val existing = scheduler.getPendingJob(jobId) ?: return null
            val requiresUnmetered = existing.extras.getInt(EXTRA_REQUIRES_UNMETERED, -1).let { flag ->
                when (flag) {
                    1 -> true
                    0 -> false
                    else -> existing.requiredNetwork?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
                }
            }
            return PendingXRayJobSpec(
                jobId = existing.id,
                serviceComponent = existing.service.flattenToString(),
                requiresUnmetered = requiresUnmetered,
                requiresBatteryNotLow = existing.isRequireBatteryNotLow,
                isPersisted = existing.isPersisted,
                backoffInitialMillis = existing.initialBackoffMillis,
                backoffPolicy = existing.backoffPolicy,
            )
        }

        override fun scheduleOneShotJob(spec: PendingXRayJobSpec): Int {
            val extras = PersistableBundle().apply {
                putInt(EXTRA_REQUIRES_UNMETERED, if (spec.requiresUnmetered) 1 else 0)
            }
            val networkType = if (spec.requiresUnmetered) {
                JobInfo.NETWORK_TYPE_UNMETERED
            } else {
                JobInfo.NETWORK_TYPE_ANY
            }
            val builder = JobInfo.Builder(spec.jobId, component)
                .setRequiredNetworkType(networkType)
                .setRequiresBatteryNotLow(spec.requiresBatteryNotLow)
                .setPersisted(spec.isPersisted)
                .setBackoffCriteria(spec.backoffInitialMillis, spec.backoffPolicy)
                .setExtras(extras)
            return scheduler.schedule(builder.build())
        }

        override fun cancel(jobId: Int) {
            scheduler.cancel(jobId)
        }
    }
}

class XRayIndexJobService : JobService() {
    private var activeIndexJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobParams = params ?: return false
        val container = (application as? ReaderApplication)?.container ?: return false
        val ranRequiresUnmetered = jobParams.extras.getInt(XRayIndexScheduler.EXTRA_REQUIRES_UNMETERED, 1) == 1
        val connectivityManager = applicationContext.getSystemService(ConnectivityManager::class.java)

        fun isConnected(): Boolean {
            val active = connectivityManager?.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }

        fun isUnmetered(): Boolean {
            val active = connectivityManager?.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }

        launchIndexJob(
            scope = container.appScope,
            dispatcher = Dispatchers.IO,
            ranRequiresUnmetered = ranRequiresUnmetered,
            awaitCoreReady = { container.isCoreReadyFlow.first { it } },
            runBatchFn = { deadlineEpochMs ->
                container.xrayIndexRepository.processPendingBooks(
                    deadlineEpochMs = deadlineEpochMs,
                    isUnmeteredNetwork = ::isUnmetered,
                    isConnected = ::isConnected,
                )
            },
            inspectPendingTargetFn = { container.xrayIndexRepository.computePendingScheduleTarget() },
            explicitScheduleFn = { reqUnmetered, reqBatteryNotLow ->
                XRayIndexScheduler.schedule(
                    context = applicationContext,
                    requiresUnmetered = reqUnmetered,
                    requiresBatteryNotLow = reqBatteryNotLow,
                )
            },
            cancelJobFn = { XRayIndexScheduler.cancel(applicationContext, force = true) },
            onFinished = { wantsReschedule ->
                runCatching { jobFinished(jobParams, wantsReschedule) }
            },
        )
        return true
    }

    internal fun launchIndexJob(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        ranRequiresUnmetered: Boolean,
        nowMs: () -> Long = System::currentTimeMillis,
        softDeadlineMs: Long = XRayIndexScheduler.SOFT_EXECUTION_DEADLINE_MS,
        awaitCoreReady: suspend () -> Unit = {},
        runBatchFn: suspend (deadlineEpochMs: Long) -> XRayBatchRunOutcome,
        inspectPendingTargetFn: suspend () -> XRayPendingScheduleTarget,
        explicitScheduleFn: (requiresUnmetered: Boolean, requiresBatteryNotLow: Boolean) -> Unit,
        cancelJobFn: () -> Unit,
        onFinished: (wantsReschedule: Boolean) -> Unit,
    ): Job {
        activeIndexJob?.cancel()
        val job = scope.launch(dispatcher) {
            var outcome = XRayBatchRunOutcome()
            XRayIndexScheduler.beginServiceRun()
            try {
                awaitCoreReady()
                val deadlineEpochMs = nowMs() + softDeadlineMs.coerceAtLeast(1_000L)
                outcome = runBatchFn(deadlineEpochMs)
            } finally {
                val requestedDuringRun = XRayIndexScheduler.endServiceRun()
                val target = withContext(NonCancellable) {
                    runCatching { inspectPendingTargetFn() }.getOrNull()
                }
                val wantsReschedule = reconcileScheduleAfterRun(
                    ranRequiresUnmetered = ranRequiresUnmetered,
                    outcome = outcome,
                    requestedDuringRun = requestedDuringRun,
                    pendingTarget = target,
                    explicitScheduleFn = explicitScheduleFn,
                    cancelJobFn = cancelJobFn,
                )
                onFinished(wantsReschedule)
            }
        }
        activeIndexJob = job
        return job
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        val wasRunning = activeIndexJob?.isActive == true
        activeIndexJob?.cancel()
        activeIndexJob = null
        return wasRunning
    }

    override fun onDestroy() {
        activeIndexJob?.cancel()
        activeIndexJob = null
        super.onDestroy()
    }

    companion object {
        /**
         * Determines whether to reschedule via `jobFinished(params, wantsReschedule)` or switch
         * constraints explicitly via `JobScheduler.schedule(...)` (passing `wantsReschedule = false`).
         *
         * Invariants:
         * - Permanent errors / paused / empty queue -> `wantsReschedule = false` (never spin).
         * - Constraint change (e.g. cellular manual job completed, leaving only Wi-Fi-only books) ->
         *   explicitly schedules new constraint spec and returns `wantsReschedule = false`.
         * - Transient error / soft deadline / concurrent enqueue during run with matching constraints ->
         *   returns `wantsReschedule = true`.
         */
        internal fun reconcileScheduleAfterRun(
            ranRequiresUnmetered: Boolean,
            outcome: XRayBatchRunOutcome,
            requestedDuringRun: Boolean,
            pendingTarget: XRayPendingScheduleTarget?,
            explicitScheduleFn: (requiresUnmetered: Boolean, requiresBatteryNotLow: Boolean) -> Unit,
            cancelJobFn: () -> Unit,
        ): Boolean {
            if (pendingTarget == null || !pendingTarget.hasPendingWork) {
                if (pendingTarget != null && !pendingTarget.hasPendingWork) {
                    cancelJobFn()
                }
                return false
            }

            if (pendingTarget.requiresUnmetered != ranRequiresUnmetered) {
                explicitScheduleFn(pendingTarget.requiresUnmetered, pendingTarget.requiresBatteryNotLow)
                return false
            }

            // Constraints still match. Reschedule only on retryable/incomplete conditions, never on permanent-only stop.
            if (outcome.hitTransientFailure ||
                outcome.hitSoftDeadline ||
                outcome.skippedDueToMeteredNetwork ||
                requestedDuringRun
            ) {
                return true
            }
            return false
        }
    }
}
