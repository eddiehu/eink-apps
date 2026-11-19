package com.epod.reader.data

import com.epod.reader.api.ReadwiseTimestamps
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

@Serializable
data class CompletedBookSession(
    val docId: String,
    val readwiseBookId: String?,
    val startTimeIso: String,
    val endTimeIso: String,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val pageCount: Int? = null,
)

class ReadingSessionTracker(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onSessionCompleted: ((CompletedBookSession) -> Unit)? = null,
) {
    private var activeState: ActiveBookSession? = null

    val activeDocId: String?
        @Synchronized get() = activeState?.docId

    @Synchronized
    fun onBookOpened(
        docId: String,
        readwiseBookId: String?,
        initialProgress: Float,
        pageCount: Int? = null,
        isScreenInteractive: Boolean = true,
    ): CompletedBookSession? {
        val now = nowMs()
        val closedPrevious = finalizeAt(now)
        val clamped = initialProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        activeState = ActiveBookSession(
            docId = docId,
            readwiseBookId = readwiseBookId,
            pageCount = pageCount?.takeIf { it > 0 },
            sessionStartWallMs = now,
            lastActiveWallMs = now,
            startProgress = clamped,
            currentProgress = clamped,
            accumulatedActiveMs = 0L,
            isScreenInteractive = isScreenInteractive,
            lastInteractionMs = now,
            pausedAtMs = if (isScreenInteractive) null else now,
        )
        return closedPrevious
    }

    @Synchronized
    fun onArticleOpened(): CompletedBookSession? {
        return closeSession()
    }

    @Synchronized
    fun updateBookMetadata(readwiseBookId: String?, pageCount: Int?) {
        val st = activeState ?: return
        if (!readwiseBookId.isNullOrBlank()) {
            st.readwiseBookId = readwiseBookId
        }
        if (pageCount != null && pageCount > 0) {
            st.pageCount = pageCount
        }
    }

    @Synchronized
    fun onPageTurn(newProgress: Float): CompletedBookSession? {
        val st = activeState ?: return null
        val now = nowMs()
        val clampedProgress = newProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: st.currentProgress

        if (!st.isScreenInteractive) {
            // Receiving a page turn implies user interaction on an active display
            val pausedDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (pausedDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(now, st.docId, st.readwiseBookId, st.pageCount, st.currentProgress, clampedProgress)
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
            st.isScreenInteractive = true
            st.pausedAtMs = null
            st.lastInteractionMs = now
            st.lastActiveWallMs = now
            st.currentProgress = clampedProgress
            return null
        }

        val elapsedSinceInteraction = (now - st.lastInteractionMs).coerceAtLeast(0L)
        if (elapsedSinceInteraction > SESSION_SPLIT_GAP_MS) {
            // Credit up to IDLE_CAP_MS after the prior interaction before the >10m idle gap split
            val creditedBeforeIdle = minOf(elapsedSinceInteraction, IDLE_CAP_MS)
            st.accumulatedActiveMs += creditedBeforeIdle
            st.lastActiveWallMs = st.lastInteractionMs + creditedBeforeIdle
            val completed = buildAndResetState(st)
            startFreshInPlace(now, st.docId, st.readwiseBookId, st.pageCount, st.currentProgress, clampedProgress)
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
        }

        val activeDelta = minOf(elapsedSinceInteraction, IDLE_CAP_MS)
        st.accumulatedActiveMs += activeDelta
        st.lastActiveWallMs = st.lastInteractionMs + activeDelta
        st.lastInteractionMs = now
        st.currentProgress = clampedProgress
        return null
    }

    @Synchronized
    fun onScreenInteractive(interactive: Boolean): CompletedBookSession? {
        val st = activeState ?: return null
        val now = nowMs()

        if (!interactive) {
            if (st.isScreenInteractive) {
                val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
                val credited = minOf(elapsed, IDLE_CAP_MS)
                st.accumulatedActiveMs += credited
                st.lastActiveWallMs = st.lastInteractionMs + credited
                st.isScreenInteractive = false
                st.pausedAtMs = now
            }
            return null
        }

        // Becoming interactive again
        if (!st.isScreenInteractive) {
            val inactiveDuration = (now - (st.pausedAtMs ?: now)).coerceAtLeast(0L)
            if (inactiveDuration > SESSION_SPLIT_GAP_MS) {
                val completed = buildAndResetState(st)
                startFreshInPlace(now, st.docId, st.readwiseBookId, st.pageCount, st.currentProgress, st.currentProgress)
                completed?.let { onSessionCompleted?.invoke(it) }
                return completed
            }
            st.isScreenInteractive = true
            st.pausedAtMs = null
            st.lastInteractionMs = now
            return null
        }

        // Already interactive: check if unlocked idle gap exceeded 10m
        val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
        if (elapsed > SESSION_SPLIT_GAP_MS) {
            val credited = minOf(elapsed, IDLE_CAP_MS)
            st.accumulatedActiveMs += credited
            st.lastActiveWallMs = st.lastInteractionMs + credited
            val completed = buildAndResetState(st)
            startFreshInPlace(now, st.docId, st.readwiseBookId, st.pageCount, st.currentProgress, st.currentProgress)
            completed?.let { onSessionCompleted?.invoke(it) }
            return completed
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

    private fun finalizeAt(now: Long): CompletedBookSession? {
        val st = activeState ?: return null
        if (st.isScreenInteractive) {
            val elapsed = (now - st.lastInteractionMs).coerceAtLeast(0L)
            val credited = minOf(elapsed, IDLE_CAP_MS)
            st.accumulatedActiveMs += credited
            st.lastActiveWallMs = maxOf(st.lastActiveWallMs, st.lastInteractionMs + credited)
        }
        val completed = buildAndResetState(st)
        activeState = null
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
            readwiseBookId = st.readwiseBookId,
            startTimeIso = ReadwiseTimestamps.formatIsoInstant(st.sessionStartWallMs),
            endTimeIso = ReadwiseTimestamps.formatIsoInstant(endMs),
            durationSeconds = durationSec,
            startProgress = st.startProgress,
            endProgress = st.currentProgress,
            pageCount = st.pageCount,
        )
    }

    private fun startFreshInPlace(
        now: Long,
        docId: String,
        readwiseBookId: String?,
        pageCount: Int?,
        startProgress: Float,
        currentProgress: Float,
    ) {
        activeState = ActiveBookSession(
            docId = docId,
            readwiseBookId = readwiseBookId,
            pageCount = pageCount,
            sessionStartWallMs = now,
            lastActiveWallMs = now,
            startProgress = startProgress,
            currentProgress = currentProgress,
            accumulatedActiveMs = 0L,
            isScreenInteractive = true,
            lastInteractionMs = now,
            pausedAtMs = null,
        )
    }

    private class ActiveBookSession(
        val docId: String,
        var readwiseBookId: String?,
        var pageCount: Int?,
        val sessionStartWallMs: Long,
        var lastActiveWallMs: Long,
        val startProgress: Float,
        var currentProgress: Float,
        var accumulatedActiveMs: Long,
        var isScreenInteractive: Boolean,
        var lastInteractionMs: Long,
        var pausedAtMs: Long?,
    )

    companion object {
        const val IDLE_CAP_MS = 3 * 60_000L
        const val SESSION_SPLIT_GAP_MS = 10 * 60_000L
        const val MIN_SESSION_ACTIVE_MS = 60_000L
    }
}
