package com.epod.reader.ui.home

import com.epod.reader.backends.model.TabSlot

/**
 * Tracks per-slice scroll offsets and reset generations for Home tabs so pull-to-refresh,
 * sorting/filter changes, and tab disconnects cleanly re-anchor or invalidate stale scrolls.
 */
internal class HomeScrollPositionStore {
    private val positions = mutableMapOf<HomeSlice, HomeScrollPosition>()
    private val generations = mutableMapOf<HomeSlice, Int>()

    fun get(slice: HomeSlice): HomeScrollPosition =
        positions[slice] ?: HomeScrollPosition.ZERO

    fun getGeneration(slice: HomeSlice): Int =
        generations[slice] ?: 0

    fun save(
        slice: HomeSlice,
        firstVisibleItemIndex: Int,
        firstVisibleItemScrollOffset: Int,
        generation: Int,
    ) {
        val currentGen = generations[slice] ?: 0
        if (generation != currentGen) return
        positions[slice] = HomeScrollPosition(
            firstVisibleItemIndex = firstVisibleItemIndex.coerceAtLeast(0),
            firstVisibleItemScrollOffset = firstVisibleItemScrollOffset.coerceAtLeast(0),
        )
    }

    fun reset(slice: HomeSlice): Int {
        positions.remove(slice)
        val nextGen = (generations[slice] ?: 0) + 1
        generations[slice] = nextGen
        return nextGen
    }

    fun resetSeriesIfOpen(openedSeriesKey: String?, fallbackGen: Int): Int =
        if (openedSeriesKey != null) reset(HomeSlice.BOOKS_SERIES) else fallbackGen

    fun zeroOffsetKeepingIndex(slice: HomeSlice): Int? {
        val existing = positions[slice] ?: return null
        positions[slice] = existing.copy(firstVisibleItemScrollOffset = 0)
        val nextGen = (generations[slice] ?: 0) + 1
        generations[slice] = nextGen
        return nextGen
    }

    fun clearForTabDisconnect(tab: TabSlot) {
        val slices = when (tab) {
            TabSlot.FEED -> listOf(HomeSlice.FEED_DIRECTORY, HomeSlice.FEED_UNSEEN, HomeSlice.FEED_SEEN)
            TabSlot.LATER -> listOf(HomeSlice.LATER, HomeSlice.ARCHIVE)
            TabSlot.BOOKS -> listOf(HomeSlice.BOOKS, HomeSlice.BOOKS_SERIES)
        }
        for (slice in slices) {
            positions.remove(slice)
            generations[slice] = (generations[slice] ?: 0) + 1
        }
    }
}
