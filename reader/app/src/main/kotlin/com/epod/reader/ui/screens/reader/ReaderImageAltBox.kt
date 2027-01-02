package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.ReaderFormatting

/**
 * Bottom modal card displaying long-pressed image `title` and `alt` text using the active reading
 * typography and scale while matching [ReaderFootnoteBox] E-Ink and Non-E-Ink tonal conventions.
 */
@Composable
internal fun ReaderImageAltBox(
    imageAlt: ImageAltText,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    horizontalCutoutInset: Dp = 0.dp,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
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

    BackHandler(enabled = LocalEInkRouteActive.current) { latestOnDismiss() }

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

    val altFontSizeSp = (formatting.fontSizeSp * 0.94f).coerceIn(13f, 22f).sp
    val altLineHeightSp = (altFontSizeSp.value * formatting.lineHeightMultiplier.coerceIn(1.15f, 1.6f)).sp
    val baseBodyTypography = EInkTypography.body
    val bodyTextStyle = remember(
        baseBodyTypography,
        bodyFontFamily,
        altFontSizeSp,
        altLineHeightSp,
        colors.ink,
    ) {
        baseBodyTypography.copy(
            fontFamily = bodyFontFamily,
            fontSize = altFontSizeSp,
            lineHeight = altLineHeightSp,
            color = colors.ink,
        )
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.scrim)
            .pointerInput(Unit) {
                detectTapGestures { latestOnDismiss() }
            }
            .then(if (style.isTonal) Modifier.padding(10.dp) else Modifier),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val maxViewportH = maxHeight
        val maxViewportW = maxWidth
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxViewportW)
        val maxCardHeight = (maxViewportH * 0.52f).coerceIn(180.dp, 360.dp)
        val hPadDp = (if (uiSpacing.isExpanded) uiSpacing.sheetHorizontalPaddingDp else 14.dp) + horizontalCutoutInset
        val shape = if (style.isTonal) RoundedCornerShape(14.dp) else RectangleShape
        val cardSurfaceColor = if (style.isTonal) colors.surfaceElevated else colors.background
        val topBorderColor = if (style.isTonal) colors.border else colors.ink

        val scrollState = rememberScrollState()
        LaunchedEffect(imageAlt) {
            scrollState.scrollTo(0)
        }

        val shadowTint = colors.shadowTint()
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .heightIn(max = maxCardHeight)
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
                    detectTapGestures { /* Consume taps inside alt text box */ }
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
                    text = "Alt text",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                EInkIconButton(
                    contentDescription = "Close alt text",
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

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(scrollState)
                    .padding(horizontal = hPadDp, vertical = uiSpacing.sheetVerticalPaddingDp),
                verticalArrangement = Arrangement.spacedBy(uiSpacing.buttonSpacingDp),
            ) {
                CompositionLocalProvider(LocalDensity provides readingDensity) {
                    BasicText(
                        text = imageAlt.primary,
                        style = bodyTextStyle,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    imageAlt.secondary?.let { secondary ->
                        EInkDivider(thickness = 1.dp)
                        BasicText(
                            text = secondary,
                            style = bodyTextStyle.copy(color = colors.inkSecondary),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Preview(name = "Image Alt Box · E-Ink Day Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageAltBoxEInkDayKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderImageAltBox(
                imageAlt = ImageAltText(
                    primary = "Actually, the orbital mechanics diagram uses logarithmic scale.",
                    secondary = "Orbital velocity chart",
                ),
                formatting = ReaderFormatting(),
                readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                userFonts = emptyList(),
                onDismiss = {},
            )
        }
    }
}

@Preview(name = "Image Alt Box · Non E-Ink Tonal Sepia", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageAltBoxTonalSepiaKompaktPreview() {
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
            ReaderImageAltBox(
                imageAlt = ImageAltText(
                    primary = "Actually, the orbital mechanics diagram uses logarithmic scale.",
                ),
                formatting = ReaderFormatting(),
                readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                userFonts = emptyList(),
                onDismiss = {},
            )
        }
    }
}
