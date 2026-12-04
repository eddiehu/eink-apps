package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.preview.KompaktViewportSpec
import com.epod.eink.preview.computeKompaktViewport
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalSystemFontScale
import com.epod.eink.ui.theme.LocalUiFontScale
import com.epod.eink.ui.theme.computeEffectiveUiFontScale

val LocalKompaktViewportSpec = compositionLocalOf<KompaktViewportSpec?> { null }

@Composable
fun KompaktPreviewContainer(
    mode: KompaktPreviewMode,
    onExitPreview: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (mode == KompaktPreviewMode.OFF) {
        Box(modifier = modifier.fillMaxSize()) {
            content()
        }
        return
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val context = LocalContext.current
        val metrics = context.resources.displayMetrics
        val hostDensity = LocalDensity.current
        val spec = computeKompaktViewport(
            mode = mode,
            availableWidthPx = constraints.maxWidth,
            availableHeightPx = constraints.maxHeight,
            hostDensityDpi = metrics.densityDpi,
            hostXdpi = metrics.xdpi,
            hostYdpi = metrics.ydpi,
        )

        if (!spec.isActive) {
            Box(modifier = Modifier.fillMaxSize()) {
                content()
            }
            return@BoxWithConstraints
        }

        val colors = EInkTheme.colors
        val frameWidthDp = with(hostDensity) { spec.frameWidthPx.toDp() }
        val frameHeightDp = with(hostDensity) { spec.frameHeightPx.toDp() }
        val spareHeightPx = constraints.maxHeight - spec.frameHeightPx
        val showBezelBar = spareHeightPx >= with(hostDensity) { 48.dp.roundToPx() }
        val outerShape = RoundedCornerShape(10.dp)
        val innerShape = RoundedCornerShape(8.dp)

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (showBezelBar) {
                Row(
                    modifier = Modifier
                        .width(frameWidthDp + 4.dp)
                        .padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = "SMALL SCREEN 480\u00D7800",
                        style = EInkTypography.sectionLabel.copy(color = colors.ink),
                        maxLines = 1,
                    )
                    Box(
                        modifier = Modifier
                            .border(1.dp, colors.ink, RoundedCornerShape(6.dp))
                            .eInkClickable(
                                contentDescription = "Exit small screen preview to full screen",
                                onClick = onExitPreview,
                            )
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "Full Screen",
                            style = EInkTypography.caption.copy(color = colors.ink),
                            maxLines = 1,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .border(2.dp, colors.ink, outerShape)
                    .padding(2.dp)
                    .size(frameWidthDp, frameHeightDp)
                    .clip(innerShape)
                    .background(colors.background),
            ) {
                val uiFontScale = LocalUiFontScale.current
                val simulatedFontScale = computeEffectiveUiFontScale(
                    systemFontScale = 1f,
                    uiFontScale = uiFontScale,
                )
                val simulatedDensity = remember(spec.simulatedDensity, simulatedFontScale) {
                    Density(density = spec.simulatedDensity, fontScale = simulatedFontScale)
                }
                CompositionLocalProvider(
                    LocalDensity provides simulatedDensity,
                    LocalSystemFontScale provides 1f,
                    LocalKompaktViewportSpec provides spec,
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        content()
                    }
                }
            }
        }
    }
}
