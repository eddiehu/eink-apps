package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkAutofillType
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkPasswordFieldRow
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.ui.ConnectSourceUiState
import com.epod.reader.ui.ReadwiseTokenMismatchPrompt
import kotlinx.coroutines.flow.drop

@Composable
fun ConnectSourceScreen(
    state: ConnectSourceUiState,
    descriptor: BackendDescriptor,
    onTokenChanged: (String) -> Unit,
    onEmailChanged: (String) -> Unit,
    onUsernameChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onSelectGReaderPreset: (GReaderPreset) -> Unit,
    onServerUrlChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    onConfirmReadwiseRotatedToken: () -> Unit,
    onConfirmReadwiseDifferentAccount: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val pickerState = rememberEInkPickerState()

    val latestOnSubmit by rememberUpdatedState(onSubmit)
    val submitForm = {
        focusManager.clearFocus()
        latestOnSubmit()
    }

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .imePadding(),
        ) {
            val screenPadding = rememberResponsiveScreenPadding(
                viewportWidthDp = maxWidth,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                baseRowPaddingDp = 16.dp,
            )

            Column(modifier = Modifier.fillMaxSize()) {
                EInkTopBar(
                    horizontalPadding = screenPadding.topBarHorizontalDp,
                    leftContent = {
                        EInkBackButton(
                            label = "Connect ${descriptor.displayName}",
                            onClick = onBack,
                            textStyle = EInkTypography.headerTitle,
                        )
                    },
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 600.dp)
                            .fillMaxWidth()
                            .padding(horizontal = screenPadding.rowHorizontalDp, vertical = 14.dp),
                    ) {
                        val subtitle = when {
                            state.isIdentityLocked -> "Re-sign in to your ${descriptor.displayName} account"
                            state.targetTab != null -> "Connect ${descriptor.displayName} to ${state.targetTab.label}"
                            else -> "Add a ${descriptor.displayName} account"
                        }
                        BasicText(
                            text = subtitle,
                            style = EInkTypography.body.copy(color = colors.inkSecondary),
                        )

                        Spacer(modifier = Modifier.height(16.dp))

                        key(state.provider, state.reauthAccountId) {
                            when (val authSpec = descriptor.authSpec) {
                                is AuthSpec.TokenAuth -> {
                                    TokenAuthFormSection(
                                        authSpec = authSpec,
                                        providerDisplayName = descriptor.displayName,
                                        initialToken = state.token,
                                        onTokenChanged = onTokenChanged,
                                        onPaste = {
                                            clipboardManager.getText()?.text?.trim().orEmpty()
                                        },
                                        onSubmit = submitForm,
                                    )
                                }

                                is AuthSpec.BasicAuth -> {
                                    BasicAuthFormSection(
                                        authSpec = authSpec,
                                        initialEmail = state.email,
                                        initialPassword = state.password,
                                        isIdentityLocked = state.isIdentityLocked,
                                        onEmailChanged = onEmailChanged,
                                        onPasswordChanged = onPasswordChanged,
                                        onSubmit = submitForm,
                                    )
                                }

                                is AuthSpec.GReaderLogin -> {
                                    GReaderAuthFormSection(
                                        authSpec = authSpec,
                                        state = state,
                                        onOpenPresetPicker = {
                                            val presets = authSpec.presets.filter { preset ->
                                                preset != GReaderPreset.MINIFLUX ||
                                                    state.gReaderPreset == GReaderPreset.MINIFLUX
                                            }
                                            pickerState.toggle(
                                                EInkActivePicker(
                                                    id = "greader_preset",
                                                    title = "SERVICE",
                                                    items = presets.map { preset ->
                                                        EInkPickerItem(
                                                            key = preset.id,
                                                            label = preset.label,
                                                        )
                                                    },
                                                    selectedIndex = presets.indexOf(state.gReaderPreset).coerceAtLeast(0),
                                                    columns = 1,
                                                    pageSize = presets.size.coerceAtLeast(1),
                                                    onSelectIndex = { idx ->
                                                        presets.getOrNull(idx)?.let(onSelectGReaderPreset)
                                                    },
                                                ),
                                            )
                                        },
                                        isPresetPickerOpen = pickerState.activePicker?.id == "greader_preset",
                                        onServerUrlChanged = onServerUrlChanged,
                                        onUsernameChanged = onUsernameChanged,
                                        onPasswordChanged = onPasswordChanged,
                                        onPasteUrl = {
                                            clipboardManager.getText()?.text?.trim().orEmpty()
                                        },
                                        onSubmit = submitForm,
                                    )
                                }

                                is AuthSpec.ServerTokenAuth -> {
                                    ServerTokenAuthFormSection(
                                        authSpec = authSpec,
                                        providerDisplayName = descriptor.displayName,
                                        initialServerUrl = state.serverUrl,
                                        initialToken = state.token,
                                        isIdentityLocked = state.isIdentityLocked,
                                        onServerUrlChanged = onServerUrlChanged,
                                        onTokenChanged = onTokenChanged,
                                        onPaste = {
                                            clipboardManager.getText()?.text?.trim().orEmpty()
                                        },
                                        onSubmit = submitForm,
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(18.dp))

                        val mismatch = state.readwiseMismatchPrompt
                        if (mismatch != null) {
                            ReadwiseMismatchPromptCard(
                                prompt = mismatch,
                                isSubmitting = state.isSubmitting,
                                onConfirmRotatedToken = onConfirmReadwiseRotatedToken,
                                onConfirmDifferentAccount = onConfirmReadwiseDifferentAccount,
                            )
                        } else {
                            val submitLabel = when {
                                state.isSubmitting -> "Signing in…"
                                state.isIdentityLocked -> "Re-sign In"
                                else -> "Sign In"
                            }
                            EInkButton(
                                text = submitLabel,
                                onClick = submitForm,
                                filled = true,
                                enabled = !state.isSubmitting,
                                minHeight = 48.dp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        val errorSlotHeight = with(LocalDensity.current) {
                            (54.sp.toDp() + 20.dp).coerceAtLeast(68.dp)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(errorSlotHeight),
                            contentAlignment = Alignment.TopStart,
                        ) {
                            val err = state.errorMessage
                            if (!err.isNullOrBlank()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(
                                            width = style.controlBorderWidth,
                                            color = colors.danger,
                                            shape = EInkButtonShape,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                ) {
                                    BasicText(
                                        text = err,
                                        style = EInkTypography.caption.copy(color = colors.danger),
                                        maxLines = 3,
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
}

@Composable
private fun TokenAuthFormSection(
    authSpec: AuthSpec.TokenAuth,
    providerDisplayName: String,
    initialToken: String,
    onTokenChanged: (String) -> Unit,
    onPaste: () -> String,
    onSubmit: () -> Unit,
) {
    val colors = EInkTheme.colors
    val tokenState = remember { TextFieldState(initialText = initialToken) }
    val latestOnTokenChanged by rememberUpdatedState(onTokenChanged)

    LaunchedEffect(tokenState) {
        snapshotFlow { tokenState.text.toString() }
            .drop(1)
            .collect { latestOnTokenChanged(it) }
    }

    FieldLabel(authSpec.tokenLabel)
    Spacer(modifier = Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EInkTextField(
            state = tokenState,
            contentDescription = "$providerDisplayName ${authSpec.tokenLabel}",
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Ascii,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            onKeyboardAction = KeyboardActionHandler { onSubmit() },
            modifier = Modifier.weight(1f),
        )
        if (authSpec.allowPasteButton) {
            EInkButton(
                text = "Paste",
                onClick = {
                    val clip = onPaste()
                    if (clip.isNotEmpty()) {
                        tokenState.setTextAndPlaceCursorAtEnd(clip)
                    }
                },
                minHeight = 48.dp,
                contentDescription = "Paste $providerDisplayName token from clipboard",
                modifier = Modifier.defaultMinSize(minWidth = 68.dp),
            )
        }
    }
    Spacer(modifier = Modifier.height(8.dp))
    BasicText(
        text = authSpec.helperText,
        style = EInkTypography.caption.copy(color = colors.inkSecondary),
    )
}

@Composable
private fun ServerTokenAuthFormSection(
    authSpec: AuthSpec.ServerTokenAuth,
    providerDisplayName: String,
    initialServerUrl: String,
    initialToken: String,
    isIdentityLocked: Boolean,
    onServerUrlChanged: (String) -> Unit,
    onTokenChanged: (String) -> Unit,
    onPaste: () -> String,
    onSubmit: () -> Unit,
) {
    val colors = EInkTheme.colors
    val serverUrlState = rememberTextFieldState(initialText = initialServerUrl)
    val tokenState = rememberTextFieldState(initialText = initialToken)
    val latestOnServerUrlChanged by rememberUpdatedState(onServerUrlChanged)
    val latestOnTokenChanged by rememberUpdatedState(onTokenChanged)

    LaunchedEffect(serverUrlState) {
        snapshotFlow { serverUrlState.text.toString() }
            .drop(1)
            .collect { latestOnServerUrlChanged(it) }
    }
    LaunchedEffect(tokenState) {
        snapshotFlow { tokenState.text.toString() }
            .drop(1)
            .collect { latestOnTokenChanged(it) }
    }

    FieldLabel(authSpec.serverLabel)
    Spacer(modifier = Modifier.height(6.dp))
    if (isIdentityLocked) {
        LockedIdentityValueBox(value = initialServerUrl)
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkTextField(
                state = serverUrlState,
                contentDescription = "Server URL",
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = "Paste",
                onClick = {
                    val clip = onPaste()
                    if (clip.isNotEmpty()) {
                        serverUrlState.setTextAndPlaceCursorAtEnd(clip)
                    }
                },
                minHeight = 48.dp,
                contentDescription = "Paste server URL from clipboard",
                modifier = Modifier.defaultMinSize(minWidth = 68.dp),
            )
        }
    }

    Spacer(modifier = Modifier.height(12.dp))

    FieldLabel(authSpec.tokenLabel)
    Spacer(modifier = Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EInkPasswordFieldRow(
            state = tokenState,
            contentDescription = "$providerDisplayName ${authSpec.tokenLabel}",
            onSubmit = onSubmit,
            imeAction = ImeAction.Done,
            modifier = Modifier.weight(1f),
        )
        if (authSpec.allowPasteButton) {
            EInkButton(
                text = "Paste",
                onClick = {
                    val clip = onPaste()
                    if (clip.isNotEmpty()) {
                        tokenState.setTextAndPlaceCursorAtEnd(clip)
                    }
                },
                minHeight = 48.dp,
                contentDescription = "Paste $providerDisplayName API key from clipboard",
                modifier = Modifier.defaultMinSize(minWidth = 68.dp),
            )
        }
    }

    Spacer(modifier = Modifier.height(8.dp))
    BasicText(
        text = authSpec.helperText,
        style = EInkTypography.caption.copy(color = colors.inkSecondary),
    )
}

@Composable
private fun BasicAuthFormSection(
    authSpec: AuthSpec.BasicAuth,
    initialEmail: String,
    initialPassword: String,
    isIdentityLocked: Boolean,
    onEmailChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = EInkTheme.colors
    val emailState = rememberTextFieldState(initialText = initialEmail)
    val latestOnEmailChanged by rememberUpdatedState(onEmailChanged)
    LaunchedEffect(emailState) {
        snapshotFlow { emailState.text.toString() }
            .drop(1)
            .collect { latestOnEmailChanged(it) }
    }

    FieldLabel(authSpec.usernameLabel)
    Spacer(modifier = Modifier.height(6.dp))
    if (isIdentityLocked) {
        LockedIdentityValueBox(value = initialEmail)
    } else {
        EInkTextField(
            state = emailState,
            contentDescription = authSpec.usernameLabel,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Next,
            ),
            autofillTypes = listOf(EInkAutofillType.EmailAddress, EInkAutofillType.Username),
        )
    }

    Spacer(modifier = Modifier.height(12.dp))

    FieldLabel(authSpec.passwordLabel)
    Spacer(modifier = Modifier.height(6.dp))
    EInkPasswordFieldRow(
        initialPassword = initialPassword,
        contentDescription = authSpec.passwordLabel,
        onPasswordChanged = onPasswordChanged,
        onSubmit = onSubmit,
    )

    Spacer(modifier = Modifier.height(8.dp))
    BasicText(
        text = authSpec.helperText,
        style = EInkTypography.caption.copy(color = colors.inkSecondary),
    )
}

@Composable
private fun GReaderAuthFormSection(
    authSpec: AuthSpec.GReaderLogin,
    state: ConnectSourceUiState,
    onOpenPresetPicker: () -> Unit,
    isPresetPickerOpen: Boolean,
    onServerUrlChanged: (String) -> Unit,
    onUsernameChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onPasteUrl: () -> String,
    onSubmit: () -> Unit,
) {
    val colors = EInkTheme.colors
    val serverUrlState = rememberTextFieldState(initialText = state.serverUrl)
    val usernameState = rememberTextFieldState(initialText = state.username)
    val latestOnServerUrlChanged by rememberUpdatedState(onServerUrlChanged)
    val latestOnUsernameChanged by rememberUpdatedState(onUsernameChanged)

    LaunchedEffect(serverUrlState) {
        snapshotFlow { serverUrlState.text.toString() }
            .drop(1)
            .collect { latestOnServerUrlChanged(it) }
    }
    LaunchedEffect(usernameState) {
        snapshotFlow { usernameState.text.toString() }
            .drop(1)
            .collect { latestOnUsernameChanged(it) }
    }
    LaunchedEffect(state.gReaderPreset) {
        val target = state.gReaderPreset.defaultBaseUrl ?: state.serverUrl
        if (serverUrlState.text.toString() != target) {
            serverUrlState.setTextAndPlaceCursorAtEnd(target)
        }
    }

    FieldLabel("SERVICE")
    Spacer(modifier = Modifier.height(6.dp))
    if (state.isIdentityLocked) {
        LockedIdentityValueBox(value = state.gReaderPreset.label)
    } else {
        EInkSelectButton(
            selectedLabel = state.gReaderPreset.label,
            isOpen = isPresetPickerOpen,
            pickerId = "greader_preset",
            onClick = onOpenPresetPicker,
            minHeight = 44.dp,
            contentDescription = "Service: ${state.gReaderPreset.label}",
            modifier = Modifier.fillMaxWidth(),
        )
    }

    val fixedUrl = state.gReaderPreset.defaultBaseUrl
    if (fixedUrl == null || state.isIdentityLocked) {
        Spacer(modifier = Modifier.height(12.dp))
        FieldLabel("SERVER URL")
        Spacer(modifier = Modifier.height(6.dp))
        if (state.isIdentityLocked || fixedUrl != null) {
            LockedIdentityValueBox(value = fixedUrl ?: state.serverUrl)
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EInkTextField(
                    state = serverUrlState,
                    contentDescription = "Server URL",
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Paste",
                    onClick = {
                        val clip = onPasteUrl()
                        if (clip.isNotEmpty()) {
                            serverUrlState.setTextAndPlaceCursorAtEnd(clip)
                        }
                    },
                    minHeight = 48.dp,
                    contentDescription = "Paste server URL from clipboard",
                    modifier = Modifier.defaultMinSize(minWidth = 68.dp),
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(12.dp))

    FieldLabel("USERNAME")
    Spacer(modifier = Modifier.height(6.dp))
    if (state.isIdentityLocked) {
        LockedIdentityValueBox(value = state.username)
    } else {
        EInkTextField(
            state = usernameState,
            contentDescription = "Username",
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Next,
            ),
            autofillTypes = listOf(EInkAutofillType.Username),
        )
    }

    Spacer(modifier = Modifier.height(12.dp))

    FieldLabel("API PASSWORD")
    Spacer(modifier = Modifier.height(6.dp))
    EInkPasswordFieldRow(
        initialPassword = state.password,
        contentDescription = "API Password",
        onPasswordChanged = onPasswordChanged,
        onSubmit = onSubmit,
    )

    Spacer(modifier = Modifier.height(8.dp))
    BasicText(
        text = resolveGReaderHelperText(state.gReaderPreset, authSpec.helperText),
        style = EInkTypography.caption.copy(color = colors.inkSecondary),
    )
}

@Composable
private fun ReadwiseMismatchPromptCard(
    prompt: ReadwiseTokenMismatchPrompt,
    isSubmitting: Boolean,
    onConfirmRotatedToken: () -> Unit,
    onConfirmDifferentAccount: () -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(width = style.controlBorderWidth, color = colors.border, shape = EInkButtonShape)
            .background(colors.surface, EInkButtonShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = "Different Readwise token detected. Did you rotate the token for ${prompt.existingDisplayLabel}, or sign in to a different Readwise account?",
            style = EInkTypography.caption.copy(color = colors.ink),
        )
        EInkButton(
            text = "Same Account (Rotated Token)",
            onClick = onConfirmRotatedToken,
            filled = true,
            enabled = !isSubmitting,
            minHeight = 42.dp,
            modifier = Modifier.fillMaxWidth(),
        )
        EInkButton(
            text = "Different Account (Start Fresh)",
            onClick = onConfirmDifferentAccount,
            filled = false,
            enabled = !isSubmitting,
            minHeight = 42.dp,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun FieldLabel(text: String) {
    val colors = EInkTheme.colors
    BasicText(
        text = text,
        style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
    )
}

@Composable
private fun LockedIdentityValueBox(value: String) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 44.dp)
            .background(colors.surface, EInkButtonShape)
            .border(width = style.subtleBorderWidth, color = colors.border, shape = EInkButtonShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicText(
            text = value,
            style = EInkTypography.body.copy(color = colors.inkSecondary, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun resolveGReaderHelperText(
    preset: GReaderPreset,
    fallbackHelperText: String,
): String = when (preset) {
    GReaderPreset.FRESHRSS -> "Enter base URL (auto-adds /api/greader.php) and API password"
    GReaderPreset.BAZQUX -> "Enter BazQux username and password"
    GReaderPreset.MINIFLUX -> "Enter Miniflux base URL and Google Reader API password"
    GReaderPreset.THE_OLD_READER -> "Enter The Old Reader email and password"
    GReaderPreset.CUSTOM -> fallbackHelperText
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ConnectReadwiseKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(mode = KompaktPreviewMode.OFF, onExitPreview = {}) {
            ConnectSourceScreen(
                state = ConnectSourceUiState(
                    provider = ProviderType.READWISE,
                    targetTab = TabSlot.FEED,
                ),
                descriptor = BackendDescriptor(
                    provider = ProviderType.READWISE,
                    displayName = "Readwise",
                    supportedTabs = ProviderType.READWISE.supportedTabs,
                    authSpec = AuthSpec.TokenAuth(
                        helperText = "Get your token at readwise.io/access_token",
                    ),
                    capabilitiesByTab = emptyMap(),
                ),
                onTokenChanged = {},
                onEmailChanged = {},
                onUsernameChanged = {},
                onPasswordChanged = {},
                onSelectGReaderPreset = {},
                onServerUrlChanged = {},
                onSubmit = {},
                onConfirmReadwiseRotatedToken = {},
                onConfirmReadwiseDifferentAccount = {},
                onBack = {},
            )
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ConnectFeedbinKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(mode = KompaktPreviewMode.OFF, onExitPreview = {}) {
            ConnectSourceScreen(
                state = ConnectSourceUiState(
                    provider = ProviderType.FEEDBIN,
                    targetTab = TabSlot.FEED,
                    email = "reader@example.com",
                ),
                descriptor = BackendDescriptor(
                    provider = ProviderType.FEEDBIN,
                    displayName = "Feedbin",
                    supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                    authSpec = AuthSpec.BasicAuth(
                        helperText = "Authenticates via HTTPS with api.feedbin.com",
                    ),
                    capabilitiesByTab = emptyMap(),
                ),
                onTokenChanged = {},
                onEmailChanged = {},
                onUsernameChanged = {},
                onPasswordChanged = {},
                onSelectGReaderPreset = {},
                onServerUrlChanged = {},
                onSubmit = {},
                onConfirmReadwiseRotatedToken = {},
                onConfirmReadwiseDifferentAccount = {},
                onBack = {},
            )
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ConnectGReaderKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(mode = KompaktPreviewMode.OFF, onExitPreview = {}) {
            ConnectSourceScreen(
                state = ConnectSourceUiState(
                    provider = ProviderType.GREADER,
                    targetTab = TabSlot.FEED,
                    gReaderPreset = GReaderPreset.FRESHRSS,
                    serverUrl = "https://rss.example.com",
                    username = "reader",
                ),
                descriptor = BackendDescriptor(
                    provider = ProviderType.GREADER,
                    displayName = "Google Reader",
                    supportedTabs = setOf(TabSlot.FEED),
                    authSpec = AuthSpec.GReaderLogin(
                        helperText = "Enter server URL, username, and API password",
                    ),
                    capabilitiesByTab = emptyMap(),
                ),
                onTokenChanged = {},
                onEmailChanged = {},
                onUsernameChanged = {},
                onPasswordChanged = {},
                onSelectGReaderPreset = {},
                onServerUrlChanged = {},
                onSubmit = {},
                onConfirmReadwiseRotatedToken = {},
                onConfirmReadwiseDifferentAccount = {},
                onBack = {},
            )
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ConnectReadwiseMismatchKompaktPreview() {
    val verified = AccountRecord(
        id = AccountId("pending"),
        provider = ProviderType.READWISE,
        displayLabel = "Token ••••9b1e",
        credentials = AuthCredentials.ReadwiseToken("new_tok", "hash2"),
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(mode = KompaktPreviewMode.OFF, onExitPreview = {}) {
            ConnectSourceScreen(
                state = ConnectSourceUiState(
                    provider = ProviderType.READWISE,
                    targetTab = TabSlot.LATER,
                    reauthAccountId = AccountId("readwise_legacy"),
                    isIdentityLocked = true,
                    readwiseMismatchPrompt = ReadwiseTokenMismatchPrompt(
                        existingAccountId = AccountId("readwise_legacy"),
                        existingDisplayLabel = "Token ••••4f9a",
                        verifiedAccount = verified,
                    ),
                ),
                descriptor = BackendDescriptor(
                    provider = ProviderType.READWISE,
                    displayName = "Readwise",
                    supportedTabs = ProviderType.READWISE.supportedTabs,
                    authSpec = AuthSpec.TokenAuth(
                        helperText = "Get your token at readwise.io/access_token",
                    ),
                    capabilitiesByTab = emptyMap(),
                ),
                onTokenChanged = {},
                onEmailChanged = {},
                onUsernameChanged = {},
                onPasswordChanged = {},
                onSelectGReaderPreset = {},
                onServerUrlChanged = {},
                onSubmit = {},
                onConfirmReadwiseRotatedToken = {},
                onConfirmReadwiseDifferentAccount = {},
                onBack = {},
            )
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ConnectMinifluxKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(mode = KompaktPreviewMode.OFF, onExitPreview = {}) {
            ConnectSourceScreen(
                state = ConnectSourceUiState(
                    provider = ProviderType.MINIFLUX,
                    targetTab = TabSlot.FEED,
                    serverUrl = "https://reader.miniflux.app",
                ),
                descriptor = BackendDescriptor(
                    provider = ProviderType.MINIFLUX,
                    displayName = "Miniflux",
                    supportedTabs = ProviderType.MINIFLUX.supportedTabs,
                    authSpec = AuthSpec.ServerTokenAuth(
                        defaultServerUrl = "https://reader.miniflux.app",
                        serverLabel = "SERVER URL",
                        tokenLabel = "API KEY",
                        helperText = "Create an API key in Miniflux: Settings \u2192 API Keys",
                        allowPasteButton = true,
                    ),
                    capabilitiesByTab = emptyMap(),
                ),
                onTokenChanged = {},
                onEmailChanged = {},
                onUsernameChanged = {},
                onPasswordChanged = {},
                onSelectGReaderPreset = {},
                onServerUrlChanged = {},
                onSubmit = {},
                onConfirmReadwiseRotatedToken = {},
                onConfirmReadwiseDifferentAccount = {},
                onBack = {},
            )
        }
    }
}
