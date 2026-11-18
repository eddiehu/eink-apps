package com.epod.podcasts

import android.app.Application
import android.os.SystemClock

class PodcastsApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        if (processStartRealtimeMs <= 0L) {
            processStartRealtimeMs = SystemClock.elapsedRealtime()
        }
        super.onCreate()
        container = AppContainer(this).also { it.prewarmAsync() }
    }

    companion object {
        @Volatile
        var processStartRealtimeMs: Long = SystemClock.elapsedRealtime()
            private set

        @Volatile
        var coldStartTtidMs: Long? = null
            private set

        @Volatile
        var coldStartFullyDrawnMs: Long? = null
            private set

        fun recordColdStartFullyDrawn(
            activityStartRealtimeMs: Long,
            nowRealtimeMs: Long = SystemClock.elapsedRealtime(),
        ) {
            if (coldStartFullyDrawnMs != null) return
            val fromProcessStart = nowRealtimeMs - processStartRealtimeMs
            val baselineMs = if (processStartRealtimeMs > 0L && fromProcessStart in 1L..60_000L) {
                processStartRealtimeMs
            } else {
                activityStartRealtimeMs
            }
            val elapsed = (nowRealtimeMs - baselineMs).coerceAtLeast(1L)
            coldStartTtidMs = elapsed
            coldStartFullyDrawnMs = elapsed
        }
    }
}
