package com.epod.eink.system

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
    NAVY("navy", "Navy", ".LauncherIconNavy"),
    ORANGE("orange", "Orange", ".LauncherIconOrange"),
    RED("red", "Red", ".LauncherIconRed"),
    YELLOW("yellow", "Yellow", ".LauncherIconYellow"),
    GREEN("green", "Green", ".LauncherIconGreen"),
    BLUE("blue", "Blue", ".LauncherIconBlue");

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
                "orange" -> ORANGE
                "red" -> RED
                "yellow" -> YELLOW
                "green" -> GREEN
                "blue" -> BLUE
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

internal class DeferredLauncherIconCoordinator(
    private val executor: Executor,
    private val onApplyStyle: (LauncherIconStyle) -> Unit,
) {
    private val lock = Any()
    private val startedActivities: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
    private var lifecycleInstalled = false
    private var pendingStyle: LauncherIconStyle? = null

    fun onHostInstalled() {
        synchronized(lock) {
            lifecycleInstalled = true
        }
    }

    fun onActivityStarted(activityToken: Any) {
        synchronized(lock) {
            startedActivities.add(activityToken)
        }
    }

    fun onActivityStopped(activityToken: Any, isChangingConfigurations: Boolean) {
        var shouldFlush = false
        synchronized(lock) {
            startedActivities.remove(activityToken)
            if (!isChangingConfigurations && startedActivities.isEmpty() && pendingStyle != null) {
                shouldFlush = true
            }
        }
        if (shouldFlush) {
            executor.execute { drainPending() }
        }
    }

    fun scheduleApply(
        style: LauncherIconStyle,
        callerActivityToken: Any? = null,
        callerIsChangingConfigurations: Boolean = false,
    ) {
        var shouldDispatchNow = false
        synchronized(lock) {
            pendingStyle = style
            if (callerActivityToken != null && !callerIsChangingConfigurations) {
                startedActivities.add(callerActivityToken)
            }
            if (lifecycleInstalled && startedActivities.isEmpty()) {
                shouldDispatchNow = true
            }
        }
        if (shouldDispatchNow) {
            executor.execute { drainPending() }
        }
    }

    fun consumePendingOrDefault(fallback: LauncherIconStyle): LauncherIconStyle =
        synchronized(lock) {
            val target = pendingStyle ?: fallback
            pendingStyle = null
            target
        }

    fun reconcileOnStartup(storedStyle: LauncherIconStyle) {
        val immediateStyle = synchronized(lock) {
            val target = pendingStyle ?: storedStyle
            if (!lifecycleInstalled || startedActivities.isEmpty()) {
                pendingStyle = null
                target
            } else {
                pendingStyle = target
                null
            }
        }
        if (immediateStyle != null) {
            onApplyStyle(immediateStyle)
        }
    }

    internal fun drainPending() {
        val style = synchronized(lock) {
            if (startedActivities.isNotEmpty()) return
            val next = pendingStyle ?: return
            pendingStyle = null
            next
        }
        onApplyStyle(style)
    }
}

/**
 * Switches between the themed launcher `<activity-alias>` components without killing the running
 * app or dropping pinned shortcuts.
 */
object LauncherIconManager {
    private val pmLock = Any()
    private val callbacksRegistered = AtomicBoolean(false)

    @Volatile
    private var hostAppContext: Context? = null

    private val iconExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "epod-launcher-icon").apply { isDaemon = true }
    }

    private val coordinator = DeferredLauncherIconCoordinator(iconExecutor) { style ->
        hostAppContext?.let { apply(it, style) }
    }

    internal interface ComponentStateOps {
        fun getComponentEnabledSetting(className: String): Int
        fun setComponentEnabledSetting(className: String, newState: Int, flags: Int)
        fun setComponentEnabledSettingsAtomic(changes: List<Triple<String, Int, Int>>)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33Impl {
        @DoNotInline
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

    fun install(application: Application) {
        hostAppContext = application.applicationContext ?: application
        coordinator.onHostInstalled()
        registerCallbacksIfNeeded(application)
    }

    fun scheduleApply(context: Context, style: LauncherIconStyle) {
        val appContext = context.applicationContext ?: context
        hostAppContext = appContext
        (appContext as? Application)?.let { app ->
            registerCallbacksIfNeeded(app)
            coordinator.onHostInstalled()
        }
        val callerActivity = context as? Activity
        coordinator.scheduleApply(
            style = style,
            callerActivityToken = callerActivity,
            callerIsChangingConfigurations = callerActivity?.isChangingConfigurations == true,
        )
    }

    fun reconcileOnStartup(context: Context, storedStyle: LauncherIconStyle) {
        val appContext = context.applicationContext ?: context
        hostAppContext = appContext
        coordinator.reconcileOnStartup(storedStyle)
    }

    private fun registerCallbacksIfNeeded(application: Application) {
        if (!callbacksRegistered.compareAndSet(false, true)) return
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

                override fun onActivityStarted(activity: Activity) {
                    coordinator.onActivityStarted(activity)
                }

                override fun onActivityResumed(activity: Activity) = Unit

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) {
                    coordinator.onActivityStopped(activity, activity.isChangingConfigurations)
                }

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    fun apply(context: Context, darkIcon: Boolean) {
        apply(context, if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
    }

    fun apply(context: Context, style: LauncherIconStyle) {
        val packageName = context.packageName
        val pm = context.packageManager
        synchronized(pmLock) {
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
                // WARNING: Keep this API 33+ atomic batch DISABLE-THEN-ENABLE (do NOT flip back to
                // enable-first). PackageManagerService.setEnabledSettings holds the PM lock across
                // the entire batch so transient 0-enabled is never observable, and PMS builds
                // EXTRA_CHANGED_COMPONENT_NAME_LIST in list order. Putting targetComp LAST prevents
                // Samsung One UI Home (HoneySpace) from evicting the app from the App Drawer after
                // processing the newly enabled alias.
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
