package com.epod.reader.backends.api

import com.epod.common.isAllowedLocalCleartextHost
import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isLocalOrPrivateInetAddress
import com.epod.common.isLoopbackHost
import com.epod.reader.backends.common.isSameOriginAs
import java.io.IOException
import java.net.InetSocketAddress
import okhttp3.Interceptor
import okhttp3.Response

internal data class LocalOriginAuthProbeTag(
    val scheme: String,
    val host: String,
    val port: Int,
)

data class AuthorizedLocalOriginTag(
    val scheme: String,
    val host: String,
    val port: Int,
)

data class SameOriginOnlyTag(
    val scheme: String,
    val host: String,
    val port: Int,
)

/**
 * Runtime network-level transport and SSRF guard. Must be registered via `.addNetworkInterceptor(...)`
 * so every hop (including redirects) is validated against the initial request URL, hop URL, and
 * resolved peer socket address.
 */
class StrictTransportGuardInterceptor(
    private val isLocalCleartextOriginAllowed: (scheme: String, host: String, port: Int) -> Boolean,
    private val allowLoopbackHttpForTest: Boolean = false,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val initialRequest = chain.call().request()
        val initialUrl = initialRequest.url
        val hopUrl = chain.request().url
        val socketAddress = chain.connection()?.socket()?.remoteSocketAddress
            ?: chain.connection()?.route()?.socketAddress
        val peerAddress = (socketAddress as? InetSocketAddress)?.address

        // 1. Unconditionally block https -> http downgrade redirects.
        if (initialUrl.isHttps && !hopUrl.isHttps) {
            throw IOException(
                "Blocked HTTPS to HTTP downgrade redirect: ${initialUrl.host} -> ${hopUrl.host}",
            )
        }

        // 1b. Pre-flight same-origin guard for credentialed requests (prevents 307/308 POST body/token leaks).
        val sameOriginTag = initialRequest.tag(SameOriginOnlyTag::class.java)
        if (sameOriginTag != null) {
            val matchesOrigin = sameOriginTag.scheme.equals(hopUrl.scheme, ignoreCase = true) &&
                sameOriginTag.host.equals(hopUrl.host, ignoreCase = true) &&
                sameOriginTag.port == hopUrl.port
            if (!matchesOrigin) {
                throw IOException(
                    "Blocked off-origin redirect for credentialed request: " +
                        "${sameOriginTag.scheme}://${sameOriginTag.host}:${sameOriginTag.port} -> " +
                        "${hopUrl.scheme}://${hopUrl.host}:${hopUrl.port}",
                )
            }
        }

        val isAllowedTestLoopback = allowLoopbackHttpForTest &&
            peerAddress?.isLoopbackAddress == true &&
            isLoopbackHost(initialUrl.host) &&
            isLoopbackHost(hopUrl.host)

        val probeTag = initialRequest.tag(LocalOriginAuthProbeTag::class.java)
        fun matchesProbeTag(scheme: String): Boolean =
            probeTag != null &&
                probeTag.scheme.equals(scheme, ignoreCase = true) &&
                probeTag.host.equals(hopUrl.host, ignoreCase = true) &&
                probeTag.port == hopUrl.port

        val authorizedLocalTag = initialRequest.tag(AuthorizedLocalOriginTag::class.java)
        fun matchesAuthorizedLocalTag(scheme: String): Boolean =
            authorizedLocalTag != null &&
                authorizedLocalTag.scheme.equals(scheme, ignoreCase = true) &&
                authorizedLocalTag.host.equals(hopUrl.host, ignoreCase = true) &&
                authorizedLocalTag.port == hopUrl.port

        // 2. Guard cleartext HTTP hops AND any http:// -> https:// redirect pivots.
        if (!initialUrl.isHttps || !hopUrl.isHttps) {
            if (!isAllowedTestLoopback) {
                if (!initialUrl.scheme.equals("http", ignoreCase = true) ||
                    !hopUrl.scheme.equals("http", ignoreCase = true)
                ) {
                    throw IOException(
                        "Blocked cross-scheme or cleartext redirect: ${initialUrl.scheme}://${initialUrl.host} -> ${hopUrl.scheme}://${hopUrl.host}",
                    )
                }
                if (!isAllowedLocalCleartextHost(initialUrl.host) ||
                    !isAllowedLocalCleartextHost(hopUrl.host)
                ) {
                    throw IOException(
                        "Blocked cleartext HTTP request to non-local host: ${hopUrl.host}",
                    )
                }
                if (!initialUrl.isSameOriginAs(hopUrl)) {
                    throw IOException(
                        "Blocked cleartext HTTP cross-origin redirect: " +
                            "${initialUrl.host}:${initialUrl.port} -> ${hopUrl.host}:${hopUrl.port}",
                    )
                }
                val isRegisteredOrigin = isLocalCleartextOriginAllowed("http", hopUrl.host, hopUrl.port)
                val isAuthorizedLocal = (isRegisteredOrigin && matchesAuthorizedLocalTag("http")) ||
                    matchesProbeTag("http")
                if (!isAuthorizedLocal) {
                    throw IOException(
                        "Blocked unauthorized cleartext HTTP origin: http://${hopUrl.host}:${hopUrl.port}",
                    )
                }
                if (peerAddress == null ||
                    peerAddress.isAnyLocalAddress ||
                    !isLocalOrPrivateInetAddress(peerAddress)
                ) {
                    throw IOException(
                        "Blocked cleartext local host resolving to non-local address: ${hopUrl.host}",
                    )
                }
            }
            return chain.proceed(chain.request())
        }

        // 3. SSRF / DNS-rebinding / untrusted local-HTTPS defense for HTTPS requests and redirects.
        if (!isAllowedTestLoopback && peerAddress == null) {
            throw IOException(
                "Blocked HTTPS request with unresolved peer address: ${hopUrl.host}",
            )
        }
        val touchesLocalOrPrivate = isLocalOrPrivateHost(initialUrl.host) ||
            isLocalOrPrivateHost(hopUrl.host) ||
            (peerAddress != null && isLocalOrPrivateInetAddress(peerAddress))
        if (touchesLocalOrPrivate && !isAllowedTestLoopback) {
            if (!isLocalOrPrivateHost(initialUrl.host)) {
                throw IOException(
                    "Blocked public HTTPS request targeting local/private host or IP: ${initialUrl.host} -> ${hopUrl.host}",
                )
            }
            if (!initialUrl.isSameOriginAs(hopUrl)) {
                throw IOException(
                    "Blocked local HTTPS cross-origin redirect: " +
                        "${initialUrl.host}:${initialUrl.port} -> ${hopUrl.host}:${hopUrl.port}",
                )
            }
            val isRegisteredOrigin = isLocalCleartextOriginAllowed("https", hopUrl.host, hopUrl.port)
            val isAuthorizedLocal = (isRegisteredOrigin && matchesAuthorizedLocalTag("https")) ||
                matchesProbeTag("https")
            if (!isAuthorizedLocal) {
                throw IOException(
                    "Blocked unauthorized local HTTPS origin: https://${hopUrl.host}:${hopUrl.port}",
                )
            }
            val resolvedPeer = peerAddress!!
            if (resolvedPeer.isAnyLocalAddress ||
                !isLocalOrPrivateInetAddress(resolvedPeer)
            ) {
                throw IOException(
                    "Blocked local HTTPS host resolving to non-local address: ${hopUrl.host}",
                )
            }
        }

        return chain.proceed(chain.request())
    }
}
