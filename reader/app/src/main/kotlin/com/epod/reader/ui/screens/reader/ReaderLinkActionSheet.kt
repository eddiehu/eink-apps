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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting

@Composable
internal fun ReaderLinkActionSheet(
    url: String,
    horizontalCutoutInset: Dp = 0.dp,
    browserErrorMessage: String? = null,
    onSaveToLater: () -> Unit,
    onOpenInBrowser: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val uiSpacing = rememberResponsiveUiSpacing()
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    BackHandler(enabled = LocalEInkRouteActive.current) { latestOnDismiss() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.scrim)
            .pointerInput(Unit) {
                detectTapGestures { latestOnDismiss() }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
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
        Column(
            modifier = Modifier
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
                    .padding(
                        horizontal = uiSpacing.sheetHorizontalPaddingDp + horizontalCutoutInset,
                        vertical = uiSpacing.sheetVerticalPaddingDp,
                    ),
                verticalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
            ) {
                BasicText(
                    text = "Link",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                )
                BasicText(
                    text = url,
                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                browserErrorMessage?.takeIf { it.isNotBlank() }?.let { error ->
                    BasicText(
                        text = error,
                        style = EInkTypography.caption.copy(
                            color = colors.danger,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
                EInkButton(
                    text = "Save",
                    onClick = onSaveToLater,
                    filled = true,
                    minHeight = 42.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                EInkButton(
                    text = "Open in Browser",
                    onClick = onOpenInBrowser,
                    filled = false,
                    minHeight = 42.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Preview(name = "Link Sheet · Mudita Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderLinkActionSheetKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderLinkActionSheet(
                url = "https://example.com/posts/deep-reading-on-eink-devices",
                onSaveToLater = {},
                onOpenInBrowser = {},
                onDismiss = {},
            )
        }
    }
}
