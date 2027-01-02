package com.epod.reader.data.favicon

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import com.epod.eink.storage.BoundedMemoryCache
import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.epod.reader.data.content.CacheFailureMarkers
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.AppPreferences

/**
 * Favicon memory + disk cache coordinator:
 * - Isolated `filesDir/favicons/` directory with `.mono.png`, `.color_icon.png`, and `.fail` markers
 * - `1 MB` RAM LRU (`BoundedMemoryCache`), `<= 1,000` disk files with deterministic LRU eviction
 * - Single-flight cancellation-isolated `Deferred` coalescing + `Semaphore(4)` network cap
 * - Google `s2/favicons` default-globe self-healing probe (30d TTL, `24h` invalid / `60s` transient backoff)
 * - Offline sibling fallback, `24h` permanent `.fail` vs `60s` reconnect-cleared transient cooldown
 * - Race-free monotonic `writeEpoch` orphan pruning
 */
class FaviconCacheRepository(
    private val faviconsDir: File,
    private val assetDownloader: AssetDownloader,
    private val accountStore: AccountStore,
    private val appPreferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val colorModeProvider: () -> Boolean = { false },
    private val googleFaviconBaseUrl: String = FaviconKeyResolver.DEFAULT_GOOGLE_FAVICON_BASE_URL,
    private val faviconTranscoder: (ByteArray, Boolean) -> ByteArray? = FaviconImageTranscoder::transcodeToFaviconPng,
    private val bitmapDecoder: (ByteArray, Boolean) -> Bitmap? = FaviconImageTranscoder.DEFAULT_BITMAP_DECODER,
    private val darkPlateDetector: (Bitmap) -> Boolean = FaviconImageTranscoder::needsLightPlateOnDark,
    private val maxDiskFiles: Int = MAX_FAVICON_DISK_FILES,
) {
    init {
        require(maxDiskFiles > 0) { "maxDiskFiles must be positive: $maxDiskFiles" }
    }

    private data class InFlightKey(
        val cacheKey: String,
        val colorMode: Boolean,
        val generation: Long,
    )

    private data class SourceOutcome(
        val favicon: FaviconBitmap?,
        val hasCachedEntry: Boolean,
        val newlyCached: Boolean = false,
        val permanentFailed: Boolean = false,
    )

    private sealed interface FetchOutcome {
        data class Success(val rawBytes: ByteArray) : FetchOutcome
        data object PermanentFailure : FetchOutcome
        data object TransientFailure : FetchOutcome
    }

    val isColorMode: Boolean
        get() = colorModeProvider()

    private val _cacheVersionFlow = MutableStateFlow(0)
    val cacheVersionFlow: StateFlow<Int> = _cacheVersionFlow.asStateFlow()

    private val cacheGeneration = AtomicLong(0L)
    private val failStateGeneration = AtomicLong(0L)
    private val diskStore = FaviconDiskStore(
        faviconsDir = faviconsDir,
        maxDiskFiles = maxDiskFiles,
        nowMs = nowMs,
    )
    private val memoryBitmapCache = BoundedMemoryCache<String, FaviconBitmap>(
        maxBytes = MAX_FAVICON_MEMORY_BYTES,
    ) { entry ->
        runCatching { entry.bitmap.allocationByteCount }.getOrDefault(0).coerceAtLeast(1)
    }

    private val inFlightLock = Any()
    private val inFlight = HashMap<InFlightKey, Deferred<SourceOutcome>>()
    private val fetchSemaphore = Semaphore(MAX_CONCURRENT_FAVICON_FETCHES)
    private val googleProbeMutex = Mutex()
    private var probeBackoffUntilMs: Long = 0L

    private data class KnownFailEntry(
        val expiresAtMs: Long,
        val checkedModeMask: Int,
    )

    private val knownFailedKeys = ConcurrentHashMap<String, KnownFailEntry>()
    private val transientCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val transientNoSiblingModeMask = ConcurrentHashMap<String, Int>()
    private val lastConnected = AtomicBoolean(networkMonitor.isOnline)
    private val cacheClearLock = Any()

    private val usesDefaultBitmapDecoder: Boolean =
        bitmapDecoder === FaviconImageTranscoder.DEFAULT_BITMAP_DECODER

    internal fun inFlightCountForTest(): Int = synchronized(inFlightLock) { inFlight.size }

    fun currentWriteEpoch(): Long = diskStore.currentWriteEpoch()

    fun totalDiskBytes(): Long = diskStore.totalDiskBytes()

    fun peekCachedBitmap(doc: ReaderDocumentEntity): FaviconBitmap? {
        if (doc.kind != DocumentKinds.ARTICLE) return null
        val colorMode = isColorMode
        val spec = FaviconKeyResolver.resolve(doc)
        return peekCachedBitmapForSpec(spec, colorMode)
    }

    fun peekCachedBitmapForSubscription(
        subscription: FeedSubscriptionEntity,
        providerId: String,
    ): FaviconBitmap? {
        val spec = FaviconKeyResolver.resolveForSubscription(subscription, providerId)
        return peekCachedBitmapForSpec(spec, isColorMode)
    }

    suspend fun getOrLoadFaviconForSubscription(
        subscription: FeedSubscriptionEntity,
        providerId: String,
    ): FaviconBitmap? {
        val colorMode = isColorMode
        val spec = FaviconKeyResolver.resolveForSubscription(subscription, providerId)
        if (spec.orderedCacheKeys.isEmpty()) return null
        peekCachedBitmapForSpec(spec, colorMode)?.let { return it }
        val (favicon, newlyCached) = resolveSpecInternal(spec, colorMode)
        if (newlyCached) {
            _cacheVersionFlow.update { it + 1 }
        }
        return favicon
    }

    suspend fun loadFaviconsForSubscriptions(
        subscriptions: List<FeedSubscriptionEntity>,
        providerId: String,
    ): Map<String, FaviconBitmap?> {
        if (subscriptions.isEmpty()) return emptyMap()
        val colorMode = isColorMode
        val specByFeedId = LinkedHashMap<String, FaviconSpec>(subscriptions.size)
        val result = LinkedHashMap<String, FaviconBitmap?>(subscriptions.size)
        val missingSpecsByBatchKey = LinkedHashMap<String, FaviconSpec>()

        for (sub in subscriptions) {
            val spec = FaviconKeyResolver.resolveForSubscription(sub, providerId)
            specByFeedId[sub.feedId] = spec
            val hit = peekCachedBitmapForSpec(spec, colorMode)
            if (hit != null) {
                result[sub.feedId] = hit
            } else if (spec.orderedCacheKeys.isEmpty()) {
                result[sub.feedId] = null
            } else {
                missingSpecsByBatchKey.putIfAbsent(spec.stableBatchKey, spec)
            }
        }

        if (missingSpecsByBatchKey.isNotEmpty()) {
            val resolvedByBatchKey = coroutineScope {
                missingSpecsByBatchKey.values.map { spec ->
                    async {
                        val (favicon, _) = resolveSpecInternal(spec, colorMode)
                        spec.stableBatchKey to favicon
                    }
                }.awaitAll().toMap()
            }
            for (sub in subscriptions) {
                if (sub.feedId !in result) {
                    val spec = specByFeedId.getValue(sub.feedId)
                    result[sub.feedId] = resolvedByBatchKey[spec.stableBatchKey]
                }
            }
        }
        return result
    }

    private fun peekCachedBitmapForSpec(spec: FaviconSpec, colorMode: Boolean): FaviconBitmap? {
        val tier1 = spec.tier1
        if (tier1 != null) {
            memoryBitmapCache.get(memoryKey(tier1.cacheKey, colorMode))?.let { return it }
        }
        val tier2 = spec.tier2 ?: return null
        val now = nowMs()
        val canPeekTier2 = tier1 == null ||
            isKnownFailedAnyMode(tier1.cacheKey, now) ||
            isInTransientCooldown(tier1.cacheKey, now)
        return if (canPeekTier2) {
            memoryBitmapCache.get(memoryKey(tier2.cacheKey, colorMode))
        } else {
            null
        }
    }

    suspend fun getOrLoadFavicon(doc: ReaderDocumentEntity): FaviconBitmap? {
        if (doc.kind != DocumentKinds.ARTICLE) return null
        val colorMode = isColorMode
        val spec = FaviconKeyResolver.resolve(doc)
        if (spec.orderedCacheKeys.isEmpty()) return null
        peekCachedBitmapForSpec(spec, colorMode)?.let { return it }
        val (favicon, newlyCached) = resolveSpecInternal(spec, colorMode)
        if (newlyCached) {
            _cacheVersionFlow.update { it + 1 }
        }
        return favicon
    }

    suspend fun loadFaviconsForPage(docs: List<ReaderDocumentEntity>): Map<String, FaviconBitmap?> {
        val articles = docs.filter { it.kind == DocumentKinds.ARTICLE }
        if (articles.isEmpty()) return emptyMap()

        val colorMode = isColorMode
        val specByDocId = LinkedHashMap<String, FaviconSpec>(articles.size)
        val result = LinkedHashMap<String, FaviconBitmap?>(articles.size)
        val missingSpecsByBatchKey = LinkedHashMap<String, FaviconSpec>()

        for (doc in articles) {
            val spec = FaviconKeyResolver.resolve(doc)
            specByDocId[doc.id] = spec
            val hit = peekCachedBitmapForSpec(spec, colorMode)
            if (hit != null) {
                result[doc.id] = hit
            } else if (spec.orderedCacheKeys.isEmpty()) {
                result[doc.id] = null
            } else {
                missingSpecsByBatchKey.putIfAbsent(spec.stableBatchKey, spec)
            }
        }

        if (missingSpecsByBatchKey.isNotEmpty()) {
            val resolvedByBatchKey = coroutineScope {
                missingSpecsByBatchKey.values.map { spec ->
                    async {
                        val (favicon, _) = resolveSpecInternal(spec, colorMode)
                        spec.stableBatchKey to favicon
                    }
                }.awaitAll().toMap()
            }
            for (doc in articles) {
                if (doc.id !in result) {
                    val spec = specByDocId.getValue(doc.id)
                    result[doc.id] = resolvedByBatchKey[spec.stableBatchKey]
                }
            }
        }
        return result
    }

    suspend fun prefetchForDocs(
        docs: List<ReaderDocumentEntity>,
        maxCount: Int = MAX_SYNC_FAVICON_PREFETCH,
        shouldContinue: () -> Boolean = { true },
    ) = withContext(ioDispatcher) {
        if (maxCount <= 0 || docs.isEmpty()) return@withContext
        if (!refreshConnectivityEdge() || !shouldContinue()) return@withContext

        val colorMode = isColorMode
        val now = nowMs()
        val uniqueSpecs = LinkedHashMap<String, FaviconSpec>()
        for (doc in docs) {
            if (doc.kind != DocumentKinds.ARTICLE) continue
            val spec = FaviconKeyResolver.resolve(doc)
            if (spec.orderedCacheKeys.isEmpty()) continue
            uniqueSpecs.putIfAbsent(spec.stableBatchKey, spec)
        }
        if (uniqueSpecs.isEmpty()) return@withContext

        val pendingSpecs = ArrayList<FaviconSpec>(minOf(uniqueSpecs.size, maxCount))
        for (spec in uniqueSpecs.values) {
            if (pendingSpecs.size >= maxCount) break
            if (shouldPrefetchSpec(spec, colorMode, now)) {
                pendingSpecs.add(spec)
            }
        }
        if (pendingSpecs.isEmpty()) return@withContext

        val newlyCachedCount = AtomicInteger(0)
        val nextIndex = AtomicInteger(0)
        val workerCount = minOf(MAX_CONCURRENT_FAVICON_FETCHES, pendingSpecs.size)
        coroutineScope {
            repeat(workerCount) {
                launch(ioDispatcher) {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (!shouldContinue() || !refreshConnectivityEdge()) break
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= pendingSpecs.size) break
                        val spec = pendingSpecs[idx]
                        val (_, newlyCached) = resolveSpecInternal(spec, colorMode)
                        if (newlyCached) {
                            newlyCachedCount.incrementAndGet()
                        }
                    }
                }
            }
        }

        if (newlyCachedCount.get() > 0) {
            _cacheVersionFlow.update { it + 1 }
        }
    }

    private fun shouldPrefetchSpec(
        spec: FaviconSpec,
        colorMode: Boolean,
        now: Long,
    ): Boolean {
        val tier1 = spec.tier1
        if (tier1 != null) {
            if (hasActiveDiskFile(tier1.cacheKey, colorMode)) {
                return false
            }
            if (!isKnownFailedForMode(tier1.cacheKey, colorMode, now) &&
                !hasFreshFailMarkerForKey(tier1.cacheKey, colorMode, now) &&
                !isInTransientCooldown(tier1.cacheKey, now)
            ) {
                return true
            }
        }
        val tier2 = spec.tier2 ?: return false
        return !hasActiveDiskFile(tier2.cacheKey, colorMode) &&
            !isKnownFailedForMode(tier2.cacheKey, colorMode, now) &&
            !hasFreshFailMarkerForKey(tier2.cacheKey, colorMode, now) &&
            !isInTransientCooldown(tier2.cacheKey, now)
    }

    fun clearMemoryCache() {
        memoryBitmapCache.clear()
    }

    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            memoryBitmapCache.clear()
        }
    }

    fun clearGReaderAuthCooldowns(accountId: AccountId) {
        val prefix = "greader:${accountId.value}:"
        synchronized(cacheClearLock) {
            failStateGeneration.incrementAndGet()
            transientCooldownUntilMs.keys.removeIf { it.startsWith(prefix) }
            transientNoSiblingModeMask.keys.removeIf { it.startsWith(prefix) }
        }
    }

    suspend fun clearFailureMarkers() = withContext(ioDispatcher) {
        diskStore.clearFailureMarkers {
            synchronized(cacheClearLock) {
                failStateGeneration.incrementAndGet()
                knownFailedKeys.clear()
                transientCooldownUntilMs.clear()
                transientNoSiblingModeMask.clear()
            }
        }
    }

    suspend fun pruneOrphanedFavicons(
        activeSafeStems: Set<String>,
        preserveEpochAfter: Long = Long.MAX_VALUE,
    ) = withContext(ioDispatcher) {
        val beforeMemCount = memoryBitmapCache.entryCount
        val deletedDiskFiles = diskStore.pruneOrphanedFavicons(
            activeSafeStems = activeSafeStems,
            preserveEpochAfter = preserveEpochAfter,
        ) { survivingStems ->
            memoryBitmapCache.retainIf { memKey ->
                memKey.substringAfter(':') in survivingStems
            }
            val now = nowMs()
            knownFailedKeys.entries.removeIf { (key, entry) ->
                entry.expiresAtMs <= now || SafeKey.toSafeFileStem(key) !in survivingStems
            }
            transientCooldownUntilMs.entries.removeIf { (key, exp) ->
                exp <= now || SafeKey.toSafeFileStem(key) !in activeSafeStems
            }
            transientNoSiblingModeMask.keys.removeIf { key ->
                !transientCooldownUntilMs.containsKey(key)
            }
        }
        if (deletedDiskFiles > 0 || memoryBitmapCache.entryCount < beforeMemCount) {
            _cacheVersionFlow.update { it + 1 }
        }
    }

    suspend fun clearCache() {
        val activeJobs: List<Deferred<SourceOutcome>>
        synchronized(cacheClearLock) {
            cacheGeneration.incrementAndGet()
            failStateGeneration.incrementAndGet()
            memoryBitmapCache.clear()
            knownFailedKeys.clear()
            transientCooldownUntilMs.clear()
            transientNoSiblingModeMask.clear()
        }
        synchronized(inFlightLock) {
            activeJobs = inFlight.values.toList()
            inFlight.clear()
        }
        for (job in activeJobs) {
            job.cancel()
        }
        withContext(ioDispatcher) {
            diskStore.clearAllDiskFiles {
                synchronized(cacheClearLock) {
                    failStateGeneration.incrementAndGet()
                    memoryBitmapCache.clear()
                    knownFailedKeys.clear()
                    transientCooldownUntilMs.clear()
                    transientNoSiblingModeMask.clear()
                }
            }
        }
        _cacheVersionFlow.update { it + 1 }
    }

    private suspend fun resolveSpecInternal(
        spec: FaviconSpec,
        colorMode: Boolean,
    ): Pair<FaviconBitmap?, Boolean> {
        refreshConnectivityEdge()
        val expectedGen = cacheGeneration.get()
        var newlyCached = false

        val tier1 = spec.tier1
        if (tier1 != null) {
            memoryBitmapCache.get(memoryKey(tier1.cacheKey, colorMode))?.let {
                return it to newlyCached
            }
            val now = nowMs()
            val skipTier1 = isKnownFailedForMode(tier1.cacheKey, colorMode, now) ||
                hasKnownNoSiblingInTransientCooldown(tier1.cacheKey, colorMode, now)
            if (!skipTier1) {
                val tier1Guard = resolveRemoteTier1AccountIfAllowed(tier1)
                if (tier1Guard.allowed) {
                    val outcome = resolveSingleSourceCoalesced(
                        source = tier1,
                        resolvedAccount = tier1Guard.account,
                        colorMode = colorMode,
                        expectedGen = expectedGen,
                    )
                    newlyCached = newlyCached || outcome.newlyCached
                    if (outcome.hasCachedEntry) {
                        return outcome.favicon to newlyCached
                    }
                    if (cacheGeneration.get() != expectedGen) {
                        return null to newlyCached
                    }
                }
            }
        }

        val tier2 = spec.tier2 ?: return null to newlyCached
        memoryBitmapCache.get(memoryKey(tier2.cacheKey, colorMode))?.let {
            return it to newlyCached
        }
        val nowTier2 = nowMs()
        if (isKnownFailedForMode(tier2.cacheKey, colorMode, nowTier2) ||
            hasKnownNoSiblingInTransientCooldown(tier2.cacheKey, colorMode, nowTier2)
        ) {
            return null to newlyCached
        }
        val tier2Outcome = resolveSingleSourceCoalesced(
            source = tier2,
            resolvedAccount = null,
            colorMode = colorMode,
            expectedGen = expectedGen,
        )
        newlyCached = newlyCached || tier2Outcome.newlyCached
        return tier2Outcome.favicon to newlyCached
    }

    private data class Tier1AccountCheck(
        val allowed: Boolean,
        val account: AccountRecord? = null,
    )

    private fun resolveRemoteTier1AccountIfAllowed(source: FaviconSource.RemoteUrl): Tier1AccountCheck {
        val account = source.accountId?.let { accountStore.accountFor(AccountId(it)) }
        if (source.includeAccountAuthIfSameOrigin &&
            (account == null || account.provider != ProviderType.GREADER)
        ) {
            return Tier1AccountCheck(allowed = false)
        }
        if (source.isLocalOrPrivateOrigin) {
            val parsed = source.url.toHttpUrlOrNull() ?: return Tier1AccountCheck(allowed = false)
            val accountOrigin = (account?.credentials as? AuthCredentials.GReaderAuth)
                ?.serverBaseUrl
                ?.toHttpUrlOrNull()
                ?: return Tier1AccountCheck(allowed = false)
            val sameOrigin = parsed.scheme == accountOrigin.scheme &&
                parsed.host.equals(accountOrigin.host, ignoreCase = true) &&
                parsed.port == accountOrigin.port
            if (!sameOrigin || !accountStore.isLocalOriginAllowed(parsed.scheme, parsed.host, parsed.port)) {
                return Tier1AccountCheck(allowed = false)
            }
        }
        return Tier1AccountCheck(
            allowed = true,
            account = if (source.includeAccountAuthIfSameOrigin || source.isLocalOrPrivateOrigin) account else null,
        )
    }

    private suspend fun resolveSingleSourceCoalesced(
        source: FaviconSource,
        resolvedAccount: AccountRecord?,
        colorMode: Boolean,
        expectedGen: Long,
    ): SourceOutcome {
        if (cacheGeneration.get() != expectedGen) {
            return SourceOutcome(favicon = null, hasCachedEntry = false)
        }
        val memKey = memoryKey(source.cacheKey, colorMode)
        memoryBitmapCache.get(memKey)?.let { cached ->
            return SourceOutcome(favicon = cached, hasCachedEntry = true, newlyCached = false)
        }

        val key = InFlightKey(
            cacheKey = source.cacheKey,
            colorMode = colorMode,
            generation = expectedGen,
        )
        val deferred = synchronized(inFlightLock) {
            val existing = inFlight[key]?.takeIf { it.isActive }
            if (existing != null) {
                existing
            } else {
                lateinit var self: Deferred<SourceOutcome>
                self = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                    try {
                        resolveSingleSourceInternal(
                            source = source,
                            resolvedAccount = resolvedAccount,
                            colorMode = colorMode,
                            expectedGen = expectedGen,
                        )
                    } finally {
                        synchronized(inFlightLock) {
                            if (inFlight[key] === self) {
                                inFlight.remove(key)
                            }
                        }
                    }
                }
                inFlight[key] = self
                self.start()
                self
            }
        }
        return try {
            deferred.await()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            SourceOutcome(favicon = null, hasCachedEntry = false)
        }
    }

    private suspend fun resolveSingleSourceInternal(
        source: FaviconSource,
        resolvedAccount: AccountRecord?,
        colorMode: Boolean,
        expectedGen: Long,
    ): SourceOutcome {
        if (cacheGeneration.get() != expectedGen) {
            return SourceOutcome(favicon = null, hasCachedEntry = false)
        }
        val memKey = memoryKey(source.cacheKey, colorMode)
        memoryBitmapCache.get(memKey)?.let { cached ->
            return SourceOutcome(favicon = cached, hasCachedEntry = true, newlyCached = false)
        }

        val activeFile = runCatching { cachedFileFor(source.cacheKey, colorMode) }.getOrNull()
            ?: return SourceOutcome(favicon = null, hasCachedEntry = false)
        val failFile = runCatching { failMarkerFileFor(source.cacheKey) }.getOrNull()
            ?: return SourceOutcome(favicon = null, hasCachedEntry = false)

        val existingBytes = readBoundedFileBytes(activeFile)
        if (existingBytes != null) {
            val decoded = bitmapDecoder(existingBytes, colorMode)
            if (decoded != null) {
                val favicon = wrapFaviconBitmap(decoded, colorMode)
                touchDiskFileIfStale(activeFile)
                putMemoryBitmapIfCurrent(memKey, favicon, expectedGen)
                return SourceOutcome(favicon = favicon, hasCachedEntry = true, newlyCached = false)
            }
            if (!FaviconImageTranscoder.isAndroidBitmapRuntimeAvailable &&
                usesDefaultBitmapDecoder &&
                FaviconImageTranscoder.isLikelySupportedPayload(existingBytes)
            ) {
                touchDiskFileIfStale(activeFile)
                return SourceOutcome(favicon = null, hasCachedEntry = true, newlyCached = false)
            }
            deleteCorruptActiveFile(activeFile, expectedGen)
        }

        val now = nowMs()
        val failGenBeforeRead = failStateGeneration.get()
        CacheFailureMarkers.freshUntilMs(failFile, now, FAILURE_MARKER_TTL_MS)?.let { expiresAt ->
            markKeyFailedIfCurrent(source.cacheKey, colorMode, expiresAt, expectedGen, failGenBeforeRead)
            return SourceOutcome(favicon = null, hasCachedEntry = false, permanentFailed = true)
        }

        val cooldownFailGen = failStateGeneration.get()
        if (isInTransientCooldown(source.cacheKey, now) || !refreshConnectivityEdge()) {
            val siblingFavicon = tryDecodeSiblingFallback(source.cacheKey, colorMode, expectedGen)
            if (siblingFavicon == null && isInTransientCooldown(source.cacheKey, now)) {
                markTransientNoSiblingIfCurrent(source.cacheKey, colorMode, expectedGen, cooldownFailGen)
            }
            return SourceOutcome(
                favicon = siblingFavicon,
                hasCachedEntry = siblingFavicon != null,
                newlyCached = false,
            )
        }

        val defaultGlobeSha256 = if (source is FaviconSource.GoogleFaviconHost) {
            ensureGoogleDefaultGlobeSha256(colorMode)
        } else {
            null
        }
        currentCoroutineContext().ensureActive()
        if (cacheGeneration.get() != expectedGen) {
            return SourceOutcome(favicon = null, hasCachedEntry = false)
        }

        val fetchOutcome = fetchSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            if (cacheGeneration.get() != expectedGen) {
                return@withPermit null
            }
            if (!refreshConnectivityEdge() || isInTransientCooldown(source.cacheKey, nowMs())) {
                return@withPermit FetchOutcome.TransientFailure
            }
            val targetUrl = when (source) {
                is FaviconSource.RemoteUrl -> source.url
                is FaviconSource.GoogleFaviconHost -> source.buildUrl(googleFaviconBaseUrl)
            }
            fetchSourceBytes(
                source = source,
                targetUrl = targetUrl,
                resolvedAccount = resolvedAccount,
            )
        } ?: return SourceOutcome(favicon = null, hasCachedEntry = false)

        currentCoroutineContext().ensureActive()
        if (cacheGeneration.get() != expectedGen) {
            return SourceOutcome(favicon = null, hasCachedEntry = false)
        }

        return when (fetchOutcome) {
            FetchOutcome.TransientFailure -> {
                val transientFailGen = failStateGeneration.get()
                val siblingFavicon = tryDecodeSiblingFallback(source.cacheKey, colorMode, expectedGen)
                if (siblingFavicon == null && isInTransientCooldown(source.cacheKey, nowMs())) {
                    markTransientNoSiblingIfCurrent(source.cacheKey, colorMode, expectedGen, transientFailGen)
                }
                SourceOutcome(
                    favicon = siblingFavicon,
                    hasCachedEntry = siblingFavicon != null,
                    newlyCached = false,
                )
            }

            FetchOutcome.PermanentFailure -> {
                writeFailMarkerAndMarkKnown(source.cacheKey, colorMode, failFile, expectedGen)
                SourceOutcome(favicon = null, hasCachedEntry = false, permanentFailed = true)
            }

            is FetchOutcome.Success -> {
                val rawBytes = fetchOutcome.rawBytes
                if (rawBytes.isEmpty()) {
                    writeFailMarkerAndMarkKnown(source.cacheKey, colorMode, failFile, expectedGen)
                    return SourceOutcome(favicon = null, hasCachedEntry = false, permanentFailed = true)
                }
                if (source is FaviconSource.GoogleFaviconHost && defaultGlobeSha256 != null) {
                    val rawSha256 = sha256Hex(rawBytes)
                    if (rawSha256 == defaultGlobeSha256) {
                        writeFailMarkerAndMarkKnown(source.cacheKey, colorMode, failFile, expectedGen)
                        return SourceOutcome(favicon = null, hasCachedEntry = false, permanentFailed = true)
                    }
                }
                if (rawBytes.size > MAX_FAVICON_DOWNLOAD_BYTES ||
                    IcoDecoder.isXmlOrTextMarkupPrefix(rawBytes)
                ) {
                    writeFailMarkerAndMarkKnown(source.cacheKey, colorMode, failFile, expectedGen)
                    return SourceOutcome(favicon = null, hasCachedEntry = false, permanentFailed = true)
                }
                val pngBytes = faviconTranscoder(rawBytes, colorMode)
                if (pngBytes == null || pngBytes.isEmpty() || pngBytes.size > MAX_FAVICON_DOWNLOAD_BYTES) {
                    writeFailMarkerAndMarkKnown(source.cacheKey, colorMode, failFile, expectedGen)
                    return SourceOutcome(favicon = null, hasCachedEntry = false, permanentFailed = true)
                }

                val written = writeFaviconBytesLocked(
                    cacheKey = source.cacheKey,
                    destFile = activeFile,
                    staleFailFile = failFile,
                    bytes = pngBytes,
                    expectedGen = expectedGen,
                )
                if (!written) {
                    return SourceOutcome(favicon = null, hasCachedEntry = false)
                }

                val decoded = bitmapDecoder(pngBytes, colorMode)
                val favicon = decoded?.let { wrapFaviconBitmap(it, colorMode) }
                if (favicon != null) {
                    putMemoryBitmapIfCurrent(memKey, favicon, expectedGen)
                }
                SourceOutcome(
                    favicon = favicon,
                    hasCachedEntry = true,
                    newlyCached = true,
                )
            }
        }
    }

    private suspend fun fetchSourceBytes(
        source: FaviconSource,
        targetUrl: String,
        resolvedAccount: AccountRecord?,
    ): FetchOutcome {
        val includeAuth = source is FaviconSource.RemoteUrl && source.includeAccountAuthIfSameOrigin
        val allowLocalOriginAccount = source is FaviconSource.RemoteUrl && source.isLocalOrPrivateOrigin
        val accountForCall = if (includeAuth || allowLocalOriginAccount) resolvedAccount else null
        return try {
            val bytes = assetDownloader.fetchRawBytes(
                url = targetUrl,
                maxBytes = MAX_FAVICON_DOWNLOAD_BYTES,
                account = accountForCall,
                includeAccountAuthIfSameOrigin = includeAuth,
            )
            FetchOutcome.Success(bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: BackendException.Unauthorized) {
            transientCooldownUntilMs[source.cacheKey] = nowMs() + TRANSIENT_COOLDOWN_MS
            FetchOutcome.TransientFailure
        } catch (err: BackendException.RateLimited) {
            val cooldownMs = (err.retryAfterMs ?: TRANSIENT_COOLDOWN_MS).coerceIn(5_000L, 300_000L)
            transientCooldownUntilMs[source.cacheKey] = nowMs() + cooldownMs
            FetchOutcome.TransientFailure
        } catch (_: BackendException.TransientServer) {
            transientCooldownUntilMs[source.cacheKey] = nowMs() + TRANSIENT_COOLDOWN_MS
            FetchOutcome.TransientFailure
        } catch (_: BackendException.Network) {
            transientCooldownUntilMs[source.cacheKey] = nowMs() + TRANSIENT_COOLDOWN_MS
            FetchOutcome.TransientFailure
        } catch (_: IOException) {
            transientCooldownUntilMs[source.cacheKey] = nowMs() + TRANSIENT_COOLDOWN_MS
            FetchOutcome.TransientFailure
        } catch (_: BackendException.PermanentProtocol) {
            FetchOutcome.PermanentFailure
        } catch (_: BackendException.Deleted) {
            FetchOutcome.PermanentFailure
        }
    }

    private suspend fun ensureGoogleDefaultGlobeSha256(colorMode: Boolean): String? {
        val nowFast = nowMs()
        val fastSha = appPreferences.getGoogleDefaultFaviconSha256()
        val fastCheckedAt = appPreferences.getGoogleDefaultFaviconCheckedAtMs()
        if (!fastSha.isNullOrBlank() &&
            fastCheckedAt > 0L &&
            (nowFast - fastCheckedAt) in 0L until GOOGLE_DEFAULT_GLOBE_TTL_MS
        ) {
            return fastSha
        }

        return googleProbeMutex.withLock {
            val now = nowMs()
            val cachedSha = appPreferences.getGoogleDefaultFaviconSha256()
            val checkedAt = appPreferences.getGoogleDefaultFaviconCheckedAtMs()
            if (!cachedSha.isNullOrBlank() &&
                checkedAt > 0L &&
                (now - checkedAt) in 0L until GOOGLE_DEFAULT_GLOBE_TTL_MS
            ) {
                return@withLock cachedSha
            }
            if (!refreshConnectivityEdge() || now < probeBackoffUntilMs) {
                return@withLock cachedSha
            }

            val probeUrl = "${googleFaviconBaseUrl.trimEnd('/')}/s2/favicons?domain=nxdomain.invalid&sz=${FaviconImageTranscoder.FAVICON_TARGET_SIZE_PX}"
            val probeBytes = try {
                assetDownloader.fetchRawBytes(
                    url = probeUrl,
                    maxBytes = MAX_FAVICON_DOWNLOAD_BYTES,
                    account = null,
                    includeAccountAuthIfSameOrigin = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (err: BackendException.RateLimited) {
                val backoff = (err.retryAfterMs ?: TRANSIENT_PROBE_BACKOFF_MS).coerceIn(5_000L, 300_000L)
                probeBackoffUntilMs = now + backoff
                return@withLock cachedSha
            } catch (_: BackendException.Network) {
                probeBackoffUntilMs = now + TRANSIENT_PROBE_BACKOFF_MS
                return@withLock cachedSha
            } catch (_: BackendException.TransientServer) {
                probeBackoffUntilMs = now + TRANSIENT_PROBE_BACKOFF_MS
                return@withLock cachedSha
            } catch (_: IOException) {
                probeBackoffUntilMs = now + TRANSIENT_PROBE_BACKOFF_MS
                return@withLock cachedSha
            } catch (_: BackendException.PermanentProtocol) {
                probeBackoffUntilMs = now + INVALID_PROBE_BACKOFF_MS
                return@withLock cachedSha
            } catch (_: BackendException.Deleted) {
                probeBackoffUntilMs = now + INVALID_PROBE_BACKOFF_MS
                return@withLock cachedSha
            } catch (_: BackendException) {
                probeBackoffUntilMs = now + INVALID_PROBE_BACKOFF_MS
                return@withLock cachedSha
            }

            val validProbe = probeBytes.isNotEmpty() &&
                probeBytes.size <= MAX_FAVICON_DOWNLOAD_BYTES &&
                !IcoDecoder.isXmlOrTextMarkupPrefix(probeBytes) &&
                faviconTranscoder(probeBytes, colorMode) != null
            if (!validProbe) {
                probeBackoffUntilMs = now + INVALID_PROBE_BACKOFF_MS
                return@withLock cachedSha
            }

            val newSha = sha256Hex(probeBytes)
            appPreferences.setGoogleDefaultFaviconCache(sha256 = newSha, checkedAtMs = now)
            probeBackoffUntilMs = 0L
            newSha
        }
    }

    private fun wrapFaviconBitmap(decoded: Bitmap, colorMode: Boolean): FaviconBitmap =
        FaviconBitmap(
            bitmap = decoded,
            needsLightPlateOnDark = colorMode && darkPlateDetector(decoded),
        )

    private fun tryDecodeSiblingFallback(
        cacheKey: String,
        activeColorMode: Boolean,
        expectedGen: Long,
    ): FaviconBitmap? {
        if (cacheGeneration.get() != expectedGen) return null
        val siblingFile = runCatching { cachedFileFor(cacheKey, !activeColorMode) }.getOrNull() ?: return null
        val siblingBytes = readBoundedFileBytes(siblingFile) ?: return null
        val bytesToDecode = if (!activeColorMode) {
            // Re-transcode transparent .color_icon.png over #FFFFFF so E-Ink Night Mode never renders un-composited alpha on #000000.
            faviconTranscoder(siblingBytes, false) ?: return null
        } else {
            siblingBytes
        }
        val decoded = bitmapDecoder(bytesToDecode, activeColorMode) ?: return null
        return wrapFaviconBitmap(decoded, activeColorMode)
    }

    private suspend fun writeFaviconBytesLocked(
        cacheKey: String,
        destFile: File,
        staleFailFile: File,
        bytes: ByteArray,
        expectedGen: Long,
    ): Boolean = diskStore.writeFaviconBytesLocked(
        destFile = destFile,
        staleFailFile = staleFailFile,
        bytes = bytes,
        isGenerationCurrent = { cacheGeneration.get() == expectedGen },
        onAfterAtomicWriteLocked = {
            synchronized(cacheClearLock) {
                failStateGeneration.incrementAndGet()
                knownFailedKeys.remove(cacheKey)
                transientCooldownUntilMs.remove(cacheKey)
                transientNoSiblingModeMask.remove(cacheKey)
            }
        },
        onEvictedStemsLocked = ::retainMemoryCacheAfterDiskEviction,
    )

    private suspend fun writeFailMarkerAndMarkKnown(
        cacheKey: String,
        colorMode: Boolean,
        failFile: File,
        expectedGen: Long,
    ) {
        diskStore.writeFailMarkerLocked(
            failFile = failFile,
            isGenerationCurrent = { cacheGeneration.get() == expectedGen },
            onAfterTimestampWrittenLocked = { now ->
                markKeyFailedIfCurrent(
                    cacheKey = cacheKey,
                    colorMode = colorMode,
                    expiresAtMs = now + FAILURE_MARKER_TTL_MS,
                    expectedGen = expectedGen,
                    expectedFailGen = failStateGeneration.get(),
                )
            },
            onEvictedStemsLocked = ::retainMemoryCacheAfterDiskEviction,
        )
    }

    private suspend fun deleteCorruptActiveFile(
        file: File,
        expectedGen: Long,
    ) {
        diskStore.deleteCorruptActiveFile(
            file = file,
            isGenerationCurrent = { cacheGeneration.get() == expectedGen },
        )
    }

    private fun retainMemoryCacheAfterDiskEviction(
        evictedStems: Set<String>,
        survivingStems: Set<String>,
    ) {
        memoryBitmapCache.retainIf { memKey ->
            val stem = memKey.substringAfter(':')
            stem !in evictedStems || stem in survivingStems
        }
    }

    private fun putMemoryBitmapIfCurrent(
        memKey: String,
        favicon: FaviconBitmap,
        expectedGen: Long,
    ) {
        synchronized(cacheClearLock) {
            if (cacheGeneration.get() == expectedGen) {
                memoryBitmapCache.put(memKey, favicon)
            }
        }
    }

    private fun modeBit(colorMode: Boolean): Int = if (colorMode) 2 else 1

    private fun isKnownFailedAnyMode(cacheKey: String, now: Long): Boolean {
        val entry = knownFailedKeys[cacheKey] ?: return false
        if (now >= entry.expiresAtMs) {
            knownFailedKeys.remove(cacheKey, entry)
            return false
        }
        return true
    }

    private fun isKnownFailedForMode(cacheKey: String, colorMode: Boolean, now: Long): Boolean {
        val entry = knownFailedKeys[cacheKey] ?: return false
        if (now >= entry.expiresAtMs) {
            knownFailedKeys.remove(cacheKey, entry)
            return false
        }
        return (entry.checkedModeMask and modeBit(colorMode)) != 0
    }

    private fun markKeyFailedIfCurrent(
        cacheKey: String,
        colorMode: Boolean,
        expiresAtMs: Long,
        expectedGen: Long,
        expectedFailGen: Long,
    ) {
        synchronized(cacheClearLock) {
            if (cacheGeneration.get() == expectedGen && failStateGeneration.get() == expectedFailGen) {
                val bit = modeBit(colorMode)
                knownFailedKeys.compute(cacheKey) { _, existing ->
                    if (existing != null && existing.expiresAtMs > expiresAtMs) {
                        existing.copy(checkedModeMask = existing.checkedModeMask or bit)
                    } else if (existing != null && existing.expiresAtMs == expiresAtMs) {
                        existing.copy(checkedModeMask = existing.checkedModeMask or bit)
                    } else {
                        KnownFailEntry(expiresAtMs = expiresAtMs, checkedModeMask = bit)
                    }
                }
            }
        }
    }

    private fun hasKnownNoSiblingInTransientCooldown(
        cacheKey: String,
        colorMode: Boolean,
        now: Long,
    ): Boolean = isInTransientCooldown(cacheKey, now) &&
        ((transientNoSiblingModeMask[cacheKey] ?: 0) and modeBit(colorMode)) != 0

    private fun markTransientNoSiblingIfCurrent(
        cacheKey: String,
        colorMode: Boolean,
        expectedGen: Long,
        expectedFailGen: Long,
    ) {
        synchronized(cacheClearLock) {
            if (cacheGeneration.get() == expectedGen &&
                failStateGeneration.get() == expectedFailGen &&
                isInTransientCooldown(cacheKey, nowMs())
            ) {
                val bit = modeBit(colorMode)
                transientNoSiblingModeMask.merge(cacheKey, bit) { prev, next -> prev or next }
            }
        }
    }

    private fun refreshConnectivityEdge(): Boolean {
        val online = networkMonitor.isOnline
        if (!online) {
            lastConnected.set(false)
        } else if (lastConnected.compareAndSet(false, true)) {
            synchronized(cacheClearLock) {
                failStateGeneration.incrementAndGet()
                transientCooldownUntilMs.clear()
                transientNoSiblingModeMask.clear()
            }
        }
        return online
    }

    private fun isInTransientCooldown(cacheKey: String, now: Long = nowMs()): Boolean {
        refreshConnectivityEdge()
        val until = transientCooldownUntilMs[cacheKey] ?: return false
        if (now >= until) {
            if (transientCooldownUntilMs.remove(cacheKey, until)) {
                transientNoSiblingModeMask.remove(cacheKey)
            }
            return false
        }
        return true
    }

    private fun memoryKey(cacheKey: String, colorMode: Boolean): String {
        val stem = SafeKey.toSafeFileStem(cacheKey)
        return if (colorMode) "color:$stem" else "mono:$stem"
    }

    private fun cachedFileFor(cacheKey: String, colorMode: Boolean): File =
        diskStore.cachedFileFor(cacheKey, colorMode)

    private fun failMarkerFileFor(cacheKey: String): File =
        diskStore.failMarkerFileFor(cacheKey)

    private fun hasActiveDiskFile(cacheKey: String, colorMode: Boolean): Boolean =
        diskStore.hasActiveDiskFile(cacheKey, colorMode)

    private fun hasFreshFailMarkerForKey(cacheKey: String, colorMode: Boolean, now: Long): Boolean {
        val file = runCatching { failMarkerFileFor(cacheKey) }.getOrNull() ?: return false
        val expectedGen = cacheGeneration.get()
        val expectedFailGen = failStateGeneration.get()
        val expiresAt = CacheFailureMarkers.freshUntilMs(file, now, FAILURE_MARKER_TTL_MS) ?: return false
        markKeyFailedIfCurrent(cacheKey, colorMode, expiresAt, expectedGen, expectedFailGen)
        return true
    }

    private fun readBoundedFileBytes(file: File): ByteArray? =
        diskStore.readBoundedFileBytes(file)

    private fun touchDiskFileIfStale(file: File) {
        diskStore.touchDiskFileIfStale(file)
    }

    companion object {
        const val MAX_FAVICON_MEMORY_BYTES = 1024 * 1024
        const val MAX_FAVICON_DISK_FILES = 1_000
        const val MAX_CONCURRENT_FAVICON_FETCHES = 4
        const val MAX_SYNC_FAVICON_PREFETCH = 40
        const val FAILURE_MARKER_TTL_MS = CacheFailureMarkers.FAILURE_MARKER_TTL_MS
        const val TRANSIENT_COOLDOWN_MS = 60_000L
        const val GOOGLE_DEFAULT_GLOBE_TTL_MS = 30L * 24L * 3_600_000L
        const val INVALID_PROBE_BACKOFF_MS = 24L * 3_600_000L
        const val TRANSIENT_PROBE_BACKOFF_MS = 60_000L
        const val LRU_TOUCH_THROTTLE_MS = 6L * 3_600_000L

        const val FAIL_MARKER_SUFFIX = ".fail"
        const val EINK_FAVICON_SUFFIX = FaviconImageTranscoder.EINK_FAVICON_SUFFIX
        const val COLOR_FAVICON_SUFFIX = FaviconImageTranscoder.COLOR_FAVICON_SUFFIX
        const val MAX_FAVICON_DOWNLOAD_BYTES = FaviconImageTranscoder.MAX_FAVICON_DOWNLOAD_BYTES
    }
}
