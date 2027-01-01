package com.epod.reader.backends.miniflux

import com.epod.reader.backends.InMemoryAccountExtrasStore
import com.epod.reader.backends.InMemoryCallFactory
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.AuthorizedLocalOriginTag
import com.epod.reader.backends.api.SameOriginOnlyTag
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.auth.DefaultAccountStore
import com.epod.reader.backends.auth.CredentialKeyValueStore
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.inMemoryJsonResponse
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class MinifluxPublicShareTest {

    @Before
    fun setUp() {
        server.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
    }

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
                .addNetworkInterceptor(
                    StrictTransportGuardInterceptor(
                        isLocalCleartextOriginAllowed = { _, _, _ -> false },
                        allowLoopbackHttpForTest = true,
                    ),
                )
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

    private fun baseUrl(): String = server.url("").toString().trimEnd('/')

    private fun testAccount(
        id: String = "mf_share_1",
        token: String = "mf_share_token",
        serverUrl: String = baseUrl(),
    ): AccountRecord = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.MINIFLUX,
        displayLabel = "alice",
        serverHost = server.hostName,
        credentials = AuthCredentials.MinifluxAuth(
            serverBaseUrl = serverUrl,
            username = "alice",
            apiToken = token,
        ),
    )

    @Test
    fun `provider advertises supportsPublicShareLink and supports 200 minimal, 201 full entry, and subpath base URLs`() = runTest {
        val captured = ArrayList<Request>()
        val callFactory = InMemoryCallFactory { req ->
            captured.add(req)
            when (req.url.encodedPath) {
                "/miniflux/v1/entries/42/share" -> when (req.method) {
                    "POST" -> inMemoryJsonResponse(req, 200, """{"share_code":"abc123def"}""")
                    "DELETE" -> inMemoryJsonResponse(req, 204, "")
                    else -> inMemoryJsonResponse(req, 405, "{}")
                }
                "/miniflux/v1/entries/99/share" -> inMemoryJsonResponse(
                    req,
                    201,
                    """{"id":99,"feed_id":10,"status":"unread","title":"Full Entry","share_code":"fullEntryCode99"}""",
                )
                else -> inMemoryJsonResponse(req, 404, "{}")
            }
        }
        val extrasStore = InMemoryAccountExtrasStore()
        val provider = createMinifluxProvider(callFactory, extrasStore)
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!.supportsPublicShareLink)
        val feedBackend = provider.feedBackend()!!
        assertTrue(feedBackend.capabilities.supportsPublicShareLink)

        val account = testAccount(serverUrl = "https://rss.example.com/miniflux")
        assertNull(feedBackend.cachedPublicShareLink(account, "42"))

        // HTTP 200 with minimal {"share_code":"..."} + subpath preservation
        val url42 = feedBackend.createPublicShareLink(account, "42")
        assertEquals("https://rss.example.com/miniflux/share/abc123def", url42)
        assertEquals(url42, feedBackend.cachedPublicShareLink(account, "42"))

        val postReq = captured[0]
        assertEquals("POST", postReq.method)
        assertEquals("https://rss.example.com/miniflux/v1/entries/42/share", postReq.url.toString())
        assertEquals("mf_share_token", postReq.header("X-Auth-Token"))
        assertNotNull(postReq.tag(SameOriginOnlyTag::class.java))

        // HTTP 201 with full Miniflux entry JSON
        val url99 = feedBackend.createPublicShareLink(account, "99")
        assertEquals("https://rss.example.com/miniflux/share/fullEntryCode99", url99)
        assertEquals(url99, feedBackend.cachedPublicShareLink(account, "99"))

        // DELETE /v1/entries/42/share (204) revokes only entry 42
        assertTrue(feedBackend.revokePublicShareLink(account, "42"))
        assertNull(feedBackend.cachedPublicShareLink(account, "42"))
        assertEquals(url99, feedBackend.cachedPublicShareLink(account, "99"))

        val deleteReq = captured[2]
        assertEquals("DELETE", deleteReq.method)
        assertEquals("https://rss.example.com/miniflux/v1/entries/42/share", deleteReq.url.toString())
        assertEquals("mf_share_token", deleteReq.header("X-Auth-Token"))
        assertNotNull(deleteReq.tag(SameOriginOnlyTag::class.java))
    }

    @Test
    fun `404 and 405 map to PermanentProtocol unsupported version error, and 401 maps to Unauthorized`() = runTest {
        val account = testAccount(serverUrl = "https://reader.miniflux.app")
        for (status in listOf(404, 405)) {
            val client = MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, status, """{"error_message":"Not Found"}""") })
            val backend = MinifluxBackend(client, InMemoryAccountExtrasStore())

            val createErr = runCatching { backend.createPublicShareLink(account, "10") }.exceptionOrNull()
            assertTrue("Expected PermanentProtocol for POST $status", createErr is BackendException.PermanentProtocol)
            assertEquals(status, (createErr as BackendException.PermanentProtocol).statusCode)
            assertTrue(createErr.message.contains("v2.3.6+"))

            val revokeErr = runCatching { backend.revokePublicShareLink(account, "10") }.exceptionOrNull()
            assertTrue("Expected PermanentProtocol for DELETE $status", revokeErr is BackendException.PermanentProtocol)
            assertEquals(status, (revokeErr as BackendException.PermanentProtocol).statusCode)
            assertTrue(revokeErr.message.contains("v2.3.6+"))
        }

        val unauthBackend = MinifluxBackend(
            MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 401, """{"error_message":"Unauthorized"}""") }),
            InMemoryAccountExtrasStore(),
        )
        assertTrue(runCatching { unauthBackend.createPublicShareLink(account, "10") }.exceptionOrNull() is BackendException.Unauthorized)
        assertTrue(runCatching { unauthBackend.revokePublicShareLink(account, "10") }.exceptionOrNull() is BackendException.Unauthorized)

        val noContentBackend = MinifluxBackend(
            MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 204, "") }),
            InMemoryAccountExtrasStore(),
        )
        assertTrue(runCatching { noContentBackend.createPublicShareLink(account, "10") }.exceptionOrNull() is BackendException.PermanentProtocol)
        assertTrue(noContentBackend.revokePublicShareLink(account, "10"))

        val invalidIdErr = runCatching { noContentBackend.createPublicShareLink(account, "not-a-number") }.exceptionOrNull()
        assertTrue(invalidIdErr is BackendException.PermanentProtocol)
        assertEquals(400, (invalidIdErr as BackendException.PermanentProtocol).statusCode)
    }

    @Test
    fun `rejects invalid or malicious share_code values in API response and URL builder`() = runTest {
        val account = testAccount(serverUrl = "https://reader.miniflux.app")
        val badCodes = listOf(
            "",
            "   ",
            ".",
            "..",
            "../evil",
            "foo/bar",
            "foo\\bar",
            "code?next=evil",
            "code#frag",
            "code with space",
            "code\nnewline",
        )
        for (bad in badCodes) {
            val encodedBad = SharedJson.json.encodeToString(MinifluxShareEntryResponseDto.serializer(), MinifluxShareEntryResponseDto(bad))
            val backend = MinifluxBackend(
                MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 200, encodedBad) }),
                InMemoryAccountExtrasStore(),
            )
            val err = runCatching { backend.createPublicShareLink(account, "55") }.exceptionOrNull()
            assertTrue("Expected PermanentProtocol for bad code '$bad'", err is BackendException.PermanentProtocol)
            assertNull("buildPublicShareUrl must reject '$bad'", backend.buildPublicShareUrl(account, bad))
        }
    }

    @Test
    fun `syncFeed and fetchArticleHtml populate and clear sharedEntryCodes while preserving crawler state`() = runTest {
        val extrasStore = InMemoryAccountExtrasStore(
            initialJson = mapOf(
                AccountId("mf_share_1") to """{"feedCrawlerKnown":true,"crawlerFeedIds":["10"]}""",
            ),
        )
        val backend = MinifluxBackend(MinifluxApiClient(okHttp), extrasStore)
        val account = testAccount()

        // Backward-compatible read of legacy extras without sharedEntryCodes
        assertEquals(true, backend.isFeedAutoFullTextEnabled(account, "10"))
        assertNull(backend.cachedPublicShareLink(account, "1"))

        // Full sync populates share_code for entry 1, ignores invalid share_code on entry 2
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":true}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":2,"entries":[
                    {"id":1,"feed_id":10,"status":"unread","title":"Shared","share_code":"codeOne","changed_at":"2025-10-08T10:00:00Z"},
                    {"id":2,"feed_id":10,"status":"unread","title":"BadCode","share_code":"../evil","changed_at":"2025-10-08T10:00:00Z"}
                ]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        val fullRes = backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(5) { server.takeRequest() }

        assertEquals("${baseUrl()}/share/codeOne", backend.cachedPublicShareLink(account, "1"))
        assertNull(backend.cachedPublicShareLink(account, "2"))
        assertEquals(true, backend.isFeedAutoFullTextEnabled(account, "10"))

        // Incremental sync updates entry 3, clears entry 1 via blank share_code, removes entry 4 via status=removed
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":true}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":3,"entries":[
                    {"id":1,"feed_id":10,"status":"read","title":"Unshared","share_code":"","changed_at":"2025-10-08T10:05:00Z"},
                    {"id":3,"feed_id":10,"status":"unread","title":"NewlyShared","share_code":"codeThree","changed_at":"2025-10-08T10:05:00Z"},
                    {"id":4,"feed_id":10,"status":"removed","title":"Removed","share_code":"codeFour","changed_at":"2025-10-08T10:05:00Z"}
                ]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        val incState = TabSyncState(
            accountId = account.id.value,
            backfillCompleted = true,
            providerExtrasJson = fullRes.updatedExtrasJson!!,
        )
        backend.syncFeed(account, syncState = incState, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(4) { server.takeRequest() }

        assertNull(backend.cachedPublicShareLink(account, "1"))
        assertEquals("${baseUrl()}/share/codeThree", backend.cachedPublicShareLink(account, "3"))
        assertNull(backend.cachedPublicShareLink(account, "4"))

        // fetchArticleHtml populates share_code for entry 5 and clears entry 3 when blank
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":5,"feed_id":10,"status":"unread","title":"Fetched","content":"<p>Body</p>","share_code":"codeFive"}""",
            ),
        )
        assertNotNull(backend.fetchArticleHtml(account, "5"))
        server.takeRequest()
        assertEquals("${baseUrl()}/share/codeFive", backend.cachedPublicShareLink(account, "5"))

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":3,"feed_id":10,"status":"unread","title":"Cleared","content":"<p>Body</p>","share_code":""}""",
            ),
        )
        assertNotNull(backend.fetchArticleHtml(account, "3"))
        server.takeRequest()
        assertNull(backend.cachedPublicShareLink(account, "3"))
        assertEquals("${baseUrl()}/share/codeFive", backend.cachedPublicShareLink(account, "5"))
        assertEquals(true, backend.isFeedAutoFullTextEnabled(account, "10"))
    }

    @Test
    fun `in-flight syncFeed does not clobber concurrent createPublicShareLink, revokePublicShareLink, or setFeedAutoFullText`() = runTest {
        val extrasStore = InMemoryAccountExtrasStore(
            initialJson = mapOf(
                AccountId("mf_share_1") to """{"feedCrawlerKnown":true,"crawlerFeedIds":[],"sharedEntryCodes":{"20":"existingCode20"}}""",
            ),
        )
        val syncEnteredEntries = CountDownLatch(1)
        val releaseSyncEntries = CountDownLatch(1)
        val callFactory = InMemoryCallFactory { req ->
            val path = req.url.encodedPath
            when {
                path == "/v1/feeds" -> inMemoryJsonResponse(req, 200, """[{"id":10,"title":"Feed A","crawler":false}]""")
                path == "/v1/entries" && req.url.queryParameter("status") == "unread" -> {
                    syncEnteredEntries.countDown()
                    assertTrue(releaseSyncEntries.await(5, TimeUnit.SECONDS))
                    // Stale snapshot: entry 10 not yet shared, entry 20 still shows old share_code
                    inMemoryJsonResponse(
                        req,
                        200,
                        """{"total":2,"entries":[
                            {"id":10,"feed_id":10,"status":"unread","title":"WillShare","share_code":""},
                            {"id":20,"feed_id":10,"status":"unread","title":"WillRevoke","share_code":"existingCode20"}
                        ]}""",
                    )
                }
                path == "/v1/entries" -> inMemoryJsonResponse(req, 200, """{"total":0,"entries":[]}""")
                path == "/v1/entries/10/share" && req.method == "POST" ->
                    inMemoryJsonResponse(req, 200, """{"share_code":"freshCode10"}""")
                path == "/v1/entries/20/share" && req.method == "DELETE" ->
                    inMemoryJsonResponse(req, 204, "")
                path == "/v1/feeds/10" && req.method == "PUT" ->
                    inMemoryJsonResponse(req, 200, """{"id":10,"title":"Feed A","crawler":true}""")
                else -> inMemoryJsonResponse(req, 404, "{}")
            }
        }
        val backend = MinifluxBackend(MinifluxApiClient(callFactory), extrasStore)
        val account = testAccount(serverUrl = "https://reader.miniflux.app")

        val syncDeferred = async(Dispatchers.IO) {
            backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        }
        assertTrue(syncEnteredEntries.await(5, TimeUnit.SECONDS))

        // Mutate share codes and feed crawler while syncFeed is in-flight
        assertEquals("https://reader.miniflux.app/share/freshCode10", backend.createPublicShareLink(account, "10"))
        assertTrue(backend.revokePublicShareLink(account, "20"))
        assertTrue(backend.setFeedAutoFullText(account, "10", enabled = true))

        releaseSyncEntries.countDown()
        syncDeferred.await()

        // Concurrent mutations must survive syncFeed's stale snapshot
        assertEquals("https://reader.miniflux.app/share/freshCode10", backend.cachedPublicShareLink(account, "10"))
        assertNull(backend.cachedPublicShareLink(account, "20"))
        assertEquals(true, backend.isFeedAutoFullTextEnabled(account, "10"))
    }

    @Test
    fun `overlapping older fetch does not resurrect share_code after mutation and newer unshared fetch`() = runTest {
        val fetchAEntered = CountDownLatch(1)
        val releaseFetchA = CountDownLatch(1)
        val fetchCalls = AtomicInteger(0)
        val callFactory = InMemoryCallFactory { req ->
            when {
                req.url.encodedPath == "/v1/entries/10" && req.method == "GET" -> {
                    if (fetchCalls.incrementAndGet() == 1) {
                        fetchAEntered.countDown()
                        assertTrue(releaseFetchA.await(5, TimeUnit.SECONDS))
                        inMemoryJsonResponse(
                            req,
                            200,
                            """{"id":10,"feed_id":10,"status":"unread","title":"A","content":"<p>A</p>","share_code":""}""",
                        )
                    } else {
                        inMemoryJsonResponse(
                            req,
                            200,
                            """{"id":10,"feed_id":10,"status":"unread","title":"B","content":"<p>B</p>","share_code":""}""",
                        )
                    }
                }
                req.url.encodedPath == "/v1/entries/10/share" && req.method == "POST" ->
                    inMemoryJsonResponse(req, 200, """{"share_code":"freshCode10"}""")
                else -> inMemoryJsonResponse(req, 404, "{}")
            }
        }
        val backend = MinifluxBackend(MinifluxApiClient(callFactory), InMemoryAccountExtrasStore())
        val account = testAccount(serverUrl = "https://reader.miniflux.app")

        // Fetch A starts at v0 before mutation and finishes after Fetch B
        val fetchADeferred = async(Dispatchers.IO) {
            backend.fetchArticleHtml(account, "10")
        }
        assertTrue(fetchAEntered.await(5, TimeUnit.SECONDS))

        // Mutation while Fetch A is active sets share_code and bumps tracker to v1
        assertEquals("https://reader.miniflux.app/share/freshCode10", backend.createPublicShareLink(account, "10"))
        assertEquals("https://reader.miniflux.app/share/freshCode10", backend.cachedPublicShareLink(account, "10"))

        // Fetch B starts at v1 and finishes observing share_code="" -> removes "10"
        assertNotNull(backend.fetchArticleHtml(account, "10"))
        assertNull(backend.cachedPublicShareLink(account, "10"))

        // Fetch A finishes at v0 -> must NOT replay override and resurrect "10"
        releaseFetchA.countDown()
        assertNotNull(fetchADeferred.await())
        assertNull(backend.cachedPublicShareLink(account, "10"))
    }

    @Test
    fun `sharedEntryCodes canonicalizes ascending numeric order, caps at 200 keeping newest IDs, and preserves DefaultAccountStore no-op short-circuit`() = runTest {
        // 1. Custom cap + canonical ascending numeric sort + DefaultAccountStore short-circuit
        val kvWrites = AtomicInteger(0)
        val kvMap = ConcurrentHashMap<String, String>()
        val kvStore = object : CredentialKeyValueStore {
            override fun getString(key: String): String? = kvMap[key]
            override fun putString(key: String, value: String?) {
                kvWrites.incrementAndGet()
                if (value == null) kvMap.remove(key) else kvMap[key] = value
            }
        }
        val accountStore = DefaultAccountStore(kvStore)
        val account = accountStore.upsertAndBindAccount(
            testAccount(serverUrl = "https://reader.miniflux.app"),
            TabSlot.FEED,
        )

        val entriesJson = (1..205).reversed().joinToString(",") { id ->
            """{"id":$id,"feed_id":10,"status":"unread","title":"E$id","share_code":"code_$id"}"""
        }
        val callFactory = InMemoryCallFactory { req ->
            when {
                req.url.encodedPath == "/v1/feeds" -> inMemoryJsonResponse(req, 200, """[{"id":10,"title":"F","crawler":false}]""")
                req.url.encodedPath == "/v1/entries" && req.url.queryParameter("status") == "unread" ->
                    inMemoryJsonResponse(req, 200, """{"total":205,"entries":[$entriesJson]}""")
                else -> inMemoryJsonResponse(req, 200, """{"total":0,"entries":[]}""")
            }
        }
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(callFactory),
            accountExtrasStore = accountStore,
            pageSize = 250,
            maxUnreadPages = 1,
        )
        backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)

        val rawExtras = accountStore.getAccountExtrasJson(account.id)
        val decoded = SharedJson.json.decodeFromString(MinifluxAccountExtras.serializer(), rawExtras)
        assertEquals(MinifluxBackend.MAX_STORED_SHARED_ENTRY_CODES, decoded.sharedEntryCodes.size)
        // Keeps newest 200 IDs (6..205) in canonical ascending numeric order
        assertEquals((6..205).map { it.toString() }, decoded.sharedEntryCodes.keys.toList())
        assertNull(backend.cachedPublicShareLink(account, "1"))
        assertNull(backend.cachedPublicShareLink(account, "5"))
        assertEquals("https://reader.miniflux.app/share/code_6", backend.cachedPublicShareLink(account, "6"))
        assertEquals("https://reader.miniflux.app/share/code_205", backend.cachedPublicShareLink(account, "205"))

        // Second identical sync must trigger zero additional writes in DefaultAccountStore
        val writesBeforeRepeat = kvWrites.get()
        backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        assertEquals("Repeated identical sync must not rewrite account extras", writesBeforeRepeat, kvWrites.get())
    }

    @Test
    fun `production StrictTransportGuardInterceptor blocks unregistered local origin and allows registered local origin for share and unshare`() = runTest {
        var isOriginRegistered = false
        val prodClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname.equals("miniflux.lan", ignoreCase = true)) {
                        listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
                    } else {
                        Dns.SYSTEM.lookup(hostname)
                    }
            })
            .addNetworkInterceptor(
                StrictTransportGuardInterceptor(
                    isLocalCleartextOriginAllowed = { scheme, host, port ->
                        isOriginRegistered &&
                            scheme.equals("http", ignoreCase = true) &&
                            host.equals("miniflux.lan", ignoreCase = true) &&
                            port == server.port
                    },
                    allowLoopbackHttpForTest = false,
                ),
            )
            .build()

        try {
            val provider = createMinifluxProvider(prodClient, InMemoryAccountExtrasStore())
            val lanBaseUrl = "http://miniflux.lan:${server.port}"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":7,"username":"alice"}"""))
            val authRes = provider.authenticate(AuthSubmission.ServerToken(lanBaseUrl, "lan_key"))
            assertTrue(authRes is AuthVerificationResult.Success)
            val account = AccountRecord(
                id = AccountId("mf_lan_share"),
                provider = ProviderType.MINIFLUX,
                displayLabel = "alice",
                serverHost = "miniflux.lan",
                credentials = (authRes as AuthVerificationResult.Success).credentials,
            )

            // 1. Unregistered local origin blocked for both POST and DELETE share
            val createBlocked = runCatching {
                provider.feedBackend()!!.createPublicShareLink(account, "42")
            }.exceptionOrNull()
            assertTrue(createBlocked is BackendException.Network && createBlocked.cause is IOException)

            val revokeBlocked = runCatching {
                provider.feedBackend()!!.revokePublicShareLink(account, "42")
            }.exceptionOrNull()
            assertTrue(revokeBlocked is BackendException.Network && revokeBlocked.cause is IOException)

            // 2. Registered local origin succeeds for both POST and DELETE share
            isOriginRegistered = true
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"share_code":"lanShare77"}"""))
            val url = provider.feedBackend()!!.createPublicShareLink(account, "42")
            assertEquals("$lanBaseUrl/share/lanShare77", url)
            assertEquals(url, provider.feedBackend()!!.cachedPublicShareLink(account, "42"))

            server.enqueue(MockResponse().setResponseCode(204))
            assertTrue(provider.feedBackend()!!.revokePublicShareLink(account, "42"))
            assertNull(provider.feedBackend()!!.cachedPublicShareLink(account, "42"))
        } finally {
            prodClient.dispatcher.executorService.shutdown()
            prodClient.connectionPool.evictAll()
        }
    }
}
