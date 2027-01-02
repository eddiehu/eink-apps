package com.epod.reader.backends.miniflux

import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.ProviderType
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass

abstract class MinifluxBackendTestBase {
    @Before
    fun setUp() {
        server.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
    }

    companion object {
        @JvmStatic
        protected lateinit var server: MockWebServer

        @JvmStatic
        protected lateinit var okHttp: OkHttpClient

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer().apply { start() }
            okHttp = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getLoopbackAddress())
                })
                .addNetworkInterceptor(
                    StrictTransportGuardInterceptor(
                        isLocalCleartextOriginAllowed = { _, _, _ -> false },
                        allowLoopbackHttpForTest = true,
                    ),
                )
                .build()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            server.shutdown()
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
        }
    }

    protected fun baseUrl(): String = server.url("").toString().trimEnd('/')

    protected fun testAccount(
        id: String = "mf_1",
        token: String = "mf_api_key_secret",
        serverUrl: String = baseUrl(),
    ): AccountRecord = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.MINIFLUX,
        displayLabel = "alice",
        serverHost = server.hostName,
        credentials = AuthCredentials.MinifluxAuth(
            serverBaseUrl = serverUrl,
            username = "alice",
            apiToken = token,
        ),
    )
}
