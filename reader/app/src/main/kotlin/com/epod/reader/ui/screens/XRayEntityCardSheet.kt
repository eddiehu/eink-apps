package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayEntityCategory
import com.epod.reader.engine.XRayEntityTimelineEntry
import com.epod.reader.engine.XRayMentionExcerpt
import com.epod.reader.ui.WordLookupSheetState

@Composable
private fun XRayModalSheetContainer(
    onDismiss: () -> Unit,
    hostedInSheet: Boolean,
    modifier: Modifier = Modifier,
    horizontalCutoutInset: Dp = 0.dp,
    content: @Composable ColumnScope.(horizontalPad: Dp) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    if (!hostedInSheet) {
        BackHandler(enabled = true) { latestOnDismiss() }
    }

    val renderSheet: @Composable (Dp) -> Unit = { maxCardHeight ->
        val shape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
        val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
        val shadowTint = colors.shadowTint()
        val shadowModifier = if (style.overlayShadowElevation > 0.dp) {
            Modifier.shadow(
                elevation = style.overlayShadowElevation,
                shape = shape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
        } else {
            Modifier
        }
        val hPadDp = if (hostedInSheet) 14.dp else 14.dp + horizontalCutoutInset
        Column(
            modifier = Modifier
                .then(
                    if (hostedInSheet && horizontalCutoutInset > 0.dp) {
                        Modifier.padding(horizontal = horizontalCutoutInset)
                    } else {
                        Modifier
                    },
                )
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .heightIn(max = maxCardHeight)
                .then(shadowModifier)
                .background(sheetBg, shape)
                .then(if (hostedInSheet && !isKompaktPreview) Modifier.navigationBarsPadding() else Modifier)
                .then(
                    if (!hostedInSheet) {
                        Modifier.pointerInput(Unit) {
                            detectTapGestures { /* Consume taps inside sheet */ }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
            content(hPadDp)
        }
    }

    if (hostedInSheet) {
        BoxWithConstraints(
            modifier = modifier.fillMaxWidth(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val maxCardHeight = (maxHeight * 0.82f).coerceAtLeast(240.dp)
            renderSheet(maxCardHeight)
        }
    } else {
        BoxWithConstraints(
            modifier = modifier
                .fillMaxSize()
                .background(colors.scrim)
                .pointerInput(Unit) {
                    detectTapGestures { latestOnDismiss() }
                },
            contentAlignment = Alignment.BottomCenter,
        ) {
            val maxCardHeight = (maxHeight * 0.82f).coerceAtLeast(240.dp)
            renderSheet(maxCardHeight)
        }
    }
}

@Composable
internal fun XRayEntityCardSheet(
    card: XRayEntityCard,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalCutoutInset: Dp = 0.dp,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val scrollState = rememberScrollState()
    LaunchedEffect(card.entityId) {
        scrollState.scrollTo(0)
    }

    XRayModalSheetContainer(
        onDismiss = latestOnDismiss,
        hostedInSheet = hostedInSheet,
        modifier = modifier,
        horizontalCutoutInset = horizontalCutoutInset,
    ) { hPadDp ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = hPadDp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    XRayCategoryBadge(label = card.category.displayLabel)
                    if (card.timeline.isNotEmpty()) {
                        BasicText(
                            text = "${card.timeline.size} ${if (card.timeline.size == 1) "entry" else "entries"}",
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                        )
                    }
                }
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        BasicText(
                            text = card.canonicalName,
                            style = EInkTypography.heading.copy(color = colors.ink),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (card.aliases.isNotEmpty()) {
                            BasicText(
                                text = "Also: ${card.aliases.joinToString(", ")}",
                                style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            EInkIconButton(
                contentDescription = "Close X-Ray card",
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

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(scrollState)
                .padding(horizontal = hPadDp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (card.latestBio.isNotBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            BasicText(
                                text = "SO FAR",
                                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                            )
                            BasicText(
                                text = card.latestBio,
                                style = EInkTypography.body.copy(color = colors.ink),
                            )
                        }
                    }
                    if (card.timeline.isNotEmpty()) {
                        if (card.latestBio.isNotBlank()) {
                            EInkDivider(thickness = 1.dp)
                        }
                        BasicText(
                            text = "TIMELINE",
                            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            card.timeline.forEach { entry ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    BasicText(
                                        text = entry.blockTitle,
                                        style = EInkTypography.caption.copy(
                                            color = colors.ink,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val detailText = entry.eventInBlock.ifBlank { entry.bioSnapshot }
                                    if (detailText.isNotBlank()) {
                                        BasicText(
                                            text = detailText,
                                            style = EInkTypography.body.copy(color = colors.inkSecondary),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WordLookupSheet(
    state: WordLookupSheetState,
    onExplainOnline: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalCutoutInset: Dp = 0.dp,
    hostedInSheet: Boolean = false,
) {
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val matched = state.matchedEntity
    if (matched != null) {
        XRayEntityCardSheet(
            card = matched,
            onDismiss = latestOnDismiss,
            modifier = modifier,
            horizontalCutoutInset = horizontalCutoutInset,
            hostedInSheet = hostedInSheet,
        )
        return
    }

    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val scrollState = rememberScrollState()
    LaunchedEffect(state.globalCharOffset, state.expandedPhrase) {
        scrollState.scrollTo(0)
    }

    XRayModalSheetContainer(
        onDismiss = latestOnDismiss,
        hostedInSheet = hostedInSheet,
        modifier = modifier,
        horizontalCutoutInset = horizontalCutoutInset,
    ) { hPadDp ->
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
            if (state.priorExcerpts.isEmpty()) {
                BasicText(
                    text = "No earlier mentions found before this point.",
                    style = EInkTypography.body.copy(color = colors.inkSecondary),
                )
            } else {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        state.priorExcerpts.forEach { excerpt ->
                            val highlighted = remember(excerpt) {
                                buildAnnotatedString {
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
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                excerpt.chapterTitle?.takeIf { it.isNotBlank() }?.let { chTitle ->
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
    }
}

@Composable
internal fun XRayCategoryBadge(
    label: String,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Box(
        modifier = modifier
            .clip(EInkButtonShape)
            .background(colors.surface, EInkButtonShape)
            .border(style.subtleBorderWidth, colors.border, EInkButtonShape)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        BasicText(
            text = label.uppercase(),
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
    }
}

@Composable
internal fun XRayCellularConfirmDialog(
    onUseCellular: () -> Unit,
    onQueueWifiOnly: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    isFullBook: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val latestOnCancel by rememberUpdatedState(onCancel)
    BackHandler(enabled = true) { latestOnCancel() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.scrim)
            .pointerInput(Unit) {
                detectTapGestures { latestOnCancel() }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        val shape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
        val bg = if (style.isTonal) colors.surfaceElevated else colors.surface
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .background(bg, shape)
                .pointerInput(Unit) {
                    detectTapGestures { /* Consume taps */ }
                },
        ) {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = "Use cellular data?",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                )
                BasicText(
                    text = if (isFullBook) {
                        "Unmetered Wi-Fi is not connected. Index the full book now on cellular data or queue for Wi-Fi?"
                    } else {
                        "Unmetered Wi-Fi is not connected. Prepare X-Ray now on cellular data or queue for Wi-Fi?"
                    },
                    style = EInkTypography.body.copy(color = colors.inkSecondary),
                )
                Spacer(modifier = Modifier.height(2.dp))
                EInkButton(
                    text = "Use Cellular",
                    onClick = onUseCellular,
                    filled = true,
                    minHeight = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EInkButton(
                        text = "Wi-Fi Only",
                        onClick = onQueueWifiOnly,
                        filled = false,
                        minHeight = 40.dp,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.weight(1f),
                    )
                    EInkButton(
                        text = "Cancel",
                        onClick = latestOnCancel,
                        filled = false,
                        minHeight = 40.dp,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Preview(name = "XRay Entity Card · Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayEntityCardSheetKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            XRayEntityCardSheet(
                card = XRayEntityCard(
                    entityId = "kaladin",
                    category = XRayEntityCategory.CHARACTER,
                    canonicalName = "Kaladin Stormblessed",
                    aliases = listOf("Bridgeboy", "Kal"),
                    firstBlockIndex = 1,
                    latestBio = "Former army surgeon turned spearman enslaved in Bridge Four on the Shattered Plains. Driven to protect his men even under impossible odds.",
                    timeline = listOf(
                        XRayEntityTimelineEntry(
                            blockIndex = 4,
                            blockTitle = "Chapter 4: The Chasm",
                            bioSnapshot = "",
                            eventInBlock = "Led Bridge Four through the chasm run and recovered armor shards.",
                        ),
                        XRayEntityTimelineEntry(
                            blockIndex = 1,
                            blockTitle = "Chapter 1: Honor Is Dead",
                            bioSnapshot = "",
                            eventInBlock = "Arrived at the Shattered Plains in a slave wagon with Syl.",
                        ),
                    ),
                    lastSeenBlockIndex = 4,
                ),
                onDismiss = {},
            )
        }
    }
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
