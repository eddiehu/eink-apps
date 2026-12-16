package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.QueueLastGlyph
import com.epod.eink.ui.components.QueueNextGlyph
import com.epod.eink.ui.components.TrashGlyph
import com.epod.eink.ui.theme.EInkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

internal fun currentMinuteBucketEpochMs(overrideMs: Long?): Long =
    overrideMs ?: ((System.currentTimeMillis() / 60_000L) * 60_000L)

@Stable
internal class ActionToastState {
    var message by mutableStateOf<String?>(null)
        internal set
    internal var nonce by mutableIntStateOf(0)

    fun show(text: String) {
        if (text.isNotBlank()) {
            message = text
            nonce++
        }
    }
}

@Composable
internal fun rememberActionToastMessage(actionToastEvents: Flow<String>): ActionToastState {
    val state = remember { ActionToastState() }
    LaunchedEffect(actionToastEvents) {
        actionToastEvents.collect { msg ->
            state.show(msg)
        }
    }
    LaunchedEffect(state.nonce) {
        if (state.nonce == 0) return@LaunchedEffect
        delay(1_400L)
        state.message = null
    }
    return state
}

@Composable
internal fun PodcastsBottomSheetFrame(
    closeContentDescription: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    headerContent: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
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
        modifier = modifier
            .widthIn(max = 680.dp)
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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            headerContent()
            EInkIconButton(
                contentDescription = closeContentDescription,
                onClick = onDismiss,
                buttonSize = 32.dp,
                modifier = Modifier.size(32.dp),
            ) { fgColor ->
                CloseCrossGlyph(
                    color = fgColor,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        EInkDivider(thickness = 1.dp)
        content()
    }
}

internal fun buildEpisodePlayActions(
    onPlayNow: (() -> Unit)? = null,
    onPlayNext: (() -> Unit)? = null,
    onPlayLast: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
): List<EInkInlineAction> = buildList {
    if (onPlayNow != null) {
        add(
            EInkInlineAction(
                id = "play_now",
                label = "Play Now",
                tone = EInkButtonTone.PRIMARY,
                icon = { color, mod -> PlayPauseGlyph(isPlaying = false, color = color, modifier = mod) },
                onClick = onPlayNow,
            ),
        )
    }
    if (onPlayNext != null) {
        add(
            EInkInlineAction(
                id = "play_next",
                label = "Play Next",
                tone = EInkButtonTone.NEUTRAL,
                icon = { color, mod -> QueueNextGlyph(color = color, modifier = mod) },
                onClick = onPlayNext,
            ),
        )
    }
    if (onPlayLast != null) {
        add(
            EInkInlineAction(
                id = "play_last",
                label = "Play Last",
                tone = EInkButtonTone.NEUTRAL,
                icon = { color, mod -> QueueLastGlyph(color = color, modifier = mod) },
                onClick = onPlayLast,
            ),
        )
    }
    if (onRemove != null) {
        add(
            EInkInlineAction(
                id = "remove",
                label = "Remove",
                tone = EInkButtonTone.DESTRUCTIVE,
                icon = { color, mod -> TrashGlyph(color = color, modifier = mod) },
                onClick = onRemove,
            ),
        )
    }
}
