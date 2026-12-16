package com.epod.podcasts.api

import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isLocalOrPrivateInetAddress
import com.epod.common.isLoopbackHost
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Pre-connect DNS guard that blocks local/private hostnames and strips/rejects resolved local or
 * private IPs before any TCP socket connection is attempted.
 */
class PodcastsGuardedDns(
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
 * Marker tag attached to credentialed POST requests (login, token refresh, authenticated API POSTs)
 * so [PodcastsTransportGuardInterceptor] blocks any cross-origin redirect hop (e.g. 307/308).
 */
object SameOriginOnlyTag

/**
 * Network-level HTTPS and SSRF transport guard for Podcasts HTTP traffic (API, downloads, and
 * ExoPlayer audio streaming). Attach via `.addNetworkInterceptor(...)` so every request hop,
 * redirect target, and resolved peer socket address is validated.
 */
class PodcastsTransportGuardInterceptor(
    private val allowLoopbackHttpForTest: Boolean = false,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val initialRequest = chain.call().request()
        val initialUrl = initialRequest.url
        val hopUrl = chain.request().url
        val requireSameOrigin = initialRequest.tag(SameOriginOnlyTag::class.java) != null
        if (requireSameOrigin) {
            val sameOrigin = initialUrl.scheme.equals(hopUrl.scheme, ignoreCase = true) &&
                initialUrl.host.equals(hopUrl.host, ignoreCase = true) &&
                initialUrl.port == hopUrl.port
            if (!sameOrigin) {
                throw IOException(
                    "Blocked cross-origin redirect on credentialed request: " +
                        "${initialUrl.scheme}://${initialUrl.host}:${initialUrl.port} -> " +
                        "${hopUrl.scheme}://${hopUrl.host}:${hopUrl.port}",
                )
            }
        }

        val socketAddress = chain.connection()?.socket()?.remoteSocketAddress
            ?: chain.connection()?.route()?.socketAddress
        val peerAddress = (socketAddress as? InetSocketAddress)?.address

        val isAllowedTestLoopback = allowLoopbackHttpForTest &&
            peerAddress?.isLoopbackAddress == true &&
            isLoopbackHost(initialUrl.host) &&
            isLoopbackHost(hopUrl.host)

        if (!isAllowedTestLoopback) {
            if (!initialUrl.isHttps || !hopUrl.isHttps) {
                throw IOException(
                    "Blocked non-HTTPS request or redirect: " +
                        "${initialUrl.scheme}://${initialUrl.host} -> ${hopUrl.scheme}://${hopUrl.host}",
                )
            }
            if (isLocalOrPrivateHost(initialUrl.host, failClosedOnBlank = true) ||
                isLocalOrPrivateHost(hopUrl.host, failClosedOnBlank = true)
            ) {
                throw IOException(
                    "Blocked request targeting local or private host: ${hopUrl.host}",
                )
            }
            if (peerAddress == null || isLocalOrPrivateInetAddress(peerAddress)) {
                throw IOException(
                    "Blocked request resolved to local or private IP address for host: ${hopUrl.host}",
                )
            }
        }

        return chain.proceed(chain.request())
    }
}
