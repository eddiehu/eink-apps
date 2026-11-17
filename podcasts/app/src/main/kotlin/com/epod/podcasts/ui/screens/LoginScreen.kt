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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.epod.podcasts.ui.LoginUiState
import com.epod.podcasts.ui.components.EInkButton
import com.epod.podcasts.ui.components.eInkClickable
import com.epod.podcasts.ui.theme.EInkTheme
import com.epod.podcasts.ui.theme.EInkTypography

@Composable
fun LoginScreen(
    loginState: LoginUiState,
    onSignIn: (email: String, password: String) -> Unit,
    onInputChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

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
            value = email,
            onValueChange = {
                email = it
                onInputChanged()
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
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
                value = password,
                onValueChange = {
                    password = it
                    onInputChanged()
                },
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { onSignIn(email, password) },
                ),
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 64.dp, minHeight = 48.dp)
                    .border(width = 2.dp, color = colors.ink)
                    .background(colors.background)
                    .eInkClickable { passwordVisible = !passwordVisible }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = if (passwordVisible) "Hide" else "Show",
                    style = EInkTypography.button.copy(color = colors.ink),
                    maxLines = 1,
                )
            }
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
            onClick = { onSignIn(email, password) },
            filled = true,
            enabled = !loginState.isSubmitting,
            minHeight = 52.dp,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun EInkTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val colors = EInkTheme.colors
    var textFieldValue by remember {
        mutableStateOf(TextFieldValue(text = value, selection = TextRange(value.length)))
    }
    if (textFieldValue.text != value) {
        textFieldValue = textFieldValue.copy(
            text = value,
            selection = TextRange(value.length),
        )
    }
    var isFocused by remember { mutableStateOf(false) }
    var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .background(colors.background)
            .border(width = 2.dp, color = colors.ink)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            value = textFieldValue,
            onValueChange = { updated ->
                textFieldValue = updated
                if (updated.text != value) {
                    onValueChange(updated.text)
                }
            },
            singleLine = true,
            textStyle = EInkTypography.body.copy(color = colors.ink),
            // Color.Unspecified suppresses Compose Foundation's 2 Hz cursor blink coroutine on E-Ink
            cursorBrush = SolidColor(Color.Unspecified),
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            onTextLayout = { textLayoutResult = it },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { isFocused = it.isFocused }
                .drawWithContent {
                    drawContent()
                    if (isFocused) {
                        val layout = textLayoutResult
                        val cursorWidthPx = 2.dp.toPx()
                        if (layout != null) {
                            val transformedLen = layout.layoutInput.text.length
                            val offset = textFieldValue.selection.start.coerceIn(0, transformedLen)
                            val rect = layout.getCursorRect(offset)
                            val x = rect.left.coerceIn(0f, (size.width - cursorWidthPx).coerceAtLeast(0f))
                            drawRect(
                                color = colors.ink,
                                topLeft = Offset(x, rect.top),
                                size = Size(cursorWidthPx, (rect.bottom - rect.top).coerceAtLeast(1f)),
                            )
                        } else {
                            drawRect(
                                color = colors.ink,
                                topLeft = Offset(0f, 0f),
                                size = Size(cursorWidthPx, size.height),
                            )
                        }
                    }
                },
        )
    }
}
