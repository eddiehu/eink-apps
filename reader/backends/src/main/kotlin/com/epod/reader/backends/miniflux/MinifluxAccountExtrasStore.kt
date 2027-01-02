package com.epod.reader.backends.miniflux

import com.epod.common.isAllowedLocalCleartextHost
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class MinifluxAccountExtrasStore(
    private val accountExtrasStore: AccountExtrasReader,
    private val maxStoredExtraIds: Int,
    private val maxStoredSharedEntryCodes: Int,
) {
    private data class CachedAccountExtrasState(
        val rawJson: String,
        val feedCrawlerKnown: Boolean,
        val crawlerFeedIds: Set<String>,
        val sharedEntryCodes: Map<String, String>,
    )

    private class AccountCrawlerMutationTracker {
        var version: Long = 0L
        var activeFetches: Int = 0
        val overrides: HashMap<String, Pair<Long, Boolean>> = HashMap()
    }

    private class AccountShareMutationTracker {
        var version: Long = 0L
        var activeFetches: Int = 0
        val overrides: MutableMap<String, Long> = HashMap()
    }

    private val accountExtrasMutex = Mutex()
    private val accountExtrasCache = ConcurrentHashMap<AccountId, CachedAccountExtrasState>()
    private val accountCrawlerMutations = HashMap<AccountId, AccountCrawlerMutationTracker>()
    private val accountShareMutations = HashMap<AccountId, AccountShareMutationTracker>()

    fun isFeedAutoFullTextEnabled(
        account: AccountRecord,
        feedId: String,
    ): Boolean? {
        val cleanFeedId = feedId.trim()
        if (cleanFeedId.isEmpty()) return null
        val state = readAccountExtrasState(account.id)
        if (!state.feedCrawlerKnown) return null
        return cleanFeedId in state.crawlerFeedIds
    }

    suspend fun recordFeedCrawlerOverride(
        accountId: AccountId,
        canonicalFeedId: String,
        enabled: Boolean,
    ) {
        accountExtrasMutex.withLock {
            val current = readAccountExtrasState(accountId)
            val nextIds = LinkedHashSet(current.crawlerFeedIds)
            if (enabled) {
                nextIds.add(canonicalFeedId)
            } else {
                nextIds.remove(canonicalFeedId)
            }
            val tracker = accountCrawlerMutations.getOrPut(accountId) { AccountCrawlerMutationTracker() }
            tracker.version += 1L
            tracker.overrides[canonicalFeedId] = tracker.version to enabled
            persistAccountExtrasLocked(
                accountId = accountId,
                feedCrawlerKnown = true,
                crawlerFeedIds = nextIds,
                sharedEntryCodes = current.sharedEntryCodes,
            )
        }
    }

    suspend fun <T> withCrawlerFetch(
        accountId: AccountId,
        block: suspend () -> Pair<T, Set<String>>,
    ): T {
        val preFetchVersion = accountExtrasMutex.withLock {
            val tracker = accountCrawlerMutations.getOrPut(accountId) { AccountCrawlerMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var fetchAccountedFor = false
        return try {
            val (result, fetchedCrawlerFeedIds) = block()
            accountExtrasMutex.withLock {
                fetchAccountedFor = true
                val merged = LinkedHashSet(fetchedCrawlerFeedIds)
                val tracker = accountCrawlerMutations[accountId]
                if (tracker != null) {
                    tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
                    for ((feedIdKey, versionAndEnabled) in tracker.overrides) {
                        val (overrideVersion, enabled) = versionAndEnabled
                        if (overrideVersion > preFetchVersion) {
                            if (enabled) merged.add(feedIdKey) else merged.remove(feedIdKey)
                        }
                    }
                    if (tracker.activeFetches == 0) {
                        tracker.overrides.entries.removeAll { it.value.first <= preFetchVersion }
                    }
                }
                val current = readAccountExtrasState(accountId)
                persistAccountExtrasLocked(
                    accountId = accountId,
                    feedCrawlerKnown = true,
                    crawlerFeedIds = merged,
                    sharedEntryCodes = current.sharedEntryCodes,
                )
            }
            result
        } finally {
            if (!fetchAccountedFor) {
                withContext(NonCancellable) {
                    accountExtrasMutex.withLock {
                        val tracker = accountCrawlerMutations[accountId]
                        if (tracker != null) {
                            tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
                        }
                    }
                }
            }
        }
    }

    fun cachedPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? {
        val canonicalId = remoteId.trim().toLongOrNull()?.takeIf { it > 0L }?.toString() ?: return null
        val state = readAccountExtrasState(account.id)
        val shareCode = state.sharedEntryCodes[canonicalId] ?: return null
        return buildPublicShareUrl(account, shareCode)
    }

    suspend fun recordShareCodeMutation(
        accountId: AccountId,
        canonicalEntryId: String,
        shareCode: String?,
    ) {
        accountExtrasMutex.withLock {
            val current = readAccountExtrasState(accountId)
            val nextCodes = LinkedHashMap(current.sharedEntryCodes)
            if (shareCode != null) {
                nextCodes[canonicalEntryId] = shareCode
            } else {
                nextCodes.remove(canonicalEntryId)
            }
            val tracker = accountShareMutations[accountId]
            if (tracker != null && tracker.activeFetches > 0) {
                tracker.version += 1L
                tracker.overrides[canonicalEntryId] = tracker.version
            }
            persistAccountExtrasLocked(
                accountId = accountId,
                feedCrawlerKnown = current.feedCrawlerKnown,
                crawlerFeedIds = current.crawlerFeedIds,
                sharedEntryCodes = nextCodes,
            )
        }
    }

    suspend fun <T> withShareFetch(
        accountId: AccountId,
        block: suspend () -> Pair<T, Map<String, String?>>,
    ): T {
        val preFetchVersion = accountExtrasMutex.withLock {
            val tracker = accountShareMutations.getOrPut(accountId) { AccountShareMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var shareFetchAccountedFor = false
        return try {
            val (result, observedUpdates) = block()
            accountExtrasMutex.withLock {
                shareFetchAccountedFor = true
                mergeObservedShareCodesLocked(
                    accountId = accountId,
                    preFetchVersion = preFetchVersion,
                    observedUpdates = observedUpdates,
                )
            }
            result
        } finally {
            if (!shareFetchAccountedFor) {
                withContext(NonCancellable) {
                    accountExtrasMutex.withLock {
                        releaseShareFetchLocked(accountId)
                    }
                }
            }
        }
    }

    fun buildPublicShareUrl(
        account: AccountRecord,
        shareCode: String,
    ): String? {
        val cleanCode = sanitizeMinifluxShareCode(shareCode) ?: return null
        val creds = account.credentials as? AuthCredentials.MinifluxAuth ?: return null
        val baseHttpUrl = creds.serverBaseUrl.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
        if (baseHttpUrl.scheme.equals("http", ignoreCase = true) &&
            !isAllowedLocalCleartextHost(baseHttpUrl.host)
        ) {
            return null
        }
        if (baseHttpUrl.username.isNotEmpty() ||
            baseHttpUrl.password.isNotEmpty() ||
            baseHttpUrl.encodedQuery != null ||
            baseHttpUrl.encodedFragment != null
        ) {
            return null
        }
        return baseHttpUrl.newBuilder()
            .addPathSegment("share")
            .addPathSegment(cleanCode)
            .build()
            .toString()
    }

    private fun readAccountExtrasState(accountId: AccountId): CachedAccountExtrasState {
        val raw = accountExtrasStore.getAccountExtrasJson(accountId)
        val cached = accountExtrasCache[accountId]
        if (cached != null && cached.rawJson == raw) {
            return cached
        }
        val decoded = if (raw.isBlank() || raw.trim() == "{}") {
            MinifluxAccountExtras()
        } else {
            runCatching {
                SharedJson.json.decodeFromString(MinifluxAccountExtras.serializer(), raw)
            }.getOrDefault(MinifluxAccountExtras())
        }
        val state = CachedAccountExtrasState(
            rawJson = raw,
            feedCrawlerKnown = decoded.feedCrawlerKnown,
            crawlerFeedIds = decoded.crawlerFeedIds,
            sharedEntryCodes = canonicalizeSharedEntryCodes(decoded.sharedEntryCodes),
        )
        accountExtrasCache[accountId] = state
        return state
    }

    private fun canonicalizeCrawlerFeedIds(rawIds: Collection<String>): LinkedHashSet<String> {
        val sortedValidIds = rawIds.asSequence()
            .mapNotNull { it.trim().toLongOrNull()?.takeIf { id -> id > 0L } }
            .distinct()
            .sorted()
            .take(maxStoredExtraIds)
        val canonical = LinkedHashSet<String>()
        for (id in sortedValidIds) {
            canonical.add(id.toString())
        }
        return canonical
    }

    private fun canonicalizeSharedEntryCodes(rawCodes: Map<String, String>): LinkedHashMap<String, String> {
        val validEntries = LinkedHashMap<Long, String>(rawCodes.size)
        for ((rawId, rawCode) in rawCodes) {
            val id = rawId.trim().toLongOrNull()?.takeIf { it > 0L } ?: continue
            val cleanCode = sanitizeMinifluxShareCode(rawCode) ?: continue
            validEntries[id] = cleanCode
        }
        val kept = if (validEntries.size > maxStoredSharedEntryCodes) {
            validEntries.entries
                .sortedByDescending { it.key }
                .take(maxStoredSharedEntryCodes)
                .sortedBy { it.key }
        } else {
            validEntries.entries.sortedBy { it.key }
        }
        val canonical = LinkedHashMap<String, String>(kept.size)
        for ((id, code) in kept) {
            canonical[id.toString()] = code
        }
        return canonical
    }

    private suspend fun mergeObservedShareCodesLocked(
        accountId: AccountId,
        preFetchVersion: Long,
        observedUpdates: Map<String, String?>,
    ) {
        val current = readAccountExtrasState(accountId)
        val nextCodes = LinkedHashMap(current.sharedEntryCodes)
        val tracker = accountShareMutations[accountId]
        for ((entryIdKey, observedCode) in observedUpdates) {
            val overrideVersion = tracker?.overrides?.get(entryIdKey)
            if (overrideVersion != null && overrideVersion > preFetchVersion) continue
            if (observedCode != null) {
                nextCodes[entryIdKey] = observedCode
            } else {
                nextCodes.remove(entryIdKey)
            }
        }
        if (tracker != null) {
            tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
            if (tracker.activeFetches == 0) {
                tracker.overrides.clear()
                accountShareMutations.remove(accountId)
            }
        }
        val canonicalCodes = canonicalizeSharedEntryCodes(nextCodes)
        if (canonicalCodes != current.sharedEntryCodes) {
            persistAccountExtrasLocked(
                accountId = accountId,
                feedCrawlerKnown = current.feedCrawlerKnown,
                crawlerFeedIds = current.crawlerFeedIds,
                sharedEntryCodes = canonicalCodes,
            )
        }
    }

    private fun releaseShareFetchLocked(accountId: AccountId) {
        val tracker = accountShareMutations[accountId] ?: return
        tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
        if (tracker.activeFetches == 0) {
            tracker.overrides.clear()
            accountShareMutations.remove(accountId)
        }
    }

    private suspend fun persistAccountExtrasLocked(
        accountId: AccountId,
        feedCrawlerKnown: Boolean,
        crawlerFeedIds: Set<String>,
        sharedEntryCodes: Map<String, String>,
    ) {
        val canonicalIds = canonicalizeCrawlerFeedIds(crawlerFeedIds)
        val canonicalCodes = canonicalizeSharedEntryCodes(sharedEntryCodes)
        val encoded = SharedJson.json.encodeToString(
            MinifluxAccountExtras.serializer(),
            MinifluxAccountExtras(
                feedCrawlerKnown = feedCrawlerKnown,
                crawlerFeedIds = canonicalIds,
                sharedEntryCodes = canonicalCodes,
            ),
        )
        accountExtrasStore.setAccountExtrasJson(accountId, encoded)
        accountExtrasCache[accountId] = CachedAccountExtrasState(
            rawJson = encoded,
            feedCrawlerKnown = feedCrawlerKnown,
            crawlerFeedIds = canonicalIds,
            sharedEntryCodes = canonicalCodes,
        )
    }
}
