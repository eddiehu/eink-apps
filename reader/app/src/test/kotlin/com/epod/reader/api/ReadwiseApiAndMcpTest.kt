package com.epod.reader.api

import com.epod.reader.engine.resolveExternalHttpUrl
import com.epod.reader.testutil.InMemoryAuthStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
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

@OptIn(ExperimentalCoroutinesApi::class)
class ReadwiseApiAndMcpTest {

    @Before
    fun resetServerState() {
        server.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {
            // Drain any leftover recorded requests
        }
    }

    @Test
    fun tokenStorage_sanitizesPrefixesAndFormatsHeader() {
        val store = InMemoryAuthStore("  Token   rw_secret_123  ")
        assertEquals("rw_secret_123", store.currentToken)
        assertTrue(store.isLoggedIn)
        assertEquals("Token rw_secret_123", TokenStorage.formatAuthHeader(store.currentToken!!))

        store.saveToken("Bearer another_tok")
        assertEquals("another_tok", store.currentToken)

        store.clear()
        assertFalse(store.isLoggedIn)
        assertNull(store.currentToken)
    }

    @Test
    fun readerApiClient_verifyPaginationRateLimitAndUpdate() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_tok_abc")
        val recordedDelays = ArrayList<Long>()
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            sleepFn = { ms -> recordedDelays.add(ms) },
        )

        // 1. Auth 204 -> true, 401 -> false
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(client.verifyToken())
        val authReq = server.takeRequest()
        assertEquals("/api/v2/auth/", authReq.path)
        assertEquals("Token rw_tok_abc", authReq.getHeader("Authorization"))

        server.enqueue(MockResponse().setResponseCode(401))
        assertFalse(client.verifyToken("bad_tok"))
        val badAuthReq = server.takeRequest()
        assertEquals("Token bad_tok", badAuthReq.getHeader("Authorization"))

        // 2. Paginated listDocuments with 429 Retry-After backoff
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "2"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "count": 2,
                      "nextPageCursor": "cur_page_2",
                      "results": [
                        {
                          "id": "doc_1",
                          "title": "First Essay",
                          "category": "article",
                          "location": "later",
                          "reading_time": "7 mins",
                          "reading_progress": 0.25,
                          "published_date": 1700000000000
                        }
                      ]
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
                      "count": 2,
                      "nextPageCursor": null,
                      "results": [
                        {
                          "id": "doc_2",
                          "title": "Quick Note",
                          "category": "rss",
                          "location": "later",
                          "reading_time": "less than a minute",
                          "word_count": 110,
                          "reading_progress": 0.0
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val docs = client.listAllDocuments(location = "later", withHtmlContent = true)
        assertEquals(2, docs.size)
        assertEquals(listOf(2_000L), recordedDelays)
        assertEquals(7, docs[0].estimatedReadingMinutes())
        assertEquals(1, docs[1].estimatedReadingMinutes())

        val firstListReq = server.takeRequest() // 429 attempt
        assertTrue(firstListReq.path!!.contains("location=later"))
        assertTrue(firstListReq.path!!.contains("withHtmlContent=true"))
        server.takeRequest() // 200 page 1
        val secondPageReq = server.takeRequest()
        assertTrue(secondPageReq.path!!.contains("pageCursor=cur_page_2"))

        // 3. PATCH updateDocument clamps progress to 0..1
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"doc_1"}"""))
        client.updateDocument(docId = "doc_1", readingProgress = 1.4f, location = "archive")
        val patchReq = server.takeRequest()
        assertEquals("PATCH", patchReq.method)
        assertEquals("/api/v3/update/doc_1/", patchReq.path)
        val bodyStr = patchReq.body.readUtf8()
        assertTrue(bodyStr.contains("\"reading_progress\":1.0"))
        assertTrue(bodyStr.contains("\"location\":\"archive\""))
    }

    @Test
    fun readerApiClient_downloadResumesRangeAndIsolatesAuthHeaderByOrigin() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("secret_rw_token")
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = "https://readwise.test",
            ioDispatcher = ioDispatcher,
            sleepFn = {},
        )

        val tempDir = Files.createTempDirectory("reader_dl_test").toFile()
        try {
            val destFile = File(tempDir, "book.epub")
            val partFile = File(tempDir, "book.epub.part")
            partFile.writeBytes("HELLO_".toByteArray())

            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setBody("WORLD"),
            )

            val downloaded = client.downloadToFile(
                url = server.url("/s3/presigned-book.epub").toString(),
                destFile = destFile,
                resumePartFile = partFile,
            )

            val s3Req = server.takeRequest()
            // Must NOT leak Readwise Authorization token to external S3/CDN host
            assertNull(s3Req.getHeader("Authorization"))
            assertEquals("bytes=6-", s3Req.getHeader("Range"))
            assertEquals("HELLO_WORLD", downloaded.readText())
            assertFalse(partFile.exists())

            // HTTP 416 Range Not Satisfiable resets .part and retries clean GET
            partFile.writeBytes("STALE_BYTES".toByteArray())
            server.enqueue(MockResponse().setResponseCode(416))
            server.enqueue(MockResponse().setResponseCode(200).setBody("FRESH_EPUB"))

            val retried = client.downloadToFile(
                url = server.url("/s3/reset-book.epub").toString(),
                destFile = destFile,
                resumePartFile = partFile,
            )
            assertEquals("FRESH_EPUB", retried.readText())
            assertFalse(partFile.exists())
            assertEquals("bytes=11-", server.takeRequest().getHeader("Range"))
            assertNull(server.takeRequest().getHeader("Range"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mcpClient_handlesSessionHandshakeSsePaginationSessionExpiryAndCreateBook() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("mcp_secret")
        val mcp = ReadwiseMcpClient(
            callFactory = okHttp,
            authStore = auth,
            endpointUrl = server.url("/mcp").toString(),
            ioDispatcher = ioDispatcher,
            deviceModel = "Mudita Kompakt",
            deviceVendor = "Mudita",
        )

        // 1. Initialize + notifications/initialized + multi-page SSE/JSON listBooks with nested product & progress
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .addHeader("Mcp-Session-Id", "sess_1")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    """
                    event: message
                    data: {"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"{\"items\":[{\"id\":42,\"status\":\"currently_reading\",\"progress\":0.725,\"updated\":\"2026-11-19T06:00:00Z\",\"reader_doc_id\":\"epub_doc_42\",\"product\":{\"id\":900,\"title\":\"Meditations\",\"author\":\"Marcus Aurelius\",\"isbn\":\"9780812968255\",\"asin\":\"B000FC1JAI\",\"page_count\":254,\"cover_url\":\"https://covers.example.com/med.jpg\"}}],\"next_cursor\":\"cur_p2\"}"}]}}

                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "jsonrpc": "2.0",
                      "id": 3,
                      "result": {
                        "structuredContent": {
                          "items": [
                            {
                              "id": 43,
                              "title": "Dune",
                              "author": "Frank Herbert",
                              "status": "finished",
                              "manual_total_pages": 688,
                              "progress": 1.0,
                              "updated": "2026-11-19T07:00:00Z",
                              "product": {
                                "page_count": 412,
                                "cover_thumbnail_url": "https://covers.example.com/dune_thumb.jpg"
                              }
                            }
                          ],
                          "next_cursor": null
                        }
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val books = mcp.listBooks(shelf = "currently-reading", updatedAfter = "2026-11-18T00:00:00Z")
        assertEquals(2, books.size)
        assertEquals("42", books[0].id)
        assertEquals("Meditations", books[0].title)
        assertEquals("Marcus Aurelius", books[0].author)
        assertTrue(books[0].isCurrentlyReading)
        assertEquals(254, books[0].pageCount)
        assertEquals("https://covers.example.com/med.jpg", books[0].coverUrl)
        assertEquals("9780812968255", books[0].isbn)
        assertEquals("B000FC1JAI", books[0].asin)
        assertEquals(0.725f, books[0].progress!!, 0.0001f)
        assertEquals("2026-11-19T06:00:00Z", books[0].updatedAt)
        assertEquals("epub_doc_42", books[0].readerDocId)

        assertEquals("43", books[1].id)
        assertTrue(books[1].isFinished)
        assertEquals(688, books[1].pageCount)
        assertEquals("https://covers.example.com/dune_thumb.jpg", books[1].coverUrl)
        assertEquals(1.0f, books[1].progress!!, 0.0001f)

        val initReq = server.takeRequest()
        assertEquals("Token mcp_secret", initReq.getHeader("Authorization"))
        assertTrue(initReq.getHeader("Accept")!!.contains("text/event-stream"))
        val notifReq = server.takeRequest()
        assertEquals("sess_1", notifReq.getHeader("Mcp-Session-Id"))
        val listReqPage1 = server.takeRequest()
        assertEquals("sess_1", listReqPage1.getHeader("Mcp-Session-Id"))
        val listPage1Body = listReqPage1.body.readUtf8()
        assertTrue(listPage1Body.contains("\"status\":\"currently_reading\""))
        assertFalse(listPage1Body.contains("\"shelf\""))
        assertTrue(listPage1Body.contains("\"updated_after\":\"2026-11-18T00:00:00Z\""))
        assertTrue(listPage1Body.contains("\"limit\":200"))

        val listReqPage2 = server.takeRequest()
        val listPage2Body = listReqPage2.body.readUtf8()
        assertTrue(listPage2Body.contains("\"cursor\":\"cur_p2\""))

        // 2. Simulate HTTP 404 session expiry -> automatic re-init -> FastMCP items/product createBook
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess_2")
                .setBody("""{"jsonrpc":"2.0","id":5,"result":{"protocolVersion":"2025-03-26"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"jsonrpc":"2.0","id":6,"result":{"structuredContent":{"results":[{"status":"created","matched_by":"isbn","book_id":99,"error":null}]}}}""",
                ),
        )

        val created = mcp.createBook(title = "Dune", author = "Frank Herbert", isbn = "9780441172719")
        assertEquals("99", created.id)
        assertEquals("Dune", created.title)
        assertEquals("Frank Herbert", created.author)
        assertEquals("9780441172719", created.isbn)
        assertEquals("currently_reading", created.shelf)

        server.takeRequest() // 404 expired
        server.takeRequest() // re-init
        server.takeRequest() // re-notif
        val createReq = server.takeRequest()
        assertEquals("sess_2", createReq.getHeader("Mcp-Session-Id"))
        val createJson = ReadwiseJson.parseToJsonElement(createReq.body.readUtf8())
            as kotlinx.serialization.json.JsonObject
        val createArgs = (createJson["params"] as kotlinx.serialization.json.JsonObject)["arguments"]
            as kotlinx.serialization.json.JsonObject
        val createItem = (createArgs["items"] as kotlinx.serialization.json.JsonArray)[0]
            as kotlinx.serialization.json.JsonObject
        assertEquals("currently_reading", (createItem["status"] as kotlinx.serialization.json.JsonPrimitive).content)
        val createProduct = createItem["product"] as kotlinx.serialization.json.JsonObject
        assertEquals("Dune", (createProduct["title"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Frank Herbert", (createProduct["author"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("9780441172719", (createProduct["isbn"] as kotlinx.serialization.json.JsonPrimitive).content)

        // createBook item error throws ReadwiseMcpException
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"jsonrpc":"2.0","id":7,"result":{"structuredContent":{"results":[{"status":"error","error":{"code":"validation_error","message":"Title cannot be blank"}}]}}}""",
                ),
        )
        val createErr = runCatching { mcp.createBook(title = "Bad", author = null) }.exceptionOrNull() as? ReadwiseMcpException
        assertNotNull(createErr)
        assertTrue(createErr!!.message.orEmpty().contains("Title cannot be blank"))
        server.takeRequest()

        // 3. createSession sends exact FastMCP ebook schema, computes paused_seconds, clamps >24h span, and rejects errors
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"jsonrpc":"2.0","id":8,"result":{"structuredContent":{"results":[{"status":"created","session_id":777}]}}}""",
                ),
        )
        mcp.createSession(
            BookSessionPayload(
                bookId = "5518534",
                startTimeIso = "2026-11-19T06:00:00Z",
                endTimeIso = "2026-11-19T06:20:00Z", // 1200s wall span, 600s active -> 600s paused
                durationSeconds = 600,
                startProgress = 0.7021822f,
                endProgress = 0.7294508f,
                startPage = 140,
                endPage = 146,
                pageCount = 200,
                timezone = "America/Los_Angeles",
                postToFeed = true,
            ),
        )
        val sessionReq = server.takeRequest()
        val sessionEnvelope = ReadwiseJson.parseToJsonElement(sessionReq.body.readUtf8())
            as kotlinx.serialization.json.JsonObject
        val sessionParams = sessionEnvelope["params"] as kotlinx.serialization.json.JsonObject
        assertEquals("books_create_sessions", (sessionParams["name"] as kotlinx.serialization.json.JsonPrimitive).content)
        val sessionArgs = sessionParams["arguments"] as kotlinx.serialization.json.JsonObject
        val sessionItem = (sessionArgs["items"] as kotlinx.serialization.json.JsonArray)[0]
            as kotlinx.serialization.json.JsonObject
        assertEquals("5518534", (sessionItem["book_id"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse((sessionItem["book_id"] as kotlinx.serialization.json.JsonPrimitive).isString)
        assertEquals("2026-11-19T06:00:00Z", (sessionItem["started_at"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("2026-11-19T06:20:00Z", (sessionItem["ended_at"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("600", (sessionItem["paused_seconds"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("ebook", (sessionItem["format"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("America/Los_Angeles", (sessionItem["timezone"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("true", (sessionItem["publish_to_feed"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse("ebook sessions must not send page_at_start", "page_at_start" in sessionItem)
        assertFalse("ebook sessions must not send page_at_end", "page_at_end" in sessionItem)
        assertFalse("ebook sessions must not send start_page", "start_page" in sessionItem)
        assertFalse("ebook sessions must not send num_pages", "num_pages" in sessionItem)
        val deviceObj = sessionItem["device"] as kotlinx.serialization.json.JsonObject
        assertEquals("Mudita Kompakt", (deviceObj["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("E-Reader", (deviceObj["type"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Mudita", (deviceObj["vendor"] as kotlinx.serialization.json.JsonPrimitive).content)

        // >24h wall span clamps started_at to ended_at - 24h while preserving active duration via paused_seconds
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"jsonrpc":"2.0","id":9,"result":{"structuredContent":{"results":[{"status":"existing","session_id":778}]}}}""",
                ),
        )
        mcp.createSession(
            BookSessionPayload(
                bookId = "5518534",
                startTimeIso = "2026-11-17T00:00:00Z",
                endTimeIso = "2026-11-19T00:00:00Z", // 48h span -> clamped to 24h
                durationSeconds = 900,
                startProgress = 0.1f,
                endProgress = 0.2f,
                postToFeed = false,
            ),
        )
        val clampedReq = server.takeRequest()
        val clampedEnvelope = ReadwiseJson.parseToJsonElement(clampedReq.body.readUtf8())
            as kotlinx.serialization.json.JsonObject
        val clampedItem = (((clampedEnvelope["params"] as kotlinx.serialization.json.JsonObject)["arguments"]
            as kotlinx.serialization.json.JsonObject)["items"] as kotlinx.serialization.json.JsonArray)[0]
            as kotlinx.serialization.json.JsonObject
        assertEquals("2026-11-18T00:00:00Z", (clampedItem["started_at"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("2026-11-19T00:00:00Z", (clampedItem["ended_at"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("${86_400 - 900}", (clampedItem["paused_seconds"] as kotlinx.serialization.json.JsonPrimitive).content)

        // Item-level error in books_create_sessions throws ReadwiseMcpException
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"jsonrpc":"2.0","id":10,"result":{"structuredContent":{"results":[{"status":"error","error":{"code":"invalid_span","message":"Session exceeds 24 hours","details":{"max_hours":24}}}]}}}""",
                ),
        )
        val sessErr = runCatching {
            mcp.createSession(
                BookSessionPayload(
                    bookId = "5518534",
                    startTimeIso = "2026-11-19T06:00:00Z",
                    endTimeIso = "2026-11-19T06:05:00Z",
                    durationSeconds = 300,
                    startProgress = 0.2f,
                    endProgress = 0.25f,
                ),
            )
        }.exceptionOrNull() as? ReadwiseMcpException
        assertNotNull(sessErr)
        assertTrue(sessErr!!.message.orEmpty().contains("invalid_span"))
        assertTrue(sessErr.message.orEmpty().contains("Session exceeds 24 hours"))
        server.takeRequest()
    }

    @Test
    fun readerModelsAndClient_parseFeedFieldsSeenUpdatesAndChunkedBulkUpdate() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_feed_tok")
        val recordedDelays = ArrayList<Long>()
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            sleepFn = { ms -> recordedDelays.add(ms) },
        )

        val longSnippet = "   First   line\n\tsecond   line   " + "x".repeat(320)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "count": 4,
                      "nextPageCursor": null,
                      "results": [
                        {
                          "id": "feed_sec",
                          "title": "Epoch Seconds",
                          "location": "feed",
                          "summary": "$longSnippet",
                          "published_date": 1710374400,
                          "first_opened_at": "2026-03-14T10:00:00Z",
                          "last_opened_at": "2026-03-14T10:05:00Z"
                        },
                        {
                          "id": "feed_ms",
                          "title": "Epoch Millis",
                          "location": "feed",
                          "published_date": 1710374400000,
                          "first_opened_at": null
                        },
                        {
                          "id": "feed_date_str",
                          "title": "Local Date String",
                          "location": "feed",
                          "published_date": "2026-03-14"
                        },
                        {
                          "id": "feed_fallback",
                          "title": "Fallback SavedAt",
                          "location": "feed",
                          "published_date": null,
                          "saved_at": "2026-03-15T06:00:00Z",
                          "created_at": "2026-03-10T00:00:00Z"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val feedDocs = client.listAllDocuments(location = "feed", withHtmlContent = false)
        assertEquals(4, feedDocs.size)
        val listReq = server.takeRequest()
        assertTrue(listReq.path!!.contains("location=feed"))
        assertFalse(listReq.path!!.contains("withHtmlContent=true"))

        assertEquals("2026-03-14T10:00:00Z", feedDocs[0].firstOpenedAt)
        assertEquals("2026-03-14T10:05:00Z", feedDocs[0].lastOpenedAt)
        assertEquals(1_710_374_400_000L, feedDocs[0].resolvedPublishedAtMs())
        val normalized = feedDocs[0].normalizedSummary()
        assertTrue(normalized.startsWith("First line second line "))
        assertTrue(normalized.length <= ReaderApiDocument.MAX_SUMMARY_CHARS)

        assertNull(feedDocs[1].firstOpenedAt)
        assertEquals(1_710_374_400_000L, feedDocs[1].resolvedPublishedAtMs())
        // Also verify epoch seconds > 10_000_000_000 and < 100_000_000_000 multiply by 1000L
        assertEquals(
            15_000_000_000_000L,
            ReadwiseTimestamps.parseJsonEpochMs(kotlinx.serialization.json.JsonPrimitive(15_000_000_000L)),
        )
        assertEquals(
            ReadwiseTimestamps.parseEpochMs("2026-03-14T00:00:00Z"),
            feedDocs[2].resolvedPublishedAtMs(),
        )
        assertEquals(
            ReadwiseTimestamps.parseEpochMs("2026-03-15T06:00:00Z"),
            feedDocs[3].resolvedPublishedAtMs(),
        )

        // Single-doc seen update omits null progress & location
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"feed_ms"}"""))
        client.updateDocument(docId = "feed_ms", seen = false)
        val seenPatch = server.takeRequest()
        assertEquals("PATCH", seenPatch.method)
        assertEquals("/api/v3/update/feed_ms/", seenPatch.path)
        val seenBody = seenPatch.body.readUtf8()
        assertEquals("""{"seen":false}""", seenBody)

        // Chunked bulk_update (55 items -> 50 + 5) with 429 Retry-After backoff
        val bulkItems = (1..55).map { idx ->
            ReaderBulkUpdateItem(
                id = "doc_$idx",
                seen = idx % 2 == 1,
            )
        }
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "1"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        client.bulkUpdateDocuments(bulkItems)
        assertEquals(listOf(1_000L), recordedDelays)

        val retryAttempt = server.takeRequest()
        assertEquals("PATCH", retryAttempt.method)
        assertEquals("/api/v3/bulk_update/", retryAttempt.path)
        assertEquals("Token rw_feed_tok", retryAttempt.getHeader("Authorization"))

        val chunk1Req = server.takeRequest()
        val chunk1Json = ReadwiseJson.decodeFromString(
            ReaderBulkUpdateRequest.serializer(),
            chunk1Req.body.readUtf8(),
        )
        assertEquals(50, chunk1Json.updates.size)
        assertEquals("doc_1", chunk1Json.updates.first().id)
        assertEquals(true, chunk1Json.updates.first().seen)
        assertNull(chunk1Json.updates.first().location)

        val chunk2Req = server.takeRequest()
        val chunk2Json = ReadwiseJson.decodeFromString(
            ReaderBulkUpdateRequest.serializer(),
            chunk2Req.body.readUtf8(),
        )
        assertEquals(5, chunk2Json.updates.size)
        assertEquals("doc_55", chunk2Json.updates.last().id)

        // Fallback to single-doc PATCH ONLY on HTTP 404/405
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        client.bulkUpdateDocuments(
            listOf(
                ReaderBulkUpdateItem(id = "fb_1", seen = true),
                ReaderBulkUpdateItem(id = "fb_2", seen = false),
            ),
        )
        assertEquals("/api/v3/bulk_update/", server.takeRequest().path)
        assertEquals("/api/v3/update/fb_1/", server.takeRequest().path)
        assertEquals("/api/v3/update/fb_2/", server.takeRequest().path)
    }

    @Test
    fun readerApiClient_enforcesIncludeAuthFalseHttps443DomainCheckAndDownloadMaxBytes() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_secret_token")
        val seenAuthHeaders = ArrayList<Pair<String, String?>>()
        val interceptingFactory = okhttp3.Call.Factory { request ->
            seenAuthHeaders.add(request.url.toString() to request.header("Authorization"))
            okHttp.newCall(request)
        }
        val client = ReadwiseReaderApiClient(
            callFactory = interceptingFactory,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            sleepFn = {},
        )

        // 1. includeAuth = false on same-origin URL must NOT attach Authorization
        server.enqueue(MockResponse().setResponseCode(200).setBody("IMG"))
        val raw = client.fetchRawBytes(
            url = server.url("/img.png").toString(),
            maxBytes = 1024,
            includeAuth = false,
        )
        assertEquals("IMG", String(raw))
        val imgReq = server.takeRequest()
        assertNull(imgReq.getHeader("Authorization"))

        // 2. Non-443 or plaintext http *.readwise.io URL must NOT receive Authorization
        val recordedIntercept = ArrayList<String?>()
        val probeClient = ReadwiseReaderApiClient(
            callFactory = okhttp3.Call.Factory { req ->
                recordedIntercept.add(req.header("Authorization"))
                throw java.io.IOException("Blocked network in unit test")
            },
            authStore = auth,
            baseUrl = "https://readwise.io",
            ioDispatcher = ioDispatcher,
            sleepFn = {},
        )
        runCatching { probeClient.fetchRawBytes("http://readwise.io/leak.png", includeAuth = true) }
        runCatching { probeClient.fetchRawBytes("https://sub.readwise.io:8443/leak.png", includeAuth = true) }
        runCatching { probeClient.fetchRawBytes("https://sub.readwise.io/ok.png", includeAuth = true) }
        assertEquals(listOf(null, null, "Token rw_secret_token"), recordedIntercept)

        // 3. downloadToFile enforces maxBytes and deletes partial .part file on overflow
        val tempDir = Files.createTempDirectory("dl_cap_test").toFile()
        try {
            val destFile = File(tempDir, "huge.epub")
            val partFile = File(tempDir, "huge.epub.part")
            partFile.writeBytes("12345".toByteArray())
            server.enqueue(MockResponse().setResponseCode(206).setBody("67890ABCDEF"))

            val failed = runCatching {
                client.downloadToFile(
                    url = server.url("/huge.epub").toString(),
                    destFile = destFile,
                    resumePartFile = partFile,
                    maxBytes = 10L,
                )
            }
            assertTrue(failed.exceptionOrNull() is java.io.IOException)
            assertFalse("Oversized .part file must be deleted on overflow", partFile.exists())
            assertFalse(destFile.exists())

            // 4. fetchRawBytes enforces maxBytes overflow
            server.enqueue(MockResponse().setResponseCode(200).setBody("0123456789ABCDEF"))
            val rawOverflow = runCatching {
                client.fetchRawBytes(url = server.url("/huge.png").toString(), maxBytes = 8, includeAuth = false)
            }
            assertTrue(rawOverflow.exceptionOrNull() is java.io.IOException)
            server.takeRequest() // drain step 3 (/huge.epub)
            server.takeRequest() // drain step 4 (/huge.png)

            // 5. streamRemoteAsset & downloadToFile(includeAuth=false) omit Authorization and forward Accept header
            server.enqueue(MockResponse().setResponseCode(200).setBody("STREAM_OK"))
            val streamed = client.streamRemoteAsset(
                url = server.url("/clip.gif").toString(),
                includeAuth = false,
                acceptHeader = "image/gif,image/webp",
            ) { input ->
                String(input.readBytes())
            }
            assertEquals("STREAM_OK", streamed)
            val streamReq = server.takeRequest()
            assertNull("streamRemoteAsset(includeAuth=false) must never send Authorization", streamReq.getHeader("Authorization"))
            assertEquals("image/gif,image/webp", streamReq.getHeader("Accept"))

            val animDest = File(tempDir, "clip.animbin")
            val animPart = File(tempDir, "clip.animbin.part")
            animPart.writeBytes("STALE".toByteArray())
            server.enqueue(MockResponse().setResponseCode(416))
            server.enqueue(MockResponse().setResponseCode(200).setBody("GIF89aDATA"))
            client.downloadToFile(
                url = server.url("/anim.gif").toString(),
                destFile = animDest,
                resumePartFile = animPart,
                maxBytes = 1024L,
                includeAuth = false,
                acceptHeader = "image/webp,image/gif,*/*;q=0.8",
            )
            val dlReq416 = server.takeRequest()
            val dlReqRetry = server.takeRequest()
            assertNull("416 Range request with includeAuth=false must omit Authorization", dlReq416.getHeader("Authorization"))
            assertNull("416 retry request with includeAuth=false must also omit Authorization", dlReqRetry.getHeader("Authorization"))
            assertEquals("image/webp,image/gif,*/*;q=0.8", dlReqRetry.getHeader("Accept"))
            assertEquals("GIF89aDATA", animDest.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun readerApiClient_handlesFetchDocumentByIdAnd429RetryExhaustion() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_tok")
        val delays = ArrayList<Long>()
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            maxRateLimitRetries = 2,
            sleepFn = { ms -> delays.add(ms) },
        )

        // Blank ID returns null without network call
        assertNull(client.fetchDocumentById("   "))

        // 404 returns null
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.fetchDocumentById("missing_id"))
        server.takeRequest()

        // 200 returns matched doc with query flags
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"count":1,"results":[{"id":"doc_99","title":"Target Doc","category":"epub"}]}"""),
        )
        val fetched = client.fetchDocumentById("doc_99", withHtmlContent = true, withRawSourceUrl = true)
        assertNotNull(fetched)
        assertEquals("Target Doc", fetched!!.title)
        val req = server.takeRequest()
        assertTrue(req.path!!.contains("id=doc_99"))
        assertTrue(req.path!!.contains("withHtmlContent=true"))
        assertTrue(req.path!!.contains("withRawSourceUrl=true"))

        // 429 retry exhaustion throws ReadwiseApiException(429) after maxRateLimitRetries
        repeat(3) {
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "1"))
        }
        val err = runCatching { client.listDocuments(location = "later") }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(err)
        assertEquals(429, err!!.statusCode)
        assertEquals(listOf(1_000L, 1_000L), delays)
        repeat(3) { server.takeRequest() }
    }

    @Test
    fun mcpClient_updateBookSendsFastMcpItemsIntegerIdAndPropagatesErrors() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("mcp_tok")
        val mcp = ReadwiseMcpClient(
            callFactory = okHttp,
            authStore = auth,
            endpointUrl = server.url("/mcp").toString(),
            ioDispatcher = ioDispatcher,
        )

        // Non-numeric bookId fails immediately without hitting network
        val invalidIdErr = runCatching {
            mcp.updateBook(bookId = "non_numeric_id", shelf = "finished")
        }.exceptionOrNull() as? ReadwiseMcpException
        assertNotNull(invalidIdErr)
        assertEquals(ReadwiseMcpClient.INVALID_BOOK_ID_CODE, invalidIdErr!!.code)
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))

        // Init + notification
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess_upd")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(202))

        // FastMCP items updateBook with integer id, status="finished", omits manual_total_pages when null
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":2,"result":{"structuredContent":{"results":[{"id":42,"status":"updated"}]}}}"""),
        )

        val updated = mcp.updateBook(
            bookId = "42",
            shelf = "finished",
            pageCount = null,
            finishedReadingAt = "2026-11-19T08:00:00Z",
        )
        assertNotNull(updated)
        assertEquals("42", updated!!.id)
        assertEquals("finished", updated.shelf)
        assertNull(updated.pageCount)

        server.takeRequest() // init
        server.takeRequest() // notif
        val updReq = server.takeRequest()
        val updEnvelope = ReadwiseJson.parseToJsonElement(updReq.body.readUtf8())
            as kotlinx.serialization.json.JsonObject
        val updItem = (((updEnvelope["params"] as kotlinx.serialization.json.JsonObject)["arguments"]
            as kotlinx.serialization.json.JsonObject)["items"] as kotlinx.serialization.json.JsonArray)[0]
            as kotlinx.serialization.json.JsonObject
        assertEquals("42", (updItem["id"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse((updItem["id"] as kotlinx.serialization.json.JsonPrimitive).isString)
        assertEquals("finished", (updItem["status"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("2026-11-19T08:00:00Z", (updItem["finished_reading_at"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse("manual_total_pages must be omitted when pageCount is null", "manual_total_pages" in updItem)
        assertFalse("legacy shelf key must not be sent", "shelf" in updItem)

        // Item status="error" throws ReadwiseMcpException
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":3,"result":{"structuredContent":{"results":[{"id":999,"status":"error","error":{"code":"not_found","message":"Book not found"}}]}}}"""),
        )
        val itemErr = runCatching { mcp.updateBook(bookId = "999", shelf = "finished") }.exceptionOrNull() as? ReadwiseMcpException
        assertNotNull(itemErr)
        assertTrue(itemErr!!.message.orEmpty().contains("Book not found"))
        server.takeRequest()

        // Tool-level isError=true throws ReadwiseMcpException
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":4,"result":{"isError":true,"content":[{"type":"text","text":"MCP internal error"}]}}"""),
        )
        val mcpErr = runCatching { mcp.updateBook(bookId = "42", shelf = "finished", pageCount = 412) }.exceptionOrNull() as? ReadwiseMcpException
        assertNotNull(mcpErr)
        assertTrue(mcpErr!!.message.orEmpty().contains("MCP internal error"))
        val manualPagesReq = server.takeRequest()
        assertTrue(manualPagesReq.body.readUtf8().contains("\"manual_total_pages\":412"))
    }

    @Test
    fun bulkUpdateDocuments_isolates207MultiStatus405FallbackPerItem404AndMultiChunkFailures() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_bulk_tok")
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            maxRateLimitRetries = 0,
            sleepFn = {},
        )

        // 1. Blank IDs and empty patch items are sanitized without network call
        val emptyOutcome = client.bulkUpdateDocuments(
            listOf(
                ReaderBulkUpdateItem(id = "   ", seen = true),
                ReaderBulkUpdateItem(id = "noop_id", seen = null, location = "  ", readingProgress = Float.NaN),
            ),
        )
        assertTrue(emptyOutcome.succeededIds.isEmpty())
        assertTrue(emptyOutcome.permanentFailedIds.isEmpty())
        assertTrue(emptyOutcome.transientFailedIds.isEmpty())
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))

        // 2. HTTP 207 Multi-Status classifies succeeded, permanent (404/422), transient (503), and unmentioned IDs
        server.enqueue(
            MockResponse()
                .setResponseCode(207)
                .setBody(
                    """
                    {
                      "results": [
                        {"id": "m_ok", "success": true, "status": 200},
                        {"id": "m_404", "success": false, "status": 404, "error": "Not found"},
                        {"id": "m_422", "success": false, "status": 422, "error": "Unprocessable"},
                        {"id": "m_503", "success": false, "status": 503, "error": "Unavailable"}
                      ]
                    }
                    """.trimIndent(),
                ),
        )
        val multiOutcome = client.bulkUpdateDocuments(
            listOf(
                ReaderBulkUpdateItem(id = "m_ok", seen = true),
                ReaderBulkUpdateItem(id = "m_404", seen = true),
                ReaderBulkUpdateItem(id = "m_422", seen = false),
                ReaderBulkUpdateItem(id = "m_503", seen = true),
                ReaderBulkUpdateItem(id = "m_unmentioned", seen = true),
            ),
        )
        assertEquals(setOf("m_ok"), multiOutcome.succeededIds)
        assertEquals(setOf("m_404", "m_422"), multiOutcome.permanentFailedIds)
        assertEquals(setOf("m_503", "m_unmentioned"), multiOutcome.transientFailedIds)
        server.takeRequest()

        // Unparseable 207 body treats all chunk IDs as transient failures (never silently drops)
        server.enqueue(MockResponse().setResponseCode(207).setBody("not-json"))
        val unparseable207 = client.bulkUpdateDocuments(listOf(ReaderBulkUpdateItem(id = "m_bad_body", seen = true)))
        assertTrue(unparseable207.succeededIds.isEmpty())
        assertEquals(setOf("m_bad_body"), unparseable207.transientFailedIds)
        server.takeRequest()

        // 3. HTTP 405 fallback isolates per-item 404 & 503 while still executing healthy siblings
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(404).setBody("Deleted"))
        server.enqueue(MockResponse().setResponseCode(503).setBody("Down"))
        server.enqueue(MockResponse().setResponseCode(204))

        val fbOutcome = client.bulkUpdateDocuments(
            listOf(
                ReaderBulkUpdateItem(id = "fb_ok_1", seen = true),
                ReaderBulkUpdateItem(id = "fb_gone", seen = true),
                ReaderBulkUpdateItem(id = "fb_temp", seen = false),
                ReaderBulkUpdateItem(id = "fb_ok_2", seen = true),
            ),
        )
        assertEquals(setOf("fb_ok_1", "fb_ok_2"), fbOutcome.succeededIds)
        assertEquals(setOf("fb_gone"), fbOutcome.permanentFailedIds)
        assertEquals(setOf("fb_temp"), fbOutcome.transientFailedIds)
        assertEquals("/api/v3/bulk_update/", server.takeRequest().path)
        assertEquals("/api/v3/update/fb_ok_1/", server.takeRequest().path)
        assertEquals("/api/v3/update/fb_gone/", server.takeRequest().path)
        assertEquals("/api/v3/update/fb_temp/", server.takeRequest().path)
        assertEquals("/api/v3/update/fb_ok_2/", server.takeRequest().path)

        // 4. Multi-chunk (55 items -> 50 + 5): chunk 1 succeeds (200), chunk 2 fails (503) -> preserves chunk 1 succeededIds!
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(503).setBody("Gateway timeout"))
        val multiChunkItems = (1..55).map { idx -> ReaderBulkUpdateItem(id = "mc_$idx", seen = true) }
        val chunkedOutcome = client.bulkUpdateDocuments(multiChunkItems)
        assertEquals((1..50).mapTo(LinkedHashSet()) { "mc_$it" }, chunkedOutcome.succeededIds)
        assertTrue(chunkedOutcome.permanentFailedIds.isEmpty())
        assertEquals((51..55).mapTo(LinkedHashSet()) { "mc_$it" }, chunkedOutcome.transientFailedIds)
        server.takeRequest()
        server.takeRequest()
    }

    @Test
    fun plainTextSanitizerTimestampsRetryAfterAndBoundedJsonGuards() = runTest {
        // #5: HTML tags/entities, Bidi/control chars, surrogate-pair safe truncation, and >10 KB pre-cap
        val dirtySummary = "<p>Don&#8217;t &amp; won&#39;t<br/>stop\u0000\u0007\u202E</p><div>Next\n\t<b>bold</b> &lt;T&gt;</div>"
        assertEquals("Don’t & won't stop Next bold <T>", ReaderApiDocument.normalizeSummary(dirtySummary))

        val bidiSite = "Evil\u202EgnifoopS\u202C\u0085 News"
        assertEquals("EvilgnifoopS News", PlainTextSanitizer.sanitizeSourceName(bidiSite))

        // Emoji surrogate-pair boundary right at char 280 (index 279 high surrogate + index 280 low surrogate)
        val prefix279 = "a".repeat(279)
        val boundaryEmoji = prefix279 + "\uD83D\uDE80trailing"
        val truncatedSummary = PlainTextSanitizer.sanitizeSummary(boundaryEmoji)
        assertEquals(279, truncatedSummary.length)
        assertFalse("Must never split UTF-16 surrogate pair at truncation boundary", Character.isHighSurrogate(truncatedSummary.last()))

        // >10 KB raw strings pre-capped and truncated to field bounds
        val huge12k = "x".repeat(12_000)
        assertEquals(280, PlainTextSanitizer.sanitizeSummary(huge12k).length)
        assertEquals(512, PlainTextSanitizer.sanitizeTitle(huge12k).length)
        assertEquals(256, PlainTextSanitizer.sanitizeAuthor(huge12k).length)
        assertEquals(128, PlainTextSanitizer.sanitizeSourceName(huge12k).length)
        assertNull(PlainTextSanitizer.sanitizeHttpUrl("javascript:alert(1)"))
        assertNull(PlainTextSanitizer.sanitizeHttpUrl("data:image/png;base64,AAAA"))
        val cappedCover = PlainTextSanitizer.sanitizeHttpUrl("https://cdn.example.com/" + "p".repeat(5_000))
        assertNotNull(cappedCover)
        assertEquals(2048, cappedCover!!.length)

        // #18 (C-08): 4-digit YYYY, 8-digit YYYYMMDD, <100_000_000 epoch rejection, and offset-less LocalDateTime
        assertEquals(
            ReadwiseTimestamps.parseEpochMs("2024-01-01T00:00:00Z"),
            ReadwiseTimestamps.parseEpochMs("2024"),
        )
        assertEquals(
            ReadwiseTimestamps.parseEpochMs("2024-11-19T00:00:00Z"),
            ReadwiseTimestamps.parseEpochMs("20241119"),
        )
        assertEquals(0L, ReadwiseTimestamps.parseEpochMs("20249999"))
        assertEquals(0L, ReadwiseTimestamps.parseEpochMs("42"))
        assertEquals(0L, ReadwiseTimestamps.parseEpochMs("99999999"))
        assertEquals(100_000_000_000L, ReadwiseTimestamps.parseEpochMs("100000000"))
        assertEquals(
            ReadwiseTimestamps.parseEpochMs("2026-03-14T10:30:00Z"),
            ReadwiseTimestamps.parseEpochMs("2026-03-14T10:30:00"),
        )
        assertEquals(
            ReadwiseTimestamps.parseEpochMs("2026-03-14T10:30:00Z"),
            ReadwiseTimestamps.parseEpochMs("2026-03-14 10:30:00"),
        )

        // #20: Retry-After up to 120s + widened missing-header 429 exponential backoff (5s, 10s, 20s)
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val delays = ArrayList<Long>()
        val boundedClient = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = InMemoryAuthStore("rw_tok"),
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            maxRateLimitRetries = 3,
            maxJsonResponseBytes = 512,
            sleepFn = { ms -> delays.add(ms) },
        )

        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "90"))
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "180"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"count":0,"results":[]}"""))
        assertTrue(boundedClient.listDocuments().results.isEmpty())
        assertEquals(listOf(90_000L, 120_000L), delays)
        repeat(3) { server.takeRequest() }

        delays.clear()
        repeat(3) { server.enqueue(MockResponse().setResponseCode(429)) }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"count":0,"results":[]}"""))
        assertTrue(boundedClient.listDocuments().results.isEmpty())
        assertEquals(listOf(5_000L, 10_000L, 20_000L), delays)
        repeat(4) { server.takeRequest() }

        // #7: Oversized JSON response (> maxJsonResponseBytes) throws IOException; oversized error body still throws ReadwiseApiException
        val hugeJson = """{"count":1,"results":[{"id":"x","title":"${"a".repeat(1_024)}"}]}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(hugeJson))
        val jsonOverflow = runCatching { boundedClient.listDocuments() }.exceptionOrNull()
        assertTrue("Expected IOException on oversized JSON body, got $jsonOverflow", jsonOverflow is java.io.IOException)
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(502).setBody("E".repeat(20_000)))
        val truncErr = runCatching { boundedClient.listDocuments() }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(truncErr)
        assertEquals(502, truncErr!!.statusCode)
        server.takeRequest()
    }

    @Test
    fun listDocumentsBatch_capsHeadProgressSupportsStartCursorAndGuardsDuplicateCursors() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_batch_tok")
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            sleepFn = {},
        )

        fun buildPageJson(startIdx: Int, endIdx: Int, totalCount: Int, nextCursor: String?): String {
            val items = (startIdx..endIdx).joinToString(",") { idx ->
                """{"id":"arch_$idx","title":"Archived $idx","category":"article","location":"archive"}"""
            }
            val cursorJson = if (nextCursor == null) "null" else "\"$nextCursor\""
            return """{"count":$totalCount,"nextPageCursor":$cursorJson,"results":[$items]}"""
        }

        // Enqueue 3 pages of 100 items out of 6,400 total; maxPages = 2 must stop after 2 requests and cap total to 200
        server.enqueue(MockResponse().setResponseCode(200).setBody(buildPageJson(1, 100, 6_400, "cur_p2")))
        server.enqueue(MockResponse().setResponseCode(200).setBody(buildPageJson(101, 200, 6_400, "cur_p3")))
        server.enqueue(MockResponse().setResponseCode(200).setBody(buildPageJson(201, 300, 6_400, "cur_p4")))

        val progressEvents = ArrayList<Pair<Int, Int>>()
        val headBatch = client.listDocumentsBatch(
            location = "archive",
            withHtmlContent = false,
            startCursor = null,
            maxPages = 2,
            onProgress = { loaded, total -> progressEvents.add(loaded to total) },
        )

        assertEquals(200, headBatch.documents.size)
        assertEquals("cur_p3", headBatch.nextPageCursor)
        assertEquals(6_400, headBatch.reportedTotal)
        assertEquals(listOf(100 to 200, 200 to 200), progressEvents)

        val req1 = server.takeRequest()
        assertTrue(req1.path!!.contains("location=archive"))
        assertFalse(req1.path!!.contains("withHtmlContent=true"))
        assertFalse(req1.path!!.contains("pageCursor="))
        val req2 = server.takeRequest()
        assertTrue(req2.path!!.contains("pageCursor=cur_p2"))

        // Resume from cur_p3 with maxPages = 1 consumes the queued 3rd page in 1 request
        val nextBatch = client.listDocumentsBatch(
            location = "archive",
            withHtmlContent = false,
            startCursor = headBatch.nextPageCursor,
            maxPages = 1,
        )
        assertEquals(100, nextBatch.documents.size)
        assertEquals("arch_201", nextBatch.documents.first().id)
        assertEquals("cur_p4", nextBatch.nextPageCursor)
        val req3 = server.takeRequest()
        assertTrue(req3.path!!.contains("pageCursor=cur_p3"))
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))

        // Duplicate cursor matching startCursor terminates immediately with nextPageCursor = null
        server.enqueue(MockResponse().setResponseCode(200).setBody(buildPageJson(301, 302, 6_400, "cur_loop")))
        val loopBatch = client.listDocumentsBatch(
            location = "archive",
            startCursor = "cur_loop",
            maxPages = 3,
        )
        assertEquals(2, loopBatch.documents.size)
        assertNull("Duplicate cursor loop must terminate with null nextPageCursor", loopBatch.nextPageCursor)
        assertNotNull(server.takeRequest(0, TimeUnit.MILLISECONDS))
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))
    }

    @Test
    fun readerTagsAndUpdateDocument_parseDictAndArrayTagsAndSendTagsPatchIncludingEmptyList() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_tags_tok")
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            sleepFn = {},
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "count": 3,
                      "nextPageCursor": null,
                      "results": [
                        {
                          "id": "doc_dict_tags",
                          "title": "Dict Tags",
                          "category": "article",
                          "location": "later",
                          "tags": {
                            "favorites": {"name": "Favorites", "type": "manual"},
                            "deep-work": {"name": "Deep Work"},
                            "fallback_key": {}
                          }
                        },
                        {
                          "id": "doc_array_tags",
                          "title": "Array Tags",
                          "category": "epub",
                          "location": "later",
                          "tags": ["  Tech  ", {"name": "favorites"}, "tech", ""]
                        },
                        {
                          "id": "doc_empty_tags",
                          "title": "Empty Tags",
                          "category": "article",
                          "location": "later",
                          "tags": {}
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val docs = client.listAllDocuments(location = "later")
        assertEquals(3, docs.size)
        server.takeRequest()

        assertEquals(listOf("Favorites", "Deep Work", "fallback_key"), docs[0].parsedTagNames())
        assertTrue(ReadwiseTags.hasFavoriteTag(docs[0].parsedTagNames()))

        assertEquals(listOf("Tech", "favorites"), docs[1].parsedTagNames())
        assertTrue(ReadwiseTags.hasFavoriteTag(docs[1].parsedTagNames()))

        assertEquals(emptyList<String>(), docs[2].parsedTagNames())
        assertFalse(ReadwiseTags.hasFavoriteTag(docs[2].parsedTagNames()))

        // ReadwiseTags add/remove/json helpers
        assertEquals(listOf("Tech", "favorites"), ReadwiseTags.withFavoriteTag(listOf("Tech", "tech"), true))
        assertEquals(listOf("Tech"), ReadwiseTags.withFavoriteTag(listOf("Tech", "Favorites", "FAVORITES"), false))
        assertEquals(emptyList<String>(), ReadwiseTags.decodeTagsJson(null))
        assertEquals(emptyList<String>(), ReadwiseTags.decodeTagsJson("not valid json"))
        val encoded = ReadwiseTags.encodeTagsJson(listOf("Reading", "favorites", "reading"))
        assertEquals(listOf("Reading", "favorites"), ReadwiseTags.decodeTagsJson(encoded))

        // updateDocument with tags=null omits tags
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        client.updateDocument(docId = "doc_dict_tags", readingProgress = 0.5f, tags = null)
        val noTagsBody = server.takeRequest().body.readUtf8()
        assertFalse(noTagsBody.contains("\"tags\""))

        // updateDocument with emptyList() sends explicit "tags":[] to clear the last tag
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        client.updateDocument(docId = "doc_dict_tags", tags = emptyList())
        val emptyTagsBody = server.takeRequest().body.readUtf8()
        assertEquals("""{"tags":[]}""", emptyTagsBody)

        // updateDocument with tags trims, drops blanks, and dedupes case-insensitively
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        client.updateDocument(docId = "doc_array_tags", tags = listOf("  Reading ", "favorites", "Favorites", ""))
        val normalizedBody = server.takeRequest().body.readUtf8()
        assertEquals("""{"tags":["Reading","favorites"]}""", normalizedBody)

        // All-null updateDocument returns without network call
        client.updateDocument(docId = "doc_array_tags")
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))
    }

    @Test
    fun mcpClient_rejectsOversized2xxResponseBodyAndCapsErrorBody() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_tok")
        var callIndex = 0
        val fakeFactory = okhttp3.Call.Factory { request ->
            object : okhttp3.Call {
                override fun request(): okhttp3.Request = request
                override fun execute(): okhttp3.Response {
                    val idx = callIndex++
                    return when (idx) {
                        0 -> {
                            // Init handshake succeeds
                            val body = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}"""
                            okhttp3.Response.Builder()
                                .request(request)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .header("Mcp-Session-Id", "sess-cap-1")
                                .body(body.toResponseBody(null))
                                .build()
                        }
                        1 -> {
                            // notifications/initialized
                            okhttp3.Response.Builder()
                                .request(request)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(202)
                                .message("Accepted")
                                .body("".toResponseBody(null))
                                .build()
                        }
                        2 -> {
                            // Oversized 2xx response (streaming > 16 MB without Content-Length)
                            val overflowBytes = ReadwiseMcpClient.MAX_MCP_RESPONSE_BYTES + 1024L
                            val streamingSource = object : okio.Source {
                                var remaining = overflowBytes
                                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                                    if (remaining <= 0L) return -1L
                                    val chunk = minOf(remaining, byteCount, 8192L).toInt()
                                    sink.write(ByteArray(chunk) { 'a'.code.toByte() })
                                    remaining -= chunk
                                    return chunk.toLong()
                                }
                                override fun timeout(): okio.Timeout = okio.Timeout.NONE
                                override fun close() = Unit
                            }
                            okhttp3.Response.Builder()
                                .request(request)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .body(
                                    object : okhttp3.ResponseBody() {
                                        override fun contentType() = null
                                        override fun contentLength() = -1L
                                        override fun source() = streamingSource.buffer()
                                    },
                                )
                                .build()
                        }
                        else -> {
                            // Oversized 500 error body is truncated safely to <= 8 KB
                            val largeError = "E".repeat(ReadwiseMcpClient.MAX_ERROR_BODY_BYTES * 2)
                            okhttp3.Response.Builder()
                                .request(request)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(500)
                                .message("Internal Server Error")
                                .body(largeError.toResponseBody(null))
                                .build()
                        }
                    }
                }
                override fun enqueue(responseCallback: okhttp3.Callback) = throw UnsupportedOperationException()
                override fun cancel() = Unit
                override fun isExecuted(): Boolean = false
                override fun isCanceled(): Boolean = false
                override fun timeout(): okio.Timeout = okio.Timeout.NONE
                override fun clone(): okhttp3.Call = this
            }
        }

        val mcpClient = ReadwiseMcpClient(
            callFactory = fakeFactory,
            authStore = auth,
            endpointUrl = "https://mcp.readwise.io/mcp",
            ioDispatcher = ioDispatcher,
        )

        val oversizedResult = runCatching { mcpClient.listBooks() }
        assertTrue(
            "Expected IOException on oversized 2xx MCP response, got ${oversizedResult.exceptionOrNull()}",
            oversizedResult.exceptionOrNull() is java.io.IOException,
        )

        val errorResult = runCatching { mcpClient.listBooks() }
        val apiErr = errorResult.exceptionOrNull() as? ReadwiseApiException
        assertNotNull("Expected ReadwiseApiException on 500 error", apiErr)
        assertEquals(500, apiErr!!.statusCode)
        assertTrue(apiErr.message!!.length <= 250)
    }

    @Test
    fun readwiseBook_fromJsonObject_fallsBackToFinishedReadingAtForUpdatedAt() {
        val json = ReadwiseJson.parseToJsonElement(
            """
            {
              "id": 77,
              "title": "Finished Timestamp Fallback",
              "status": "finished",
              "finished_reading_at": "2026-11-20T18:45:00Z"
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject

        val book = ReadwiseBook.fromJsonObject(json)
        assertNotNull(book)
        assertTrue(book!!.isFinished)
        assertEquals("2026-11-20T18:45:00Z", book.updatedAt)
    }

    @Test
    fun fetchRangeBytes_handles206ContentRange_bounded200_oversized200Abort_416Null_403Error_andAuthBoundary() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_range_secret")
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            sleepFn = { },
        )
        val targetUrl = server.url("/s3/book.epub").toString()

        // 1. 206 Partial Content parses Content-Range total and omits Authorization when includeAuth = false
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Range", "bytes 10-14/256")
                .setBody("hello"),
        )
        val partial = client.fetchRangeBytes(
            url = targetUrl,
            rangeHeader = "bytes=10-14",
            maxBytes = 1024,
            includeAuth = false,
        )
        assertNotNull(partial)
        assertEquals(206, partial!!.statusCode)
        assertTrue("hello".toByteArray().contentEquals(partial.bytes))
        assertEquals(256L, partial.totalLength)
        val req1 = server.takeRequest()
        assertEquals("bytes=10-14", req1.getHeader("Range"))
        assertNull("Presigned S3 range request must NEVER receive Readwise Authorization", req1.getHeader("Authorization"))

        // 2. Bounded 200 OK returns body cleanly and respects includeAuth = true on same-origin
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("small_full_zip"),
        )
        val ok200 = client.fetchRangeBytes(
            url = targetUrl,
            rangeHeader = "bytes=-64",
            maxBytes = 1024,
            includeAuth = true,
        )
        assertNotNull(ok200)
        assertEquals(200, ok200!!.statusCode)
        assertTrue("small_full_zip".toByteArray().contentEquals(ok200.bytes))
        val req2 = server.takeRequest()
        assertEquals("Token rw_range_secret", req2.getHeader("Authorization"))

        // 3. Oversized 200 OK (> 1 MiB) aborts and returns null cleanly
        val overLimitBytes = ByteArray(1_200_000) { 'A'.code.toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(overLimitBytes)),
        )
        val oversized = client.fetchRangeBytes(
            url = targetUrl,
            rangeHeader = "bytes=-65536",
            maxBytes = 2 * 1024 * 1024,
            includeAuth = false,
        )
        assertNull("Oversized 200 fallback (> 1 MiB) must return null without unbounded buffering", oversized)
        server.takeRequest()

        // 4. 416 Range Not Satisfiable returns null
        server.enqueue(MockResponse().setResponseCode(416))
        assertNull(client.fetchRangeBytes(targetUrl, "bytes=999999-1000000", includeAuth = false))
        server.takeRequest()

        // 5. 403 Forbidden propagates ReadwiseApiException(403) so S3 URL refresh can trigger once
        server.enqueue(MockResponse().setResponseCode(403).setBody("Expired signature"))
        val err = runCatching {
            client.fetchRangeBytes(targetUrl, "bytes=-65536", includeAuth = false)
        }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(err)
        assertEquals(403, err!!.statusCode)
        server.takeRequest()
    }

    @Test
    fun saveDocumentUrl_postsToSaveEndpointMoves200ToLaterEnforcesAuthOriginAndValidatesInput() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("rw_save_tok")
        val delays = ArrayList<Long>()
        val client = ReadwiseReaderApiClient(
            callFactory = okHttp,
            authStore = auth,
            baseUrl = server.url("/").toString(),
            ioDispatcher = ioDispatcher,
            maxRateLimitRetries = 1,
            sleepFn = { ms -> delays.add(ms) },
        )

        // 1. Invalid URLs (including out-of-range ports) are rejected before any network call
        for (badPortUrl in listOf("https://example.com:0/post", "https://example.com:99999/post")) {
            assertNull("Expected resolveExternalHttpUrl to reject '$badPortUrl'", resolveExternalHttpUrl(badPortUrl))
        }
        for (badUrl in listOf(
            "",
            "   ",
            "javascript:alert(1)",
            "data:text/html,x",
            "/relative/path",
            "https:///no-host",
            "https://example.com:0/post",
            "https://example.com:99999/post",
        )) {
            val badErr = runCatching { client.saveDocumentUrl(badUrl) }.exceptionOrNull()
            assertTrue("Expected IllegalArgumentException for '$badUrl', got $badErr", badErr is IllegalArgumentException)
        }
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))

        // 2. 201 Created sends POST /api/v3/save/ with Token auth and skips follow-up PATCH
        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"id":"saved_201","url":"https://read.readwise.io/read/saved_201"}"""),
        )
        val created = client.saveDocumentUrl(url = "https://external.example.com/essay?x=1", location = "later")
        assertEquals("saved_201", created.id)
        assertEquals("https://read.readwise.io/read/saved_201", created.url)

        val req201 = server.takeRequest()
        assertEquals("POST", req201.method)
        assertEquals("/api/v3/save/", req201.path)
        assertEquals("Token rw_save_tok", req201.getHeader("Authorization"))
        assertEquals("application/json", req201.getHeader("Accept"))
        val body201 = ReadwiseJson.decodeFromString(ReaderSaveUrlRequest.serializer(), req201.body.readUtf8())
        assertEquals("https://external.example.com/essay?x=1", body201.url)
        assertEquals("later", body201.location)
        assertNull("201 Created must not trigger follow-up PATCH", server.takeRequest(0, TimeUnit.MILLISECONDS))

        // 3. 200 OK (already-saved document) triggers follow-up PATCH /api/v3/update/<id>/ with location="later",
        //    even if response.url points off-origin (auth only goes to configured baseUrl)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id":"doc_existing_9","url":"https://offorigin.evil.example/read/doc_existing_9"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"doc_existing_9"}"""))
        val existingSaved = client.saveDocumentUrl(url = "https://another.example.org/post", location = "later")
        assertEquals("doc_existing_9", existingSaved.id)

        val save200Req = server.takeRequest()
        assertEquals("POST", save200Req.method)
        assertEquals("/api/v3/save/", save200Req.path)
        assertEquals("Token rw_save_tok", save200Req.getHeader("Authorization"))

        val patchReq = server.takeRequest()
        assertEquals("PATCH", patchReq.method)
        assertEquals("/api/v3/update/doc_existing_9/", patchReq.path)
        assertEquals("Token rw_save_tok", patchReq.getHeader("Authorization"))
        assertEquals("""{"location":"later"}""", patchReq.body.readUtf8())

        // 4. 200 OK with blank id does NOT trigger follow-up PATCH
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"","url":""}"""))
        val blankIdSaved = client.saveDocumentUrl("https://example.com/blank-id")
        assertEquals("", blankIdSaved.id)
        server.takeRequest()
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))

        // 4b. 200 OK follow-up PATCH failure (422 / 500) propagates ReadwiseApiException
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id":"doc_patch_422","url":"https://read.readwise.io/read/doc_patch_422"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(422).setBody("Invalid location"))
        val patch422Err = runCatching {
            client.saveDocumentUrl(url = "https://example.com/patch-422", location = "later")
        }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(patch422Err)
        assertEquals(422, patch422Err!!.statusCode)
        assertEquals("/api/v3/save/", server.takeRequest().path)
        assertEquals("/api/v3/update/doc_patch_422/", server.takeRequest().path)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id":"doc_patch_500","url":"https://read.readwise.io/read/doc_patch_500"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("Update failed"))
        val patch500Err = runCatching {
            client.saveDocumentUrl(url = "https://example.com/patch-500", location = "later")
        }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(patch500Err)
        assertEquals(500, patch500Err!!.statusCode)
        assertEquals("/api/v3/save/", server.takeRequest().path)
        assertEquals("/api/v3/update/doc_patch_500/", server.takeRequest().path)

        // 5. Off-origin HTTP 307 redirect from /api/v3/save/ must strip Authorization header
        val offOriginServer = MockWebServer()
        offOriginServer.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", offOriginServer.url("/steal").toString()),
            )
            offOriginServer.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"id":"redirected_id","url":"https://read.readwise.io/read/redirected_id"}"""),
            )
            client.saveDocumentUrl("https://example.com/redirect-check")
            val initialReq = server.takeRequest()
            assertEquals("Token rw_save_tok", initialReq.getHeader("Authorization"))
            val redirectedReq = offOriginServer.takeRequest()
            assertNull(
                "Cross-origin redirect must NEVER receive Readwise Authorization header",
                redirectedReq.getHeader("Authorization"),
            )
        } finally {
            runCatching { offOriginServer.shutdown() }
        }

        // 6. 429 retries cleanly; HTTP 422 / 500 propagate ReadwiseApiException; missing token throws 401
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "1"))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"retried_id","url":""}"""))
        assertEquals("retried_id", client.saveDocumentUrl("https://example.com/rate-limit").id)
        assertEquals(listOf(1_000L), delays)
        server.takeRequest()
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(422).setBody("Unprocessable URL"))
        val err422 = runCatching {
            client.saveDocumentUrl("https://example.com/bad-422")
        }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(err422)
        assertEquals(422, err422!!.statusCode)
        assertTrue(err422.message.orEmpty().contains("422"))
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(500).setBody("Internal Server Error"))
        val err500 = runCatching {
            client.saveDocumentUrl("https://example.com/bad-500")
        }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(err500)
        assertEquals(500, err500!!.statusCode)
        server.takeRequest()

        auth.clear()
        val unauthErr = runCatching {
            client.saveDocumentUrl("https://example.com/no-auth")
        }.exceptionOrNull() as? ReadwiseApiException
        assertNotNull(unauthErr)
        assertEquals(401, unauthErr!!.statusCode)
        assertNull(server.takeRequest(0, TimeUnit.MILLISECONDS))
    }

    companion object {
        private lateinit var server: MockWebServer
        private lateinit var okHttp: OkHttpClient

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer()
            server.start()
            okHttp = OkHttpClient.Builder().build()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            runCatching { server.shutdown() }
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
        }
    }
}
