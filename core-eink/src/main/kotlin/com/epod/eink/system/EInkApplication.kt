package com.epod.eink.system

import android.app.Application
import android.os.SystemClock

/**
 * Shared base [Application] for ePod Android apps owning process-start [ColdStartTracker]
 * registration, [LauncherIconManager.install], and container memory trimming.
 */
abstract class EInkApplication<C : Any> : Application() {
    lateinit var container: C
        private set

    protected abstract fun createContainer(): C
    protected abstract fun onPrewarmContainer(container: C)
    protected abstract fun onTrimContainerMemory(container: C, level: Int)

    override fun onCreate() {
        coldStartTracker.ensureProcessStartRecorded()
        super.onCreate()
        LauncherIconManager.install(this)
        container = createContainer().also(::onPrewarmContainer)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::container.isInitialized) {
            onTrimContainerMemory(container, level)
        }
    }

    companion object {
        private val coldStartTracker = ColdStartTracker()

        val processStartRealtimeMs: Long
            get() = coldStartTracker.processStartRealtimeMs

        val coldStartFullyDrawnMs: Long?
            get() = coldStartTracker.coldStartFullyDrawnMs

        fun recordColdStartFullyDrawn(
            activityStartRealtimeMs: Long,
            nowRealtimeMs: Long = SystemClock.elapsedRealtime(),
        ) {
            coldStartTracker.recordFullyDrawn(
                activityStartRealtimeMs = activityStartRealtimeMs,
                nowRealtimeMs = nowRealtimeMs,
            )
        }
    }
}
