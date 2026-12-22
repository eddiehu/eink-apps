package com.epod.reader.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.epod.eink.test.createKompaktComposeRule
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderAccountsUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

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

    private val minifluxDescriptor = BackendDescriptor(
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

    @Test
    fun `ConnectSourceScreen renders Miniflux ServerTokenAuth form, locks server URL on reauth, and hides GReader Miniflux preset for new logins`() {
        var screenState by mutableStateOf(
            ConnectSourceUiState(
                provider = ProviderType.MINIFLUX,
                targetTab = TabSlot.FEED,
                serverUrl = "https://reader.miniflux.app",
            ),
        )
        var descriptor by mutableStateOf(minifluxDescriptor)
        var submitted = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                ConnectSourceScreen(
                    state = screenState,
                    descriptor = descriptor,
                    onTokenChanged = { screenState = screenState.copy(token = it) },
                    onEmailChanged = {},
                    onUsernameChanged = {},
                    onPasswordChanged = {},
                    onSelectGReaderPreset = { preset ->
                        screenState = screenState.copy(gReaderPreset = preset)
                    },
                    onServerUrlChanged = { screenState = screenState.copy(serverUrl = it) },
                    onSubmit = { submitted++ },
                    onConfirmReadwiseRotatedToken = {},
                    onConfirmReadwiseDifferentAccount = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Miniflux form shows editable SERVER URL, API KEY (password row), Paste buttons, and helper text
        composeRule.onNodeWithText("SERVER URL").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Server URL").assertIsDisplayed()
        composeRule.onNodeWithText("API KEY").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Miniflux API KEY").performTextInput("mf_key_999")
        composeRule.waitForIdle()
        assertEquals("mf_key_999", screenState.token)
        composeRule.onNodeWithContentDescription("Paste server URL from clipboard").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Paste Miniflux API key from clipboard").assertIsDisplayed()
        composeRule.onNodeWithText("Create an API key in Miniflux: Settings \u2192 API Keys").assertIsDisplayed()
        composeRule.onNodeWithText("Sign In").performClick()
        composeRule.waitForIdle()
        assertEquals(1, submitted)

        // Re-auth locks SERVER URL in LockedIdentityValueBox (no editable Server URL input)
        screenState = ConnectSourceUiState(
            provider = ProviderType.MINIFLUX,
            targetTab = TabSlot.FEED,
            reauthAccountId = AccountId("mf_1"),
            isIdentityLocked = true,
            serverUrl = "https://rss.example.com",
        )
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Paste server URL from clipboard").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("https://rss.example.com").assertIsDisplayed()
        composeRule.onNodeWithText("Re-sign In").assertIsDisplayed()

        // GReader preset picker hides GReaderPreset.MINIFLUX for new GReader logins
        descriptor = gReaderDescriptor
        screenState = ConnectSourceUiState(
            provider = ProviderType.GREADER,
            targetTab = TabSlot.FEED,
            gReaderPreset = GReaderPreset.FRESHRSS,
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Service: FreshRSS").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Miniflux").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `AccountsScreen displays Miniflux in Feed provider list and connected account rows`() {
        val mfAccount = AccountRecord(
            id = AccountId("mf_1"),
            provider = ProviderType.MINIFLUX,
            displayLabel = "alice",
            serverHost = "reader.miniflux.app",
            credentials = AuthCredentials.MinifluxAuth(
                serverBaseUrl = "https://reader.miniflux.app",
                username = "alice",
                apiToken = "mf_tok",
            ),
        )
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                AccountsScreen(
                    accountSnapshot = AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(mfAccount),
                        tabBindings = mapOf(
                            TabSlot.FEED to null,
                            TabSlot.LATER to null,
                            TabSlot.BOOKS to null,
                        ),
                    ),
                    tabStatusBySlot = emptyMap(),
                    pendingOutboxCountByTab = emptyMap(),
                    allDescriptors = listOf(readwiseDescriptor, feedbinDescriptor, gReaderDescriptor, minifluxDescriptor),
                    onUseAccountForTab = { _, _ -> },
                    onConnectSource = { _, _, _, _ -> },
                    onDisconnectTab = {},
                    onSignOutAccount = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Miniflux \u00B7 reader.miniflux.app").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("alice \u00B7 Not bound to any tab").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("Connect")[0].performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Login to another Miniflux account").assertIsDisplayed()
    }

    @Test
    fun `ConnectSourceScreen renders locked Miniflux GReader reauth form with helper text`() {
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                ConnectSourceScreen(
                    state = ConnectSourceUiState(
                        provider = ProviderType.GREADER,
                        targetTab = TabSlot.FEED,
                        reauthAccountId = AccountId("gr_mf_1"),
                        isIdentityLocked = true,
                        gReaderPreset = GReaderPreset.MINIFLUX,
                        serverUrl = "https://miniflux.example.com",
                        username = "alice",
                    ),
                    descriptor = gReaderDescriptor,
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
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Miniflux").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("https://miniflux.example.com").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("alice").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Enter Miniflux base URL and Google Reader API password")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Re-sign In").performScrollTo().assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Paste server URL from clipboard").fetchSemanticsNodes().isEmpty(),
        )
    }
}
