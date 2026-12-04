package com.epod.eink.system

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.io.FileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuditaDisplayModeControllerTest {

    private data class RecordedCall(
        val packageName: String,
        val modeValue: Int,
    )

    private class FakeMeinkServiceTransport(
        private val supported: Boolean = true,
        private val resultProvider: (packageName: String, modeValue: Int) -> MeinkApplyResult = { _, _ ->
            MeinkApplyResult.Applied
        },
    ) : MeinkServiceTransport {
        val calls = mutableListOf<RecordedCall>()

        override fun isSupportedDevice(): Boolean = supported

        override fun setDisplayMode(packageName: String, modeValue: Int): MeinkApplyResult {
            calls += RecordedCall(packageName, modeValue)
            return resultProvider(packageName, modeValue)
        }
    }

    private class FakeDisplayModeScheduler : DisplayModeScheduler {
        data class ScheduledTask(
            val id: Int,
            val delayMs: Long,
            val action: () -> Unit,
            var cancelled: Boolean = false,
            var executed: Boolean = false,
        ) : DisplayModeScheduler.Cancellable {
            override fun cancel() {
                cancelled = true
            }

            fun runIfActive() {
                if (!cancelled && !executed) {
                    executed = true
                    action()
                }
            }
        }

        private var nextId = 1
        val tasks = mutableListOf<ScheduledTask>()

        override fun schedule(delayMs: Long, action: () -> Unit): DisplayModeScheduler.Cancellable {
            val task = ScheduledTask(id = nextId++, delayMs = delayMs, action = action)
            tasks += task
            return task
        }

        fun runPendingAtOrBelow(maxDelayMs: Long) {
            val snapshot = tasks.filter { !it.cancelled && !it.executed && it.delayMs <= maxDelayMs }
            for (task in snapshot) {
                task.runIfActive()
            }
        }

        fun runAllPending() {
            val snapshot = tasks.filter { !it.cancelled && !it.executed }
            for (task in snapshot) {
                task.runIfActive()
            }
        }

        fun pendingTasks(): List<ScheduledTask> = tasks.filter { !it.cancelled && !it.executed }
    }

    private class FakeIBinder(
        var alive: Boolean = true,
    ) : IBinder {
        override fun getInterfaceDescriptor(): String = "android.meink.IMeinkService"
        override fun pingBinder(): Boolean = alive
        override fun isBinderAlive(): Boolean = alive
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = true
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
    }

    @Test
    fun `isMuditaKompaktDevice detects Mudita and Kompakt build fields case-insensitively`() {
        assertTrue(isMuditaKompaktDevice(brand = "Mudita", manufacturer = "Mudita", model = "Kompakt", device = "Kompakt", product = "Kompakt"))
        assertTrue(isMuditaKompaktDevice(brand = "aosp", manufacturer = "  MUDITA ", model = "phone", device = "phone", product = "phone"))
        assertTrue(isMuditaKompaktDevice(brand = "other", manufacturer = "other", model = "Mudita Kompakt", device = "x", product = "x"))
        assertTrue(isMuditaKompaktDevice(brand = "other", manufacturer = "other", model = "other", device = "kompakt_eu", product = "x"))
        assertTrue(isMuditaKompaktDevice(brand = "other", manufacturer = "other", model = "other", device = "x", product = "kompakt"))

        assertFalse(isMuditaKompaktDevice(brand = "Google", manufacturer = "Google", model = "Pixel 8", device = "shiba", product = "shiba"))
        assertFalse(isMuditaKompaktDevice(brand = "Samsung", manufacturer = "Samsung", model = "SM-S911U", device = "dm1q", product = "dm1q"))
        assertFalse(isMuditaKompaktDevice(brand = null, manufacturer = "", model = "  ", device = null, product = null))
    }

    @Test
    fun `non-Mudita device short-circuits with zero scheduling, zero binder calls, and null diagnostics`() {
        val transport = FakeMeinkServiceTransport(supported = false)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        assertNull(coordinator.diagnosticsSummaryFlow.value)

        coordinator.onResume()
        coordinator.onWindowFocusChanged(true)
        coordinator.onConfigurationChanged()
        coordinator.onScreenInteractiveChanged(false)
        coordinator.onScreenInteractiveChanged(true)
        coordinator.setImeVisible(true)
        coordinator.setImeVisible(false)
        coordinator.setEnabled(false)
        coordinator.setEnabled(true)
        coordinator.onWindowFocusChanged(false)
        coordinator.onPause()
        coordinator.onDestroy()

        assertTrue(scheduler.tasks.isEmpty())
        assertTrue(transport.calls.isEmpty())
        assertNull(coordinator.diagnosticsSummaryFlow.value)
    }

    @Test
    fun `onResume schedules immediate and 150ms delayed QUALITY apply with package name`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        assertEquals("Mudita Meink: Quality (mode 4) · pending", coordinator.diagnosticsSummaryFlow.value)

        coordinator.onResume()
        assertEquals(listOf(0L, 150L), scheduler.tasks.map { it.delayMs })

        scheduler.runPendingAtOrBelow(0L)
        assertEquals(listOf(RecordedCall("com.epod.reader", MuditaDisplayMode.QUALITY.modeValue)), transport.calls)
        assertEquals("Mudita Meink: Quality (mode 4) · active", coordinator.diagnosticsSummaryFlow.value)

        scheduler.runAllPending()
        assertEquals(
            listOf(
                RecordedCall("com.epod.reader", MuditaDisplayMode.QUALITY.modeValue),
                RecordedCall("com.epod.reader", MuditaDisplayMode.QUALITY.modeValue),
            ),
            transport.calls,
        )
    }

    @Test
    fun `onWindowFocusChanged(true) replaces pending delayed task with 200ms without cancelling immediate`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.podcasts",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        coordinator.onResume()
        val immediateTask = scheduler.tasks[0]
        val resumeDelayedTask = scheduler.tasks[1]
        assertFalse(immediateTask.cancelled)
        assertFalse(resumeDelayedTask.cancelled)

        coordinator.onWindowFocusChanged(true)
        assertFalse(immediateTask.cancelled)
        assertTrue(resumeDelayedTask.cancelled)

        val focusDelayedTask = scheduler.tasks[2]
        assertEquals(200L, focusDelayedTask.delayMs)
        assertFalse(focusDelayedTask.cancelled)

        scheduler.runAllPending()
        assertEquals(
            listOf(
                RecordedCall("com.epod.podcasts", MuditaDisplayMode.QUALITY.modeValue),
                RecordedCall("com.epod.podcasts", MuditaDisplayMode.QUALITY.modeValue),
            ),
            transport.calls,
        )
    }

    @Test
    fun `onPause, focus loss, screen off, disable, and destroy cancel pending and invalidate stale dispatched tasks`() {
        fun verifyCancellationAndGenerationGuard(triggerStop: (MuditaDisplayModeCoordinator) -> Unit) {
            val transport = FakeMeinkServiceTransport(supported = true)
            val scheduler = FakeDisplayModeScheduler()
            val coordinator = MuditaDisplayModeCoordinator(
                packageName = "com.epod.reader",
                transport = transport,
                scheduler = scheduler,
                isScreenInteractiveProvider = { true },
            )

            coordinator.onResume()
            // Capture the raw action lambdas as if a worker already picked them up just before stop
            val rawActions = scheduler.tasks.map { it.action }
            assertEquals(2, scheduler.pendingTasks().size)

            triggerStop(coordinator)
            assertTrue(scheduler.pendingTasks().isEmpty())

            // Even if an already-dispatched runnable slips through on the executor, generation + guard block it
            rawActions.forEach { it() }
            assertTrue(transport.calls.isEmpty())
        }

        verifyCancellationAndGenerationGuard { it.onPause() }
        verifyCancellationAndGenerationGuard { it.onWindowFocusChanged(false) }
        verifyCancellationAndGenerationGuard { it.onScreenInteractiveChanged(false) }
        verifyCancellationAndGenerationGuard { it.setEnabled(false) }
        verifyCancellationAndGenerationGuard { it.onDestroy() }
    }

    @Test
    fun `onScreenInteractiveChanged ignores initial true, cancels on false, and reapplies on false to true`() {
        val interactive = MutableStateFlow(true)
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { interactive.value },
        )

        coordinator.onResume()
        scheduler.runAllPending()
        assertEquals(2, transport.calls.size)

        // Initial LaunchedEffect emission (null -> true) must not schedule an extra call
        coordinator.onScreenInteractiveChanged(true)
        assertTrue(scheduler.pendingTasks().isEmpty())

        // Screen off
        interactive.value = false
        coordinator.onScreenInteractiveChanged(false)
        assertTrue(scheduler.pendingTasks().isEmpty())

        // Screen back on while resumed -> 150ms reapply
        interactive.value = true
        coordinator.onScreenInteractiveChanged(true)
        assertEquals(1, scheduler.pendingTasks().size)
        assertEquals(150L, scheduler.pendingTasks().single().delayMs)
        scheduler.runAllPending()
        assertEquals(3, transport.calls.size)

        // If paused while screen off, turning screen back on does NOT apply until onResume()
        coordinator.onPause()
        interactive.value = false
        coordinator.onScreenInteractiveChanged(false)
        interactive.value = true
        coordinator.onScreenInteractiveChanged(true)
        assertTrue(scheduler.pendingTasks().isEmpty())
    }

    @Test
    fun `setImeVisible switches between CONTRAST and QUALITY and overrides pending resume delayed task`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        coordinator.onResume()
        // Before delayed 150ms resume task fires, IME opens
        coordinator.setImeVisible(true)
        // Redundant call is a no-op
        val taskCountAfterOpen = scheduler.tasks.size
        coordinator.setImeVisible(true)
        assertEquals(taskCountAfterOpen, scheduler.tasks.size)

        scheduler.runAllPending()
        assertTrue(transport.calls.isNotEmpty())
        assertTrue(transport.calls.all { it.modeValue == MuditaDisplayMode.CONTRAST.modeValue })
        assertEquals("Mudita Meink: Contrast (mode 1) · active", coordinator.diagnosticsSummaryFlow.value)

        // Closing IME restores QUALITY
        coordinator.setImeVisible(false)
        scheduler.runAllPending()
        assertEquals(MuditaDisplayMode.QUALITY.modeValue, transport.calls.last().modeValue)
        assertEquals("Mudita Meink: Quality (mode 4) · active", coordinator.diagnosticsSummaryFlow.value)

        // While paused or unfocused, IME changes do not schedule binder calls
        coordinator.onPause()
        val countBeforePausedIme = scheduler.tasks.size
        coordinator.setImeVisible(true)
        assertEquals(countBeforePausedIme, scheduler.tasks.size)
    }

    @Test
    fun `setEnabled toggles Non E-Ink bypass cleanly`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.podcasts",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
            initialEnabled = false,
        )

        assertEquals("Mudita Meink: off (Non E-Ink mode)", coordinator.diagnosticsSummaryFlow.value)

        coordinator.onResume()
        assertTrue(scheduler.tasks.isEmpty())
        assertTrue(transport.calls.isEmpty())

        // Enabling while resumed immediately applies QUALITY
        coordinator.setEnabled(true)
        scheduler.runAllPending()
        assertEquals(listOf(RecordedCall("com.epod.podcasts", MuditaDisplayMode.QUALITY.modeValue)), transport.calls)
        assertEquals("Mudita Meink: Quality (mode 4) · active", coordinator.diagnosticsSummaryFlow.value)

        // Disabling clears pending and updates diagnostics
        coordinator.setEnabled(false)
        assertEquals("Mudita Meink: off (Non E-Ink mode)", coordinator.diagnosticsSummaryFlow.value)
        assertTrue(scheduler.pendingTasks().isEmpty())
    }

    @Test
    fun `onConfigurationChanged schedules reapply only when eligible`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        coordinator.onConfigurationChanged()
        assertTrue(scheduler.tasks.isEmpty())

        coordinator.onResume()
        scheduler.runAllPending()
        assertEquals(2, transport.calls.size)

        coordinator.onConfigurationChanged()
        assertEquals(1, scheduler.pendingTasks().size)
        assertEquals(150L, scheduler.pendingTasks().single().delayMs)
        scheduler.runAllPending()
        assertEquals(3, transport.calls.size)

        coordinator.onWindowFocusChanged(false)
        coordinator.onConfigurationChanged()
        assertTrue(scheduler.pendingTasks().isEmpty())
    }

    @Test
    fun `transport failure and unavailable service update diagnostics without throwing`() {
        val unavailableTransport = FakeMeinkServiceTransport(supported = true) { _, _ ->
            MeinkApplyResult.ServiceUnavailable
        }
        val scheduler1 = FakeDisplayModeScheduler()
        val coordinator1 = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = unavailableTransport,
            scheduler = scheduler1,
            isScreenInteractiveProvider = { true },
        )
        coordinator1.onResume()
        scheduler1.runAllPending()
        assertEquals("Mudita Meink: service unavailable", coordinator1.diagnosticsSummaryFlow.value)

        val failingTransport = FakeMeinkServiceTransport(supported = true) { _, _ ->
            MeinkApplyResult.Failed("dead binder")
        }
        val scheduler2 = FakeDisplayModeScheduler()
        val coordinator2 = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = failingTransport,
            scheduler = scheduler2,
            isScreenInteractiveProvider = { true },
        )
        coordinator2.onResume()
        scheduler2.runAllPending()
        assertEquals("Mudita Meink: failed (dead binder)", coordinator2.diagnosticsSummaryFlow.value)
    }

    @Test
    fun `ReflectionMeinkServiceTransport sends descriptor, tx 5, packageName, and modeValue and recovers dead binder`() {
        var lookupCount = 0
        val binder1 = FakeIBinder(alive = true)
        val binder2 = FakeIBinder(alive = true)
        val recordedInvocations = mutableListOf<List<Any>>()
        var failNext = false
        var throwNext = false

        val transport = ReflectionMeinkServiceTransport(
            deviceDetector = { true },
            binderLookup = {
                lookupCount++
                if (lookupCount == 1) binder1 else binder2
            },
            transactionInvoker = object : BinderTransactionInvoker {
                override fun transactSetDisplayMode(
                    binder: IBinder,
                    descriptor: String,
                    transactionCode: Int,
                    packageName: String,
                    modeValue: Int,
                ): MeinkApplyResult {
                    recordedInvocations += listOf(binder, descriptor, transactionCode, packageName, modeValue)
                    if (throwNext) {
                        throwNext = false
                        throw RuntimeException("binder died")
                    }
                    if (failNext) {
                        failNext = false
                        return MeinkApplyResult.Failed("transact returned false")
                    }
                    return MeinkApplyResult.Applied
                }
            },
        )

        // First two calls reuse cached binder1
        assertEquals(MeinkApplyResult.Applied, transport.setDisplayMode("com.epod.reader", 4))
        assertEquals(MeinkApplyResult.Applied, transport.setDisplayMode("com.epod.reader", 1))
        assertEquals(1, lookupCount)
        assertEquals(
            listOf<Any>(binder1, "android.meink.IMeinkService", 5, "com.epod.reader", 4),
            recordedInvocations[0],
        )
        assertEquals(
            listOf<Any>(binder1, "android.meink.IMeinkService", 5, "com.epod.reader", 1),
            recordedInvocations[1],
        )

        // Binder reports dead -> re-resolves binder2
        binder1.alive = false
        assertEquals(MeinkApplyResult.Applied, transport.setDisplayMode("com.epod.reader", 4))
        assertEquals(2, lookupCount)
        assertEquals(binder2, recordedInvocations[2][0])

        // Exception clears cached binder -> next call re-resolves
        throwNext = true
        val thrownResult = transport.setDisplayMode("com.epod.reader", 4)
        assertTrue(thrownResult is MeinkApplyResult.Failed)
        assertEquals(MeinkApplyResult.Applied, transport.setDisplayMode("com.epod.reader", 4))
        assertEquals(3, lookupCount)

        // Failed result clears cached binder -> next call re-resolves
        failNext = true
        assertEquals(MeinkApplyResult.Failed("transact returned false"), transport.setDisplayMode("com.epod.reader", 4))
        assertEquals(MeinkApplyResult.Applied, transport.setDisplayMode("com.epod.reader", 4))
        assertEquals(4, lookupCount)
    }

    @Test
    fun `ReflectionMeinkServiceTransport handles unsupported device and missing or dead lookup`() {
        var lookupCalled = false
        val unsupported = ReflectionMeinkServiceTransport(
            deviceDetector = { false },
            binderLookup = {
                lookupCalled = true
                FakeIBinder()
            },
        )
        assertEquals(MeinkApplyResult.UnsupportedDevice, unsupported.setDisplayMode("com.epod.reader", 4))
        assertFalse(lookupCalled)

        val missing = ReflectionMeinkServiceTransport(
            deviceDetector = { true },
            binderLookup = { null },
        )
        assertEquals(MeinkApplyResult.ServiceUnavailable, missing.setDisplayMode("com.epod.reader", 4))

        val deadLookup = ReflectionMeinkServiceTransport(
            deviceDetector = { true },
            binderLookup = { FakeIBinder(alive = false) },
        )
        assertEquals(MeinkApplyResult.ServiceUnavailable, deadLookup.setDisplayMode("com.epod.reader", 4))

        // Real Binder() on JVM unit test with isReturnDefaultValues=true returns null from Parcel.obtain() without throwing
        val nullParcelTransport = ReflectionMeinkServiceTransport(
            deviceDetector = { true },
            binderLookup = { FakeIBinder(alive = true) },
        )
        val result = nullParcelTransport.setDisplayMode("com.epod.reader", 4)
        assertTrue(result is MeinkApplyResult.Failed || result == MeinkApplyResult.Applied)
    }
}
