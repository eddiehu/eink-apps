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
import com.epod.reader.engine.ProvisionalBookPageEstimate
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TocEntry
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.screens.formatTocHeaderTitle
import com.epod.reader.ui.screens.resolveReaderBottomProgressFraction
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertEquals(
            ArticleCardMeta("Example", "5 min · 25%", null),
            EInkFormatters.formatArticleCardMeta(baseArticle, isDownloading = false, charsPerMinute = 1_280f),
        )
        assertEquals(
            ArticleCardMeta("Example", "3 min · 25%", null),
            EInkFormatters.formatArticleCardMeta(baseArticle, isDownloading = false, charsPerMinute = 2_560f),
        )
        assertEquals(
            ArticleCardMeta("Example", "10 min · 25%", null),
            EInkFormatters.formatArticleCardMeta(baseArticle, isDownloading = false, charsPerMinute = 640f),
        )

        val wordFallback = baseArticle.copy(charCount = 0, wordCount = 1_000)
        assertEquals(
            ArticleCardMeta("Example", "2 min · 25%", null),
            EInkFormatters.formatArticleCardMeta(wordFallback, isDownloading = false, charsPerMinute = 2_800f),
        )

        val minFallback = baseArticle.copy(charCount = 0, wordCount = 0, readingMinutes = 4)
        assertEquals(
            ArticleCardMeta("Example", "8 min · 25%", null),
            EInkFormatters.formatArticleCardMeta(minFallback, isDownloading = false, charsPerMinute = 640f),
        )

        val utc = ZoneOffset.UTC
        val nov18_2026Ms = Instant.parse("2026-11-18T12:00:00Z").toEpochMilli()
        val nov18_2025Ms = Instant.parse("2025-11-18T12:00:00Z").toEpochMilli()
        val datedLater = baseArticle.copy(
            feedPublishedAtMs = nov18_2026Ms,
            isDownloaded = false,
        )
        assertEquals(
            ArticleCardMeta("Example", "5 min · 25% · Cloud", "1d"),
            EInkFormatters.formatArticleCardMeta(
                doc = datedLater,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 86_400_000L,
                zoneId = utc,
            ),
        )
        assertEquals(
            ArticleCardMeta("Example", "5 min · 25% · DL…", "Nov 18"),
            EInkFormatters.formatArticleCardMeta(
                doc = datedLater,
                isDownloading = true,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 10 * 86_400_000L,
                zoneId = utc,
            ),
        )
        val priorYearLater = baseArticle.copy(
            feedPublishedAtMs = 0L,
            addedAtMs = nov18_2025Ms,
            isDownloaded = true,
        )
        assertEquals(
            ArticleCardMeta("Example", "5 min · 25%", "Nov 18 '25"),
            EInkFormatters.formatArticleCardMeta(
                doc = priorYearLater,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
                zoneId = utc,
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
    fun formatFeedCardMeta_formatsSourcePublishedDateMinutesAndActiveDownload() {
        val utc = ZoneOffset.UTC
        val nov18_2026Ms = Instant.parse("2026-11-18T12:00:00Z").toEpochMilli()
        val nov18_2025Ms = Instant.parse("2025-11-18T12:00:00Z").toEpochMilli()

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
            ArticleCardMeta("Stratechery", "5 min", "3h"),
            EInkFormatters.formatFeedCardMeta(
                doc = sameYearFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 3 * 3_600_000L,
                zoneId = utc,
            ),
        )
        assertEquals(
            ArticleCardMeta("Stratechery", "5 min · DL…", "Nov 18"),
            EInkFormatters.formatFeedCardMeta(
                doc = sameYearFeed,
                isDownloading = true,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms + 7 * 86_400_000L,
                zoneId = utc,
            ),
        )

        val priorYearFeed = sameYearFeed.copy(feedPublishedAtMs = nov18_2025Ms, sourceName = "", author = "Ben")
        assertEquals(
            ArticleCardMeta("Ben", "5 min", "Nov 18 '25"),
            EInkFormatters.formatFeedCardMeta(
                doc = priorYearFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
                zoneId = utc,
            ),
        )

        val noDateFeed = sameYearFeed.copy(feedPublishedAtMs = 0L, addedAtMs = 0L)
        assertEquals(
            ArticleCardMeta("Stratechery", "5 min", null),
            EInkFormatters.formatFeedCardMeta(
                doc = noDateFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
                zoneId = utc,
            ),
        )

        val dec31UtcMs = Instant.parse("2025-12-31T23:59:59Z").toEpochMilli()
        val jan1UtcMs = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val jan10UtcMs = Instant.parse("2026-01-10T12:00:00Z").toEpochMilli()
        val dec31Feed = sameYearFeed.copy(feedPublishedAtMs = dec31UtcMs)
        assertEquals(
            ArticleCardMeta("Stratechery", "5 min", "Now"),
            EInkFormatters.formatFeedCardMeta(
                doc = dec31Feed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = jan1UtcMs,
                zoneId = utc,
            ),
        )
        assertEquals(
            ArticleCardMeta("Stratechery", "5 min", "Dec 31 '25"),
            EInkFormatters.formatFeedCardMeta(
                doc = dec31Feed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = jan10UtcMs,
                zoneId = utc,
            ),
        )

        val addedAtFallbackFeed = sameYearFeed.copy(
            feedPublishedAtMs = 0L,
            addedAtMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli(),
        )
        assertEquals(
            ArticleCardMeta("Stratechery", "5 min", "Jun 15"),
            EInkFormatters.formatFeedCardMeta(
                doc = addedAtFallbackFeed,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = nov18_2026Ms,
                zoneId = utc,
            ),
        )
    }

    @Test
    fun formatCardDateLabel_handlesTimedAndDateOnlySourcesAcrossWeekBoundaryAndTimezones() {
        val utc = ZoneOffset.UTC
        val pst = ZoneId.of("America/Los_Angeles")
        val nowMs = Instant.parse("2026-11-29T18:00:00-08:00").toEpochMilli() // 2026-11-30T02:00:00Z

        // Missing timestamps
        assertNull(EInkFormatters.formatCardDateLabel(0L, nowMs, pst))
        assertNull(EInkFormatters.formatCardDateLabel(-100L, nowMs, pst))

        // Timed timestamps (<1m -> Now, m, h, d, >=7d -> MMM d / MMM d 'yy)
        assertEquals("Now", EInkFormatters.formatCardDateLabel(nowMs, nowMs, pst))
        assertEquals("Now", EInkFormatters.formatCardDateLabel(nowMs - 59_000L, nowMs, pst))
        assertEquals("1m", EInkFormatters.formatCardDateLabel(nowMs - 60_000L, nowMs, pst))
        assertEquals("59m", EInkFormatters.formatCardDateLabel(nowMs - 59 * 60_000L, nowMs, pst))
        assertEquals("1h", EInkFormatters.formatCardDateLabel(nowMs - 3_600_000L, nowMs, pst))
        assertEquals("23h", EInkFormatters.formatCardDateLabel(nowMs - 23 * 3_600_000L, nowMs, pst))
        assertEquals("1d", EInkFormatters.formatCardDateLabel(nowMs - 86_400_000L, nowMs, pst))
        assertEquals("6d", EInkFormatters.formatCardDateLabel(nowMs - 6 * 86_400_000L, nowMs, pst))
        assertEquals("Nov 22", EInkFormatters.formatCardDateLabel(nowMs - 7 * 86_400_000L, nowMs, pst))
        assertEquals(
            "Nov 18 '25",
            EInkFormatters.formatCardDateLabel(Instant.parse("2025-11-18T15:30:00Z").toEpochMilli(), nowMs, pst),
        )
        // Future clock/timezone skew < 24h clamps to Now; far future formats normally
        assertEquals("Now", EInkFormatters.formatCardDateLabel(nowMs + 8 * 3_600_000L, nowMs, pst))
        assertEquals(
            "Dec 5",
            EInkFormatters.formatCardDateLabel(Instant.parse("2026-12-05T12:00:00Z").toEpochMilli(), nowMs, pst),
        )

        // Date-only midnight-UTC timestamps (day-level precision only)
        val nov29MidnightUtc = Instant.parse("2026-11-29T00:00:00Z").toEpochMilli()
        val nov30MidnightUtc = Instant.parse("2026-11-30T00:00:00Z").toEpochMilli()
        val nov28MidnightUtc = Instant.parse("2026-11-28T00:00:00Z").toEpochMilli()
        val nov23MidnightUtc = Instant.parse("2026-11-23T00:00:00Z").toEpochMilli()
        val nov22MidnightUtc = Instant.parse("2026-11-22T00:00:00Z").toEpochMilli()
        val nov18_2025MidnightUtc = Instant.parse("2025-11-18T00:00:00Z").toEpochMilli()

        // Even at 6 PM PST on Nov 29 (when UTC is already Nov 30), Nov 29 midnight-UTC is "Today"
        assertEquals("Today", EInkFormatters.formatCardDateLabel(nov29MidnightUtc, nowMs, pst))
        assertEquals("Today", EInkFormatters.formatCardDateLabel(nov30MidnightUtc, nowMs, pst))
        assertEquals("1d", EInkFormatters.formatCardDateLabel(nov28MidnightUtc, nowMs, pst))
        assertEquals("6d", EInkFormatters.formatCardDateLabel(nov23MidnightUtc, nowMs, pst))
        assertEquals("Nov 22", EInkFormatters.formatCardDateLabel(nov22MidnightUtc, nowMs, pst))
        assertEquals("Nov 18 '25", EInkFormatters.formatCardDateLabel(nov18_2025MidnightUtc, nowMs, pst))

        // In UTC on Nov 30, Nov 29 midnight-UTC is 1d and Nov 30 midnight-UTC is Today
        assertEquals("1d", EInkFormatters.formatCardDateLabel(nov29MidnightUtc, nowMs, utc))
        assertEquals("Today", EInkFormatters.formatCardDateLabel(nov30MidnightUtc, nowMs, utc))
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
    fun formatReadingTime_distinguishesSubThirtySecondsSubMinuteAndMinuteTiers() {
        val baseDoc = ReaderDocumentEntity(
            id = "art_short_tiers",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Short Tiers",
            sourceName = "Blog",
            author = "Alice",
            feedPublishedAtMs = Instant.parse("2026-11-18T12:00:00Z").toEpochMilli(),
            isDownloaded = true,
        )

        // Exact charCount boundaries at 1,280 CPM (30s = 640 chars, 60s = 1,280 chars, 90s = 1,920 chars)
        assertEquals("<30s", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 1), 1_280f))
        assertEquals("<30s", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 200), 1_280f))
        assertEquals("<30s", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 639), 1_280f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 640), 1_280f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 960), 1_280f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 1_279), 1_280f))
        assertEquals("1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 1_280), 1_280f))
        assertEquals("1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 1_919), 1_280f))
        assertEquals("2 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 1_920), 1_280f))

        // wordCount fallback (charCount = 0, STANDARD_CHARS_PER_WORD = 5.6f) at 1,280 CPM
        assertEquals("<30s", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 40), 1_280f))
        assertEquals("<30s", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 114), 1_280f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 115), 1_280f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 228), 1_280f))
        assertEquals("1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 229), 1_280f))
        assertEquals("1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 342), 1_280f))
        assertEquals("2 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 343), 1_280f))

        // Adaptive CPM scaling on the same article
        val halfMinDefaultDoc = baseDoc.copy(charCount = 640)
        assertEquals("1 min", EInkFormatters.formatReadingTime(halfMinDefaultDoc, 640f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(halfMinDefaultDoc, 1_280f))
        assertEquals("<30s", EInkFormatters.formatReadingTime(halfMinDefaultDoc, 2_560f))

        // readingMinutes = 1 fallback scales with CPM
        val oneMinFallbackDoc = baseDoc.copy(charCount = 0, wordCount = 0, readingMinutes = 1)
        assertEquals("1 min", EInkFormatters.formatReadingTime(oneMinFallbackDoc, 1_280f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(oneMinFallbackDoc, 2_000f))
        assertEquals("<30s", EInkFormatters.formatReadingTime(oneMinFallbackDoc, 3_000f))

        // Zero and negative counts fall back safely to 1 min at default pace
        assertEquals("1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 0, wordCount = 0, readingMinutes = 0), 1_280f))
        assertEquals("1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = -10, wordCount = -5, readingMinutes = -1), 1_280f))

        // Non-finite and out-of-range CPM clamp/fallback cleanly
        val oneMinDoc = baseDoc.copy(charCount = 1_280)
        assertEquals("1 min", EInkFormatters.formatReadingTime(oneMinDoc, Float.NaN))
        assertEquals("1 min", EInkFormatters.formatReadingTime(oneMinDoc, Float.POSITIVE_INFINITY))
        assertEquals("1 min", EInkFormatters.formatReadingTime(oneMinDoc, Float.NEGATIVE_INFINITY))
        assertEquals("3 min", EInkFormatters.formatReadingTime(oneMinDoc, 0f))
        assertEquals("<30s", EInkFormatters.formatReadingTime(oneMinDoc, 10_000f))
        assertEquals("<1 min", EInkFormatters.formatReadingTime(baseDoc.copy(charCount = 2_000), 10_000f))

        // Surface integration: Later/Archive card, Feed card, and Reader header
        val sub30Doc = baseDoc.copy(charCount = 300, readingProgress = 0f, isDownloaded = true)
        val subMinDoc = baseDoc.copy(charCount = 960, readingProgress = 0.42f, isDownloaded = false)
        val headerNowMs = Instant.parse("2026-11-19T12:00:00Z").toEpochMilli()
        assertEquals(
            ArticleCardMeta("Blog", "<30s · 0%", "1d"),
            EInkFormatters.formatArticleCardMeta(
                doc = sub30Doc,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = headerNowMs,
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            ArticleCardMeta("Blog", "<1 min · 42% · Cloud", "1d"),
            EInkFormatters.formatArticleCardMeta(
                doc = subMinDoc,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = headerNowMs,
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            ArticleCardMeta("Blog", "<30s", "1d"),
            EInkFormatters.formatFeedCardMeta(
                doc = sub30Doc,
                isDownloading = false,
                charsPerMinute = 1_280f,
                nowEpochMs = headerNowMs,
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            ArticleCardMeta("Blog", "<1 min · DL…", "1d"),
            EInkFormatters.formatFeedCardMeta(
                doc = subMinDoc,
                isDownloading = true,
                charsPerMinute = 1_280f,
                nowEpochMs = headerNowMs,
                zoneId = ZoneOffset.UTC,
            ),
        )
        assertEquals(
            "Blog · Alice · Nov 18 · <30s",
            EInkFormatters.formatReaderArticleHeaderMeta(sub30Doc, charsPerMinute = 1_280f, nowEpochMs = headerNowMs),
        )
        assertEquals(
            "Blog · Nov 18 · <1 min",
            EInkFormatters.formatReaderArticleHeaderMeta(subMinDoc.copy(author = ""), charsPerMinute = 1_280f, nowEpochMs = headerNowMs),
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

        val readingArticle = ReaderDocumentEntity(
            id = "cr_art_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "  Deep Work Notes ",
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        assertEquals("Deep Work Notes", EInkFormatters.formatContinueReadingTitle(readingArticle))
        assertEquals("42%", EInkFormatters.formatContinueReadingStatusLabel(readingArticle, isDownloading = false))
        assertEquals("DL…", EInkFormatters.formatContinueReadingStatusLabel(readingArticle, isDownloading = true))
        assertEquals(
            "Continue reading Deep Work Notes, 42%",
            EInkFormatters.formatContinueReadingContentDescription(readingArticle, isDownloading = false),
        )

        val untitledZeroArticle = readingArticle.copy(
            title = "   ",
            readingProgress = 0f,
            isDownloaded = true,
        )
        assertEquals("Untitled Article", EInkFormatters.formatContinueReadingTitle(untitledZeroArticle))
        assertEquals("0%", EInkFormatters.formatContinueReadingStatusLabel(untitledZeroArticle, isDownloading = false))

        val cloudZeroArticle = readingArticle.copy(
            title = "Cloud Essay",
            readingProgress = 0f,
            isDownloaded = false,
        )
        assertEquals("Cloud", EInkFormatters.formatContinueReadingStatusLabel(cloudZeroArticle, isDownloading = false))
        assertEquals(
            "Continue reading Cloud Essay, Cloud",
            EInkFormatters.formatContinueReadingContentDescription(cloudZeroArticle, isDownloading = false),
        )

        val nanProgressArticle = readingArticle.copy(
            readingProgress = Float.NaN,
            isDownloaded = true,
        )
        assertEquals("0%", EInkFormatters.formatContinueReadingStatusLabel(nanProgressArticle, isDownloading = false))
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

    @Test
    fun formatReaderFooterRightLabel_omitsPageCountsWhenPaginationIsOff() {
        val articleDoc = ParsedDocument.create(
            docId = "fmt_unpaginated_art",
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
        val paginatedArticle = engine.paginate(articleDoc, 400, 800, ReaderFormatting(), finalPageFooterReservePx = 0)
        val article = ReaderDocumentEntity(
            id = "fmt_unpaginated_art",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Article",
        )

        assertEquals(
            "42%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginatedArticle,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                charsPerMinute = 800f,
                continuousProgressOverride = 0.416f,
                isPaginated = false,
            ),
        )
        assertEquals(
            "16%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginatedArticle,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER,
                charsPerMinute = 800f,
                continuousProgressOverride = 0.16f,
                isPaginated = false,
            ),
        )
        assertEquals(
            "3m left · 42%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginatedArticle,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                charsPerMinute = 800f,
                continuousProgressOverride = 0.416f,
                isPaginated = false,
            ),
        )
        val fallbackPage0Label = EInkFormatters.formatReaderFooterRightLabel(
            doc = article,
            paginated = paginatedArticle,
            pageIndex = 0,
            mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            continuousProgressOverride = null,
            isPaginated = false,
        )
        assertEquals(
            "${EInkFormatters.formatProgressPercent(paginatedArticle.progressForPage(0))}%",
            fallbackPage0Label,
        )
        assertFalse(fallbackPage0Label.contains("page"))
        assertFalse(fallbackPage0Label.contains("/"))
        assertEquals(
            "100%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = paginatedArticle,
                pageIndex = paginatedArticle.pageCount - 1,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                continuousProgressOverride = null,
                isPaginated = false,
            ),
        )

        val bookDoc = ParsedDocument.create(
            docId = "fmt_unpaginated_book",
            title = "Book",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("a".repeat(1_600))),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("b".repeat(3_200))),
            ),
            toc = listOf(
                TocEntry("Ch 1", 0, 0),
                TocEntry("Ch 2", 2, 0),
            ),
        )
        val paginatedBook = engine.paginate(bookDoc, 400, 800, ReaderFormatting(), finalPageFooterReservePx = 0)
        val book = ReaderDocumentEntity(
            id = "fmt_unpaginated_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
        )

        val bookPagesModeLabel = EInkFormatters.formatReaderFooterRightLabel(
            doc = book,
            paginated = paginatedBook,
            pageIndex = 0,
            mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            charsPerMinute = 800f,
            isPaginated = false,
        )
        val bookTimeModeLabel = EInkFormatters.formatReaderFooterRightLabel(
            doc = book,
            paginated = paginatedBook,
            pageIndex = 0,
            mode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
            charsPerMinute = 800f,
            isPaginated = false,
        )
        assertEquals(bookTimeModeLabel, bookPagesModeLabel)
        assertTrue(bookPagesModeLabel.endsWith(" in book"))
        assertFalse(bookPagesModeLabel.contains("/"))
        assertFalse(bookPagesModeLabel.contains("%"))

        val chapterPagesModeLabel = EInkFormatters.formatReaderFooterRightLabel(
            doc = book,
            paginated = paginatedBook,
            pageIndex = 0,
            mode = ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER,
            charsPerMinute = 800f,
            isPaginated = false,
        )
        val chapterTimeModeLabel = EInkFormatters.formatReaderFooterRightLabel(
            doc = book,
            paginated = paginatedBook,
            pageIndex = 0,
            mode = ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
            charsPerMinute = 800f,
            isPaginated = false,
        )
        assertEquals(chapterTimeModeLabel, chapterPagesModeLabel)
        assertTrue(chapterPagesModeLabel.endsWith(" in chapter"))
        assertFalse(chapterPagesModeLabel.contains("/"))
        assertFalse(chapterPagesModeLabel.contains("%"))

        // Mode normalization and cycling without pagination
        assertEquals(
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK.normalized(isBook = false, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER.normalized(isBook = false, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
            ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.normalized(isBook = false, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK.next(isBook = false, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK.next(isBook = false, isPaginated = false),
        )

        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK.normalized(isBook = true, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
            ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER.normalized(isBook = true, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
            ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK.next(isBook = true, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK.next(isBook = true, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
            ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER.next(isBook = true, isPaginated = false),
        )
        assertEquals(
            ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
            ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.next(isBook = true, isPaginated = false),
        )
    }

    @Test
    fun formatReaderFooterRightLabel_usesSpreadStartProgressAndMatchesProgressBarInDualPane() {
        fun fakePaginated(count: Int): PaginatedDocument {
            val pages = List(count) { idx ->
                RenderedPage(
                    pageIndex = idx,
                    items = emptyList(),
                    startCharOffset = idx * 100,
                    endCharOffset = (idx + 1) * 100,
                    activeChapterTitle = null,
                    isFinalPage = idx == count - 1,
                    contentBottomPx = 400,
                )
            }
            return PaginatedDocument("dual_$count", count * 100, pages)
        }
        val article = ReaderDocumentEntity(
            id = "dual_art",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Dual Article",
        )
        val evenPaginated = fakePaginated(6)
        for ((currentPage, expectedPct) in listOf(0 to 0, 2 to 33, 4 to 100)) {
            val stripPage = resolveStatusStripPageIndex(currentPage, evenPaginated.pageCount, dualPane = true)
            val barFraction = resolveReaderBottomProgressFraction(article, evenPaginated, stripPage, dualPane = true)
            assertEquals(expectedPct, EInkFormatters.formatProgressPercent(barFraction))
            val label = EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = evenPaginated,
                pageIndex = stripPage,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                dualPane = true,
            )
            assertTrue("Expected $label to end with '· $expectedPct%'", label.endsWith("· $expectedPct%"))
        }

        val oddPaginated = fakePaginated(5)
        val oddLastStrip = resolveStatusStripPageIndex(4, oddPaginated.pageCount, dualPane = true)
        assertEquals(1.0f, resolveReaderBottomProgressFraction(article, oddPaginated, oddLastStrip, dualPane = true), 1e-6f)
        val oddLastLabel = EInkFormatters.formatReaderFooterRightLabel(
            doc = article,
            paginated = oddPaginated,
            pageIndex = oddLastStrip,
            mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            dualPane = true,
        )
        assertEquals("page 5 / 5 · 100%", oddLastLabel)
    }

    @Test
    fun formatContinueSeriesBadgeLabel_formatsIndexAndTotalCountWithFallback() {
        assertEquals("", EInkFormatters.formatContinueSeriesBadgeLabel(null, 0))
        assertEquals("", EInkFormatters.formatContinueSeriesBadgeLabel(null, 1))
        assertEquals("#1", EInkFormatters.formatContinueSeriesBadgeLabel(1f, 0))
        assertEquals("#2.5", EInkFormatters.formatContinueSeriesBadgeLabel(2.5f, 1))

        assertEquals("#0 / 2", EInkFormatters.formatContinueSeriesBadgeLabel(0f, 2))
        assertEquals("#1 / 3", EInkFormatters.formatContinueSeriesBadgeLabel(1f, 3))
        assertEquals("#2.5 / 4", EInkFormatters.formatContinueSeriesBadgeLabel(2.5f, 4))

        assertEquals("3 BOOKS", EInkFormatters.formatContinueSeriesBadgeLabel(null, 3))
        assertEquals("2 BOOKS", EInkFormatters.formatContinueSeriesBadgeLabel(Float.NaN, 2))
        assertEquals("5 BOOKS", EInkFormatters.formatContinueSeriesBadgeLabel(-1f, 5))
    }

    @Test
    fun formatReaderFooterRightLabel_and_progressBar_handleIncompleteProvisionalEstimate() {
        val partialPages = List(4) { idx ->
            RenderedPage(
                pageIndex = idx,
                items = emptyList(),
                startCharOffset = 2_000 + idx * 500,
                endCharOffset = 2_000 + (idx + 1) * 500,
                activeChapterTitle = "Chapter 2",
                isFinalPage = false,
                contentBottomPx = 400,
            )
        }
        val partialBookDoc = PaginatedDocument(
            docId = "prog_book",
            totalChars = 20_000,
            pages = partialPages,
            isComplete = false,
            provisionalBookPageEstimate = ProvisionalBookPageEstimate(
                pageOffset = 10,
                totalPages = 120,
            ),
        )
        val book = ReaderDocumentEntity(
            id = "prog_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Progressive Book",
        )
        val article = book.copy(id = "prog_art", kind = DocumentKinds.ARTICLE)

        // Single-pane incomplete book renders ~cur/est in book
        assertEquals(
            "~13/120 in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = partialBookDoc,
                pageIndex = 2,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                dualPane = false,
            ),
        )
        // Article incomplete renders page ~cur / est · pct%
        assertEquals(
            "page ~13 / 120 · 15%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = article,
                paginated = partialBookDoc,
                pageIndex = 2,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                dualPane = false,
            ),
        )
        // Dual-pane incomplete accounts for pageOffset + spreadPage + 1
        val dualStripPage = resolveStatusStripPageIndex(currentPage = 2, pageCount = 4, dualPane = true)
        assertEquals(
            "~14/120 in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = partialBookDoc,
                pageIndex = dualStripPage,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                dualPane = true,
            ),
        )

        // Complete document renders exact cur/total without tilde
        val completeDoc = partialBookDoc.copy(
            isComplete = true,
            provisionalBookPageEstimate = null,
        )
        assertEquals(
            "3/4 in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = book,
                paginated = completeDoc,
                pageIndex = 2,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                dualPane = false,
            ),
        )

        // resolveReaderBottomProgressFraction uses provisional totalPages (>= 25) for sparse 2% steps
        // Page 1 startCharOffset = 2500 / 20000 = 0.125 -> sparse (50 buckets): floor(0.125 * 50) = 6 -> 0.12f
        val sparseIncompleteFraction = resolveReaderBottomProgressFraction(
            doc = book,
            paginatedDocument = partialBookDoc,
            statusStripPage = 1,
            dualPane = false,
        )
        assertEquals(0.12f, sparseIncompleteFraction, 1e-6f)

        // Same 4-page count when complete (< 25 pages) is NOT quantized to sparse 2% steps
        val exactCompleteFraction = resolveReaderBottomProgressFraction(
            doc = book,
            paginatedDocument = completeDoc,
            statusStripPage = 1,
            dualPane = false,
        )
        assertEquals(0.125f, exactCompleteFraction, 1e-6f)
    }
}
