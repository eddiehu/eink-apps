package com.epod.eink.system

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi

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
        fun setComponentEnabledSettingsAtomic(changes: List<Triple<String, Int, Int>>)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33Impl {
        fun setComponentEnabledSettings(
            pm: PackageManager,
            packageName: String,
            changes: List<Triple<String, Int, Int>>,
        ) {
            val settings = changes.map { (className, newState, flags) ->
                PackageManager.ComponentEnabledSetting(
                    ComponentName(packageName, className),
                    newState,
                    flags,
                )
            }
            pm.setComponentEnabledSettings(settings)
        }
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

                override fun setComponentEnabledSettingsAtomic(changes: List<Triple<String, Int, Int>>) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Api33Impl.setComponentEnabledSettings(pm, packageName, changes)
                    } else {
                        throw UnsupportedOperationException("setComponentEnabledSettings requires API 33+")
                    }
                }
            },
        )
    }

    internal fun apply(
        packageName: String,
        darkIcon: Boolean,
        ops: ComponentStateOps,
        sdkInt: Int = Build.VERSION.SDK_INT,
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

            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                // Disable first inside a single PackageManagerService batch so launchers iterating
                // EXTRA_CHANGED_COMPONENT_NAME_LIST evict the old alias before inserting the new one,
                // while holding the PM lock across the whole swap so 0-enabled is never observable.
                val atomicChanges = listOf(
                    Triple(
                        disableComp,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                    Triple(
                        enableComp,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    ),
                )
                try {
                    ops.setComponentEnabledSettingsAtomic(atomicChanges)
                    return
                } catch (_: UnsupportedOperationException) {
                    // Fall back to sequential enable-first swap on non-standard ROMs.
                } catch (_: NoSuchMethodError) {
                    // Fall back to sequential enable-first swap if API 33 method is unavailable.
                }
            }

            // Enable target alias FIRST on API < 33 so the package never transiently lacks a LAUNCHER activity.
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
