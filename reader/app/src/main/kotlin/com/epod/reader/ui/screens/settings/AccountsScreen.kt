package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.eInkPickerAnchor
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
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

internal sealed interface TabConnectOption {
    val key: String
    val label: String

    data class UseAccount(
        override val key: String,
        override val label: String,
        val account: AccountRecord,
        val isPrimary: Boolean,
    ) : TabConnectOption

    data class ReauthAccount(
        override val key: String,
        override val label: String,
        val account: AccountRecord,
    ) : TabConnectOption

    data class LoginNew(
        override val key: String,
        override val label: String,
        val provider: ProviderType,
    ) : TabConnectOption
}

internal fun buildTabConnectOptions(
    tab: TabSlot,
    descriptorsForTab: List<BackendDescriptor>,
    accounts: List<AccountRecord>,
    includeLoginAnother: Boolean,
): List<TabConnectOption> {
    val options = ArrayList<TabConnectOption>()
    val soleDescriptor = descriptorsForTab.size == 1

    for (descriptor in descriptorsForTab) {
        val providerAccounts = accounts.filter {
            it.provider == descriptor.provider && tab in it.provider.supportedTabs
        }
        val healthy = providerAccounts.filter { !it.needsReauth }
        val expired = providerAccounts.filter { it.needsReauth }
        val showLabelOnExisting = includeLoginAnother || providerAccounts.size > 1

        for ((index, acc) in healthy.withIndex()) {
            val label = if (showLabelOnExisting) {
                "Use ${descriptor.displayName} (${acc.displayLabel})"
            } else {
                "Use ${descriptor.displayName}"
            }
            options.add(
                TabConnectOption.UseAccount(
                    key = "use_${acc.id.value}",
                    label = label,
                    account = acc,
                    isPrimary = soleDescriptor && index == 0 && expired.isEmpty(),
                ),
            )
        }

        for (acc in expired) {
            val label = if (showLabelOnExisting) {
                "Re-sign in to ${descriptor.displayName} (${acc.displayLabel})"
            } else {
                "Re-sign in to ${descriptor.displayName}"
            }
            options.add(
                TabConnectOption.ReauthAccount(
                    key = "reauth_${acc.id.value}",
                    label = label,
                    account = acc,
                ),
            )
        }

        if (includeLoginAnother) {
            val loginLabel = if (providerAccounts.isEmpty()) {
                "Login to ${descriptor.displayName}"
            } else {
                "Login to another ${descriptor.displayName} account"
            }
            options.add(
                TabConnectOption.LoginNew(
                    key = "login_${descriptor.provider.id}",
                    label = loginLabel,
                    provider = descriptor.provider,
                ),
            )
        } else if (healthy.isEmpty()) {
            options.add(
                TabConnectOption.LoginNew(
                    key = "login_${descriptor.provider.id}",
                    label = "Login to ${descriptor.displayName}",
                    provider = descriptor.provider,
                ),
            )
        }
    }
    return options
}

@Composable
fun AccountsScreen(
    accountSnapshot: AccountStoreSnapshot,
    tabStatusBySlot: Map<TabSlot, TabSyncStatus>,
    pendingOutboxCountByTab: Map<TabSlot, Int>,
    allDescriptors: List<BackendDescriptor>,
    onUseAccountForTab: (TabSlot, AccountId) -> Unit,
    onConnectSource: (
        provider: ProviderType,
        targetTab: TabSlot?,
        reauthAccountId: AccountId?,
        returnToAccounts: Boolean,
    ) -> Unit,
    onDisconnectTab: (TabSlot) -> Unit,
    onSignOutAccount: (AccountId) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pickerState = rememberEInkPickerState()
    var confirmDisconnectTab by remember { mutableStateOf<TabSlot?>(null) }
    var confirmSignOutAccountId by remember { mutableStateOf<AccountId?>(null) }
    val accountsById = remember(accountSnapshot.accounts) {
        accountSnapshot.accounts.associateBy { it.id }
    }

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            val screenPadding = rememberResponsiveScreenPadding(
                viewportWidthDp = maxWidth,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                baseRowPaddingDp = 14.dp,
            )

            Column(modifier = Modifier.fillMaxSize()) {
                EInkTopBar(
                    horizontalPadding = screenPadding.topBarHorizontalDp,
                    leftContent = {
                        EInkBackButton(
                            label = "Accounts",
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
                            .padding(horizontal = screenPadding.rowHorizontalDp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        EInkSettingSection(title = "TABS", labelGap = 6.dp) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                for (tab in TabSlot.entries) {
                                    val boundId = accountSnapshot.tabBindings[tab]
                                    val boundAccount = boundId?.let(accountsById::get)
                                    val tabStatus = tabStatusBySlot[tab]
                                    val tabNeedsReauth =
                                        boundAccount?.needsReauth == true || tabStatus?.needsReauth == true
                                    val tabDescriptors = allDescriptors.filter { tab in it.supportedTabs }

                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                BasicText(
                                                    text = tab.label,
                                                    style = EInkTypography.button.copy(
                                                        color = colors.ink,
                                                        fontWeight = FontWeight.Bold,
                                                    ),
                                                    maxLines = 1,
                                                )
                                                val subtitle = if (boundAccount != null) {
                                                    "${boundAccount.provider.displayName} \u00B7 ${boundAccount.displayLabel}"
                                                } else {
                                                    "Not connected"
                                                }
                                                BasicText(
                                                    text = subtitle,
                                                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (boundAccount != null && tabNeedsReauth) {
                                                    BasicText(
                                                        text = "Expired \u2014 re-sign in",
                                                        style = EInkTypography.caption.copy(color = colors.danger),
                                                        maxLines = 1,
                                                    )
                                                }
                                            }
                                            if (boundAccount != null) {
                                                EInkButton(
                                                    text = "Disconnect",
                                                    onClick = {
                                                        confirmSignOutAccountId = null
                                                        confirmDisconnectTab = if (confirmDisconnectTab == tab) null else tab
                                                    },
                                                    tone = EInkButtonTone.DESTRUCTIVE,
                                                    minHeight = 32.dp,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                )
                                            } else if (tabDescriptors.isNotEmpty()) {
                                                val connectPickerId = "connect_tab_${tab.name}"
                                                EInkButton(
                                                    text = "Connect",
                                                    onClick = {
                                                        confirmDisconnectTab = null
                                                        confirmSignOutAccountId = null
                                                        val options = buildTabConnectOptions(
                                                            tab = tab,
                                                            descriptorsForTab = tabDescriptors,
                                                            accounts = accountSnapshot.accounts,
                                                            includeLoginAnother = true,
                                                        )
                                                        pickerState.toggle(
                                                            EInkActivePicker(
                                                                id = connectPickerId,
                                                                title = "Connect ${tab.label}",
                                                                items = options.map { option ->
                                                                    EInkPickerItem(
                                                                        key = option.key,
                                                                        label = option.label,
                                                                    )
                                                                },
                                                                selectedIndex = -1,
                                                                columns = 1,
                                                                pageSize = options.size.coerceIn(1, 5),
                                                                minWidthDp = 240f,
                                                                onSelectIndex = { idx ->
                                                                    when (val chosen = options.getOrNull(idx)) {
                                                                        is TabConnectOption.UseAccount ->
                                                                            onUseAccountForTab(tab, chosen.account.id)
                                                                        is TabConnectOption.ReauthAccount ->
                                                                            onConnectSource(
                                                                                chosen.account.provider,
                                                                                tab,
                                                                                chosen.account.id,
                                                                                true,
                                                                            )
                                                                        is TabConnectOption.LoginNew ->
                                                                            onConnectSource(
                                                                                chosen.provider,
                                                                                tab,
                                                                                null,
                                                                                true,
                                                                            )
                                                                        null -> Unit
                                                                    }
                                                                },
                                                            ),
                                                        )
                                                    },
                                                    minHeight = 32.dp,
                                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                    modifier = Modifier.eInkPickerAnchor(connectPickerId),
                                                )
                                            }
                                        }

                                        if (confirmDisconnectTab == tab && boundAccount != null) {
                                            val pendingCount = pendingOutboxCountByTab[tab] ?: 0
                                            val prompt = if (pendingCount > 0) {
                                                "Disconnect ${tab.label}? $pendingCount unsynced item(s) will be discarded."
                                            } else {
                                                "Disconnect ${tab.label}?"
                                            }
                                            DestructiveConfirmRow(
                                                prompt = prompt,
                                                onConfirm = {
                                                    confirmDisconnectTab = null
                                                    onDisconnectTab(tab)
                                                },
                                                onCancel = { confirmDisconnectTab = null },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        EInkDivider(thickness = 1.dp)

                        EInkSettingSection(title = "SIGNED-IN ACCOUNTS", labelGap = 6.dp) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (accountSnapshot.accounts.isEmpty()) {
                                    BasicText(
                                        text = "No accounts signed in.",
                                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                    )
                                } else {
                                    for (account in accountSnapshot.accounts) {
                                        val boundTabs = TabSlot.entries.filter {
                                            accountSnapshot.tabBindings[it] == account.id
                                        }
                                        val gReaderPresetLabel =
                                            (account.credentials as? AuthCredentials.GReaderAuth)?.preset?.label
                                        val minifluxHost = (account.credentials as? AuthCredentials.MinifluxAuth)
                                            ?.let { account.serverHost?.takeIf(String::isNotBlank) }
                                        val primaryTitle = when {
                                            gReaderPresetLabel != null ->
                                                "${account.provider.displayName} \u00B7 $gReaderPresetLabel"
                                            minifluxHost != null ->
                                                "${account.provider.displayName} \u00B7 $minifluxHost"
                                            else -> account.provider.displayName
                                        }
                                        val usageLabel = if (boundTabs.isEmpty()) {
                                            "Not bound to any tab"
                                        } else {
                                            "Used by: ${boundTabs.joinToString(", ") { it.label }}"
                                        }

                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .border(
                                                    width = style.subtleBorderWidth,
                                                    color = colors.border,
                                                    shape = EInkButtonShape,
                                                )
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            BasicText(
                                                text = primaryTitle,
                                                style = EInkTypography.button.copy(
                                                    color = colors.ink,
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            BasicText(
                                                text = "${account.displayLabel} \u00B7 $usageLabel",
                                                style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (account.needsReauth) {
                                                BasicText(
                                                    text = "Needs sign-in",
                                                    style = EInkTypography.caption.copy(color = colors.danger),
                                                    maxLines = 1,
                                                )
                                            }

                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                if (account.needsReauth) {
                                                    EInkButton(
                                                        text = "Re-sign in",
                                                        onClick = {
                                                            onConnectSource(
                                                                account.provider,
                                                                boundTabs.firstOrNull(),
                                                                account.id,
                                                                true,
                                                            )
                                                        },
                                                        filled = true,
                                                        minHeight = 32.dp,
                                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                    )
                                                }
                                                EInkButton(
                                                    text = "Sign Out",
                                                    onClick = {
                                                        confirmDisconnectTab = null
                                                        confirmSignOutAccountId =
                                                            if (confirmSignOutAccountId == account.id) null else account.id
                                                    },
                                                    tone = EInkButtonTone.DESTRUCTIVE,
                                                    minHeight = 32.dp,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                )
                                            }

                                            if (confirmSignOutAccountId == account.id) {
                                                val totalPending = boundTabs.sumOf { pendingOutboxCountByTab[it] ?: 0 }
                                                val prompt = if (totalPending > 0) {
                                                    "Sign out ${account.displayLabel}? $totalPending unsynced item(s) will be discarded."
                                                } else {
                                                    "Sign out ${account.displayLabel}?"
                                                }
                                                DestructiveConfirmRow(
                                                    prompt = prompt,
                                                    onConfirm = {
                                                        confirmSignOutAccountId = null
                                                        onSignOutAccount(account.id)
                                                    },
                                                    onCancel = { confirmSignOutAccountId = null },
                                                )
                                            }
                                        }
                                    }
                                }

                                if (allDescriptors.isNotEmpty()) {
                                    EInkButton(
                                        text = "Add Account",
                                        onClick = {
                                            confirmDisconnectTab = null
                                            confirmSignOutAccountId = null
                                            pickerState.toggle(
                                                EInkActivePicker(
                                                    id = "add_account",
                                                    title = "Add Account",
                                                    items = allDescriptors.map { desc ->
                                                        EInkPickerItem(
                                                            key = desc.provider.id,
                                                            label = desc.displayName,
                                                        )
                                                    },
                                                    selectedIndex = -1,
                                                    columns = 1,
                                                    pageSize = allDescriptors.size.coerceIn(1, 5),
                                                    minWidthDp = 240f,
                                                    onSelectIndex = { idx ->
                                                        allDescriptors.getOrNull(idx)?.let { chosen ->
                                                            onConnectSource(chosen.provider, null, null, true)
                                                        }
                                                    },
                                                ),
                                            )
                                        },
                                        filled = false,
                                        minHeight = 38.dp,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .eInkPickerAnchor("add_account"),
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
private fun DestructiveConfirmRow(
    prompt: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = EInkTheme.colors
    val buttonPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    val buttonTextStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(
            text = prompt,
            style = EInkTypography.caption.copy(color = colors.ink),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            EInkButton(
                text = "Yes",
                onClick = onConfirm,
                filled = true,
                tone = EInkButtonTone.DESTRUCTIVE,
                minHeight = 32.dp,
                contentPadding = buttonPadding,
                textStyle = buttonTextStyle,
                modifier = Modifier.defaultMinSize(minWidth = 52.dp),
            )
            EInkButton(
                text = "No",
                onClick = onCancel,
                filled = false,
                minHeight = 32.dp,
                contentPadding = buttonPadding,
                textStyle = buttonTextStyle,
                modifier = Modifier.defaultMinSize(minWidth = 52.dp),
            )
        }
    }
}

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
