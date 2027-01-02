package com.epod.reader.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.sync.TabSyncStatus

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun AccountsKompaktPreview() {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
        needsReauth = true,
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(mode = KompaktPreviewMode.OFF, onExitPreview = {}) {
            AccountsScreen(
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(rwAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to null,
                        TabSlot.LATER to rwAcc.id,
                        TabSlot.BOOKS to rwAcc.id,
                    ),
                ),
                tabStatusBySlot = mapOf(
                    TabSlot.LATER to TabSyncStatus(
                        tab = TabSlot.LATER,
                        providerDisplayName = "Readwise",
                        needsReauth = true,
                    ),
                ),
                pendingOutboxCountByTab = mapOf(TabSlot.LATER to 2),
                allDescriptors = listOf(
                    BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth(helperText = "readwise.io/access_token"),
                        capabilitiesByTab = emptyMap(),
                    ),
                ),
                onUseAccountForTab = { _, _ -> },
                onConnectSource = { _, _, _, _ -> },
                onDisconnectTab = {},
                onSignOutAccount = {},
                onBack = {},
            )
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun AccountsMinifluxKompaktPreview() {
    val mfAcc = AccountRecord(
        id = AccountId("miniflux_1"),
        provider = ProviderType.MINIFLUX,
        displayLabel = "alice",
        serverHost = "reader.miniflux.app",
        credentials = AuthCredentials.MinifluxAuth(
            serverBaseUrl = "https://reader.miniflux.app",
            username = "alice",
            apiToken = "mf_tok",
        ),
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(mode = KompaktPreviewMode.OFF, onExitPreview = {}) {
            AccountsScreen(
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(mfAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to mfAcc.id,
                        TabSlot.LATER to null,
                        TabSlot.BOOKS to null,
                    ),
                ),
                tabStatusBySlot = emptyMap(),
                pendingOutboxCountByTab = emptyMap(),
                allDescriptors = listOf(
                    BackendDescriptor(
                        provider = ProviderType.MINIFLUX,
                        displayName = "Miniflux",
                        supportedTabs = ProviderType.MINIFLUX.supportedTabs,
                        authSpec = AuthSpec.ServerTokenAuth(
                            defaultServerUrl = "https://reader.miniflux.app",
                            helperText = "Settings \u2192 API Keys",
                        ),
                        capabilitiesByTab = emptyMap(),
                    ),
                ),
                onUseAccountForTab = { _, _ -> },
                onConnectSource = { _, _, _, _ -> },
                onDisconnectTab = {},
                onSignOutAccount = {},
                onBack = {},
            )
        }
    }
}
