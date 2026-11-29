package com.epod.reader.ui.components

import com.epod.reader.data.BookStatus
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.StorageStats
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.ui.FeedFilter
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pure formatting and layout-pagination math shared between Compose screens and JVM unit tests.
 */
object EInkFormatters {

    private val FEED_DATE_SAME_YEAR_FORMATTER = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val FEED_DATE_FULL_FORMATTER = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
    private val STATUS_CLOCK_FORMATTER = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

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

    fun formatArticleMeta(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val source = doc.sourceName.ifBlank { doc.author }.ifBlank { "Article" }
        val mins = estimateReadingMinutes(doc, charsPerMinute)
        val pct = formatProgressPercent(doc.readingProgress)
        val publishedMs = doc.feedPublishedAtMs.takeIf { it > 0L } ?: doc.addedAtMs
        val dateSegment = formatPublishedDateSegment(publishedMs, nowEpochMs)
        val suffix = when {
            isDownloading -> " · DL…"
            !doc.isDownloaded -> " · Cloud"
            else -> ""
        }
        return if (dateSegment != null) {
            "$source · $dateSegment · $mins min · $pct%$suffix"
        } else {
            "$source · $mins min · $pct%$suffix"
        }
    }

    fun formatFeedMeta(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val source = doc.sourceName.ifBlank { doc.author }.ifBlank { "Feed" }
        val mins = estimateReadingMinutes(doc, charsPerMinute)
        val publishedMs = doc.feedPublishedAtMs.takeIf { it > 0L } ?: doc.addedAtMs
        val dateSegment = formatPublishedDateSegment(publishedMs, nowEpochMs)
        val suffix = if (isDownloading) " · DL…" else ""
        return if (dateSegment != null) {
            "$source · $dateSegment · $mins min$suffix"
        } else {
            "$source · $mins min$suffix"
        }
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
        val mins = estimateReadingMinutes(doc, charsPerMinute)
        return buildList {
            if (source.isNotEmpty()) add(source)
            if (author.isNotEmpty() && !author.equals(source, ignoreCase = true)) add(author)
            if (dateSegment != null) add(dateSegment)
            add("$mins min")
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

    private fun estimateReadingMinutes(
        doc: ReaderDocumentEntity,
        charsPerMinute: Float,
    ): Int {
        val estimatedChars = when {
            doc.charCount > 0 -> doc.charCount.toFloat()
            doc.wordCount > 0 -> doc.wordCount.toFloat() * ReadingPaceTracker.STANDARD_CHARS_PER_WORD
            doc.readingMinutes > 0 -> doc.readingMinutes.toFloat() * ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
            else -> ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
        }
        val safeCpm = (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)
        return (estimatedChars / safeCpm).roundToInt().coerceAtLeast(1)
    }

    fun formatSeriesIndexLabel(seriesIndex: Float?): String {
        val valid = seriesIndex?.takeIf { it.isFinite() && it >= 0f } ?: return ""
        val formatted = String.format(Locale.US, "%.3f", valid)
            .trimEnd('0')
            .trimEnd('.')
            .ifEmpty { "0" }
        return "#$formatted"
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
        doc.title.trim().ifEmpty { "Untitled Book" }

    fun formatContinueReadingContentDescription(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
    ): String = "Continue reading ${formatContinueReadingTitle(doc)}, ${formatBookStatusLabel(doc, isDownloading)}"

    fun formatReaderFooterRightLabel(
        doc: ReaderDocumentEntity?,
        paginated: PaginatedDocument,
        pageIndex: Int,
        mode: ReaderFooterMetricMode,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        continuousProgressOverride: Float? = null,
    ): String {
        val safeIdx = pageIndex.coerceIn(0, (paginated.pageCount - 1).coerceAtLeast(0))
        val progressFraction = continuousProgressOverride
            ?.takeIf { it.isFinite() }
            ?.coerceIn(0f, 1f)
            ?: paginated.progressForPage(safeIdx)
        val pct = formatProgressPercent(progressFraction)
        val isBook = doc?.isBook == true
        val effectiveMode = mode.normalized(isBook = isBook)

        val effectiveCpm = (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)

        val metricText = when (effectiveMode) {
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK -> {
                val cur = safeIdx + 1
                val total = paginated.pageCount.coerceAtLeast(1)
                if (isBook) "$cur/$total in book" else "page $cur / $total"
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
        return if (isBook) metricText else "$metricText · $pct%"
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
            "$count seen" to "$count seen feed $noun"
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
}
