package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

/**
 * Shared single-line E-Ink text field with horizontal scroll tracking and static cursor drawing
 * (suppresses Compose's 2 Hz cursor blink coroutine via `Color.Unspecified`).
 */
@Composable
fun EInkTextField(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    outputTransformation: OutputTransformation? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: KeyboardActionHandler? = null,
) {
    val colors = EInkTheme.colors
    val scrollState = rememberScrollState()
    var isFocused by remember { mutableStateOf(false) }
    var textLayoutProvider by remember { mutableStateOf<(() -> TextLayoutResult?)?>(null) }

    BasicTextField(
        state = state,
        lineLimits = TextFieldLineLimits.SingleLine,
        scrollState = scrollState,
        textStyle = EInkTypography.body.copy(color = colors.ink),
        // Color.Unspecified suppresses Compose Foundation's 2 Hz cursor blink coroutine on E-Ink
        cursorBrush = SolidColor(Color.Unspecified),
        outputTransformation = outputTransformation,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onKeyboardAction,
        onTextLayout = { getResult -> textLayoutProvider = getResult },
        decorator = { innerTextField ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(EInkButtonShape)
                    .background(colors.background, EInkButtonShape)
                    .border(width = 2.dp, color = colors.ink, shape = EInkButtonShape)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawWithContent {
                            drawContent()
                            if (isFocused) {
                                val layout = textLayoutProvider?.invoke()
                                val cursorWidthPx = 2.dp.toPx()
                                if (layout != null && state.selection.collapsed) {
                                    val len = layout.layoutInput.text.length
                                    val offset = state.selection.start.coerceIn(0, len)
                                    val rect = layout.getCursorRect(offset)
                                    val x = (rect.left - scrollState.value)
                                        .coerceIn(0f, (size.width - cursorWidthPx).coerceAtLeast(0f))
                                    drawRect(
                                        color = colors.ink,
                                        topLeft = Offset(x, rect.top),
                                        size = Size(cursorWidthPx, (rect.bottom - rect.top).coerceAtLeast(1f)),
                                    )
                                } else if (layout == null) {
                                    drawRect(
                                        color = colors.ink,
                                        topLeft = Offset(0f, 0f),
                                        size = Size(cursorWidthPx, size.height),
                                    )
                                }
                            }
                        },
                ) {
                    innerTextField()
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            )
            .onFocusChanged { isFocused = it.isFocused },
    )
}
