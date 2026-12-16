package com.epod.reader.backends.readwise

import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.DefaultBackendRegistry
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

private class NoopExtrasReader : AccountExtrasReader {
    override fun getAccountExtrasJson(accountId: AccountId): String = "{}"
    override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) = Unit
}

private class InMemoryExtrasReader(
    initialJson: Map<AccountId, String> = emptyMap(),
) : AccountExtrasReader {
    val store = java.util.concurrent.ConcurrentHashMap<AccountId, String>(initialJson)
    val writeCount = AtomicInteger(0)

    override fun getAccountExtrasJson(accountId: AccountId): String = store[accountId] ?: ""

    override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) {
        writeCount.incrementAndGet()
        store[accountId] = extrasJson
    }
}

class ReadwiseBackendTest {
    private var serverRequestOffset = 0

    @Before
    fun setUp() {
        server.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        serverRequestOffset = server.requestCount
    }

    @After
    fun tearDown() {
        okHttp.connectionPool.evictAll()
    }

    private fun serverRequestCount(): Int = server.requestCount - serverRequestOffset

    companion object {
        private lateinit var server: MockWebServer
        private lateinit var okHttp: OkHttpClient

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer().apply { start() }
            okHttp = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getLoopbackAddress())
                })
                .build()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            server.shutdown()
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
        }
    }

    private fun testAccount(
        id: String = "readwise_acc1",
        token: String = "tok_test_1234",
    ): AccountRecord = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.READWISE,
        displayLabel = "Token ••••1234",
        serverHost = server.hostName,
        credentials = AuthCredentials.ReadwiseToken(token, sha256Hex(token)),
    )

    @Test
    fun `registry exposes Readwise, Feedbin, and GReader and verifies capabilities and auth`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val registry = DefaultBackendRegistry(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> true },
            accountExtrasStore = NoopExtrasReader(),
            deviceModel = "Mudita Kompakt",
            deviceVendor = "Mudita",
            readwiseBaseUrl = baseUrl,
            readwiseMcpUrl = "$baseUrl/mcp",
        )

        assertEquals(
            listOf(ProviderType.READWISE, ProviderType.FEEDBIN, ProviderType.GREADER),
            registry.allDescriptors().map { it.provider },
        )
        assertEquals(3, registry.descriptorsForTab(TabSlot.FEED).size)
        assertEquals(2, registry.descriptorsForTab(TabSlot.LATER).size)
        assertEquals(1, registry.descriptorsForTab(TabSlot.BOOKS).size)
        assertEquals(ProviderType.FEEDBIN, registry.providerFor(ProviderType.FEEDBIN).descriptor.provider)
        assertEquals(ProviderType.GREADER, registry.providerFor(ProviderType.GREADER).descriptor.provider)

        val provider = registry.providerFor(ProviderType.READWISE)
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!.canMoveFromFeedInPlace)
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.LATER]!!.supportsSaveUrl)
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.BOOKS]!!.supportsReadingSessions)

        server.enqueue(MockResponse().setResponseCode(204))
        val ok = provider.authenticate(AuthSubmission.Token("Bearer  tok_abc_9999 "))
        assertTrue(ok is AuthVerificationResult.Success)
        ok as AuthVerificationResult.Success
        assertEquals("Token ••••9999", ok.displayLabel)
        val req1 = server.takeRequest()
        assertEquals("/api/v2/auth/", req1.path)
        assertEquals("Token tok_abc_9999", req1.getHeader("Authorization"))

        server.enqueue(MockResponse().setResponseCode(401))
        val bad = provider.authenticate(AuthSubmission.Token("bad_tok"))
        assertTrue(bad is AuthVerificationResult.Failure && bad.isUnauthorized)
    }

    @Test
    fun `24h partial snapshot preserves Archive incremental while sweeping Later authoritatively`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        var fakeNow = 10_000_000_000L + 25 * 3_600_000L
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp, nowMs = { fakeNow })
        val account = testAccount()
        val oldState = TabSyncState(
            accountId = account.id.value,
            lastSyncEpochMs = 10_000_000_000L,
            lastFullSyncEpochMs = 10_000_000_000L,
            lastSyncWatermark = "2026-01-01T00:00:00Z",
            backfillCompleted = true,
        )

        // Response 1: authoritative LATER list; Response 2: delta updatedAfter for ARCHIVE
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"count":1,"nextPageCursor":null,"results":[{"id":"later1","url":"https://read.io/1","source_url":"https://example.com/1","title":"Later Doc","category":"article","location":"later","tags":["tech"]}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"count":2,"nextPageCursor":null,"results":[{"id":"later1","url":"https://read.io/1","category":"article","location":"later"},{"id":"arch2","url":"https://read.io/2","title":"Archived Update","category":"article","location":"archive"}]}""",
            ),
        )

        val result = backend.syncLaterAndArchive(
            account = account,
            syncState = oldState,
            forceFullSync = false,
            includeHtmlContent = false,
            syncCycleId = "cycle_24h",
            sharedMinWatermark = "2026-01-01T00:00:00Z",
        )

        assertEquals(setOf(NormalizedArticleLocation.LATER), result.authoritativeLocations)
        assertTrue(NormalizedArticleLocation.ARCHIVE !in result.authoritativeLocations)
        assertEquals(setOf("later1", "arch2"), result.items.map { it.remoteId }.toSet())
        val req1 = server.takeRequest()
        assertTrue(req1.path!!.contains("location=later"))
        val req2 = server.takeRequest()
        assertTrue(req2.path!!.contains("updatedAfter="))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `delta sync coalesces Feed, Later, and Books concurrently under shared syncCycleId into one list call`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp, nowMs = { 1_760_000_500_000L })
        val account = testAccount()
        val recentState = TabSyncState(
            accountId = account.id.value,
            lastSyncEpochMs = 1_760_000_000_000L,
            lastFullSyncEpochMs = 1_760_000_000_000L,
            lastSyncWatermark = "2025-10-09T00:00:00Z",
            backfillCompleted = true,
        )

        val deltaListRequests = CopyOnWriteArrayList<RecordedRequest>()
        val firstRequestEntered = CompletableDeferred<Unit>()
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/v3/list/") && path.contains("updatedAfter=")) {
                    deltaListRequests.add(request)
                    firstRequestEntered.complete(Unit)
                    assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "count": 2,
                          "nextPageCursor": null,
                          "results": [
                            {"id":"feed_1","url":"https://read.io/f1","title":"RSS Item","category":"rss","location":"feed","tags":[]},
                            {"id":"later_1","url":"https://read.io/l1","title":"Later Item","category":"article","location":"later","tags":{"favorite":{},"science":{"name":"Science"}}}
                          ]
                        }
                        """.trimIndent(),
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val (feedResult, laterResult, booksResult) = coroutineScope {
            val feedDeferred = async {
                backend.syncFeed(
                    account = account,
                    syncState = recentState,
                    forceFullSync = false,
                    feedWindowCutoffMs = 0L,
                    syncCycleId = "cycle_shared",
                    sharedMinWatermark = "2025-10-09T00:00:00Z",
                    includeRawBookUrlsInDelta = true,
                )
            }
            // Wait deterministically until the first request enters MockWebServer while deltaInFlight is active
            firstRequestEntered.await()
            val laterDeferred = async {
                backend.syncLaterAndArchive(
                    account = account,
                    syncState = recentState,
                    forceFullSync = false,
                    includeHtmlContent = false,
                    syncCycleId = "cycle_shared",
                    sharedMinWatermark = "2025-10-09T00:00:00Z",
                    includeRawBookUrlsInDelta = true,
                )
            }
            val booksDeferred = async {
                backend.syncBooks(
                    account = account,
                    syncState = recentState,
                    forceFullSync = false,
                    syncCycleId = "cycle_shared",
                    sharedMinWatermark = "2025-10-09T00:00:00Z",
                    includeRawBookUrlsInDelta = true,
                )
            }
            runCurrent()
            releaseResponse.countDown()
            Triple(feedDeferred.await(), laterDeferred.await(), booksDeferred.await())
        }

        // REST /api/v3/list/?updatedAfter=... was called ONLY ONCE across all 3 concurrent tab syncs!
        assertEquals(1, serverRequestCount())
        assertEquals(1, deltaListRequests.size)
        assertTrue(deltaListRequests.single().path!!.contains("withRawSourceUrl=true"))

        assertEquals(listOf("feed_1"), feedResult.items.map { it.remoteId })
        assertTrue("later_1" in feedResult.deletedOrMovedOutRemoteIds)
        assertEquals(listOf("later_1"), laterResult.items.map { it.remoteId })
        assertTrue(laterResult.items.single().isFavorite)
        assertTrue(booksResult.items.isEmpty())
        assertFalse(booksResult.isAuthoritativeBookSnapshot)
    }

    @Test
    fun `delta sync with non-empty epub automatically triggers category=epub full sweep and returns authoritative snapshot`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp, nowMs = { 1_760_000_500_000L })
        val account = testAccount()
        val recentState = TabSyncState(
            accountId = account.id.value,
            lastSyncEpochMs = 1_760_000_000_000L,
            lastFullSyncEpochMs = 1_760_000_000_000L,
            lastSyncWatermark = "2025-10-09T00:00:00Z",
            backfillCompleted = true,
        )

        val listRequests = CopyOnWriteArrayList<RecordedRequest>()
        val mcpBodies = CopyOnWriteArrayList<String>()
        val mcpSeq = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v3/list/") && path.contains("updatedAfter=") -> {
                        listRequests.add(request)
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 1,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"book_new","url":"https://read.io/bnew","title":"New Epub","category":"epub","location":"later","raw_source_url":"https://s3.example.com/new.epub"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                    path.startsWith("/api/v3/list/") && path.contains("category=epub") -> {
                        listRequests.add(request)
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 2,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"book_existing","url":"https://read.io/b1","title":"Existing Book","category":"epub","location":"later","raw_source_url":"https://s3.example.com/1.epub"},
                                {"id":"book_new","url":"https://read.io/bnew","title":"New Epub","category":"epub","location":"later","raw_source_url":"https://s3.example.com/new.epub"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                    path == "/mcp" -> {
                        val body = request.body.readUtf8()
                        mcpBodies.add(body)
                        when (mcpSeq.getAndIncrement()) {
                            0 -> MockResponse().setResponseCode(200)
                                .addHeader("Mcp-Session-Id", "sess_epub")
                                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}""")
                            1 -> MockResponse().setResponseCode(202)
                            else -> MockResponse().setResponseCode(200)
                                .setBody("""{"jsonrpc":"2.0","id":2,"result":{"structuredContent":{"books":[{"id":"9001","reader_doc_id":"book_new","title":"New Epub","status":"currently_reading","page_count":320}]}}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val booksResult = backend.syncBooks(
            account = account,
            syncState = recentState,
            forceFullSync = false,
            syncCycleId = "cycle_new_epub",
            sharedMinWatermark = "2025-10-09T00:00:00Z",
            includeRawBookUrlsInDelta = true,
        )

        assertTrue(booksResult.isAuthoritativeBookSnapshot)
        assertFalse(booksResult.isTruncatedBookSnapshot)
        assertEquals(setOf("book_existing", "book_new"), booksResult.items.map { it.remoteDocId }.toSet())
        val newBook = booksResult.items.single { it.remoteDocId == "book_new" }
        assertEquals("9001", newBook.remoteBookId)
        assertEquals(NormalizedBookShelf.CURRENTLY_READING, newBook.shelf)

        assertEquals(2, listRequests.size)
        assertTrue(listRequests[0].path!!.contains("updatedAfter="))
        assertTrue(listRequests[1].path!!.contains("category=epub"))
        assertTrue(listRequests[1].path!!.contains("withRawSourceUrl=true"))
        assertFalse(listRequests[1].path!!.contains("updatedAfter="))
        val booksListCall = mcpBodies.last()
        assertFalse("Full authoritative sweep must not pass updated_after to MCP", booksListCall.contains("updated_after"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `delta coalescing upgrades withRawSourceUrl=true cleanly and never leaks failed in-flight Deferred`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp, nowMs = { 1_760_000_500_000L })
        val account = testAccount()
        val recentState = TabSyncState(
            accountId = account.id.value,
            lastSyncEpochMs = 1_760_000_000_000L,
            lastFullSyncEpochMs = 1_760_000_000_000L,
            lastSyncWatermark = "2025-10-09T00:00:00Z",
            backfillCompleted = true,
        )

        // 1. Failure on first attempt with cycle_retry must NOT poison subsequent retry on same cycleId
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"count":1,"nextPageCursor":null,"results":[{"id":"feed_ok","url":"https://read.io/ok","title":"Recovered","category":"rss","location":"feed"}]}""",
            ),
        )
        val firstErr = runCatching {
            backend.syncFeed(
                account = account,
                syncState = recentState,
                forceFullSync = false,
                feedWindowCutoffMs = 0L,
                syncCycleId = "cycle_retry",
                includeRawBookUrlsInDelta = false,
            )
        }.exceptionOrNull()
        assertTrue(firstErr is BackendException.TransientServer)

        val retryRes = backend.syncFeed(
            account = account,
            syncState = recentState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            syncCycleId = "cycle_retry",
            includeRawBookUrlsInDelta = false,
        )
        assertEquals(listOf("feed_ok"), retryRes.items.map { it.remoteId })
        server.takeRequest()
        server.takeRequest()

        // 2. Concurrent caller with includeRawBookUrlsInDelta=false followed/joined by includeRawBookUrlsInDelta=true upgrades cleanly
        val capturedPaths = CopyOnWriteArrayList<String>()
        val firstRequestEntered = CompletableDeferred<Unit>()
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/v3/list/") && path.contains("updatedAfter=")) {
                    capturedPaths.add(path)
                    firstRequestEntered.complete(Unit)
                    assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(200).setBody(
                        """{"count":1,"nextPageCursor":null,"results":[{"id":"feed_u","url":"https://read.io/u","title":"Feed U","category":"rss","location":"feed"}]}""",
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val (feedNoRaw, booksWithRaw) = coroutineScope {
            val f = async {
                backend.syncFeed(
                    account = account,
                    syncState = recentState,
                    forceFullSync = false,
                    feedWindowCutoffMs = 0L,
                    syncCycleId = "cycle_upgrade",
                    includeRawBookUrlsInDelta = false,
                )
            }
            firstRequestEntered.await()
            val b = async {
                backend.syncBooks(
                    account = account,
                    syncState = recentState,
                    forceFullSync = false,
                    syncCycleId = "cycle_upgrade",
                    includeRawBookUrlsInDelta = true,
                )
            }
            runCurrent()
            releaseResponse.countDown()
            f.await() to b.await()
        }
        assertEquals(listOf("feed_u"), feedNoRaw.items.map { it.remoteId })
        assertTrue(booksWithRaw.items.isEmpty())
        assertTrue(
            "Expected at least one upgraded request with withRawSourceUrl=true, got $capturedPaths",
            capturedPaths.any { it.contains("withRawSourceUrl=true") },
        )
    }

    @Test
    fun `setFavorite preserves existing server tags and offline knownOpaqueTagsJson fallback`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)
        val account = testAccount()

        // Case 1: remote document has existing tags -> add "favorite" preserving them
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"count":1,"results":[{"id":"doc1","url":"https://read.io/d1","tags":{"ai":{"name":"ai"},"reading":{"name":"reading"}}}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val updatedJson = backend.setFavorite(
            account = account,
            remoteId = "doc1",
            isFavorite = true,
            knownOpaqueTagsJson = "[]",
        )
        assertEquals(listOf("ai", "reading", "favorite"), SharedJson.json.decodeFromString<List<String>>(updatedJson!!))
        server.takeRequest() // GET list?id=doc1
        val patch1 = server.takeRequest()
        assertEquals("PATCH", patch1.method)
        assertTrue(patch1.body.readUtf8().contains(""""tags":["ai","reading","favorite"]"""))

        // Case 2: remote omits tags (null) -> fall back to knownOpaqueTagsJson and strip both "favorite" and legacy "favorites" on unfavorite
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val unfavedJson = backend.setFavorite(
            account = account,
            remoteId = "doc2",
            isFavorite = false,
            knownOpaqueTagsJson = """["eink","favorite","favorites","notes"]""",
        )
        assertEquals(listOf("eink", "notes"), SharedJson.json.decodeFromString<List<String>>(unfavedJson!!))
        server.takeRequest()
        val patch2 = server.takeRequest()
        assertTrue(patch2.body.readUtf8().contains(""""tags":["eink","notes"]"""))
    }

    @Test
    fun `shared RateLimitExecutor 429 cooldown blocks concurrent tab on same account without hitting network`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        var fakeClock = 1_000_000L
        val sharedExecutor = RateLimitExecutor(
            clockMs = { fakeClock },
            sleepFn = { },
            maxRateLimitRetries = 0,
            maxAutoWaitMs = 2_000L,
        )
        val api = ReadwiseReaderApiClient(okHttp, baseUrl, rateLimitExecutor = sharedExecutor)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp", rateLimitExecutor = sharedExecutor)
        val backend = ReadwiseBackend(api, mcp)
        val accountA = testAccount(id = "rw_a", token = "tok_a")
        val accountB = testAccount(id = "rw_b", token = "tok_b")

        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"count":0,"results":[]}"""))

        val feedErr = runCatching {
            backend.syncFeed(accountA, null, forceFullSync = true, feedWindowCutoffMs = 0L)
        }.exceptionOrNull()
        assertTrue(feedErr is BackendException.RateLimited)
        assertEquals(1, serverRequestCount())

        // Different tab sharing accountA fails fast immediately with 0 HTTP requests
        val laterErr = runCatching {
            backend.syncLaterAndArchive(accountA, null, forceFullSync = true, includeHtmlContent = false)
        }.exceptionOrNull()
        assertTrue(laterErr is BackendException.RateLimited)
        assertEquals(1, serverRequestCount())

        // Different accountB is unaffected and succeeds cleanly
        val accBResult = backend.syncFeed(accountB, null, forceFullSync = true, feedWindowCutoffMs = 0L)
        assertEquals(emptyList<Any>(), accBResult.items)
        assertEquals(2, serverRequestCount())
    }

    @Test
    fun `MCP Mcp-Session-Id 400-404 re-initializes session and recordReadingSession includes device info`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(
            callFactory = okHttp,
            endpointUrl = "$baseUrl/mcp",
            deviceModel = "Mudita Kompakt",
            deviceVendor = "Mudita",
        )
        val backend = ReadwiseBackend(api, mcp)
        val account = testAccount()

        // 1. Initial initialize -> sess_old
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess_old")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(202))
        // 2. tools/call fails with 404 (expired MCP session)
        server.enqueue(MockResponse().setResponseCode(404))
        // 3. Re-initialize -> sess_new
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess_new")
                .setBody("""{"jsonrpc":"2.0","id":3,"result":{"protocolVersion":"2025-03-26"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(202))
        // 4. Retry tools/call with sess_new -> success
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":4,"result":{"structuredContent":{"results":[{"book_id":"555","status":"ok"}]}}}"""),
        )

        val resolvedBookId = backend.recordReadingSession(
            account = account,
            session = BookSessionRecord(
                remoteDocId = "doc_book_1",
                remoteBookId = "555",
                title = "Dune",
                author = "Frank Herbert",
                startTimeIso = "2026-10-01T10:00:00Z",
                endTimeIso = "2026-10-01T10:20:00Z",
                durationSeconds = 900,
                startProgress = 0.1f,
                endProgress = 0.25f,
                postToFeed = true,
            ),
        )
        assertEquals("555", resolvedBookId)

        server.takeRequest() // init 1
        server.takeRequest() // notify 1
        val expiredCall = server.takeRequest()
        assertEquals("sess_old", expiredCall.getHeader("Mcp-Session-Id"))
        server.takeRequest() // init 2
        server.takeRequest() // notify 2
        val retriedCall = server.takeRequest()
        assertEquals("sess_new", retriedCall.getHeader("Mcp-Session-Id"))
        val payload = SharedJson.json.parseToJsonElement(retriedCall.body.readUtf8()).jsonObject
        val item = payload["params"]!!.jsonObject["arguments"]!!.jsonObject["items"]!!.jsonArray[0].jsonObject
        assertEquals("Mudita Kompakt", item["device"]!!.jsonObject["model"]!!.jsonPrimitive.contentOrNull)
        assertEquals("Mudita", item["device"]!!.jsonObject["vendor"]!!.jsonPrimitive.contentOrNull)
        assertEquals(true, item["publish_to_feed"]!!.jsonPrimitive.booleanOrNull)
    }

    @Test
    fun `refreshBookDownloadUrl distinguishes Deleted vs missing URL and bulkSetSeen surfaces 401`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)
        val account = testAccount()

        // Deleted (empty results or 404)
        server.enqueue(MockResponse().setResponseCode(404))
        val deletedErr = runCatching { backend.refreshBookDownloadUrl(account, "gone_book") }.exceptionOrNull()
        assertTrue(deletedErr is BackendException.Deleted)

        // Present remotely without raw_source_url -> returns null (not Deleted)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"count":1,"results":[{"id":"no_url_book","url":"https://read.io/x"}]}"""))
        assertNull(backend.refreshBookDownloadUrl(account, "no_url_book"))

        // bulk_update 401 -> surfaces BackendException.Unauthorized
        server.enqueue(MockResponse().setResponseCode(401))
        val authErr = runCatching { backend.bulkSetSeen(account, listOf("d1"), true) }.exceptionOrNull()
        assertTrue(authErr is BackendException.Unauthorized)

        // REST 403 -> surfaces BackendException.Unauthorized(403)
        server.enqueue(MockResponse().setResponseCode(403))
        val rest403Err = runCatching { backend.archiveArticle(account, "d1") }.exceptionOrNull()
        assertTrue(rest403Err is BackendException.Unauthorized && rest403Err.statusCode == 403)

        // bulk_update 207 sub-status 403 -> surfaces BackendException.Unauthorized(403)
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                """{"results":[{"id":"d1","status":403,"error":"Forbidden"}]}""",
            ),
        )
        val bulk207Err = runCatching { backend.bulkSetSeen(account, listOf("d1"), true) }.exceptionOrNull()
        assertTrue(bulk207Err is BackendException.Unauthorized && bulk207Err.statusCode == 403)

        // MCP 403 -> surfaces BackendException.Unauthorized(403)
        server.enqueue(MockResponse().setResponseCode(403))
        val mcp403Err = runCatching {
            backend.setBookStatus(
                account = account,
                remoteDocId = "book_1",
                remoteBookId = "9001",
                title = "Test",
                author = null,
                shelf = NormalizedBookShelf.FINISHED,
                targetProgress = 1f,
                finishedAtIso = "2026-10-01T10:00:00Z",
            )
        }.exceptionOrNull()
        assertTrue(mcp403Err is BackendException.Unauthorized && mcp403Err.statusCode == 403)
    }

    @Test
    fun `authoritative books sweep marks includesAllRawBookUrls and reuses cycle cache cleanly`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "count": 1,
                  "nextPageCursor": null,
                  "results": [
                    {
                      "id": "book_1",
                      "title": "Dune",
                      "author": "Frank Herbert",
                      "category": "epub",
                      "location": "new",
                      "raw_source_url": "https://cdn.read.io/dune.epub"
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(404))

        val result = backend.asBooksBackend().syncBooks(
            account = testAccount(),
            syncState = null,
            forceFullSync = true,
            includeRawBookUrlsInDelta = true,
            syncCycleId = "cycle-books-1",
        )
        assertTrue(result.isAuthoritativeBookSnapshot)
        assertTrue(result.includesAllRawBookUrls)
        assertEquals(1, result.items.size)
        assertEquals("https://cdn.read.io/dune.epub", result.items.single().rawDownloadUrl)
    }

    @Test
    fun `later sync with includeHtmlContent fetches metadata first then preloads eligible non-epub non-pdf categories`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)
        val account = testAccount()

        val recordedPaths = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedPaths.add(path)
                return when {
                    path.startsWith("/api/v3/list/") && path.contains("location=later") && !path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 8,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"epub_1","url":"https://read.io/e1","title":"Big Book","category":"epub","location":"later"},
                                {"id":"pdf_1","url":"https://read.io/p1","title":"Paper PDF","category":"pdf","location":"later"},
                                {"id":"art_1","url":"https://read.io/a1","title":"Art 1","category":"article","location":"later"},
                                {"id":"art_2","url":"https://read.io/a2","title":"Art 2","category":"article","location":"later"},
                                {"id":"art_3","url":"https://read.io/a3","title":"Art 3","category":"article","location":"later"},
                                {"id":"email_1","url":"https://read.io/m1","title":"Email 1","category":"email","location":"later"},
                                {"id":"email_2","url":"https://read.io/m2","title":"Email 2","category":"email","location":"later"},
                                {"id":"tweet_1","url":"https://read.io/t1","title":"Singleton Tweet","category":"tweet","location":"later"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.startsWith("/api/v3/list/") && path.contains("location=archive") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 1,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"arch_1","url":"https://read.io/ar1","title":"Archived","category":"article","location":"archive"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.startsWith("/api/v3/list/") && path.contains("location=later") && path.contains("category=article") && path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 3,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"art_1","url":"https://read.io/a1","category":"article","location":"later","html_content":"<p>A1</p>"},
                                {"id":"art_2","url":"https://read.io/a2","category":"article","location":"later","html_content":"<p>A2</p>"},
                                {"id":"art_3","url":"https://read.io/a3","category":"article","location":"later","html_content":"<p>A3</p>"},
                                {"id":"arch_1","url":"https://read.io/ar1","category":"article","location":"archive","html_content":"<p>Ignored</p>"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.startsWith("/api/v3/list/") && path.contains("location=later") && path.contains("category=email") && path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 2,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"email_1","url":"https://read.io/m1","category":"email","location":"later","html_content":"<p>M1</p>"},
                                {"id":"email_2","url":"https://read.io/m2","category":"email","location":"later","html_content":"<p>M2</p>"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = backend.syncLaterAndArchive(
            account = account,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )

        assertEquals(4, recordedPaths.size)
        assertTrue(recordedPaths[0].contains("location=later") && !recordedPaths[0].contains("withHtmlContent") && !recordedPaths[0].contains("category="))
        assertTrue(recordedPaths[1].contains("location=archive") && !recordedPaths[1].contains("withHtmlContent"))
        assertTrue(recordedPaths[2].contains("location=later") && recordedPaths[2].contains("category=article") && recordedPaths[2].contains("withHtmlContent=true"))
        assertTrue(recordedPaths[3].contains("location=later") && recordedPaths[3].contains("category=email") && recordedPaths[3].contains("withHtmlContent=true"))
        assertTrue(recordedPaths.none { it.contains("category=epub") || it.contains("category=pdf") || it.contains("category=tweet") })

        val byId = result.items.associateBy { it.remoteId }
        assertFalse("epub_1" in byId)
        assertEquals(setOf("pdf_1", "art_1", "art_2", "art_3", "email_1", "email_2", "tweet_1", "arch_1"), byId.keys)

        for (preloadedId in listOf("art_1", "art_2", "art_3", "email_1", "email_2")) {
            val doc = byId.getValue(preloadedId)
            assertNotNull("Expected htmlContent for $preloadedId", doc.htmlContent)
            assertTrue(doc.isFullTextContent)
        }
        for (metadataOnlyId in listOf("pdf_1", "tweet_1", "arch_1")) {
            val doc = byId.getValue(metadataOnlyId)
            assertNull("Expected null htmlContent for $metadataOnlyId", doc.htmlContent)
            assertFalse(doc.isFullTextContent)
        }
    }

    @Test
    fun `later sync recovers from 413 oversized category preload and still completes catalog and remaining categories`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl, maxJsonResponseBytes = 2_048)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)
        val account = testAccount()

        val hugeHtml = "x".repeat(3_000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("location=later") && !path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 4,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"art_1","url":"https://read.io/a1","category":"article","location":"later"},
                                {"id":"art_2","url":"https://read.io/a2","category":"article","location":"later"},
                                {"id":"email_1","url":"https://read.io/m1","category":"email","location":"later"},
                                {"id":"email_2","url":"https://read.io/m2","category":"email","location":"later"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.contains("location=archive") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":1,"nextPageCursor":null,"results":[{"id":"arch_1","url":"https://read.io/ar1","category":"article","location":"archive"}]}""",
                        )
                    path.contains("category=article") && path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":2,"nextPageCursor":null,"results":[{"id":"art_1","url":"https://read.io/a1","category":"article","location":"later","html_content":"$hugeHtml"}]}""",
                        )
                    path.contains("category=email") && path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 2,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"email_1","url":"https://read.io/m1","category":"email","location":"later","html_content":"<p>E1</p>"},
                                {"id":"email_2","url":"https://read.io/m2","category":"email","location":"later","html_content":"<p>E2</p>"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = backend.syncLaterAndArchive(
            account = account,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )

        val byId = result.items.associateBy { it.remoteId }
        assertEquals(setOf("art_1", "art_2", "email_1", "email_2", "arch_1"), byId.keys)
        assertNull(byId.getValue("art_1").htmlContent)
        assertNull(byId.getValue("art_2").htmlContent)
        assertNull(byId.getValue("arch_1").htmlContent)
        assertEquals("<p>E1</p>", byId.getValue("email_1").htmlContent)
        assertEquals("<p>E2</p>", byId.getValue("email_2").htmlContent)
    }

    @Test
    fun `later html preload stops cleanly on 429, enforces char budget, and still propagates 401`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val sharedExecutor = RateLimitExecutor(
            clockMs = { 1_000_000L },
            sleepFn = { },
            maxRateLimitRetries = 0,
            maxAutoWaitMs = 2_000L,
        )
        val api = ReadwiseReaderApiClient(okHttp, baseUrl, rateLimitExecutor = sharedExecutor)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp", rateLimitExecutor = sharedExecutor)
        val account429 = testAccount(id = "rw_429", token = "tok_429")

        // 1. 429 during bulk HTML preload preserves Later+Archive catalog and halts further preloading
        val backend = ReadwiseBackend(api, mcp)
        val paths429 = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths429.add(path)
                return when {
                    path.contains("location=later") && !path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 4,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"art_1","url":"https://read.io/a1","category":"article","location":"later"},
                                {"id":"art_2","url":"https://read.io/a2","category":"article","location":"later"},
                                {"id":"email_1","url":"https://read.io/m1","category":"email","location":"later"},
                                {"id":"email_2","url":"https://read.io/m2","category":"email","location":"later"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.contains("location=archive") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":1,"nextPageCursor":null,"results":[{"id":"arch_1","url":"https://read.io/ar1","category":"article","location":"archive"}]}""",
                        )
                    path.contains("category=article") && path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(429).addHeader("Retry-After", "60")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val res429 = backend.syncLaterAndArchive(
            account = account429,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )
        assertEquals(3, paths429.size)
        assertEquals(setOf("art_1", "art_2", "email_1", "email_2", "arch_1"), res429.items.map { it.remoteId }.toSet())
        assertTrue(res429.items.all { it.htmlContent == null })

        // 2. Char budget caps preloaded HTML across articles/pages/categories while returning all metadata
        val accountBudget = testAccount(id = "rw_budget", token = "tok_budget")
        val budgetedBackend = ReadwiseBackend(api, mcp, maxPreloadedHtmlChars = 100)
        val pathsBudget = CopyOnWriteArrayList<String>()
        val html60 = "a".repeat(60)
        val html30 = "b".repeat(30)
        val html40 = "c".repeat(40)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                pathsBudget.add(path)
                return when {
                    path.contains("location=later") && !path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 5,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"art_1","url":"https://read.io/a1","category":"article","location":"later"},
                                {"id":"art_2","url":"https://read.io/a2","category":"article","location":"later"},
                                {"id":"art_3","url":"https://read.io/a3","category":"article","location":"later"},
                                {"id":"email_1","url":"https://read.io/m1","category":"email","location":"later"},
                                {"id":"email_2","url":"https://read.io/m2","category":"email","location":"later"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.contains("location=archive") ->
                        MockResponse().setResponseCode(200).setBody("""{"count":0,"nextPageCursor":null,"results":[]}""")
                    path.contains("category=article") && path.contains("withHtmlContent=true") && !path.contains("pageCursor=") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 3,
                              "nextPageCursor": "p2",
                              "results": [
                                {"id":"art_1","url":"https://read.io/a1","category":"article","location":"later","html_content":"$html60"},
                                {"id":"art_2","url":"https://read.io/a2","category":"article","location":"later","html_content":"$html60"},
                                {"id":"art_3","url":"https://read.io/a3","category":"article","location":"later","html_content":"$html40"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.contains("category=article") && path.contains("pageCursor=p2") ->
                        MockResponse().setResponseCode(200).setBody("""{"count":3,"nextPageCursor":null,"results":[]}""")
                    path.contains("category=email") && path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":2,"nextPageCursor":null,"results":[{"id":"email_1","url":"https://read.io/m1","category":"email","location":"later","html_content":"$html30"}]}""",
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resBudget = budgetedBackend.syncLaterAndArchive(
            account = accountBudget,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )
        val byIdBudget = resBudget.items.associateBy { it.remoteId }
        assertEquals(setOf("art_1", "art_2", "art_3", "email_1", "email_2"), byIdBudget.keys)
        assertEquals(html60, byIdBudget.getValue("art_1").htmlContent)
        assertNull(byIdBudget.getValue("art_2").htmlContent)
        assertEquals(html40, byIdBudget.getValue("art_3").htmlContent)
        assertNull(byIdBudget.getValue("email_1").htmlContent)
        assertTrue(pathsBudget.none { it.contains("pageCursor=p2") || it.contains("category=email") })

        // 3. 401 Unauthorized during bulk preload still propagates BackendException.Unauthorized
        val account401 = testAccount(id = "rw_401", token = "tok_401")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("location=later") && !path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 2,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"art_1","url":"https://read.io/a1","category":"article","location":"later"},
                                {"id":"art_2","url":"https://read.io/a2","category":"article","location":"later"}
                              ]
                            }
                            """.trimIndent(),
                        )
                    path.contains("location=archive") ->
                        MockResponse().setResponseCode(200).setBody("""{"count":0,"nextPageCursor":null,"results":[]}""")
                    path.contains("category=article") && path.contains("withHtmlContent=true") ->
                        MockResponse().setResponseCode(401)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val err401 = runCatching {
            backend.syncLaterAndArchive(
                account = account401,
                syncState = null,
                forceFullSync = true,
                includeHtmlContent = true,
            )
        }.exceptionOrNull()
        assertTrue(err401 is BackendException.Unauthorized)
    }

    @Test
    fun `toNormalizedArticle maps firstOpenedAt to seenAtMs and FeedBackend fetchArticlesHtmlByIds is a zero-HTTP empty list`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)
        val account = testAccount()

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "count": 2,
                  "nextPageCursor": null,
                  "results": [
                    {
                      "id": "feed_seen",
                      "url": "https://read.io/s1",
                      "category": "rss",
                      "location": "feed",
                      "title": "Seen",
                      "first_opened_at": "2024-06-15T12:30:00Z"
                    },
                    {
                      "id": "feed_unseen",
                      "url": "https://read.io/s2",
                      "category": "rss",
                      "location": "feed",
                      "title": "Unseen"
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )

        val res = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_700_000_000_000L,
            knownLocalFeedRemoteIds = setOf("feed_unseen"),
            onHtmlChunk = { error("Readwise must not stream HTML chunks") },
        )
        val seenDoc = res.items.single { it.remoteId == "feed_seen" }
        val unseenDoc = res.items.single { it.remoteId == "feed_unseen" }
        assertTrue(seenDoc.isSeen)
        assertEquals(com.epod.reader.backends.common.IsoTimestamps.parseEpochMs("2024-06-15T12:30:00Z"), seenDoc.seenAtMs)
        assertFalse(unseenDoc.isSeen)
        assertEquals(0L, unseenDoc.seenAtMs)

        val beforeReqs = server.requestCount
        assertTrue(backend.asFeedBackend().fetchArticlesHtmlByIds(account, listOf("feed_unseen")).isEmpty())
        assertEquals(beforeReqs, server.requestCount)
    }

    @Test
    fun `updateProgress guards against stale overwrite, allows backward scrub, skips equal, and handles deleted`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)
        val account = testAccount()

        val t1Ms = com.epod.reader.backends.common.IsoTimestamps.parseEpochMs("2025-05-01T10:00:00Z")
        val t2Iso = "2025-05-01T11:00:00Z"
        val t2Ms = com.epod.reader.backends.common.IsoTimestamps.parseEpochMs(t2Iso)
        val t3Ms = com.epod.reader.backends.common.IsoTimestamps.parseEpochMs("2025-05-01T12:00:00Z")

        // 1. Stale local (0.10 @ T1) vs newer remote (0.25 @ T2 > T1) -> skip PATCH, return RemoteProgressState
        val req1Methods = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                req1Methods.add(request.method.orEmpty())
                return if (request.method == "GET") {
                    MockResponse().setResponseCode(200).setBody(
                        """{"count":1,"nextPageCursor":null,"results":[{"id":"book_1","url":"https://read.io/b1","reading_progress":0.25,"updated_at":"$t2Iso"}]}""",
                    )
                } else {
                    MockResponse().setResponseCode(200).setBody("""{"id":"book_1"}""")
                }
            }
        }
        val staleResult = backend.asBooksBackend().updateBookProgress(
            account = account,
            remoteDocId = "book_1",
            progress = 0.10f,
            localUpdatedAtMs = t1Ms,
        )
        assertNotNull(staleResult)
        assertEquals(0.25f, staleResult!!.readingProgress, 1e-4f)
        assertEquals(t2Ms, staleResult.remoteUpdatedAtMs)
        assertEquals(listOf("GET"), req1Methods)

        // 2. Intentional backward scrub (0.10 @ T3) vs older remote (0.25 @ T2 < T3) -> PATCH IS sent
        val req2Methods = CopyOnWriteArrayList<String>()
        var patchBody = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                req2Methods.add(request.method.orEmpty())
                return if (request.method == "GET") {
                    MockResponse().setResponseCode(200).setBody(
                        """{"count":1,"nextPageCursor":null,"results":[{"id":"book_1","url":"https://read.io/b1","reading_progress":0.25,"updated_at":"$t2Iso"}]}""",
                    )
                } else {
                    patchBody = request.body.readUtf8()
                    MockResponse().setResponseCode(200).setBody("""{"id":"book_1"}""")
                }
            }
        }
        val scrubResult = backend.asBooksBackend().updateBookProgress(
            account = account,
            remoteDocId = "book_1",
            progress = 0.10f,
            localUpdatedAtMs = t3Ms,
        )
        assertNull(scrubResult)
        assertEquals(listOf("GET", "PATCH"), req2Methods)
        assertTrue("Expected reading_progress 0.1 in PATCH body: $patchBody", patchBody.contains("0.1"))

        // 3. Redundant equal progress (0.25 @ T3) vs remote (0.25 @ T2) -> skip PATCH
        val req3Methods = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                req3Methods.add(request.method.orEmpty())
                return MockResponse().setResponseCode(200).setBody(
                    """{"count":1,"nextPageCursor":null,"results":[{"id":"book_1","url":"https://read.io/b1","reading_progress":0.25,"updated_at":"$t2Iso"}]}""",
                )
            }
        }
        val equalResult = backend.asLaterBackend().updateProgress(
            account = account,
            remoteId = "book_1",
            progress = 0.25f,
            localUpdatedAtMs = t3Ms,
        )
        assertNull(equalResult)
        assertEquals(listOf("GET"), req3Methods)

        // 4. Deleted remotely -> skip PATCH
        val req4Methods = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                req4Methods.add(request.method.orEmpty())
                return MockResponse().setResponseCode(200).setBody("""{"count":0,"nextPageCursor":null,"results":[]}""")
            }
        }
        val deletedResult = backend.updateProgress(
            account = account,
            remoteId = "book_deleted",
            progress = 0.40f,
            localUpdatedAtMs = t3Ms,
        )
        assertNull(deletedResult)
        assertEquals(listOf("GET"), req4Methods)
    }

    @Test
    fun `Readwise REST and MCP block off-origin 307 redirects, classify MCP RPC codes, and require exact docId`() = runTest {
        val evilServer = MockWebServer()
        evilServer.start()
        try {
            val guardedClient = okHttp.newBuilder()
                .addNetworkInterceptor(
                    com.epod.reader.backends.api.StrictTransportGuardInterceptor(
                        isLocalCleartextOriginAllowed = { _, _, _ -> false },
                        allowLoopbackHttpForTest = true,
                    ),
                )
                .build()
            val baseUrl = server.url("").toString().trimEnd('/')
            val api = ReadwiseReaderApiClient(guardedClient, baseUrl = baseUrl)
            val mcp = ReadwiseMcpClient(guardedClient, endpointUrl = "$baseUrl/mcp")
            val account = testAccount()

            // 1. REST saveDocumentUrl 307 off-origin redirect blocked before evilServer sees request
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", evilServer.url("/steal-save").toString()),
            )
            val saveErr = runCatching { api.saveDocumentUrl(account, "https://example.com/a") }.exceptionOrNull()
            assertNotNull(saveErr)
            assertEquals(0, evilServer.requestCount)

            // 2. MCP POST 307 off-origin redirect blocked before evilServer sees request
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", evilServer.url("/steal-mcp").toString()),
            )
            val mcpRedirectErr = runCatching { mcp.listBooks(account) }.exceptionOrNull()
            assertNotNull(mcpRedirectErr)
            assertEquals(0, evilServer.requestCount)

            // 3. MCP JSON-RPC error classification: -32050 is TransientServer, -32602 is PermanentProtocol
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"jsonrpc":"2.0","id":2,"error":{"code":-32050,"message":"server busy"}}"""),
            )
            val transientErr = runCatching { mcp.listBooks(account) }.exceptionOrNull()
            assertTrue("Expected TransientServer for -32050, got $transientErr", transientErr is BackendException.TransientServer)

            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"jsonrpc":"2.0","id":3,"error":{"code":-32602,"message":"invalid params"}}"""),
            )
            val permErr = runCatching { mcp.listBooks(account) }.exceptionOrNull()
            assertTrue("Expected PermanentProtocol for -32602, got $permErr", permErr is BackendException.PermanentProtocol)

            // 4. fetchDocumentById returns null if API returns a different document ID
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"count":1,"nextPageCursor":null,"results":[{"id":"wrong_id","url":"https://read.io/w"}]}"""),
            )
            assertNull(api.fetchDocumentById(account, "expected_id"))
        } finally {
            evilServer.shutdown()
        }
    }

    @Test
    fun `Readwise incremental delta truncation propagates truncatedLocations and retains previous watermark`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl = baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, endpointUrl = "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp, nowMs = { 1_704_067_500_000L })
        val account = testAccount()
        val prevWatermark = "2024-01-01T00:00:00Z"

        // Return a cursor cycle on page 2 -> truncated = true
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"count":200,"nextPageCursor":"c1","results":[{"id":"d1","url":"https://read.io/1","location":"feed","category":"rss"}]}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"count":200,"nextPageCursor":"c1","results":[{"id":"d2","url":"https://read.io/2","location":"feed","category":"rss"}]}"""),
        )

        val res = backend.syncFeed(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                backfillCompleted = true,
                lastSyncWatermark = prevWatermark,
            ),
            forceFullSync = false,
            feedWindowCutoffMs = 1_700_000_000_000L,
        )
        assertEquals(setOf(NormalizedArticleLocation.FEED), res.truncatedLocations)
        assertEquals(prevWatermark, res.syncWatermarkIsoOrMs)
    }

    @Test
    fun `saveDocumentUrl and LaterBackend saveUrl omit nulls, sanitize metadata, and gate should_clean_html on html`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl = baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, endpointUrl = "$baseUrl/mcp")
        val backend = ReadwiseBackend(api, mcp)
        val laterBackend = backend.asLaterBackend()
        val account = testAccount()

        // 1. URL-only: omits all optional null fields from JSON body
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"id":"rw_1","url":"https://read.readwise.io/read/rw_1"}"""),
        )
        val res1 = laterBackend.saveUrl(account, "https://example.com/url-only", syncState = null)
        assertEquals("rw_1", res1.remoteId)
        val req1 = server.takeRequest()
        val raw1 = req1.body.readUtf8()
        val obj1 = SharedJson.json.parseToJsonElement(raw1).jsonObject
        assertEquals("https://example.com/url-only", obj1["url"]?.jsonPrimitive?.contentOrNull)
        assertEquals("later", obj1["location"]?.jsonPrimitive?.contentOrNull)
        assertFalse("html" in obj1)
        assertFalse("should_clean_html" in obj1)
        assertFalse("title" in obj1)
        assertFalse("author" in obj1)
        assertFalse("published_date" in obj1)
        assertFalse("image_url" in obj1)
        assertFalse(raw1.contains("null"))

        // 2. Metadata-only (bad image_url stripped, shouldCleanHtml=true ignored when html is null)
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"id":"rw_2","url":"https://read.readwise.io/read/rw_2"}"""),
        )
        api.saveDocumentUrl(
            account = account,
            url = "https://example.com/meta-only",
            location = "later",
            metadata = SaveUrlMetadata(
                title = "  <b>Title &amp; Co</b>  " + "x".repeat(600),
                author = "  Jane   Doe  " + "y".repeat(300),
                publishedAtMs = 1_700_000_000_000L,
                imageUrl = "javascript:alert(1)",
                html = "   ",
                shouldCleanHtml = true,
            ),
        )
        val req2 = server.takeRequest()
        val obj2 = SharedJson.json.parseToJsonElement(req2.body.readUtf8()).jsonObject
        assertEquals("https://example.com/meta-only", obj2["url"]?.jsonPrimitive?.contentOrNull)
        val sentTitle = obj2["title"]?.jsonPrimitive?.contentOrNull
        assertNotNull(sentTitle)
        assertTrue(sentTitle!!.startsWith("Title & Co"))
        assertTrue(sentTitle.length <= 512)
        val sentAuthor = obj2["author"]?.jsonPrimitive?.contentOrNull
        assertNotNull(sentAuthor)
        assertTrue(sentAuthor!!.startsWith("Jane Doe"))
        assertTrue(sentAuthor.length <= 256)
        assertEquals("2023-11-14T22:13:20Z", obj2["published_date"]?.jsonPrimitive?.contentOrNull)
        assertFalse("Bad scheme image_url must be omitted", "image_url" in obj2)
        assertFalse("Blank html must be omitted", "html" in obj2)
        assertFalse("should_clean_html must never be sent without html", "should_clean_html" in obj2)

        // 3. Metadata + full HTML via LaterBackend.saveUrl sends html + should_clean_html=true + valid image_url
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"id":"rw_3","url":"https://read.readwise.io/read/rw_3"}"""),
        )
        val res3 = laterBackend.saveUrl(
            account = account,
            url = "https://example.com/full-html",
            syncState = null,
            metadata = SaveUrlMetadata(
                title = "Full Story",
                author = "Bob",
                publishedAtMs = 1_704_067_200_000L,
                imageUrl = "https://cdn.example.com/cover.jpg",
                html = "<article><p>Full article body</p></article>",
                shouldCleanHtml = true,
            ),
        )
        assertEquals("rw_3", res3.remoteId)
        val req3 = server.takeRequest()
        val obj3 = SharedJson.json.parseToJsonElement(req3.body.readUtf8()).jsonObject
        assertEquals("Full Story", obj3["title"]?.jsonPrimitive?.contentOrNull)
        assertEquals("Bob", obj3["author"]?.jsonPrimitive?.contentOrNull)
        assertEquals("2024-01-01T00:00:00Z", obj3["published_date"]?.jsonPrimitive?.contentOrNull)
        assertEquals("https://cdn.example.com/cover.jpg", obj3["image_url"]?.jsonPrimitive?.contentOrNull)
        assertEquals("<article><p>Full article body</p></article>", obj3["html"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, obj3["should_clean_html"]?.jsonPrimitive?.booleanOrNull)

        // 4. Oversized html (> 2_000_000 chars) drops html and should_clean_html cleanly
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"id":"rw_4","url":"https://read.readwise.io/read/rw_4"}"""),
        )
        api.saveDocumentUrl(
            account = account,
            url = "https://example.com/oversized",
            metadata = SaveUrlMetadata(
                title = "Huge Story",
                html = "a".repeat(ReadwiseReaderApiClient.MAX_SAVE_HTML_CHARS + 1),
                shouldCleanHtml = true,
            ),
        )
        val obj4 = SharedJson.json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("Huge Story", obj4["title"]?.jsonPrimitive?.contentOrNull)
        assertFalse("html" in obj4)
        assertFalse("should_clean_html" in obj4)
    }

    @Test
    fun `ReadwiseTags handles favorite tag detection, legacy stripping, and deduplication`() {
        assertTrue(ReadwiseTags.hasFavoriteTag(listOf("reading", "favorite")))
        assertTrue(ReadwiseTags.hasFavoriteTag(listOf("  Favorite  ")))
        assertFalse(ReadwiseTags.hasFavoriteTag(listOf("favorites")))
        assertFalse(ReadwiseTags.hasFavoriteTag(listOf("reading", "fav")))

        assertTrue(ReadwiseTags.hasLegacyFavoriteTag(listOf("reading", "favorites")))
        assertTrue(ReadwiseTags.hasLegacyFavoriteTag(listOf("  Favorites ")))
        assertFalse(ReadwiseTags.hasLegacyFavoriteTag(listOf("favorite")))

        // withFavoriteTag(true) replaces legacy "favorites" without duplicating "favorite"
        assertEquals(
            listOf("reading", "deep-work", "favorite"),
            ReadwiseTags.withFavoriteTag(listOf("reading", "favorites", "deep-work"), isFavorite = true),
        )
        assertEquals(
            listOf("reading", "Favorite", "notes"),
            ReadwiseTags.withFavoriteTag(listOf("reading", "Favorites", "Favorite", "notes"), isFavorite = true),
        )

        // withFavoriteTag(false) strips both "favorite" and "favorites"
        assertEquals(
            listOf("reading", "notes"),
            ReadwiseTags.withFavoriteTag(listOf("reading", "Favorite", "Favorites", "notes"), isFavorite = false),
        )

        // replaceLegacyFavoriteTag preserves order of other tags and never duplicates "favorite"
        assertEquals(
            listOf("alpha", "beta", "favorite"),
            ReadwiseTags.replaceLegacyFavoriteTag(listOf("alpha", "Favorites", "beta", "  ")),
        )
        assertEquals(
            listOf("alpha", "favorite", "beta"),
            ReadwiseTags.replaceLegacyFavoriteTag(listOf("alpha", "favorite", "favorites", "beta")),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `favorite tag backfill paginates legacy favorites, patches tags, skips 404, and runs once per account`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp")
        val extras = InMemoryExtrasReader(mapOf(AccountId("rw_corrupt") to "{not valid json"))
        val backend = ReadwiseBackend(api, mcp, accountExtrasStore = extras, nowMs = { 1_760_000_500_000L })
        val account = testAccount(id = "rw_backfill")

        val backfillListPaths = CopyOnWriteArrayList<String>()
        val patchedDocs = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val firstBackfillStarted = CompletableDeferred<Unit>()
        val releaseBackfillPage1 = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v3/list/") && path.contains("tag=favorites") && !path.contains("pageCursor=") -> {
                        backfillListPaths.add(path)
                        firstBackfillStarted.complete(Unit)
                        assertTrue(releaseBackfillPage1.await(5, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 4,
                              "nextPageCursor": "page2",
                              "results": [
                                {"id":"doc_1","url":"https://read.io/1","tags":{"favorites":{},"ai":{"name":"AI"}}},
                                {"id":"doc_deleted","url":"https://read.io/del","tags":["favorites"]}
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                    path.startsWith("/api/v3/list/") && path.contains("tag=favorites") && path.contains("pageCursor=page2") -> {
                        backfillListPaths.add(path)
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "count": 4,
                              "nextPageCursor": null,
                              "results": [
                                {"id":"doc_dup","url":"https://read.io/dup","tags":["reading","Favorites","favorite"]},
                                {"id":"doc_skip","url":"https://read.io/skip","tags":["reading","favorite"]}
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                    path == "/api/v3/update/doc_deleted/" && request.method == "PATCH" -> {
                        MockResponse().setResponseCode(404).setBody("""{"detail":"Not found"}""")
                    }
                    path.startsWith("/api/v3/update/") && request.method == "PATCH" -> {
                        val docId = path.removePrefix("/api/v3/update/").trimEnd('/')
                        val bodyObj = SharedJson.json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val tags = bodyObj["tags"]!!.jsonArray.map { it.jsonPrimitive.content }
                        patchedDocs.add(docId to tags)
                        MockResponse().setResponseCode(200).setBody("{}")
                    }
                    path.startsWith("/api/v3/list/") && path.contains("updatedAfter=") -> {
                        MockResponse().setResponseCode(200).setBody("""{"count":0,"nextPageCursor":null,"results":[]}""")
                    }
                    path.startsWith("/api/v3/list/") && path.contains("category=epub") -> {
                        MockResponse().setResponseCode(200).setBody("""{"count":0,"nextPageCursor":null,"results":[]}""")
                    }
                    path == "/mcp" -> MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val syncState = TabSyncState(
            accountId = account.id.value,
            lastSyncEpochMs = 1_760_000_000_000L,
            lastFullSyncEpochMs = 1_760_000_000_000L,
            lastSyncWatermark = "2025-10-09T00:00:00Z",
            backfillCompleted = true,
        )

        // Concurrent multi-tab syncs share the per-account backfill mutex and run backfill only once
        coroutineScope {
            val d1 = async {
                backend.syncFeed(
                    account = account,
                    syncState = syncState,
                    forceFullSync = false,
                    feedWindowCutoffMs = 0L,
                    syncCycleId = "c_concurrent",
                )
            }
            firstBackfillStarted.await()
            val d2 = async {
                backend.syncLaterAndArchive(
                    account = account,
                    syncState = syncState,
                    forceFullSync = false,
                    includeHtmlContent = false,
                    syncCycleId = "c_concurrent",
                )
            }
            val d3 = async {
                backend.syncBooks(
                    account = account,
                    syncState = syncState,
                    forceFullSync = false,
                    syncCycleId = "c_concurrent",
                )
            }
            runCurrent()
            releaseBackfillPage1.countDown()
            d1.await()
            d2.await()
            d3.await()
        }

        assertEquals(2, backfillListPaths.size)
        assertEquals(
            listOf(
                "doc_1" to listOf("AI", "favorite"),
                "doc_dup" to listOf("reading", "favorite"),
            ),
            patchedDocs,
        )
        assertTrue(extras.getAccountExtrasJson(account.id).contains(""""favoriteTagBackfillV1Done":true"""))
        assertEquals(1, extras.writeCount.get())

        // Subsequent sync (and even after clearSessionCache) makes 0 additional backfill calls
        backend.clearSessionCache(account.id)
        backend.syncFeed(
            account = account,
            syncState = syncState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            syncCycleId = "c_after",
        )
        assertEquals(2, backfillListPaths.size)
        assertEquals(1, extras.writeCount.get())
    }

    @Test
    fun `favorite tag backfill does not mark done on truncation or 429-5xx, lets sync proceed, and propagates 401-403`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val sharedExecutor = RateLimitExecutor(
            clockMs = { 1_000_000L },
            sleepFn = { },
            maxRateLimitRetries = 0,
            maxAutoWaitMs = 2_000L,
        )
        val api = ReadwiseReaderApiClient(okHttp, baseUrl, rateLimitExecutor = sharedExecutor)
        val mcp = ReadwiseMcpClient(okHttp, "$baseUrl/mcp", rateLimitExecutor = sharedExecutor)

        // 1. Truncated backfill (cursor cycle) does NOT mark done and does NOT fail main sync
        val extrasTrunc = InMemoryExtrasReader()
        val backendTrunc = ReadwiseBackend(api, mcp, accountExtrasStore = extrasTrunc, nowMs = { 1_760_000_500_000L })
        val accTrunc = testAccount(id = "rw_trunc", token = "tok_trunc")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("tag=favorites") && !path.contains("pageCursor=") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":200,"nextPageCursor":"loop","results":[{"id":"d_t1","url":"https://read.io/t1","tags":["favorites"]}]}""",
                        )
                    path.contains("tag=favorites") && path.contains("pageCursor=loop") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":200,"nextPageCursor":"loop","results":[]}""",
                        )
                    path == "/api/v3/update/d_t1/" -> MockResponse().setResponseCode(200).setBody("{}")
                    path.contains("location=feed") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":1,"nextPageCursor":null,"results":[{"id":"feed_1","url":"https://read.io/f1","category":"rss","location":"feed"}]}""",
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val truncSyncRes = backendTrunc.syncFeed(accTrunc, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        assertEquals(listOf("feed_1"), truncSyncRes.items.map { it.remoteId })
        assertEquals("", extrasTrunc.getAccountExtrasJson(accTrunc.id))
        assertEquals(0, extrasTrunc.writeCount.get())

        // 2. 5xx error during backfill does NOT mark done, lets main sync proceed, and retries cleanly on next sync
        val extrasErr = InMemoryExtrasReader(mapOf(AccountId("rw_err") to "corrupt-json"))
        val backendErr = ReadwiseBackend(api, mcp, accountExtrasStore = extrasErr, nowMs = { 1_760_000_500_000L })
        val accErr = testAccount(id = "rw_err", token = "tok_err")
        val errListCalls = AtomicInteger(0)
        val errPatchCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("tag=favorites") -> {
                        if (errListCalls.getAndIncrement() == 0) {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"count":1,"nextPageCursor":null,"results":[{"id":"d_ok","url":"https://read.io/ok","tags":["favorites","work"]}]}""",
                            )
                        }
                    }
                    path == "/api/v3/update/d_ok/" -> {
                        errPatchCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody("{}")
                    }
                    path.contains("location=feed") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"count":1,"nextPageCursor":null,"results":[{"id":"feed_2","url":"https://read.io/f2","category":"rss","location":"feed"}]}""",
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val resFirst = backendErr.syncFeed(accErr, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        assertEquals(listOf("feed_2"), resFirst.items.map { it.remoteId })
        assertEquals(0, extrasErr.writeCount.get())

        val resRetry = backendErr.syncFeed(accErr, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        assertEquals(listOf("feed_2"), resRetry.items.map { it.remoteId })
        assertEquals(1, errPatchCalls.get())
        assertEquals(1, extrasErr.writeCount.get())

        // 3. 429 during backfill does NOT mark done and does NOT throw out of ensureFavoriteTagBackfill
        val extras429 = InMemoryExtrasReader()
        val backend429 = ReadwiseBackend(api, mcp, accountExtrasStore = extras429)
        val acc429 = testAccount(id = "rw_bf_429", token = "tok_bf_429")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).addHeader("Retry-After", "60")
        }
        backend429.ensureFavoriteTagBackfill(acc429)
        assertEquals(0, extras429.writeCount.get())

        // 4. 401 and 403 propagate BackendException.Unauthorized
        val extrasAuth = InMemoryExtrasReader()
        val backendAuth = ReadwiseBackend(api, mcp, accountExtrasStore = extrasAuth)
        val acc401 = testAccount(id = "rw_bf_401", token = "tok_bf_401")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(401)
        }
        val err401 = runCatching {
            backendAuth.syncFeed(acc401, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        }.exceptionOrNull()
        assertTrue(err401 is BackendException.Unauthorized)
        assertEquals(0, extrasAuth.writeCount.get())

        val acc403 = testAccount(id = "rw_bf_403", token = "tok_bf_403")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(403)
        }
        val err403 = runCatching {
            backendAuth.syncLaterAndArchive(acc403, syncState = null, forceFullSync = true, includeHtmlContent = false)
        }.exceptionOrNull()
        assertTrue(err403 is BackendException.Unauthorized && err403.statusCode == 403)
        assertEquals(0, extrasAuth.writeCount.get())
    }

    @Test
    fun `bulkUpdateDocuments falls back to single updates on HTTP 422 and 400`() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val api = ReadwiseReaderApiClient(okHttp, baseUrl)
        val account = testAccount()

        // HTTP 422 on bulk_update falls back to per-item PATCH: id_1 succeeds (200), id_2 fails permanently (404)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v3/bulk_update/" -> MockResponse().setResponseCode(422).setBody("""{"detail":"invalid item"}""")
                    "/api/v3/update/id_1/" -> MockResponse().setResponseCode(200).setBody("""{"id":"id_1"}""")
                    "/api/v3/update/id_2/" -> MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}""")
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }
        val outcome422 = api.bulkUpdateDocuments(
            account = account,
            updates = listOf(
                ReaderBulkUpdateItem(id = "id_1", seen = true),
                ReaderBulkUpdateItem(id = "id_2", seen = true),
            ),
        )
        assertEquals(setOf("id_1"), outcome422.succeededRemoteIds)
        assertEquals(setOf("id_2"), outcome422.permanentFailedRemoteIds)
        assertTrue(outcome422.transientFailedRemoteIds.isEmpty())

        // HTTP 400 on bulk_update also falls back to per-item PATCH: id_3 succeeds (200), id_4 fails permanently (422)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v3/bulk_update/" -> MockResponse().setResponseCode(400).setBody("""{"detail":"bad batch"}""")
                    "/api/v3/update/id_3/" -> MockResponse().setResponseCode(200).setBody("""{"id":"id_3"}""")
                    "/api/v3/update/id_4/" -> MockResponse().setResponseCode(422).setBody("""{"detail":"invalid field"}""")
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }
        val outcome400 = api.bulkUpdateDocuments(
            account = account,
            updates = listOf(
                ReaderBulkUpdateItem(id = "id_3", seen = true),
                ReaderBulkUpdateItem(id = "id_4", seen = true),
            ),
        )
        assertEquals(setOf("id_3"), outcome400.succeededRemoteIds)
        assertEquals(setOf("id_4"), outcome400.permanentFailedRemoteIds)
        assertTrue(outcome400.transientFailedRemoteIds.isEmpty())
    }
}
