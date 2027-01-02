package com.epod.reader.data

import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS

internal fun feedbinAccount(id: String = "fb_cache") = AccountRecord(
    id = AccountId(id),
    provider = ProviderType.FEEDBIN,
    displayLabel = "Feedbin",
    serverHost = "api.feedbin.com",
    credentials = AuthCredentials.FeedbinBasic("u@e.com", "pw"),
)

internal fun feedbinProvider(
    feedBackend: FakeFeedBackend,
) = FakeBackendProvider(
    descriptor = BackendDescriptor(
        provider = ProviderType.FEEDBIN,
        displayName = "Feedbin",
        supportedTabs = ProviderType.FEEDBIN.supportedTabs,
        authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
        capabilitiesByTab = mapOf(
            TabSlot.FEED to TEST_READWISE_FEED_CAPS.copy(
                supportsManualFullTextFetch = true,
                supportsRemoteProgressSync = false,
            ),
        ),
    ),
    feed = feedBackend,
)

