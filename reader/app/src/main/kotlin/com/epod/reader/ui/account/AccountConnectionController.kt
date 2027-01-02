package com.epod.reader.ui.account

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.ReaderBackendProvider
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.sync.SyncCoordinator
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConnectSourceUiState
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.ReadwiseTokenMismatchPrompt

/**
 * Coordinates account connection, re-authentication, Readwise rotated-token mismatch prompts,
 * tab binding, tab disconnection, and account sign-out flows on behalf of [ReaderViewModel].
 */
internal class AccountConnectionController(
    private val scope: CoroutineScope,
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val syncCoordinator: SyncCoordinator,
    private val currentState: () -> ReaderUiState,
    private val updateState: ((ReaderUiState) -> ReaderUiState) -> Unit,
    private val nowMs: () -> Long,
    private val onTabUiReset: (TabSlot) -> Unit,
) {
    private var connectSourceJob: Job? = null
    private var connectSourceSessionId: Long = 0L
    private val accountLifecycleMutex = Mutex()

    private fun cancelActiveConnectSourceSession(): Long {
        connectSourceJob?.cancel()
        connectSourceJob = null
        connectSourceSessionId += 1L
        return connectSourceSessionId
    }

    private suspend fun isConnectSourceSessionActive(sessionId: Long): Boolean {
        val state = currentState()
        return currentCoroutineContext().isActive &&
            sessionId == connectSourceSessionId &&
            state.route is AppRoute.ConnectSource &&
            state.connectSourceState != null
    }

    fun openAccounts() {
        cancelActiveConnectSourceSession()
        updateState {
            it.copy(
                route = AppRoute.Accounts,
                connectSourceState = null,
            )
        }
    }

    fun navigateBackFromAccounts() {
        updateState { it.copy(route = AppRoute.Settings) }
    }

    fun navigateBackFromConnectSource(returnToAccounts: Boolean) {
        cancelActiveConnectSourceSession()
        val dest = if (returnToAccounts) AppRoute.Accounts else AppRoute.Home
        updateState { it.copy(route = dest, connectSourceState = null) }
    }

    fun openConnectSource(
        provider: ProviderType,
        targetTab: TabSlot? = null,
        reauthAccountId: AccountId? = null,
        returnToAccounts: Boolean = false,
    ) {
        cancelActiveConnectSourceSession()
        val existing = reauthAccountId?.let(accountStore::accountFor)
        val resolvedProvider = existing?.provider ?: provider
        val existingBasic = existing?.credentials as? AuthCredentials.FeedbinBasic
        val existingGReader = existing?.credentials as? AuthCredentials.GReaderAuth
        val existingMiniflux = existing?.credentials as? AuthCredentials.MinifluxAuth
        val defaultPreset = existingGReader?.preset ?: GReaderPreset.FRESHRSS
        val defaultServerTokenUrl = (
            runCatching { backendRegistry.providerFor(resolvedProvider).descriptor.authSpec }.getOrNull()
                as? AuthSpec.ServerTokenAuth
            )?.defaultServerUrl?.takeIf { it.isNotBlank() } ?: "https://reader.miniflux.app"
        val initialServerUrl = existingGReader?.serverBaseUrl
            ?: existingMiniflux?.serverBaseUrl
            ?: if (resolvedProvider == ProviderType.MINIFLUX) {
                defaultServerTokenUrl
            } else {
                defaultPreset.defaultBaseUrl.orEmpty()
            }
        val initialConnectState = ConnectSourceUiState(
            provider = resolvedProvider,
            targetTab = targetTab,
            reauthAccountId = existing?.id ?: reauthAccountId,
            returnToAccounts = returnToAccounts,
            isIdentityLocked = existing != null,
            token = "",
            email = existingBasic?.email.orEmpty(),
            username = existingGReader?.username ?: existingMiniflux?.username.orEmpty(),
            password = "",
            gReaderPreset = defaultPreset,
            serverUrl = initialServerUrl,
        )
        updateState {
            it.copy(
                route = AppRoute.ConnectSource(
                    provider = resolvedProvider,
                    targetTab = targetTab,
                    reauthAccountId = existing?.id ?: reauthAccountId,
                    returnToAccounts = returnToAccounts,
                ),
                connectSourceState = initialConnectState,
            )
        }
    }

    fun updateConnectSourceToken(token: String) {
        updateConnectSourceState {
            it.copy(token = token, errorMessage = null, readwiseMismatchPrompt = null)
        }
    }

    fun updateConnectSourceEmail(email: String) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) cur else cur.copy(
                email = email,
                errorMessage = null,
                readwiseMismatchPrompt = null,
            )
        }
    }

    fun updateConnectSourceUsername(username: String) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) cur else cur.copy(
                username = username,
                errorMessage = null,
                readwiseMismatchPrompt = null,
            )
        }
    }

    fun updateConnectSourcePassword(password: String) {
        updateConnectSourceState {
            it.copy(password = password, errorMessage = null, readwiseMismatchPrompt = null)
        }
    }

    fun selectConnectSourceGReaderPreset(preset: GReaderPreset) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) {
                cur
            } else {
                val nextUrl = preset.defaultBaseUrl ?: if (cur.gReaderPreset.defaultBaseUrl != null) {
                    ""
                } else {
                    cur.serverUrl
                }
                cur.copy(
                    gReaderPreset = preset,
                    serverUrl = nextUrl,
                    errorMessage = null,
                    readwiseMismatchPrompt = null,
                )
            }
        }
    }

    fun updateConnectSourceServerUrl(serverUrl: String) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) cur else cur.copy(
                serverUrl = serverUrl,
                errorMessage = null,
                readwiseMismatchPrompt = null,
            )
        }
    }

    private fun updateConnectSourceState(
        transform: (ConnectSourceUiState) -> ConnectSourceUiState,
    ) {
        updateState { state ->
            val current = state.connectSourceState ?: return@updateState state
            state.copy(connectSourceState = transform(current))
        }
    }

    fun submitConnectSource() {
        val state = currentState()
        val connectState = state.connectSourceState ?: return
        if (state.route !is AppRoute.ConnectSource || connectState.isSubmitting) return

        val rawSubmission = when (connectState.provider) {
            ProviderType.READWISE -> AuthSubmission.Token(connectState.token)
            ProviderType.FEEDBIN -> AuthSubmission.Basic(connectState.email, connectState.password)
            ProviderType.GREADER -> AuthSubmission.GReader(
                preset = connectState.gReaderPreset,
                serverUrl = connectState.serverUrl,
                username = connectState.username,
                password = connectState.password,
            )
            ProviderType.MINIFLUX -> AuthSubmission.ServerToken(
                serverUrl = connectState.serverUrl,
                rawToken = connectState.token,
            )
        }
        val validationError = rawSubmission.validationErrorOrNull()
        if (validationError != null) {
            updateConnectSourceState {
                it.copy(isSubmitting = false, errorMessage = validationError)
            }
            return
        }

        val sessionId = connectSourceSessionId
        connectSourceJob?.cancel()
        updateConnectSourceState {
            it.copy(isSubmitting = true, errorMessage = null, readwiseMismatchPrompt = null)
        }

        val job = scope.launch {
            val providerImpl = runCatching { backendRegistry.providerFor(connectState.provider) }.getOrNull()
            if (providerImpl == null) {
                if (isConnectSourceSessionActive(sessionId)) {
                    updateConnectSourceState {
                        it.copy(
                            isSubmitting = false,
                            errorMessage = "${connectState.provider.displayName} is not available yet.",
                        )
                    }
                }
                return@launch
            }
            val preparedSubmission = providerImpl.normalizeSubmission(rawSubmission)
            val result = try {
                providerImpl.authenticate(preparedSubmission)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                AuthVerificationResult.Failure(
                    message = err.message ?: "Unable to verify credentials. Check connection.",
                )
            }

            if (!isConnectSourceSessionActive(sessionId)) return@launch

            when (result) {
                is AuthVerificationResult.Failure -> {
                    updateConnectSourceState {
                        it.copy(isSubmitting = false, errorMessage = result.message)
                    }
                }
                is AuthVerificationResult.Success -> {
                    handleConnectSourceSuccess(
                        connectState = connectState,
                        result = result,
                        providerImpl = providerImpl,
                        sessionId = sessionId,
                    )
                }
            }
        }
        connectSourceJob = job
        job.invokeOnCompletion {
            if (connectSourceJob === job) {
                connectSourceJob = null
            }
        }
    }

    private suspend fun handleConnectSourceSuccess(
        connectState: ConnectSourceUiState,
        result: AuthVerificationResult.Success,
        providerImpl: ReaderBackendProvider,
        sessionId: Long,
    ) {
        if (!isConnectSourceSessionActive(sessionId)) return

        val reauthId = connectState.reauthAccountId
        if (reauthId != null) {
            val existingForReauth = accountStore.accountFor(reauthId)
            if (existingForReauth == null) {
                updateConnectSourceState {
                    it.copy(isSubmitting = false, errorMessage = "Account is no longer available.")
                }
                return
            }
            if (existingForReauth.provider == ProviderType.READWISE &&
                existingForReauth.credentials.hasTokenIdentityMismatch(result.credentials)
            ) {
                updateConnectSourceState {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = null,
                        readwiseMismatchPrompt = ReadwiseTokenMismatchPrompt(
                            existingAccountId = existingForReauth.id,
                            existingDisplayLabel = existingForReauth.displayLabel,
                            verifiedAccount = AccountRecord(
                                id = AccountId("pending"),
                                provider = ProviderType.READWISE,
                                displayLabel = result.displayLabel,
                                serverHost = result.serverHost,
                                credentials = result.credentials,
                                needsReauth = false,
                            ),
                        ),
                    )
                }
                return
            }
            if (existingForReauth.provider == ProviderType.MINIFLUX) {
                val existingMiniflux = existingForReauth.credentials as? AuthCredentials.MinifluxAuth
                val verifiedMiniflux = result.credentials as? AuthCredentials.MinifluxAuth
                if (existingMiniflux != null &&
                    (verifiedMiniflux == null ||
                        verifiedMiniflux.username.isBlank() ||
                        !existingForReauth.credentials.matchesAccountIdentity(result.credentials))
                ) {
                    val expectedUsername = existingMiniflux.username.trim()
                    val mismatchMessage = when {
                        verifiedMiniflux == null || verifiedMiniflux.username.isBlank() ->
                            "Could not verify the Miniflux user for this API key. Check the API key or add a new account."
                        expectedUsername.isNotEmpty() ->
                            "API key belongs to a different Miniflux user. Enter an API key for $expectedUsername or add a new account."
                        else ->
                            "API key does not match the existing Miniflux account. Check the API key or add a new account."
                    }
                    updateConnectSourceState {
                        it.copy(
                            isSubmitting = false,
                            errorMessage = mismatchMessage,
                        )
                    }
                    return
                }
            }
            completeAccountReauthInPlace(
                existing = existingForReauth,
                displayLabel = result.displayLabel,
                serverHost = result.serverHost,
                credentials = result.credentials,
                connectState = connectState,
                sessionId = sessionId,
            )
            return
        }

        if (!isConnectSourceSessionActive(sessionId)) return

        val targetTab = connectState.targetTab
        withContext(NonCancellable) {
            accountLifecycleMutex.withLock {
                val prevBinding = targetTab?.let(accountStore::bindingFor)
                val matchingExisting = findMatchingExistingAccount(
                    provider = connectState.provider,
                    credentials = result.credentials,
                    providerImpl = providerImpl,
                )
                val updatedExisting = if (matchingExisting != null) {
                    if (targetTab != null && prevBinding != null && prevBinding != matchingExisting.id) {
                        syncCoordinator.disconnectTab(targetTab)
                        onTabUiReset(targetTab)
                    }
                    accountStore.updateExistingAccountIfPresent(
                        account = matchingExisting.copy(
                            displayLabel = result.displayLabel,
                            serverHost = result.serverHost,
                            credentials = result.credentials,
                            needsReauth = false,
                        ),
                        bindToTab = targetTab,
                    )
                } else {
                    false
                }
                if (!updatedExisting) {
                    val currentBinding = targetTab?.let(accountStore::bindingFor)
                    if (targetTab != null && currentBinding != null) {
                        syncCoordinator.disconnectTab(targetTab)
                        onTabUiReset(targetTab)
                    }
                    val newId = AccountId("${connectState.provider.id}_${UUID.randomUUID()}")
                    accountStore.upsertAndBindAccount(
                        account = AccountRecord(
                            id = newId,
                            provider = connectState.provider,
                            displayLabel = result.displayLabel,
                            serverHost = result.serverHost,
                            credentials = result.credentials,
                            needsReauth = false,
                            useBareLocalIds = false,
                            createdAtMs = nowMs(),
                        ),
                        bindToTab = targetTab,
                    )
                }
            }
        }

        finishConnectSourceNavigation(connectState, sessionId)
        if (targetTab != null) {
            scope.launch {
                syncCoordinator.syncTab(targetTab)
            }
        }
    }

    fun confirmReadwiseRotatedTokenReauth() {
        val state = currentState()
        val connectState = state.connectSourceState ?: return
        if (state.route !is AppRoute.ConnectSource || connectState.isSubmitting) return
        val prompt = connectState.readwiseMismatchPrompt ?: return
        val existing = accountStore.accountFor(prompt.existingAccountId) ?: return
        val sessionId = connectSourceSessionId
        connectSourceJob?.cancel()
        updateConnectSourceState { it.copy(isSubmitting = true, errorMessage = null) }
        val job = scope.launch {
            if (!isConnectSourceSessionActive(sessionId)) return@launch
            completeAccountReauthInPlace(
                existing = existing,
                displayLabel = prompt.verifiedAccount.displayLabel,
                serverHost = prompt.verifiedAccount.serverHost,
                credentials = prompt.verifiedAccount.credentials,
                connectState = connectState,
                sessionId = sessionId,
            )
        }
        connectSourceJob = job
        job.invokeOnCompletion {
            if (connectSourceJob === job) {
                connectSourceJob = null
            }
        }
    }

    fun confirmReadwiseDifferentAccountReauth() {
        val state = currentState()
        val connectState = state.connectSourceState ?: return
        if (state.route !is AppRoute.ConnectSource || connectState.isSubmitting) return
        val prompt = connectState.readwiseMismatchPrompt ?: return
        val sessionId = connectSourceSessionId
        connectSourceJob?.cancel()
        updateConnectSourceState { it.copy(isSubmitting = true, errorMessage = null) }
        val job = scope.launch {
            if (!isConnectSourceSessionActive(sessionId)) return@launch
            val targetTab = connectState.targetTab
            withContext(NonCancellable) {
                accountLifecycleMutex.withLock {
                    if (targetTab != null && accountStore.bindingFor(targetTab) != null) {
                        syncCoordinator.disconnectTab(targetTab)
                        onTabUiReset(targetTab)
                    }
                    val newId = AccountId("${ProviderType.READWISE.id}_${UUID.randomUUID()}")
                    accountStore.upsertAndBindAccount(
                        account = AccountRecord(
                            id = newId,
                            provider = ProviderType.READWISE,
                            displayLabel = prompt.verifiedAccount.displayLabel,
                            serverHost = prompt.verifiedAccount.serverHost,
                            credentials = prompt.verifiedAccount.credentials,
                            needsReauth = false,
                            useBareLocalIds = false,
                            createdAtMs = nowMs(),
                        ),
                        bindToTab = targetTab,
                    )
                }
            }
            finishConnectSourceNavigation(connectState, sessionId)
            if (targetTab != null) {
                scope.launch {
                    syncCoordinator.syncTab(targetTab)
                }
            }
        }
        connectSourceJob = job
        job.invokeOnCompletion {
            if (connectSourceJob === job) {
                connectSourceJob = null
            }
        }
    }

    private suspend fun completeAccountReauthInPlace(
        existing: AccountRecord,
        displayLabel: String,
        serverHost: String?,
        credentials: AuthCredentials,
        connectState: ConnectSourceUiState,
        sessionId: Long,
    ) {
        if (!isConnectSourceSessionActive(sessionId)) return
        val updated = withContext(NonCancellable) {
            accountLifecycleMutex.withLock {
                val currentExisting = accountStore.accountFor(existing.id) ?: return@withLock null
                val targetTab = connectState.targetTab
                val bindTarget = if (targetTab != null && accountStore.bindingFor(targetTab) == null) {
                    targetTab
                } else {
                    null
                }
                val didUpdate = accountStore.updateExistingAccountIfPresent(
                    account = currentExisting.copy(
                        displayLabel = displayLabel,
                        serverHost = serverHost,
                        credentials = credentials,
                        needsReauth = false,
                    ),
                    bindToTab = bindTarget,
                )
                if (!didUpdate) return@withLock null
                accountStore.accountFor(existing.id)
            }
        }
        if (updated == null) {
            if (isConnectSourceSessionActive(sessionId)) {
                updateConnectSourceState {
                    it.copy(isSubmitting = false, errorMessage = "Account is no longer available.")
                }
            }
            return
        }
        finishConnectSourceNavigation(connectState, sessionId)
        val boundTabs = TabSlot.entries.filter { accountStore.bindingFor(it) == updated.id }
        for (tab in boundTabs) {
            syncCoordinator.onAccountReauthenticated(tab, updated.id)
        }
        scope.launch {
            for (tab in boundTabs) {
                syncCoordinator.syncTab(tab)
            }
        }
    }

    private fun finishConnectSourceNavigation(
        connectState: ConnectSourceUiState,
        sessionId: Long,
    ) {
        if (sessionId != connectSourceSessionId || currentState().route !is AppRoute.ConnectSource) {
            return
        }
        val dest = if (connectState.returnToAccounts) AppRoute.Accounts else AppRoute.Home
        updateState {
            it.copy(
                route = dest,
                connectSourceState = null,
                connectSourceAuthCommitSeq = it.connectSourceAuthCommitSeq + 1L,
            )
        }
    }

    private fun findMatchingExistingAccount(
        provider: ProviderType,
        credentials: AuthCredentials,
        providerImpl: ReaderBackendProvider,
    ): AccountRecord? = accountStore.accountsForProvider(provider).firstOrNull { existing ->
        providerImpl.matchesCredentialsForTabReuse(existing.credentials, credentials)
    }

    fun useAccountForTab(tab: TabSlot, accountId: AccountId) {
        cancelActiveConnectSourceSession()
        scope.launch {
            val bound = accountLifecycleMutex.withLock {
                if (accountStore.accountFor(accountId) == null) {
                    return@withLock false
                }
                val currentBound = accountStore.bindingFor(tab)
                if (currentBound != null && currentBound != accountId) {
                    syncCoordinator.disconnectTab(tab)
                }
                if (accountStore.accountFor(accountId) == null) {
                    return@withLock false
                }
                accountStore.bindTab(tab, accountId)
                onTabUiReset(tab)
                true
            }
            if (!bound) return@launch
            if (currentState().route is AppRoute.ConnectSource) {
                updateState { it.copy(route = AppRoute.Home, connectSourceState = null) }
            }
            syncCoordinator.syncTab(tab)
        }
    }

    fun disconnectTab(tab: TabSlot) {
        scope.launch {
            accountLifecycleMutex.withLock {
                syncCoordinator.disconnectTab(tab)
                onTabUiReset(tab)
            }
        }
    }

    fun signOutAccount(accountId: AccountId) {
        if (currentState().connectSourceState?.reauthAccountId == accountId) {
            cancelActiveConnectSourceSession()
        }
        scope.launch {
            accountLifecycleMutex.withLock {
                val affectedTabs = syncCoordinator.signOutAccount(accountId)
                for (tab in affectedTabs) {
                    onTabUiReset(tab)
                }
            }
        }
    }
}
