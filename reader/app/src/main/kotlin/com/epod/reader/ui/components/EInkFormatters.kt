package com.epod.reader.ui.components

import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.StorageStats
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure formatting and layout-pagination math shared between Compose screens and JVM unit tests.
 */
object EInkFormatters {

    const val PAGER_BAR_RESERVE_DP = 47f

    fun formatProgressPercent(progress: Float): Int =
        (progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f)
            .times(100f)
            .roundToInt()
            .coerceIn(0, 100)

    fun formatArticleMeta(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
    ): String {
        val source = doc.sourceName.ifBlank { doc.author }.ifBlank { "Article" }
        val mins = doc.readingMinutes.coerceAtLeast(1)
        val pct = formatProgressPercent(doc.readingProgress)
        val suffix = when {
            isDownloading -> " · DL…"
            !doc.isDownloaded -> " · Cloud"
            else -> ""
        }
        return "$source · $mins min · $pct%$suffix"
    }

    fun formatBookStatusLabel(
        doc: ReaderDocumentEntity,
        isDownloading: Boolean,
    ): String = when {
        isDownloading -> "DL…"
        !doc.isDownloaded && doc.readingProgress <= 0f -> "Cloud"
        else -> "${formatProgressPercent(doc.readingProgress)}%"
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
