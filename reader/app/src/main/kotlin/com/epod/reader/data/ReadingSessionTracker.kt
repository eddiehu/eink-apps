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
    val validPageTurns: Int = 0,
    val pendingPageActiveMs: Long = 0L,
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
        isPageVisible: Boolean = isScreenInteractive,
    ): CompletedBookSession? {
        val closedPrevious = finalizeAt()
        val now = nowMs()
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
            isPageVisible = isPageVisible,
            pendingPageActiveMs = 0L,
            lastInteractionMs = now,
            pausedAtMs = if (isScreenInteractive && isPageVisible) null else now,
            validPageTurns = 0,
            restoredFromPreviousProcess = false,
        )
        saveCheckpoint()
        return closedPrevious
    }

    private fun isActivelyCounting(st: ActiveBookSession): Boolean =
        st.isScreenInteractive && st.isPageVisible && !st.restoredFromPreviousProcess

    @Synchronized
    fun onPageVisibilityChanged(visible: Boolean): CompletedBookSession? {
        val st = activeState ?: return null
        if (st.restoredFromPreviousProcess) {
            return null
        }
        if (st.isPageVisible == visible) {
            return null
        }
        val now = nowMs()
        if (!visible) {
            if (st.isScreenInteractive) {
                val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
                st.pendingPageActiveMs = minOf(st.pendingPageActiveMs + elapsed, IDLE_CAP_MS)
                st.pausedAtMs = now
            }
            st.isPageVisible = false
            saveCheckpoint()
            return null
        }

        st.isPageVisible = true
        if (st.isScreenInteractive) {
            val inactiveDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (inactiveDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(
                    now = now,
                    docId = st.docId,
                    remoteBookId = st.remoteBookId,
                    pageCount = st.pageCount,
                    startProgress = st.currentProgress,
                    currentProgress = st.currentProgress,
                    validPageTurns = 0,
                )
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
            st.pausedAtMs = null
            st.lastInteractionMs = now
            saveCheckpoint()
            return null
        }

        saveCheckpoint()
        return null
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
    fun onPageTurn(
        newProgress: Float,
        pageDelta: Int? = null,
        isJump: Boolean = false,
    ): CompletedBookSession? {
        val st = activeState ?: return null
        if (pageDelta == 0 && !isJump) {
            return null
        }
        val now = nowMs()
        val clampedProgress = newProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: st.currentProgress
        val progressDelta = clampedProgress - st.currentProgress
        val absProgressDelta = kotlin.math.abs(progressDelta)
        val detectedJump = isJump || when {
            pageDelta != null -> kotlin.math.abs(pageDelta) > MAX_NORMAL_PAGE_STEP
            else -> {
                val dynamicThreshold = st.pageCount?.takeIf { it > 0 }?.let { count ->
                    maxOf(MAX_SINGLE_TURN_PROGRESS_DELTA, MAX_NORMAL_PAGE_STEP.toFloat() / count.toFloat())
                } ?: MAX_SINGLE_TURN_PROGRESS_DELTA
                absProgressDelta > dynamicThreshold
            }
        }

        if (detectedJump) {
            val completed = buildAndResetState(st)
            startFreshInPlace(
                now = now,
                docId = st.docId,
                remoteBookId = st.remoteBookId,
                pageCount = st.pageCount,
                startProgress = clampedProgress,
                currentProgress = clampedProgress,
                validPageTurns = 0,
            )
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }

        val isForwardTurn = if (pageDelta != null) pageDelta > 0 else progressDelta > 0f

        if (st.restoredFromPreviousProcess) {
            val completed = buildAndResetState(st)
            startFreshInPlace(
                now = now,
                docId = st.docId,
                remoteBookId = st.remoteBookId,
                pageCount = st.pageCount,
                startProgress = st.currentProgress,
                currentProgress = clampedProgress,
                validPageTurns = if (isForwardTurn) 1 else 0,
            )
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }

        if (!isActivelyCounting(st)) {
            // Receiving a page turn implies user interaction on an active visible page
            val pausedDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (pausedDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(
                    now = now,
                    docId = st.docId,
                    remoteBookId = st.remoteBookId,
                    pageCount = st.pageCount,
                    startProgress = st.currentProgress,
                    currentProgress = clampedProgress,
                    validPageTurns = if (isForwardTurn) 1 else 0,
                )
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
            st.accumulatedActiveMs += minOf(st.pendingPageActiveMs, IDLE_CAP_MS)
            st.pendingPageActiveMs = 0L
            st.isScreenInteractive = true
            st.isPageVisible = true
            st.pausedAtMs = null
            st.lastInteractionMs = now
            st.lastActiveWallMs = maxOf(st.lastActiveWallMs, now)
            st.currentProgress = clampedProgress
            if (isForwardTurn) {
                st.validPageTurns += 1
            }
            saveCheckpoint()
            return null
        }

        val elapsedSinceInteraction = (now - st.lastInteractionMs).coerceAtLeast(0L)
        if (elapsedSinceInteraction > SESSION_SPLIT_GAP_MS) {
            val completed = buildAndResetState(st)
            startFreshInPlace(
                now = now,
                docId = st.docId,
                remoteBookId = st.remoteBookId,
                pageCount = st.pageCount,
                startProgress = st.currentProgress,
                currentProgress = clampedProgress,
                validPageTurns = if (isForwardTurn) 1 else 0,
            )
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }

        val pageActiveMs = minOf(st.pendingPageActiveMs + elapsedSinceInteraction, IDLE_CAP_MS)
        st.accumulatedActiveMs += pageActiveMs
        st.pendingPageActiveMs = 0L
        st.lastActiveWallMs = maxOf(st.lastActiveWallMs, now)
        st.lastInteractionMs = now
        st.currentProgress = clampedProgress
        if (isForwardTurn) {
            st.validPageTurns += 1
        }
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
                if (st.isPageVisible) {
                    val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
                    st.pendingPageActiveMs = minOf(st.pendingPageActiveMs + elapsed, IDLE_CAP_MS)
                }
                st.isScreenInteractive = false
                st.pausedAtMs = st.pausedAtMs ?: now
                saveCheckpoint()
            }
            return null
        }

        // Becoming interactive again
        if (!st.isScreenInteractive) {
            val inactiveDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (inactiveDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(
                    now = now,
                    docId = st.docId,
                    remoteBookId = st.remoteBookId,
                    pageCount = st.pageCount,
                    startProgress = st.currentProgress,
                    currentProgress = st.currentProgress,
                    isPageVisible = st.isPageVisible,
                )
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
            st.isScreenInteractive = true
            if (st.isPageVisible) {
                st.pausedAtMs = null
                st.lastInteractionMs = now
            }
            saveCheckpoint()
            return null
        }

        // Already interactive and visible: check if unlocked idle gap exceeded 10m
        if (st.isPageVisible) {
            val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
            if (elapsed > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(
                    now = now,
                    docId = st.docId,
                    remoteBookId = st.remoteBookId,
                    pageCount = st.pageCount,
                    startProgress = st.currentProgress,
                    currentProgress = st.currentProgress,
                )
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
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
        if (finalProgress != null && finalProgress.isFinite()) {
            activeState?.currentProgress = finalProgress.coerceIn(0f, 1f)
        }
        return finalizeAt()
    }

    @Synchronized
    fun clearAndDiscard() {
        activeState = null
        saveCheckpoint()
    }

    private fun finalizeAt(): CompletedBookSession? {
        val st = activeState ?: return null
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
        if (st.validPageTurns < MIN_SESSION_PAGE_TURNS) {
            return null
        }
        if ((st.currentProgress - st.startProgress) < MIN_SESSION_PROGRESS_DELTA) {
            return null
        }
        val durationSec = (st.accumulatedActiveMs / 1_000.0)
            .roundToInt()
            .coerceAtLeast((MIN_SESSION_ACTIVE_MS / 1_000L).toInt())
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
        validPageTurns: Int = 0,
        isPageVisible: Boolean = true,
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
            isPageVisible = isPageVisible,
            pendingPageActiveMs = 0L,
            lastInteractionMs = now,
            pausedAtMs = if (isPageVisible) null else now,
            validPageTurns = validPageTurns,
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
            isPageVisible = false,
            pendingPageActiveMs = persisted.pendingPageActiveMs.coerceIn(0L, IDLE_CAP_MS),
            lastInteractionMs = persisted.lastInteractionMs,
            pausedAtMs = persisted.pausedAtMs ?: safeLastActiveMs,
            validPageTurns = persisted.validPageTurns.coerceAtLeast(0),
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
            validPageTurns = st.validPageTurns,
            pendingPageActiveMs = st.pendingPageActiveMs,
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
        var isPageVisible: Boolean = isScreenInteractive,
        var pendingPageActiveMs: Long = 0L,
        var lastInteractionMs: Long,
        var pausedAtMs: Long?,
        var validPageTurns: Int = 0,
        var restoredFromPreviousProcess: Boolean = false,
    )

    companion object {
        const val IDLE_CAP_MS = 90_000L
        const val SESSION_SPLIT_GAP_MS = 10 * 60_000L
        const val MIN_SESSION_ACTIVE_MS = 2 * 60_000L
        const val MIN_SESSION_PAGE_TURNS = 2
        const val MIN_SESSION_PROGRESS_DELTA = 0.0005f
        const val MAX_NORMAL_PAGE_STEP = 3
        const val MAX_SINGLE_TURN_PROGRESS_DELTA = 0.05f
    }
}
