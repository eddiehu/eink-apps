package com.epod.reader.ui

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.testMinifluxAccount
import com.epod.reader.testutil.testMinifluxDescriptor
import com.epod.reader.testutil.testMinifluxFeedCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelMinifluxTest : ReaderViewModelTestBase() {

    private fun createMinifluxFeedDoc(
        account: AccountRecord,
        remoteId: String,
        feedId: String? = "42",
        sourceName: String = "Lobsters",
        isFullTextFetched: Boolean = false,
        htmlFileName: String = "article_$remoteId.html",
        htmlBody: String = "<p>Saved excerpt for $remoteId</p>",
    ): ReaderDocumentEntity {
        val htmlFile = tempDir.resolve(htmlFileName).apply { writeText(htmlBody) }
        return ReaderDocumentEntity(
            id = buildLocalDocId(account, remoteId),
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = account.id.value,
            remoteId = remoteId,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Miniflux Story $remoteId",
            sourceName = sourceName,
            sourceUrl = "https://blog.example.com/$remoteId",
            feedId = feedId,
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
            isFullTextFetched = isFullTextFetched,
        )
    }

    @Test
    fun openConnectSource_miniflux_defaultsServerUrl_submitsServerToken_andLocksUrlOnReauth() = runTest(testDispatcher) {
        val recordedSubmissions = mutableListOf<AuthSubmission>()
        val existingAccount = testMinifluxAccount(
            id = "mf_existing",
            serverBaseUrl = "https://rss.example.com",
            username = "alice",
            apiToken = "old_key",
            needsReauth = true,
        )
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(existingAccount),
                tabBindings = mapOf(
                    TabSlot.FEED to existingAccount.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities())
        val minifluxProvider = FakeBackendProvider(
            descriptor = testMinifluxDescriptor(feedBackend.capabilities),
            feed = feedBackend,
            authHandler = { submission ->
                recordedSubmissions += submission
                val serverToken = submission as AuthSubmission.ServerToken
                AuthVerificationResult.Success(
                    displayLabel = "alice",
                    serverHost = "reader.miniflux.app",
                    credentials = AuthCredentials.MinifluxAuth(
                        serverBaseUrl = serverToken.serverUrl.trim().trimEnd('/'),
                        username = "alice",
                        apiToken = serverToken.rawToken.trim(),
                    ),
                )
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            backendRegistry = FakeBackendRegistry(listOf(minifluxProvider)),
        )
        advanceUntilIdle()

        // 1. New connection defaults serverUrl to https://reader.miniflux.app and submits ServerToken
        harness.viewModel.openConnectSource(
            provider = ProviderType.MINIFLUX,
            targetTab = TabSlot.FEED,
            returnToAccounts = true,
        )
        val newConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertEquals("https://reader.miniflux.app", newConnect.serverUrl)
        assertEquals("", newConnect.token)
        assertFalse(newConnect.isIdentityLocked)

        harness.viewModel.updateConnectSourceServerUrl("https://miniflux.custom.org/")
        harness.viewModel.updateConnectSourceToken("mf_secret_key_123")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        assertEquals(
            listOf(AuthSubmission.ServerToken("https://miniflux.custom.org/", "mf_secret_key_123")),
            recordedSubmissions,
        )
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)

        // 2. Re-auth populates existing serverBaseUrl, clears token, and locks serverUrl edits
        harness.viewModel.openConnectSource(
            provider = ProviderType.MINIFLUX,
            targetTab = TabSlot.FEED,
            reauthAccountId = existingAccount.id,
            returnToAccounts = true,
        )
        val reauthConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertTrue(reauthConnect.isIdentityLocked)
        assertEquals("https://rss.example.com", reauthConnect.serverUrl)
        assertEquals("", reauthConnect.token)

        harness.viewModel.updateConnectSourceServerUrl("https://attacker.example.com")
        assertEquals("https://rss.example.com", harness.viewModel.uiState.value.connectSourceState!!.serverUrl)

        harness.viewModel.updateConnectSourceToken("rotated_key_456")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        assertEquals(
            AuthSubmission.ServerToken("https://rss.example.com", "rotated_key_456"),
            recordedSubmissions.last(),
        )
        val updated = harness.accountStore.accountFor(existingAccount.id)!!
        assertFalse(updated.needsReauth)
        assertEquals("rotated_key_456", (updated.credentials as AuthCredentials.MinifluxAuth).apiToken)
    }

    @Test
    fun openingMinifluxFeedDoc_setsAutoFullTextCapabilitiesAndInitialFlag_andResetsOnClose() = runTest(testDispatcher) {
        val account = testMinifluxAccount()
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            autoFullTextByFeedId["42"] = true
            autoFullTextByFeedId["43"] = false
        }
        val docEnabled = createMinifluxFeedDoc(account, remoteId = "101", feedId = "42")
        val docDisabled = createMinifluxFeedDoc(account, remoteId = "102", feedId = "43")
        val docNoFeedId = createMinifluxFeedDoc(account, remoteId = "103", feedId = null)
        val registry = FakeBackendRegistry(
            listOf(FakeBackendProvider(descriptor = testMinifluxDescriptor(feedBackend.capabilities), feed = feedBackend)),
        )
        val harness = createHarness(
            accountStore = InMemoryAccountStore.singleAccount(account, TabSlot.FEED),
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = listOf(docEnabled, docDisabled, docNoFeedId),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(docEnabled)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.canToggleFeedAutoFullText)
        assertTrue(harness.viewModel.uiState.value.isActiveFeedAutoFullText)

        harness.viewModel.openDocument(docDisabled)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.canToggleFeedAutoFullText)
        assertFalse(harness.viewModel.uiState.value.isActiveFeedAutoFullText)

        harness.viewModel.openDocument(docNoFeedId)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.canToggleFeedAutoFullText)
        assertFalse(harness.viewModel.uiState.value.isActiveFeedAutoFullText)

        harness.viewModel.openDocument(docEnabled)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.canToggleFeedAutoFullText)
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.canToggleFeedAutoFullText)
        assertFalse(harness.viewModel.uiState.value.isActiveFeedAutoFullText)
        assertFalse(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)
    }

    @Test
    fun setActiveFeedAutoFullText_offline_showsToastAndDoesNotMutate() = runTest(testDispatcher) {
        val account = testMinifluxAccount()
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            autoFullTextByFeedId["42"] = false
        }
        val doc = createMinifluxFeedDoc(account, remoteId = "201", feedId = "42", isFullTextFetched = false)
        val registry = FakeBackendRegistry(
            listOf(FakeBackendProvider(descriptor = testMinifluxDescriptor(feedBackend.capabilities), feed = feedBackend)),
        )
        val harness = createHarness(
            accountStore = InMemoryAccountStore.singleAccount(account, TabSlot.FEED),
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = listOf(doc),
            networkOnline = false,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()

        harness.viewModel.setActiveFeedAutoFullText(true)
        runCurrent()

        val state = harness.viewModel.uiState.value
        assertEquals("Offline — connect to update source setting", state.readerToastMessage)
        assertFalse(state.isActiveFeedAutoFullText)
        assertFalse(state.isUpdatingFeedAutoFullText)
        assertTrue(feedBackend.setAutoFullTextCalls.isEmpty())
        assertTrue(feedBackend.fetchFullArticleCalls.isEmpty())
        advanceUntilIdle()
    }

    @Test
    fun setActiveFeedAutoFullText_online_onExcerpt_enablesAndFetchesFullArticle() = runTest(testDispatcher) {
        val account = testMinifluxAccount()
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            autoFullTextByFeedId["42"] = false
            fullArticleById["301"] = ExtractedArticleContent(
                htmlContent = "<article><p>Complete Miniflux article body from crawler.</p></article>",
            )
        }
        val doc = createMinifluxFeedDoc(
            account = account,
            remoteId = "301",
            feedId = "42",
            isFullTextFetched = false,
        )
        val registry = FakeBackendRegistry(
            listOf(FakeBackendProvider(descriptor = testMinifluxDescriptor(feedBackend.capabilities), feed = feedBackend)),
        )
        val harness = createHarness(
            accountStore = InMemoryAccountStore.singleAccount(account, TabSlot.FEED),
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = listOf(doc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isActiveFeedAutoFullText)
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFullTextFetched)

        harness.viewModel.setActiveFeedAutoFullText(true)
        advanceTimeBy(100L)
        runCurrent()

        val state = harness.viewModel.uiState.value
        assertTrue(state.isActiveFeedAutoFullText)
        assertFalse(state.isUpdatingFeedAutoFullText)
        assertEquals(listOf("42" to true), feedBackend.setAutoFullTextCalls)
        assertEquals(listOf("301" to null), feedBackend.fetchFullArticleCalls)
        assertTrue(state.activeDoc!!.isFullTextFetched)
        assertEquals("Full article loaded", state.readerToastMessage)
        assertTrue(
            state.parsedDocument!!.blocks.any {
                it.toString().contains("Complete Miniflux article body from crawler.")
            },
        )
        advanceUntilIdle()
    }

    @Test
    fun setActiveFeedAutoFullText_online_onAlreadyFullText_andTurnOff_behavesCorrectly() = runTest(testDispatcher) {
        val account = testMinifluxAccount()
        val fullHtml = "<article><p>Already full text body.</p></article>"
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            autoFullTextByFeedId["42"] = false
        }
        val doc = createMinifluxFeedDoc(
            account = account,
            remoteId = "401",
            feedId = "42",
            sourceName = "Example Blog",
            isFullTextFetched = true,
            htmlBody = fullHtml,
        )
        val registry = FakeBackendRegistry(
            listOf(FakeBackendProvider(descriptor = testMinifluxDescriptor(feedBackend.capabilities), feed = feedBackend)),
        )
        val harness = createHarness(
            accountStore = InMemoryAccountStore.singleAccount(account, TabSlot.FEED),
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = listOf(doc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()

        // Enable on already-full-text doc -> updates state without redundant fetch
        harness.viewModel.setActiveFeedAutoFullText(true)
        advanceTimeBy(100L)
        runCurrent()

        var state = harness.viewModel.uiState.value
        assertTrue(state.isActiveFeedAutoFullText)
        assertEquals("Auto full text on for Example Blog", state.readerToastMessage)
        assertTrue(feedBackend.fetchFullArticleCalls.isEmpty())
        advanceUntilIdle()

        // Turn off -> updates state to false and preserves local full-text HTML
        harness.viewModel.setActiveFeedAutoFullText(false)
        advanceTimeBy(100L)
        runCurrent()

        state = harness.viewModel.uiState.value
        assertFalse(state.isActiveFeedAutoFullText)
        assertTrue(state.activeDoc!!.isFullTextFetched)
        assertEquals("Auto full text off for Example Blog", state.readerToastMessage)
        assertEquals(fullHtml, java.io.File(state.activeDoc!!.localContentPath!!).readText())
        advanceUntilIdle()
    }

    @Test
    fun setActiveFeedAutoFullText_failureAnd401_keepsPriorStateAndShowsToast() = runTest(testDispatcher) {
        val account = testMinifluxAccount()
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            autoFullTextByFeedId["42"] = false
            setAutoFullTextHandler = { _, _, _ ->
                throw BackendException.Unauthorized(401, "API key revoked")
            }
        }
        val docA = createMinifluxFeedDoc(account, remoteId = "501", feedId = "42", sourceName = "Feed A")
        val registry = FakeBackendRegistry(
            listOf(FakeBackendProvider(descriptor = testMinifluxDescriptor(feedBackend.capabilities), feed = feedBackend)),
        )
        val harness = createHarness(
            accountStore = InMemoryAccountStore.singleAccount(account, TabSlot.FEED),
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = listOf(docA),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(docA)
        advanceUntilIdle()
        harness.viewModel.setActiveFeedAutoFullText(true)
        advanceTimeBy(100L)
        runCurrent()

        val afterFail = harness.viewModel.uiState.value
        assertFalse(afterFail.isActiveFeedAutoFullText)
        assertFalse(afterFail.isUpdatingFeedAutoFullText)
        assertEquals("Couldn't update source setting", afterFail.readerToastMessage)
        assertTrue(harness.accountStore.accountFor(account.id)!!.needsReauth)
        advanceUntilIdle()
    }

    @Test
    fun setActiveFeedAutoFullText_docSwitchMidFlight_ignoresStaleResult() = runTest(testDispatcher) {
        val account = testMinifluxAccount()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            autoFullTextByFeedId["42"] = false
            autoFullTextByFeedId["99"] = false
            setAutoFullTextHandler = { _, feedId, enabled ->
                started.complete(Unit)
                gate.await()
                autoFullTextByFeedId[feedId] = enabled
                enabled
            }
        }
        val docA = createMinifluxFeedDoc(account, remoteId = "501", feedId = "42", sourceName = "Feed A")
        val docB = createMinifluxFeedDoc(account, remoteId = "502", feedId = "99", sourceName = "Feed B")
        val registry = FakeBackendRegistry(
            listOf(FakeBackendProvider(descriptor = testMinifluxDescriptor(feedBackend.capabilities), feed = feedBackend)),
        )
        val harness = createHarness(
            accountStore = InMemoryAccountStore.singleAccount(account, TabSlot.FEED),
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = listOf(docA, docB),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(docA)
        advanceUntilIdle()
        harness.viewModel.setActiveFeedAutoFullText(true)
        runCurrent()
        started.await()
        assertTrue(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)

        harness.viewModel.openDocument(docB)
        gate.complete(Unit)
        advanceUntilIdle()

        val stateOnB = harness.viewModel.uiState.value
        assertEquals(docB.id, stateOnB.activeDoc?.id)
        assertTrue(stateOnB.canToggleFeedAutoFullText)
        assertFalse(stateOnB.isActiveFeedAutoFullText)
        assertFalse(stateOnB.isUpdatingFeedAutoFullText)
        assertNull(stateOnB.readerToastMessage)
        assertTrue(feedBackend.fetchFullArticleCalls.isEmpty())
    }

    @Test
    fun reauthMiniflux_differentUserApiKey_failsAndPreservesExistingAccount_whileSameUserSucceeds() = runTest(testDispatcher) {
        val existingAccount = testMinifluxAccount(
            id = "mf_existing",
            serverBaseUrl = "https://rss.example.com",
            username = "alice",
            apiToken = "alice_old_key",
            needsReauth = true,
        )
        val accountStore = InMemoryAccountStore.singleAccount(existingAccount, TabSlot.FEED)
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities())
        val minifluxProvider = FakeBackendProvider(
            descriptor = testMinifluxDescriptor(feedBackend.capabilities),
            feed = feedBackend,
            authHandler = { submission ->
                val serverToken = submission as AuthSubmission.ServerToken
                val resolvedUser = if (serverToken.rawToken.trim() == "bob_key") "bob" else "alice"
                AuthVerificationResult.Success(
                    displayLabel = resolvedUser,
                    serverHost = "rss.example.com",
                    credentials = AuthCredentials.MinifluxAuth(
                        serverBaseUrl = serverToken.serverUrl.trim().trimEnd('/'),
                        username = resolvedUser,
                        apiToken = serverToken.rawToken.trim(),
                    ),
                )
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            backendRegistry = FakeBackendRegistry(listOf(minifluxProvider)),
        )
        advanceUntilIdle()

        harness.viewModel.openConnectSource(
            provider = ProviderType.MINIFLUX,
            targetTab = TabSlot.FEED,
            reauthAccountId = existingAccount.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("bob_key")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        val afterWrongUser = harness.viewModel.uiState.value
        assertTrue(afterWrongUser.route is AppRoute.ConnectSource)
        val connectAfterWrong = afterWrongUser.connectSourceState!!
        assertFalse(connectAfterWrong.isSubmitting)
        assertTrue(
            "Expected user mismatch error, got: ${connectAfterWrong.errorMessage}",
            connectAfterWrong.errorMessage.orEmpty().contains("different Miniflux user") &&
                connectAfterWrong.errorMessage.orEmpty().contains("alice"),
        )
        val untouched = harness.accountStore.accountFor(existingAccount.id)!!
        assertTrue(untouched.needsReauth)
        assertEquals("alice", untouched.displayLabel)
        assertEquals("alice_old_key", (untouched.credentials as AuthCredentials.MinifluxAuth).apiToken)

        // Same user rotating API key on same server succeeds in place
        harness.viewModel.updateConnectSourceToken("alice_rotated_key")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)
        val rotated = harness.accountStore.accountFor(existingAccount.id)!!
        assertFalse(rotated.needsReauth)
        assertEquals("alice", rotated.displayLabel)
        assertEquals("alice_rotated_key", (rotated.credentials as AuthCredentials.MinifluxAuth).apiToken)
    }

    @Test
    fun setActiveFeedAutoFullText_reopenAndRetoggleRace_andCapabilityDrop_maintainUpdatingFlag() = runTest(testDispatcher) {
        val account = testMinifluxAccount()
        val call1Started = CompletableDeferred<Unit>()
        val call1Gate = CompletableDeferred<Unit>()
        val call1CleanupGate = CompletableDeferred<Unit>()
        val call2Started = CompletableDeferred<Unit>()
        val call2Gate = CompletableDeferred<Unit>()
        val capDropStarted = CompletableDeferred<Unit>()
        val capDropGate = CompletableDeferred<Unit>()
        var callCount = 0

        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            autoFullTextByFeedId["42"] = false
            setAutoFullTextHandler = { _, feedId, enabled ->
                callCount += 1
                when (callCount) {
                    1 -> {
                        call1Started.complete(Unit)
                        try {
                            call1Gate.await()
                            enabled
                        } finally {
                            withContext(NonCancellable) {
                                call1CleanupGate.await()
                            }
                        }
                    }
                    2 -> {
                        call2Started.complete(Unit)
                        call2Gate.await()
                        autoFullTextByFeedId[feedId] = enabled
                        enabled
                    }
                    else -> {
                        capDropStarted.complete(Unit)
                        capDropGate.await()
                        autoFullTextByFeedId[feedId] = enabled
                        enabled
                    }
                }
            }
        }
        val docA = createMinifluxFeedDoc(
            account = account,
            remoteId = "601",
            feedId = "42",
            sourceName = "Feed A",
            isFullTextFetched = true,
        )
        val registry = FakeBackendRegistry(
            listOf(FakeBackendProvider(descriptor = testMinifluxDescriptor(feedBackend.capabilities), feed = feedBackend)),
        )
        val harness = createHarness(
            accountStore = InMemoryAccountStore.singleAccount(account, TabSlot.FEED),
            feedBackend = feedBackend,
            backendRegistry = registry,
            initialDocs = listOf(docA),
        )
        advanceUntilIdle()

        // 1. Start job1, reopen docA (cancels job1, which parks in NonCancellable cleanup), immediately start job2
        harness.viewModel.openDocument(docA)
        advanceUntilIdle()
        harness.viewModel.setActiveFeedAutoFullText(true)
        assertTrue("Expected synchronous isUpdatingFeedAutoFullText=true", harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)
        runCurrent()
        call1Started.await()

        harness.viewModel.openDocument(docA)
        assertFalse(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)
        harness.viewModel.setActiveFeedAutoFullText(true)
        assertTrue(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)
        runCurrent()
        call2Started.await()

        // Release job1's cancellation finally -> MUST NOT clear job2's isUpdatingFeedAutoFullText
        call1CleanupGate.complete(Unit)
        runCurrent()
        assertTrue(
            "Cancelled prior job finally must not clear active job's isUpdatingFeedAutoFullText",
            harness.viewModel.uiState.value.isUpdatingFeedAutoFullText,
        )

        // Complete job2 -> cleanly updates flag and clears isUpdatingFeedAutoFullText
        call2Gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)
        assertTrue(harness.viewModel.uiState.value.isActiveFeedAutoFullText)

        // 2. Dropping capabilities mid-flight (unbinding FEED tab) clears isUpdatingFeedAutoFullText immediately
        harness.viewModel.setActiveFeedAutoFullText(false)
        runCurrent()
        capDropStarted.await()
        assertTrue(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)
        assertTrue(harness.viewModel.uiState.value.canToggleFeedAutoFullText)

        harness.accountStore.unbindTab(TabSlot.FEED)
        runCurrent()
        assertFalse(harness.viewModel.uiState.value.canToggleFeedAutoFullText)
        assertFalse(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)

        capDropGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isUpdatingFeedAutoFullText)
    }

    @Test
    fun reauthMiniflux_blankVerifiedOrBlankStoredUsername_failsClosedAndPreservesExistingAccount() = runTest(testDispatcher) {
        val existingNamed = testMinifluxAccount(
            id = "mf_named",
            serverBaseUrl = "https://rss.example.com",
            username = "alice",
            apiToken = "alice_old_key",
            needsReauth = true,
        )
        val existingBlank = testMinifluxAccount(
            id = "mf_blank",
            serverBaseUrl = "https://rss.example.com",
            username = "",
            apiToken = "legacy_old_key",
            needsReauth = true,
        )
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(existingNamed, existingBlank),
                tabBindings = mapOf(
                    TabSlot.FEED to existingNamed.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities())
        val minifluxProvider = FakeBackendProvider(
            descriptor = testMinifluxDescriptor(feedBackend.capabilities),
            feed = feedBackend,
            authHandler = { submission ->
                val serverToken = submission as AuthSubmission.ServerToken
                val resolvedUser = when (serverToken.rawToken.trim()) {
                    "blank_user_key" -> "   "
                    else -> "bob"
                }
                AuthVerificationResult.Success(
                    displayLabel = resolvedUser.trim().ifEmpty { "rss.example.com" },
                    serverHost = "rss.example.com",
                    credentials = AuthCredentials.MinifluxAuth(
                        serverBaseUrl = serverToken.serverUrl.trim().trimEnd('/'),
                        username = resolvedUser,
                        apiToken = serverToken.rawToken.trim(),
                    ),
                )
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            backendRegistry = FakeBackendRegistry(listOf(minifluxProvider)),
        )
        advanceUntilIdle()

        // 1. Blank verified username fails closed even if stored account also has blank username
        harness.viewModel.openConnectSource(
            provider = ProviderType.MINIFLUX,
            targetTab = TabSlot.FEED,
            reauthAccountId = existingBlank.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("blank_user_key")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        val afterBlankVerified = harness.viewModel.uiState.value
        assertTrue(afterBlankVerified.route is AppRoute.ConnectSource)
        assertFalse(afterBlankVerified.connectSourceState!!.isSubmitting)
        assertTrue(
            afterBlankVerified.connectSourceState!!.errorMessage.orEmpty()
                .contains("Could not verify the Miniflux user"),
        )
        val untouchedBlank = harness.accountStore.accountFor(existingBlank.id)!!
        assertTrue(untouchedBlank.needsReauth)
        assertEquals("legacy_old_key", (untouchedBlank.credentials as AuthCredentials.MinifluxAuth).apiToken)

        // 2. Stored account with blank username also rejects non-blank mismatched verified username
        harness.viewModel.updateConnectSourceToken("bob_key")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        val afterBlankStoredMismatch = harness.viewModel.uiState.value
        assertTrue(afterBlankStoredMismatch.route is AppRoute.ConnectSource)
        assertFalse(afterBlankStoredMismatch.connectSourceState!!.isSubmitting)
        assertTrue(
            afterBlankStoredMismatch.connectSourceState!!.errorMessage.orEmpty()
                .contains("does not match the existing Miniflux account"),
        )
        assertTrue(harness.accountStore.accountFor(existingBlank.id)!!.needsReauth)

        // 3. Stored account with valid username rejects blank verified username
        harness.viewModel.openConnectSource(
            provider = ProviderType.MINIFLUX,
            targetTab = TabSlot.FEED,
            reauthAccountId = existingNamed.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("blank_user_key")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        val afterNamedBlankVerified = harness.viewModel.uiState.value
        assertTrue(afterNamedBlankVerified.route is AppRoute.ConnectSource)
        assertFalse(afterNamedBlankVerified.connectSourceState!!.isSubmitting)
        assertTrue(
            afterNamedBlankVerified.connectSourceState!!.errorMessage.orEmpty()
                .contains("Could not verify the Miniflux user"),
        )
        val untouchedNamed = harness.accountStore.accountFor(existingNamed.id)!!
        assertTrue(untouchedNamed.needsReauth)
        assertEquals("alice_old_key", (untouchedNamed.credentials as AuthCredentials.MinifluxAuth).apiToken)
    }
}
