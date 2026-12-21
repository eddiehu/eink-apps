package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkAutofillType
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkPasswordFieldRow
import com.epod.eink.ui.components.EInkTextField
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
    val passwordState = remember { TextFieldState() }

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
            style = EInkTypography.body.copy(color = colors.inkSecondary),
        )

        Spacer(modifier = Modifier.height(22.dp))

        BasicText(
            text = "EMAIL",
            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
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
            autofillTypes = listOf(EInkAutofillType.EmailAddress, EInkAutofillType.Username),
        )

        Spacer(modifier = Modifier.height(14.dp))

        BasicText(
            text = "PASSWORD",
            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
        )
        Spacer(modifier = Modifier.height(6.dp))
        EInkPasswordFieldRow(
            state = passwordState,
            contentDescription = "Password",
            onSubmit = submitSignIn,
        )

        if (!loginState.errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(14.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = EInkTheme.style.controlBorderWidth,
                        color = colors.danger,
                        shape = EInkButtonShape,
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                BasicText(
                    text = loginState.errorMessage,
                    style = EInkTypography.caption.copy(color = colors.danger),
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
