package com.epod.reader.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.data.sync.FeedSyncJobService
import com.epod.reader.data.sync.FeedSyncScheduler
import com.epod.reader.data.sync.JobSchedulerOps
import com.epod.reader.data.sync.PendingFeedJobSpec
import com.epod.reader.data.sync.runFeedSyncJob

@OptIn(ExperimentalCoroutinesApi::class)
class FeedSyncSchedulerTest {

    private class FakeJobSchedulerOps(
        var pendingJob: PendingFeedJobSpec? = null,
    ) : JobSchedulerOps {
        val scheduledSpecs = ArrayList<PendingFeedJobSpec>()
        val cancelledJobIds = ArrayList<Int>()

        override fun getPendingJob(jobId: Int): PendingFeedJobSpec? =
            pendingJob?.takeIf { it.jobId == jobId }

        override fun schedulePeriodicJob(spec: PendingFeedJobSpec): Int {
            scheduledSpecs.add(spec)
            pendingJob = spec
            return 1
        }

        override fun cancel(jobId: Int) {
            cancelledJobIds.add(jobId)
            if (pendingJob?.jobId == jobId) {
                pendingJob = null
            }
        }
    }

    @Test
    fun ensureScheduled_schedulesPeriodicUnmeteredBatteryNotLowPersistedJobAndIsIdempotent() {
        val component = "com.epod.reader/com.epod.reader.data.sync.FeedSyncJobService"
        val ops = FakeJobSchedulerOps()

        FeedSyncScheduler.ensureScheduled(component, ops)

        assertEquals(1, ops.scheduledSpecs.size)
        val scheduled = ops.scheduledSpecs.single()
        assertEquals(FeedSyncScheduler.JOB_ID, scheduled.jobId)
        assertEquals(component, scheduled.serviceComponent)
        assertTrue(scheduled.isPeriodic)
        assertEquals(FeedSyncScheduler.INTERVAL_MS, scheduled.intervalMillis)
        assertTrue(scheduled.requiresUnmeteredNetwork)
        assertTrue(scheduled.requiresBatteryNotLow)
        assertTrue(scheduled.isPersisted)

        // Second call with matching pending job must be a no-op
        FeedSyncScheduler.ensureScheduled(component, ops)
        assertEquals(1, ops.scheduledSpecs.size)
    }

    @Test
    fun ensureScheduled_reschedulesWhenExistingJobConstraintsOrIntervalDiffer() {
        val component = "com.epod.reader/com.epod.reader.data.sync.FeedSyncJobService"
        val mismatches = listOf(
            PendingFeedJobSpec(
                jobId = FeedSyncScheduler.JOB_ID,
                serviceComponent = component,
                isPeriodic = false,
                intervalMillis = FeedSyncScheduler.INTERVAL_MS,
                requiresUnmeteredNetwork = true,
                requiresBatteryNotLow = true,
                isPersisted = true,
            ),
            PendingFeedJobSpec(
                jobId = FeedSyncScheduler.JOB_ID,
                serviceComponent = component,
                isPeriodic = true,
                intervalMillis = 60_000L,
                requiresUnmeteredNetwork = true,
                requiresBatteryNotLow = true,
                isPersisted = true,
            ),
            PendingFeedJobSpec(
                jobId = FeedSyncScheduler.JOB_ID,
                serviceComponent = component,
                isPeriodic = true,
                intervalMillis = FeedSyncScheduler.INTERVAL_MS,
                requiresUnmeteredNetwork = false,
                requiresBatteryNotLow = true,
                isPersisted = true,
            ),
            PendingFeedJobSpec(
                jobId = FeedSyncScheduler.JOB_ID,
                serviceComponent = component,
                isPeriodic = true,
                intervalMillis = FeedSyncScheduler.INTERVAL_MS,
                requiresUnmeteredNetwork = true,
                requiresBatteryNotLow = false,
                isPersisted = true,
            ),
            PendingFeedJobSpec(
                jobId = FeedSyncScheduler.JOB_ID,
                serviceComponent = component,
                isPeriodic = true,
                intervalMillis = FeedSyncScheduler.INTERVAL_MS,
                requiresUnmeteredNetwork = true,
                requiresBatteryNotLow = true,
                isPersisted = false,
            ),
        )

        for (stale in mismatches) {
            val ops = FakeJobSchedulerOps(pendingJob = stale)
            FeedSyncScheduler.ensureScheduled(component, ops)
            assertEquals("Expected reschedule for stale spec $stale", 1, ops.scheduledSpecs.size)
            assertTrue(ops.scheduledSpecs.single().requiresUnmeteredNetwork)
            assertTrue(ops.scheduledSpecs.single().requiresBatteryNotLow)
            assertTrue(ops.scheduledSpecs.single().isPersisted)
        }
    }

    @Test
    fun cancel_cancelsScheduledJobId() {
        val ops = FakeJobSchedulerOps(
            pendingJob = PendingFeedJobSpec(
                jobId = FeedSyncScheduler.JOB_ID,
                serviceComponent = "com.epod.reader/com.epod.reader.data.sync.FeedSyncJobService",
                isPeriodic = true,
                intervalMillis = FeedSyncScheduler.INTERVAL_MS,
                requiresUnmeteredNetwork = true,
                requiresBatteryNotLow = true,
                isPersisted = true,
            ),
        )

        FeedSyncScheduler.cancel(ops)

        assertEquals(listOf(FeedSyncScheduler.JOB_ID), ops.cancelledJobIds)
        assertEquals(null, ops.getPendingJob(FeedSyncScheduler.JOB_ID))
    }

    @Test
    fun runFeedSyncJob_selfCancelsWhenUnconfiguredAndSyncsWhenConfigured() = runTest {
        var cancelCount = 0
        var syncCount = 0
        runFeedSyncJob(
            hasConfiguredTab = false,
            cancelJob = { cancelCount++ },
            syncFn = {
                syncCount++
                true
            },
        )
        assertEquals(1, cancelCount)
        assertEquals(0, syncCount)

        runFeedSyncJob(
            hasConfiguredTab = true,
            cancelJob = { cancelCount++ },
            syncFn = {
                syncCount++
                true
            },
        )
        assertEquals(1, cancelCount)
        assertEquals(1, syncCount)
    }

    @Test
    fun launchSyncJob_awaitsCoreReadyBeforeCheckingConfiguredTab() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service = FeedSyncJobService()
        val coreReadyGate = CompletableDeferred<Unit>()
        var hasConfiguredTabChecked = false
        var configuredTabReadyAtCheck = false
        var coreReadyCompleted = false
        var syncCount = 0
        var cancelCount = 0
        var finishedCalls = 0

        val job = service.launchSyncJob(
            scope = this,
            dispatcher = dispatcher,
            awaitCoreReady = {
                coreReadyGate.await()
                coreReadyCompleted = true
            },
            hasConfiguredTab = {
                hasConfiguredTabChecked = true
                configuredTabReadyAtCheck = coreReadyCompleted
                coreReadyCompleted
            },
            cancelJob = { cancelCount++ },
            syncFn = {
                syncCount++
                true
            },
            onFinished = { finishedCalls++ },
        )
        runCurrent()
        assertTrue(job.isActive)
        assertFalse("hasConfiguredTab must NOT run before awaitCoreReady completes", hasConfiguredTabChecked)
        assertEquals(0, cancelCount)
        assertEquals(0, syncCount)

        coreReadyGate.complete(Unit)
        runCurrent()
        assertTrue(hasConfiguredTabChecked)
        assertTrue(configuredTabReadyAtCheck)
        assertEquals(0, cancelCount)
        assertEquals(1, syncCount)
        assertEquals(1, finishedCalls)
    }

    @Test
    fun onStopJob_returnsTrueAndCancelsActiveSyncJobAndFalseWhenIdle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service = FeedSyncJobService()
        assertFalse(service.onStopJob(null))

        val gate = CompletableDeferred<Unit>()
        var finishedCalls = 0
        val job = service.launchSyncJob(
            scope = this,
            dispatcher = dispatcher,
            hasConfiguredTab = { true },
            cancelJob = {},
            syncFn = {
                gate.await()
                true
            },
            onFinished = { finishedCalls++ },
        )
        runCurrent()
        assertTrue(job.isActive)

        assertTrue(service.onStopJob(null))
        assertTrue(job.isCancelled)
        runCurrent()
        assertEquals(1, finishedCalls)
        assertFalse(service.onStopJob(null))
    }

    @Test
    fun launchSyncJobWithOutcome_passesCompletedWithinDeadlineFlagForJobFinishedReschedule() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service = FeedSyncJobService()
        val outcomes = ArrayList<Boolean>()

        service.launchSyncJobWithOutcome(
            scope = this,
            dispatcher = dispatcher,
            hasConfiguredTab = { true },
            cancelJob = {},
            syncFn = { false },
            onFinished = { completedWithinDeadline -> outcomes.add(completedWithinDeadline) },
        )
        runCurrent()
        assertEquals(listOf(false), outcomes)

        service.launchSyncJobWithOutcome(
            scope = this,
            dispatcher = dispatcher,
            hasConfiguredTab = { true },
            cancelJob = {},
            syncFn = { true },
            onFinished = { completedWithinDeadline -> outcomes.add(completedWithinDeadline) },
        )
        runCurrent()
        assertEquals(listOf(false, true), outcomes)
    }
}
