package com.epod.reader.backends.feedbin

import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.TabSlot
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class FeedbinIconIndex(
    private val byExactHost: Map<String, String>,
    private val byBareHost: Map<String, String>,
) {
    fun resolveForUrls(vararg urls: String?): String? {
        for (rawUrl in urls) {
            val host = rawUrl?.toHttpUrlOrNull()?.host?.trim()?.lowercase(Locale.US) ?: continue
            byExactHost[host]?.let { return it }
            val bare = host.removePrefix("www.")
            byBareHost[bare]?.let { return it }
        }
        return null
    }

    companion object {
        val EMPTY = FeedbinIconIndex(emptyMap(), emptyMap())
    }
}

internal fun buildFeedbinIconIndex(icons: List<FeedbinIconDto>): FeedbinIconIndex {
    if (icons.isEmpty()) return FeedbinIconIndex.EMPTY
    val exact = LinkedHashMap<String, String>(icons.size)
    val bare = LinkedHashMap<String, String>(icons.size)
    for (icon in icons) {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(icon.url) ?: continue
        val host = icon.host.trim().lowercase(Locale.US)
        if (host.isEmpty()) continue
        exact.putIfAbsent(host, cleanUrl)
        bare.putIfAbsent(host.removePrefix("www."), cleanUrl)
    }
    return FeedbinIconIndex(exact, bare)
}

internal fun mapFeedbinOnDemandEntry(
    entry: FeedbinEntryDto,
    tabSlot: TabSlot,
): NormalizedDocument? {
    val html = buildFeedbinEntryHtml(entry) ?: return null
    val location = if (tabSlot == TabSlot.FEED) {
        NormalizedArticleLocation.FEED
    } else {
        NormalizedArticleLocation.LATER
    }
    val host = PlainTextSanitizer.sanitizeHttpUrl(entry.url)
        ?.toHttpUrlOrNull()
        ?.host
        ?.removePrefix("www.")
        ?.let(PlainTextSanitizer::sanitizeSourceName)
        ?.takeIf { it.isNotEmpty() }
    val fallbackSource = if (tabSlot == TabSlot.LATER) "Feedbin Pages" else "Feedbin"
    return mapFeedbinEntryToNormalized(
        entry = entry,
        tabSlot = tabSlot,
        location = location,
        sourceName = host ?: fallbackSource,
        feedHomeUrl = null,
        sourceIconUrl = null,
        htmlContent = html,
        isSeen = false,
        isFavorite = false,
    )
}

internal fun mapFeedbinFeedEntry(
    entry: FeedbinEntryDto,
    subscription: FeedbinSubscriptionDto?,
    iconIndex: FeedbinIconIndex,
    unreadIds: Set<Long>,
    starredIds: Set<Long>,
): NormalizedDocument {
    val siteUrl = PlainTextSanitizer.sanitizeHttpUrl(subscription?.siteUrl)
    val feedUrl = PlainTextSanitizer.sanitizeHttpUrl(subscription?.feedUrl)
    val homeUrl = siteUrl ?: feedUrl
    val iconUrl = iconIndex.resolveForUrls(siteUrl, feedUrl, entry.url)
    val sourceName = PlainTextSanitizer.sanitizeSourceName(subscription?.title)
        .ifEmpty {
            homeUrl?.toHttpUrlOrNull()?.host?.removePrefix("www.")
                ?.let(PlainTextSanitizer::sanitizeSourceName).orEmpty()
        }
        .ifEmpty { "Feedbin" }
    return mapFeedbinEntryToNormalized(
        entry = entry,
        tabSlot = TabSlot.FEED,
        location = NormalizedArticleLocation.FEED,
        sourceName = sourceName,
        feedHomeUrl = homeUrl,
        sourceIconUrl = iconUrl,
        htmlContent = buildFeedbinEntryHtml(entry),
        isSeen = entry.id !in unreadIds,
        isFavorite = entry.id in starredIds,
    )
}

internal fun mapFeedbinPagesEntry(
    entry: FeedbinEntryDto,
    iconIndex: FeedbinIconIndex,
    unreadIds: Set<Long>,
    starredIds: Set<Long>,
    includeHtmlContent: Boolean,
): NormalizedDocument {
    val cleanSourceUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.url)
    val host = cleanSourceUrl?.toHttpUrlOrNull()?.host?.removePrefix("www.")
    val sourceName = PlainTextSanitizer.sanitizeSourceName(host).ifEmpty { "Feedbin Pages" }
    val isUnread = entry.id in unreadIds
    val location = if (isUnread) NormalizedArticleLocation.LATER else NormalizedArticleLocation.ARCHIVE
    val htmlContent = if (includeHtmlContent && location == NormalizedArticleLocation.LATER) {
        buildFeedbinEntryHtml(entry)
    } else {
        null
    }
    return mapFeedbinEntryToNormalized(
        entry = entry,
        tabSlot = TabSlot.LATER,
        location = location,
        sourceName = sourceName,
        feedHomeUrl = cleanSourceUrl?.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" },
        sourceIconUrl = iconIndex.resolveForUrls(cleanSourceUrl),
        htmlContent = htmlContent,
        isSeen = !isUnread,
        isFavorite = entry.id in starredIds,
    )
}

internal fun mapFeedbinEntryToNormalized(
    entry: FeedbinEntryDto,
    tabSlot: TabSlot,
    location: NormalizedArticleLocation,
    sourceName: String,
    feedHomeUrl: String?,
    sourceIconUrl: String?,
    htmlContent: String?,
    isSeen: Boolean,
    isFavorite: Boolean,
): NormalizedDocument {
    val publishedMs = IsoTimestamps.parseEpochMs(entry.publishedIso)
    val createdMs = IsoTimestamps.parseEpochMs(entry.createdAtIso)
    val resolvedPublishedMs = publishedMs.takeIf { it > 0L } ?: createdMs
    val resolvedAddedMs = createdMs.takeIf { it > 0L } ?: resolvedPublishedMs
    val cleanTitle = PlainTextSanitizer.sanitizeTitle(entry.title).ifEmpty { "Untitled Article" }
    val cleanAuthor = PlainTextSanitizer.sanitizeAuthor(entry.author)
    val cleanSummary = PlainTextSanitizer.sanitizeSummary(entry.summary ?: entry.content)
    val approxWords = PlainTextSanitizer.estimateWordCount(htmlContent ?: entry.summary ?: entry.content)
    val readingMinutes = PlainTextSanitizer.estimateReadingMinutes(approxWords)
    return NormalizedDocument(
        remoteId = entry.id.toString(),
        tabSlot = tabSlot,
        location = location,
        title = cleanTitle,
        author = cleanAuthor,
        sourceName = sourceName,
        summary = cleanSummary,
        wordCount = approxWords,
        readingMinutes = readingMinutes,
        coverUrl = null,
        sourceUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.url),
        htmlContent = htmlContent,
        isFullTextContent = false,
        extractedContentUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.extractedContentUrl),
        isSeen = isSeen,
        readingProgress = 0f,
        isFavorite = isFavorite,
        remoteUpdatedAtMs = maxOf(resolvedPublishedMs, resolvedAddedMs),
        addedAtMs = resolvedAddedMs,
        publishedAtMs = resolvedPublishedMs,
        lastMovedAtMs = 0L,
        opaqueTagsJson = "[]",
        feedId = entry.feedId.toString(),
        feedHomeUrl = feedHomeUrl,
        sourceIconUrl = sourceIconUrl,
    )
}

internal fun buildFeedbinEntryHtml(entry: FeedbinEntryDto): String? {
    val content = entry.content?.takeIf { it.isNotBlank() }
    if (content != null) return content
    val summary = entry.summary?.takeIf { it.isNotBlank() } ?: return null
    return "<p>${HtmlEntities.escape(summary)}</p>"
}

internal fun isFeedbinPagesFeed(feed: FeedbinFeedDto): Boolean {
    val feedUrl = feed.feedUrl?.trim()
    val siteUrl = feed.siteUrl?.trim()
    if (isFeedbinPagesUrl(feedUrl) || isFeedbinPagesUrl(siteUrl)) {
        return true
    }
    if (!feed.title?.trim().equals("Pages", ignoreCase = true)) {
        return false
    }
    val host = (feedUrl ?: siteUrl)?.toHttpUrlOrNull()?.host?.lowercase(Locale.US)
    return host == null ||
        host == "feedbin.com" ||
        host.endsWith(".feedbin.com") ||
        host == "localhost" ||
        host == "127.0.0.1"
}

internal fun isFeedbinPagesUrl(rawUrl: String?): Boolean {
    val parsed = rawUrl?.toHttpUrlOrNull() ?: return false
    val host = parsed.host.lowercase(Locale.US)
    val isFeedbinHost = host == "feedbin.com" ||
        host.endsWith(".feedbin.com") ||
        host == "localhost" ||
        host == "127.0.0.1"
    return isFeedbinHost && parsed.encodedPath.contains("/pages", ignoreCase = true)
}
