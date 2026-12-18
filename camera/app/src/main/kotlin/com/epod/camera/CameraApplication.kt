package com.epod.camera

import android.app.Application
import android.os.SystemClock
import com.epod.eink.system.ColdStartTracker
import com.epod.eink.system.LauncherIconManager

class CameraApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        coldStartTracker.ensureProcessStartRecorded()
        super.onCreate()
        LauncherIconManager.install(this)
        container = AppContainer(this).also { it.prewarmAsync() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::container.isInitialized) {
            container.trimMemory(level)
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
