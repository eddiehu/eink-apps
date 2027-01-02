package com.epod.reader.backends.greader

import com.epod.common.BoundedResponseReader
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.readResponseBodyOrThrow
import com.epod.reader.backends.common.throwHttpError
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BulkMutationOutcome
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

internal class GReaderWriteExecutor(
    private val apiClient: GReaderApiClient,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val maxJsonResponseBytes: Int,
) {
    private data class CachedWriteToken(
        val token: String,
        val fetchedAtMs: Long,
        val serverBaseUrl: String,
        val username: String,
    )

    private sealed interface EditTagAttemptResult {
        data object Ok : EditTagAttemptResult
        data object BadWriteToken : EditTagAttemptResult
        data class PermanentFailure(val statusCode: Int, val message: String) : EditTagAttemptResult
    }

    private sealed interface FormWriteAttempt<out T> {
        data class Ok<T>(val value: T) : FormWriteAttempt<T>
        data object BadWriteToken : FormWriteAttempt<Nothing>
    }

    private val writeTokenByAccount = ConcurrentHashMap<AccountId, CachedWriteToken>()

    fun invalidateWriteToken(accountId: AccountId) {
        writeTokenByAccount.remove(accountId)
    }

    suspend fun getWriteToken(
        account: AccountRecord,
        forceRefresh: Boolean = false,
    ): String = withContext(ioDispatcher) {
        val creds = apiClient.requireGReaderAuth(account)
        val baseHttpUrl = apiClient.requireBaseHttpUrl(account)
        if (!forceRefresh) {
            val cached = writeTokenByAccount[account.id]
            if (cached != null &&
                cached.serverBaseUrl == creds.serverBaseUrl &&
                cached.username == creds.username &&
                (nowMs() - cached.fetchedAtMs) in 0L until GReaderApiClient.WRITE_TOKEN_TTL_MS
            ) {
                return@withContext cached.token
            }
        } else {
            writeTokenByAccount.remove(account.id)
        }

        val tokenUrl = "${baseHttpUrl.toString().trimEnd('/')}/reader/api/0/token".toHttpUrl()
        val fetched = apiClient.executeAuthenticatedRequest(
            account = account,
            baseHttpUrl = baseHttpUrl,
            buildRequest = { authToken ->
                Request.Builder()
                    .url(tokenUrl)
                    .get()
                    .apply { apiClient.attachSameOriginAuth(this, tokenUrl, baseHttpUrl, authToken) }
                    .header("Accept", "text/plain, */*;q=0.8")
                    .build()
            },
        ) { response ->
            val body = readResponseBodyOrThrow(
                response = response,
                opName = "GReader write token fetch",
                maxBytes = GReaderApiClient.MAX_WRITE_TOKEN_BODY_BYTES,
                maxErrorBytes = GReaderApiClient.MAX_ERROR_BODY_BYTES,
                errorMapper = apiClient::mapHttpError,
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

    suspend fun editTag(
        account: AccountRecord,
        canonicalToOriginalIds: Map<String, List<String>>,
        addTag: String?,
        removeTag: String?,
    ): BulkMutationOutcome = withContext(ioDispatcher) {
        if (canonicalToOriginalIds.isEmpty()) return@withContext BulkMutationOutcome()
        val baseHttpUrl = apiClient.requireBaseHttpUrl(account)
        val editUrl = "${baseHttpUrl.toString().trimEnd('/')}/reader/api/0/edit-tag".toHttpUrl()

        val succeededIds = LinkedHashSet<String>()
        val permanentFailedIds = LinkedHashSet<String>()
        val transientFailedIds = LinkedHashSet<String>()

        for (chunk in canonicalToOriginalIds.keys.chunked(GReaderApiClient.EDIT_TAG_CHUNK_SIZE)) {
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

    private suspend fun <T> executeFormWriteWithTokenRefresh(
        account: AccountRecord,
        endpointPath: String,
        opName: String,
        acceptHeader: String,
        buildFields: FormBody.Builder.() -> Unit,
        parseBody: (String) -> T,
    ): T {
        val baseHttpUrl = apiClient.requireBaseHttpUrl(account)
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
    ): FormWriteAttempt<T> = apiClient.executeAuthenticatedRequest(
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
                .apply { apiClient.attachSameOriginAuth(this, url, baseHttpUrl, authToken) }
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
            maxErrorBytes = GReaderApiClient.MAX_ERROR_BODY_BYTES,
            errorMapper = apiClient::mapHttpError,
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
                .apply { apiClient.attachSameOriginAuth(this, editUrl, baseHttpUrl, authToken) }
                .header("Accept", "text/plain, */*;q=0.8")
                .build()
        }

        return apiClient.executeAuthenticatedRequest(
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
                    val errBody = BoundedResponseReader.readTruncatedUtf8(
                        response.body,
                        GReaderApiClient.MAX_ERROR_BODY_BYTES,
                    )
                    EditTagAttemptResult.PermanentFailure(400, "GReader edit-tag failed (HTTP 400): ${errBody.take(200)}")
                }
            }
            if (!response.isSuccessful) {
                if (response.code in 400..499 && response.code != 403 && response.code != 429) {
                    val errBody = BoundedResponseReader.readTruncatedUtf8(
                        response.body,
                        GReaderApiClient.MAX_ERROR_BODY_BYTES,
                    )
                    return@executeAuthenticatedRequest EditTagAttemptResult.PermanentFailure(
                        response.code,
                        "GReader edit-tag failed (HTTP ${response.code}): ${errBody.take(200)}",
                    )
                }
                throwHttpError(response, "GReader edit-tag", GReaderApiClient.MAX_ERROR_BODY_BYTES, apiClient::mapHttpError)
            }
            // Plain-text response handling: accept trimmed "OK" or empty 200 without SharedJson
            val plainBody = BoundedResponseReader.readTruncatedUtf8(
                response.body,
                GReaderApiClient.MAX_ERROR_BODY_BYTES,
            ).trim()
            when {
                plainBody.isEmpty() || plainBody.equals("OK", ignoreCase = true) -> EditTagAttemptResult.Ok
                plainBody.contains("BadToken", ignoreCase = true) -> EditTagAttemptResult.BadWriteToken
                plainBody.startsWith("Error=", ignoreCase = true) ->
                    EditTagAttemptResult.PermanentFailure(400, "GReader edit-tag returned error: ${plainBody.take(200)}")
                else -> EditTagAttemptResult.Ok
            }
        }
    }
}
