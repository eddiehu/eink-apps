package com.epod.common

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor

/**
 * Pre-connect DNS guard that blocks local/private hostnames and strips/rejects resolved local or
 * private IPs before any TCP socket connection is attempted.
 *
 * Intended ONLY for strict public-HTTPS clients (e.g. Podcasts). Never attach to clients that
 * intentionally support authorized local/LAN origins (e.g. Reader GReader).
 */
class PublicOnlyGuardedDns(
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (isLocalOrPrivateHost(hostname, failClosedOnBlank = true)) {
            throw UnknownHostException("Blocked local or private host: $hostname")
        }
        val resolved = delegate.lookup(hostname)
        val allowed = resolved.filterNot { isLocalOrPrivateInetAddress(it) }
        if (allowed.isEmpty()) {
            throw UnknownHostException("Blocked local or private IP resolution for host: $hostname")
        }
        return allowed
    }
}

/**
 * Extracts the resolved remote peer [InetAddress] from an OkHttp network interceptor [chain],
 * preferring the live socket's remote address and falling back to the route's socket address.
 */
fun extractPeerInetAddress(chain: Interceptor.Chain): InetAddress? {
    val socketAddress = chain.connection()?.socket()?.remoteSocketAddress
        ?: chain.connection()?.route()?.socketAddress
    return (socketAddress as? InetSocketAddress)?.address
}

/**
 * Returns true only when test loopback mode is enabled AND the resolved peer address, initial
 * request host, and current hop host are all loopback.
 */
fun isAllowedTestLoopback(
    allowLoopbackHttpForTest: Boolean,
    peerAddress: InetAddress?,
    initialHost: String,
    hopHost: String,
): Boolean = allowLoopbackHttpForTest &&
    peerAddress?.isLoopbackAddress == true &&
    isLoopbackHost(initialHost) &&
    isLoopbackHost(hopHost)

/**
 * Compares an explicit origin tuple (`scheme`, `host`, `port`) against an OkHttp [HttpUrl]
 * using case-insensitive scheme/host matching and exact port matching.
 */
fun isSameOrigin(
    scheme: String,
    host: String,
    port: Int,
    other: HttpUrl,
): Boolean = scheme.equals(other.scheme, ignoreCase = true) &&
    host.equals(other.host, ignoreCase = true) &&
    port == other.port

/**
 * Compares two OkHttp [HttpUrl] origins using case-insensitive scheme/host matching and exact port.
 */
fun HttpUrl.isSameOriginAs(other: HttpUrl): Boolean =
    isSameOrigin(scheme, host, port, other)
