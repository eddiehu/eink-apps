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
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.inMemoryJsonResponse
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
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
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MinifluxAuthAndMutationsBackendTest : MinifluxBackendTestBase() {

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

}
