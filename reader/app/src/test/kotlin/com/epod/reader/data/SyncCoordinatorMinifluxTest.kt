package com.epod.reader.data

import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testMinifluxAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorMinifluxTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun minifluxCapabilities(supportsPerFeedAutoFullText: Boolean = true) = BackendCapabilities(
        supportsManualFullTextFetch = true,
        supportsPerFeedAutoFullText = supportsPerFeedAutoFullText,
        supportsLoadMoreHistory = true,
        supportsFavorites = true,
        supportsFavicons = true,
    )

    private fun buildHarness(
        ioDispatcher: TestDispatcher,
        feedBackend: FakeFeedBackend,
        account: com.epod.reader.backends.model.AccountRecord = testMinifluxAccount(),
        docs: List<ReaderDocumentEntity> = emptyList(),
    ): TestSyncHarness {
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(account),
                tabBindings = mapOf(
                    TabSlot.FEED to account.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val provider = FakeBackendProvider(
            descriptor = BackendDescriptor(
                provider = ProviderType.MINIFLUX,
                displayName = ProviderType.MINIFLUX.displayName,
                supportedTabs = ProviderType.MINIFLUX.supportedTabs,
                authSpec = AuthSpec.ServerTokenAuth(
                    defaultServerUrl = "https://reader.miniflux.app",
                    helperText = "API key",
                ),
                capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
            ),
            feed = feedBackend,
        )
        return TestSyncHarness(
            tempDir = tempFolder.newFolder(),
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            backendRegistry = FakeBackendRegistry(listOf(provider)),
            documentDao = InMemoryReaderDocumentDao(docs),
        )
    }

    @Test
    fun isFeedAutoFullTextEnabled_and_setFeedAutoFullText_enforceGuardsAndUpdateState() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val account = testMinifluxAccount()
        val docId = buildLocalDocId(account, "101")
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = account.id.value,
            remoteId = "101",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Miniflux Story",
            feedId = "42",
            feedHomeUrl = "https://blog.example.com",
            sourceUrl = "https://blog.example.com/post-1",
            sourceName = "Example Blog",
        )
        val feedBackend = FakeFeedBackend(capabilities = minifluxCapabilities())
        feedBackend.autoFullTextByFeedId["42"] = false

        val harness = buildHarness(ioDispatcher, feedBackend, account, listOf(doc))

        assertEquals(false, harness.syncCoordinator.isFeedAutoFullTextEnabled(doc))

        // Offline -> returns null without calling backend
        harness.networkMonitor.setState(isConnected = false)
        assertNull(harness.syncCoordinator.setFeedAutoFullText(docId, true))
        assertTrue(feedBackend.setAutoFullTextCalls.isEmpty())

        // Online -> calls backend and returns updated server state
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = true)
        val enabledResult = harness.syncCoordinator.setFeedAutoFullText(docId, true)
        assertEquals(true, enabledResult)
        assertEquals(listOf("42" to true), feedBackend.setAutoFullTextCalls)
        assertEquals(true, harness.syncCoordinator.isFeedAutoFullTextEnabled(doc))

        // Missing feedId -> returns null
        val noFeedDoc = doc.copy(id = buildLocalDocId(account, "102"), remoteId = "102", feedId = null)
        harness.documentDao.upsert(noFeedDoc)
        assertNull(harness.syncCoordinator.isFeedAutoFullTextEnabled(noFeedDoc))
        assertNull(harness.syncCoordinator.setFeedAutoFullText(noFeedDoc.id, true))

        // Non-FEED (TabSlot.LATER) doc -> returns null even when feedId is set
        val laterDoc = doc.copy(
            id = buildLocalDocId(account, "103"),
            remoteId = "103",
            tabSlot = TabSlot.LATER.name,
            location = DocumentLocations.LATER,
            feedId = "42",
        )
        harness.documentDao.upsert(laterDoc)
        assertNull(harness.syncCoordinator.isFeedAutoFullTextEnabled(laterDoc))
        assertNull(harness.syncCoordinator.setFeedAutoFullText(laterDoc.id, true))
        assertEquals(1, feedBackend.setAutoFullTextCalls.size)

        // Backend without supportsPerFeedAutoFullText -> returns null without invoking backend
        val unsupportedBackend = FakeFeedBackend(
            capabilities = minifluxCapabilities(supportsPerFeedAutoFullText = false),
        ).apply {
            autoFullTextByFeedId["42"] = true
        }
        val unsupportedHarness = buildHarness(ioDispatcher, unsupportedBackend, account, listOf(doc))
        assertNull(unsupportedHarness.syncCoordinator.isFeedAutoFullTextEnabled(doc))
        assertNull(unsupportedHarness.syncCoordinator.setFeedAutoFullText(docId, true))
        assertTrue(unsupportedBackend.setAutoFullTextCalls.isEmpty())
    }

    @Test
    fun fetchAndStoreFullArticle_minifluxFeedDoc_downloadsAndMarksFullTextFetched() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val account = testMinifluxAccount()
        val docId = buildLocalDocId(account, "101")
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = account.id.value,
            remoteId = "101",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Miniflux Story",
            feedId = "42",
            sourceUrl = "https://blog.example.com/post-1",
            sourceName = "Example Blog",
            isFullTextFetched = false,
        )
        val feedBackend = FakeFeedBackend(capabilities = minifluxCapabilities()).apply {
            fullArticleById["101"] = ExtractedArticleContent(
                htmlContent = "<article><p>Fetched full Miniflux text</p></article>",
                wordCount = 4,
            )
        }
        val harness = buildHarness(ioDispatcher, feedBackend, account, listOf(doc))

        val updated = harness.syncCoordinator.fetchAndStoreFullArticle(docId)

        assertNotNull(updated)
        assertTrue(updated!!.isFullTextFetched)
        assertTrue(updated.isDownloaded)
        assertNotNull(updated.localContentPath)
        val savedHtml = java.io.File(updated.localContentPath!!).readText()
        assertTrue(savedHtml.contains("Fetched full Miniflux text"))
        assertEquals(listOf("101" to null), feedBackend.fetchFullArticleCalls)
    }

    @Test
    fun setFeedAutoFullText_marksNeedsReauthOn401_andRejectsStaleEpoch() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val account = testMinifluxAccount()
        val docId = buildLocalDocId(account, "201")
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = account.id.value,
            remoteId = "201",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Auth Story",
            feedId = "77",
        )

        // 1. Unauthorized marks account needsReauth + tab status
        val unauthBackend = FakeFeedBackend(capabilities = minifluxCapabilities()).apply {
            setAutoFullTextHandler = { _, _, _ ->
                throw BackendException.Unauthorized(401, "Miniflux API key revoked")
            }
        }
        val unauthHarness = buildHarness(ioDispatcher, unauthBackend, account, listOf(doc))
        assertNull(unauthHarness.syncCoordinator.setFeedAutoFullText(docId, true))
        assertTrue(unauthHarness.accountStore.accountFor(account.id)!!.needsReauth)
        assertTrue(unauthHarness.syncCoordinator.tabStatusFlow.value[TabSlot.FEED]?.needsReauth == true)

        // 2. Tab disconnect mid-flight invalidates epoch -> returns null
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val slowBackend = FakeFeedBackend(capabilities = minifluxCapabilities()).apply {
            setAutoFullTextHandler = { _, _, enabled ->
                started.complete(Unit)
                gate.await()
                enabled
            }
        }
        val raceHarness = buildHarness(ioDispatcher, slowBackend, account, listOf(doc))
        val deferred = async { raceHarness.syncCoordinator.setFeedAutoFullText(docId, true) }
        runCurrent()
        started.await()
        raceHarness.syncCoordinator.disconnectTab(TabSlot.FEED)
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(deferred.await())
    }

    @Test
    fun minifluxFaviconKeyResolver_usesTier2GoogleHostAndMonogramWithoutGReaderAuth() {
        val doc = ReaderDocumentEntity(
            id = "mf_1:301",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = "mf_1",
            remoteId = "301",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Post",
            sourceName = "Lobsters",
            feedHomeUrl = "https://lobste.rs",
            sourceUrl = "https://lobste.rs/s/abc",
            sourceIconUrl = null,
        )
        val spec = FaviconKeyResolver.resolve(doc)
        assertNull(spec.tier1)
        assertNotNull(spec.tier2)
        assertEquals("lobste.rs", spec.tier2!!.asciiHost)
        assertEquals('L', spec.monogram.letter)
        assertFalse(spec.orderedCacheKeys.any { it.startsWith("greader:") })
    }
}
