package com.epod.reader.data.prefs

class ReadingPaceTracker(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private var currentPage: ActivePageState? = null

    @Synchronized
    fun onPageDisplayed(
        docId: String,
        pageIndex: Int,
        pageChars: Int,
        isActive: Boolean,
    ) {
        val now = nowMs()
        val safeChars = pageChars.coerceAtLeast(0)
        val existing = currentPage
        if (existing != null && existing.docId == docId && existing.pageIndex == pageIndex) {
            existing.pageChars = safeChars
            applyActiveState(existing, isActive, now)
            return
        }
        currentPage = ActivePageState(
            docId = docId,
            pageIndex = pageIndex,
            pageChars = safeChars,
            activeMs = 0L,
            isActive = isActive,
            activeStartedAtMs = if (isActive) now else null,
            pausedAtMs = if (isActive) null else now,
            invalidated = false,
        )
    }

    @Synchronized
    fun onPageChanged(
        docId: String,
        newPageIndex: Int,
        newPageChars: Int,
        currentCpm: Float,
        isActive: Boolean,
        expectedStep: Int = 1,
    ): Float? {
        val now = nowMs()
        val prev = currentPage
        var updatedCpm: Float? = null

        if (prev != null) {
            val totalDwellMs = if (prev.isActive && prev.activeStartedAtMs != null) {
                prev.activeMs + (now - prev.activeStartedAtMs!!).coerceAtLeast(0L)
            } else {
                prev.activeMs
            }

            if (!prev.invalidated &&
                prev.docId == docId &&
                newPageIndex == prev.pageIndex + expectedStep.coerceAtLeast(1) &&
                prev.pageChars >= MIN_PAGE_CHARS &&
                totalDwellMs in MIN_DWELL_MS..MAX_DWELL_MS
            ) {
                val sampleCpm = (prev.pageChars.toFloat() * 60_000f) / totalDwellMs.toFloat()
                if (sampleCpm in MIN_SAMPLE_CPM..MAX_SAMPLE_CPM) {
                    val base = currentCpm
                        .takeIf { it.isFinite() }
                        ?.coerceIn(MIN_CHARS_PER_MINUTE, MAX_CHARS_PER_MINUTE)
                        ?: DEFAULT_CHARS_PER_MINUTE
                    updatedCpm = (base * (1f - EWMA_ALPHA) + sampleCpm * EWMA_ALPHA)
                        .coerceIn(MIN_CHARS_PER_MINUTE, MAX_CHARS_PER_MINUTE)
                }
            }
        }

        currentPage = ActivePageState(
            docId = docId,
            pageIndex = newPageIndex,
            pageChars = newPageChars.coerceAtLeast(0),
            activeMs = 0L,
            isActive = isActive,
            activeStartedAtMs = if (isActive) now else null,
            pausedAtMs = if (isActive) null else now,
            invalidated = false,
        )
        return updatedCpm
    }

    @Synchronized
    fun rebasePageIndex(docId: String, newPageIndex: Int) {
        val st = currentPage ?: return
        if (st.docId == docId) {
            st.pageIndex = newPageIndex
        }
    }

    @Synchronized
    fun onReaderActiveChanged(isActive: Boolean) {
        val st = currentPage ?: return
        applyActiveState(st, isActive, nowMs())
    }

    @Synchronized
    fun clearSession() {
        currentPage = null
    }

    private fun applyActiveState(
        state: ActivePageState,
        isActive: Boolean,
        now: Long,
    ) {
        if (state.isActive == isActive) {
            if (isActive && state.activeStartedAtMs == null) {
                state.activeStartedAtMs = now
            } else if (!isActive && state.pausedAtMs == null) {
                state.pausedAtMs = now
            }
            return
        }

        if (state.isActive) {
            val started = state.activeStartedAtMs
            if (started != null) {
                state.activeMs += (now - started).coerceAtLeast(0L)
            }
            state.isActive = false
            state.activeStartedAtMs = null
            state.pausedAtMs = now
        } else {
            val paused = state.pausedAtMs
            if (paused != null && (now - paused) > MAX_DWELL_MS) {
                state.invalidated = true
            }
            state.isActive = true
            state.activeStartedAtMs = now
            state.pausedAtMs = null
        }
    }

    private data class ActivePageState(
        val docId: String,
        var pageIndex: Int,
        var pageChars: Int,
        var activeMs: Long,
        var isActive: Boolean,
        var activeStartedAtMs: Long?,
        var pausedAtMs: Long?,
        var invalidated: Boolean = false,
    )

    companion object {
        const val DEFAULT_CHARS_PER_MINUTE = 1_280f
        const val MIN_CHARS_PER_MINUTE = 400f
        const val MAX_CHARS_PER_MINUTE = 4_000f
        const val MIN_SAMPLE_CPM = 350f
        const val MAX_SAMPLE_CPM = 4_200f
        const val MIN_PAGE_CHARS = 120
        const val MIN_DWELL_MS = 2_500L
        const val MAX_DWELL_MS = 180_000L
        const val EWMA_ALPHA = 0.20f
        const val STANDARD_CHARS_PER_WORD = 5.6f
    }
}
