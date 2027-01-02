package com.epod.reader.ui

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.screens.TabConnectOption
import com.epod.reader.ui.screens.buildTabConnectOptions
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TEST_READWISE_LATER_CAPS
import com.epod.reader.testutil.testNormalizedDocument
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.state.AppRoute

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelAccountConnectionTest : ReaderViewModelTestBase() {

    @Test
    fun startupOnHomeAndConnectSource_validatesTokenSavesBindsTabAndSyncs() = runTest(testDispatcher) {
        val accountStore = InMemoryAccountStore.empty()
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "art_1",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "First Essay",
                    author = "Ada",
                    sourceName = "Example",
                    wordCount = 440,
                    htmlContent = "<p>Hello Readwise world.</p>",
                    remoteUpdatedAtMs = DEFAULT_TEST_NOW_MS,
                ),
            ),
        )
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            authHandler = { submission ->
                val raw = (submission as AuthSubmission.Token).rawToken
                if (sanitizeToken(raw) == "good_tok") {
                    AuthVerificationResult.Success(
                        displayLabel = maskReadwiseToken("good_tok"),
                        serverHost = "readwise.io",
                        credentials = AuthCredentials.ReadwiseToken("good_tok", sha256Hex("good_tok")),
                    )
                } else {
                    AuthVerificationResult.Failure("Invalid Readwise access token", isUnauthorized = true)
                }
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        // Direct startup on Home even with 0 configured accounts; volume keys no-op on unconfigured tab
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.hasAnyConfiguredTab)
        assertFalse(harness.viewModel.onVolumeDownPressed())
        assertFalse(harness.viewModel.onVolumeUpPressed())

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            returnToAccounts = false,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)

        // Blank token
        harness.viewModel.accountActions.updateConnectSourceToken("   ")
        harness.viewModel.accountActions.submitConnectSource()
        assertEquals(
            "Enter an access token.",
            harness.viewModel.uiState.value.connectSourceState?.errorMessage,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)

        // Invalid token
        harness.viewModel.accountActions.updateConnectSourceToken("bad_tok")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.errorMessage)
        assertFalse(accountStore.hasAnyConfiguredTab())

        // Valid token with prefix -> sanitized, saved, bound to LATER, navigated Home, synced
        harness.viewModel.accountActions.updateConnectSourceToken("Token good_tok")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()
        assertTrue(accountStore.hasAnyConfiguredTab())
        val boundAccountId = accountStore.bindingFor(TabSlot.LATER)
        assertNotNull(boundAccountId)
        val creds = accountStore.accountFor(boundAccountId!!)?.credentials as AuthCredentials.ReadwiseToken
        assertEquals("good_tok", creds.token)
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertNull(harness.viewModel.uiState.value.connectSourceState)
        assertEquals(1, harness.viewModel.uiState.value.laterArticles.size)
        assertEquals("First Essay", harness.viewModel.uiState.value.laterArticles.first().title)
    }


    @Test
    fun connectSourceReauth_readwiseTokenMismatchPromptsUserAndFeedbinGReaderLockIdentity() = runTest(testDispatcher) {
        val oldReadwise = InMemoryAccountStore.readwiseLegacyRecord(
            token = "old_tok_1234",
            id = AccountId("rw_1"),
            needsReauth = true,
        )
        val feedbinAcc = AccountRecord(
            id = AccountId("fb_1"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "reader@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("reader@example.com", "old_pass"),
            needsReauth = true,
        )
        val greaderAcc = AccountRecord(
            id = AccountId("gr_1"),
            provider = ProviderType.GREADER,
            displayLabel = "alice @ miniflux.example.com",
            serverHost = "miniflux.example.com",
            credentials = AuthCredentials.GReaderAuth(
                preset = GReaderPreset.MINIFLUX,
                serverBaseUrl = "https://miniflux.example.com",
                username = "alice",
                password = "old_api_password",
                authToken = "auth_tok",
            ),
            needsReauth = true,
        )
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(oldReadwise, feedbinAcc, greaderAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to feedbinAcc.id,
                    TabSlot.LATER to oldReadwise.id,
                    TabSlot.BOOKS to oldReadwise.id,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry(
            listOf(
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
                        capabilitiesByTab = mapOf(
                            TabSlot.LATER to laterBackend.capabilities,
                            TabSlot.BOOKS to booksBackend.capabilities,
                        ),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                    authHandler = { submission ->
                        val tok = (submission as AuthSubmission.Token).rawToken
                        AuthVerificationResult.Success(
                            displayLabel = maskReadwiseToken(tok),
                            serverHost = "readwise.io",
                            credentials = AuthCredentials.ReadwiseToken(tok, sha256Hex(tok)),
                        )
                    },
                ),
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.FEEDBIN,
                        displayName = "Feedbin",
                        supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                        authSpec = AuthSpec.BasicAuth("Email", "Password", "help"),
                        capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                ),
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.GREADER,
                        displayName = "Google Reader API",
                        supportedTabs = ProviderType.GREADER.supportedTabs,
                        authSpec = AuthSpec.GReaderLogin(GReaderPreset.entries, "help"),
                        capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                ),
            ),
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        // 1. Re-auth Readwise with a different token shows mismatch prompt
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = oldReadwise.id,
            returnToAccounts = true,
        )
        harness.viewModel.accountActions.updateConnectSourceToken("new_rotated_tok_5678")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()
        val promptState = harness.viewModel.uiState.value.connectSourceState!!
        assertNotNull(promptState.readwiseMismatchPrompt)
        assertEquals(oldReadwise.id, promptState.readwiseMismatchPrompt!!.existingAccountId)
        assertTrue(harness.accountStore.accountFor(oldReadwise.id)!!.needsReauth)

        // Rotated token confirmation keeps existing AccountId and clears needsReauth
        harness.viewModel.accountActions.confirmReadwiseRotatedTokenReauth()
        advanceUntilIdle()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)
        val updatedOld = harness.accountStore.accountFor(oldReadwise.id)!!
        assertFalse(updatedOld.needsReauth)
        val updatedReadwiseCreds = updatedOld.credentials as AuthCredentials.ReadwiseToken
        assertEquals("new_rotated_tok_5678", updatedReadwiseCreds.token)
        assertEquals(sha256Hex("new_rotated_tok_5678"), updatedReadwiseCreds.tokenSha256)

        // Different account confirmation creates a distinct AccountId and rebinds target tab without wiping BOOKS
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = oldReadwise.id,
        )
        harness.viewModel.accountActions.updateConnectSourceToken("second_acct_9999")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)
        harness.viewModel.accountActions.confirmReadwiseDifferentAccountReauth()
        advanceUntilIdle()
        val boundLaterId = harness.accountStore.bindingFor(TabSlot.LATER)!!
        assertTrue(boundLaterId != oldReadwise.id)
        assertEquals(oldReadwise.id, harness.accountStore.bindingFor(TabSlot.BOOKS))
        assertEquals(4, harness.accountStore.stateFlow.value.accounts.size)

        // 2. Feedbin and GReader re-auth pre-fill and lock identity fields
        harness.viewModel.openConnectSource(
            provider = ProviderType.FEEDBIN,
            targetTab = TabSlot.FEED,
            reauthAccountId = feedbinAcc.id,
        )
        val fbConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertTrue(fbConnect.isIdentityLocked)
        assertEquals("reader@example.com", fbConnect.email)
        harness.viewModel.accountActions.updateConnectSourceEmail("hacker@example.com")
        assertEquals("reader@example.com", harness.viewModel.uiState.value.connectSourceState!!.email)

        harness.viewModel.openConnectSource(
            provider = ProviderType.GREADER,
            targetTab = TabSlot.FEED,
            reauthAccountId = greaderAcc.id,
        )
        val grConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertTrue(grConnect.isIdentityLocked)
        assertEquals(GReaderPreset.MINIFLUX, grConnect.gReaderPreset)
        assertEquals("https://miniflux.example.com", grConnect.serverUrl)
        assertEquals("alice", grConnect.username)
        harness.viewModel.accountActions.selectConnectSourceGReaderPreset(GReaderPreset.FRESHRSS)
        harness.viewModel.accountActions.updateConnectSourceServerUrl("https://other.example.com")
        harness.viewModel.accountActions.updateConnectSourceUsername("bob")
        val grAfterLockedEdits = harness.viewModel.uiState.value.connectSourceState!!
        assertEquals(GReaderPreset.MINIFLUX, grAfterLockedEdits.gReaderPreset)
        assertEquals("https://miniflux.example.com", grAfterLockedEdits.serverUrl)
        assertEquals("alice", grAfterLockedEdits.username)
    }


    @Test
    fun accountsScreenHelpers_buildTabConnectOptions_andAccountLifecycleNavigation() = runTest(testDispatcher) {
        val readwiseDescriptor = BackendDescriptor(
            provider = ProviderType.READWISE,
            displayName = "Readwise",
            supportedTabs = ProviderType.READWISE.supportedTabs,
            authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
            capabilitiesByTab = mapOf(
                TabSlot.FEED to TEST_READWISE_FEED_CAPS,
                TabSlot.LATER to TEST_READWISE_LATER_CAPS,
                TabSlot.BOOKS to TEST_READWISE_BOOKS_CAPS,
            ),
        )
        assertEquals(
            listOf("Login to Readwise"),
            buildTabConnectOptions(
                tab = TabSlot.FEED,
                descriptorsForTab = listOf(readwiseDescriptor),
                accounts = emptyList(),
                includeLoginAnother = true,
            ).map { it.label },
        )

        val healthy = InMemoryAccountStore.readwiseLegacyRecord("tok_abcd", AccountId("rw_ok"), needsReauth = false)
        val expired = InMemoryAccountStore.readwiseLegacyRecord("tok_efgh", AccountId("rw_exp"), needsReauth = true)
        val options = buildTabConnectOptions(
            tab = TabSlot.FEED,
            descriptorsForTab = listOf(readwiseDescriptor),
            accounts = listOf(healthy, expired),
            includeLoginAnother = true,
        )
        assertEquals(
            listOf(
                "Use Readwise (${maskReadwiseToken("tok_abcd")})",
                "Re-sign in to Readwise (${maskReadwiseToken("tok_efgh")})",
                "Login to another Readwise account",
            ),
            options.map { it.label },
        )
        assertTrue((options[0] as TabConnectOption.UseAccount).isPrimary.not())

        // Back navigation from ConnectSource returns to Accounts when returnToAccounts = true
        val accountStore = InMemoryAccountStore.singleAccount(healthy, TabSlot.FEED)
        val harness = createHarness(accountStore = accountStore)
        advanceUntilIdle()
        assertEquals("Accounts (1)", harness.viewModel.uiState.value.accountsButtonLabel)

        harness.viewModel.openAccounts()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            returnToAccounts = true,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)

        harness.viewModel.accountActions.useAccountForTab(TabSlot.LATER, healthy.id)
        advanceUntilIdle()
        assertEquals(healthy.id, harness.accountStore.bindingFor(TabSlot.LATER))

        harness.viewModel.accountActions.disconnectTab(TabSlot.LATER)
        advanceUntilIdle()
        assertNull(harness.accountStore.bindingFor(TabSlot.LATER))

        harness.viewModel.accountActions.signOutAccount(healthy.id)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.hasAnyConfiguredTab)
        assertEquals("Accounts", harness.viewModel.uiState.value.accountsButtonLabel)
    }


    @Test
    fun switchingBoundFeedTabToDifferentAccount_clearsSessionSeenIdsAndBumpsScrollResetGeneration() = runTest(testDispatcher) {
        val acc1 = InMemoryAccountStore.readwiseLegacyRecord("tok_feed_1", AccountId("rw_feed_1"))
        val accExisting = InMemoryAccountStore.readwiseLegacyRecord("tok_existing_4", AccountId("rw_existing_4"))
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(acc1, accExisting),
                tabBindings = mapOf(
                    TabSlot.FEED to acc1.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry(
            listOf(
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
                        capabilitiesByTab = mapOf(
                            TabSlot.FEED to feedBackend.capabilities,
                            TabSlot.LATER to laterBackend.capabilities,
                            TabSlot.BOOKS to booksBackend.capabilities,
                        ),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                    authHandler = { submission ->
                        val tok = (submission as AuthSubmission.Token).rawToken
                        AuthVerificationResult.Success(
                            displayLabel = maskReadwiseToken(tok),
                            serverHost = "readwise.io",
                            credentials = AuthCredentials.ReadwiseToken(tok, sha256Hex(tok)),
                        )
                    },
                ),
            ),
        )
        val initialFeedDocs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc1.id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
            initialDocs = initialFeedDocs,
        )
        advanceUntilIdle()

        // Populate sessionSeenIds on FEED
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeNewAccountReplace = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 1. New-account replace on bound FEED tab clears sessionSeenIds and bumps feedUnseenScrollResetGeneration
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.accountActions.updateConnectSourceToken("tok_feed_new_2")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()
        val acc2Id = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(acc2Id != acc1.id)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeNewAccountReplace)

        // Populate sessionSeenIds again under acc2
        val acc2Docs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw2_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc2Id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch 2 Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        harness.documentDao.upsertAll(acc2Docs)
        advanceUntilIdle()
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeReauthSwitch = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 2. confirmReadwiseDifferentAccountReauth on bound FEED tab clears sessionSeenIds and bumps generation
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.FEED,
            reauthAccountId = acc2Id,
        )
        harness.viewModel.accountActions.updateConnectSourceToken("tok_feed_diff_3")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)
        harness.viewModel.accountActions.confirmReadwiseDifferentAccountReauth()
        advanceUntilIdle()
        val acc3Id = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(acc3Id != acc2Id)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeReauthSwitch)

        // Populate sessionSeenIds again under acc3, then switch FEED to matchingExisting accExisting
        val acc3Docs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw3_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc3Id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch 3 Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        harness.documentDao.upsertAll(acc3Docs)
        advanceUntilIdle()
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeMatchingSwitch = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 3. Matching-existing account switch on bound FEED tab clears sessionSeenIds and bumps generation
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.accountActions.updateConnectSourceToken("tok_existing_4")
        harness.viewModel.accountActions.submitConnectSource()
        advanceUntilIdle()
        assertEquals(accExisting.id, harness.accountStore.bindingFor(TabSlot.FEED))
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeMatchingSwitch)
    }


    @Test
    fun connectSource_cancelOrNavigateAwayMidAuth_abortsMutationsAndTracksAuthCommitSeqOnlyOnSuccess() = runTest(testDispatcher) {
        val accOld = InMemoryAccountStore.readwiseLegacyRecord("old_tok", AccountId("rw_old"))
        val accOther = InMemoryAccountStore.readwiseLegacyRecord("other_tok", AccountId("rw_other"))
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(accOld, accOther),
                tabBindings = mapOf(
                    TabSlot.FEED to accOld.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        var authEntered = CompletableDeferred<Unit>()
        var authResultGate = CompletableDeferred<AuthVerificationResult>()
        val registry = FakeBackendRegistry.readwiseOnly(feedBackend, laterBackend, booksBackend) {
            authEntered.complete(Unit)
            authResultGate.await()
        }
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 1. Navigate back mid-suspended authenticate(): cancels auth, keeps old binding, seq stays 0
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED, returnToAccounts = false)
        harness.viewModel.accountActions.updateConnectSourceToken("new_tok_1")
        harness.viewModel.accountActions.submitConnectSource()
        authEntered.await()

        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_1",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("new_tok_1", sha256Hex("new_tok_1")),
            ),
        )
        advanceUntilIdle()
        assertEquals(accOld.id, harness.accountStore.bindingFor(TabSlot.FEED))
        assertEquals(2, harness.accountStore.stateFlow.value.accounts.size)
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 2. Switching via useAccountForTab mid-auth cancels in-flight auth and bumps sessionId
        authEntered = CompletableDeferred()
        authResultGate = CompletableDeferred()
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.LATER, returnToAccounts = true)
        harness.viewModel.accountActions.updateConnectSourceToken("new_tok_2")
        harness.viewModel.accountActions.submitConnectSource()
        authEntered.await()

        harness.viewModel.accountActions.useAccountForTab(TabSlot.LATER, accOther.id)
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_2",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("new_tok_2", sha256Hex("new_tok_2")),
            ),
        )
        advanceUntilIdle()
        assertEquals(accOther.id, harness.accountStore.bindingFor(TabSlot.LATER))
        assertEquals(2, harness.accountStore.stateFlow.value.accounts.size)
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 3. Re-opening ConnectSource mid-auth cancels old request and ignores stale result
        authEntered = CompletableDeferred()
        val staleGate = CompletableDeferred<AuthVerificationResult>()
        authResultGate = staleGate
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.BOOKS)
        harness.viewModel.accountActions.updateConnectSourceToken("stale_tok")
        harness.viewModel.accountActions.submitConnectSource()
        authEntered.await()

        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.BOOKS)
        staleGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••stale",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("stale_tok", sha256Hex("stale_tok")),
            ),
        )
        advanceUntilIdle()
        assertNull(harness.accountStore.bindingFor(TabSlot.BOOKS))
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 4. Failed auth leaves connectSourceAuthCommitSeq unchanged; successful auth increments it to 1L
        authResultGate = CompletableDeferred()
        harness.viewModel.accountActions.updateConnectSourceToken("bad_tok")
        harness.viewModel.accountActions.submitConnectSource()
        authResultGate.complete(AuthVerificationResult.Failure("Unauthorized", isUnauthorized = true))
        advanceUntilIdle()
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        authResultGate = CompletableDeferred()
        harness.viewModel.accountActions.updateConnectSourceToken("good_books_tok")
        harness.viewModel.accountActions.submitConnectSource()
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••_tok",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("good_books_tok", sha256Hex("good_books_tok")),
            ),
        )
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(1L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)
        assertNotNull(harness.accountStore.bindingFor(TabSlot.BOOKS))

        // 5. confirmReadwiseDifferentAccountReauth's post-commit syncTab runs independently of connectSourceJob
        //    so opening ConnectSource on another tab right after commit does not cancel FEED initial sync
        val syncEntered = CompletableDeferred<Unit>()
        val syncGate = CompletableDeferred<Unit>()
        feedBackend.feedDocs = listOf(
            testNormalizedDocument(
                remoteId = "post_diff_reauth_doc",
                title = "Post Reauth Sync Doc",
                location = NormalizedArticleLocation.FEED,
                publishedAtMs = DEFAULT_TEST_NOW_MS - 60_000L,
            ),
        )
        feedBackend.onSyncFeedHook = { _, _, _, _ ->
            syncEntered.complete(Unit)
            syncGate.await()
        }
        authResultGate = CompletableDeferred()
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.FEED,
            reauthAccountId = accOld.id,
            returnToAccounts = true,
        )
        harness.viewModel.accountActions.updateConnectSourceToken("different_feed_tok_5")
        harness.viewModel.accountActions.submitConnectSource()
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_5",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("different_feed_tok_5", sha256Hex("different_feed_tok_5")),
            ),
        )
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)

        harness.viewModel.accountActions.confirmReadwiseDifferentAccountReauth()
        syncEntered.await()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)
        assertEquals(2L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // Immediately navigate into another ConnectSource flow (calls cancelActiveConnectSourceSession)
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.LATER)
        syncGate.complete(Unit)
        advanceUntilIdle()

        val switchedFeedAccId = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(switchedFeedAccId != accOld.id)
        val expectedLocalId = com.epod.reader.backends.model.buildLocalDocId(
            harness.accountStore.accountFor(switchedFeedAccId)!!,
            "post_diff_reauth_doc",
        )
        assertNotNull(
            "Initial syncTab for switched FEED account must not be cancelled by subsequent navigation",
            harness.documentDao.getById(expectedLocalId),
        )
    }


    @Test
    fun concurrentSignOutAndUseAccountForTab_serializesCleanlyWithoutUncaughtErrorOrBindingRemovedAccount() = runTest(testDispatcher) {
        val feedbinAcc = AccountRecord(
            id = AccountId("fb_race"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "race@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("race@example.com", "pw"),
        )
        val rwAcc = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single()
        val store = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc, feedbinAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to rwAcc.id,
                    TabSlot.LATER to rwAcc.id,
                    TabSlot.BOOKS to rwAcc.id,
                ),
            ),
        )
        val harness = createHarness(accountStore = store)
        advanceUntilIdle()

        // Launch signOutAccount(feedbinAcc) and useAccountForTab(FEED, feedbinAcc) back-to-back without yielding
        harness.viewModel.accountActions.signOutAccount(feedbinAcc.id)
        harness.viewModel.accountActions.useAccountForTab(TabSlot.FEED, feedbinAcc.id)
        advanceUntilIdle()

        assertNull("Signed-out account must stay removed", store.accountFor(feedbinAcc.id))
        assertEquals(
            "FEED must remain bound to existing healthy Readwise account, not removed Feedbin account",
            rwAcc.id,
            store.bindingFor(TabSlot.FEED),
        )
    }


    @Test
    fun concurrentSignOutDuringReauth_doesNotResurrectRemovedAccount() = runTest(testDispatcher) {
        val rwAcc = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single().copy(needsReauth = true)
        val authStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseAuth = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to rwAcc.id,
                    TabSlot.LATER to rwAcc.id,
                    TabSlot.BOOKS to rwAcc.id,
                ),
            ),
        )
        val registry = FakeBackendRegistry.readwiseOnly(
            feedBackend = FakeFeedBackend(),
            laterBackend = FakeLaterBackend(),
            booksBackend = FakeBooksBackend(),
            authHandler = {
                authStarted.complete(Unit)
                releaseAuth.await()
                AuthVerificationResult.Success(
                    displayLabel = "Token ••••fresh",
                    serverHost = "readwise.io",
                    credentials = rwAcc.credentials,
                )
            },
        )
        val harness = createHarness(
            accountStore = store,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = rwAcc.id,
            returnToAccounts = true,
        )
        harness.viewModel.accountActions.updateConnectSourceToken("fresh_tok_12345")
        harness.viewModel.accountActions.submitConnectSource()
        testScheduler.runCurrent()
        assertTrue(authStarted.isCompleted)

        // Sign out account while reauth network verification is in flight
        harness.viewModel.accountActions.signOutAccount(rwAcc.id)
        releaseAuth.complete(Unit)
        advanceUntilIdle()

        assertNull("Re-auth commit must NEVER resurrect an account removed by signOutAccount", store.accountFor(rwAcc.id))
        assertNull(store.bindingFor(TabSlot.LATER))
    }

}
