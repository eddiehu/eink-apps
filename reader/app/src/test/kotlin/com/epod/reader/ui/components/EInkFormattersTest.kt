package com.epod.reader.ui.components

import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.StorageStats
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TocEntry
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.screens.formatTocHeaderTitle
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkFormattersTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

    @Test
    fun formatBookStatusLabel_and_formatStorageSummary_coverAllStates() {
        val baseBook = ReaderDocumentEntity(
            id = "b1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
            isDownloaded = false,
            readingProgress = 0f,
        )
        assertEquals("DL…", EInkFormatters.formatBookStatusLabel(baseBook, isDownloading = true))
        assertEquals("Cloud", EInkFormatters.formatBookStatusLabel(baseBook, isDownloading = false))
        assertEquals(
            "0%",
            EInkFormatters.formatBookStatusLabel(baseBook.copy(isDownloaded = true), isDownloading = false),
        )
        assertEquals(
            "42%",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(isDownloaded = false, readingProgress = 0.42f),
                isDownloading = false,
            ),
        )
        assertEquals(
            "100%",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(shelf = "finished", isDownloaded = false, readingProgress = 0f),
                isDownloading = false,
            ),
        )
        assertEquals(
            "100%",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(shelf = "finished", isDownloaded = false, readingProgress = 0.42f),
                isDownloading = false,
            ),
        )
        assertEquals(
            "100%",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(location = DocumentLocations.ARCHIVE, isDownloaded = false, readingProgress = 0f),
                isDownloading = false,
            ),
        )
        assertEquals(
            "DL…",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(shelf = "finished", isDownloaded = false, readingProgress = 0f),
                isDownloading = true,
            ),
        )
        assertEquals(
            "DNF",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, readingProgress = 0f),
                isDownloading = false,
            ),
        )
        assertEquals(
            "DNF · 34%",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, readingProgress = 0.34f),
                isDownloading = false,
            ),
        )
        assertEquals(
            "DL…",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, readingProgress = 0.34f),
                isDownloading = true,
            ),
        )
        assertEquals(
            "WTR · 25%",
            EInkFormatters.formatBookStatusLabel(
                baseBook.copy(shelf = "want_to_read", isDownloaded = true, readingProgress = 0.25f),
                isDownloading = false,
            ),
        )
        assertEquals("", EInkFormatters.formatSeriesIndexLabel(null))
        assertEquals("", EInkFormatters.formatSeriesIndexLabel(Float.NaN))
        assertEquals("", EInkFormatters.formatSeriesIndexLabel(-1f))
        assertEquals("#0", EInkFormatters.formatSeriesIndexLabel(0f))
        assertEquals("#0.5", EInkFormatters.formatSeriesIndexLabel(0.5f))
        assertEquals("#1", EInkFormatters.formatSeriesIndexLabel(1.0f))
        assertEquals("#2.5", EInkFormatters.formatSeriesIndexLabel(2.5f))
        assertEquals("#10", EInkFormatters.formatSeriesIndexLabel(10.0f))
        assertEquals("#1.25", EInkFormatters.formatSeriesIndexLabel(1.25f))

        val stats = StorageStats(
            cachedArticleCount = 7,
            cachedBookCount = 2,
            articleBytes = (1.5 * 1024 * 1024).toLong(),
            bookBytes = (1.5 * 1024 * 1024).toLong(),
            coverBytes = (0.5 * 1024 * 1024).toLong(),
        )
        assertEquals(
            "3.5 MB total (7 articles 1.5 MB · 2 books 1.5 MB · covers 0.5 MB)",
            EInkFormatters.formatStorageSummary(stats),
        )

        val statsWithIcons = stats.copy(faviconBytes = (0.2 * 1024 * 1024).toLong())
        assertEquals(
            "3.7 MB total (7 articles 1.5 MB · 2 books 1.5 MB · covers 0.5 MB · icons 0.2 MB)",
            EInkFormatters.formatStorageSummary(statsWithIcons),
        )
    }

    @Test
    fun formatReaderFooterRightLabel_handlesZeroSubMinuteExactHourAndHourMinuteBounds() {
        val doc = ParsedDocument.create(
            docId = "fmt_dur",
            title = "Duration",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("a".repeat(200))),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("b".repeat(400))),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("c".repeat(60_000))),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("d".repeat(65_000))),
            ),
            toc = listOf(
                TocEntry("Ch1", 0, 0),
                TocEntry("Ch2", 2, 0),
                TocEntry("Ch3", 4, 0),
                TocEntry("Ch4", 6, 0),
            ),
        )
        val paginated = engine.paginate(doc, 400, 800, ReaderFormatting(), finalPageFooterReservePx = 0)
        val book = ReaderDocumentEntity(
            id = "fmt_dur",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Duration",
        )
        // Empty / 0 remaining chars -> "0m in book"
        assertEquals(
            "0m in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = PaginatedDocument(docId = "fmt_empty", totalChars = 0, pages = emptyList()),
                pageIndex = 0,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                charsPerMinute = 1_000f,
            ),
        )
        // Ch1 remaining chars = 200 (on page 0 with remaining < 0.85 * 1000) -> "<1m in chapter"
        assertEquals(
            "<1m in chapter",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
                charsPerMinute = 1_000f,
            ),
        )
        // Exact 1h check: find page where remaining chars in chapter is 60_000 at 1000 CPM -> "1h in chapter"
        val ch3PageIdx = paginated.pages.indexOfFirst { it.activeChapterTitle == "Ch3" }
        assertTrue(ch3PageIdx >= 0)
        assertEquals(
            "1h in chapter",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = paginated,
                pageIndex = ch3PageIdx,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
                charsPerMinute = 1_000f,
            ),
        )
        // 65_000 chars at 1000 CPM -> "1h 5m in chapter"
        val ch4PageIdx = paginated.pages.indexOfFirst { it.activeChapterTitle == "Ch4" }
        assertTrue(ch4PageIdx >= 0)
        assertEquals(
            "1h 5m in chapter",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = paginated,
                pageIndex = ch4PageIdx,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
                charsPerMinute = 1_000f,
            ),
        )
    }

    @Test
    fun paginateItemsByHeight_packsTocRowsCleanly() {
        val pages = paginateItemsByHeight(
            items = listOf(10, 20, 30, 40),
            availableHeightPx = 50,
        ) { it }
        assertEquals(listOf(listOf(10, 20), listOf(30), listOf(40)), pages)
    }

    @Test
    fun formatters_adaptArticleAndFooterTimeEstimatesToCharsPerMinute() {
        val baseArticle = ReaderDocumentEntity(
            id = "art_fmt",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Speed Test",
            sourceName = "Example",
            wordCount = 1_000,
            readingMinutes = 5,
            charCount = 6_400,
            readingProgress = 0.25f,
            isDownloaded = true,
        )
        assertEquals("Example · 5 min · 25%", EInkFormatters.formatArticleMeta(baseArticle, isDownloading = false, charsPerMinute = 1_280f))
        assertEquals("Example · 3 min · 25%", EInkFormatters.formatArticleMeta(baseArticle, isDownloading = false, charsPerMinute = 2_560f))
        assertEquals("Example · 10 min · 25%", EInkFormatters.formatArticleMeta(baseArticle, isDownloading = false, charsPerMinute = 640f))

        val wordFallback = baseArticle.copy(charCount = 0, wordCount = 1_000)
        assertEquals("Example · 2 min · 25%", EInkFormatters.formatArticleMeta(wordFallback, isDownloading = false, charsPerMinute = 2_800f))

        val minFallback = baseArticle.copy(charCount = 0, wordCount = 0, readingMinutes = 4)
        assertEquals("Example · 8 min · 25%", EInkFormatters.formatArticleMeta(minFallback, isDownloading = false, charsPerMinute = 640f))

        val nov18_2026Ms = 1_795_003_200_000L
        val nov18_2025Ms = 1_763_467_200_000L
        val datedLater = baseArticle.copy(
            feedPublishedAtMs = nov18_2026Ms,
            isDownloaded = false,
        )
        assertEquals(
            "Example · Nov 18 · 5 min · 25% · Cloud",
            EInkFormatters.formatArticleMeta(
                doc = datedLater,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 86_400_000L,
            ),
        )
        assertEquals(
            "Example · Nov 18 · 5 min · 25% · DL…",
            EInkFormatters.formatArticleMeta(
                doc = datedLater,
                isDownloading = true,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 86_400_000L,
            ),
        )
        val priorYearLater = baseArticle.copy(
            feedPublishedAtMs = 0L,
            addedAtMs = nov18_2025Ms,
            isDownloaded = true,
        )
        assertEquals(
            "Example · Nov 18, 2025 · 5 min · 25%",
            EInkFormatters.formatArticleMeta(
                doc = priorYearLater,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )

        val longBody = "a".repeat(3_200)
        val ch2Body = "b".repeat(1_600)
        val doc = ParsedDocument.create(
            docId = "fmt_book",
            title = "Book",
            author = "Ada",
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain(longBody)),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain(ch2Body)),
            ),
            toc = listOf(
                TocEntry("Ch 1", 0, 0),
                TocEntry("Ch 2", 2, 0),
            ),
        )
        val paginated = engine.paginate(doc, 400, 800, ReaderFormatting(), finalPageFooterReservePx = 0)
        val bookEntity = ReaderDocumentEntity(
            id = "fmt_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
        )
        val articleEntity = bookEntity.copy(kind = DocumentKinds.ARTICLE)

        assertEquals(
            "12m in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = bookEntity,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                charsPerMinute = 400f,
            ),
        )
        assertEquals(
            "2m in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = bookEntity,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                charsPerMinute = 2_400f,
            ),
        )
        assertEquals(
            "4m in chapter",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = bookEntity,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
                charsPerMinute = 800f,
            ),
        )
        assertTrue(
            EInkFormatters.formatReaderFooterRightLabel(
                doc = articleEntity,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
                charsPerMinute = 2_400f,
            ).startsWith("2m left · "),
        )
    }

    @Test
    fun formatStatusClockAndBattery_formats12HourTimeWithoutSecondsAndOptionalBatteryPercent() {
        val utc = ZoneId.of("UTC")
        val morningMs = Instant.parse("2026-11-22T09:05:42Z").toEpochMilli()
        val noonMs = Instant.parse("2026-11-22T12:00:00Z").toEpochMilli()
        val afternoonMs = Instant.parse("2026-11-22T13:05:09Z").toEpochMilli()
        val twoThirtyPmMs = Instant.parse("2026-11-22T14:30:00Z").toEpochMilli()
        val midnightExactMs = Instant.parse("2026-11-22T00:00:00Z").toEpochMilli()
        val midnightMs = Instant.parse("2026-11-22T00:07:00Z").toEpochMilli()

        assertEquals("9:05 AM", EInkFormatters.formatStatusClockAndBattery(morningMs, batteryPercent = null, zoneId = utc))
        assertEquals("9:05 AM · 84%", EInkFormatters.formatStatusClockAndBattery(morningMs, batteryPercent = 84, zoneId = utc))
        assertEquals("12:00 PM", EInkFormatters.formatStatusClockAndBattery(noonMs, batteryPercent = null, zoneId = utc))
        assertEquals("12:00 PM · 50%", EInkFormatters.formatStatusClockAndBattery(noonMs, batteryPercent = 50, zoneId = utc))
        assertEquals("1:05 PM · 84%", EInkFormatters.formatStatusClockAndBattery(afternoonMs, batteryPercent = 84, zoneId = utc))
        assertEquals("2:30 PM · 50%", EInkFormatters.formatStatusClockAndBattery(twoThirtyPmMs, batteryPercent = 50, zoneId = utc))
        assertEquals("12:00 AM", EInkFormatters.formatStatusClockAndBattery(midnightExactMs, batteryPercent = null, zoneId = utc))
        assertEquals("12:07 AM · 0%", EInkFormatters.formatStatusClockAndBattery(midnightMs, batteryPercent = -5, zoneId = utc))
        assertEquals("9:05 AM · 100%", EInkFormatters.formatStatusClockAndBattery(morningMs, batteryPercent = 140, zoneId = utc))
    }

    @Test
    fun formatFeedMeta_formatsSourcePublishedDateMinutesAndActiveDownload() {
        val nov18_2026Ms = 1_795_003_200_000L
        val nov18_2025Ms = 1_763_467_200_000L

        val sameYearFeed = ReaderDocumentEntity(
            id = "feed_fmt_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Entry",
            sourceName = "Stratechery",
            charCount = 6_400,
            feedPublishedAtMs = nov18_2026Ms,
            isDownloaded = false,
        )
        assertEquals(
            "Stratechery · Nov 18 · 5 min",
            EInkFormatters.formatFeedMeta(
                doc = sameYearFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 86_400_000L,
            ),
        )
        assertEquals(
            "Stratechery · Nov 18 · 5 min · DL…",
            EInkFormatters.formatFeedMeta(
                doc = sameYearFeed,
                isDownloading = true,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 86_400_000L,
            ),
        )

        val priorYearFeed = sameYearFeed.copy(feedPublishedAtMs = nov18_2025Ms, sourceName = "", author = "Ben")
        assertEquals(
            "Ben · Nov 18, 2025 · 5 min",
            EInkFormatters.formatFeedMeta(
                doc = priorYearFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )

        val noDateFeed = sameYearFeed.copy(feedPublishedAtMs = 0L, addedAtMs = 0L)
        assertEquals(
            "Stratechery · 5 min",
            EInkFormatters.formatFeedMeta(
                doc = noDateFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )

        val dec31UtcMs = Instant.parse("2025-12-31T23:59:59Z").toEpochMilli()
        val jan1UtcMs = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val dec31Feed = sameYearFeed.copy(feedPublishedAtMs = dec31UtcMs)
        assertEquals(
            "Stratechery · Dec 31 · 5 min",
            EInkFormatters.formatFeedMeta(
                doc = dec31Feed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = dec31UtcMs,
            ),
        )
        assertEquals(
            "Stratechery · Dec 31, 2025 · 5 min",
            EInkFormatters.formatFeedMeta(
                doc = dec31Feed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = jan1UtcMs,
            ),
        )

        val addedAtFallbackFeed = sameYearFeed.copy(
            feedPublishedAtMs = 0L,
            addedAtMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli(),
        )
        assertEquals(
            "Stratechery · Jun 15 · 5 min",
            EInkFormatters.formatFeedMeta(
                doc = addedAtFallbackFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )
    }

    @Test
    fun formatReaderArticleHeaderMeta_formatsSourceDistinctAuthorDateAndMinutes() {
        val nov18_2026Ms = Instant.parse("2026-11-18T12:00:00Z").toEpochMilli()
        val nov18_2025Ms = Instant.parse("2025-11-18T12:00:00Z").toEpochMilli()

        val baseDoc = ReaderDocumentEntity(
            id = "art_hdr_fmt_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Header Meta Test",
            sourceName = "Stratechery",
            author = "Ben Thompson",
            charCount = 6_400,
            feedPublishedAtMs = nov18_2026Ms,
            addedAtMs = nov18_2025Ms,
        )

        assertEquals(
            "Stratechery · Ben Thompson · Nov 18 · 5 min",
            EInkFormatters.formatReaderArticleHeaderMeta(
                doc = baseDoc,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 86_400_000L,
            ),
        )
        assertEquals(
            "Stratechery · Ben Thompson · Nov 18 · 3 min",
            EInkFormatters.formatReaderArticleHeaderMeta(
                doc = baseDoc,
                charsPerMinute = 2_560f,
                nowEpochMs = nov18_2026Ms + 86_400_000L,
            ),
        )

        assertEquals(
            "Stratechery · Nov 18 · 5 min",
            EInkFormatters.formatReaderArticleHeaderMeta(
                doc = baseDoc.copy(author = "  stratechery "),
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )

        assertEquals(
            "Ben Thompson · Nov 18, 2025 · 5 min",
            EInkFormatters.formatReaderArticleHeaderMeta(
                doc = baseDoc.copy(sourceName = "  ", feedPublishedAtMs = nov18_2025Ms),
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )

        assertEquals(
            "Stratechery · Nov 18, 2025 · 5 min",
            EInkFormatters.formatReaderArticleHeaderMeta(
                doc = baseDoc.copy(author = "", feedPublishedAtMs = 0L, addedAtMs = nov18_2025Ms),
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )

        assertEquals(
            "5 min",
            EInkFormatters.formatReaderArticleHeaderMeta(
                doc = baseDoc.copy(sourceName = "", author = "", feedPublishedAtMs = 0L, addedAtMs = 0L),
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
            ),
        )
    }

    @Test
    fun formatFeedItemCounter_countsRemainingUnreadExcludingSessionSeenAndCountsSeenFilter() {
        fun feedDoc(id: String, isSeen: Boolean) = ReaderDocumentEntity(
            id = id,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Item $id",
            isSeen = isSeen,
        )

        val unseenList = listOf(
            feedDoc("u1", isSeen = false),
            feedDoc("u2", isSeen = false),
            feedDoc("u3", isSeen = true), // retained via sessionSeenIds
        )
        val seenList = listOf(
            feedDoc("s1", isSeen = true),
            feedDoc("s2", isSeen = true),
            feedDoc("s3", isSeen = true),
            feedDoc("s4", isSeen = true),
        )

        assertEquals(
            "2 unread" to "2 unread feed items",
            EInkFormatters.formatFeedItemCounter(
                feedFilter = FeedFilter.UNSEEN,
                feedUnseenArticles = unseenList,
                feedSeenArticles = seenList,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            "1 unread" to "1 unread feed item",
            EInkFormatters.formatFeedItemCounter(
                feedFilter = FeedFilter.UNSEEN,
                feedUnseenArticles = unseenList,
                feedSeenArticles = seenList,
                sessionSeenIds = setOf("u1"),
            ),
        )
        assertEquals(
            "0 unread" to "0 unread feed items",
            EInkFormatters.formatFeedItemCounter(
                feedFilter = FeedFilter.UNSEEN,
                feedUnseenArticles = unseenList,
                feedSeenArticles = seenList,
                sessionSeenIds = setOf("u1", "u2"),
            ),
        )
        assertEquals(
            "0 unread" to "0 unread feed items",
            EInkFormatters.formatFeedItemCounter(
                feedFilter = FeedFilter.UNSEEN,
                feedUnseenArticles = emptyList(),
                feedSeenArticles = seenList,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            "4 seen" to "4 seen feed items",
            EInkFormatters.formatFeedItemCounter(
                feedFilter = FeedFilter.SEEN,
                feedUnseenArticles = unseenList,
                feedSeenArticles = seenList,
                sessionSeenIds = setOf("u1"),
            ),
        )
        assertEquals(
            "1 seen" to "1 seen feed item",
            EInkFormatters.formatFeedItemCounter(
                feedFilter = FeedFilter.SEEN,
                feedUnseenArticles = unseenList,
                feedSeenArticles = listOf(feedDoc("s1", isSeen = true)),
                sessionSeenIds = emptySet(),
            ),
        )
    }

    @Test
    fun formatTocHeaderTitle_formatsNonNegativeEntryCount() {
        assertEquals("Contents (12)", formatTocHeaderTitle(12))
        assertEquals("Contents (0)", formatTocHeaderTitle(0))
        assertEquals("Contents (0)", formatTocHeaderTitle(-5))
    }

    @Test
    fun formatContinueReadingTitleAndContentDescription_formatsTitleFallbackAndStatus() {
        val readingBook = ReaderDocumentEntity(
            id = "cr_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "  Caliban's War ",
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        assertEquals("Caliban's War", EInkFormatters.formatContinueReadingTitle(readingBook))
        assertEquals(
            "Continue reading Caliban's War, 42%",
            EInkFormatters.formatContinueReadingContentDescription(readingBook, isDownloading = false),
        )
        assertEquals(
            "Continue reading Caliban's War, DL…",
            EInkFormatters.formatContinueReadingContentDescription(readingBook, isDownloading = true),
        )

        val untitledCloudBook = readingBook.copy(
            title = "   ",
            shelf = "want_to_read",
            readingProgress = 0f,
            isDownloaded = false,
        )
        assertEquals("Untitled Book", EInkFormatters.formatContinueReadingTitle(untitledCloudBook))
        assertEquals(
            "Continue reading Untitled Book, Cloud",
            EInkFormatters.formatContinueReadingContentDescription(untitledCloudBook, isDownloading = false),
        )

        val wtrStartedBook = readingBook.copy(
            shelf = "want_to_read",
            readingProgress = 0.25f,
        )
        assertEquals(
            "Continue reading Caliban's War, WTR · 25%",
            EInkFormatters.formatContinueReadingContentDescription(wtrStartedBook, isDownloading = false),
        )
    }

    @Test
    fun formatReaderFooterRightLabel_appliesContinuousProgressOverrideForArticlesOnly() {
        val doc = ParsedDocument.create(
            docId = "fmt_cont",
            title = "Article",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("a".repeat(800))),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("b".repeat(800))),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("c".repeat(800))),
            ),
        )
        val paginated = engine.paginate(doc, 400, 800, ReaderFormatting(), finalPageFooterReservePx = 0)
        val article = ReaderDocumentEntity(
            id = "fmt_cont",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Article",
        )
        val book = article.copy(kind = DocumentKinds.BOOK)

        assertEquals(
            "page 1 / 3 · 42%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                continuousProgressOverride = 0.416f,
            ),
        )
        assertEquals(
            "page 1 / 3 · 0%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                continuousProgressOverride = -0.3f,
            ),
        )
        assertEquals(
            "page 1 / 3 · 100%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                continuousProgressOverride = 1.5f,
            ),
        )
        // NaN falls back cleanly to page progress
        assertEquals(
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                continuousProgressOverride = null,
            ),
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                continuousProgressOverride = Float.NaN,
            ),
        )
        // Books omit percentage suffix regardless of continuousProgressOverride
        assertEquals(
            "1/3 in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                continuousProgressOverride = 0.416f,
            ),
        )
    }
}
