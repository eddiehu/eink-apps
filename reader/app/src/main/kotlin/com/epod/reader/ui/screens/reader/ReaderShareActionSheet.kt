package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import com.epod.reader.ui.state.ReaderShareSheetState

@Composable
internal fun ReaderShareActionSheet(
    state: ReaderShareSheetState,
    horizontalCutoutInset: Dp = 0.dp,
    onShareOriginal: () -> Unit,
    onSharePublicLink: () -> Unit,
    onCopyPublicLink: (String) -> Unit,
    onRevokePublicLink: () -> Unit,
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

    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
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
                    text = "Share",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                )
                if (state.title.isNotBlank()) {
                    BasicText(
                        text = state.title,
                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val publicUrl = state.publicShareUrl?.takeIf { it.isNotBlank() }
                if (publicUrl != null) {
                    BasicText(
                        text = publicUrl,
                        style = EInkTypography.caption.copy(color = colors.ink),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                state.errorMessage?.takeIf { it.isNotBlank() }?.let { error ->
                    BasicText(
                        text = error,
                        style = EInkTypography.caption.copy(
                            color = colors.danger,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.originalUrl != null) {
                    EInkButton(
                        text = "Share Original Link",
                        onClick = onShareOriginal,
                        enabled = !state.isBusy,
                        filled = publicUrl == null,
                        minHeight = 42.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                EInkButton(
                    text = if (state.isCreatingLink) "Creating Miniflux Link\u2026" else "Share Miniflux Link",
                    onClick = onSharePublicLink,
                    enabled = !state.isBusy,
                    filled = publicUrl != null || state.originalUrl == null,
                    minHeight = 42.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (publicUrl != null) {
                    EInkButton(
                        text = "Copy Miniflux Link",
                        onClick = { onCopyPublicLink(publicUrl) },
                        enabled = !state.isBusy,
                        filled = false,
                        minHeight = 42.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    EInkButton(
                        text = if (state.isRevokingLink) "Revoking Miniflux Link\u2026" else "Revoke Miniflux Link",
                        onClick = onRevokePublicLink,
                        enabled = !state.isBusy,
                        filled = false,
                        minHeight = 42.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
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

@Preview(name = "Share Sheet · Mudita Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderShareActionSheetMinifluxKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderShareActionSheet(
                state = ReaderShareSheetState(
                    docId = "mf_1:401",
                    title = "Designing Crisp E-Ink Reading Interfaces for Handheld Devices",
                    originalUrl = "https://blog.example.com/posts/eink-reading-interfaces",
                    publicShareUrl = "https://reader.miniflux.app/share/code_401_abc",
                ),
                onShareOriginal = {},
                onSharePublicLink = {},
                onCopyPublicLink = {},
                onRevokePublicLink = {},
                onDismiss = {},
            )
        }
    }
}
