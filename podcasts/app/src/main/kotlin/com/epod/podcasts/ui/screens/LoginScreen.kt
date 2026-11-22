package com.epod.podcasts.ui.screens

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
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.ui.LoginUiState
import kotlinx.coroutines.flow.drop

@Composable
fun LoginScreen(
    loginState: LoginUiState,
    onSignIn: (email: String, password: String) -> Unit,
    onInputChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val focusManager = LocalFocusManager.current
    val emailState = rememberTextFieldState()
    val passwordState = rememberTextFieldState()
    var passwordVisible by remember { mutableStateOf(false) }

    LaunchedEffect(emailState, passwordState) {
        snapshotFlow { emailState.text.toString() to passwordState.text.toString() }
            .drop(1)
            .collect { onInputChanged() }
    }

    val submitSignIn = {
        focusManager.clearFocus()
        onSignIn(emailState.text.toString(), passwordState.text.toString())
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
            text = "PODCASTS",
            style = EInkTypography.heroTitle.copy(color = colors.ink),
        )
        Spacer(modifier = Modifier.height(4.dp))
        BasicText(
            text = "Sign in with Pocket Casts",
            style = EInkTypography.body.copy(color = colors.ink),
        )

        Spacer(modifier = Modifier.height(22.dp))

        BasicText(
            text = "EMAIL",
            style = EInkTypography.podcastLabel.copy(color = colors.ink),
        )
        Spacer(modifier = Modifier.height(6.dp))
        EInkTextField(
            state = emailState,
            contentDescription = "Email",
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Next,
            ),
        )

        Spacer(modifier = Modifier.height(14.dp))

        BasicText(
            text = "PASSWORD",
            style = EInkTypography.podcastLabel.copy(color = colors.ink),
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkTextField(
                state = passwordState,
                contentDescription = "Password",
                outputTransformation = if (passwordVisible) {
                    null
                } else {
                    OutputTransformation {
                        for (i in 0 until length) {
                            replace(i, i + 1, "\u2022")
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                onKeyboardAction = KeyboardActionHandler { submitSignIn() },
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = if (passwordVisible) "Hide" else "Show",
                onClick = { passwordVisible = !passwordVisible },
                minHeight = 48.dp,
                borderWidth = 2.dp,
                contentDescription = if (passwordVisible) "Hide password" else "Show password",
                modifier = Modifier.defaultMinSize(minWidth = 64.dp),
            )
        }

        if (!loginState.errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(14.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(width = 2.dp, color = colors.ink)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                BasicText(
                    text = loginState.errorMessage,
                    style = EInkTypography.caption.copy(color = colors.ink),
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        EInkButton(
            text = if (loginState.isSubmitting) "Signing in…" else "Sign In",
            onClick = submitSignIn,
            filled = true,
            enabled = !loginState.isSubmitting,
            minHeight = 52.dp,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun EInkTextField(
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
