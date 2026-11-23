package com.epod.eink.system

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.Locale

enum class LauncherIconStyle(
    val storageKey: String,
    val label: String,
    val aliasClassSuffix: String,
    val isDefaultEnabled: Boolean = false,
) {
    WHITE("white", "White", ".LauncherIconLight", isDefaultEnabled = true),
    LIGHT("light", "Light", ".LauncherIconLightGray"),
    SEPIA("sepia", "Sepia", ".LauncherIconSepia"),
    BLACK("black", "Black", ".LauncherIconDark"),
    DARK("dark", "Dark", ".LauncherIconDarkGray"),
    NAVY("navy", "Navy", ".LauncherIconNavy");

    companion object {
        const val DEFAULT_PREF_KEY = "app_icon_style"
        const val LEGACY_BOOL_PREF_KEY = "dark_app_icon"

        fun fromStorageKey(value: String?): LauncherIconStyle =
            when (value?.trim()?.lowercase(Locale.US)) {
                "white" -> WHITE
                "light", "light_gray" -> LIGHT
                "sepia" -> SEPIA
                "black" -> BLACK
                "dark", "dark_gray" -> DARK
                "navy" -> NAVY
                else -> WHITE
            }

        fun readFromPrefs(
            prefs: SharedPreferences,
            key: String = DEFAULT_PREF_KEY,
            legacyBoolKey: String? = LEGACY_BOOL_PREF_KEY,
        ): LauncherIconStyle {
            val stored = prefs.getString(key, null)
            if (stored != null) {
                return fromStorageKey(stored)
            }
            if (legacyBoolKey != null && prefs.contains(legacyBoolKey)) {
                return if (prefs.getBoolean(legacyBoolKey, false)) BLACK else WHITE
            }
            return WHITE
        }

        fun writeToPrefs(
            prefs: SharedPreferences,
            style: LauncherIconStyle,
            key: String = DEFAULT_PREF_KEY,
            legacyBoolKey: String? = LEGACY_BOOL_PREF_KEY,
        ) {
            val editor = prefs.edit().putString(key, style.storageKey)
            if (legacyBoolKey != null) {
                editor.remove(legacyBoolKey)
            }
            editor.apply()
        }
    }
}

/**
 * Switches between the themed launcher `<activity-alias>` components without killing the running
 * app or dropping pinned shortcuts.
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
        apply(context, if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
    }

    fun apply(context: Context, style: LauncherIconStyle) {
        val packageName = context.packageName
        val pm = context.packageManager
        apply(
            packageName = packageName,
            style = style,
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
        apply(
            packageName = packageName,
            style = if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
            ops = ops,
            sdkInt = sdkInt,
        )
    }

    internal fun apply(
        packageName: String,
        style: LauncherIconStyle,
        ops: ComponentStateOps,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ) {
        val targetComp = "$packageName${style.aliasClassSuffix}"

        runCatching {
            var isTargetEnabled = false
            val enabledNonTargetComps = mutableListOf<String>()

            for (entry in LauncherIconStyle.entries) {
                val comp = "$packageName${entry.aliasClassSuffix}"
                val state = ops.getComponentEnabledSetting(comp)
                val effectivelyEnabled = isEffectivelyEnabled(state, defaultEnabled = entry.isDefaultEnabled)
                if (entry == style) {
                    isTargetEnabled = effectivelyEnabled
                } else if (effectivelyEnabled) {
                    enabledNonTargetComps += comp
                }
            }

            if (isTargetEnabled && enabledNonTargetComps.isEmpty()) {
                return
            }

            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                // Disable non-target aliases first inside a single PackageManagerService batch so
                // launchers iterating EXTRA_CHANGED_COMPONENT_NAME_LIST evict old aliases before
                // inserting the new one, while holding the PM lock so 0-enabled is never observable.
                val atomicChanges = buildList {
                    for (comp in enabledNonTargetComps) {
                        add(
                            Triple(
                                comp,
                                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                                PackageManager.DONT_KILL_APP,
                            ),
                        )
                    }
                    add(
                        Triple(
                            targetComp,
                            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                            PackageManager.DONT_KILL_APP,
                        ),
                    )
                }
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
                targetComp,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
            for (comp in enabledNonTargetComps) {
                ops.setComponentEnabledSetting(
                    comp,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }

    private fun isEffectivelyEnabled(state: Int, defaultEnabled: Boolean): Boolean =
        state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && defaultEnabled)
}
