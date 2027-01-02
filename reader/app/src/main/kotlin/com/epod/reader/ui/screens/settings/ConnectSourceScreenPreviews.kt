package com.epod.reader.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.ui.state.ConnectSourceUiState
import com.epod.reader.ui.state.ReadwiseTokenMismatchPrompt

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
