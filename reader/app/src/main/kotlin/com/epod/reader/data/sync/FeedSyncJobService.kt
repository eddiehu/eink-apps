package com.epod.reader.data.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import com.epod.reader.ReaderApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class PendingFeedJobSpec(
    val jobId: Int,
    val serviceComponent: String,
    val isPeriodic: Boolean,
    val intervalMillis: Long,
    val requiresUnmeteredNetwork: Boolean,
    val requiresBatteryNotLow: Boolean,
    val isPersisted: Boolean,
)

internal interface JobSchedulerOps {
    fun getPendingJob(jobId: Int): PendingFeedJobSpec?
    fun schedulePeriodicJob(spec: PendingFeedJobSpec): Int
    fun cancel(jobId: Int)
}

internal suspend fun runFeedSyncJob(
    hasConfiguredTab: Boolean,
    cancelJob: () -> Unit,
    syncFn: suspend () -> Boolean,
) {
    if (!hasConfiguredTab) {
        cancelJob()
    } else {
        syncFn()
    }
}

object FeedSyncScheduler {
    const val JOB_ID = 4101
    const val INTERVAL_MS = 4L * 3_600_000L

    fun ensureScheduled(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(appContext, FeedSyncJobService::class.java)
            ensureScheduled(
                serviceComponent = component.flattenToString(),
                ops = AndroidJobSchedulerOps(scheduler, component),
            )
        }
    }

    internal fun ensureScheduled(
        serviceComponent: String,
        ops: JobSchedulerOps,
    ) {
        val target = PendingFeedJobSpec(
            jobId = JOB_ID,
            serviceComponent = serviceComponent,
            isPeriodic = true,
            intervalMillis = INTERVAL_MS,
            requiresUnmeteredNetwork = true,
            requiresBatteryNotLow = true,
            isPersisted = true,
        )
        val existing = ops.getPendingJob(JOB_ID)
        if (existing == target) {
            return
        }
        ops.schedulePeriodicJob(target)
    }

    fun cancel(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
            cancel(AndroidJobSchedulerOps(scheduler, ComponentName(appContext, FeedSyncJobService::class.java)))
        }
    }

    internal fun cancel(ops: JobSchedulerOps) {
        ops.cancel(JOB_ID)
    }

    private class AndroidJobSchedulerOps(
        private val scheduler: JobScheduler,
        private val component: ComponentName,
    ) : JobSchedulerOps {
        override fun getPendingJob(jobId: Int): PendingFeedJobSpec? {
            val existing = scheduler.getPendingJob(jobId) ?: return null
            return PendingFeedJobSpec(
                jobId = existing.id,
                serviceComponent = existing.service.flattenToString(),
                isPeriodic = existing.isPeriodic,
                intervalMillis = existing.intervalMillis,
                requiresUnmeteredNetwork =
                    existing.requiredNetwork?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
                requiresBatteryNotLow = existing.isRequireBatteryNotLow,
                isPersisted = existing.isPersisted,
            )
        }

        override fun schedulePeriodicJob(spec: PendingFeedJobSpec): Int {
            val jobInfo = JobInfo.Builder(spec.jobId, component)
                .setPeriodic(spec.intervalMillis)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setRequiresBatteryNotLow(spec.requiresBatteryNotLow)
                .setPersisted(spec.isPersisted)
                .build()
            return scheduler.schedule(jobInfo)
        }

        override fun cancel(jobId: Int) {
            scheduler.cancel(jobId)
        }
    }
}

class FeedSyncJobService : JobService() {
    private var activeSyncJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobParams = params ?: return false
        val container = (application as? ReaderApplication)?.container ?: return false
        val deadlineEpochMs = System.currentTimeMillis() + SOFT_DEADLINE_MS
        launchSyncJobWithOutcome(
            scope = container.appScope,
            dispatcher = Dispatchers.IO,
            awaitCoreReady = { container.isCoreReadyFlow.first { it } },
            hasConfiguredTab = { container.accountStore.hasAnyConfiguredTab() },
            cancelJob = { FeedSyncScheduler.cancel(applicationContext) },
            syncFn = {
                container.syncCoordinator.syncAllWithDeadline(
                    forceFullSync = false,
                    awaitFeedPrefetch = true,
                    deadlineEpochMs = deadlineEpochMs,
                ).completedWithinDeadline
            },
            onFinished = { completedWithinDeadline ->
                runCatching { jobFinished(jobParams, !completedWithinDeadline) }
            },
        )
        return true
    }

    internal fun launchSyncJob(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        awaitCoreReady: suspend () -> Unit = {},
        hasConfiguredTab: () -> Boolean,
        cancelJob: () -> Unit,
        syncFn: suspend () -> Boolean,
        onFinished: () -> Unit,
    ): Job = launchSyncJobWithOutcome(
        scope = scope,
        dispatcher = dispatcher,
        awaitCoreReady = awaitCoreReady,
        hasConfiguredTab = hasConfiguredTab,
        cancelJob = cancelJob,
        syncFn = syncFn,
        onFinished = { onFinished() },
    )

    internal fun launchSyncJobWithOutcome(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        awaitCoreReady: suspend () -> Unit = {},
        hasConfiguredTab: () -> Boolean,
        cancelJob: () -> Unit,
        syncFn: suspend () -> Boolean,
        onFinished: (Boolean) -> Unit,
    ): Job {
        activeSyncJob?.cancel()
        val job = scope.launch(dispatcher) {
            var completedWithinDeadline = true
            try {
                awaitCoreReady()
                if (!hasConfiguredTab()) {
                    cancelJob()
                } else {
                    completedWithinDeadline = syncFn()
                }
            } finally {
                onFinished(completedWithinDeadline)
            }
        }
        activeSyncJob = job
        return job
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        val wasRunning = activeSyncJob?.isActive == true
        activeSyncJob?.cancel()
        activeSyncJob = null
        return wasRunning
    }

    override fun onDestroy() {
        activeSyncJob?.cancel()
        activeSyncJob = null
        super.onDestroy()
    }

    companion object {
        internal const val SOFT_DEADLINE_MS = 8L * 60_000L
    }
}
