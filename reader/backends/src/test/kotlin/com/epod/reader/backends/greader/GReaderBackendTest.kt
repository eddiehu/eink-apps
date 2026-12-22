package com.epod.reader.backends.greader

import com.epod.reader.backends.InMemoryCallFactory
import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.inMemoryJsonResponse
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.readRequestBodyUtf8
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class GReaderBackendTest {
    private val updatedCreds = mutableListOf<Pair<AccountId, AuthCredentials.GReaderAuth>>()
    private var serverRequestOffset = 0
    private var offOriginRequestOffset = 0

    @Before
    fun setUp() {
        server.dispatcher = QueueDispatcher()
        offOriginServer.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        while (offOriginServer.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        serverRequestOffset = server.requestCount
        offOriginRequestOffset = offOriginServer.requestCount
        updatedCreds.clear()
    }

    private fun serverRequestCount(): Int = server.requestCount - serverRequestOffset

    private fun offOriginRequestCount(): Int = offOriginServer.requestCount - offOriginRequestOffset

    companion object {
        private lateinit var server: MockWebServer
        private lateinit var offOriginServer: MockWebServer
        private lateinit var okHttp: OkHttpClient

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer().apply { start() }
            offOriginServer = MockWebServer().apply { start() }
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
            offOriginServer.shutdown()
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
        }
    }

    private fun baseUrl(): String = server.url("").toString().trimEnd('/')

    private fun testAccount(
        token: String = "initial_auth_tok",
        id: String = "gr_1",
    ) = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.GREADER,
        displayLabel = "alice",
        serverHost = server.hostName,
        credentials = AuthCredentials.GReaderAuth(
            preset = GReaderPreset.FRESHRSS,
            serverBaseUrl = baseUrl(),
            username = "alice",
            password = "secret-password",
            authToken = token,
        ),
    )

    @Test
    fun `GReaderUrlNormalizer handles presets, strips suffixes, enforces HTTPS on public hosts, and allows local homelab HTTP`() {
        // FreshRSS appends /api/greader.php and strips accidental endpoints
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("https://rss.example.com/api/greader.php"),
            GReaderUrlNormalizer.validateAndNormalize(
                GReaderPreset.FRESHRSS,
                "rss.example.com/api/greader.php/reader/api/0",
            ),
        )
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("http://freshrss.lan:8080/sub/api/greader.php"),
            GReaderUrlNormalizer.validateAndNormalize(
                GReaderPreset.FRESHRSS,
                "http://freshrss.lan:8080/sub/accounts/ClientLogin",
            ),
        )

        // BazQux is pinned to https://bazqux.com
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("https://bazqux.com"),
            GReaderUrlNormalizer.validateAndNormalize(GReaderPreset.BAZQUX, "http://evil.example.com"),
        )

        // Miniflux, The Old Reader, Custom strip /reader/api/0 & /accounts/ClientLogin
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("https://miniflux.example.com"),
            GReaderUrlNormalizer.validateAndNormalize(
                GReaderPreset.MINIFLUX,
                "https://miniflux.example.com/reader/api/0/",
            ),
        )
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("https://theoldreader.com"),
            GReaderUrlNormalizer.validateAndNormalize(GReaderPreset.THE_OLD_READER, ""),
        )
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("http://100.64.10.20:8080/greader"),
            GReaderUrlNormalizer.validateAndNormalize(GReaderPreset.CUSTOM, "http://100.64.10.20:8080/greader"),
        )
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("http://nas.home.arpa:8080"),
            GReaderUrlNormalizer.validateAndNormalize(GReaderPreset.CUSTOM, "http://nas.home.arpa:8080"),
        )
        // GReader preserves legacy stripping of embedded creds, query, and fragment via ServerUrlNormalizer
        assertEquals(
            GReaderUrlNormalizer.Result.Valid("https://rss.example.com/api/greader.php"),
            GReaderUrlNormalizer.validateAndNormalize(
                GReaderPreset.FRESHRSS,
                "https://user:pass@rss.example.com/api/greader.php?foo=bar#frag",
            ),
        )

        // Public http:// and unspecified 0.0.0.0 / :: are rejected
        assertTrue(
            GReaderUrlNormalizer.validateAndNormalize(
                GReaderPreset.CUSTOM,
                "http://public-rss.example.com",
            ) is GReaderUrlNormalizer.Result.Invalid,
        )
        assertTrue(
            GReaderUrlNormalizer.validateAndNormalize(
                GReaderPreset.CUSTOM,
                "http://0.0.0.0:8080",
            ) is GReaderUrlNormalizer.Result.Invalid,
        )
        assertTrue(
            GReaderUrlNormalizer.validateAndNormalize(
                GReaderPreset.CUSTOM,
                "http://[::]:8080",
            ) is GReaderUrlNormalizer.Result.Invalid,
        )
    }

    @Test
    fun `GReaderIdCodec preserves 24-hex and zero-padded 16-hex before decimal and handles unsigned 64-bit values`() {
        assertEquals(
            "tag:google.com,2005:reader/item/0000000000012345",
            GReaderIdCodec.canonicalizeItemId("0000000000012345"),
        )
        assertEquals(
            "tag:google.com,2005:reader/item/65a1b2c3d4e5f60718293a4b",
            GReaderIdCodec.canonicalizeItemId("65a1b2c3d4e5f60718293a4b"),
        )
        assertEquals(
            "tag:google.com,2005:reader/item/ffffffffffffffff",
            GReaderIdCodec.canonicalizeItemId("18446744073709551615"),
        )
        assertEquals(
            "tag:google.com,2005:reader/item/ffffffffffffffff",
            GReaderIdCodec.canonicalizeItemId("-1"),
        )
        assertEquals(
            "tag:google.com,2005:reader/item/000000000000002a",
            GReaderIdCodec.canonicalizeItemId("42"),
        )
        assertEquals(
            "tag:google.com,2005:reader/item/9123456789012345",
            GReaderIdCodec.canonicalizeItemId("tag:google.com,2005:reader/item/9123456789012345"),
        )
        assertEquals(
            "tag:google.com,2005:reader/item/1000000000000000",
            GReaderIdCodec.canonicalizeItemId("tag:google.com,2005:reader/item/1000000000000000"),
        )
    }

    @Test
    fun `ClientLogin parses JSON and Auth= text fallback and handles 401 and 403 unauthorized`() = runTest {
        val provider = createGReaderProvider(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { id, _, creds ->
                updatedCreds.add(id to (creds as AuthCredentials.GReaderAuth))
                true
            },
        )
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!.supportsLoadMoreHistory)
        assertFalse(provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!.supportsRemoteProgressSync)

        // Normalize submission helper trims FreshRSS suffix cleanly
        val subNormalized = provider.normalizeSubmission(
            AuthSubmission.GReader(
                preset = GReaderPreset.CUSTOM,
                serverUrl = " ${baseUrl()}/reader/api/0 ",
                username = " alice ",
                password = "secret",
            ),
        ) as AuthSubmission.GReader
        assertEquals(baseUrl(), subNormalized.serverUrl)
        assertEquals("alice", subNormalized.username)

        // 1. JSON ClientLogin response
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"Auth":"json_tok_1"}"""))
        val jsonOk = provider.authenticate(
            AuthSubmission.GReader(GReaderPreset.CUSTOM, baseUrl(), "alice", "secret"),
        )
        assertTrue(jsonOk is AuthVerificationResult.Success)
        assertEquals(
            "json_tok_1",
            ((jsonOk as AuthVerificationResult.Success).credentials as AuthCredentials.GReaderAuth).authToken,
        )

        // 2. Auth= plain text fallback
        server.enqueue(MockResponse().setResponseCode(200).setBody("SID=unused\nLSID=unused\nAuth=text_tok_2\n"))
        val textOk = provider.authenticate(
            AuthSubmission.GReader(GReaderPreset.CUSTOM, baseUrl(), "alice", "secret"),
        )
        assertEquals(
            "text_tok_2",
            ((textOk as AuthVerificationResult.Success).credentials as AuthCredentials.GReaderAuth).authToken,
        )

        // 3. HTTP 401 and HTTP 403 BadAuthentication
        server.enqueue(MockResponse().setResponseCode(401).setBody("Error=BadAuthentication"))
        val fail401 = provider.authenticate(
            AuthSubmission.GReader(GReaderPreset.CUSTOM, baseUrl(), "alice", "wrong"),
        )
        assertTrue(fail401 is AuthVerificationResult.Failure && fail401.isUnauthorized)

        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"Error":"BadAuthentication"}"""))
        val fail403 = provider.authenticate(
            AuthSubmission.GReader(GReaderPreset.CUSTOM, baseUrl(), "alice", "wrong"),
        )
        assertTrue(fail403 is AuthVerificationResult.Failure && fail403.isUnauthorized)
    }

    @Test
    fun `transparent 1x ClientLogin re-auth works across sync, loadMoreFeedHistory, fetchArticleHtml, and writes before throwing Unauthorized`() = runTest {
        val updater = AccountCredentialsUpdater { id, _, creds ->
            updatedCreds.add(id to (creds as AuthCredentials.GReaderAuth))
            true
        }
        val api = GReaderApiClient(okHttp, updater)
        val backend = GReaderBackend(api)
        val account = testAccount(token = "stale_tok")

        // 1. 401 during syncFeed -> re-login -> persists updated credentials -> succeeds
        server.enqueue(MockResponse().setResponseCode(401)) // subscription/list stale_tok
        server.enqueue(MockResponse().setResponseCode(200).setBody("Auth=fresh_tok_1\n")) // ClientLogin
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}""")) // unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}""")) // starred
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}""")) // read

        backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        assertEquals(1, updatedCreds.size)
        assertEquals("fresh_tok_1", updatedCreds.single().second.authToken)
        server.takeRequest() // 401 sub
        server.takeRequest() // ClientLogin
        val retriedSubReq = server.takeRequest()
        assertEquals("GoogleLogin auth=fresh_tok_1", retriedSubReq.getHeader("Authorization"))
        repeat(3) { server.takeRequest() }

        // 2. 401 during fetchArticleHtml -> re-login -> succeeds
        server.enqueue(MockResponse().setResponseCode(401)) // stream/items/contents
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"Auth":"fresh_tok_2"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"items":[{"id":"tag:google.com,2005:reader/item/0000000000000001","title":"Recovered","summary":{"content":"<p>Hi</p>"}}]}""",
            ),
        )
        val fetchedDoc = backend.asFeedBackend().fetchArticleHtml(account, "1")
        assertNotNull(fetchedDoc)
        assertEquals(2, updatedCreds.size)
        repeat(3) { server.takeRequest() }

        // 3. 401 during loadMoreFeedHistory -> re-login -> succeeds
        server.enqueue(MockResponse().setResponseCode(401)) // subscription/list
        server.enqueue(MockResponse().setResponseCode(200).setBody("Auth=fresh_tok_3\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
        val pageBatch = backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(accountId = account.id.value, historyCursor = "c1"),
            knownRemoteIds = emptySet(),
        )
        assertTrue(pageBatch.items.isEmpty())
        assertEquals(3, updatedCreds.size)
        repeat(4) { server.takeRequest() }

        // 4. Persistent 401 even after ClientLogin refresh throws BackendException.Unauthorized
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(200).setBody("Auth=still_rejected\n"))
        server.enqueue(MockResponse().setResponseCode(401))
        val unauthErr = runCatching {
            backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        }.exceptionOrNull()
        assertTrue(unauthErr is BackendException.Unauthorized)
    }

    @Test
    fun `write token caches 15m, refreshes on 400-401-BadToken header, edit-tag accepts plain OK and isolates bad IDs`() = runTest {
        var fakeNow = 100_000L
        val api = GReaderApiClient(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { id, _, creds ->
                updatedCreds.add(id to (creds as AuthCredentials.GReaderAuth))
                true
            },
            nowMs = { fakeNow },
        )
        val backend = GReaderBackend(api, nowMs = { fakeNow })
        val account = testAccount(token = "auth_tok")

        // 1. Two consecutive edit-tag calls reuse cached token T within 15 min & accept plain "OK"
        server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_1"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK\n"))
        val ok1 = backend.bulkSetSeen(account, listOf("0000000000000001"), seen = true)
        val ok2 = backend.bulkSetSeen(account, listOf("0000000000000002"), seen = true)
        assertEquals(setOf("0000000000000001"), ok1.succeededRemoteIds)
        assertEquals(setOf("0000000000000002"), ok2.succeededRemoteIds)
        assertEquals("/reader/api/0/token", server.takeRequest().path)
        assertEquals("/reader/api/0/edit-tag", server.takeRequest().path)
        assertEquals("/reader/api/0/edit-tag", server.takeRequest().path) // reused token without extra /token fetch!

        // 2. X-Reader-Google-Bad-Token: true triggers 1x T refresh without ClientLogin
        server.enqueue(MockResponse().setResponseCode(401).addHeader("X-Reader-Google-Bad-Token", "true"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_2"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK"))
        val badHeaderOutcome = backend.bulkSetSeen(account, listOf("3"), seen = true)
        assertEquals(setOf("3"), badHeaderOutcome.succeededRemoteIds)
        assertTrue(updatedCreds.isEmpty())
        assertEquals("/reader/api/0/edit-tag", server.takeRequest().path)
        assertEquals("/reader/api/0/token", server.takeRequest().path)
        val retryBody = server.takeRequest().body.readUtf8()
        assertTrue(retryBody.contains("T=write_tok_2"))

        // 3. HTTP 400 triggers 1x T refresh, and after 15m TTL expires token refreshes automatically
        fakeNow += GReaderApiClient.WRITE_TOKEN_TTL_MS + 1L
        server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_3"))
        server.enqueue(MockResponse().setResponseCode(400))
        server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_4"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK"))
        val ok400Refresh = backend.bulkSetSeen(account, listOf("4"), seen = false)
        assertEquals(setOf("4"), ok400Refresh.succeededRemoteIds)
        repeat(4) { server.takeRequest() }

        // 4. Bad-ID isolation via binary split: ["10", "bad", "20"] splits so "bad" -> permanentFailedRemoteIds
        val good1 = "tag:google.com,2005:reader/item/000000000000000a"
        val bad = "tag:google.com,2005:reader/item/bad_id"
        val good2 = "tag:google.com,2005:reader/item/0000000000000014"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/reader/api/0/token") {
                    return MockResponse().setResponseCode(200).setBody("write_tok_5")
                }
                val body = request.body.readUtf8()
                return if (body.contains("bad_id")) {
                    MockResponse().setResponseCode(400).setBody("Invalid item id")
                } else {
                    MockResponse().setResponseCode(200).setBody("OK")
                }
            }
        }
        val splitOutcome = backend.bulkSetSeen(account, listOf(good1, bad, good2), seen = true)
        assertEquals(setOf(good1, good2), splitOutcome.succeededRemoteIds)
        assertEquals(setOf(bad), splitOutcome.permanentFailedRemoteIds)
    }

    @Test
    fun `syncFeed resolves relative iconUrl, falls back to GET on 405 stream contents, handles historyInitialized and loadMoreFeedHistory`() = runTest {
        val backend = GReaderBackend(
            apiClient = GReaderApiClient(okHttp, AccountCredentialsUpdater { _, _, _ -> true }),
            nowMs = { 1_704_067_200_000L },
        )
        val account = testAccount(token = "tok_main")

        // 1. Bootstrap sync with ot=30d returning continuation=null leaves historyInitialized=false;
        //    POST stream/items/contents returns 405 -> falls back to GET; relative iconUrl resolved cleanly.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"subscriptions":[{"id":"feed/https://blog.test/rss","title":"Tech Blog","htmlUrl":"https://blog.test","iconUrl":"/icons/blog.png"}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"0000000000012345","timestampUsec":"1704067100000000"}]}""",
            ),
        ) // unread
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"0000000000012345"}]}""",
            ),
        ) // starred
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[]}""",
            ),
        ) // read ot=30d with continuation=null
        server.enqueue(MockResponse().setResponseCode(405)) // POST stream/items/contents rejected -> GET fallback
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"items":[{"id":"tag:google.com,2005:reader/item/0000000000012345","title":"Hello GReader","author":"Alice","published":1704067100,"categories":["user/-/state/com.google/starred"],"summary":{"content":"<p>Summary</p>"},"alternate":[{"href":"https://blog.test/p1"}],"origin":{"streamId":"feed/https://blog.test/rss","title":"Tech Blog"}}]}""",
            ),
        )

        val syncRes = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
        )
        assertFalse(syncRes.historyInitialized)
        assertFalse(syncRes.historyExhausted)
        assertNull(syncRes.nextHistoryCursor)
        assertEquals(setOf("tag:google.com,2005:reader/item/0000000000012345"), syncRes.authoritativeUnreadRemoteIds)
        assertEquals(setOf("tag:google.com,2005:reader/item/0000000000012345"), syncRes.authoritativeStarredRemoteIds)

        val doc = syncRes.items.single()
        assertEquals("tag:google.com,2005:reader/item/0000000000012345", doc.remoteId)
        assertEquals("${baseUrl()}/icons/blog.png", doc.sourceIconUrl)
        assertFalse(doc.isSeen)
        assertTrue(doc.isFavorite)

        // Verify GET fallback request was executed after 405
        assertEquals(6, serverRequestCount())
        val recordedMethods = List(6) {
            val req = server.takeRequest()
            req.method!! to req.path!!
        }
        assertTrue(recordedMethods.any { (m, p) -> m == "POST" && p.contains("/stream/items/contents") })
        assertTrue(recordedMethods.any { (m, p) -> m == "GET" && p.contains("/stream/items/contents") && p.contains("0000000000012345") })

        // 2. loadMoreFeedHistory walks read stream without ot and returns read articles with nextCursor
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"65a1b2c3d4e5f60718293a4b"}],"continuation":"cont_page_2"}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"items":[{"id":"tag:google.com,2005:reader/item/65a1b2c3d4e5f60718293a4b","title":"Older Read Item","content":{"content":"<p>Old body</p>"}}]}""",
            ),
        )

        val histBatch = backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(accountId = account.id.value, historyPaginationInitialized = false),
            knownRemoteIds = setOf("tag:google.com,2005:reader/item/0000000000012345"),
        )
        assertEquals(1, histBatch.items.size)
        assertEquals("tag:google.com,2005:reader/item/65a1b2c3d4e5f60718293a4b", histBatch.items.single().remoteId)
        assertTrue(histBatch.items.single().isSeen)
        assertEquals("cont_page_2", histBatch.nextCursor)
    }

    @Test
    fun `readStream truncation marks FEED truncated, loadMore uses page size 100, extras strip prefix with backward-compat decode, and off-origin redirects throw Unauthorized`() = runTest {
        val backend = GReaderBackend(
            apiClient = GReaderApiClient(okHttp, AccountCredentialsUpdater { _, _, _ -> true }),
            nowMs = { 1_704_067_200_000L },
        )
        val account = testAccount(token = "tok_main")

        // 1. readStream truncated across MAX_READ_ID_PAGES (3) -> truncatedLocations = {FEED}, authoritativeLocations = empty
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"000000000000000a"}]}""",
            ),
        ) // unread
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"000000000000000b"}]}""",
            ),
        ) // starred
        // 3 read pages each returning continuation -> readStream.truncated == true
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[{"id":"1"}],"continuation":"c1"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[{"id":"2"}],"continuation":"c2"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[{"id":"3"}],"continuation":"c3"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"items":[]}""")) // stream/items/contents

        val syncRes = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
        )
        assertTrue(syncRes.authoritativeLocations.isEmpty())
        assertEquals(setOf(com.epod.reader.backends.model.NormalizedArticleLocation.FEED), syncRes.truncatedLocations)

        // 2. GReaderTabSyncExtras stripped tag:google.com,2005:reader/item/ prefix!
        val extrasJson = syncRes.updatedExtrasJson!!
        assertFalse("Prefix should be stripped from GReaderTabSyncExtras", extrasJson.contains(GReaderIdCodec.ITEM_PREFIX))
        assertTrue(extrasJson.contains("000000000000000a"))
        assertTrue(extrasJson.contains("000000000000000b"))

        // Incremental sync accepts BOTH new stripped extras and legacy full-URI extras without re-fetching 000000000000000a/b
        val step1ReqCount = serverRequestCount()
        repeat(step1ReqCount) { server.takeRequest() }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[{"id":"000000000000000a","timestampUsec":"1000"}]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[{"id":"000000000000000b"}]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}""")) // read
        val deltaCompact = backend.syncFeed(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                lastSyncWatermark = syncRes.syncWatermarkIsoOrMs,
                backfillCompleted = true,
                providerExtrasJson = extrasJson,
            ),
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = setOf("tag:google.com,2005:reader/item/000000000000000a"),
        )
        assertTrue(deltaCompact.items.isEmpty()) // Did not re-fetch already known compact IDs!

        val legacyExtras = """{"initialized":true,"lastUnreadIds":["${GReaderIdCodec.ITEM_PREFIX}000000000000000a"],"lastStarredIds":["${GReaderIdCodec.ITEM_PREFIX}000000000000000b"]}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[{"id":"000000000000000a","timestampUsec":"1000"}]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[{"id":"000000000000000b"}]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
        val deltaLegacy = backend.syncFeed(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                lastSyncWatermark = syncRes.syncWatermarkIsoOrMs,
                backfillCompleted = true,
                providerExtrasJson = legacyExtras,
            ),
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = setOf("tag:google.com,2005:reader/item/000000000000000a"),
        )
        assertTrue(deltaLegacy.items.isEmpty())

        // 3. loadMoreFeedHistory uses countPerPage = 100
        val beforeLoadMoreCount = serverRequestCount()
        repeat(beforeLoadMoreCount - step1ReqCount) { server.takeRequest() }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
        backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(accountId = account.id.value, historyCursor = "c1"),
            knownRemoteIds = emptySet(),
        )
        val loadMoreReqCount = serverRequestCount() - beforeLoadMoreCount
        val reqs = (0 until loadMoreReqCount).map { server.takeRequest().path!! }
        assertTrue(reqs.any { it.contains("/stream/items/ids") && it.contains("n=100") })

        // 4. Off-origin redirect on ClientLogin / edit-tag throws BackendException.Unauthorized even without StrictTransportGuard
        val plainClient = OkHttpClient.Builder().build()
        try {
            val plainApi = GReaderApiClient(plainClient, AccountCredentialsUpdater { _, _, _ -> true })
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", offOriginServer.url("/accounts/ClientLogin").toString()),
            )
            offOriginServer.enqueue(MockResponse().setResponseCode(200).setBody("Auth=hijacked"))
            val loginRedirectErr = runCatching {
                plainApi.clientLogin(baseUrl(), "alice", "secret", attachLocalProbeTag = false)
            }.exceptionOrNull()
            assertTrue(loginRedirectErr is BackendException.Unauthorized)

            server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_ok"))
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", offOriginServer.url("/reader/api/0/edit-tag").toString()),
            )
            offOriginServer.enqueue(MockResponse().setResponseCode(200).setBody("OK"))
            val editRedirectErr = runCatching {
                plainApi.editTag(
                    account = account,
                    canonicalToOriginalIds = mapOf("tag:google.com,2005:reader/item/0000000000000001" to listOf("1")),
                    addTag = GReaderBackend.STATE_READ,
                    removeTag = null,
                )
            }.exceptionOrNull()
            assertTrue(editRedirectErr is BackendException.Unauthorized)
        } finally {
            plainClient.dispatcher.executorService.shutdown()
            plainClient.connectionPool.evictAll()
        }
    }

    @Test
    fun `setFavorite mutates STATE_STARRED tag and maps permanent 400 and transient 503 failures`() = runTest {
        val backend = GReaderBackend(GReaderApiClient(okHttp, AccountCredentialsUpdater { _, _, _ -> true }))
        val account = testAccount(token = "auth_tok")
        val itemId = "tag:google.com,2005:reader/item/0000000000000042"

        // 1. setFavorite(true) adds STATE_STARRED and returns knownOpaqueTagsJson
        server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_fav"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK"))
        val favRes = backend.setFavorite(account, itemId, isFavorite = true, knownOpaqueTagsJson = """["keep"]""")
        assertEquals("""["keep"]""", favRes)
        assertEquals("/reader/api/0/token", server.takeRequest().path)
        val starBody = server.takeRequest().body.readUtf8()
        assertTrue(starBody.contains("a=user%2F-%2Fstate%2Fcom.google%2Fstarred"))
        assertFalse(starBody.contains("r="))

        // 2. setFavorite(false) removes STATE_STARRED reusing cached write token
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK"))
        val unfavRes = backend.setFavorite(account, itemId, isFavorite = false, knownOpaqueTagsJson = """["keep"]""")
        assertEquals("""["keep"]""", unfavRes)
        val unstarBody = server.takeRequest().body.readUtf8()
        assertTrue(unstarBody.contains("r=user%2F-%2Fstate%2Fcom.google%2Fstarred"))
        assertFalse(unstarBody.contains("a="))

        // 3. Permanent HTTP 400 (after T refresh) throws BackendException.PermanentProtocol(400)
        server.enqueue(MockResponse().setResponseCode(400).setBody("Bad item"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_fav_2"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("Bad item"))
        val permErr = runCatching {
            backend.setFavorite(account, itemId, isFavorite = true, knownOpaqueTagsJson = "[]")
        }.exceptionOrNull()
        assertTrue(permErr is BackendException.PermanentProtocol && permErr.statusCode == 400)
        repeat(3) { server.takeRequest() }

        // 4. Transient HTTP 503 throws BackendException.TransientServer(503)
        server.enqueue(MockResponse().setResponseCode(503))
        val transErr = runCatching {
            backend.setFavorite(account, itemId, isFavorite = true, knownOpaqueTagsJson = "[]")
        }.exceptionOrNull()
        assertTrue(transErr is BackendException.TransientServer && transErr.statusCode == 503)
        assertEquals(7, serverRequestCount())
    }

    @Test
    fun `incremental syncFeed computes otSeconds and thresholdUsec and fetches only delta unread, starred, and read items`() = runTest {
        val responses = ArrayDeque<String>()
        val recordedReqs = ArrayList<Pair<String, String>>()
        val callFactory = InMemoryCallFactory { req ->
            val path = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: "")
            recordedReqs += path to readRequestBodyUtf8(req)
            inMemoryJsonResponse(req, body = responses.removeFirst())
        }
        val backend = GReaderBackend(
            apiClient = GReaderApiClient(
                callFactory,
                AccountCredentialsUpdater { _, _, _ -> true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ),
            nowMs = { 1_704_067_500_000L },
        )
        val inMemBase = "https://greader.example/api/greader.php"
        val account = testAccount(token = "tok_inc").let { acc ->
            acc.copy(
                serverHost = "greader.example",
                credentials = (acc.credentials as AuthCredentials.GReaderAuth).copy(serverBaseUrl = inMemBase),
            )
        }
        // prevWatermark = 2024-01-01T00:00:00Z (1_704_067_200_000 ms) -> ot = 1_704_067_080 s; thresholdUsec = 1_704_067_080_000_000
        val prevState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = "2024-01-01T00:00:00Z",
            backfillCompleted = true,
            providerExtrasJson = """{"initialized":true,"lastUnreadIds":["0000000000000001","0000000000000002"],"lastStarredIds":["0000000000000003"]}""",
        )

        responses += """{"subscriptions":[]}"""
        responses += """{
            "itemRefs":[
                {"id":"0000000000000001","timestampUsec":"1704067000000000"},
                {"id":"0000000000000002","timestampUsec":"1704067090000000"},
                {"id":"0000000000000004","timestampUsec":"1704066000000000"}
            ]
        }""" // unread: #1 skipped (< thresholdUsec & known), #2 fetched (>= thresholdUsec), #4 fetched (new unread)
        responses += """{"itemRefs":[{"id":"0000000000000003"},{"id":"0000000000000005"}]}""" // starred: #3 skipped (known), #5 fetched (newly starred)
        responses += """{"itemRefs":[{"id":"0000000000000006"}]}""" // read since otSeconds -> #6 fetched
        responses += """{
            "items":[
                {"id":"tag:google.com,2005:reader/item/0000000000000006","title":"Read 6","summary":{"content":"<p>6</p>"}},
                {"id":"tag:google.com,2005:reader/item/0000000000000002","title":"Unread 2","summary":{"content":"<p>2</p>"}},
                {"id":"tag:google.com,2005:reader/item/0000000000000004","title":"Unread 4","summary":{"content":"<p>4</p>"}},
                {"id":"tag:google.com,2005:reader/item/0000000000000005","title":"Starred 5","summary":{"content":"<p>5</p>"}}
            ]
        }"""

        val res = backend.syncFeed(
            account = account,
            syncState = prevState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = setOf(
                "tag:google.com,2005:reader/item/0000000000000001",
                "tag:google.com,2005:reader/item/0000000000000002",
            ),
        )
        assertTrue(res.authoritativeLocations.isEmpty())
        assertEquals(
            setOf(
                "tag:google.com,2005:reader/item/0000000000000002",
                "tag:google.com,2005:reader/item/0000000000000004",
                "tag:google.com,2005:reader/item/0000000000000005",
                "tag:google.com,2005:reader/item/0000000000000006",
            ),
            res.items.map { it.remoteId }.toSet(),
        )
        assertEquals(
            setOf(
                "tag:google.com,2005:reader/item/0000000000000001",
                "tag:google.com,2005:reader/item/0000000000000002",
                "tag:google.com,2005:reader/item/0000000000000004",
            ),
            res.authoritativeUnreadRemoteIds,
        )
        assertEquals(
            setOf(
                "tag:google.com,2005:reader/item/0000000000000003",
                "tag:google.com,2005:reader/item/0000000000000005",
            ),
            res.authoritativeStarredRemoteIds,
        )

        assertEquals(5, recordedReqs.size)
        val readReqPath = recordedReqs[3].first
        assertTrue(readReqPath.contains("ot=1704067080"))
        val contentsBody = recordedReqs[4].second
        assertFalse(contentsBody.contains("0000000000000001"))
        assertFalse(contentsBody.contains("0000000000000003"))
        assertTrue(contentsBody.contains("0000000000000002"))
        assertTrue(contentsBody.contains("0000000000000004"))
        assertTrue(contentsBody.contains("0000000000000005"))
        assertTrue(contentsBody.contains("0000000000000006"))
    }

    @Test
    fun `loadMoreFeedHistory skips known page 1 to return page 2, guards duplicate continuation, and stops on historyExhausted`() = runTest {
        val responses = ArrayDeque<String>()
        var requestCount = 0
        val callFactory = InMemoryCallFactory { req ->
            requestCount++
            inMemoryJsonResponse(req, body = responses.removeFirst())
        }
        val backend = GReaderBackend(
            GReaderApiClient(
                callFactory,
                AccountCredentialsUpdater { _, _, _ -> true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ),
        )
        val inMemBase = "https://greader.example/api/greader.php"
        val account = testAccount(token = "tok_hist").let { acc ->
            acc.copy(
                serverHost = "greader.example",
                credentials = (acc.credentials as AuthCredentials.GReaderAuth).copy(serverBaseUrl = inMemBase),
            )
        }
        val knownId = "tag:google.com,2005:reader/item/0000000000000001"
        val newId = "tag:google.com,2005:reader/item/0000000000000002"

        // 1. Page 1 contains only knownId -> skips to page 2 and returns newId with nextCursor = cont_p3
        responses += """{"subscriptions":[]}"""
        responses += """{"itemRefs":[{"id":"0000000000000001"}],"continuation":"cont_p2"}"""
        responses += """{"itemRefs":[{"id":"0000000000000002"}],"continuation":"cont_p3"}"""
        responses += """{"items":[{"id":"$newId","title":"Page 2 Item","summary":{"content":"<p>P2</p>"}}]}"""
        val batch1 = backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                historyCursor = "cont_p1",
                historyPaginationInitialized = true,
            ),
            knownRemoteIds = setOf(knownId),
        )
        assertEquals(listOf(newId), batch1.items.map { it.remoteId })
        assertEquals("cont_p3", batch1.nextCursor)
        assertEquals(4, requestCount)

        // 2. Duplicate continuation loop guard: server returns same continuation "cont_dup" -> stops cleanly with nextCursor = null
        responses += """{"subscriptions":[]}"""
        responses += """{"itemRefs":[{"id":"0000000000000001"}],"continuation":"cont_dup"}"""
        val dupBatch = backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                historyCursor = "cont_dup",
                historyPaginationInitialized = true,
            ),
            knownRemoteIds = setOf(knownId),
        )
        assertTrue(dupBatch.items.isEmpty())
        assertNull(dupBatch.nextCursor)
        assertEquals(6, requestCount)

        // 3. historyExhausted or null cursor after initialization short-circuits with 0 HTTP requests
        val exhaustedBatch = backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                historyCursor = "cont_p3",
                historyPaginationInitialized = true,
                historyExhausted = true,
            ),
            knownRemoteIds = emptySet(),
        )
        assertTrue(exhaustedBatch.items.isEmpty())
        assertNull(exhaustedBatch.nextCursor)
        assertEquals(6, requestCount)
    }

    @Test
    fun `concurrent 401 responses coalesce into a single ClientLogin and credentialsUpdater call`() = runTest {
        val loginCalls = AtomicInteger(0)
        val bothInitial401Entered = CountDownLatch(2)
        val authHeaders = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/accounts/ClientLogin") {
                    loginCalls.incrementAndGet()
                    return MockResponse().setResponseCode(200).setBody("""{"Auth":"coalesced_fresh_tok"}""")
                }
                val auth = request.getHeader("Authorization").orEmpty()
                authHeaders.add(auth)
                if (auth == "GoogleLogin auth=stale_concurrent_tok") {
                    bothInitial401Entered.countDown()
                    assertTrue(bothInitial401Entered.await(5, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(401)
                }
                return when {
                    path.startsWith("/reader/api/0/subscription/list") ->
                        MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}""")
                    path.startsWith("/reader/api/0/stream/items/ids") ->
                        MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val updater = AccountCredentialsUpdater { id, _, creds ->
            synchronized(updatedCreds) {
                updatedCreds.add(id to (creds as AuthCredentials.GReaderAuth))
            }
            true
        }
        val api = GReaderApiClient(okHttp, updater)
        val account = testAccount(token = "stale_concurrent_tok")

        val (subs, ids) = coroutineScope {
            val d1 = async { api.listSubscriptions(account) }
            val d2 = async { api.fetchItemIds(account, GReaderBackend.STREAM_READING_LIST) }
            d1.await() to d2.await()
        }

        assertTrue(subs.isEmpty())
        assertTrue(ids.ids.isEmpty())
        assertEquals(1, loginCalls.get())
        assertEquals(1, updatedCreds.size)
        assertEquals("coalesced_fresh_tok", updatedCreds.single().second.authToken)
        assertEquals(5, serverRequestCount())
        assertEquals(2, authHeaders.count { it == "GoogleLogin auth=coalesced_fresh_tok" })
    }

    @Test
    fun `createGReaderProvider with production StrictTransportGuardInterceptor allows ClientLogin probe and blocks untagged sync until registered`() = runTest {
        var isOriginRegistered = false
        val prodClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname.equals("freshrss.lan", ignoreCase = true)) {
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
                            host.equals("freshrss.lan", ignoreCase = true) &&
                            port == server.port
                    },
                    allowLoopbackHttpForTest = false,
                ),
            )
            .build()

        try {
            val provider = createGReaderProvider(
                callFactory = prodClient,
                credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> true },
            )
            val lanBaseUrl = "http://freshrss.lan:${server.port}"

            // 1. authenticate() succeeds against http://freshrss.lan:<port> via LocalOriginAuthProbeTag even before registration
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"Auth":"lan_probe_tok"}"""))
            val authRes = provider.authenticate(
                AuthSubmission.GReader(
                    preset = GReaderPreset.CUSTOM,
                    serverUrl = lanBaseUrl,
                    username = "alice",
                    password = "secret",
                ),
            )
            assertTrue(authRes is AuthVerificationResult.Success)
            val account = AccountRecord(
                id = AccountId("gr_lan"),
                provider = ProviderType.GREADER,
                displayLabel = "alice",
                serverHost = "freshrss.lan",
                credentials = (authRes as AuthVerificationResult.Success).credentials,
            )

            // 2. Untagged syncFeed fails while origin is still unregistered
            val unregisteredErr = runCatching {
                provider.feedBackend()!!.syncFeed(
                    account = account,
                    syncState = null,
                    forceFullSync = true,
                    feedWindowCutoffMs = 0L,
                )
            }.exceptionOrNull()
            assertTrue(unregisteredErr is BackendException.Network && unregisteredErr.cause is IOException)
            assertEquals(1, serverRequestCount())

            // 3. Register origin -> untagged syncFeed succeeds cleanly
            isOriginRegistered = true
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
            val syncRes = provider.feedBackend()!!.syncFeed(
                account = account,
                syncState = null,
                forceFullSync = true,
                feedWindowCutoffMs = 0L,
            )
            assertTrue(syncRes.items.isEmpty())
            assertEquals(5, serverRequestCount())
        } finally {
            prodClient.dispatcher.executorService.shutdown()
            prodClient.connectionPool.evictAll()
        }
    }

    @Test
    fun `incremental syncFeed preserves all-digit 16-hex IDs starting with 1-9 across extras roundtrip without re-fetching contents`() = runTest {
        val backend = GReaderBackend(
            GReaderApiClient(okHttp, AccountCredentialsUpdater { _, _, _ -> true }),
            nowMs = { 1_704_067_200_000L },
        )
        val account = testAccount()
        val dec1 = java.lang.Long.parseUnsignedLong("9123456789012345", 16).toString()
        val dec2 = "1152921504606846976"
        val fullDigitHex1 = "tag:google.com,2005:reader/item/9123456789012345"
        val fullDigitHex2 = "tag:google.com,2005:reader/item/1000000000000000"

        // 1. Initial sync converts decimal itemRefs to 9123456789012345 / 1000000000000000 and stores stripped suffixes
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"$dec1","timestampUsec":"1704067000000000"}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"$dec2","timestampUsec":"1704067000000000"}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"items":[{"id":"$fullDigitHex1","title":"Hex1","summary":{"content":"<p>h1</p>"}},{"id":"$fullDigitHex2","title":"Hex2","summary":{"content":"<p>h2</p>"}}]}""",
            ),
        )
        val initial = backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
        assertEquals(setOf(fullDigitHex1, fullDigitHex2), initial.items.map { it.remoteId }.toSet())

        // 2. Incremental sync with unchanged old timestamps decodes all-digit hex IDs verbatim -> ZERO /stream/items/contents calls!
        val incState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = initial.syncWatermarkIsoOrMs,
            backfillCompleted = true,
            providerExtrasJson = initial.updatedExtrasJson!!,
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"$dec1","timestampUsec":"1704067000000000"}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"itemRefs":[{"id":"$dec2","timestampUsec":"1704067000000000"}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
        // Notice no contents response queued; if decoded wrong as decimal it would issue a 10th request and fail!
        val delta = backend.syncFeed(
            account = account,
            syncState = incState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = setOf(fullDigitHex1),
        )
        assertTrue(delta.items.isEmpty())
        assertEquals(9, serverRequestCount())
    }

    @Test
    fun `syncFeed fetches unread oldest-first with r=o across maxUnreadIdPages, sorts timestampUsec asc, streams 100-item chunks, recovers missing knownLocal unread, and fetchArticlesHtmlByIds works`() = runTest {
        val responses = ArrayDeque<String>()
        val recordedReqs = ArrayList<Pair<String, String>>()
        val callFactory = InMemoryCallFactory { req ->
            val path = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: "")
            recordedReqs += path to readRequestBodyUtf8(req)
            inMemoryJsonResponse(req, body = responses.removeFirst())
        }
        val backend = GReaderBackend(
            GReaderApiClient(
                callFactory,
                AccountCredentialsUpdater { _, _, _ -> true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ),
            nowMs = { 1_704_067_200_000L },
            maxUnreadIdPages = 3,
        )
        val inMemBase = "https://greader.example/api/greader.php"
        val account = testAccount(token = "tok_stream").let { acc ->
            acc.copy(
                serverHost = "greader.example",
                credentials = (acc.credentials as AuthCredentials.GReaderAuth).copy(serverBaseUrl = inMemBase),
            )
        }

        // 1. Bootstrap with 3 unread pages (exact cap) -> NOT truncated on exact cap completion; verify r=o and ordering unread before read
        responses += """{"subscriptions":[]}"""
        for (page in 1..3) {
            val hexId = "%016x".format(page)
            val contJson = if (page < 3) ""","continuation":"u_cont_$page"""" else ""
            val usec = (1_704_000_000L + (4 - page) * 100L) * 1_000_000L // intentionally reverse order in page stream to verify fallback sort!
            responses += """{"itemRefs":[{"id":"$hexId","timestampUsec":"$usec"}]$contJson}"""
        }
        responses += """{"itemRefs":[]}""" // starred
        responses += """{"itemRefs":[{"id":"00000000000000ff"}]}""" // read
        responses += """{"items":[
            {"id":"tag:google.com,2005:reader/item/0000000000000003","title":"Oldest","summary":{"content":"<p>Oldest</p>"}},
            {"id":"tag:google.com,2005:reader/item/00000000000000ff","title":"Read","summary":{"content":"<p>Read</p>"},"categories":["user/-/state/com.google/read"]}
        ]}"""

        val streamedChunks = ArrayList<List<com.epod.reader.backends.model.NormalizedDocument>>()
        val bootRes = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
            onHtmlChunk = { chunk -> streamedChunks.add(chunk) },
        )
        assertTrue(bootRes.truncatedLocations.isEmpty())
        assertTrue(streamedChunks.single().all { !it.htmlContent.isNullOrBlank() })
        assertTrue(bootRes.items.all { it.htmlContent == null })

        // Verify r=o on unread stream calls and unread-oldest-first before readIds in contents POST body
        val unreadReqs = recordedReqs.filter { it.first.contains("stream/items/ids") && it.first.contains("xt=") }
        assertEquals(3, unreadReqs.size)
        assertTrue(unreadReqs.all { it.first.contains("r=o") })
        val contentsBody = recordedReqs.last { it.first.contains("stream/items/contents") }.second
        val oldestPos = contentsBody.indexOf("0000000000000003")
        val newestUnreadPos = contentsBody.indexOf("0000000000000001")
        val readPos = contentsBody.indexOf("00000000000000ff")
        assertTrue(oldestPos in 0 until newestUnreadPos && newestUnreadPos < readPos)

        // 2. Incremental recovers unread item present in prevExtras.lastUnreadIds when absent from knownLocalFeedRemoteIds, and fetchArticlesHtmlByIds batches contents
        val deltaState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = bootRes.syncWatermarkIsoOrMs,
            backfillCompleted = true,
            providerExtrasJson = """{"initialized":true,"lastUnreadIds":["0000000000000001","0000000000000002"],"lastStarredIds":[]}""",
        )
        responses += """{"subscriptions":[]}"""
        responses += """{"itemRefs":[{"id":"0000000000000001","timestampUsec":"1000"},{"id":"0000000000000002","timestampUsec":"2000"}]}"""
        responses += """{"itemRefs":[]}"""
        responses += """{"itemRefs":[]}"""
        responses += """{"items":[{"id":"tag:google.com,2005:reader/item/0000000000000002","title":"Recovered","content":{"content":"<p>Recovered</p>"}}]}"""
        val recoveredRes = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = deltaState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = setOf("tag:google.com,2005:reader/item/0000000000000001"),
        )
        assertEquals(listOf("tag:google.com,2005:reader/item/0000000000000002"), recoveredRes.items.map { it.remoteId })

        responses += """{"items":[{"id":"tag:google.com,2005:reader/item/0000000000000001","title":"Bulk","content":{"content":"<p>TopUp</p>"}}]}"""
        val topUp = backend.asFeedBackend().fetchArticlesHtmlByIds(
            account,
            listOf("tag:google.com,2005:reader/item/0000000000000001"),
        )
        assertEquals(listOf("<p>TopUp</p>"), topUp.map { it.htmlContent })
    }

    @Test
    fun `syncFeed unread up to maxStoredExtraIds stores all IDs in extras and incremental skips churn without refetch`() = runTest {
        val allHexIds = (1..12).map { it.toString(16).padStart(16, '0') }
        val knownLocalSet = allHexIds.mapTo(HashSet(allHexIds.size)) { "${GReaderIdCodec.ITEM_PREFIX}$it" }
        val recordedPaths = ArrayList<String>()
        val callFactory = InMemoryCallFactory { req ->
            val p = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: "")
            recordedPaths += p
            when {
                p.contains("subscription/list") -> inMemoryJsonResponse(req, body = """{"subscriptions":[]}""")
                p.contains("stream/items/ids") && p.contains("xt=") -> {
                    val pageIdx = req.url.queryParameter("c")?.removePrefix("p")?.toIntOrNull() ?: 0
                    val start = pageIdx * 5
                    val end = minOf(start + 5, allHexIds.size)
                    val refs = (start until end).joinToString(",", "[", "]") { idx ->
                        val hex = allHexIds[idx]
                        val usec = (1_704_000_000L + idx) * 1_000_000L
                        """{"id":"$hex","timestampUsec":"$usec"}"""
                    }
                    val cont = if (end < allHexIds.size) ""","continuation":"p${pageIdx + 1}"""" else ""
                    inMemoryJsonResponse(req, body = """{"itemRefs":$refs$cont}""")
                }
                p.contains("stream/items/ids") -> inMemoryJsonResponse(req, body = """{"itemRefs":[]}""")
                p.contains("stream/items/contents") -> {
                    val body = readRequestBodyUtf8(req)
                    val ids = body.split("&")
                        .filter { it.startsWith("i=") }
                        .map { java.net.URLDecoder.decode(it.removePrefix("i="), "UTF-8") }
                    val itemsJson = ids.joinToString(",", "[", "]") { cid ->
                        """{"id":"$cid","title":"Item","summary":{"content":"<p>Body</p>"}}"""
                    }
                    inMemoryJsonResponse(req, body = """{"items":$itemsJson}""")
                }
                else -> inMemoryJsonResponse(req, code = 404, body = "")
            }
        }
        val backend = GReaderBackend(
            apiClient = GReaderApiClient(
                callFactory,
                AccountCredentialsUpdater { _, _, _ -> true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ),
            nowMs = { 1_704_067_500_000L },
            maxUnreadIdPages = 4,
            maxStoredExtraIds = 15,
        )
        val inMemBase = "https://greader.example/api/greader.php"
        val account = testAccount(token = "tok_12k").let { acc ->
            acc.copy(
                serverHost = "greader.example",
                credentials = (acc.credentials as AuthCredentials.GReaderAuth).copy(serverBaseUrl = inMemBase),
            )
        }

        // 1. Bootstrap sync with knownLocal = emptySet() fetches all 12 unread items and stores all 12 in lastUnreadIds (<= 15 cap)
        val boot = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
        )
        assertEquals(12, boot.items.size)
        val extras = com.epod.reader.backends.common.SharedJson.json.decodeFromString(
            com.epod.reader.backends.greader.GReaderTabSyncExtras.serializer(),
            boot.updatedExtrasJson!!,
        )
        assertEquals(12, extras.lastUnreadIds.size)

        val bootReqCount = recordedPaths.size

        // 2. Incremental sync with watermark newer than all items (2024-01-01T00:00:00Z = 1_704_067_200_000 ms > 1_704_000_012_000 ms)
        // must send ZERO stream/items/contents requests both with knownLocalFeedRemoteIds populated and empty!
        val incState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = "2024-01-01T00:00:00Z",
            backfillCompleted = true,
            providerExtrasJson = boot.updatedExtrasJson,
        )
        val incKnown = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = incState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = knownLocalSet,
        )
        assertTrue(incKnown.items.isEmpty())
        val incKnownReqs = recordedPaths.drop(bootReqCount)
        assertTrue(incKnownReqs.none { it.contains("stream/items/contents") })

        val incEmptyLocal = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = incState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = emptySet(),
        )
        assertTrue(incEmptyLocal.items.isEmpty())
        val incEmptyReqs = recordedPaths.drop(bootReqCount + incKnownReqs.size)
        assertTrue(incEmptyReqs.none { it.contains("stream/items/contents") })
    }

    @Test
    fun `ClientLogin and edit-tag abort cross-origin 307 and 308 redirects before second host receives request`() = runTest {
        val api = GReaderApiClient(okHttp, AccountCredentialsUpdater { _, _, _ -> true })
        val account = testAccount(token = "valid_tok")

        // 1. ClientLogin 307 redirect to different origin (different port on loopback)
        server.enqueue(
            MockResponse()
                .setResponseCode(307)
                .addHeader("Location", offOriginServer.url("/steal-login").toString()),
        )
        val loginErr = runCatching {
            api.clientLogin(
                baseUrl = baseUrl(),
                username = "alice",
                password = "super-secret-password",
            )
        }.exceptionOrNull()
        assertNotNull(loginErr)
        assertEquals(0, offOriginRequestCount())

        // 2. edit-tag 308 redirect to different origin after token fetch
        server.enqueue(MockResponse().setResponseCode(200).setBody("write_tok_xyz"))
        server.enqueue(
            MockResponse()
                .setResponseCode(308)
                .addHeader("Location", offOriginServer.url("/steal-edit-tag").toString()),
        )
        val cid = "tag:google.com,2005:reader/item/0000000000000001"
        val editOutcome = runCatching {
            api.editTag(
                account = account,
                canonicalToOriginalIds = mapOf(cid to listOf(cid)),
                addTag = "user/-/state/com.google/read",
                removeTag = null,
            )
        }
        assertTrue(
            editOutcome.isFailure || editOutcome.getOrNull()?.succeededRemoteIds.orEmpty().isEmpty(),
        )
        assertEquals(0, offOriginRequestCount())
    }

    @Test
    fun `refreshAuthTokenAfter401 CAS rejection evicts cached token and throws Unauthorized`() = runTest {
        var allowCas = false
        val api = GReaderApiClient(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> allowCas },
        )
        val account = testAccount(token = "old_tok")

        // 401 -> ClientLogin returns fresh_tok -> CAS returns false -> Unauthorized (no retry with fresh_tok)
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(200).setBody("Auth=fresh_tok\n"))

        val err = runCatching { api.listSubscriptions(account) }.exceptionOrNull()
        assertTrue("Expected Unauthorized on CAS rejection, got $err", err is BackendException.Unauthorized)
        assertEquals(2, serverRequestCount())

        // Subsequent call must NOT use cached fresh_tok (it was evicted)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        api.listSubscriptions(account)
        server.takeRequest() // 401
        server.takeRequest() // ClientLogin
        val nextReq = server.takeRequest()
        assertEquals("GoogleLogin auth=old_tok", nextReq.getHeader("Authorization"))
    }

    @Test
    fun `incremental GReader sync retains previous watermark when unread or read stream is truncated`() = runTest {
        val callFactory = InMemoryCallFactory { req ->
            val p = req.url.encodedPath
            when {
                p.startsWith("/api/greader.php/reader/api/0/subscription/list") ->
                    inMemoryJsonResponse(req, body = """{"subscriptions":[]}""")
                p.startsWith("/api/greader.php/reader/api/0/stream/items/ids") &&
                    req.url.queryParameter("xt") == "user/-/state/com.google/read" -> {
                    val c = req.url.queryParameter("c")?.toIntOrNull() ?: 0
                    inMemoryJsonResponse(req, body = """{"itemRefs":[],"continuation":"${c + 1}"}""")
                }
                else -> inMemoryJsonResponse(req, body = """{"itemRefs":[]}""")
            }
        }
        val backend = GReaderBackend(
            apiClient = GReaderApiClient(
                callFactory,
                AccountCredentialsUpdater { _, _, _ -> true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ),
            nowMs = { 1_704_067_500_000L },
        )
        val inMemBase = "https://greader.example/api/greader.php"
        val account = testAccount().let { acc ->
            acc.copy(
                serverHost = "greader.example",
                credentials = (acc.credentials as AuthCredentials.GReaderAuth).copy(serverBaseUrl = inMemBase),
            )
        }
        val prevWatermark = "2024-01-01T00:00:00Z"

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
}
