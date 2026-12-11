package com.epod.eink.system

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Mudita Kompakt display waveform modes exposed by `android.meink.IMeinkService` (`setDisplayMode`,
 * transaction code `5`).
 */
enum class MuditaDisplayMode(
    val modeValue: Int,
    val label: String,
) {
    AUTO(0, "Auto"),
    CONTRAST(1, "Contrast"),
    SPEED(2, "Speed"),
    CLEAR(3, "Clear"),
    QUALITY(4, "Quality");

    val storageKey: String
        get() = name

    val pickerLabel: String
        get() = "$modeValue \u00B7 $label"

    val isSlowerThanSpeed: Boolean
        get() = this == CLEAR || this == QUALITY

    companion object {
        /**
         * Highest-fidelity 4-bpp E-Ink rendering mode available to unprivileged 3rd-party apps.
         */
        val HIGHEST_QUALITY: MuditaDisplayMode = QUALITY

        val DEFAULT: MuditaDisplayMode = CLEAR

        val READER_DEFAULT: MuditaDisplayMode = QUALITY

        const val PREF_KEY = "mudita_display_mode"
        const val READER_PREF_KEY = "reader_mudita_display_mode"

        fun fromStorageKey(
            value: String?,
            default: MuditaDisplayMode = DEFAULT,
        ): MuditaDisplayMode {
            val normalized = value?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
                ?: return default
            return entries.firstOrNull {
                it.name == normalized || it.modeValue.toString() == normalized
            } ?: default
        }

        fun fromModeValue(
            modeValue: Int,
            default: MuditaDisplayMode = DEFAULT,
        ): MuditaDisplayMode =
            entries.firstOrNull { it.modeValue == modeValue } ?: default

        fun readFromPrefs(
            prefs: SharedPreferences,
            key: String = PREF_KEY,
            default: MuditaDisplayMode = DEFAULT,
        ): MuditaDisplayMode =
            fromStorageKey(prefs.getString(key, null), default = default)

        fun writeToPrefs(
            prefs: SharedPreferences,
            mode: MuditaDisplayMode,
            key: String = PREF_KEY,
        ) {
            prefs.edit().putString(key, mode.storageKey).apply()
        }
    }
}

internal sealed class MeinkApplyResult {
    data object UnsupportedDevice : MeinkApplyResult()
    data object ServiceUnavailable : MeinkApplyResult()
    data object Applied : MeinkApplyResult()
    data class Failed(val reason: String) : MeinkApplyResult()
}

internal interface MeinkServiceTransport {
    fun isSupportedDevice(): Boolean
    fun setDisplayMode(
        packageName: String,
        modeValue: Int,
        forceAttempt: Boolean = false,
    ): MeinkApplyResult
}

internal interface BinderTransactionInvoker {
    fun transactSetDisplayMode(
        binder: IBinder,
        descriptor: String,
        transactionCode: Int,
        packageName: String,
        modeValue: Int,
    ): MeinkApplyResult
}

internal object ParcelBinderTransactionInvoker : BinderTransactionInvoker {
    override fun transactSetDisplayMode(
        binder: IBinder,
        descriptor: String,
        transactionCode: Int,
        packageName: String,
        modeValue: Int,
    ): MeinkApplyResult {
        val data = runCatching<Parcel?> { Parcel.obtain() }.getOrNull()
            ?: return MeinkApplyResult.Failed("Parcel unavailable")
        val reply = runCatching<Parcel?> { Parcel.obtain() }.getOrNull()
        if (reply == null) {
            data.recycle()
            return MeinkApplyResult.Failed("Parcel unavailable")
        }
        return try {
            data.writeInterfaceToken(descriptor)
            data.writeString(packageName)
            data.writeInt(modeValue)
            val transacted = binder.transact(transactionCode, data, reply, 0)
            if (!transacted) {
                MeinkApplyResult.Failed("transact returned false")
            } else {
                reply.readException()
                MeinkApplyResult.Applied
            }
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}

internal class ReflectionMeinkServiceTransport(
    private val deviceDetector: () -> Boolean = { isMuditaKompaktDevice() },
    private val binderLookup: () -> IBinder? = ::lookupMeinkServiceBinder,
    private val transactionInvoker: BinderTransactionInvoker = ParcelBinderTransactionInvoker,
) : MeinkServiceTransport {

    private val binderLock = Any()
    private var cachedBinder: IBinder? = null

    override fun isSupportedDevice(): Boolean = deviceDetector()

    override fun setDisplayMode(
        packageName: String,
        modeValue: Int,
        forceAttempt: Boolean,
    ): MeinkApplyResult {
        if (!forceAttempt && !isSupportedDevice()) {
            return MeinkApplyResult.UnsupportedDevice
        }
        synchronized(binderLock) {
            val binder = resolveBinderLocked() ?: return MeinkApplyResult.ServiceUnavailable
            val result = try {
                transactionInvoker.transactSetDisplayMode(
                    binder = binder,
                    descriptor = MEINK_INTERFACE_DESCRIPTOR,
                    transactionCode = MEINK_TRANSACTION_SET_DISPLAY_MODE,
                    packageName = packageName,
                    modeValue = modeValue,
                )
            } catch (t: Throwable) {
                cachedBinder = null
                val reason = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                MeinkApplyResult.Failed(reason)
            }
            if (result is MeinkApplyResult.Failed) {
                cachedBinder = null
            }
            return result
        }
    }

    private fun resolveBinderLocked(): IBinder? {
        val existing = cachedBinder
        if (existing != null && existing.isBinderAlive) {
            return existing
        }
        cachedBinder = null
        val resolved = binderLookup() ?: return null
        if (!resolved.isBinderAlive) {
            return null
        }
        cachedBinder = resolved
        return resolved
    }

    companion object {
        const val MEINK_SERVICE_NAME = "meink"
        const val MEINK_INTERFACE_DESCRIPTOR = "android.meink.IMeinkService"
        const val MEINK_TRANSACTION_SET_DISPLAY_MODE = 5
    }
}

@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
private fun lookupMeinkServiceBinder(): IBinder? = try {
    val serviceManagerClass = Class.forName("android.os.ServiceManager")
    val getServiceMethod = serviceManagerClass.getDeclaredMethod("getService", String::class.java)
    getServiceMethod.invoke(null, ReflectionMeinkServiceTransport.MEINK_SERVICE_NAME) as? IBinder
} catch (_: Throwable) {
    null
}

/**
 * Returns `true` when running on Mudita Kompakt hardware (case-insensitive check across device
 * build properties). Non-Mudita devices and Robolectric tests skip `meink` reflection entirely.
 */
fun isMuditaKompaktDevice(
    brand: String? = Build.BRAND,
    manufacturer: String? = Build.MANUFACTURER,
    model: String? = Build.MODEL,
    device: String? = Build.DEVICE,
    product: String? = Build.PRODUCT,
): Boolean {
    val fields = listOf(brand, manufacturer, model, device, product)
    return fields.any { field ->
        val normalized = field?.trim()?.lowercase(Locale.US) ?: return@any false
        normalized.contains("mudita") || normalized.contains("kompakt")
    }
}

internal interface DisplayModeScheduler {
    interface Cancellable {
        fun cancel()
    }

    fun schedule(delayMs: Long, action: () -> Unit): Cancellable
}

internal object MainHandlerBackgroundScheduler : DisplayModeScheduler {
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val executor: Executor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "epod-meink-display").apply { isDaemon = true }
        }
    }

    override fun schedule(delayMs: Long, action: () -> Unit): DisplayModeScheduler.Cancellable {
        val cancelled = AtomicBoolean(false)
        val workerRunnable = Runnable {
            if (!cancelled.get()) {
                action()
            }
        }
        if (delayMs <= 0L) {
            executor.execute(workerRunnable)
            return object : DisplayModeScheduler.Cancellable {
                override fun cancel() {
                    cancelled.set(true)
                }
            }
        }
        val dispatchRunnable = Runnable {
            if (!cancelled.get()) {
                executor.execute(workerRunnable)
            }
        }
        mainHandler.postDelayed(dispatchRunnable, delayMs)
        return object : DisplayModeScheduler.Cancellable {
            override fun cancel() {
                cancelled.set(true)
                mainHandler.removeCallbacks(dispatchRunnable)
            }
        }
    }
}

internal class MuditaDisplayModeCoordinator(
    private val packageName: String,
    private val transport: MeinkServiceTransport,
    private val scheduler: DisplayModeScheduler,
    private val isScreenInteractiveProvider: () -> Boolean,
    preferredMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    private val imeMode: MuditaDisplayMode = MuditaDisplayMode.CONTRAST,
    initialEnabled: Boolean = true,
    initialKompaktModeEnabled: Boolean = transport.isSupportedDevice(),
    private val resumeReapplyDelayMs: Long = DEFAULT_RESUME_REAPPLY_DELAY_MS,
    private val windowFocusReapplyDelayMs: Long = DEFAULT_WINDOW_FOCUS_REAPPLY_DELAY_MS,
    private val screenOnReapplyDelayMs: Long = DEFAULT_SCREEN_ON_REAPPLY_DELAY_MS,
) {
    private val lock = Any()
    private var kompaktModeEnabled: Boolean = initialKompaktModeEnabled
    private var preferredMode: MuditaDisplayMode = preferredMode
    private var enabled: Boolean = initialEnabled
    private var isResumed: Boolean = false
    private var windowFocusExplicitlyLost: Boolean = false
    private var isImeVisible: Boolean = false
    private var lastScreenInteractive: Boolean? = null
    private var isDestroyed: Boolean = false
    private var generation: Long = 0L
    private var immediateTask: DisplayModeScheduler.Cancellable? = null
    private var delayedTask: DisplayModeScheduler.Cancellable? = null
    private var nextImmediateTaskId: Long = 0L
    private var activeImmediateTaskId: Long = 0L
    private val immediateCallbacks = mutableListOf<() -> Unit>()

    private val _diagnosticsSummaryFlow = MutableStateFlow<String?>(
        when {
            !initialKompaktModeEnabled -> null
            !initialEnabled -> DISABLED_DIAGNOSTICS
            else -> formatPendingDiagnostics(preferredMode)
        },
    )
    val diagnosticsSummaryFlow: StateFlow<String?> = _diagnosticsSummaryFlow.asStateFlow()

    fun onResume() {
        val displaced = synchronized(lock) {
            if (isDestroyed) return
            isResumed = true
            windowFocusExplicitlyLost = false
            if (!canApplyNowLocked()) return
            val callbacks = scheduleImmediateLocked()
            scheduleDelayedLocked(resumeReapplyDelayMs)
            callbacks
        }
        invokeCallbacks(displaced)
    }

    fun onPause() {
        val cancelled = synchronized(lock) {
            isResumed = false
            cancelPendingAndAdvanceGenerationLocked()
        }
        invokeCallbacks(cancelled)
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        val cancelled = synchronized(lock) {
            if (isDestroyed) return
            if (hasFocus) {
                windowFocusExplicitlyLost = false
                if (canApplyNowLocked()) {
                    scheduleDelayedLocked(windowFocusReapplyDelayMs)
                }
                emptyList()
            } else {
                windowFocusExplicitlyLost = true
                cancelPendingAndAdvanceGenerationLocked()
            }
        }
        invokeCallbacks(cancelled)
    }

    fun onConfigurationChanged() {
        synchronized(lock) {
            if (!canApplyNowLocked()) return
            scheduleDelayedLocked(resumeReapplyDelayMs)
        }
    }

    fun onScreenInteractiveChanged(interactive: Boolean) {
        val cancelled = synchronized(lock) {
            if (isDestroyed) return
            val previous = lastScreenInteractive
            lastScreenInteractive = interactive
            if (!interactive) {
                cancelPendingAndAdvanceGenerationLocked()
            } else {
                if (previous == false && canApplyNowLocked()) {
                    scheduleDelayedLocked(screenOnReapplyDelayMs)
                }
                emptyList()
            }
        }
        invokeCallbacks(cancelled)
    }

    fun setKompaktModeEnabled(enabled: Boolean) {
        val callbacksToInvoke = synchronized(lock) {
            if (isDestroyed || this.kompaktModeEnabled == enabled) return
            this.kompaktModeEnabled = enabled
            if (!enabled) {
                _diagnosticsSummaryFlow.value = null
                cancelPendingAndAdvanceGenerationLocked()
            } else if (!this.enabled) {
                _diagnosticsSummaryFlow.value = DISABLED_DIAGNOSTICS
                emptyList()
            } else {
                _diagnosticsSummaryFlow.value = formatPendingDiagnostics(resolveTargetModeLocked())
                if (canApplyNowLocked()) {
                    scheduleImmediateLocked()
                } else {
                    emptyList()
                }
            }
        }
        invokeCallbacks(callbacksToInvoke)
    }

    fun setEnabled(enabled: Boolean) {
        val callbacksToInvoke = synchronized(lock) {
            if (isDestroyed || this.enabled == enabled) return
            this.enabled = enabled
            if (!kompaktModeEnabled) {
                if (!enabled) {
                    cancelPendingAndAdvanceGenerationLocked()
                } else {
                    emptyList()
                }
            } else if (!enabled) {
                _diagnosticsSummaryFlow.value = DISABLED_DIAGNOSTICS
                cancelPendingAndAdvanceGenerationLocked()
            } else {
                _diagnosticsSummaryFlow.value = formatPendingDiagnostics(resolveTargetModeLocked())
                if (canApplyNowLocked()) {
                    scheduleImmediateLocked()
                } else {
                    emptyList()
                }
            }
        }
        invokeCallbacks(callbacksToInvoke)
    }

    fun setPreferredMode(
        mode: MuditaDisplayMode,
        onApplied: (() -> Unit)? = null,
    ) {
        val callbacksToInvoke = synchronized(lock) {
            if (isDestroyed) {
                listOfNotNull(onApplied)
            } else if (this.preferredMode == mode) {
                if (onApplied == null) {
                    emptyList()
                } else if (kompaktModeEnabled && enabled && canApplyNowLocked() && activeImmediateTaskId != 0L) {
                    immediateCallbacks.add(onApplied)
                    emptyList()
                } else {
                    listOf(onApplied)
                }
            } else {
                val previousTarget = resolveTargetModeLocked()
                this.preferredMode = mode
                if (!kompaktModeEnabled || !enabled) {
                    listOfNotNull(onApplied)
                } else {
                    val newTarget = resolveTargetModeLocked()
                    if (newTarget == previousTarget) {
                        if (onApplied == null) {
                            emptyList()
                        } else if (canApplyNowLocked() && activeImmediateTaskId != 0L) {
                            immediateCallbacks.add(onApplied)
                            emptyList()
                        } else {
                            listOf(onApplied)
                        }
                    } else {
                        _diagnosticsSummaryFlow.value = formatPendingDiagnostics(newTarget)
                        if (canApplyNowLocked()) {
                            scheduleImmediateLocked(onApplied)
                        } else {
                            listOfNotNull(onApplied)
                        }
                    }
                }
            }
        }
        invokeCallbacks(callbacksToInvoke)
    }

    suspend fun awaitPreferredMode(mode: MuditaDisplayMode) {
        suspendCancellableCoroutine { continuation ->
            val resumed = AtomicBoolean(false)
            setPreferredMode(mode) {
                if (resumed.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resume(Unit)
                }
            }
        }
    }

    fun setImeVisible(visible: Boolean) {
        val displaced = synchronized(lock) {
            if (isDestroyed || isImeVisible == visible) return
            val previousTarget = resolveTargetModeLocked()
            isImeVisible = visible
            val newTarget = resolveTargetModeLocked()
            if (newTarget != previousTarget && canApplyNowLocked()) {
                scheduleImmediateLocked()
            } else {
                emptyList()
            }
        }
        invokeCallbacks(displaced)
    }

    fun onDestroy() {
        val cancelled = synchronized(lock) {
            isDestroyed = true
            isResumed = false
            cancelPendingAndAdvanceGenerationLocked()
        }
        invokeCallbacks(cancelled)
    }

    private fun canApplyNowLocked(): Boolean =
        kompaktModeEnabled &&
            !isDestroyed &&
            enabled &&
            isResumed &&
            !windowFocusExplicitlyLost &&
            isScreenInteractiveProvider()

    private fun resolveTargetModeLocked(): MuditaDisplayMode =
        if (isImeVisible && preferredMode.isSlowerThanSpeed) imeMode else preferredMode

    private fun cancelPendingAndAdvanceGenerationLocked(): List<() -> Unit> {
        generation++
        immediateTask?.cancel()
        immediateTask = null
        delayedTask?.cancel()
        delayedTask = null
        activeImmediateTaskId = 0L
        if (immediateCallbacks.isEmpty()) {
            return emptyList()
        }
        val drained = immediateCallbacks.toList()
        immediateCallbacks.clear()
        return drained
    }

    private fun scheduleImmediateLocked(onApplied: (() -> Unit)? = null): List<() -> Unit> {
        immediateTask?.cancel()
        val displacedCallbacks = if (immediateCallbacks.isEmpty()) {
            emptyList()
        } else {
            immediateCallbacks.toList().also { immediateCallbacks.clear() }
        }
        if (onApplied != null) {
            immediateCallbacks.add(onApplied)
        }
        val expectedGen = generation
        val taskId = ++nextImmediateTaskId
        activeImmediateTaskId = taskId
        immediateTask = scheduler.schedule(0L) {
            runApplyAction(expectedGen, immediateTaskId = taskId)
        }
        return displacedCallbacks
    }

    private fun scheduleDelayedLocked(delayMs: Long) {
        delayedTask?.cancel()
        val expectedGen = generation
        delayedTask = scheduler.schedule(delayMs) {
            runApplyAction(expectedGen)
        }
    }

    private fun drainImmediateCallbacksIfMatchingLocked(immediateTaskId: Long?): List<() -> Unit> {
        if (immediateTaskId == null || activeImmediateTaskId != immediateTaskId) {
            return emptyList()
        }
        activeImmediateTaskId = 0L
        immediateTask = null
        if (immediateCallbacks.isEmpty()) {
            return emptyList()
        }
        val drained = immediateCallbacks.toList()
        immediateCallbacks.clear()
        return drained
    }

    private fun invokeCallbacks(callbacks: List<() -> Unit>) {
        for (callback in callbacks) {
            callback()
        }
    }

    private fun runApplyAction(
        expectedGen: Long,
        immediateTaskId: Long? = null,
    ) {
        var earlyCallbacks: List<() -> Unit> = emptyList()
        val targetMode = synchronized(lock) {
            if (generation != expectedGen || !canApplyNowLocked()) {
                earlyCallbacks = drainImmediateCallbacksIfMatchingLocked(immediateTaskId)
                null
            } else {
                resolveTargetModeLocked()
            }
        }
        if (targetMode == null) {
            invokeCallbacks(earlyCallbacks)
            return
        }
        var result: MeinkApplyResult? = null
        try {
            result = transport.setDisplayMode(packageName, targetMode.modeValue, forceAttempt = true)
        } finally {
            val completionCallbacks = synchronized(lock) {
                val callbacks = drainImmediateCallbacksIfMatchingLocked(immediateTaskId)
                if (result != null &&
                    !isDestroyed &&
                    kompaktModeEnabled &&
                    enabled &&
                    generation == expectedGen &&
                    resolveTargetModeLocked() == targetMode
                ) {
                    formatResultDiagnostics(targetMode, result)?.let { summary ->
                        _diagnosticsSummaryFlow.value = summary
                    }
                }
                callbacks
            }
            invokeCallbacks(completionCallbacks)
        }
    }

    companion object {
        const val DEFAULT_RESUME_REAPPLY_DELAY_MS = 150L
        const val DEFAULT_WINDOW_FOCUS_REAPPLY_DELAY_MS = 200L
        const val DEFAULT_SCREEN_ON_REAPPLY_DELAY_MS = 150L

        internal const val DISABLED_DIAGNOSTICS = "Mudita Meink: off (Non E-Ink mode)"

        internal fun formatPendingDiagnostics(mode: MuditaDisplayMode): String =
            "Mudita Meink: ${mode.label} (mode ${mode.modeValue}) · pending"

        internal fun formatResultDiagnostics(
            mode: MuditaDisplayMode,
            result: MeinkApplyResult,
        ): String? = when (result) {
            MeinkApplyResult.UnsupportedDevice -> null
            MeinkApplyResult.Applied -> "Mudita Meink: ${mode.label} (mode ${mode.modeValue}) · active"
            MeinkApplyResult.ServiceUnavailable -> "Mudita Meink: service unavailable"
            is MeinkApplyResult.Failed -> "Mudita Meink: failed (${result.reason})"
        }
    }
}

/**
 * Applies Mudita Kompakt's E-Ink display waveform (`preferredMode`, defaulting to `CLEAR` /
 * mode `3` and dropping temporarily to `CONTRAST` / mode `1` while the soft keyboard is visible in
 * `QUALITY` or `CLEAR` mode) via `android.meink.IMeinkService` when running in foreground E-Ink
 * mode with an interactive display.
 *
 * Non-Mudita devices short-circuit with zero reflection, zero background threads, and `null`
 * diagnostics.
 */
class MuditaDisplayModeController internal constructor(
    private val coordinator: MuditaDisplayModeCoordinator,
    private val lifecycle: Lifecycle?,
) {
    constructor(
        activity: ComponentActivity,
        initialEnabled: Boolean = true,
        preferredMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
        initialKompaktModeEnabled: Boolean = isMuditaKompaktDevice(),
    ) : this(
        coordinator = createCoordinator(
            appContext = activity.applicationContext ?: activity,
            initialEnabled = initialEnabled,
            preferredMode = preferredMode,
            initialKompaktModeEnabled = initialKompaktModeEnabled,
        ),
        lifecycle = activity.lifecycle,
    )

    val diagnosticsSummaryFlow: StateFlow<String?>
        get() = coordinator.diagnosticsSummaryFlow

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) {
            coordinator.onResume()
        }

        override fun onPause(owner: LifecycleOwner) {
            coordinator.onPause()
        }

        override fun onDestroy(owner: LifecycleOwner) {
            lifecycle?.removeObserver(this)
            coordinator.onDestroy()
        }
    }

    init {
        lifecycle?.addObserver(lifecycleObserver)
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        coordinator.onWindowFocusChanged(hasFocus)
    }

    fun onConfigurationChanged() {
        coordinator.onConfigurationChanged()
    }

    fun onScreenInteractiveChanged(interactive: Boolean) {
        coordinator.onScreenInteractiveChanged(interactive)
    }

    fun setKompaktModeEnabled(enabled: Boolean) {
        coordinator.setKompaktModeEnabled(enabled)
    }

    fun setEnabled(enabled: Boolean) {
        coordinator.setEnabled(enabled)
    }

    @JvmOverloads
    fun setPreferredMode(
        mode: MuditaDisplayMode,
        onApplied: (() -> Unit)? = null,
    ) {
        coordinator.setPreferredMode(mode, onApplied)
    }

    suspend fun awaitPreferredMode(mode: MuditaDisplayMode) {
        coordinator.awaitPreferredMode(mode)
    }

    fun setImeVisible(visible: Boolean) {
        coordinator.setImeVisible(visible)
    }

    companion object {
        private fun createCoordinator(
            appContext: Context,
            initialEnabled: Boolean,
            preferredMode: MuditaDisplayMode,
            initialKompaktModeEnabled: Boolean,
        ): MuditaDisplayModeCoordinator {
            val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            return MuditaDisplayModeCoordinator(
                packageName = appContext.packageName,
                transport = ReflectionMeinkServiceTransport(),
                scheduler = MainHandlerBackgroundScheduler,
                isScreenInteractiveProvider = { powerManager?.isInteractive ?: true },
                preferredMode = preferredMode,
                initialEnabled = initialEnabled,
                initialKompaktModeEnabled = initialKompaktModeEnabled,
            )
        }
    }
}
