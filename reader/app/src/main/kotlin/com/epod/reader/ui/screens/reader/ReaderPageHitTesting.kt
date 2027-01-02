package com.epod.reader.ui.components

import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.resolveImageAltDisplay

internal data class PageLinkHit(
    val url: String,
    val isArticleTitleLink: Boolean = false,
)

internal sealed interface PageTapHit {
    data class ExternalLink(
        val url: String,
        val isArticleTitleLink: Boolean = false,
    ) : PageTapHit

    data class Footnote(
        val footnoteId: String,
    ) : PageTapHit

    data class Backlink(
        val targetBlockIndex: Int,
        val targetCharOffset: Int,
    ) : PageTapHit

    data class TableViewer(
        val blockIndex: Int,
    ) : PageTapHit

    data class ImageViewer(
        val blockIndex: Int,
    ) : PageTapHit
}

internal fun findPageLinkOrEmbedHit(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
): PageLinkHit? {
    val hit = findPageTapHit(
        page = page,
        tapX = tapX,
        tapY = tapY,
        horizontalSlopPx = horizontalSlopPx,
        verticalSlopPx = verticalSlopPx,
        includeFootnotesAndBacklinks = false,
        includeExternalLinks = true,
        includeTableViewer = false,
    ) as? PageTapHit.ExternalLink ?: return null
    return PageLinkHit(url = hit.url, isArticleTitleLink = hit.isArticleTitleLink)
}

internal fun findPageTapHit(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    includeFootnotesAndBacklinks: Boolean = true,
    includeExternalLinks: Boolean = true,
    includeTableViewer: Boolean = true,
    includeImageViewer: Boolean = false,
    density: Float = 1.5f,
): PageTapHit? {
    if (includeExternalLinks) {
        val embedHit = page.items
            .filterIsInstance<PageSlice.EmbedSlice>()
            .firstOrNull { slice ->
                tapX >= slice.xPx &&
                    tapX <= slice.xPx + slice.widthPx &&
                    tapY >= slice.yPx &&
                    tapY <= slice.yPx + slice.heightPx
            }
        if (embedHit != null) {
            if (embedHit.measuredBody != null && embedHit.bodyLinks.isNotEmpty() && embedHit.bodyHeightPx > 0) {
                val innerW = (embedHit.widthPx - embedHit.paddingPx * 2).coerceAtLeast(24)
                val bodyMatch = AndroidStaticLayoutMeasurer.findLinkMatchAt(
                    measuredParagraph = embedHit.measuredBody,
                    firstLine = embedHit.bodyFirstLine,
                    lastLine = embedHit.bodyLastLine,
                    xPx = embedEmbedX(embedHit),
                    yPx = embedHit.yPx + embedHit.bodyTopOffsetPx,
                    widthPx = innerW,
                    heightPx = embedHit.bodyHeightPx,
                    links = embedHit.bodyLinks,
                    blockLinkUrl = null,
                    tapX = tapX,
                    tapY = tapY,
                    horizontalSlopPx = 1f,
                    verticalSlopPx = 0f,
                )
                if (bodyMatch != null) {
                    return PageTapHit.ExternalLink(url = bodyMatch.url, isArticleTitleLink = false)
                }
            }
            return PageTapHit.ExternalLink(url = embedHit.url, isArticleTitleLink = false)
        }
        val imageHit = page.items
            .filterIsInstance<PageSlice.ImageSlice>()
            .firstOrNull { slice ->
                slice.linkUrl != null &&
                    tapX >= slice.xPx &&
                    tapX <= slice.xPx + slice.widthPx &&
                    tapY >= slice.yPx &&
                    tapY <= slice.yPx + slice.heightPx
            }
        val imageUrl = imageHit?.linkUrl
        if (imageUrl != null) {
            return PageTapHit.ExternalLink(url = imageUrl, isArticleTitleLink = false)
        }
    }

    val tableSlices = page.items.filterIsInstance<PageSlice.TableSlice>()
    if (includeTableViewer && tableSlices.isNotEmpty()) {
        for (slice in tableSlices) {
            val viewerHit = findTableSliceTapHit(
                slice = slice,
                tapX = tapX,
                tapY = tapY,
                includeFootnotesAndBacklinks = false,
                includeExternalLinks = false,
                includeTableViewer = true,
                density = density,
            )
            if (viewerHit is PageTapHit.TableViewer) {
                return viewerHit
            }
        }
    }

    val textSlices = page.items.filterIsInstance<PageSlice.TextSlice>()
    if (textSlices.isNotEmpty() || tableSlices.isNotEmpty()) {
        fun bestTextOrTableHit(
            fnHSlop: Float,
            fnVSlop: Float,
            linkHSlop: Float,
            linkVSlop: Float,
        ): PageTapHit? {
            var bestHit: PageTapHit? = null
            var bestDist = Float.POSITIVE_INFINITY
            var bestPriority = Int.MAX_VALUE // 0 = footnote, 1 = backlink, 2 = link

            fun consider(hit: PageTapHit, distSq: Float, priority: Int) {
                if (distSq < bestDist || (distSq == bestDist && priority < bestPriority)) {
                    bestDist = distSq
                    bestHit = hit
                    bestPriority = priority
                }
            }

            if (includeFootnotesAndBacklinks) {
                for (slice in textSlices) {
                    AndroidStaticLayoutMeasurer.findFootnoteMatchAt(
                        slice = slice,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = fnHSlop,
                        verticalSlopPx = fnVSlop,
                    )?.let { consider(PageTapHit.Footnote(it.footnoteId), it.distanceSq, 0) }
                    AndroidStaticLayoutMeasurer.findBacklinkMatchAt(
                        slice = slice,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = fnHSlop,
                        verticalSlopPx = fnVSlop,
                    )?.let {
                        consider(
                            PageTapHit.Backlink(it.targetBlockIndex, it.targetCharOffset),
                            it.distanceSq,
                            1,
                        )
                    }
                }
            }
            if (includeExternalLinks) {
                for (slice in textSlices) {
                    AndroidStaticLayoutMeasurer.findLinkMatchAt(
                        slice = slice,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = linkHSlop,
                        verticalSlopPx = linkVSlop,
                    )?.let {
                        consider(
                            PageTapHit.ExternalLink(it.url, it.isBlockLink),
                            it.distanceSq,
                            2,
                        )
                    }
                }
            }
            for (slice in tableSlices) {
                findTableSliceTapHit(
                    slice = slice,
                    tapX = tapX,
                    tapY = tapY,
                    horizontalSlopPx = linkHSlop,
                    verticalSlopPx = linkVSlop,
                    footnoteHorizontalSlopPx = fnHSlop,
                    footnoteVerticalSlopPx = fnVSlop,
                    includeFootnotesAndBacklinks = includeFootnotesAndBacklinks,
                    includeExternalLinks = includeExternalLinks,
                    includeTableViewer = false,
                    density = density,
                )?.let { tableHit ->
                    val prio = when (tableHit) {
                        is PageTapHit.Footnote -> 0
                        is PageTapHit.Backlink -> 1
                        is PageTapHit.ExternalLink -> 2
                        is PageTapHit.TableViewer,
                        is PageTapHit.ImageViewer,
                        -> -1
                    }
                    if (bestHit == null || prio < bestPriority) {
                        bestHit = tableHit
                        bestPriority = prio
                    }
                }
            }
            return bestHit
        }

        bestTextOrTableHit(fnHSlop = 1f, fnVSlop = 0f, linkHSlop = 1f, linkVSlop = 0f)?.let { return it }

        val hasSlop = horizontalSlopPx > 1f ||
            verticalSlopPx > 0f ||
            footnoteHorizontalSlopPx > 1f ||
            footnoteVerticalSlopPx > 0f
        if (hasSlop) {
            bestTextOrTableHit(
                fnHSlop = maxOf(1f, footnoteHorizontalSlopPx),
                fnVSlop = maxOf(0f, footnoteVerticalSlopPx),
                linkHSlop = maxOf(1f, horizontalSlopPx),
                linkVSlop = maxOf(0f, verticalSlopPx),
            )?.let { return it }
        }
    }

    if (includeImageViewer) {
        val viewerImage = page.items
            .filterIsInstance<PageSlice.ImageSlice>()
            .firstOrNull { slice ->
                slice.linkUrl == null &&
                    slice.widthPx >= 48 &&
                    slice.heightPx >= 48 &&
                    (!slice.localPath.isNullOrBlank() || slice.intrinsicWidthPx >= 48) &&
                    tapX >= slice.xPx &&
                    tapX <= slice.xPx + slice.widthPx &&
                    tapY >= slice.yPx &&
                    tapY <= slice.yPx + slice.heightPx
            }
        if (viewerImage != null) {
            return PageTapHit.ImageViewer(blockIndex = viewerImage.blockIndex)
        }
    }
    return null
}

internal fun findPageImageAltAt(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
): ImageAltText? {
    if (!tapX.isFinite() || !tapY.isFinite()) return null
    for (slice in page.items) {
        if (slice !is PageSlice.ImageSlice) continue
        if (tapX >= slice.xPx &&
            tapX <= slice.xPx + slice.widthPx &&
            tapY >= slice.yPx &&
            tapY <= slice.yPx + slice.heightPx
        ) {
            resolveImageAltDisplay(slice.alt, slice.title)?.let { return it }
        }
    }
    return null
}

private fun embedEmbedX(slice: PageSlice.EmbedSlice): Int = slice.xPx + slice.paddingPx
