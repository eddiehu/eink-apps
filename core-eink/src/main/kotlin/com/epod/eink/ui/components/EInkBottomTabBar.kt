package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

/**
 * Tab descriptor for [EInkBottomTabBar].
 */
@Immutable
data class EInkBottomTabItem<T>(
    val key: T,
    val label: String,
    val contentDescription: String = label,
)

/**
 * Shared high-contrast bottom tab bar matching E-Ink and Tonal styling tokens.
 */
@Composable
fun <T> EInkBottomTabBar(
    tabs: List<EInkBottomTabItem<T>>,
    selectedKey: T,
    onSelectTab: (T) -> Unit,
    modifier: Modifier = Modifier,
    includeTopDivider: Boolean = true,
    topDividerThickness: Dp = 1.dp,
    barHeight: Dp = 46.dp,
) {
    if (tabs.isEmpty()) return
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
