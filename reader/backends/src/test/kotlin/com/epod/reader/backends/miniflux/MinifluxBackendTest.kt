package com.epod.reader.backends.miniflux

import com.epod.reader.backends.InMemoryAccountExtrasStore
import com.epod.reader.backends.InMemoryCallFactory
import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.AuthorizedLocalOriginTag
import com.epod.reader.backends.api.DefaultBackendRegistry
import com.epod.reader.backends.api.LocalOriginAuthProbeTag
import com.epod.reader.backends.api.SameOriginOnlyTag
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.inMemoryJsonResponse
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.readRequestBodyUtf8
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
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

class MinifluxBackendTest {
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
        id: String = "mf_1",
        token: String = "mf_api_key_secret",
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
    fun `MinifluxUrlNormalizer strips v1 suffixes, enforces HTTPS on public hosts, and rejects unsafe URLs`() {
        assertEquals(
            "https://reader.miniflux.app",
            (MinifluxUrlNormalizer.validateAndNormalize("reader.miniflux.app") as MinifluxUrlNormalizer.Result.Valid).normalizedUrl,
        )
        assertEquals(
            "https://reader.miniflux.app",
            (MinifluxUrlNormalizer.validateAndNormalize("https://reader.miniflux.app/v1/") as MinifluxUrlNormalizer.Result.Valid).normalizedUrl,
        )
        assertEquals(
            "https://rss.example.com/miniflux",
            (MinifluxUrlNormalizer.validateAndNormalize("https://rss.example.com/miniflux/v1/me") as MinifluxUrlNormalizer.Result.Valid).normalizedUrl,
        )
        assertEquals(
            "https://rss.example.com/v1-miniflux",
            (MinifluxUrlNormalizer.validateAndNormalize("https://rss.example.com/v1-miniflux/") as MinifluxUrlNormalizer.Result.Valid).normalizedUrl,
        )
        // Local LAN / homelab cleartext HTTP allowed
        assertEquals(
            "http://miniflux.lan:8080",
            (MinifluxUrlNormalizer.validateAndNormalize("http://miniflux.lan:8080/v1") as MinifluxUrlNormalizer.Result.Valid).normalizedUrl,
        )
        assertEquals(
            "http://192.168.1.20:8080",
            (MinifluxUrlNormalizer.validateAndNormalize("http://192.168.1.20:8080/") as MinifluxUrlNormalizer.Result.Valid).normalizedUrl,
        )

        // Rejects public HTTP, credentials, query, fragment, non-http schemes, unspecified hosts
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("http://reader.miniflux.app") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("https://user:pass@reader.miniflux.app") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("https://@reader.miniflux.app") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("https://reader.miniflux.app?foo=bar") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("https://reader.miniflux.app#section") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("ftp://reader.miniflux.app") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("javascript:alert(1)") is MinifluxUrlNormalizer.Result.Invalid)
        assertTrue(MinifluxUrlNormalizer.validateAndNormalize("http://0.0.0.0:8080") is MinifluxUrlNormalizer.Result.Invalid)
    }

    @Test
    fun `MinifluxProvider authenticates via v1 me with probe tag, same-origin tag, and maps errors`() = runTest {
        val captured = ArrayList<Request>()
        val callFactory = InMemoryCallFactory { req ->
            captured.add(req)
            when (req.header("X-Auth-Token")) {
                "good_key" -> inMemoryJsonResponse(req, 200, """{"id":7,"username":"alice","is_admin":false}""")
                "bad_key" -> inMemoryJsonResponse(req, 401, """{"error_message":"Access Unauthorized"}""")
                else -> inMemoryJsonResponse(req, 503, """{"error_message":"Server busy"}""")
            }
        }
        val provider = createMinifluxProvider(callFactory, InMemoryAccountExtrasStore())
        val authSpec = provider.descriptor.authSpec as AuthSpec.ServerTokenAuth
        assertEquals("https://reader.miniflux.app", authSpec.defaultServerUrl)
        assertEquals("API KEY", authSpec.tokenLabel)

        val ok = provider.authenticate(
            AuthSubmission.ServerToken(
                serverUrl = "http://miniflux.lan:8080/v1/",
                rawToken = "  good_key  ",
            ),
        )
        assertTrue(ok is AuthVerificationResult.Success)
        ok as AuthVerificationResult.Success
        assertEquals("alice", ok.displayLabel)
        assertEquals("miniflux.lan", ok.serverHost)
        val creds = ok.credentials as AuthCredentials.MinifluxAuth
        assertEquals("http://miniflux.lan:8080", creds.serverBaseUrl)
        assertEquals("alice", creds.username)
        assertEquals("good_key", creds.apiToken)

        val probeReq = captured.single()
        assertEquals("http://miniflux.lan:8080/v1/me", probeReq.url.toString())
        assertEquals("good_key", probeReq.header("X-Auth-Token"))
        assertNotNull(probeReq.tag(SameOriginOnlyTag::class.java))
        assertEquals(
            LocalOriginAuthProbeTag("http", "miniflux.lan", 8080),
            probeReq.tag(LocalOriginAuthProbeTag::class.java),
        )
        assertNull(probeReq.tag(AuthorizedLocalOriginTag::class.java))

        val unauth = provider.authenticate(
            AuthSubmission.ServerToken("http://miniflux.lan:8080", "bad_key"),
        )
        assertTrue(unauth is AuthVerificationResult.Failure && unauth.isUnauthorized)

        val transient = provider.authenticate(
            AuthSubmission.ServerToken("http://miniflux.lan:8080", "server_err"),
        )
        assertTrue(transient is AuthVerificationResult.Failure && !transient.isUnauthorized)

        val badUrl = provider.authenticate(
            AuthSubmission.ServerToken("http://public.example.com", "good_key"),
        )
        assertTrue(badUrl is AuthVerificationResult.Failure && !badUrl.isUnauthorized)
    }

    @Test
    fun `DefaultBackendRegistry registers native Miniflux provider for FEED with expected capabilities`() {
        val registry = DefaultBackendRegistry(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> true },
            accountExtrasStore = InMemoryAccountExtrasStore(),
        )
        val provider = registry.providerFor(ProviderType.MINIFLUX)
        assertEquals(ProviderType.MINIFLUX, provider.descriptor.provider)
        assertEquals(setOf(TabSlot.FEED), provider.descriptor.supportedTabs)
        assertTrue(provider.descriptor.authSpec is AuthSpec.ServerTokenAuth)
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!
        assertTrue(caps.supportsManualFullTextFetch)
        assertTrue(caps.supportsPerFeedAutoFullText)
        assertTrue(caps.supportsLoadMoreHistory)
        assertTrue(caps.supportsFavorites)
        assertTrue(caps.supportsFavicons)
        assertFalse(caps.supportsArchive)
        assertFalse(caps.supportsSaveUrl)
        assertTrue(registry.descriptorsForTab(TabSlot.FEED).any { it.provider == ProviderType.MINIFLUX })
        assertFalse(registry.descriptorsForTab(TabSlot.LATER).any { it.provider == ProviderType.MINIFLUX })
    }

    @Test
    fun `full sync maps feeds, crawler full-text, streams HTML chunks, strips returned html, and handles truncation`() = runTest {
        val extrasStore = InMemoryAccountExtrasStore()
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = extrasStore,
            nowMs = { 1_760_000_000_000L },
        )
        val account = testAccount()

        // 1. /v1/feeds + /v1/categories
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                [
                  {"id":10,"title":"Crawler Blog","site_url":"https://crawler.example.com","feed_url":"https://crawler.example.com/rss","crawler":true,"hide_globally":false},
                  {"id":20,"title":"Excerpt News","site_url":"https://news.example.com","feed_url":"https://news.example.com/atom","crawler":false,"hide_globally":false}
                ]
                """.trimIndent(),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        // 2. unread entries
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "total": 2,
                  "entries": [
                    {"id":101,"feed_id":10,"status":"unread","title":"Full Crawled","url":"https://crawler.example.com/p1","author":"Ada","content":"<p>Full body text here</p>","published_at":"2025-10-08T10:00:00Z","created_at":"2025-10-08T10:01:00Z","changed_at":"2025-10-08T10:05:00Z","starred":false,"reading_time":4},
                    {"id":102,"feed_id":20,"status":"unread","title":"Short Excerpt","url":"https://news.example.com/p2","author":"Bob","content":"<p>Summary only</p>","published_at":"2025-10-08T09:00:00Z","created_at":"2025-10-08T09:01:00Z","changed_at":"2025-10-08T09:02:00Z","starred":false,"reading_time":0}
                  ]
                }
                """.trimIndent(),
            ),
        )
        // 3. read entries within window
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "total": 1,
                  "entries": [
                    {"id":103,"feed_id":20,"status":"read","title":"Read Item","url":"https://news.example.com/p3","content":"<p>Read body</p>","published_at":"2025-10-07T08:00:00Z","created_at":"2025-10-07T08:00:00Z","changed_at":"2025-10-07T08:30:00Z","starred":false}
                  ]
                }
                """.trimIndent(),
            ),
        )
        // 4. starred entries
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "total": 1,
                  "entries": [
                    {"id":104,"feed_id":10,"status":"read","title":"Starred Full","url":"https://crawler.example.com/p4","content":"<p>Starred full text</p>","published_at":"2025-09-01T08:00:00Z","changed_at":"2025-10-08T11:00:00Z","starred":true,"reading_time":6}
                  ]
                }
                """.trimIndent(),
            ),
        )

        val streamed = ArrayList<NormalizedDocument>()
        // Pretend 101 (crawled full text) and 102 (excerpt) are already known locally:
        // 101 MUST still be streamed because isFullTextContent == true; 102 should be skipped from HTML chunk.
        val result = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_757_408_000_000L,
            knownLocalFeedRemoteIds = setOf("101", "102"),
            onHtmlChunk = { chunk -> streamed.addAll(chunk) },
        )

        assertEquals(setOf(NormalizedArticleLocation.FEED), result.authoritativeLocations)
        assertTrue(result.truncatedLocations.isEmpty())
        assertEquals(setOf("101", "102"), result.authoritativeUnreadRemoteIds)
        assertEquals(setOf("104"), result.authoritativeStarredRemoteIds)
        assertTrue(result.historyInitialized)
        assertEquals("1757408001:0", result.nextHistoryCursor)

        // Returned items must have htmlContent stripped to null when onHtmlChunk is provided
        assertEquals(4, result.items.size)
        assertTrue(result.items.all { it.htmlContent == null })

        // Streamed HTML chunk contains 101 (upgraded full text), 103, 104, and skips 102 (known non-full-text)
        assertEquals(setOf("101", "103", "104"), streamed.map { it.remoteId }.toSet())

        val doc101 = result.items.first { it.remoteId == "101" }
        assertTrue(doc101.isFullTextContent)
        assertEquals("10", doc101.feedId)
        assertEquals("https://crawler.example.com", doc101.feedHomeUrl)
        assertNull(doc101.sourceIconUrl)
        assertEquals("Crawler Blog", doc101.sourceName)
        assertEquals(4, doc101.readingMinutes)
        assertFalse(doc101.isSeen)

        val doc102 = result.items.first { it.remoteId == "102" }
        assertFalse(doc102.isFullTextContent)
        assertEquals("20", doc102.feedId)
        assertEquals("https://news.example.com", doc102.feedHomeUrl)
        assertNull(doc102.sourceIconUrl)

        val doc104 = result.items.first { it.remoteId == "104" }
        assertTrue(doc104.isFavorite)
        assertTrue(doc104.isSeen)
        assertTrue(doc104.isFullTextContent)

        // Crawler state persisted immediately
        assertEquals(true, backend.isFeedAutoFullTextEnabled(account, "10"))
        assertEquals(false, backend.isFeedAutoFullTextEnabled(account, "20"))

        // Verify exact query params sent
        val req1 = server.takeRequest()
        assertEquals("/v1/feeds", req1.path)
        assertEquals("mf_api_key_secret", req1.getHeader("X-Auth-Token"))
        val reqCat = server.takeRequest()
        assertEquals("/v1/categories", reqCat.path)
        val req2 = server.takeRequest()
        assertTrue(req2.path!!.contains("status=unread") && req2.path!!.contains("globally_visible=true"))
        val req3 = server.takeRequest()
        assertTrue(req3.path!!.contains("status=read") && req3.path!!.contains("published_after=1757408000"))
        val req4 = server.takeRequest()
        assertTrue(req4.path!!.contains("starred=true") && req4.path!!.contains("globally_visible=true"))
    }

    @Test
    fun `full sync omits authoritativeUnreadRemoteIds when unread pages are truncated`() = runTest {
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            nowMs = { 1_760_000_000_000L },
            pageSize = 2,
            maxUnreadPages = 1,
        )
        val account = testAccount()
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        // Unread page returns 2 of 5 -> truncated!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[{"id":1,"feed_id":10,"status":"unread","title":"A"},{"id":2,"feed_id":10,"status":"unread","title":"B"}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))

        val result = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_757_408_000_000L,
        )

        assertNull(result.authoritativeUnreadRemoteIds)
        assertNotNull(result.authoritativeStarredRemoteIds)
        assertEquals(setOf(NormalizedArticleLocation.FEED), result.truncatedLocations)
        assertTrue(result.authoritativeLocations.isEmpty())
    }

    @Test
    fun `incremental sync uses changed_after and after_entry_id, handles removed status, and updates authoritative sets`() = runTest {
        val extrasStore = InMemoryAccountExtrasStore()
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = extrasStore,
            nowMs = { 1_760_000_500_000L },
        )
        val account = testAccount()

        // Seed initial state via full sync
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":2,"entries":[
                    {"id":200,"feed_id":10,"status":"unread","title":"Old 1","changed_at":"2025-10-08T10:00:00Z","starred":false},
                    {"id":201,"feed_id":10,"status":"unread","title":"Old 2","changed_at":"2025-10-08T10:05:00Z","starred":true}
                ]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[{"id":201,"feed_id":10,"status":"unread","title":"Old 2","changed_at":"2025-10-08T10:05:00Z","starred":true}]}""",
            ),
        )
        val fullRes = backend.syncFeed(account, null, true, 1_757_408_000_000L)
        repeat(5) { server.takeRequest() }

        val prevState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = fullRes.syncWatermarkIsoOrMs,
            backfillCompleted = true,
            providerExtrasJson = fullRes.updatedExtrasJson!!,
        )

        // Incremental sync:
        // - 200 marked read + starred
        // - 201 removed
        // - 202 newly arrived via after_entry_id (even if changed_at missed)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":2,"entries":[
                    {"id":200,"feed_id":10,"status":"read","title":"Old 1","changed_at":"2025-10-08T10:10:00Z","starred":true},
                    {"id":201,"feed_id":10,"status":"removed","title":"Old 2","changed_at":"2025-10-08T10:12:00Z","starred":true}
                ]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[
                    {"id":202,"feed_id":10,"status":"unread","title":"Brand New","content":"<p>Hi</p>","published_at":"2025-10-08T10:15:00Z","changed_at":"2025-10-08T10:15:00Z","starred":false}
                ]}""",
            ),
        )

        val deltaRes = backend.syncFeed(account, prevState, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        val feedsReq = server.takeRequest()
        server.takeRequest() // categories
        val changedReq = server.takeRequest()
        val afterIdReq = server.takeRequest()

        assertEquals("/v1/feeds", feedsReq.path)
        assertTrue(changedReq.path!!.contains("changed_after="))
        assertTrue(changedReq.path!!.contains("order=changed_at") && changedReq.path!!.contains("direction=asc"))
        assertTrue(afterIdReq.path!!.contains("after_entry_id=201"))
        assertTrue(afterIdReq.path!!.contains("changed_before="))
        assertTrue(afterIdReq.path!!.contains("order=id") && afterIdReq.path!!.contains("direction=asc"))

        assertEquals(setOf("201"), deltaRes.deletedOrMovedOutRemoteIds)
        assertEquals(setOf("200", "202"), deltaRes.items.map { it.remoteId }.toSet())
        assertEquals(setOf("202"), deltaRes.authoritativeUnreadRemoteIds)
        assertEquals(setOf("200"), deltaRes.authoritativeStarredRemoteIds)
    }

    @Test
    fun `loadMoreFeedHistory paginates via published_before, deduplicates known IDs, and stops when exhausted`() = runTest {
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            pageSize = 2,
        )
        val account = testAccount()
        val state = TabSyncState(
            accountId = account.id.value,
            historyCursor = "1757408000",
            historyPaginationInitialized = true,
            historyExhausted = false,
        )

        // Page 1: 2 entries out of 3 total -> has more
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":3,"entries":[
                    {"id":50,"feed_id":10,"status":"read","title":"Known","published_at":"2025-09-01T10:00:00Z"},
                    {"id":49,"feed_id":10,"status":"read","title":"Older 1","published_at":"2025-08-30T10:00:00Z"}
                ]}""",
            ),
        )
        val batch1 = backend.loadMoreFeedHistory(account, state, knownRemoteIds = setOf("50"))
        assertEquals(listOf("49"), batch1.items.map { it.remoteId })
        assertNotNull(batch1.nextCursor)
        server.takeRequest() // feeds
        val histReq1 = server.takeRequest()
        assertTrue(histReq1.path!!.contains("published_before=1757408000"))

        // Page 2: 1 entry -> exhausted (nextCursor == null)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[
                    {"id":48,"feed_id":10,"status":"read","title":"Oldest","published_at":"2025-08-20T10:00:00Z"}
                ]}""",
            ),
        )
        val batch2 = backend.loadMoreFeedHistory(
            account,
            state.copy(historyCursor = batch1.nextCursor),
            knownRemoteIds = setOf("50", "49"),
        )
        assertEquals(listOf("48"), batch2.items.map { it.remoteId })
        assertNull(batch2.nextCursor)
    }

    @Test
    fun `bulkSetSeen chunks by 100, classifies invalid and error outcomes, and sends clean JSON`() = runTest {
        val requests = ArrayList<Pair<String, String>>()
        val callFactory = InMemoryCallFactory { req ->
            val body = readRequestBodyUtf8(req)
            requests.add(req.url.encodedPath to body)
            when {
                body.contains("999") -> inMemoryJsonResponse(req, 400, """{"error_message":"bad"}""")
                body.contains("888") -> throw IOException("network drop")
                else -> inMemoryJsonResponse(req, 204, "")
            }
        }
        val backend = MinifluxBackend(MinifluxApiClient(callFactory), InMemoryAccountExtrasStore())
        val account = testAccount()

        // 101 valid IDs -> 2 chunks (100 + 1) + 1 invalid non-numeric ID
        val ids = (1..101).map { it.toString() } + listOf("not_a_number")
        val outcome = backend.bulkSetSeen(account, ids, seen = true)
        assertEquals(101, outcome.succeededRemoteIds.size)
        assertEquals(setOf("not_a_number"), outcome.permanentFailedRemoteIds)
        assertTrue(outcome.transientFailedRemoteIds.isEmpty())
        assertEquals(2, requests.size)
        assertEquals("/v1/entries", requests[0].first)
        assertTrue(requests[0].second.contains("\"status\":\"read\""))
        assertFalse("Must not emit explicit null starred field", requests[0].second.contains("starred"))

        // 400 -> permanent failure; IOException & 503 -> transient failure
        val errOutcome = backend.bulkSetSeen(account, listOf("999"), seen = false)
        assertEquals(setOf("999"), errOutcome.permanentFailedRemoteIds)
        val netOutcome = backend.bulkSetSeen(account, listOf("888"), seen = false)
        assertEquals(setOf("888"), netOutcome.transientFailedRemoteIds)

        val err503Backend = MinifluxBackend(
            MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 503, "busy") }),
            InMemoryAccountExtrasStore(),
        )
        val outcome503 = err503Backend.bulkSetSeen(account, listOf("777"), seen = true)
        assertEquals(setOf("777"), outcome503.transientFailedRemoteIds)

        // 401 -> rethrows Unauthorized; 429 -> rethrows RateLimited
        val unauthBackend = MinifluxBackend(
            MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 401, "nope") }),
            InMemoryAccountExtrasStore(),
        )
        val err401 = runCatching { unauthBackend.bulkSetSeen(account, listOf("1"), seen = true) }.exceptionOrNull()
        assertTrue(err401 is BackendException.Unauthorized)

        val rateLimitedBackend = MinifluxBackend(
            MinifluxApiClient(
                InMemoryCallFactory { req ->
                    inMemoryJsonResponse(
                        request = req,
                        code = 429,
                        body = "slow down",
                        headers = Headers.headersOf("Retry-After", "30"),
                    )
                },
            ),
            InMemoryAccountExtrasStore(),
        )
        val err429 = runCatching { rateLimitedBackend.bulkSetSeen(account, listOf("1"), seen = true) }.exceptionOrNull()
        assertTrue(err429 is BackendException.RateLimited)
    }

    @Test
    fun `setFavorite uses idempotent PUT v1 entries with starred boolean and never calls bookmark`() = runTest {
        val captured = ArrayList<Pair<String, String>>()
        val callFactory = InMemoryCallFactory { req ->
            captured.add("${req.method} ${req.url.encodedPath}" to readRequestBodyUtf8(req))
            inMemoryJsonResponse(req, 204, "")
        }
        val backend = MinifluxBackend(MinifluxApiClient(callFactory), InMemoryAccountExtrasStore())
        val account = testAccount()

        backend.setFavorite(account, "42", isFavorite = true, knownOpaqueTagsJson = "[]")
        backend.setFavorite(account, "42", isFavorite = false, knownOpaqueTagsJson = "[]")

        assertEquals(2, captured.size)
        assertEquals("PUT /v1/entries", captured[0].first)
        assertEquals("""{"entry_ids":[42],"starred":true}""", captured[0].second)
        assertEquals("PUT /v1/entries", captured[1].first)
        assertEquals("""{"entry_ids":[42],"starred":false}""", captured[1].second)
        assertTrue(captured.none { it.first.contains("bookmark") })
    }

    @Test
    fun `fetchArticleHtml, fetchArticlesHtmlByIds, and fetchFullArticleHtml map content and handle 404`() = runTest {
        val backend = MinifluxBackend(MinifluxApiClient(okHttp), InMemoryAccountExtrasStore())
        val account = testAccount()

        // fetchArticleHtml -> 200 with embedded crawler feed
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":77,"feed_id":10,"status":"unread","title":"Single","content":"<p>Hello world</p>","feed":{"id":10,"title":"Crawler","site_url":"https://c.example.com","crawler":true}}""",
            ),
        )
        val doc = backend.fetchArticleHtml(account, "77")
        assertNotNull(doc)
        assertTrue(doc!!.isFullTextContent)
        assertEquals("<p>Hello world</p>", doc.htmlContent)
        assertEquals("/v1/entries/77", server.takeRequest().path)

        // fetchArticleHtml -> 404 returns null
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(backend.fetchArticleHtml(account, "78"))
        server.takeRequest()

        // fetchFullArticleHtml -> GET /v1/entries/77/fetch-content?update_content=true
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"content":"<article><p>One two three four five</p></article>","reading_time":2}""",
            ),
        )
        val extracted = backend.fetchFullArticleHtml(account, "77")
        assertNotNull(extracted)
        assertEquals("<article><p>One two three four five</p></article>", extracted!!.htmlContent)
        assertEquals(5, extracted.wordCount)
        assertEquals("/v1/entries/77/fetch-content?update_content=true", server.takeRequest().path)

        // fetchFullArticleHtml -> 404 returns null
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(backend.fetchFullArticleHtml(account, "99"))
        server.takeRequest()

        // Seed cached crawler state for feed 30 (without embedded feed object in /v1/entries/{id})
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":30,"title":"Cached Crawler","crawler":true}"""))
        assertTrue(backend.setFeedAutoFullText(account, "30", enabled = true))
        server.takeRequest()

        // fetchArticlesHtmlByIds -> deduplicates IDs, filters invalid IDs, skips 404/removed/blank, applies cached crawler fallback
        val requestedPaths = java.util.Collections.synchronizedList(ArrayList<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths.add(path)
                return when (path) {
                    "/v1/entries/80" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":80,"feed_id":30,"status":"unread","title":"Cached Full","content":"<p>Crawled body</p>"}""",
                    )
                    "/v1/entries/81" -> MockResponse().setResponseCode(404)
                    "/v1/entries/82" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":82,"feed_id":30,"status":"removed","title":"Removed","content":"<p>Gone</p>"}""",
                    )
                    "/v1/entries/83" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":83,"feed_id":30,"status":"unread","title":"Blank","content":"   "}""",
                    )
                    "/v1/entries/84" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":84,"feed_id":31,"status":"unread","title":"Excerpt","content":"<p>Short excerpt</p>"}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val batch = backend.fetchArticlesHtmlByIds(
            account = account,
            remoteIds = listOf("80", " 80 ", "not-a-num", "0", "-5", "81", "82", "83", "84"),
        )
        assertEquals(listOf("80", "84"), batch.map { it.remoteId })
        assertTrue("Expected cached crawler fallback for feed 30", batch[0].isFullTextContent)
        assertEquals("<p>Crawled body</p>", batch[0].htmlContent)
        assertFalse("Feed 31 is not in crawler cache", batch[1].isFullTextContent)
        assertEquals("<p>Short excerpt</p>", batch[1].htmlContent)
        assertEquals(
            setOf("/v1/entries/80", "/v1/entries/81", "/v1/entries/82", "/v1/entries/83", "/v1/entries/84"),
            requestedPaths.toSet(),
        )
        assertEquals(5, requestedPaths.size)
    }

    @Test
    fun `incremental sync does not advance truncated changed_after or after_entry_id watermarks across streams`() = runTest {
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            nowMs = { 1_760_000_500_000L },
            pageSize = 1,
            maxDeltaPages = 1,
        )
        val account = testAccount()
        val initialChangedSec = IsoTimestamps.parseEpochMs("2025-10-08T10:00:00Z") / 1_000L
        val seedExtras = SharedJson.json.encodeToString(
            MinifluxTabSyncExtras.serializer(),
            MinifluxTabSyncExtras(
                initialized = true,
                lastChangedAtSec = initialChangedSec,
                lastMaxEntryId = 200L,
            ),
        )
        val prevState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = "2025-10-08T10:00:00Z",
            backfillCompleted = true,
            providerExtrasJson = seedExtras,
        )

        // Direction 1: changed_after is truncated at 10:10:00Z while after_entry_id has a newer 12:00:00Z entry ->
        // lastChangedAtSec must stay at 10:10:00Z (not jump to 12:00:00Z).
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[{"id":150,"feed_id":10,"status":"read","title":"Changed 1","changed_at":"2025-10-08T10:10:00Z"}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[{"id":250,"feed_id":10,"status":"unread","title":"New 250","changed_at":"2025-10-08T12:00:00Z"}]}""",
            ),
        )
        val res1 = backend.syncFeed(account, prevState, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(4) { server.takeRequest() }
        val extras1 = SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), res1.updatedExtrasJson!!)
        assertEquals(IsoTimestamps.parseEpochMs("2025-10-08T10:10:00Z") / 1_000L, extras1.lastChangedAtSec)
        assertEquals(250L, extras1.lastMaxEntryId)
        assertEquals(setOf(NormalizedArticleLocation.FEED), res1.truncatedLocations)

        // Direction 2: after_entry_id is truncated at id=205 while changed_after has a higher id=900 entry ->
        // lastMaxEntryId must stay at 205 (not jump to 900).
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[{"id":900,"feed_id":10,"status":"read","title":"High Id Changed","changed_at":"2025-10-08T11:00:00Z"}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[{"id":205,"feed_id":10,"status":"unread","title":"Truncated New","changed_at":"2025-10-08T10:20:00Z"}]}""",
            ),
        )
        val res2 = backend.syncFeed(account, prevState, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(4) { server.takeRequest() }
        val extras2 = SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), res2.updatedExtrasJson!!)
        assertEquals(205L, extras2.lastMaxEntryId)
        assertEquals(IsoTimestamps.parseEpochMs("2025-10-08T11:00:00Z") / 1_000L, extras2.lastChangedAtSec)
        assertEquals(setOf(NormalizedArticleLocation.FEED), res2.truncatedLocations)
    }

    @Test
    fun `syncFeed preserves concurrent setFeedAutoFullText toggle and concurrent toggles do not lose updates`() = runTest {
        val extrasStore = InMemoryAccountExtrasStore()
        val fetchFeedsEntered = CountDownLatch(1)
        val releaseFetchFeeds = CountDownLatch(1)
        val callFactory = InMemoryCallFactory { req ->
            when {
                req.method == "GET" && req.url.encodedPath == "/v1/feeds" -> {
                    fetchFeedsEntered.countDown()
                    assertTrue(releaseFetchFeeds.await(5, TimeUnit.SECONDS))
                    inMemoryJsonResponse(req, 200, """[{"id":10,"title":"Feed 10","crawler":false}]""")
                }
                req.method == "GET" && req.url.encodedPath == "/v1/entries" -> {
                    inMemoryJsonResponse(req, 200, """{"total":0,"entries":[]}""")
                }
                req.method == "PUT" && req.url.encodedPath.startsWith("/v1/feeds/") -> {
                    val feedId = req.url.encodedPath.substringAfterLast('/').toLong()
                    val enabled = readRequestBodyUtf8(req).contains("true")
                    inMemoryJsonResponse(req, 200, """{"id":$feedId,"title":"Feed $feedId","crawler":$enabled}""")
                }
                else -> inMemoryJsonResponse(req, 404, "{}")
            }
        }
        val backend = MinifluxBackend(MinifluxApiClient(callFactory), extrasStore)
        val account = testAccount()

        // 1. Start syncFeed (blocks inside fetchFeeds which will return crawler=false)
        val syncDeferred = async(Dispatchers.IO) {
            backend.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L)
        }
        assertTrue(fetchFeedsEntered.await(5, TimeUnit.SECONDS))

        // While fetchFeeds is in flight, toggle feed 10 to crawler=true
        assertTrue(backend.setFeedAutoFullText(account, "10", enabled = true))
        assertEquals(true, backend.isFeedAutoFullTextEnabled(account, "10"))

        // Let stale fetchFeeds finish -> MUST NOT clobber newer toggle back to false
        releaseFetchFeeds.countDown()
        val syncResult = syncDeferred.await()
        assertEquals(true, backend.isFeedAutoFullTextEnabled(account, "10"))
        val persistedAccountExtras = SharedJson.json.decodeFromString(
            MinifluxAccountExtras.serializer(),
            extrasStore.getAccountExtrasJson(account.id),
        )
        assertTrue("Expected merged crawlerFeedIds in AccountExtrasReader", "10" in persistedAccountExtras.crawlerFeedIds)
        assertFalse("TabSyncExtras must not persist dead crawlerFeedIds", syncResult.updatedExtrasJson!!.contains("crawlerFeedIds"))

        // 2. Concurrent setFeedAutoFullText calls on different feed IDs must both persist (no lost update)
        val write1Started = CompletableDeferred<Unit>()
        val releaseWrite1 = CompletableDeferred<Unit>()
        val backingStore = InMemoryAccountExtrasStore()
        val slowExtrasStore = object : AccountExtrasReader {
            override fun getAccountExtrasJson(accountId: AccountId): String =
                backingStore.getAccountExtrasJson(accountId)

            override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) {
                if (write1Started.complete(Unit)) {
                    releaseWrite1.await()
                } else {
                    yield()
                }
                backingStore.setAccountExtrasJson(accountId, extrasJson)
            }
        }
        val concurrentBackend = MinifluxBackend(MinifluxApiClient(callFactory), slowExtrasStore)
        val toggle1 = async(Dispatchers.Default) { concurrentBackend.setFeedAutoFullText(account, "10", enabled = true) }
        val toggle2 = async(Dispatchers.Default) { concurrentBackend.setFeedAutoFullText(account, "20", enabled = true) }
        write1Started.await()
        releaseWrite1.complete(Unit)
        assertTrue(toggle1.await())
        assertTrue(toggle2.await())
        assertEquals(true, concurrentBackend.isFeedAutoFullTextEnabled(account, "10"))
        assertEquals(true, concurrentBackend.isFeedAutoFullTextEnabled(account, "20"))
    }

    @Test
    fun `setFeedAutoFullText updates server crawler flag and persists across backend instances`() = runTest {
        val extrasStore = InMemoryAccountExtrasStore()
        val capturedBodies = ArrayList<String>()
        val callFactory = InMemoryCallFactory { req ->
            val body = readRequestBodyUtf8(req)
            capturedBodies.add("${req.method} ${req.url.encodedPath} $body")
            val enabled = body.contains("true")
            inMemoryJsonResponse(req, 200, """{"id":55,"title":"Tech","crawler":$enabled}""")
        }
        val backend1 = MinifluxBackend(MinifluxApiClient(callFactory), extrasStore)
        val account = testAccount()

        // Unknown before first sync or mutation
        assertNull(backend1.isFeedAutoFullTextEnabled(account, "55"))

        // Enable crawler -> PUT /v1/feeds/55 {"crawler":true}
        assertTrue(backend1.setFeedAutoFullText(account, "55", enabled = true))
        assertEquals(true, backend1.isFeedAutoFullTextEnabled(account, "55"))
        assertEquals("""PUT /v1/feeds/55 {"crawler":true}""", capturedBodies[0])

        // Fresh backend reading same AccountExtrasReader sees persisted state immediately
        val backend2 = MinifluxBackend(MinifluxApiClient(callFactory), extrasStore)
        assertEquals(true, backend2.isFeedAutoFullTextEnabled(account, "55"))

        // Disable crawler -> PUT /v1/feeds/55 {"crawler":false} (must serialize false!)
        assertFalse(backend2.setFeedAutoFullText(account, "55", enabled = false))
        assertEquals(false, backend2.isFeedAutoFullTextEnabled(account, "55"))
        assertEquals(false, backend1.isFeedAutoFullTextEnabled(account, "55"))
        assertEquals("""PUT /v1/feeds/55 {"crawler":false}""", capturedBodies[1])
    }

    @Test
    fun `verifyCredentials rejects 200 me responses missing valid id or username`() = runTest {
        val payloads = listOf(
            "{}",
            """{"id":0,"username":"alice"}""",
            """{"id":-5,"username":"alice"}""",
            """{"id":7,"username":""}""",
            """{"id":7,"username":"   "}""",
        )
        for (body in payloads) {
            val provider = createMinifluxProvider(
                callFactory = InMemoryCallFactory { req -> inMemoryJsonResponse(req, 200, body) },
                accountExtrasStore = InMemoryAccountExtrasStore(),
            )
            val result = provider.authenticate(
                AuthSubmission.ServerToken("http://miniflux.lan:8080", "valid_token"),
            )
            assertTrue("Expected failure for /v1/me body=$body", result is AuthVerificationResult.Failure)
            result as AuthVerificationResult.Failure
            assertFalse(result.isUnauthorized)
            assertTrue(result.message.contains("missing user identity", ignoreCase = true))
        }
    }

    @Test
    fun `verifyCredentials accepts large me payloads with custom stylesheet and still enforces maxJsonResponseBytes`() = runTest {
        val largeCss = "body{color:#000;}".repeat(6_000) // ~102 KB (> 64 KiB)
        val largeBody = """{"id":42,"username":"alice","stylesheet":"$largeCss","custom_js":"console.log(1);"}"""
        val provider = createMinifluxProvider(
            callFactory = InMemoryCallFactory { req ->
                val bytes = largeBody.toByteArray()
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        object : okhttp3.ResponseBody() {
                            override fun contentType() = "application/json; charset=utf-8".toMediaType()
                            override fun contentLength(): Long = -1L
                            override fun source(): okio.BufferedSource = okio.Buffer().write(bytes)
                        },
                    )
                    .build()
            },
            accountExtrasStore = InMemoryAccountExtrasStore(),
        )
        val ok = provider.authenticate(
            AuthSubmission.ServerToken("https://reader.miniflux.app", "valid_token"),
        )
        assertTrue("Expected large /v1/me to succeed, got $ok", ok is AuthVerificationResult.Success)
        assertEquals("alice", (ok as AuthVerificationResult.Success).displayLabel)

        val cappedClient = MinifluxApiClient(
            callFactory = InMemoryCallFactory { req -> inMemoryJsonResponse(req, 200, largeBody) },
            maxJsonResponseBytes = 1_024,
        )
        val err = runCatching {
            cappedClient.verifyCredentials("https://reader.miniflux.app", "valid_token")
        }.exceptionOrNull()
        assertTrue("Expected PermanentProtocol(413), got $err", err is BackendException.PermanentProtocol && err.statusCode == 413)
    }

    @Test
    fun `incremental sync breaks changed_after livelock via needsFullResync and minChangedAfterSec floor`() = runTest {
        val bulkChangedSec = IsoTimestamps.parseEpochMs("2025-10-08T10:00:00Z") / 1_000L
        val afterBulkSec = bulkChangedSec + 300L
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            nowMs = { (bulkChangedSec + 10L) * 1_000L },
            pageSize = 2,
            maxDeltaPages = 1,
        )
        val account = testAccount()
        val seedExtras = SharedJson.json.encodeToString(
            MinifluxTabSyncExtras.serializer(),
            MinifluxTabSyncExtras(
                initialized = true,
                lastChangedAtSec = bulkChangedSec,
                lastMaxEntryId = 100L,
            ),
        )
        val initialState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = "2025-10-08T10:00:00Z",
            backfillCompleted = true,
            providerExtrasJson = seedExtras,
        )

        // 1. Incremental sync stalls: >2 entries share changed_at=bulkChangedSec -> flags needsFullResync + minChangedAfterSec
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[
                    {"id":1,"feed_id":10,"status":"read","title":"Bulk 1","changed_at":"2025-10-08T10:00:00Z"},
                    {"id":2,"feed_id":10,"status":"read","title":"Bulk 2","changed_at":"2025-10-08T10:00:00Z"}
                ]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        val stalledRes = backend.syncFeed(account, initialState, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(4) { server.takeRequest() }
        val stalledExtras = SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), stalledRes.updatedExtrasJson!!)
        assertTrue(stalledExtras.needsFullResync)
        assertEquals(bulkChangedSec, stalledExtras.minChangedAfterSec)

        // 2. Next sync with forceFullSync=false automatically runs full resync, clears needsFullResync, keeps floor >= bulkChangedSec
        val recoveryState = initialState.copy(providerExtrasJson = stalledRes.updatedExtrasJson!!)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[{"id":5,"feed_id":10,"status":"read","title":"Bulk 5","changed_at":"2025-10-08T10:00:00Z"}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        val fullRes = backend.syncFeed(account, recoveryState, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        val fullFeedsReq = server.takeRequest()
        server.takeRequest() // categories
        val fullUnreadReq = server.takeRequest()
        val fullReadReq = server.takeRequest()
        val fullStarredReq = server.takeRequest()
        assertEquals("/v1/feeds", fullFeedsReq.path)
        assertTrue(fullUnreadReq.path!!.contains("status=unread"))
        assertTrue(fullReadReq.path!!.contains("status=read"))
        assertTrue(fullStarredReq.path!!.contains("starred=true"))
        val recoveredExtras = SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), fullRes.updatedExtrasJson!!)
        assertFalse(recoveredExtras.needsFullResync)
        assertEquals(bulkChangedSec, recoveredExtras.minChangedAfterSec)

        // 3. Subsequent incremental sync must use changed_after >= bulkChangedSec (no re-livelock), and clear floor once > +120s
        val postRecoveryState = recoveryState.copy(providerExtrasJson = fullRes.updatedExtrasJson!!)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[{"id":6,"feed_id":10,"status":"unread","title":"Later","changed_at":"${IsoTimestamps.formatEpochMs(afterBulkSec * 1_000L)}"}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        val afterRes = backend.syncFeed(account, postRecoveryState, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        server.takeRequest() // feeds
        server.takeRequest() // categories
        val postChangedReq = server.takeRequest()
        server.takeRequest() // after_entry_id
        assertTrue(
            "Expected changed_after=$bulkChangedSec, got ${postChangedReq.path}",
            postChangedReq.path!!.contains("changed_after=$bulkChangedSec"),
        )
        val clearedExtras = SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), afterRes.updatedExtrasJson!!)
        assertFalse(clearedExtras.needsFullResync)
        assertEquals(0L, clearedExtras.minChangedAfterSec)
    }

    @Test
    fun `full and incremental sync stream HTML chunks per page, skip removed, and deduplicate overlapping streams`() = runTest {
        val streamedIds = ArrayList<String>()
        val progressEvents = ArrayList<Pair<Int, Int>>()
        var streamedBeforePage2 = -1

        val callFactory = InMemoryCallFactory { req ->
            val path = req.url.encodedPath
            when {
                path == "/v1/feeds" -> inMemoryJsonResponse(req, 200, """[{"id":10,"title":"Blog","crawler":false}]""")
                path == "/v1/entries" && req.url.queryParameter("status") == "unread" -> {
                    val offset = req.url.queryParameter("offset")?.toIntOrNull() ?: 0
                    if (offset == 0) {
                        inMemoryJsonResponse(
                            req,
                            200,
                            """{"total":3,"entries":[
                                {"id":1,"feed_id":10,"status":"unread","title":"P1A","content":"<p>One</p>","changed_at":"2025-10-08T10:00:00Z","starred":true},
                                {"id":2,"feed_id":10,"status":"unread","title":"P1B","content":"<p>Two</p>","changed_at":"2025-10-08T10:00:00Z","starred":false}
                            ]}""",
                        )
                    } else {
                        // Record how many chunks were ALREADY delivered before page 2 responds
                        streamedBeforePage2 = streamedIds.size
                        inMemoryJsonResponse(
                            req,
                            200,
                            """{"total":3,"entries":[
                                {"id":3,"feed_id":10,"status":"unread","title":"P2A","content":"<p>Three</p>","changed_at":"2025-10-08T10:01:00Z","starred":false}
                            ]}""",
                        )
                    }
                }
                path == "/v1/entries" && req.url.queryParameter("status") == "read" ->
                    inMemoryJsonResponse(req, 200, """{"total":0,"entries":[]}""")
                path == "/v1/entries" && req.url.queryParameter("starred") == "true" ->
                    // Entry 1 overlaps unread + starred -> must NOT be double-streamed
                    inMemoryJsonResponse(
                        req,
                        200,
                        """{"total":1,"entries":[
                            {"id":1,"feed_id":10,"status":"unread","title":"P1A","content":"<p>One</p>","changed_at":"2025-10-08T10:00:00Z","starred":true}
                        ]}""",
                    )
                path == "/v1/entries" && req.url.queryParameter("changed_after") != null -> {
                    val offset = req.url.queryParameter("offset")?.toIntOrNull() ?: 0
                    if (offset == 0) {
                        inMemoryJsonResponse(
                            req,
                            200,
                            """{"total":3,"entries":[
                                {"id":10,"feed_id":10,"status":"removed","title":"Gone","content":"<p>Removed</p>","changed_at":"2025-10-08T10:05:00Z"},
                                {"id":11,"feed_id":10,"status":"unread","title":"Same","content":"<p>V1</p>","changed_at":"2025-10-08T10:05:00Z"}
                            ]}""",
                        )
                    } else {
                        inMemoryJsonResponse(
                            req,
                            200,
                            """{"total":3,"entries":[
                                {"id":12,"feed_id":10,"status":"unread","title":"Updated","content":"<p>V1</p>","changed_at":"2025-10-08T10:05:00Z"}
                            ]}""",
                        )
                    }
                }
                path == "/v1/entries" && req.url.queryParameter("after_entry_id") != null ->
                    // 11 has same changed_at -> skip re-stream; 12 has newer changed_at -> re-stream
                    inMemoryJsonResponse(
                        req,
                        200,
                        """{"total":2,"entries":[
                            {"id":11,"feed_id":10,"status":"unread","title":"Same","content":"<p>V1</p>","changed_at":"2025-10-08T10:05:00Z"},
                            {"id":12,"feed_id":10,"status":"unread","title":"Updated","content":"<p>V2</p>","changed_at":"2025-10-08T10:06:00Z"}
                        ]}""",
                    )
                else -> inMemoryJsonResponse(req, 404, "{}")
            }
        }

        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(callFactory),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            pageSize = 2,
        )
        val account = testAccount()
        val fullRes = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_757_408_000_000L,
            onProgress = { loaded, total -> progressEvents.add(loaded to total) },
            onHtmlChunk = { chunk -> streamedIds.addAll(chunk.map { it.remoteId }) },
        )
        assertEquals("Page 1 must stream HTML before page 2 is fetched", 2, streamedBeforePage2)
        assertEquals(listOf("1", "2", "3"), streamedIds)
        assertTrue(fullRes.items.all { it.htmlContent == null })
        assertTrue(progressEvents.size >= 2)

        // Incremental streaming: skip removed, do not re-stream same changed_at, re-stream newer changed_at
        val incStreamed = ArrayList<Pair<String, String?>>()
        val incState = TabSyncState(
            accountId = account.id.value,
            backfillCompleted = true,
            providerExtrasJson = fullRes.updatedExtrasJson!!,
        )
        val incRes = backend.syncFeed(
            account = account,
            syncState = incState,
            forceFullSync = false,
            feedWindowCutoffMs = 1_757_408_000_000L,
            onHtmlChunk = { chunk -> incStreamed.addAll(chunk.map { it.remoteId to it.htmlContent }) },
        )
        assertEquals(setOf("10"), incRes.deletedOrMovedOutRemoteIds)
        assertTrue(incRes.items.all { it.htmlContent == null })
        assertEquals(
            listOf("11" to "<p>V1</p>", "12" to "<p>V1</p>", "12" to "<p>V2</p>"),
            incStreamed,
        )
    }

    @Test
    fun `loadMoreFeedHistory paginates same-second ties via offset, includes cutoffSec, handles readResult truncation and historyExhausted`() = runTest {
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            pageSize = 2,
            maxReadPages = 1,
        )
        val account = testAccount()

        // 1. readResult truncated -> initial history cursor is oldestReadPublishedSec + 1L
        val oldestReadSec = IsoTimestamps.parseEpochMs("2025-10-05T12:00:00Z") / 1_000L
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[
                    {"id":20,"feed_id":10,"status":"read","title":"R1","published_at":"2025-10-06T12:00:00Z"},
                    {"id":19,"feed_id":10,"status":"read","title":"R2","published_at":"2025-10-05T12:00:00Z"}
                ]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        val truncRes = backend.syncFeed(account, null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(5) { server.takeRequest() }
        assertEquals("${oldestReadSec + 1L}:0", truncRes.nextHistoryCursor)

        // 2. historyExhausted=true short-circuits with zero HTTP calls
        val exhaustedBatch = backend.loadMoreFeedHistory(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                historyCursor = "${oldestReadSec + 1L}:0",
                historyPaginationInitialized = true,
                historyExhausted = true,
            ),
            knownRemoteIds = emptySet(),
        )
        assertTrue(exhaustedBatch.items.isEmpty())
        assertNull(exhaustedBatch.nextCursor)
        assertNull(server.takeRequest(10, TimeUnit.MILLISECONDS))

        // 3. Same-second published_at ties (5 entries at exact cutoffSec) paginate via offset without dropping any entry
        val tieSec = IsoTimestamps.parseEpochMs("2025-09-01T10:00:00Z") / 1_000L
        val tieIso = "2025-09-01T10:00:00Z"
        val startState = TabSyncState(
            accountId = account.id.value,
            historyCursor = "${tieSec + 1L}:0",
            historyPaginationInitialized = true,
            historyExhausted = false,
        )
        // Batch 1 (offset 0) -> ids 55, 54; next cursor "${tieSec+1}:2"
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[
                    {"id":55,"feed_id":10,"status":"read","title":"T1","published_at":"$tieIso"},
                    {"id":54,"feed_id":10,"status":"read","title":"T2","published_at":"$tieIso"}
                ]}""",
            ),
        )
        val b1 = backend.loadMoreFeedHistory(account, startState, knownRemoteIds = emptySet())
        assertEquals(listOf("55", "54"), b1.items.map { it.remoteId })
        assertEquals("${tieSec + 1L}:2", b1.nextCursor)
        server.takeRequest()
        val r1 = server.takeRequest()
        assertTrue(r1.path!!.contains("published_before=${tieSec + 1L}"))

        // Batch 2 (offset 2) -> ids 53, 52; next cursor "${tieSec+1}:4"
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[
                    {"id":53,"feed_id":10,"status":"read","title":"T3","published_at":"$tieIso"},
                    {"id":52,"feed_id":10,"status":"read","title":"T4","published_at":"$tieIso"}
                ]}""",
            ),
        )
        val b2 = backend.loadMoreFeedHistory(account, startState.copy(historyCursor = b1.nextCursor), knownRemoteIds = setOf("55", "54"))
        assertEquals(listOf("53", "52"), b2.items.map { it.remoteId })
        assertEquals("${tieSec + 1L}:4", b2.nextCursor)
        server.takeRequest()
        val r2 = server.takeRequest()
        assertTrue(r2.path!!.contains("published_before=${tieSec + 1L}") && r2.path!!.contains("offset=2"))

        // Batch 3 (offset 4) -> id 51; next cursor null (exhausted)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[
                    {"id":51,"feed_id":10,"status":"read","title":"T5","published_at":"$tieIso"}
                ]}""",
            ),
        )
        val b3 = backend.loadMoreFeedHistory(account, startState.copy(historyCursor = b2.nextCursor), knownRemoteIds = setOf("55", "54", "53", "52"))
        assertEquals(listOf("51"), b3.items.map { it.remoteId })
        assertNull(b3.nextCursor)
        server.takeRequest()
        val r3 = server.takeRequest()
        assertTrue(r3.path!!.contains("published_before=${tieSec + 1L}") && r3.path!!.contains("offset=4"))
    }

    @Test
    fun `full sync marks feed truncated when starred truncates and removes stale unread or starred IDs on later passes`() = runTest {
        val account = testAccount()
        // Part A: starredResult truncation sets truncatedLocations={FEED} and clears authoritativeLocations
        val truncBackend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            pageSize = 1,
            maxStarredPages = 1,
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":3,"entries":[{"id":9,"feed_id":10,"status":"read","title":"Starred","starred":true}]}""",
            ),
        )
        val starTrunc = truncBackend.syncFeed(account, null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(5) { server.takeRequest() }
        assertEquals(setOf(NormalizedArticleLocation.FEED), starTrunc.truncatedLocations)
        assertTrue(starTrunc.authoritativeLocations.isEmpty())
        assertNull(starTrunc.authoritativeStarredRemoteIds)

        // Part B: entry seen unread+starred in pass 1, then read+unstarred in pass 2, plus removed in pass 3 -> pruned from sets
        val staleBackend = MinifluxBackend(MinifluxApiClient(okHttp), InMemoryAccountExtrasStore())
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":2,"entries":[
                    {"id":10,"feed_id":1,"status":"unread","title":"Changed","starred":true},
                    {"id":11,"feed_id":1,"status":"unread","title":"RemovedLater","starred":true}
                ]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[{"id":10,"feed_id":1,"status":"read","title":"Changed","starred":false}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":1,"entries":[{"id":11,"feed_id":1,"status":"removed","title":"RemovedLater","starred":true}]}""",
            ),
        )
        val staleRes = staleBackend.syncFeed(account, null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(5) { server.takeRequest() }
        assertEquals(emptySet<String>(), staleRes.authoritativeUnreadRemoteIds)
        assertEquals(emptySet<String>(), staleRes.authoritativeStarredRemoteIds)
        assertEquals(listOf("10"), staleRes.items.map { it.remoteId })
    }

    @Test
    fun `incremental sync sends changed_before on Pass 2 only when Pass 1 is not truncated`() = runTest {
        val backend = MinifluxBackend(
            apiClient = MinifluxApiClient(okHttp),
            accountExtrasStore = InMemoryAccountExtrasStore(),
            pageSize = 1,
            maxDeltaPages = 1,
        )
        val account = testAccount()
        val lastChangedSec = 1_760_000_000L
        val expectedSinceSec = lastChangedSec - 120L
        val state = TabSyncState(
            accountId = account.id.value,
            backfillCompleted = true,
            providerExtrasJson = SharedJson.json.encodeToString(
                MinifluxTabSyncExtras.serializer(),
                MinifluxTabSyncExtras(initialized = true, lastChangedAtSec = lastChangedSec, lastMaxEntryId = 50L),
            ),
        )

        // 1. Non-truncated Pass 1 -> Pass 2 includes changed_before=${expectedSinceSec + 1}
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        backend.syncFeed(account, state, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
        val pass2Bounded = server.takeRequest()
        assertTrue(pass2Bounded.path!!.contains("changed_before=${expectedSinceSec + 1L}"))

        // 2. Truncated Pass 1 -> Pass 2 omits changed_before
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"total":5,"entries":[{"id":40,"feed_id":1,"status":"read","title":"Trunc","changed_at":"2025-10-10T00:00:00Z"}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
        backend.syncFeed(account, state, forceFullSync = false, feedWindowCutoffMs = 1_757_408_000_000L)
        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
        val pass2Unbounded = server.takeRequest()
        assertFalse(pass2Unbounded.path!!.contains("changed_before="))
    }

    @Test
    fun `fetchArticlesHtmlByIds returns partial results on late transient error while rethrowing 401 and 429`() = runTest {
        val account = testAccount()
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        // 1. Late 503 after earlier successes returns partial collected results; concurrency capped <= 4
        val partialCallFactory = InMemoryCallFactory { req ->
            val current = active.incrementAndGet()
            maxConcurrent.accumulateAndGet(current, ::maxOf)
            try {
                when (req.url.encodedPath) {
                    "/v1/entries/1" -> inMemoryJsonResponse(req, 200, """{"id":1,"feed_id":10,"status":"unread","title":"A","content":"<p>A</p>"}""")
                    "/v1/entries/2" -> inMemoryJsonResponse(req, 200, """{"id":2,"feed_id":10,"status":"unread","title":"B","content":"<p>B</p>"}""")
                    "/v1/entries/3" -> inMemoryJsonResponse(req, 503, """{"error_message":"busy"}""")
                    else -> inMemoryJsonResponse(req, 200, """{"id":4,"feed_id":10,"status":"unread","title":"D","content":"<p>D</p>"}""")
                }
            } finally {
                active.decrementAndGet()
            }
        }
        val partialBackend = MinifluxBackend(MinifluxApiClient(partialCallFactory), InMemoryAccountExtrasStore())
        val partial = partialBackend.fetchArticlesHtmlByIds(account, listOf("1", "2", "3"))
        assertEquals(listOf("1", "2"), partial.map { it.remoteId })
        assertTrue(maxConcurrent.get() <= 4)

        // 2. All-fail transient error still rethrows when 0 items succeeded
        val allFailBackend = MinifluxBackend(
            MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 503, "down") }),
            InMemoryAccountExtrasStore(),
        )
        val allFailErr = runCatching { allFailBackend.fetchArticlesHtmlByIds(account, listOf("1", "2")) }.exceptionOrNull()
        assertTrue(allFailErr is BackendException.TransientServer)

        // 3. 401 and 429 immediately rethrow even when another ID succeeded
        val err401Backend = MinifluxBackend(
            MinifluxApiClient(
                InMemoryCallFactory { req ->
                    if (req.url.encodedPath == "/v1/entries/1") {
                        inMemoryJsonResponse(req, 200, """{"id":1,"feed_id":10,"status":"unread","title":"A","content":"<p>A</p>"}""")
                    } else {
                        inMemoryJsonResponse(req, 401, "unauth")
                    }
                },
            ),
            InMemoryAccountExtrasStore(),
        )
        assertTrue(
            runCatching { err401Backend.fetchArticlesHtmlByIds(account, listOf("1", "2")) }.exceptionOrNull()
                is BackendException.Unauthorized,
        )

        val err429Backend = MinifluxBackend(
            MinifluxApiClient(
                callFactory = InMemoryCallFactory { req ->
                    if (req.url.encodedPath == "/v1/entries/1") {
                        inMemoryJsonResponse(req, 200, """{"id":1,"feed_id":10,"status":"unread","title":"A","content":"<p>A</p>"}""")
                    } else {
                        inMemoryJsonResponse(req, 429, "limit", Headers.headersOf("Retry-After", "10"))
                    }
                },
                rateLimitExecutor = RateLimitExecutor(sleepFn = {}, maxRateLimitRetries = 0),
            ),
            InMemoryAccountExtrasStore(),
        )
        assertTrue(
            runCatching { err429Backend.fetchArticlesHtmlByIds(account, listOf("1", "2")) }.exceptionOrNull()
                is BackendException.RateLimited,
        )
    }

    @Test
    fun `createMinifluxProvider with production StrictTransportGuardInterceptor enforces probe vs registered local origin`() = runTest {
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

            // 1. Auth probe succeeds before origin registration via LocalOriginAuthProbeTag
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":7,"username":"alice"}"""))
            val authRes = provider.authenticate(AuthSubmission.ServerToken(lanBaseUrl, "lan_key"))
            assertTrue(authRes is AuthVerificationResult.Success)
            val account = AccountRecord(
                id = AccountId("mf_lan"),
                provider = ProviderType.MINIFLUX,
                displayLabel = "alice",
                serverHost = "miniflux.lan",
                credentials = (authRes as AuthVerificationResult.Success).credentials,
            )

            // 2. Unregistered syncFeed and setFeedAutoFullText are blocked by StrictTransportGuardInterceptor
            val syncErr = runCatching {
                provider.feedBackend()!!.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
            }.exceptionOrNull()
            assertTrue(syncErr is BackendException.Network && syncErr.cause is IOException)

            val crawlerErr = runCatching {
                provider.feedBackend()!!.setFeedAutoFullText(account, "10", enabled = true)
            }.exceptionOrNull()
            assertTrue(crawlerErr is BackendException.Network && crawlerErr.cause is IOException)

            // 3. After registering origin, both syncFeed and setFeedAutoFullText succeed
            isOriginRegistered = true
            server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"LAN","crawler":false}]"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}"""))
            val syncRes = provider.feedBackend()!!.syncFeed(account, syncState = null, forceFullSync = true, feedWindowCutoffMs = 0L)
            assertTrue(syncRes.items.isEmpty())

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":10,"title":"LAN","crawler":true}"""))
            assertTrue(provider.feedBackend()!!.setFeedAutoFullText(account, "10", enabled = true))
        } finally {
            prodClient.dispatcher.executorService.shutdown()
            prodClient.connectionPool.evictAll()
        }
    }

    @Test
    fun `MinifluxApiClient rejects off-origin redirects and malformed or blank JSON responses`() = runTest {
        val account = testAccount(serverUrl = "https://reader.miniflux.app")
        val redirectClient = MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req.newBuilder().url("https://evil.example.com/v1/feeds").build(), 200, "[]") })
        assertTrue(runCatching { redirectClient.fetchFeeds(account) }.exceptionOrNull() is BackendException.Unauthorized)
        val badJsonClient = MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 200, "{not-valid-json") })
        assertTrue(runCatching { badJsonClient.fetchFeeds(account) }.exceptionOrNull() is BackendException.PermanentProtocol)
        val blankClient = MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 200, "   ") })
        assertTrue(runCatching { blankClient.verifyCredentials("https://reader.miniflux.app", "key") }.exceptionOrNull() is BackendException.PermanentProtocol)
        assertTrue(runCatching { blankClient.updateFeedCrawler(account, 10L, true) }.exceptionOrNull() is BackendException.PermanentProtocol)
    }

    @Test
    fun `persistCrawlerState canonicalizes ascending numeric order, filters non-positive IDs, and caps at maxStoredExtraIds`() = runTest {
        val extrasStore = InMemoryAccountExtrasStore()
        val backend = MinifluxBackend(MinifluxApiClient(okHttp), extrasStore, maxStoredExtraIds = 2)
        val account = testAccount()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":-1,"title":"Neg","crawler":true},{"id":0,"title":"Zero","crawler":true},{"id":30,"title":"Thirty","crawler":true},{"id":2,"title":"Two","crawler":true},{"id":10,"title":"Ten","crawler":true}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        repeat(3) { server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":0,"entries":[]}""")) }
        val syncRes = backend.syncFeed(account, null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L)
        repeat(5) { server.takeRequest() }
        val rawAccountExtras = extrasStore.getAccountExtrasJson(account.id)
        assertTrue("Expected canonical ascending capped IDs [\"2\",\"10\"], got $rawAccountExtras", rawAccountExtras.contains("""["2","10"]"""))
        assertFalse(rawAccountExtras.contains("\"30\"") || rawAccountExtras.contains("\"0\"") || rawAccountExtras.contains("\"-1\""))
        assertFalse(syncRes.updatedExtrasJson!!.contains("crawlerFeedIds") || syncRes.updatedExtrasJson!!.contains("feedCrawlerKnown"))
    }

    @Test
    fun `full sync switches unread pagination to asc when total is between threshold and cap and keeps desc otherwise`() = runTest {
        val account = testAccount()
        val recordedDirs1 = ArrayList<String>()
        val streamedIds1 = ArrayList<String>()
        val callFactory1 = InMemoryCallFactory { req ->
            when {
                req.url.encodedPath == "/v1/feeds" -> inMemoryJsonResponse(req, 200, "[]")
                req.url.queryParameter("status") == "unread" -> {
                    val key = "${req.url.queryParameter("direction").orEmpty()}:${req.url.queryParameter("offset")?.toIntOrNull() ?: 0}"
                    recordedDirs1.add(key)
                    val body = when (key) {
                        "desc:0" -> """{"total":5,"entries":[{"id":5,"feed_id":1,"status":"unread","title":"E5","content":"<p>5</p>"},{"id":4,"feed_id":1,"status":"unread","title":"E4","content":"<p>4</p>"}]}"""
                        "asc:0" -> """{"total":5,"entries":[{"id":1,"feed_id":1,"status":"unread","title":"E1","content":"<p>1</p>"},{"id":2,"feed_id":1,"status":"unread","title":"E2","content":"<p>2</p>"}]}"""
                        "asc:2" -> """{"total":5,"entries":[{"id":3,"feed_id":1,"status":"unread","title":"E3","content":"<p>3</p>"},{"id":4,"feed_id":1,"status":"unread","title":"E4","content":"<p>4</p>"}]}"""
                        else -> """{"total":5,"entries":[]}"""
                    }
                    inMemoryJsonResponse(req, 200, body)
                }
                else -> inMemoryJsonResponse(req, 200, """{"total":0,"entries":[]}""")
            }
        }
        val ascBackend = MinifluxBackend(MinifluxApiClient(callFactory1), InMemoryAccountExtrasStore(), pageSize = 2, maxUnreadPages = 5, maxFeedUnreadIds = 10, unreadAscSwitchThreshold = 3)
        val res1 = ascBackend.syncFeed(account, null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L, onHtmlChunk = { chunk -> streamedIds1.addAll(chunk.map { it.remoteId }) })
        assertEquals(listOf("desc:0", "asc:0", "asc:2"), recordedDirs1)
        assertEquals(setOf("1", "2", "3", "4", "5"), res1.items.map { it.remoteId }.toSet())
        assertEquals("Overlapping ID 4 must not be double-streamed", listOf("5", "4", "1", "2", "3"), streamedIds1)
        assertTrue(res1.truncatedLocations.isEmpty())
        assertEquals(setOf("1", "2", "3", "4", "5"), res1.authoritativeUnreadRemoteIds)

        // Case 2: total=12 > cap=10 -> stays pure desc so newest unread items are never dropped
        val recordedDirs2 = ArrayList<String>()
        val callFactory2 = InMemoryCallFactory { req ->
            when {
                req.url.encodedPath == "/v1/feeds" -> inMemoryJsonResponse(req, 200, "[]")
                req.url.queryParameter("status") == "unread" -> {
                    val dir = req.url.queryParameter("direction").orEmpty()
                    val off = req.url.queryParameter("offset")?.toIntOrNull() ?: 0
                    recordedDirs2.add("$dir:$off")
                    inMemoryJsonResponse(req, 200, """{"total":12,"entries":[{"id":${12 - off},"feed_id":1,"status":"unread","title":"E${12 - off}"},{"id":${11 - off},"feed_id":1,"status":"unread","title":"E${11 - off}"}]}""")
                }
                else -> inMemoryJsonResponse(req, 200, """{"total":0,"entries":[]}""")
            }
        }
        val descBackend = MinifluxBackend(MinifluxApiClient(callFactory2), InMemoryAccountExtrasStore(), pageSize = 2, maxUnreadPages = 5, maxFeedUnreadIds = 10, unreadAscSwitchThreshold = 3)
        val res2 = descBackend.syncFeed(account, null, forceFullSync = true, feedWindowCutoffMs = 1_757_408_000_000L)
        assertEquals(listOf("desc:0", "desc:2", "desc:4", "desc:6", "desc:8"), recordedDirs2)
        assertEquals((3..12).map { it.toString() }.toSet(), res2.items.map { it.remoteId }.toSet())
        assertEquals(setOf(NormalizedArticleLocation.FEED), res2.truncatedLocations)
        assertNull(res2.authoritativeUnreadRemoteIds)
    }
}
