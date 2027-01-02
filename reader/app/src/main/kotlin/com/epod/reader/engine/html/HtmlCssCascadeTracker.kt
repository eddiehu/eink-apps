package com.epod.reader.engine.html

import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.splitClassTokens
import com.epod.reader.engine.epub.EpubCssParser
import com.epod.reader.engine.epub.EpubCssStylesheet
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.CssLength
import com.epod.reader.engine.model.CssLengthUnit
import com.epod.reader.engine.model.CssTextTransform
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.PublisherBlockStyle
import com.epod.reader.engine.model.PublisherImageStyle

internal data class OpenInlineSpan(
    val style: InlineStyle,
    val start: Int,
    val fromCss: Boolean = false,
    val sizeScale: Float = 1f,
    val ownerId: Int = 0,
    val openSeq: Int = 0,
) {
    fun toInlineStyleSpan(endPos: Int): InlineStyleSpan = InlineStyleSpan(
        start = start,
        end = endPos,
        style = style,
        fromCss = fromCss,
        sizeScale = sizeScale,
    )
}

internal data class OrderedInlineSpan(
    val span: InlineStyleSpan,
    val openSeq: Int,
)

internal fun closeOpenSpanTo(
    opened: OpenInlineSpan,
    endPos: Int,
    outClosedSpans: MutableList<OrderedInlineSpan>,
    maxSpansPerBlock: Int = HtmlBlockParser.MAX_SPANS_PER_BLOCK,
) {
    if (endPos > opened.start && outClosedSpans.size < maxSpansPerBlock) {
        outClosedSpans.add(OrderedInlineSpan(opened.toInlineStyleSpan(endPos), opened.openSeq))
    }
}

internal fun incrementTagCount(counts: MutableMap<String, Int>, tag: String) {
    counts[tag] = (counts[tag] ?: 0) + 1
}

internal fun decrementTagCount(counts: MutableMap<String, Int>, tag: String) {
    val prev = counts[tag] ?: return
    if (prev <= 1) {
        counts.remove(tag)
    } else {
        counts[tag] = prev - 1
    }
}

internal data class SuspendedCssSpan(
    val style: InlineStyle,
    val sizeScale: Float,
    val ownerId: Int,
    val openSeq: Int,
)

internal class ContainerCssFrame(
    val tag: String,
    val ownerId: Int,
    val ownBlockStyle: PublisherBlockStyle?,
    val inheritedFontSizeScale: Float,
    val inheritedFontWeight: CssFontWeight?,
    val inheritedFontStyle: CssFontStyle?,
    val inheritedTextAlign: BlockTextAlign?,
    val inheritedTextTransform: CssTextTransform?,
    val inheritedSmallCaps: Boolean,
    val accumulatedMarginLeftEm: Float,
    val accumulatedMarginRightEm: Float,
    val effectiveContainerWidth: CssLength? = null,
    val effectiveContainerMaxWidths: List<CssLength> = emptyList(),
    val suspendedSpans: List<SuspendedCssSpan>? = null,
    var lastChildBlockTag: String? = null,
)

internal class LeafCssEntry(
    val tag: String,
    val ownerId: Int,
    val effectiveContainerWidth: CssLength? = null,
    val effectiveContainerMaxWidths: List<CssLength> = emptyList(),
    val suspendedSpans: List<SuspendedCssSpan>? = null,
)

internal class InlineCssEntry(
    val tag: String,
    val ownerId: Int,
    val suspendedSpans: List<SuspendedCssSpan>? = null,
)

internal data class CssCascadeSnapshot(
    val containerDepth: Int,
    val inlineCssTagStack: List<InlineCssEntry>,
    val inlineTagCounts: Map<String, Int>,
    val activeLeafBlockCss: LeafCssEntry?,
    val activeBlockPublisherStyle: PublisherBlockStyle?,
    val rootLastBlockTag: String?,
)

/**
 * Tracks EPUB CSS container/leaf/inline cascade stacks, inherited block properties, bounded stack
 * depths, O(1) tag-close checks, and suspension/resumption of ancestor CSS spans on resets.
 */
internal class HtmlCssCascadeTracker(
    private val cssStylesheet: EpubCssStylesheet?,
    private val activeText: StringBuilder,
    private val openInlineStack: ArrayList<OpenInlineSpan>,
    private val closedSpans: ArrayList<OrderedInlineSpan>,
    private val nextSpanSeq: () -> Int,
) {
    private val containerCssStack = ArrayList<ContainerCssFrame>()
    private val containerTagCounts = HashMap<String, Int>()
    private var activeLeafBlockCss: LeafCssEntry? = null
    private val inlineCssTagStack = ArrayList<InlineCssEntry>()
    private val inlineTagCounts = HashMap<String, Int>()
    private val activeCssOwnerIds = HashSet<Int>()

    var activeBlockPublisherStyle: PublisherBlockStyle? = null
        private set
    private var rootLastBlockTag: String? = null
    private var nextCssOwnerId = 1

    private fun allocOwnerId(): Int {
        val id = nextCssOwnerId++
        activeCssOwnerIds.add(id)
        return id
    }

    private fun pushCssInlineStyle(
        style: InlineStyle,
        sizeScale: Float = 1f,
        ownerId: Int,
    ) {
        if (openInlineStack.size >= HtmlBlockParser.MAX_OPEN_INLINE_STACK_DEPTH) return
        openInlineStack.add(
            OpenInlineSpan(
                style = style,
                start = activeText.length,
                fromCss = true,
                sizeScale = sizeScale,
                ownerId = ownerId,
                openSeq = nextSpanSeq(),
            ),
        )
    }

    private fun closeCssOwnerSpans(ownerId: Int) {
        if (ownerId == 0) return
        activeCssOwnerIds.remove(ownerId)
        if (openInlineStack.isEmpty()) return
        val endPos = activeText.length
        for (i in openInlineStack.lastIndex downTo 0) {
            if (openInlineStack[i].ownerId == ownerId) {
                val opened = openInlineStack.removeAt(i)
                closeOpenSpanTo(opened, endPos, closedSpans)
            }
        }
    }

    private fun suspendMatchingCssSpans(
        suspendTransform: Boolean,
        suspendSmallCaps: Boolean,
        suspendUnderline: Boolean,
        suspendStrike: Boolean,
    ): List<SuspendedCssSpan>? {
        if ((!suspendTransform && !suspendSmallCaps && !suspendUnderline && !suspendStrike) ||
            openInlineStack.isEmpty()
        ) {
            return null
        }
        val endPos = activeText.length
        var suspended: ArrayList<SuspendedCssSpan>? = null
        var writeIdx = 0
        for (readIdx in openInlineStack.indices) {
            val opened = openInlineStack[readIdx]
            val matches = opened.fromCss && when (opened.style) {
                InlineStyle.UPPERCASE, InlineStyle.LOWERCASE, InlineStyle.CAPITALIZE -> suspendTransform
                InlineStyle.SMALL_CAPS -> suspendSmallCaps
                InlineStyle.UNDERLINE -> suspendUnderline
                InlineStyle.STRIKETHROUGH -> suspendStrike
                else -> false
            }
            if (matches) {
                closeOpenSpanTo(opened, endPos, closedSpans)
                if (suspended == null) suspended = ArrayList(2)
                suspended.add(
                    SuspendedCssSpan(
                        style = opened.style,
                        sizeScale = opened.sizeScale,
                        ownerId = opened.ownerId,
                        openSeq = opened.openSeq,
                    ),
                )
            } else {
                openInlineStack[writeIdx++] = opened
            }
        }
        while (openInlineStack.size > writeIdx) {
            openInlineStack.removeAt(openInlineStack.lastIndex)
        }
        return suspended
    }

    private fun resumeSuspendedCssSpans(suspended: List<SuspendedCssSpan>?) {
        if (suspended.isNullOrEmpty()) return
        val pos = activeText.length
        for (item in suspended) {
            if (item.ownerId != 0 && item.ownerId !in activeCssOwnerIds) continue
            if (openInlineStack.size >= HtmlBlockParser.MAX_OPEN_INLINE_STACK_DEPTH) break
            openInlineStack.add(
                OpenInlineSpan(
                    style = item.style,
                    start = pos,
                    fromCss = true,
                    sizeScale = item.sizeScale,
                    ownerId = item.ownerId,
                    openSeq = item.openSeq,
                ),
            )
        }
    }

    private fun hasActiveFromCssSpan(style: InlineStyle): Boolean =
        openInlineStack.any { it.fromCss && it.style == style }

    private fun pushBlockCssInlineSpans(
        textTransform: CssTextTransform?,
        smallCaps: Boolean?,
        textUnderline: Boolean?,
        textStrikethrough: Boolean?,
        ownerId: Int,
    ) {
        when (textTransform) {
            CssTextTransform.UPPERCASE -> pushCssInlineStyle(InlineStyle.UPPERCASE, ownerId = ownerId)
            CssTextTransform.LOWERCASE -> pushCssInlineStyle(InlineStyle.LOWERCASE, ownerId = ownerId)
            CssTextTransform.CAPITALIZE -> pushCssInlineStyle(InlineStyle.CAPITALIZE, ownerId = ownerId)
            CssTextTransform.NONE, null -> Unit
        }
        if (smallCaps == true) {
            pushCssInlineStyle(InlineStyle.SMALL_CAPS, ownerId = ownerId)
        }
        if (textUnderline == true) {
            pushCssInlineStyle(InlineStyle.UNDERLINE, ownerId = ownerId)
        }
        if (textStrikethrough == true) {
            pushCssInlineStyle(InlineStyle.STRIKETHROUGH, ownerId = ownerId)
        }
    }

    fun closeActiveLeafBlockCss() {
        val prevLeaf = activeLeafBlockCss ?: return
        activeLeafBlockCss = null
        closeCssOwnerSpans(prevLeaf.ownerId)
        resumeSuspendedCssSpans(prevLeaf.suspendedSpans)
        val parent = containerCssStack.lastOrNull()
        if (parent != null) {
            parent.lastChildBlockTag = prevLeaf.tag
            activeBlockPublisherStyle = parent.ownBlockStyle
        } else {
            rootLastBlockTag = prevLeaf.tag
            activeBlockPublisherStyle = null
        }
    }

    fun openCssBlockElement(
        tag: String,
        attrs: Map<String, String>,
        isSelfClosing: Boolean,
        isContainer: Boolean,
    ) {
        if (cssStylesheet == null) return
        closeActiveLeafBlockCss()
        val isBody = (tag == "body")
        val inlineStyle = attrs["style"]
        if (cssStylesheet.ruleCount == 0 && inlineStyle.isNullOrBlank() && containerCssStack.isEmpty()) {
            if (!isBody) {
                rootLastBlockTag = tag
            }
            activeBlockPublisherStyle = null
            return
        }
        if (!isSelfClosing && isContainer && containerCssStack.size >= MAX_CSS_CONTAINER_STACK_DEPTH) {
            activeBlockPublisherStyle = containerCssStack.lastOrNull()?.ownBlockStyle
            return
        }

        val parent = containerCssStack.lastOrNull()
        val prevSibling = if (parent != null) parent.lastChildBlockTag else rootLastBlockTag
        val classes = if (cssStylesheet.ruleCount > 0) splitClassTokens(attrs["class"]) else emptySet()
        val id = attrs["id"]
        val computed = cssStylesheet.resolve(
            tag = tag,
            classes = classes,
            id = id,
            inlineStyle = inlineStyle,
            prevSiblingTag = prevSibling,
        )

        if (isBody) {
            if (!isSelfClosing) {
                val bodyAlign = computed.textAlign?.takeIf {
                    it == BlockTextAlign.CENTER || it == BlockTextAlign.RIGHT
                }
                val suspendedSpans = suspendMatchingCssSpans(
                    suspendTransform = computed.textTransform != null,
                    suspendSmallCaps = computed.smallCaps == false,
                    suspendUnderline = computed.textUnderline == false,
                    suspendStrike = computed.textStrikethrough == false,
                )
                val pushTransform = computed.textTransform?.takeUnless { it == CssTextTransform.NONE }
                val ownerId = if (pushTransform != null ||
                    computed.smallCaps == true ||
                    computed.textUnderline == true ||
                    computed.textStrikethrough == true
                ) {
                    allocOwnerId()
                } else {
                    0
                }
                if (ownerId != 0) {
                    pushBlockCssInlineSpans(
                        textTransform = pushTransform,
                        smallCaps = computed.smallCaps,
                        textUnderline = computed.textUnderline,
                        textStrikethrough = computed.textStrikethrough,
                        ownerId = ownerId,
                    )
                }
                val bodyOwnStyle = PublisherBlockStyle(
                    fontWeight = computed.fontWeight,
                    fontStyle = computed.fontStyle,
                    textAlign = bodyAlign,
                ).takeUnless { it.isEmpty() }
                containerCssStack.add(
                    ContainerCssFrame(
                        tag = tag,
                        ownerId = ownerId,
                        ownBlockStyle = bodyOwnStyle,
                        inheritedFontSizeScale = 1f,
                        inheritedFontWeight = computed.fontWeight,
                        inheritedFontStyle = computed.fontStyle,
                        inheritedTextAlign = bodyAlign,
                        inheritedTextTransform = pushTransform,
                        inheritedSmallCaps = computed.smallCaps == true,
                        accumulatedMarginLeftEm = 0f,
                        accumulatedMarginRightEm = 0f,
                        suspendedSpans = suspendedSpans,
                    ),
                )
                incrementTagCount(containerTagCounts, tag)
                activeBlockPublisherStyle = bodyOwnStyle
            }
            return
        }

        val parentScale = parent?.inheritedFontSizeScale ?: 1f
        val combinedScale = if (computed.fontSizeScale != null) {
            (parentScale * computed.fontSizeScale).coerceIn(
                EpubCssParser.MIN_TEXT_SIZE_SCALE,
                EpubCssParser.MAX_TEXT_SIZE_SCALE,
            )
        } else {
            parentScale
        }
        val effectiveScale = combinedScale.takeUnless { it in 0.97f..1.03f }
        val effWeight = computed.fontWeight ?: parent?.inheritedFontWeight
        val effStyle = computed.fontStyle ?: parent?.inheritedFontStyle
        val isDifferentiated = tag in HEADING_TAGS ||
            tag == "blockquote" ||
            classes.isNotEmpty() ||
            !id.isNullOrBlank() ||
            !inlineStyle.isNullOrBlank() ||
            parent?.inheritedTextAlign != null ||
            effectiveScale != null
        val effAlign = when {
            computed.textAlign == BlockTextAlign.LEFT && !isDifferentiated -> null
            computed.textAlign != null -> computed.textAlign
            else -> parent?.inheritedTextAlign
        }
        val effMarginLeft = ((parent?.accumulatedMarginLeftEm ?: 0f) + (computed.marginLeftEm ?: 0f))
            .coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM)
        val effMarginRight = ((parent?.accumulatedMarginRightEm ?: 0f) + (computed.marginRightEm ?: 0f))
            .coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM)
        val blockStyle = PublisherBlockStyle(
            fontSizeScale = effectiveScale,
            fontWeight = effWeight,
            fontStyle = effStyle,
            textAlign = effAlign,
            marginTopEm = computed.marginTopEm,
            marginBottomEm = computed.marginBottomEm,
            marginLeftEm = effMarginLeft.takeIf { it > 0f || computed.marginLeftEm != null },
            marginRightEm = effMarginRight.takeIf { it > 0f || computed.marginRightEm != null },
            textIndentEm = computed.textIndentEm,
        ).takeUnless { it.isEmpty() }

        if (isSelfClosing) {
            if (parent != null) parent.lastChildBlockTag = tag else rootLastBlockTag = tag
            return
        }

        val suspendedSpans = suspendMatchingCssSpans(
            suspendTransform = computed.textTransform != null,
            suspendSmallCaps = computed.smallCaps == false,
            suspendUnderline = computed.textUnderline == false,
            suspendStrike = computed.textStrikethrough == false,
        )
        val pushTransform = computed.textTransform?.takeUnless { it == CssTextTransform.NONE }
        val pushSmallCaps = computed.smallCaps == true &&
            (isContainer || !hasActiveFromCssSpan(InlineStyle.SMALL_CAPS))
        val needsInlineSpan = pushTransform != null ||
            pushSmallCaps ||
            computed.textUnderline == true ||
            computed.textStrikethrough == true
        val ownerId = if (needsInlineSpan) allocOwnerId() else 0
        if (ownerId != 0) {
            pushBlockCssInlineSpans(
                textTransform = pushTransform,
                smallCaps = if (pushSmallCaps) true else null,
                textUnderline = computed.textUnderline,
                textStrikethrough = computed.textStrikethrough,
                ownerId = ownerId,
            )
        }

        val (effContainerWidth, effContainerMaxWidths) = composeContainerWidths(
            parentW = parent?.effectiveContainerWidth,
            parentMaxWs = parent?.effectiveContainerMaxWidths ?: emptyList(),
            ownW = computed.width,
            ownMaxW = computed.maxWidth,
        )

        if (isContainer) {
            val containerTransform = when (computed.textTransform) {
                CssTextTransform.NONE -> null
                null -> parent?.inheritedTextTransform
                else -> computed.textTransform
            }
            val containerSmallCaps = computed.smallCaps ?: (parent?.inheritedSmallCaps ?: false)
            containerCssStack.add(
                ContainerCssFrame(
                    tag = tag,
                    ownerId = ownerId,
                    ownBlockStyle = blockStyle,
                    inheritedFontSizeScale = combinedScale,
                    inheritedFontWeight = effWeight,
                    inheritedFontStyle = effStyle,
                    inheritedTextAlign = effAlign,
                    inheritedTextTransform = containerTransform,
                    inheritedSmallCaps = containerSmallCaps,
                    accumulatedMarginLeftEm = effMarginLeft,
                    accumulatedMarginRightEm = effMarginRight,
                    effectiveContainerWidth = effContainerWidth,
                    effectiveContainerMaxWidths = effContainerMaxWidths,
                    suspendedSpans = suspendedSpans,
                ),
            )
            incrementTagCount(containerTagCounts, tag)
            activeBlockPublisherStyle = blockStyle
        } else {
            activeLeafBlockCss = LeafCssEntry(
                tag = tag,
                ownerId = ownerId,
                effectiveContainerWidth = effContainerWidth,
                effectiveContainerMaxWidths = effContainerMaxWidths,
                suspendedSpans = suspendedSpans,
            )
            activeBlockPublisherStyle = blockStyle
        }
    }

    fun resolveImagePublisherStyle(
        tag: String,
        attrs: Map<String, String>,
    ): PublisherImageStyle? {
        if (cssStylesheet == null) return null
        val inlineStyle = attrs["style"]
        val parent = containerCssStack.lastOrNull()
        val prevSibling = if (activeLeafBlockCss != null) {
            null
        } else {
            parent?.lastChildBlockTag ?: rootLastBlockTag
        }
        val classes = if (cssStylesheet.ruleCount > 0) splitClassTokens(attrs["class"]) else emptySet()
        val computed = cssStylesheet.resolve(
            tag = tag,
            classes = classes,
            id = attrs["id"],
            inlineStyle = inlineStyle,
            prevSiblingTag = prevSibling,
        )
        val effWidth = when {
            computed.width != null -> computed.width
            computed.widthExplicitAuto -> null
            else -> EpubCssParser.parsePercentAttribute(attrs["width"])
        }
        val effHeight = when {
            computed.height != null -> computed.height
            computed.heightExplicitAuto -> null
            else -> EpubCssParser.parsePercentAttribute(attrs["height"])
        }
        val containerW = activeLeafBlockCss?.effectiveContainerWidth ?: parent?.effectiveContainerWidth
        val containerMaxWs = activeLeafBlockCss?.effectiveContainerMaxWidths
            ?: parent?.effectiveContainerMaxWidths
            ?: emptyList()
        val parentBlockStyle = activeBlockPublisherStyle
        val marginTop = maxOfNullable(parentBlockStyle?.marginTopEm, computed.marginTopEm)
        val marginBottom = maxOfNullable(parentBlockStyle?.marginBottomEm, computed.marginBottomEm)
        val effAlign = computed.textAlign ?: parentBlockStyle?.textAlign
        return PublisherImageStyle(
            width = effWidth,
            maxWidth = computed.maxWidth,
            height = effHeight,
            maxHeight = computed.maxHeight,
            containerWidth = containerW,
            containerMaxWidths = containerMaxWs,
            textAlign = effAlign,
            marginTopEm = marginTop,
            marginBottomEm = marginBottom,
        ).takeUnless { it.isEmpty() }
    }

    private fun composeContainerWidths(
        parentW: CssLength?,
        parentMaxWs: List<CssLength>,
        ownW: CssLength?,
        ownMaxW: CssLength?,
    ): Pair<CssLength?, List<CssLength>> {
        if (ownW == null && ownMaxW == null) return parentW to parentMaxWs
        val percentBase: CssLength? = when {
            parentW != null -> {
                val sameUnitMax = parentMaxWs.firstOrNull { it.unit == parentW.unit }
                if (sameUnitMax != null && sameUnitMax.value < parentW.value) sameUnitMax else parentW
            }
            else -> parentMaxWs.firstOrNull { it.unit == CssLengthUnit.PERCENT }
        }
        val effW = when {
            ownW == null -> parentW
            ownW.unit == CssLengthUnit.PERCENT && percentBase != null -> scaleCssLength(percentBase, ownW.value)
            else -> ownW
        }
        val nextMaxWs = ArrayList<CssLength>(3)
        nextMaxWs.addAll(parentMaxWs)
        if (ownW != null && parentW != null && ownW.unit != CssLengthUnit.PERCENT) {
            addContainerMaxConstraint(nextMaxWs, parentW)
        }
        if (ownMaxW != null) {
            if (ownMaxW.unit == CssLengthUnit.PERCENT) {
                if (ownMaxW.value < EpubCssParser.MAX_DIMENSION_PERCENT) {
                    val resolvedMax = if (percentBase != null) {
                        scaleCssLength(percentBase, ownMaxW.value)
                    } else {
                        ownMaxW
                    }
                    addContainerMaxConstraint(nextMaxWs, resolvedMax)
                }
            } else {
                addContainerMaxConstraint(nextMaxWs, ownMaxW)
            }
        }
        if (nextMaxWs.size > 1) {
            nextMaxWs.sortBy { it.unit.ordinal }
        }
        val finalMaxWs: List<CssLength> = if (nextMaxWs.isEmpty()) emptyList() else nextMaxWs
        return effW to finalMaxWs
    }

    private fun addContainerMaxConstraint(list: MutableList<CssLength>, candidate: CssLength) {
        if (candidate.unit == CssLengthUnit.PERCENT && candidate.value >= EpubCssParser.MAX_DIMENSION_PERCENT) {
            return
        }
        for (i in list.indices) {
            val existing = list[i]
            if (existing.unit == candidate.unit) {
                if (candidate.value < existing.value) {
                    list[i] = candidate
                }
                return
            }
        }
        list.add(candidate)
    }

    private fun scaleCssLength(base: CssLength, factor: Float): CssLength = when (base.unit) {
        CssLengthUnit.PERCENT -> CssLength(
            (base.value * factor).coerceIn(EpubCssParser.MIN_DIMENSION_PERCENT, EpubCssParser.MAX_DIMENSION_PERCENT),
            CssLengthUnit.PERCENT,
        )
        CssLengthUnit.EM -> CssLength(
            (base.value * factor).coerceIn(EpubCssParser.MIN_DIMENSION_EM, EpubCssParser.MAX_DIMENSION_EM),
            CssLengthUnit.EM,
        )
        CssLengthUnit.PX -> CssLength(
            (base.value * factor).coerceIn(EpubCssParser.MIN_DIMENSION_PX, EpubCssParser.MAX_DIMENSION_PX),
            CssLengthUnit.PX,
        )
    }

    private fun maxOfNullable(a: Float?, b: Float?): Float? = when {
        a == null -> b
        b == null -> a
        else -> maxOf(a, b)
    }

    fun isContainerOwner(ownerId: Int): Boolean =
        ownerId != 0 && containerCssStack.any { it.ownerId == ownerId }

    fun captureSnapshotForCell(): CssCascadeSnapshot = CssCascadeSnapshot(
        containerDepth = containerCssStack.size,
        inlineCssTagStack = ArrayList(inlineCssTagStack),
        inlineTagCounts = HashMap(inlineTagCounts),
        activeLeafBlockCss = activeLeafBlockCss,
        activeBlockPublisherStyle = activeBlockPublisherStyle,
        rootLastBlockTag = rootLastBlockTag,
    )

    fun resetForIsolatedCell() {
        activeLeafBlockCss = null
        inlineCssTagStack.clear()
        inlineTagCounts.clear()
        activeBlockPublisherStyle = containerCssStack.lastOrNull()?.ownBlockStyle
        rootLastBlockTag = null
    }

    fun restoreSnapshotAfterCell(snapshot: CssCascadeSnapshot) {
        activeLeafBlockCss = null
        while (containerCssStack.size > snapshot.containerDepth) {
            val popped = containerCssStack.removeAt(containerCssStack.lastIndex)
            decrementTagCount(containerTagCounts, popped.tag)
            activeCssOwnerIds.remove(popped.ownerId)
        }
        inlineCssTagStack.clear()
        inlineCssTagStack.addAll(snapshot.inlineCssTagStack)
        inlineTagCounts.clear()
        inlineTagCounts.putAll(snapshot.inlineTagCounts)
        activeLeafBlockCss = snapshot.activeLeafBlockCss
        activeBlockPublisherStyle = snapshot.activeBlockPublisherStyle
        rootLastBlockTag = snapshot.rootLastBlockTag
    }

    fun closeCssContainerElement(tag: String) {
        if (cssStylesheet == null) return
        closeActiveLeafBlockCss()
        if ((containerTagCounts[tag] ?: 0) <= 0) return
        val matchIdx = containerCssStack.indexOfLast { it.tag == tag }
        if (matchIdx >= 0) {
            while (containerCssStack.size > matchIdx) {
                val popped = containerCssStack.removeAt(containerCssStack.lastIndex)
                decrementTagCount(containerTagCounts, popped.tag)
                closeCssOwnerSpans(popped.ownerId)
                resumeSuspendedCssSpans(popped.suspendedSpans)
            }
            val newParent = containerCssStack.lastOrNull()
            if (tag != "body") {
                if (newParent != null) {
                    newParent.lastChildBlockTag = tag
                } else {
                    rootLastBlockTag = tag
                }
            }
            activeBlockPublisherStyle = newParent?.ownBlockStyle
        }
    }

    fun openCssInlineElement(
        tag: String,
        attrs: Map<String, String>,
        semanticSkipMask: Int = 0,
    ) {
        if (cssStylesheet == null) return
        val inlineStyle = attrs["style"]
        if (cssStylesheet.ruleCount == 0 && inlineStyle.isNullOrBlank()) return
        if (inlineCssTagStack.size >= MAX_CSS_INLINE_TAG_STACK_DEPTH) return

        val classes = if (cssStylesheet.ruleCount > 0) splitClassTokens(attrs["class"]) else emptySet()
        val computed = cssStylesheet.resolve(
            tag = tag,
            classes = classes,
            id = attrs["id"],
            inlineStyle = inlineStyle,
            prevSiblingTag = null,
        )

        val suspendedSpans = suspendMatchingCssSpans(
            suspendTransform = computed.textTransform != null,
            suspendSmallCaps = computed.smallCaps == false,
            suspendUnderline = computed.textUnderline == false,
            suspendStrike = computed.textStrikethrough == false,
        )

        var ownerId = 0
        fun ensureOwnerId(): Int {
            if (ownerId == 0) ownerId = allocOwnerId()
            return ownerId
        }

        if (computed.fontWeight == CssFontWeight.BOLD && (semanticSkipMask and SKIP_SEMANTIC_BOLD) == 0) {
            pushCssInlineStyle(InlineStyle.BOLD, ownerId = ensureOwnerId())
        }
        if (computed.fontStyle == CssFontStyle.ITALIC && (semanticSkipMask and SKIP_SEMANTIC_ITALIC) == 0) {
            pushCssInlineStyle(InlineStyle.ITALIC, ownerId = ensureOwnerId())
        }
        if (computed.textUnderline == true && (semanticSkipMask and SKIP_SEMANTIC_UNDERLINE) == 0) {
            pushCssInlineStyle(InlineStyle.UNDERLINE, ownerId = ensureOwnerId())
        }
        if (computed.textStrikethrough == true && (semanticSkipMask and SKIP_SEMANTIC_STRIKE) == 0) {
            pushCssInlineStyle(InlineStyle.STRIKETHROUGH, ownerId = ensureOwnerId())
        }
        when (computed.textTransform) {
            CssTextTransform.UPPERCASE -> pushCssInlineStyle(InlineStyle.UPPERCASE, ownerId = ensureOwnerId())
            CssTextTransform.LOWERCASE -> pushCssInlineStyle(InlineStyle.LOWERCASE, ownerId = ensureOwnerId())
            CssTextTransform.CAPITALIZE -> pushCssInlineStyle(InlineStyle.CAPITALIZE, ownerId = ensureOwnerId())
            CssTextTransform.NONE, null -> Unit
        }
        if (computed.smallCaps == true) {
            pushCssInlineStyle(InlineStyle.SMALL_CAPS, ownerId = ensureOwnerId())
        }
        val scale = computed.fontSizeScale
        if (scale != null && scale !in 0.97f..1.03f && (semanticSkipMask and SKIP_SEMANTIC_FONT_SIZE) == 0) {
            pushCssInlineStyle(
                style = InlineStyle.FONT_SIZE,
                sizeScale = scale,
                ownerId = ensureOwnerId(),
            )
        }

        if (ownerId != 0 || !suspendedSpans.isNullOrEmpty() || inlineCssTagStack.isNotEmpty()) {
            inlineCssTagStack.add(
                InlineCssEntry(
                    tag = tag,
                    ownerId = ownerId,
                    suspendedSpans = suspendedSpans,
                ),
            )
            incrementTagCount(inlineTagCounts, tag)
        }
    }

    fun closeCssInlineElement(tag: String) {
        if (cssStylesheet == null || inlineCssTagStack.isEmpty()) return
        if ((inlineTagCounts[tag] ?: 0) <= 0) return
        val matchIdx = inlineCssTagStack.indexOfLast { it.tag == tag }
        if (matchIdx >= 0) {
            while (inlineCssTagStack.size > matchIdx) {
                val popped = inlineCssTagStack.removeAt(inlineCssTagStack.lastIndex)
                decrementTagCount(inlineTagCounts, popped.tag)
                closeCssOwnerSpans(popped.ownerId)
                resumeSuspendedCssSpans(popped.suspendedSpans)
            }
        }
    }

    companion object {
        const val MAX_CSS_CONTAINER_STACK_DEPTH = 128
        const val MAX_CSS_INLINE_TAG_STACK_DEPTH = 64

        const val SKIP_SEMANTIC_BOLD = 1 shl 0
        const val SKIP_SEMANTIC_ITALIC = 1 shl 1
        const val SKIP_SEMANTIC_UNDERLINE = 1 shl 2
        const val SKIP_SEMANTIC_STRIKE = 1 shl 3
        const val SKIP_SEMANTIC_FONT_SIZE = 1 shl 4

        val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
        val CSS_CONTAINER_TAGS = setOf(
            "body", "div", "section", "article", "main", "header", "address", "blockquote", "figure",
            "table", "colgroup", "thead", "tbody", "tfoot", "tr", "td", "th", "caption",
        )
    }
}
