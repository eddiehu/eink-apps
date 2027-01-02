package com.epod.reader.ui.screens

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.unit.dp
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.xray.XRayWordHitTester
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.findPageImageAltAt
import com.epod.reader.ui.components.findPageTapHit

internal enum class ReaderTapAction {
    OPEN_FOOTNOTE,
    JUMP_BACKLINK,
    OPEN_LINK_OR_EMBED,
    OPEN_TABLE_VIEWER,
    OPEN_IMAGE_VIEWER,
    PREV_PAGE,
    NEXT_PAGE,
    TOGGLE_OVERLAY,
}

internal data class ReaderTapDecision(
    val action: ReaderTapAction,
    val hitUrl: String? = null,
    val isArticleTitleLink: Boolean = false,
    val hitFootnoteId: String? = null,
    val backlinkBlockIndex: Int? = null,
    val backlinkCharOffset: Int = 0,
    val tableBlockIndex: Int? = null,
    val imageBlockIndex: Int? = null,
)

internal fun resolveReaderTapZoneAction(
    tapX: Float,
    viewportWidthPx: Int,
): ReaderTapAction {
    if (viewportWidthPx <= 0 || !tapX.isFinite()) return ReaderTapAction.TOGGLE_OVERLAY
    val third = viewportWidthPx / 3f
    return when {
        tapX < third -> ReaderTapAction.PREV_PAGE
        tapX > third * 2f -> ReaderTapAction.NEXT_PAGE
        else -> ReaderTapAction.TOGGLE_OVERLAY
    }
}

internal const val MIN_EXPOSED_READING_LINES = 5.5f

internal fun computeMinExposedReadingTextHeightDp(
    availableMiddleHeightDp: Float,
    fontSizeSp: Int,
    lineHeightMultiplier: Float,
    verticalMarginDp: Int,
    fontScale: Float = 1f,
): Float {
    val safeMiddle = (availableMiddleHeightDp.takeIf { it.isFinite() } ?: 320f).coerceAtLeast(160f)
    val safeFontSp = fontSizeSp.coerceIn(ReaderFormatting.MIN_FONT_SIZE_SP, ReaderFormatting.MAX_FONT_SIZE_SP)
    val safeLineHeight = (lineHeightMultiplier.takeIf { it.isFinite() } ?: 1.2f)
        .coerceIn(ReaderFormatting.MIN_LINE_HEIGHT, ReaderFormatting.MAX_LINE_HEIGHT)
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(0.85f, 1.5f)
    val topMarginReserve = verticalMarginDp.coerceIn(8, 24).toFloat()
    val rawTargetDp = (safeFontSp * safeScale * safeLineHeight * MIN_EXPOSED_READING_LINES) + topMarginReserve
    val maxAllowedExposedDp = (safeMiddle - 160f).coerceAtLeast(56f)
    return rawTargetDp.coerceIn(minOf(96f, maxAllowedExposedDp), maxAllowedExposedDp)
}

internal fun resolvePaginatedReaderTapDecision(
    tapX: Float,
    tapY: Float,
    viewportWidthPx: Int,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    showOverlay: Boolean,
    canOpenExternalUrls: Boolean,
    showFormattingSheet: Boolean = false,
    showLinkActionSheet: Boolean = false,
    showFootnoteBox: Boolean = false,
    showTableViewer: Boolean = false,
    showImageViewer: Boolean = false,
    showImageAltBox: Boolean = false,
    showWordLookupSheet: Boolean = false,
    allowLinkActionSheetWithoutBrowser: Boolean = false,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    density: Float = 1.5f,
): ReaderTapDecision {
    if (showOverlay ||
        showFormattingSheet ||
        showLinkActionSheet ||
        showFootnoteBox ||
        showTableViewer ||
        showImageViewer ||
        showImageAltBox ||
        showWordLookupSheet
    ) {
        return ReaderTapDecision(action = ReaderTapAction.TOGGLE_OVERLAY)
    }
    val includeExternal = canOpenExternalUrls || allowLinkActionSheetWithoutBrowser
    val hit = if (metrics.dualPane) {
        val target = resolveDualPaneTapTarget(
            tapX = tapX,
            metrics = metrics,
            hasRightPage = rightPage != null,
        )
        val allowImageViewer = target != null &&
            resolveReaderTapZoneAction(target.localTapX, metrics.paneWidthPx) == ReaderTapAction.TOGGLE_OVERLAY
        when (target?.paneIndex) {
            0 -> findPageTapHit(
                page = leftPage,
                tapX = target.localTapX,
                tapY = tapY,
                horizontalSlopPx = horizontalSlopPx,
                verticalSlopPx = verticalSlopPx,
                footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                includeFootnotesAndBacklinks = true,
                includeExternalLinks = includeExternal,
                includeImageViewer = allowImageViewer,
                density = density,
            )
            1 -> rightPage?.let {
                findPageTapHit(
                    page = it,
                    tapX = target.localTapX,
                    tapY = tapY,
                    horizontalSlopPx = horizontalSlopPx,
                    verticalSlopPx = verticalSlopPx,
                    footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                    footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                    includeFootnotesAndBacklinks = true,
                    includeExternalLinks = includeExternal,
                    includeImageViewer = allowImageViewer,
                    density = density,
                )
            }
            else -> null
        }
    } else {
        val allowImageViewer = resolveReaderTapZoneAction(tapX, viewportWidthPx) == ReaderTapAction.TOGGLE_OVERLAY
        findPageTapHit(
            page = leftPage,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
            footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
            footnoteVerticalSlopPx = footnoteVerticalSlopPx,
            includeFootnotesAndBacklinks = true,
            includeExternalLinks = includeExternal,
            includeImageViewer = allowImageViewer,
            density = density,
        )
    }
    when (hit) {
        is PageTapHit.Footnote -> return ReaderTapDecision(
            action = ReaderTapAction.OPEN_FOOTNOTE,
            hitFootnoteId = hit.footnoteId,
        )
        is PageTapHit.Backlink -> return ReaderTapDecision(
            action = ReaderTapAction.JUMP_BACKLINK,
            backlinkBlockIndex = hit.targetBlockIndex,
            backlinkCharOffset = hit.targetCharOffset,
        )
        is PageTapHit.TableViewer -> return ReaderTapDecision(
            action = ReaderTapAction.OPEN_TABLE_VIEWER,
            tableBlockIndex = hit.blockIndex,
        )
        is PageTapHit.ImageViewer -> return ReaderTapDecision(
            action = ReaderTapAction.OPEN_IMAGE_VIEWER,
            imageBlockIndex = hit.blockIndex,
        )
        is PageTapHit.ExternalLink -> {
            if (!(hit.isArticleTitleLink && !canOpenExternalUrls)) {
                return ReaderTapDecision(
                    action = ReaderTapAction.OPEN_LINK_OR_EMBED,
                    hitUrl = hit.url,
                    isArticleTitleLink = hit.isArticleTitleLink,
                )
            }
        }
        null -> Unit
    }
    return ReaderTapDecision(action = resolveReaderTapZoneAction(tapX, viewportWidthPx))
}

internal sealed interface PaginatedLongPressHit {
    data class ImageAlt(val imageAlt: ImageAltText) : PaginatedLongPressHit
    data class BookWord(val wordHit: PageWordHit) : PaginatedLongPressHit
}

internal fun resolvePaginatedReaderLongPressHit(
    tapX: Float,
    tapY: Float,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    parsedDoc: ParsedDocument?,
    isBook: Boolean,
    showOverlay: Boolean,
    showFormattingSheet: Boolean = false,
    showLinkActionSheet: Boolean = false,
    showFootnoteBox: Boolean = false,
    showTableViewer: Boolean = false,
    showImageViewer: Boolean = false,
    showImageAltBox: Boolean = false,
    showWordLookupSheet: Boolean = false,
): PaginatedLongPressHit? {
    if (showOverlay ||
        showFormattingSheet ||
        showLinkActionSheet ||
        showFootnoteBox ||
        showTableViewer ||
        showImageViewer ||
        showImageAltBox ||
        showWordLookupSheet
    ) {
        return null
    }
    val (targetPage, localTapX) = if (metrics.dualPane) {
        val target = resolveDualPaneTapTarget(
            tapX = tapX,
            metrics = metrics,
            hasRightPage = rightPage != null,
        ) ?: return null
        val page = when (target.paneIndex) {
            0 -> leftPage
            1 -> rightPage ?: return null
            else -> return null
        }
        page to target.localTapX
    } else {
        leftPage to tapX
    }
    findPageImageAltAt(
        page = targetPage,
        tapX = localTapX,
        tapY = tapY,
    )?.let { return PaginatedLongPressHit.ImageAlt(it) }

    if (isBook && parsedDoc != null) {
        XRayWordHitTester.findPageWordAt(
            page = targetPage,
            parsedDoc = parsedDoc,
            pageTapX = localTapX,
            pageTapY = tapY,
        )?.let { return PaginatedLongPressHit.BookWord(it) }
    }
    return null
}

internal data class DualPaneTapTarget(
    val paneIndex: Int,
    val localTapX: Float,
)

internal fun resolveDualPaneTapTarget(
    tapX: Float,
    metrics: PageLayoutMetrics,
    hasRightPage: Boolean,
): DualPaneTapTarget? {
    if (!metrics.dualPane || !tapX.isFinite()) return null
    val leftStart = metrics.outerHorizontalMarginPx.toFloat()
    val leftEnd = leftStart + metrics.paneWidthPx.toFloat()
    if (tapX in leftStart..leftEnd) {
        return DualPaneTapTarget(paneIndex = 0, localTapX = tapX - leftStart)
    }
    if (!hasRightPage) return null
    val rightStart = leftEnd + metrics.centerGutterPx.toFloat()
    val rightEnd = rightStart + metrics.paneWidthPx.toFloat()
    if (tapX in rightStart..rightEnd) {
        return DualPaneTapTarget(paneIndex = 1, localTapX = tapX - rightStart)
    }
    return null
}

internal fun resolveStatusStripPageIndex(
    currentPage: Int,
    pageCount: Int,
    dualPane: Boolean,
): Int {
    if (pageCount <= 0) return 0
    val lastIdx = pageCount - 1
    if (!dualPane) return currentPage.coerceIn(0, lastIdx)
    val spreadStart = (currentPage.coerceIn(0, lastIdx)).let { it - (it % 2) }
    return minOf(spreadStart + 1, lastIdx)
}

internal fun resolveActiveReaderCharOffset(
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    dualPane: Boolean,
): Int {
    val pages = paginatedDocument?.pages ?: return 0
    if (pages.isEmpty()) return 0
    val effectiveIdx = resolveStatusStripPageIndex(
        currentPage = currentPage,
        pageCount = pages.size,
        dualPane = dualPane,
    )
    val pageObj = pages.getOrNull(effectiveIdx) ?: return 0
    return (pageObj.endCharOffset - 1).coerceAtLeast(pageObj.startCharOffset)
}

internal fun shouldPaginatedTapAwaitDoubleTapFetch(
    decision: ReaderTapDecision,
    canFetchFullArticle: Boolean,
    hasBlockingOverlay: Boolean,
): Boolean = canFetchFullArticle &&
    !hasBlockingOverlay &&
    decision.action == ReaderTapAction.TOGGLE_OVERLAY

internal suspend fun PointerInputScope.detectReaderTapGestures(
    onLongPress: ((Offset) -> Unit)? = null,
    onTap: (Offset) -> Unit,
    onDoubleTap: ((Offset) -> Unit)? = null,
    shouldAwaitDoubleTap: (Offset) -> Boolean = { true },
) {
    val doubleTapSlopPx = 100.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = true)
        var longPressFired = false
        val firstUp = try {
            withTimeout(viewConfiguration.longPressTimeoutMillis) {
                waitForUpOrCancellation()
            }
        } catch (_: PointerEventTimeoutCancellationException) {
            longPressFired = true
            null
        }
        if (longPressFired) {
            if (onLongPress != null) {
                onLongPress(down.position)
            }
            consumeUntilUp()
            return@awaitEachGesture
        }
        if (firstUp == null) {
            return@awaitEachGesture
        }
        firstUp.consume()
        if (onDoubleTap == null || !shouldAwaitDoubleTap(firstUp.position)) {
            onTap(firstUp.position)
            return@awaitEachGesture
        }
        val secondDown = awaitSecondDown(firstUp)
        if (secondDown == null) {
            onTap(firstUp.position)
            return@awaitEachGesture
        }
        var secondLongPressFired = false
        val secondUp = try {
            withTimeout(viewConfiguration.longPressTimeoutMillis) {
                waitForUpOrCancellation()
            }
        } catch (_: PointerEventTimeoutCancellationException) {
            secondLongPressFired = true
            null
        }
        if (secondLongPressFired) {
            if (onLongPress != null) {
                onLongPress(secondDown.position)
            }
            consumeUntilUp()
            return@awaitEachGesture
        }
        if (secondUp == null) {
            return@awaitEachGesture
        }
        secondUp.consume()
        val dx = secondUp.position.x - firstUp.position.x
        val dy = secondUp.position.y - firstUp.position.y
        val withinDoubleTapSlop = (dx * dx + dy * dy) <= (doubleTapSlopPx * doubleTapSlopPx)
        if (withinDoubleTapSlop && shouldAwaitDoubleTap(secondUp.position)) {
            onDoubleTap(secondUp.position)
        } else if (!shouldAwaitDoubleTap(secondUp.position)) {
            onTap(secondUp.position)
        } else {
            onTap(firstUp.position)
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitSecondDown(
    firstUp: PointerInputChange,
): PointerInputChange? = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
    val minUptime = firstUp.uptimeMillis + viewConfiguration.doubleTapMinTimeMillis
    var change: PointerInputChange
    do {
        change = awaitFirstDown(requireUnconsumed = true)
    } while (change.uptimeMillis < minUptime)
    change
}

private suspend fun AwaitPointerEventScope.consumeUntilUp() {
    do {
        val event = awaitPointerEvent()
        event.changes.forEach { it.consume() }
    } while (event.changes.any { it.pressed })
}
