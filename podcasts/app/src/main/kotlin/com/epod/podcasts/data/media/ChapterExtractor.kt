package com.epod.podcasts.data.media

import com.epod.eink.storage.BoundedMemoryCache
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesResponse
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueuedEpisodeEntity

data class EpisodeNotesTarget(
    val episodeUuid: String,
    val podcastUuid: String,
    val localAudioPath: String? = null,
)

data class EpisodeNotesAndChapters(
    val episodeUuid: String,
    val showNotes: ParsedShowNotes,
    val chapters: List<ChapterEntity>,
    val hasTransientFailure: Boolean = false,
)

/**
 * 3-tier chapter & show-notes resolver cached in SQLite + bounded per-podcast in-memory LRU:
 * 1. Podcasting 2.0 JSON chapters (`chapters_url` or inline `chapters` from Pocket Casts show notes)
 * 2. Embedded media chapters (`CHAP` ID3v2 frames in MP3 or `chpl` boxes in MP4/M4A)
 * 3. Sanitized HTML show notes with tappable `mm:ss` / `hh:mm:ss` timestamp spans
 */
class ChapterExtractor(
    private val api: PocketCastsApi,
    private val localStore: PodcastLocalStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxShowNotesLruEntries: Int = MAX_SHOW_NOTES_LRU_ENTRIES,
    private val maxShowNotesLruBytes: Int = MAX_SHOW_NOTES_LRU_BYTES,
    private val isLoggedInProvider: () -> Boolean = { true },
    persistenceMutex: Mutex? = null,
) {
    private data class CachedPodcastShowNotes(
        val episodesByUuid: Map<String, ShowNotesEpisodeDto>,
        val approxBytes: Int,
    )

    @Volatile
    private var activePersistenceMutex: Mutex? = persistenceMutex

    private val showNotesCacheLock = Any()
    private val cacheGeneration = AtomicLong(0L)

    internal fun bindPersistenceMutexIfUnset(mutex: Mutex) {
        if (activePersistenceMutex == null) {
            activePersistenceMutex = mutex
        }
    }

    private suspend inline fun persistIfCurrent(
        expectedGen: Long,
        crossinline block: suspend () -> Unit,
    ): Boolean {
        val mutex = activePersistenceMutex
        return if (mutex != null) {
            mutex.withLock {
                if (isLoggedInProvider() && cacheGeneration.get() == expectedGen) {
                    block()
                    true
                } else {
                    false
                }
            }
        } else {
            if (isLoggedInProvider() && cacheGeneration.get() == expectedGen) {
                block()
                true
            } else {
                false
            }
        }
    }
    private val showNotesCache = BoundedMemoryCache<String, CachedPodcastShowNotes>(
        maxBytes = maxShowNotesLruBytes.coerceAtLeast(1),
    ) { entry ->
        entry.approxBytes.coerceAtLeast(1)
    }
    private val showNotesLruOrder = LinkedHashMap<String, Unit>(8, 0.75f, true)

    fun clearCache() {
        cacheGeneration.incrementAndGet()
        synchronized(showNotesCacheLock) {
            showNotesCache.clear()
            showNotesLruOrder.clear()
        }
    }

    internal fun cachedShowNotesPodcastCount(): Int = synchronized(showNotesCacheLock) {
        showNotesCache.entryCount
    }

    internal fun cachedShowNotesBytes(): Int = synchronized(showNotesCacheLock) {
        showNotesCache.sizeBytes
    }

    private fun getCachedPodcastShowNotes(podcastUuid: String): CachedPodcastShowNotes? =
        synchronized(showNotesCacheLock) {
            val entry = showNotesCache.get(podcastUuid)
            if (entry != null) {
                showNotesLruOrder[podcastUuid] = Unit
            } else {
                showNotesLruOrder.remove(podcastUuid)
            }
            entry
        }

    private fun buildCachedPodcastShowNotes(response: ShowNotesResponse): CachedPodcastShowNotes {
        val rawEpisodes = response.podcast?.episodes.orEmpty()
        val cappedMap = LinkedHashMap<String, ShowNotesEpisodeDto>(rawEpisodes.size)
        var totalBytes = 128L
        for (dto in rawEpisodes) {
            if (dto.uuid.isBlank()) continue
            val cappedHtml = dto.showNotes?.let(::capShowNotesHtml)
            val sanitizedDto = if (cappedHtml !== dto.showNotes) {
                dto.copy(showNotes = cappedHtml)
            } else {
                dto
            }
            cappedMap[dto.uuid] = sanitizedDto
            totalBytes += 96L
            totalBytes += dto.uuid.length * 2L
            totalBytes += (cappedHtml?.length ?: 0) * 2L
            totalBytes += (dto.chaptersUrl?.length ?: 0) * 2L
            totalBytes += (dto.image?.length ?: 0) * 2L
            val inlineChapters = dto.chapters
            if (!inlineChapters.isNullOrEmpty()) {
                for (ch in inlineChapters) {
                    totalBytes += 64L + (ch.title?.length ?: 0) * 2L + (ch.url?.length ?: 0) * 2L
                }
            }
        }
        val approxInt = totalBytes.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return CachedPodcastShowNotes(
            episodesByUuid = cappedMap,
            approxBytes = approxInt,
        )
    }

    private fun putCachedPodcastShowNotesIfCurrent(
        podcastUuid: String,
        cached: CachedPodcastShowNotes,
        expectedGen: Long,
    ) {
        if (cached.approxBytes > maxShowNotesLruBytes) return
        synchronized(showNotesCacheLock) {
            if (!isLoggedInProvider() || cacheGeneration.get() != expectedGen) return
            showNotesCache.put(podcastUuid, cached)
            showNotesLruOrder[podcastUuid] = Unit
            val maxEntries = maxShowNotesLruEntries.coerceAtLeast(1)
            while (showNotesCache.entryCount > maxEntries && showNotesLruOrder.isNotEmpty()) {
                val eldestKey = showNotesLruOrder.entries.first().key
                showNotesLruOrder.remove(eldestKey)
                showNotesCache.remove(eldestKey)
            }
        }
    }

    fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>> =
        localStore.observeChapters(episodeUuid)

    suspend fun loadNotesAndChapters(
        episode: QueuedEpisodeEntity,
        forceRefreshRemote: Boolean = false,
    ): EpisodeNotesAndChapters = loadNotesAndChapters(
        target = EpisodeNotesTarget(
            episodeUuid = episode.uuid,
            podcastUuid = episode.podcastUuid,
            localAudioPath = episode.localAudioPath,
        ),
        forceRefreshRemote = forceRefreshRemote,
    )

    suspend fun loadNotesAndChapters(
        target: EpisodeNotesTarget,
        forceRefreshRemote: Boolean = false,
    ): EpisodeNotesAndChapters = withContext(ioDispatcher) {
        if (!isLoggedInProvider()) {
            return@withContext EpisodeNotesAndChapters(
                episodeUuid = target.episodeUuid,
                showNotes = ParsedShowNotes("", emptyList()),
                chapters = emptyList(),
                hasTransientFailure = false,
            )
        }
        val expectedGen = cacheGeneration.get()
        var cachedChapters = localStore.getChapters(target.episodeUuid)
        var cachedHtml = localStore.getShowNotes(target.episodeUuid)

        // `getShowNotes` returns `null` only when never fetched; `""` sentinel means fetched & empty.
        val needsRemoteFetch = forceRefreshRemote || cachedHtml == null
        var hasTransientFailure = false

        if (needsRemoteFetch && target.podcastUuid.isNotBlank()) {
            val cachedCatalog = if (!forceRefreshRemote) {
                getCachedPodcastShowNotes(target.podcastUuid)
                    ?.takeIf { target.episodeUuid in it.episodesByUuid }
            } else {
                null
            }
            val remoteByUuid: Map<String, ShowNotesEpisodeDto>? = if (cachedCatalog != null) {
                cachedCatalog.episodesByUuid
            } else {
                val showNotesResponse = runCatching {
                    api.fetchPodcastShowNotes(target.podcastUuid)
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                if (showNotesResponse != null) {
                    val built = buildCachedPodcastShowNotes(showNotesResponse)
                    putCachedPodcastShowNotesIfCurrent(target.podcastUuid, built, expectedGen)
                    built.episodesByUuid
                } else {
                    null
                }
            }

            if (remoteByUuid != null) {
                val siblingUuids = buildSet {
                    for (queued in localStore.getQueue()) {
                        if (queued.podcastUuid == target.podcastUuid && queued.uuid != target.episodeUuid) {
                            add(queued.uuid)
                        }
                    }
                }
                val notesBatch = LinkedHashMap<String, String>(siblingUuids.size + 1)
                for (siblingUuid in siblingUuids) {
                    val dto = remoteByUuid[siblingUuid] ?: continue
                    if (dto.chaptersUrl.isNullOrBlank()) {
                        notesBatch[siblingUuid] = capShowNotesHtml(
                            dto.showNotes?.takeIf { it.isNotBlank() }.orEmpty(),
                        )
                    }
                    if (!dto.chapters.isNullOrEmpty()) {
                        val siblingChapters = mapPodcastIndexChapters(siblingUuid, dto.chapters)
                        if (siblingChapters.isNotEmpty() && isLoggedInProvider() && cacheGeneration.get() == expectedGen) {
                            val existingSibling = localStore.getChapters(siblingUuid)
                            val resolvedSibling = reconcileChaptersPreferringCleanTitles(
                                primary = siblingChapters,
                                fallback = existingSibling,
                            )
                            persistIfCurrent(expectedGen) {
                                localStore.replaceChapters(siblingUuid, resolvedSibling)
                            }
                        }
                    }
                }

                val episodeNotes = remoteByUuid[target.episodeUuid]
                val targetNotesHtml = capShowNotesHtml(
                    episodeNotes?.showNotes?.takeIf { it.isNotBlank() }.orEmpty(),
                )
                val targetChaptersUrl = episodeNotes?.chaptersUrl?.takeIf { it.isNotBlank() }
                val inlineChapters = episodeNotes?.chapters.orEmpty()
                val mappedInlineChapters = mapPodcastIndexChapters(target.episodeUuid, inlineChapters)

                var shouldCacheTargetNotes = episodeNotes != null
                var chaptersFetchFailed = false
                if (episodeNotes != null) {
                    var linkedChapters: List<PodcastIndexChapterDto> = emptyList()
                    if (targetChaptersUrl != null) {
                        val fetchResult = runCatching { api.fetchChaptersJson(targetChaptersUrl) }
                            .onFailure { if (it is CancellationException) throw it }
                        if (fetchResult.isSuccess) {
                            linkedChapters = fetchResult.getOrDefault(emptyList())
                        } else if (mappedInlineChapters.isEmpty()) {
                            // Transient failure fetching chapters_url with no inline fallback:
                            // return parsed show notes in memory without caching episode_show_notes
                            // so reopening Chapters retries chapters_url.
                            shouldCacheTargetNotes = false
                            chaptersFetchFailed = true
                        }
                    }

                    val mappedLinkedChapters = mapPodcastIndexChapters(target.episodeUuid, linkedChapters)
                    val bestMappedTier1 = if (
                        mappedLinkedChapters.size >= mappedInlineChapters.size &&
                        mappedLinkedChapters.isNotEmpty()
                    ) {
                        mappedLinkedChapters
                    } else {
                        mappedInlineChapters
                    }

                    if (bestMappedTier1.isNotEmpty()) {
                        var resolvedTier1 = reconcileChaptersPreferringCleanTitles(
                            primary = bestMappedTier1,
                            fallback = cachedChapters,
                        )
                        if (resolvedTier1.any { ChapterTextDecoding.hasCorruptedChapterText(it.title) }) {
                            val localPath = localStore.getEpisode(target.episodeUuid)?.localAudioPath ?: target.localAudioPath
                            val audioFile = localPath?.takeIf { it.isNotBlank() }?.let(::File)
                            if (audioFile != null) {
                                val embedded = BinaryMediaChapterParser.parseFile(target.episodeUuid, audioFile)
                                if (embedded.isNotEmpty()) {
                                    resolvedTier1 = reconcileChaptersPreferringCleanTitles(
                                        primary = resolvedTier1,
                                        fallback = embedded,
                                    )
                                }
                            }
                        }
                        persistIfCurrent(expectedGen) {
                            localStore.replaceChapters(target.episodeUuid, resolvedTier1)
                        }
                        cachedChapters = resolvedTier1
                    }
                }

                if (shouldCacheTargetNotes) {
                    notesBatch[target.episodeUuid] = targetNotesHtml
                } else if (chaptersFetchFailed) {
                    hasTransientFailure = true
                }
                if (notesBatch.isNotEmpty()) {
                    persistIfCurrent(expectedGen) {
                        localStore.saveShowNotes(notesBatch)
                    }
                }
                cachedHtml = targetNotesHtml
            } else {
                hasTransientFailure = true
            }
        }

        if (!isLoggedInProvider() || cacheGeneration.get() != expectedGen) {
            return@withContext EpisodeNotesAndChapters(
                episodeUuid = target.episodeUuid,
                showNotes = ParsedShowNotes("", emptyList()),
                chapters = emptyList(),
                hasTransientFailure = false,
            )
        }

        // Tier 2 fallback or repair: parse embedded ID3v2 CHAP / MP4 chpl directly from local .audio file
        if (cachedChapters.isEmpty() ||
            cachedChapters.any { ChapterTextDecoding.hasCorruptedChapterText(it.title) }
        ) {
            val localPath = localStore.getEpisode(target.episodeUuid)?.localAudioPath ?: target.localAudioPath
            if (!localPath.isNullOrBlank()) {
                val embedded = extractEmbeddedFromAudioFile(target.episodeUuid, File(localPath), expectedGen)
                if (embedded.isNotEmpty()) {
                    cachedChapters = embedded
                }
            }
        }

        if (!isLoggedInProvider() || cacheGeneration.get() != expectedGen) {
            return@withContext EpisodeNotesAndChapters(
                episodeUuid = target.episodeUuid,
                showNotes = ParsedShowNotes("", emptyList()),
                chapters = emptyList(),
                hasTransientFailure = false,
            )
        }

        EpisodeNotesAndChapters(
            episodeUuid = target.episodeUuid,
            showNotes = ShowNotesParser.parse(cachedHtml),
            chapters = cachedChapters,
            hasTransientFailure = hasTransientFailure,
        )
    }

    /**
     * Invoked automatically when `EpisodeDownloadManager` finishes saving `{uuid}.audio`.
     * Extracts Tier 2 embedded chapters when Tier 1 chapters are absent or contain encoding
     * corruption (`U+FFFD` / C1 controls) that clean embedded titles can repair.
     */
    suspend fun extractEmbeddedFromAudioFile(
        episodeUuid: String,
        audioFile: File,
    ): List<ChapterEntity> = extractEmbeddedFromAudioFile(
        episodeUuid = episodeUuid,
        audioFile = audioFile,
        expectedGen = cacheGeneration.get(),
    )

    private suspend fun extractEmbeddedFromAudioFile(
        episodeUuid: String,
        audioFile: File,
        expectedGen: Long,
    ): List<ChapterEntity> = withContext(ioDispatcher) {
        if (!isLoggedInProvider() || cacheGeneration.get() != expectedGen) {
            return@withContext emptyList()
        }
        val existing = localStore.getChapters(episodeUuid)
        val hasJson = existing.any { it.source == ChapterSource.PODCAST_INDEX_JSON }
        val hasCorrupted = existing.any { ChapterTextDecoding.hasCorruptedChapterText(it.title) }
        if (hasJson && !hasCorrupted) {
            return@withContext existing
        }
        val parsed = BinaryMediaChapterParser.parseFile(episodeUuid, audioFile)
        if (parsed.isEmpty()) {
            return@withContext existing
        }
        val resolved = if (hasJson) {
            reconcileChaptersPreferringCleanTitles(
                primary = existing,
                fallback = parsed,
            )
        } else {
            parsed
        }
        if (resolved != existing) {
            val persisted = persistIfCurrent(expectedGen) {
                localStore.replaceChapters(episodeUuid, resolved)
            }
            if (!persisted) return@withContext emptyList()
        }
        resolved
    }

    internal fun reconcileChaptersPreferringCleanTitles(
        primary: List<ChapterEntity>,
        fallback: List<ChapterEntity>,
    ): List<ChapterEntity> {
        if (primary.isEmpty()) return fallback
        if (fallback.isEmpty() || primary.none { ChapterTextDecoding.hasCorruptedChapterText(it.title) }) {
            return primary
        }
        val cleanFallback = fallback.filter { !ChapterTextDecoding.hasCorruptedChapterText(it.title) }
        val sameSize = primary.size == fallback.size
        val repaired = primary.map { ch ->
            if (!ChapterTextDecoding.hasCorruptedChapterText(ch.title)) {
                ch
            } else {
                val byTime = cleanFallback
                    .filter { abs(it.startTimeMs - ch.startTimeMs) <= 2_000L }
                    .minByOrNull { abs(it.startTimeMs - ch.startTimeMs) }
                val match = byTime ?: if (sameSize) {
                    fallback.getOrNull(ch.chapterIndex)?.takeIf { fb ->
                        !ChapterTextDecoding.hasCorruptedChapterText(fb.title) &&
                            abs(fb.startTimeMs - ch.startTimeMs) <= 5_000L
                    }
                } else {
                    null
                }
                if (match != null) {
                    ch.copy(
                        title = match.title,
                        url = ch.url ?: match.url,
                    )
                } else {
                    ch
                }
            }
        }
        val repairedCorruptCount = repaired.count { ChapterTextDecoding.hasCorruptedChapterText(it.title) }
        val fallbackCorruptCount = fallback.count { ChapterTextDecoding.hasCorruptedChapterText(it.title) }
        return if (repairedCorruptCount > fallbackCorruptCount && fallback.size * 2 >= primary.size) {
            fallback
        } else {
            repaired
        }
    }

    fun mapPodcastIndexChapters(
        episodeUuid: String,
        dtos: List<PodcastIndexChapterDto>,
    ): List<ChapterEntity> {
        val boundedInput = if (dtos.size > MAX_RAW_CHAPTER_DTOS) dtos.take(MAX_RAW_CHAPTER_DTOS) else dtos
        val filtered = boundedInput
            .filter { it.toc != false && it.startTime >= 0.0 }
            .sortedBy { it.startTime }
            .take(MAX_CHAPTER_COUNT)

        return filtered.mapIndexed { idx, dto ->
            val startMs = (dto.startTime * 1000.0).roundToLong().coerceAtLeast(0L)
            val explicitEndMs = dto.endTime?.takeIf { it > dto.startTime }?.let { (it * 1000.0).roundToLong() }
            val nextStartMs = filtered.getOrNull(idx + 1)?.let { (it.startTime * 1000.0).roundToLong() }
            val safeTitle = dto.title
                ?.let(ChapterTextDecoding::remapC1Controls)
                ?.trim()
                ?.take(MAX_CHAPTER_TITLE_CHARS)
                ?.takeUnless { it.isBlank() }
                ?: "Chapter ${idx + 1}"
            val safeUrl = dto.url
                ?.trim()
                ?.takeIf { it.isNotBlank() && it.length <= MAX_CHAPTER_URL_CHARS }
            ChapterEntity(
                episodeUuid = episodeUuid,
                chapterIndex = idx,
                startTimeMs = startMs,
                endTimeMs = explicitEndMs ?: nextStartMs,
                title = safeTitle,
                url = safeUrl,
                source = ChapterSource.PODCAST_INDEX_JSON,
            )
        }
    }

    private fun capShowNotesHtml(html: String): String =
        if (html.length > ShowNotesParser.MAX_SHOW_NOTES_CHARS) {
            html.substring(0, ShowNotesParser.MAX_SHOW_NOTES_CHARS)
        } else {
            html
        }

    companion object {
        const val MAX_CHAPTER_COUNT = 4096
        const val MAX_CHAPTER_TITLE_CHARS = 512
        const val MAX_CHAPTER_URL_CHARS = 2_048
        const val MAX_SHOW_NOTES_LRU_ENTRIES = 3
        const val MAX_SHOW_NOTES_LRU_BYTES = 6 * 1024 * 1024
        private const val MAX_RAW_CHAPTER_DTOS = 16_384

        fun activeChapterIndexAt(chapters: List<ChapterEntity>, positionMs: Long): Int {
            if (chapters.isEmpty()) return -1
            var activeIdx = -1
            for (i in chapters.indices) {
                val chapter = chapters[i]
                if (positionMs >= chapter.startTimeMs) {
                    val endMs = chapter.endTimeMs
                    if (endMs == null || positionMs < endMs || i == chapters.lastIndex) {
                        activeIdx = i
                    }
                } else {
                    break
                }
            }
            return activeIdx
        }

        fun nextChapterStartMs(chapters: List<ChapterEntity>, positionMs: Long): Long? =
            chapters.firstOrNull { it.startTimeMs > positionMs.coerceAtLeast(0L) + 500L }?.startTimeMs

        fun previousChapterTargetMs(chapters: List<ChapterEntity>, positionMs: Long): Long? {
            if (chapters.isEmpty()) return null
            val pos = positionMs.coerceAtLeast(0L)
            val idx = chapters.indexOfLast { it.startTimeMs <= pos }
            return when {
                idx < 0 -> if (pos > 3_000L) 0L else null
                pos - chapters[idx].startTimeMs > 3_000L -> chapters[idx].startTimeMs
                idx > 0 -> chapters[idx - 1].startTimeMs
                chapters[0].startTimeMs > 0L && pos > 0L -> 0L
                else -> null
            }
        }
    }
}
