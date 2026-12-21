package com.epod.camera.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.epod.camera.model.FilmStock
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberEInkSelectionRowColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

/**
 * Crisp 5-row fixed film stock picker hosted as an E-Ink bottom sheet overlay.
 */
@Composable
fun StockPickerSheet(
    visible: Boolean,
    selectedStock: FilmStock,
    onSelectStock: (FilmStock) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    EInkAnimatedBottomSheet(
        visible = visible,
        onDismiss = onDismiss,
        modifier = modifier,
    ) {
        StockPickerSheetContent(
            selectedStock = selectedStock,
            onSelectStock = onSelectStock,
            onDismiss = onDismiss,
        )
    }
}

@Composable
fun StockPickerSheetContent(
    selectedStock: FilmStock,
    onSelectStock: (FilmStock) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.background
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.overlayShadowElevation > 0.dp) {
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
        modifier = modifier
            .widthIn(max = 600.dp)
            .fillMaxWidth()
            .then(shadowModifier)
            .clip(sheetShape)
            .background(sheetBg, sheetShape)
            .then(
                if (!style.isTonal) {
                    Modifier.border(style.barDividerWidth, colors.border, sheetShape)
                } else {
                    Modifier
                },
            ),
    ) {
        if (style.isTonal) {
            EInkSheetHandle()
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 42.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(
                text = "FILM STOCK",
                style = EInkTypography.sectionLabel.copy(color = colors.ink),
                maxLines = 1,
            )
            EInkIconButton(
                contentDescription = "Close stock picker",
                onClick = onDismiss,
                buttonSize = 32.dp,
            ) { fg ->
                CloseCrossGlyph(color = fg, modifier = Modifier.size(14.dp))
            }
        }
        EInkDivider(thickness = 1.dp)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            FilmStock.entries.forEachIndexed { index, stock ->
                if (index > 0) {
                    EInkDivider(thickness = 1.dp)
                }
                StockPickerRow(
                    stock = stock,
                    selected = stock == selectedStock,
                    onClick = { onSelectStock(stock) },
                )
            }
        }
    }
}

@Composable
private fun StockPickerRow(
    stock: FilmStock,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val rowColors = rememberEInkSelectionRowColors(selected)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .background(rowColors.background)
            .semantics { this.selected = selected }
            .eInkClickable(
                role = Role.RadioButton,
                contentDescription = "${stock.displayName}: ${stock.note}",
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (selected) {
            CheckmarkGlyph(
                color = rowColors.foreground,
                modifier = Modifier.size(16.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(16.dp))
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BasicText(
                    text = stock.displayName,
                    style = EInkTypography.button.copy(
                        color = rowColors.foreground,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Box(
                    modifier = Modifier
                        .border(1.dp, rowColors.secondaryForeground, EInkButtonShape)
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = stock.rollCode,
                        style = EInkTypography.caption.copy(
                            color = rowColors.secondaryForeground,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            BasicText(
                text = stock.note,
                style = EInkTypography.caption.copy(
                    color = rowColors.secondaryForeground,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
