package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.reader.ui.LoginUiState
import com.epod.reader.ui.components.EInkButton
import com.epod.reader.ui.components.EInkButtonShape
import com.epod.reader.ui.theme.EInkTheme
import com.epod.reader.ui.theme.EInkTypography
import kotlinx.coroutines.flow.drop

@Composable
fun LoginScreen(
    loginState: LoginUiState,
    onSignIn: (token: String) -> Unit,
    onInputChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val tokenState = rememberTextFieldState()

    LaunchedEffect(tokenState) {
        snapshotFlow { tokenState.text.toString() }
            .drop(1)
            .collect { onInputChanged() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        BasicText(
            text = "READER",
            style = EInkTypography.heroTitle.copy(color = colors.ink),
        )
        Spacer(modifier = Modifier.height(4.dp))
        BasicText(
            text = "Sign in with Readwise",
            style = EInkTypography.body.copy(color = colors.ink),
        )

        Spacer(modifier = Modifier.height(22.dp))

        BasicText(
            text = "ACCESS TOKEN",
            style = EInkTypography.sectionLabel.copy(color = colors.ink),
        )

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkTokenTextField(
                state = tokenState,
                onSubmit = {
                    focusManager.clearFocus()
                    onSignIn(tokenState.text.toString())
                },
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = "Paste",
                onClick = {
                    val clip = clipboardManager.getText()?.text?.trim().orEmpty()
                    if (clip.isNotEmpty()) {
                        tokenState.setTextAndPlaceCursorAtEnd(clip)
                    }
                },
                minHeight = 48.dp,
                borderWidth = 2.dp,
                contentDescription = "Paste Readwise access token from clipboard",
                modifier = Modifier.defaultMinSize(minWidth = 68.dp),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        BasicText(
            text = "Get your token at readwise.io/access_token",
            style = EInkTypography.caption.copy(color = colors.ink),
        )

        Spacer(modifier = Modifier.height(20.dp))

        EInkButton(
            text = if (loginState.isSubmitting) "Signing in…" else "Sign In",
            onClick = {
                focusManager.clearFocus()
                onSignIn(tokenState.text.toString())
            },
            filled = true,
            enabled = !loginState.isSubmitting,
            minHeight = 52.dp,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(12.dp))

        val errorSlotHeight = with(LocalDensity.current) {
            (34.sp.toDp() + 24.dp).coerceAtLeast(60.dp)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(errorSlotHeight),
            contentAlignment = Alignment.TopStart,
        ) {
            if (!loginState.errorMessage.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(width = 2.dp, color = colors.ink, shape = EInkButtonShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    BasicText(
                        text = loginState.errorMessage,
                        style = EInkTypography.caption.copy(color = colors.ink),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun EInkTokenTextField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    var isFocused by remember { mutableStateOf(false) }
    var textLayoutProvider by remember { mutableStateOf<(() -> TextLayoutResult?)?>(null) }

    BasicTextField(
        state = state,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = EInkTypography.body.copy(color = colors.ink),
        // Color.Unspecified suppresses Compose Foundation's 2 Hz cursor blink coroutine on E-Ink
        cursorBrush = SolidColor(Color.Unspecified),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Ascii,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        onKeyboardAction = KeyboardActionHandler { onSubmit() },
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
                                    val x = rect.left.coerceIn(0f, (size.width - cursorWidthPx).coerceAtLeast(0f))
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
            .semantics { contentDescription = "Readwise access token" }
            .onFocusChanged { isFocused = it.isFocused },
    )
}
