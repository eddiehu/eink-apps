package com.epod.reader.backends.feedbin

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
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

private class InMemoryAccountExtrasStore : AccountExtrasReader {
    val map = ConcurrentHashMap<AccountId, String>()
    var writeCount = 0

    override fun getAccountExtrasJson(accountId: AccountId): String = map[accountId] ?: "{}"

    override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) {
        writeCount++
        map[accountId] = extrasJson
    }
}

class FeedbinBackendTest {
    private lateinit var extrasStore: InMemoryAccountExtrasStore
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
        extrasStore = InMemoryAccountExtrasStore()
    }

    @After
    fun tearDown() {
        okHttp.connectionPool.evictAll()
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

    private fun testAccount(id: String = "fb_1") = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.FEEDBIN,
        displayLabel = "reader@example.com",
        serverHost = server.hostName,
        credentials = AuthCredentials.FeedbinBasic("reader@example.com", "secret-pass"),
    )

    private fun baseUrl(): String = server.url("").toString().trimEnd('/')

    @Test
    fun `authenticate sends Basic Auth handles 200 and 401 and public createFeedbinProvider enforces same-origin Link header`() = runTest {
        val provider = createFeedbinProvider(
            callFactory = okHttp,
            accountExtrasStore = extrasStore,
            baseUrl = baseUrl(),
        )
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!.supportsManualFullTextFetch)
        assertFalse(provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!.supportsRemoteProgressSync)
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.LATER]!!.supportsSaveUrl)
        assertTrue(provider.descriptor.capabilitiesByTab[TabSlot.LATER]!!.supportsArchive)

        server.enqueue(MockResponse().setResponseCode(200))
        val ok = provider.authenticate(AuthSubmission.Basic(" reader@example.com ", "secret-pass"))
        assertTrue(ok is AuthVerificationResult.Success)
        ok as AuthVerificationResult.Success
        assertEquals("reader@example.com", ok.displayLabel)
        val authReq = server.takeRequest()
        assertEquals("/v2/authentication.json", authReq.path)
        assertTrue(authReq.getHeader("Authorization")!!.startsWith("Basic "))

        server.enqueue(MockResponse().setResponseCode(401))
        val bad = provider.authenticate(AuthSubmission.Basic("reader@example.com", "wrong"))
        assertTrue(bad is AuthVerificationResult.Failure && bad.isUnauthorized)

        // Link header off-origin URL must be rejected without leaking Authorization
        val parsedSameOrigin = FeedbinLinkHeaderParser.parseNextSameOriginUrl(
            linkHeaders = listOf("""<${baseUrl()}/v2/entries.json?page=2>; rel="next""""),
            requestUrl = "${baseUrl()}/v2/entries.json".toHttpUrl(),
            baseOrigin = baseUrl().toHttpUrl(),
        )
        assertNotNull(parsedSameOrigin)

        val offOriginBase = offOriginServer.url("").toString().trimEnd('/')
        val rejectedOffOrigin = FeedbinLinkHeaderParser.parseNextSameOriginUrl(
            linkHeaders = listOf("""<$offOriginBase/v2/entries.json?page=2>; rel="next""""),
            requestUrl = "${baseUrl()}/v2/entries.json".toHttpUrl(),
            baseOrigin = baseUrl().toHttpUrl(),
        )
        assertNull(rejectedOffOrigin)

        // Verify sync stops before hitting offOriginServer when Link header points off-origin
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // subscriptions
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // icons
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // starred
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Link", """<$offOriginBase/v2/entries.json?page=2>; rel="next"""")
                .setBody("[]"),
        )
        provider.feedBackend()!!.syncFeed(
            account = testAccount(),
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_700_000_000_000L,
        )
        assertEquals(0, offOriginRequestCount())
    }

    @Test
    fun `FeedbinBackend production cap companion constants match expected defaults`() {
        assertEquals(10_000, FeedbinBackend.MAX_FEED_UNREAD_IDS)
        assertEquals(500, FeedbinBackend.MAX_MISSING_UNREAD_IDS)
        assertEquals(10_000, FeedbinBackend.MAX_STORED_EXTRA_IDS)
    }

    @Test
    fun `initial and incremental syncFeed normalize icons, paginate same-origin Link, sort missing unread ascending up to cap, and exclude Pages feed`() = runTest {
        val account = testAccount()
        extrasStore.setAccountExtrasJson(account.id, """{"pages_feed_id":999,"is_authoritative":true}""")
        var fakeNow = 1_704_067_200_000L
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { fakeNow },
            maxFeedUnreadIds = 20,
        )

        // 12 unread IDs (1000..1011), plus entry 101 in page 1, entry 102 in page 2, entry 9990 in Pages feed
        val manyUnreadIds = (1000L..1011L).toList() + listOf(101L)
        val expectedFetchedMissing = (1000L..1011L).sorted()

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[{"id":1,"feed_id":10,"title":"Example Blog","feed_url":"https://www.example.com/feed.xml","site_url":"https://www.example.com"}]""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[{"host":"example.com","url":"https://cdn.example.com/favicon.png"}]""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(manyUnreadIds.joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[102]"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Link", """<${baseUrl()}/v2/entries.json?page=2>; rel="next"""")
                .setBody(
                    """[
                        {"id":101,"feed_id":10,"title":"A &amp; B","author":"Alice","summary":"Plain <summary>","url":"https://www.example.com/p1","published":"2024-01-01T00:00:00Z"},
                        {"id":9990,"feed_id":999,"title":"Pages Doc","url":"https://saved.test/p9990","published":"2024-01-01T00:00:00Z"}
                    ]""",
                ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[{"id":102,"feed_id":10,"title":"Read Starred","content":"<p>Body</p>","url":"https://www.example.com/p2","published":"2024-01-01T01:00:00Z"}]""",
            ),
        )
        val entriesJson = expectedFetchedMissing.joinToString(",", "[", "]") { id ->
            """{"id":$id,"feed_id":10,"title":"Old Unread $id","summary":"Excerpt $id","published":"2023-12-01T00:00:00Z"}"""
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody(entriesJson))

        val initial = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
        )

        // Check requests: missing IDs fetched ascending
        assertEquals(7, serverRequestCount())
        val chunkPaths = List(7) { server.takeRequest().path!! }.filter { it.contains("ids=") }
        assertEquals(1, chunkPaths.size)
        assertTrue(chunkPaths.first().contains("ids=1000") && chunkPaths.first().contains("1011"))

        // Pages feed (9990) excluded; www.example.com normalized to bare icon host example.com
        assertNull(initial.items.firstOrNull { it.remoteId == "9990" })
        assertEquals(14, initial.items.size)
        val p1 = initial.items.first { it.remoteId == "101" }
        assertEquals("https://cdn.example.com/favicon.png", p1.sourceIconUrl)
        assertFalse(p1.isSeen)
        assertFalse(p1.isFavorite)
        assertTrue(p1.htmlContent!!.contains("Plain &lt;summary&gt;"))

        val p2 = initial.items.first { it.remoteId == "102" }
        assertTrue(p2.isSeen)
        assertTrue(p2.isFavorite)
        assertTrue(initial.authoritativeUnreadRemoteIds!!.contains("101"))
        assertEquals(setOf("102"), initial.authoritativeStarredRemoteIds)
        assertTrue(initial.truncatedLocations.isEmpty())

        // Incremental sync uses lastWatermark - 2m and fetches newly unread/starred IDs even if missed by since=
        fakeNow += 300_000L // +5 minutes
        val prevState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = initial.syncWatermarkIsoOrMs,
            backfillCompleted = true,
            providerExtrasJson = initial.updatedExtrasJson!!,
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Example Blog"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[101, 2001]")) // 2001 newly unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("[102, 2002]")) // 2002 newly starred
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // entries?since= empty
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[
                    {"id":2001,"feed_id":10,"title":"Newly Unread","summary":"New","published":"2023-12-10T00:00:00Z"},
                    {"id":2002,"feed_id":10,"title":"Newly Starred","summary":"Star","published":"2023-12-10T00:00:00Z"}
                ]""",
            ),
        )

        val delta = backend.syncFeed(
            account = account,
            syncState = prevState,
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = initial.items.mapTo(HashSet()) { it.remoteId },
        )
        // Drain exact 6 delta requests (7 initial + 6 delta = 13)
        assertEquals(13, serverRequestCount())
        val deltaPaths = List(6) { server.takeRequest().path!! }
        assertTrue(deltaPaths.any { it.contains("since=2023-12-31T23%3A58%3A00Z") || it.contains("since=2023-12-31T23:58:00Z") })
        assertEquals(setOf("2001", "2002"), delta.items.map { it.remoteId }.toSet())
        assertTrue(delta.authoritativeUnreadRemoteIds!!.contains("2001"))
        assertTrue(delta.authoritativeStarredRemoteIds!!.contains("2002"))
    }

    @Test
    fun `bulkSetSeen chunks 1000+, requires Content-Type json, maps omitted IDs as permanent failures, and Later bulkSetSeen is zero-HTTP no-op`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
        )
        val feedBackend = backend.asFeedBackend()
        val laterBackend = backend.asLaterBackend()

        // 1. LaterBackend.bulkSetSeen is strict no-op (0 HTTP calls)
        val laterOutcome = laterBackend.bulkSetSeen(account, listOf("10", "20"), seen = true)
        assertEquals(setOf("10", "20"), laterOutcome.succeededRemoteIds)
        assertEquals(0, serverRequestCount())

        // 2. FeedBackend.bulkSetSeen(seen=true) >1000 IDs chunks <=1000 and marks omitted IDs permanently failed
        val ids = (1..1005).map { it.toString() }
        val chunk1Succeeded = (1L..999L).joinToString(",", "[", "]") // ID 1000 omitted!
        val chunk2Succeeded = (1001L..1005L).joinToString(",", "[", "]")
        server.enqueue(MockResponse().setResponseCode(200).setBody(chunk1Succeeded))
        server.enqueue(MockResponse().setResponseCode(200).setBody(chunk2Succeeded))

        val outcome = feedBackend.bulkSetSeen(account, ids, seen = true)
        assertEquals(1004, outcome.succeededRemoteIds.size)
        assertEquals(setOf("1000"), outcome.permanentFailedRemoteIds)

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("DELETE", req1.method)
        assertEquals("/v2/unread_entries.json", req1.path)
        assertTrue(req1.getHeader("Content-Type")!!.contains("application/json"))
        assertTrue(req1.getHeader("Content-Type")!!.lowercase().contains("charset=utf-8"))
        assertEquals("DELETE", req2.method)

        // 3. setFavorite sends POST / DELETE with Content-Type: application/json; charset=utf-8
        server.enqueue(MockResponse().setResponseCode(200).setBody("[55]"))
        feedBackend.setFavorite(account, "55", isFavorite = true, knownOpaqueTagsJson = "[]")
        val starReq = server.takeRequest()
        assertEquals("POST", starReq.method)
        assertEquals("/v2/starred_entries.json", starReq.path)
        assertTrue(starReq.getHeader("Content-Type")!!.contains("application/json"))
        assertTrue(starReq.getHeader("Content-Type")!!.lowercase().contains("charset=utf-8"))

        // 4. fetchArticleHtml fetches /v2/entries/{id}.json
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":55,"feed_id":10,"title":"Single","content":"<p>Single body</p>","url":"https://example.com/55","published":"2024-01-01T00:00:00Z"}""",
            ),
        )
        val doc = feedBackend.fetchArticleHtml(account, "55")
        assertNotNull(doc)
        assertEquals("<p>Single body</p>", doc!!.htmlContent)
    }

    @Test
    fun `Pages discovery, saveUrl 422, unread-Later vs read-Archive, zero-pages clean return, and full-text extraction 403-404-410 retry`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
        )
        val laterBackend = backend.asLaterBackend()

        // 1. saveUrl 422 maps to PermanentProtocol(422)
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":"Unprocessable Entity"}"""))
        val err422 = runCatching {
            laterBackend.saveUrl(account, "https://example.com/bad", syncState = null)
        }.exceptionOrNull()
        assertTrue(err422 is BackendException.PermanentProtocol && err422.statusCode == 422)
        val badSaveReq = server.takeRequest()
        assertEquals("POST", badSaveReq.method)
        assertTrue(badSaveReq.getHeader("Content-Type")!!.contains("application/json"))
        assertTrue(badSaveReq.getHeader("Content-Type")!!.lowercase().contains("charset=utf-8"))

        // 2. Zero pages returns clean empty result when no candidate Pages feed is found
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // subscriptions
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // icons
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // starred
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // recent entries
        val emptyLater = laterBackend.syncLaterAndArchive(
            account = account,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )
        assertTrue(emptyLater.items.isEmpty())
        assertTrue(emptyLater.historyInitialized)
        assertTrue(emptyLater.historyExhausted)
        assertNull(emptyLater.syncWatermarkIsoOrMs)

        // Drain 5 requests
        repeat(5) { server.takeRequest() }

        // 3. Discovery skips 404/403 candidate feed probes, persists Pages feed id, splits unread Later vs read Archive
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Subscribed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // icons
        server.enqueue(MockResponse().setResponseCode(200).setBody("[901]")) // unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("[902]")) // starred
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[
                    {"id":801,"feed_id":404,"title":"Other unsubscribed"},
                    {"id":802,"feed_id":403,"title":"Forbidden feed"},
                    {"id":901,"feed_id":777,"title":"Saved Page"}
                ]""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(404)) // /v2/feeds/404.json skipped
        server.enqueue(MockResponse().setResponseCode(403)) // /v2/feeds/403.json skipped
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":777,"title":"Pages","feed_url":"https://feedbin.com/pages/secret-token","site_url":"https://feedbin.com"}""",
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Link", """<${baseUrl()}/v2/feeds/777/entries.json?page=2>; rel="next"""")
                .setBody(
                    """[
                        {"id":901,"feed_id":777,"title":"Unread Page","url":"https://site.test/u","published":"2024-01-01T00:00:00Z"},
                        {"id":902,"feed_id":777,"title":"Read Starred Page","url":"https://site.test/a","published":"2024-01-01T00:00:00Z"}
                    ]""",
                ),
        )
        // Remaining 4 of MAX_PAGES_INITIAL_ARCHIVE_PAGES (5) end with page=6 cursor for loadMoreArchive
        for (p in 2..5) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Link", """<${baseUrl()}/v2/feeds/777/entries.json?page=${p + 1}>; rel="next"""")
                    .setBody("[]"),
            )
        }

        val pagesSync = laterBackend.syncLaterAndArchive(
            account = account,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )
        assertTrue(extrasStore.getAccountExtrasJson(account.id).contains("777"))
        val laterDoc = pagesSync.items.first { it.remoteId == "901" }
        val archiveDoc = pagesSync.items.first { it.remoteId == "902" }
        assertEquals(NormalizedArticleLocation.LATER, laterDoc.location)
        assertFalse(laterDoc.isSeen)
        assertEquals(NormalizedArticleLocation.ARCHIVE, archiveDoc.location)
        assertTrue(archiveDoc.isSeen)
        assertTrue(archiveDoc.isFavorite)
        assertNotNull(pagesSync.nextHistoryCursor)

        // Drain 13 discovery + entries requests (6 earlier + 13 = 19), then test loadMoreArchive
        assertEquals(19, serverRequestCount())
        repeat(13) { server.takeRequest() }
        server.enqueue(MockResponse().setResponseCode(200).setBody("[901]")) // unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // starred
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // icons
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[{"id":903,"feed_id":777,"title":"Older Archive","url":"https://site.test/old","published":"2023-12-01T00:00:00Z"}]""",
            ),
        )
        val archivePage = laterBackend.loadMoreArchive(
            account,
            TabSyncState(accountId = account.id.value, historyCursor = pagesSync.nextHistoryCursor),
        )
        assertEquals(1, archivePage.items.size)
        assertEquals(NormalizedArticleLocation.ARCHIVE, archivePage.items.first().location)
        assertNull(archivePage.nextCursor)

        // 4. saveUrl 200 persists pagesFeedId cleanly
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":904,"feed_id":888,"title":"Fresh Save","url":"https://site.test/fresh","content":"<p>Saved</p>"}""",
            ),
        )
        val saved = laterBackend.saveUrl(account, "https://site.test/fresh", syncState = null)
        assertEquals("904", saved.remoteId)
        assertTrue(extrasStore.getAccountExtrasJson(account.id).contains("888"))

        // 5. fetchFullArticleHtml sends ZERO Authorization header to offOriginServer & retries 1x on 403/404/410
        val freshUrl = offOriginServer.url("/extract/fresh-tok").toString()
        for (expiredCode in listOf(403, 404, 410)) {
            val staleUrl = offOriginServer.url("/extract/stale-$expiredCode").toString()
            offOriginServer.enqueue(MockResponse().setResponseCode(expiredCode))
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"id":904,"feed_id":888,"extracted_content_url":"$freshUrl"}""",
                ),
            )
            offOriginServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"title":"Full Title","content":"<article><p>Full body text</p></article>","author":"Bob","word_count":440,"url":"https://site.test/fresh"}""",
                ),
            )

            val extracted = laterBackend.fetchFullArticleHtml(account, "904", cachedExtractedUrl = staleUrl)
            assertNotNull(extracted)
            assertEquals("<article><p>Full body text</p></article>", extracted!!.htmlContent)
            assertEquals(freshUrl, extracted.freshExtractedContentUrl)

            val staleExtractReq = offOriginServer.takeRequest()
            assertNull("Never send Authorization to extracted_content_url", staleExtractReq.getHeader("Authorization"))
            val freshExtractReq = offOriginServer.takeRequest()
            assertNull("Never send Authorization to extracted_content_url", freshExtractReq.getHeader("Authorization"))
            server.takeRequest() // consume /v2/entries/904.json
        }
    }

    @Test
    fun `503 triggers backoff retry via RateLimitExecutor`() = runTest {
        val sleptDurations = mutableListOf<Long>()
        val executor = RateLimitExecutor(
            clockMs = { 10_000L },
            sleepFn = { ms -> sleptDurations.add(ms) },
            maxRateLimitRetries = 2,
        )
        val api = FeedbinApiClient(
            callFactory = okHttp,
            baseUrl = baseUrl(),
            rateLimitExecutor = executor,
        )
        server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "1"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        val subs = api.listSubscriptions(testAccount())
        assertTrue(subs.isEmpty())
        assertEquals(listOf(1_000L), sleptDurations)
    }

    @Test
    fun `syncLaterAndArchive preserves entryIds matching subscribed feedIds, marks LATER truncated past maxMissingUnreadIds, omits ARCHIVE htmlContent, coalesces cycle reads, and supports incremental sync`() = runTest {
        val account = testAccount()
        extrasStore.setAccountExtrasJson(account.id, """{"pages_feed_id":777,"is_authoritative":true}""")
        var fakeNow = 1_704_067_200_000L
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { fakeNow },
            maxMissingUnreadIds = 5,
        )

        // 1. Cycle coalescing across syncFeed + syncLaterAndArchive shares 4 account-level calls
        val feedSubscribedEntryIds = (10_000L..10_004L).toList() // RSS unread IDs should be excluded or separated cleanly
        val extraUnreadPages = (20_000L..20_006L).toList() // 7 unread IDs > injected maxMissingUnreadIds (5)
        val allUnreadIds = feedSubscribedEntryIds + extraUnreadPages + listOf(901L)
        val expectedMissingPages = extraUnreadPages.sortedDescending().take(5)

        var subCalls = 0
        var iconCalls = 0
        var unreadCalls = 0
        var starredCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/v2/subscriptions.json" -> {
                        subCalls++
                        MockResponse().setResponseCode(200).setBody(
                            """[{"id":1,"feed_id":10,"title":"RSS Blog","feed_url":"https://rss.example/feed","site_url":"https://rss.example"}]""",
                        )
                    }
                    path == "/v2/icons.json" -> {
                        iconCalls++
                        MockResponse().setResponseCode(200).setBody("[]")
                    }
                    path == "/v2/unread_entries.json" -> {
                        unreadCalls++
                        MockResponse().setResponseCode(200).setBody(allUnreadIds.joinToString(",", "[", "]"))
                    }
                    path == "/v2/starred_entries.json" -> {
                        starredCalls++
                        MockResponse().setResponseCode(200).setBody("[902]")
                    }
                    path.startsWith("/v2/feeds/777/entries.json") && !path.contains("since=") -> {
                        val page = request.requestUrl?.queryParameter("page")?.toIntOrNull() ?: 1
                        val body = if (page == 1) {
                            """[
                                {"id":901,"feed_id":777,"title":"Unread Page","content":"<p>Later HTML</p>","url":"https://site.test/later","published":"2024-01-01T00:00:00Z"},
                                {"id":902,"feed_id":777,"title":"Archived Page","content":"<p>Archive HTML should be omitted</p>","url":"https://site.test/arch","published":"2024-01-01T00:00:00Z"}
                            ]"""
                        } else {
                            "[]"
                        }
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Link", """<${baseUrl()}/v2/feeds/777/entries.json?page=${page + 1}>; rel="next"""")
                            .setBody(body)
                    }
                    path.startsWith("/v2/entries.json?ids=") -> {
                        val idsParam = request.requestUrl!!.queryParameter("ids")!!
                        val ids = idsParam.split(",").map { it.toLong() }
                        val json = ids.joinToString(",", "[", "]") { id ->
                            if (id in feedSubscribedEntryIds) {
                                """{"id":$id,"feed_id":10,"title":"RSS $id"}"""
                            } else {
                                """{"id":$id,"feed_id":777,"title":"Page $id","content":"<p>Page $id</p>"}"""
                            }
                        }
                        MockResponse().setResponseCode(200).setBody(json)
                    }
                    path.startsWith("/v2/entries.json?mode=extended&per_page=100&since=") -> {
                        MockResponse().setResponseCode(200).setBody("[]")
                    }
                    path.startsWith("/v2/feeds/777/entries.json") && path.contains("since=") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """[{"id":950,"feed_id":777,"title":"New Incremental Page","content":"<p>Delta body</p>","url":"https://site.test/delta","published":"2024-01-01T00:04:00Z"}]""",
                        )
                    }
                    else -> MockResponse().setResponseCode(200).setBody("[]")
                }
            }
        }

        // First call syncFeed, then syncLaterAndArchive with SAME syncCycleId
        backend.asFeedBackend().syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
            syncCycleId = "cycle-1",
        )
        val pagesRes = backend.asLaterBackend().syncLaterAndArchive(
            account = account,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
            syncCycleId = "cycle-1",
        )

        // Coalesced shared endpoints called ONLY ONCE for cycle-1!
        assertEquals(1, subCalls)
        assertEquals(1, iconCalls)
        assertEquals(1, unreadCalls)
        assertEquals(1, starredCalls)

        // LATER kept htmlContent; ARCHIVE omitted htmlContent while preserving wordCount/summary
        val laterDoc = pagesRes.items.first { it.remoteId == "901" }
        val archiveDoc = pagesRes.items.first { it.remoteId == "902" }
        assertEquals("<p>Later HTML</p>", laterDoc.htmlContent)
        assertNull(archiveDoc.htmlContent)
        assertTrue(archiveDoc.wordCount > 0)

        // Because 12 missing unread IDs > 5 AND hasMoreArchive == true, BOTH ARCHIVE and LATER are truncated!
        assertTrue(NormalizedArticleLocation.ARCHIVE in pagesRes.truncatedLocations)
        assertTrue(NormalizedArticleLocation.LATER in pagesRes.truncatedLocations)
        assertEquals(expectedMissingPages.size + 2, pagesRes.items.size)

        // 2. includeHtmlContent = false omits htmlContent even on LATER items
        val noHtmlLater = backend.asLaterBackend().syncLaterAndArchive(
            account = account,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = false,
            syncCycleId = "cycle-2",
        )
        assertNull(noHtmlLater.items.first { it.remoteId == "901" }.htmlContent)

        // 3. Incremental syncLaterAndArchive uses since=<lastWatermark - 2m>, clears authoritativeLocations, sets historyInitialized=false
        fakeNow += 300_000L
        val prevLaterState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = pagesRes.syncWatermarkIsoOrMs,
            historyCursor = pagesRes.nextHistoryCursor,
            historyPaginationInitialized = true,
            historyExhausted = false,
            backfillCompleted = true,
            providerExtrasJson = pagesRes.updatedExtrasJson!!,
        )
        // Drain recorded requests before incremental sync
        val beforeCount = serverRequestCount()
        repeat(beforeCount) { server.takeRequest() }
        val deltaLater = backend.asLaterBackend().syncLaterAndArchive(
            account = account,
            syncState = prevLaterState,
            forceFullSync = false,
            includeHtmlContent = true,
            syncCycleId = "cycle-3",
        )
        assertTrue(deltaLater.authoritativeLocations.isEmpty())
        assertFalse(deltaLater.historyInitialized)
        assertNotNull(deltaLater.authoritativeUnreadRemoteIds)
        assertNotNull(deltaLater.authoritativeStarredRemoteIds)
        assertEquals(listOf("950"), deltaLater.items.map { it.remoteId })
        val afterCount = serverRequestCount() - beforeCount
        val deltaSinceReq = (0 until afterCount).map { server.takeRequest().path!! }
        assertTrue(deltaSinceReq.any { it.contains("/v2/feeds/777/entries.json") && it.contains("since=") })
    }

    @Test
    fun `unread and starred IDs past maxStoredExtraIds persist floor IDs and prevent incremental re-fetch loops`() = runTest {
        val account = testAccount()
        var fakeNow = 1_704_067_200_000L
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { fakeNow },
            maxFeedUnreadIds = 20,
            maxMissingUnreadIds = 20,
            maxStoredExtraIds = 10,
        )

        // 15 unread IDs (1..15) and 15 starred IDs (20001..20015); initial sync returns entries 1..15/20001..20015
        val unreadIds = (1L..15L).toList()
        val starredIds = (20001L..20015L).toList()
        val initialEntries = (unreadIds + starredIds).joinToString(",", "[", "]") { id ->
            """{"id":$id,"feed_id":10,"title":"Entry $id","published":"2024-01-01T00:00:00Z"}"""
        }

        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(unreadIds.joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody(starredIds.joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody(initialEntries))

        val initial = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
        )
        val decodedExtras = com.epod.reader.backends.common.SharedJson.json.decodeFromString(
            FeedbinTabSyncExtras.serializer(),
            initial.updatedExtrasJson!!,
        )
        // Stored top 10 -> unreadFloorId = 6, starredFloorId = 20006
        assertEquals(6L, decodedExtras.unreadFloorId)
        assertEquals(20006L, decodedExtras.starredFloorId)
        assertEquals(10, decodedExtras.lastUnreadIds.size)
        assertEquals(10, decodedExtras.lastStarredIds.size)

        // Drain initial 5 requests
        repeat(5) { server.takeRequest() }

        // Next incremental sync: same 1..5 are still unread (below floor!), plus 12000 is newly unread, and 32000 is newly starred
        fakeNow += 300_000L
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody((unreadIds + 12000L).joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody((starredIds + 32000L).joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // entries?since=
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[
                    {"id":12000,"feed_id":10,"title":"New Unread"},
                    {"id":32000,"feed_id":10,"title":"New Starred"}
                ]""",
            ),
        )

        val delta = backend.syncFeed(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                lastSyncWatermark = initial.syncWatermarkIsoOrMs,
                backfillCompleted = true,
                providerExtrasJson = initial.updatedExtrasJson!!,
            ),
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = unreadIds.mapTo(HashSet()) { it.toString() },
        )
        assertEquals(setOf("12000", "32000"), delta.items.map { it.remoteId }.toSet())
        val deltaReqCount = serverRequestCount() - 5
        val paths = (0 until deltaReqCount).map { server.takeRequest().path!! }
        val idsReq = paths.single { it.contains("ids=") }
        assertTrue(idsReq.contains("12000") && idsReq.contains("32000"))
        assertFalse("Old IDs below unreadFloorId must NOT be re-fetched", idsReq.contains("ids=1,"))
        assertFalse("Old IDs below starredFloorId must NOT be re-fetched", idsReq.contains("20001"))
    }

    @Test
    fun `moveToLater, archiveArticle, and setFavorite(false) send expected HTTP methods and reject invalid IDs`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
        )
        val laterBackend = backend.asLaterBackend()

        // 1. moveToLater -> POST /v2/unread_entries.json
        server.enqueue(MockResponse().setResponseCode(200).setBody("[301]"))
        laterBackend.moveToLater(account, "301", fromFeedInPlace = false)
        val moveReq = server.takeRequest()
        assertEquals("POST", moveReq.method)
        assertEquals("/v2/unread_entries.json", moveReq.path)
        assertTrue(moveReq.getHeader("Content-Type")!!.contains("application/json"))
        assertTrue(moveReq.getHeader("Content-Type")!!.lowercase().contains("charset=utf-8"))
        assertTrue(moveReq.body.readUtf8().contains("301"))

        // 2. archiveArticle -> DELETE /v2/unread_entries.json
        server.enqueue(MockResponse().setResponseCode(200).setBody("[301]"))
        laterBackend.archiveArticle(account, "301")
        val archReq = server.takeRequest()
        assertEquals("DELETE", archReq.method)
        assertEquals("/v2/unread_entries.json", archReq.path)
        assertTrue(archReq.getHeader("Content-Type")!!.contains("application/json"))
        assertTrue(archReq.getHeader("Content-Type")!!.lowercase().contains("charset=utf-8"))
        assertTrue(archReq.body.readUtf8().contains("301"))

        // 3. setFavorite(false) -> DELETE /v2/starred_entries.json
        server.enqueue(MockResponse().setResponseCode(200).setBody("[301]"))
        val returnedTags = laterBackend.setFavorite(account, "301", isFavorite = false, knownOpaqueTagsJson = """["keep"]""")
        assertEquals("""["keep"]""", returnedTags)
        val unstarReq = server.takeRequest()
        assertEquals("DELETE", unstarReq.method)
        assertEquals("/v2/starred_entries.json", unstarReq.path)
        assertTrue(unstarReq.getHeader("Content-Type")!!.contains("application/json"))
        assertTrue(unstarReq.getHeader("Content-Type")!!.lowercase().contains("charset=utf-8"))
        assertTrue(unstarReq.body.readUtf8().contains("301"))

        // 4. Non-numeric remoteId throws PermanentProtocol(400) without hitting network
        val badIdErr = runCatching {
            laterBackend.moveToLater(account, "not-a-number", fromFeedInPlace = false)
        }.exceptionOrNull()
        assertTrue(badIdErr is BackendException.PermanentProtocol && badIdErr.statusCode == 400)
        assertEquals(3, serverRequestCount())
    }

    @Test
    fun `loadMoreArchive rejects off-origin historyCursor with PermanentProtocol 400 and multi-link Link header parses rel next prefetch`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
        )
        val offOriginBase = offOriginServer.url("").toString().trimEnd('/')

        // 1. Off-origin historyCursor fails before network calls
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // starred
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // icons
        val offOriginErr = runCatching {
            backend.loadMoreArchive(
                account = account,
                syncState = TabSyncState(
                    accountId = account.id.value,
                    historyCursor = "$offOriginBase/v2/feeds/777/entries.json?page=2",
                ),
            )
        }.exceptionOrNull()
        assertTrue(offOriginErr is BackendException.PermanentProtocol && offOriginErr.statusCode == 400)
        assertEquals(0, offOriginRequestCount())
        assertEquals(3, serverRequestCount())
        repeat(3) { server.takeRequest() }

        // 2. Multi-link Link header ignores off-origin rel="prev" and extracts same-origin rel="next prefetch"
        val parsedNext = FeedbinLinkHeaderParser.parseNextSameOriginUrl(
            linkHeaders = listOf("""<https://other.example/p1>; rel="prev", <${baseUrl()}/v2/entries.json?page=2>; rel="next prefetch""""),
            requestUrl = "${baseUrl()}/v2/entries.json".toHttpUrl(),
            baseOrigin = baseUrl().toHttpUrl(),
        )
        assertEquals("${baseUrl()}/v2/entries.json?page=2", parsedNext?.toString())

        // Off-origin rel="next" after same-origin rel="prev" still returns null
        val rejectedNext = FeedbinLinkHeaderParser.parseNextSameOriginUrl(
            linkHeaders = listOf("""<${baseUrl()}/v2/entries.json?page=1>; rel="prev", <$offOriginBase/v2/entries.json?page=2>; rel="next prefetch""""),
            requestUrl = "${baseUrl()}/v2/entries.json".toHttpUrl(),
            baseOrigin = baseUrl().toHttpUrl(),
        )
        assertNull(rejectedNext)
    }

    @Test
    fun `fetchFullArticleHtml handles null cachedExtractedUrl and double-403 returning null`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
        )
        val extractedUrl = offOriginServer.url("/extract/from-entry").toString()

        // 1. cachedExtractedUrl = null -> fetches /v2/entries/{id}.json first, then unauthenticated extracted_content_url
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":904,"feed_id":888,"extracted_content_url":"$extractedUrl"}""",
            ),
        )
        offOriginServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"title":"Null Cache Title","content":"<p>Fetched without cache</p>","author":"Alice","word_count":200,"url":"https://site.test/null-cache"}""",
            ),
        )
        val res = backend.asLaterBackend().fetchFullArticleHtml(account, "904", cachedExtractedUrl = null)
        assertNotNull(res)
        assertEquals("<p>Fetched without cache</p>", res!!.htmlContent)
        assertEquals(extractedUrl, res.freshExtractedContentUrl)
        assertEquals("/v2/entries/904.json?mode=extended", server.takeRequest().path)
        assertNull(offOriginServer.takeRequest().getHeader("Authorization"))

        // 2. Double-403 (cached URL returns 403, refreshed URL also returns 403) -> returns null cleanly
        val staleUrl = offOriginServer.url("/extract/stale").toString()
        val refreshedUrl = offOriginServer.url("/extract/also-expired").toString()
        offOriginServer.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":904,"feed_id":888,"extracted_content_url":"$refreshedUrl"}""",
            ),
        )
        offOriginServer.enqueue(MockResponse().setResponseCode(403))

        val double403 = backend.asLaterBackend().fetchFullArticleHtml(account, "904", cachedExtractedUrl = staleUrl)
        assertNull(double403)
        assertEquals(2, serverRequestCount())
        assertEquals(3, offOriginRequestCount())
    }

    @Test
    fun `503 retry exhaustion throws TransientServer 503 without poisoning shared 429 cooldown for sibling calls`() = runTest {
        val sleptDurations = mutableListOf<Long>()
        val executor = RateLimitExecutor(
            clockMs = { 10_000L },
            sleepFn = { ms -> sleptDurations.add(ms) },
            maxRateLimitRetries = 2,
        )
        val api = FeedbinApiClient(
            callFactory = okHttp,
            baseUrl = baseUrl(),
            rateLimitExecutor = executor,
        )
        val account = testAccount()

        // 1 initial attempt + 2 retries = 3x 503 -> TransientServer(503)
        repeat(3) {
            server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "1"))
        }
        // Sibling call on same account succeeds immediately with 0 cooldown block
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        val err = runCatching {
            api.listSubscriptions(account)
        }.exceptionOrNull()
        assertTrue(err is BackendException.TransientServer && err.statusCode == 503)
        assertEquals(listOf(1_000L, 1_000L), sleptDurations)

        val siblingIcons = api.listIcons(account)
        assertTrue(siblingIcons.isEmpty())
        assertEquals(4, serverRequestCount())
    }

    @Test
    fun `Pages sync does not drop entry ID colliding with subscribed feed_id and marks LATER truncated when RSS unread IDs saturate cap`() = runTest {
        val account = testAccount()
        extrasStore.setAccountExtrasJson(account.id, """{"pages_feed_id":777,"is_authoritative":true}""")
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { 1_704_067_200_000L },
            maxMissingUnreadIds = 5,
        )

        // Subscribed feed_id is 10L AND an unread Pages entry has entry.id = 10L!
        // Also 7 high-numbered RSS unread entries (30_000..30_006) saturate maxMissingUnreadIds = 5.
        val rssUnreadIds = (30_000L..30_006L).toList()
        val allUnread = rssUnreadIds + listOf(10L)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/v2/subscriptions.json" -> MockResponse().setResponseCode(200).setBody(
                        """[{"id":1,"feed_id":10,"title":"Subscribed Blog","feed_url":"https://blog.test/feed"}]""",
                    )
                    path == "/v2/icons.json" -> MockResponse().setResponseCode(200).setBody("[]")
                    path == "/v2/unread_entries.json" -> MockResponse().setResponseCode(200).setBody(
                        allUnread.joinToString(",", "[", "]"),
                    )
                    path == "/v2/starred_entries.json" -> MockResponse().setResponseCode(200).setBody("[]")
                    path.startsWith("/v2/feeds/777/entries.json") && !path.contains("since=") -> {
                        val page = request.requestUrl?.queryParameter("page")?.toIntOrNull() ?: 1
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Link", """<${baseUrl()}/v2/feeds/777/entries.json?page=${page + 1}>; rel="next"""")
                            .setBody("""[{"id":902,"feed_id":777,"title":"Archived Page","published":"2024-01-01T00:00:00Z"}]""")
                    }
                    path.startsWith("/v2/entries.json?ids=") -> {
                        val ids = request.requestUrl!!.queryParameter("ids")!!.split(",").map { it.toLong() }
                        val body = ids.joinToString(",", "[", "]") { id ->
                            if (id == 10L) {
                                """{"id":10,"feed_id":777,"title":"Collision Page","content":"<p>Kept</p>"}"""
                            } else {
                                """{"id":$id,"feed_id":10,"title":"RSS $id"}"""
                            }
                        }
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    path.startsWith("/v2/feeds/777/entries.json") && path.contains("since=") -> {
                        MockResponse().setResponseCode(200).setBody("[]")
                    }
                    else -> MockResponse().setResponseCode(200).setBody("[]")
                }
            }
        }

        // 1. Saturated initial sync marks LATER truncated so missing entry.id=10L won't be deleted
        val saturatedInitial = backend.asLaterBackend().syncLaterAndArchive(
            account = account,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )
        assertTrue(NormalizedArticleLocation.LATER in saturatedInitial.truncatedLocations)

        // 2. Incremental sync where entry.id = 10L collides numerically with feed_id = 10L retains entry 10L
        val incState = TabSyncState(
            accountId = account.id.value,
            lastSyncWatermark = saturatedInitial.syncWatermarkIsoOrMs,
            historyPaginationInitialized = true,
        )
        val delta = backend.asLaterBackend().syncLaterAndArchive(
            account = account,
            syncState = incState,
            forceFullSync = false,
            includeHtmlContent = true,
        )
        // Update unread to small set containing 10L so 10L isn't sliced off by cap -> verifies not dropped by feed_id collision
        assertTrue(delta.authoritativeUnreadRemoteIds!!.contains("10"))

        val smallServer = MockWebServer()
        smallServer.start()
        try {
            smallServer.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Blog"}]"""))
            smallServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            smallServer.enqueue(MockResponse().setResponseCode(200).setBody("[10]"))
            smallServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            smallServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            smallServer.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":10,"feed_id":777,"title":"Collision Page","content":"<p>Kept</p>"}]"""))
            val collisionBackend = FeedbinBackend(
                apiClient = FeedbinApiClient(okHttp, smallServer.url("").toString().trimEnd('/')),
                accountExtrasStore = extrasStore,
                nowMs = { 1_704_067_500_000L },
            )
            val incHit = collisionBackend.asLaterBackend().syncLaterAndArchive(
                account = account,
                syncState = incState,
                forceFullSync = false,
                includeHtmlContent = true,
            )
            assertEquals(listOf("10"), incHit.items.map { it.remoteId })
            assertEquals(6, smallServer.requestCount)
        } finally {
            smallServer.shutdown()
        }
    }

    @Test
    fun `syncFeed streams 100-item chunks via onHtmlChunk stripping returned htmlContent, respects knownLocalFeedRemoteIds, and fetchArticlesHtmlByIds batches by 100`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { 1_704_067_200_000L },
        )

        val unreadIds = (101L..350L).toList() // 250 unread; 101..200 are already known locally -> 150 missing (2 chunks: 100 + 50)
        val knownLocal = (101L..200L).map { it.toString() }.toSet()

        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(unreadIds.joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // entries?since=
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                (201L..300L).joinToString(",", "[", "]") { id ->
                    """{"id":$id,"feed_id":10,"title":"Entry $id","content":"<p>Body $id</p>"}"""
                },
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                (301L..350L).joinToString(",", "[", "]") { id ->
                    """{"id":$id,"feed_id":10,"title":"Entry $id","content":"<p>Body $id</p>"}"""
                },
            ),
        )

        val streamedChunks = ArrayList<List<com.epod.reader.backends.model.NormalizedDocument>>()
        val result = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                lastSyncWatermark = "2024-01-01T00:00:00Z",
                backfillCompleted = true,
            ),
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = knownLocal,
            onHtmlChunk = { chunk -> streamedChunks.add(chunk) },
        )

        assertEquals(listOf(100, 50), streamedChunks.map { it.size })
        assertTrue(streamedChunks.flatten().all { !it.htmlContent.isNullOrBlank() })
        assertEquals(150, result.items.size)
        assertTrue(result.items.all { it.htmlContent == null })
        assertEquals("201", result.items.first().remoteId)
        assertEquals("350", result.items.last().remoteId)

        // fetchArticlesHtmlByIds fetches >=100 IDs in 100-item chunks
        val reqCountBefore = serverRequestCount()
        repeat(reqCountBefore) { server.takeRequest() }
        val fetchIds = (1L..105L).map { it.toString() }
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                (1L..100L).joinToString(",", "[", "]") { id ->
                    """{"id":$id,"feed_id":10,"title":"TopUp $id","content":"<p>Html $id</p>"}"""
                },
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                (101L..105L).joinToString(",", "[", "]") { id ->
                    """{"id":$id,"feed_id":10,"title":"TopUp $id","content":"<p>Html $id</p>"}"""
                },
            ),
        )
        val fetched = backend.asFeedBackend().fetchArticlesHtmlByIds(account, fetchIds)
        assertEquals(105, fetched.size)
        assertTrue(fetched.all { !it.htmlContent.isNullOrBlank() })
        assertEquals(reqCountBefore + 2, serverRequestCount())

        // Unread > maxFeedUnreadIds caps ascending and flags truncatedLocations = {FEED} on bootstrap
        val capBackend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { 1_704_067_200_000L },
            maxFeedUnreadIds = 10,
            maxMissingUnreadIds = 10,
            maxStoredExtraIds = 10,
        )
        val overCapUnreadJson = (1L..15L).joinToString(",", "[", "]")
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/v2/subscriptions.json") ->
                        MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]""")
                    p.startsWith("/v2/icons.json") -> MockResponse().setResponseCode(200).setBody("[]")
                    p.startsWith("/v2/unread_entries.json") -> MockResponse().setResponseCode(200).setBody(overCapUnreadJson)
                    p.startsWith("/v2/starred_entries.json") -> MockResponse().setResponseCode(200).setBody("[]")
                    p.contains("ids=") -> {
                        val ids = request.requestUrl!!.queryParameter("ids")!!.split(",")
                        MockResponse().setResponseCode(200).setBody(
                            ids.joinToString(",", "[", "]") { id ->
                                """{"id":$id,"feed_id":10,"title":"E $id"}"""
                            },
                        )
                    }
                    else -> MockResponse().setResponseCode(200).setBody("[]")
                }
            }
        }
        val capChunks = ArrayList<List<com.epod.reader.backends.model.NormalizedDocument>>()
        val capRes = capBackend.asFeedBackend().syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
            onHtmlChunk = { capChunks.add(it) },
        )
        assertEquals(setOf(NormalizedArticleLocation.FEED), capRes.truncatedLocations)
        assertEquals(10, capRes.items.size)
        assertEquals("1", capRes.items.first().remoteId)
        assertEquals("10", capRes.items.last().remoteId)
    }

    @Test
    fun `incremental syncFeed skips unread Pages and unsubscribed IDs already in prevExtras lastUnreadIds`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { 1_704_067_500_000L },
        )

        val prevExtrasJson = com.epod.reader.backends.common.SharedJson.json.encodeToString(
            FeedbinTabSyncExtras.serializer(),
            FeedbinTabSyncExtras(
                initialized = true,
                lastUnreadIds = setOf(101L, 102L),
                lastStarredIds = emptySet(),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        // 101 = unread Pages entry, 102 = unread from unsubscribed feed (both absent locally!), 103 = new unread
        server.enqueue(MockResponse().setResponseCode(200).setBody("[101,102,103]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // entries?since=
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """[{"id":103,"feed_id":10,"title":"Fresh Subscribed","content":"<p>103</p>"}]""",
            ),
        )

        val res = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                lastSyncWatermark = "2024-01-01T00:00:00Z",
                backfillCompleted = true,
                providerExtrasJson = prevExtrasJson,
            ),
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = emptySet(),
        )

        assertEquals(listOf("103"), res.items.map { it.remoteId })
        val reqs = List(serverRequestCount()) { server.takeRequest().path!! }
        val idsReq = reqs.single { it.contains("ids=") }
        assertTrue(idsReq.contains("ids=103"))
        assertFalse(idsReq.contains("101"))
        assertFalse(idsReq.contains("102"))
    }

    @Test
    fun `syncFeed unreadFloorId and processedUnreadIds close middle gap without refetched old IDs below floor`() = runTest {
        val account = testAccount()
        var fakeNow = 1_704_067_200_000L
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { fakeNow },
            maxFeedUnreadIds = 4,
            maxMissingUnreadIds = 5,
            maxStoredExtraIds = 5,
        )

        // Bootstrap: unread IDs = 1..10; entries?since= returns 8..10 (newest 3), missingUnread fetches 1..4 (cap 4),
        // leaving middle gap 5, 6, 7 unfetched!
        val allUnread = (1L..10L).toList()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(allUnread.joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                (8L..10L).joinToString(",", "[", "]") { id ->
                    """{"id":$id,"feed_id":10,"title":"Recent $id","content":"<p>$id</p>"}"""
                },
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                (1L..4L).joinToString(",", "[", "]") { id ->
                    """{"id":$id,"feed_id":10,"title":"Old $id","content":"<p>$id</p>"}"""
                },
            ),
        )

        val initial = backend.syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
        )
        val initialExtras = com.epod.reader.backends.common.SharedJson.json.decodeFromString(
            FeedbinTabSyncExtras.serializer(),
            initial.updatedExtrasJson!!,
        )
        // Processed unread = {1,2,3,4,8,9,10}; top 5 stored = {3,4,8,9,10} -> unreadFloorId = 3; gap 5,6,7 NOT recorded!
        assertEquals(3L, initialExtras.unreadFloorId)
        assertEquals(setOf(3L, 4L, 8L, 9L, 10L), initialExtras.lastUnreadIds)
        repeat(6) { server.takeRequest() }

        // Next incremental sync: known local only has 3,4,8,9,10 (and 1,2 below floor are NOT even passed in knownLocal!)
        // Middle gap 5,6,7 ARE >= unreadFloorId(3) and not in lastUnreadIds -> must be fetched; 1,2 < unreadFloorId(3) -> skipped!
        fakeNow += 60_000L
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(allUnread.joinToString(",", "[", "]")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]")) // entries?since=
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                (5L..7L).joinToString(",", "[", "]") { id ->
                    """{"id":$id,"feed_id":10,"title":"Gap $id","content":"<p>$id</p>"}"""
                },
            ),
        )

        val delta = backend.syncFeed(
            account = account,
            syncState = TabSyncState(
                accountId = account.id.value,
                lastSyncWatermark = initial.syncWatermarkIsoOrMs,
                backfillCompleted = true,
                providerExtrasJson = initial.updatedExtrasJson!!,
            ),
            forceFullSync = false,
            feedWindowCutoffMs = 0L,
            knownLocalFeedRemoteIds = setOf("3", "4", "8", "9", "10"),
        )
        assertEquals(setOf("5", "6", "7"), delta.items.map { it.remoteId }.toSet())
        val deltaExtras = com.epod.reader.backends.common.SharedJson.json.decodeFromString(
            FeedbinTabSyncExtras.serializer(),
            delta.updatedExtrasJson!!,
        )
        assertEquals(setOf(6L, 7L, 8L, 9L, 10L), deltaExtras.lastUnreadIds)
        assertEquals(6L, deltaExtras.unreadFloorId)
    }

    @Test
    fun `syncFeed streams paginated entries_since pages directly to onHtmlChunk before entries_ids`() = runTest {
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { 1_704_067_200_000L },
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[1,2,3]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Link", """<${baseUrl()}/v2/entries.json?page=2>; rel="next"""")
                .setBody("""[{"id":1,"feed_id":10,"title":"P1","content":"<p>1</p>"}]"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"id":2,"feed_id":10,"title":"P2","content":"<p>2</p>"}]"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"id":3,"feed_id":10,"title":"Missing","content":"<p>3</p>"}]"""),
        )

        val chunks = ArrayList<List<com.epod.reader.backends.model.NormalizedDocument>>()
        val res = backend.asFeedBackend().syncFeed(
            account = account,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 1_703_900_000_000L,
            onHtmlChunk = { chunks.add(it) },
        )

        assertEquals(listOf(listOf("1"), listOf("2"), listOf("3")), chunks.map { c -> c.map { it.remoteId } })
        assertTrue(res.items.all { it.htmlContent == null })
        val reqPaths = List(serverRequestCount()) { server.takeRequest().path!! }
        val sinceIdx = reqPaths.indexOfFirst { it.contains("since=") }
        val idsIdx = reqPaths.indexOfFirst { it.contains("ids=") }
        assertTrue(sinceIdx >= 0 && idsIdx > sinceIdx)
    }

    @Test
    fun `Feedbin createPage blocks off-origin 307 redirect and incremental truncation retains previous watermark`() = runTest {
        val evilServer = MockWebServer()
        evilServer.start()
        try {
            val api = FeedbinApiClient(okHttp, baseUrl())
            val account = testAccount()
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", evilServer.url("/steal-feedbin").toString()),
            )
            val err = runCatching { api.createPage(account, "https://example.com/article") }.exceptionOrNull()
            assertNotNull(err)
            assertEquals(0, evilServer.requestCount)
        } finally {
            evilServer.shutdown()
        }

        // Incremental syncFeed with Link cycle -> truncatedLocations = {FEED} and retains previous watermark
        val account = testAccount()
        val backend = FeedbinBackend(
            apiClient = FeedbinApiClient(okHttp, baseUrl()),
            accountExtrasStore = extrasStore,
            nowMs = { 1_704_067_500_000L },
        )
        val prevWatermark = "2024-01-01T00:00:00Z"
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"feed_id":10,"title":"Feed"}]"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        // entries?since= returns self-looping Link rel="next" -> cycleDetected -> truncated
        val loopUrl = "${baseUrl()}/v2/entries.json?page=2"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Link", """<$loopUrl>; rel="next"""")
                .setBody("""[{"id":1,"feed_id":10,"title":"E1"}]"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Link", """<$loopUrl>; rel="next"""")
                .setBody("""[{"id":2,"feed_id":10,"title":"E2"}]"""),
        )

        val res = backend.asFeedBackend().syncFeed(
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
