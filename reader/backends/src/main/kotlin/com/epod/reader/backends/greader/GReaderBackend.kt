package com.epod.reader.backends.greader

import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.NormalizedFeed
import com.epod.reader.backends.model.RemotePageBatch
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import java.util.Locale
import kotlinx.serialization.encodeToString

internal class GReaderBackend(
    private val apiClient: GReaderApiClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxUnreadIdPages: Int = MAX_UNREAD_ID_PAGES,
    private val maxStoredExtraIds: Int = MAX_STORED_EXTRA_IDS,
) {
    fun feedCapabilities(): BackendCapabilities = FEED_CAPABILITIES

    fun asFeedBackend(): FeedBackend = object : FeedBackend {
        override val capabilities: BackendCapabilities = FEED_CAPABILITIES

        override suspend fun syncFeed(
            account: AccountRecord,
            syncState: TabSyncState?,
            forceFullSync: Boolean,
            feedWindowCutoffMs: Long,
            syncCycleId: String?,
            sharedMinWatermark: String?,
            includeRawBookUrlsInDelta: Boolean,
            onProgress: ((loaded: Int, total: Int) -> Unit)?,
            knownLocalFeedRemoteIds: Set<String>,
            onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
        ): BackendSyncResult<NormalizedDocument> =
            this@GReaderBackend.syncFeed(
                account = account,
                syncState = syncState,
                forceFullSync = forceFullSync,
                feedWindowCutoffMs = feedWindowCutoffMs,
                onProgress = onProgress,
                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
                onHtmlChunk = onHtmlChunk,
            )

        override suspend fun loadMoreFeedHistory(
            account: AccountRecord,
            syncState: TabSyncState,
            knownRemoteIds: Set<String>,
            localFeedCount: Int,
        ): RemotePageBatch<NormalizedDocument> =
            this@GReaderBackend.loadMoreFeedHistory(
                account = account,
                syncState = syncState,
                knownRemoteIds = knownRemoteIds,
            )

        override suspend fun bulkSetSeen(
            account: AccountRecord,
            remoteIds: List<String>,
            seen: Boolean,
        ): BulkMutationOutcome =
            this@GReaderBackend.bulkSetSeen(account = account, remoteIds = remoteIds, seen = seen)

        override suspend fun setFavorite(
            account: AccountRecord,
            remoteId: String,
            isFavorite: Boolean,
            knownOpaqueTagsJson: String,
        ): String =
            this@GReaderBackend.setFavorite(
                account = account,
                remoteId = remoteId,
                isFavorite = isFavorite,
                knownOpaqueTagsJson = knownOpaqueTagsJson,
            )

        override suspend fun fetchArticleHtml(
            account: AccountRecord,
            remoteId: String,
        ): NormalizedDocument? =
            this@GReaderBackend.fetchArticleHtml(account = account, remoteId = remoteId)

        override suspend fun fetchArticlesHtmlByIds(
            account: AccountRecord,
            remoteIds: List<String>,
        ): List<NormalizedDocument> =
            this@GReaderBackend.fetchArticlesHtmlByIds(account = account, remoteIds = remoteIds)
    }

    suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
        knownLocalFeedRemoteIds: Set<String> = emptySet(),
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument> {
        val syncStartedMs = nowMs()
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)
        val baseServerUrl = (account.credentials as? AuthCredentials.GReaderAuth)?.serverBaseUrl

        val subsById = fetchSubscriptionsMap(account, baseServerUrl)

        val unreadStream = apiClient.fetchItemIds(
            account = account,
            streamId = STREAM_READING_LIST,
            excludeStreamId = STATE_READ,
            maxPages = maxUnreadIdPages,
            oldestFirst = true,
        )
        val unreadOrderedRefs = unreadStream.ids.sortedWith(
            compareBy<GReaderItemRefDto> {
                it.timestampUsec?.trim()?.toLongOrNull() ?: Long.MAX_VALUE
            },
        )
        val unreadIds = LinkedHashSet<String>(unreadOrderedRefs.size)
        for (ref in unreadOrderedRefs) {
            GReaderIdCodec.tryCanonicalizeItemId(ref.id)?.let(unreadIds::add)
        }
        val knownLocalCanonical = knownLocalFeedRemoteIds.mapNotNullTo(HashSet(knownLocalFeedRemoteIds.size)) {
            GReaderIdCodec.tryCanonicalizeItemId(it)
        }

        val starredStream = apiClient.fetchItemIds(
            account = account,
            streamId = STATE_STARRED,
            maxPages = MAX_STARRED_ID_PAGES,
        )
        val starredIds = LinkedHashSet<String>(starredStream.ids.size)
        for (ref in starredStream.ids) {
            GReaderIdCodec.tryCanonicalizeItemId(ref.id)?.let(starredIds::add)
        }

        val isBootstrapOrFull = forceFullSync ||
            syncState == null ||
            !syncState.backfillCompleted ||
            syncState.lastSyncWatermark.isNullOrBlank()

        val prevWatermarkMs = IsoTimestamps.parseEpochMs(syncState?.lastSyncWatermark)
        val otSeconds = if (isBootstrapOrFull) {
            val cutoffMs = feedWindowCutoffMs.takeIf { it > 0L }
                ?: (syncStartedMs - THIRTY_DAYS_MS).coerceAtLeast(0L)
            (cutoffMs / 1_000L).coerceAtLeast(0L)
        } else {
            val baseSec = if (prevWatermarkMs > 0L) prevWatermarkMs / 1_000L else (syncStartedMs - THIRTY_DAYS_MS) / 1_000L
            (baseSec - INCREMENTAL_OVERLAP_SEC).coerceAtLeast(0L)
        }

        val readStream = apiClient.fetchItemIds(
            account = account,
            streamId = STATE_READ,
            oldestTimeSec = otSeconds,
            maxPages = MAX_READ_ID_PAGES,
        )
        val readIds = LinkedHashSet<String>(readStream.ids.size)
        for (ref in readStream.ids) {
            GReaderIdCodec.tryCanonicalizeItemId(ref.id)?.let(readIds::add)
        }

        val idsToFetch = LinkedHashSet<String>()
        if (isBootstrapOrFull) {
            for (cid in unreadIds) {
                if (cid !in knownLocalCanonical) {
                    idsToFetch.add(cid)
                }
            }
            idsToFetch.addAll(readIds)
        } else {
            val prevExtras = decodeTabSyncExtras(syncState?.providerExtrasJson)
            if (prevExtras.initialized) {
                val thresholdUsec = if (prevWatermarkMs > 0L) {
                    (prevWatermarkMs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L) * 1_000L
                } else {
                    0L
                }
                for (ref in unreadOrderedRefs) {
                    val cid = GReaderIdCodec.tryCanonicalizeItemId(ref.id) ?: continue
                    val refUsec = ref.timestampUsec?.trim()?.toLongOrNull() ?: 0L
                    val isMissingLocally = if (knownLocalCanonical.isNotEmpty()) {
                        cid !in knownLocalCanonical
                    } else {
                        cid !in prevExtras.lastUnreadIds
                    }
                    if (isMissingLocally || (thresholdUsec > 0L && refUsec >= thresholdUsec)) {
                        idsToFetch.add(cid)
                    }
                }
                for (cid in starredIds) {
                    if (cid !in prevExtras.lastStarredIds) {
                        idsToFetch.add(cid)
                    }
                }
            } else {
                for (cid in unreadIds) {
                    if (cid !in knownLocalCanonical) {
                        idsToFetch.add(cid)
                    }
                }
                idsToFetch.addAll(starredIds)
            }
            idsToFetch.addAll(readIds)
        }

        val normalized = ArrayList<NormalizedDocument>(idsToFetch.size)
        if (idsToFetch.isNotEmpty()) {
            val list = idsToFetch.toList()
            val total = list.size
            var fetchedCount = 0
            onProgress?.invoke(0, total)
            for (chunkIds in list.chunked(GReaderApiClient.CONTENTS_POST_CHUNK_SIZE)) {
                val chunkItems = apiClient.fetchItemContents(account, chunkIds)
                val mappedChunk = chunkItems.map { item ->
                    mapItemToNormalized(
                        item = item,
                        subsById = subsById,
                        unreadIds = unreadIds,
                        starredIds = starredIds,
                        readIds = readIds,
                        unreadIdsComplete = !unreadStream.truncated,
                    )
                }
                if (onHtmlChunk != null && mappedChunk.isNotEmpty()) {
                    onHtmlChunk(mappedChunk)
                }
                for (doc in mappedChunk) {
                    normalized.add(
                        if (onHtmlChunk != null && doc.htmlContent != null) {
                            doc.copy(htmlContent = null)
                        } else {
                            doc
                        },
                    )
                }
                fetchedCount += chunkItems.size
                onProgress?.invoke(fetchedCount, maxOf(fetchedCount, total))
            }
        }

        // Only mark history initialized when bootstrap/full returned a continuation; if ot=30d exhausted
        // without continuation, leave historyInitialized = false so Load More can still walk older read items.
        val initHistoryFromBootstrap = isBootstrapOrFull && !readStream.nextContinuation.isNullOrBlank()

        val feedTruncated = isBootstrapOrFull && (unreadStream.truncated || readStream.truncated)
        return BackendSyncResult(
            items = normalized,
            authoritativeLocations = if (isBootstrapOrFull && !feedTruncated) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            truncatedLocations = if (feedTruncated) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            nextHistoryCursor = if (initHistoryFromBootstrap) readStream.nextContinuation else null,
            historyInitialized = initHistoryFromBootstrap,
            historyExhausted = false,
            updatedExtrasJson = encodeTabSyncExtras(unreadIds, starredIds),
            syncWatermarkIsoOrMs = watermarkIso,
            authoritativeUnreadRemoteIds = if (!unreadStream.truncated) unreadIds else null,
            authoritativeStarredRemoteIds = if (!starredStream.truncated) starredIds else null,
        )
    }

    suspend fun loadMoreFeedHistory(
        account: AccountRecord,
        syncState: TabSyncState,
        knownRemoteIds: Set<String>,
    ): RemotePageBatch<NormalizedDocument> {
        if (syncState.historyPaginationInitialized &&
            (syncState.historyExhausted || syncState.historyCursor.isNullOrBlank())
        ) {
            return RemotePageBatch(items = emptyList(), nextCursor = null)
        }
        val baseServerUrl = (account.credentials as? AuthCredentials.GReaderAuth)?.serverBaseUrl
        val subsById = fetchSubscriptionsMap(account, baseServerUrl)
        val knownCanonical = knownRemoteIds.mapNotNullTo(HashSet()) { GReaderIdCodec.tryCanonicalizeItemId(it) }

        val candidateNewIds = LinkedHashSet<String>()
        var cursor: String? = syncState.historyCursor?.trim()?.takeIf { it.isNotEmpty() }
        val seenCursors = HashSet<String>().apply {
            cursor?.let(::add)
        }
        var pagesWalked = 0
        while (pagesWalked < MAX_HISTORY_CATCHUP_PAGES) {
            val stream = apiClient.fetchItemIds(
                account = account,
                streamId = STATE_READ,
                startContinuation = cursor,
                countPerPage = LOAD_MORE_PAGE_SIZE,
                maxPages = 1,
            )
            pagesWalked++
            for (ref in stream.ids) {
                val cid = GReaderIdCodec.tryCanonicalizeItemId(ref.id) ?: continue
                if (cid !in knownCanonical) {
                    candidateNewIds.add(cid)
                }
            }
            cursor = stream.nextContinuation
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.takeIf { seenCursors.add(it) }
            if (candidateNewIds.isNotEmpty() || cursor == null) {
                break
            }
        }

        if (candidateNewIds.isEmpty()) {
            return RemotePageBatch(items = emptyList(), nextCursor = cursor)
        }
        val items = apiClient.fetchItemContents(account, candidateNewIds.toList())
        val mapped = items.map { item ->
            mapItemToNormalized(
                item = item,
                subsById = subsById,
                unreadIds = emptySet(),
                starredIds = emptySet(),
                readIds = candidateNewIds,
                unreadIdsComplete = false,
            )
        }
        return RemotePageBatch(
            items = mapped,
            nextCursor = cursor,
        )
    }

    suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome {
        val canonicalToOriginals = LinkedHashMap<String, MutableList<String>>()
        val permanentInvalid = LinkedHashSet<String>()
        for (raw in remoteIds) {
            val cid = GReaderIdCodec.tryCanonicalizeItemId(raw)
            if (cid == null) {
                permanentInvalid.add(raw)
            } else {
                canonicalToOriginals.getOrPut(cid) { ArrayList(1) }.add(raw)
            }
        }
        val apiOutcome = apiClient.editTag(
            account = account,
            canonicalToOriginalIds = canonicalToOriginals,
            addTag = if (seen) STATE_READ else null,
            removeTag = if (seen) null else STATE_READ,
        )
        return if (permanentInvalid.isEmpty()) {
            apiOutcome
        } else {
            apiOutcome.copy(
                permanentFailedRemoteIds = apiOutcome.permanentFailedRemoteIds + permanentInvalid,
            )
        }
    }

    suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String {
        val canonicalId = GReaderIdCodec.tryCanonicalizeItemId(remoteId)
            ?: throw BackendException.PermanentProtocol(400, "Invalid Google Reader item id: $remoteId")
        val outcome = apiClient.editTag(
            account = account,
            canonicalToOriginalIds = mapOf(canonicalId to listOf(remoteId)),
            addTag = if (isFavorite) STATE_STARRED else null,
            removeTag = if (isFavorite) null else STATE_STARRED,
        )
        if (remoteId in outcome.permanentFailedRemoteIds) {
            throw BackendException.PermanentProtocol(400, "Failed to update Google Reader favorite for $remoteId")
        }
        if (remoteId in outcome.transientFailedRemoteIds) {
            throw BackendException.TransientServer(503, "Transient failure updating Google Reader favorite for $remoteId")
        }
        return knownOpaqueTagsJson
    }

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument? {
        val canonicalId = GReaderIdCodec.tryCanonicalizeItemId(remoteId) ?: return null
        val item = apiClient.fetchItemContents(account, listOf(canonicalId)).firstOrNull() ?: return null
        val mapped = mapItemToNormalized(
            item = item,
            subsById = emptyMap(),
            unreadIds = emptySet(),
            starredIds = emptySet(),
            readIds = emptySet(),
            unreadIdsComplete = false,
        )
        return mapped.takeIf { !it.htmlContent.isNullOrBlank() }
    }

    suspend fun fetchArticlesHtmlByIds(
        account: AccountRecord,
        remoteIds: List<String>,
    ): List<NormalizedDocument> {
        val canonicalIds = remoteIds.asSequence()
            .mapNotNull { GReaderIdCodec.tryCanonicalizeItemId(it) }
            .distinct()
            .toList()
        if (canonicalIds.isEmpty()) return emptyList()
        return apiClient.fetchItemContents(account, canonicalIds).mapNotNull { item ->
            val mapped = mapItemToNormalized(
                item = item,
                subsById = emptyMap(),
                unreadIds = emptySet(),
                starredIds = emptySet(),
                readIds = emptySet(),
                unreadIdsComplete = false,
            )
            mapped.takeIf { !it.htmlContent.isNullOrBlank() }
        }
    }

    private suspend fun fetchSubscriptionsMap(
        account: AccountRecord,
        baseServerUrl: String?,
    ): Map<String, NormalizedFeed> {
        val subs = apiClient.listSubscriptions(account)
        val map = LinkedHashMap<String, NormalizedFeed>(subs.size)
        for (sub in subs) {
            val cleanTitle = PlainTextSanitizer.sanitizeSourceName(sub.title).ifEmpty { "Feed" }
            val homeUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.htmlUrl)
            val iconUrl = resolveExternalHttpUrl(sub.iconUrl, baseServerUrl)
            map[sub.id] = NormalizedFeed(
                feedId = sub.id,
                title = cleanTitle,
                homeUrl = homeUrl,
                iconUrl = iconUrl,
            )
        }
        return map
    }

    private fun mapItemToNormalized(
        item: GReaderItemDto,
        subsById: Map<String, NormalizedFeed>,
        unreadIds: Set<String>,
        starredIds: Set<String>,
        readIds: Set<String>,
        unreadIdsComplete: Boolean,
    ): NormalizedDocument {
        val canonicalId = GReaderIdCodec.canonicalizeItemId(item.id)
        val hasReadCategory = item.categories.any { it.endsWith("/state/com.google/read") }
        val hasStarredCategory = item.categories.any { it.endsWith("/state/com.google/starred") }

        val isSeen = when {
            canonicalId in unreadIds -> false
            hasReadCategory || canonicalId in readIds -> true
            unreadIdsComplete -> true
            else -> false
        }
        val isFavorite = hasStarredCategory || (canonicalId in starredIds)

        val publishedSecOrMs = item.published?.takeIf { it > 0L }?.let { raw ->
            if (raw < 100_000_000_000L) raw * 1_000L else raw
        } ?: 0L
        val crawlMs = item.crawlTimeMsec?.let(IsoTimestamps::parseEpochMs)?.takeIf { it > 0L } ?: 0L
        val usecMs = item.timestampUsec?.trim()?.toLongOrNull()?.div(1_000L)?.takeIf { it > 0L } ?: 0L
        val resolvedPublishedMs = publishedSecOrMs.takeIf { it > 0L } ?: crawlMs.takeIf { it > 0L } ?: usecMs
        val resolvedAddedMs = crawlMs.takeIf { it > 0L } ?: usecMs.takeIf { it > 0L } ?: resolvedPublishedMs

        val rawHtml = item.content?.content?.takeIf { it.isNotBlank() }
            ?: item.summary?.content?.takeIf { it.isNotBlank() }
        val rawUrl = item.canonical.firstOrNull { !it.href.isNullOrBlank() }?.href
            ?: item.alternate.firstOrNull { !it.href.isNullOrBlank() }?.href
        val sourceUrl = PlainTextSanitizer.sanitizeHttpUrl(rawUrl)

        val originStreamId = item.origin?.streamId?.trim()?.takeIf { it.isNotEmpty() }
        val sub = originStreamId?.let(subsById::get)
        val sourceName = PlainTextSanitizer.sanitizeSourceName(sub?.title ?: item.origin?.title)
            .ifEmpty { "Feed" }
        val feedHomeUrl = sub?.homeUrl ?: PlainTextSanitizer.sanitizeHttpUrl(item.origin?.htmlUrl)
        val cleanTitle = PlainTextSanitizer.sanitizeTitle(item.title).ifEmpty { "Untitled Article" }
        val cleanAuthor = PlainTextSanitizer.sanitizeAuthor(item.author)
        val cleanSummary = PlainTextSanitizer.sanitizeSummary(item.summary?.content ?: item.content?.content)
        val approxWords = PlainTextSanitizer.estimateWordCount(rawHtml ?: item.summary?.content)
        val readingMinutes = PlainTextSanitizer.estimateReadingMinutes(approxWords)

        return NormalizedDocument(
            remoteId = canonicalId,
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            title = cleanTitle,
            author = cleanAuthor,
            sourceName = sourceName,
            summary = cleanSummary,
            wordCount = approxWords,
            readingMinutes = readingMinutes,
            coverUrl = null,
            sourceUrl = sourceUrl,
            htmlContent = rawHtml,
            isFullTextContent = false,
            extractedContentUrl = null,
            isSeen = isSeen,
            readingProgress = 0f,
            isFavorite = isFavorite,
            remoteUpdatedAtMs = maxOf(resolvedPublishedMs, resolvedAddedMs),
            addedAtMs = resolvedAddedMs,
            publishedAtMs = resolvedPublishedMs,
            lastMovedAtMs = 0L,
            opaqueTagsJson = "[]",
            feedId = originStreamId,
            feedHomeUrl = feedHomeUrl,
            sourceIconUrl = sub?.iconUrl,
        )
    }

    private fun decodeTabSyncExtras(rawJson: String?): GReaderTabSyncExtras {
        if (rawJson.isNullOrBlank() || rawJson.trim() == "{}") return GReaderTabSyncExtras()
        val decoded = runCatching {
            SharedJson.json.decodeFromString(GReaderTabSyncExtras.serializer(), rawJson)
        }.getOrNull() ?: return GReaderTabSyncExtras()
        if (!decoded.initialized) return decoded
        return decoded.copy(
            lastUnreadIds = decoded.lastUnreadIds.mapNotNullTo(HashSet(decoded.lastUnreadIds.size)) {
                decodeStoredItemId(it)
            },
            lastStarredIds = decoded.lastStarredIds.mapNotNullTo(HashSet(decoded.lastStarredIds.size)) {
                decodeStoredItemId(it)
            },
        )
    }

    private fun decodeStoredItemId(raw: String): String? {
        val trimmed = raw.trim().takeIf { it.isNotEmpty() } ?: return null
        val body = if (trimmed.startsWith(GReaderIdCodec.ITEM_PREFIX, ignoreCase = true)) {
            trimmed.substring(GReaderIdCodec.ITEM_PREFIX.length).trim()
        } else {
            trimmed
        }
        if (CANONICAL_HEX_BODY_REGEX.matches(body)) {
            return "${GReaderIdCodec.ITEM_PREFIX}${body.lowercase(Locale.US)}"
        }
        return GReaderIdCodec.tryCanonicalizeItemId(trimmed)
    }

    private fun encodeTabSyncExtras(unreadIds: Set<String>, starredIds: Set<String>): String {
        val cappedUnread = unreadIds
            .asSequence()
            .take(maxStoredExtraIds)
            .map { it.removePrefix(GReaderIdCodec.ITEM_PREFIX) }
            .toSet()
        val cappedStarred = starredIds
            .asSequence()
            .take(maxStoredExtraIds)
            .map { it.removePrefix(GReaderIdCodec.ITEM_PREFIX) }
            .toSet()
        return SharedJson.json.encodeToString(
            GReaderTabSyncExtras.serializer(),
            GReaderTabSyncExtras(
                initialized = true,
                lastUnreadIds = cappedUnread,
                lastStarredIds = cappedStarred,
            ),
        )
    }

    companion object {
        const val STREAM_READING_LIST = "user/-/state/com.google/reading-list"
        const val STATE_READ = "user/-/state/com.google/read"
        const val STATE_STARRED = "user/-/state/com.google/starred"

        private const val THIRTY_DAYS_MS = 30L * 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_SEC = 120L
        private const val INCREMENTAL_OVERLAP_MS = 120_000L
        internal const val MAX_UNREAD_ID_PAGES = 20
        private const val MAX_STARRED_ID_PAGES = 5
        private const val MAX_READ_ID_PAGES = 3
        private const val MAX_HISTORY_CATCHUP_PAGES = 5
        private const val LOAD_MORE_PAGE_SIZE = 100
        internal const val MAX_STORED_EXTRA_IDS = 20_000
        private val CANONICAL_HEX_BODY_REGEX = Regex("^(?:[0-9a-fA-F]{16}|[0-9a-fA-F]{24})$")

        val FEED_CAPABILITIES = BackendCapabilities(
            supportsRemoteProgressSync = false,
            canMoveFromFeedInPlace = false,
            supportsManualFullTextFetch = false,
            supportsReadingSessions = false,
            supportsLoadMoreHistory = true,
            supportsArchive = false,
            supportsFavorites = true,
            supportsFavicons = true,
            supportsSaveUrl = false,
        )
    }
}
