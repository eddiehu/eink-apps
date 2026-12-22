package com.epod.reader.backends.api

import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.common.isAllowedLocalCleartextHost
import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isLoopbackHost
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class AssetDownloaderAndCommonTest {
    @Before
    fun setUp() {
        sameOriginServer.dispatcher = QueueDispatcher()
        s3CdnServer.dispatcher = QueueDispatcher()
        while (sameOriginServer.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        while (s3CdnServer.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
    }

    @After
    fun tearDown() {
        okHttp.connectionPool.evictAll()
    }

    companion object {
        private lateinit var sameOriginServer: MockWebServer
        private lateinit var s3CdnServer: MockWebServer
        private lateinit var okHttp: OkHttpClient

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            sameOriginServer = MockWebServer().apply { start() }
            s3CdnServer = MockWebServer().apply { start() }
            okHttp = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getLoopbackAddress())
                })
                .build()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            sameOriginServer.shutdown()
            s3CdnServer.shutdown()
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
        }
    }

    @Test
    fun `OkHttpAssetDownloader attaches auth strictly same-origin and never to S3 or redirects`() = runTest {
        val baseOrigin = sameOriginServer.url("").toString().trimEnd('/')
        val downloader = OkHttpAssetDownloader(
            callFactory = okHttp,
            readwiseBaseUrl = baseOrigin,
        )
        val rwAccount = AccountRecord(
            id = AccountId("rw_1"),
            provider = ProviderType.READWISE,
            displayLabel = "Token ••••abcd",
            serverHost = sameOriginServer.hostName,
            credentials = AuthCredentials.ReadwiseToken("secret_rw_abcd", "hash"),
        )

        // 1. Same-origin asset attaches Token auth
        sameOriginServer.enqueue(MockResponse().setResponseCode(200).setBody("ok-bytes"))
        val sameBytes = downloader.fetchRawBytes(
            url = "$baseOrigin/private/cover.jpg",
            account = rwAccount,
            includeAccountAuthIfSameOrigin = true,
        )
        assertArrayEquals("ok-bytes".toByteArray(), sameBytes)
        assertEquals("Token secret_rw_abcd", sameOriginServer.takeRequest().getHeader("Authorization"))

        // 2. Off-origin S3 URL NEVER gets Authorization header even if flag is true
        s3CdnServer.enqueue(MockResponse().setResponseCode(200).setBody("epub-data"))
        val s3Bytes = downloader.fetchRawBytes(
            url = s3CdnServer.url("/presigned/book.epub?X-Amz-Signature=1").toString(),
            account = rwAccount,
            includeAccountAuthIfSameOrigin = true,
        )
        assertArrayEquals("epub-data".toByteArray(), s3Bytes)
        assertNull(s3CdnServer.takeRequest().getHeader("Authorization"))

        // 3. Same-origin 302 redirect to S3 strips Authorization on follow-up request
        sameOriginServer.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", s3CdnServer.url("/redirected/file.png").toString()),
        )
        s3CdnServer.enqueue(MockResponse().setResponseCode(200).setBody("img-data"))
        downloader.fetchRawBytes(
            url = "$baseOrigin/redirect/cover",
            account = rwAccount,
            includeAccountAuthIfSameOrigin = true,
        )
        assertEquals("Token secret_rw_abcd", sameOriginServer.takeRequest().getHeader("Authorization"))
        assertNull(s3CdnServer.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `OkHttpAssetDownloader exposes 400 and 403 as PermanentProtocol and handles range 416 and resume`() = runTest {
        val downloader = OkHttpAssetDownloader(okHttp)

        // S3 expired URL returns 403 -> PermanentProtocol(403), NOT Unauthorized/Deleted
        s3CdnServer.enqueue(MockResponse().setResponseCode(403))
        val err403 = runCatching {
            downloader.fetchRangeBytes(
                url = s3CdnServer.url("/book.epub").toString(),
                rangeHeader = "bytes=0-1023",
            )
        }.exceptionOrNull()
        assertTrue(err403 is BackendException.PermanentProtocol && err403.statusCode == 403)

        // S3 404 -> PermanentProtocol(404), NOT Deleted
        s3CdnServer.enqueue(MockResponse().setResponseCode(404))
        val err404 = runCatching {
            downloader.fetchRawBytes(url = s3CdnServer.url("/missing.jpg").toString())
        }.exceptionOrNull()
        assertTrue(err404 is BackendException.PermanentProtocol && err404.statusCode == 404)

        // Range 206 returns Content-Range total
        s3CdnServer.enqueue(
            MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-3/100")
                .setBody("PK\u0003\u0004"),
        )
        val range = downloader.fetchRangeBytes(
            url = s3CdnServer.url("/book.epub").toString(),
            rangeHeader = "bytes=0-3",
        )
        assertEquals(206, range?.statusCode)
        assertEquals(100L, range?.totalLength)

        // Range 416 returns null
        s3CdnServer.enqueue(MockResponse().setResponseCode(416))
        assertNull(
            downloader.fetchRangeBytes(
                url = s3CdnServer.url("/book.epub").toString(),
                rangeHeader = "bytes=500-600",
            ),
        )

        // downloadToFile 416 resets part file and succeeds on clean retry
        val tempDir = File(System.getProperty("java.io.tmpdir"), "epod_dl_test_${System.nanoTime()}")
        tempDir.mkdirs()
        try {
            val dest = File(tempDir, "book.epub")
            val part = File(tempDir, "book.epub.part")
            part.writeBytes("stale-partial".toByteArray())
            s3CdnServer.enqueue(MockResponse().setResponseCode(416))
            s3CdnServer.enqueue(MockResponse().setResponseCode(200).setBody("fresh-full-epub"))
            val saved = downloader.downloadToFile(
                url = s3CdnServer.url("/book.epub").toString(),
                destFile = dest,
                resumePartFile = part,
            )
            assertEquals("fresh-full-epub", saved.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `common utilities handle timestamps, entities, sanitizer, and external URL resolution`() {
        assertEquals(1_704_067_200_000L, IsoTimestamps.parseEpochMs("2024-01-01T00:00:00Z"))
        assertEquals(1_704_067_200_000L, IsoTimestamps.parseEpochMs("1704067200"))
        assertEquals(0L, IsoTimestamps.parseEpochMs("null"))

        assertEquals("A & B — “hi” 🚀", HtmlEntities.decode("A &amp; B &mdash; &ldquo;hi&rdquo; &#x1F680;"))
        assertEquals("&lt;a href=&quot;x&quot; data-a=&#39;1&#39;&gt;&amp;&lt;/a&gt;", HtmlEntities.escape("""<a href="x" data-a='1'>&</a>"""))
        assertEquals("Hello world", PlainTextSanitizer.sanitizeTitle("<p>Hello<br>world\u200E</p>"))

        assertEquals("https://example.com/a/b", resolveExternalHttpUrl("/a/b", "https://example.com/post"))
        assertEquals("https://cdn.example.com/x", resolveExternalHttpUrl("//cdn.example.com/x"))
        assertNull(resolveExternalHttpUrl("javascript:alert(1)"))
        assertNull(resolveExternalHttpUrl("data:text/html,hi"))

        assertTrue(isLocalOrPrivateHost("freshrss.lan"))
        assertTrue(isLocalOrPrivateHost("node.home.arpa"))
        assertTrue(isLocalOrPrivateHost("100.64.0.1"))
        assertTrue(isLocalOrPrivateHost("100.127.255.254"))
        assertFalse(isLocalOrPrivateHost("100.128.0.1"))
        assertTrue(isLocalOrPrivateHost("fc00::1"))
        assertFalse(isLocalOrPrivateHost("not-a-valid-ip::host"))

        assertTrue(isAllowedLocalCleartextHost("localhost"))
        assertTrue(isAllowedLocalCleartextHost("nas.local"))
        assertTrue(isAllowedLocalCleartextHost("nas.lan"))
        assertTrue(isAllowedLocalCleartextHost("nas.home.arpa"))
        assertTrue(isAllowedLocalCleartextHost("100.100.100.100"))
        assertTrue(isAllowedLocalCleartextHost("::1"))
        assertTrue(isAllowedLocalCleartextHost("fd12::1"))
        assertFalse(isAllowedLocalCleartextHost("0.0.0.0"))
        assertFalse(isAllowedLocalCleartextHost("0.1.2.3"))
        assertFalse(isAllowedLocalCleartextHost("::"))
        assertFalse(isAllowedLocalCleartextHost("8.8.8.8"))

        assertTrue(isLoopbackHost("localhost"))
        assertTrue(isLoopbackHost("127.0.0.1"))
        assertTrue(isLoopbackHost("::1"))
        assertFalse(isLoopbackHost("192.168.1.2"))

        // Redact query, fragment, and userinfo from error URLs (valid and malformed)
        assertEquals(
            "https://cdn.example.com/a/b.epub",
            OkHttpAssetDownloader.redactUrlForError("https://user:s3cr3t@cdn.example.com/a/b.epub?token=abc&sig=xyz#frag"),
        )
        assertEquals(
            "https://bad host/path",
            OkHttpAssetDownloader.redactUrlForError("https://user:s3cr3t@bad host/path?token=xyz#sec"),
        )
        assertEquals(
            "//bad host/path",
            OkHttpAssetDownloader.redactUrlForError("//user:s3cr3t@bad host/path?k=v"),
        )
    }

    @Test
    fun `downloader error messages redact query tokens fragments and userinfo`() = runTest {
        sameOriginServer.enqueue(MockResponse().setResponseCode(403))
        sameOriginServer.enqueue(MockResponse().setResponseCode(404))
        val downloader = OkHttpAssetDownloader(callFactory = okHttp)
        val secretRaw = "${sameOriginServer.url("/secret/asset.png")}?token=SECRET_TOK#FRAG_SEC"
        val secretWithAuth = secretRaw.replace("http://", "http://alice:p4ssw0rd@")

        val byteErr = runCatching {
            downloader.fetchRawBytes(
                url = secretWithAuth,
                maxBytes = 1024,
                account = null,
                includeAccountAuthIfSameOrigin = false,
            )
        }.exceptionOrNull()
        assertTrue(byteErr is BackendException)
        assertFalse(byteErr?.message.orEmpty().contains("SECRET_TOK"))
        assertFalse(byteErr?.message.orEmpty().contains("FRAG_SEC"))
        assertFalse(byteErr?.message.orEmpty().contains("p4ssw0rd"))
        assertFalse(byteErr?.message.orEmpty().contains("alice@"))
        assertTrue(byteErr?.message.orEmpty().contains("/secret/asset.png"))

        val malformedErr = runCatching {
            downloader.fetchRawBytes(
                url = "https://user:s3cr3t@bad host/img.jpg?sig=TOPSECRET#frag",
                maxBytes = 1024,
                account = null,
                includeAccountAuthIfSameOrigin = false,
            )
        }.exceptionOrNull()
        assertTrue(malformedErr is BackendException.PermanentProtocol)
        assertFalse(malformedErr?.message.orEmpty().contains("TOPSECRET"))
        assertFalse(malformedErr?.message.orEmpty().contains("s3cr3t"))
        assertFalse(malformedErr?.message.orEmpty().contains("#frag"))

        val tempDir = Files.createTempDirectory("epod-dl-redact").toFile()
        try {
            val dest = File(tempDir, "out.bin")
            val part = File(tempDir, "out.part")
            val dlErr = runCatching {
                downloader.downloadToFile(
                    url = secretWithAuth,
                    destFile = dest,
                    resumePartFile = part,
                    maxBytes = 1024,
                    account = null,
                    includeAccountAuthIfSameOrigin = false,
                )
            }.exceptionOrNull()
            assertTrue(dlErr is BackendException)
            assertFalse(dlErr?.message.orEmpty().contains("SECRET_TOK"))
            assertFalse(dlErr?.message.orEmpty().contains("p4ssw0rd"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `RateLimitExecutor cancels underlying OkHttp Call and throws CancellationException on coroutine cancel`() = runTest {
        val executeEntered = java.util.concurrent.CountDownLatch(1)
        val callCancelled = java.util.concurrent.CountDownLatch(1)
        val fakeCallFactory = okhttp3.Call.Factory { request ->
            object : okhttp3.Call {
                @Volatile private var canceled = false
                override fun request(): okhttp3.Request = request
                override fun execute(): okhttp3.Response {
                    executeEntered.countDown()
                    callCancelled.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    throw java.io.IOException("Canceled")
                }
                override fun enqueue(responseCallback: okhttp3.Callback) = Unit
                override fun cancel() {
                    canceled = true
                    callCancelled.countDown()
                }
                override fun isExecuted(): Boolean = true
                override fun isCanceled(): Boolean = canceled
                override fun timeout(): okio.Timeout = okio.Timeout.NONE
                override fun clone(): okhttp3.Call = this
            }
        }
        val executor = com.epod.reader.backends.common.RateLimitExecutor()
        var caught: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                executor.execute(
                    key = null,
                    buildRequest = { okhttp3.Request.Builder().url("https://example.com/slow").build() },
                    callFactory = fakeCallFactory,
                ) { it.code }
            } catch (t: Throwable) {
                caught = t
            }
        }
        assertTrue(executeEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        job.cancel()
        assertTrue("Expected OkHttp call.cancel() to fire on coroutine cancel", callCancelled.await(5, java.util.concurrent.TimeUnit.SECONDS))
        job.join()
        assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
    }

    @Test
    fun `OkHttpAssetDownloader aborts stream copy on coroutine cancellation`() = runTest {
        val firstChunkRead = java.util.concurrent.CountDownLatch(1)
        val releaseSecondChunk = java.util.concurrent.CountDownLatch(1)
        val fakeCallFactory = okhttp3.Call.Factory { request ->
            object : okhttp3.Call {
                @Volatile private var canceled = false
                override fun request(): okhttp3.Request = request
                override fun execute(): okhttp3.Response {
                    val blockingStream = object : java.io.InputStream() {
                        private var reads = 0
                        override fun read(): Int = -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            reads++
                            if (reads == 1) {
                                b[off] = 'A'.code.toByte()
                                firstChunkRead.countDown()
                                return 1
                            }
                            releaseSecondChunk.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            b[off] = 'B'.code.toByte()
                            return 1
                        }
                    }
                    return okhttp3.Response.Builder()
                        .request(request)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(blockingStream.source().buffer().asResponseBody(null, -1L))
                        .build()
                }
                override fun enqueue(responseCallback: okhttp3.Callback) = Unit
                override fun cancel() {
                    canceled = true
                    releaseSecondChunk.countDown()
                }
                override fun isExecuted(): Boolean = true
                override fun isCanceled(): Boolean = canceled
                override fun timeout(): okio.Timeout = okio.Timeout.NONE
                override fun clone(): okhttp3.Call = this
            }
        }
        val tempDir = Files.createTempDirectory("epod-dl-cancel").toFile()
        try {
            val downloader = OkHttpAssetDownloader(
                callFactory = fakeCallFactory,
                ioDispatcher = Dispatchers.IO,
            )
            val dest = File(tempDir, "out.bin")
            val part = File(tempDir, "out.part")
            var caught: Throwable? = null
            val job = launch(Dispatchers.IO) {
                try {
                    downloader.downloadToFile(
                        url = "https://example.com/large.epub",
                        destFile = dest,
                        resumePartFile = part,
                        maxBytes = 1024 * 1024,
                        account = null,
                        includeAccountAuthIfSameOrigin = false,
                    )
                } catch (t: Throwable) {
                    caught = t
                }
            }
            assertTrue(firstChunkRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel()
            releaseSecondChunk.countDown()
            job.join()
            assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
            assertFalse(dest.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `HtmlEntities preserves case sensitivity, decodes Greek and math symbols, and maps C1 numeric refs`() {
        // Case-sensitive accented Latin letters
        assertEquals("À Ä É Ç Ñ Œ à ä é ç ñ œ", HtmlEntities.decode("&Agrave; &Auml; &Eacute; &Ccedil; &Ntilde; &OElig; &agrave; &auml; &eacute; &ccedil; &ntilde; &oelig;"))
        // Unknown wrong-case entity must NOT silently fold to lowercase
        assertEquals("É &eAcUtE;", HtmlEntities.decode("&Eacute; &eAcUtE;"))
        // Greek, math, and common typography
        assertEquals("α β γ δ π ≤ ≥ ≠ ✓ × ÷ ± ° µ ¶ §", HtmlEntities.decode("&alpha; &beta; &gamma; &delta; &pi; &le; &ge; &ne; &check; &times; &divide; &plusmn; &deg; &micro; &para; &sect;"))
        // HTML5 Windows-1252 C1 numeric character references (0x80..0x9F)
        assertEquals("’ “ ” – — € … ™", HtmlEntities.decode("&#146; &#147; &#148; &#150; &#151; &#128; &#133; &#153;"))
        assertEquals("’ “ ” – —", HtmlEntities.decode("&#x92; &#x93; &#x94; &#x96; &#x97;"))
    }

    @Test
    fun `OkHttpAssetDownloader attaches AuthorizedLocalOriginTag only for same-origin GReader local requests`() = runTest {
        val capturedRequests = mutableListOf<okhttp3.Request>()
        val fakeCallFactory = okhttp3.Call.Factory { req ->
            capturedRequests.add(req)
            object : okhttp3.Call {
                override fun request(): okhttp3.Request = req
                override fun execute(): okhttp3.Response = okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody(null))
                    .build()
                override fun enqueue(responseCallback: okhttp3.Callback) = Unit
                override fun cancel() = Unit
                override fun isExecuted(): Boolean = true
                override fun isCanceled(): Boolean = false
                override fun timeout(): okio.Timeout = okio.Timeout.NONE
                override fun clone(): okhttp3.Call = this
            }
        }
        val downloader = OkHttpAssetDownloader(
            callFactory = fakeCallFactory,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val greaderLocalAccount = AccountRecord(
            id = AccountId("gr_lan"),
            provider = ProviderType.GREADER,
            displayLabel = "alice",
            serverHost = "miniflux.lan",
            credentials = AuthCredentials.GReaderAuth(
                preset = GReaderPreset.MINIFLUX,
                serverBaseUrl = "http://miniflux.lan:8080",
                username = "alice",
                password = "pw",
                authToken = "tok",
            ),
        )
        val otherGReaderAccount = AccountRecord(
            id = AccountId("gr_other"),
            provider = ProviderType.GREADER,
            displayLabel = "bob",
            serverHost = "other.lan",
            credentials = AuthCredentials.GReaderAuth(
                preset = GReaderPreset.FRESHRSS,
                serverBaseUrl = "http://other.lan:8080",
                username = "bob",
                password = "pw",
                authToken = "tok2",
            ),
        )
        val readwiseAccount = AccountRecord(
            id = AccountId("rw_1"),
            provider = ProviderType.READWISE,
            displayLabel = "rw",
            serverHost = "readwise.io",
            credentials = AuthCredentials.ReadwiseToken("tok_rw"),
        )

        // 1. Same-origin GReader local image proxy -> attaches AuthorizedLocalOriginTag without leaking auth header
        downloader.streamRemoteAsset(
            url = "http://miniflux.lan:8080/proxy/abc123",
            account = greaderLocalAccount,
            includeAccountAuthIfSameOrigin = false,
        ) { it.readBytes() }
        val sameOriginReq = capturedRequests.last()
        assertEquals(
            AuthorizedLocalOriginTag("http", "miniflux.lan", 8080),
            sameOriginReq.tag(AuthorizedLocalOriginTag::class.java),
        )
        assertNull(sameOriginReq.header("Authorization"))

        // 2. Cross-account GReader targeting another registered LAN origin -> NO tag
        downloader.streamRemoteAsset(
            url = "http://miniflux.lan:8080/proxy/abc123",
            account = otherGReaderAccount,
            includeAccountAuthIfSameOrigin = false,
        ) { it.readBytes() }
        assertNull(capturedRequests.last().tag(AuthorizedLocalOriginTag::class.java))

        // 3. Readwise account or null account targeting registered LAN origin -> NO tag
        downloader.fetchRawBytes(
            url = "http://miniflux.lan:8080/admin",
            account = readwiseAccount,
            includeAccountAuthIfSameOrigin = false,
        )
        assertNull(capturedRequests.last().tag(AuthorizedLocalOriginTag::class.java))

        downloader.fetchRawBytes(
            url = "http://miniflux.lan:8080/admin",
            account = null,
            includeAccountAuthIfSameOrigin = false,
        )
        assertNull(capturedRequests.last().tag(AuthorizedLocalOriginTag::class.java))
    }

    @Test
    fun `OkHttpAssetDownloader maps external CDN 403 to PermanentProtocol and only 401 to Unauthorized`() = runTest {
        val downloader = OkHttpAssetDownloader(callFactory = okHttp)
        val cdnUrl = s3CdnServer.url("/cdn/asset.jpg").toString()

        s3CdnServer.enqueue(MockResponse().setResponseCode(403))
        val rawErr403 = runCatching { downloader.fetchRawBytes(cdnUrl) }.exceptionOrNull()
        assertTrue(rawErr403 is BackendException.PermanentProtocol && rawErr403.statusCode == 403)

        s3CdnServer.enqueue(MockResponse().setResponseCode(403))
        val streamErr403 = runCatching { downloader.streamRemoteAsset(cdnUrl) { it.readBytes() } }.exceptionOrNull()
        assertTrue(streamErr403 is BackendException.PermanentProtocol && streamErr403.statusCode == 403)

        val tempDir = Files.createTempDirectory("epod-dl-403").toFile()
        try {
            s3CdnServer.enqueue(MockResponse().setResponseCode(403))
            val fileErr403 = runCatching {
                downloader.downloadToFile(
                    url = cdnUrl,
                    destFile = File(tempDir, "out.bin"),
                    resumePartFile = File(tempDir, "out.part"),
                )
            }.exceptionOrNull()
            assertTrue(fileErr403 is BackendException.PermanentProtocol && fileErr403.statusCode == 403)
        } finally {
            tempDir.deleteRecursively()
        }

        s3CdnServer.enqueue(MockResponse().setResponseCode(401))
        val rawErr401 = runCatching { downloader.fetchRawBytes(cdnUrl) }.exceptionOrNull()
        assertTrue(rawErr401 is BackendException.Unauthorized && rawErr401.statusCode == 401)
    }

    @Test
    fun `OkHttpAssetDownloader attaches X-Auth-Token and AuthorizedLocalOriginTag for MinifluxAuth strictly same-origin`() = runTest {
        val baseOrigin = sameOriginServer.url("").toString().trimEnd('/')
        val downloader = OkHttpAssetDownloader(callFactory = okHttp)
        val mfAccount = AccountRecord(
            id = AccountId("mf_1"),
            provider = ProviderType.MINIFLUX,
            displayLabel = "alice",
            serverHost = sameOriginServer.hostName,
            credentials = AuthCredentials.MinifluxAuth(
                serverBaseUrl = baseOrigin,
                username = "alice",
                apiToken = "mf_secret_xyz",
            ),
        )

        // Same-origin gets X-Auth-Token
        sameOriginServer.enqueue(MockResponse().setResponseCode(200).setBody("proxy-img"))
        val bytes = downloader.fetchRawBytes(
            url = "$baseOrigin/proxy/abc",
            account = mfAccount,
            includeAccountAuthIfSameOrigin = true,
        )
        assertArrayEquals("proxy-img".toByteArray(), bytes)
        val sameReq = sameOriginServer.takeRequest()
        assertEquals("mf_secret_xyz", sameReq.getHeader("X-Auth-Token"))

        // Off-origin NEVER gets X-Auth-Token
        s3CdnServer.enqueue(MockResponse().setResponseCode(200).setBody("ext-img"))
        val extBytes = downloader.fetchRawBytes(
            url = s3CdnServer.url("/img.png").toString(),
            account = mfAccount,
            includeAccountAuthIfSameOrigin = true,
        )
        assertArrayEquals("ext-img".toByteArray(), extBytes)
        assertNull(s3CdnServer.takeRequest().getHeader("X-Auth-Token"))

        // Local origin tag attached strictly on same-origin local/private Miniflux host
        val captured = ArrayList<okhttp3.Request>()
        val tagDownloader = OkHttpAssetDownloader(
            callFactory = com.epod.reader.backends.InMemoryCallFactory { req ->
                captured.add(req)
                com.epod.reader.backends.inMemoryJsonResponse(req, 200, "ok")
            },
        )
        val lanAccount = mfAccount.copy(
            serverHost = "miniflux.lan",
            credentials = AuthCredentials.MinifluxAuth("http://miniflux.lan:8080", "alice", "mf_tok"),
        )
        tagDownloader.fetchRawBytes(
            url = "http://miniflux.lan:8080/proxy/123",
            account = lanAccount,
            includeAccountAuthIfSameOrigin = false,
        )
        assertEquals(
            AuthorizedLocalOriginTag("http", "miniflux.lan", 8080),
            captured.last().tag(AuthorizedLocalOriginTag::class.java),
        )
        assertNull(captured.last().header("X-Auth-Token"))

        tagDownloader.fetchRawBytes(
            url = "http://other.lan:8080/proxy/123",
            account = lanAccount,
            includeAccountAuthIfSameOrigin = true,
        )
        assertNull(captured.last().tag(AuthorizedLocalOriginTag::class.java))
        assertNull(captured.last().header("X-Auth-Token"))
    }

    @Test
    fun `OkHttpAssetDownloader blocks cross-origin redirect for MinifluxAuth and never leaks X-Auth-Token`() = runTest {
        val baseOrigin = sameOriginServer.url("").toString().trimEnd('/')
        val guardedClient = okHttp.newBuilder()
            .addNetworkInterceptor(
                StrictTransportGuardInterceptor(
                    isLocalCleartextOriginAllowed = { _, _, _ -> false },
                    allowLoopbackHttpForTest = true,
                ),
            )
            .build()
        val downloader = OkHttpAssetDownloader(callFactory = guardedClient)
        val mfAccount = AccountRecord(
            id = AccountId("mf_redirect"),
            provider = ProviderType.MINIFLUX,
            displayLabel = "alice",
            serverHost = sameOriginServer.hostName,
            credentials = AuthCredentials.MinifluxAuth(
                serverBaseUrl = baseOrigin,
                username = "alice",
                apiToken = "mf_secret_redirect_tok",
            ),
        )

        sameOriginServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", s3CdnServer.url("/stolen/cover.jpg").toString()),
        )
        s3CdnServer.enqueue(MockResponse().setResponseCode(200).setBody("should-not-reach"))

        val err = runCatching {
            downloader.fetchRawBytes(
                url = "$baseOrigin/proxy/redirect-cover",
                account = mfAccount,
                includeAccountAuthIfSameOrigin = true,
            )
        }.exceptionOrNull()

        assertTrue("Expected BackendException.Network from StrictTransportGuardInterceptor, got $err", err is BackendException.Network)
        assertTrue(
            "Expected off-origin redirect block message, got ${err?.message}",
            err?.message.orEmpty().contains("Blocked off-origin redirect"),
        )
        val firstReq = sameOriginServer.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("mf_secret_redirect_tok", firstReq?.getHeader("X-Auth-Token"))
        assertNull(
            "Cross-origin redirect target must never receive request or X-Auth-Token",
            s3CdnServer.takeRequest(150, TimeUnit.MILLISECONDS),
        )
    }
}
