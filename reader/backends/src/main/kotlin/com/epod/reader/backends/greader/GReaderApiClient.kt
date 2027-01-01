package com.epod.reader.backends.greader

import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AuthorizedLocalOriginTag
import com.epod.reader.backends.api.LocalOriginAuthProbeTag
import com.epod.common.BoundedResponseReader
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.RateLimitKey
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.executeMapped
import com.epod.common.isAllowedLocalCleartextHost
import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isSameOriginAs
import com.epod.reader.backends.common.mapStandardHttpError
import com.epod.reader.backends.common.readResponseBodyOrThrow
import com.epod.reader.backends.common.throwHttpError
import com.epod.reader.backends.common.withSameOriginTag
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BulkMutationOutcome
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response

internal data class GReaderItemIdStreamResult(
    val ids: List<GReaderItemRefDto>,
    val nextContinuation: String?,
    val truncated: Boolean,
)

internal class GReaderApiClient(
    private val callFactory: Call.Factory,
    private val credentialsUpdater: AccountCredentialsUpdater,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rateLimitExecutor: RateLimitExecutor = RateLimitExecutor(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxJsonResponseBytes: Int = MAX_JSON_RESPONSE_BYTES,
) {
    private data class CachedAuthToken(
        val sourceToken: String,
        val activeToken: String,
    )

    private data class CachedWriteToken(
        val token: String,
        val fetchedAtMs: Long,
        val serverBaseUrl: String,
        val username: String,
    )

    private sealed interface AuthCallResult<out T> {
        data class Ok<T>(val value: T) : AuthCallResult<T>
        data object NeedsAuthRefresh : AuthCallResult<Nothing>
    }

    private sealed interface EditTagAttemptResult {
        data object Ok : EditTagAttemptResult
        data object BadWriteToken : EditTagAttemptResult
        data class PermanentFailure(val statusCode: Int, val message: String) : EditTagAttemptResult
    }

    private val authMutexByAccount = ConcurrentHashMap<AccountId, Mutex>()
    private val cachedAuthTokenByAccount = ConcurrentHashMap<AccountId, CachedAuthToken>()
    private val writeTokenByAccount = ConcurrentHashMap<AccountId, CachedWriteToken>()

    suspend fun clientLogin(
        baseUrl: String,
        username: String,
        password: String,
        attachLocalProbeTag: Boolean = false,
    ): String = withContext(ioDispatcher) {
        val cleanBaseUrl = baseUrl.trim().trimEnd('/')
        val baseHttpUrl = cleanBaseUrl.toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Google Reader server URL")
        validateBaseOriginSecurity(baseHttpUrl)

        val loginUrl = "$cleanBaseUrl/accounts/ClientLogin".toHttpUrl()
        val cleanUser = username.trim()
        if (cleanUser.isEmpty() || password.isEmpty()) {
            throw BackendException.Unauthorized(401, "Missing Google Reader username or password")
        }

        executeLowLevelRequest(
            key = null,
            expectedOrigin = baseHttpUrl,
            buildRequest = {
                val formBody = FormBody.Builder()
                    .add("Email", cleanUser)
                    .add("Passwd", password)
                    .add("service", "reader")
                    .add("output", "json")
                    .build()
                val builder = Request.Builder()
                    .url(loginUrl)
                    .post(formBody)
                    .header("Accept", "application/json, text/plain;q=0.9")
                if (attachLocalProbeTag && isLocalOrPrivateHost(baseHttpUrl.host)) {
                    builder.tag(
                        LocalOriginAuthProbeTag::class.java,
                        LocalOriginAuthProbeTag(baseHttpUrl.scheme, baseHttpUrl.host, baseHttpUrl.port),
                    )
                }
                builder.build()
            },
        ) { response ->
            if (response.code == 401 || response.code == 403) {
                val errBody = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                val parsedError = extractClientLoginError(errBody)
                throw BackendException.Unauthorized(
                    statusCode = response.code,
                    message = parsedError ?: "Invalid Google Reader credentials (HTTP ${response.code})",
                )
            }
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "ClientLogin",
                maxBytes = MAX_CLIENT_LOGIN_BODY_BYTES,
                maxErrorBytes = MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapHttpError,
            )
            parseClientLoginAuthToken(body)
        }
    }

    suspend fun listSubscriptions(account: AccountRecord): List<GReaderSubscriptionDto> =
        withContext(ioDispatcher) {
            val baseHttpUrl = requireBaseHttpUrl(account)
            val url = "${baseHttpUrl.toString().trimEnd('/')}/reader/api/0/subscription/list".toHttpUrl()
                .newBuilder()
                .addQueryParameter("output", "json")
                .build()
            executeAuthenticatedRequest(
                account = account,
                baseHttpUrl = baseHttpUrl,
                buildRequest = { token -> buildAuthorizedGet(url, baseHttpUrl, token) },
            ) { response ->
                val body = readResponseBodyOrThrow(
                    response = response,
                    opName = "GReader subscription/list",
                    maxBytes = maxJsonResponseBytes,
                    maxErrorBytes = MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapHttpError,
                )
                if (body.isBlank()) {
                    emptyList()
                } else {
                    SharedJson.json.decodeFromString(GReaderSubscriptionListDto.serializer(), body).subscriptions
                }
            }
        }

    suspend fun fetchItemIds(
        account: AccountRecord,
        streamId: String,
        excludeStreamId: String? = null,
        oldestTimeSec: Long? = null,
        startContinuation: String? = null,
        countPerPage: Int = DEFAULT_IDS_PAGE_SIZE,
        maxPages: Int = 10,
        oldestFirst: Boolean = false,
    ): GReaderItemIdStreamResult = withContext(ioDispatcher) {
        val baseHttpUrl = requireBaseHttpUrl(account)
        val cleanBase = baseHttpUrl.toString().trimEnd('/')
        val collected = ArrayList<GReaderItemRefDto>()
        val seenContinuations = HashSet<String>()
        var continuation: String? = startContinuation?.trim()?.takeIf { it.isNotEmpty() }
        if (continuation != null) {
            seenContinuations.add(continuation)
        }
        var pagesFetched = 0

        while (pagesFetched < maxPages) {
            val urlBuilder = "$cleanBase/reader/api/0/stream/items/ids".toHttpUrl().newBuilder()
                .addQueryParameter("s", streamId)
                .addQueryParameter("n", countPerPage.toString())
                .addQueryParameter("output", "json")
            if (!excludeStreamId.isNullOrBlank()) {
                urlBuilder.addQueryParameter("xt", excludeStreamId)
            }
            if (oldestTimeSec != null && oldestTimeSec > 0L) {
                urlBuilder.addQueryParameter("ot", oldestTimeSec.toString())
            }
            if (oldestFirst) {
                urlBuilder.addQueryParameter("r", "o")
            }
            if (!continuation.isNullOrBlank()) {
                urlBuilder.addQueryParameter("c", continuation)
            }
            val url = urlBuilder.build()

            val page = executeAuthenticatedRequest(
                account = account,
                baseHttpUrl = baseHttpUrl,
                buildRequest = { token -> buildAuthorizedGet(url, baseHttpUrl, token) },
            ) { response ->
                val body = readResponseBodyOrThrow(
                    response = response,
                    opName = "GReader stream/items/ids",
                    maxBytes = maxJsonResponseBytes,
                    maxErrorBytes = MAX_ERROR_BODY_BYTES,
                    errorMapper = ::mapHttpError,
                )
                if (body.isBlank()) {
                    GReaderItemIdsResponseDto()
                } else {
                    SharedJson.json.decodeFromString(GReaderItemIdsResponseDto.serializer(), body)
                }
            }
            collected.addAll(page.itemRefs)
            pagesFetched++
            val next = page.continuation?.trim()?.takeIf { it.isNotEmpty() }?.takeIf { seenContinuations.add(it) }
            continuation = next
            if (continuation == null) break
        }

        GReaderItemIdStreamResult(
            ids = collected,
            nextContinuation = continuation,
            truncated = continuation != null,
        )
    }

    suspend fun fetchItemContents(
        account: AccountRecord,
        canonicalIds: List<String>,
    ): List<GReaderItemDto> = withContext(ioDispatcher) {
        val distinctIds = canonicalIds.mapNotNull(GReaderIdCodec::tryCanonicalizeItemId).distinct()
        if (distinctIds.isEmpty()) return@withContext emptyList()
        val baseHttpUrl = requireBaseHttpUrl(account)
        val cleanBase = baseHttpUrl.toString().trimEnd('/')
        val contentsUrl = "$cleanBase/reader/api/0/stream/items/contents".toHttpUrl().newBuilder()
            .addQueryParameter("output", "json")
            .build()

        val collected = ArrayList<GReaderItemDto>(distinctIds.size)
        for (chunk in distinctIds.chunked(CONTENTS_POST_CHUNK_SIZE)) {
            val postItems = executeAuthenticatedRequest(
                account = account,
                baseHttpUrl = baseHttpUrl,
                buildRequest = { token ->
                    val formBuilder = FormBody.Builder()
                    for (id in chunk) {
                        formBuilder.add("i", id)
                    }
                    Request.Builder()
                        .url(contentsUrl)
                        .post(formBuilder.build())
                        .apply { attachSameOriginAuth(this, contentsUrl, baseHttpUrl, token) }
                        .header("Accept", "application/json")
                        .build()
                },
            ) { response ->
                if (response.code == 405) {
                    null
                } else {
                    val body = readResponseBodyOrThrow(
                        response = response,
                        opName = "GReader stream/items/contents",
                        maxBytes = maxJsonResponseBytes,
                        maxErrorBytes = MAX_ERROR_BODY_BYTES,
                        errorMapper = ::mapHttpError,
                    )
                    if (body.isBlank()) {
                        emptyList()
                    } else {
                        SharedJson.json.decodeFromString(GReaderStreamContentsDto.serializer(), body).items
                    }
                }
            }

            if (postItems != null) {
                collected.addAll(postItems)
            } else {
                // Fallback to GET in chunks <= 50 when server rejects POST with HTTP 405
                for (getChunk in chunk.chunked(CONTENTS_GET_CHUNK_SIZE)) {
                    val getUrlBuilder = contentsUrl.newBuilder()
                    for (id in getChunk) {
                        getUrlBuilder.addQueryParameter("i", id)
                    }
                    val getUrl = getUrlBuilder.build()
                    val getItems = executeAuthenticatedRequest(
                        account = account,
                        baseHttpUrl = baseHttpUrl,
                        buildRequest = { token -> buildAuthorizedGet(getUrl, baseHttpUrl, token) },
                    ) { response ->
                        val body = readResponseBodyOrThrow(
                            response = response,
                            opName = "GReader GET stream/items/contents",
                            maxBytes = maxJsonResponseBytes,
                            maxErrorBytes = MAX_ERROR_BODY_BYTES,
                            errorMapper = ::mapHttpError,
                        )
                        if (body.isBlank()) {
                            emptyList()
                        } else {
                            SharedJson.json.decodeFromString(GReaderStreamContentsDto.serializer(), body).items
                        }
                    }
                    collected.addAll(getItems)
                }
            }
        }
        collected
    }

    suspend fun getWriteToken(
        account: AccountRecord,
        forceRefresh: Boolean = false,
    ): String = withContext(ioDispatcher) {
        val creds = requireGReaderAuth(account)
        val baseHttpUrl = requireBaseHttpUrl(account)
        if (!forceRefresh) {
            val cached = writeTokenByAccount[account.id]
            if (cached != null &&
                cached.serverBaseUrl == creds.serverBaseUrl &&
                cached.username == creds.username &&
                (nowMs() - cached.fetchedAtMs) in 0L until WRITE_TOKEN_TTL_MS
            ) {
                return@withContext cached.token
            }
        } else {
            writeTokenByAccount.remove(account.id)
        }

        val tokenUrl = "${baseHttpUrl.toString().trimEnd('/')}/reader/api/0/token".toHttpUrl()
        val fetched = executeAuthenticatedRequest(
            account = account,
            baseHttpUrl = baseHttpUrl,
            buildRequest = { authToken ->
                Request.Builder()
                    .url(tokenUrl)
                    .get()
                    .apply { attachSameOriginAuth(this, tokenUrl, baseHttpUrl, authToken) }
                    .header("Accept", "text/plain, */*;q=0.8")
                    .build()
            },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "GReader write token fetch",
                maxBytes = MAX_WRITE_TOKEN_BODY_BYTES,
                maxErrorBytes = MAX_ERROR_BODY_BYTES,
                errorMapper = ::mapHttpError,
            ).trim()
            if (body.isEmpty()) {
                throw BackendException.PermanentProtocol(500, "Empty GReader write token")
            }
            body
        }

        writeTokenByAccount[account.id] = CachedWriteToken(
            token = fetched,
            fetchedAtMs = nowMs(),
            serverBaseUrl = creds.serverBaseUrl,
            username = creds.username,
        )
        fetched
    }

    suspend fun quickAddSubscription(
        account: AccountRecord,
        feedUrl: String,
    ): GReaderQuickAddResponseDto = withContext(ioDispatcher) {
        val cleanUrl = feedUrl.trim()
        if (cleanUrl.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Enter a valid feed URL.")
        }
        executeFormWriteWithTokenRefresh(
            account = account,
            endpointPath = "/reader/api/0/subscription/quickadd",
            opName = "GReader subscription/quickadd",
            acceptHeader = "application/json",
            buildFields = { add("quickadd", cleanUrl) },
        ) { body ->
            if (body.isBlank()) {
                GReaderQuickAddResponseDto()
            } else {
                SharedJson.json.decodeFromString(GReaderQuickAddResponseDto.serializer(), body)
            }
        }
    }

    suspend fun editSubscription(
        account: AccountRecord,
        action: String,
        streamId: String,
        title: String? = null,
        addCategory: String? = null,
        removeCategory: String? = null,
    ) = withContext(ioDispatcher) {
        executeFormWriteWithTokenRefresh(
            account = account,
            endpointPath = "/reader/api/0/subscription/edit",
            opName = "GReader subscription/edit",
            acceptHeader = "text/plain, */*;q=0.8",
            buildFields = {
                add("ac", action)
                add("s", streamId)
                if (title != null) add("t", title)
                if (!addCategory.isNullOrBlank()) add("a", addCategory)
                if (!removeCategory.isNullOrBlank()) add("r", removeCategory)
            },
        ) { _ -> Unit }
    }

    suspend fun renameTag(
        account: AccountRecord,
        oldStreamId: String,
        newStreamId: String,
    ) = withContext(ioDispatcher) {
        executeFormWriteWithTokenRefresh(
            account = account,
            endpointPath = "/reader/api/0/rename-tag",
            opName = "GReader rename-tag",
            acceptHeader = "text/plain, */*;q=0.8",
            buildFields = {
                add("s", oldStreamId)
                add("dest", newStreamId)
            },
        ) { _ -> Unit }
    }

    suspend fun disableTag(
        account: AccountRecord,
        streamId: String,
    ) = withContext(ioDispatcher) {
        executeFormWriteWithTokenRefresh(
            account = account,
            endpointPath = "/reader/api/0/disable-tag",
            opName = "GReader disable-tag",
            acceptHeader = "text/plain, */*;q=0.8",
            buildFields = {
                add("s", streamId)
            },
        ) { _ -> Unit }
    }

    private sealed interface FormWriteAttempt<out T> {
        data class Ok<T>(val value: T) : FormWriteAttempt<T>
        data object BadWriteToken : FormWriteAttempt<Nothing>
    }

    private suspend fun <T> executeFormWriteWithTokenRefresh(
        account: AccountRecord,
        endpointPath: String,
        opName: String,
        acceptHeader: String,
        buildFields: FormBody.Builder.() -> Unit,
        parseBody: (String) -> T,
    ): T {
        val baseHttpUrl = requireBaseHttpUrl(account)
        val url = "${baseHttpUrl.toString().trimEnd('/')}$endpointPath".toHttpUrl()
        val firstToken = getWriteToken(account, forceRefresh = false)
        val first = tryFormWriteOnce(
            account = account,
            baseHttpUrl = baseHttpUrl,
            url = url,
            writeToken = firstToken,
            opName = opName,
            acceptHeader = acceptHeader,
            allowAuthRefreshOn401 = true,
            buildFields = buildFields,
            parseBody = parseBody,
        )
        if (first is FormWriteAttempt.Ok) return first.value
        writeTokenByAccount.remove(account.id)
        val freshToken = getWriteToken(account, forceRefresh = true)
        return when (
            val second = tryFormWriteOnce(
                account = account,
                baseHttpUrl = baseHttpUrl,
                url = url,
                writeToken = freshToken,
                opName = opName,
                acceptHeader = acceptHeader,
                allowAuthRefreshOn401 = false,
                buildFields = buildFields,
                parseBody = parseBody,
            )
        ) {
            is FormWriteAttempt.Ok -> second.value
            FormWriteAttempt.BadWriteToken ->
                throw BackendException.Unauthorized(401, "$opName rejected refreshed write token")
        }
    }

    private suspend fun <T> tryFormWriteOnce(
        account: AccountRecord,
        baseHttpUrl: HttpUrl,
        url: HttpUrl,
        writeToken: String,
        opName: String,
        acceptHeader: String,
        allowAuthRefreshOn401: Boolean,
        buildFields: FormBody.Builder.() -> Unit,
        parseBody: (String) -> T,
    ): FormWriteAttempt<T> = executeAuthenticatedRequest(
        account = account,
        baseHttpUrl = baseHttpUrl,
        allowClientLoginRefresh = allowAuthRefreshOn401,
        onFinal401 = { response ->
            val badTokenHeader = response.header("X-Reader-Google-Bad-Token")
                ?.trim()
                ?.equals("true", ignoreCase = true) == true
            if (allowAuthRefreshOn401 || badTokenHeader) {
                FormWriteAttempt.BadWriteToken
            } else {
                throw BackendException.Unauthorized(401, "$opName unauthorized (HTTP 401)")
            }
        },
        buildRequest = { authToken ->
            val formBody = FormBody.Builder()
                .add("T", writeToken)
                .apply(buildFields)
                .build()
            Request.Builder()
                .url(url)
                .post(formBody)
                .apply { attachSameOriginAuth(this, url, baseHttpUrl, authToken) }
                .header("Accept", acceptHeader)
                .build()
        },
    ) { response ->
        val badTokenHeader = response.header("X-Reader-Google-Bad-Token")
            ?.trim()
            ?.equals("true", ignoreCase = true) == true
        if (badTokenHeader) {
            return@executeAuthenticatedRequest FormWriteAttempt.BadWriteToken
        }
        if (response.code == 400 && allowAuthRefreshOn401) {
            return@executeAuthenticatedRequest FormWriteAttempt.BadWriteToken
        }
        val body = readResponseBodyOrThrow(
            response = response,
            opName = opName,
            maxBytes = maxJsonResponseBytes,
            maxErrorBytes = MAX_ERROR_BODY_BYTES,
            errorMapper = ::mapHttpError,
        )
        val trimmed = body.trim()
        if (trimmed.contains("BadToken", ignoreCase = true)) {
            return@executeAuthenticatedRequest FormWriteAttempt.BadWriteToken
        }
        if (trimmed.startsWith("Error=", ignoreCase = true)) {
            throw BackendException.PermanentProtocol(400, "$opName failed: ${trimmed.take(200)}")
        }
        FormWriteAttempt.Ok(parseBody(body))
    }

    suspend fun editTag(
        account: AccountRecord,
        canonicalToOriginalIds: Map<String, List<String>>,
        addTag: String?,
        removeTag: String?,
    ): BulkMutationOutcome = withContext(ioDispatcher) {
        if (canonicalToOriginalIds.isEmpty()) return@withContext BulkMutationOutcome()
        val baseHttpUrl = requireBaseHttpUrl(account)
        val editUrl = "${baseHttpUrl.toString().trimEnd('/')}/reader/api/0/edit-tag".toHttpUrl()

        val succeededIds = LinkedHashSet<String>()
        val permanentFailedIds = LinkedHashSet<String>()
        val transientFailedIds = LinkedHashSet<String>()

        for (chunk in canonicalToOriginalIds.keys.chunked(EDIT_TAG_CHUNK_SIZE)) {
            editTagChunkSplittingOnBadItems(
                account = account,
                baseHttpUrl = baseHttpUrl,
                editUrl = editUrl,
                canonicalIds = chunk,
                addTag = addTag,
                removeTag = removeTag,
                canonicalToOriginalIds = canonicalToOriginalIds,
                succeededIds = succeededIds,
                permanentFailedIds = permanentFailedIds,
                transientFailedIds = transientFailedIds,
            )
        }

        BulkMutationOutcome(
            succeededRemoteIds = succeededIds,
            permanentFailedRemoteIds = permanentFailedIds,
            transientFailedRemoteIds = transientFailedIds,
        )
    }

    private suspend fun editTagChunkSplittingOnBadItems(
        account: AccountRecord,
        baseHttpUrl: HttpUrl,
        editUrl: HttpUrl,
        canonicalIds: List<String>,
        addTag: String?,
        removeTag: String?,
        canonicalToOriginalIds: Map<String, List<String>>,
        succeededIds: MutableSet<String>,
        permanentFailedIds: MutableSet<String>,
        transientFailedIds: MutableSet<String>,
    ) {
        try {
            val outcome = executeEditTagWithTokenRefresh(
                account = account,
                baseHttpUrl = baseHttpUrl,
                editUrl = editUrl,
                canonicalIds = canonicalIds,
                addTag = addTag,
                removeTag = removeTag,
            )
            when (outcome) {
                EditTagAttemptResult.Ok -> {
                    for (cid in canonicalIds) {
                        succeededIds.addAll(canonicalToOriginalIds[cid].orEmpty())
                    }
                }
                EditTagAttemptResult.BadWriteToken -> {
                    for (cid in canonicalIds) {
                        transientFailedIds.addAll(canonicalToOriginalIds[cid].orEmpty())
                    }
                }
                is EditTagAttemptResult.PermanentFailure -> {
                    if (canonicalIds.size > 1) {
                        val mid = canonicalIds.size / 2
                        editTagChunkSplittingOnBadItems(
                            account = account,
                            baseHttpUrl = baseHttpUrl,
                            editUrl = editUrl,
                            canonicalIds = canonicalIds.subList(0, mid),
                            addTag = addTag,
                            removeTag = removeTag,
                            canonicalToOriginalIds = canonicalToOriginalIds,
                            succeededIds = succeededIds,
                            permanentFailedIds = permanentFailedIds,
                            transientFailedIds = transientFailedIds,
                        )
                        editTagChunkSplittingOnBadItems(
                            account = account,
                            baseHttpUrl = baseHttpUrl,
                            editUrl = editUrl,
                            canonicalIds = canonicalIds.subList(mid, canonicalIds.size),
                            addTag = addTag,
                            removeTag = removeTag,
                            canonicalToOriginalIds = canonicalToOriginalIds,
                            succeededIds = succeededIds,
                            permanentFailedIds = permanentFailedIds,
                            transientFailedIds = transientFailedIds,
                        )
                    } else {
                        for (cid in canonicalIds) {
                            permanentFailedIds.addAll(canonicalToOriginalIds[cid].orEmpty())
                        }
                    }
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: BackendException.Unauthorized) {
            throw err
        } catch (err: BackendException.RateLimited) {
            throw err
        } catch (_: BackendException.PermanentProtocol) {
            for (cid in canonicalIds) {
                permanentFailedIds.addAll(canonicalToOriginalIds[cid].orEmpty())
            }
        } catch (_: BackendException) {
            for (cid in canonicalIds) {
                transientFailedIds.addAll(canonicalToOriginalIds[cid].orEmpty())
            }
        } catch (_: IOException) {
            for (cid in canonicalIds) {
                transientFailedIds.addAll(canonicalToOriginalIds[cid].orEmpty())
            }
        }
    }

    private suspend fun executeEditTagWithTokenRefresh(
        account: AccountRecord,
        baseHttpUrl: HttpUrl,
        editUrl: HttpUrl,
        canonicalIds: List<String>,
        addTag: String?,
        removeTag: String?,
    ): EditTagAttemptResult {
        val writeToken = getWriteToken(account, forceRefresh = false)
        val firstAttempt = tryEditTagOnce(
            account = account,
            baseHttpUrl = baseHttpUrl,
            editUrl = editUrl,
            writeToken = writeToken,
            canonicalIds = canonicalIds,
            addTag = addTag,
            removeTag = removeTag,
            allowAuthRefreshOn401 = true,
        )
        if (firstAttempt !is EditTagAttemptResult.BadWriteToken) {
            return firstAttempt
        }

        // Refresh write token T once on 400 / 401 / X-Reader-Google-Bad-Token: true
        writeTokenByAccount.remove(account.id)
        val freshWriteToken = getWriteToken(account, forceRefresh = true)
        val secondAttempt = tryEditTagOnce(
            account = account,
            baseHttpUrl = baseHttpUrl,
            editUrl = editUrl,
            writeToken = freshWriteToken,
            canonicalIds = canonicalIds,
            addTag = addTag,
            removeTag = removeTag,
            allowAuthRefreshOn401 = false,
        )
        return when (secondAttempt) {
            EditTagAttemptResult.BadWriteToken ->
                throw BackendException.Unauthorized(401, "GReader edit-tag rejected refreshed write token")
            else -> secondAttempt
        }
    }

    private suspend fun tryEditTagOnce(
        account: AccountRecord,
        baseHttpUrl: HttpUrl,
        editUrl: HttpUrl,
        writeToken: String,
        canonicalIds: List<String>,
        addTag: String?,
        removeTag: String?,
        allowAuthRefreshOn401: Boolean,
    ): EditTagAttemptResult {
        val buildEditRequest: (String) -> Request = { authToken ->
            val formBuilder = FormBody.Builder()
                .add("T", writeToken)
            if (!addTag.isNullOrBlank()) formBuilder.add("a", addTag)
            if (!removeTag.isNullOrBlank()) formBuilder.add("r", removeTag)
            for (id in canonicalIds) {
                formBuilder.add("i", id)
            }
            Request.Builder()
                .url(editUrl)
                .post(formBuilder.build())
                .apply { attachSameOriginAuth(this, editUrl, baseHttpUrl, authToken) }
                .header("Accept", "text/plain, */*;q=0.8")
                .build()
        }

        return executeAuthenticatedRequest(
            account = account,
            baseHttpUrl = baseHttpUrl,
            allowClientLoginRefresh = allowAuthRefreshOn401,
            onFinal401 = { response ->
                val badTokenHeader = response.header("X-Reader-Google-Bad-Token")
                    ?.trim()
                    ?.equals("true", ignoreCase = true) == true
                if (allowAuthRefreshOn401 || badTokenHeader) {
                    EditTagAttemptResult.BadWriteToken
                } else {
                    throw BackendException.Unauthorized(401, "GReader edit-tag unauthorized (HTTP 401)")
                }
            },
            buildRequest = buildEditRequest,
        ) { response ->
            val badTokenHeader = response.header("X-Reader-Google-Bad-Token")
                ?.trim()
                ?.equals("true", ignoreCase = true) == true
            if (badTokenHeader) {
                return@executeAuthenticatedRequest EditTagAttemptResult.BadWriteToken
            }
            if (response.code == 400) {
                return@executeAuthenticatedRequest if (allowAuthRefreshOn401) {
                    EditTagAttemptResult.BadWriteToken
                } else {
                    val errBody = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                    EditTagAttemptResult.PermanentFailure(400, "GReader edit-tag failed (HTTP 400): ${errBody.take(200)}")
                }
            }
            if (!response.isSuccessful) {
                if (response.code in 400..499 && response.code != 403 && response.code != 429) {
                    val errBody = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES)
                    return@executeAuthenticatedRequest EditTagAttemptResult.PermanentFailure(
                        response.code,
                        "GReader edit-tag failed (HTTP ${response.code}): ${errBody.take(200)}",
                    )
                }
                throwHttpError(response, "GReader edit-tag", MAX_ERROR_BODY_BYTES, ::mapHttpError)
            }
            // Plain-text response handling: accept trimmed "OK" or empty 200 without SharedJson
            val plainBody = BoundedResponseReader.readTruncatedUtf8(response.body, MAX_ERROR_BODY_BYTES).trim()
            when {
                plainBody.isEmpty() || plainBody.equals("OK", ignoreCase = true) -> EditTagAttemptResult.Ok
                plainBody.contains("BadToken", ignoreCase = true) -> EditTagAttemptResult.BadWriteToken
                plainBody.startsWith("Error=", ignoreCase = true) ->
                    EditTagAttemptResult.PermanentFailure(400, "GReader edit-tag returned error: ${plainBody.take(200)}")
                else -> EditTagAttemptResult.Ok
            }
        }
    }

    private suspend fun <T> executeAuthenticatedRequest(
        account: AccountRecord,
        baseHttpUrl: HttpUrl,
        allowClientLoginRefresh: Boolean = true,
        onFinal401: ((Response) -> T)? = null,
        buildRequest: (authToken: String) -> Request,
        onResponse: (Response) -> T,
    ): T {
        val rateLimitKey = rateLimitKeyFor(account, baseHttpUrl)
        var currentToken = resolveAuthToken(account)
        if (currentToken.isBlank()) {
            currentToken = refreshAuthTokenAfter401(account, failedToken = "")
        }

        val firstOutcome = executeLowLevelRequest(
            key = rateLimitKey,
            expectedOrigin = baseHttpUrl,
            buildRequest = { buildRequest(currentToken) },
        ) { response ->
            val badWriteToken = response.header("X-Reader-Google-Bad-Token")
                ?.trim()
                ?.equals("true", ignoreCase = true) == true
            if (response.code == 401 && !badWriteToken && allowClientLoginRefresh) {
                AuthCallResult.NeedsAuthRefresh
            } else if (response.code == 401 && onFinal401 != null) {
                AuthCallResult.Ok(onFinal401(response))
            } else {
                AuthCallResult.Ok(onResponse(response))
            }
        }

        if (firstOutcome is AuthCallResult.Ok) {
            return firstOutcome.value
        }

        val refreshedToken = refreshAuthTokenAfter401(account, failedToken = currentToken)
        return executeLowLevelRequest(
            key = rateLimitKey,
            expectedOrigin = baseHttpUrl,
            buildRequest = { buildRequest(refreshedToken) },
        ) { response ->
            if (response.code == 401) {
                if (onFinal401 != null) {
                    onFinal401(response)
                } else {
                    throwHttpError(response, "GReader unauthorized after re-login", MAX_ERROR_BODY_BYTES) { _, msg ->
                        BackendException.Unauthorized(401, msg)
                    }
                }
            } else {
                onResponse(response)
            }
        }
    }

    private suspend fun refreshAuthTokenAfter401(
        account: AccountRecord,
        failedToken: String,
    ): String {
        val creds = requireGReaderAuth(account)
        val mutex = authMutexByAccount.computeIfAbsent(account.id) { Mutex() }
        return mutex.withLock {
            val latest = resolveAuthToken(account)
            if (latest.isNotBlank() && latest != failedToken) {
                return@withLock latest
            }
            val newToken = clientLogin(
                baseUrl = creds.serverBaseUrl,
                username = creds.username,
                password = creds.password,
                attachLocalProbeTag = false,
            )
            val expectedPrevious = creds.copy(authToken = latest)
            val persisted = credentialsUpdater.updateRefreshedCredentials(
                accountId = account.id,
                expectedPreviousCredentials = expectedPrevious,
                newCredentials = creds.copy(authToken = newToken),
            )
            if (!persisted) {
                cachedAuthTokenByAccount.remove(account.id)
                writeTokenByAccount.remove(account.id)
                throw BackendException.Unauthorized(
                    401,
                    "GReader account credentials changed or removed during token refresh",
                )
            }
            cachedAuthTokenByAccount[account.id] = CachedAuthToken(
                sourceToken = creds.authToken,
                activeToken = newToken,
            )
            writeTokenByAccount.remove(account.id)
            newToken
        }
    }

    private fun resolveAuthToken(account: AccountRecord): String {
        val creds = requireGReaderAuth(account)
        val cached = cachedAuthTokenByAccount[account.id]
        return if (cached != null && cached.sourceToken == creds.authToken) {
            cached.activeToken
        } else {
            creds.authToken
        }
    }

    private suspend fun <T> executeLowLevelRequest(
        key: RateLimitKey?,
        expectedOrigin: HttpUrl,
        buildRequest: () -> Request,
        onResponse: (Response) -> T,
    ): T = rateLimitExecutor.executeMapped(
        key = key,
        buildRequest = {
            val req = buildRequest()
            val builder = req.newBuilder()
                .withSameOriginTag(expectedOrigin)
            if (isLocalOrPrivateHost(expectedOrigin.host)) {
                builder.tag(
                    AuthorizedLocalOriginTag::class.java,
                    AuthorizedLocalOriginTag(expectedOrigin.scheme, expectedOrigin.host, expectedOrigin.port),
                )
            }
            builder.build()
        },
        callFactory = callFactory,
        tooLargeMessage = "Google Reader response too large",
        networkErrorMessage = "Network error contacting Google Reader",
    ) { response ->
        if (!response.request.url.isSameOriginAs(expectedOrigin)) {
            throw BackendException.Unauthorized(
                401,
                "Blocked off-origin redirect from ${expectedOrigin.host} to ${response.request.url.host}",
            )
        }
        onResponse(response)
    }

    private fun buildAuthorizedGet(url: HttpUrl, baseOrigin: HttpUrl, authToken: String): Request =
        Request.Builder()
            .url(url)
            .get()
            .apply { attachSameOriginAuth(this, url, baseOrigin, authToken) }
            .header("Accept", "application/json")
            .build()

    private fun attachSameOriginAuth(
        builder: Request.Builder,
        targetUrl: HttpUrl,
        baseOrigin: HttpUrl,
        authToken: String,
    ) {
        if (targetUrl.isSameOriginAs(baseOrigin) && authToken.isNotBlank()) {
            builder.header("Authorization", "GoogleLogin auth=$authToken")
        }
    }

    private fun requireGReaderAuth(account: AccountRecord): AuthCredentials.GReaderAuth =
        (account.credentials as? AuthCredentials.GReaderAuth)
            ?: throw BackendException.Unauthorized(401, "Missing Google Reader credentials")

    private fun requireBaseHttpUrl(account: AccountRecord): HttpUrl {
        val creds = requireGReaderAuth(account)
        val parsed = creds.serverBaseUrl.trim().trimEnd('/').toHttpUrlOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Google Reader base URL")
        validateBaseOriginSecurity(parsed)
        return parsed
    }

    private fun validateBaseOriginSecurity(baseHttpUrl: HttpUrl) {
        if (baseHttpUrl.scheme.equals("http", ignoreCase = true) &&
            !isAllowedLocalCleartextHost(baseHttpUrl.host)
        ) {
            throw BackendException.PermanentProtocol(
                400,
                "Cleartext HTTP blocked for non-local Google Reader server: ${baseHttpUrl.host}",
            )
        }
    }

    private fun rateLimitKeyFor(account: AccountRecord, baseHttpUrl: HttpUrl): RateLimitKey =
        RateLimitKey.forAccount(account, account.serverHost ?: baseHttpUrl.host)

    private fun mapHttpError(statusCode: Int, message: String): BackendException =
        mapStandardHttpError(statusCode, message)

    internal fun parseClientLoginAuthToken(body: String): String {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching {
                SharedJson.json.decodeFromString(GReaderClientLoginJson.serializer(), trimmed)
            }.getOrNull()
            if (parsed != null) {
                val auth = parsed.auth?.trim()?.takeIf { it.isNotEmpty() }
                if (auth != null) return auth
                val err = parsed.error?.trim()?.takeIf { it.isNotEmpty() }
                throw BackendException.Unauthorized(401, err ?: "Google Reader ClientLogin failed")
            }
        }
        var authLine: String? = null
        var errorLine: String? = null
        for (line in trimmed.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            if (key.equals("Auth", ignoreCase = true) && value.isNotEmpty()) {
                authLine = value
            } else if (key.equals("Error", ignoreCase = true) && value.isNotEmpty()) {
                errorLine = value
            }
        }
        return authLine ?: throw BackendException.Unauthorized(
            401,
            errorLine ?: "Missing Google Reader ClientLogin Auth token",
        )
    }

    private fun extractClientLoginError(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            val jsonErr = runCatching {
                SharedJson.json.decodeFromString(GReaderClientLoginJson.serializer(), trimmed).error
            }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            if (jsonErr != null) return jsonErr
        }
        for (line in trimmed.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            if (line.substring(0, idx).trim().equals("Error", ignoreCase = true)) {
                val err = line.substring(idx + 1).trim()
                if (err.isNotEmpty()) return err
            }
        }
        return null
    }

    companion object {
        const val DEFAULT_IDS_PAGE_SIZE = 1000
        const val CONTENTS_POST_CHUNK_SIZE = 100
        const val CONTENTS_GET_CHUNK_SIZE = 50
        const val EDIT_TAG_CHUNK_SIZE = 100
        const val WRITE_TOKEN_TTL_MS = 15L * 60L * 1000L
        const val MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
        const val MAX_CLIENT_LOGIN_BODY_BYTES = 64 * 1024
        const val MAX_WRITE_TOKEN_BODY_BYTES = 4 * 1024
        const val MAX_ERROR_BODY_BYTES = 8 * 1024
    }
}
