package com.epod.reader.backends.readwise

import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.TabSlot
import java.net.URI

internal const val READWISE_LOC_FEED = "feed"
internal const val READWISE_LOC_LATER = "later"
internal const val READWISE_LOC_ARCHIVE = "archive"
internal const val READWISE_CATEGORY_EPUB = "epub"
internal const val READWISE_CATEGORY_PDF = "pdf"

private val READWISE_NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
private val READWISE_MULTI_SPACE_REGEX = Regex("\\s+")

internal fun isEpubCandidate(doc: ReaderApiDocument): Boolean =
    doc.id.isNotBlank() && doc.category?.equals(READWISE_CATEGORY_EPUB, ignoreCase = true) == true

internal fun isArticleCandidate(doc: ReaderApiDocument): Boolean {
    if (doc.id.isBlank()) return false
    val cat = doc.category?.trim()?.lowercase()
    return cat != READWISE_CATEGORY_EPUB && cat != "highlight" && cat != "note"
}

internal fun ReaderApiDocument.toNormalizedArticle(
    tabSlot: TabSlot,
    location: NormalizedArticleLocation,
): NormalizedDocument {
    val tagsList = parsedTagNames()
    val sanitizedTitle = PlainTextSanitizer.sanitizeTitle(title).ifEmpty { "Untitled Article" }
    val sanitizedAuthor = PlainTextSanitizer.sanitizeAuthor(author)
    val sanitizedSourceName = extractReadwiseSourceName(this, sanitizedAuthor)
    val sanitizedCoverUrl = PlainTextSanitizer.sanitizeHttpUrl(imageUrl)
    val sanitizedSourceUrl = PlainTextSanitizer.sanitizeHttpUrl(sourceUrl)
        ?: PlainTextSanitizer.sanitizeHttpUrl(url)
    val addedMs = IsoTimestamps.parseEpochMs(savedAt ?: createdAt)
    val publishedMs = resolvedPublishedAtMs().takeIf { it > 0L } ?: addedMs
    val updatedMs = IsoTimestamps.parseEpochMs(updatedAt)
    val lastMovedMs = IsoTimestamps.parseEpochMs(lastMovedAt)
    val inlineHtml = htmlContent?.takeIf { it.isNotBlank() }

    return NormalizedDocument(
        remoteId = id,
        tabSlot = tabSlot,
        location = location,
        title = sanitizedTitle,
        author = sanitizedAuthor,
        sourceName = sanitizedSourceName,
        summary = normalizedSummary(),
        wordCount = wordCount ?: 0,
        readingMinutes = estimatedReadingMinutes(),
        coverUrl = sanitizedCoverUrl,
        sourceUrl = sanitizedSourceUrl,
        htmlContent = inlineHtml,
        isFullTextContent = inlineHtml != null,
        isSeen = !firstOpenedAt.isNullOrBlank(),
        seenAtMs = IsoTimestamps.parseEpochMs(firstOpenedAt),
        readingProgress = readingProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f,
        isFavorite = ReadwiseTags.hasFavoriteTag(tagsList),
        remoteUpdatedAtMs = updatedMs,
        addedAtMs = addedMs,
        publishedAtMs = publishedMs,
        lastMovedAtMs = lastMovedMs,
        opaqueTagsJson = ReadwiseTags.encodeTagsJson(tagsList),
    )
}

internal fun ReaderApiDocument.toNormalizedBook(
    matchedBook: ReadwiseBook?,
): NormalizedBook {
    val tagsList = parsedTagNames()
    val shelf = matchedBook?.toNormalizedShelf()
    val epubUpdatedMs = IsoTimestamps.parseEpochMs(updatedAt)
    val bookUpdatedMs = IsoTimestamps.parseEpochMs(matchedBook?.updatedAt)
    val resolvedLocation = when {
        shelf != null && bookUpdatedMs > 0L && bookUpdatedMs > epubUpdatedMs -> {
            if (shelf == NormalizedBookShelf.FINISHED) {
                NormalizedArticleLocation.ARCHIVE
            } else {
                NormalizedArticleLocation.LATER
            }
        }
        location?.trim()?.lowercase() == READWISE_LOC_ARCHIVE -> NormalizedArticleLocation.ARCHIVE
        else -> NormalizedArticleLocation.LATER
    }
    val isDoneBook = shelf == NormalizedBookShelf.FINISHED ||
        shelf == NormalizedBookShelf.DID_NOT_FINISH ||
        resolvedLocation == NormalizedArticleLocation.ARCHIVE
    val epubProgress = readingProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    val mcpProgress = matchedBook?.progress
        ?.takeIf { it.isFinite() }
        ?.coerceIn(0f, 1f)
        ?.takeUnless {
            shelf != NormalizedBookShelf.FINISHED &&
                resolvedLocation != NormalizedArticleLocation.ARCHIVE &&
                it >= 1f &&
                epubProgress < 1f
        }
    val resolvedProgress = when {
        mcpProgress == null -> epubProgress
        bookUpdatedMs > 0L && bookUpdatedMs >= epubUpdatedMs -> mcpProgress
        epubUpdatedMs > bookUpdatedMs -> epubProgress
        else -> maxOf(epubProgress, mcpProgress)
    }
    val addedMs = IsoTimestamps.parseEpochMs(savedAt ?: createdAt)
    val activityMs = if (isDoneBook ||
        resolvedProgress > 0f ||
        shelf == NormalizedBookShelf.CURRENTLY_READING
    ) {
        maxOf(
            IsoTimestamps.parseEpochMs(lastMovedAt),
            IsoTimestamps.parseEpochMs(lastOpenedAt),
            bookUpdatedMs,
            epubUpdatedMs,
        )
    } else {
        0L
    }
    val cover = PlainTextSanitizer.sanitizeHttpUrl(matchedBook?.coverUrl)
        ?: PlainTextSanitizer.sanitizeHttpUrl(imageUrl)
    val rawTitle = PlainTextSanitizer.sanitizeTitle(title)
        .ifEmpty { PlainTextSanitizer.sanitizeTitle(matchedBook?.title) }
        .ifEmpty { "Untitled Book" }
    val rawAuthor = PlainTextSanitizer.sanitizeAuthor(author)
        .ifEmpty { PlainTextSanitizer.sanitizeAuthor(matchedBook?.author) }

    return NormalizedBook(
        remoteDocId = id,
        remoteBookId = matchedBook?.id,
        shelf = shelf,
        location = resolvedLocation,
        title = rawTitle,
        author = rawAuthor,
        wordCount = wordCount ?: 0,
        readingMinutes = estimatedReadingMinutes(),
        pageCount = matchedBook?.pageCount?.takeIf { it > 0 } ?: 0,
        coverUrl = cover,
        rawDownloadUrl = PlainTextSanitizer.sanitizeHttpUrl(rawSourceUrl),
        readingProgress = resolvedProgress,
        isFavorite = ReadwiseTags.hasFavoriteTag(tagsList),
        remoteUpdatedAtMs = maxOf(epubUpdatedMs, bookUpdatedMs),
        addedAtMs = addedMs,
        lastActivityAtMs = activityMs,
        opaqueTagsJson = ReadwiseTags.encodeTagsJson(tagsList),
    )
}

internal fun extractReadwiseSourceName(doc: ReaderApiDocument, sanitizedAuthor: String): String {
    PlainTextSanitizer.sanitizeSourceName(doc.siteName).takeIf { it.isNotEmpty() }?.let { return it }
    val candidateUrl = doc.sourceUrl?.takeIf { it.isNotBlank() } ?: doc.url
    val host = runCatching { URI(candidateUrl).host }.getOrNull()
        ?.removePrefix("www.")
        ?.let(PlainTextSanitizer::sanitizeSourceName)
    if (!host.isNullOrEmpty() && !host.contains("readwise.io")) {
        return host
    }
    PlainTextSanitizer.sanitizeSourceName(sanitizedAuthor).takeIf { it.isNotEmpty() }?.let { return it }
    return "Article"
}

internal fun ReadwiseBook.toNormalizedShelf(): NormalizedBookShelf? = when {
    isFinished -> NormalizedBookShelf.FINISHED
    isDidNotFinish -> NormalizedBookShelf.DID_NOT_FINISH
    isCurrentlyReading -> NormalizedBookShelf.CURRENTLY_READING
    normalizedShelf == "want_to_read" || normalizedShelf == "to_read" -> NormalizedBookShelf.WANT_TO_READ
    else -> null
}

internal fun NormalizedBookShelf.toReadwiseShelf(): String = when (this) {
    NormalizedBookShelf.WANT_TO_READ -> "want_to_read"
    NormalizedBookShelf.CURRENTLY_READING -> "currently_reading"
    NormalizedBookShelf.FINISHED -> "finished"
    NormalizedBookShelf.DID_NOT_FINISH -> "did_not_finish"
}

internal fun titlesMatch(a: String?, b: String?): Boolean {
    val na = normalizeReadwiseCompareKey(a)
    val nb = normalizeReadwiseCompareKey(b)
    if (na.isEmpty() || nb.isEmpty()) return false
    return na == nb
}

internal fun authorsCompatible(a: String?, b: String?): Boolean {
    val na = normalizeReadwiseCompareKey(a)
    val nb = normalizeReadwiseCompareKey(b)
    if (na.isEmpty() || nb.isEmpty()) return true
    return na == nb || na.contains(nb) || nb.contains(na)
}

private fun normalizeReadwiseCompareKey(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    return raw.lowercase()
        .substringBefore(':')
        .substringBefore(" - ")
        .replace(READWISE_NON_ALNUM_REGEX, " ")
        .trim()
        .replace(READWISE_MULTI_SPACE_REGEX, " ")
}
