package com.epod.reader.engine

import com.epod.reader.engine.PageFooterAndSpreadBalancer.filterBacklinksForRange
import com.epod.reader.engine.PageFooterAndSpreadBalancer.filterFootnotesForRange
import com.epod.reader.engine.PageFooterAndSpreadBalancer.filterLinksForRange
import com.epod.reader.engine.PageFooterAndSpreadBalancer.rebalanceFinalPageForFooter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val PARAGRAPH_GAP_EM = 0.65f
internal const val IMAGE_CAPTION_GAP_EM = 0.38f
internal const val INLINE_GLYPH_SIZE_EM = 1.2f

class PageLayoutEngine(
    private val measurer: ParagraphMeasurer,
    private val maxCachedLayouts: Int = DEFAULT_MAX_CACHED_LAYOUTS,
    private val maxCachedChars: Int = DEFAULT_MAX_CACHED_CHARS,
    private val imageGutterResolver: ImageGutterResolver? = null,
) {
    private data class PlannedImageStrip(
        val srcTopPx: Int,
        val srcHeightPx: Int,
        val drawWidthPx: Int,
        val drawHeightPx: Int,
        val hasOverlapFromPrevious: Boolean,
        val overlapFractionFromPrevious: Float,
        val startsOnNewPage: Boolean,
    )

    private data class CacheKey(
        val docId: String,
        val contentStamp: Int,
        val widthPx: Int,
        val heightPx: Int,
        val densityBits: Int,
        val scaledDensityBits: Int,
        val footerReservePx: Int,
        val formatting: ReaderFormatting,
        val cutoutInsets: DisplayCutoutInsets,
        val dualPane: Boolean,
        val centerGutterDpBits: Int,
        val enableWideTableHorizontalScroll: Boolean,
        val enableContinuousTallImageStrips: Boolean,
    )

    private data class NormalizedLayoutKey(
        val safeWidth: Int,
        val safeHeight: Int,
        val safeFooterReserve: Int,
        val safeCenterGutterDp: Float,
        val safeDensity: Float,
        val safeScaledDensity: Float,
        val cacheKey: CacheKey,
    )

    private val lruCache = LinkedHashMap<CacheKey, PaginatedDocument>(16, 0.75f, true)
    private var cachedCharsTotal: Long = 0L
    private var cacheEpoch: Long = 0L

    private fun resolveNormalizedKey(
        docId: String,
        contentStamp: Int,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        density: Float,
        scaledDensity: Float,
        finalPageFooterReservePx: Int,
        cutoutInsets: DisplayCutoutInsets,
        dualPane: Boolean,
        centerGutterDp: Float,
        enableWideTableHorizontalScroll: Boolean,
        enableContinuousTallImageStrips: Boolean,
    ): NormalizedLayoutKey {
        val safeWidth = viewportWidthPx.coerceAtLeast(160)
        val safeHeight = viewportHeightPx.coerceAtLeast(200)
        val safeFooterReserve = finalPageFooterReservePx.coerceIn(0, safeHeight / 2)
        val safeCenterGutterDp = centerGutterDp.takeIf { it.isFinite() && it >= 0f } ?: DEFAULT_DUAL_PANE_GUTTER_DP
        val safeDensity = density.coerceAtLeast(0.5f)
        val safeScaledDensity = scaledDensity.coerceAtLeast(0.5f)
        val key = CacheKey(
            docId = docId,
            contentStamp = contentStamp,
            widthPx = safeWidth,
            heightPx = safeHeight,
            densityBits = density.toRawBits(),
            scaledDensityBits = scaledDensity.toRawBits(),
            footerReservePx = safeFooterReserve,
            formatting = formatting,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDpBits = safeCenterGutterDp.toRawBits(),
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
        )
        return NormalizedLayoutKey(
            safeWidth = safeWidth,
            safeHeight = safeHeight,
            safeFooterReserve = safeFooterReserve,
            safeCenterGutterDp = safeCenterGutterDp,
            safeDensity = safeDensity,
            safeScaledDensity = safeScaledDensity,
            cacheKey = key,
        )
    }

    fun paginate(
        doc: ParsedDocument,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        density: Float = 1f,
        scaledDensity: Float = density,
        finalPageFooterReservePx: Int = 0,
        contentStamp: Int = doc.contentStamp,
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
        dualPane: Boolean = false,
        centerGutterDp: Float = DEFAULT_DUAL_PANE_GUTTER_DP,
        enableWideTableHorizontalScroll: Boolean = false,
        enableContinuousTallImageStrips: Boolean = enableWideTableHorizontalScroll,
        isCancelled: () -> Boolean = { false },
    ): PaginatedDocument {
        val normalized = resolveNormalizedKey(
            docId = doc.docId,
            contentStamp = contentStamp,
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            formatting = formatting,
            density = density,
            scaledDensity = scaledDensity,
            finalPageFooterReservePx = finalPageFooterReservePx,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDp = centerGutterDp,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
        )
        val (cached, startEpoch) = getCachedOrEvictForIncoming(normalized.cacheKey, doc.totalChars)
        if (cached != null) return cached

        val computed = computeLayout(
            doc = doc,
            viewportWidthPx = normalized.safeWidth,
            viewportHeightPx = normalized.safeHeight,
            formatting = formatting,
            density = normalized.safeDensity,
            scaledDensity = normalized.safeScaledDensity,
            finalPageFooterReservePx = normalized.safeFooterReserve,
            contentStamp = contentStamp,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDp = normalized.safeCenterGutterDp,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
            isCancelled = isCancelled,
        )
        return putInCache(normalized.cacheKey, computed, expectedEpoch = startEpoch)
    }

    suspend fun paginateProgressive(
        doc: ParsedDocument,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        targetCharOffset: Int = 0,
        density: Float = 1f,
        scaledDensity: Float = density,
        finalPageFooterReservePx: Int = 0,
        contentStamp: Int = doc.contentStamp,
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
        dualPane: Boolean = false,
        centerGutterDp: Float = DEFAULT_DUAL_PANE_GUTTER_DP,
        enableWideTableHorizontalScroll: Boolean = false,
        enableContinuousTallImageStrips: Boolean = enableWideTableHorizontalScroll,
        parallelism: Int = DEFAULT_CHAPTER_PARALLELISM,
        layoutDispatcher: CoroutineDispatcher = Dispatchers.Default,
        onPartial: suspend (PaginatedDocument) -> Unit = {},
    ): PaginatedDocument {
        val callContext = currentCoroutineContext()
        callContext.ensureActive()

        val normalized = resolveNormalizedKey(
            docId = doc.docId,
            contentStamp = contentStamp,
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            formatting = formatting,
            density = density,
            scaledDensity = scaledDensity,
            finalPageFooterReservePx = finalPageFooterReservePx,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDp = centerGutterDp,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
        )
        val (cached, startEpoch) = getCachedOrEvictForIncoming(normalized.cacheKey, doc.totalChars)
        if (cached != null) return cached

        val safeWidth = normalized.safeWidth
        val safeHeight = normalized.safeHeight
        val safeFooterReserve = normalized.safeFooterReserve
        val safeCenterGutterDp = normalized.safeCenterGutterDp
        val safeDensity = normalized.safeDensity
        val safeScaledDensity = normalized.safeScaledDensity
        val key = normalized.cacheKey

        val chapters = partitionIntoChapters(doc)
        if (chapters.size <= 1) {
            val computed = computeLayout(
                doc = doc,
                viewportWidthPx = safeWidth,
                viewportHeightPx = safeHeight,
                formatting = formatting,
                density = safeDensity,
                scaledDensity = safeScaledDensity,
                finalPageFooterReservePx = safeFooterReserve,
                contentStamp = contentStamp,
                cutoutInsets = cutoutInsets,
                dualPane = dualPane,
                centerGutterDp = safeCenterGutterDp,
                enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
                enableContinuousTallImageStrips = enableContinuousTallImageStrips,
                isCancelled = { !callContext.isActive },
            )
            callContext.ensureActive()
            return putInCache(key, computed, expectedEpoch = startEpoch)
        }

        val geometry = resolveLayoutGeometry(
            doc = doc,
            viewportWidthPx = safeWidth,
            viewportHeightPx = safeHeight,
            formatting = formatting,
            density = safeDensity,
            scaledDensity = safeScaledDensity,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDp = safeCenterGutterDp,
        )

        val clampedTarget = targetCharOffset.coerceIn(0, doc.totalChars)
        val targetChapterIdx = findChapterIndexForCharOffset(chapters, clampedTarget)
        val targetSegment = chapters[targetChapterIdx]

        val targetRawPages = layoutChapterSegment(
            doc = doc,
            segment = targetSegment,
            geometry = geometry,
            formatting = formatting,
            density = safeDensity,
            scaledDensity = safeScaledDensity,
            finalPageFooterReservePx = safeFooterReserve,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
            isCancelled = { !callContext.isActive },
        )

        val partialDoc = materializePartialDocument(
            doc = doc,
            targetChapterIdx = targetChapterIdx,
            segment = targetSegment,
            targetRawPages = targetRawPages,
            geometry = geometry,
            contentStamp = contentStamp,
        )
        callContext.ensureActive()
        onPartial(partialDoc)

        val remainingIndices = ArrayList<Int>(chapters.size - 1)
        var delta = 1
        while (remainingIndices.size < chapters.size - 1) {
            val forward = targetChapterIdx + delta
            if (forward < chapters.size) remainingIndices.add(forward)
            val backward = targetChapterIdx - delta
            if (backward >= 0) remainingIndices.add(backward)
            delta++
        }

        val chapterRawPages = arrayOfNulls<ArrayList<PageBuilder>>(chapters.size)
        chapterRawPages[targetChapterIdx] = targetRawPages

        if (remainingIndices.isNotEmpty()) {
            val nextWorkIndex = AtomicInteger(0)
            val workerCount = minOf(parallelism.coerceAtLeast(1), remainingIndices.size)
            coroutineScope {
                repeat(workerCount) {
                    launch(layoutDispatcher) {
                        val workerContext = currentCoroutineContext()
                        workerContext.ensureActive()
                        val workerMeasurer = measurer.forLayoutPass()
                        while (true) {
                            workerContext.ensureActive()
                            val pos = nextWorkIndex.getAndIncrement()
                            if (pos >= remainingIndices.size) break
                            val chIdx = remainingIndices[pos]
                            chapterRawPages[chIdx] = layoutChapterSegment(
                                doc = doc,
                                segment = chapters[chIdx],
                                geometry = geometry,
                                formatting = formatting,
                                density = safeDensity,
                                scaledDensity = safeScaledDensity,
                                finalPageFooterReservePx = safeFooterReserve,
                                enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
                                enableContinuousTallImageStrips = enableContinuousTallImageStrips,
                                isCancelled = { !workerContext.isActive },
                                passMeasurer = workerMeasurer,
                            )
                        }
                    }
                }
            }
        }

        callContext.ensureActive()
        val totalRawPages = chapterRawPages.sumOf { it!!.size }
        val stitchedRawPages = ArrayList<PageBuilder>(maxOf(1, totalRawPages))
        val explicitBreakStartPages = LinkedHashSet<Int>().apply { add(0) }
        var lastNonEmptyChapterIdx = -1
        for (chIdx in chapters.indices) {
            val segPages = chapterRawPages[chIdx]!!
            if (segPages.isEmpty()) continue
            if (chIdx > 0) {
                explicitBreakStartPages.add(stitchedRawPages.size)
            }
            stitchedRawPages.addAll(segPages)
            lastNonEmptyChapterIdx = chIdx
        }
        if (stitchedRawPages.isEmpty()) {
            stitchedRawPages.add(PageBuilder(geometry.contentTopPx))
        } else if (safeFooterReserve > 0 && lastNonEmptyChapterIdx != chapters.lastIndex) {
            val maxFinalBottomPx = geometry.contentBottomLimitPx - safeFooterReserve
            val lastPage = stitchedRawPages.last()
            if (lastPage.contentBottomPx > maxFinalBottomPx) {
                rebalanceFinalPageForFooter(
                    doc = doc,
                    rawPages = stitchedRawPages,
                    contentTopPx = geometry.contentTopPx,
                    maxFinalBottomPx = maxFinalBottomPx,
                )
            }
        }

        val completeDoc = materializeCompleteDocument(
            doc = doc,
            rawPages = stitchedRawPages,
            explicitBreakStartPages = explicitBreakStartPages,
            geometry = geometry,
            contentStamp = contentStamp,
        )
        callContext.ensureActive()
        return putInCache(key, completeDoc, expectedEpoch = startEpoch)
    }

    private fun getCachedOrEvictForIncoming(key: CacheKey, incomingTotalChars: Int): Pair<PaginatedDocument?, Long> {
        synchronized(lruCache) {
            lruCache[key]?.let { return it to cacheEpoch }
            val incomingChars = incomingTotalChars.coerceAtLeast(1).toLong()
            if (maxCachedLayouts <= 0) {
                lruCache.clear()
                cachedCharsTotal = 0L
            } else {
                val iter = lruCache.entries.iterator()
                while (iter.hasNext() &&
                    (lruCache.size >= maxCachedLayouts || incomingChars + cachedCharsTotal > maxCachedChars.toLong())
                ) {
                    val eldest = iter.next()
                    cachedCharsTotal -= eldest.value.totalChars.coerceAtLeast(1).toLong()
                    iter.remove()
                }
                cachedCharsTotal = cachedCharsTotal.coerceAtLeast(0L)
            }
            return null to cacheEpoch
        }
    }

    private fun putInCache(key: CacheKey, computed: PaginatedDocument, expectedEpoch: Long): PaginatedDocument {
        synchronized(lruCache) {
            if (cacheEpoch != expectedEpoch) {
                return computed
            }
            if (maxCachedLayouts <= 0) {
                lruCache.clear()
                cachedCharsTotal = 0L
                return computed
            }
            val addedChars = computed.totalChars.coerceAtLeast(1).toLong()
            lruCache.remove(key)?.let { prev ->
                cachedCharsTotal -= prev.totalChars.coerceAtLeast(1).toLong()
            }
            lruCache[key] = computed
            cachedCharsTotal += addedChars

            val iter = lruCache.entries.iterator()
            while (iter.hasNext() && lruCache.size > 1 &&
                (lruCache.size > maxCachedLayouts || cachedCharsTotal > maxCachedChars.toLong())
            ) {
                val eldest = iter.next()
                cachedCharsTotal -= eldest.value.totalChars.coerceAtLeast(1).toLong()
                iter.remove()
            }
            cachedCharsTotal = cachedCharsTotal.coerceAtLeast(0L)
        }
        return computed
    }

    fun evictDocument(docId: String) {
        synchronized(lruCache) {
            cacheEpoch++
            val iter = lruCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.docId == docId) {
                    cachedCharsTotal -= entry.value.totalChars.coerceAtLeast(1).toLong()
                    iter.remove()
                }
            }
            if (lruCache.isEmpty()) cachedCharsTotal = 0L
        }
    }

    fun evictExcept(docId: String) {
        synchronized(lruCache) {
            cacheEpoch++
            val iter = lruCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.docId != docId) {
                    cachedCharsTotal -= entry.value.totalChars.coerceAtLeast(1).toLong()
                    iter.remove()
                }
            }
            if (lruCache.isEmpty()) cachedCharsTotal = 0L
        }
    }

    fun clearCache() {
        synchronized(lruCache) {
            cacheEpoch++
            lruCache.clear()
            cachedCharsTotal = 0L
        }
    }

    private data class ChapterSegment(
        val startBlockIndex: Int,
        val endBlockIndexExclusive: Int,
        val startCharOffset: Int,
        val endCharOffset: Int,
        val isLastChapter: Boolean,
    )

    private data class LayoutGeometry(
        val contentLeftPx: Int,
        val contentWidthPx: Int,
        val contentTopPx: Int,
        val contentBottomLimitPx: Int,
        val fullPageBudgetPx: Int,
        val layoutMetrics: PageLayoutMetrics,
        val bodyTextSizePx: Float,
        val bodyLineApproxPx: Int,
        val paragraphGapPx: Int,
        val imageCaptionGapPx: Int,
        val headingTopGapPx: Int,
        val headingBottomGapPx: Int,
        val sortedToc: List<Pair<Int, String>>,
    ) {
        fun resolveChapterTitle(charOffset: Int): String? {
            if (sortedToc.isEmpty()) return null
            var active: String? = null
            for ((tocChar, title) in sortedToc) {
                if (tocChar <= charOffset) {
                    active = title
                } else {
                    break
                }
            }
            return active ?: sortedToc.first().second
        }
    }

    private fun partitionIntoChapters(doc: ParsedDocument): List<ChapterSegment> {
        val blocks = doc.blocks
        if (blocks.isEmpty()) return emptyList()
        val rawRanges = ArrayList<Pair<Int, Int>>()
        var segStart = -1
        for (i in blocks.indices) {
            if (blocks[i] === DocBlock.PageBreak) {
                if (segStart >= 0) {
                    rawRanges.add(segStart to i)
                    segStart = -1
                }
            } else if (segStart < 0) {
                segStart = i
            }
        }
        if (segStart >= 0) {
            rawRanges.add(segStart to blocks.size)
        }
        if (rawRanges.isEmpty()) return emptyList()
        val lastIdx = rawRanges.lastIndex
        return rawRanges.mapIndexed { idx, (startIdx, endExclusive) ->
            val isLast = (idx == lastIdx)
            val startChar = doc.blockStartOffsets[startIdx]
            val endChar = if (isLast) {
                doc.totalChars
            } else {
                doc.blockStartOffsets[endExclusive]
            }
            ChapterSegment(
                startBlockIndex = startIdx,
                endBlockIndexExclusive = endExclusive,
                startCharOffset = startChar,
                endCharOffset = endChar,
                isLastChapter = isLast,
            )
        }
    }

    private fun findChapterIndexForCharOffset(chapters: List<ChapterSegment>, charOffset: Int): Int {
        if (chapters.size <= 1) return 0
        if (charOffset >= chapters.last().startCharOffset) return chapters.lastIndex
        var idx = 0
        for (i in chapters.indices) {
            if (chapters[i].startCharOffset <= charOffset) {
                idx = i
            } else {
                break
            }
        }
        return idx
    }

    private fun resolveLayoutGeometry(
        doc: ParsedDocument,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        density: Float,
        scaledDensity: Float,
        cutoutInsets: DisplayCutoutInsets,
        dualPane: Boolean,
        centerGutterDp: Float,
    ): LayoutGeometry {
        val symCutoutHPx = maxOf(cutoutInsets.leftPx.coerceAtLeast(0), cutoutInsets.rightPx.coerceAtLeast(0))
        val cutoutTopPx = cutoutInsets.topPx.coerceAtLeast(0)
        val cutoutBottomPx = cutoutInsets.bottomPx.coerceAtLeast(0)
        val cutoutBufferPx = (4f * density).roundToInt()
        val minCutoutHPx = if (symCutoutHPx > 0) symCutoutHPx + cutoutBufferPx else 0
        val minCutoutTopPx = if (cutoutTopPx > 0) cutoutTopPx + cutoutBufferPx else 0
        val minCutoutBottomPx = if (cutoutBottomPx > 0) cutoutBottomPx + cutoutBufferPx else 0

        val userHPx = (formatting.horizontalMarginDp * density).roundToInt()
        val userVPx = (formatting.verticalMarginDp * density).roundToInt()
        val maxHPx = if (dualPane) {
            (viewportWidthPx * 0.20f).roundToInt().coerceAtLeast(8)
        } else {
            (viewportWidthPx * 0.35f).roundToInt().coerceAtLeast(8)
        }
        val maxVPx = (viewportHeightPx * 0.25f).roundToInt().coerceAtLeast(6)
        val hPadPx = maxOf(userHPx, minCutoutHPx).coerceIn(8, maxHPx)
        val topPadPx = maxOf(userVPx, minCutoutTopPx).coerceIn(6, maxVPx)
        val bottomPadPx = maxOf(userVPx, minCutoutBottomPx).coerceIn(6, maxVPx)

        val contentLeftPx: Int
        val contentWidthPx: Int
        val layoutMetrics: PageLayoutMetrics
        if (dualPane) {
            val minGutterPx = (16f * density).roundToInt().coerceAtLeast(1)
            val maxGutterPx = (viewportWidthPx * 0.15f).roundToInt().coerceAtLeast(minGutterPx)
            val gutterPx = maxOf((centerGutterDp * density).roundToInt(), (hPadPx * 0.75f).roundToInt())
                .coerceIn(minGutterPx, maxGutterPx)
            val paneWidthPx = ((viewportWidthPx - 2 * hPadPx - gutterPx) / 2).coerceAtLeast(64)
            contentLeftPx = 0
            contentWidthPx = paneWidthPx
            layoutMetrics = PageLayoutMetrics(
                dualPane = true,
                outerHorizontalMarginPx = hPadPx,
                outerVerticalMarginPx = topPadPx,
                centerGutterPx = gutterPx,
                paneWidthPx = paneWidthPx,
                outerBottomMarginPx = bottomPadPx,
            )
        } else {
            contentLeftPx = hPadPx
            contentWidthPx = (viewportWidthPx - 2 * hPadPx).coerceAtLeast(64)
            layoutMetrics = PageLayoutMetrics(
                dualPane = false,
                outerHorizontalMarginPx = hPadPx,
                outerVerticalMarginPx = topPadPx,
                centerGutterPx = 0,
                paneWidthPx = viewportWidthPx,
                outerBottomMarginPx = bottomPadPx,
            )
        }
        val contentTopPx = topPadPx
        val contentBottomLimitPx = (viewportHeightPx - bottomPadPx).coerceAtLeast(contentTopPx + 64)
        val fullPageBudgetPx = contentBottomLimitPx - contentTopPx

        val bodyTextSizePx = (formatting.fontSizeSp * scaledDensity).coerceAtLeast(10f)
        val bodyLineApproxPx = ceil(bodyTextSizePx * formatting.lineHeightMultiplier).toInt().coerceAtLeast(12)
        val paragraphGapPx = (bodyTextSizePx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
        val imageCaptionGapPx = (bodyTextSizePx * IMAGE_CAPTION_GAP_EM).roundToInt().coerceAtLeast(4)
        val headingTopGapPx = (bodyTextSizePx * 0.85f).roundToInt().coerceAtLeast(8)
        val headingBottomGapPx = (bodyTextSizePx * 0.35f).roundToInt().coerceAtLeast(4)

        val sortedToc = doc.toc.map { entry ->
            doc.globalCharOffset(entry.blockIndex, entry.charOffset) to entry.title
        }.sortedBy { it.first }

        return LayoutGeometry(
            contentLeftPx = contentLeftPx,
            contentWidthPx = contentWidthPx,
            contentTopPx = contentTopPx,
            contentBottomLimitPx = contentBottomLimitPx,
            fullPageBudgetPx = fullPageBudgetPx,
            layoutMetrics = layoutMetrics,
            bodyTextSizePx = bodyTextSizePx,
            bodyLineApproxPx = bodyLineApproxPx,
            paragraphGapPx = paragraphGapPx,
            imageCaptionGapPx = imageCaptionGapPx,
            headingTopGapPx = headingTopGapPx,
            headingBottomGapPx = headingBottomGapPx,
            sortedToc = sortedToc,
        )
    }

    private fun layoutChapterSegment(
        doc: ParsedDocument,
        segment: ChapterSegment,
        geometry: LayoutGeometry,
        formatting: ReaderFormatting,
        density: Float,
        scaledDensity: Float,
        finalPageFooterReservePx: Int,
        enableWideTableHorizontalScroll: Boolean,
        enableContinuousTallImageStrips: Boolean,
        isCancelled: () -> Boolean,
        passMeasurer: ParagraphMeasurer = measurer.forLayoutPass(),
    ): ArrayList<PageBuilder> {
        val rawPages = layoutBlockRange(
            doc = doc,
            startBlockIndex = segment.startBlockIndex,
            endBlockIndexExclusive = segment.endBlockIndexExclusive,
            geometry = geometry,
            formatting = formatting,
            density = density,
            scaledDensity = scaledDensity,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
            isCancelled = isCancelled,
            explicitBreakStartPages = null,
            passMeasurer = passMeasurer,
            ensureNonEmpty = false,
        )
        if (segment.isLastChapter && finalPageFooterReservePx > 0 && rawPages.isNotEmpty()) {
            val maxFinalBottomPx = geometry.contentBottomLimitPx - finalPageFooterReservePx
            val lastPage = rawPages.last()
            if (lastPage.contentBottomPx > maxFinalBottomPx) {
                rebalanceFinalPageForFooter(
                    doc = doc,
                    rawPages = rawPages,
                    contentTopPx = geometry.contentTopPx,
                    maxFinalBottomPx = maxFinalBottomPx,
                )
            }
        }
        return rawPages
    }

    private fun computeLayout(
        doc: ParsedDocument,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        density: Float,
        scaledDensity: Float,
        finalPageFooterReservePx: Int,
        contentStamp: Int,
        cutoutInsets: DisplayCutoutInsets,
        dualPane: Boolean,
        centerGutterDp: Float,
        enableWideTableHorizontalScroll: Boolean,
        enableContinuousTallImageStrips: Boolean,
        isCancelled: () -> Boolean = { false },
    ): PaginatedDocument {
        val geometry = resolveLayoutGeometry(
            doc = doc,
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            formatting = formatting,
            density = density,
            scaledDensity = scaledDensity,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDp = centerGutterDp,
        )

        if (doc.blocks.isEmpty()) {
            val emptyPage = RenderedPage(
                pageIndex = 0,
                items = emptyList(),
                startCharOffset = 0,
                endCharOffset = doc.totalChars,
                activeChapterTitle = null,
                isFinalPage = true,
                contentBottomPx = geometry.contentTopPx,
            )
            return PaginatedDocument(
                docId = doc.docId,
                totalChars = doc.totalChars,
                pages = listOf(emptyPage),
                layoutMetrics = geometry.layoutMetrics,
                contentStamp = contentStamp,
            )
        }

        val explicitBreakStartPages = LinkedHashSet<Int>().apply { add(0) }
        val rawPages = layoutBlockRange(
            doc = doc,
            startBlockIndex = 0,
            endBlockIndexExclusive = doc.blocks.size,
            geometry = geometry,
            formatting = formatting,
            density = density,
            scaledDensity = scaledDensity,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
            isCancelled = isCancelled,
            explicitBreakStartPages = explicitBreakStartPages,
        )

        // Enforce finalPageFooterReservePx on the final page so inline end-of-doc action button never clips
        if (finalPageFooterReservePx > 0) {
            val maxFinalBottomPx = geometry.contentBottomLimitPx - finalPageFooterReservePx
            val lastPage = rawPages.last()
            if (lastPage.contentBottomPx > maxFinalBottomPx) {
                rebalanceFinalPageForFooter(
                    doc = doc,
                    rawPages = rawPages,
                    contentTopPx = geometry.contentTopPx,
                    maxFinalBottomPx = maxFinalBottomPx,
                )
            }
        }

        return materializeCompleteDocument(
            doc = doc,
            rawPages = rawPages,
            explicitBreakStartPages = explicitBreakStartPages,
            geometry = geometry,
            contentStamp = contentStamp,
        )
    }

    private fun layoutBlockRange(
        doc: ParsedDocument,
        startBlockIndex: Int,
        endBlockIndexExclusive: Int,
        geometry: LayoutGeometry,
        formatting: ReaderFormatting,
        density: Float,
        scaledDensity: Float,
        enableWideTableHorizontalScroll: Boolean,
        enableContinuousTallImageStrips: Boolean,
        isCancelled: () -> Boolean,
        explicitBreakStartPages: MutableSet<Int>?,
        passMeasurer: ParagraphMeasurer = measurer.forLayoutPass(),
        ensureNonEmpty: Boolean = true,
    ): ArrayList<PageBuilder> {
        val contentLeftPx = geometry.contentLeftPx
        val contentWidthPx = geometry.contentWidthPx
        val contentTopPx = geometry.contentTopPx
        val contentBottomLimitPx = geometry.contentBottomLimitPx
        val fullPageBudgetPx = geometry.fullPageBudgetPx
        val bodyTextSizePx = geometry.bodyTextSizePx
        val bodyLineApproxPx = geometry.bodyLineApproxPx
        val paragraphGapPx = geometry.paragraphGapPx
        val imageCaptionGapPx = geometry.imageCaptionGapPx
        val headingTopGapPx = geometry.headingTopGapPx
        val headingBottomGapPx = geometry.headingBottomGapPx

        val rawPages = ArrayList<PageBuilder>()
        var currentPage = PageBuilder(contentTopPx)
        var pendingExplicitBreak = false
        var listRunMetricsCache: HashMap<Int, ListItemRunMetrics>? = null
        var blockquoteListMetricsCache: HashMap<Int, ListItemRunMetrics?>? = null

        fun commitCurrentPageAndReset(): PageBuilder {
            if (currentPage.items.isNotEmpty()) {
                rawPages.add(currentPage)
                currentPage = PageBuilder(contentTopPx)
            }
            return currentPage
        }

        for (blockIndex in startBlockIndex until endBlockIndexExclusive) {
            if (isCancelled()) {
                throw CancellationException("Pagination cancelled")
            }
            val block = doc.blocks[blockIndex]
            if (block === DocBlock.PageBreak) {
                commitCurrentPageAndReset()
                if (explicitBreakStartPages != null) {
                    pendingExplicitBreak = true
                }
                continue
            }
            if (pendingExplicitBreak) {
                explicitBreakStartPages?.add(rawPages.size)
                pendingExplicitBreak = false
            }
            val blockGlobalStart = doc.blockStartOffsets[blockIndex]
            val blockCharLen = block.charLength()
            val blockGlobalEnd = blockGlobalStart + blockCharLen

            when (block) {
                DocBlock.PageBreak -> Unit

                DocBlock.ArticleHeaderRule -> {
                    val ruleHeightPx = (1f * density).roundToInt().coerceAtLeast(1)
                    if (currentPage.items.isNotEmpty() && currentPage.cursorY + ruleHeightPx > contentBottomLimitPx) {
                        commitCurrentPageAndReset()
                    }
                    val y = currentPage.cursorY
                    currentPage.addSlice(
                        slice = PageSlice.RuleSlice(
                            blockIndex = blockIndex,
                            xPx = contentLeftPx,
                            yPx = y,
                            widthPx = contentWidthPx,
                            heightPx = ruleHeightPx,
                        ),
                        charStart = blockGlobalStart,
                        charEnd = blockGlobalEnd,
                        nextCursorY = y + ruleHeightPx + paragraphGapPx,
                    )
                    currentPage.lastCssBottomGapPx = 0
                }

                is DocBlock.HorizontalRule -> {
                    val ruleHeightPx = (2f * density).roundToInt().coerceAtLeast(1)
                    val topGap = if (currentPage.items.isEmpty()) 0 else paragraphGapPx
                    val totalRuleSlot = topGap + ruleHeightPx + paragraphGapPx
                    if (currentPage.items.isNotEmpty() && currentPage.cursorY + totalRuleSlot > contentBottomLimitPx) {
                        commitCurrentPageAndReset()
                    }
                    val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                    val ruleWidth = (contentWidthPx * 0.45f).roundToInt().coerceAtLeast(24)
                    val ruleX = contentLeftPx + (contentWidthPx - ruleWidth) / 2
                    currentPage.addSlice(
                        slice = PageSlice.RuleSlice(
                            blockIndex = blockIndex,
                            xPx = ruleX,
                            yPx = y,
                            widthPx = ruleWidth,
                            heightPx = ruleHeightPx,
                        ),
                        charStart = blockGlobalStart,
                        charEnd = blockGlobalEnd,
                        nextCursorY = y + ruleHeightPx + paragraphGapPx,
                    )
                    currentPage.lastCssBottomGapPx = 0
                }

                is DocBlock.ImageBlock -> {
                    val opts = formatting.publisherStyles
                    val pubImg = block.publisherStyle
                    val nextCaptionParagraph = (doc.blocks.getOrNull(blockIndex + 1) as? DocBlock.Paragraph)
                        ?.takeIf { it.isCaption }
                    val followedByCaption = nextCaptionParagraph != null
                    val cleanTitle = block.title?.trim()?.takeIf { it.isNotEmpty() }
                    val altDisplay = resolveImageAltDisplay(block.alt, block.title)
                    val altMatchesCaption = cleanTitle == null &&
                        nextCaptionParagraph != null &&
                        block.alt != null &&
                        normalizeImageTextForComparison(nextCaptionParagraph.text.plainText) ==
                        normalizeImageTextForComparison(block.alt)
                    val showAltBadge = !block.isInlineGlyph && altDisplay != null && !altMatchesCaption

                    val wideCappedWidth = minOf(
                        contentWidthPx,
                        (MAX_WIDE_IMAGE_WIDTH_DP * density).roundToInt().coerceAtLeast(24),
                    )
                    val pubConstraints = if (opts.imageSizing && !block.isInlineGlyph && pubImg != null) {
                        resolvePublisherImageConstraints(
                            pubImg = pubImg,
                            contentWidthPx = contentWidthPx,
                            wideCappedWidth = wideCappedWidth,
                            fullPageBudgetPx = fullPageBudgetPx,
                            bodyTextSizePx = bodyTextSizePx,
                            density = density,
                        )
                    } else {
                        null
                    }
                    val tallStripTargetWidthPx = if (pubConstraints != null) {
                        var targetW = minOf(wideCappedWidth, pubConstraints.containerBoxW)
                        pubConstraints.imgMaxW?.let { targetW = minOf(targetW, it) }
                        pubConstraints.imgW?.let { targetW = minOf(targetW, it.roundToInt().coerceAtLeast(1)) }
                        if (block.intrinsicWidth > 0 && block.intrinsicHeight > 0) {
                            pubConstraints.imgMaxH?.let { mh ->
                                val maxWFromH = floor(mh.toDouble() * block.intrinsicWidth.toDouble() / block.intrinsicHeight.toDouble())
                                    .toInt()
                                    .coerceAtLeast(1)
                                targetW = minOf(targetW, maxWFromH)
                            }
                            pubConstraints.imgH?.let { ih ->
                                val wFromH = floor(ih.toDouble() * block.intrinsicWidth.toDouble() / block.intrinsicHeight.toDouble())
                                    .toInt()
                                    .coerceAtLeast(1)
                                targetW = minOf(targetW, wFromH)
                            }
                        }
                        targetW.coerceIn(1, wideCappedWidth)
                    } else {
                        wideCappedWidth
                    }
                    val fullWidthDrawHeightPx = if (!block.isInlineGlyph &&
                        block.intrinsicWidth >= TALL_IMAGE_MIN_INTRINSIC_WIDTH_PX &&
                        block.intrinsicHeight > 0
                    ) {
                        (tallStripTargetWidthPx.toDouble() * block.intrinsicHeight.toDouble() / block.intrinsicWidth.toDouble())
                            .roundToInt()
                    } else {
                        0
                    }
                    val tallStripThresholdPx = (fullPageBudgetPx * TALL_IMAGE_MIN_PAGE_MULTIPLE).roundToInt()
                    val isTallStripCandidate = !block.isInlineGlyph &&
                        !block.isAnimated &&
                        tallStripTargetWidthPx >= 24 &&
                        block.intrinsicWidth >= TALL_IMAGE_MIN_INTRINSIC_WIDTH_PX &&
                        block.intrinsicHeight > 0 &&
                        (block.intrinsicHeight.toFloat() / block.intrinsicWidth.toFloat()) >= TALL_IMAGE_MIN_ASPECT_RATIO &&
                        fullWidthDrawHeightPx > tallStripThresholdPx

                    val usesCssTopMargin = opts.paragraphSpacing && pubImg?.marginTopEm != null
                    val imgTopGapPx = if (usesCssTopMargin) {
                        PageLayoutTextSpecBuilder.cssVerticalMarginPx(pubImg!!.marginTopEm, bodyTextSizePx)
                    } else {
                        paragraphGapPx
                    }
                    val collapseTopGap = opts.paragraphSpacing
                    val usesCssBottomMargin = opts.paragraphSpacing && !followedByCaption && pubImg?.marginBottomEm != null
                    val imgBottomGapPx = when {
                        followedByCaption -> imageCaptionGapPx
                        usesCssBottomMargin -> PageLayoutTextSpecBuilder.cssVerticalMarginPx(pubImg!!.marginBottomEm, bodyTextSizePx)
                        else -> paragraphGapPx
                    }
                    val imageAlign = if (opts.alignment) pubImg?.textAlign else null

                    if (isTallStripCandidate) {
                        currentPage = layoutTallImageBlock(
                            block = block,
                            blockIndex = blockIndex,
                            blockGlobalStart = blockGlobalStart,
                            blockGlobalEnd = blockGlobalEnd,
                            wideCappedWidth = tallStripTargetWidthPx,
                            fullWidthDrawHeightPx = fullWidthDrawHeightPx,
                            contentLeftPx = contentLeftPx,
                            contentWidthPx = contentWidthPx,
                            contentBottomLimitPx = contentBottomLimitPx,
                            fullPageBudgetPx = fullPageBudgetPx,
                            topGapPx = imgTopGapPx,
                            bottomGapPx = imgBottomGapPx,
                            collapseTopGap = collapseTopGap,
                            usesCssBottomMargin = usesCssBottomMargin,
                            imageAlign = imageAlign,
                            baseShowAltBadge = showAltBadge,
                            enableContinuousTallImageStrips = enableContinuousTallImageStrips,
                            isCancelled = isCancelled,
                            currentPage = currentPage,
                            commitCurrentPageAndReset = ::commitCurrentPageAndReset,
                        )
                    } else {
                        val (drawW, drawH) = if (block.isInlineGlyph) {
                            val glyphPx = (bodyTextSizePx * INLINE_GLYPH_SIZE_EM).roundToInt().coerceAtLeast(16)
                            computeImageDimensions(
                                intrinsicW = block.intrinsicWidth.takeIf { it > 0 } ?: glyphPx,
                                intrinsicH = block.intrinsicHeight.takeIf { it > 0 } ?: glyphPx,
                                maxWidthPx = minOf(contentWidthPx, glyphPx * 4),
                                maxHeightPx = glyphPx,
                                minDimensionPx = 16,
                            )
                        } else {
                            val maxImgHeight = (fullPageBudgetPx * 0.88f).roundToInt().coerceAtLeast(48)
                            val effectiveMaxImgWidth = if (block.intrinsicWidth in 1 until SMALL_IMAGE_CAP_THRESHOLD_PX) {
                                minOf(
                                    wideCappedWidth,
                                    maxOf(block.intrinsicWidth * 2, (MAX_SMALL_IMAGE_WIDTH_DP * density).roundToInt()),
                                )
                            } else {
                                wideCappedWidth
                            }.coerceAtLeast(24)
                            if (pubConstraints != null) {
                                val hasExplicitTarget = pubConstraints.imgW != null || pubConstraints.imgH != null
                                val maxW = if (hasExplicitTarget) {
                                    minOf(
                                        wideCappedWidth,
                                        pubConstraints.imgMaxW ?: wideCappedWidth,
                                        pubConstraints.containerBoxW,
                                    )
                                } else {
                                    minOf(
                                        effectiveMaxImgWidth,
                                        pubConstraints.imgMaxW ?: effectiveMaxImgWidth,
                                        pubConstraints.containerBoxW,
                                    )
                                }.coerceAtLeast(1)
                                val maxH = minOf(
                                    maxImgHeight,
                                    pubConstraints.imgMaxH ?: maxImgHeight,
                                ).coerceAtLeast(1)
                                if (hasExplicitTarget) {
                                    computeExplicitPublisherImageDimensions(
                                        intrinsicW = block.intrinsicWidth,
                                        intrinsicH = block.intrinsicHeight,
                                        targetW = pubConstraints.imgW,
                                        targetH = pubConstraints.imgH,
                                        maxW = maxW,
                                        maxH = maxH,
                                        density = density,
                                    )
                                } else {
                                    val isNarrowedByPublisher = maxW < effectiveMaxImgWidth || maxH < maxImgHeight
                                    val minDimPx = if (isNarrowedByPublisher) {
                                        val proportionalFloor = (4f * density).roundToInt().coerceAtLeast(4)
                                        minOf(proportionalFloor, maxW, maxH).coerceAtLeast(1)
                                    } else {
                                        24
                                    }
                                    computeImageDimensions(
                                        intrinsicW = block.intrinsicWidth,
                                        intrinsicH = block.intrinsicHeight,
                                        maxWidthPx = maxW,
                                        maxHeightPx = maxH,
                                        minDimensionPx = minDimPx,
                                    )
                                }
                            } else {
                                computeImageDimensions(
                                    intrinsicW = block.intrinsicWidth,
                                    intrinsicH = block.intrinsicHeight,
                                    maxWidthPx = effectiveMaxImgWidth,
                                    maxHeightPx = maxImgHeight,
                                )
                            }
                        }
                        val topGap = if (currentPage.items.isEmpty()) {
                            0
                        } else {
                            PageLayoutTextSpecBuilder.collapseCssTopGap(
                                topGapPx = imgTopGapPx,
                                usesCssVerticalMargins = collapseTopGap,
                                lastCssBottomGapPx = currentPage.lastCssBottomGapPx,
                            )
                        }
                        if (currentPage.items.isNotEmpty() &&
                            currentPage.cursorY + topGap + drawH > contentBottomLimitPx
                        ) {
                            commitCurrentPageAndReset()
                        }
                        val y = currentPage.cursorY + if (currentPage.items.isEmpty()) {
                            0
                        } else {
                            PageLayoutTextSpecBuilder.collapseCssTopGap(
                                topGapPx = imgTopGapPx,
                                usesCssVerticalMargins = collapseTopGap,
                                lastCssBottomGapPx = currentPage.lastCssBottomGapPx,
                            )
                        }
                        val x = resolveImageHorizontalX(contentLeftPx, contentWidthPx, drawW, imageAlign)
                        currentPage.addSlice(
                            slice = PageSlice.ImageSlice(
                                blockIndex = blockIndex,
                                xPx = x,
                                yPx = y,
                                widthPx = drawW,
                                heightPx = drawH,
                                src = block.src,
                                localPath = block.localPath,
                                alt = block.alt,
                                isAnimated = block.isAnimated,
                                linkUrl = block.linkUrl,
                                title = block.title,
                                showAltBadge = showAltBadge,
                                intrinsicWidthPx = block.intrinsicWidth,
                                intrinsicHeightPx = block.intrinsicHeight,
                                unavailableReason = block.unavailableReason,
                            ),
                            charStart = blockGlobalStart,
                            charEnd = blockGlobalEnd,
                            nextCursorY = y + drawH + imgBottomGapPx,
                        )
                        currentPage.lastCssBottomGapPx = if (usesCssBottomMargin) imgBottomGapPx else 0
                    }
                }

                is DocBlock.EmbedBlock -> {
                    val metrics = EmbedCardMetrics.from(bodyTextSizePx, density)
                    val maxCardHeight = (fullPageBudgetPx * 0.88f).roundToInt().coerceAtLeast(48)
                    val cardWidthPx = minOf(
                        contentWidthPx,
                        (MAX_WIDE_EMBED_WIDTH_DP * density).roundToInt().coerceAtLeast(64),
                    )
                    val cardLeftPx = contentLeftPx + (contentWidthPx - cardWidthPx) / 2
                    val quoteBody = block.quoteBody?.takeUnless { it.isBlank() }
                    val hasThumb = block.thumbnailLocalPath != null ||
                        (block.kind == EmbedKind.YOUTUBE && block.thumbnailSrc != null)

                    val slice: PageSlice.EmbedSlice
                    val cardH: Int
                    if (quoteBody != null) {
                        val innerWidthPx = (cardWidthPx - 2 * metrics.paddingPx).coerceAtLeast(24)
                        val measured = passMeasurer.measure(
                            MeasureRequest(
                                text = quoteBody,
                                style = BlockTextStyle(
                                    fontFamily = formatting.fontFamily,
                                    textSizePx = (bodyTextSizePx * 0.94f).coerceAtLeast(10f),
                                    lineHeightMultiplier = formatting.lineHeightMultiplier.coerceIn(1.2f, 1.45f),
                                    bold = false,
                                    italic = false,
                                    justify = false,
                                    fontId = formatting.fontId,
                                    fontWeight = formatting.fontWeight,
                                    fontWidthPercent = formatting.fontWidthPercent,
                                    customFontGeneration = formatting.customFontGeneration,
                                ),
                                maxWidthPx = innerWidthPx,
                            ),
                        )
                        val lineCount = measured.lineCount.coerceAtLeast(1)
                        val line0Top = measured.getLineTop(0)
                        val socialBaseH = metrics.socialTextAreaHeightPx(0)
                        val maxBodyPx = (maxCardHeight - socialBaseH - metrics.bodyGapPx).coerceAtLeast(0)
                        var bodyLastLine = -1
                        for (line in (lineCount - 1) downTo 0) {
                            if (measured.getLineBottom(line) - line0Top <= maxBodyPx) {
                                bodyLastLine = line
                                break
                            }
                        }
                        val bodyHeightPx = if (bodyLastLine >= 0) {
                            (measured.getLineBottom(bodyLastLine) - line0Top).coerceAtLeast(1)
                        } else {
                            0
                        }
                        val textAreaH = metrics.socialTextAreaHeightPx(bodyHeightPx).coerceAtMost(maxCardHeight)
                        var thumbH = if (hasThumb) {
                            minOf(
                                cardWidthPx * 9 / 16,
                                (fullPageBudgetPx * 0.35f).toInt(),
                                (maxCardHeight - textAreaH).coerceAtLeast(0),
                            ).coerceAtLeast(0)
                        } else {
                            0
                        }
                        if (thumbH < (36f * density).roundToInt()) {
                            thumbH = 0
                        }
                        val visibleCharEnd = when {
                            bodyLastLine < 0 -> 0
                            bodyLastLine >= lineCount - 1 -> quoteBody.plainText.length
                            else -> measured.getLineCharEnd(bodyLastLine).coerceIn(0, quoteBody.plainText.length)
                        }
                        val bodyPlainText = if (bodyLastLine >= 0 && visibleCharEnd > 0) {
                            quoteBody.plainText.substring(0, visibleCharEnd)
                        } else {
                            null
                        }
                        val bodyLinks = if (bodyLastLine >= 0 && visibleCharEnd > 0) {
                            filterLinksForRange(quoteBody.links, 0, visibleCharEnd)
                        } else {
                            emptyList()
                        }
                        cardH = (thumbH + textAreaH).coerceAtLeast(1)
                        val topGap = if (currentPage.items.isEmpty()) 0 else paragraphGapPx
                        if (currentPage.items.isNotEmpty() &&
                            currentPage.cursorY + topGap + cardH > contentBottomLimitPx
                        ) {
                            commitCurrentPageAndReset()
                        }
                        val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                        slice = PageSlice.EmbedSlice(
                            blockIndex = blockIndex,
                            xPx = cardLeftPx,
                            yPx = y,
                            widthPx = cardWidthPx,
                            heightPx = cardH,
                            kind = block.kind,
                            url = block.url,
                            title = block.title,
                            providerLabel = block.providerLabel,
                            displayUrl = block.displayUrl,
                            thumbnailLocalPath = if (thumbH > 0) block.thumbnailLocalPath else null,
                            thumbnailHeightPx = thumbH,
                            titleMaxLines = 0,
                            paddingPx = metrics.paddingPx,
                            authorLabel = block.authorLabel,
                            footerMeta = block.footerMeta,
                            measuredBody = if (bodyLastLine >= 0) measured else null,
                            bodyFirstLine = 0,
                            bodyLastLine = bodyLastLine,
                            bodyTopOffsetPx = thumbH + metrics.paddingPx + metrics.smallLinePx + metrics.bodyGapPx,
                            bodyHeightPx = bodyHeightPx,
                            bodyPlainText = bodyPlainText,
                            bodyLinks = bodyLinks,
                        )
                        currentPage.addSlice(
                            slice = slice,
                            charStart = blockGlobalStart,
                            charEnd = blockGlobalEnd,
                            nextCursorY = y + cardH + paragraphGapPx,
                        )
                        currentPage.lastCssBottomGapPx = 0
                    } else {
                        var thumbH = if (hasThumb) {
                            minOf(cardWidthPx * 9 / 16, (fullPageBudgetPx * 0.45f).toInt()).coerceAtLeast(0)
                        } else {
                            0
                        }
                        var titleLines = estimateEmbedTitleLines(
                            title = block.title,
                            innerWidthPx = cardWidthPx - 2 * metrics.paddingPx,
                            titleTextSizePx = metrics.titleTextSizePx,
                        )
                        while (titleLines > 0 && metrics.textAreaHeightPx(titleLines) > maxCardHeight) {
                            titleLines--
                        }
                        val usesSocialGap = titleLines == 0 && (block.authorLabel != null || block.footerMeta != null)
                        val textAreaH = if (usesSocialGap) {
                            metrics.socialTextAreaHeightPx(0).coerceAtMost(maxCardHeight)
                        } else {
                            metrics.textAreaHeightPx(titleLines).coerceAtMost(maxCardHeight)
                        }
                        if (thumbH + textAreaH > maxCardHeight) {
                            thumbH = (maxCardHeight - textAreaH).coerceAtLeast(0)
                        }
                        cardH = (thumbH + textAreaH).coerceAtLeast(1)
                        val topGap = if (currentPage.items.isEmpty()) 0 else paragraphGapPx
                        if (currentPage.items.isNotEmpty() &&
                            currentPage.cursorY + topGap + cardH > contentBottomLimitPx
                        ) {
                            commitCurrentPageAndReset()
                        }
                        val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                        slice = PageSlice.EmbedSlice(
                            blockIndex = blockIndex,
                            xPx = cardLeftPx,
                            yPx = y,
                            widthPx = cardWidthPx,
                            heightPx = cardH,
                            kind = block.kind,
                            url = block.url,
                            title = block.title,
                            providerLabel = block.providerLabel,
                            displayUrl = block.displayUrl,
                            thumbnailLocalPath = if (thumbH > 0) block.thumbnailLocalPath else null,
                            thumbnailHeightPx = thumbH,
                            titleMaxLines = titleLines,
                            paddingPx = metrics.paddingPx,
                            authorLabel = block.authorLabel,
                            footerMeta = block.footerMeta,
                        )
                        currentPage.addSlice(
                            slice = slice,
                            charStart = blockGlobalStart,
                            charEnd = blockGlobalEnd,
                            nextCursorY = y + cardH + paragraphGapPx,
                        )
                        currentPage.lastCssBottomGapPx = 0
                    }
                }

                is DocBlock.TableBlock -> {
                    currentPage = TableLayoutEngine.layoutTable(
                        blockIndex = blockIndex,
                        table = block,
                        blockGlobalStart = blockGlobalStart,
                        blockGlobalEnd = blockGlobalEnd,
                        measurer = passMeasurer,
                        contentLeftPx = contentLeftPx,
                        contentWidthPx = contentWidthPx,
                        contentTopPx = contentTopPx,
                        contentBottomLimitPx = contentBottomLimitPx,
                        enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
                        formatting = formatting,
                        bodyTextSizePx = bodyTextSizePx,
                        paragraphGapPx = paragraphGapPx,
                        density = density,
                        scaledDensity = scaledDensity,
                        currentPage = currentPage,
                        commitCurrentPageAndReset = ::commitCurrentPageAndReset,
                    )
                }

                is DocBlock.Heading,
                is DocBlock.ArticleMeta,
                is DocBlock.Paragraph,
                is DocBlock.Blockquote,
                is DocBlock.ListItem,
                is DocBlock.CodeBlock,
                -> {
                    val listRunMetrics = when {
                        block is DocBlock.ListItem -> {
                            val cache = listRunMetricsCache ?: HashMap<Int, ListItemRunMetrics>().also {
                                listRunMetricsCache = it
                            }
                            PageLayoutTextSpecBuilder.resolveListItemRunMetrics(
                                blocks = doc.blocks,
                                blockIndex = blockIndex,
                                measurer = passMeasurer,
                                formatting = formatting,
                                bodyTextSizePx = bodyTextSizePx,
                                density = density,
                                cache = cache,
                            )
                        }
                        block is DocBlock.Blockquote && block.listDepth >= 0 -> {
                            val cache = listRunMetricsCache ?: HashMap<Int, ListItemRunMetrics>().also {
                                listRunMetricsCache = it
                            }
                            val bqCache = blockquoteListMetricsCache ?: HashMap<Int, ListItemRunMetrics?>().also {
                                blockquoteListMetricsCache = it
                            }
                            PageLayoutTextSpecBuilder.resolveEnclosingListRunMetricsForBlockquote(
                                blocks = doc.blocks,
                                blockIndex = blockIndex,
                                measurer = passMeasurer,
                                formatting = formatting,
                                bodyTextSizePx = bodyTextSizePx,
                                density = density,
                                cache = cache,
                                blockquoteCache = bqCache,
                            )
                        }
                        else -> null
                    }
                    val spec = PageLayoutTextSpecBuilder.buildTextBlockSpec(
                        block = block,
                        blockIndex = blockIndex,
                        prevBlock = doc.blocks.getOrNull(blockIndex - 1),
                        nextBlock = doc.blocks.getOrNull(blockIndex + 1),
                        formatting = formatting,
                        bodyTextSizePx = bodyTextSizePx,
                        density = density,
                        contentLeftPx = contentLeftPx,
                        contentWidthPx = contentWidthPx,
                        paragraphGapPx = paragraphGapPx,
                        headingTopGapPx = headingTopGapPx,
                        headingBottomGapPx = headingBottomGapPx,
                        listRunMetrics = listRunMetrics,
                    )
                    val measured = passMeasurer.measure(
                        MeasureRequest(
                            text = spec.richText,
                            style = spec.style,
                            maxWidthPx = spec.textWidthPx,
                        ),
                    )
                    val lineCount = measured.lineCount.coerceAtLeast(1)

                    // Keep headings from stranding at the very bottom of a page without a body line below
                    if (spec.isHeading && currentPage.items.isNotEmpty()) {
                        val totalH = measured.getLineBottom(lineCount - 1) - measured.getLineTop(0)
                        val collapsedTopGap = PageLayoutTextSpecBuilder.collapseCssTopGap(
                            topGapPx = spec.topGapPx,
                            usesCssVerticalMargins = spec.usesCssVerticalMargins,
                            lastCssBottomGapPx = currentPage.lastCssBottomGapPx,
                        )
                        val minNeededWithFollow =
                            collapsedTopGap + totalH + measured.lastLineTrailingExtraPx + spec.bottomGapPx + bodyLineApproxPx
                        if (currentPage.cursorY + minNeededWithFollow > contentBottomLimitPx) {
                            commitCurrentPageAndReset()
                        }
                    }

                    var firstLine = 0
                    while (firstLine < lineCount) {
                        val gapBefore = if (currentPage.items.isEmpty() || firstLine > 0) {
                            0
                        } else {
                            PageLayoutTextSpecBuilder.collapseCssTopGap(
                                topGapPx = spec.topGapPx,
                                usesCssVerticalMargins = spec.usesCssVerticalMargins,
                                lastCssBottomGapPx = currentPage.lastCssBottomGapPx,
                            )
                        }
                        val availablePx = contentBottomLimitPx - (currentPage.cursorY + gapBefore)
                        val firstLineHeight = measured.getLineBottom(firstLine) - measured.getLineTop(firstLine)

                        if (firstLineHeight > availablePx && currentPage.items.isNotEmpty()) {
                            commitCurrentPageAndReset()
                            continue
                        }

                        val sliceTop = measured.getLineTop(firstLine)
                        var lastLine = firstLine
                        while (lastLine + 1 < lineCount) {
                            val candidateHeight = measured.getLineBottom(lastLine + 1) - sliceTop
                            if (candidateHeight <= availablePx) {
                                lastLine++
                            } else {
                                break
                            }
                        }

                        val sliceHeight = (measured.getLineBottom(lastLine) - sliceTop).coerceAtLeast(1)
                        val y = currentPage.cursorY + gapBefore
                        val localStart = measured.getLineCharStart(firstLine).coerceIn(0, blockCharLen)
                        val localEnd = if (lastLine == lineCount - 1) {
                            blockCharLen
                        } else {
                            measured.getLineCharEnd(lastLine).coerceIn(localStart, blockCharLen)
                        }

                        val rawPlain = spec.richText.plainText
                        val safeSubStart = localStart.coerceIn(0, rawPlain.length)
                        val safeSubEnd = localEnd.coerceIn(safeSubStart, rawPlain.length)
                        val sliceLinks = filterLinksForRange(spec.richText.links, safeSubStart, safeSubEnd)
                        val sliceFootnotes = filterFootnotesForRange(spec.richText.footnotes, safeSubStart, safeSubEnd)
                        val sliceBacklinks = filterBacklinksForRange(spec.richText.backlinks, safeSubStart, safeSubEnd)
                        val blockLinkUrl = (block as? DocBlock.Heading)?.linkUrl

                        currentPage.addSlice(
                            slice = PageSlice.TextSlice(
                                blockIndex = blockIndex,
                                xPx = spec.textLeftPx,
                                yPx = y,
                                widthPx = spec.textWidthPx,
                                heightPx = sliceHeight,
                                measuredParagraph = measured,
                                firstLine = firstLine,
                                lastLine = lastLine,
                                plainTextSlice = rawPlain.substring(safeSubStart, safeSubEnd),
                                isHeading = spec.isHeading,
                                isCodeBlock = spec.style.isCodeBlock,
                                quoteBarX = spec.quoteBarX,
                                quoteBarWidthPx = spec.quoteBarWidthPx,
                                quoteGroupId = spec.quoteGroupId,
                                listPrefix = if (firstLine == 0) spec.listPrefix else null,
                                listPrefixX = spec.listPrefixX,
                                links = sliceLinks,
                                footnotes = sliceFootnotes,
                                backlinks = sliceBacklinks,
                                blockLinkUrl = blockLinkUrl,
                                role = spec.role,
                            ),
                            charStart = blockGlobalStart + localStart,
                            charEnd = blockGlobalStart + localEnd,
                            nextCursorY = y + sliceHeight + (
                                if (lastLine == lineCount - 1) measured.lastLineTrailingExtraPx + spec.bottomGapPx else 0
                            ),
                        )
                        if (lastLine == lineCount - 1) {
                            currentPage.lastCssBottomGapPx = if (spec.usesCssVerticalMargins) spec.bottomGapPx else 0
                        }

                        firstLine = lastLine + 1
                        if (firstLine < lineCount) {
                            commitCurrentPageAndReset()
                        }
                    }
                }
            }
        }

        if (currentPage.items.isNotEmpty()) {
            rawPages.add(currentPage)
        }
        if (ensureNonEmpty && rawPages.isEmpty()) {
            rawPages.add(PageBuilder(contentTopPx))
        }
        return rawPages
    }

    private fun materializePartialDocument(
        doc: ParsedDocument,
        targetChapterIdx: Int,
        segment: ChapterSegment,
        targetRawPages: List<PageBuilder>,
        geometry: LayoutGeometry,
        contentStamp: Int,
    ): PaginatedDocument {
        val effectiveRawPages = if (targetRawPages.isEmpty()) {
            listOf(PageBuilder(geometry.contentTopPx))
        } else {
            targetRawPages
        }
        val partialPages = ArrayList<RenderedPage>(effectiveRawPages.size)
        var runningEndChar = segment.startCharOffset
        for ((idx, pb) in effectiveRawPages.withIndex()) {
            val isLastInSegment = (idx == effectiveRawPages.lastIndex)
            val isFinalBookPage = segment.isLastChapter && isLastInSegment
            val startChar = if (idx == 0 && targetChapterIdx == 0) {
                0
            } else {
                (pb.minCharStart ?: runningEndChar).coerceAtLeast(runningEndChar)
            }
            val endChar = when {
                isFinalBookPage -> doc.totalChars
                isLastInSegment -> maxOf(
                    (pb.maxCharEnd ?: startChar).coerceIn(startChar, doc.totalChars),
                    segment.endCharOffset.coerceIn(startChar, doc.totalChars),
                )
                pb.maxCharEnd != null -> pb.maxCharEnd!!.coerceIn(startChar, doc.totalChars)
                else -> startChar
            }
            runningEndChar = endChar
            partialPages.add(
                RenderedPage(
                    pageIndex = idx,
                    items = pb.items.toList(),
                    startCharOffset = startChar,
                    endCharOffset = endChar,
                    activeChapterTitle = geometry.resolveChapterTitle(startChar),
                    isFinalPage = isFinalBookPage,
                    contentBottomPx = pb.contentBottomPx,
                ),
            )
        }

        val partialChapterStartPages = LinkedHashSet<Int>().apply {
            add(0)
            for ((tocChar, _) in geometry.sortedToc) {
                if (tocChar >= segment.startCharOffset && tocChar < segment.endCharOffset) {
                    add(PaginatedDocument.pageIndexForCharOffset(partialPages, doc.totalChars, tocChar))
                }
            }
        }.sorted()

        val chapterChars = (segment.endCharOffset - segment.startCharOffset).coerceAtLeast(0)
        val chapterPages = partialPages.size
        val charsPerPage = if (chapterPages > 1 && chapterChars >= 500) {
            maxOf(200, chapterChars / chapterPages)
        } else {
            val charsPerLine = geometry.contentWidthPx.toFloat() / (geometry.bodyTextSizePx * 0.52f)
            val linesPerPage = geometry.fullPageBudgetPx.toFloat() / geometry.bodyLineApproxPx.toFloat()
            maxOf(200, (charsPerLine * linesPerPage).roundToInt())
        }
        val pageOffset = (segment.startCharOffset / charsPerPage).coerceAtLeast(0)
        val totalPages = maxOf(
            (doc.totalChars + charsPerPage - 1) / charsPerPage,
            pageOffset + partialPages.size,
        ).coerceAtLeast(1)

        return PaginatedDocument(
            docId = doc.docId,
            totalChars = doc.totalChars,
            pages = partialPages,
            chapterStartPages = partialChapterStartPages,
            layoutMetrics = geometry.layoutMetrics,
            contentStamp = contentStamp,
            isComplete = false,
            provisionalBookPageEstimate = ProvisionalBookPageEstimate(
                pageOffset = pageOffset,
                totalPages = totalPages,
            ),
        )
    }

    private fun materializeCompleteDocument(
        doc: ParsedDocument,
        rawPages: List<PageBuilder>,
        explicitBreakStartPages: Set<Int>,
        geometry: LayoutGeometry,
        contentStamp: Int,
    ): PaginatedDocument {
        // Materialize RenderedPages with monotonic char offsets and active TOC chapter titles
        val finalPages = ArrayList<RenderedPage>(rawPages.size)
        var runningEndChar = 0
        for ((idx, pb) in rawPages.withIndex()) {
            val isLast = (idx == rawPages.lastIndex)
            val startChar = if (idx == 0) {
                0
            } else {
                (pb.minCharStart ?: runningEndChar).coerceAtLeast(runningEndChar)
            }
            val endChar = when {
                isLast -> doc.totalChars
                pb.maxCharEnd != null -> pb.maxCharEnd!!.coerceIn(startChar, doc.totalChars)
                else -> startChar
            }
            runningEndChar = endChar
            finalPages.add(
                RenderedPage(
                    pageIndex = idx,
                    items = pb.items.toList(),
                    startCharOffset = startChar,
                    endCharOffset = endChar,
                    activeChapterTitle = geometry.resolveChapterTitle(startChar),
                    isFinalPage = isLast,
                    contentBottomPx = pb.contentBottomPx,
                ),
            )
        }

        val chapterStartPagesSet = LinkedHashSet<Int>().apply {
            add(0)
            for (pageIdx in explicitBreakStartPages) {
                if (pageIdx in finalPages.indices) add(pageIdx)
            }
            for ((tocChar, _) in geometry.sortedToc) {
                add(PaginatedDocument.pageIndexForCharOffset(finalPages, doc.totalChars, tocChar))
            }
        }

        return PaginatedDocument(
            docId = doc.docId,
            totalChars = doc.totalChars,
            pages = finalPages,
            chapterStartPages = chapterStartPagesSet.sorted(),
            layoutMetrics = geometry.layoutMetrics,
            contentStamp = contentStamp,
            isComplete = true,
            provisionalBookPageEstimate = null,
        )
    }

    private fun layoutTallImageBlock(
        block: DocBlock.ImageBlock,
        blockIndex: Int,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        wideCappedWidth: Int,
        fullWidthDrawHeightPx: Int,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentBottomLimitPx: Int,
        fullPageBudgetPx: Int,
        topGapPx: Int,
        bottomGapPx: Int,
        collapseTopGap: Boolean,
        usesCssBottomMargin: Boolean,
        imageAlign: BlockTextAlign?,
        baseShowAltBadge: Boolean,
        enableContinuousTallImageStrips: Boolean,
        isCancelled: () -> Boolean,
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        var page = currentPage
        val topGapIfSharing = if (page.items.isEmpty()) {
            0
        } else {
            PageLayoutTextSpecBuilder.collapseCssTopGap(
                topGapPx = topGapPx,
                usesCssVerticalMargins = collapseTopGap,
                lastCssBottomGapPx = page.lastCssBottomGapPx,
            )
        }
        val remainingOnCurrentPage = contentBottomLimitPx - (page.cursorY + topGapIfSharing)
        val minFirstStripSpace = (fullPageBudgetPx * TALL_IMAGE_START_REMAINING_FRACTION)
            .roundToInt()
            .coerceAtLeast(48)
        if (page.items.isNotEmpty() && remainingOnCurrentPage < minFirstStripSpace) {
            page = commitCurrentPageAndReset()
        }

        val normalStripMaxH = if (enableContinuousTallImageStrips) {
            minOf(fullPageBudgetPx, MAX_CONTINUOUS_STRIP_DRAW_HEIGHT_PX).coerceAtLeast(1)
        } else {
            fullPageBudgetPx.coerceAtLeast(1)
        }

        val advanceFactor = if (enableContinuousTallImageStrips) 1.0 else (1.0 - TALL_IMAGE_OVERLAP_FRACTION)
        val maxTotalDrawHAtCap = (MAX_TALL_IMAGE_STRIPS.toDouble() * normalStripMaxH.toDouble() * advanceFactor)
            .coerceAtLeast(normalStripMaxH.toDouble())
        val minStripW = minOf(24, wideCappedWidth).coerceAtLeast(1)
        val stripDrawW = if (fullWidthDrawHeightPx.toDouble() > maxTotalDrawHAtCap) {
            (wideCappedWidth.toDouble() * (maxTotalDrawHAtCap / fullWidthDrawHeightPx.toDouble()))
                .roundToInt()
                .coerceIn(minStripW, wideCappedWidth)
        } else {
            wideCappedWidth
        }

        val intrinsicW = block.intrinsicWidth
        val intrinsicH = block.intrinsicHeight
        val pixelsPerSrcPx = stripDrawW.toDouble() / intrinsicW.toDouble()
        val firstStripTopGap = if (page.items.isEmpty()) {
            0
        } else {
            PageLayoutTextSpecBuilder.collapseCssTopGap(
                topGapPx = topGapPx,
                usesCssVerticalMargins = collapseTopGap,
                lastCssBottomGapPx = page.lastCssBottomGapPx,
            )
        }
        val firstStripAvailH = (contentBottomLimitPx - (page.cursorY + firstStripTopGap)).coerceAtLeast(1)

        val planned = ArrayList<PlannedImageStrip>()
        var srcStart = 0
        var prevSrcEnd = 0
        var prevOverlapped = false
        var isFirstStrip = true

        fun computeOverlapFraction(curSrcStart: Int, curSrcHeight: Int): Float =
            if (prevOverlapped && curSrcHeight > 0 && prevSrcEnd > curSrcStart) {
                ((prevSrcEnd - curSrcStart).toFloat() / curSrcHeight.toFloat()).coerceIn(0f, 0.9f)
            } else {
                0f
            }

        while (srcStart < intrinsicH && planned.size < MAX_TALL_IMAGE_STRIPS) {
            if (isCancelled()) {
                throw CancellationException("Pagination cancelled")
            }
            val rawAvailH = if (isFirstStrip) minOf(firstStripAvailH, normalStripMaxH) else normalStripMaxH
            val remainingSrcH = intrinsicH - srcStart
            val remainingDrawH = (remainingSrcH * pixelsPerSrcPx).roundToInt().coerceAtLeast(1)

            if (remainingDrawH <= rawAvailH) {
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = remainingSrcH,
                        drawWidthPx = stripDrawW,
                        drawHeightPx = remainingDrawH.coerceAtMost(rawAvailH),
                        hasOverlapFromPrevious = prevOverlapped,
                        overlapFractionFromPrevious = computeOverlapFraction(srcStart, remainingSrcH),
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                break
            }
            if (planned.size == MAX_TALL_IMAGE_STRIPS - 1) {
                val (fitW, fitH) = computeImageDimensions(
                    intrinsicW = intrinsicW,
                    intrinsicH = remainingSrcH,
                    maxWidthPx = stripDrawW,
                    maxHeightPx = rawAvailH,
                    minDimensionPx = 1,
                )
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = remainingSrcH,
                        drawWidthPx = fitW,
                        drawHeightPx = fitH,
                        hasOverlapFromPrevious = prevOverlapped,
                        overlapFractionFromPrevious = computeOverlapFraction(srcStart, remainingSrcH),
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                break
            }

            val idealSrcSpan = floor(rawAvailH.toDouble() / pixelsPerSrcPx).toInt().coerceAtLeast(1)
            val idealSrcEnd = (srcStart + idealSrcSpan).coerceAtMost(intrinsicH)
            if (idealSrcEnd >= intrinsicH) {
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = remainingSrcH,
                        drawWidthPx = stripDrawW,
                        drawHeightPx = minOf(rawAvailH, remainingDrawH),
                        hasOverlapFromPrevious = prevOverlapped,
                        overlapFractionFromPrevious = computeOverlapFraction(srcStart, remainingSrcH),
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                break
            }

            if (enableContinuousTallImageStrips) {
                val stripSrcH = idealSrcEnd - srcStart
                val stripDrawH = (stripSrcH * pixelsPerSrcPx).roundToInt().coerceIn(1, rawAvailH)
                planned.add(
                    PlannedImageStrip(
                        srcTopPx = srcStart,
                        srcHeightPx = stripSrcH,
                        drawWidthPx = stripDrawW,
                        drawHeightPx = stripDrawH,
                        hasOverlapFromPrevious = false,
                        overlapFractionFromPrevious = 0f,
                        startsOnNewPage = !isFirstStrip,
                    ),
                )
                prevSrcEnd = idealSrcEnd
                srcStart = idealSrcEnd
                prevOverlapped = false
            } else {
                val minSearchY = (srcStart + (idealSrcSpan * TALL_IMAGE_GUTTER_SEARCH_START_FRACTION).roundToInt())
                    .coerceIn(srcStart + 1, idealSrcEnd)
                val resolver = imageGutterResolver
                val localPath = block.localPath
                val gutterY = if (resolver != null &&
                    !localPath.isNullOrBlank() &&
                    minSearchY < idealSrcEnd
                ) {
                    runCatching {
                        resolver.findHorizontalGutterY(
                            localPath = localPath,
                            intrinsicWidthPx = intrinsicW,
                            intrinsicHeightPx = intrinsicH,
                            minSrcY = minSearchY,
                            maxSrcY = idealSrcEnd,
                            preferredSrcY = idealSrcEnd,
                        )
                    }.getOrNull()?.takeIf { it in (srcStart + 1) until intrinsicH && it <= idealSrcEnd }
                } else {
                    null
                }
                if (gutterY != null) {
                    val stripSrcH = gutterY - srcStart
                    val stripDrawH = (stripSrcH * pixelsPerSrcPx).roundToInt().coerceIn(1, rawAvailH)
                    planned.add(
                        PlannedImageStrip(
                            srcTopPx = srcStart,
                            srcHeightPx = stripSrcH,
                            drawWidthPx = stripDrawW,
                            drawHeightPx = stripDrawH,
                            hasOverlapFromPrevious = prevOverlapped,
                            overlapFractionFromPrevious = computeOverlapFraction(srcStart, stripSrcH),
                            startsOnNewPage = !isFirstStrip,
                        ),
                    )
                    prevSrcEnd = gutterY
                    srcStart = gutterY
                    prevOverlapped = false
                } else {
                    val stripSrcH = idealSrcEnd - srcStart
                    val stripDrawH = (stripSrcH * pixelsPerSrcPx).roundToInt().coerceIn(1, rawAvailH)
                    planned.add(
                        PlannedImageStrip(
                            srcTopPx = srcStart,
                            srcHeightPx = stripSrcH,
                            drawWidthPx = stripDrawW,
                            drawHeightPx = stripDrawH,
                            hasOverlapFromPrevious = prevOverlapped,
                            overlapFractionFromPrevious = computeOverlapFraction(srcStart, stripSrcH),
                            startsOnNewPage = !isFirstStrip,
                        ),
                    )
                    prevSrcEnd = idealSrcEnd
                    val overlapSrcPx = (idealSrcSpan * TALL_IMAGE_OVERLAP_FRACTION).roundToInt().coerceAtLeast(1)
                    srcStart = (idealSrcEnd - overlapSrcPx).coerceAtLeast(srcStart + 1)
                    prevOverlapped = true
                }
            }
            isFirstStrip = false
        }

        val totalStrips = planned.size
        val blockCharLen = (blockGlobalEnd - blockGlobalStart).coerceAtLeast(0)
        var runningCharStart = blockGlobalStart
        for ((stripIdx, strip) in planned.withIndex()) {
            if (strip.startsOnNewPage) {
                page = commitCurrentPageAndReset()
            }
            val y = if (stripIdx == 0) {
                page.cursorY + firstStripTopGap
            } else {
                page.cursorY
            }
            val x = resolveImageHorizontalX(contentLeftPx, contentWidthPx, strip.drawWidthPx, imageAlign)
            val isLastStrip = stripIdx == planned.lastIndex
            val nextCursorY = if (isLastStrip) {
                y + strip.drawHeightPx + bottomGapPx
            } else {
                y + strip.drawHeightPx
            }
            val stripCharStart = runningCharStart
            val stripCharEnd = if (isLastStrip) {
                blockGlobalEnd
            } else {
                val stripSrcEnd = (strip.srcTopPx + strip.srcHeightPx).coerceIn(0, intrinsicH)
                val proportionalEnd = blockGlobalStart +
                    ((stripSrcEnd.toDouble() / intrinsicH.toDouble()) * blockCharLen.toDouble()).roundToInt()
                if (blockCharLen >= totalStrips) {
                    val minEnd = stripCharStart + 1
                    val maxEnd = (blockGlobalEnd - (totalStrips - 1 - stripIdx)).coerceAtLeast(minEnd)
                    proportionalEnd.coerceIn(minEnd, maxEnd)
                } else {
                    proportionalEnd.coerceIn(stripCharStart, blockGlobalEnd)
                }
            }
            runningCharStart = stripCharEnd
            page.addSlice(
                slice = PageSlice.ImageSlice(
                    blockIndex = blockIndex,
                    xPx = x,
                    yPx = y,
                    widthPx = strip.drawWidthPx,
                    heightPx = strip.drawHeightPx,
                    src = block.src,
                    localPath = block.localPath,
                    alt = block.alt,
                    isAnimated = block.isAnimated,
                    linkUrl = block.linkUrl,
                    title = block.title,
                    showAltBadge = baseShowAltBadge && stripIdx == 0,
                    srcLeftPx = 0,
                    srcTopPx = strip.srcTopPx,
                    srcWidthPx = intrinsicW,
                    srcHeightPx = strip.srcHeightPx,
                    stripIndex = stripIdx,
                    stripCount = totalStrips,
                    hasOverlapFromPrevious = strip.hasOverlapFromPrevious,
                    overlapFractionFromPrevious = strip.overlapFractionFromPrevious,
                    isTallImageStrip = totalStrips > 1,
                    intrinsicWidthPx = intrinsicW,
                    intrinsicHeightPx = intrinsicH,
                    unavailableReason = block.unavailableReason,
                ),
                charStart = stripCharStart,
                charEnd = stripCharEnd,
                nextCursorY = nextCursorY,
            )
            page.lastCssBottomGapPx = if (isLastStrip && usesCssBottomMargin) bottomGapPx else 0
        }
        return page
    }

    private data class ResolvedPublisherImageConstraints(
        val containerBoxW: Int,
        val imgW: Float?,
        val imgMaxW: Int?,
        val imgH: Float?,
        val imgMaxH: Int?,
    )

    private fun resolveCssLengthPx(
        length: CssLength,
        percentBasePx: Int,
        bodyTextSizePx: Float,
        density: Float,
    ): Float = when (length.unit) {
        CssLengthUnit.EM -> length.value * bodyTextSizePx
        CssLengthUnit.PERCENT -> length.value * percentBasePx.toFloat()
        CssLengthUnit.PX -> length.value * density
    }.coerceAtLeast(1f)

    private fun resolvePublisherImageConstraints(
        pubImg: PublisherImageStyle,
        contentWidthPx: Int,
        wideCappedWidth: Int,
        fullPageBudgetPx: Int,
        bodyTextSizePx: Float,
        density: Float,
    ): ResolvedPublisherImageConstraints {
        var containerBoxW = contentWidthPx
        pubImg.containerWidth?.let { cw ->
            val resolved = resolveCssLengthPx(cw, contentWidthPx, bodyTextSizePx, density).roundToInt()
            containerBoxW = minOf(containerBoxW, resolved)
        }
        for (cmw in pubImg.containerMaxWidths) {
            val resolved = resolveCssLengthPx(cmw, contentWidthPx, bodyTextSizePx, density).roundToInt()
            containerBoxW = minOf(containerBoxW, resolved)
        }
        containerBoxW = containerBoxW.coerceIn(1, wideCappedWidth)

        val imgW = pubImg.width?.let { resolveCssLengthPx(it, containerBoxW, bodyTextSizePx, density) }
        val imgMaxW = pubImg.maxWidth?.let {
            resolveCssLengthPx(it, containerBoxW, bodyTextSizePx, density).roundToInt().coerceAtLeast(1)
        }
        val imgH = pubImg.height?.let { resolveCssLengthPx(it, fullPageBudgetPx, bodyTextSizePx, density) }
        val imgMaxH = pubImg.maxHeight?.let {
            resolveCssLengthPx(it, fullPageBudgetPx, bodyTextSizePx, density).roundToInt().coerceAtLeast(1)
        }
        return ResolvedPublisherImageConstraints(
            containerBoxW = containerBoxW,
            imgW = imgW,
            imgMaxW = imgMaxW,
            imgH = imgH,
            imgMaxH = imgMaxH,
        )
    }

    private fun computeExplicitPublisherImageDimensions(
        intrinsicW: Int,
        intrinsicH: Int,
        targetW: Float?,
        targetH: Float?,
        maxW: Int,
        maxH: Int,
        density: Float,
    ): Pair<Int, Int> {
        val safeMaxW = maxW.coerceAtLeast(1)
        val safeMaxH = maxH.coerceAtLeast(1)
        val baseW = (if (intrinsicW > 0) intrinsicW else safeMaxW).toFloat().coerceAtLeast(1f)
        val baseH = (if (intrinsicH > 0) intrinsicH else ((safeMaxW * 3) / 4).coerceAtLeast(1)).toFloat().coerceAtLeast(1f)

        var scale = when {
            targetW != null && targetH != null -> minOf(targetW / baseW, targetH / baseH)
            targetW != null -> targetW / baseW
            targetH != null -> targetH / baseH
            else -> minOf(safeMaxW / baseW, safeMaxH / baseH)
        }
        val maxScale = minOf(safeMaxW / baseW, safeMaxH / baseH)
        if (scale > maxScale) {
            scale = maxScale
        }
        val minAxisPx = (4f * density).roundToInt().coerceAtLeast(4).toFloat()
        val maxBaseAxis = maxOf(baseW, baseH)
        if (maxBaseAxis * scale < minAxisPx) {
            val minScale = minAxisPx / maxBaseAxis
            scale = minOf(maxOf(scale, minScale), maxScale)
        }
        val w = (baseW * scale).roundToInt().coerceIn(1, safeMaxW)
        val h = (baseH * scale).roundToInt().coerceIn(1, safeMaxH)
        return w to h
    }

    private fun resolveImageHorizontalX(
        contentLeftPx: Int,
        contentWidthPx: Int,
        drawWidthPx: Int,
        textAlign: BlockTextAlign?,
    ): Int {
        if (drawWidthPx >= contentWidthPx) return contentLeftPx
        return when (textAlign) {
            BlockTextAlign.LEFT -> contentLeftPx
            BlockTextAlign.RIGHT -> contentLeftPx + contentWidthPx - drawWidthPx
            BlockTextAlign.CENTER, BlockTextAlign.JUSTIFY, null ->
                contentLeftPx + (contentWidthPx - drawWidthPx) / 2
        }
    }

    private fun estimateEmbedTitleLines(title: String?, innerWidthPx: Int, titleTextSizePx: Float): Int {
        if (title.isNullOrBlank()) return 0
        val avgCharPx = (titleTextSizePx * 0.5f).coerceAtLeast(1f)
        val charsPerLine = (innerWidthPx.coerceAtLeast(1) / avgCharPx).toInt().coerceAtLeast(1)
        return if (title.length <= charsPerLine) 1 else 2
    }

    private fun computeImageDimensions(
        intrinsicW: Int,
        intrinsicH: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
        minDimensionPx: Int = 24,
    ): Pair<Int, Int> {
        val safeMaxW = maxWidthPx.coerceAtLeast(1)
        val safeMaxH = maxHeightPx.coerceAtLeast(1)
        val minW = minOf(minDimensionPx, safeMaxW).coerceAtLeast(1)
        val minH = minOf(minDimensionPx, safeMaxH).coerceAtLeast(1)
        val baseW = if (intrinsicW > 0) intrinsicW else safeMaxW
        val baseH = if (intrinsicH > 0) intrinsicH else ((safeMaxW * 3) / 4).coerceAtLeast(1)
        val scaleW = safeMaxW.toFloat() / baseW.toFloat()
        val scaleH = safeMaxH.toFloat() / baseH.toFloat()
        val isTinyIcon = intrinsicW in 1..63 && intrinsicH in 1..63
        val scale = if (isTinyIcon) {
            minOf(scaleW, scaleH, 2.0f)
        } else {
            minOf(scaleW, scaleH)
        }
        val w = (baseW * scale).roundToInt().coerceIn(minW, safeMaxW)
        val h = (baseH * scale).roundToInt().coerceIn(minH, safeMaxH)
        return w to h
    }

    companion object {
        const val DEFAULT_DUAL_PANE_GUTTER_DP = 32f
        const val MAX_WIDE_IMAGE_WIDTH_DP = 440f
        const val MAX_SMALL_IMAGE_WIDTH_DP = 240f
        const val SMALL_IMAGE_CAP_THRESHOLD_PX = 200
        const val MAX_WIDE_EMBED_WIDTH_DP = 480f
        const val TALL_IMAGE_MIN_ASPECT_RATIO = 2.2f
        const val TALL_IMAGE_MIN_PAGE_MULTIPLE = 1.35f
        const val TALL_IMAGE_MIN_INTRINSIC_WIDTH_PX = 48
        const val MAX_TALL_IMAGE_STRIPS = 40
        const val MAX_CONTINUOUS_STRIP_DRAW_HEIGHT_PX = 1_600
        const val TALL_IMAGE_START_REMAINING_FRACTION = 0.35f
        const val TALL_IMAGE_GUTTER_SEARCH_START_FRACTION = 0.80f
        const val TALL_IMAGE_OVERLAP_FRACTION = 0.10f

        fun computeContentStamp(doc: ParsedDocument): Int =
            com.epod.reader.engine.computeContentStamp(doc)

        const val DEFAULT_MAX_CACHED_LAYOUTS = 2
        const val DEFAULT_MAX_CACHED_CHARS = 600_000
        val DEFAULT_CHAPTER_PARALLELISM: Int =
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    }
}
