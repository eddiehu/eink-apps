package com.epod.eink.system

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.epod.eink.security.EphemeralMemorySharedPreferences
import java.io.FileDescriptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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

        override fun setDisplayMode(
            packageName: String,
            modeValue: Int,
            forceAttempt: Boolean,
        ): MeinkApplyResult {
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
        coordinator.setPreferredMode(MuditaDisplayMode.SPEED)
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
    fun `onResume schedules immediate and 150ms delayed default CLEAR apply with package name`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        assertEquals("Mudita Meink: Clear (mode 3) · pending", coordinator.diagnosticsSummaryFlow.value)

        coordinator.onResume()
        assertEquals(listOf(0L, 150L), scheduler.tasks.map { it.delayMs })

        scheduler.runPendingAtOrBelow(0L)
        assertEquals(listOf(RecordedCall("com.epod.reader", MuditaDisplayMode.CLEAR.modeValue)), transport.calls)
        assertEquals("Mudita Meink: Clear (mode 3) · active", coordinator.diagnosticsSummaryFlow.value)

        scheduler.runAllPending()
        assertEquals(
            listOf(
                RecordedCall("com.epod.reader", MuditaDisplayMode.CLEAR.modeValue),
                RecordedCall("com.epod.reader", MuditaDisplayMode.CLEAR.modeValue),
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
                RecordedCall("com.epod.podcasts", MuditaDisplayMode.CLEAR.modeValue),
                RecordedCall("com.epod.podcasts", MuditaDisplayMode.CLEAR.modeValue),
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
    fun `setImeVisible switches between CONTRAST and CLEAR and overrides pending resume delayed task`() {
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

        // Closing IME restores CLEAR
        coordinator.setImeVisible(false)
        scheduler.runAllPending()
        assertEquals(MuditaDisplayMode.CLEAR.modeValue, transport.calls.last().modeValue)
        assertEquals("Mudita Meink: Clear (mode 3) · active", coordinator.diagnosticsSummaryFlow.value)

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

        // Enabling while resumed immediately applies CLEAR
        coordinator.setEnabled(true)
        scheduler.runAllPending()
        assertEquals(listOf(RecordedCall("com.epod.podcasts", MuditaDisplayMode.CLEAR.modeValue)), transport.calls)
        assertEquals("Mudita Meink: Clear (mode 3) · active", coordinator.diagnosticsSummaryFlow.value)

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

    @Test
    fun `MuditaDisplayMode storage key, mode value, prefs persistence, and picker labels`() {
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.DEFAULT)
        assertEquals(MuditaDisplayMode.QUALITY, MuditaDisplayMode.READER_DEFAULT)
        assertEquals(MuditaDisplayMode.QUALITY, MuditaDisplayMode.HIGHEST_QUALITY)

        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromStorageKey(null))
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromStorageKey(""))
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromStorageKey("   "))
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromStorageKey("unknown"))
        assertEquals(
            MuditaDisplayMode.QUALITY,
            MuditaDisplayMode.fromStorageKey(null, default = MuditaDisplayMode.READER_DEFAULT),
        )
        assertEquals(
            MuditaDisplayMode.QUALITY,
            MuditaDisplayMode.fromStorageKey("unknown", default = MuditaDisplayMode.READER_DEFAULT),
        )

        assertEquals(MuditaDisplayMode.AUTO, MuditaDisplayMode.fromStorageKey(" auto "))
        assertEquals(MuditaDisplayMode.CONTRAST, MuditaDisplayMode.fromStorageKey("Contrast"))
        assertEquals(MuditaDisplayMode.SPEED, MuditaDisplayMode.fromStorageKey("SPEED"))
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromStorageKey("clear"))
        assertEquals(MuditaDisplayMode.QUALITY, MuditaDisplayMode.fromStorageKey("quality"))

        assertEquals(MuditaDisplayMode.AUTO, MuditaDisplayMode.fromStorageKey("0"))
        assertEquals(MuditaDisplayMode.CONTRAST, MuditaDisplayMode.fromStorageKey("1"))
        assertEquals(MuditaDisplayMode.SPEED, MuditaDisplayMode.fromStorageKey(" 2 "))
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromStorageKey("3"))
        assertEquals(MuditaDisplayMode.QUALITY, MuditaDisplayMode.fromStorageKey("4"))

        for (mode in MuditaDisplayMode.entries) {
            assertEquals(mode, MuditaDisplayMode.fromModeValue(mode.modeValue))
        }
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromModeValue(-1))
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.fromModeValue(99))
        assertEquals(
            MuditaDisplayMode.QUALITY,
            MuditaDisplayMode.fromModeValue(-1, default = MuditaDisplayMode.READER_DEFAULT),
        )

        assertEquals("0 \u00B7 Auto", MuditaDisplayMode.AUTO.pickerLabel)
        assertEquals("1 \u00B7 Contrast", MuditaDisplayMode.CONTRAST.pickerLabel)
        assertEquals("2 \u00B7 Speed", MuditaDisplayMode.SPEED.pickerLabel)
        assertEquals("3 \u00B7 Clear", MuditaDisplayMode.CLEAR.pickerLabel)
        assertEquals("4 \u00B7 Quality", MuditaDisplayMode.QUALITY.pickerLabel)

        val prefs = EphemeralMemorySharedPreferences()
        assertEquals(MuditaDisplayMode.CLEAR, MuditaDisplayMode.readFromPrefs(prefs))
        assertEquals(
            MuditaDisplayMode.QUALITY,
            MuditaDisplayMode.readFromPrefs(
                prefs = prefs,
                key = MuditaDisplayMode.READER_PREF_KEY,
                default = MuditaDisplayMode.READER_DEFAULT,
            ),
        )
        for (mode in MuditaDisplayMode.entries) {
            MuditaDisplayMode.writeToPrefs(prefs, mode)
            assertEquals(mode, MuditaDisplayMode.readFromPrefs(prefs))
        }
        MuditaDisplayMode.writeToPrefs(prefs, MuditaDisplayMode.SPEED)
        MuditaDisplayMode.writeToPrefs(prefs, MuditaDisplayMode.AUTO, key = MuditaDisplayMode.READER_PREF_KEY)
        assertEquals(MuditaDisplayMode.SPEED, MuditaDisplayMode.readFromPrefs(prefs))
        assertEquals(
            MuditaDisplayMode.AUTO,
            MuditaDisplayMode.readFromPrefs(
                prefs = prefs,
                key = MuditaDisplayMode.READER_PREF_KEY,
                default = MuditaDisplayMode.READER_DEFAULT,
            ),
        )
    }

    @Test
    fun `setPreferredMode applies immediately when resumed, skips redundant or ineligible calls, and preserves choice on re-enable`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        coordinator.onResume()
        scheduler.runAllPending()
        assertEquals(2, transport.calls.size)
        assertEquals(MuditaDisplayMode.CLEAR.modeValue, transport.calls.last().modeValue)

        // Redundant preferredMode is a no-op
        val taskCountBeforeRedundant = scheduler.tasks.size
        coordinator.setPreferredMode(MuditaDisplayMode.CLEAR)
        assertEquals(taskCountBeforeRedundant, scheduler.tasks.size)

        // Live switch while resumed updates pending -> active immediately
        coordinator.setPreferredMode(MuditaDisplayMode.SPEED)
        assertEquals("Mudita Meink: Speed (mode 2) · pending", coordinator.diagnosticsSummaryFlow.value)
        assertEquals(1, scheduler.pendingTasks().size)
        assertEquals(0L, scheduler.pendingTasks().single().delayMs)
        scheduler.runAllPending()
        assertEquals(MuditaDisplayMode.SPEED.modeValue, transport.calls.last().modeValue)
        assertEquals("Mudita Meink: Speed (mode 2) · active", coordinator.diagnosticsSummaryFlow.value)

        // Switching while paused updates pending diagnostics without scheduling IPC until resume
        coordinator.onPause()
        val taskCountWhilePaused = scheduler.tasks.size
        coordinator.setPreferredMode(MuditaDisplayMode.QUALITY)
        assertEquals(taskCountWhilePaused, scheduler.tasks.size)
        assertEquals("Mudita Meink: Quality (mode 4) · pending", coordinator.diagnosticsSummaryFlow.value)

        coordinator.onResume()
        scheduler.runAllPending()
        assertEquals(MuditaDisplayMode.QUALITY.modeValue, transport.calls.last().modeValue)
        assertEquals("Mudita Meink: Quality (mode 4) · active", coordinator.diagnosticsSummaryFlow.value)

        // Switching while disabled keeps off diagnostics and zero scheduled tasks, then applies on re-enable
        coordinator.setEnabled(false)
        assertEquals("Mudita Meink: off (Non E-Ink mode)", coordinator.diagnosticsSummaryFlow.value)
        val taskCountWhileDisabled = scheduler.tasks.size
        coordinator.setPreferredMode(MuditaDisplayMode.AUTO)
        assertEquals(taskCountWhileDisabled, scheduler.tasks.size)
        assertEquals("Mudita Meink: off (Non E-Ink mode)", coordinator.diagnosticsSummaryFlow.value)

        coordinator.setEnabled(true)
        assertEquals("Mudita Meink: Auto (mode 0) · pending", coordinator.diagnosticsSummaryFlow.value)
        scheduler.runAllPending()
        assertEquals(MuditaDisplayMode.AUTO.modeValue, transport.calls.last().modeValue)
        assertEquals("Mudita Meink: Auto (mode 0) · active", coordinator.diagnosticsSummaryFlow.value)
    }

    @Test
    fun `IME drops QUALITY and CLEAR to CONTRAST while keeping AUTO, CONTRAST, and SPEED active`() {
        // QUALITY and CLEAR drop to CONTRAST during IME and restore on close
        for (mode in listOf(MuditaDisplayMode.QUALITY, MuditaDisplayMode.CLEAR)) {
            val transport = FakeMeinkServiceTransport(supported = true)
            val scheduler = FakeDisplayModeScheduler()
            val coordinator = MuditaDisplayModeCoordinator(
                packageName = "com.epod.reader",
                transport = transport,
                scheduler = scheduler,
                isScreenInteractiveProvider = { true },
                preferredMode = mode,
            )
            coordinator.onResume()
            scheduler.runAllPending()
            assertEquals(mode.modeValue, transport.calls.last().modeValue)

            coordinator.setImeVisible(true)
            scheduler.runAllPending()
            assertEquals(MuditaDisplayMode.CONTRAST.modeValue, transport.calls.last().modeValue)
            assertEquals("Mudita Meink: Contrast (mode 1) · active", coordinator.diagnosticsSummaryFlow.value)

            coordinator.setImeVisible(false)
            scheduler.runAllPending()
            assertEquals(mode.modeValue, transport.calls.last().modeValue)
            assertEquals(
                "Mudita Meink: ${mode.label} (mode ${mode.modeValue}) · active",
                coordinator.diagnosticsSummaryFlow.value,
            )
        }

        // AUTO, CONTRAST, and SPEED stay active with zero extra IPC when IME toggles
        for (mode in listOf(MuditaDisplayMode.AUTO, MuditaDisplayMode.CONTRAST, MuditaDisplayMode.SPEED)) {
            val transport = FakeMeinkServiceTransport(supported = true)
            val scheduler = FakeDisplayModeScheduler()
            val coordinator = MuditaDisplayModeCoordinator(
                packageName = "com.epod.reader",
                transport = transport,
                scheduler = scheduler,
                isScreenInteractiveProvider = { true },
                preferredMode = mode,
            )
            coordinator.onResume()
            scheduler.runAllPending()
            val taskCountBeforeIme = scheduler.tasks.size
            val callCountBeforeIme = transport.calls.size

            coordinator.setImeVisible(true)
            coordinator.setImeVisible(false)
            assertEquals(taskCountBeforeIme, scheduler.tasks.size)
            assertEquals(callCountBeforeIme, transport.calls.size)
            assertEquals(mode.modeValue, transport.calls.last().modeValue)
        }
    }

    @Test
    fun `stale in-flight apply result does not overwrite diagnostics after preferredMode changes`() {
        val scheduler = FakeDisplayModeScheduler()
        lateinit var coordinator: MuditaDisplayModeCoordinator
        var switchedMidFlight = false
        val recordedCalls = mutableListOf<RecordedCall>()
        val transport = object : MeinkServiceTransport {
            override fun isSupportedDevice(): Boolean = true

            override fun setDisplayMode(
                packageName: String,
                modeValue: Int,
                forceAttempt: Boolean,
            ): MeinkApplyResult {
                recordedCalls += RecordedCall(packageName, modeValue)
                if (!switchedMidFlight && modeValue == MuditaDisplayMode.CLEAR.modeValue) {
                    switchedMidFlight = true
                    coordinator.setPreferredMode(MuditaDisplayMode.SPEED)
                }
                return MeinkApplyResult.Applied
            }
        }
        coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
        )

        coordinator.onResume()
        // Run only the immediate CLEAR task; mid-flight it switches to SPEED and schedules SPEED
        scheduler.tasks.first().runIfActive()
        assertTrue(switchedMidFlight)
        assertEquals("Mudita Meink: Speed (mode 2) · pending", coordinator.diagnosticsSummaryFlow.value)

        // Running remaining tasks applies SPEED and leaves active diagnostics on SPEED
        scheduler.runAllPending()
        assertEquals(MuditaDisplayMode.SPEED.modeValue, recordedCalls.last().modeValue)
        assertEquals("Mudita Meink: Speed (mode 2) · active", coordinator.diagnosticsSummaryFlow.value)
    }

    @Test
    fun `non-Mudita device toggling Kompakt mode ON after onResume immediately applies and OFF clears diagnostics`() {
        val transport = FakeMeinkServiceTransport(supported = false)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
            initialKompaktModeEnabled = false,
        )

        coordinator.onResume()
        assertTrue(scheduler.tasks.isEmpty())
        assertTrue(transport.calls.isEmpty())
        assertNull(coordinator.diagnosticsSummaryFlow.value)

        // Enabling Kompakt mode while already resumed/focused/interactive immediately schedules apply
        coordinator.setKompaktModeEnabled(true)
        assertEquals("Mudita Meink: Clear (mode 3) · pending", coordinator.diagnosticsSummaryFlow.value)
        assertEquals(1, scheduler.pendingTasks().size)
        scheduler.runAllPending()
        assertEquals(listOf(RecordedCall("com.epod.reader", MuditaDisplayMode.CLEAR.modeValue)), transport.calls)
        assertEquals("Mudita Meink: Clear (mode 3) · active", coordinator.diagnosticsSummaryFlow.value)

        // Disabling Kompakt mode cancels pending tasks and clears diagnostics to null
        coordinator.setPreferredMode(MuditaDisplayMode.QUALITY)
        assertEquals(1, scheduler.pendingTasks().size)
        coordinator.setKompaktModeEnabled(false)
        assertTrue(scheduler.pendingTasks().isEmpty())
        assertNull(coordinator.diagnosticsSummaryFlow.value)
        scheduler.runAllPending()
        assertEquals(1, transport.calls.size)
    }

    @Test
    fun `Mudita device toggling Kompakt mode OFF suppresses IPC and toggling back ON reapplies`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.podcasts",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
            initialKompaktModeEnabled = true,
        )

        coordinator.onResume()
        scheduler.runAllPending()
        assertEquals(2, transport.calls.size)
        assertEquals("Mudita Meink: Clear (mode 3) · active", coordinator.diagnosticsSummaryFlow.value)

        coordinator.setKompaktModeEnabled(false)
        assertNull(coordinator.diagnosticsSummaryFlow.value)
        val callsWhenDisabled = transport.calls.size
        val tasksWhenDisabled = scheduler.tasks.size

        // Lifecycle / mode changes while Kompakt mode is OFF emit no scheduling and no diagnostics
        coordinator.setPreferredMode(MuditaDisplayMode.SPEED)
        coordinator.onConfigurationChanged()
        assertEquals(tasksWhenDisabled, scheduler.tasks.size)
        assertEquals(callsWhenDisabled, transport.calls.size)
        assertNull(coordinator.diagnosticsSummaryFlow.value)

        // Toggling back ON reapplies the updated preferred mode
        coordinator.setKompaktModeEnabled(true)
        assertEquals("Mudita Meink: Speed (mode 2) · pending", coordinator.diagnosticsSummaryFlow.value)
        scheduler.runAllPending()
        assertEquals(MuditaDisplayMode.SPEED.modeValue, transport.calls.last().modeValue)
        assertEquals("Mudita Meink: Speed (mode 2) · active", coordinator.diagnosticsSummaryFlow.value)
    }

    @Test
    fun `toggling Kompakt mode ON in Non E-Ink mode shows disabled diagnostics without IPC`() {
        val transport = FakeMeinkServiceTransport(supported = false)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
            initialEnabled = false,
            initialKompaktModeEnabled = false,
        )

        coordinator.onResume()
        coordinator.setKompaktModeEnabled(true)
        assertEquals("Mudita Meink: off (Non E-Ink mode)", coordinator.diagnosticsSummaryFlow.value)
        assertTrue(scheduler.tasks.isEmpty())
        assertTrue(transport.calls.isEmpty())
    }

    @Test
    fun `ReflectionMeinkServiceTransport forceAttempt bypasses device check`() {
        var lookupCount = 0
        val binder = FakeIBinder(alive = true)
        val transport = ReflectionMeinkServiceTransport(
            deviceDetector = { false },
            binderLookup = {
                lookupCount++
                binder
            },
            transactionInvoker = object : BinderTransactionInvoker {
                override fun transactSetDisplayMode(
                    binder: IBinder,
                    descriptor: String,
                    transactionCode: Int,
                    packageName: String,
                    modeValue: Int,
                ): MeinkApplyResult = MeinkApplyResult.Applied
            },
        )

        assertEquals(MeinkApplyResult.UnsupportedDevice, transport.setDisplayMode("com.epod.reader", 3))
        assertEquals(0, lookupCount)

        assertEquals(
            MeinkApplyResult.Applied,
            transport.setDisplayMode("com.epod.reader", 3, forceAttempt = true),
        )
        assertEquals(1, lookupCount)
    }

    @Test
    fun `isSlowerThanSpeed identifies CLEAR and QUALITY only`() {
        assertFalse(MuditaDisplayMode.AUTO.isSlowerThanSpeed)
        assertFalse(MuditaDisplayMode.CONTRAST.isSlowerThanSpeed)
        assertFalse(MuditaDisplayMode.SPEED.isSlowerThanSpeed)
        assertTrue(MuditaDisplayMode.CLEAR.isSlowerThanSpeed)
        assertTrue(MuditaDisplayMode.QUALITY.isSlowerThanSpeed)
    }

    @Test
    fun `setPreferredMode callback fires after transport apply when active and immediately when ineligible or unchanged`() {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
            preferredMode = MuditaDisplayMode.QUALITY,
        )

        // While paused, callback fires immediately without waiting for resume
        var pausedCalls = 0
        coordinator.setPreferredMode(MuditaDisplayMode.SPEED) { pausedCalls++ }
        assertEquals(1, pausedCalls)
        assertTrue(scheduler.tasks.isEmpty())

        // Reset back to QUALITY while resumed
        coordinator.onResume()
        scheduler.runAllPending()
        coordinator.setPreferredMode(MuditaDisplayMode.QUALITY)
        scheduler.runAllPending()
        val callsBeforeSwitch = transport.calls.size

        // Active switch: callback must wait until transport.setDisplayMode finishes
        var activeCalls = 0
        var transportCallsAtCallback = -1
        coordinator.setPreferredMode(MuditaDisplayMode.SPEED) {
            activeCalls++
            transportCallsAtCallback = transport.calls.size
            // Re-entrant call inside callback must not deadlock
            coordinator.setPreferredMode(MuditaDisplayMode.SPEED)
        }
        assertEquals(0, activeCalls)
        assertEquals(callsBeforeSwitch, transport.calls.size)

        scheduler.runAllPending()
        assertEquals(1, activeCalls)
        assertEquals(callsBeforeSwitch + 1, transportCallsAtCallback)
        assertEquals(MuditaDisplayMode.SPEED.modeValue, transport.calls.last().modeValue)

        // Mode already applied and idle: callback fires immediately
        var unchangedCalls = 0
        coordinator.setPreferredMode(MuditaDisplayMode.SPEED) { unchangedCalls++ }
        assertEquals(1, unchangedCalls)

        // Non-E-Ink disabled: callback fires immediately
        coordinator.setEnabled(false)
        var disabledCalls = 0
        coordinator.setPreferredMode(MuditaDisplayMode.CLEAR) { disabledCalls++ }
        assertEquals(1, disabledCalls)

        // Kompakt mode disabled: callback fires immediately
        coordinator.setEnabled(true)
        scheduler.runAllPending()
        coordinator.setKompaktModeEnabled(false)
        var nonKompaktCalls = 0
        coordinator.setPreferredMode(MuditaDisplayMode.QUALITY) { nonKompaktCalls++ }
        assertEquals(1, nonKompaktCalls)

        // IME active where target stays CONTRAST across QUALITY -> CLEAR: callback fires immediately
        coordinator.setKompaktModeEnabled(true)
        scheduler.runAllPending()
        coordinator.setImeVisible(true)
        scheduler.runAllPending()
        var imeSameTargetCalls = 0
        coordinator.setPreferredMode(MuditaDisplayMode.CLEAR) { imeSameTargetCalls++ }
        assertEquals(1, imeSameTargetCalls)
    }

    @Test
    fun `setPreferredMode callback fires exactly once when cancelled by lifecycle, focus, disable, destroy, or superseding mode`() {
        val triggers: List<(MuditaDisplayModeCoordinator) -> Unit> = listOf(
            { it.onPause() },
            { it.onWindowFocusChanged(false) },
            { it.onScreenInteractiveChanged(false) },
            { it.setEnabled(false) },
            { it.setKompaktModeEnabled(false) },
            { it.onDestroy() },
            { it.setPreferredMode(MuditaDisplayMode.CLEAR) },
        )

        for (trigger in triggers) {
            val transport = FakeMeinkServiceTransport(supported = true)
            val scheduler = FakeDisplayModeScheduler()
            val coordinator = MuditaDisplayModeCoordinator(
                packageName = "com.epod.reader",
                transport = transport,
                scheduler = scheduler,
                isScreenInteractiveProvider = { true },
                preferredMode = MuditaDisplayMode.QUALITY,
            )
            coordinator.onResume()
            scheduler.runAllPending()

            val pendingTaskBefore = scheduler.tasks.size
            var callbackCount = 0
            coordinator.setPreferredMode(MuditaDisplayMode.SPEED) { callbackCount++ }
            assertEquals(0, callbackCount)
            val scheduledAction = scheduler.tasks[pendingTaskBefore].action

            trigger(coordinator)
            assertEquals(1, callbackCount)

            // Even if an already-dispatched worker runs stale action later, callback does not double-fire
            scheduledAction()
            scheduler.runAllPending()
            assertEquals(1, callbackCount)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `awaitPreferredMode on controller waits for same-frame pending immediate apply then resumes after transport`() = runTest {
        val transport = FakeMeinkServiceTransport(supported = true)
        val scheduler = FakeDisplayModeScheduler()
        val coordinator = MuditaDisplayModeCoordinator(
            packageName = "com.epod.reader",
            transport = transport,
            scheduler = scheduler,
            isScreenInteractiveProvider = { true },
            preferredMode = MuditaDisplayMode.QUALITY,
        )
        val controller = MuditaDisplayModeController(coordinator = coordinator, lifecycle = null)
        coordinator.onResume()
        scheduler.runAllPending()

        // Simulate BindMuditaDisplayMode firing first without a callback on the same frame
        controller.setPreferredMode(MuditaDisplayMode.SPEED)
        var resumed = false
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.awaitPreferredMode(MuditaDisplayMode.SPEED)
            resumed = true
        }
        // Must stay suspended while immediate SPEED task is still queued
        assertFalse(resumed)

        scheduler.runAllPending()
        assertTrue(resumed)
        assertEquals(MuditaDisplayMode.SPEED.modeValue, transport.calls.last().modeValue)
        job.cancel()

        // Subsequent await when already applied and idle resumes immediately
        var immediateResumed = false
        val job2 = launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.awaitPreferredMode(MuditaDisplayMode.SPEED)
            immediateResumed = true
        }
        assertTrue(immediateResumed)
        job2.cancel()
    }
}
