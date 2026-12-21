package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

/**
 * Tab descriptor for [EInkBottomTabBar] and [EInkFloatingNavPill].
 */
@Immutable
data class EInkBottomTabItem<T>(
    val key: T,
    val label: String,
    val contentDescription: String = label,
    val icon: (@Composable (Color, Modifier) -> Unit)? = null,
)

fun shouldUseFloatingBottomNavPill(
    viewportWidthDp: Float,
    isTonal: Boolean,
    isKompaktPreview: Boolean,
): Boolean = isTonal &&
    !isKompaktPreview &&
    viewportWidthDp.isFinite() &&
    viewportWidthDp >= EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP

internal fun resolveTonalTabLabelColor(
    colors: EInkColors,
    isSelected: Boolean,
    insideTintedPill: Boolean,
): Color = if (!isSelected) {
    colors.inkSecondary
} else if (insideTintedPill) {
    colors.ink
} else {
    colors.accent
}

/**
 * Adaptive bottom tab bar supporting strict E-Ink 46.dp bars, docked 64.dp Non-E-Ink mobile bars,
 * and centered floating capsule pills on expanded (>= 600.dp) Non-E-Ink viewports.
 */
@Composable
fun <T> EInkBottomTabBar(
    tabs: List<EInkBottomTabItem<T>>,
    selectedKey: T,
    onSelectTab: (T) -> Unit,
    modifier: Modifier = Modifier,
    includeTopDivider: Boolean = true,
    topDividerThickness: Dp = if (EInkTheme.style.isTonal) EInkTheme.style.barDividerWidth else 1.dp,
    barHeight: Dp = 46.dp,
    viewportWidthDp: Dp? = null,
) {
    if (tabs.isEmpty()) return
    val style = EInkTheme.style
    if (!style.isTonal) {
        StrictEInkBottomTabBar(
            tabs = tabs,
            selectedKey = selectedKey,
            onSelectTab = onSelectTab,
            modifier = modifier,
            includeTopDivider = includeTopDivider,
            topDividerThickness = topDividerThickness,
            barHeight = barHeight,
        )
        return
    }

    if (viewportWidthDp != null) {
        TonalBottomTabBarContent(
            tabs = tabs,
            selectedKey = selectedKey,
            onSelectTab = onSelectTab,
            viewportWidthDp = viewportWidthDp.value,
            includeTopDivider = includeTopDivider,
            topDividerThickness = topDividerThickness,
            modifier = modifier,
        )
    } else {
        BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
            TonalBottomTabBarContent(
                tabs = tabs,
                selectedKey = selectedKey,
                onSelectTab = onSelectTab,
                viewportWidthDp = maxWidth.value,
                includeTopDivider = includeTopDivider,
                topDividerThickness = topDividerThickness,
                modifier = Modifier,
            )
        }
    }
}

@Composable
private fun <T> StrictEInkBottomTabBar(
    tabs: List<EInkBottomTabItem<T>>,
    selectedKey: T,
    onSelectTab: (T) -> Unit,
    modifier: Modifier,
    includeTopDivider: Boolean,
    topDividerThickness: Dp,
    barHeight: Dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val innerRuleWidth = style.subtleBorderWidth
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background),
    ) {
        if (includeTopDivider) {
            EInkDivider(thickness = topDividerThickness)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(barHeight)
                .background(colors.background),
        ) {
            tabs.forEachIndexed { index, tab ->
                if (index > 0) {
                    Box(
                        modifier = Modifier
                            .width(innerRuleWidth)
                            .fillMaxHeight()
                            .background(colors.divider),
                    )
                }
                val isSelected = selectedKey == tab.key
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(if (isSelected) colors.accent else colors.background)
                        .semantics { selected = isSelected }
                        .eInkClickable(
                            role = Role.Tab,
                            contentDescription = tab.contentDescription,
                        ) { onSelectTab(tab.key) }
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = tab.label,
                        style = EInkTypography.button.copy(
                            color = if (isSelected) colors.onAccent else colors.inkSecondary,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun <T> TonalBottomTabBarContent(
    tabs: List<EInkBottomTabItem<T>>,
    selectedKey: T,
    onSelectTab: (T) -> Unit,
    viewportWidthDp: Float,
    includeTopDivider: Boolean,
    topDividerThickness: Dp,
    modifier: Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val useFloatingPill = shouldUseFloatingBottomNavPill(
        viewportWidthDp = viewportWidthDp,
        isTonal = style.isTonal,
        isKompaktPreview = isKompaktPreview,
    )

    if (useFloatingPill) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            EInkFloatingNavPill(
                tabs = tabs,
                selectedKey = selectedKey,
                onSelectTab = onSelectTab,
            )
        }
        return
    }

    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.barShadowElevation > 0.dp) {
        Modifier
            .zIndex(1f)
            .shadow(
                elevation = style.barShadowElevation,
                shape = RectangleShape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
    } else {
        Modifier.zIndex(1f)
    }
    val indicatorColor = colors.accent.copy(alpha = if (colors.isNightMode) 0.24f else 0.14f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(shadowModifier)
            .background(colors.surface),
    ) {
        if (includeTopDivider) {
            EInkDivider(thickness = topDividerThickness)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 64.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 64.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { tab ->
                    val isSelected = selectedKey == tab.key
                    val fgColor = if (isSelected) colors.accent else colors.inkSecondary
                    val labelColor = resolveTonalTabLabelColor(
                        colors = colors,
                        isSelected = isSelected,
                        insideTintedPill = tab.icon == null,
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 64.dp)
                            .semantics { selected = isSelected }
                            .eInkClickable(
                                role = Role.Tab,
                                contentDescription = tab.contentDescription,
                            ) { onSelectTab(tab.key) }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        if (tab.icon != null) {
                            Box(
                                modifier = Modifier
                                    .size(width = 56.dp, height = 30.dp)
                                    .clip(RoundedCornerShape(15.dp))
                                    .background(if (isSelected) indicatorColor else Color.Transparent),
                                contentAlignment = Alignment.Center,
                            ) {
                                tab.icon.invoke(fgColor, Modifier.size(20.dp))
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            BasicText(
                                text = tab.label,
                                style = EInkTypography.caption.copy(
                                    color = fgColor,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(15.dp))
                                    .background(if (isSelected) indicatorColor else Color.Transparent)
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = tab.label,
                                    style = EInkTypography.caption.copy(
                                        color = labelColor,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Floating capsule navigation pill for expanded (>= 600.dp) Non-E-Ink viewports.
 */
@Composable
fun <T> EInkFloatingNavPill(
    tabs: List<EInkBottomTabItem<T>>,
    selectedKey: T,
    onSelectTab: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tabs.isEmpty()) return
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pillShape = RoundedCornerShape(28.dp)
    val segmentShape = RoundedCornerShape(22.dp)
    val shadowTint = colors.shadowTint()
    val borderColor = colors.ink.copy(alpha = if (colors.isNightMode) 0.16f else 0.10f)
    val indicatorColor = colors.accent.copy(alpha = if (colors.isNightMode) 0.24f else 0.14f)
    val shadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = pillShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 56.dp)
            .then(shadowModifier)
            .clip(pillShape)
            .background(colors.surfaceElevated, pillShape)
            .border(width = 0.5.dp, color = borderColor, shape = pillShape)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        tabs.forEach { tab ->
            val isSelected = selectedKey == tab.key
            val fgColor = if (isSelected) colors.accent else colors.inkSecondary
            val labelColor = resolveTonalTabLabelColor(
                colors = colors,
                isSelected = isSelected,
                insideTintedPill = true,
            )
            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = 44.dp)
                    .clip(segmentShape)
                    .background(if (isSelected) indicatorColor else Color.Transparent, segmentShape)
                    .semantics { selected = isSelected }
                    .eInkClickable(
                        role = Role.Tab,
                        contentDescription = tab.contentDescription,
                    ) { onSelectTab(tab.key) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                tab.icon?.invoke(fgColor, Modifier.size(20.dp))
                Box(contentAlignment = Alignment.Center) {
                    // Reserve Bold width so switching active tab never shifts the pill or sibling Now Playing bar.
                    BasicText(
                        text = tab.label,
                        style = EInkTypography.button.copy(
                            color = Color.Transparent,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                    BasicText(
                        text = tab.label,
                        style = EInkTypography.button.copy(
                            color = labelColor,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
