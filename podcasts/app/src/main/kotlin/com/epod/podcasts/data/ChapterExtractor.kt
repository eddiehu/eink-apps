package com.epod.podcasts.data

import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastIndexChapterDto
import java.io.File
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

data class EpisodeNotesAndChapters(
    val episodeUuid: String,
    val showNotes: ParsedShowNotes,
    val chapters: List<ChapterEntity>,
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

        if (needsRemoteFetch && episode.podcastUuid.isNotBlank()) {
            val showNotesResponse = runCatching {
                api.fetchPodcastShowNotes(episode.podcastUuid)
            }.getOrNull()

            if (showNotesResponse != null) {
                val siblingUuids = buildSet {
                    add(episode.uuid)
                    for (queued in localStore.getQueue()) {
                        if (queued.podcastUuid == episode.podcastUuid) {
                            add(queued.uuid)
                        }
                    }
                }
                val remoteByUuid = showNotesResponse.podcast?.episodes.orEmpty().associateBy { it.uuid }
                val notesBatch = LinkedHashMap<String, String>(siblingUuids.size)
                for (uuid in siblingUuids) {
                    val dto = remoteByUuid[uuid]
                    notesBatch[uuid] = dto?.showNotes?.takeIf { it.isNotBlank() }.orEmpty()
                    if (uuid != episode.uuid && dto != null && !dto.chapters.isNullOrEmpty() && dto.chaptersUrl.isNullOrBlank()) {
                        val siblingChapters = mapPodcastIndexChapters(uuid, dto.chapters)
                        if (siblingChapters.isNotEmpty()) {
                            localStore.replaceChapters(uuid, siblingChapters)
                        }
                    }
                }
                localStore.saveShowNotes(notesBatch)
                cachedHtml = notesBatch[episode.uuid].orEmpty()

                val episodeNotes = remoteByUuid[episode.uuid]
                if (episodeNotes != null) {
                    val linkedChapters = episodeNotes.chaptersUrl
                        ?.takeIf { it.isNotBlank() }
                        ?.let { url -> runCatching { api.fetchChaptersJson(url) }.getOrNull() }
                        .orEmpty()
                    val inlineChapters = episodeNotes.chapters.orEmpty()

                    val bestRemoteDtos = if (linkedChapters.size >= inlineChapters.size && linkedChapters.isNotEmpty()) {
                        linkedChapters
                    } else {
                        inlineChapters
                    }

                    val mappedTier1 = mapPodcastIndexChapters(episode.uuid, bestRemoteDtos)
                    if (mappedTier1.isNotEmpty()) {
                        localStore.replaceChapters(episode.uuid, mappedTier1)
                        cachedChapters = mappedTier1
                    }
                }
            }
        }

        // Tier 2 fallback: parse embedded ID3v2 CHAP / MP4 chpl directly from local .audio file
        if (cachedChapters.isEmpty()) {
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
        )
    }

    /**
     * Invoked automatically when `EpisodeDownloadManager` finishes saving `{uuid}.audio`.
     * Extracts Tier 2 embedded chapters only if Tier 1 Podcasting 2.0 chapters aren't already cached.
     */
    suspend fun extractEmbeddedFromAudioFile(
        episodeUuid: String,
        audioFile: File,
    ): List<ChapterEntity> = withContext(ioDispatcher) {
        val existing = localStore.getChapters(episodeUuid)
        if (existing.any { it.source == ChapterSource.PODCAST_INDEX_JSON }) {
            return@withContext existing
        }
        val parsed = BinaryMediaChapterParser.parseFile(episodeUuid, audioFile)
        if (parsed.isNotEmpty()) {
            localStore.replaceChapters(episodeUuid, parsed)
            parsed
        } else {
            existing
        }
    }

    fun mapPodcastIndexChapters(
        episodeUuid: String,
        dtos: List<PodcastIndexChapterDto>,
    ): List<ChapterEntity> {
        val filtered = dtos
            .filter { it.toc != false && it.startTime >= 0.0 }
            .sortedBy { it.startTime }

        return filtered.mapIndexed { idx, dto ->
            val startMs = (dto.startTime * 1000.0).roundToLong().coerceAtLeast(0L)
            val explicitEndMs = dto.endTime?.takeIf { it > dto.startTime }?.let { (it * 1000.0).roundToLong() }
            val nextStartMs = filtered.getOrNull(idx + 1)?.let { (it.startTime * 1000.0).roundToLong() }
            ChapterEntity(
                episodeUuid = episodeUuid,
                chapterIndex = idx,
                startTimeMs = startMs,
                endTimeMs = explicitEndMs ?: nextStartMs,
                title = dto.title?.trim().takeUnless { it.isNullOrBlank() } ?: "Chapter ${idx + 1}",
                url = dto.url?.trim()?.takeIf { it.isNotBlank() },
                source = ChapterSource.PODCAST_INDEX_JSON,
            )
        }
    }

    companion object {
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
    }
}
