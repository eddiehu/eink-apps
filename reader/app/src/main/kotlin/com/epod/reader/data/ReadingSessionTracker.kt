package com.epod.reader.data

import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import kotlin.math.roundToInt
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNames

interface SessionCheckpointStore {
    fun load(): String?
    fun save(json: String?)

    companion object {
        fun fromPreferences(preferences: AppPreferences): SessionCheckpointStore =
            object : SessionCheckpointStore {
                override fun load(): String? = preferences.persistedBookSessionJson
                override fun save(json: String?) {
                    preferences.persistedBookSessionJson = json
                }
            }
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class CompletedBookSession(
    val docId: String,
    @JsonNames("readwiseBookId")
    val remoteBookId: String? = null,
    val startTimeIso: String,
    val endTimeIso: String,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val pageCount: Int? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class PersistedBookSession(
    val docId: String,
    @JsonNames("readwiseBookId")
    val remoteBookId: String? = null,
    val pageCount: Int? = null,
    val sessionStartWallMs: Long,
    val lastActiveWallMs: Long,
    val startProgress: Float,
    val currentProgress: Float,
    val accumulatedActiveMs: Long,
    val isScreenInteractive: Boolean = false,
    val lastInteractionMs: Long,
    val pausedAtMs: Long? = null,
)

class ReadingSessionTracker(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onSessionCompleted: ((CompletedBookSession) -> Unit)? = null,
    private val checkpointStore: SessionCheckpointStore? = null,
) {
    private var activeState: ActiveBookSession? = null

    init {
        restoreCheckpointIfPresent()
    }

    val activeDocId: String?
        @Synchronized get() = activeState?.takeUnless { it.restoredFromPreviousProcess }?.docId

    val hasPausedSession: Boolean
        @Synchronized get() = activeState?.let { !it.isScreenInteractive && !it.restoredFromPreviousProcess } == true

    @Synchronized
    fun onBookOpened(
        docId: String,
        remoteBookId: String?,
        initialProgress: Float,
        pageCount: Int? = null,
        isScreenInteractive: Boolean = true,
    ): CompletedBookSession? {
        val now = nowMs()
        val closedPrevious = finalizeAt(now)
        val clamped = initialProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        activeState = ActiveBookSession(
            docId = docId,
            remoteBookId = remoteBookId,
            pageCount = pageCount?.takeIf { it > 0 },
            sessionStartWallMs = now,
            lastActiveWallMs = now,
            startProgress = clamped,
            currentProgress = clamped,
            accumulatedActiveMs = 0L,
            isScreenInteractive = isScreenInteractive,
            lastInteractionMs = now,
            pausedAtMs = if (isScreenInteractive) null else now,
            restoredFromPreviousProcess = false,
        )
        saveCheckpoint()
        return closedPrevious
    }

    @Synchronized
    fun onArticleOpened(): CompletedBookSession? {
        return closeSession()
    }

    @Synchronized
    fun updateBookMetadata(remoteBookId: String?, pageCount: Int?) {
        val st = activeState ?: return
        var changed = false
        if (!remoteBookId.isNullOrBlank() && st.remoteBookId != remoteBookId) {
            st.remoteBookId = remoteBookId
            changed = true
        }
        if (pageCount != null && pageCount > 0 && st.pageCount != pageCount) {
            st.pageCount = pageCount
            changed = true
        }
        if (changed) {
            saveCheckpoint()
        }
    }

    @Synchronized
    fun updateCurrentProgress(progress: Float) {
        val st = activeState ?: return
        if (!progress.isFinite()) return
        val clamped = progress.coerceIn(0f, 1f)
        if (st.currentProgress != clamped) {
            st.currentProgress = clamped
            saveCheckpoint()
        }
    }

    @Synchronized
    fun onPageTurn(newProgress: Float): CompletedBookSession? {
        val st = activeState ?: return null
        val now = nowMs()
        val clampedProgress = newProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: st.currentProgress

        if (st.restoredFromPreviousProcess) {
            val completed = buildAndResetState(st)
            startFreshInPlace(now, st.docId, st.remoteBookId, st.pageCount, st.currentProgress, clampedProgress)
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }

        if (!st.isScreenInteractive) {
            // Receiving a page turn implies user interaction on an active display
            val pausedDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (pausedDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(now, st.docId, st.remoteBookId, st.pageCount, st.currentProgress, clampedProgress)
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
            st.isScreenInteractive = true
            st.pausedAtMs = null
            st.lastInteractionMs = now
            st.lastActiveWallMs = maxOf(st.lastActiveWallMs, now)
            st.currentProgress = clampedProgress
            saveCheckpoint()
            return null
        }

        val elapsedSinceInteraction = (now - st.lastInteractionMs).coerceAtLeast(0L)
        if (elapsedSinceInteraction > SESSION_SPLIT_GAP_MS) {
            // Credit up to IDLE_CAP_MS after the prior interaction before the >10m idle gap split
            val creditedBeforeIdle = minOf(elapsedSinceInteraction, IDLE_CAP_MS)
            st.accumulatedActiveMs += creditedBeforeIdle
            st.lastActiveWallMs = st.lastInteractionMs + creditedBeforeIdle
            val completed = buildAndResetState(st)
            startFreshInPlace(now, st.docId, st.remoteBookId, st.pageCount, st.currentProgress, clampedProgress)
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }

        val activeDelta = minOf(elapsedSinceInteraction, IDLE_CAP_MS)
        st.accumulatedActiveMs += activeDelta
        st.lastActiveWallMs = st.lastInteractionMs + activeDelta
        st.lastInteractionMs = now
        st.currentProgress = clampedProgress
        saveCheckpoint()
        return null
    }

    @Synchronized
    fun onScreenInteractive(interactive: Boolean): CompletedBookSession? {
        val st = activeState ?: return null
        if (st.restoredFromPreviousProcess) {
            val completed = buildAndResetState(st)
            activeState = null
            saveCheckpoint()
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }

        val now = nowMs()

        if (!interactive) {
            if (st.isScreenInteractive) {
                val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
                val credited = minOf(elapsed, IDLE_CAP_MS)
                st.accumulatedActiveMs += credited
                st.lastActiveWallMs = st.lastInteractionMs + credited
                st.isScreenInteractive = false
                st.pausedAtMs = now
                saveCheckpoint()
            }
            return null
        }

        // Becoming interactive again
        if (!st.isScreenInteractive) {
            val inactiveDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (inactiveDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(now, st.docId, st.remoteBookId, st.pageCount, st.currentProgress, st.currentProgress)
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
            st.isScreenInteractive = true
            st.pausedAtMs = null
            st.lastInteractionMs = now
            saveCheckpoint()
            return null
        }

        // Already interactive: check if unlocked idle gap exceeded 10m
        val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
        if (elapsed > SESSION_SPLIT_GAP_MS) {
            val credited = minOf(elapsed, IDLE_CAP_MS)
            st.accumulatedActiveMs += credited
            st.lastActiveWallMs = st.lastInteractionMs + credited
            val completed = buildAndResetState(st)
            startFreshInPlace(now, st.docId, st.remoteBookId, st.pageCount, st.currentProgress, st.currentProgress)
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }
        return null
    }

    @Synchronized
    fun drainRestoredOrExpiredSession(): CompletedBookSession? {
        val st = activeState ?: return null
        if (st.restoredFromPreviousProcess) {
            val completed = buildAndResetState(st)
            activeState = null
            saveCheckpoint()
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }
        if (!st.isScreenInteractive) {
            val now = nowMs()
            val pausedDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (pausedDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                activeState = null
                saveCheckpoint()
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
        }
        return null
    }

    @Synchronized
    fun closeSession(finalProgress: Float? = null): CompletedBookSession? {
        val now = nowMs()
        if (finalProgress != null && finalProgress.isFinite()) {
            activeState?.currentProgress = finalProgress.coerceIn(0f, 1f)
        }
        return finalizeAt(now)
    }

    @Synchronized
    fun clearAndDiscard() {
        activeState = null
        saveCheckpoint()
    }

    private fun finalizeAt(now: Long): CompletedBookSession? {
        val st = activeState ?: return null
        if (st.isScreenInteractive && !st.restoredFromPreviousProcess) {
            val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
            val credited = minOf(elapsed, IDLE_CAP_MS)
            st.accumulatedActiveMs += credited
            st.lastActiveWallMs = maxOf(st.lastActiveWallMs, st.lastInteractionMs + credited)
        }
        val completed = buildAndResetState(st)
        activeState = null
        saveCheckpoint()
        completed?.let { onSessionCompleted?.invoke(it) }
        return completed
    }

    private fun buildAndResetState(st: ActiveBookSession): CompletedBookSession? {
        if (st.accumulatedActiveMs < MIN_SESSION_ACTIVE_MS) {
            return null
        }
        val durationSec = (st.accumulatedActiveMs / 1_000.0).roundToInt().coerceAtLeast(60)
        val endMs = maxOf(st.lastActiveWallMs, st.sessionStartWallMs + st.accumulatedActiveMs)
        return CompletedBookSession(
            docId = st.docId,
            remoteBookId = st.remoteBookId,
            startTimeIso = IsoTimestamps.formatEpochMs(st.sessionStartWallMs),
            endTimeIso = IsoTimestamps.formatEpochMs(endMs),
            durationSeconds = durationSec,
            startProgress = st.startProgress,
            endProgress = st.currentProgress,
            pageCount = st.pageCount,
        )
    }

    private fun startFreshInPlace(
        now: Long,
        docId: String,
        remoteBookId: String?,
        pageCount: Int?,
        startProgress: Float,
        currentProgress: Float,
    ) {
        activeState = ActiveBookSession(
            docId = docId,
            remoteBookId = remoteBookId,
            pageCount = pageCount,
            sessionStartWallMs = now,
            lastActiveWallMs = now,
            startProgress = startProgress,
            currentProgress = currentProgress,
            accumulatedActiveMs = 0L,
            isScreenInteractive = true,
            lastInteractionMs = now,
            pausedAtMs = null,
            restoredFromPreviousProcess = false,
        )
        saveCheckpoint()
    }

    private fun restoreCheckpointIfPresent() {
        val store = checkpointStore ?: return
        val raw = runCatching { store.load() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val persisted = runCatching {
            SharedJson.json.decodeFromString(PersistedBookSession.serializer(), raw)
        }.getOrNull()
        if (persisted == null || persisted.docId.isBlank() || persisted.sessionStartWallMs <= 0L) {
            runCatching { store.save(null) }
            return
        }
        val safeLastActiveMs = maxOf(persisted.lastActiveWallMs, persisted.sessionStartWallMs)
        val safeStartProgress = persisted.startProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val safeCurrentProgress = persisted.currentProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
            ?: safeStartProgress
        activeState = ActiveBookSession(
            docId = persisted.docId,
            remoteBookId = persisted.remoteBookId,
            pageCount = persisted.pageCount?.takeIf { it > 0 },
            sessionStartWallMs = persisted.sessionStartWallMs,
            lastActiveWallMs = safeLastActiveMs,
            startProgress = safeStartProgress,
            currentProgress = safeCurrentProgress,
            accumulatedActiveMs = persisted.accumulatedActiveMs.coerceAtLeast(0L),
            isScreenInteractive = false,
            lastInteractionMs = persisted.lastInteractionMs,
            pausedAtMs = persisted.pausedAtMs ?: safeLastActiveMs,
            restoredFromPreviousProcess = true,
        )
    }

    private fun saveCheckpoint() {
        val store = checkpointStore ?: return
        val st = activeState
        if (st == null) {
            runCatching { store.save(null) }
            return
        }
        val snapshot = PersistedBookSession(
            docId = st.docId,
            remoteBookId = st.remoteBookId,
            pageCount = st.pageCount,
            sessionStartWallMs = st.sessionStartWallMs,
            lastActiveWallMs = st.lastActiveWallMs,
            startProgress = st.startProgress,
            currentProgress = st.currentProgress,
            accumulatedActiveMs = st.accumulatedActiveMs,
            isScreenInteractive = st.isScreenInteractive,
            lastInteractionMs = st.lastInteractionMs,
            pausedAtMs = st.pausedAtMs,
        )
        runCatching {
            store.save(SharedJson.json.encodeToString(PersistedBookSession.serializer(), snapshot))
        }
    }

    private class ActiveBookSession(
        val docId: String,
        var remoteBookId: String?,
        var pageCount: Int?,
        val sessionStartWallMs: Long,
        var lastActiveWallMs: Long,
        val startProgress: Float,
        var currentProgress: Float,
        var accumulatedActiveMs: Long,
        var isScreenInteractive: Boolean,
        var lastInteractionMs: Long,
        var pausedAtMs: Long?,
        var restoredFromPreviousProcess: Boolean = false,
    )

    companion object {
        const val IDLE_CAP_MS = 3 * 60_000L
        const val SESSION_SPLIT_GAP_MS = 10 * 60_000L
        const val MIN_SESSION_ACTIVE_MS = 60_000L
    }
}
