package com.epod.reader.data

import com.epod.reader.backends.auth.AccountStoreSnapshot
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
import com.epod.reader.testutil.testMinifluxDescriptor
import com.epod.reader.testutil.testMinifluxFeedCapabilities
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
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconKeyResolver
import com.epod.reader.data.sync.PublicShareActionResult

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorMinifluxTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
            descriptor = testMinifluxDescriptor(feedBackend.capabilities),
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
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities())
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
            capabilities = testMinifluxFeedCapabilities(supportsPerFeedAutoFullText = false),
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
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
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
        val unauthBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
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
        val slowBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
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

    @Test
    fun publicShareLink_createRevokeAndCache_enforceOfflineCapabilityAndTabGuards() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val account = testMinifluxAccount()
        val docId = buildLocalDocId(account, "401")
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = account.id.value,
            remoteId = "401",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Shareable Story",
            feedId = "42",
        )
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities())
        val harness = buildHarness(ioDispatcher, feedBackend, account, listOf(doc))

        assertNull(harness.syncCoordinator.cachedPublicShareLink(doc))

        // Offline -> returns Offline with zero backend calls
        harness.networkMonitor.setState(isConnected = false)
        assertEquals(PublicShareActionResult.Offline, harness.syncCoordinator.createPublicShareLink(docId))
        assertEquals(PublicShareActionResult.Offline, harness.syncCoordinator.revokePublicShareLink(docId))
        assertTrue(feedBackend.createPublicShareCalls.isEmpty())
        assertTrue(feedBackend.revokePublicShareCalls.isEmpty())

        // Online -> create succeeds, cache reflects URL, revoke succeeds and clears cache
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = true)
        val created = harness.syncCoordinator.createPublicShareLink(docId)
        assertEquals(
            PublicShareActionResult.Shared("https://reader.miniflux.app/share/code_401"),
            created,
        )
        assertEquals(
            "https://reader.miniflux.app/share/code_401",
            harness.syncCoordinator.cachedPublicShareLink(doc),
        )
        assertEquals(listOf("401"), feedBackend.createPublicShareCalls)

        val revoked = harness.syncCoordinator.revokePublicShareLink(docId)
        assertEquals(PublicShareActionResult.Revoked, revoked)
        assertNull(harness.syncCoordinator.cachedPublicShareLink(doc))
        assertEquals(listOf("401"), feedBackend.revokePublicShareCalls)

        // Non-FEED (TabSlot.LATER) doc -> null cache & Unsupported without backend call
        val laterDoc = doc.copy(
            id = buildLocalDocId(account, "402"),
            remoteId = "402",
            tabSlot = TabSlot.LATER.name,
            location = DocumentLocations.LATER,
        )
        harness.documentDao.upsert(laterDoc)
        assertNull(harness.syncCoordinator.cachedPublicShareLink(laterDoc))
        assertEquals(PublicShareActionResult.Unsupported, harness.syncCoordinator.createPublicShareLink(laterDoc.id))
        assertEquals(PublicShareActionResult.Unsupported, harness.syncCoordinator.revokePublicShareLink(laterDoc.id))
        assertEquals(1, feedBackend.createPublicShareCalls.size)
        assertEquals(1, feedBackend.revokePublicShareCalls.size)

        // Provider without supportsPublicShareLink -> null cache & Unsupported
        val unsupportedBackend = FakeFeedBackend(
            capabilities = testMinifluxFeedCapabilities(supportsPublicShareLink = false),
        ).apply {
            publicShareLinkByRemoteId["401"] = "https://reader.miniflux.app/share/code_401"
        }
        val unsupportedHarness = buildHarness(ioDispatcher, unsupportedBackend, account, listOf(doc))
        assertNull(unsupportedHarness.syncCoordinator.cachedPublicShareLink(doc))
        assertEquals(PublicShareActionResult.Unsupported, unsupportedHarness.syncCoordinator.createPublicShareLink(docId))
        assertEquals(PublicShareActionResult.Unsupported, unsupportedHarness.syncCoordinator.revokePublicShareLink(docId))
        assertTrue(unsupportedBackend.createPublicShareCalls.isEmpty())
        assertTrue(unsupportedBackend.revokePublicShareCalls.isEmpty())
    }

    @Test
    fun publicShareLink_maps404And405Unsupported_marksReauthOn401_andRejectsStaleEpoch() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val account = testMinifluxAccount()
        val docId = buildLocalDocId(account, "501")
        val doc = ReaderDocumentEntity(
            id = docId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = account.id.value,
            remoteId = "501",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Server Error Story",
            feedId = "88",
        )

        // 1. 404 and 405 PermanentProtocol -> Unsupported
        for (status in listOf(404, 405)) {
            val oldServerBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
                createPublicShareHandler = { _, _ ->
                    throw BackendException.PermanentProtocol(status, "Requires Miniflux v2.3.6+")
                }
                revokePublicShareHandler = { _, _ ->
                    throw BackendException.PermanentProtocol(status, "Requires Miniflux v2.3.6+")
                }
            }
            val oldHarness = buildHarness(ioDispatcher, oldServerBackend, account, listOf(doc))
            assertEquals(PublicShareActionResult.Unsupported, oldHarness.syncCoordinator.createPublicShareLink(docId))
            assertEquals(PublicShareActionResult.Unsupported, oldHarness.syncCoordinator.revokePublicShareLink(docId))
        }

        // 2. Transient 503 -> Failed
        val errorBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            createPublicShareHandler = { _, _ -> throw BackendException.TransientServer(503, "Service busy") }
            revokePublicShareHandler = { _, _ -> throw BackendException.PermanentProtocol(400, "Bad request") }
        }
        val errorHarness = buildHarness(ioDispatcher, errorBackend, account, listOf(doc))
        assertTrue(errorHarness.syncCoordinator.createPublicShareLink(docId) is PublicShareActionResult.Failed)
        assertTrue(errorHarness.syncCoordinator.revokePublicShareLink(docId) is PublicShareActionResult.Failed)

        // 3. Unauthorized 401 -> marks needsReauth + tab status + returns Unauthorized
        val unauthBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            createPublicShareHandler = { _, _ ->
                throw BackendException.Unauthorized(401, "Miniflux API key revoked")
            }
        }
        val unauthHarness = buildHarness(ioDispatcher, unauthBackend, account, listOf(doc))
        assertEquals(PublicShareActionResult.Unauthorized, unauthHarness.syncCoordinator.createPublicShareLink(docId))
        assertTrue(unauthHarness.accountStore.accountFor(account.id)!!.needsReauth)
        assertTrue(unauthHarness.syncCoordinator.tabStatusFlow.value[TabSlot.FEED]?.needsReauth == true)
        // Subsequent call while already needsReauth short-circuits to Unauthorized
        assertEquals(PublicShareActionResult.Unauthorized, unauthHarness.syncCoordinator.revokePublicShareLink(docId))
        assertTrue(unauthBackend.revokePublicShareCalls.isEmpty())

        // 4. Mid-flight tab disconnect invalidates epoch -> returns Failed instead of Shared/Revoked
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val slowBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities()).apply {
            createPublicShareHandler = { _, remoteId ->
                started.complete(Unit)
                gate.await()
                "https://reader.miniflux.app/share/code_$remoteId"
            }
        }
        val raceHarness = buildHarness(ioDispatcher, slowBackend, account, listOf(doc))
        val deferred = async { raceHarness.syncCoordinator.createPublicShareLink(docId) }
        runCurrent()
        started.await()
        raceHarness.syncCoordinator.disconnectTab(TabSlot.FEED)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(deferred.await() is PublicShareActionResult.Failed)
    }
}
