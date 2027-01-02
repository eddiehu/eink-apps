package com.epod.reader.ui.components

import androidx.compose.runtime.Immutable
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.content.StorageStats
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.ui.state.FeedFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

@Immutable
data class ArticleCardMeta(
    val source: String,
    val detailSuffix: String,
    val dateLabel: String?,
)

/**
 * Pure formatting and layout-pagination math shared between Compose screens and JVM unit tests.
 */
object EInkFormatters {

    private val FEED_DATE_SAME_YEAR_FORMATTER = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val FEED_DATE_FULL_FORMATTER = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
    private val CARD_DATE_SHORT_YEAR_FORMATTER = DateTimeFormatter.ofPattern("MMM d ''yy", Locale.US)
    private val STATUS_CLOCK_FORMATTER = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

    private const val MILLIS_PER_MINUTE = 60_000L
    private const val MILLIS_PER_HOUR = 3_600_000L
    private const val MILLIS_PER_DAY = 86_400_000L
    private const val RELATIVE_DATE_CUTOFF_DAYS = 7L
    private const val RELATIVE_DATE_CUTOFF_MS = RELATIVE_DATE_CUTOFF_DAYS * MILLIS_PER_DAY
    private const val SUB_THIRTY_SECONDS_MAX_MINUTES = 0.5f
    private const val SUB_MINUTE_MAX_MINUTES = 1.0f

    fun formatStatusClockAndBattery(
        nowEpochMs: Long,
        batteryPercent: Int?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val safeNowMs = nowEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val timeText = STATUS_CLOCK_FORMATTER.format(
            Instant.ofEpochMilli(safeNowMs).atZone(zoneId),
        )
        return if (batteryPercent != null) {
            "$timeText · ${batteryPercent.coerceIn(0, 100)}%"
        } else {
            timeText
        }
    }

    fun formatProgressPercent(progress: Float): Int =
        (progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f)
            .times(100f)
            .roundToInt()
            .coerceIn(0, 100)

    fun formatArticleCardMeta(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): ArticleCardMeta {
        val source = doc.sourceName.ifBlank { doc.author }.ifBlank { "Article" }
        val readTime = formatReadingTime(doc, charsPerMinute)
        val pct = formatProgressPercent(doc.readingProgress)
        val status = when {
            isDownloading -> " · DL…"
            !doc.isDownloaded -> " · Cloud"
            else -> ""
        }
        val detailSuffix = "$readTime · $pct%$status"
        val publishedMs = doc.feedPublishedAtMs.takeIf { it > 0L } ?: doc.addedAtMs
        val dateLabel = formatCardDateLabel(publishedMs, nowEpochMs, zoneId)
        return ArticleCardMeta(
            source = source,
            detailSuffix = detailSuffix,
            dateLabel = dateLabel,
        )
    }

    fun formatFeedCardMeta(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): ArticleCardMeta {
        val source = doc.sourceName.ifBlank { doc.author }.ifBlank { "Feed" }
        val readTime = formatReadingTime(doc, charsPerMinute)
        val detailSuffix = if (isDownloading) "$readTime · DL…" else readTime
        val publishedMs = doc.feedPublishedAtMs.takeIf { it > 0L } ?: doc.addedAtMs
        val dateLabel = formatCardDateLabel(publishedMs, nowEpochMs, zoneId)
        return ArticleCardMeta(
            source = source,
            detailSuffix = detailSuffix,
            dateLabel = dateLabel,
        )
    }

    fun formatCardDateLabel(
        publishedMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String? {
        if (publishedMs <= 0L) return null
        val safeNowMs = nowEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val nowLocalDate = Instant.ofEpochMilli(safeNowMs).atZone(zoneId).toLocalDate()
        if (publishedMs % MILLIS_PER_DAY == 0L) {
            val pubLocalDate = Instant.ofEpochMilli(publishedMs).atOffset(ZoneOffset.UTC).toLocalDate()
            val daysBetween = ChronoUnit.DAYS.between(pubLocalDate, nowLocalDate)
            return when {
                daysBetween in -1L..0L -> "Today"
                daysBetween in 1L until RELATIVE_DATE_CUTOFF_DAYS -> "${daysBetween}d"
                else -> formatLocalCardDate(pubLocalDate, nowLocalDate)
            }
        }
        val elapsedMs = safeNowMs - publishedMs
        return when {
            elapsedMs in -(MILLIS_PER_DAY - 1L) until MILLIS_PER_MINUTE -> "Now"
            elapsedMs in MILLIS_PER_MINUTE until MILLIS_PER_HOUR -> "${elapsedMs / MILLIS_PER_MINUTE}m"
            elapsedMs in MILLIS_PER_HOUR until MILLIS_PER_DAY -> "${elapsedMs / MILLIS_PER_HOUR}h"
            elapsedMs in MILLIS_PER_DAY until RELATIVE_DATE_CUTOFF_MS -> "${elapsedMs / MILLIS_PER_DAY}d"
            else -> {
                val pubLocalDate = Instant.ofEpochMilli(publishedMs).atZone(zoneId).toLocalDate()
                formatLocalCardDate(pubLocalDate, nowLocalDate)
            }
        }
    }

    private fun formatLocalCardDate(
        pubLocalDate: LocalDate,
        nowLocalDate: LocalDate,
    ): String {
        val formatter = if (pubLocalDate.year == nowLocalDate.year) {
            FEED_DATE_SAME_YEAR_FORMATTER
        } else {
            CARD_DATE_SHORT_YEAR_FORMATTER
        }
        return formatter.format(pubLocalDate)
    }

    fun formatReaderArticleHeaderMeta(
        doc: ReaderDocumentEntity,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val source = doc.sourceName.trim()
        val author = doc.author.trim()
        val publishedMs = doc.feedPublishedAtMs.takeIf { it > 0L } ?: doc.addedAtMs
        val dateSegment = formatPublishedDateSegment(publishedMs, nowEpochMs)
        val readTime = formatReadingTime(doc, charsPerMinute)
        return buildList {
            if (source.isNotEmpty()) add(source)
            if (author.isNotEmpty() && !author.equals(source, ignoreCase = true)) add(author)
            if (dateSegment != null) add(dateSegment)
            add(readTime)
        }.joinToString(" · ")
    }

    private fun formatPublishedDateSegment(
        publishedMs: Long,
        nowEpochMs: Long,
    ): String? {
        if (publishedMs <= 0L) return null
        val pubDate = Instant.ofEpochMilli(publishedMs).atOffset(ZoneOffset.UTC)
        val safeNowMs = nowEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val nowYear = Instant.ofEpochMilli(safeNowMs).atOffset(ZoneOffset.UTC).year
        val formatter = if (pubDate.year == nowYear) {
            FEED_DATE_SAME_YEAR_FORMATTER
        } else {
            FEED_DATE_FULL_FORMATTER
        }
        return formatter.format(pubDate)
    }

    fun formatReadingTime(
        doc: ReaderDocumentEntity,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    ): String {
        val rawMinutes = estimateRawReadingMinutes(doc, charsPerMinute)
        return when {
            rawMinutes < SUB_THIRTY_SECONDS_MAX_MINUTES -> "<30s"
            rawMinutes < SUB_MINUTE_MAX_MINUTES -> "<1 min"
            else -> "${rawMinutes.roundToInt().coerceAtLeast(1)} min"
        }
    }

    private fun estimateRawReadingMinutes(
        doc: ReaderDocumentEntity,
        charsPerMinute: Float,
    ): Float {
        val estimatedChars = when {
            doc.charCount > 0 -> doc.charCount.toFloat()
            doc.wordCount > 0 -> doc.wordCount.toFloat() * ReadingPaceTracker.STANDARD_CHARS_PER_WORD
            doc.readingMinutes > 0 -> doc.readingMinutes.toFloat() * ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
            else -> ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
        }
        val safeCpm = (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)
        return estimatedChars / safeCpm
    }

    fun formatSeriesIndexLabel(seriesIndex: Float?): String {
        val valid = seriesIndex?.takeIf { it.isFinite() && it >= 0f } ?: return ""
        val formatted = String.format(Locale.US, "%.3f", valid)
            .trimEnd('0')
            .trimEnd('.')
            .ifEmpty { "0" }
        return "#$formatted"
    }

    fun formatContinueSeriesBadgeLabel(seriesIndex: Float?, seriesTotalCount: Int): String {
        if (seriesTotalCount < 2) return formatSeriesIndexLabel(seriesIndex)
        val idx = formatSeriesIndexLabel(seriesIndex)
        return if (idx.isNotEmpty()) "$idx / $seriesTotalCount" else "$seriesTotalCount BOOKS"
    }

    fun formatBookStatusLabel(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
    ): String {
        val progress = doc.bookListProgress
        val pct = formatProgressPercent(progress)
        return when {
            isDownloading -> "DL…"
            doc.isDnfBook -> if (progress > 0f) "DNF · ${pct}%" else "DNF"
            !doc.isDownloaded && progress <= 0f -> "Cloud"
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ && progress > 0f -> "WTR · ${pct}%"
            else -> "${pct}%"
        }
    }

    fun formatContinueReadingTitle(doc: ReaderDocumentEntity): String =
        doc.title.trim().ifEmpty { if (doc.isBook) "Untitled Book" else "Untitled Article" }

    fun formatContinueReadingStatusLabel(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
    ): String {
        if (doc.isBook) return formatBookStatusLabel(doc, isDownloading)
        val progress = doc.readingProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val pct = formatProgressPercent(progress)
        return when {
            isDownloading -> "DL…"
            !doc.isDownloaded && progress <= 0f -> "Cloud"
            else -> "${pct}%"
        }
    }

    fun formatContinueReadingContentDescription(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
    ): String = "Continue reading ${formatContinueReadingTitle(doc)}, ${formatContinueReadingStatusLabel(doc, isDownloading)}"

    fun formatReaderFooterRightLabel(
        doc: ReaderDocumentEntity?,
        paginated: PaginatedDocument,
        pageIndex: Int,
        mode: ReaderFooterMetricMode,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        continuousProgressOverride: Float? = null,
        isPaginated: Boolean = true,
        dualPane: Boolean = false,
    ): String {
        val safeIdx = pageIndex.coerceIn(0, (paginated.pageCount - 1).coerceAtLeast(0))
        val progressFraction = continuousProgressOverride
            ?.takeIf { it.isFinite() }
            ?.coerceIn(0f, 1f)
            ?: paginated.progressForPage(safeIdx, dualPane = dualPane)
        val pct = formatProgressPercent(progressFraction)
        val isBook = doc?.isBook == true
        val effectiveMode = mode.normalized(isBook = isBook, isPaginated = isPaginated)

        val effectiveCpm = (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)

        val metricText: String? = when (effectiveMode) {
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK -> {
                if (!isPaginated) {
                    null
                } else {
                    val est = paginated.provisionalBookPageEstimate
                    if (!paginated.isComplete && est != null) {
                        val cur = est.pageOffset + safeIdx + 1
                        val total = maxOf(est.totalPages, cur)
                        if (isBook) "~$cur/$total in book" else "page ~$cur / $total"
                    } else {
                        val cur = safeIdx + 1
                        val total = paginated.pageCount.coerceAtLeast(1)
                        if (isBook) "$cur/$total in book" else "page $cur / $total"
                    }
                }
            }

            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK -> {
                val remChars = paginated.remainingCharsInBook(safeIdx)
                val dur = formatRemainingDuration(remChars, effectiveCpm)
                if (isBook) "$dur in book" else "$dur left"
            }

            ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER -> {
                val (chCur, chTotal) = paginated.chapterPagePosition(safeIdx)
                "$chCur/$chTotal in chapter"
            }

            ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER -> {
                val remChars = paginated.remainingCharsInChapter(safeIdx)
                val dur = formatRemainingDuration(remChars, effectiveCpm)
                "$dur in chapter"
            }
        }
        return when {
            isBook -> metricText ?: "$pct%"
            metricText == null -> "$pct%"
            else -> "$metricText · $pct%"
        }
    }

    private fun formatRemainingDuration(
        remainingChars: Int,
        charsPerMinute: Float,
    ): String {
        if (remainingChars <= 0) return "0m"
        val rawMinutes = remainingChars.toFloat() / charsPerMinute.coerceAtLeast(100f)
        if (rawMinutes < 0.85f) return "<1m"
        val totalMinutes = ceil(rawMinutes).toInt().coerceAtLeast(1)
        if (totalMinutes < 60) return "${totalMinutes}m"
        val hours = totalMinutes / 60
        val mins = totalMinutes % 60
        return if (mins == 0) "${hours}h" else "${hours}h ${mins}m"
    }

    fun countFeedUnseenRemaining(
        feedUnseenArticles: List<ReaderDocumentEntity>,
        sessionSeenIds: Set<String>,
    ): Int = feedUnseenArticles.count { !it.isSeen && it.id !in sessionSeenIds }

    fun formatFeedItemCounter(
        feedFilter: FeedFilter,
        feedUnseenArticles: List<ReaderDocumentEntity>,
        feedSeenArticles: List<ReaderDocumentEntity>,
        sessionSeenIds: Set<String>,
    ): Pair<String, String> = when (feedFilter) {
        FeedFilter.UNSEEN -> {
            val count = countFeedUnseenRemaining(feedUnseenArticles, sessionSeenIds)
            val noun = if (count == 1) "item" else "items"
            "$count unread" to "$count unread feed $noun"
        }

        FeedFilter.SEEN -> {
            val count = feedSeenArticles.size
            val noun = if (count == 1) "item" else "items"
            "$count read" to "$count read feed $noun"
        }
    }

    fun formatStorageSummary(stats: StorageStats): String {
        val totalMb = stats.totalBytes / (1024f * 1024f)
        val articlesMb = stats.articleBytes / (1024f * 1024f)
        val booksMb = stats.bookBytes / (1024f * 1024f)
        val coversMb = stats.coverBytes / (1024f * 1024f)
        return if (stats.faviconBytes > 0L) {
            val iconsMb = stats.faviconBytes / (1024f * 1024f)
            String.format(
                Locale.US,
                "%.1f MB total (%d articles %.1f MB · %d books %.1f MB · covers %.1f MB · icons %.1f MB)",
                totalMb,
                stats.cachedArticleCount,
                articlesMb,
                stats.cachedBookCount,
                booksMb,
                coversMb,
                iconsMb,
            )
        } else {
            String.format(
                Locale.US,
                "%.1f MB total (%d articles %.1f MB · %d books %.1f MB · covers %.1f MB)",
                totalMb,
                stats.cachedArticleCount,
                articlesMb,
                stats.cachedBookCount,
                booksMb,
                coversMb,
            )
        }
    }

    fun formatByteSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024f)
            else -> String.format(Locale.US, "%.1f MB", safe / (1024f * 1024f))
        }
    }
}
