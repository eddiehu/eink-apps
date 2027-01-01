package com.epod.reader.backends

import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.feedbin.createFeedbinProvider
import com.epod.reader.backends.greader.createGReaderProvider
import com.epod.reader.backends.miniflux.createMinifluxProvider
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.SubscribeFeedResult
import com.epod.reader.backends.model.TabSlot
import java.net.InetAddress
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class FeedDirectoryAndManagementBackendTest {

    private lateinit var extrasStore: InMemoryAccountExtrasStore

    @Before
    fun setUp() {
        server.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        extrasStore = InMemoryAccountExtrasStore()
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

    private fun minifluxAccount() = AccountRecord(
        id = AccountId("mf_dir"),
        provider = ProviderType.MINIFLUX,
        displayLabel = "alice",
        serverHost = server.hostName,
        credentials = AuthCredentials.MinifluxAuth(
            serverBaseUrl = baseUrl(),
            username = "alice",
            apiToken = "mf_secret",
        ),
    )

    private fun feedbinAccount() = AccountRecord(
        id = AccountId("fb_dir"),
        provider = ProviderType.FEEDBIN,
        displayLabel = "reader@example.com",
        serverHost = server.hostName,
        credentials = AuthCredentials.FeedbinBasic("reader@example.com", "fb_secret"),
    )

    private fun greaderAccount() = AccountRecord(
        id = AccountId("gr_dir"),
        provider = ProviderType.GREADER,
        displayLabel = "bob",
        serverHost = server.hostName,
        credentials = AuthCredentials.GReaderAuth(
            preset = GReaderPreset.FRESHRSS,
            serverBaseUrl = baseUrl(),
            username = "bob",
            password = "pw",
            authToken = "auth_tok_1",
        ),
    )

    @Test
    fun `miniflux fetchFeedDirectory excludes hide_globally and management ops hit expected endpoints`() = runTest {
        val provider = createMinifluxProvider(callFactory = okHttp, accountExtrasStore = extrasStore)
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!
        assertTrue(caps.supportsFeedDirectory)
        assertTrue(caps.supportsFeedFolders)
        assertFalse(caps.supportsMultipleFoldersPerFeed)
        assertTrue(caps.supportsStandaloneFolderCreation)
        assertTrue(caps.supportsFeedManagement)

        val feedBackend = provider.feedBackend()!!
        val account = minifluxAccount()

        // 1. fetchFeedDirectory excludes hide_globally category & feed
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/categories" && request.method == "GET" -> MockResponse().setBody(
                    """
                    [
                      {"id":1,"title":"Tech","hide_globally":false},
                      {"id":2,"title":"Muted","hide_globally":true},
                      {"id":3,"title":"Empty Cat","hide_globally":false}
                    ]
                    """.trimIndent(),
                )
                request.path == "/v1/feeds" && request.method == "GET" -> MockResponse().setBody(
                    """
                    [
                      {"id":10,"title":"Visible Blog","feed_url":"https://a.example/rss","site_url":"https://a.example","hide_globally":false,"category":{"id":1,"title":"Tech","hide_globally":false}},
                      {"id":11,"title":"Hidden Feed","feed_url":"https://b.example/rss","site_url":"https://b.example","hide_globally":true,"category":{"id":1,"title":"Tech","hide_globally":false}},
                      {"id":12,"title":"In Hidden Cat","feed_url":"https://c.example/rss","site_url":"https://c.example","hide_globally":false,"category":{"id":2,"title":"Muted","hide_globally":true}}
                    ]
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val dir = feedBackend.fetchFeedDirectory(account)!!
        assertEquals(listOf("1", "3"), dir.folders.map { it.folderId })
        assertEquals(listOf("10"), dir.feeds.map { it.feedId })
        assertEquals(listOf("1"), dir.feeds.single().folderIds)

        // 2. subscribeFeed returns MultipleChoices when /v1/discover returns >1 feeds
        val recordedPaths = mutableListOf<Pair<String, String>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedPaths += (request.method.orEmpty() to request.path.orEmpty())
                return when {
                    request.path == "/v1/discover" && request.method == "POST" -> MockResponse().setBody(
                        """
                        [
                          {"url":"https://site.example/rss.xml","title":"Main RSS","type":"rss"},
                          {"url":"https://site.example/atom.xml","title":"Atom Feed","type":"atom"}
                        ]
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val multi = feedBackend.subscribeFeed(account, "https://site.example")
        assertTrue(multi is SubscribeFeedResult.MultipleChoices)
        assertEquals(2, (multi as SubscribeFeedResult.MultipleChoices).candidates.size)

        // 3. subscribeFeed creates new category when requested, creates feed, and refreshes directory
        val bodies = mutableMapOf<String, String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val key = "${request.method} ${request.path}"
                bodies[key] = request.body.clone().readUtf8()
                return when (key) {
                    "POST /v1/discover" -> MockResponse().setBody(
                        """[{"url":"https://site.example/rss.xml","title":"Main RSS","type":"rss"}]""",
                    )
                    "POST /v1/categories" -> MockResponse().setResponseCode(201).setBody("""{"id":9,"title":"Science"}""")
                    "POST /v1/feeds" -> MockResponse().setResponseCode(201).setBody("""{"feed_id":55}""")
                    "GET /v1/categories" -> MockResponse().setBody("""[{"id":9,"title":"Science"}]""")
                    "GET /v1/feeds" -> MockResponse().setBody(
                        """[{"id":55,"title":"Main RSS","feed_url":"https://site.example/rss.xml","site_url":"https://site.example","category":{"id":9,"title":"Science"}}]""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val subResult = feedBackend.subscribeFeed(
            account = account,
            feedUrl = "https://site.example",
            newFolderTitles = listOf("Science"),
        )
        assertTrue(subResult is SubscribeFeedResult.Subscribed)
        val subscribed = subResult as SubscribeFeedResult.Subscribed
        assertEquals("55", subscribed.feed.feedId)
        assertTrue(bodies["POST /v1/feeds"].orEmpty().contains("\"category_id\":9"))
        assertEquals(listOf("55"), subscribed.directorySnapshot?.feeds?.map { it.feedId })

        // 4. deleteFolder moves feeds to moveFeedsToFolderId before DELETE /v1/categories/{id}
        val ops = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val key = "${request.method} ${request.path}"
                ops += key
                return when (key) {
                    "GET /v1/feeds" -> MockResponse().setBody(
                        """[{"id":55,"title":"Main RSS","feed_url":"https://site.example/rss.xml","category":{"id":9,"title":"Science"}}]""",
                    )
                    "PUT /v1/feeds/55" -> MockResponse().setBody("""{"id":55}""")
                    "DELETE /v1/categories/9" -> MockResponse().setResponseCode(204)
                    "GET /v1/categories" -> MockResponse().setBody("""[{"id":1,"title":"Tech"}]""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        feedBackend.deleteFolder(account, folderId = "9", moveFeedsToFolderId = "1")
        assertTrue(ops.indexOf("PUT /v1/feeds/55") in 0 until ops.indexOf("DELETE /v1/categories/9"))
    }

    @Test
    fun `feedbin directory supports multi-folder taggings, 300 discovery, rename, and tag delete`() = runTest {
        val provider = createFeedbinProvider(
            callFactory = okHttp,
            accountExtrasStore = extrasStore,
            baseUrl = baseUrl(),
        )
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!
        assertTrue(caps.supportsFeedDirectory)
        assertTrue(caps.supportsFeedFolders)
        assertTrue(caps.supportsMultipleFoldersPerFeed)
        assertFalse(caps.supportsStandaloneFolderCreation)
        assertTrue(caps.supportsFeedManagement)

        val feedBackend = provider.feedBackend()!!
        val account = feedbinAccount()

        // 1. fetchFeedDirectory maps multi-tag feed properly
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v2/subscriptions.json" -> MockResponse().setBody(
                    """
                    [
                      {"id":1001,"feed_id":201,"title":"Multi Blog","feed_url":"https://m.example/rss","site_url":"https://m.example"},
                      {"id":1002,"feed_id":202,"title":"Root Blog","feed_url":"https://r.example/rss","site_url":"https://r.example"}
                    ]
                    """.trimIndent(),
                )
                "/v2/icons.json" -> MockResponse().setBody("[]")
                "/v2/taggings.json" -> MockResponse().setBody(
                    """
                    [
                      {"id":1,"feed_id":201,"name":"Tech"},
                      {"id":2,"feed_id":201,"name":"Design"}
                    ]
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val dir = feedBackend.fetchFeedDirectory(account)!!
        assertEquals(setOf("Tech", "Design"), dir.folders.map { it.folderId }.toSet())
        val multiFeed = dir.feeds.first { it.feedId == "201" }
        assertEquals("1001", multiFeed.subscriptionId)
        assertEquals(setOf("Tech", "Design"), multiFeed.folderIds.toSet())
        assertTrue(dir.feeds.first { it.feedId == "202" }.folderIds.isEmpty())

        // 2. subscribeFeed handles 300 Multiple Choices
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v2/subscriptions.json" && request.method == "POST" -> MockResponse()
                    .setResponseCode(300)
                    .setBody(
                        """
                        [
                          {"feed_url":"https://m.example/rss","title":"Main Feed"},
                          {"feed_url":"https://m.example/comments","title":"Comments Feed"}
                        ]
                        """.trimIndent(),
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val multi = feedBackend.subscribeFeed(account, "https://m.example")
        assertTrue(multi is SubscribeFeedResult.MultipleChoices)
        assertEquals(2, (multi as SubscribeFeedResult.MultipleChoices).candidates.size)

        // 3. updateFeed patches title and diffs taggings (removes Design, adds News)
        val recorded = mutableListOf<Pair<String, String>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.clone().readUtf8()
                recorded += ("${request.method} ${request.path}" to body)
                return when ("${request.method} ${request.path}") {
                    "PATCH /v2/subscriptions/1001.json" -> MockResponse().setBody("""{"id":1001,"feed_id":201,"title":"Renamed Blog"}""")
                    "GET /v2/taggings.json" -> MockResponse().setBody(
                        """[{"id":1,"feed_id":201,"name":"Tech"},{"id":2,"feed_id":201,"name":"Design"}]""",
                    )
                    "DELETE /v2/taggings/2.json" -> MockResponse().setResponseCode(204)
                    "POST /v2/taggings.json" -> MockResponse().setResponseCode(201).setBody("""{"id":3,"feed_id":201,"name":"News"}""")
                    "GET /v2/subscriptions.json" -> MockResponse().setBody(
                        """[{"id":1001,"feed_id":201,"title":"Renamed Blog","feed_url":"https://m.example/rss"}]""",
                    )
                    "GET /v2/icons.json" -> MockResponse().setBody("[]")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        feedBackend.updateFeed(
            account = account,
            feedId = "201",
            subscriptionId = "1001",
            newTitle = "Renamed Blog",
            targetFolderIds = listOf("Tech", "News"),
        )
        assertTrue(recorded.any { it.first == "PATCH /v2/subscriptions/1001.json" && it.second.contains("Renamed Blog") })
        assertTrue(recorded.any { it.first == "DELETE /v2/taggings/2.json" })
        assertTrue(recorded.any { it.first == "POST /v2/taggings.json" && it.second.contains("\"name\":\"News\"") })

        // 4. unsubscribeFeed calls DELETE /v2/subscriptions/{subId}.json
        val unsubOps = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                unsubOps += "${request.method} ${request.path}"
                return when ("${request.method} ${request.path}") {
                    "DELETE /v2/subscriptions/1001.json" -> MockResponse().setResponseCode(204)
                    "GET /v2/subscriptions.json" -> MockResponse().setBody("[]")
                    "GET /v2/icons.json" -> MockResponse().setBody("[]")
                    "GET /v2/taggings.json" -> MockResponse().setBody("[]")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        feedBackend.unsubscribeFeed(account, feedId = "201", subscriptionId = "1001")
        assertTrue("DELETE /v2/subscriptions/1001.json" in unsubOps)
    }

    @Test
    fun `greader directory decodes multi-label categories and refreshes bad write token once`() = runTest {
        val provider = createGReaderProvider(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> true },
        )
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED]!!
        assertTrue(caps.supportsFeedDirectory)
        assertTrue(caps.supportsFeedFolders)
        assertTrue(caps.supportsMultipleFoldersPerFeed)
        assertFalse(caps.supportsStandaloneFolderCreation)
        assertTrue(caps.supportsFeedManagement)

        val feedBackend = provider.feedBackend()!!
        val account = greaderAccount()

        // 1. fetchFeedDirectory parses multi-folder subscription categories
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().startsWith("/reader/api/0/subscription/list") -> MockResponse().setBody(
                    """
                    {
                      "subscriptions": [
                        {
                          "id": "feed/https://a.example/rss",
                          "title": "Alpha Feed",
                          "url": "https://a.example/rss",
                          "htmlUrl": "https://a.example",
                          "categories": [
                            {"id": "user/-/label/Tech", "label": "Tech"},
                            {"id": "user/-/label/News", "label": "News"}
                          ]
                        }
                      ]
                    }
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val dir = feedBackend.fetchFeedDirectory(account)!!
        assertEquals(setOf("user/-/label/Tech", "user/-/label/News"), dir.folders.map { it.folderId }.toSet())
        assertEquals(setOf("user/-/label/Tech", "user/-/label/News"), dir.feeds.single().folderIds.toSet())

        // 2. renameFolder retries once when X-Reader-Google-Bad-Token header is returned
        var tokenCalls = 0
        var renameCalls = 0
        val renameBodies = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/reader/api/0/token") -> {
                        tokenCalls++
                        MockResponse().setBody("write_tok_$tokenCalls")
                    }
                    path.startsWith("/reader/api/0/rename-tag") -> {
                        renameCalls++
                        renameBodies += URLDecoder.decode(request.body.clone().readUtf8(), "UTF-8")
                        if (renameCalls == 1) {
                            MockResponse()
                                .setResponseCode(401)
                                .addHeader("X-Reader-Google-Bad-Token", "true")
                                .setBody("Error=BadToken")
                        } else {
                            MockResponse().setBody("OK")
                        }
                    }
                    path.startsWith("/reader/api/0/subscription/list") -> MockResponse().setBody("""{"subscriptions":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        feedBackend.renameFolder(account, folderId = "user/-/label/Tech", newTitle = "Engineering")
        assertEquals(2, tokenCalls)
        assertEquals(2, renameCalls)
        assertTrue(renameBodies.last().contains("dest=user/-/label/Engineering"))
        assertTrue(renameBodies.last().contains("T=write_tok_2"))

        // 3. subscribeFeed rejects hostless HTTP URLs with PermanentProtocol(400)
        for (badUrl in listOf("https:///path", "https://:8080")) {
            val err = runCatching { feedBackend.subscribeFeed(account, badUrl) }.exceptionOrNull()
            assertTrue("Expected PermanentProtocol(400) for $badUrl, got $err", err is BackendException.PermanentProtocol && err.statusCode == 400)
        }
    }

    @Test
    fun `transient directory fetch errors return null feedDirectory and feedbin later sync skips taggings`() = runTest {
        // 1. Feedbin syncFeed returns feedDirectory == null when /v2/taggings.json returns 500
        val fbProvider = createFeedbinProvider(
            callFactory = okHttp,
            accountExtrasStore = extrasStore,
            baseUrl = baseUrl(),
        )
        val fbAccount = feedbinAccount()
        val seenPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                seenPaths += p
                return when {
                    p == "/v2/subscriptions.json" -> MockResponse().setBody("""[{"id":1,"feed_id":10,"title":"Blog"}]""")
                    p == "/v2/icons.json" -> MockResponse().setBody("[]")
                    p == "/v2/unread_entries.json" -> MockResponse().setBody("[]")
                    p == "/v2/starred_entries.json" -> MockResponse().setBody("[]")
                    p.startsWith("/v2/entries.json") -> MockResponse().setBody("[]")
                    p == "/v2/taggings.json" -> MockResponse().setResponseCode(500).setBody("boom")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val fbFeedSync = fbProvider.feedBackend()!!.syncFeed(
            account = fbAccount,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 0L,
        )
        assertTrue(fbFeedSync.feedDirectory == null)

        // 2. Feedbin syncLaterAndArchive never requests /v2/taggings.json
        seenPaths.clear()
        fbProvider.laterBackend()!!.syncLaterAndArchive(
            account = fbAccount,
            syncState = null,
            forceFullSync = true,
            includeHtmlContent = true,
        )
        assertFalse(seenPaths.any { it.contains("taggings.json") })

        // 3. Miniflux syncFeed returns feedDirectory == null when /v1/categories returns 500
        val mfProvider = createMinifluxProvider(callFactory = okHttp, accountExtrasStore = extrasStore)
        val mfAccount = minifluxAccount()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/v1/feeds" -> MockResponse().setBody("""[{"id":10,"title":"Blog","feed_url":"https://a.example/rss","category":{"id":1,"title":"Tech"}}]""")
                    p == "/v1/categories" -> MockResponse().setResponseCode(500).setBody("boom")
                    p.startsWith("/v1/entries") -> MockResponse().setBody("""{"total":0,"entries":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val mfFeedSync = mfProvider.feedBackend()!!.syncFeed(
            account = mfAccount,
            syncState = null,
            forceFullSync = true,
            feedWindowCutoffMs = 0L,
        )
        assertTrue(mfFeedSync.feedDirectory == null)
    }

    @Test
    fun `subscribeFeed rejects hostless slash-collapsed URLs across all backends and filters malformed discovery candidates`() = runTest {
        val mfBackend = createMinifluxProvider(callFactory = okHttp, accountExtrasStore = extrasStore).feedBackend()!!
        val fbBackend = createFeedbinProvider(callFactory = okHttp, accountExtrasStore = extrasStore, baseUrl = baseUrl()).feedBackend()!!
        val grBackend = createGReaderProvider(
            callFactory = okHttp,
            credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> true },
        ).feedBackend()!!

        val mfAccount = minifluxAccount()
        val fbAccount = feedbinAccount()
        val grAccount = greaderAccount()

        // 1. All three backends reject hostless slash-collapsed URLs before hitting network
        var networkCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                networkCalls++
                return MockResponse().setResponseCode(500)
            }
        }
        val malformedUrls = listOf("https:///path", "https:////example.com")
        for (badUrl in malformedUrls) {
            for ((label, call) in listOf(
                "Miniflux" to suspend { mfBackend.subscribeFeed(mfAccount, badUrl) },
                "Feedbin" to suspend { fbBackend.subscribeFeed(fbAccount, badUrl) },
                "GReader" to suspend { grBackend.subscribeFeed(grAccount, badUrl) },
            )) {
                val err = runCatching { call() }.exceptionOrNull()
                assertTrue(
                    "Expected PermanentProtocol(400) for $label on $badUrl, got $err",
                    err is BackendException.PermanentProtocol && err.statusCode == 400,
                )
            }
        }
        assertEquals(0, networkCalls)

        // 2. Miniflux discovery filters out malformed candidates (https:///path, https:////example.com)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/discover" && request.method == "POST" -> MockResponse().setBody(
                    """
                    [
                      {"url":"https:///path","title":"Bad Slash","type":"rss"},
                      {"url":"https:////example.com","title":"Bad Quad Slash","type":"rss"},
                      {"url":"https://good.example/rss.xml","title":"Good RSS","type":"rss"},
                      {"url":"https://good.example/atom.xml","title":"Good Atom","type":"atom"}
                    ]
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val mfMulti = mfBackend.subscribeFeed(mfAccount, "https://good.example") as SubscribeFeedResult.MultipleChoices
        assertEquals(
            listOf("https://good.example/rss.xml", "https://good.example/atom.xml"),
            mfMulti.candidates.map { it.feedUrl },
        )

        // 3. Feedbin 300 Multiple Choices filters out malformed candidates
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v2/subscriptions.json" && request.method == "POST" -> MockResponse()
                    .setResponseCode(300)
                    .setBody(
                        """
                        [
                          {"feed_url":"https:///path","title":"Bad Slash"},
                          {"feed_url":"https:////example.com","title":"Bad Quad Slash"},
                          {"feed_url":"https://good.example/rss","title":"Valid Feed"}
                        ]
                        """.trimIndent(),
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val fbMulti = fbBackend.subscribeFeed(fbAccount, "https://good.example") as SubscribeFeedResult.MultipleChoices
        assertEquals(listOf("https://good.example/rss"), fbMulti.candidates.map { it.feedUrl })
    }
}
