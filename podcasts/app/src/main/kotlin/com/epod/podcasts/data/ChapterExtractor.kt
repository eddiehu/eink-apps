package com.epod.podcasts.data

import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastIndexChapterDto
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

data class EpisodeNotesAndChapters(
    val episodeUuid: String,
    val showNotes: ParsedShowNotes,
    val chapters: List<ChapterEntity>,
    val hasTransientFailure: Boolean = false,
)

/**
 * 3-tier chapter & show-notes resolver cached in SQLite:
 * 1. Podcasting 2.0 JSON chapters (`chapters_url` or inline `chapters` from Pocket Casts show notes)
 * 2. Embedded media chapters (`CHAP` ID3v2 frames in MP3 or `chpl` boxes in MP4/M4A)
 * 3. Sanitized HTML show notes with tappable `mm:ss` / `hh:mm:ss` timestamp spans
 */
class ChapterExtractor(
    private val api: PocketCastsApi,
    private val localStore: PodcastLocalStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    fun observeChapters(episodeUuid: String): Flow<List<ChapterEntity>> =
        localStore.observeChapters(episodeUuid)

    suspend fun loadNotesAndChapters(
        episode: QueuedEpisodeEntity,
        forceRefreshRemote: Boolean = false,
    ): EpisodeNotesAndChapters = withContext(ioDispatcher) {
        var cachedChapters = localStore.getChapters(episode.uuid)
        var cachedHtml = localStore.getShowNotes(episode.uuid)

        // `getShowNotes` returns `null` only when never fetched; `""` sentinel means fetched & empty.
        val needsRemoteFetch = forceRefreshRemote || cachedHtml == null
        var hasTransientFailure = false

        if (needsRemoteFetch && episode.podcastUuid.isNotBlank()) {
            val showNotesResponse = runCatching {
                api.fetchPodcastShowNotes(episode.podcastUuid)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()

            if (showNotesResponse != null) {
                val siblingUuids = buildSet {
                    for (queued in localStore.getQueue()) {
                        if (queued.podcastUuid == episode.podcastUuid && queued.uuid != episode.uuid) {
                            add(queued.uuid)
                        }
                    }
                }
                val remoteByUuid = showNotesResponse.podcast?.episodes.orEmpty().associateBy { it.uuid }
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
                        if (siblingChapters.isNotEmpty()) {
                            val existingSibling = localStore.getChapters(siblingUuid)
                            val resolvedSibling = reconcileChaptersPreferringCleanTitles(
                                primary = siblingChapters,
                                fallback = existingSibling,
                            )
                            localStore.replaceChapters(siblingUuid, resolvedSibling)
                        }
                    }
                }

                val episodeNotes = remoteByUuid[episode.uuid]
                val targetNotesHtml = capShowNotesHtml(
                    episodeNotes?.showNotes?.takeIf { it.isNotBlank() }.orEmpty(),
                )
                val targetChaptersUrl = episodeNotes?.chaptersUrl?.takeIf { it.isNotBlank() }
                val inlineChapters = episodeNotes?.chapters.orEmpty()
                val mappedInlineChapters = mapPodcastIndexChapters(episode.uuid, inlineChapters)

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

                    val mappedLinkedChapters = mapPodcastIndexChapters(episode.uuid, linkedChapters)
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
                            val localPath = localStore.getEpisode(episode.uuid)?.localAudioPath ?: episode.localAudioPath
                            val audioFile = localPath?.takeIf { it.isNotBlank() }?.let(::File)
                            if (audioFile != null) {
                                val embedded = BinaryMediaChapterParser.parseFile(episode.uuid, audioFile)
                                if (embedded.isNotEmpty()) {
                                    resolvedTier1 = reconcileChaptersPreferringCleanTitles(
                                        primary = resolvedTier1,
                                        fallback = embedded,
                                    )
                                }
                            }
                        }
                        localStore.replaceChapters(episode.uuid, resolvedTier1)
                        cachedChapters = resolvedTier1
                    }
                }

                if (shouldCacheTargetNotes) {
                    notesBatch[episode.uuid] = targetNotesHtml
                } else if (chaptersFetchFailed) {
                    hasTransientFailure = true
                }
                if (notesBatch.isNotEmpty()) {
                    localStore.saveShowNotes(notesBatch)
                }
                cachedHtml = targetNotesHtml
            } else {
                hasTransientFailure = true
            }
        }

        // Tier 2 fallback or repair: parse embedded ID3v2 CHAP / MP4 chpl directly from local .audio file
        if (cachedChapters.isEmpty() ||
            cachedChapters.any { ChapterTextDecoding.hasCorruptedChapterText(it.title) }
        ) {
            val localPath = localStore.getEpisode(episode.uuid)?.localAudioPath ?: episode.localAudioPath
            if (!localPath.isNullOrBlank()) {
                val embedded = extractEmbeddedFromAudioFile(episode.uuid, File(localPath))
                if (embedded.isNotEmpty()) {
                    cachedChapters = embedded
                }
            }
        }

        EpisodeNotesAndChapters(
            episodeUuid = episode.uuid,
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
    ): List<ChapterEntity> = withContext(ioDispatcher) {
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
            localStore.replaceChapters(episodeUuid, resolved)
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
