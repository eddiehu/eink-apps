package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkPagerBar
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.computePagerBarReserveDp
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.xray.XRayMentionExcerpt
import com.epod.reader.ui.state.WordLookupSheetState

internal sealed interface WordLookupPageItem {
    data class EmptyMentions(
        val sectionHeading: String,
        val message: String,
    ) : WordLookupPageItem

    data class ExcerptSlice(
        val sectionHeading: String?,
        val chapterTitle: String?,
        val snippet: AnnotatedString,
    ) : WordLookupPageItem

    data class ExplainAction(
        val showDividerAbove: Boolean,
        val label: String,
        val enabled: Boolean,
        val hint: String?,
        val error: String?,
    ) : WordLookupPageItem

    data class ExplanationBox(
        val heading: String?,
        val paragraphs: List<String>,
    ) : WordLookupPageItem
}

@Composable
internal fun WordLookupSheet(
    state: WordLookupSheetState,
    onExplainOnline: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalCutoutInset: Dp = 0.dp,
    hostedInSheet: Boolean = false,
    nonEInkMode: Boolean = EInkTheme.style.isTonal,
) {
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val allMatches = remember(state.matchedEntities, state.matchedEntity) {
        state.matchedEntities.ifEmpty { listOfNotNull(state.matchedEntity) }
    }
    if (allMatches.isNotEmpty()) {
        var selectedMatchIndex by remember(state.globalCharOffset, state.expandedPhrase, allMatches) {
            mutableIntStateOf(0)
        }
        val safeIdx = selectedMatchIndex.coerceIn(0, allMatches.lastIndex)
        XRayEntityCardSheet(
            card = allMatches[safeIdx],
            onDismiss = latestOnDismiss,
            modifier = modifier,
            horizontalCutoutInset = horizontalCutoutInset,
            hostedInSheet = hostedInSheet,
            nonEInkMode = nonEInkMode,
            matchedEntities = allMatches,
            selectedMatchIndex = safeIdx,
            onSelectMatchIndex = { selectedMatchIndex = it },
        )
        return
    }

    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val density = LocalDensity.current
    val typography = EInkTheme.typography
    val textMeasurer = rememberTextMeasurer(cacheSize = 128)
    val scrollState = rememberScrollState()
    var currentPage by remember(state.globalCharOffset, state.expandedPhrase) { mutableIntStateOf(0) }
    LaunchedEffect(state.globalCharOffset, state.expandedPhrase) {
        scrollState.scrollTo(0)
    }

    val highlightedExcerpts = remember(state.priorExcerpts) {
        state.priorExcerpts.map { excerpt ->
            val highlighted = buildAnnotatedString {
                append(excerpt.snippet)
                val s = excerpt.matchStartInSnippet.coerceIn(0, excerpt.snippet.length)
                val e = excerpt.matchEndInSnippet.coerceIn(s, excerpt.snippet.length)
                if (e > s) {
                    addStyle(
                        SpanStyle(
                            fontWeight = FontWeight.Bold,
                            textDecoration = TextDecoration.Underline,
                        ),
                        s,
                        e,
                    )
                }
            }
            excerpt.chapterTitle?.takeIf { it.isNotBlank() } to highlighted
        }
    }

    XRayModalSheetBackdrop(
        onDismiss = latestOnDismiss,
        hostedInSheet = hostedInSheet,
        modifier = modifier,
        horizontalCutoutInset = horizontalCutoutInset,
    ) { maxCardHeight, cardWidthDp, hPadDp ->
        val sectionLabelStyle = typography.sectionLabel
        val bodyStyle = typography.body
        val headingStyle = typography.heading
        val captionStyle = typography.caption
        val captionBoldStyle = captionStyle.copy(fontWeight = FontWeight.Bold)
        val buttonStyle = typography.button

        val maxCardHeightPx = with(density) { maxCardHeight.roundToPx() }
        val innerWidthPx = with(density) { (cardWidthDp - hPadDp * 2).coerceAtLeast(80.dp).roundToPx() }
        val headerTextWidthPx = with(density) {
            (cardWidthDp - hPadDp * 2 - 34.dp - 8.dp).coerceAtLeast(48.dp).roundToPx()
        }
        val itemGapPx = with(density) { 10.dp.roundToPx() }
        val titleGapPx = with(density) { 2.dp.roundToPx() }
        val dividerPx = with(density) { 1.dp.roundToPx() }.coerceAtLeast(1)
        val buttonMinHeightPx = with(density) { 40.dp.roundToPx() }
        val buttonPadVPx = with(density) { 16.dp.roundToPx() }
        val buttonPadHPx = with(density) { 20.dp.roundToPx() }
        val boxPadPx = with(density) { 20.dp.roundToPx() }
        val boxInnerGapPx = with(density) { 4.dp.roundToPx() }
        val pagerBarReservePx = with(density) { computePagerBarReserveDp(density.fontScale).dp.roundToPx() }

        val lookupPages = if (nonEInkMode) {
            null
        } else {
            val topChromePx = with(density) {
                (if (style.isTonal) 18.dp else style.barDividerWidth).roundToPx()
            }
            val headerPadVPx = with(density) { 20.dp.roundToPx() }
            val bodyPadVPx = with(density) { 20.dp.roundToPx() }
            val closeBtnPx = with(density) { 34.dp.roundToPx() }
            val safetyMarginPx = with(density) { 4.dp.roundToPx() }

            val titleText = state.expandedPhrase.ifBlank { state.tappedWord }
            val titleH = measureCeilHeight(
                textMeasurer = textMeasurer,
                text = titleText,
                style = headingStyle,
                maxWidthPx = headerTextWidthPx,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitleH = measureCeilHeight(
                textMeasurer = textMeasurer,
                text = "Prior mentions in book",
                style = captionStyle,
                maxWidthPx = headerTextWidthPx,
                maxLines = 1,
            )
            val headerLeftH = titleH + titleGapPx + subtitleH
            val headerRowH = maxOf(closeBtnPx, headerLeftH) + headerPadVPx
            val headerChromePx = topChromePx + headerRowH + dividerPx + bodyPadVPx + safetyMarginPx
            val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
            val navBarBottomInsetPx = if (hostedInSheet && !isKompaktPreview) {
                WindowInsets.navigationBars.getBottom(density)
            } else {
                0
            }
            val effectiveMaxCardHeightPx = (maxCardHeightPx - navBarBottomInsetPx).coerceAtLeast(1)
            val maxBodyHeightPx = (effectiveMaxCardHeightPx - headerChromePx).coerceAtLeast(72)

            remember(
                state,
                highlightedExcerpts,
                innerWidthPx,
                maxBodyHeightPx,
                pagerBarReservePx,
                density.density,
                density.fontScale,
                typography,
            ) {
                val pass1 = paginateWordLookupContent(
                    state = state,
                    highlightedExcerpts = highlightedExcerpts,
                    innerWidthPx = innerWidthPx,
                    safePageHeightPx = maxBodyHeightPx,
                    itemGapPx = itemGapPx,
                    titleGapPx = titleGapPx,
                    dividerPx = dividerPx,
                    buttonMinHeightPx = buttonMinHeightPx,
                    buttonPadVPx = buttonPadVPx,
                    buttonPadHPx = buttonPadHPx,
                    boxPadPx = boxPadPx,
                    boxInnerGapPx = boxInnerGapPx,
                    sectionLabelStyle = sectionLabelStyle,
                    bodyStyle = bodyStyle,
                    captionStyle = captionStyle,
                    captionBoldStyle = captionBoldStyle,
                    buttonStyle = buttonStyle,
                    textMeasurer = textMeasurer,
                )
                if (pass1.size <= 1) {
                    pass1
                } else {
                    val pagedBudgetPx = (maxBodyHeightPx - pagerBarReservePx).coerceAtLeast(48)
                    paginateWordLookupContent(
                        state = state,
                        highlightedExcerpts = highlightedExcerpts,
                        innerWidthPx = innerWidthPx,
                        safePageHeightPx = pagedBudgetPx,
                        itemGapPx = itemGapPx,
                        titleGapPx = titleGapPx,
                        dividerPx = dividerPx,
                        buttonMinHeightPx = buttonMinHeightPx,
                        buttonPadVPx = buttonPadVPx,
                        buttonPadHPx = buttonPadHPx,
                        boxPadPx = boxPadPx,
                        boxInnerGapPx = boxInnerGapPx,
                        sectionLabelStyle = sectionLabelStyle,
                        bodyStyle = bodyStyle,
                        captionStyle = captionStyle,
                        captionBoldStyle = captionBoldStyle,
                        buttonStyle = buttonStyle,
                        textMeasurer = textMeasurer,
                    )
                }
            }
        }

        val totalPages = lookupPages?.size?.coerceAtLeast(1) ?: 1
        val safePage = currentPage.coerceIn(0, totalPages - 1)
        LaunchedEffect(totalPages) {
            if (currentPage >= totalPages) {
                currentPage = (totalPages - 1).coerceAtLeast(0)
            }
        }
        val pinMultiPageEInkHeight = !nonEInkMode && totalPages > 1

        XRayModalSheetSurface(
            hostedInSheet = hostedInSheet,
            nonEInkMode = nonEInkMode,
            horizontalCutoutInset = horizontalCutoutInset,
            maxCardHeight = maxCardHeight,
            pinFixedHeight = pinMultiPageEInkHeight,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = hPadDp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    SelectionContainer {
                        BasicText(
                            text = state.expandedPhrase.ifBlank { state.tappedWord },
                            style = EInkTypography.heading.copy(color = colors.ink),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicText(
                        text = "Prior mentions in book",
                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        maxLines = 1,
                    )
                }
                EInkIconButton(
                    contentDescription = "Close lookup",
                    onClick = latestOnDismiss,
                    buttonSize = 34.dp,
                    modifier = Modifier.size(34.dp),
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
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState)
                        .padding(horizontal = hPadDp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicText(
                        text = "EARLIER MENTIONS",
                        style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                    )
                    if (highlightedExcerpts.isEmpty()) {
                        BasicText(
                            text = "No earlier mentions found before this point.",
                            style = EInkTypography.body.copy(color = colors.inkSecondary),
                        )
                    } else {
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                highlightedExcerpts.forEach { (chTitle, highlighted) ->
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        chTitle?.let { title ->
                                            BasicText(
                                                text = title,
                                                style = EInkTypography.caption.copy(
                                                    color = colors.ink,
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        BasicText(
                                            text = highlighted,
                                            style = EInkTypography.body.copy(color = colors.ink),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    EInkDivider(thickness = 1.dp)

                    val explainText = if (state.isExplainingOnline) "Explaining…" else "Explain with AI"
                    EInkButton(
                        text = explainText,
                        onClick = onExplainOnline,
                        filled = true,
                        enabled = state.isOnline && state.hasApiKey && !state.isExplainingOnline,
                        minHeight = 40.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (!state.hasApiKey) {
                        BasicText(
                            text = "Add a Gemini API key in Settings \u2192 AI X-Ray for online explanations.",
                            style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        )
                    } else if (!state.isOnline) {
                        BasicText(
                            text = "Offline — AI explanation unavailable.",
                            style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        )
                    }

                    state.onlineError?.takeIf { it.isNotBlank() }?.let { err ->
                        BasicText(
                            text = err,
                            style = EInkTypography.caption.copy(
                                color = colors.danger,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                    }

                    state.onlineExplanation?.takeIf { it.isNotBlank() }?.let { explanation ->
                        SelectionContainer {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(style.controlBorderWidth, colors.border, EInkButtonShape)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                BasicText(
                                    text = "AI EXPLANATION",
                                    style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                )
                                BasicText(
                                    text = explanation,
                                    style = EInkTypography.body.copy(color = colors.ink),
                                )
                            }
                        }
                    }
                }
            } else {
                val pageItems = lookupPages!![safePage]
                val excerptItems = pageItems.filterIsInstance<WordLookupPageItem.ExcerptSlice>()
                val trailingItems = pageItems.filter { it !is WordLookupPageItem.ExcerptSlice }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = pinMultiPageEInkHeight)
                        .then(
                            if (totalPages > 1) {
                                Modifier.eInkHorizontalSwipe(
                                    threshold = 56.dp,
                                    onSwipeLeft = {
                                        currentPage = (safePage + 1).coerceAtMost(totalPages - 1)
                                    },
                                    onSwipeRight = {
                                        currentPage = (safePage - 1).coerceAtLeast(0)
                                    },
                                )
                            } else {
                                Modifier
                            },
                        )
                        .padding(horizontal = hPadDp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (excerptItems.isNotEmpty()) {
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                excerptItems.forEach { excerpt ->
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        excerpt.sectionHeading?.let { hdr ->
                                            BasicText(
                                                text = hdr,
                                                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                            )
                                        }
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            excerpt.chapterTitle?.let { chTitle ->
                                                BasicText(
                                                    text = chTitle,
                                                    style = EInkTypography.caption.copy(
                                                        color = colors.ink,
                                                        fontWeight = FontWeight.Bold,
                                                    ),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            if (excerpt.snippet.isNotEmpty()) {
                                                BasicText(
                                                    text = excerpt.snippet,
                                                    style = EInkTypography.body.copy(color = colors.ink),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    trailingItems.forEach { item ->
                        when (item) {
                            is WordLookupPageItem.EmptyMentions -> {
                                BasicText(
                                    text = item.sectionHeading,
                                    style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                )
                                BasicText(
                                    text = item.message,
                                    style = EInkTypography.body.copy(color = colors.inkSecondary),
                                )
                            }
                            is WordLookupPageItem.ExplainAction -> {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (item.showDividerAbove) {
                                        EInkDivider(thickness = 1.dp)
                                    }
                                    EInkButton(
                                        text = item.label,
                                        onClick = onExplainOnline,
                                        filled = true,
                                        enabled = item.enabled,
                                        minHeight = 40.dp,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    item.hint?.let { hint ->
                                        BasicText(
                                            text = hint,
                                            style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                        )
                                    }
                                    item.error?.let { err ->
                                        BasicText(
                                            text = err,
                                            style = EInkTypography.caption.copy(
                                                color = colors.danger,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                        )
                                    }
                                }
                            }
                            is WordLookupPageItem.ExplanationBox -> {
                                SelectionContainer {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .border(style.controlBorderWidth, colors.border, EInkButtonShape)
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        item.heading?.let { hdr ->
                                            BasicText(
                                                text = hdr,
                                                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                            )
                                        }
                                        item.paragraphs.forEach { para ->
                                            BasicText(
                                                text = para,
                                                style = EInkTypography.body.copy(color = colors.ink),
                                            )
                                        }
                                    }
                                }
                            }
                            is WordLookupPageItem.ExcerptSlice -> Unit
                        }
                    }
                }
                if (totalPages > 1) {
                    EInkDivider(thickness = 1.dp)
                    EInkPagerBar(
                        currentPage = safePage,
                        totalPages = totalPages,
                        onPrev = { currentPage = (safePage - 1).coerceAtLeast(0) },
                        onNext = { currentPage = (safePage + 1).coerceAtMost(totalPages - 1) },
                        modifier = if (!hostedInSheet && horizontalCutoutInset > 0.dp) {
                            Modifier.padding(horizontal = horizontalCutoutInset)
                        } else {
                            Modifier
                        },
                    )
                }
            }
        }
    }
}

internal fun paginateWordLookupContent(
    state: WordLookupSheetState,
    highlightedExcerpts: List<Pair<String?, AnnotatedString>>,
    innerWidthPx: Int,
    safePageHeightPx: Int,
    itemGapPx: Int,
    titleGapPx: Int,
    dividerPx: Int,
    buttonMinHeightPx: Int,
    buttonPadVPx: Int,
    buttonPadHPx: Int,
    boxPadPx: Int,
    boxInnerGapPx: Int,
    sectionLabelStyle: TextStyle,
    bodyStyle: TextStyle,
    captionStyle: TextStyle,
    captionBoldStyle: TextStyle,
    buttonStyle: TextStyle,
    textMeasurer: TextMeasurer,
): List<List<WordLookupPageItem>> {
    val safeWidth = innerWidthPx.coerceAtLeast(32)
    val safeHeight = safePageHeightPx.coerceAtLeast(1)
    val safeGap = itemGapPx.coerceAtLeast(0)
    val safeTitleGap = titleGapPx.coerceAtLeast(0)

    val pages = ArrayList<List<WordLookupPageItem>>()
    var currentPage = ArrayList<WordLookupPageItem>()
    var usedHeightPx = 0
    var boxOpenOnCurrentPage = false

    fun finishPage() {
        if (currentPage.isNotEmpty()) {
            pages.add(currentPage)
            currentPage = ArrayList()
            usedHeightPx = 0
            boxOpenOnCurrentPage = false
        }
    }

    val mentionsHeadingH = measureCeilHeight(textMeasurer, "EARLIER MENTIONS", sectionLabelStyle, safeWidth)
    if (highlightedExcerpts.isEmpty()) {
        val emptyMsg = "No earlier mentions found before this point."
        val emptyMsgH = measureCeilHeight(textMeasurer, emptyMsg, bodyStyle, safeWidth)
        currentPage.add(
            WordLookupPageItem.EmptyMentions(
                sectionHeading = "EARLIER MENTIONS",
                message = emptyMsg,
            ),
        )
        usedHeightPx += mentionsHeadingH + safeGap + emptyMsgH
    } else {
        for (excerptIdx in highlightedExcerpts.indices) {
            val (chapterTitle, highlighted) = highlightedExcerpts[excerptIdx]
            val chapterTitleH = chapterTitle?.let { title ->
                measureCeilHeight(
                    textMeasurer = textMeasurer,
                    text = title,
                    style = captionBoldStyle,
                    maxWidthPx = safeWidth,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } ?: 0
            val layout = textMeasurer.measure(
                text = highlighted,
                style = bodyStyle,
                constraints = Constraints(maxWidth = safeWidth),
            )
            streamMeasuredLines(
                text = highlighted,
                layout = layout,
                safeBudgetPx = safeHeight,
                currentPageIsEmpty = { currentPage.isEmpty() },
                usedHeightPx = { usedHeightPx },
                finishPage = ::finishPage,
                sliceOverheadPx = { isFirstLine, _ ->
                    if (!isFirstLine) {
                        0
                    } else {
                        (if (excerptIdx == 0) mentionsHeadingH + safeGap else 0) +
                            (if (chapterTitleH > 0) chapterTitleH + safeTitleGap else 0)
                    }
                },
                gapWhenNonEmptyPx = { safeGap },
            ) { trimS, trimE, sliceH, isFirstLine, overhead, gap ->
                val isFirstExcerptLine = isFirstLine && excerptIdx == 0
                if (trimE > trimS || isFirstLine) {
                    currentPage.add(
                        WordLookupPageItem.ExcerptSlice(
                            sectionHeading = if (isFirstExcerptLine) "EARLIER MENTIONS" else null,
                            chapterTitle = if (isFirstLine) chapterTitle else null,
                            snippet = highlighted.subSequence(trimS, trimE),
                        ),
                    )
                    usedHeightPx += gap + overhead + sliceH
                }
            }
        }
    }

    val explainText = if (state.isExplainingOnline) "Explaining…" else "Explain with AI"
    val labelMaxWidth = (safeWidth - buttonPadHPx.coerceAtLeast(0)).coerceAtLeast(1)
    val labelH = measureCeilHeight(
        textMeasurer = textMeasurer,
        text = explainText,
        style = buttonStyle,
        maxWidthPx = labelMaxWidth,
        maxLines = 1,
    )
    val buttonH = maxOf(buttonMinHeightPx, labelH + buttonPadVPx)
    val hintMsg = when {
        !state.hasApiKey -> "Add a Gemini API key in Settings \u2192 AI X-Ray for online explanations."
        !state.isOnline -> "Offline — AI explanation unavailable."
        else -> null
    }
    val errorMsg = state.onlineError?.takeIf { it.isNotBlank() }
    val hintH = hintMsg?.let { measureCeilHeight(textMeasurer, it, captionStyle, safeWidth) + safeGap } ?: 0
    val errorH = errorMsg?.let { measureCeilHeight(textMeasurer, it, captionBoldStyle, safeWidth) + safeGap } ?: 0
    val actionH = buttonH + hintH + errorH

    val preActionGap = if (currentPage.isEmpty()) 0 else safeGap
    val preActionDiv = if (currentPage.isEmpty()) 0 else dividerPx + safeGap
    if (currentPage.isNotEmpty() && usedHeightPx + preActionGap + preActionDiv + actionH > safeHeight) {
        finishPage()
    }
    val showDiv = currentPage.isNotEmpty()
    val finalGapAndDiv = if (showDiv) safeGap + dividerPx + safeGap else 0
    currentPage.add(
        WordLookupPageItem.ExplainAction(
            showDividerAbove = showDiv,
            label = explainText,
            enabled = state.isOnline && state.hasApiKey && !state.isExplainingOnline,
            hint = hintMsg,
            error = errorMsg,
        ),
    )
    usedHeightPx += finalGapAndDiv + actionH

    val explanation = state.onlineExplanation?.takeIf { it.isNotBlank() }
    if (explanation != null) {
        val boxInnerWidth = (safeWidth - boxPadPx).coerceAtLeast(32)
        val aiHeadingH = measureCeilHeight(textMeasurer, "AI EXPLANATION", sectionLabelStyle, boxInnerWidth)
        val expParagraphs = splitParagraphs(explanation)
        for (pIdx in expParagraphs.indices) {
            val para = expParagraphs[pIdx]
            val layout = textMeasurer.measure(
                text = AnnotatedString(para),
                style = bodyStyle,
                constraints = Constraints(maxWidth = boxInnerWidth),
            )
            streamMeasuredLines(
                text = para,
                layout = layout,
                safeBudgetPx = safeHeight,
                currentPageIsEmpty = { currentPage.isEmpty() },
                usedHeightPx = { usedHeightPx },
                finishPage = ::finishPage,
                sliceOverheadPx = { isFirstLine, pageEmpty ->
                    val needsBoxChrome = pageEmpty || !boxOpenOnCurrentPage
                    val boxChromeH = if (needsBoxChrome) boxPadPx else 0
                    val hdrH = if (isFirstLine && pIdx == 0) aiHeadingH + boxInnerGapPx else 0
                    boxChromeH + hdrH
                },
                gapWhenNonEmptyPx = { if (boxOpenOnCurrentPage) boxInnerGapPx else safeGap },
            ) { trimS, trimE, sliceH, isFirstLine, overhead, gap ->
                val isFirstExpSlice = isFirstLine && pIdx == 0
                if (trimE > trimS || isFirstExpSlice) {
                    val chunkText = para.substring(trimS, trimE)
                    val lastItem = currentPage.lastOrNull()
                    if (boxOpenOnCurrentPage && lastItem is WordLookupPageItem.ExplanationBox) {
                        currentPage[currentPage.lastIndex] = lastItem.copy(
                            paragraphs = lastItem.paragraphs + chunkText,
                        )
                    } else {
                        currentPage.add(
                            WordLookupPageItem.ExplanationBox(
                                heading = if (isFirstExpSlice) "AI EXPLANATION" else null,
                                paragraphs = listOf(chunkText),
                            ),
                        )
                        boxOpenOnCurrentPage = true
                    }
                    usedHeightPx += gap + overhead + sliceH
                }
            }
        }
    }

    finishPage()
    return pages.ifEmpty { listOf(emptyList()) }
}

@Preview(name = "Word Lookup · Tonal Light", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun WordLookupSheetTonalKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            WordLookupSheet(
                state = WordLookupSheetState(
                    docId = "book_1",
                    tappedWord = "Highstorm",
                    expandedPhrase = "Highstorm",
                    globalCharOffset = 1800,
                    priorExcerpts = listOf(
                        XRayMentionExcerpt(
                            blockIndex = 0,
                            globalCharOffset = 420,
                            chapterTitle = "Prologue",
                            snippet = "…sheltered beneath the leeward stone before the Highstorm wall of wind struck the ridge…",
                            matchStartInSnippet = 48,
                            matchEndInSnippet = 57,
                        ),
                    ),
                    hasApiKey = true,
                    isOnline = true,
                ),
                onExplainOnline = {},
                onDismiss = {},
            )
        }
    }
}
