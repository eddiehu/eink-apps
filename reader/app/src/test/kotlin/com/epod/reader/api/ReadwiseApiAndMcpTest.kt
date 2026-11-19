package com.epod.reader.api

import com.epod.reader.testutil.InMemoryAuthStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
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
    fun mcpClient_handlesSessionHandshakeSseSessionExpiryAndSchemaFallback() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("mcp_secret")
        val mcp = ReadwiseMcpClient(
            callFactory = okHttp,
            authStore = auth,
            endpointUrl = server.url("/mcp").toString(),
            ioDispatcher = ioDispatcher,
        )

        // 1. Initialize + notifications/initialized + SSE listBooks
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
                    data: {"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"{\"books\":[{\"book_id\":42,\"title\":\"Meditations\",\"author\":\"Marcus Aurelius\",\"shelf\":\"currently-reading\",\"num_pages\":254,\"reader_doc_id\":\"epub_doc_42\"}]}"}]}}

                    """.trimIndent(),
                ),
        )

        val books = mcp.listBooks()
        assertEquals(1, books.size)
        assertEquals("42", books[0].id)
        assertEquals("Meditations", books[0].title)
        assertTrue(books[0].isCurrentlyReading)
        assertEquals(254, books[0].pageCount)
        assertEquals("epub_doc_42", books[0].readerDocId)

        val initReq = server.takeRequest()
        assertEquals("Token mcp_secret", initReq.getHeader("Authorization"))
        assertTrue(initReq.getHeader("Accept")!!.contains("text/event-stream"))
        val notifReq = server.takeRequest()
        assertEquals("sess_1", notifReq.getHeader("Mcp-Session-Id"))
        val listReq = server.takeRequest()
        assertEquals("sess_1", listReq.getHeader("Mcp-Session-Id"))

        // 2. Simulate HTTP 404 session expiry -> automatic re-init -> schema fallback on createBook
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess_2")
                .setBody("""{"jsonrpc":"2.0","id":4,"result":{"protocolVersion":"2025-03-26"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(202))
        // Reject primary batch schema with -32602 Invalid params, succeed on flat schema fallback
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":5,"error":{"code":-32602,"message":"Expected title string"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":6,"result":{"structuredContent":{"id":"99","title":"Dune","author":"Frank Herbert"}}}"""),
        )

        val created = mcp.createBook(title = "Dune", author = "Frank Herbert")
        assertEquals("99", created.id)
        assertEquals("Dune", created.title)

        server.takeRequest() // 404 expired
        server.takeRequest() // re-init
        server.takeRequest() // re-notif
        val batchAttempt = server.takeRequest()
        assertEquals("sess_2", batchAttempt.getHeader("Mcp-Session-Id"))
        assertTrue(batchAttempt.body.readUtf8().contains("\"books\""))
        val flatFallback = server.takeRequest()
        val flatBody = flatFallback.body.readUtf8()
        assertTrue(flatBody.contains("\"title\":\"Dune\""))

        // 3. createSession succeeds
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":7,"result":{"structuredContent":{"ok":true}}}"""),
        )
        mcp.createSession(
            BookSessionPayload(
                bookId = "42",
                startTimeIso = "2026-11-18T10:00:00Z",
                endTimeIso = "2026-11-18T10:15:00Z",
                durationSeconds = 900,
                startProgress = 0.1f,
                endProgress = 0.2f,
                startPage = 25,
                endPage = 51,
                pageCount = 254,
                postToFeed = false,
            ),
        )
        val sessionReq = server.takeRequest()
        val sessionBody = sessionReq.body.readUtf8()
        assertTrue(sessionBody.contains("books_create_sessions"))
        assertTrue(sessionBody.contains("\"duration_seconds\":900"))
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
    fun mcpClient_updateBookUsesSchemaFallbackAndPropagatesPersistentIsError() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val auth = InMemoryAuthStore("mcp_tok")
        val mcp = ReadwiseMcpClient(
            callFactory = okHttp,
            authStore = auth,
            endpointUrl = server.url("/mcp").toString(),
            ioDispatcher = ioDispatcher,
        )

        // Init + notification
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess_upd")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(202))

        // Primary batch updateBook returns isError=true -> falls back to flat itemObj and succeeds
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":2,"result":{"isError":true,"content":[{"type":"text","text":"books array not expected"}]}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":3,"result":{"structuredContent":{"id":"42","title":"Dune","shelf":"finished","num_pages":412}}}"""),
        )

        val updated = mcp.updateBook(bookId = "42", shelf = "finished", pageCount = 412)
        assertNotNull(updated)
        assertEquals("finished", updated!!.shelf)
        assertEquals(412, updated.pageCount)

        server.takeRequest() // init
        server.takeRequest() // notif
        val primaryReq = server.takeRequest()
        assertTrue(primaryReq.body.readUtf8().contains("books_update_books"))
        val fallbackReq = server.takeRequest()
        val fallbackBody = fallbackReq.body.readUtf8()
        assertTrue(fallbackBody.contains("\"shelf\":\"finished\""))
        assertFalse(fallbackBody.contains("\"books\":["))

        // Persistent isError=true on both primary and fallback throws ReadwiseMcpException
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":4,"result":{"isError":true,"content":[{"type":"text","text":"Book not found"}]}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":5,"result":{"isError":true,"content":[{"type":"text","text":"Book not found"}]}}"""),
        )
        val mcpErr = runCatching { mcp.updateBook(bookId = "missing", shelf = "finished") }.exceptionOrNull() as? ReadwiseMcpException
        assertNotNull(mcpErr)
        assertTrue(mcpErr!!.message.orEmpty().contains("Book not found"))
        server.takeRequest()
        server.takeRequest()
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
