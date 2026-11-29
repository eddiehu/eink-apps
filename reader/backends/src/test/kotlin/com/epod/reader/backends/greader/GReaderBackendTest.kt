package com.epod.reader.backends.greader

import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GReaderBackendTest {
    private lateinit var server: MockWebServer
    private lateinit var okHttp: OkHttpClient
    private val updatedCreds = mutableListOf<Pair<AccountId, AuthCredentials.GReaderAuth>>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        updatedCreds.clear()
        okHttp = OkHttpClient.Builder()
            .addNetworkInterceptor(
                StrictTransportGuardInterceptor(
                    isLocalCleartextOriginAllowed = { _, _, _ -> false },
                    allowLoopbackHttpForTest = true,
                ),
            )
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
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
    }

    @Test
    fun `ClientLogin parses JSON and Auth= text fallback and handles 401 and 403 unauthorized`() = runTest {
        val provider = createGReaderProvider(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { id, creds ->
                updatedCreds.add(id to (creds as AuthCredentials.GReaderAuth))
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
        val updater = AccountCredentialsUpdater { id, creds ->
            updatedCreds.add(id to (creds as AuthCredentials.GReaderAuth))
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
            credentialsUpdater = AccountCredentialsUpdater { id, creds ->
                updatedCreds.add(id to (creds as AuthCredentials.GReaderAuth))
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
            apiClient = GReaderApiClient(okHttp, AccountCredentialsUpdater { _, _ -> }),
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
        val recordedMethods = mutableListOf<Pair<String, String>>()
        while (true) {
            val req = runCatching { server.takeRequest(10, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
                ?: break
            recordedMethods.add(req.method!! to req.path!!)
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
            apiClient = GReaderApiClient(okHttp, AccountCredentialsUpdater { _, _ -> }),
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
        val step1ReqCount = server.requestCount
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
        )
        assertTrue(deltaLegacy.items.isEmpty())

        // 3. loadMoreFeedHistory uses countPerPage = 100
        val beforeLoadMoreCount = server.requestCount
        repeat(beforeLoadMoreCount - step1ReqCount) { server.takeRequest() }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"subscriptions":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"itemRefs":[]}"""))
        backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(accountId = account.id.value, historyCursor = "c1"),
            knownRemoteIds = emptySet(),
        )
        val loadMoreReqCount = server.requestCount - beforeLoadMoreCount
        val reqs = (0 until loadMoreReqCount).map { server.takeRequest().path!! }
        assertTrue(reqs.any { it.contains("/stream/items/ids") && it.contains("n=100") })

        // 4. Off-origin redirect on ClientLogin / edit-tag throws BackendException.Unauthorized even without StrictTransportGuard
        val offOriginServer = MockWebServer()
        offOriginServer.start()
        try {
            val plainClient = OkHttpClient.Builder().build()
            val plainApi = GReaderApiClient(plainClient, AccountCredentialsUpdater { _, _ -> })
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
            offOriginServer.shutdown()
        }
    }
}
