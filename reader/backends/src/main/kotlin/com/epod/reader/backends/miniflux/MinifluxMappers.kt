package com.epod.reader.backends.miniflux

import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.TabSlot

internal const val MINIFLUX_STATUS_UNREAD = "unread"
internal const val MINIFLUX_STATUS_READ = "read"
internal const val MINIFLUX_STATUS_REMOVED = "removed"

internal data class MinifluxHistoryCursor(
    val publishedBeforeSec: Long,
    val offset: Int,
)

internal fun parseMinifluxHistoryCursor(rawCursor: String?): MinifluxHistoryCursor? {
    val trimmed = rawCursor?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val colonIdx = trimmed.indexOf(':')
    return if (colonIdx >= 0) {
        val sec = trimmed.substring(0, colonIdx).toLongOrNull()?.takeIf { it > 0L } ?: return null
        val offset = trimmed.substring(colonIdx + 1).toIntOrNull()?.coerceAtLeast(0) ?: 0
        MinifluxHistoryCursor(publishedBeforeSec = sec, offset = offset)
    } else {
        val sec = trimmed.toLongOrNull()?.takeIf { it > 0L } ?: return null
        MinifluxHistoryCursor(publishedBeforeSec = sec, offset = 0)
    }
}

internal fun formatMinifluxHistoryCursor(
    publishedBeforeSec: Long,
    offset: Int,
): String = "$publishedBeforeSec:${offset.coerceAtLeast(0)}"

internal fun mapEntryToNormalized(
    entry: MinifluxEntryDto,
    feedsById: Map<Long, MinifluxFeedDto>,
    crawlerOverride: Boolean = false,
): NormalizedDocument {
    val feed = feedsById[entry.feedId] ?: entry.feed
    val rawHtml = entry.content?.takeIf { it.isNotBlank() }
    val isCrawlerEnabled = (feed?.crawler == true) || crawlerOverride
    val isFullText = isCrawlerEnabled && !rawHtml.isNullOrBlank()

    val publishedMs = IsoTimestamps.parseEpochMs(entry.publishedAt)
    val createdMs = IsoTimestamps.parseEpochMs(entry.createdAt)
    val changedMs = IsoTimestamps.parseEpochMs(entry.changedAt)
    val resolvedPublishedMs = publishedMs.takeIf { it > 0L }
        ?: createdMs.takeIf { it > 0L }
        ?: changedMs
    val resolvedAddedMs = createdMs.takeIf { it > 0L } ?: resolvedPublishedMs
    val resolvedUpdatedMs = maxOf(changedMs, resolvedPublishedMs, resolvedAddedMs)

    val cleanTitle = PlainTextSanitizer.sanitizeTitle(entry.title).ifEmpty { "Untitled Article" }
    val cleanAuthor = PlainTextSanitizer.sanitizeAuthor(entry.author)
    val cleanSourceName = PlainTextSanitizer.sanitizeSourceName(feed?.title).ifEmpty { "Feed" }
    val cleanSummary = PlainTextSanitizer.sanitizeSummary(rawHtml)
    val approxWords = PlainTextSanitizer.estimateWordCount(rawHtml)
    val readingMinutes = entry.readingTime.takeIf { it > 0 }
        ?: PlainTextSanitizer.estimateReadingMinutes(approxWords)

    val resolvedFeedId = entry.feedId.takeIf { it > 0L }?.toString()
        ?: feed?.id?.takeIf { it > 0L }?.toString()
    val feedHomeUrl = PlainTextSanitizer.sanitizeHttpUrl(feed?.siteUrl)
        ?: PlainTextSanitizer.sanitizeHttpUrl(feed?.feedUrl)

    return NormalizedDocument(
        remoteId = entry.id.toString(),
        tabSlot = TabSlot.FEED,
        location = NormalizedArticleLocation.FEED,
        title = cleanTitle,
        author = cleanAuthor,
        sourceName = cleanSourceName,
        summary = cleanSummary,
        wordCount = approxWords,
        readingMinutes = readingMinutes,
        coverUrl = null,
        sourceUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.url),
        htmlContent = rawHtml,
        isFullTextContent = isFullText,
        extractedContentUrl = null,
        isSeen = !entry.status.equals(MINIFLUX_STATUS_UNREAD, ignoreCase = true),
        readingProgress = 0f,
        isFavorite = entry.starred,
        remoteUpdatedAtMs = resolvedUpdatedMs,
        addedAtMs = resolvedAddedMs,
        publishedAtMs = resolvedPublishedMs,
        lastMovedAtMs = 0L,
        opaqueTagsJson = "[]",
        feedId = resolvedFeedId,
        feedHomeUrl = feedHomeUrl,
        sourceIconUrl = null,
    )
}

internal fun resolveEntryChangedSec(entry: MinifluxEntryDto): Long {
    val ms = IsoTimestamps.parseEpochMs(entry.changedAt).takeIf { it > 0L }
        ?: IsoTimestamps.parseEpochMs(entry.createdAt).takeIf { it > 0L }
        ?: IsoTimestamps.parseEpochMs(entry.publishedAt)
    return (ms / 1_000L).coerceAtLeast(0L)
}

internal fun resolveEntryPublishedSec(entry: MinifluxEntryDto): Long {
    val ms = IsoTimestamps.parseEpochMs(entry.publishedAt).takeIf { it > 0L }
        ?: IsoTimestamps.parseEpochMs(entry.createdAt).takeIf { it > 0L }
        ?: IsoTimestamps.parseEpochMs(entry.changedAt)
    return (ms / 1_000L).coerceAtLeast(0L)
}

internal fun isEligibleForHtmlChunk(
    doc: NormalizedDocument,
    knownLocalFeedRemoteIds: Set<String>,
): Boolean = !doc.htmlContent.isNullOrBlank() &&
    (doc.remoteId !in knownLocalFeedRemoteIds || doc.isFullTextContent)

internal fun NormalizedDocument.withoutHtmlContent(): NormalizedDocument =
    if (htmlContent != null) copy(htmlContent = null) else this
