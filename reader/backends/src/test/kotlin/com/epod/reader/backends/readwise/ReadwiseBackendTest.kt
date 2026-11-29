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
            credentialsUpdater = AccountCredentialsUpdater { _, _ -> },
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
                            {"id":"later_1","url":"https://read.io/l1","title":"Later Item","category":"article","location":"later","tags":{"favorites":{},"science":{"name":"Science"}}}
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

        // Case 1: remote document has existing tags -> add "favorites" preserving them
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
        assertEquals(listOf("ai", "reading", "favorites"), SharedJson.json.decodeFromString<List<String>>(updatedJson!!))
        server.takeRequest() // GET list?id=doc1
        val patch1 = server.takeRequest()
        assertEquals("PATCH", patch1.method)
        assertTrue(patch1.body.readUtf8().contains(""""tags":["ai","reading","favorites"]"""))

        // Case 2: remote omits tags (null) -> fall back to knownOpaqueTagsJson and strip "favorites" on unfavorite
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val unfavedJson = backend.setFavorite(
            account = account,
            remoteId = "doc2",
            isFavorite = false,
            knownOpaqueTagsJson = """["eink","favorites","notes"]""",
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
}
