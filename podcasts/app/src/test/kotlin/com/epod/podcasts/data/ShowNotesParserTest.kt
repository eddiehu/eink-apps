package com.epod.podcasts.data

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.ui.screens.ShowNotesBlockMeasurer
import com.epod.podcasts.ui.screens.ShowNotesLineLayout
import com.epod.podcasts.ui.screens.buildShowNotesAnnotatedString
import com.epod.podcasts.ui.screens.paginateShowNotesBlocksWithMeasurer
import com.epod.podcasts.ui.screens.sliceBlockRangeWithTimestamps
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.BinaryMediaChapterParser
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.media.ChapterTextDecoding
import com.epod.podcasts.data.media.EpisodeNotesTarget
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.media.ShowNotesBlock
import com.epod.podcasts.data.media.ShowNotesParser
import com.epod.podcasts.data.media.TimestampSpan

class ShowNotesParserTest {

    @Test
    fun `ShowNotesParser strips scripts, formats bullets, avoids double-unescaping entities, and extracts valid timestamps`() {
        val html = """
            <style>body { color: red; }</style>
            <script>alert('xss');</script>
            <h3>Episode Highlights &amp; Links</h3>
            <ul>
              <li>00:45 &mdash; Opening remarks</li>
              <li>12:30 Roman Senate debate (see https://pca.st/12:34/ignore)</li>
              <li>1:05:20 Final verdict &amp; Q&#38;A (not 99:99 invalid)</li>
              <li>Escaped tag literal: &amp;lt;script&amp;gt; and &#38;lt;b&#38;gt;</li>
            </ul>
        """.trimIndent()

        val parsed = ShowNotesParser.parse(html)
        assertEquals(5, parsed.blocks.size)
        assertTrue(parsed.blocks[0].isHeading)
        assertEquals("Episode Highlights & Links", parsed.blocks[0].text)
        assertTrue(parsed.blocks[1].isBullet)
        assertTrue(parsed.blocks[1].text.startsWith("• 00:45 — Opening remarks"))
        assertEquals("• Escaped tag literal: &lt;script&gt; and &lt;b&gt;", parsed.blocks[4].text)

        val timestamps = parsed.allTimestamps
        assertEquals(listOf("00:45", "12:30", "1:05:20"), timestamps.map { it.label })
        assertEquals(listOf(45_000L, 750_000L, 3_920_000L), timestamps.map { it.positionMs })
    }

    @Test
    fun `ShowNotesParser preserves angle-bracket URLs and emails while stripping XML namespace tags, and caps chapter and notes sizes`() =
        runTest {
            val plainWithAngleLinks = "Links: <https://example.com/notes> and <host@podcast.org>\n02:15 Intro"
            val parsedPlain = ShowNotesParser.parse(plainWithAngleLinks)
            assertEquals(2, parsedPlain.blocks.size)
            assertEquals("Links: <https://example.com/notes> and <host@podcast.org>", parsedPlain.blocks[0].text)
            assertEquals("02:15 Intro", parsedPlain.blocks[1].text)
            assertEquals(listOf(135_000L), parsedPlain.allTimestamps.map { it.positionMs })

            val htmlWithNamespaceAndAutolinks =
                "<p><itunes:summary>Contact <host@podcast.org> or visit <https://example.com/x></itunes:summary></p>"
            val parsedHtml = ShowNotesParser.parse(htmlWithAngleLinks(htmlWithNamespaceAndAutolinks))
            assertEquals(1, parsedHtml.blocks.size)
            assertEquals("Contact <host@podcast.org> or visit <https://example.com/x>", parsedHtml.blocks[0].text)

            val store = InMemoryPodcastLocalStore()
            val overlongNotes = "A".repeat(ShowNotesParser.MAX_SHOW_NOTES_CHARS + 1024)
            store.saveShowNotes(mapOf("ep-cap-notes" to overlongNotes))
            assertEquals(ShowNotesParser.MAX_SHOW_NOTES_CHARS, store.getShowNotes("ep-cap-notes")?.length)

            val extractor = ChapterExtractor(api = FakePocketCastsApi(), localStore = store)
            val mapped = extractor.mapPodcastIndexChapters(
                episodeUuid = "ep-cap-chap",
                dtos = listOf(
                    PodcastIndexChapterDto(
                        startTime = 0.0,
                        title = "T".repeat(1_000),
                        url = "https://example.com/" + "u".repeat(3_000),
                    ),
                ),
            )
            assertEquals(ChapterExtractor.MAX_CHAPTER_TITLE_CHARS, mapped.single().title.length)
            assertEquals(null, mapped.single().url)
        }

    private fun htmlWithAngleLinks(s: String): String = s

    @Test
    fun `ShowNotesParser handles 100KB unclosed tags linearly and preserves multiline li and headings`() {
        val maliciousUnclosed = "<".repeat(40_000) +
            "<!-- unclosed comment " + "a".repeat(30_000) +
            "<script>unclosed script " + "b".repeat(30_000)
        val maliciousParsed = ShowNotesParser.parse(maliciousUnclosed)
        assertTrue(maliciousParsed.blocks.isNotEmpty())

        val multilineHtml = """
            <h3>
              Episode
              Highlights
            </h3>
            <ul>
              <li>
                <p>00:45 — Intro</p>
              </li>
              <li>
                <p>12:30 — Deep Dive</p>
              </li>
            </ul>
        """.trimIndent()
        val parsed = ShowNotesParser.parse(multilineHtml)
        assertEquals(3, parsed.blocks.size)
        assertTrue(parsed.blocks[0].isHeading)
        assertEquals("Episode Highlights", parsed.blocks[0].text)
        assertTrue(parsed.blocks[1].isBullet)
        assertEquals("• 00:45 — Intro", parsed.blocks[1].text)
        assertTrue(parsed.blocks[2].isBullet)
        assertEquals("• 12:30 — Deep Dive", parsed.blocks[2].text)
        assertEquals(listOf(45_000L, 750_000L), parsed.allTimestamps.map { it.positionMs })
    }

    @Test
    fun `sliceBlockRangeWithTimestamps remaps timestamp indices and preserves bullet only on first slice`() {
        val block = ShowNotesBlock(
            text = "• Intro 00:45 and Main Topic 12:30",
            isHeading = false,
            isBullet = true,
            timestamps = listOf(
                TimestampSpan(startIndex = 8, endIndex = 13, label = "00:45", positionMs = 45_000L),
                TimestampSpan(startIndex = 29, endIndex = 34, label = "12:30", positionMs = 750_000L),
            ),
        )

        val firstSlice = sliceBlockRangeWithTimestamps(
            block = block,
            charStart = 0,
            charEnd = 18,
            isFirstLineOfBlock = true,
        )!!
        assertTrue(firstSlice.isBullet)
        assertEquals("• Intro 00:45 and", firstSlice.text)
        assertEquals(1, firstSlice.timestamps.size)
        assertEquals(8, firstSlice.timestamps[0].startIndex)
        assertEquals(13, firstSlice.timestamps[0].endIndex)
        assertEquals(45_000L, firstSlice.timestamps[0].positionMs)

        val secondSlice = sliceBlockRangeWithTimestamps(
            block = block,
            charStart = 18,
            charEnd = block.text.length,
            isFirstLineOfBlock = false,
        )!!
        assertTrue(!secondSlice.isBullet)
        assertEquals("Main Topic 12:30", secondSlice.text)
        assertEquals(1, secondSlice.timestamps.size)
        assertEquals(11, secondSlice.timestamps[0].startIndex)
        assertEquals(16, secondSlice.timestamps[0].endIndex)
        assertEquals(750_000L, secondSlice.timestamps[0].positionMs)

        assertEquals(
            null,
            sliceBlockRangeWithTimestamps(block, charStart = 17, charEnd = 18, isFirstLineOfBlock = false),
        )
    }

    @Test
    fun `paginateShowNotesBlocksWithMeasurer handles header overflow, timestamp splits, orphan guard, oversized line, and stopAfterPages`() {
        fun fakeMeasurer(
            charsPerLine: Int,
            lineHeightPx: Int,
            counter: IntArray? = null,
        ): ShowNotesBlockMeasurer = ShowNotesBlockMeasurer { block ->
            counter?.let { it[0]++ }
            val lines = mutableListOf<IntRange>()
            val text = block.text
            if (text.isEmpty()) {
                lines.add(0..0)
            } else {
                var pos = 0
                while (pos < text.length) {
                    val end = minOf(pos + charsPerLine, text.length)
                    lines.add(pos until end)
                    pos = end
                }
            }
            object : ShowNotesLineLayout {
                override val heightPx: Int = lines.size * lineHeightPx
                override val lineCount: Int = lines.size
                override fun getLineTop(lineIndex: Int): Float = (lineIndex * lineHeightPx).toFloat()
                override fun getLineBottom(lineIndex: Int): Float = ((lineIndex + 1) * lineHeightPx).toFloat()
                override fun getLineStart(lineIndex: Int): Int = lines[lineIndex].first
                override fun getLineEnd(lineIndex: Int, visibleEnd: Boolean): Int =
                    if (text.isEmpty()) 0 else lines[lineIndex].last + 1
            }
        }

        // 1. firstPageHeaderHeightPx leaving < 1 line on Page 0 -> emits emptyList() on Page 0 + body on Page 1
        val blocks1 = listOf(ShowNotesBlock(text = "Short body"))
        val headerOnlyPages = paginateShowNotesBlocksWithMeasurer(
            blocks = blocks1,
            measurer = fakeMeasurer(charsPerLine = 20, lineHeightPx = 20),
            maxHeightPx = 100,
            blockSpacingPx = 10,
            firstPageHeaderHeightPx = 85, // 100 - 85 - 10 = 5px < 20px line height
        )
        assertEquals(2, headerOnlyPages.size)
        assertTrue(headerOnlyPages[0].isEmpty())
        assertEquals(listOf("Short body"), headerOnlyPages[1].map { it.text })

        // 2. firstPageHeaderHeightPx splitting multi-line paragraph with TimestampSpans across Page 0 -> Page 1
        // 4 lines of 10 chars each = 40 chars
        val splitText = "012300:459" + "abcdefghij" + "klmno01:23" + "pqrstuvwxy"
        val splitBlock = ShowNotesBlock(
            text = splitText,
            timestamps = listOf(
                TimestampSpan(startIndex = 4, endIndex = 9, label = "00:45", positionMs = 45_000L),
                TimestampSpan(startIndex = 25, endIndex = 30, label = "01:23", positionMs = 83_000L),
            ),
        )
        val splitPages = paginateShowNotesBlocksWithMeasurer(
            blocks = listOf(splitBlock),
            measurer = fakeMeasurer(charsPerLine = 10, lineHeightPx = 20),
            maxHeightPx = 100,
            blockSpacingPx = 10,
            firstPageHeaderHeightPx = 45, // availableForBlock = 100 - 45 - 10 = 45 -> 2 lines (40px) fit on Page 0
        )
        assertEquals(2, splitPages.size)
        assertEquals("012300:459abcdefghij", splitPages[0].single().text)
        assertEquals(4, splitPages[0].single().timestamps.single().startIndex)
        assertEquals(9, splitPages[0].single().timestamps.single().endIndex)
        assertEquals("klmno01:23pqrstuvwxy", splitPages[1].single().text)
        assertEquals(5, splitPages[1].single().timestamps.single().startIndex)
        assertEquals(10, splitPages[1].single().timestamps.single().endIndex)

        // 3. minLinesToSplit = 2 orphan prevention when currentPage.isNotEmpty()
        val orphanBlocks = listOf(
            ShowNotesBlock(text = "1234567890"), // 1 line = 20px; Page 0 used = 20px + 10px spacing -> remaining 30px (fits 1 line only)
            ShowNotesBlock(text = "aaaaaaaaaa" + "bbbbbbbbbb" + "cccccccccc"), // 3 lines = 60px
        )
        val orphanPages = paginateShowNotesBlocksWithMeasurer(
            blocks = orphanBlocks,
            measurer = fakeMeasurer(charsPerLine = 10, lineHeightPx = 20),
            maxHeightPx = 60,
            blockSpacingPx = 10,
        )
        assertEquals(2, orphanPages.size)
        assertEquals(1, orphanPages[0].size) // whole 3-line block moved to Page 1 instead of leaving 1 orphan line
        assertEquals("1234567890", orphanPages[0].single().text)
        assertEquals("aaaaaaaaaabbbbbbbbbbcccccccccc", orphanPages[1].single().text)

        // 4. Oversized single-line forward-progress fallback (1 line > maxHeightPx)
        val oversizedPages = paginateShowNotesBlocksWithMeasurer(
            blocks = listOf(ShowNotesBlock(text = "1234567890" + "abcdefghij")),
            measurer = fakeMeasurer(charsPerLine = 10, lineHeightPx = 60), // 1 line = 60px > maxHeightPx = 50px
            maxHeightPx = 50,
            blockSpacingPx = 10,
        )
        assertEquals(2, oversizedPages.size)
        assertEquals("1234567890", oversizedPages[0].single().text)
        assertEquals("abcdefghij", oversizedPages[1].single().text)

        // 5. stopAfterPages = 2 early exit stops measuring once Page 2 begins
        val measureCount = IntArray(1)
        val manyBlocks = (0 until 10).map { idx -> ShowNotesBlock(text = "Block $idx") }
        val stoppedPages = paginateShowNotesBlocksWithMeasurer(
            blocks = manyBlocks,
            measurer = fakeMeasurer(charsPerLine = 20, lineHeightPx = 30, counter = measureCount),
            maxHeightPx = 40, // 1 block per page
            blockSpacingPx = 10,
            stopAfterPages = 2,
        )
        assertEquals(2, stoppedPages.size)
        assertTrue("Expected early stop to measure < 10 blocks, measured ${measureCount[0]}", measureCount[0] < 10)
    }

    @Test
    fun `paginateShowNotesBlocksWithMeasurer measures each block once and preserves slices and timestamps`() {
        val longLines = (1..12).map { i -> "Line %02d text 0%d:00 content".format(i, i % 9) }
        val longText = longLines.joinToString("\n")
        val timestamps = longLines.mapIndexed { idx, line ->
            val lineStart = longText.indexOf(line)
            val tsLabel = "0${(idx + 1) % 9}:00"
            val tsStart = lineStart + line.indexOf(tsLabel)
            TimestampSpan(
                startIndex = tsStart,
                endIndex = tsStart + tsLabel.length,
                label = tsLabel,
                positionMs = (idx + 1) * 60_000L,
            )
        }
        val blocks = listOf(
            ShowNotesBlock(text = "Episode Overview", isHeading = true),
            ShowNotesBlock(text = longText, isHeading = false, isBullet = false, timestamps = timestamps),
        )

        var measureCalls = 0
        val lineHeightPx = 20
        val measurer = com.epod.podcasts.ui.screens.ShowNotesBlockMeasurer { block ->
            measureCalls++
            val lines = block.text.split("\n")
            val starts = IntArray(lines.size)
            val ends = IntArray(lines.size)
            var cursor = 0
            for (i in lines.indices) {
                starts[i] = cursor
                ends[i] = cursor + lines[i].length
                cursor = ends[i] + 1
            }
            object : com.epod.podcasts.ui.screens.ShowNotesLineLayout {
                override val heightPx: Int = lines.size * lineHeightPx
                override val lineCount: Int = lines.size
                override fun getLineTop(lineIndex: Int): Float = (lineIndex * lineHeightPx).toFloat()
                override fun getLineBottom(lineIndex: Int): Float = ((lineIndex + 1) * lineHeightPx).toFloat()
                override fun getLineStart(lineIndex: Int): Int = starts[lineIndex]
                override fun getLineEnd(lineIndex: Int, visibleEnd: Boolean): Int = ends[lineIndex]
            }
        }

        // Page height fits 4 lines (80px) -> 12-line block splits across multiple pages
        val pages = com.epod.podcasts.ui.screens.paginateShowNotesBlocksWithMeasurer(
            blocks = blocks,
            measurer = measurer,
            maxHeightPx = 80,
            blockSpacingPx = 10,
        )

        assertEquals("Each block must be measured exactly once (O(L))", blocks.size, measureCalls)
        assertTrue("Expected multi-page pagination, got ${pages.size} pages", pages.size >= 4)
        val emittedText = pages.flatten().drop(1).joinToString("\n") { it.text }
        assertEquals(longText, emittedText)
        val emittedTimestamps = pages.flatten().flatMap { it.timestamps }
        assertEquals(timestamps.size, emittedTimestamps.size)
        for (pageBlock in pages.flatten()) {
            for (ts in pageBlock.timestamps) {
                assertEquals(ts.label, pageBlock.text.substring(ts.startIndex, ts.endIndex))
            }
        }
    }

    @Test
    fun `buildShowNotesAnnotatedString applies linkColor and bold underline to valid timestamp spans`() {
        val block = ShowNotesBlock(
            text = "Intro at 01:23 and wrap at 12:34",
            timestamps = listOf(
                TimestampSpan(startIndex = 9, endIndex = 14, label = "01:23", positionMs = 83_000L),
                TimestampSpan(startIndex = 27, endIndex = 32, label = "12:34", positionMs = 754_000L),
            ),
        )

        val navyAccent = Color(0xFF1A4D7C)
        val styled = buildShowNotesAnnotatedString(block, linkColor = navyAccent)
        assertEquals(2, styled.spanStyles.size)
        styled.spanStyles.forEachIndexed { idx, range ->
            assertEquals(navyAccent, range.item.color)
            assertEquals(FontWeight.Bold, range.item.fontWeight)
            assertEquals(TextDecoration.Underline, range.item.textDecoration)
            assertEquals(block.timestamps[idx].startIndex, range.start)
            assertEquals(block.timestamps[idx].endIndex, range.end)
        }

        val defaultStyled = buildShowNotesAnnotatedString(block)
        assertEquals(Color.Unspecified, defaultStyled.spanStyles.first().item.color)
    }

}
