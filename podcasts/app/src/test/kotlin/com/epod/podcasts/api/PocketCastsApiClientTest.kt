package com.epod.podcasts.api

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PocketCastsApiClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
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
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        // 1. Initial /up_next/sync returns 401
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"token_expired"}"""))
        // 2. Authenticator calls /user/token and gets fresh tokens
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
        // 3. Retried /up_next/sync succeeds with 200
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

        // Verify AuthStore holds rotated tokens
        assertEquals("fresh-access-token", authStore.currentSession?.accessToken)
        assertEquals("fresh-refresh-token", authStore.currentSession?.refreshToken)

        // Verify exact request sequence on wire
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
    fun `401 on refresh token endpoint clears AuthStore session`() = runTest {
        val authStore = InMemoryAuthStore(
            AuthSession(
                accessToken = "expired-access",
                refreshToken = "revoked-refresh",
                email = "listener@epod.dev",
                uuid = "user-1",
            ),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
            apiBaseUrl = baseUrl,
            cacheBaseUrl = baseUrl,
            staticBaseUrl = baseUrl,
        )

        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_grant"}"""))

        val thrown = runCatching {
            client.updateEpisodeProgress(
                EpisodeSyncRequest(
                    uuid = "ep-1",
                    podcast = "pod-1",
                    position = 120L,
                    duration = 1800L,
                    status = EpisodePlayingStatus.IN_PROGRESS.code,
                ),
            )
        }.exceptionOrNull()

        assertNotNull(thrown)
        assertNull(authStore.currentSession)
    }

    @Test
    fun `fetchPodcastShowNotes follows two-step cache location url`() = runTest {
        val authStore = InMemoryAuthStore()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = PocketCastsApiClient(
            authStore = authStore,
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
}
