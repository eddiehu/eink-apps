package com.epod.podcasts.api

import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAuthStore
import java.io.IOException
import java.net.InetAddress
import java.nio.charset.Charset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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

class PocketCastsApiClientTest {

    private var serverRequestOffset = 0

    @Before
    fun setUp() {
        server.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        serverRequestOffset = server.requestCount
    }

    @After
    fun tearDown() {
        baseHttpClient.connectionPool.evictAll()
    }

    private fun serverRequestCount(): Int = server.requestCount - serverRequestOffset

    companion object {
        private lateinit var server: MockWebServer
        private lateinit var baseHttpClient: OkHttpClient

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer().apply { start() }
            baseHttpClient = PocketCastsApiClient.defaultBaseHttpClient(allowLoopbackHttpForTest = true)
                .newBuilder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getLoopbackAddress())
                })
                .build()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            server.shutdown()
            baseHttpClient.dispatcher.executorService.shutdown()
            baseHttpClient.connectionPool.evictAll()
        }
    }

    @Test
    fun `login posts mobile scope credentials and stores AuthSession`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "email": "listener@epod.dev",
                      "uuid": "user-uuid-123",
                      "isNew": false,
                      "accessToken": "access-abc",
                      "refreshToken": "refresh-xyz",
                      "tokenType": "Bearer",
                      "expiresIn": 3600
                    }
                    """.trimIndent(),
                ),
        )

        val authStore = InMemoryAuthStore()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        val session = client.login("listener@epod.dev", "hunter2")
        assertEquals("access-abc", session.accessToken)
        assertEquals("refresh-xyz", session.refreshToken)
        assertEquals("listener@epod.dev", session.email)
        assertEquals("user-uuid-123", session.uuid)
        assertEquals(session, authStore.currentSession)

        val recorded = server.takeRequest()
        assertEquals("/user/login_pocket_casts", recorded.path)
        assertEquals("POST", recorded.method)
        assertEquals(PocketCastsApiClient.USER_AGENT, recorded.getHeader("User-Agent"))
        assertNull(recorded.getHeader("Authorization"))
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"email\":\"listener@epod.dev\""))
        assertTrue(body.contains("\"password\":\"hunter2\""))
        assertTrue(body.contains("\"scope\":\"mobile\""))
    }

    @Test
    fun `401 response triggers transparent token refresh via user token endpoint and retries`() = runTest {
        val authStore = InMemoryAuthStore(
            AuthSession(
                accessToken = "expired-access",
                refreshToken = "valid-refresh",
                email = "listener@epod.dev",
                uuid = "user-1",
            ),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"token_expired"}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "email": "listener@epod.dev",
                      "uuid": "user-1",
                      "accessToken": "fresh-access-token",
                      "refreshToken": "fresh-refresh-token"
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "serverModified": 1700000099,
                      "episodes": [
                        {
                          "uuid": "ep-1",
                          "title": "Episode One",
                          "url": "https://cdn.example.com/ep1.mp3",
                          "podcast": "pod-1",
                          "published": "2026-01-01T00:00:00Z"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val result = client.syncUpNext(
            UpNextSyncRequest(
                deviceTime = 1700000000000L,
                upNext = UpNextPayload(
                    serverModified = 0L,
                    changes = listOf(
                        UpNextChangeDto(
                            action = PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW,
                            modified = 1700000000000L,
                            uuid = "ep-1",
                            podcast = "pod-1",
                        ),
                    ),
                ),
            ),
        )

        assertTrue(result is UpNextSyncResult.Success)
        val syncResponse = (result as UpNextSyncResult.Success).response
        assertEquals(1700000099L, syncResponse.serverModified)
        assertEquals(1, syncResponse.episodes?.size)
        assertEquals("ep-1", syncResponse.episodes?.first()?.uuid)

        assertEquals("fresh-access-token", authStore.currentSession?.accessToken)
        assertEquals("fresh-refresh-token", authStore.currentSession?.refreshToken)

        val req1 = server.takeRequest()
        assertEquals("/up_next/sync", req1.path)
        assertEquals("Bearer expired-access", req1.getHeader("Authorization"))

        val req2 = server.takeRequest()
        assertEquals("/user/token", req2.path)
        assertNull(req2.getHeader("Authorization"))
        val refreshBody = req2.body.readUtf8()
        assertTrue(refreshBody.contains("\"grant_type\":\"refresh_token\""))
        assertTrue(refreshBody.contains("\"refresh_token\":\"valid-refresh\""))

        val req3 = server.takeRequest()
        assertEquals("/up_next/sync", req3.path)
        assertEquals("Bearer fresh-access-token", req3.getHeader("Authorization"))
    }

    @Test
    fun `401 on refresh token endpoint clears AuthStore session while 500 preserves session`() = runTest {
        val initialSession = AuthSession(
            accessToken = "expired-access",
            refreshToken = "valid-refresh",
            email = "listener@epod.dev",
            uuid = "user-1",
        )
        val authStore = InMemoryAuthStore(initialSession)
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        // Part 1: 500 transient error on /user/token preserves stored refresh token!
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"upstream_down"}"""))

        val transientErr = runCatching {
            client.updateEpisodeProgress(
                EpisodeSyncRequest("ep-1", "pod-1", 120L, 1800L, EpisodePlayingStatus.IN_PROGRESS.code),
            )
        }.exceptionOrNull()
        assertNotNull(transientErr)
        assertEquals(initialSession, authStore.currentSession)

        // Part 2: 401 on /user/token clears session cleanly
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_grant"}"""))

        val revokedErr = runCatching {
            client.updateEpisodeProgress(
                EpisodeSyncRequest("ep-1", "pod-1", 120L, 1800L, EpisodePlayingStatus.IN_PROGRESS.code),
            )
        }.exceptionOrNull()

        assertNotNull(revokedErr)
        assertNull(authStore.currentSession)
    }

    @Test
    fun `syncUpNext 304 returns NotModified and fetchPodcastMetadata falls back from findbyepisode to full`() =
        runTest {
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "u-1"))
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
            )

            // 1. 304 NotModified
            server.enqueue(MockResponse().setResponseCode(304))
            val syncRes = client.syncUpNext(
                UpNextSyncRequest(deviceTime = 1000L, upNext = UpNextPayload(serverModified = 55L, changes = emptyList())),
            )
            assertEquals(UpNextSyncResult.NotModified, syncRes)
            server.takeRequest()

            // 2. /findbyepisode returns 404 -> falls back to /full and parses podcast metadata
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "podcast": {
                        "uuid": "pod-7",
                        "title": "In Our Time",
                        "episodes": [{"uuid": "ep-7", "duration": 2580.0}]
                      }
                    }
                    """.trimIndent(),
                ),
            )

            val meta = client.fetchPodcastMetadata("pod-7", "ep-7")
            assertNotNull(meta)
            assertEquals("In Our Time", meta?.title)
            assertEquals(2580.0, meta?.episodes?.single()?.duration ?: 0.0, 0.01)

            val findReq = server.takeRequest()
            assertEquals("/mobile/podcast/findbyepisode/pod-7/ep-7", findReq.path)
            val fullReq = server.takeRequest()
            assertEquals("/mobile/podcast/full/pod-7", fullReq.path)
        }

    @Test
    fun `fetchPodcastShowNotes follows two-step cache location url`() = runTest {
        val authStore = InMemoryAuthStore()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        val secondStepUrl = server.url("/static-notes/pod-99.json").toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"url":"$secondStepUrl"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "podcast": {
                        "uuid": "pod-99",
                        "episodes": [
                          {
                            "uuid": "ep-99",
                            "show_notes": "<p>Hello E-Ink</p>",
                            "chapters_url": "https://cdn.example.com/chapters.json"
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val response = client.fetchPodcastShowNotes("pod-99")
        assertNotNull(response)
        val ep = response?.findEpisode("ep-99")
        assertEquals("<p>Hello E-Ink</p>", ep?.showNotes)
        assertEquals("https://cdn.example.com/chapters.json", ep?.chaptersUrl)

        val firstReq = server.takeRequest()
        assertEquals("/mobile/show_notes/full/pod-99?disableredirect=true", firstReq.path)
        val secondReq = server.takeRequest()
        assertEquals("/static-notes/pod-99.json", secondReq.path)
    }

    @Test
    fun `bounded response reader rejects oversized artwork and chapters payloads and encodes URL segments safely`() =
        runTest {
            assertEquals(10L * 1024L * 1024L, PocketCastsApiClient.MAX_ARTWORK_BYTES)
            assertEquals(8L * 1024L * 1024L, PocketCastsApiClient.MAX_API_JSON_BYTES)

            val authStore = InMemoryAuthStore()
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
                maxApiJsonBytes = 256L,
                maxArtworkBytes = 256L,
            )

            // 1. Oversized artwork (> maxArtworkBytes) rejected via IOException without 10MB test allocation
            val oversizedArt = Buffer().write(ByteArray(1024))
            server.enqueue(MockResponse().setResponseCode(200).setBody(oversizedArt))
            val artError = runCatching {
                client.fetchRawBytes(server.url("/huge.png").toString())
            }.exceptionOrNull()
            assertTrue(artError is IOException)

            // 2. Oversized chapters JSON (> maxApiJsonBytes) rejected via IOException without 8MB test allocation
            val oversizedChapters = Buffer().write(ByteArray(1024) { ' '.code.toByte() })
            server.enqueue(MockResponse().setResponseCode(200).setBody(oversizedChapters))
            val chapError = runCatching {
                client.fetchChaptersJson(server.url("/huge-chapters.json").toString())
            }.exceptionOrNull()
            assertTrue(chapError is IOException)

            // 3. URL segment encoding escapes /, ?, #, and rejects literal .. traversal
            val encodedArtUrl = client.podcastArtworkUrl("pod/evil?admin=1#frag", size = 480)
            assertFalse(encodedArtUrl.contains("?admin=1"))
            assertFalse(encodedArtUrl.contains("#frag"))
            assertTrue(encodedArtUrl.contains("pod%2Fevil%3Fadmin=1%23frag.webp"))

            assertNull(client.fetchPodcastMetadata("..", "ep-1"))
            val dotDotArtUrl = client.podcastArtworkUrl("..", size = 480)
            assertTrue(dotDotArtUrl.endsWith("/discover/images/webp/480/invalid.webp"))

            assertNull(client.fetchPodcastMetadata("%2e%2e", "ep-1"))
            assertNull(client.fetchPodcastMetadata("%2E.", "ep-1"))
            assertTrue(client.podcastArtworkUrl("%2e%2e", size = 480).endsWith("/discover/images/webp/480/invalid.webp"))
        }

    @Test
    fun `401 refresh 200 retry 401 terminates after responseCount 2 without looping`() = runTest {
        val authStore = InMemoryAuthStore(
            AuthSession("expired-access", "valid-refresh", "u@epod.dev", "u-1"),
        )
        val endpointHits = AtomicInteger(0)
        val refreshHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/user/token" -> {
                        refreshHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"accessToken":"still-rejected","refreshToken":"new-refresh","email":"u@epod.dev","uuid":"u-1"}""",
                        )
                    }
                    else -> {
                        endpointHits.incrementAndGet()
                        MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}""")
                    }
                }
            }
        }

        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        val err = runCatching { client.fetchUserPodcastEpisodes("pod-1") }.exceptionOrNull()
        assertTrue(err is PocketCastsApiException)
        assertEquals(401, (err as PocketCastsApiException).statusCode)
        assertEquals(2, endpointHits.get())
        assertEquals(1, refreshHits.get())
    }

    @Test
    fun `concurrent 401 requests synchronized by CountDownLatch deduplicate to a single refresh`() = runBlocking {
        val authStore = InMemoryAuthStore(
            AuthSession("expired-tok", "refresh-tok", "u@epod.dev", "u-1"),
        )
        val initial401Latch = CountDownLatch(3)
        val latchTimedOut = AtomicBoolean(false)
        val refreshCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/user/token" -> {
                        refreshCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"accessToken":"new-tok","refreshToken":"new-ref","email":"u@epod.dev","uuid":"u-1"}""",
                        )
                    }
                    else -> {
                        if (request.getHeader("Authorization") == "Bearer new-tok") {
                            MockResponse().setResponseCode(200).setBody("""{"episodes":[]}""")
                        } else {
                            initial401Latch.countDown()
                            if (!initial401Latch.await(2, TimeUnit.SECONDS)) {
                                latchTimedOut.set(true)
                            }
                            MockResponse().setResponseCode(401)
                        }
                    }
                }
            }
        }

        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        val jobs = (1..3).map { idx ->
            async(Dispatchers.IO) {
                client.fetchUserPodcastEpisodes("pod-$idx")
            }
        }
        jobs.awaitAll()

        assertFalse(latchTimedOut.get())
        assertEquals(1, refreshCount.get())
        assertEquals("new-tok", authStore.currentSession?.accessToken)
    }

    @Test
    fun `429 on refresh preserves session and concurrent signOut prevents restoring old session`() = runTest {
        val initialSession = AuthSession("expired-tok", "valid-refresh", "u@epod.dev", "u-1")
        val authStore = InMemoryAuthStore(initialSession)
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        // 1. 429 Too Many Requests on /user/token preserves session
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"rate_limited"}"""))
        val rateLimitErr = runCatching { client.fetchUserPodcastEpisodes("pod-1") }.exceptionOrNull()
        assertNotNull(rateLimitErr)
        assertEquals(initialSession, authStore.currentSession)

        // 2. Concurrent signOut while /user/token is in flight does not restore old session on 200
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/user/token" -> {
                        authStore.clear()
                        MockResponse().setResponseCode(200).setBody(
                            """{"accessToken":"zombie-tok","refreshToken":"zombie-ref","email":"u@epod.dev","uuid":"u-1"}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(401)
                }
            }
        }
        val signOutErr = runCatching { client.fetchUserPodcastEpisodes("pod-1") }.exceptionOrNull()
        assertNotNull(signOutErr)
        assertNull(authStore.currentSession)
    }

    @Test
    fun `TokenRefreshAuthenticator rejects User A 401 after signOut and User B login without replaying User B token`() = runTest {
        val userA = AuthSession("tok-user-a", "ref-user-a", "a@epod.dev", "uuid-a")
        val userB = AuthSession("tok-user-b", "ref-user-b", "b@epod.dev", "uuid-b")
        val authStore = InMemoryAuthStore(userA)
        val receivedAuthHeaders = mutableListOf<String?>()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                receivedAuthHeaders.add(request.getHeader("Authorization"))
                // Simulate User A signing out and User B signing in while User A's request is in flight
                if (request.getHeader("Authorization") == "Bearer tok-user-a") {
                    authStore.clear()
                    authStore.saveSession(userB)
                    return MockResponse().setResponseCode(401)
                }
                return MockResponse().setResponseCode(200).setBody("""{"episodes":[]}""")
            }
        }

        val err = runCatching { client.fetchUserPodcastEpisodes("pod-user-a") }.exceptionOrNull()
        assertNotNull("Expected 401 failure instead of cross-user replay", err)
        assertEquals(listOf("Bearer tok-user-a"), receivedAuthHeaders)
        assertEquals(userB, authStore.currentSession)
    }

    @Test
    fun `chunked decodeBoundedJsonStreamOrNull accounts for leading whitespace against maxBytes`() = runTest {
        val authStore = InMemoryAuthStore()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
            maxApiJsonBytes = 128L,
        )

        // 90 leading spaces + 46-byte JSON = 136 bytes > 128 byte cap on chunked stream (no Content-Length) -> IOException
        val leadingSpaces = " ".repeat(90)
        val jsonPayload = """{"chapters":[{"startTime":0.0,"title":"Intro"}]}"""
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(leadingSpaces + jsonPayload, 16),
        )
        val err = runCatching {
            client.fetchChaptersJson(server.url("/chunked-chapters.json").toString())
        }.exceptionOrNull()
        assertTrue("Expected IOException when leading whitespace + body exceeds maxBytes, got $err", err is IOException)

        // 60 leading spaces + 46-byte JSON = 106 bytes <= 128 byte cap -> succeeds cleanly
        val smallSpaces = " ".repeat(60)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(smallSpaces + jsonPayload, 16),
        )
        val chapters = client.fetchChaptersJson(server.url("/chunked-chapters-ok.json").toString())
        assertEquals(1, chapters.size)
        assertEquals("Intro", chapters.single().title)
    }

    @Test
    fun `cache metadata, show notes, chapters, raw bytes, and artwork URL guard invalid inputs and fallbacks`() = runTest {
        val authStore = InMemoryAuthStore()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = "https://static.pocketcasts.com",
            maxArtworkBytes = 32L,
        )

        // 1. Unsafe path segment ID is rejected without issuing HTTP requests
        assertNull(client.fetchPodcastMetadata("..", "ep-1"))
        assertNull(client.fetchPodcastShowNotes(".."))
        assertEquals(0, serverRequestCount())

        // 2. fetchPodcastMetadata falls back from findbyepisode 404 to full
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"podcast":{"uuid":"pod-1","title":"Fallback Show","episodes":[]}}"""),
        )
        val meta = client.fetchPodcastMetadata("pod-1", "ep-1")
        assertEquals("Fallback Show", meta?.title)
        assertEquals("/mobile/podcast/findbyepisode/pod-1/ep-1", server.takeRequest().path)
        assertEquals("/mobile/podcast/full/pod-1", server.takeRequest().path)

        // 3. fetchPodcastShowNotes follows redirect URL envelope and supports direct podcast envelope
        val targetNotesUrl = server.url("/cdn/notes.json").toString()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"url":"$targetNotesUrl"}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"podcast":{"episodes":[{"uuid":"ep-1","show_notes":"<p>Redirected</p>"}]}}"""),
        )
        val redirected = client.fetchPodcastShowNotes("pod-1")
        assertEquals("<p>Redirected</p>", redirected?.podcast?.episodes?.single()?.showNotes)
        server.takeRequest()
        server.takeRequest()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"podcast":{"episodes":[{"uuid":"ep-2","show_notes":"<p>Direct</p>"}]}}"""),
        )
        val direct = client.fetchPodcastShowNotes("pod-1")
        assertEquals("<p>Direct</p>", direct?.podcast?.episodes?.single()?.showNotes)
        server.takeRequest()

        // 4. fetchChaptersJson: blank/invalid URL -> empty, 404 -> empty, 500 -> IOException
        assertTrue(client.fetchChaptersJson("   ").isEmpty())
        assertTrue(client.fetchChaptersJson("not-a-url").isEmpty())
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(client.fetchChaptersJson(server.url("/missing.json").toString()).isEmpty())
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(runCatching { client.fetchChaptersJson(server.url("/err.json").toString()) }.exceptionOrNull() is IOException)
        server.takeRequest()

        // 5. fetchRawBytes rejects invalid URL, HTTP 404, and > maxArtworkBytes
        assertTrue(runCatching { client.fetchRawBytes("ftp://bad") }.exceptionOrNull() is IOException)
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(runCatching { client.fetchRawBytes(server.url("/art-404.jpg").toString()) }.exceptionOrNull() is IOException)
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(200).setBody("0123456789".repeat(5)))
        assertTrue(runCatching { client.fetchRawBytes(server.url("/art-big.jpg").toString()) }.exceptionOrNull() is IOException)
        server.takeRequest()

        // 6. podcastArtworkUrl size buckets & unsafe UUID sanitization
        assertEquals(
            "https://static.pocketcasts.com/discover/images/webp/960/pod-1.webp",
            client.podcastArtworkUrl("pod-1", 960),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/webp/480/pod-1.webp",
            client.podcastArtworkUrl("pod-1", 480),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/webp/200/pod-1.webp",
            client.podcastArtworkUrl("pod-1", 120),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/webp/480/invalid.webp",
            client.podcastArtworkUrl("..", 480),
        )

        // 7. podcastArtworkJpegUrl size buckets, encoding & interface default method safety
        assertEquals(
            "https://static.pocketcasts.com/discover/images/400/pod-1.jpg",
            client.podcastArtworkJpegUrl("pod-1", 480),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/200/pod-1.jpg",
            client.podcastArtworkJpegUrl("pod-1", 120),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/400/invalid.jpg",
            client.podcastArtworkJpegUrl("..", 480),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/400/invalid.jpg",
            client.podcastArtworkJpegUrl("%2e%2e", 480),
        )
        val encodedInjectionUrl = client.podcastArtworkJpegUrl("pod/evil?admin=1#frag", 480)
        assertFalse(encodedInjectionUrl.contains("?admin="))
        assertFalse(encodedInjectionUrl.contains("#frag"))
        assertTrue(encodedInjectionUrl.startsWith("https://static.pocketcasts.com/discover/images/400/"))

        val fakeApi = FakePocketCastsApi()
        assertEquals(
            "https://static.pocketcasts.com/discover/images/400/pod-1.jpg",
            fakeApi.podcastArtworkJpegUrl("pod-1"),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/200/pod-1.jpg",
            fakeApi.podcastArtworkJpegUrl("pod-1", 200),
        )
        assertEquals(
            "https://static.pocketcasts.com/discover/images/400/invalid.jpg",
            fakeApi.podcastArtworkJpegUrl("..", 480),
        )
        val fakeInjectionUrl = fakeApi.podcastArtworkJpegUrl("pod/evil?admin=1#frag", 480)
        assertEquals(encodedInjectionUrl, fakeInjectionUrl)
    }

    @Test
    fun `fetchChaptersJson and showNotes decode Windows-1252 and ISO-8859-1 payloads without U+FFFD while enforcing maxApiJsonBytes`() =
        runTest {
            val authStore = InMemoryAuthStore()
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
                maxApiJsonBytes = 256L,
            )

            val cp1252 = Charset.forName("windows-1252")
            val payloadBytes =
                """{"chapters":[{"startTime":0.0,"title":"The NBA’s East–West Imbalance"}]}"""
                    .toByteArray(cp1252)

            // 1. Default application/json (no charset) containing raw Windows-1252 bytes
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(Buffer().write(payloadBytes)),
            )
            val chaptersNoCharset = client.fetchChaptersJson(server.url("/ch-cp1252.json").toString())
            assertEquals("The NBA\u2019s East\u2013West Imbalance", chaptersNoCharset.single().title)

            // 2. Declared charset=iso-8859-1 treated as Windows-1252 per WHATWG
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json; charset=iso-8859-1")
                    .setBody(Buffer().write(payloadBytes)),
            )
            val chaptersIso = client.fetchChaptersJson(server.url("/ch-iso.json").toString())
            assertEquals("The NBA\u2019s East\u2013West Imbalance", chaptersIso.single().title)

            // 3. Declared charset=iso-8859-1 in show notes response
            val showNotesBytes =
                """{"podcast":{"episodes":[{"uuid":"ep-iso","show_notes":"<p>Adam’s Notes</p>","chapters":[{"startTime":0.0,"title":"NBA’s Best"}]}]}}"""
                    .toByteArray(cp1252)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json; charset=iso-8859-1")
                    .setBody(Buffer().write(showNotesBytes)),
            )
            val showNotes = client.fetchPodcastShowNotes("pod-iso")
            val epIso = showNotes?.findEpisode("ep-iso")
            assertEquals("<p>Adam\u2019s Notes</p>", epIso?.showNotes)
            assertEquals("NBA\u2019s Best", epIso?.chapters?.single()?.title)

            // 4. Size limit still enforced on Windows-1252 chapters payload
            val oversized = Buffer().write(
                """{"chapters":[{"startTime":0.0,"title":"${"A".repeat(300)}"}]}""".toByteArray(cp1252),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json; charset=iso-8859-1")
                    .setBody(oversized),
            )
            val err = runCatching {
                client.fetchChaptersJson(server.url("/ch-oversized.json").toString())
            }.exceptionOrNull()
            assertTrue(err is IOException)
        }

    @Test
    fun `fetchRawBytes redacts query fragment and userinfo from errors`() = runTest {
        val authStore = InMemoryAuthStore()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            baseHttpClient = baseHttpClient,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        server.enqueue(MockResponse().setResponseCode(500))
        val secretUrl = "${server.url("/art/cover.webp")}?token=RAW_SECRET#HASH_SECRET"
            .replace("http://", "http://bob:p4ss@")
        val httpErr = runCatching { client.fetchRawBytes(secretUrl) }.exceptionOrNull()
        assertTrue(httpErr is IOException)
        val httpMsg = httpErr?.message.orEmpty()
        assertFalse(httpMsg.contains("RAW_SECRET"))
        assertFalse(httpMsg.contains("HASH_SECRET"))
        assertFalse(httpMsg.contains("p4ss"))
        assertFalse(httpMsg.contains("bob@"))
        assertTrue(httpMsg.contains("/art/cover.webp"))

        val malformedErr = runCatching {
            client.fetchRawBytes("https://bob:p4ss@bad host/art.webp?tok=SECRET_QUERY#frag")
        }.exceptionOrNull()
        assertTrue(malformedErr is IOException)
        val malformedMsg = malformedErr?.message.orEmpty()
        assertFalse(malformedMsg.contains("SECRET_QUERY"))
        assertFalse(malformedMsg.contains("p4ss"))
        assertFalse(malformedMsg.contains("#frag"))

        val protocolRelErr = runCatching {
            client.fetchRawBytes("//bob:p4ss@bad host/art.webp?tok=SECRET_QUERY")
        }.exceptionOrNull()
        assertTrue(protocolRelErr is IOException)
        val protocolRelMsg = protocolRelErr?.message.orEmpty()
        assertFalse(protocolRelMsg.contains("SECRET_QUERY"))
        assertFalse(protocolRelMsg.contains("p4ss"))
        assertFalse(protocolRelMsg.contains("bob:"))
        assertTrue(protocolRelMsg.contains("//bad host/art.webp"))
    }

    @Test
    fun `fetchNewReleases and fetchSubscribedPodcasts send authenticated requests, handle 401 refresh, and enforce bounds`() =
        runTest {
            val authStore = InMemoryAuthStore(
                AuthSession(
                    accessToken = "expired-tok",
                    refreshToken = "valid-refresh",
                    email = "listener@epod.dev",
                    uuid = "user-1",
                ),
            )
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
                maxApiJsonBytes = 2048L,
            )

            // 1. POST /user/new_releases hits 401 -> refreshes token -> retries -> parses fields & filters blank uuid
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "email": "listener@epod.dev",
                          "uuid": "user-1",
                          "accessToken": "fresh-tok",
                          "refreshToken": "fresh-ref"
                        }
                        """.trimIndent(),
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "total": 4,
                          "episodes": [
                            {
                              "uuid": "ep-1",
                              "podcastUuid": "pod-1",
                              "podcastTitle": "History Pod",
                              "title": "Episode 1",
                              "url": "https://cdn.example.com/1.mp3",
                              "published": "2026-12-03T10:00:00Z",
                              "duration": 1800.5,
                              "playedUpTo": 120.25,
                              "playingStatus": 2,
                              "isDeleted": false,
                              "archived": true
                            },
                            {
                              "uuid": "ep-2",
                              "podcast": "pod-2",
                              "title": "Fallback Podcast Field",
                              "playingStatus": 0
                            },
                            {
                              "uuid": "ep-deleted",
                              "podcastUuid": "pod-3",
                              "playingStatus": 3,
                              "isDeleted": true
                            },
                            {
                              "uuid": "   ",
                              "podcastUuid": "pod-blank"
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )

            val releases = client.fetchNewReleases()
            assertEquals(3, releases.size)
            assertEquals("ep-1", releases[0].uuid)
            assertEquals("pod-1", releases[0].resolvedPodcastUuid)
            assertEquals("History Pod", releases[0].podcastTitle)
            assertEquals(true, releases[0].archived)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS, EpisodePlayingStatus.fromCode(releases[0].playingStatus))

            assertEquals("ep-2", releases[1].uuid)
            assertEquals("pod-2", releases[1].resolvedPodcastUuid)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED, EpisodePlayingStatus.fromCode(releases[1].playingStatus))

            assertEquals("ep-deleted", releases[2].uuid)
            assertEquals(true, releases[2].isDeleted)
            assertEquals(EpisodePlayingStatus.COMPLETED, EpisodePlayingStatus.fromCode(releases[2].playingStatus))

            val req1 = server.takeRequest()
            assertEquals("/user/new_releases", req1.path)
            assertEquals("POST", req1.method)
            assertEquals("{}", req1.body.readUtf8())
            assertEquals("Bearer expired-tok", req1.getHeader("Authorization"))

            val reqRefresh = server.takeRequest()
            assertEquals("/user/token", reqRefresh.path)

            val reqRetry = server.takeRequest()
            assertEquals("/user/new_releases", reqRetry.path)
            assertEquals("Bearer fresh-tok", reqRetry.getHeader("Authorization"))

            // 2. POST /user/podcast/list sends {"v":1} and filters blank uuid
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "podcasts": [
                            {
                              "uuid": "pod-2",
                              "title": "Science Weekly",
                              "author": "Science Team",
                              "thumbnailUrl": "https://cdn.example.com/pod2.jpg"
                            },
                            {
                              "uuid": "",
                              "title": "Ignored"
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            val podcasts = client.fetchSubscribedPodcasts()
            assertEquals(1, podcasts.size)
            assertEquals("pod-2", podcasts[0].uuid)
            assertEquals("Science Weekly", podcasts[0].title)
            assertEquals("Science Team", podcasts[0].author)

            val listReq = server.takeRequest()
            assertEquals("/user/podcast/list", listReq.path)
            assertEquals("POST", listReq.method)
            assertEquals("""{"v":1}""", listReq.body.readUtf8())
            assertEquals("Bearer fresh-tok", listReq.getHeader("Authorization"))

            // 3. Oversized /user/new_releases body rejects cleanly via IOException
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"episodes":[{"uuid":"x","title":"${"A".repeat(3000)}"}]}"""),
            )
            val oversizedErr = runCatching { client.fetchNewReleases() }.exceptionOrNull()
            assertTrue(oversizedErr is IOException)
        }

    @Test
    fun `fetchUserPodcastEpisodes parses fractional float playedUpTo and duration and normalizeServerTimestampMs handles seconds and millis`() =
        runTest {
            val authStore = InMemoryAuthStore(
                AuthSession("tok", "ref", "listener@epod.dev", "user-1"),
            )
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
            )

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "episodes": [
                            {
                              "uuid": "ep-float",
                              "duration": 3600.25,
                              "playedUpTo": 1234.56,
                              "playingStatus": 2
                            },
                            {
                              "uuid": "ep-int",
                              "duration": 1800,
                              "playedUpTo": 90,
                              "playingStatus": 1
                            },
                            {
                              "uuid": "ep-neg",
                              "duration": -5.0,
                              "playedUpTo": -1.5,
                              "playingStatus": 1
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )

            val episodes = client.fetchUserPodcastEpisodes("pod-float")
            assertEquals(3, episodes.size)

            val epFloat = episodes[0]
            assertEquals("ep-float", epFloat.uuid)
            assertEquals(3600L, epFloat.durationSecOrNull)
            assertEquals(1_234_560L, epFloat.playedUpToMsOrNull)

            val epInt = episodes[1]
            assertEquals(1800L, epInt.durationSecOrNull)
            assertEquals(90_000L, epInt.playedUpToMsOrNull)

            val epNeg = episodes[2]
            assertNull(epNeg.durationSecOrNull)
            assertNull(epNeg.playedUpToMsOrNull)

            assertEquals(0L, normalizeServerTimestampMs(0L))
            assertEquals(0L, normalizeServerTimestampMs(-100L))
            assertEquals(200L, normalizeServerTimestampMs(200L))
            assertEquals(1_700_000_000_000L, normalizeServerTimestampMs(1_700_000_000L))
            assertEquals(1_700_000_000_123L, normalizeServerTimestampMs(1_700_000_000_123L))
        }

    @Test
    fun `syncUpNext treats blank 200 body and missing episodes field as IOException while allowing explicit empty array`() =
        runTest {
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "u-1"))
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
            )
            val req = UpNextSyncRequest(
                deviceTime = 1000L,
                upNext = UpNextPayload(serverModified = 0L, changes = emptyList()),
            )

            // 1. Blank 200 body -> IOException
            server.enqueue(MockResponse().setResponseCode(200).setBody("   "))
            val blankErr = runCatching { client.syncUpNext(req) }.exceptionOrNull()
            assertTrue("Expected IOException for blank 200 body, got $blankErr", blankErr is IOException)
            server.takeRequest()

            // 2. 200 JSON missing episodes field (episodes == null) -> IOException
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"serverModified":12345}"""))
            val nullEpErr = runCatching { client.syncUpNext(req) }.exceptionOrNull()
            assertTrue("Expected IOException for missing episodes field, got $nullEpErr", nullEpErr is IOException)
            server.takeRequest()

            // 3. Explicit empty array [] succeeds cleanly
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"serverModified":12346,"episodes":[]}"""))
            val emptyRes = client.syncUpNext(req)
            assertTrue(emptyRes is UpNextSyncResult.Success)
            assertEquals(emptyList<UpNextEpisodeDto>(), (emptyRes as UpNextSyncResult.Success).response.episodes)
            server.takeRequest()
        }

    @Test
    fun `fetchRawBytes cancels in-flight OkHttp call and propagates CancellationException on coroutine cancel`() =
        runBlocking {
            val authStore = InMemoryAuthStore()
            val requestStarted = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val callCancelled = CountDownLatch(1)
            val slowServer = MockWebServer()
            slowServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestStarted.countDown()
                    releaseServer.await(5, TimeUnit.SECONDS)
                    return MockResponse()
                        .setResponseCode(200)
                        .setBody("0123456789")
                }
            }
            slowServer.start()
            val observingClient = baseHttpClient.newBuilder()
                .eventListener(
                    object : okhttp3.EventListener() {
                        override fun canceled(call: okhttp3.Call) {
                            callCancelled.countDown()
                        }
                    },
                )
                .build()
            try {
                val baseUrl = slowServer.url("/").toString().trimEnd('/')
                val client = PocketCastsApiClient(
                    authStore = authStore,
                    baseHttpClient = observingClient,
                    apiBaseUrl = baseUrl,
                    cacheBaseUrl = baseUrl,
                    staticBaseUrl = baseUrl,
                )
                var caughtCancellation = false
                val job = launch(Dispatchers.Default) {
                    try {
                        client.fetchRawBytes(slowServer.url("/slow-art.webp").toString())
                    } catch (_: CancellationException) {
                        caughtCancellation = true
                    }
                }
                assertTrue("Server should receive request", requestStarted.await(5, TimeUnit.SECONDS))
                job.cancel()
                job.join()
                assertTrue("Expected OkHttp call.cancel() on coroutine cancellation", callCancelled.await(5, TimeUnit.SECONDS))
                assertTrue("Expected CancellationException propagation", caughtCancellation)
            } finally {
                releaseServer.countDown()
                slowServer.shutdown()
            }
        }

    @Test
    fun `fetchPodcastMetadata cancels underlying HTTP call and propagates CancellationException without issuing fallback`() =
        runTest {
            val authStore = InMemoryAuthStore()
            val requestStarted = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val callCancelled = CountDownLatch(1)
            val requestedPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
            val slowServer = MockWebServer()
            slowServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestedPaths.add(request.path.orEmpty())
                    requestStarted.countDown()
                    releaseServer.await(5, TimeUnit.SECONDS)
                    return MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"podcast":{"uuid":"pod-cancel","title":"Slow Show","episodes":[]}}""")
                }
            }
            slowServer.start()
            val observingClient = baseHttpClient.newBuilder()
                .eventListener(
                    object : okhttp3.EventListener() {
                        override fun canceled(call: okhttp3.Call) {
                            callCancelled.countDown()
                        }
                    },
                )
                .build()
            try {
                val baseUrl = slowServer.url("/").toString().trimEnd('/')
                val client = PocketCastsApiClient(
                    authStore = authStore,
                    baseHttpClient = observingClient,
                    apiBaseUrl = baseUrl,
                    cacheBaseUrl = baseUrl,
                    staticBaseUrl = baseUrl,
                )
                var caughtCancellation = false
                val job = launch(Dispatchers.Default) {
                    try {
                        client.fetchPodcastMetadata(podcastUuid = "pod-cancel", episodeUuid = "ep-cancel")
                    } catch (_: CancellationException) {
                        caughtCancellation = true
                    }
                }
                assertTrue("Server should receive first candidate request", requestStarted.await(5, TimeUnit.SECONDS))
                job.cancel()
                job.join()
                assertTrue("Expected OkHttp call.cancel() on coroutine cancellation", callCancelled.await(5, TimeUnit.SECONDS))
                assertTrue("Expected CancellationException propagation", caughtCancellation)
                assertEquals(
                    "Cancelling first candidate must NOT issue fallback /mobile/podcast/full request",
                    listOf("/mobile/podcast/findbyepisode/pod-cancel/ep-cancel"),
                    requestedPaths,
                )
            } finally {
                releaseServer.countDown()
                slowServer.shutdown()
            }
        }

    @Test
    fun `fetchPodcastMetadataConditional sends conditional headers and distinguishes 200 Modified vs 304 NotModified`() =
        runTest {
            val authStore = InMemoryAuthStore()
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
            )

            // 1. 200 OK returns Modified with ETag and Last-Modified headers
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("ETag", "\"pod-etag-1\"")
                    .addHeader("Last-Modified", "Mon, 01 Dec 2026 00:00:00 GMT")
                    .setBody("""{"podcast":{"uuid":"pod-cond","title":"Cond Show","episodes":[{"uuid":"ep-1","title":"Ep 1"}]}}"""),
            )
            val res200 = client.fetchPodcastMetadataConditional("pod-cond")
            assertTrue(res200 is ConditionalFetchResult.Modified)
            val mod = res200 as ConditionalFetchResult.Modified<PodcastCacheInfoDto>
            assertEquals("Cond Show", mod.value.title)
            assertEquals("\"pod-etag-1\"", mod.etag)
            assertEquals("Mon, 01 Dec 2026 00:00:00 GMT", mod.lastModified)
            val req1 = server.takeRequest()
            assertEquals("/mobile/podcast/full/pod-cond", req1.path)
            assertNull(req1.getHeader("If-None-Match"))
            assertNull(req1.getHeader("If-Modified-Since"))

            // 2. 304 Not Modified sends If-None-Match + If-Modified-Since and returns NotModified
            server.enqueue(
                MockResponse()
                    .setResponseCode(304)
                    .addHeader("ETag", "\"pod-etag-1\"")
                    .addHeader("Last-Modified", "Tue, 02 Dec 2026 00:00:00 GMT"),
            )
            val res304 = client.fetchPodcastMetadataConditional(
                podcastUuid = "pod-cond",
                etag = "\"pod-etag-1\"",
                lastModified = "Mon, 01 Dec 2026 00:00:00 GMT",
            )
            assertTrue(res304 is ConditionalFetchResult.NotModified)
            val notMod = res304 as ConditionalFetchResult.NotModified
            assertEquals("\"pod-etag-1\"", notMod.etag)
            assertEquals("Tue, 02 Dec 2026 00:00:00 GMT", notMod.lastModified)
            val req2 = server.takeRequest()
            assertEquals("\"pod-etag-1\"", req2.getHeader("If-None-Match"))
            assertEquals("Mon, 01 Dec 2026 00:00:00 GMT", req2.getHeader("If-Modified-Since"))

            // 3. Invalid traversal podcastUuid returns null without issuing HTTP request
            val countBeforeInvalid = serverRequestCount()
            assertNull(client.fetchPodcastMetadataConditional(".."))
            assertEquals(countBeforeInvalid, serverRequestCount())
        }

    @Test
    fun `fetchRawBytesConditional sends conditional headers, handles 304 vs 200, and enforces maxArtworkBytes`() =
        runTest {
            val authStore = InMemoryAuthStore()
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = baseHttpClient,
                apiBaseUrl = baseUrl,
                cacheBaseUrl = baseUrl,
                staticBaseUrl = baseUrl,
                maxArtworkBytes = 16L,
            )
            val artUrl = "$baseUrl/art/pod-1.webp"

            // 1. 200 OK returns Modified bytes + headers
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("ETag", "\"art-v1\"")
                    .addHeader("Last-Modified", "Wed, 03 Dec 2026 00:00:00 GMT")
                    .setBody(Buffer().write(byteArrayOf(1, 2, 3, 4))),
            )
            val res200 = client.fetchRawBytesConditional(artUrl)
            assertTrue(res200 is ConditionalFetchResult.Modified)
            val mod = res200 as ConditionalFetchResult.Modified<ByteArray>
            assertEquals(listOf<Byte>(1, 2, 3, 4), mod.value.toList())
            assertEquals("\"art-v1\"", mod.etag)
            assertEquals("Wed, 03 Dec 2026 00:00:00 GMT", mod.lastModified)
            server.takeRequest()

            // 2. 304 Not Modified returns NotModified with headers
            server.enqueue(
                MockResponse()
                    .setResponseCode(304)
                    .addHeader("ETag", "\"art-v1\""),
            )
            val res304 = client.fetchRawBytesConditional(
                url = artUrl,
                etag = "\"art-v1\"",
                lastModified = "Wed, 03 Dec 2026 00:00:00 GMT",
            )
            assertTrue(res304 is ConditionalFetchResult.NotModified)
            assertEquals("\"art-v1\"", (res304 as ConditionalFetchResult.NotModified).etag)
            val req2 = server.takeRequest()
            assertEquals("\"art-v1\"", req2.getHeader("If-None-Match"))
            assertEquals("Wed, 03 Dec 2026 00:00:00 GMT", req2.getHeader("If-Modified-Since"))

            // 3. Oversized body (> maxArtworkBytes) throws IOException
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(ByteArray(32) { 0x55 })),
            )
            val err = runCatching { client.fetchRawBytesConditional(artUrl) }.exceptionOrNull()
            assertTrue("Expected IOException for oversized artwork body, got $err", err is IOException)
        }
}
