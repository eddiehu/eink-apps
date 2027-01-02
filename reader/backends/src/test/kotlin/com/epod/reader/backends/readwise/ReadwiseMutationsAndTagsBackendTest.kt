package com.epod.reader.backends.readwise

import com.epod.reader.backends.InMemoryAccountExtrasStore
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.TabSyncState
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadwiseMutationsAndTagsBackendTest : ReadwiseBackendTestBase() {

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

        // 1. REST saveDocumentUrl 307 off-origin redirect blocked before offOriginServer sees request
        server.enqueue(
            MockResponse()
                .setResponseCode(307)
                .addHeader("Location", offOriginServer.url("/steal-save").toString()),
        )
        val saveErr = runCatching { api.saveDocumentUrl(account, "https://example.com/a") }.exceptionOrNull()
        assertNotNull(saveErr)
        assertEquals(0, offOriginRequestCount())

        // 2. MCP POST 307 off-origin redirect blocked before offOriginServer sees request
        server.enqueue(
            MockResponse()
                .setResponseCode(307)
                .addHeader("Location", offOriginServer.url("/steal-mcp").toString()),
        )
        val mcpRedirectErr = runCatching { mcp.listBooks(account) }.exceptionOrNull()
        assertNotNull(mcpRedirectErr)
        assertEquals(0, offOriginRequestCount())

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
        val extras = InMemoryAccountExtrasStore(mapOf(AccountId("rw_corrupt") to "{not valid json"), defaultJson = "")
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
        val extrasTrunc = InMemoryAccountExtrasStore(defaultJson = "")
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
        val extrasErr = InMemoryAccountExtrasStore(mapOf(AccountId("rw_err") to "corrupt-json"), defaultJson = "")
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
        val extras429 = InMemoryAccountExtrasStore(defaultJson = "")
        val backend429 = ReadwiseBackend(api, mcp, accountExtrasStore = extras429)
        val acc429 = testAccount(id = "rw_bf_429", token = "tok_bf_429")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).addHeader("Retry-After", "60")
        }
        backend429.ensureFavoriteTagBackfill(acc429)
        assertEquals(0, extras429.writeCount.get())

        // 4. 401 and 403 propagate BackendException.Unauthorized
        val extrasAuth = InMemoryAccountExtrasStore(defaultJson = "")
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
