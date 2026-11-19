package com.epod.eink.system

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconManagerTest {

    private class FakeComponentStateOps(
        packageName: String = "com.epod.app",
        initialLightState: Int = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        initialDarkState: Int = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
    ) : LauncherIconManager.ComponentStateOps {
        val states = mutableMapOf(
            "$packageName.LauncherIconLight" to initialLightState,
            "$packageName.LauncherIconDark" to initialDarkState,
        )
        val setCalls = mutableListOf<Triple<String, Int, Int>>()

        override fun getComponentEnabledSetting(className: String): Int =
            states[className] ?: PackageManager.COMPONENT_ENABLED_STATE_DEFAULT

        override fun setComponentEnabledSetting(className: String, newState: Int, flags: Int) {
            states[className] = newState
            setCalls += Triple(className, newState, flags)
        }
    }

    @Test
    fun `default light state with darkIcon false is a no-op`() {
        val ops = FakeComponentStateOps()

        LauncherIconManager.apply("com.epod.app", darkIcon = false, ops = ops)

        assertTrue(ops.setCalls.isEmpty())
    }

    @Test
    fun `switching to dark enables dark alias before disabling light alias with DONT_KILL_APP`() {
        val ops = FakeComponentStateOps()

        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops)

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
    fun `already dark state with darkIcon true is a no-op`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        )

        LauncherIconManager.apply("com.epod.app", darkIcon = true, ops = ops)

        assertTrue(ops.setCalls.isEmpty())
    }

    @Test
    fun `switching back to light enables light alias before disabling dark alias with DONT_KILL_APP`() {
        val ops = FakeComponentStateOps(
            initialLightState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            initialDarkState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        )

        LauncherIconManager.apply("com.epod.app", darkIcon = false, ops = ops)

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
    fun `PerformanceDiagnostics sampleSnapshot propagates coldStartMs and non-negative heap`() {
        val snapshot = PerformanceDiagnostics.sampleSnapshot(coldStartMs = 312L)
        assertEquals(312L, snapshot.coldStartMs)
        assertTrue(snapshot.totalPssMb >= 0f)
        assertTrue(snapshot.javaHeapUsedMb >= 0f)
        assertTrue(snapshot.cpuTimeMs >= 0L)
    }
}
