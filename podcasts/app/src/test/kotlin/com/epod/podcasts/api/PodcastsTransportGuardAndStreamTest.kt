package com.epod.podcasts.api

import com.epod.common.isLocalOrPrivateHost

import android.net.TestUri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.epod.podcasts.playback.OkHttpStreamDataSource
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.Handshake
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(UnstableApi::class)
class PodcastsTransportGuardAndStreamTest {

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
    fun `isLocalOrPrivateHost rejects local private CGNAT link-local ULA and local domain suffixes`() {
        val blockedHosts = listOf(
            "localhost",
            "api.localhost",
            "nas.local",
            "router.lan",
            "box.home.arpa",
            "127.0.0.1",
            "127.255.0.1",
            "0.0.0.0",
            "::",
            "[::1]",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.1.1",
            "169.254.169.254",
            "[fe80::1]",
            "[fe80::1%eth0]",
            "100.64.0.1",
            "100.127.255.254",
            "[fc00::1]",
            "[fd12:3456::1]",
            "[::ffff:127.0.0.1]",
            "2130706433",
            "127.1",
        )
        for (host in blockedHosts) {
            assertTrue("Expected $host to be rejected", isLocalOrPrivateHost(host))
        }

        val publicHosts = listOf(
            "cdn.pocketcasts.com",
            "media.example.org",
            "8.8.8.8",
            "100.128.0.1",
            "172.15.255.254",
            "172.32.0.1",
            "192.169.0.1",
        )
        for (host in publicHosts) {
            assertFalse("Expected $host to be allowed", isLocalOrPrivateHost(host))
        }
    }

    @Test
    fun `guard interceptor enforces HTTPS and blocks SSRF DNS rebinding and private redirect hops`() {
        val strictGuard = PodcastsTransportGuardInterceptor(allowLoopbackHttpForTest = false)
        val loopbackGuard = PodcastsTransportGuardInterceptor(allowLoopbackHttpForTest = true)
        val httpsPublic = Request.Builder().url("https://cdn.example.com/audio.mp3").build()
        val publicIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)

        // 1. Cleartext HTTP (initial and redirect downgrade) is blocked in production mode
        val cleartextServer = MockWebServer()
        cleartextServer.start()
        try {
            val strictClient = PocketCastsApiClient.defaultBaseHttpClient()
            cleartextServer.enqueue(MockResponse().setResponseCode(200).setBody("should-not-pass"))
            val cleartextErr = runCatching {
                strictClient.newCall(
                    Request.Builder().url(cleartextServer.url("/audio.mp3")).build(),
                ).execute().close()
            }.exceptionOrNull()
            assertTrue(cleartextErr is IOException)
            assertEquals(0, cleartextServer.requestCount)
        } finally {
            cleartextServer.shutdown()
        }

        val downgradeErr = runCatching {
            strictGuard.intercept(
                FakeInterceptorChain(
                    initialRequest = httpsPublic,
                    hopRequest = Request.Builder().url("http://cdn.example.com/audio.mp3").build(),
                    peerIp = publicIp,
                ),
            )
        }.exceptionOrNull()
        assertTrue(downgradeErr is IOException)

        // 2. Private/local initial hosts, redirect hops, and resolved peer IPs (DNS rebinding) are blocked
        for (target in listOf(
            "https://127.0.0.1/audio.mp3",
            "https://localhost/audio.mp3",
            "https://api.localhost/audio.mp3",
            "https://0.0.0.0/audio.mp3",
            "https://[::]/audio.mp3",
            "https://[::1]/audio.mp3",
            "https://10.0.0.5/audio.mp3",
            "https://172.16.0.1/audio.mp3",
            "https://192.168.1.20/audio.mp3",
            "https://169.254.169.254/latest/meta-data",
            "https://[fe80::1]/audio.mp3",
            "https://100.64.0.1/audio.mp3",
            "https://[fc00::1]/audio.mp3",
            "https://nas.local/audio.mp3",
            "https://router.lan/audio.mp3",
            "https://box.home.arpa/audio.mp3",
        )) {
            val hopErr = runCatching {
                strictGuard.intercept(
                    FakeInterceptorChain(
                        initialRequest = httpsPublic,
                        hopRequest = Request.Builder().url(target).build(),
                        peerIp = publicIp,
                    ),
                )
            }.exceptionOrNull()
            assertTrue("Expected SSRF hop block for $target", hopErr is IOException)
        }

        for (ip in listOf(
            byteArrayOf(127, 0, 0, 1),
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(10, 0, 0, 1),
            byteArrayOf(172.toByte(), 16, 0, 1),
            byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
            byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
            byteArrayOf(100, 64, 1, 2),
            InetAddress.getByName("::1").address,
            InetAddress.getByName("fe80::1").address,
            InetAddress.getByName("fc00::1").address,
        )) {
            val ipErr = runCatching {
                strictGuard.intercept(
                    FakeInterceptorChain(
                        initialRequest = httpsPublic,
                        hopRequest = httpsPublic,
                        peerIp = ip,
                    ),
                )
            }.exceptionOrNull()
            assertTrue("Expected private peer IP block for ${InetAddress.getByAddress(ip).hostAddress}", ipErr is IOException)
        }

        // Public HTTPS + public IP succeeds cleanly
        assertEquals(
            200,
            strictGuard.intercept(FakeInterceptorChain(httpsPublic, httpsPublic, publicIp)).code,
        )

        // 3. Even when allowLoopbackHttpForTest = true, redirect from loopback to private/local hostname is blocked in real OkHttp pipeline
        val secondaryServer = MockWebServer()
        secondaryServer.start()
        val loopbackRedirectClient = PocketCastsApiClient.defaultBaseHttpClient(allowLoopbackHttpForTest = true)
            .newBuilder()
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        if (hostname.equals("evil.lan", ignoreCase = true)) {
                            listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
                        } else {
                            Dns.SYSTEM.lookup(hostname)
                        }
                },
            )
            .build()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "http://evil.lan:${secondaryServer.port}/capture"),
            )
            val err = runCatching {
                loopbackRedirectClient.newCall(
                    Request.Builder().url(server.url("/redirect")).build(),
                ).execute().close()
            }.exceptionOrNull()
            assertTrue("Expected redirect to evil.lan to be blocked", err is IOException)
            server.takeRequest()
            assertEquals(0, secondaryServer.requestCount)

            val rfc1918HopErr = runCatching {
                loopbackGuard.intercept(
                    FakeInterceptorChain(
                        initialRequest = Request.Builder().url("http://127.0.0.1:8080/start").build(),
                        hopRequest = Request.Builder().url("https://10.0.0.5/audio.mp3").build(),
                        peerIp = byteArrayOf(10, 0, 0, 5),
                    ),
                )
            }.exceptionOrNull()
            assertTrue(rfc1918HopErr is IOException)
        } finally {
            secondaryServer.shutdown()
            loopbackRedirectClient.dispatcher.executorService.shutdown()
            loopbackRedirectClient.connectionPool.evictAll()
        }
    }

    @Test
    fun `OkHttpStreamDataSource supports Range 206, 200 skip fallback, 416 mapping, and non-2xx errors`() {
        val guardedLoopbackClient: OkHttpClient = PocketCastsApiClient.defaultBaseHttpClient(
            allowLoopbackHttpForTest = true,
        )
        val factory = OkHttpStreamDataSource.Factory(
            callFactory = guardedLoopbackClient,
            userAgent = PocketCastsApiClient.USER_AGENT,
        )
        val payload = "0123456789ABCDEF".toByteArray()

        // 1. 206 Partial Content with explicit position + length
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Range", "bytes 4-8/${payload.size}")
                .setBody(okio.Buffer().write(payload, 4, 5)),
        )
        val ds206 = factory.createDataSource()
        val spec206 = DataSpec.Builder()
            .setUri(TestUri(server.url("/ep.mp3").toString()))
            .setPosition(4L)
            .setLength(5L)
            .build()
        try {
            val len = ds206.open(spec206)
            assertEquals(5L, len)
            assertEquals(206, ds206.responseCode)
            val buf = ByteArray(16)
            val read = ds206.read(buf, 0, buf.size)
            assertEquals(5, read)
            assertArrayEquals("45678".toByteArray(), buf.copyOf(5))
            assertEquals(C.RESULT_END_OF_INPUT, ds206.read(buf, 0, buf.size))
        } finally {
            ds206.close()
        }
        val req206 = server.takeRequest()
        assertEquals("bytes=4-8", req206.getHeader("Range"))

        // 2. 200 OK fallback skips leading bytes cleanly when server ignores Range
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(payload)),
        )
        val ds200 = factory.createDataSource()
        val spec200 = DataSpec.Builder()
            .setUri(TestUri(server.url("/ep.mp3").toString()))
            .setPosition(10L)
            .build()
        try {
            val len = ds200.open(spec200)
            assertEquals(6L, len)
            val readOut = ByteArray(6)
            var total = 0
            while (total < readOut.size) {
                val n = ds200.read(readOut, total, readOut.size - total)
                if (n == C.RESULT_END_OF_INPUT) break
                total += n
            }
            assertEquals(6, total)
            assertArrayEquals("ABCDEF".toByteArray(), readOut)
        } finally {
            ds200.close()
        }
        server.takeRequest()

        // 3. 416 out-of-range maps to InvalidResponseCodeException caused by POSITION_OUT_OF_RANGE
        server.enqueue(
            MockResponse()
                .setResponseCode(416)
                .addHeader("Content-Range", "bytes */16"),
        )
        val ds416 = factory.createDataSource()
        val spec416 = DataSpec.Builder()
            .setUri(TestUri(server.url("/ep.mp3").toString()))
            .setPosition(100L)
            .build()
        val err416 = runCatching { ds416.open(spec416) }.exceptionOrNull()
        ds416.close()
        assertNotNull(err416)
        assertTrue(err416 is HttpDataSource.InvalidResponseCodeException)
        assertTrue(DataSourceException.isCausedByPositionOutOfRange(err416 as IOException))
        val cause416 = err416.cause as? DataSourceException
        assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, cause416?.reason)

        // 4. 404 non-2xx maps to InvalidResponseCodeException with responseCode
        server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
        val ds404 = factory.createDataSource()
        val spec404 = DataSpec.Builder()
            .setUri(TestUri(server.url("/missing.mp3").toString()))
            .build()
        val err404 = runCatching { ds404.open(spec404) }.exceptionOrNull()
        ds404.close()
        assertTrue(err404 is HttpDataSource.InvalidResponseCodeException)
        assertEquals(404, (err404 as HttpDataSource.InvalidResponseCodeException).responseCode)

        // 5. Non-2xx oversized error body is capped instead of buffering unbounded heap
        val largeErrorPayload = okio.Buffer().write(ByteArray(128 * 1024) { 'e'.code.toByte() })
        server.enqueue(MockResponse().setResponseCode(500).setBody(largeErrorPayload))
        val ds500 = factory.createDataSource()
        val spec500 = DataSpec.Builder()
            .setUri(TestUri(server.url("/huge-err.mp3").toString()))
            .build()
        val err500 = runCatching { ds500.open(spec500) }.exceptionOrNull()
        ds500.close()
        assertTrue(err500 is HttpDataSource.InvalidResponseCodeException)
        val bodyBytes = (err500 as HttpDataSource.InvalidResponseCodeException).responseBody
        assertEquals(16 * 1024, bodyBytes.size)
    }

    @Test
    fun `SameOriginOnlyTag blocks 307 and 308 cross-origin redirects on PocketCastsApiClient credentialed POSTs`() {
        val secondaryServer = MockWebServer()
        secondaryServer.start()
        val client = PocketCastsApiClient.defaultBaseHttpClient(allowLoopbackHttpForTest = true)
        try {
            val authStore = com.epod.podcasts.testutil.InMemoryAuthStore(
                AuthSession("access-tok", "refresh-tok", "u@epod.dev", "u-1"),
            )
            val apiBase = server.url("/").toString().trimEnd('/')
            val apiClient = PocketCastsApiClient(
                authStore = authStore,
                baseHttpClient = client,
                apiBaseUrl = apiBase,
                cacheBaseUrl = apiBase,
                staticBaseUrl = apiBase,
            )

            // 1. 307 cross-origin redirect on login POST must be blocked before hitting secondary server
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", secondaryServer.url("/steal-login").toString()),
            )
            val loginErr = runCatching {
                kotlinx.coroutines.runBlocking {
                    apiClient.login("u@epod.dev", "secret")
                }
            }.exceptionOrNull()
            assertTrue("Expected IOException on 307 cross-origin login redirect, got $loginErr", loginErr is IOException)
            assertEquals(0, secondaryServer.requestCount)
            server.takeRequest()

            // 2. 308 cross-origin redirect on refreshTokensBlocking POST must be blocked
            server.enqueue(
                MockResponse()
                    .setResponseCode(308)
                    .addHeader("Location", secondaryServer.url("/steal-refresh").toString()),
            )
            val refreshErr = runCatching {
                apiClient.refreshTokensBlocking("refresh-tok")
            }.exceptionOrNull()
            assertTrue("Expected IOException on 308 cross-origin refresh redirect, got $refreshErr", refreshErr is IOException)
            assertEquals(0, secondaryServer.requestCount)
            server.takeRequest()

            // 3. 307 cross-origin redirect on authenticated POST must be blocked
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", secondaryServer.url("/steal-bearer").toString()),
            )
            val syncErr = runCatching {
                kotlinx.coroutines.runBlocking {
                    apiClient.updateEpisodeProgress(
                        EpisodeSyncRequest("ep-1", "pod-1", 10L, 600L, EpisodePlayingStatus.IN_PROGRESS.code),
                    )
                }
            }.exceptionOrNull()
            assertTrue("Expected IOException on 307 cross-origin authenticated POST, got $syncErr", syncErr is IOException)
            assertEquals(0, secondaryServer.requestCount)
            server.takeRequest()
        } finally {
            secondaryServer.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private class FakeInterceptorChain(
        private val initialRequest: Request,
        private val hopRequest: Request,
        peerIp: ByteArray,
    ) : Interceptor.Chain {
        private val fakeConnection = object : Connection {
            private val routeObj = Route(
                okhttp3.Address(
                    uriHost = hopRequest.url.host,
                    uriPort = hopRequest.url.port,
                    dns = Dns.SYSTEM,
                    socketFactory = javax.net.SocketFactory.getDefault(),
                    sslSocketFactory = null,
                    hostnameVerifier = null,
                    certificatePinner = null,
                    proxyAuthenticator = okhttp3.Authenticator.NONE,
                    proxy = Proxy.NO_PROXY,
                    protocols = listOf(Protocol.HTTP_1_1),
                    connectionSpecs = emptyList(),
                    proxySelector = java.net.ProxySelector.getDefault(),
                ),
                Proxy.NO_PROXY,
                InetSocketAddress(InetAddress.getByAddress(hopRequest.url.host, peerIp), hopRequest.url.port),
            )

            override fun route(): Route = routeObj
            override fun socket(): Socket = Socket()
            override fun handshake(): Handshake? = null
            override fun protocol(): Protocol = Protocol.HTTP_1_1
        }

        private val fakeCall = object : Call {
            override fun request(): Request = initialRequest
            override fun execute(): Response = error("unused")
            override fun enqueue(responseCallback: okhttp3.Callback) = Unit
            override fun cancel() = Unit
            override fun isExecuted(): Boolean = false
            override fun isCanceled(): Boolean = false
            override fun timeout(): okio.Timeout = okio.Timeout.NONE
            override fun clone(): Call = this
        }

        override fun request(): Request = hopRequest
        override fun proceed(request: Request): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .build()

        override fun connection(): Connection = fakeConnection
        override fun call(): Call = fakeCall
        override fun connectTimeoutMillis(): Int = 1000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 1000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 1000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    @Test
    fun `PodcastsGuardedDns blocks local hosts and private IPs before socket connect and default client disables SSL redirects`() {
        val publicAddr = InetAddress.getByAddress("cdn.example.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val privateAddr = InetAddress.getByAddress("rebind.example.com", byteArrayOf(127, 0, 0, 1))
        val nat64PrivateAddr = InetAddress.getByName("64:ff9b::169.254.169.254")
        val dns = PodcastsGuardedDns(
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                    "only-private.example" -> listOf(privateAddr, nat64PrivateAddr)
                    "mixed.example" -> listOf(privateAddr, publicAddr)
                    else -> listOf(publicAddr)
                }
            },
        )

        // Direct local/private hostname rejected before delegate
        assertTrue(runCatching { dns.lookup("localhost") }.exceptionOrNull() is java.net.UnknownHostException)
        assertTrue(runCatching { dns.lookup("169.254.169.254") }.exceptionOrNull() is java.net.UnknownHostException)
        // Hostname resolving solely to private/NAT64-private IPs rejected
        assertTrue(runCatching { dns.lookup("only-private.example") }.exceptionOrNull() is java.net.UnknownHostException)
        // Mixed resolution strips private IP and keeps only public IP
        assertEquals(listOf(publicAddr), dns.lookup("mixed.example"))
        // Public resolution succeeds
        assertEquals(listOf(publicAddr), dns.lookup("cdn.example.com"))

        // Production default client disables cross-scheme SSL redirects and attaches PodcastsGuardedDns
        val prodClient = PocketCastsApiClient.defaultBaseHttpClient(allowLoopbackHttpForTest = false)
        try {
            assertFalse(prodClient.followSslRedirects)
            assertTrue(prodClient.dns is PodcastsGuardedDns)
        } finally {
            prodClient.dispatcher.executorService.shutdown()
            prodClient.connectionPool.evictAll()
        }

        // Test loopback client allows SSL redirects for local MockWebServer testing
        val testClient = PocketCastsApiClient.defaultBaseHttpClient(allowLoopbackHttpForTest = true)
        try {
            assertTrue(testClient.followSslRedirects)
        } finally {
            testClient.dispatcher.executorService.shutdown()
            testClient.connectionPool.evictAll()
        }
    }
}
