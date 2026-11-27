package com.epod.eink.system

import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.os.Bundle
import com.epod.eink.security.EphemeralMemorySharedPreferences
import java.lang.reflect.Field
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconManagerTest {

    private class FakeComponentStateOps(
        packageName: String = "com.epod.app",
        initialLightState: Int = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        initialDarkState: Int = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        extraStates: Map<String, Int> = emptyMap(),
        private val atomicError: Throwable? = null,
    ) : LauncherIconManager.ComponentStateOps {
        val states = mutableMapOf(
            "$packageName.LauncherIconLight" to initialLightState,
            "$packageName.LauncherIconDark" to initialDarkState,
        ).apply {
            putAll(extraStates)
        }
        val setCalls = mutableListOf<Triple<String, Int, Int>>()
        val atomicBatchCalls = mutableListOf<List<Triple<String, Int, Int>>>()

        override fun getComponentEnabledSetting(className: String): Int =
            states[className] ?: PackageManager.COMPONENT_ENABLED_STATE_DEFAULT

        override fun setComponentEnabledSetting(className: String, newState: Int, flags: Int) {
            states[className] = newState
            setCalls += Triple(className, newState, flags)
        }

        override fun setComponentEnabledSettingsAtomic(changes: List<Triple<String, Int, Int>>) {
            atomicError?.let { throw it }
            atomicBatchCalls += changes
            for ((className, newState, _) in changes) {
                states[className] = newState
            }
        }
    }

    @Test
    fun `default light state with darkIcon false is a no-op on API 31 and API 34`() {
        val ops31 = FakeComponentStateOps()
        LauncherIconManager.apply("com.epod.app", darkIcon = false, ops = ops31, sdkInt = 31)
        assertTrue(ops31.setCalls.isEmpty())
        assertTrue(ops31.atomicBatchCalls.isEmpty())

        val ops34 = FakeComponentStateOps()
        LauncherIconManager.apply("com.epod.app", darkIcon = false, ops = ops34, sdkInt = 34)
        assertTrue(ops34.setCalls.isEmpty())
        assertTrue(ops34.atomicBatchCalls.isEmpty())
    }

    @Test
    fun `already dark state with darkIcon true is a no-op on API 31 and API 34`() {
        val ops31 = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        )
        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops31, sdkInt = 31)
        assertTrue(ops31.setCalls.isEmpty())
        assertTrue(ops31.atomicBatchCalls.isEmpty())

        val ops34 = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        )
        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops34, sdkInt = 34)
        assertTrue(ops34.setCalls.isEmpty())
        assertTrue(ops34.atomicBatchCalls.isEmpty())
    }

    @Test
    fun `API 31 switching to dark enables dark alias before disabling light alias with DONT_KILL_APP`() {
        val ops = FakeComponentStateOps()

        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops, sdkInt = 31)

        assertTrue(ops.atomicBatchCalls.isEmpty())
        assertEquals(
            listOf(
                Triple(
                    "com.epod.app.LauncherIconDark",
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                ),
                Triple(
                    "com.epod.app.LauncherIconLight",
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                ),
            ),
            ops.setCalls,
        )
    }

    @Test
    fun `API 31 switching back to light enables light alias before disabling dark alias with DONT_KILL_APP`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        )

        LauncherIconManager.apply("com.epod.app", darkIcon = false, ops = ops, sdkInt = 31)

        assertTrue(ops.atomicBatchCalls.isEmpty())
        assertEquals(
            listOf(
                Triple(
                    "com.epod.app.LauncherIconLight",
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                ),
                Triple(
                    "com.epod.app.LauncherIconDark",
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                ),
            ),
            ops.setCalls,
        )
    }

    @Test
    fun `API 34 switching to dark uses single atomic batch disabling light then enabling dark`() {
        val ops = FakeComponentStateOps()

        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops, sdkInt = 34)

        assertTrue(ops.setCalls.isEmpty())
        assertEquals(
            listOf(
                listOf(
                    Triple(
                        "com.epod.app.LauncherIconLight",
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                    Triple(
                        "com.epod.app.LauncherIconDark",
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                ),
            ),
            ops.atomicBatchCalls,
        )
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconLight"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconDark"])
    }

    @Test
    fun `API 34 switching back to light uses single atomic batch disabling dark then enabling light`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        )

        LauncherIconManager.apply("com.epod.app", darkIcon = false, ops = ops, sdkInt = 34)

        assertTrue(ops.setCalls.isEmpty())
        assertEquals(
            listOf(
                listOf(
                    Triple(
                        "com.epod.app.LauncherIconDark",
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                    Triple(
                        "com.epod.app.LauncherIconLight",
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                ),
            ),
            ops.atomicBatchCalls,
        )
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconLight"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconDark"])
    }

    @Test
    fun `repairs inconsistent state when both aliases are enabled`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        )

        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops, sdkInt = 34)

        assertEquals(1, ops.atomicBatchCalls.size)
        val batch = ops.atomicBatchCalls.single()
        assertEquals(2, batch.size)
        assertEquals("com.epod.app.LauncherIconLight", batch.first().first)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, batch.first().second)
        assertEquals("com.epod.app.LauncherIconDark", batch.last().first)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, batch.last().second)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconLight"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconDark"])
    }

    @Test
    fun `repairs inconsistent state when both aliases are disabled`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        )

        LauncherIconManager.apply("com.epod.app", darkIcon = false, ops = ops, sdkInt = 31)

        assertEquals(
            listOf(
                Triple(
                    "com.epod.app.LauncherIconLight",
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                ),
            ),
            ops.setCalls,
        )
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconLight"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconDark"])
    }

    @Test
    fun `API 34 falls back to sequential enable-first swap if atomic call throws UnsupportedOperationException`() {
        val ops = FakeComponentStateOps(atomicError = UnsupportedOperationException("non-standard ROM"))

        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops, sdkInt = 34)

        assertTrue(ops.atomicBatchCalls.isEmpty())
        assertEquals(
            listOf(
                Triple(
                    "com.epod.app.LauncherIconDark",
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                ),
                Triple(
                    "com.epod.app.LauncherIconLight",
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                ),
            ),
            ops.setCalls,
        )
    }

    @Test
    fun `LauncherIconStyle parses storage keys and migrates legacy dark_app_icon boolean`() {
        assertEquals(LauncherIconStyle.WHITE, LauncherIconStyle.fromStorageKey(null))
        assertEquals(LauncherIconStyle.WHITE, LauncherIconStyle.fromStorageKey("invalid"))
        assertEquals(LauncherIconStyle.WHITE, LauncherIconStyle.fromStorageKey(" white "))
        assertEquals(LauncherIconStyle.LIGHT, LauncherIconStyle.fromStorageKey("light"))
        assertEquals(LauncherIconStyle.LIGHT, LauncherIconStyle.fromStorageKey("LIGHT_GRAY"))
        assertEquals(LauncherIconStyle.SEPIA, LauncherIconStyle.fromStorageKey("sepia"))
        assertEquals(LauncherIconStyle.BLACK, LauncherIconStyle.fromStorageKey("black"))
        assertEquals(LauncherIconStyle.DARK, LauncherIconStyle.fromStorageKey("dark"))
        assertEquals(LauncherIconStyle.DARK, LauncherIconStyle.fromStorageKey("dark_gray"))
        assertEquals(LauncherIconStyle.NAVY, LauncherIconStyle.fromStorageKey(" NAVY "))
        assertEquals(LauncherIconStyle.ORANGE, LauncherIconStyle.fromStorageKey("orange"))
        assertEquals(LauncherIconStyle.RED, LauncherIconStyle.fromStorageKey(" RED "))
        assertEquals(LauncherIconStyle.YELLOW, LauncherIconStyle.fromStorageKey(" yellow "))
        assertEquals(LauncherIconStyle.GREEN, LauncherIconStyle.fromStorageKey("GREEN"))
        assertEquals(LauncherIconStyle.BLUE, LauncherIconStyle.fromStorageKey("blue"))
        assertEquals(11, LauncherIconStyle.entries.size)
        assertEquals(".LauncherIconOrange", LauncherIconStyle.ORANGE.aliasClassSuffix)
        assertEquals(".LauncherIconRed", LauncherIconStyle.RED.aliasClassSuffix)
        assertEquals(".LauncherIconYellow", LauncherIconStyle.YELLOW.aliasClassSuffix)
        assertEquals(".LauncherIconGreen", LauncherIconStyle.GREEN.aliasClassSuffix)
        assertEquals(".LauncherIconBlue", LauncherIconStyle.BLUE.aliasClassSuffix)

        val fresh = EphemeralMemorySharedPreferences()
        assertEquals(LauncherIconStyle.WHITE, LauncherIconStyle.readFromPrefs(fresh))

        val legacyTrue = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(LauncherIconStyle.LEGACY_BOOL_PREF_KEY, true).commit()
        }
        assertEquals(LauncherIconStyle.BLACK, LauncherIconStyle.readFromPrefs(legacyTrue))

        val legacyFalse = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(LauncherIconStyle.LEGACY_BOOL_PREF_KEY, false).commit()
        }
        assertEquals(LauncherIconStyle.WHITE, LauncherIconStyle.readFromPrefs(legacyFalse))

        LauncherIconStyle.writeToPrefs(legacyTrue, LauncherIconStyle.ORANGE)
        assertFalse(legacyTrue.contains(LauncherIconStyle.LEGACY_BOOL_PREF_KEY))
        assertEquals("orange", legacyTrue.getString(LauncherIconStyle.DEFAULT_PREF_KEY, null))
        assertEquals(LauncherIconStyle.ORANGE, LauncherIconStyle.readFromPrefs(legacyTrue))
    }

    @Test
    fun `multi-style switching works across all 11 styles on API 31 and API 34`() {
        for (target in LauncherIconStyle.entries) {
            if (target == LauncherIconStyle.WHITE) continue
            val ops34 = FakeComponentStateOps()
            LauncherIconManager.apply("com.epod.app", target, ops = ops34, sdkInt = 34)
            assertEquals(1, ops34.atomicBatchCalls.size)
            assertEquals(
                listOf(
                    Triple(
                        "com.epod.app.LauncherIconLight",
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                    Triple(
                        "com.epod.app${target.aliasClassSuffix}",
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                ),
                ops34.atomicBatchCalls.single(),
            )
            // Re-applying same active style is a no-op
            LauncherIconManager.apply("com.epod.app", target, ops = ops34, sdkInt = 34)
            assertEquals(1, ops34.atomicBatchCalls.size)

            val ops31 = FakeComponentStateOps()
            LauncherIconManager.apply("com.epod.app", target, ops = ops31, sdkInt = 31)
            assertEquals(
                listOf(
                    Triple(
                        "com.epod.app${target.aliasClassSuffix}",
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                    Triple(
                        "com.epod.app.LauncherIconLight",
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                ),
                ops31.setCalls,
            )
            LauncherIconManager.apply("com.epod.app", target, ops = ops31, sdkInt = 31)
            assertEquals(2, ops31.setCalls.size)
        }
    }

    @Test
    fun `switching between non-default styles disables active alias and repairs multiple enabled aliases`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            extraStates = mapOf(
                "com.epod.app.LauncherIconSepia" to PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                "com.epod.app.LauncherIconNavy" to PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            ),
        )

        LauncherIconManager.apply("com.epod.app", LauncherIconStyle.DARK, ops = ops, sdkInt = 31)

        assertEquals("com.epod.app.LauncherIconDarkGray", ops.setCalls.first().first)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.setCalls.first().second)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconSepia"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconNavy"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconDarkGray"])
    }

    @Test
    fun `switching between non-default styles on API 34 puts disabled aliases first and target enabled last`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            extraStates = mapOf(
                "com.epod.app.LauncherIconSepia" to PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                "com.epod.app.LauncherIconNavy" to PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            ),
        )

        LauncherIconManager.apply("com.epod.app", LauncherIconStyle.DARK, ops = ops, sdkInt = 34)

        assertTrue(ops.setCalls.isEmpty())
        assertEquals(
            listOf(
                listOf(
                    Triple(
                        "com.epod.app.LauncherIconSepia",
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                    Triple(
                        "com.epod.app.LauncherIconNavy",
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                    Triple(
                        "com.epod.app.LauncherIconDarkGray",
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                ),
            ),
            ops.atomicBatchCalls,
        )
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconSepia"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ops.states["com.epod.app.LauncherIconNavy"])
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconDarkGray"])
    }

    private class ManualQueueExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            queue.addLast(command)
        }

        fun runAll(): Int {
            var count = 0
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
                count++
            }
            return count
        }
    }

    @Test
    fun `deferred coordinator coalesces rapid foreground style changes into one atomic swap on stop`() {
        val ops = FakeComponentStateOps()
        val executor = ManualQueueExecutor()
        val coordinator = DeferredLauncherIconCoordinator(executor) { style ->
            LauncherIconManager.apply("com.epod.app", style, ops = ops, sdkInt = 34)
        }
        val activity = Any()

        coordinator.onHostInstalled()
        coordinator.onActivityStarted(activity)

        coordinator.scheduleApply(LauncherIconStyle.LIGHT)
        coordinator.scheduleApply(LauncherIconStyle.SEPIA)
        coordinator.scheduleApply(LauncherIconStyle.NAVY)

        assertEquals(0, executor.runAll())
        assertTrue(ops.atomicBatchCalls.isEmpty())
        assertTrue(ops.setCalls.isEmpty())

        coordinator.onActivityStopped(activity, isChangingConfigurations = false)
        assertEquals(1, executor.runAll())
        assertEquals(1, ops.atomicBatchCalls.size)
        assertEquals(
            listOf(
                Triple(
                    "com.epod.app.LauncherIconLight",
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                ),
                Triple(
                    "com.epod.app.LauncherIconNavy",
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                ),
            ),
            ops.atomicBatchCalls.single(),
        )
    }

    @Test
    fun `deferred coordinator makes foreground round-trip back to active style a no-op`() {
        val ops = FakeComponentStateOps()
        val executor = ManualQueueExecutor()
        val coordinator = DeferredLauncherIconCoordinator(executor) { style ->
            LauncherIconManager.apply("com.epod.app", style, ops = ops, sdkInt = 34)
        }
        val activity = Any()

        coordinator.onHostInstalled()
        coordinator.onActivityStarted(activity)
        coordinator.scheduleApply(LauncherIconStyle.NAVY)
        coordinator.scheduleApply(LauncherIconStyle.WHITE)
        assertEquals(0, executor.runAll())

        coordinator.onActivityStopped(activity, isChangingConfigurations = false)
        assertEquals(1, executor.runAll())
        assertTrue(ops.atomicBatchCalls.isEmpty())
        assertTrue(ops.setCalls.isEmpty())
    }

    @Test
    fun `deferred coordinator ignores configuration changes and waits until final activity stops`() {
        val ops = FakeComponentStateOps()
        val executor = ManualQueueExecutor()
        val coordinator = DeferredLauncherIconCoordinator(executor) { style ->
            LauncherIconManager.apply("com.epod.app", style, ops = ops, sdkInt = 34)
        }
        val act1 = Any()
        val act2 = Any()

        coordinator.onHostInstalled()
        coordinator.onActivityStarted(act1)
        coordinator.scheduleApply(LauncherIconStyle.SEPIA)

        // Rotation stops act1 with isChangingConfigurations=true and starts act2 -> must not flush yet
        coordinator.onActivityStopped(act1, isChangingConfigurations = true)
        assertEquals(0, executor.runAll())
        assertTrue(ops.atomicBatchCalls.isEmpty())

        coordinator.onActivityStarted(act2)
        // Second activity in foreground keeps pending change deferred
        coordinator.onActivityStopped(act1, isChangingConfigurations = false)
        assertEquals(0, executor.runAll())

        // Backgrounding last activity triggers single flush
        coordinator.onActivityStopped(act2, isChangingConfigurations = false)
        assertEquals(1, executor.runAll())
        assertEquals(1, ops.atomicBatchCalls.size)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconSepia"])
    }

    @Test
    fun `deferred coordinator consumePendingOrDefault clears pending state and returns fallback otherwise`() {
        val ops = FakeComponentStateOps()
        val executor = ManualQueueExecutor()
        val coordinator = DeferredLauncherIconCoordinator(executor) { style ->
            LauncherIconManager.apply("com.epod.app", style, ops = ops, sdkInt = 34)
        }
        val activity = Any()

        assertEquals(LauncherIconStyle.DARK, coordinator.consumePendingOrDefault(LauncherIconStyle.DARK))

        coordinator.onHostInstalled()
        coordinator.onActivityStarted(activity)
        coordinator.scheduleApply(LauncherIconStyle.LIGHT)

        assertEquals(LauncherIconStyle.LIGHT, coordinator.consumePendingOrDefault(LauncherIconStyle.WHITE))
        assertEquals(LauncherIconStyle.WHITE, coordinator.consumePendingOrDefault(LauncherIconStyle.WHITE))

        // Stopping after startup consumed the pending style does not schedule a redundant flush
        coordinator.onActivityStopped(activity, isChangingConfigurations = false)
        assertEquals(0, executor.runAll())

        // Background scheduleApply after host install flushes immediately via executor
        coordinator.scheduleApply(LauncherIconStyle.BLACK)
        assertEquals(1, executor.runAll())
        assertEquals(1, ops.atomicBatchCalls.size)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconDark"])
    }

    @Test
    fun `deferred coordinator skips queued drain if activity restarts before executor runs`() {
        val ops = FakeComponentStateOps()
        val executor = ManualQueueExecutor()
        val coordinator = DeferredLauncherIconCoordinator(executor) { style ->
            LauncherIconManager.apply("com.epod.app", style, ops = ops, sdkInt = 34)
        }
        val activity = Any()

        coordinator.onHostInstalled()
        coordinator.onActivityStarted(activity)
        coordinator.scheduleApply(LauncherIconStyle.NAVY)
        coordinator.onActivityStopped(activity, isChangingConfigurations = false)

        // Activity re-enters foreground before executor drains the queued runnable
        coordinator.onActivityStarted(activity)
        assertEquals(1, executor.runAll())
        assertTrue(ops.atomicBatchCalls.isEmpty())

        // Stopping again flushes the still-pending style once
        coordinator.onActivityStopped(activity, isChangingConfigurations = false)
        assertEquals(1, executor.runAll())
        assertEquals(1, ops.atomicBatchCalls.size)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconNavy"])
    }

    @Test
    fun `deferred coordinator reconcileOnStartup defers while activity is started and applies on stop`() {
        val ops = FakeComponentStateOps()
        val executor = ManualQueueExecutor()
        val coordinator = DeferredLauncherIconCoordinator(executor) { style ->
            LauncherIconManager.apply("com.epod.app", style, ops = ops, sdkInt = 34)
        }
        val activity = Any()

        coordinator.onHostInstalled()
        coordinator.onActivityStarted(activity)

        // Startup reconciliation while activity is started must NOT call PackageManager synchronously
        coordinator.reconcileOnStartup(LauncherIconStyle.NAVY)
        assertEquals(0, executor.runAll())
        assertTrue(ops.atomicBatchCalls.isEmpty())
        assertTrue(ops.setCalls.isEmpty())

        // Stopping last activity flushes the deferred startup style cleanly
        coordinator.onActivityStopped(activity, isChangingConfigurations = false)
        assertEquals(1, executor.runAll())
        assertEquals(1, ops.atomicBatchCalls.size)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconNavy"])

        // When no activity is started, reconcileOnStartup applies storedStyle immediately
        coordinator.reconcileOnStartup(LauncherIconStyle.ORANGE)
        assertEquals(2, ops.atomicBatchCalls.size)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, ops.states["com.epod.app.LauncherIconOrange"])
    }

    @Test
    fun `scheduleApply before explicit install registers lifecycle callbacks and marks host installed`() {
        val registeredCallbacks = mutableListOf<Application.ActivityLifecycleCallbacks>()
        val fakeApp = object : Application() {
            override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) {
                registeredCallbacks += callback
            }
        }
        // Reset callbacksRegistered & coordinator via reflection to simulate process start prior to install()
        val callbacksField: Field = LauncherIconManager::class.java.getDeclaredField("callbacksRegistered").apply {
            isAccessible = true
        }
        val callbacksAtomic = callbacksField.get(LauncherIconManager) as AtomicBoolean
        val prevCallbacksFlag = callbacksAtomic.getAndSet(false)

        val coordField: Field = LauncherIconManager::class.java.getDeclaredField("coordinator").apply {
            isAccessible = true
        }
        val origCoord = coordField.get(LauncherIconManager) as DeferredLauncherIconCoordinator
        val installedFlagField = DeferredLauncherIconCoordinator::class.java.getDeclaredField("lifecycleInstalled").apply {
            isAccessible = true
        }
        val prevInstalledFlag = installedFlagField.getBoolean(origCoord)
        installedFlagField.setBoolean(origCoord, false)

        try {
            LauncherIconManager.scheduleApply(fakeApp, LauncherIconStyle.WHITE)
            assertEquals(1, registeredCallbacks.size)
            assertTrue(callbacksAtomic.get())
            assertTrue(installedFlagField.getBoolean(origCoord))
        } finally {
            callbacksAtomic.set(prevCallbacksFlag)
            installedFlagField.setBoolean(origCoord, prevInstalledFlag)
        }
    }

    @Test
    fun `PerformanceDiagnostics sampleSnapshot propagates coldStartMs and non-negative heap`() {
        val snapshot = PerformanceDiagnostics.sampleSnapshot(coldStartMs = 312L)
        assertEquals(312L, snapshot.coldStartMs)
        assertTrue(snapshot.totalPssMb >= 0f)
        assertTrue(snapshot.javaHeapUsedMb >= 0f)
        assertTrue(snapshot.cpuTimeMs >= 0L)
    }
}
