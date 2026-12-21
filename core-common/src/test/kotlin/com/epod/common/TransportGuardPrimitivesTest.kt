package com.epod.common

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.Address
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.Handshake
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportGuardPrimitivesTest {

    @Test
    fun `PublicOnlyGuardedDns blocks blank local and private hostnames before calling delegate`() {
        var delegateCalls = 0
        val dns = PublicOnlyGuardedDns(
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    delegateCalls++
                    return listOf(publicAddr("93.184.216.34"))
                }
            },
        )

        val blockedHosts = listOf("", "   ", "localhost", "api.localhost", "nas.local", "127.0.0.1", "169.254.169.254", "[::1]")
        for (host in blockedHosts) {
            val err = runCatching { dns.lookup(host) }.exceptionOrNull()
            assertTrue("Expected UnknownHostException for '$host', got $err", err is UnknownHostException)
        }
        assertEquals("Delegate must not be invoked for blocked hostnames", 0, delegateCalls)
    }

    @Test
    fun `PublicOnlyGuardedDns filters mixed IPs rejects all-private and passes public IPs`() {
        val publicIp1 = publicAddr("93.184.216.34")
        val publicIp2 = publicAddr("1.1.1.1")
        val loopbackIp = InetAddress.getByAddress("rebind.example", byteArrayOf(127, 0, 0, 1))
        val privateIp = InetAddress.getByAddress("rebind.example", byteArrayOf(10, 0, 0, 1))
        val linkLocalIp = InetAddress.getByAddress("rebind.example", byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()))

        val dns = PublicOnlyGuardedDns(
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                    "mixed.example" -> listOf(loopbackIp, publicIp1, privateIp, publicIp2)
                    "all-private.example" -> listOf(loopbackIp, privateIp, linkLocalIp)
                    "empty.example" -> emptyList()
                    else -> listOf(publicIp1)
                }
            },
        )

        assertEquals(listOf(publicIp1, publicIp2), dns.lookup("mixed.example"))
        assertEquals(listOf(publicIp1), dns.lookup("cdn.example.com"))
        assertTrue(runCatching { dns.lookup("all-private.example") }.exceptionOrNull() is UnknownHostException)
        assertTrue(runCatching { dns.lookup("empty.example") }.exceptionOrNull() is UnknownHostException)
    }

    @Test
    fun `extractPeerInetAddress prefers socket address falls back to route and handles null or non-Inet`() {
        val socketIp = publicAddr("93.184.216.34")
        val routeIp = publicAddr("1.1.1.1")

        val chainWithBoth = fakeChain(
            connection = fakeConnection(
                socketRemoteAddress = InetSocketAddress(socketIp, 443),
                routeSocketAddress = InetSocketAddress(routeIp, 443),
            ),
        )
        assertEquals(socketIp, extractPeerInetAddress(chainWithBoth))

        val chainRouteFallback = fakeChain(
            connection = fakeConnection(
                socketRemoteAddress = null,
                routeSocketAddress = InetSocketAddress(routeIp, 443),
            ),
        )
        assertEquals(routeIp, extractPeerInetAddress(chainRouteFallback))

        val chainNullConnection = fakeChain(connection = null)
        assertNull(extractPeerInetAddress(chainNullConnection))

        val customSocketAddress = object : SocketAddress() {}
        val chainNonInetSocket = fakeChain(
            connection = fakeConnection(
                socketRemoteAddress = customSocketAddress,
                routeSocketAddress = InetSocketAddress(routeIp, 443),
            ),
        )
        assertNull(extractPeerInetAddress(chainNonInetSocket))
    }

    @Test
    fun `isAllowedTestLoopback requires flag and loopback peer initialHost and hopHost`() {
        val loopbackV4 = InetAddress.getByName("127.0.0.1")
        val loopbackV6 = InetAddress.getByName("::1")
        val privateLan = InetAddress.getByName("192.168.1.10")
        val publicIp = publicAddr("93.184.216.34")

        assertTrue(isAllowedTestLoopback(true, loopbackV4, "localhost", "127.0.0.1"))
        assertTrue(isAllowedTestLoopback(true, loopbackV6, "::1", "api.localhost"))

        // Negative cases for every single condition
        assertFalse(isAllowedTestLoopback(false, loopbackV4, "localhost", "127.0.0.1"))
        assertFalse(isAllowedTestLoopback(true, null, "localhost", "127.0.0.1"))
        assertFalse(isAllowedTestLoopback(true, privateLan, "localhost", "127.0.0.1"))
        assertFalse(isAllowedTestLoopback(true, publicIp, "localhost", "127.0.0.1"))
        assertFalse(isAllowedTestLoopback(true, loopbackV4, "example.com", "127.0.0.1"))
        assertFalse(isAllowedTestLoopback(true, loopbackV4, "192.168.1.10", "127.0.0.1"))
        assertFalse(isAllowedTestLoopback(true, loopbackV4, "localhost", "example.com"))
        assertFalse(isAllowedTestLoopback(true, loopbackV4, "localhost", "192.168.1.10"))
    }

    @Test
    fun `isSameOrigin and isSameOriginAs check scheme host case-insensitively and exact port`() {
        val baseHttps = "https://example.com/path/one".toHttpUrl()
        val explicitHttpsPort = "https://EXAMPLE.COM:443/other?q=1".toHttpUrl()
        val customHttpsPort = "https://example.com:8443/path".toHttpUrl()
        val baseHttp = "http://example.com/path".toHttpUrl()
        val explicitHttpPort = "http://Example.Com:80/other".toHttpUrl()
        val subdomain = "https://api.example.com/path".toHttpUrl()

        assertTrue(isSameOrigin("HTTPS", "Example.COM", 443, baseHttps))
        assertTrue(baseHttps.isSameOriginAs(explicitHttpsPort))
        assertTrue(baseHttp.isSameOriginAs(explicitHttpPort))

        assertFalse(isSameOrigin("http", "example.com", 443, baseHttps))
        assertFalse(isSameOrigin("https", "example.com", 8443, baseHttps))
        assertFalse(isSameOrigin("https", "api.example.com", 443, baseHttps))
        assertFalse(baseHttps.isSameOriginAs(customHttpsPort))
        assertFalse(baseHttps.isSameOriginAs(baseHttp))
        assertFalse(baseHttps.isSameOriginAs(subdomain))
    }

    private fun publicAddr(ip: String): InetAddress = InetAddress.getByName(ip)

    private fun fakeConnection(
        socketRemoteAddress: SocketAddress?,
        routeSocketAddress: InetSocketAddress,
    ): Connection = object : Connection {
        private val routeObj = Route(
            Address(
                uriHost = "example.com",
                uriPort = 443,
                dns = Dns.SYSTEM,
                socketFactory = SocketFactory.getDefault(),
                sslSocketFactory = null,
                hostnameVerifier = null,
                certificatePinner = null,
                proxyAuthenticator = Authenticator.NONE,
                proxy = Proxy.NO_PROXY,
                protocols = listOf(Protocol.HTTP_1_1),
                connectionSpecs = emptyList(),
                proxySelector = ProxySelector.getDefault(),
            ),
            Proxy.NO_PROXY,
            routeSocketAddress,
        )

        private val fakeSocket = object : Socket() {
            override fun getRemoteSocketAddress(): SocketAddress? = socketRemoteAddress
        }

        override fun route(): Route = routeObj
        override fun socket(): Socket = fakeSocket
        override fun handshake(): Handshake? = null
        override fun protocol(): Protocol = Protocol.HTTP_1_1
    }

    private fun fakeChain(connection: Connection?): Interceptor.Chain {
        val req = Request.Builder().url("https://example.com/test").build()
        val fakeCall = object : Call {
            override fun request(): Request = req
            override fun execute(): Response = error("unused")
            override fun enqueue(responseCallback: Callback) = Unit
            override fun cancel() = Unit
            override fun isExecuted(): Boolean = false
            override fun isCanceled(): Boolean = false
            override fun timeout(): Timeout = Timeout.NONE
            override fun clone(): Call = this
        }
        return object : Interceptor.Chain {
            override fun request(): Request = req
            override fun proceed(request: Request): Response = error("unused")
            override fun connection(): Connection? = connection
            override fun call(): Call = fakeCall
            override fun connectTimeoutMillis(): Int = 1000
            override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
            override fun readTimeoutMillis(): Int = 1000
            override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
            override fun writeTimeoutMillis(): Int = 1000
            override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        }
    }
}
