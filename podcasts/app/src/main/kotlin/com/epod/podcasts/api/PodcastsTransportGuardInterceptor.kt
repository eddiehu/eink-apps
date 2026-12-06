package com.epod.podcasts.api

import java.io.IOException
import java.net.InetSocketAddress
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Network-level HTTPS and SSRF transport guard for Podcasts HTTP traffic (API, downloads, and
 * ExoPlayer audio streaming). Attach via `.addNetworkInterceptor(...)` so every request hop,
 * redirect target, and resolved peer socket address is validated.
 */
class PodcastsTransportGuardInterceptor(
    private val allowLoopbackHttpForTest: Boolean = false,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val initialUrl = chain.call().request().url
        val hopUrl = chain.request().url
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
            if (isLocalOrPrivateHost(initialUrl.host) || isLocalOrPrivateHost(hopUrl.host)) {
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
