package com.epod.podcasts.screenshot

import android.graphics.Bitmap
import android.graphics.Color
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailData
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.media.ParsedShowNotes
import com.epod.podcasts.data.media.ShowNotesBlock
import com.epod.podcasts.data.media.TimestampSpan
import com.epod.podcasts.ui.EpisodeDetailUiState
import com.epod.podcasts.ui.NotesChaptersUiState
import java.time.Instant

internal fun sampleNotesState(): NotesChaptersUiState {
    val blocks = listOf(
        ShowNotesBlock(text = "Overview", isHeading = true),
        ShowNotesBlock(
            text = "At 04:15 we examine waveform tuning for Carta 1300 panels and why zero-animation transitions avoid ghosting.",
            timestamps = listOf(
                TimestampSpan(
                    startIndex = 3,
                    endIndex = 8,
                    label = "04:15",
                    positionMs = 255_000L,
                ),
            ),
        ),
        ShowNotesBlock(
            text = "At 16:30 we cover 0 Hz screen-off lifecycle gating and offline chapter extraction from ID3 and MP4 atoms.",
            timestamps = listOf(
                TimestampSpan(
                    startIndex = 3,
                    endIndex = 8,
                    label = "16:30",
                    positionMs = 990_000L,
                ),
            ),
        ),
    )
    return NotesChaptersUiState(
        episodeUuid = "ep-1",
        podcastTitle = "The E-Ink Dispatch",
        episodeTitle = "Designing Calm Pocket Software",
        isLoading = false,
        showNotes = ParsedShowNotes(
            plainText = blocks.joinToString("\n\n") { it.text },
            blocks = blocks,
        ),
        chapters = sampleChapters(),
    )
}

internal fun sampleMultiPageNotesState(): NotesChaptersUiState {
    val base = sampleNotesState()
    val extraBlocks = (1..18).map { idx ->
        ShowNotesBlock(
            text = "Section $idx: Detailed discussion of E-Ink waveform refresh discipline, battery-preserving background sync, and deterministic offline pagination across compact and large displays.",
        )
    }
    val allBlocks = base.showNotes.blocks + extraBlocks
    val extraChapters = (5..21).map { idx ->
        ChapterEntity(
            episodeUuid = "ep-1",
            chapterIndex = idx,
            startTimeMs = idx * 180_000L,
            endTimeMs = (idx + 1) * 180_000L,
            title = "Topic ${idx + 1}: Hardware & Display Architecture",
            source = ChapterSource.PODCAST_INDEX_JSON,
        )
    }
    return base.copy(
        showNotes = ParsedShowNotes(
            plainText = allBlocks.joinToString("\n\n") { it.text },
            blocks = allBlocks,
        ),
        chapters = base.chapters + extraChapters,
    )
}


internal fun sampleQueue(): List<QueuedEpisodeEntity> = listOf(
    QueuedEpisodeEntity(
        uuid = "ep-1",
        queuePosition = 0,
        podcastUuid = "pod-1",
        podcastTitle = "The E-Ink Dispatch",
        title = "Designing Calm Pocket Software",
        durationSec = 47 * 60L,
        playedUpToMs = 18 * 60_000L,
        downloadStatus = DownloadStatus.DOWNLOADED,
    ),
    QueuedEpisodeEntity(
        uuid = "ep-2",
        queuePosition = 1,
        podcastUuid = "pod-2",
        podcastTitle = "Systems & Silicon",
        title = "Why Deterministic State Machines Age Well",
        durationSec = 38 * 60L,
        playedUpToMs = 0L,
        downloadStatus = DownloadStatus.DOWNLOADED,
    ),
    QueuedEpisodeEntity(
        uuid = "ep-3",
        queuePosition = 2,
        podcastUuid = "pod-3",
        podcastTitle = "Field Notes",
        title = "Static Layout Engines on Low-Power Hardware",
        durationSec = 64 * 60L,
        playedUpToMs = 12 * 60_000L,
        downloadStatus = DownloadStatus.DOWNLOADING,
        downloadProgressPct = 62,
    ),
    QueuedEpisodeEntity(
        uuid = "ep-4",
        queuePosition = 3,
        podcastUuid = "pod-4",
        podcastTitle = "Bookworm Weekly",
        title = "Reading Without Notifications or Infinite Feeds",
        durationSec = 29 * 60L,
        playedUpToMs = 0L,
        downloadStatus = DownloadStatus.PENDING,
    ),
    QueuedEpisodeEntity(
        uuid = "ep-5",
        queuePosition = 4,
        podcastUuid = "pod-5",
        podcastTitle = "Hardware Lab",
        title = "Carta 1300 Contrast and Frontlight Curves",
        durationSec = 52 * 60L,
        playedUpToMs = 0L,
        downloadStatus = DownloadStatus.FAILED,
    ),
    QueuedEpisodeEntity(
        uuid = "ep-6",
        queuePosition = 5,
        podcastUuid = "pod-6",
        podcastTitle = "Compiler Craft",
        title = "Zero-Allocation Parsers for Embedded Audio",
        durationSec = 41 * 60L,
        playedUpToMs = 0L,
        downloadStatus = DownloadStatus.PENDING,
    ),
)

internal fun sampleFeedEpisodes(): List<FeedEpisodeEntity> = listOf(
    FeedEpisodeEntity(
        uuid = "ep-new-today",
        podcastUuid = "pod-7",
        podcastTitle = "Embedded Daily",
        title = "Low-Power Audio Decoding on Cortex-A53",
        publishedIso = "2026-12-04T12:00:00Z",
        publishedEpochMs = Instant.parse("2026-12-04T12:00:00Z").toEpochMilli(),
        durationSec = 42 * 60L,
        playedUpToMs = 0L,
        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
    ),
    FeedEpisodeEntity(
        uuid = "ep-2",
        podcastUuid = "pod-2",
        podcastTitle = "Systems & Silicon",
        title = "Why Deterministic State Machines Age Well",
        publishedIso = "2026-12-03T15:00:00Z",
        publishedEpochMs = Instant.parse("2026-12-03T15:00:00Z").toEpochMilli(),
        durationSec = 38 * 60L,
        playedUpToMs = 0L,
        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
    ),
    FeedEpisodeEntity(
        uuid = "ep-1",
        podcastUuid = "pod-1",
        podcastTitle = "The E-Ink Dispatch",
        title = "Designing Calm Pocket Software",
        publishedIso = "2026-12-02T09:00:00Z",
        publishedEpochMs = Instant.parse("2026-12-02T09:00:00Z").toEpochMilli(),
        durationSec = 47 * 60L,
        playedUpToMs = 18 * 60_000L,
        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
    ),
    FeedEpisodeEntity(
        uuid = "ep-played",
        podcastUuid = "pod-8",
        podcastTitle = "Typography Journal",
        title = "Hinting Sans and Serif Faces for 217 PPI",
        publishedIso = "2026-11-28T10:00:00Z",
        publishedEpochMs = Instant.parse("2026-11-28T10:00:00Z").toEpochMilli(),
        durationSec = 31 * 60L,
        playedUpToMs = 31 * 60_000L,
        playingStatus = EpisodePlayingStatus.COMPLETED.code,
    ),
    FeedEpisodeEntity(
        uuid = "ep-partial",
        podcastUuid = "pod-9",
        podcastTitle = "Field Notes",
        title = "Offline Queue Synchronization Patterns",
        publishedIso = "2026-11-24T08:00:00Z",
        publishedEpochMs = Instant.parse("2026-11-24T08:00:00Z").toEpochMilli(),
        durationSec = 50 * 60L,
        playedUpToMs = 15 * 60_000L,
        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
    ),
)

internal val SAMPLE_NOW_EPOCH_MS: Long = Instant.parse("2026-12-04T18:00:00Z").toEpochMilli()

internal fun sampleChapters(): List<ChapterEntity> = listOf(
    ChapterEntity(
        episodeUuid = "ep-1",
        chapterIndex = 0,
        startTimeMs = 0L,
        endTimeMs = 255_000L,
        title = "Introduction",
        source = ChapterSource.PODCAST_INDEX_JSON,
    ),
    ChapterEntity(
        episodeUuid = "ep-1",
        chapterIndex = 1,
        startTimeMs = 255_000L,
        endTimeMs = 990_000L,
        title = "Waveform Tuning on Carta 1300",
        source = ChapterSource.PODCAST_INDEX_JSON,
    ),
    ChapterEntity(
        episodeUuid = "ep-1",
        chapterIndex = 2,
        startTimeMs = 990_000L,
        endTimeMs = 1_680_000L,
        title = "Zero-Hz Screen-Off Discipline",
        source = ChapterSource.PODCAST_INDEX_JSON,
    ),
    ChapterEntity(
        episodeUuid = "ep-1",
        chapterIndex = 3,
        startTimeMs = 1_680_000L,
        endTimeMs = 2_340_000L,
        title = "Offline Chapter Parsing",
        source = ChapterSource.PODCAST_INDEX_JSON,
    ),
    ChapterEntity(
        episodeUuid = "ep-1",
        chapterIndex = 4,
        startTimeMs = 2_340_000L,
        endTimeMs = 2_820_000L,
        title = "Listener Q&A",
        source = ChapterSource.PODCAST_INDEX_JSON,
    ),
)

internal fun createDeterministicArtworkBitmap(): Bitmap =
    Bitmap.createBitmap(128, 128, Bitmap.Config.RGB_565).apply {
        eraseColor(Color.WHITE)
        for (y in 16 until 112) {
            for (x in 16 until 112) {
                val isBorder = x < 24 || x >= 104 || y < 24 || y >= 104
                val isDiagonal = kotlin.math.abs(x - y) <= 6
                if (isBorder || isDiagonal) {
                    setPixel(x, y, Color.BLACK)
                }
            }
        }
    }

internal fun createColoredArtworkBitmap(primaryRgb: Int, accentRgb: Int): Bitmap =
    Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
        eraseColor(primaryRgb)
        for (y in 28 until 100) {
            for (x in 28 until 100) {
                val isRing = x < 38 || x >= 90 || y < 38 || y >= 90
                val isDiag = kotlin.math.abs(x - y) <= 7
                if (isRing || isDiag) {
                    setPixel(x, y, accentRgb)
                }
            }
        }
    }

internal fun createWaveformArtworkBitmap(): Bitmap =
    Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888).apply {
        val canvas = android.graphics.Canvas(this)
        canvas.drawColor(Color.rgb(212, 30, 30))

        val blackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(18, 18, 18)
            style = android.graphics.Paint.Style.FILL
        }
        val whitePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.FILL
        }

        // Bold black circle badge with white geometric waveform bars in the center
        canvas.drawCircle(240f, 240f, 136f, blackPaint)
        val barWidth = 22f
        val barGap = 16f
        val barHeights = floatArrayOf(72f, 124f, 172f, 124f, 72f)
        val totalSpan = barHeights.size * barWidth + (barHeights.size - 1) * barGap
        val startX = 240f - totalSpan / 2f
        barHeights.forEachIndexed { index, height ->
            val left = startX + index * (barWidth + barGap)
            val top = 240f - height / 2f
            canvas.drawRoundRect(
                left,
                top,
                left + barWidth,
                top + height,
                barWidth / 2f,
                barWidth / 2f,
                whitePaint,
            )
        }
    }

internal fun sampleSubscribedPodcasts(): List<SubscribedPodcastEntity> = listOf(
    SubscribedPodcastEntity("pod-1", "The E-Ink Dispatch", "Waveform Labs"),
    SubscribedPodcastEntity("pod-2", "Systems & Silicon", "Hardware Guild"),
    SubscribedPodcastEntity("pod-3", "Embedded Daily", "Kernel Press"),
    SubscribedPodcastEntity("pod-4", "Typography Journal", "Type Foundry"),
    SubscribedPodcastEntity("pod-5", "Field Notes", "Studio North"),
    SubscribedPodcastEntity("pod-6", "Calm Software", "Minimalist Audio"),
    SubscribedPodcastEntity("pod-7", "Carta Stories", "E-Paper Weekly"),
    SubscribedPodcastEntity("pod-8", "Offline Sync", "Local-First FM"),
    SubscribedPodcastEntity("pod-9", "Pocket Sound", "Audio Craft"),
)

internal fun sampleThumbnailMap(): Map<String, Bitmap> = mapOf(
    "pod-1" to createDeterministicArtworkBitmap(),
    "pod-2" to createColoredArtworkBitmap(Color.rgb(20, 110, 120), Color.WHITE),
    "pod-3" to createColoredArtworkBitmap(Color.rgb(160, 50, 40), Color.WHITE),
    "pod-4" to createDeterministicArtworkBitmap(),
    "pod-5" to createColoredArtworkBitmap(Color.rgb(40, 90, 60), Color.WHITE),
    "pod-6" to createColoredArtworkBitmap(Color.rgb(60, 50, 130), Color.WHITE),
)

internal fun samplePodcastDetailData(): PodcastDetailData = PodcastDetailData(
    podcastUuid = "pod-1",
    title = "The E-Ink Dispatch",
    author = "Waveform Labs",
    description = "Deep dives into calm pocket software, Carta 1300 display physics, and deterministic offline playback.",
    artworkUrl = null,
    sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
    episodes = listOf(
        PodcastDetailEpisode(
            uuid = "ep-1",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            title = "Designing Calm Pocket Software",
            enclosureUrl = "",
            publishedIso = "2026-12-04T10:00:00Z",
            publishedEpochMs = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli(),
            durationSec = 47 * 60L,
            playedUpToMs = 18 * 60_000L,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        ),
        PodcastDetailEpisode(
            uuid = "ep-2",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            title = "Why Deterministic State Machines Age Well",
            enclosureUrl = "",
            publishedIso = "2026-12-02T10:00:00Z",
            publishedEpochMs = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli(),
            durationSec = 38 * 60L,
            playedUpToMs = 0L,
            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
        ),
        PodcastDetailEpisode(
            uuid = "ep-3",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            title = "Zero-Hz Screen-Off Discipline",
            enclosureUrl = "",
            publishedIso = "2026-11-28T10:00:00Z",
            publishedEpochMs = Instant.parse("2026-11-28T10:00:00Z").toEpochMilli(),
            durationSec = 31 * 60L,
            playedUpToMs = 31 * 60_000L,
            playingStatus = EpisodePlayingStatus.COMPLETED.code,
        ),
    ),
)

internal fun sampleEpisodeDetailState(): EpisodeDetailUiState {
    val blocks = listOf(
        ShowNotesBlock(text = "Overview", isHeading = true),
        ShowNotesBlock(
            text = "At 04:15 we examine waveform tuning for Carta 1300 panels and why zero-animation transitions avoid ghosting.",
            timestamps = listOf(TimestampSpan(3, 8, "04:15", 255_000L)),
        ),
    )
    return EpisodeDetailUiState(
        episodeUuid = "ep-1",
        podcastUuid = "pod-1",
        podcastTitle = "The E-Ink Dispatch",
        episodeTitle = "Designing Calm Pocket Software",
        publishedIso = "2026-12-04T10:00:00Z",
        publishedEpochMs = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli(),
        durationSec = 47 * 60L,
        playedUpToMs = 18 * 60_000L,
        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        isQueued = true,
        isActiveEpisode = true,
        isPlaying = false,
        showNotes = ParsedShowNotes(plainText = "Overview", blocks = blocks),
        chapters = sampleChapters(),
    )
}

