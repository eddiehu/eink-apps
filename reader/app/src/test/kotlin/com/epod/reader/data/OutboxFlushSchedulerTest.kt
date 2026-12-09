package com.epod.reader.data

import android.app.job.JobInfo
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.TestSyncHarness
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxFlushSchedulerTest {

    private class FakeOutboxJobSchedulerOps(
        var pendingJob: PendingOutboxJobSpec? = null,
    ) : OutboxJobSchedulerOps {
        val scheduledSpecs = ArrayList<PendingOutboxJobSpec>()
        val cancelledJobIds = ArrayList<Int>()

        override fun getPendingJob(jobId: Int): PendingOutboxJobSpec? =
            pendingJob?.takeIf { it.jobId == jobId }

        override fun scheduleOneShotJob(spec: PendingOutboxJobSpec): Int {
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
    fun schedule_deduplicatesEquivalentOrSoonerLatencyAndReplacesSlowerLatency() {
        val component = "com.epod.reader/com.epod.reader.data.OutboxFlushJobService"
        val ops = FakeOutboxJobSchedulerOps()

        // 1. Schedule with safety latency
        OutboxFlushScheduler.schedule(component, ops, minLatencyMs = OutboxFlushScheduler.DEFAULT_SAFETY_LATENCY_MS)
        assertEquals(1, ops.scheduledSpecs.size)
        val first = ops.scheduledSpecs.single()
        assertEquals(OutboxFlushScheduler.JOB_ID, first.jobId)
        assertFalse(first.isPeriodic)
        assertTrue(first.requiresAnyNetwork)
        assertTrue(first.isPersisted)
        assertEquals(OutboxFlushScheduler.DEFAULT_SAFETY_LATENCY_MS, first.minLatencyMillis)
        assertEquals(OutboxFlushScheduler.BACKOFF_INITIAL_MS, first.backoffInitialMillis)
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, first.backoffPolicy)

        // 2. Duplicate call with same or larger latency is a no-op
        OutboxFlushScheduler.schedule(component, ops, minLatencyMs = OutboxFlushScheduler.DEFAULT_SAFETY_LATENCY_MS)
        OutboxFlushScheduler.schedule(component, ops, minLatencyMs = 60_000L)
        assertEquals(1, ops.scheduledSpecs.size)

        // 3. Sooner latency (0ms immediate) replaces pending 15s job
        OutboxFlushScheduler.schedule(component, ops, minLatencyMs = 0L)
        assertEquals(2, ops.scheduledSpecs.size)
        assertEquals(0L, ops.scheduledSpecs.last().minLatencyMillis)

        // 4. Subsequent 15s safety call is ignored because 0ms job is already sooner
        OutboxFlushScheduler.schedule(component, ops, minLatencyMs = OutboxFlushScheduler.DEFAULT_SAFETY_LATENCY_MS)
        assertEquals(2, ops.scheduledSpecs.size)

        // 5. Cancel clears pending job
        OutboxFlushScheduler.cancel(ops)
        assertEquals(listOf(OutboxFlushScheduler.JOB_ID), ops.cancelledJobIds)
        assertEquals(null, ops.getPendingJob(OutboxFlushScheduler.JOB_ID))
    }

    @Test
    fun launchFlushJob_awaitsCoreReadySelfCancelsWhenUnconfiguredAndReschedulesWhenPending() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service = OutboxFlushJobService()
        val coreReadyGate = CompletableDeferred<Unit>()
        var flushCalls = 0
        var cancelCalls = 0
        val rescheduleOutcomes = ArrayList<Boolean>()

        val job = service.launchFlushJob(
            scope = this,
            dispatcher = dispatcher,
            awaitCoreReady = { coreReadyGate.await() },
            hasConfiguredTab = { true },
            cancelJob = { cancelCalls++ },
            flushFn = {
                flushCalls++
                false
            },
            hasPendingRetryableOutboxFn = { true },
            onFinished = { wantsReschedule -> rescheduleOutcomes.add(wantsReschedule) },
        )
        runCurrent()
        assertTrue(job.isActive)
        assertEquals(0, flushCalls)

        coreReadyGate.complete(Unit)
        runCurrent()
        assertEquals(1, flushCalls)
        assertEquals(0, cancelCalls)
        assertEquals(listOf(true), rescheduleOutcomes)

        // Unconfigured tab self-cancels and does not reschedule
        service.launchFlushJob(
            scope = this,
            dispatcher = dispatcher,
            hasConfiguredTab = { false },
            cancelJob = { cancelCalls++ },
            flushFn = {
                flushCalls++
                true
            },
            hasPendingRetryableOutboxFn = { true },
            onFinished = { wantsReschedule -> rescheduleOutcomes.add(wantsReschedule) },
        )
        runCurrent()
        assertEquals(1, flushCalls)
        assertEquals(1, cancelCalls)
        assertEquals(listOf(true, false), rescheduleOutcomes)
    }

    @Test
    fun syncCoordinator_schedulesOutboxFlushOnOfflineOrFailureAndCancelsWhenDrained() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("outbox_scheduler_wiring_test").toFile()
        try {
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val book = ReaderDocumentEntity(
                id = "book_bg",
                tabSlot = TabSlot.BOOKS.name,
                accountId = acc.id.value,
                remoteId = "book_bg",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = BookStatus.READING.mcpShelf,
                title = "Background Sync Book",
                readingProgress = 0.10f,
            )
            val docDao = InMemoryReaderDocumentDao(listOf(book))
            val outboxDao = InMemoryOutboxDao()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val booksBackend = FakeBooksBackend(failUpdateProgressException = IOException("Flaky cell"))
            val scheduledLatencies = ArrayList<Long>()
            var emptyCancels = 0

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
                documentDao = docDao,
                outboxDao = outboxDao,
                networkMonitor = network,
                booksBackend = booksBackend,
                onOutboxPending = { scheduledLatencies.add(it) },
                onOutboxEmpty = { emptyCancels++ },
            )

            // 1. Offline progress enqueue schedules immediate (0ms) OutboxFlushJob
            harness.syncCoordinator.recordReadingProgress(book.id, 0.25f, enqueueSync = true)
            assertEquals(listOf(0L), scheduledLatencies)
            assertTrue(harness.syncCoordinator.hasPendingRetryableOutbox())

            // 2. Online flush starts with 15s safety net, fails transiently -> schedules 0ms retry
            network.setState(isConnected = true, isUnmeteredWifi = false)
            assertFalse(harness.syncCoordinator.flushOutbox())
            assertEquals(
                listOf(0L, OutboxFlushScheduler.DEFAULT_SAFETY_LATENCY_MS, 0L),
                scheduledLatencies,
            )
            assertEquals(0, emptyCancels)

            // 3. Subsequent flush succeeds -> outbox drains and cancels job
            booksBackend.failUpdateProgressException = null
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertFalse(harness.syncCoordinator.hasPendingRetryableOutbox())
            assertTrue(emptyCancels >= 1)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun outboxFlushJobService_runningFlushWithManageBackgroundJobFalse_neverSelfSchedulesOrSelfCancels() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("outbox_service_no_self_cancel_test").toFile()
        try {
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val book = ReaderDocumentEntity(
                id = "book_job_run",
                tabSlot = TabSlot.BOOKS.name,
                accountId = acc.id.value,
                remoteId = "book_job_run",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = BookStatus.READING.mcpShelf,
                title = "Job Run Book",
                readingProgress = 0.10f,
            )
            val docDao = InMemoryReaderDocumentDao(listOf(book))
            val outboxDao = InMemoryOutboxDao()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val booksBackend = FakeBooksBackend(failUpdateProgressException = IOException("Transient error"))
            val ops = FakeOutboxJobSchedulerOps()
            val component = "com.epod.reader/com.epod.reader.data.OutboxFlushJobService"

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
                documentDao = docDao,
                outboxDao = outboxDao,
                networkMonitor = network,
                booksBackend = booksBackend,
                onOutboxPending = { latency -> OutboxFlushScheduler.schedule(component, ops, latency) },
                onOutboxEmpty = { OutboxFlushScheduler.cancel(ops) },
            )

            // Seed outbox directly (simulating job waking up with pending work)
            outboxDao.insert(
                OutboxMutationEntity(
                    id = 1L,
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = acc.id.value,
                    docId = book.id,
                    mutationType = MutationTypes.UPDATE_PROGRESS,
                    payloadJson = """{"readingProgress":0.25}""",
                    createdAtMs = 1_760_000_000_000L,
                ),
            )

            val service = OutboxFlushJobService()
            val outcomes = ArrayList<Boolean>()

            // 1. Failing run inside JobService must NOT call schedule() or cancel() and must request reschedule
            service.launchFlushJob(
                scope = this,
                dispatcher = ioDispatcher,
                hasConfiguredTab = { true },
                cancelJob = { OutboxFlushScheduler.cancel(ops, force = true) },
                flushFn = {
                    // Even a concurrent foreground schedule/cancel call during service execution is suppressed
                    OutboxFlushScheduler.schedule(component, ops, minLatencyMs = 0L)
                    OutboxFlushScheduler.cancel(ops)
                    harness.syncCoordinator.flushOutbox(manageBackgroundJob = false)
                },
                hasPendingRetryableOutboxFn = { harness.syncCoordinator.hasPendingRetryableOutbox() },
                onFinished = { outcomes.add(it) },
            )
            runCurrent()
            assertEquals(listOf(true), outcomes)
            assertTrue("JobService run must not self-schedule", ops.scheduledSpecs.isEmpty())
            assertTrue("JobService run must not self-cancel", ops.cancelledJobIds.isEmpty())
            assertFalse(OutboxFlushScheduler.isServiceRunning)

            // 2. Succeeding run inside JobService drains outbox without self-cancelling and reports wantsReschedule=false
            booksBackend.failUpdateProgressException = null
            service.launchFlushJob(
                scope = this,
                dispatcher = ioDispatcher,
                hasConfiguredTab = { true },
                cancelJob = { OutboxFlushScheduler.cancel(ops, force = true) },
                flushFn = { harness.syncCoordinator.flushOutbox(manageBackgroundJob = false) },
                hasPendingRetryableOutboxFn = { harness.syncCoordinator.hasPendingRetryableOutbox() },
                onFinished = { outcomes.add(it) },
            )
            runCurrent()
            assertEquals(listOf(true, false), outcomes)
            assertTrue(ops.scheduledSpecs.isEmpty())
            assertTrue(ops.cancelledJobIds.isEmpty())

            // 3. Schedule requested during a finishing run triggers recheck after endServiceRun()
            //    so a newly enqueued mutation is never lost.
            var checkCount = 0
            val lateOutcomes = ArrayList<Boolean>()
            service.launchFlushJob(
                scope = this,
                dispatcher = ioDispatcher,
                hasConfiguredTab = { true },
                cancelJob = { OutboxFlushScheduler.cancel(ops, force = true) },
                flushFn = { true },
                hasPendingRetryableOutboxFn = {
                    checkCount++
                    if (checkCount == 1) {
                        // Simulate a concurrent foreground mutation calling schedule() right after the first check
                        OutboxFlushScheduler.schedule(component, ops, minLatencyMs = 0L)
                        false
                    } else {
                        true
                    }
                },
                onFinished = { lateOutcomes.add(it) },
            )
            runCurrent()
            assertEquals(listOf(true), lateOutcomes)
            assertEquals(2, checkCount)
            assertFalse(OutboxFlushScheduler.isServiceRunning)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
