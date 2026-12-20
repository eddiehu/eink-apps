package com.epod.reader.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XRayChunkerTest {

    private fun words(prefix: String, count: Int): String =
        (1..count).joinToString(" ") { "${prefix}word$it" }

    @Test
    fun chunk_respectsTocChapterSplitsAndExactBlockStartOffsets() {
        val blocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1: The Bridge")),
            DocBlock.Paragraph(RichText.plain(words("ch1_", 400))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 2: Honor")),
            DocBlock.Paragraph(RichText.plain(words("ch2_", 450))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 3: Chasm")),
            DocBlock.Paragraph(RichText.plain(words("ch3_", 380))),
        )
        val toc = listOf(
            TocEntry("Chapter 1: The Bridge", blockIndex = 0, charOffset = 0, depth = 0),
            TocEntry("Chapter 2: Honor", blockIndex = 3, charOffset = 0, depth = 0),
            TocEntry("Chapter 3: Chasm", blockIndex = 6, charOffset = 0, depth = 0),
        )
        val doc = ParsedDocument.create("book_1", "Way of Kings", "Brandon Sanderson", blocks, toc)

        val result = XRayChunker.chunk(doc)

        assertEquals(3, result.chunks.size)
        assertEquals("Chapter 1: The Bridge", result.chunks[0].title)
        assertEquals("Chapter 2: Honor", result.chunks[1].title)
        assertEquals("Chapter 3: Chasm", result.chunks[2].title)

        // Exact blockStartOffsets mapping
        assertEquals(doc.blockStartOffsets[0], result.chunks[0].startCharOffset)
        assertEquals(doc.blockStartOffsets[3], result.chunks[0].endCharOffset)
        assertEquals(doc.blockStartOffsets[3], result.chunks[1].startCharOffset)
        assertEquals(doc.blockStartOffsets[6], result.chunks[1].endCharOffset)
        assertEquals(doc.blockStartOffsets[6], result.chunks[2].startCharOffset)
        assertEquals(doc.totalChars, result.chunks[2].endCharOffset)

        assertEquals(3, result.estimate.blockCount)
        assertEquals(3, result.estimate.estimatedApiCalls)
        assertTrue(result.estimate.totalWords > 1_200)
        assertTrue(result.estimate.estimatedTotalTokens > result.estimate.estimatedOutputTokens)
    }

    @Test
    fun chunk_splitsOversizedChapterAtHorizontalRuleAndPageBreakSceneBreaks() {
        val blocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1: Long Battle")),
            DocBlock.Paragraph(RichText.plain(words("s1_", 250))),
            DocBlock.HorizontalRule,
            DocBlock.Paragraph(RichText.plain(words("s2_", 260))),
            DocBlock.PageBreak,
            DocBlock.Paragraph(RichText.plain(words("s3_", 240))),
        )
        val doc = ParsedDocument.create(
            docId = "book_oversized",
            title = "Epic",
            author = "Author",
            blocks = blocks,
            toc = listOf(TocEntry("Chapter 1: Long Battle", blockIndex = 0, charOffset = 0)),
        )

        val result = XRayChunker.chunk(
            parsedDoc = doc,
            targetMinWords = 200,
            targetMaxWords = 350,
            targetMaxChars = 5_000,
        )

        assertEquals(3, result.chunks.size)
        assertEquals("Chapter 1: Long Battle (Part 1)", result.chunks[0].title)
        assertEquals("Chapter 1: Long Battle (Part 2)", result.chunks[1].title)
        assertEquals("Chapter 1: Long Battle (Part 3)", result.chunks[2].title)
        assertTrue(result.chunks[0].text.contains("s1_word1"))
        assertFalse(result.chunks[0].text.contains("s2_word1"))
        assertTrue(result.chunks[1].text.contains("s2_word1"))
        assertTrue(result.chunks[2].text.contains("s3_word1"))

        // Offsets remain strictly ordered and non-overlapping
        for (i in 0 until result.chunks.lastIndex) {
            assertTrue(result.chunks[i].startCharOffset < result.chunks[i].endCharOffset)
            assertTrue(result.chunks[i].endCharOffset <= result.chunks[i + 1].startCharOffset)
        }
    }

    @Test
    fun chunk_skipsFrontAndBackBoilerplateWhilePreservingNarrativeAndTinyFallback() {
        val blocks = listOf(
            DocBlock.ImageBlock(src = "cover.png", alt = "Cover"),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Copyright")),
            DocBlock.Paragraph(RichText.plain("Copyright © 2025 Example Press. All rights reserved. ISBN 978-0-00-000000-0.")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Table of Contents")),
            DocBlock.Paragraph(RichText.plain("Chapter 1 ... Chapter 2")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 1")),
            DocBlock.Paragraph(RichText.plain("Kaladin stood at the edge of the Honor Chasm looking across the Shattered Plains.")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Acknowledgments")),
            DocBlock.Paragraph(RichText.plain("Thanks to my editor and family for their patience.")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("About the Author")),
            DocBlock.Paragraph(RichText.plain("The author lives in Utah and writes fantasy novels.")),
        )
        val toc = listOf(
            TocEntry("Cover", blockIndex = 0, charOffset = 0),
            TocEntry("Copyright", blockIndex = 2, charOffset = 0),
            TocEntry("Table of Contents", blockIndex = 5, charOffset = 0),
            TocEntry("Chapter 1", blockIndex = 8, charOffset = 0),
            TocEntry("Acknowledgments", blockIndex = 11, charOffset = 0),
            TocEntry("About the Author", blockIndex = 14, charOffset = 0),
        )
        val doc = ParsedDocument.create("book_bp", "Test Novel", "Author", blocks, toc)

        val result = XRayChunker.chunk(doc)
        assertEquals(1, result.chunks.size)
        assertEquals("Chapter 1", result.chunks[0].title)
        assertEquals(doc.blockStartOffsets[8], result.chunks[0].startCharOffset)
        assertEquals(doc.blockStartOffsets[11], result.chunks[0].endCharOffset)

        // Safety fallback: a tiny book whose only section is titled "Copyright" is not dropped to empty
        val tinyDoc = ParsedDocument.create(
            docId = "tiny",
            title = "Tiny",
            author = null,
            blocks = listOf(DocBlock.Paragraph(RichText.plain("All rights reserved test text."))),
            toc = listOf(TocEntry("Copyright", blockIndex = 0, charOffset = 0)),
        )
        val tinyResult = XRayChunker.chunk(tinyDoc)
        assertEquals(1, tinyResult.chunks.size)
    }

    @Test
    fun computeContentHash_isDeterministicIgnoresImageLocalPathAndCssAndDetectsTextChanges() {
        val baseBlocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1"), publisherStyle = PublisherBlockStyle(fontSizeScale = 1.5f)),
            DocBlock.Paragraph(RichText.plain("Shallan sketched the cryptics in her notebook.")),
            DocBlock.ImageBlock(src = "images/map.png", localPath = "/cache/doc/map.v2.png", intrinsicWidth = 400, intrinsicHeight = 300),
        )
        val textOnlyBlocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1"), publisherStyle = null),
            DocBlock.Paragraph(RichText.plain("Shallan sketched the cryptics in her notebook.")),
            DocBlock.ImageBlock(src = "images/map.png", localPath = null, intrinsicWidth = 0, intrinsicHeight = 0),
        )
        val modifiedBlocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1"), publisherStyle = null),
            DocBlock.Paragraph(RichText.plain("Shallan sketched the spren in her notebook.")),
            DocBlock.ImageBlock(src = "images/map.png", localPath = null),
        )

        val docFull = ParsedDocument.create("b1", "Book", "Auth", baseBlocks)
        val docTextOnly = ParsedDocument.create("b1", "Book", "Auth", textOnlyBlocks)
        val docModified = ParsedDocument.create("b1", "Book", "Auth", modifiedBlocks)

        assertEquals(XRayChunker.computeContentHash(docFull), XRayChunker.computeContentHash(docTextOnly))
        assertNotEquals(XRayChunker.computeContentHash(docFull), XRayChunker.computeContentHash(docModified))
    }

    @Test
    fun chunk_coalescesManyMicroChaptersIntoBalancedChunks() {
        val blocks = ArrayList<DocBlock>()
        val toc = ArrayList<TocEntry>()
        for (i in 1..20) {
            val startIdx = blocks.size
            toc.add(TocEntry("Vignette $i", blockIndex = startIdx, charOffset = 0))
            blocks.add(DocBlock.Heading(2, RichText.plain("Vignette $i")))
            blocks.add(DocBlock.Paragraph(RichText.plain(words("v${i}_", 150))))
            if (i < 20) blocks.add(DocBlock.PageBreak)
        }
        val doc = ParsedDocument.create("micro", "Micro Book", "Author", blocks, toc)

        val result = XRayChunker.chunk(
            parsedDoc = doc,
            targetMinWords = 600,
            targetMaxWords = 1_000,
            targetMaxChars = 20_000,
            mergeShortChapterWords = 300,
            minSectionsBeforeMerging = 10,
        )

        assertTrue("Expected micro-chapters to coalesce, got ${result.chunks.size}", result.chunks.size in 4..8)
        assertTrue(result.chunks.first().title.contains("Vignette 1"))
        // Verify lightweight estimate() matches full chunk().estimate on coalesced books
        assertEquals(result.estimate, XRayChunker.estimate(
            parsedDoc = doc,
            targetMinWords = 600,
            targetMaxWords = 1_000,
            targetMaxChars = 20_000,
            mergeShortChapterWords = 300,
            minSectionsBeforeMerging = 10,
        ))
    }

    @Test
    fun chunk_subSplitsSingleOversizedParagraphWithContiguousOffsetsAndEstimateParity() {
        // Single 100k-char paragraph made of natural sentences
        val sentence = "Kaladin carried the heavy wooden bridge across the rocky chasm under stormlight. "
        val hugeParagraph = buildString(102_000) {
            while (length < 100_000) append(sentence)
        }
        val doc = ParsedDocument.create(
            docId = "giant_single_p",
            title = "Giant Paragraph Book",
            author = "Author",
            blocks = listOf(DocBlock.Paragraph(RichText.plain(hugeParagraph))),
            toc = listOf(TocEntry("Chapter 1", blockIndex = 0, charOffset = 0)),
        )

        val result = XRayChunker.chunk(doc)
        assertTrue("Expected >= 4 sub-split chunks, got ${result.chunks.size}", result.chunks.size >= 4)
        assertEquals(0, result.chunks.first().startCharOffset)
        assertEquals(doc.totalChars, result.chunks.last().endCharOffset)
        for (i in result.chunks.indices) {
            val chunk = result.chunks[i]
            assertTrue(
                "Chunk $i exceeded DEFAULT_TARGET_MAX_CHARS: ${chunk.text.length}",
                chunk.text.length <= XRayChunker.DEFAULT_TARGET_MAX_CHARS,
            )
            assertTrue("Chunk $i must have positive offset span", chunk.startCharOffset < chunk.endCharOffset)
            if (i + 1 < result.chunks.size) {
                assertEquals(
                    "Sub-split char offsets must be strictly contiguous between chunks $i and ${i + 1}",
                    chunk.endCharOffset,
                    result.chunks[i + 1].startCharOffset,
                )
            }
        }
        // Lightweight estimate() matches chunk().estimate exactly without hashing or joining
        assertEquals(result.estimate, XRayChunker.estimate(doc))
    }

    @Test
    fun chunk_sanitizesMultilineAndOverlongTocTitles() {
        val nastyTitle = "Chapter 1:\r\n  The   Long\tTitle   " + "X".repeat(120)
        val doc = ParsedDocument.create(
            docId = "toc_sanitize",
            title = "Book",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Opening scene text with enough words to stay narrative.")),
            ),
            toc = listOf(TocEntry(nastyTitle, blockIndex = 0, charOffset = 0)),
        )

        val result = XRayChunker.chunk(doc)
        assertEquals(1, result.chunks.size)
        val title = result.chunks[0].title
        assertFalse("Title must not contain CR", title.contains('\r'))
        assertFalse("Title must not contain LF", title.contains('\n'))
        assertFalse("Title must collapse consecutive whitespace", title.contains("  "))
        assertTrue("Title must be capped <= 80 chars, was ${title.length}", title.length <= 80)
        assertTrue(title.startsWith("Chapter 1: The Long Title "))
        assertEquals(result.estimate, XRayChunker.estimate(doc))
    }
}
