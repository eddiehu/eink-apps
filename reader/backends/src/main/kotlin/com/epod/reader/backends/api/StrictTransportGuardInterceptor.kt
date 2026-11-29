package com.epod.reader.backends.api

import com.epod.reader.backends.common.isAllowedLocalCleartextHost
import com.epod.reader.backends.common.isLocalOrPrivateHost
import com.epod.reader.backends.common.isLocalOrPrivateInetAddress
import com.epod.reader.backends.common.isLoopbackHost
import java.io.IOException
import java.net.InetSocketAddress
import okhttp3.Interceptor
import okhttp3.Response

internal data class LocalCleartextAuthProbeTag(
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
        val peerAddress = (chain.connection()?.route()?.socketAddress as? InetSocketAddress)?.address

        // 1. Unconditionally block https -> http downgrade redirects.
        if (initialUrl.isHttps && !hopUrl.isHttps) {
            throw IOException(
                "Blocked HTTPS to HTTP downgrade redirect: ${initialUrl.host} -> ${hopUrl.host}",
            )
        }

        // 2. Guard cleartext HTTP hops.
        if (!hopUrl.isHttps) {
            val allowedTestLoopback = allowLoopbackHttpForTest &&
                peerAddress?.isLoopbackAddress == true &&
                isLoopbackHost(initialUrl.host) &&
                isLoopbackHost(hopUrl.host)
            if (!allowedTestLoopback) {
                if (!initialUrl.scheme.equals("http", ignoreCase = true) ||
                    !hopUrl.scheme.equals("http", ignoreCase = true)
                ) {
                    throw IOException("Blocked non-HTTPS cleartext hop: ${hopUrl.scheme}://${hopUrl.host}")
                }
                if (!isAllowedLocalCleartextHost(initialUrl.host) ||
                    !isAllowedLocalCleartextHost(hopUrl.host)
                ) {
                    throw IOException(
                        "Blocked cleartext HTTP request to non-local host: ${hopUrl.host}",
                    )
                }
                if (!initialUrl.host.equals(hopUrl.host, ignoreCase = true) ||
                    initialUrl.port != hopUrl.port
                ) {
                    throw IOException(
                        "Blocked cleartext HTTP cross-origin redirect: " +
                            "${initialUrl.host}:${initialUrl.port} -> ${hopUrl.host}:${hopUrl.port}",
                    )
                }
                val probeTag = initialRequest.tag(LocalCleartextAuthProbeTag::class.java)
                val matchesProbeTag = probeTag != null &&
                    probeTag.scheme.equals("http", ignoreCase = true) &&
                    probeTag.host.equals(hopUrl.host, ignoreCase = true) &&
                    probeTag.port == hopUrl.port
                val isRegisteredOrigin = isLocalCleartextOriginAllowed("http", hopUrl.host, hopUrl.port)
                if (!isRegisteredOrigin && !matchesProbeTag) {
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

        // 3. SSRF / DNS-rebinding defense for public initial URLs.
        val isAllowedTestLoopbackHttps = allowLoopbackHttpForTest &&
            isLoopbackHost(initialUrl.host) &&
            peerAddress?.isLoopbackAddress == true
        if (!isAllowedLocalCleartextHost(initialUrl.host) && !isAllowedTestLoopbackHttps) {
            if (isLocalOrPrivateHost(hopUrl.host)) {
                throw IOException(
                    "Blocked redirect from public origin ${initialUrl.host} to private host ${hopUrl.host}",
                )
            }
            if (peerAddress != null && isLocalOrPrivateInetAddress(peerAddress)) {
                throw IOException(
                    "Blocked DNS rebinding/SSRF from public origin ${initialUrl.host} to private IP",
                )
            }
        }

        return chain.proceed(chain.request())
    }
}
