package com.epod.reader.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.TabSyncStatus
import com.epod.reader.ui.screens.AccountsScreen
import com.epod.reader.ui.screens.ConnectSourceScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderAccountsUiTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    private val readwiseDescriptor = BackendDescriptor(
        provider = ProviderType.READWISE,
        displayName = "Readwise",
        supportedTabs = ProviderType.READWISE.supportedTabs,
        authSpec = AuthSpec.TokenAuth(helperText = "Get your token at readwise.io/access_token"),
        capabilitiesByTab = emptyMap(),
    )

    private val feedbinDescriptor = BackendDescriptor(
        provider = ProviderType.FEEDBIN,
        displayName = "Feedbin",
        supportedTabs = ProviderType.FEEDBIN.supportedTabs,
        authSpec = AuthSpec.BasicAuth(helperText = "Authenticates via HTTPS with api.feedbin.com"),
        capabilitiesByTab = emptyMap(),
    )

    private val gReaderDescriptor = BackendDescriptor(
        provider = ProviderType.GREADER,
        displayName = "Google Reader",
        supportedTabs = setOf(TabSlot.FEED),
        authSpec = AuthSpec.GReaderLogin(helperText = "Enter server URL, username, and API password"),
        capabilitiesByTab = emptyMap(),
    )

    @Test
    fun `AccountsScreen confirms disconnect and sign out in two steps and binds tabs via picker`() {
        val rwAccount = AccountRecord(
            id = AccountId("rw_1"),
            provider = ProviderType.READWISE,
            displayLabel = "Token ••••4f9a",
            credentials = AuthCredentials.ReadwiseToken("tok_rw", "hash_rw"),
        )
        val fbAccount = AccountRecord(
            id = AccountId("fb_1"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "reader@example.com",
            credentials = AuthCredentials.FeedbinBasic("reader@example.com", "pw"),
        )

        val disconnectedTabs = mutableListOf<TabSlot>()
        val signedOutAccounts = mutableListOf<AccountId>()
        val boundSelections = mutableListOf<Pair<TabSlot, AccountId>>()
        val connectCalls = mutableListOf<Pair<ProviderType, TabSlot?>>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                AccountsScreen(
                    accountSnapshot = AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(rwAccount, fbAccount),
                        tabBindings = mapOf(
                            TabSlot.FEED to null,
                            TabSlot.LATER to rwAccount.id,
                            TabSlot.BOOKS to rwAccount.id,
                        ),
                    ),
                    tabStatusBySlot = mapOf(
                        TabSlot.LATER to TabSyncStatus(
                            tab = TabSlot.LATER,
                            providerDisplayName = "Readwise",
                        ),
                    ),
                    pendingOutboxCountByTab = mapOf(TabSlot.LATER to 2),
                    allDescriptors = listOf(readwiseDescriptor, feedbinDescriptor, gReaderDescriptor),
                    onUseAccountForTab = { tab, id -> boundSelections += tab to id },
                    onConnectSource = { provider, tab, _, _ -> connectCalls += provider to tab },
                    onDisconnectTab = { disconnectedTabs += it },
                    onSignOutAccount = { signedOutAccounts += it },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        // First Disconnect (Saved) shows 2-step confirmation with pending outbox count; "No" cancels safely
        composeRule.onAllNodesWithText("Disconnect")[0].performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Disconnect Saved? 2 unsynced item(s) will be discarded.").assertIsDisplayed()
        composeRule.onNodeWithText("No").performClick()
        composeRule.waitForIdle()
        assertTrue(disconnectedTabs.isEmpty())

        // Re-tap Disconnect and confirm with "Yes"
        composeRule.onAllNodesWithText("Disconnect")[0].performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Yes").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(TabSlot.LATER), disconnectedTabs)

        // Two-step Sign Out confirmation for Feedbin (2nd card)
        composeRule.onAllNodesWithText("Sign Out")[1].performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sign out reader@example.com?").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("No").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(signedOutAccounts.isEmpty())

        composeRule.onAllNodesWithText("Sign Out")[1].performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Yes").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(fbAccount.id), signedOutAccounts)

        // Slot-binding picker on Feed ("Connect") binds existing Readwise account
        composeRule.onNodeWithText("Connect").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Use Readwise (Token ••••4f9a)").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(TabSlot.FEED to rwAccount.id), boundSelections)

        // Slot-binding picker can also launch a new login flow
        composeRule.onNodeWithText("Connect").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Login to another Feedbin account").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(ProviderType.FEEDBIN to TabSlot.FEED), connectCalls)
    }

    @Test
    fun `ConnectSourceScreen updates GReader preset server URL and handles Readwise token, error, and mismatch prompt`() {
        var screenState by mutableStateOf(
            ConnectSourceUiState(
                provider = ProviderType.GREADER,
                targetTab = TabSlot.FEED,
                gReaderPreset = GReaderPreset.FRESHRSS,
                serverUrl = "",
            ),
        )
        var descriptor by mutableStateOf(gReaderDescriptor)
        var rotatedConfirmed = 0
        var differentConfirmed = 0
        var lastToken = ""
        val serverUrls = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                ConnectSourceScreen(
                    state = screenState,
                    descriptor = descriptor,
                    onTokenChanged = {
                        lastToken = it
                        screenState = screenState.copy(token = it, errorMessage = null)
                    },
                    onEmailChanged = {},
                    onUsernameChanged = {},
                    onPasswordChanged = {},
                    onSelectGReaderPreset = { preset ->
                        val nextUrl = preset.defaultBaseUrl.orEmpty()
                        serverUrls += nextUrl
                        screenState = screenState.copy(gReaderPreset = preset, serverUrl = nextUrl)
                    },
                    onServerUrlChanged = {
                        serverUrls += it
                        screenState = screenState.copy(serverUrl = it)
                    },
                    onSubmit = {},
                    onConfirmReadwiseRotatedToken = { rotatedConfirmed++ },
                    onConfirmReadwiseDifferentAccount = { differentConfirmed++ },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        // FreshRSS shows SERVER URL input
        composeRule.onNodeWithContentDescription("Server URL").assertIsDisplayed()
        // Open preset picker and choose BazQux -> auto-fills BazQux base URL and hides custom SERVER URL field
        composeRule.onNodeWithContentDescription("Service: FreshRSS").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("BazQux").performClick()
        composeRule.waitForIdle()
        assertEquals(GReaderPreset.BAZQUX, screenState.gReaderPreset)
        assertEquals(GReaderPreset.BAZQUX.defaultBaseUrl, screenState.serverUrl)
        assertTrue(serverUrls.contains(GReaderPreset.BAZQUX.defaultBaseUrl))
        composeRule.onAllNodesWithText("SERVER URL").let { assertTrue(it.fetchSemanticsNodes().isEmpty()) }

        // Switch to Readwise token flow: token input, inline error banner, and mismatch prompt
        descriptor = readwiseDescriptor
        screenState = ConnectSourceUiState(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            errorMessage = "Invalid token",
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Invalid token").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Readwise ACCESS TOKEN").performTextInput("rw_abc123")
        composeRule.waitForIdle()
        assertEquals("rw_abc123", lastToken)

        val verified = AccountRecord(
            id = AccountId("pending"),
            provider = ProviderType.READWISE,
            displayLabel = "Token ••••c123",
            credentials = AuthCredentials.ReadwiseToken("rw_abc123", "hash_new"),
        )
        screenState = screenState.copy(
            reauthAccountId = AccountId("rw_1"),
            isIdentityLocked = true,
            readwiseMismatchPrompt = ReadwiseTokenMismatchPrompt(
                existingAccountId = AccountId("rw_1"),
                existingDisplayLabel = "Token ••••4f9a",
                verifiedAccount = verified,
            ),
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Same Account (Rotated Token)").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Different Account (Start Fresh)").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, rotatedConfirmed)
        assertEquals(1, differentConfirmed)
    }
}
