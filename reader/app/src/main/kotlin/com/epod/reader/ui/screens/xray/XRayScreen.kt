package com.epod.reader.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.LocalEInkPickerState
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkPickerAnchor
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.engine.XRayBlockSummary
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayEntityCategory
import com.epod.reader.engine.XRayEntityTimelineEntry
import com.epod.reader.engine.XRayIndexingEstimate
import com.epod.reader.engine.XRayRecapSnapshot
import com.epod.reader.ui.XRayTab
import com.epod.reader.ui.XRayUiState

internal fun formatXRayHeaderBadge(
    snapshot: XRayRecapSnapshot?,
    bookState: XRayBookStateEntity?,
    isOnline: Boolean = true,
    isUnmeteredWifi: Boolean = true,
): String {
    val status = when {
        snapshot?.isStale == true -> XRayBookIndexStatus.STALE
        snapshot != null -> snapshot.status
        else -> bookState?.resolvedStatus ?: XRayBookIndexStatus.NOT_INDEXED
    }
    val completed = snapshot?.completedBlocks ?: bookState?.completedBlocks ?: 0
    val total = snapshot?.totalBlocks ?: bookState?.totalBlocks ?: 0
    val targetBlocks = if (snapshot != null) snapshot.targetBlocks else bookState?.targetBlocks
    val effectiveCutoff = snapshot?.effectiveCutoff ?: 0
    return when (status) {
        XRayBookIndexStatus.STALE -> "Book updated \u2014 re-index"
        XRayBookIndexStatus.NOT_INDEXED -> "Not Indexed"
        XRayBookIndexStatus.QUEUED,
        XRayBookIndexStatus.INDEXING,
        -> if (!isOnline) {
            if (total > 0) {
                "Offline \u00B7 queued ($completed/${targetBlocks ?: total})"
            } else {
                "Offline \u2014 waiting to index"
            }
        } else if (!isUnmeteredWifi && bookState?.requestedOnCellular == false) {
            if (total > 0) {
                "Waiting for Wi-Fi ($completed/${targetBlocks ?: total})"
            } else {
                "Waiting for unmetered Wi-Fi"
            }
        } else if (targetBlocks != null && total > 0 && targetBlocks < total) {
            "Indexing $completed/$targetBlocks (of $total)"
        } else if (effectiveCutoff > 0 && total > 0) {
            "Indexed through Ch. $effectiveCutoff of $total"
        } else if (total > 0) {
            "Indexing $completed/$total"
        } else {
            "Indexing\u2026"
        }
        XRayBookIndexStatus.PAUSED -> if (total > 0) {
            "Paused ($completed/$total)"
        } else {
            "Paused"
        }
        XRayBookIndexStatus.FAILED -> if (total > 0) {
            "Failed ($completed/$total)"
        } else {
            "Indexing failed"
        }
        XRayBookIndexStatus.READY -> if (total > 0 && completed < total) {
            if (effectiveCutoff > 0) {
                "Indexed $completed/$total \u00B7 Ch. $effectiveCutoff"
            } else {
                "Indexed $completed/$total"
            }
        } else if (effectiveCutoff > 0) {
            if (total > 0 && effectiveCutoff < total) {
                "Through Ch. $effectiveCutoff of $total"
            } else {
                "Through Ch. $effectiveCutoff"
            }
        } else {
            "Ready ($total sections)"
        }
    }
}

@Composable
fun XRayScreen(
    bookId: String,
    bookTitle: String,
    xrayState: XRayUiState,
    isOnline: Boolean,
    canRefineOnline: Boolean,
    onBack: () -> Unit,
    onOpenConfig: () -> Unit,
    onSelectTab: (XRayTab) -> Unit,
    onStepRecentBlock: (Int) -> Unit,
    onRecapPageChange: (Int) -> Unit,
    onRecapTotalPagesChange: (Int) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onIndexPageChange: (Int) -> Unit,
    onIndexTotalPagesChange: (Int) -> Unit,
    onOpenEntityCard: (XRayEntityCard) -> Unit,
    onDismissEntityCard: () -> Unit,
    onPrepareOrResume: (String) -> Unit,
    onPauseIndexing: (String) -> Unit,
    onClearBookXRay: (String) -> Unit,
    onConfirmCellular: (Boolean) -> Unit,
    onDismissCellularConfirm: () -> Unit,
    onRefineCurrentChapter: () -> Unit,
    modifier: Modifier = Modifier,
    onIndexFullBook: ((String) -> Unit)? = null,
    onIndexNowOnMetered: ((String) -> Unit)? = null,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    nonEInkMode: Boolean = EInkTheme.style.isTonal,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val ambientPickerState = LocalEInkPickerState.current
    val pickerState = ambientPickerState ?: rememberEInkPickerState()
    val isRouteActive = LocalEInkRouteActive.current
    val bookState = xrayState.bookStatesByDocId[bookId]
    val snapshot = xrayState.recapSnapshot?.takeIf { it.docId == bookId }
    val status = when {
        snapshot?.isStale == true -> XRayBookIndexStatus.STALE
        snapshot != null -> snapshot.status
        else -> bookState?.resolvedStatus ?: XRayBookIndexStatus.NOT_INDEXED
    }
    val completedBlocks = snapshot?.completedBlocks ?: bookState?.completedBlocks ?: 0
    val totalBlocks = snapshot?.totalBlocks ?: bookState?.totalBlocks ?: 0
    val targetBlocks = if (snapshot != null) snapshot.targetBlocks else bookState?.targetBlocks
    val canIndexFullBook = onIndexFullBook != null &&
        totalBlocks > 0 &&
        (
            (status == XRayBookIndexStatus.READY && completedBlocks < totalBlocks) ||
                (status.isActiveOrPending && targetBlocks != null && targetBlocks < totalBlocks)
            )
    val isWaitingForNetwork = status.isActiveOrPending && !isOnline
    val isWaitingForUnmeteredWifi = status.isActiveOrPending &&
        isOnline &&
        !xrayState.isUnmeteredWifi &&
        bookState?.requestedOnCellular == false
    val canIndexNowOnMetered = isWaitingForUnmeteredWifi && onIndexNowOnMetered != null
    var confirmClearBook by remember(bookId) { mutableStateOf(false) }

    LaunchedEffect(status, canIndexFullBook, canIndexNowOnMetered) {
        if (pickerState.activePicker?.id == "xray_index_actions") {
            pickerState.dismiss()
        }
        if (status != XRayBookIndexStatus.READY && status != XRayBookIndexStatus.PAUSED) {
            confirmClearBook = false
        }
    }
    LaunchedEffect(isRouteActive) {
        if (!isRouteActive && pickerState.activePicker?.id == "xray_index_actions") {
            pickerState.dismiss()
        }
    }

    val rootModifier = if (hostedInSheet) {
        modifier
            .then(
                if (appliedHorizontalCutoutDp > 0.dp) {
                    Modifier.padding(horizontal = appliedHorizontalCutoutDp)
                } else {
                    Modifier
                },
            )
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .fillMaxHeight(0.90f)
    } else {
        modifier
            .fillMaxSize()
            .background(colors.background)
    }

    val renderScreenBody: @Composable (Modifier) -> Unit = { boxModifier ->
        BoxWithConstraints(modifier = boxModifier) {
            val screenPadding = rememberResponsiveScreenPadding(
                viewportWidthDp = maxWidth,
                appliedHorizontalCutoutDp = if (hostedInSheet) 0.dp else appliedHorizontalCutoutDp,
                baseRowPaddingDp = 14.dp,
            )
            val topBarHorizPadDp = screenPadding.topBarHorizontalDp
            val contentHorizPadDp = screenPadding.rowHorizontalDp

            val columnModifier = if (hostedInSheet) {
                val sheetShape = if (style.isTonal) {
                    RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                } else {
                    RectangleShape
                }
                val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.background
                val shadowTint = colors.shadowTint()
                val sheetShadowModifier = if (style.overlayShadowElevation > 0.dp) {
                    Modifier.shadow(
                        elevation = style.overlayShadowElevation,
                        shape = sheetShape,
                        clip = false,
                        ambientColor = shadowTint,
                        spotColor = shadowTint,
                    )
                } else {
                    Modifier
                }
                Modifier
                    .fillMaxSize()
                    .then(sheetShadowModifier)
                    .background(sheetBg, sheetShape)
                    .then(if (!isKompaktPreview) Modifier.navigationBarsPadding() else Modifier)
            } else {
                Modifier.fillMaxSize()
            }

            Column(
                modifier = columnModifier.imePadding(),
            ) {
                if (hostedInSheet) {
                    if (style.isTonal) {
                        EInkSheetHandle()
                    } else {
                        EInkDivider(thickness = style.barDividerWidth)
                    }
                }

                val isTonalSheet = hostedInSheet && style.isTonal
                val showSheetCloseChevron = hostedInSheet || nonEInkMode
                val isIndexTab = xrayState.activeTab == XRayTab.INDEX
                val activePagerPage = if (!isIndexTab) {
                    xrayState.recapPage
                } else {
                    xrayState.indexPage
                }
                val activeTotalPages = if (!isIndexTab) {
                    xrayState.recapTotalPages
                } else {
                    xrayState.indexTotalPages
                }
                val badgeText = formatXRayHeaderBadge(
                    snapshot = snapshot,
                    bookState = bookState,
                    isOnline = isOnline,
                    isUnmeteredWifi = xrayState.isUnmeteredWifi,
                )
                val menuItems = remember(canIndexNowOnMetered, canIndexFullBook, status) {
                    buildList {
                        if (canIndexNowOnMetered) {
                            add(EInkPickerItem(key = "index_now_metered", label = "Index Now"))
                        }
                        if (canIndexFullBook) {
                            add(EInkPickerItem(key = "index_full_book", label = "Index Full Book"))
                        }
                        if (status.isActiveOrPending) {
                            add(EInkPickerItem(key = "pause_indexing", label = "Pause Indexing"))
                        }
                        if (status == XRayBookIndexStatus.READY) {
                            add(EInkPickerItem(key = "clear_xray", label = "Clear X-Ray"))
                        }
                    }
                }
            val toggleIndexActionsMenu: () -> Unit = {
                if (menuItems.isNotEmpty()) {
                    pickerState.toggle(
                        EInkActivePicker(
                            id = "xray_index_actions",
                            title = badgeText,
                            items = menuItems,
                            selectedIndex = -1,
                            minWidthDp = 176f,
                            onSelectIndex = { idx ->
                                when (menuItems.getOrNull(idx)?.key) {
                                    "index_now_metered" -> onIndexNowOnMetered?.invoke(bookId)
                                    "index_full_book" -> onIndexFullBook?.invoke(bookId)
                                    "pause_indexing" -> onPauseIndexing(bookId)
                                    "clear_xray" -> confirmClearBook = true
                                }
                            },
                        ),
                    )
                }
            }

            EInkTopBar(
                horizontalPadding = topBarHorizPadDp,
                backgroundColor = if (isTonalSheet) Color.Transparent else null,
                showElevationShadow = !isTonalSheet,
                leftContent = {
                    if (showSheetCloseChevron) {
                        EInkBackButton(
                            label = bookTitle.ifBlank { "X-Ray" },
                            onClick = onBack,
                            textStyle = EInkTypography.headerTitle,
                            contentDescription = "Close X-Ray",
                            modifier = Modifier.defaultMinSize(minWidth = 40.dp, minHeight = 40.dp),
                            leadingIcon = { fg ->
                                VerticalChevronGlyph(
                                    color = fg,
                                    directionDown = true,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        )
                    } else {
                        EInkBackButton(
                            label = bookTitle.ifBlank { "X-Ray" },
                            onClick = onBack,
                            textStyle = EInkTypography.headerTitle,
                        )
                    }
                },
                rightContent = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!nonEInkMode && activeTotalPages > 1) {
                            val safePage = activePagerPage.coerceIn(0, activeTotalPages - 1)
                            EInkButton(
                                text = "${safePage + 1} / $activeTotalPages",
                                onClick = {
                                    if (safePage > 0) {
                                        if (!isIndexTab) {
                                            onRecapPageChange(0)
                                        } else {
                                            onIndexPageChange(0)
                                        }
                                    }
                                },
                                minHeight = 32.dp,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                textStyle = EInkTypography.caption.copy(
                                    fontWeight = FontWeight.Bold,
                                    fontFeatureSettings = "tnum",
                                ),
                            )
                        }
                        if (status == XRayBookIndexStatus.READY || status.isActiveOrPending) {
                            when {
                                status.isActiveOrPending -> {
                                    val statusLabel = when {
                                        totalBlocks > 0 -> "$completedBlocks/${targetBlocks ?: totalBlocks}"
                                        isWaitingForNetwork -> "Offline"
                                        isWaitingForUnmeteredWifi -> "Queued"
                                        else -> "Indexing"
                                    }
                                    EInkButton(
                                        text = statusLabel,
                                        onClick = toggleIndexActionsMenu,
                                        filled = false,
                                        minHeight = 32.dp,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        contentDescription = "X-Ray indexing status",
                                        textStyle = EInkTypography.caption.copy(
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        trailingIcon = { fg ->
                                            VerticalChevronGlyph(
                                                color = fg,
                                                directionDown = true,
                                                modifier = Modifier.size(12.dp),
                                            )
                                        },
                                        modifier = Modifier.eInkPickerAnchor("xray_index_actions"),
                                    )
                                }
                                totalBlocks > 0 && completedBlocks < totalBlocks -> {
                                    EInkButton(
                                        text = "$completedBlocks/$totalBlocks",
                                        onClick = toggleIndexActionsMenu,
                                        filled = false,
                                        minHeight = 32.dp,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        contentDescription = "X-Ray indexing options",
                                        textStyle = EInkTypography.caption.copy(
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        trailingIcon = { fg ->
                                            VerticalChevronGlyph(
                                                color = fg,
                                                directionDown = true,
                                                modifier = Modifier.size(12.dp),
                                            )
                                        },
                                        modifier = Modifier.eInkPickerAnchor("xray_index_actions"),
                                    )
                                }
                                else -> {
                                    EInkIconButton(
                                        contentDescription = "X-Ray indexing options",
                                        onClick = toggleIndexActionsMenu,
                                        buttonSize = 32.dp,
                                        modifier = Modifier.eInkPickerAnchor("xray_index_actions"),
                                    ) { fg ->
                                        Canvas(modifier = Modifier.size(16.dp)) {
                                            val radius = 1.5.dp.toPx()
                                            val cy = size.height / 2f
                                            drawCircle(color = fg, radius = radius, center = Offset(size.width * 0.22f, cy))
                                            drawCircle(color = fg, radius = radius, center = Offset(size.width * 0.50f, cy))
                                            drawCircle(color = fg, radius = radius, center = Offset(size.width * 0.78f, cy))
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
            )

            val showActionRequiredHeader = status == XRayBookIndexStatus.NOT_INDEXED ||
                status == XRayBookIndexStatus.PAUSED ||
                status == XRayBookIndexStatus.FAILED ||
                status == XRayBookIndexStatus.STALE ||
                isWaitingForUnmeteredWifi ||
                isWaitingForNetwork

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = contentHorizPadDp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showActionRequiredHeader) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            BasicText(
                                text = badgeText,
                                style = EInkTypography.caption.copy(
                                    color = colors.ink,
                                    fontWeight = FontWeight.Bold,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (isWaitingForUnmeteredWifi) {
                                BasicText(
                                    text = "Connected network is metered",
                                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else if (isWaitingForNetwork) {
                                BasicText(
                                    text = "Connect to resume indexing",
                                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else if (status == XRayBookIndexStatus.NOT_INDEXED) {
                                xrayState.indexingEstimate?.let { est ->
                                    val tokLabel = if (est.estimatedTotalTokens >= 1000) {
                                        "~${est.estimatedTotalTokens / 1000}k tokens"
                                    } else {
                                        "~${est.estimatedTotalTokens} tokens"
                                    }
                                    BasicText(
                                        text = "${est.blockCount} sections \u00B7 $tokLabel",
                                        style = EInkTypography.caption.copy(
                                            color = colors.inkSecondary,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        when {
                            isWaitingForUnmeteredWifi -> {
                                if (onIndexNowOnMetered != null) {
                                    EInkButton(
                                        text = "Index Now",
                                        onClick = { onIndexNowOnMetered(bookId) },
                                        filled = true,
                                        minHeight = 36.dp,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    )
                                }
                            }
                            isWaitingForNetwork -> Unit
                            status == XRayBookIndexStatus.PAUSED -> {
                                EInkButton(
                                    text = "Resume",
                                    onClick = { onPrepareOrResume(bookId) },
                                    filled = true,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                                EInkButton(
                                    text = "Clear",
                                    onClick = { confirmClearBook = true },
                                    filled = false,
                                    tone = EInkButtonTone.DESTRUCTIVE,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                            }
                            status == XRayBookIndexStatus.NOT_INDEXED ||
                            status == XRayBookIndexStatus.FAILED ||
                            status == XRayBookIndexStatus.STALE -> {
                                if (!xrayState.hasApiKey) {
                                    EInkButton(
                                        text = "Set API Key",
                                        onClick = onOpenConfig,
                                        filled = true,
                                        minHeight = 36.dp,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    )
                                } else {
                                    val cta = when (status) {
                                        XRayBookIndexStatus.STALE -> "Re-index"
                                        XRayBookIndexStatus.FAILED -> "Retry"
                                        else -> "Prepare X-Ray"
                                    }
                                    EInkButton(
                                        text = cta,
                                        onClick = { onPrepareOrResume(bookId) },
                                        filled = true,
                                        minHeight = 36.dp,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    )
                                }
                            }
                            else -> Unit
                        }
                    }

                    val errMsg = snapshot?.lastError ?: bookState?.lastError
                    if (!errMsg.isNullOrBlank() &&
                        (status == XRayBookIndexStatus.FAILED || status == XRayBookIndexStatus.PAUSED)
                    ) {
                        BasicText(
                            text = errMsg,
                            style = EInkTypography.caption.copy(color = colors.danger),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (confirmClearBook &&
                    (status == XRayBookIndexStatus.READY || status == XRayBookIndexStatus.PAUSED)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BasicText(
                            text = "Clear book X-Ray cache?",
                            style = EInkTypography.caption.copy(
                                color = colors.ink,
                                fontWeight = FontWeight.Bold,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        EInkButton(
                            text = "Yes",
                            onClick = {
                                confirmClearBook = false
                                onClearBookXRay(bookId)
                            },
                            filled = true,
                            tone = EInkButtonTone.DESTRUCTIVE,
                            minHeight = 34.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        )
                        EInkButton(
                            text = "No",
                            onClick = { confirmClearBook = false },
                            filled = false,
                            minHeight = 34.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        )
                    }
                }

                EInkSegmentedToggle(
                    options = XRayTab.entries.map { it.label },
                    selectedIndex = XRayTab.entries.indexOf(xrayState.activeTab).coerceAtLeast(0),
                    onSelect = { idx ->
                        XRayTab.entries.getOrNull(idx)?.let(onSelectTab)
                    },
                    minHeight = 38.dp,
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (xrayState.activeTab) {
                    XRayTab.CHAPTERS,
                    XRayTab.RECAP,
                    -> XRayRecapTabContent(
                        activeTab = xrayState.activeTab,
                        xrayState = xrayState,
                        snapshot = snapshot,
                        status = status,
                        isOnline = isOnline,
                        canRefineOnline = canRefineOnline,
                        horizontalPadding = contentHorizPadDp,
                        nonEInkMode = nonEInkMode,
                        onStepRecentBlock = onStepRecentBlock,
                        onRecapPageChange = onRecapPageChange,
                        onRecapTotalPagesChange = onRecapTotalPagesChange,
                        onRefineCurrentChapter = onRefineCurrentChapter,
                    )
                    XRayTab.INDEX -> XRayIndexTabContent(
                        xrayState = xrayState,
                        status = status,
                        horizontalPadding = contentHorizPadDp,
                        nonEInkMode = nonEInkMode,
                        onSearchQueryChanged = onSearchQueryChanged,
                        onIndexPageChange = onIndexPageChange,
                        onIndexTotalPagesChange = onIndexTotalPagesChange,
                        onOpenEntityCard = onOpenEntityCard,
                    )
                }
            }
        }

        if (!hostedInSheet) {
            if (xrayState.cellularConfirmDocId == bookId) {
                XRayCellularConfirmDialog(
                    onUseCellular = { onConfirmCellular(true) },
                    onQueueWifiOnly = { onConfirmCellular(false) },
                    onCancel = onDismissCellularConfirm,
                    isFullBook = xrayState.cellularConfirmIsFullBook,
                )
            }

            xrayState.selectedEntityCard?.let { card ->
                XRayEntityCardSheet(
                    card = card,
                    onDismiss = onDismissEntityCard,
                    horizontalCutoutInset = (contentHorizPadDp - 14.dp).coerceAtLeast(0.dp),
                    nonEInkMode = nonEInkMode,
                )
            }
        }
        }
    }

    if (ambientPickerState != null) {
        renderScreenBody(rootModifier)
    } else {
        EInkPickerHost(
            pickerState = pickerState,
            modifier = rootModifier,
        ) {
            renderScreenBody(Modifier.fillMaxSize())
        }
    }
}

@Preview(name = "XRay Recap · Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayScreenRecapKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        XRayScreen(
            bookId = "book_1",
            bookTitle = "The Way of Kings",
            xrayState = previewSampleXRayState(XRayTab.RECAP),
            isOnline = true,
            canRefineOnline = true,
            onBack = {},
            onOpenConfig = {},
            onSelectTab = {},
            onStepRecentBlock = {},
            onRecapPageChange = {},
            onRecapTotalPagesChange = {},
            onSearchQueryChanged = {},
            onIndexPageChange = {},
            onIndexTotalPagesChange = {},
            onOpenEntityCard = {},
            onDismissEntityCard = {},
            onPrepareOrResume = {},
            onPauseIndexing = {},
            onClearBookXRay = {},
            onConfirmCellular = {},
            onDismissCellularConfirm = {},
            onRefineCurrentChapter = {},
        )
    }
}

@Preview(name = "XRay Index · Tonal Light", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayScreenIndexTonalKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    ) {
        XRayScreen(
            bookId = "book_1",
            bookTitle = "The Way of Kings",
            xrayState = previewSampleXRayState(XRayTab.INDEX),
            isOnline = true,
            canRefineOnline = true,
            onBack = {},
            onOpenConfig = {},
            onSelectTab = {},
            onStepRecentBlock = {},
            onRecapPageChange = {},
            onRecapTotalPagesChange = {},
            onSearchQueryChanged = {},
            onIndexPageChange = {},
            onIndexTotalPagesChange = {},
            onOpenEntityCard = {},
            onDismissEntityCard = {},
            onPrepareOrResume = {},
            onPauseIndexing = {},
            onClearBookXRay = {},
            onConfirmCellular = {},
            onDismissCellularConfirm = {},
            onRefineCurrentChapter = {},
            nonEInkMode = true,
        )
    }
}

internal fun previewSampleXRayState(tab: XRayTab = XRayTab.CHAPTERS): XRayUiState {
    val entities = listOf(
        XRayEntityCard(
            entityId = "kaladin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin",
            aliases = listOf("Bridgeboy"),
            firstBlockIndex = 0,
            latestBio = "Slave assigned to Bridge Four on the Shattered Plains; fiercely protective of his squad.",
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 1,
                    blockTitle = "Chapter 2: Honor Is Dead",
                    bioSnapshot = "",
                    eventInBlock = "Survived the chasm run and rallied Bridge Four.",
                ),
            ),
            lastSeenBlockIndex = 1,
        ),
        XRayEntityCard(
            entityId = "shattered_plains",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Shattered Plains",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "Vast fractured plateau network where Alethi highprinces wage war against the Parshendi.",
            timeline = emptyList(),
            lastSeenBlockIndex = 1,
        ),
        XRayEntityCard(
            entityId = "stormlight",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Stormlight",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "Luminous energy infused into spheres during highstorms; powers fabrials and Surgebinding.",
            timeline = emptyList(),
            lastSeenBlockIndex = 1,
        ),
    )
    val recentBlocks = listOf(
        XRayBlockSummary(
            blockIndex = 0,
            title = "Chapter 1: Stormblessed",
            startCharOffset = 0,
            endCharOffset = 12_000,
            blockSummary = "Kaladin is transported in a slave wagon across Roshar toward the Shattered Plains while reflecting on his squad.",
            storySoFar = "Kaladin has arrived at the Alethi warcamps.",
        ),
        XRayBlockSummary(
            blockIndex = 1,
            title = "Chapter 2: Honor Is Dead",
            startCharOffset = 12_000,
            endCharOffset = 25_000,
            blockSummary = "Assigned to Bridge Four under Gaz, Kaladin endures a deadly bridge run and begins rallying the demoralized bridgemen.",
            storySoFar = "Kaladin survived his first bridge run and took command of Bridge Four's morale.",
        ),
    )
    return XRayUiState(
        hasApiKey = true,
        activeTab = tab,
        selectedRecentBlockIndex = 1,
        bookStatesByDocId = mapOf(
            "book_1" to XRayBookStateEntity(
                docId = "book_1",
                contentHash = "abc",
                modelId = XRayModelCatalog.FLASH_MODEL_ID,
                status = XRayBookIndexStatus.READY.name,
                totalBlocks = 12,
                completedBlocks = 12,
                estimatedTokens = 90_000,
                updatedAtMs = 1_000L,
            ),
        ),
        recapSnapshot = XRayRecapSnapshot(
            docId = "book_1",
            status = XRayBookIndexStatus.READY,
            totalBlocks = 12,
            completedBlocks = 12,
            cutoffBlockExclusive = 2,
            effectiveCutoff = 2,
            currentChapterTitle = "Chapter 3: City of Bells",
            lastCompletedBlockTitle = "Chapter 2: Honor Is Dead",
            isStale = false,
            recentBlocks = recentBlocks,
            storySoFar = "Kaladin arrived at the Shattered Plains, survived his first bridge run, and began rallying Bridge Four.",
        ),
        visibleEntities = entities,
        onThisPageEntities = listOf(entities[0], entities[2]),
        indexingEstimate = XRayIndexingEstimate(12, 60_000, 75_000, 12_000, 87_000, 12),
    )
}
