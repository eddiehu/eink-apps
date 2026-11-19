package com.epod.reader.ui.components

import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.StorageStats
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ReaderFooterMetricMode
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pure formatting and layout-pagination math shared between Compose screens and JVM unit tests.
 */
object EInkFormatters {

    const val PAGER_BAR_RESERVE_DP = 47f
    private val FEED_DATE_SAME_YEAR_FORMATTER = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val FEED_DATE_FULL_FORMATTER = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

    fun formatProgressPercent(progress: Float): Int =
        (progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f)
            .times(100f)
            .roundToInt()
            .coerceIn(0, 100)

    fun formatArticleMeta(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    ): String {
        val source = doc.sourceName.ifBlank { doc.author }.ifBlank { "Article" }
        val mins = estimateReadingMinutes(doc, charsPerMinute)
        val pct = formatProgressPercent(doc.readingProgress)
        val suffix = when {
            isDownloading -> " · DL…"
            !doc.isDownloaded -> " · Cloud"
            else -> ""
        }
        return "$source · $mins min · $pct%$suffix"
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
        val dateSegment = if (publishedMs > 0L) {
            val pubDate = Instant.ofEpochMilli(publishedMs).atOffset(ZoneOffset.UTC)
            val safeNowMs = nowEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            val nowYear = Instant.ofEpochMilli(safeNowMs).atOffset(ZoneOffset.UTC).year
            val formatter = if (pubDate.year == nowYear) {
                FEED_DATE_SAME_YEAR_FORMATTER
            } else {
                FEED_DATE_FULL_FORMATTER
            }
            formatter.format(pubDate)
        } else {
            null
        }
        val suffix = if (isDownloading) " · DL…" else ""
        return if (dateSegment != null) {
            "$source · $dateSegment · $mins min$suffix"
        } else {
            "$source · $mins min$suffix"
        }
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

    fun formatBookStatusLabel(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
    ): String = when {
        isDownloading -> "DL…"
        !doc.isDownloaded && doc.readingProgress <= 0f -> "Cloud"
        else -> "${formatProgressPercent(doc.readingProgress)}%"
    }

    fun formatReaderFooterRightLabel(
        doc: ReaderDocumentEntity?,
        paginated: PaginatedDocument,
        pageIndex: Int,
        mode: ReaderFooterMetricMode,
        charsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    ): String {
        val safeIdx = pageIndex.coerceIn(0, (paginated.pageCount - 1).coerceAtLeast(0))
        val pct = formatProgressPercent(paginated.progressForPage(safeIdx))
        val isBook = doc?.isBook == true
        val effectiveMode = if (!isBook) {
            when (mode) {
                ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER -> ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK
                ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER -> ReaderFooterMetricMode.TIME_LEFT_IN_BOOK
                else -> mode
            }
        } else {
            mode
        }

        val effectiveCpm = (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)

        val metricText = when (effectiveMode) {
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK -> {
                val cur = safeIdx + 1
                val total = paginated.pageCount.coerceAtLeast(1)
                if (isBook) "page $cur / $total in book" else "page $cur / $total"
            }

            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK -> {
                val remChars = paginated.remainingCharsInBook(safeIdx)
                val dur = formatRemainingDuration(remChars, effectiveCpm)
                if (isBook) "$dur left in book" else "$dur left"
            }

            ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER -> {
                val (chCur, chTotal) = paginated.chapterPagePosition(safeIdx)
                "page $chCur / $chTotal in chapter"
            }

            ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER -> {
                val remChars = paginated.remainingCharsInChapter(safeIdx)
                val dur = formatRemainingDuration(remChars, effectiveCpm)
                "$dur left in chapter"
            }
        }
        return "$metricText · $pct%"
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

    fun formatCompactStorageSummary(stats: StorageStats): String {
        val totalMb = stats.totalBytes / (1024f * 1024f)
        return String.format(
            Locale.US,
            "%.1f MB (%d articles · %d books)",
            totalMb,
            stats.cachedArticleCount,
            stats.cachedBookCount,
        )
    }

    fun formatStorageSummary(stats: StorageStats): String {
        val totalMb = stats.totalBytes / (1024f * 1024f)
        val articlesMb = stats.articleBytes / (1024f * 1024f)
        val booksMb = stats.bookBytes / (1024f * 1024f)
        val coversMb = stats.coverBytes / (1024f * 1024f)
        return String.format(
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

    fun formatPerformanceSummary(
        coldStartMs: Long?,
        totalPssMb: Float,
        cpuTimeMs: Long,
    ): String {
        val startupPart = if (coldStartMs != null && coldStartMs > 0L) {
            "Startup: ${coldStartMs} ms"
        } else {
            "Startup: —"
        }
        val ramPart = String.format(Locale.US, "RAM: %.1f MB PSS", totalPssMb.coerceAtLeast(0f))
        val cpuPart = String.format(Locale.US, "CPU: %.2fs", cpuTimeMs.coerceAtLeast(0L) / 1000f)
        return "$startupPart · $ramPart · $cpuPart"
    }

    fun <T> paginateItemsByHeight(
        items: List<T>,
        availableHeightPx: Int,
        measureItemHeightPx: (T) -> Int,
    ): List<List<T>> {
        if (items.isEmpty()) return listOf(emptyList())
        val maxPx = availableHeightPx.coerceAtLeast(1)
        val pages = mutableListOf<List<T>>()
        var currentPage = mutableListOf<T>()
        var usedPx = 0

        for (item in items) {
            val itemHeightPx = measureItemHeightPx(item).coerceAtLeast(1)
            if (currentPage.isNotEmpty() && usedPx + itemHeightPx > maxPx) {
                pages.add(currentPage)
                currentPage = mutableListOf(item)
                usedPx = itemHeightPx
            } else {
                currentPage.add(item)
                usedPx += itemHeightPx
            }
        }
        if (currentPage.isNotEmpty()) {
            pages.add(currentPage)
        }
        return pages
    }
}
