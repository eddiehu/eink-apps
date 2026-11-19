package com.epod.reader.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import com.epod.reader.ReaderApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

object FeedSyncScheduler {
    const val JOB_ID = 4101
    const val INTERVAL_MS = 4L * 3_600_000L

    fun ensureScheduled(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(appContext, FeedSyncJobService::class.java)
            val existing = scheduler.getPendingJob(JOB_ID)
            if (existing != null &&
                existing.service == component &&
                existing.isPeriodic &&
                existing.intervalMillis == INTERVAL_MS &&
                existing.requiredNetwork?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true &&
                existing.isRequireBatteryNotLow &&
                existing.isPersisted
            ) {
                return
            }

            val jobInfo = JobInfo.Builder(JOB_ID, component)
                .setPeriodic(INTERVAL_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setRequiresBatteryNotLow(true)
                .setPersisted(true)
                .build()
            scheduler.schedule(jobInfo)
        }
    }

    fun cancel(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            appContext.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }
}

class FeedSyncJobService : JobService() {
    private var activeSyncJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobParams = params ?: return false
        val container = (application as? ReaderApplication)?.container ?: return false
        activeSyncJob?.cancel()
        activeSyncJob = container.appScope.launch(Dispatchers.IO) {
            try {
                if (!container.authStore.hasToken) {
                    FeedSyncScheduler.cancel(applicationContext)
                } else {
                    container.syncCoordinator.syncAll(forceFullSync = false)
                }
            } finally {
                runCatching { jobFinished(jobParams, false) }
            }
        }
        return true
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
}
