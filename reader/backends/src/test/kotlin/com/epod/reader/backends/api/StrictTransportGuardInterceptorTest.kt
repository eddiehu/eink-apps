package com.epod.reader.backends.api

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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StrictTransportGuardInterceptorTest {
    private lateinit var server: MockWebServer
    private lateinit var secondaryServer: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        secondaryServer = MockWebServer()
        server.start()
        secondaryServer.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        secondaryServer.shutdown()
    }

    @Test
    fun `production mode rejects unregistered loopback HTTP but allows registered origin or probe tag`() {
        val allowedOrigins = mutableSetOf<Triple<String, String, Int>>()
        val client = OkHttpClient.Builder()
            .dns(LoopbackDns("freshrss.lan"))
            .addNetworkInterceptor(
                StrictTransportGuardInterceptor(
                    isLocalCleartextOriginAllowed = { s, h, p ->
                        Triple(s.lowercase(), h.lowercase(), p) in allowedOrigins
                    },
                    allowLoopbackHttpForTest = false,
                ),
            )
            .build()
        try {
            // 1. Unregistered http://127.0.0.1 fails in production mode
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val blockedLoopback = runCatching {
                client.newCall(
                    Request.Builder()
                        .url(server.url("/api/greader.php"))
                        .build(),
                ).execute().use { it.code }
            }.exceptionOrNull()
            assertTrue(blockedLoopback is IOException)

            // 2. Unregistered http://freshrss.lan fails without probe tag or stored account
            val blockedLan = runCatching {
                client.newCall(
                    Request.Builder()
                        .url("http://freshrss.lan:${server.port}/api/greader.php")
                        .build(),
                ).execute().use { it.code }
            }.exceptionOrNull()
            assertTrue(blockedLan is IOException)

            // 3. Probe tag permits initial login handshake before account persistence
            val probeUrl = "http://freshrss.lan:${server.port}/accounts/ClientLogin"
            val probeReq = Request.Builder()
                .url(probeUrl)
                .tag(
                    LocalOriginAuthProbeTag::class.java,
                    LocalOriginAuthProbeTag("http", "freshrss.lan", server.port),
                )
                .build()
            val probeCode = client.newCall(probeReq).execute().use { it.code }
            assertEquals(200, probeCode)

            // 4. Registered origin WITHOUT AuthorizedLocalOriginTag is blocked (SSRF caller-tag defense)
            allowedOrigins.add(Triple("http", "freshrss.lan", server.port))
            val untaggedRegisteredErr = runCatching {
                client.newCall(
                    Request.Builder()
                        .url("http://freshrss.lan:${server.port}/reader/api/0/subscription/list")
                        .build(),
                ).execute().use { it.code }
            }.exceptionOrNull()
            assertTrue(untaggedRegisteredErr is IOException)

            // 4b. Registered origin WITH AuthorizedLocalOriginTag succeeds without probe tag
            server.enqueue(MockResponse().setResponseCode(200).setBody("subscribed"))
            val registeredCode = client.newCall(
                Request.Builder()
                    .url("http://freshrss.lan:${server.port}/reader/api/0/subscription/list")
                    .tag(
                        AuthorizedLocalOriginTag::class.java,
                        AuthorizedLocalOriginTag("http", "freshrss.lan", server.port),
                    )
                    .build(),
            ).execute().use { it.code }
            assertEquals(200, registeredCode)

            // 4c. AuthorizedLocalOriginTag on an UNREGISTERED local origin is still blocked
            val taggedUnregisteredErr = runCatching {
                client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:${server.port}/reader/api/0/subscription/list")
                        .tag(
                            AuthorizedLocalOriginTag::class.java,
                            AuthorizedLocalOriginTag("http", "127.0.0.1", server.port),
                        )
                        .build(),
                ).execute().use { it.code }
            }.exceptionOrNull()
            assertTrue(taggedUnregisteredErr is IOException)

            // 5. Cleartext cross-origin redirect to different port/host is blocked even with tag
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "http://freshrss.lan:${secondaryServer.port}/other"),
            )
            val crossOriginErr = runCatching {
                client.newCall(
                    Request.Builder()
                        .url("http://freshrss.lan:${server.port}/start")
                        .tag(
                            AuthorizedLocalOriginTag::class.java,
                            AuthorizedLocalOriginTag("http", "freshrss.lan", server.port),
                        )
                        .build(),
                ).execute().use { it.code }
            }.exceptionOrNull()
            assertTrue(crossOriginErr is IOException)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `allowLoopbackHttpForTest permits MockWebServer loopback HTTP while rejecting non-loopback unregistered HTTP`() {
        val client = OkHttpClient.Builder()
            .dns(LoopbackDns("freshrss.lan"))
            .addNetworkInterceptor(
                StrictTransportGuardInterceptor(
                    isLocalCleartextOriginAllowed = { _, _, _ -> false },
                    allowLoopbackHttpForTest = true,
                ),
            )
            .build()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("test-ok"))
            val okCode = client.newCall(
                Request.Builder().url(server.url("/v2/entries.json")).build(),
            ).execute().use { it.code }
            assertEquals(200, okCode)

            // Non-loopback host (.lan) still requires registered origin or probe tag even with allowLoopbackHttpForTest=true
            val lanErr = runCatching {
                client.newCall(
                    Request.Builder().url("http://freshrss.lan:${server.port}/api").build(),
                ).execute().use { it.code }
            }.exceptionOrNull()
            assertTrue(lanErr is IOException)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `blocks https to http downgrades, public http, DNS rebinding, and public to private SSRF redirects`() {
        val guard = StrictTransportGuardInterceptor(
            isLocalCleartextOriginAllowed = { scheme, host, _ ->
                scheme == "http" && host == "rebound.lan"
            },
            allowLoopbackHttpForTest = false,
        )

        // 1. HTTPS -> HTTP downgrade redirect
        val httpsInitial = Request.Builder().url("https://api.example.com/entry").build()
        val httpHop = Request.Builder().url("http://api.example.com/entry").build()
        val downgradeErr = runCatching {
            guard.intercept(
                FakeInterceptorChain(
                    initialRequest = httpsInitial,
                    hopRequest = httpHop,
                    peerIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
                ),
            )
        }.exceptionOrNull()
        assertTrue(downgradeErr is IOException)

        // 2. Public http:// request blocked
        val publicHttp = Request.Builder().url("http://public-rss.example.com/feed").build()
        val publicHttpErr = runCatching {
            guard.intercept(
                FakeInterceptorChain(
                    initialRequest = publicHttp,
                    hopRequest = publicHttp,
                    peerIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
                ),
            )
        }.exceptionOrNull()
        assertTrue(publicHttpErr is IOException)

        // 3. DNS rebinding: registered .lan host resolving to public IP must be blocked
        val reboundReq = Request.Builder().url("http://rebound.lan:80/api").build()
        val reboundErr = runCatching {
            guard.intercept(
                FakeInterceptorChain(
                    initialRequest = reboundReq,
                    hopRequest = reboundReq,
                    peerIp = byteArrayOf(8, 8, 8, 8),
                ),
            )
        }.exceptionOrNull()
        assertTrue(reboundErr is IOException)

        // 4. SSRF: public HTTPS redirecting to private/local hosts or private resolved peer IPs
        val ssrfTargets = listOf(
            "https://localhost/admin",
            "https://internal.lan/secret",
            "https://nas.home.arpa/status",
            "https://100.64.0.5/tailnet",
            "https://192.168.1.1/router",
            "https://[fc00::1]/ula",
        )
        for (target in ssrfTargets) {
            val ssrfErr = runCatching {
                guard.intercept(
                    FakeInterceptorChain(
                        initialRequest = httpsInitial,
                        hopRequest = Request.Builder().url(target).build(),
                        peerIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
                    ),
                )
            }.exceptionOrNull()
            assertTrue("Expected SSRF block for $target", ssrfErr is IOException)
        }

        // 5. DNS rebinding from public HTTPS hostname resolving directly to CGNAT/RFC1918/loopback IP
        val privateIps = listOf(
            byteArrayOf(127, 0, 0, 1),
            byteArrayOf(10, 0, 0, 1),
            byteArrayOf(172.toByte(), 16, 5, 4),
            byteArrayOf(192.toByte(), 168.toByte(), 0, 10),
            byteArrayOf(100, 64, 1, 2),
        )
        for (ip in privateIps) {
            val dnsRebindErr = runCatching {
                guard.intercept(
                    FakeInterceptorChain(
                        initialRequest = httpsInitial,
                        hopRequest = httpsInitial,
                        peerIp = ip,
                    ),
                )
            }.exceptionOrNull()
            assertTrue("Expected private IP block for ${ip.joinToString(".")}", dnsRebindErr is IOException)
        }

        // 6. Clean public HTTPS to public IP proceeds normally
        val okResp = guard.intercept(
            FakeInterceptorChain(
                initialRequest = httpsInitial,
                hopRequest = httpsInitial,
                peerIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
            ),
        )
        assertEquals(200, okResp.code)
    }

    @Test
    fun `blocks expanded SSRF IPv4-mapped, IPv4-compatible, multicast, benchmarking, octal, short IPv4, localhost aliases, and null peerAddress`() {
        val guard = StrictTransportGuardInterceptor(
            isLocalCleartextOriginAllowed = { _, _, _ -> false },
            allowLoopbackHttpForTest = false,
        )
        val httpsInitial = Request.Builder().url("https://api.example.com/entry").build()
        val publicIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)

        val expandedHostTargets = listOf(
            "https://[::127.0.0.1]/compat-loopback",
            "https://[::ffff:127.0.0.1]/mapped-loopback",
            "https://224.0.0.1/multicast",
            "https://198.18.0.1/benchmark",
            "https://192.0.0.1/ietf",
            "https://127.1/short-ipv4",
            "https://0177.0.0.1/octal-ipv4",
            "https://localhost.localdomain/alias",
            "https://ip6-localhost/alias",
            "https://ip6-loopback/alias",
        )
        for (target in expandedHostTargets) {
            val err = runCatching {
                guard.intercept(
                    FakeInterceptorChain(
                        initialRequest = httpsInitial,
                        hopRequest = Request.Builder().url(target).build(),
                        peerIp = publicIp,
                    ),
                )
            }.exceptionOrNull()
            assertTrue("Expected SSRF block for $target", err is IOException)
        }

        // Null peerAddress on non-test HTTPS must fail closed
        val nullPeerErr = runCatching {
            guard.intercept(
                FakeInterceptorChain(
                    initialRequest = httpsInitial,
                    hopRequest = httpsInitial,
                    peerIp = null,
                ),
            )
        }.exceptionOrNull()
        assertTrue("Expected fail-closed block when peerAddress is null", nullPeerErr is IOException)

        // Expanded private/reserved InetAddress checks (IPv4-compatible ::127.0.0.1, multicast 224.0.0.1, benchmarking 198.18.0.1)
        val blockedResolvedIps = listOf(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1), // ::127.0.0.1
            byteArrayOf(224.toByte(), 0, 0, 1), // multicast
            byteArrayOf(198.toByte(), 18, 0, 1), // benchmarking
            byteArrayOf(192.toByte(), 0, 0, 1), // IETF protocol assignments
        )
        for (ip in blockedResolvedIps) {
            val err = runCatching {
                guard.intercept(
                    FakeInterceptorChain(
                        initialRequest = httpsInitial,
                        hopRequest = httpsInitial,
                        peerIp = ip,
                    ),
                )
            }.exceptionOrNull()
            assertTrue("Expected resolved IP block for ${InetAddress.getByAddress(ip).hostAddress}", err is IOException)
        }
    }

    @Test
    fun `SameOriginOnlyTag blocks cross-origin 307 and 308 redirects before forwarding credentials`() {
        val guard = StrictTransportGuardInterceptor(
            isLocalCleartextOriginAllowed = { _, _, _ -> false },
            allowLoopbackHttpForTest = false,
        )
        val initialReq = Request.Builder()
            .url("https://rss.example.com/accounts/ClientLogin")
            .post(okhttp3.FormBody.Builder().add("Email", "alice").add("Passwd", "secret").build())
            .tag(SameOriginOnlyTag::class.java, SameOriginOnlyTag("https", "rss.example.com", 443))
            .build()
        val evilHop = Request.Builder()
            .url("https://attacker.example/capture")
            .post(okhttp3.FormBody.Builder().add("Email", "alice").add("Passwd", "secret").build())
            .build()
        val chain = FakeInterceptorChain(
            initialRequest = initialReq,
            hopRequest = evilHop,
            peerIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
        )
        val err = runCatching { guard.intercept(chain) }.exceptionOrNull()
        assertTrue(err is IOException)
        assertEquals(0, chain.proceedCalls)
    }

    @Test
    fun `blocks untrusted local HTTPS and http-to-https redirect pivots while permitting registered same-origin local HTTPS`() {
        val allowedOrigins = mutableSetOf<Triple<String, String, Int>>()
        val guard = StrictTransportGuardInterceptor(
            isLocalCleartextOriginAllowed = { s, h, p ->
                Triple(s.lowercase(), h.lowercase(), p) in allowedOrigins
            },
            allowLoopbackHttpForTest = false,
        )

        // (a) Untrusted local/private HTTPS blocked when allowLoopbackHttpForTest=false
        val untrustedLocalHttps = listOf(
            "https://127.0.0.1/secret" to byteArrayOf(127, 0, 0, 1),
            "https://localhost/secret" to byteArrayOf(127, 0, 0, 1),
            "https://192.168.1.1/admin" to byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
            "https://evil.lan/payload" to byteArrayOf(10, 0, 0, 5),
        )
        for ((url, ip) in untrustedLocalHttps) {
            val req = Request.Builder().url(url).build()
            val err = runCatching {
                guard.intercept(FakeInterceptorChain(initialRequest = req, hopRequest = req, peerIp = ip))
            }.exceptionOrNull()
            assertTrue("Expected block for untrusted local HTTPS $url", err is IOException)
        }

        // (b) Configured local HTTPS allowed strictly same-origin with probe tag or registered origin
        val lanIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 50)
        val probeReq = Request.Builder()
            .url("https://freshrss.lan:8443/accounts/ClientLogin")
            .tag(
                LocalOriginAuthProbeTag::class.java,
                LocalOriginAuthProbeTag("https", "freshrss.lan", 8443),
            )
            .build()
        assertEquals(
            200,
            guard.intercept(FakeInterceptorChain(probeReq, probeReq, lanIp)).code,
        )

        allowedOrigins.add(Triple("https", "freshrss.lan", 8443))
        val untaggedRegisteredReq = Request.Builder()
            .url("https://freshrss.lan:8443/reader/api/0/subscription/list")
            .build()
        assertTrue(
            runCatching {
                guard.intercept(FakeInterceptorChain(untaggedRegisteredReq, untaggedRegisteredReq, lanIp))
            }.exceptionOrNull() is IOException,
        )
        val registeredReq = Request.Builder()
            .url("https://freshrss.lan:8443/reader/api/0/subscription/list")
            .tag(
                AuthorizedLocalOriginTag::class.java,
                AuthorizedLocalOriginTag("https", "freshrss.lan", 8443),
            )
            .build()
        assertEquals(
            200,
            guard.intercept(FakeInterceptorChain(registeredReq, registeredReq, lanIp)).code,
        )

        // Cross-origin redirects or DNS rebinding from registered local HTTPS must be blocked
        val crossPublicRedirect = Request.Builder().url("https://attacker.example/steal").build()
        assertTrue(
            runCatching {
                guard.intercept(
                    FakeInterceptorChain(
                        registeredReq,
                        crossPublicRedirect,
                        byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
                    ),
                )
            }.exceptionOrNull() is IOException,
        )
        val crossPortRedirect = Request.Builder().url("https://freshrss.lan:9443/other").build()
        assertTrue(
            runCatching {
                guard.intercept(FakeInterceptorChain(registeredReq, crossPortRedirect, lanIp))
            }.exceptionOrNull() is IOException,
        )
        assertTrue(
            runCatching {
                guard.intercept(FakeInterceptorChain(registeredReq, registeredReq, byteArrayOf(8, 8, 8, 8)))
            }.exceptionOrNull() is IOException,
        )

        // (c) http -> https redirect pivots from registered local HTTP blocked (including 302/307/308)
        allowedOrigins.add(Triple("http", "freshrss.lan", 8080))
        val httpInitial = Request.Builder().url("http://freshrss.lan:8080/accounts/ClientLogin").build()
        val pivotTargets = listOf(
            "https://attacker.example/login" to byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
            "https://192.168.1.1:8443/login" to byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
            "https://freshrss.lan:8080/login" to lanIp,
        )
        for ((target, ip) in pivotTargets) {
            val pivotHop = Request.Builder()
                .url(target)
                .post(okhttp3.FormBody.Builder().add("Email", "a").add("Passwd", "secret").build())
                .build()
            val chain = FakeInterceptorChain(httpInitial, pivotHop, ip)
            val err = runCatching {
                guard.intercept(chain)
            }.exceptionOrNull()
            assertTrue("Expected http -> https pivot block to $target", err is IOException)
            assertEquals(0, chain.proceedCalls)
        }

        // Real OkHttp 307 POST redirect from http://freshrss.lan -> http://127.0.0.1 is aborted before sending POST credentials
        val client = OkHttpClient.Builder()
            .dns(LoopbackDns("freshrss.lan"))
            .addNetworkInterceptor(
                StrictTransportGuardInterceptor(
                    isLocalCleartextOriginAllowed = { s, h, p ->
                        s.equals("http", true) && h.equals("freshrss.lan", true) && p == server.port
                    },
                    allowLoopbackHttpForTest = false,
                ),
            )
            .build()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", "http://127.0.0.1:${secondaryServer.port}/capture"),
            )
            val httpPivotErr = runCatching {
                client.newCall(
                    Request.Builder()
                        .url("http://freshrss.lan:${server.port}/accounts/ClientLogin")
                        .tag(
                            AuthorizedLocalOriginTag::class.java,
                            AuthorizedLocalOriginTag("http", "freshrss.lan", server.port),
                        )
                        .post(okhttp3.FormBody.Builder().add("Email", "a").add("Passwd", "secret").build())
                        .build(),
                ).execute().use { it.code }
            }.exceptionOrNull()
            assertTrue(httpPivotErr is IOException)
            assertEquals(0, secondaryServer.requestCount)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private class LoopbackDns(private val aliasHost: String) : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            if (hostname.equals(aliasHost, ignoreCase = true)) {
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
    }

    private class FakeInterceptorChain(
        private val initialRequest: Request,
        private val hopRequest: Request,
        peerIp: ByteArray?,
    ) : Interceptor.Chain {
        var proceedCalls: Int = 0
            private set
        private val fakeConnection = peerIp?.let { ip ->
            object : Connection {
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
                    InetSocketAddress(InetAddress.getByAddress(hopRequest.url.host, ip), hopRequest.url.port),
                )

                override fun route(): Route = routeObj
                override fun socket(): Socket = Socket()
                override fun handshake(): Handshake? = null
                override fun protocol(): Protocol = Protocol.HTTP_1_1
            }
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
        override fun proceed(request: Request): Response {
            proceedCalls++
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .build()
        }

        override fun connection(): Connection? = fakeConnection
        override fun call(): Call = fakeCall
        override fun connectTimeoutMillis(): Int = 1000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 1000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 1000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
