package com.epod.reader.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherBlockStyle
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.model.charLength
import com.epod.reader.engine.xray.XRayChunker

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

    @Test
    fun chunk_stripsFrontBoilerplateOver120WordsAndByAuthorWhilePreservingPrefaceAndPrologue() {
        val longCopyrightBody = "Copyright © 2025 Example Press. All rights reserved. ISBN 978-1-23456-789-0. " +
            words("legal_", 300)
        val blocks = listOf(
            DocBlock.Heading(1, RichText.plain("By Robert Jackson Bennett")),
            DocBlock.Paragraph(RichText.plain("The Tainted Cup")),
            DocBlock.Paragraph(RichText.plain("Foundryside")),
            DocBlock.Paragraph(RichText.plain("Shorefall")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Publication Notice")),
            DocBlock.Paragraph(RichText.plain(longCopyrightBody)),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Contents")),
            DocBlock.Paragraph(RichText.plain("Act I ... Act II ... Act III ... Chapter 1")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Maps")),
            DocBlock.Paragraph(RichText.plain("Map of the Empire")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Preface")),
            DocBlock.Paragraph(RichText.plain("In this first edition preface the narrator introduces the setting. " + words("pref_", 260))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Prologue")),
            DocBlock.Paragraph(RichText.plain(words("prol_", 320))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 1")),
            DocBlock.Paragraph(RichText.plain(words("ch1_", 950))),
        )
        val toc = listOf(
            TocEntry("By Robert Jackson Bennett", blockIndex = 0, charOffset = 0),
            TocEntry("Publication Notice", blockIndex = 5, charOffset = 0),
            TocEntry("Contents", blockIndex = 8, charOffset = 0),
            TocEntry("Maps", blockIndex = 11, charOffset = 0),
            TocEntry("Preface", blockIndex = 14, charOffset = 0),
            TocEntry("Prologue", blockIndex = 17, charOffset = 0),
            TocEntry("Chapter 1", blockIndex = 20, charOffset = 0),
        )
        val doc = ParsedDocument.create("book_front", "A Drop of Corruption", "Robert Jackson Bennett", blocks, toc)

        val result = XRayChunker.chunk(doc)
        assertEquals(listOf("Preface", "Prologue", "Chapter 1"), result.chunks.map { it.title })
        assertFalse(result.chunks.any { it.text.contains("Foundryside") || it.text.contains("legal_word1") })
        assertEquals(result.estimate, XRayChunker.estimate(doc))
    }

    @Test
    fun chunk_foldsSub200WordDividersForwardIntoLargeChaptersAndTrailingDividerBackwardWithoutMergingNormalChapters() {
        val blocks = listOf(
            DocBlock.Heading(1, RichText.plain("Act I")),
            DocBlock.Paragraph(RichText.plain("The Opening Gambit")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 1")),
            DocBlock.Paragraph(RichText.plain(words("ch1_", 1_050))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Part II")),
            DocBlock.Paragraph(RichText.plain("Into the Desert")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 2")),
            DocBlock.Paragraph(RichText.plain(words("ch2_", 1_100))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 3")),
            DocBlock.Paragraph(RichText.plain(words("ch3_", 950))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Epilogue: The Watchman")),
            DocBlock.Paragraph(RichText.plain("A brief twenty-word closing note looking out over the sea at dawn.")),
        )
        val toc = listOf(
            TocEntry("Act I", blockIndex = 0, charOffset = 0),
            TocEntry("Chapter 1", blockIndex = 3, charOffset = 0),
            TocEntry("Part II", blockIndex = 6, charOffset = 0),
            TocEntry("Chapter 2", blockIndex = 9, charOffset = 0),
            TocEntry("Chapter 3", blockIndex = 12, charOffset = 0),
            TocEntry("Epilogue: The Watchman", blockIndex = 15, charOffset = 0),
        )
        val doc = ParsedDocument.create("book_dividers", "Epic", "Author", blocks, toc)

        val result = XRayChunker.chunk(doc)
        // Normal >=800w chapters stay unmerged (3 blocks total), with Act I -> Ch1, Part II -> Ch2, and trailing <200w Epilogue -> Ch3
        assertEquals(3, result.chunks.size)
        assertEquals("Act I – Chapter 1", result.chunks[0].title)
        assertEquals(0, result.chunks[0].startDocBlockIndex)
        assertEquals(doc.blockStartOffsets[0], result.chunks[0].startCharOffset)
        assertTrue(result.chunks[0].text.contains("The Opening Gambit"))
        assertTrue(result.chunks[0].text.contains("ch1_word1"))

        assertEquals("Part II – Chapter 2", result.chunks[1].title)
        assertEquals(6, result.chunks[1].startDocBlockIndex)
        assertEquals(doc.blockStartOffsets[6], result.chunks[1].startCharOffset)
        assertTrue(result.chunks[1].text.contains("Into the Desert"))
        assertTrue(result.chunks[1].text.contains("ch2_word1"))

        assertEquals("Chapter 3 – Epilogue: The Watchman", result.chunks[2].title)
        assertEquals(doc.totalChars, result.chunks[2].endCharOffset)
        assertTrue(result.chunks[2].text.contains("ch3_word1"))
        assertTrue(result.chunks[2].text.contains("closing note"))
        assertEquals(result.estimate, XRayChunker.estimate(doc))
    }

    @Test
    fun chunk_trimsExpandedBackMatterRegardlessOfLengthWhilePreservingRealEpilogue() {
        val blocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1")),
            DocBlock.Paragraph(RichText.plain(words("ch1_", 900))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Epilogue")),
            DocBlock.Paragraph(RichText.plain(words("epi_", 450))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Author\u2019s Note")),
            DocBlock.Paragraph(RichText.plain(words("anote_", 2_000))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("A Note on Sourcing")),
            DocBlock.Paragraph(RichText.plain(words("src_", 500))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Afterword")),
            DocBlock.Paragraph(RichText.plain(words("aft_", 600))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Appendix I: The Ecology of Dune")),
            DocBlock.Paragraph(RichText.plain(words("app_", 2_500))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Terminology of the Imperium")),
            DocBlock.Paragraph(RichText.plain(words("term_", 2_200))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Cartographic Notes")),
            DocBlock.Paragraph(RichText.plain(words("cart_", 300))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Notes")),
            DocBlock.Paragraph(RichText.plain(words("notes_", 3_000))),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Acknowledgments")),
            DocBlock.Paragraph(RichText.plain(words("ack_", 800))),
        )
        val toc = listOf(
            TocEntry("Chapter 1", blockIndex = 0, charOffset = 0),
            TocEntry("Epilogue", blockIndex = 3, charOffset = 0),
            TocEntry("Author\u2019s Note", blockIndex = 6, charOffset = 0),
            TocEntry("A Note on Sourcing", blockIndex = 9, charOffset = 0),
            TocEntry("Afterword", blockIndex = 12, charOffset = 0),
            TocEntry("Appendix I: The Ecology of Dune", blockIndex = 15, charOffset = 0),
            TocEntry("Terminology of the Imperium", blockIndex = 18, charOffset = 0),
            TocEntry("Cartographic Notes", blockIndex = 21, charOffset = 0),
            TocEntry("Notes", blockIndex = 24, charOffset = 0),
            TocEntry("Acknowledgments", blockIndex = 27, charOffset = 0),
        )
        val doc = ParsedDocument.create("book_back", "Dune", "Frank Herbert", blocks, toc)

        val result = XRayChunker.chunk(doc)
        assertEquals(listOf("Chapter 1", "Epilogue"), result.chunks.map { it.title })
        assertEquals(result.estimate, XRayChunker.estimate(doc))
    }

    @Test
    fun computeContentHash_usesSchemaV2Tag() {
        val doc = ParsedDocument.create(
            docId = "hash_v2",
            title = "Hash Check",
            author = null,
            blocks = listOf(DocBlock.Paragraph(RichText.plain("Hello world."))),
        )
        val mdV1 = java.security.MessageDigest.getInstance("SHA-256")
        mdV1.update("xray_content_v1\ntotal=${doc.totalChars};blocks=1\nP:${doc.blocks[0].charLength()}:Hello world.\n".toByteArray())
        val v1Hash = mdV1.digest().joinToString("") { "%02x".format(java.util.Locale.US, it) }

        val mdV2 = java.security.MessageDigest.getInstance("SHA-256")
        mdV2.update("xray_content_v2\ntotal=${doc.totalChars};blocks=1\nP:${doc.blocks[0].charLength()}:Hello world.\n".toByteArray())
        val v2Hash = mdV2.digest().joinToString("") { "%02x".format(java.util.Locale.US, it) }

        val actual = XRayChunker.computeContentHash(doc)
        assertEquals(v2Hash, actual)
        assertNotEquals(v1Hash, actual)
    }

    @Test
    fun chunk_oversizedChapterWithLeadingOrTrailingSub200WordDividerAcrossPageBreakDoesNotEmitTinyChunk() {
        // Use 3-char words so 7,000 words (~28,000 chars) triggers the >6,000w cap cleanly into 2 balanced chunks
        val short100Words = (1..100).joinToString(" ") { "cat" }

        // 1. Leading <200w structural divider ("Part I") + PageBreak + >6,000w oversized chapter
        val leadingBlocks = ArrayList<DocBlock>()
        leadingBlocks.add(DocBlock.Heading(1, RichText.plain("Part I")))
        leadingBlocks.add(DocBlock.Paragraph(RichText.plain("The Opening Gambit")))
        leadingBlocks.add(DocBlock.PageBreak)
        leadingBlocks.add(DocBlock.Heading(1, RichText.plain("Chapter 1")))
        leadingBlocks.add(DocBlock.Paragraph(RichText.plain("lead_start $short100Words")))
        for (p in 2..70) {
            leadingBlocks.add(DocBlock.Paragraph(RichText.plain(short100Words)))
        }
        val leadingDoc = ParsedDocument.create(
            docId = "book_oversized_lead_div",
            title = "Epic",
            author = "Author",
            blocks = leadingBlocks,
            toc = listOf(
                TocEntry("Part I", blockIndex = 0, charOffset = 0),
                TocEntry("Chapter 1", blockIndex = 3, charOffset = 0),
            ),
        )
        val leadingResult = XRayChunker.chunk(leadingDoc)
        assertEquals(2, leadingResult.chunks.size)
        assertTrue(
            "Leading divider must fold into Part 1 instead of producing a tiny chunk (was ${leadingResult.chunks[0].wordCount}w)",
            leadingResult.chunks[0].wordCount >= 3_000,
        )
        assertTrue(leadingResult.chunks[0].text.contains("The Opening Gambit"))
        assertTrue(leadingResult.chunks[0].text.contains("lead_start"))
        assertTrue(leadingResult.chunks.all { it.wordCount in 1_000..XRayChunker.DEFAULT_TARGET_MAX_WORDS })
        assertEquals(leadingDoc.blockStartOffsets[0], leadingResult.chunks[0].startCharOffset)
        assertEquals(leadingDoc.totalChars, leadingResult.chunks.last().endCharOffset)
        assertEquals(leadingResult.estimate, XRayChunker.estimate(leadingDoc))

        // 2. Oversized >6,000w chapter + PageBreak + trailing <200w structural divider ("Epilogue")
        val trailingBlocks = ArrayList<DocBlock>()
        trailingBlocks.add(DocBlock.Heading(1, RichText.plain("Chapter 1")))
        for (p in 1..70) {
            trailingBlocks.add(DocBlock.Paragraph(RichText.plain(short100Words)))
        }
        trailingBlocks.add(DocBlock.PageBreak)
        val epilogueBlockIdx = trailingBlocks.size
        trailingBlocks.add(DocBlock.Heading(1, RichText.plain("Epilogue")))
        trailingBlocks.add(DocBlock.Paragraph(RichText.plain("A brief closing note looking out over the harbor at dawn.")))
        val trailingDoc = ParsedDocument.create(
            docId = "book_oversized_trail_div",
            title = "Epic",
            author = "Author",
            blocks = trailingBlocks,
            toc = listOf(
                TocEntry("Chapter 1", blockIndex = 0, charOffset = 0),
                TocEntry("Epilogue", blockIndex = epilogueBlockIdx, charOffset = 0),
            ),
        )
        val trailingResult = XRayChunker.chunk(trailingDoc)
        assertEquals(2, trailingResult.chunks.size)
        assertTrue(
            "Trailing divider must fold into final split part instead of producing a tiny chunk (was ${trailingResult.chunks.last().wordCount}w)",
            trailingResult.chunks.last().wordCount >= 1_000,
        )
        assertTrue(trailingResult.chunks.last().text.contains("brief closing note"))
        assertTrue(trailingResult.chunks.all { it.wordCount in 1_000..XRayChunker.DEFAULT_TARGET_MAX_WORDS })
        assertEquals(trailingDoc.totalChars, trailingResult.chunks.last().endCharOffset)
        assertEquals(trailingResult.estimate, XRayChunker.estimate(trailingDoc))
    }
}
