package com.epod.reader.backends.api

import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.feedbin.createFeedbinProviderInternal
import com.epod.reader.backends.greader.createGReaderProviderInternal
import com.epod.reader.backends.miniflux.createMinifluxProviderInternal
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.readwise.createReadwiseProviderInternal
import okhttp3.Call

class DefaultBackendRegistry(
    callFactory: Call.Factory,
    credentialsUpdater: AccountCredentialsUpdater,
    accountExtrasStore: AccountExtrasReader,
    deviceModel: String? = null,
    deviceVendor: String? = null,
    readwiseBaseUrl: String = "https://readwise.io",
    readwiseMcpUrl: String = "https://mcp2.readwise.io/mcp",
    feedbinBaseUrl: String = "https://api.feedbin.com",
    nowMs: () -> Long = System::currentTimeMillis,
) : BackendRegistry {
    private val sharedRateLimitExecutor = RateLimitExecutor()

    private val providers: Map<ProviderType, ReaderBackendProvider> = buildMap {
        put(
            ProviderType.READWISE,
            createReadwiseProviderInternal(
                callFactory = callFactory,
                rateLimitExecutor = sharedRateLimitExecutor,
                deviceModel = deviceModel,
                deviceVendor = deviceVendor,
                baseUrl = readwiseBaseUrl,
                mcpUrl = readwiseMcpUrl,
                accountExtrasStore = accountExtrasStore,
                nowMs = nowMs,
            ),
        )
        put(
            ProviderType.FEEDBIN,
            createFeedbinProviderInternal(
                callFactory = callFactory,
                accountExtrasStore = accountExtrasStore,
                rateLimitExecutor = sharedRateLimitExecutor,
                baseUrl = feedbinBaseUrl,
            ),
        )
        put(
            ProviderType.GREADER,
            createGReaderProviderInternal(
                callFactory = callFactory,
                credentialsUpdater = credentialsUpdater,
                rateLimitExecutor = sharedRateLimitExecutor,
            ),
        )
        put(
            ProviderType.MINIFLUX,
            createMinifluxProviderInternal(
                callFactory = callFactory,
                accountExtrasStore = accountExtrasStore,
                rateLimitExecutor = sharedRateLimitExecutor,
                nowMs = nowMs,
            ),
        )
    }

    override fun allDescriptors(): List<BackendDescriptor> =
        providers.values.map { it.descriptor }

    override fun descriptorsForTab(tab: TabSlot): List<BackendDescriptor> =
        providers.values
            .map { it.descriptor }
            .filter { tab in it.supportedTabs }

    override fun providerFor(type: ProviderType): ReaderBackendProvider =
        providers[type]
            ?: throw IllegalArgumentException("Provider ${type.displayName} is not registered")
}
