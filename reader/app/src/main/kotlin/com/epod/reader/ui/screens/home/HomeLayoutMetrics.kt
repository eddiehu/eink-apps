package com.epod.reader.ui.screens

import com.epod.reader.data.db.BookViewMode
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.FAVICON_BADGE_SIZE_DP_VALUE

internal fun computeScrollableBookColumns(
    availableWidthDp: Float,
    viewMode: BookViewMode = BookViewMode.GRID,
): Int {
    val safeWidth = availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val baseColumns = when {
        safeWidth >= 760f -> 4
        safeWidth >= 520f -> 3
        else -> 2
    }
    return if (viewMode == BookViewMode.GRID_3) baseColumns + 1 else baseColumns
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

internal data class ArticleRowLayoutSpec(
    val slotHeightDp: Float,
    val titleMaxLines: Int,
    val snippetMaxLines: Int,
    val singleLineTitleSnippetMaxLines: Int = snippetMaxLines,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeArticleMetaRowHeightDp(fontScale: Float): Float {
    val safeScale = fontScale.coerceAtLeast(0.85f)
    return maxOf(17f * safeScale, FAVICON_BADGE_SIZE_DP_VALUE)
}

internal fun computeArticleMinTwoLineNoSnippetSlotDp(fontScale: Float): Float {
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 2 lines title (40sp) + 1 line meta (max(17sp, 18dp)) + 2*2dp vertical padding + 1*2dp row gap
    return 40f * safeScale + computeArticleMetaRowHeightDp(safeScale) + 6f
}

internal fun computeArticleMinSlotDp(fontScale: Float): Float =
    computeArticleMinTwoLineNoSnippetSlotDp(fontScale)

internal fun computeArticleItemsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
): Int {
    if (!availableHeightDp.isFinite() || availableHeightDp <= 0f) {
        return ReaderViewModel.ARTICLES_PER_PAGE
    }
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val metaRowDp = computeArticleMetaRowHeightDp(safeScale)
    // 2 lines title (2 * 20sp = 40sp) + 1 line meta (max(17sp, 18dp)) + 2 lines snippet (34sp)
    val twoLineTitleTwoLineSnippetDp = (40f + 34f) * safeScale + metaRowDp
    // 2 * 2dp inter-line gaps + 2 * 5dp minimum top/bottom padding = 14dp (matches Tier 2 row layout)
    val minDynamicSlotDp = twoLineTitleTwoLineSnippetDp + 14f
    val fit = ((availableHeightDp + 1f) / (minDynamicSlotDp + 1f)).toInt()
    if (fit >= ReaderViewModel.ARTICLES_PER_PAGE) return fit
    val minFourRowHeightDp =
        computeArticleMinTwoLineNoSnippetSlotDp(safeScale) * ReaderViewModel.ARTICLES_PER_PAGE +
            (ReaderViewModel.ARTICLES_PER_PAGE - 1).toFloat()
    return if (availableHeightDp + 0.01f >= minFourRowHeightDp) {
        ReaderViewModel.ARTICLES_PER_PAGE
    } else {
        ReaderViewModel.MIN_ARTICLES_PER_PAGE
    }
}

internal fun computeArticleRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
): ArticleRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    val metaRowDp = computeArticleMetaRowHeightDp(safeScale)
    // 2 lines title (40sp) + 1 line meta (max(17sp, 18dp)) + 2 lines snippet (34sp)
    val twoLineTitleTwoLineSnippetDp = (40f + 34f) * safeScale + metaRowDp
    // 2 lines title (40sp) + 1 line meta (max(17sp, 18dp)) + 1 line snippet (17sp)
    val twoLineTitleOneLineSnippetDp = (40f + 17f) * safeScale + metaRowDp
    // 1 line title (20sp) + 1 line meta (max(17sp, 18dp)) + 2 lines snippet (34sp)
    val oneLineTitleTwoLineSnippetDp = (20f + 34f) * safeScale + metaRowDp
    // 2 lines title (40sp) + 1 line meta (max(17sp, 18dp)), no snippet (single row gap)
    val twoLineTitleOnlyDp = 40f * safeScale + metaRowDp
    // 1 line title (20sp) + 1 line meta (max(17sp, 18dp)), no snippet (single row gap)
    val oneLineTitleOnlyDp = 20f * safeScale + metaRowDp
    val baseSpec = when {
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 24f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 9f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 14f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 5f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 8f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleOneLineSnippetDp + 12f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 1,
            verticalPaddingDp = 4f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleOneLineSnippetDp + 6f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 1,
            verticalPaddingDp = 1f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleOnlyDp + 11f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 0,
            verticalPaddingDp = 4f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTitleOnlyDp + 6f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 0,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= oneLineTitleOnlyDp + 6f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            snippetMaxLines = 0,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        else -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            snippetMaxLines = 0,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
    }
    val singleLineTitleSnippetMaxLines = if (
        baseSpec.snippetMaxLines == 1 &&
        slotHeightDp >= oneLineTitleTwoLineSnippetDp + baseSpec.verticalPaddingDp * 2f + baseSpec.rowGapDp * 2f
    ) {
        2
    } else {
        baseSpec.snippetMaxLines
    }
    return baseSpec.copy(singleLineTitleSnippetMaxLines = singleLineTitleSnippetMaxLines)
}

internal fun resolveArticleSnippetMaxLines(
    titleLineCount: Int,
    snippetMaxLines: Int,
    singleLineTitleSnippetMaxLines: Int,
): Int {
    val base = snippetMaxLines.coerceIn(0, 2)
    if (base == 0) return 0
    val expanded = singleLineTitleSnippetMaxLines.coerceIn(base, 2)
    return if (titleLineCount <= 1) expanded else base
}

internal fun computeAdaptiveArticleRowsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    requestedRowsPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
): Int {
    val maxRows = requestedRowsPerPage.coerceAtLeast(ReaderViewModel.MIN_ARTICLES_PER_PAGE)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val minSlotDp = computeArticleMinSlotDp(safeScale)
    var fit = ((availableHeightDp + 1.01f) / (minSlotDp + 1f)).toInt()
    while (fit < maxRows && availableHeightDp + 0.01f >= minSlotDp * (fit + 1) + fit.toFloat()) {
        fit++
    }
    while (fit > 2 && availableHeightDp + 0.01f < minSlotDp * fit + (fit - 1).toFloat()) {
        fit--
    }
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

internal fun computeFeedUnseenScrollTailMinHeightDp(
    viewportHeightDp: Float,
    bottomChromePaddingDp: Float,
): Float {
    if (!viewportHeightDp.isFinite() || viewportHeightDp <= 0f) return 0f
    val safeBottom = bottomChromePaddingDp.takeIf { it.isFinite() && it > 0f } ?: 0f
    return (viewportHeightDp - safeBottom).coerceAtLeast(0f)
}
