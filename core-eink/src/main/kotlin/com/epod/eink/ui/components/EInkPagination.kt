package com.epod.eink.ui.components

/**
 * Greedily packs variable-height items in order into pages without exceeding [availableHeightPx].
 * Always places at least 1 item per page even on tiny viewports, and returns `listOf(emptyList())`
 * only when [items] is empty. Stops early once [stopAfterPages] pages are formed.
 */
fun <T> paginateItemsByHeight(
    items: List<T>,
    availableHeightPx: Int,
    stopAfterPages: Int = Int.MAX_VALUE,
    measureItemHeightPx: (T) -> Int,
): List<List<T>> {
    if (items.isEmpty()) return listOf(emptyList())
    val maxPx = availableHeightPx.coerceAtLeast(1)
    val maxPages = stopAfterPages.coerceAtLeast(1)
    val hasPageLimit = stopAfterPages < Int.MAX_VALUE
    val pages = mutableListOf<List<T>>()
    var currentPage = mutableListOf<T>()
    var usedPx = 0

    for (item in items) {
        val itemHeightPx = measureItemHeightPx(item).coerceAtLeast(1)
        if (currentPage.isNotEmpty() && usedPx + itemHeightPx > maxPx) {
            pages.add(currentPage)
            if (hasPageLimit && pages.size >= maxPages) {
                return pages
            }
            currentPage = mutableListOf(item)
            usedPx = itemHeightPx
            if (hasPageLimit && pages.size + 1 >= maxPages) {
                pages.add(currentPage)
                return pages
            }
        } else {
            currentPage.add(item)
            usedPx += itemHeightPx
        }
    }
    if (currentPage.isNotEmpty() && (!hasPageLimit || pages.size < maxPages)) {
        pages.add(currentPage)
    }
    return pages
}
