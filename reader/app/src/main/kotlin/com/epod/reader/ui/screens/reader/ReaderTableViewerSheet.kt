package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.components.rememberReaderDrawPaints

internal val LocalReaderParagraphMeasurer = staticCompositionLocalOf<ParagraphMeasurer?> { null }

@Composable
internal fun ReaderTableViewerSheet(
    table: DocBlock.TableBlock,
    titleLabel: String?,
    colPage: Int,
    rowPage: Int,
    pinFirstColumn: Boolean,
    nonEInkMode: Boolean,
    formatting: ReaderFormatting,
    userFonts: List<EInkFontFamily>,
    horizontalCutoutInset: Dp,
    canOpenExternalUrls: Boolean,
    allowLinkActionSheetWithoutBrowser: Boolean,
    onColPageChange: (Int) -> Unit,
    onRowPageChange: (Int) -> Unit,
    onTogglePinFirstColumn: () -> Unit,
    onReportPageBounds: (colPages: Int, rowPages: Int) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenLink: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    topCutoutInset: Dp = 0.dp,
    bottomCutoutInset: Dp = 0.dp,
    measurerOverride: ParagraphMeasurer? = null,
    hostedInModal: Boolean = false,
    computeLayoutAsync: Boolean = hostedInModal && measurerOverride == null,
) {
    val context = LocalContext.current
    val colors = EInkTheme.colors
    val style = EInkTheme.style

    val latestUserFonts by rememberUpdatedState(userFonts)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestOnColPageChange by rememberUpdatedState(onColPageChange)
    val latestOnRowPageChange by rememberUpdatedState(onRowPageChange)
    val latestOnTogglePin by rememberUpdatedState(onTogglePinFirstColumn)
    val latestOnReportBounds by rememberUpdatedState(onReportPageBounds)
    val latestOnOpenFootnote by rememberUpdatedState(onOpenFootnote)
    val latestOnJumpToBacklink by rememberUpdatedState(onJumpToBacklink)
    val latestOnOpenLink by rememberUpdatedState(onOpenLink)
    val latestIncludeExternal by rememberUpdatedState(
        canOpenExternalUrls || allowLinkActionSheetWithoutBrowser,
    )

    if (!hostedInModal) {
        BackHandler(enabled = LocalEInkRouteActive.current) {
            latestOnDismiss()
        }
    }

    val sharedMeasurer = LocalReaderParagraphMeasurer.current
    val measurer = remember<ParagraphMeasurer>(measurerOverride, sharedMeasurer, context) {
        measurerOverride ?: sharedMeasurer ?: AndroidStaticLayoutMeasurer(
            context = context,
            userFontsProvider = { latestUserFonts },
        )
    }
    val paints = rememberReaderDrawPaints(
        inkArgb = colors.ink.toArgb(),
        secondaryInkArgb = colors.inkSecondary.toArgb(),
        accentArgb = colors.accent.toArgb(),
        formatting = formatting,
    )

    val resolvedTitle = remember(titleLabel, table) {
        titleLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: table.caption?.plainText?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Table"
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume background taps cleanly. */ }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ -> change.consume() }
            }
            .padding(
                start = horizontalCutoutInset,
                end = horizontalCutoutInset,
                top = topCutoutInset,
                bottom = bottomCutoutInset,
            ),
    ) {
        if (!nonEInkMode || !style.isTonal) {
            EInkTableViewerBody(
                table = table,
                title = resolvedTitle,
                colPage = colPage,
                rowPage = rowPage,
                pinFirstColumn = pinFirstColumn,
                formatting = formatting,
                userFonts = userFonts,
                measurer = measurer,
                paints = paints,
                includeExternalLinks = latestIncludeExternal,
                computeLayoutAsync = computeLayoutAsync,
                onColPageChange = latestOnColPageChange,
                onRowPageChange = latestOnRowPageChange,
                onTogglePinFirstColumn = latestOnTogglePin,
                onReportPageBounds = latestOnReportBounds,
                onOpenFootnote = latestOnOpenFootnote,
                onJumpToBacklink = latestOnJumpToBacklink,
                onOpenLink = latestOnOpenLink,
                onDismiss = latestOnDismiss,
            )
        } else {
            NonEInkTableViewerBody(
                table = table,
                title = resolvedTitle,
                pinFirstColumn = pinFirstColumn,
                formatting = formatting,
                userFonts = userFonts,
                measurer = measurer,
                paints = paints,
                includeExternalLinks = latestIncludeExternal,
                computeLayoutAsync = computeLayoutAsync,
                onTogglePinFirstColumn = latestOnTogglePin,
                onReportPageBounds = latestOnReportBounds,
                onOpenFootnote = latestOnOpenFootnote,
                onJumpToBacklink = latestOnJumpToBacklink,
                onOpenLink = latestOnOpenLink,
                onDismiss = latestOnDismiss,
            )
        }
    }
}

@Composable
internal fun TableViewerHeaderBar(
    title: String,
    canPinFirstColumn: Boolean,
    pinFirstColumn: Boolean,
    isTonal: Boolean,
    isExpanded: Boolean,
    onTogglePin: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    val headerBg = if (isTonal) colors.surfaceSubtle else colors.background
    val headerHorizPad = if (isExpanded) 24.dp else 8.dp
    val headerVertPad = if (isExpanded) 8.dp else 6.dp
    val itemGap = if (isExpanded) 10.dp else 6.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(headerBg)
            .padding(horizontal = headerHorizPad, vertical = headerVertPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = title,
            style = EInkTypography.body.copy(
                color = colors.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = itemGap),
        )

        if (canPinFirstColumn) {
            val pinShape = if (isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp)
            val pinBg = when {
                pinFirstColumn && isTonal -> colors.accent
                pinFirstColumn -> colors.ink
                else -> colors.background
            }
            val pinText = when {
                pinFirstColumn && isTonal -> colors.onAccent
                pinFirstColumn -> colors.background
                else -> colors.ink
            }
            val pinBorder = when {
                pinFirstColumn && isTonal -> colors.accent
                else -> colors.border
            }
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                    .clip(pinShape)
                    .background(pinBg)
                    .border(1.dp, pinBorder, pinShape)
                    .eInkClickable(
                        contentDescription = if (pinFirstColumn) "Unpin column 1" else "Pin column 1",
                        onClick = onTogglePin,
                    )
                    .padding(horizontal = 7.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = if (pinFirstColumn) "Pinned" else "Pin 1",
                    style = EInkTypography.caption.copy(
                        color = pinText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.width(itemGap))
        }

        EInkIconButton(
            contentDescription = "Close table viewer",
            onClick = onDismiss,
            buttonSize = 36.dp,
            borderWidth = 1.dp,
            shape = if (isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp),
        ) {
            CloseCrossGlyph(
                color = colors.ink,
                strokeWidth = null,
                insetFraction = 0.20f,
                modifier = Modifier.size(13.dp),
            )
        }
    }
    EInkDivider(thickness = 1.dp)
}

@Composable
internal fun TableViewerOptionalBanners(
    table: DocBlock.TableBlock,
    title: String,
    isTonal: Boolean,
) {
    val colors = EInkTheme.colors
    val capText = table.caption?.plainText?.trim()?.takeIf { it.isNotEmpty() && it != title }
    if (capText != null) {
        BasicText(
            text = capText,
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontSize = 12.sp,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isTonal) colors.surface else colors.background)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
        EInkDivider(thickness = 1.dp)
    }
    if (table.truncatedByCap) {
        BasicText(
            text = "Showing first ${table.rows.size} rows \u00B7 Table truncated",
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontSize = 11.sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 3.dp),
        )
        EInkDivider(thickness = 1.dp)
    }
}

internal fun computeTableViewerHeaderReserveDp(
    fontScale: Float = 1f,
    isExpanded: Boolean = false,
): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val extraScale = (safeScale - 1f).coerceAtLeast(0f)
    val baseHeight = if (isExpanded) 56f else 52f
    return baseHeight + 24f * extraScale
}

internal fun computeTableViewerBannerReserveDp(
    hasCaption: Boolean,
    isTruncated: Boolean,
    fontScale: Float = 1f,
): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val extraScale = (safeScale - 1f).coerceAtLeast(0f)
    var reserve = 0f
    if (hasCaption) reserve += 34f + 44f * extraScale
    if (isTruncated) reserve += 24f + 18f * extraScale
    return reserve
}
