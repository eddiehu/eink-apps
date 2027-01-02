package com.epod.reader.backends.readwise

import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.sha256Hex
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

internal class NoopExtrasReader : AccountExtrasReader {
    override fun getAccountExtrasJson(accountId: AccountId): String = "{}"
    override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) = Unit
}

abstract class ReadwiseBackendTestBase {
    private var serverRequestOffset = 0
    private var offOriginRequestOffset = 0

    @Before
    fun setUp() {
        server.dispatcher = QueueDispatcher()
        offOriginServer.dispatcher = QueueDispatcher()
        while (server.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        while (offOriginServer.takeRequest(0, TimeUnit.MILLISECONDS) != null) {}
        serverRequestOffset = server.requestCount
        offOriginRequestOffset = offOriginServer.requestCount
    }

    protected fun serverRequestCount(): Int = server.requestCount - serverRequestOffset

    protected fun offOriginRequestCount(): Int = offOriginServer.requestCount - offOriginRequestOffset

    companion object {
        @JvmStatic
        protected lateinit var server: MockWebServer

        @JvmStatic
        protected lateinit var offOriginServer: MockWebServer

        @JvmStatic
        protected lateinit var okHttp: OkHttpClient

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer().apply { start() }
            offOriginServer = MockWebServer().apply { start() }
            okHttp = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getLoopbackAddress())
                })
                .build()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            server.shutdown()
            offOriginServer.shutdown()
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
        }
    }

    protected fun testAccount(
        id: String = "readwise_acc1",
        token: String = "tok_test_1234",
    ): AccountRecord = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.READWISE,
        displayLabel = "Token ••••1234",
        serverHost = server.hostName,
        credentials = AuthCredentials.ReadwiseToken(token, sha256Hex(token)),
    )
}
