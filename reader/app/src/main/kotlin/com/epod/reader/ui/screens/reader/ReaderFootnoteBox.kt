package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.BackArrowGlyph
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.ui.state.ReaderReturnAnchor
import kotlin.math.roundToInt

private const val FOOTNOTE_URL_TAG = "FOOTNOTE_URL"

internal fun buildFootnoteAnnotatedString(
    richText: RichText,
    accentColor: Color,
    bodyFontSize: TextUnit,
    monoFontFamily: FontFamily,
    applyPublisherTextSizing: Boolean = false,
    applyPublisherTextTransform: Boolean = false,
    applyPublisherTextDecorations: Boolean = false,
): AnnotatedString {
    val (displayText, smallCapsRanges) = AndroidStaticLayoutMeasurer.transformDisplayText(
        rich = richText,
        applyPublisherTextTransform = applyPublisherTextTransform,
    )
    val len = displayText.length
    return buildAnnotatedString {
        append(displayText)
        if (applyPublisherTextSizing) {
            for (range in smallCapsRanges) {
                val rs = range.first.coerceIn(0, len)
                val re = (range.last + 1).coerceIn(0, len)
                if (re > rs) {
                    addStyle(
                        SpanStyle(fontSize = bodyFontSize * AndroidStaticLayoutMeasurer.SMALL_CAPS_SCALE),
                        rs,
                        re,
                    )
                }
            }
        }
        for (span in richText.spans) {
            val s = span.start.coerceIn(0, len)
            val e = span.end.coerceIn(0, len)
            if (e <= s) continue
            when (span.style) {
                InlineStyle.BOLD -> {
                    if (!span.fromCss || applyPublisherTextDecorations) {
                        addStyle(SpanStyle(fontWeight = FontWeight.Bold), s, e)
                    }
                }
                InlineStyle.ITALIC -> {
                    if (!span.fromCss || applyPublisherTextDecorations) {
                        addStyle(SpanStyle(fontStyle = FontStyle.Italic), s, e)
                    }
                }
                InlineStyle.CODE -> {
                    addStyle(SpanStyle(fontFamily = monoFontFamily), s, e)
                }
                InlineStyle.UNDERLINE -> {
                    if (!span.fromCss || applyPublisherTextDecorations) {
                        addStyle(SpanStyle(textDecoration = TextDecoration.Underline), s, e)
                    }
                }
                InlineStyle.STRIKETHROUGH -> {
                    if (!span.fromCss || applyPublisherTextDecorations) {
                        addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), s, e)
                    }
                }
                InlineStyle.FONT_SIZE -> {
                    if (!span.fromCss || applyPublisherTextSizing) {
                        val scale = span.sizeScale.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.65f, 1.65f)
                        if (scale != null) {
                            addStyle(SpanStyle(fontSize = bodyFontSize * scale), s, e)
                        }
                    }
                }
                InlineStyle.SUPERSCRIPT -> {
                    addStyle(
                        SpanStyle(
                            baselineShift = BaselineShift.Superscript,
                            fontSize = bodyFontSize * AndroidStaticLayoutMeasurer.SUP_SUB_SCALE,
                        ),
                        s,
                        e,
                    )
                }
                InlineStyle.SUBSCRIPT -> {
                    addStyle(
                        SpanStyle(
                            baselineShift = BaselineShift.Subscript,
                            fontSize = bodyFontSize * AndroidStaticLayoutMeasurer.SUP_SUB_SCALE,
                        ),
                        s,
                        e,
                    )
                }
                InlineStyle.UPPERCASE,
                InlineStyle.LOWERCASE,
                InlineStyle.CAPITALIZE,
                InlineStyle.SMALL_CAPS,
                -> Unit
            }
        }
        for (link in richText.links) {
            val s = link.start.coerceIn(0, len)
            val e = link.end.coerceIn(0, len)
            if (e <= s) continue
            addStyle(
                SpanStyle(
                    color = accentColor,
                    textDecoration = TextDecoration.Underline,
                ),
                s,
                e,
            )
            addStringAnnotation(
                tag = FOOTNOTE_URL_TAG,
                annotation = link.url,
                start = s,
                end = e,
            )
        }
    }
}

internal fun paginateFootnoteParagraphs(
    paragraphs: List<AnnotatedString>,
    textStyle: TextStyle,
    textMeasurer: TextMeasurer,
    maxWidthPx: Int,
    maxHeightWithoutPagerPx: Int,
    pagerBarHeightPx: Int,
    paragraphGapPx: Int,
): List<List<AnnotatedString>> {
    if (paragraphs.isEmpty()) return listOf(emptyList())
    val safeWidth = maxWidthPx.coerceAtLeast(32)
    val safeMaxHeight = maxHeightWithoutPagerPx.coerceAtLeast(32)

    val layouts = paragraphs.map { para ->
        textMeasurer.measure(
            text = para,
            style = textStyle,
            constraints = Constraints(maxWidth = safeWidth),
        )
    }

    fun packWithBudget(budgetPx: Int): List<List<AnnotatedString>> {
        val safeBudget = budgetPx.coerceAtLeast(24)
        val pages = ArrayList<List<AnnotatedString>>()
        var currentPage = ArrayList<AnnotatedString>()
        var usedHeight = 0

        fun finishPage() {
            if (currentPage.isNotEmpty()) {
                pages.add(currentPage)
                currentPage = ArrayList()
                usedHeight = 0
            }
        }

        for (pIdx in paragraphs.indices) {
            val para = paragraphs[pIdx]
            val layout = layouts[pIdx]
            val lineCount = layout.lineCount.coerceAtLeast(1)
            var firstLine = 0

            while (firstLine < lineCount) {
                val gap = if (currentPage.isEmpty()) 0 else paragraphGapPx
                val lineTop = layout.getLineTop(firstLine)
                val firstLineH = (layout.getLineBottom(firstLine) - lineTop).coerceAtLeast(1f)
                val avail = safeBudget - (usedHeight + gap)
                if (firstLineH > avail && currentPage.isNotEmpty()) {
                    finishPage()
                    continue
                }

                val sliceBudget = (safeBudget - (usedHeight + gap)).coerceAtLeast(firstLineH.roundToInt())
                var lastLine = firstLine
                while (lastLine + 1 < lineCount) {
                    val candH = layout.getLineBottom(lastLine + 1) - lineTop
                    if (candH <= sliceBudget) {
                        lastLine++
                    } else {
                        break
                    }
                }

                val startChar = layout.getLineStart(firstLine).coerceIn(0, para.length)
                var endChar = if (lastLine == lineCount - 1) {
                    para.length
                } else {
                    layout.getLineEnd(lastLine).coerceIn(startChar, para.length)
                }
                while (endChar > startChar && (para[endChar - 1] == '\n' || para[endChar - 1] == ' ')) {
                    endChar--
                }
                if (endChar > startChar) {
                    currentPage.add(para.subSequence(startChar, endChar))
                    val sliceH = (layout.getLineBottom(lastLine) - lineTop).roundToInt().coerceAtLeast(1)
                    usedHeight += gap + sliceH
                }
                firstLine = lastLine + 1
                if (firstLine < lineCount) {
                    finishPage()
                }
            }
        }
        finishPage()
        return pages.ifEmpty { listOf(emptyList()) }
    }

    val singlePass = packWithBudget(safeMaxHeight)
    if (singlePass.size <= 1) return singlePass
    val pagedBudget = (safeMaxHeight - pagerBarHeightPx).coerceAtLeast(48)
    return packWithBudget(pagedBudget)
}

internal fun computeFootnoteChromeReserveDp(fontScale: Float = 1f): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val extraScale = (safeScale - 1f).coerceAtLeast(0f)
    return 74f + 16f * extraScale
}

internal fun computeFootnotePagerBarHeightDp(fontScale: Float = 1f): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val extraScale = (safeScale - 1f).coerceAtLeast(0f)
    return 44f + 12f * extraScale
}

internal fun computeFootnoteMaxCardHeightDp(viewportHeightDp: Float): Float {
    val safeViewport = viewportHeightDp.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    if (safeViewport <= 0f) return 180f
    val ratioCap = safeViewport * 0.82f
    val scrimSafeCap = (safeViewport - 56f).coerceAtLeast(0f)
    val minHeight = minOf(180f, safeViewport)
    return minOf(ratioCap, scrimSafeCap).coerceIn(minHeight, safeViewport)
}

@Composable
internal fun ReaderFootnoteBox(
    footnote: FootnoteDefinition,
    currentPage: Int,
    nonEInkMode: Boolean,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    horizontalCutoutInset: Dp = 0.dp,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    onJumpToNote: () -> Unit,
    onClickExternalUrl: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val density = LocalDensity.current
    val readingFontScale = EInkTheme.systemFontScale
    val readingDensity = remember(density, readingFontScale) {
        if (readingFontScale == density.fontScale) {
            density
        } else {
            Density(density = density.density, fontScale = readingFontScale)
        }
    }
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestOnPageChange by rememberUpdatedState(onPageChange)
    val latestOnTotalPagesChanged by rememberUpdatedState(onTotalPagesChanged)
    val latestOnClickExternalUrl by rememberUpdatedState(onClickExternalUrl)

    if (!hostedInSheet) {
        BackHandler(enabled = true) { latestOnDismiss() }
    }

    val resolvedReadingFont = remember(readingFontSelection.fontId, userFonts) {
        EInkFontCatalog.resolveSelectableOrFallback(
            fontId = readingFontSelection.fontId,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
    }
    val bodyFontFamily = rememberResolvedComposeFontFamily(
        family = resolvedReadingFont,
        preferredWeight = readingFontSelection.weight,
        preferredWidthPercent = readingFontSelection.widthPercent,
        customFontGeneration = formatting.customFontGeneration,
    )
    val monoFontEntry = remember(userFonts) {
        EInkFontCatalog.resolveOrFallback(
            fontId = EInkFontCatalog.DEFAULT_READING_MONO_ID,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_READING_MONO_ID,
        )
    }
    val monoFontFamily = rememberResolvedComposeFontFamily(
        family = monoFontEntry,
        preferredWeight = EInkFontWeight.REGULAR,
        customFontGeneration = formatting.customFontGeneration,
    )

    val noteFontSizeSp = (formatting.fontSizeSp * 0.94f).coerceIn(13f, 22f).sp
    val noteLineHeightSp = (noteFontSizeSp.value * formatting.lineHeightMultiplier.coerceIn(1.15f, 1.6f)).sp
    val baseBodyTypography = EInkTypography.body
    val bodyTextStyle = remember(
        baseBodyTypography,
        bodyFontFamily,
        noteFontSizeSp,
        noteLineHeightSp,
        colors.ink,
    ) {
        baseBodyTypography.copy(
            fontFamily = bodyFontFamily,
            fontSize = noteFontSizeSp,
            lineHeight = noteLineHeightSp,
            color = colors.ink,
        )
    }

    val opts = formatting.publisherStyles
    val annotatedParagraphs = remember(footnote, colors.accent, noteFontSizeSp, monoFontFamily, opts) {
        footnote.paragraphs.map { para ->
            buildFootnoteAnnotatedString(
                richText = para,
                accentColor = colors.accent,
                bodyFontSize = noteFontSizeSp,
                monoFontFamily = monoFontFamily,
                applyPublisherTextSizing = opts.textSizing,
                applyPublisherTextTransform = opts.textTransform,
                applyPublisherTextDecorations = opts.textDecorations,
            )
        }
    }

    val headerTitle = remember(footnote.label) {
        val clean = footnote.label.trim()
        if (clean.isNotEmpty()) "Footnote $clean" else "Footnote"
    }
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val layoutDirection = LocalLayoutDirection.current
    val textMeasurer = remember(fontFamilyResolver, readingDensity, layoutDirection) {
        TextMeasurer(
            defaultFontFamilyResolver = fontFamilyResolver,
            defaultDensity = readingDensity,
            defaultLayoutDirection = layoutDirection,
            cacheSize = 64,
        )
    }

    val containerModifier = if (hostedInSheet) {
        modifier
            .fillMaxWidth()
            .then(if (style.isTonal) Modifier.padding(10.dp) else Modifier)
    } else {
        modifier
            .fillMaxSize()
            .background(colors.scrim)
            .pointerInput(Unit) {
                detectTapGestures { latestOnDismiss() }
            }
            .then(if (style.isTonal) Modifier.padding(10.dp) else Modifier)
    }
    BoxWithConstraints(
        modifier = containerModifier,
        contentAlignment = Alignment.BottomCenter,
    ) {
        val maxViewportH = maxHeight
        val maxViewportW = maxWidth
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxViewportW)
        val maxCardHeight = computeFootnoteMaxCardHeightDp(maxViewportH.value).dp
        val cardWidthDp = minOf(maxViewportW, 680.dp)
        val hPadDp = (if (uiSpacing.isExpanded) uiSpacing.sheetHorizontalPaddingDp else 14.dp) + horizontalCutoutInset
        val bodyWidthPx = with(density) { (cardWidthDp - hPadDp * 2).coerceAtLeast(80.dp).roundToPx() }
        val headerAndChromeReserveDp = computeFootnoteChromeReserveDp(density.fontScale).dp +
            if (uiSpacing.isExpanded) 8.dp else 0.dp
        val maxBodyHeightPx = with(density) { (maxCardHeight - headerAndChromeReserveDp).coerceAtLeast(72.dp).roundToPx() }
        val pagerBarHeightPx = with(density) { computeFootnotePagerBarHeightDp(density.fontScale).dp.roundToPx() }
        val paragraphGapPx = with(density) { 8.dp.roundToPx() }

        val shape = if (style.isTonal) RoundedCornerShape(14.dp) else RectangleShape
        val cardSurfaceColor = if (style.isTonal) colors.surfaceElevated else colors.background
        val topBorderColor = if (style.isTonal) colors.border else colors.ink

        val cardPages = remember(
            nonEInkMode,
            annotatedParagraphs,
            bodyTextStyle,
            readingDensity,
            bodyWidthPx,
            maxBodyHeightPx,
            pagerBarHeightPx,
            paragraphGapPx,
        ) {
            if (nonEInkMode) {
                listOf(annotatedParagraphs)
            } else {
                paginateFootnoteParagraphs(
                    paragraphs = annotatedParagraphs,
                    textStyle = bodyTextStyle,
                    textMeasurer = textMeasurer,
                    maxWidthPx = bodyWidthPx,
                    maxHeightWithoutPagerPx = maxBodyHeightPx,
                    pagerBarHeightPx = pagerBarHeightPx,
                    paragraphGapPx = paragraphGapPx,
                )
            }
        }
        val totalPages = cardPages.size.coerceAtLeast(1)
        val safePage = currentPage.coerceIn(0, totalPages - 1)

        LaunchedEffect(totalPages) {
            latestOnTotalPagesChanged(totalPages)
        }

        val shadowTint = colors.shadowTint()
        val pinMultiPageEInkHeight = !nonEInkMode && totalPages > 1
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .then(
                    if (pinMultiPageEInkHeight) {
                        Modifier.height(maxCardHeight)
                    } else {
                        Modifier.heightIn(max = maxCardHeight)
                    },
                )
                .then(
                    if (style.overlayShadowElevation > 0.dp) {
                        Modifier.shadow(
                            elevation = style.overlayShadowElevation,
                            shape = shape,
                            clip = false,
                            ambientColor = shadowTint,
                            spotColor = shadowTint,
                        )
                    } else {
                        Modifier
                    },
                )
                .background(cardSurfaceColor, shape)
                .then(
                    if (style.isTonal) {
                        Modifier.border(width = 0.5.dp, color = colors.border, shape = shape)
                    } else if (maxViewportW > 680.dp) {
                        Modifier.border(width = style.barDividerWidth, color = colors.border)
                    } else {
                        Modifier
                    },
                )
                .pointerInput(Unit) {
                    detectTapGestures { /* Consume taps inside footnote box */ }
                },
        ) {
            if (!style.isTonal) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(style.barDividerWidth)
                        .background(topBorderColor),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = hPadDp, vertical = if (uiSpacing.isExpanded) 12.dp else 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
            ) {
                BasicText(
                    text = headerTitle,
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (footnote.targetBlockIndex != null) {
                    EInkButton(
                        text = "Go to note",
                        onClick = onJumpToNote,
                        filled = false,
                        minHeight = 32.dp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    )
                }
                EInkIconButton(
                    contentDescription = "Close footnote",
                    onClick = latestOnDismiss,
                    buttonSize = 32.dp,
                    modifier = Modifier.size(32.dp),
                ) { fgColor ->
                    CloseCrossGlyph(
                        color = fgColor,
                        strokeWidth = null,
                        insetFraction = 0.20f,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            EInkDivider(thickness = 1.dp)

            if (nonEInkMode) {
                val scrollState = rememberScrollState()
                LaunchedEffect(footnote.id) {
                    scrollState.scrollTo(0)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState)
                        .padding(horizontal = hPadDp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompositionLocalProvider(LocalDensity provides readingDensity) {
                        for (para in annotatedParagraphs) {
                            FootnoteParagraphText(
                                annotated = para,
                                textStyle = bodyTextStyle,
                                onClickUrl = latestOnClickExternalUrl,
                            )
                        }
                    }
                }
            } else {
                val visibleParagraphs = cardPages[safePage]
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = pinMultiPageEInkHeight)
                        .eInkHorizontalSwipe(
                            threshold = 56.dp,
                            onSwipeLeft = if (totalPages > 1) {
                                { latestOnPageChange((safePage + 1).coerceAtMost(totalPages - 1)) }
                            } else {
                                null
                            },
                            onSwipeRight = if (totalPages > 1) {
                                { latestOnPageChange((safePage - 1).coerceAtLeast(0)) }
                            } else {
                                null
                            },
                        )
                        .padding(horizontal = hPadDp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompositionLocalProvider(LocalDensity provides readingDensity) {
                        for (para in visibleParagraphs) {
                            FootnoteParagraphText(
                                annotated = para,
                                textStyle = bodyTextStyle,
                                onClickUrl = latestOnClickExternalUrl,
                            )
                        }
                    }
                }
                if (totalPages > 1) {
                    EInkDivider(thickness = 1.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPadDp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        EInkIconButton(
                            contentDescription = "Previous footnote page",
                            enabled = safePage > 0,
                            onClick = { latestOnPageChange(safePage - 1) },
                            buttonSize = 32.dp,
                            modifier = Modifier.size(32.dp),
                        ) { fgColor ->
                            ChevronGlyph(
                                color = fgColor,
                                directionLeft = true,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        BasicText(
                            text = "${safePage + 1} / $totalPages",
                            style = EInkTypography.caption.copy(
                                color = colors.ink,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        EInkIconButton(
                            contentDescription = "Next footnote page",
                            enabled = safePage < totalPages - 1,
                            onClick = { latestOnPageChange(safePage + 1) },
                            buttonSize = 32.dp,
                            modifier = Modifier.size(32.dp),
                        ) { fgColor ->
                            ChevronGlyph(
                                color = fgColor,
                                directionLeft = false,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FootnoteParagraphText(
    annotated: AnnotatedString,
    textStyle: TextStyle,
    onClickUrl: (String) -> Unit,
) {
    var layoutResult by remember(annotated) { mutableStateOf<TextLayoutResult?>(null) }
    val latestOnClickUrl by rememberUpdatedState(onClickUrl)
    BasicText(
        text = annotated,
        style = textStyle,
        onTextLayout = { layoutResult = it },
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(annotated) {
                detectTapGestures { pos ->
                    val layout = layoutResult ?: return@detectTapGestures
                    val offset = layout.getOffsetForPosition(pos)
                    val line = layout.getLineForOffset(offset)
                    if (pos.x > layout.getLineRight(line) + 16f ||
                        pos.y < layout.getLineTop(line) - 8f ||
                        pos.y > layout.getLineBottom(line) + 8f
                    ) {
                        return@detectTapGestures
                    }
                    val probeStart = (offset - 1).coerceAtLeast(0)
                    val probeEnd = (offset + 1).coerceAtMost(annotated.length)
                    val hit = annotated
                        .getStringAnnotations(FOOTNOTE_URL_TAG, offset, offset)
                        .firstOrNull()
                        ?: annotated
                            .getStringAnnotations(FOOTNOTE_URL_TAG, probeStart, probeEnd)
                            .firstOrNull()
                    if (hit != null) {
                        latestOnClickUrl(hit.item)
                    }
                }
            },
    )
}

@Composable
internal fun ReaderFootnoteReturnPill(
    returnAnchor: ReaderReturnAnchor,
    onReturnToText: () -> Unit,
    onDismissReturn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pillShape = if (style.isTonal) RoundedCornerShape(20.dp) else EInkButtonShape
    val bgColor = if (style.isTonal) colors.surface else colors.background
    val borderColor = if (style.isTonal) colors.border else colors.ink
    val borderWidth = if (style.isTonal) style.controlBorderWidth else 2.dp
    val labelText = returnAnchor.sourcePageNumber?.let { "Back to p. $it" } ?: "Back to text"
    val actionColor = if (style.isTonal) colors.accent else colors.ink

    val shadowTint = colors.shadowTint()

    Row(
        modifier = modifier
            .widthIn(max = 280.dp)
            .defaultMinSize(minHeight = 34.dp)
            .then(
                if (style.overlayShadowElevation > 0.dp) {
                    Modifier.shadow(
                        elevation = style.overlayShadowElevation,
                        shape = pillShape,
                        clip = false,
                        ambientColor = shadowTint,
                        spotColor = shadowTint,
                    )
                } else {
                    Modifier
                },
            )
            .clip(pillShape)
            .background(bgColor, pillShape)
            .border(width = borderWidth, color = borderColor, shape = pillShape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f, fill = false)
                .defaultMinSize(minHeight = 34.dp)
                .eInkClickable(
                    contentDescription = labelText,
                    onClick = onReturnToText,
                )
                .padding(start = 12.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BackArrowGlyph(
                color = actionColor,
                modifier = Modifier.size(13.dp),
            )
            BasicText(
                text = labelText,
                style = EInkTypography.caption.copy(
                    color = actionColor,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(18.dp)
                .background(colors.divider),
        )
        Box(
            modifier = Modifier
                .size(34.dp)
                .eInkClickable(
                    contentDescription = "Stay at note",
                    onClick = onDismissReturn,
                ),
            contentAlignment = Alignment.Center,
        ) {
            CloseCrossGlyph(
                color = colors.inkSecondary,
                strokeWidth = null,
                insetFraction = 0.20f,
                modifier = Modifier.size(11.dp),
            )
        }
    }
}

@Preview(name = "Footnote Box · E-Ink Day Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderFootnoteBoxEInkKompaktPreview() {
    val sampleText = "Yes, even Apple's own documentation admits this distinction."
    val links = listOf(InlineLinkSpan(start = 24, end = 37, url = "https://example.com/docs"))
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderFootnoteBox(
                footnote = FootnoteDefinition(
                    id = "fn1",
                    label = "1",
                    paragraphs = listOf(
                        RichText(
                            plainText = sampleText,
                            spans = listOf(InlineStyleSpan(5, 8, InlineStyle.ITALIC)),
                            links = links,
                        ),
                    ),
                    targetBlockIndex = 12,
                ),
                currentPage = 0,
                nonEInkMode = false,
                formatting = ReaderFormatting(),
                readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                userFonts = emptyList(),
                onPageChange = {},
                onTotalPagesChanged = {},
                onJumpToNote = {},
                onClickExternalUrl = {},
                onDismiss = {},
            )
        }
    }
}

@Preview(name = "Footnote Box · Non E-Ink Dark Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderFootnoteBoxNonEInkDarkKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.ON,
        nonEInkMode = true,
        darkColorTheme = DarkColorTheme.DARK_GRAY,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderFootnoteReturnPill(
                returnAnchor = ReaderReturnAnchor(charOffset = 400, sourcePageNumber = 42),
                onReturnToText = {},
                onDismissReturn = {},
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 16.dp),
            )
        }
    }
}
