package com.epod.podcasts.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import com.epod.podcasts.api.EpisodePlayingStatus
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime

enum class DownloadStatus {
    PENDING,
    DOWNLOADING,
    DOWNLOADED,
    FAILED,
}

enum class OutboxActionType {
    UP_NEXT_PLAY_NOW,
    UP_NEXT_PLAY_NEXT,
    UP_NEXT_PLAY_LAST,
    UP_NEXT_REMOVE,
    EPISODE_PROGRESS,
    EPISODE_MARK_PLAYED,
}

enum class ChapterSource(val priority: Int) {
    PODCAST_INDEX_JSON(1),
    EMBEDDED_ID3(2),
    EMBEDDED_MP4(2),
}

@Entity(
    tableName = "queued_episodes",
    indices = [Index(value = ["queuePosition"])],
)
data class QueuedEpisodeEntity(
    @PrimaryKey val uuid: String,
    val queuePosition: Int,
    val podcastUuid: String,
    val podcastTitle: String = "",
    val title: String = "",
    val enclosureUrl: String = "",
    val publishedIso: String = "",
    val durationSec: Long = 0L,
    val playedUpToMs: Long = 0L,
    val playingStatus: Int = EpisodePlayingStatus.NOT_PLAYED.code,
    val localModifiedAtMs: Long = 0L,
    val downloadStatus: DownloadStatus = DownloadStatus.PENDING,
    val downloadProgressPct: Int = 0,
    val localAudioPath: String? = null,
    val artworkUrl: String? = null,
) {
    val remainingSec: Long
        get() = (durationSec - (playedUpToMs / 1000L)).coerceAtLeast(0L)
}

@Entity(
    tableName = "feed_episodes",
    indices = [Index(value = ["publishedEpochMs", "uuid"])],
)
data class FeedEpisodeEntity(
    @PrimaryKey val uuid: String,
    val podcastUuid: String,
    val podcastTitle: String = "",
    val title: String = "",
    val enclosureUrl: String = "",
    val publishedIso: String = "",
    val publishedEpochMs: Long = 0L,
    val durationSec: Long = 0L,
    val playedUpToMs: Long = 0L,
    val playingStatus: Int = EpisodePlayingStatus.NOT_PLAYED.code,
    val isArchived: Boolean = false,
    val artworkUrl: String? = null,
)

private val COLONLESS_OFFSET_REGEX = Regex("""([+-]\d{2})(\d{2})$""")
private val SPACE_BEFORE_TIME_REGEX = Regex("""^(\d{4}-\d{2}-\d{2})\s+(\d{2}:\d{2}.*)$""")

internal fun parsePublishedEpochMs(raw: String?): Long {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return 0L
    val spaceNormalized = SPACE_BEFORE_TIME_REGEX.replaceFirst(trimmed, "$1T$2")
    val normalized = COLONLESS_OFFSET_REGEX.replace(spaceNormalized, "$1:$2")
    val ms = runCatching { Instant.parse(normalized).toEpochMilli() }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(normalized).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { ZonedDateTime.parse(normalized).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching {
            LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()
        ?: runCatching {
            LocalDate.parse(trimmed).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrNull()
        ?: 0L
    return ms.coerceAtLeast(0L)
}

internal val FEED_REVERSE_CHRONO_COMPARATOR: Comparator<FeedEpisodeEntity> =
    compareByDescending<FeedEpisodeEntity> { it.publishedEpochMs }.thenBy { it.uuid }

@Entity(tableName = "episode_show_notes")
data class EpisodeShowNotesEntity(
    @PrimaryKey val episodeUuid: String,
    val html: String,
    val fetchedAtMs: Long,
)

@Entity(
    tableName = "sync_outbox",
    indices = [Index(value = ["episodeUuid"]), Index(value = ["clientModifiedMs"])],
)
data class SyncOutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val type: OutboxActionType,
    val episodeUuid: String,
    val podcastUuid: String,
    val title: String? = null,
    val enclosureUrl: String? = null,
    val publishedIso: String? = null,
    val positionSec: Long = 0L,
    val durationSec: Long = 0L,
    val playingStatus: Int = EpisodePlayingStatus.NOT_PLAYED.code,
    val clientModifiedMs: Long,
)

@Entity(
    tableName = "episode_chapters",
    primaryKeys = ["episodeUuid", "chapterIndex"],
)
data class ChapterEntity(
    val episodeUuid: String,
    val chapterIndex: Int,
    val startTimeMs: Long,
    val endTimeMs: Long? = null,
    val title: String,
    val url: String? = null,
    val source: ChapterSource,
)

class PodcastsTypeConverters {
    @TypeConverter
    fun fromDownloadStatus(value: DownloadStatus): String = value.name

    @TypeConverter
    fun toDownloadStatus(value: String): DownloadStatus =
        runCatching { DownloadStatus.valueOf(value) }.getOrDefault(DownloadStatus.PENDING)

    @TypeConverter
    fun fromOutboxActionType(value: OutboxActionType): String = value.name

    @TypeConverter
    fun toOutboxActionType(value: String): OutboxActionType =
        OutboxActionType.valueOf(value)

    @TypeConverter
    fun fromChapterSource(value: ChapterSource): String = value.name

    @TypeConverter
    fun toChapterSource(value: String): ChapterSource =
        runCatching { ChapterSource.valueOf(value) }.getOrDefault(ChapterSource.PODCAST_INDEX_JSON)
}
