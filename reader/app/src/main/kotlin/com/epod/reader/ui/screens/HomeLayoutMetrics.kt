package com.epod.reader.ui.screens

import com.epod.eink.ui.components.EINK_EXPANDED_MIN_EDGE_GUTTER_DP
import com.epod.eink.ui.components.computeExpandedOuterHorizontalPaddingDp
import com.epod.eink.ui.components.computeResponsiveRowHorizontalPaddingDp
import com.epod.eink.ui.components.computeResponsiveTopBarHorizontalPaddingDp
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.ui.ReaderViewModel

internal const val EXPANDED_HOME_MIN_EDGE_GUTTER_DP = EINK_EXPANDED_MIN_EDGE_GUTTER_DP

internal fun computeExpandedHomeOuterHorizontalPaddingDp(
    smallestScreenWidthDp: Float,
    appliedHorizontalCutoutDp: Float = 0f,
    isKompaktPreview: Boolean = false,
): Float = computeExpandedOuterHorizontalPaddingDp(
    smallestScreenWidthDp = smallestScreenWidthDp,
    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
    isKompaktPreview = isKompaktPreview,
    expandedMinSmallestWidthDp = DisplayConfigBucket.EXPANDED_MIN_SMALLEST_WIDTH_DP,
)

internal fun computeHomeRowHorizontalPaddingDp(
    smallestScreenWidthDp: Float,
    appliedHorizontalCutoutDp: Float = 0f,
    isKompaktPreview: Boolean = false,
    baseRowPaddingDp: Float = 12f,
): Float = computeResponsiveRowHorizontalPaddingDp(
    smallestScreenWidthDp = smallestScreenWidthDp,
    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
    isKompaktPreview = isKompaktPreview,
    baseRowPaddingDp = baseRowPaddingDp,
    expandedMinSmallestWidthDp = DisplayConfigBucket.EXPANDED_MIN_SMALLEST_WIDTH_DP,
)

internal fun computeHomeTopBarHorizontalPaddingDp(
    viewportWidthDp: Float,
    smallestScreenWidthDp: Float,
    appliedHorizontalCutoutDp: Float = 0f,
    isKompaktPreview: Boolean = false,
): Float = computeResponsiveTopBarHorizontalPaddingDp(
    viewportWidthDp = viewportWidthDp,
    smallestScreenWidthDp = smallestScreenWidthDp,
    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
    isKompaktPreview = isKompaktPreview,
    expandedMinSmallestWidthDp = DisplayConfigBucket.EXPANDED_MIN_SMALLEST_WIDTH_DP,
)

internal fun computeScrollableBookColumns(availableWidthDp: Float): Int {
    val safeWidth = availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    return when {
        safeWidth >= 760f -> 4
        safeWidth >= 520f -> 3
        else -> 2
    }
}

internal fun shouldUseCompactLandscapeBookRow(
    maxWidthDp: Float,
    maxHeightDp: Float,
): Boolean {
    if (!maxWidthDp.isFinite() || !maxHeightDp.isFinite()) return false
    return maxWidthDp > maxHeightDp && maxHeightDp < 300f
}

internal fun shouldUseEqualHomeToggleWeights(
    maxWidthDp: Float,
    fontScale: Float,
): Boolean {
    val safeWidth = maxWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    return safeWidth < 360f && safeScale >= 1.35f
}

internal data class SavedArticleRowLayoutSpec(
    val slotHeightDp: Float,
    val titleMaxLines: Int,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeSavedArticleRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.SAVED_ARTICLES_PER_PAGE,
): SavedArticleRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    // 2 lines of EInkTypography.rowTitle (2 * 20sp = 40sp) + 1 line of caption (17sp) = 57sp
    val twoLineTextDp = 57f * safeScale
    return when {
        slotHeightDp >= twoLineTextDp + 15f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 6f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTextDp + 10f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 4f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 6f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 3f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
        else -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
    }
}

internal data class FeedRowLayoutSpec(
    val slotHeightDp: Float,
    val titleMaxLines: Int,
    val snippetMaxLines: Int,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeFeedItemsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
): Int {
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 2 lines title (2 * 20sp = 40sp) + 1 line meta (17sp) + 2 lines snippet (34sp) = 91sp
    val twoLineTitleTwoLineSnippetDp = 91f * safeScale
    // 2 * 3dp inter-line gaps + 2 * 9dp minimum top/bottom breathing room = 24dp
    val minDynamicSlotDp = twoLineTitleTwoLineSnippetDp + 24f
    val fit = ((availableHeightDp + 1f) / (minDynamicSlotDp + 1f)).toInt()
    return fit.coerceAtLeast(ReaderViewModel.FEED_ITEMS_PER_PAGE)
}

internal fun computeFeedRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.FEED_ITEMS_PER_PAGE,
): FeedRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    // 2 lines title (40sp) + 1 line meta (17sp) + 2 lines snippet (34sp) = 91sp
    val twoLineTitleTwoLineSnippetDp = 91f * safeScale
    // 2 lines title (40sp) + 1 line meta (17sp) + 1 line snippet (17sp) = 74sp
    val twoLineTitleOneLineSnippetDp = 74f * safeScale
    // 1 line title (20sp) + 1 line meta (17sp) + 1 line snippet (17sp) = 54sp
    val oneLineTitleOneLineSnippetDp = 54f * safeScale
    return when {
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 24f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 9f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 14f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 5f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 8f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleOneLineSnippetDp + 12f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 1,
            verticalPaddingDp = 4f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleOneLineSnippetDp + 6f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 1,
            verticalPaddingDp = 1f,
            rowGapDp = 2f,
        )
        slotHeightDp >= oneLineTitleOneLineSnippetDp + 8f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            snippetMaxLines = 1,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        else -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            snippetMaxLines = 1,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
    }
}

internal fun computeAdaptiveSavedArticleRowsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
): Int {
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 1 line title (20sp) + 1 line meta (17sp) + min gaps/padding (6dp)
    val minSlotDp = 37f * safeScale + 6f
    val fit = ((availableHeightDp + 1f) / (minSlotDp + 1f)).toInt()
    return fit.coerceIn(2, ReaderViewModel.SAVED_ARTICLES_PER_PAGE)
}

internal fun computeAdaptiveFeedRowsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    requestedRowsPerPage: Int = ReaderViewModel.FEED_ITEMS_PER_PAGE,
): Int {
    val maxRows = requestedRowsPerPage.coerceAtLeast(ReaderViewModel.FEED_ITEMS_PER_PAGE)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 1 line title (20sp) + 1 line meta (17sp) + 1 line snippet (17sp) + min gaps/padding (8dp)
    val minSlotDp = 54f * safeScale + 8f
    val fit = ((availableHeightDp + 1f) / (minSlotDp + 1f)).toInt()
    return fit.coerceIn(2, maxRows)
}

internal data class BookListRowLayoutSpec(
    val slotHeightDp: Float,
    val titleMaxLines: Int,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeBookListRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.BOOKS_LIST_PER_PAGE,
): BookListRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    // 2 lines of EInkTypography.rowTitle (2 * 20sp = 40sp) + 1 line of caption (17sp) = 57sp
    val twoLineTextDp = 57f * safeScale
    return when {
        slotHeightDp >= twoLineTextDp + 15f -> BookListRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 6f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTextDp + 10f -> BookListRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 4f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 6f -> BookListRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 3f -> BookListRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
        else -> BookListRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
    }
}

internal fun computeAdaptiveBookListRowsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
): Int {
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 1 line title (20sp) + 1 line meta (17sp) + min gaps/padding (6dp)
    val minSlotDp = 37f * safeScale + 6f
    val fit = ((availableHeightDp + 1f) / (minSlotDp + 1f)).toInt()
    return fit.coerceIn(2, ReaderViewModel.BOOKS_LIST_PER_PAGE)
}
