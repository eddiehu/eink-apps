package com.epod.podcasts.data

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Switches between the Light (`.LauncherIconLight`) and Dark (`.LauncherIconDark`) launcher
 * `<activity-alias>` components without killing the running app or dropping pinned shortcuts.
 */
object LauncherIconManager {
    const val LIGHT_ALIAS_CLASS_SUFFIX = ".LauncherIconLight"
    const val DARK_ALIAS_CLASS_SUFFIX = ".LauncherIconDark"

    internal interface ComponentStateOps {
        fun getComponentEnabledSetting(className: String): Int
        fun setComponentEnabledSetting(className: String, newState: Int, flags: Int)
    }

    fun apply(context: Context, darkIcon: Boolean) {
        val packageName = context.packageName
        val pm = context.packageManager
        apply(
            packageName = packageName,
            darkIcon = darkIcon,
            ops = object : ComponentStateOps {
                override fun getComponentEnabledSetting(className: String): Int =
                    pm.getComponentEnabledSetting(ComponentName(packageName, className))

                override fun setComponentEnabledSetting(className: String, newState: Int, flags: Int) {
                    pm.setComponentEnabledSetting(ComponentName(packageName, className), newState, flags)
                }
            },
        )
    }

    internal fun apply(
        packageName: String,
        darkIcon: Boolean,
        ops: ComponentStateOps,
    ) {
        val lightComp = "$packageName$LIGHT_ALIAS_CLASS_SUFFIX"
        val darkComp = "$packageName$DARK_ALIAS_CLASS_SUFFIX"

        runCatching {
            val lightState = ops.getComponentEnabledSetting(lightComp)
            val darkState = ops.getComponentEnabledSetting(darkComp)

            val isLightCurrentlyEnabled = isEffectivelyEnabled(lightState, defaultEnabled = true)
            val isDarkCurrentlyEnabled = isEffectivelyEnabled(darkState, defaultEnabled = false)

            if (isDarkCurrentlyEnabled == darkIcon && isLightCurrentlyEnabled == !darkIcon) {
                return
            }

            val enableComp = if (darkIcon) darkComp else lightComp
            val disableComp = if (darkIcon) lightComp else darkComp

            // Enable target alias FIRST so the package never transiently lacks a LAUNCHER activity.
            ops.setComponentEnabledSetting(
                enableComp,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
            ops.setComponentEnabledSetting(
                disableComp,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    private fun isEffectivelyEnabled(state: Int, defaultEnabled: Boolean): Boolean =
        state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && defaultEnabled)
}
