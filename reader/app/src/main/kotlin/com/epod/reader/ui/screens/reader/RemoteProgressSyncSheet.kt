package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.ui.state.RemoteProgressSyncSheetState
import com.epod.reader.ui.components.EInkFormatters
import java.util.Locale

internal fun formatRemoteSyncPercentPair(
    currentProgress: Float,
    remoteProgress: Float,
): Pair<String, String> {
    val curClamped = currentProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    val remClamped = remoteProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    val curWhole = EInkFormatters.formatProgressPercent(curClamped)
    val remWhole = EInkFormatters.formatProgressPercent(remClamped)
    if (curWhole != remWhole) {
        return "$curWhole%" to "$remWhole%"
    }
    val curDec = String.format(Locale.US, "%.1f%%", curClamped * 100f)
    val remDec = String.format(Locale.US, "%.1f%%", remClamped * 100f)
    return curDec to remDec
}

@Composable
internal fun RemoteProgressSyncSheet(
    state: RemoteProgressSyncSheetState,
    horizontalCutoutInset: Dp = 0.dp,
    onJumpToRemoteProgress: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val uiSpacing = rememberResponsiveUiSpacing()
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    if (!hostedInSheet) {
        BackHandler(enabled = true) { latestOnDismiss() }
    }

    val (currentPctLabel, remotePctLabel) = formatRemoteSyncPercentPair(
        currentProgress = state.currentProgress,
        remoteProgress = state.remoteProgress,
    )
    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
    val cardShape = if (style.isTonal) RoundedCornerShape(10.dp) else RectangleShape
    val cardBg = if (style.isTonal) colors.surface else colors.background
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

    val sheetColumn: @Composable (Modifier) -> Unit = { colMod ->
        Column(
            modifier = colMod
                .widthIn(max = if (uiSpacing.isExpanded) 720.dp else 680.dp)
                .fillMaxWidth()
                .then(sheetShadowModifier)
                .background(sheetBg, sheetShape)
                .pointerInput(Unit) {
                    detectTapGestures { /* Consume taps inside sheet */ }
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
                    .verticalScroll(rememberScrollState())
                    .padding(
                        horizontal = uiSpacing.sheetHorizontalPaddingDp + horizontalCutoutInset,
                        vertical = uiSpacing.sheetVerticalPaddingDp,
                    ),
                verticalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
            ) {
                BasicText(
                    text = "Sync Reading Position",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = "Further ahead on another device",
                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(cardBg, cardShape)
                        .border(style.subtleBorderWidth, colors.border, cardShape)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PositionSummaryRow(
                        label = "Current",
                        percentLabel = currentPctLabel,
                        chapterTitle = state.currentChapterTitle,
                        emphasize = false,
                    )
                    EInkDivider()
                    PositionSummaryRow(
                        label = "Latest",
                        percentLabel = remotePctLabel,
                        chapterTitle = state.targetChapterTitle,
                        emphasize = true,
                    )
                }
                EInkButton(
                    text = "Jump to $remotePctLabel",
                    onClick = onJumpToRemoteProgress,
                    filled = true,
                    minHeight = 42.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                EInkButton(
                    text = "Stay Here",
                    onClick = onDismiss,
                    filled = false,
                    minHeight = 42.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (hostedInSheet) {
        sheetColumn(modifier)
    } else {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(colors.scrim)
                .pointerInput(Unit) {
                    detectTapGestures { latestOnDismiss() }
                },
            contentAlignment = Alignment.BottomCenter,
        ) {
            sheetColumn(Modifier)
        }
    }
}

@Composable
private fun PositionSummaryRow(
    label: String,
    percentLabel: String,
    chapterTitle: String?,
    emphasize: Boolean,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = label,
                style = EInkTypography.caption.copy(
                    color = if (emphasize) colors.ink else colors.inkSecondary,
                    fontWeight = if (emphasize) FontWeight.Bold else FontWeight.Normal,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = percentLabel,
                style = EInkTypography.body.copy(
                    color = if (emphasize) colors.ink else colors.inkSecondary,
                    fontWeight = if (emphasize) FontWeight.Bold else EInkTypography.body.fontWeight,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
        val cleanChapter = chapterTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanChapter != null) {
            BasicText(
                text = cleanChapter,
                style = EInkTypography.caption.copy(
                    color = if (emphasize) colors.ink else colors.inkSecondary,
                ),
                maxLines = if (emphasize) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Preview(name = "Remote Sync Sheet · Mudita Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun RemoteProgressSyncSheetKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            RemoteProgressSyncSheet(
                state = RemoteProgressSyncSheetState(
                    docId = "book_sync_preview",
                    currentProgress = 0.14f,
                    remoteProgress = 0.42f,
                    currentChapterTitle = "Chapter 3: The Long Road",
                    targetChapterTitle = "Chapter 8: Across the Northern Sea",
                ),
                onJumpToRemoteProgress = {},
                onDismiss = {},
            )
        }
    }
}
