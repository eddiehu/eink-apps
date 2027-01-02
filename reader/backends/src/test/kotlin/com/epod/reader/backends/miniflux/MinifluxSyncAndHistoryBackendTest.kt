package com.epod.reader.backends.miniflux

import com.epod.reader.backends.InMemoryAccountExtrasStore
import com.epod.reader.backends.InMemoryCallFactory
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.inMemoryJsonResponse
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.TabSyncState
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MinifluxSyncAndHistoryBackendTest : MinifluxBackendTestBase() {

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
