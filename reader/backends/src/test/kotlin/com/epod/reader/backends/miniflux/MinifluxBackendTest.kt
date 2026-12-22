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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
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

        // 1. /v1/feeds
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
        assertEquals("1757408000", result.nextHistoryCursor)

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
        val req2 = server.takeRequest()
        assertTrue(req2.path!!.contains("status=unread") && req2.path!!.contains("globally_visible=true"))
        val req3 = server.takeRequest()
        assertTrue(req3.path!!.contains("status=read") && req3.path!!.contains("published_after=1757408000"))
        val req4 = server.takeRequest()
        assertTrue(req4.path!!.contains("starred=true"))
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
        repeat(4) { server.takeRequest() }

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
        val changedReq = server.takeRequest()
        val afterIdReq = server.takeRequest()

        assertEquals("/v1/feeds", feedsReq.path)
        assertTrue(changedReq.path!!.contains("changed_after="))
        assertTrue(changedReq.path!!.contains("order=changed_at") && changedReq.path!!.contains("direction=asc"))
        assertTrue(afterIdReq.path!!.contains("after_entry_id=201"))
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

        // 400 -> permanent failure; IOException -> transient failure
        val errOutcome = backend.bulkSetSeen(account, listOf("999"), seen = false)
        assertEquals(setOf("999"), errOutcome.permanentFailedRemoteIds)
        val netOutcome = backend.bulkSetSeen(account, listOf("888"), seen = false)
        assertEquals(setOf("888"), netOutcome.transientFailedRemoteIds)

        // 401 -> rethrows Unauthorized
        val unauthBackend = MinifluxBackend(
            MinifluxApiClient(InMemoryCallFactory { req -> inMemoryJsonResponse(req, 401, "nope") }),
            InMemoryAccountExtrasStore(),
        )
        val err401 = runCatching { unauthBackend.bulkSetSeen(account, listOf("1"), seen = true) }.exceptionOrNull()
        assertTrue(err401 is BackendException.Unauthorized)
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
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":80,"feed_id":30,"status":"unread","title":"Cached Full","content":"<p>Crawled body</p>"}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":82,"feed_id":30,"status":"removed","title":"Removed","content":"<p>Gone</p>"}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":83,"feed_id":30,"status":"unread","title":"Blank","content":"   "}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":84,"feed_id":31,"status":"unread","title":"Excerpt","content":"<p>Short excerpt</p>"}""",
            ),
        )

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
            listOf("/v1/entries/80", "/v1/entries/81", "/v1/entries/82", "/v1/entries/83", "/v1/entries/84"),
            List(5) { server.takeRequest().path },
        )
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
        repeat(3) { server.takeRequest() }
        val extras1 = SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), res1.updatedExtrasJson!!)
        assertEquals(IsoTimestamps.parseEpochMs("2025-10-08T10:10:00Z") / 1_000L, extras1.lastChangedAtSec)
        assertEquals(250L, extras1.lastMaxEntryId)
        assertEquals(setOf(NormalizedArticleLocation.FEED), res1.truncatedLocations)

        // Direction 2: after_entry_id is truncated at id=205 while changed_after has a higher id=900 entry ->
        // lastMaxEntryId must stay at 205 (not jump to 900).
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"title":"Feed A","crawler":false}]"""))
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
        repeat(3) { server.takeRequest() }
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
        val syncedExtras = SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), syncResult.updatedExtrasJson!!)
        assertTrue("Expected merged crawlerFeedIds in TabSyncExtras", "10" in syncedExtras.crawlerFeedIds)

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
}
