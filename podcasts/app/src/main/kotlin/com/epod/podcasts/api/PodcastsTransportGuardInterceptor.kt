package com.epod.podcasts.api

import com.epod.common.PublicOnlyGuardedDns
import com.epod.common.extractPeerInetAddress
import com.epod.common.isAllowedTestLoopback
import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isLocalOrPrivateInetAddress
import com.epod.common.isSameOriginAs
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Pre-connect DNS guard that blocks local/private hostnames and strips/rejects resolved local or
 * private IPs before any TCP socket connection is attempted.
 */
typealias PodcastsGuardedDns = PublicOnlyGuardedDns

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
        if (requireSameOrigin && !initialUrl.isSameOriginAs(hopUrl)) {
            throw IOException(
                "Blocked cross-origin redirect on credentialed request: " +
                    "${initialUrl.scheme}://${initialUrl.host}:${initialUrl.port} -> " +
                    "${hopUrl.scheme}://${hopUrl.host}:${hopUrl.port}",
            )
        }

        val peerAddress = extractPeerInetAddress(chain)

        val isAllowedTestLoopback = isAllowedTestLoopback(
            allowLoopbackHttpForTest = allowLoopbackHttpForTest,
            peerAddress = peerAddress,
            initialHost = initialUrl.host,
            hopHost = hopUrl.host,
        )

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
