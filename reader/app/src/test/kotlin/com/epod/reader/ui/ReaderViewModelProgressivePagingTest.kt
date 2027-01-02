package com.epod.reader.ui

import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.ReaderTestFixtures
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.state.AppRoute

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelProgressivePagingTest : ReaderViewModelTestBase() {

    @Test
    fun progressivePagination_partialTurnPageAndCompletionReanchorsWithoutJumpOrPaceLoss() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Body = (1..14).joinToString("") { "<p>Chapter one paragraph $it with plenty of words to span multiple pages cleanly.</p>" }
        val ch2Body = (1..16).joinToString("") { "<p>Chapter two paragraph $it with plenty of words to span multiple pages cleanly.</p>" }
        val ch3Body = (1..12).joinToString("") { "<p>Chapter three paragraph $it with plenty of words to finish the book cleanly.</p>" }
        val epubFile = File(tempDir, "prog_reanchor.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Progressive Reanchor Book",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Body</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Body</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Body</body></html>",
                    ),
                ),
            )
        }
        val book = ReaderDocumentEntity(
            id = "prog_reanchor_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Progressive Reanchor Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0.42f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { now },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()

        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialState = vm.uiState.value
        val partial = partialState.paginatedDocument!!
        assertFalse("Expected initial partial pagination", partial.isComplete)
        assertNotNull(partial.provisionalBookPageEstimate)
        assertTrue(partial.pages.first().startCharOffset > 0)

        // Turn a page within the partial chapter after 20s dwell -> updates pace
        val initialCpm = vm.uiState.value.readingCharsPerMinute
        val partialPageBefore = vm.uiState.value.currentReaderPage
        now += 20_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        val partialPageAfter = vm.uiState.value.currentReaderPage
        assertEquals(partialPageBefore + 1, partialPageAfter)
        val anchoredStartChar = partial.pages[partialPageAfter].startCharOffset
        val cpmAfterPartialTurn = vm.uiState.value.readingCharsPerMinute
        assertTrue("Expected EWMA pace update on partial page turn", cpmAfterPartialTurn != initialCpm)

        // Accumulate 10s on the current page BEFORE background pagination finishes
        now += 10_000L
        val progressBeforeComplete = vm.uiState.value.anchoredProgress

        // Release background chapters -> complete doc arrives and re-indexes currentReaderPage cleanly
        gate.releaseAll()
        testScheduler.runCurrent()

        val completeState = vm.uiState.value
        val complete = completeState.paginatedDocument!!
        assertTrue(complete.isComplete)
        assertNull(complete.provisionalBookPageEstimate)
        assertEquals(
            "Completion must re-anchor exact page of anchoredCharOffset without jump",
            complete.pageIndexForCharOffset(anchoredStartChar),
            completeState.currentReaderPage,
        )
        assertTrue("Global page index should shift past chapter 1", completeState.currentReaderPage > partialPageAfter)
        assertEquals(progressBeforeComplete, completeState.anchoredProgress, 1e-6f)

        // Dwell another 10s and turn page -> preserved activeMs (20s total) updates EWMA pace
        now += 10_000L
        val reindexedPage = completeState.currentReaderPage
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        assertEquals(reindexedPage + 1, vm.uiState.value.currentReaderPage)
        assertTrue(
            "Expected ReadingPaceTracker to preserve activeMs across reindex and update CPM",
            vm.uiState.value.readingCharsPerMinute != cpmAfterPartialTurn,
        )
    }


    @Test
    fun progressivePagination_boundaryNextPrevAndWtrAutoPromoteAcrossSinglePageChapters() = runTest(testDispatcher) {
        val now = 1_800_000_000_000L
        val epubFile = File(tempDir, "prog_1p_chapters.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Short Chapters Book",
                    chapters = listOf(
                        "Cover" to "<html><body><h1>Cover</h1><p>Short single page cover chapter.</p></body></html>",
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>Short single page chapter one.</p></body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>Final single page chapter two.</p></body></html>",
                    ),
                ),
            )
        }
        val wtrBook = ReaderDocumentEntity(
            id = "prog_wtr_1p",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            title = "Short Chapters Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val booksBackend = FakeBooksBackend()
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(wtrBook),
            nowMs = { now },
            gateDispatcher = gate,
            booksBackend = booksBackend,
        )
        testScheduler.runCurrent()

        vm.openDocument(wtrBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partial0 = vm.uiState.value.paginatedDocument!!
        assertFalse(partial0.isComplete)
        assertEquals(1, partial0.pageCount)
        assertFalse(partial0.pages.last().isFinalPage)
        assertTrue(partial0.progressForPage(0) < 1f)

        // Forward boundary on 1-page Cover chapter -> promotes WTR -> READING and retargets to Chapter 1
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partial0) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partial1 = vm.uiState.value.paginatedDocument!!
        assertTrue(partial1 !== partial0)
        assertFalse(partial1.isComplete)
        assertEquals(0, vm.uiState.value.currentReaderPage)
        assertEquals(BookStatus.READING, vm.uiState.value.activeDoc?.resolvedBookStatus)
        assertTrue(vm.uiState.value.anchoredProgress > 0f)
        assertTrue(partial1.pages.first().startCharOffset > 0)

        // Backward boundary on Chapter 1 -> retargets back to Cover chapter
        vm.readerActions.prevReaderPage()
        gate.armForNextPartial(partial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialBack = vm.uiState.value.paginatedDocument!!
        assertTrue(partialBack !== partial1)
        assertEquals(0, partialBack.pages.first().startCharOffset)
        assertEquals(partialBack.pageCount - 1, vm.uiState.value.currentReaderPage)

        // Step forward twice to reach final Chapter 2 (isFinalPage = true)
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partialBack) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partial1Again = vm.uiState.value.paginatedDocument!!
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partial1Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialFinal = vm.uiState.value.paginatedDocument!!
        assertTrue(partialFinal.pages.last().isFinalPage)
        assertEquals(1f, partialFinal.progressForPage(partialFinal.pageCount - 1), 1e-6f)

        // Also verify dual-pane boundary navigation while !isComplete (even page count)
        val dualCh1 = (1..20).joinToString("") { "<p>Dual pane ch1 para $it with words to make two pages.</p>" }
        val dualCh2 = (1..20).joinToString("") { "<p>Dual pane ch2 para $it with words to make two pages.</p>" }
        val dualEpub = File(tempDir, "prog_dual.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Dual Progressive",
                    chapters = listOf(
                        "Part 1" to "<html><body><h1>Part 1</h1>$dualCh1</body></html>",
                        "Part 2" to "<html><body><h1>Part 2</h1>$dualCh2</body></html>",
                    ),
                ),
            )
        }
        val dualBook = wtrBook.copy(
            id = "prog_dual_book",
            shelf = BookStatus.READING.mcpShelf,
            localContentPath = dualEpub.absolutePath,
        )
        gate.releaseAll()
        vm.appearanceActions.setNonEInkMode(true)
        vm.appearanceActions.setReaderPaginationEnabled(true)
        vm.appearanceActions.setDualPane(true)
        vm.openDocument(dualBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        testScheduler.runCurrent()

        val dualPartial0 = vm.uiState.value.paginatedDocument!!
        assertFalse(dualPartial0.isComplete)
        assertTrue(vm.uiState.value.isEffectiveDualPane)
        // Advance to last spread of Part 1
        while (vm.uiState.value.currentReaderPage + 2 < dualPartial0.pageCount) {
            vm.readerActions.nextReaderPage()
            testScheduler.runCurrent()
        }
        assertTrue(vm.uiState.value.paginatedDocument === dualPartial0)
        // One more nextReaderPage at last spread crosses to Part 2
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(dualPartial0) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val dualPartial1 = vm.uiState.value.paginatedDocument!!
        assertTrue(dualPartial1 !== dualPartial0)
        assertTrue(dualPartial1.pages.first().startCharOffset > 0)
        assertEquals(0, vm.uiState.value.currentReaderPage)

        // prevReaderPage at spread 0 steps back to Part 1's last spread (even-aligned)
        vm.readerActions.prevReaderPage()
        gate.armForNextPartial(dualPartial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val dualBack = vm.uiState.value.paginatedDocument!!
        assertEquals(0, dualBack.pages.first().startCharOffset)
        assertEquals(0, vm.uiState.value.currentReaderPage % 2)
        gate.releaseAll()
    }


    @Test
    fun progressivePagination_outOfChapterTocFootnoteBacklinkReturnAndFormattingCancel() = runTest(testDispatcher) {
        val ch1Filler = List(18) { "<p>Chapter 1 filler $it for spacing across pages cleanly.</p>" }.joinToString("")
        val ch2Filler = List(18) { "<p>Chapter 2 filler $it for spacing across pages cleanly.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_jumps.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                        "META-INF/container.xml" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                              <rootfiles>
                                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                              </rootfiles>
                            </container>
                        """.trimIndent().toByteArray(),
                        "OEBPS/content.opf" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Jumps Book</dc:title></metadata>
                              <manifest>
                                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                                <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                                <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                                <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                              </manifest>
                              <spine toc="ncx"><itemref idref="ch1"/><itemref idref="ch2"/><itemref idref="notes"/></spine>
                            </package>
                        """.trimIndent().toByteArray(),
                        "OEBPS/toc.ncx" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                              <navMap>
                                <navPoint id="p1" playOrder="1"><navLabel><text>Ch 1</text></navLabel><content src="xhtml/ch1.xhtml"/></navPoint>
                                <navPoint id="p2" playOrder="2"><navLabel><text>Ch 2</text></navLabel><content src="xhtml/ch2.xhtml"/></navPoint>
                                <navPoint id="p3" playOrder="3"><navLabel><text>Notes</text></navLabel><content src="xhtml/notes.xhtml"/></navPoint>
                              </navMap>
                            </ncx>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/ch1.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Ch 1</h1>
                              <p>Reference here<a id="ref1" href="notes.xhtml#n1">1</a>.</p>
                              $ch1Filler
                            </body></html>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/ch2.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Ch 2</h1>
                              $ch2Filler
                            </body></html>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/notes.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Notes</h1>
                              <ol class="footnotes">
                                <li id="n1"><p>Endnote text <a href="ch1.xhtml#ref1">&#8617;</a></p></li>
                              </ol>
                            </body></html>
                        """.trimIndent().toByteArray(),
            ),
        )
        val book = ReaderDocumentEntity(
            id = "prog_jumps_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Jumps Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { 1_800_000_000_000L },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        val parsed = vm.uiState.value.parsedDocument!!
        val ch1EndOffset = partialCh1.pages.last().endCharOffset
        val ch2Toc = parsed.toc.first { it.title == "Ch 2" }
        assertEquals(
            "Expected Ch 2 TOC entry to start exactly at Ch 1 last.endCharOffset",
            ch1EndOffset,
            parsed.globalCharOffset(ch2Toc.blockIndex, ch2Toc.charOffset),
        )

        // 1. jumpToTocEntry at exact pages.last().endCharOffset must re-target to Ch 2 (half-open interval)
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh2 !== partialCh1)
        assertEquals(ch1EndOffset, partialCh2.pages.first().startCharOffset)
        assertTrue(vm.uiState.value.anchoredProgress > 0f)

        // Jump back to Ch 1 TOC
        val ch1Toc = parsed.toc.first { it.title == "Ch 1" }
        vm.readerActions.jumpToTocEntry(ch1Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh1Again = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialCh1Again.pages.first().startCharOffset)

        // 2. Open footnote & jumpToActiveFootnote out-of-chapter while !isComplete
        val fnId = "oebps/xhtml/notes.xhtml#n1"
        val preJumpProgress = vm.uiState.value.anchoredProgress
        val expectedSourcePage = (partialCh1Again.provisionalBookPageEstimate?.pageOffset ?: 0) +
            vm.uiState.value.currentReaderPage + 1
        vm.readerActions.openFootnote(fnId)
        vm.readerActions.jumpToActiveFootnote()
        gate.armForNextPartial(partialCh1Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialNotes = vm.uiState.value.paginatedDocument!!
        assertTrue(partialNotes !== partialCh1Again)
        assertEquals(expectedSourcePage, vm.uiState.value.footnoteReturnAnchor?.sourcePageNumber)
        assertEquals(preJumpProgress, vm.uiState.value.anchoredProgress, 1e-6f)

        // 3. returnFromFootnoteJump out-of-chapter returns to Ch 1 preserving preJumpProgress
        vm.readerActions.returnFromFootnoteJump()
        gate.armForNextPartial(partialNotes) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialReturned = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialReturned.pages.first().startCharOffset)
        assertNull(vm.uiState.value.footnoteReturnAnchor)
        assertEquals(preJumpProgress, vm.uiState.value.anchoredProgress, 1e-6f)

        // 4. Jump to footnote again, dismiss return anchor, then jumpToBacklink out-of-chapter to Ch 1
        vm.readerActions.openFootnote(fnId)
        vm.readerActions.jumpToActiveFootnote()
        gate.armForNextPartial(partialReturned) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialNotes2 = vm.uiState.value.paginatedDocument!!
        vm.readerActions.dismissFootnoteReturnAnchor()
        val noteBlockIdx = parsed.footnotes.getValue(fnId).targetBlockIndex!!
        val noteBlock = parsed.blocks[noteBlockIdx] as com.epod.reader.engine.model.DocBlock.ListItem
        val backlink = noteBlock.text.backlinks.single()
        vm.readerActions.jumpToBacklink(backlink.targetBlockIndex, backlink.targetCharOffset)
        gate.armForNextPartial(partialNotes2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialBacklink = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialBacklink.pages.first().startCharOffset)
        assertNull(vm.uiState.value.footnoteReturnAnchor)

        // 5. Formatting change cancels background pass and re-layouts current chapter immediately
        vm.appearanceActions.setFontSizeSp(22)
        gate.armForNextPartial(partialBacklink) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialLargerFont = vm.uiState.value.paginatedDocument!!
        assertTrue(partialLargerFont !== partialBacklink)
        assertFalse(partialLargerFont.isComplete)
        assertEquals(22, vm.uiState.value.formatting.fontSizeSp)

        gate.releaseAll()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.paginatedDocument!!.isComplete)
    }


    @Test
    fun progressivePagination_outOfWindowTocJumpPromotesWtrSplitsSessionAndPersistsProgress() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Filler = List(18) { "<p>Chapter 1 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val ch2Filler = List(18) { "<p>Chapter 2 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val ch3Filler = List(18) { "<p>Chapter 3 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_wtr_toc_session.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "WTR TOC Session Book",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Filler</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Filler</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Filler</body></html>",
                    ),
                ),
            )
        }
        val wtrBook = ReaderDocumentEntity(
            id = "prog_wtr_toc_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            remoteBookId = "rw_wtr_toc_book",
            title = "WTR TOC Session Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val booksBackend = FakeBooksBackend()
        val sessionTracker = ReadingSessionTracker(nowMs = { now })
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, documentDao, preferences) = createProgressiveVm(
            initialDocs = listOf(wtrBook),
            nowMs = { now },
            gateDispatcher = gate,
            booksBackend = booksBackend,
            sessionTracker = sessionTracker,
        )
        testScheduler.runCurrent()

        vm.openDocument(wtrBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        assertTrue(partialCh1.pageCount >= 3)
        assertEquals(BookStatus.WANT_TO_READ, vm.uiState.value.activeDoc?.resolvedBookStatus)

        // 1. Out-of-window forward TOC jump on WANT_TO_READ book while !isComplete promotes to READING & sets lastReadBookId
        val parsed = vm.uiState.value.parsedDocument!!
        val ch2Toc = parsed.toc.first { it.title == "Chapter 2" }
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh2.isComplete)
        assertEquals(BookStatus.READING, vm.uiState.value.activeDoc?.resolvedBookStatus)
        assertEquals(wtrBook.id, vm.uiState.value.lastReadBookId)
        assertEquals(wtrBook.id, preferences.lastReadBookIdFlow.value)
        assertEquals(BookStatus.READING, documentDao.getById(wtrBook.id)?.resolvedBookStatus)
        val expectedCh2Progress = vm.uiState.value.anchoredProgress
        assertTrue(expectedCh2Progress > 0f)

        // Advance past 15_000L progress persist debounce -> readingProgress persisted in Room
        advanceTimeBy(15_100L)
        testScheduler.runCurrent()
        assertEquals(
            expectedCh2Progress,
            documentDao.getById(wtrBook.id)!!.readingProgress,
            1e-5f,
        )

        // 2. Accumulate a qualifying reading session (2 forward turns, 140s active), then jump out-of-window to Chapter 3
        now += 70_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        now += 70_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        assertTrue("Expected zero recorded sessions before jump", booksBackend.recordedSessions.isEmpty())

        val ch3Toc = parsed.toc.first { it.title == "Chapter 3" }
        vm.readerActions.jumpToTocEntry(ch3Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        // forceJump = true split and completed the pre-jump session even though clampedPage == previousPage in retargetJumpOutOfWindow
        assertEquals(1, booksBackend.recordedSessions.size)
        assertEquals("rw_wtr_toc_book", booksBackend.recordedSessions[0].remoteBookId)
        val expectedCh3Progress = vm.uiState.value.anchoredProgress
        assertTrue(expectedCh3Progress > expectedCh2Progress)

        advanceTimeBy(15_100L)
        testScheduler.runCurrent()
        assertEquals(
            expectedCh3Progress,
            documentDao.getById(wtrBook.id)!!.readingProgress,
            1e-5f,
        )
        gate.releaseAll()
        testScheduler.runCurrent()
    }


    @Test
    fun progressivePagination_prePartialTocJumpAndRetargetAcrossChapterBoundaryBranches() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Filler = List(18) { "<p>Chapter 1 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val ch2Filler = List(4) { "<p>Chapter 2 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val ch3Filler = List(18) { "<p>Chapter 3 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_pre_partial_and_boundary.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Boundary Branches Book</dc:title></metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch3" href="xhtml/ch3.xhtml" media-type="application/xhtml+xml"/>
                        <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx"><itemref idref="ch1"/><itemref idref="ch2"/><itemref idref="ch3"/><itemref idref="notes"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/toc.ncx" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="p1" playOrder="1"><navLabel><text>Ch 1</text></navLabel><content src="xhtml/ch1.xhtml"/></navPoint>
                        <navPoint id="p2" playOrder="2"><navLabel><text>Ch 2</text></navLabel><content src="xhtml/ch2.xhtml"/></navPoint>
                        <navPoint id="p3" playOrder="3"><navLabel><text>Ch 3</text></navLabel><content src="xhtml/ch3.xhtml"/></navPoint>
                        <navPoint id="p4" playOrder="4"><navLabel><text>Notes</text></navLabel><content src="xhtml/notes.xhtml"/></navPoint>
                      </navMap>
                    </ncx>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 1</h1>
                      <p>Footnote reference<a id="ref1" href="notes.xhtml#n1">1</a>.</p>
                      $ch1Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch2.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 2</h1>
                      $ch2Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch3.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 3</h1>
                      $ch3Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/notes.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Notes</h1>
                      <ol class="footnotes">
                        <li id="n1"><p>Endnote text <a href="ch1.xhtml#ref1">&#8617;</a></p></li>
                      </ol>
                    </body></html>
                """.trimIndent().toByteArray(),
            ),
        )
        val book = ReaderDocumentEntity(
            id = "prog_pre_partial_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Boundary Branches Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { now },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()

        // 1. Start pagination WITHOUT running/releasing partial -> paginatedDocument == null && paginateJob?.isActive == true
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        assertNull(vm.uiState.value.paginatedDocument)

        val parsed = vm.uiState.value.parsedDocument!!
        val ch2Toc = parsed.toc.first { it.title == "Ch 2" }
        val ch2Offset = parsed.globalCharOffset(ch2Toc.blockIndex, ch2Toc.charOffset)

        // jumpToTocEntry before first partial arrives cancels active job and targets Ch 2 directly
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh2.isComplete)
        assertEquals(AppRoute.Reader(book.id), vm.uiState.value.route)
        assertEquals(ch2Offset, partialCh2.pages.first().startCharOffset)

        // 2. retargetAcrossChapterBoundary with footnoteReturnAnchor != null & showOverlay == true
        val ch1Toc = parsed.toc.first { it.title == "Ch 1" }
        vm.readerActions.jumpToTocEntry(ch1Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh1 = vm.uiState.value.paginatedDocument!!

        val preFootnoteProgress = vm.uiState.value.anchoredProgress
        val cpmBeforeFootnote = vm.uiState.value.readingCharsPerMinute
        vm.readerActions.openFootnote("oebps/xhtml/notes.xhtml#n1")
        vm.readerActions.jumpToActiveFootnote()
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialNotes = vm.uiState.value.paginatedDocument!!
        assertNotNull(vm.uiState.value.footnoteReturnAnchor)

        // Advance to end of Notes (or prev across boundary to Ch 3) with overlay visible
        vm.readerActions.toggleReaderOverlay()
        assertTrue(vm.uiState.value.showOverlay)
        now += 20_000L
        vm.readerActions.prevReaderPage() // boundary backward from Notes -> Ch 3 while footnoteReturnAnchor != null
        gate.armForNextPartial(partialNotes) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh3FromFootnote = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh3FromFootnote !== partialNotes)
        assertFalse("Expected showOverlay dismissed on retargetAcrossChapterBoundary", vm.uiState.value.showOverlay)
        assertEquals(preFootnoteProgress, vm.uiState.value.anchoredProgress, 1e-6f)
        assertEquals(cpmBeforeFootnote, vm.uiState.value.readingCharsPerMinute)

        // 3. Dismiss return anchor, return to Ch 2, dwell 20s on last page with overlay open -> boundary step updates CPM (paceUpdated == true)
        vm.readerActions.dismissFootnoteReturnAnchor()
        vm.readerActions.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh3FromFootnote) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh2Again = vm.uiState.value.paginatedDocument!!

        // Walk to last page of Ch 2, dwell 65s while actively reading, open overlay, then cross boundary -> chrome dismissed + paceUpdated == true
        while (vm.uiState.value.currentReaderPage < partialCh2Again.pageCount - 1) {
            now += 15_000L
            vm.readerActions.nextReaderPage()
            testScheduler.runCurrent()
        }
        val cpmBeforeBoundaryTurn = vm.uiState.value.readingCharsPerMinute
        now += 20_000L
        vm.readerActions.toggleReaderOverlay()
        assertTrue(vm.uiState.value.showOverlay)
        vm.readerActions.nextReaderPage()
        gate.armForNextPartial(partialCh2Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh3 = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh3 !== partialCh2Again)
        assertFalse("Expected showOverlay dismissed on boundary turn", vm.uiState.value.showOverlay)
        assertTrue(
            "Expected retargetAcrossChapterBoundary with elapsed nowMs to update CPM ($cpmBeforeBoundaryTurn -> ${vm.uiState.value.readingCharsPerMinute})",
            vm.uiState.value.readingCharsPerMinute != cpmBeforeBoundaryTurn,
        )

        gate.releaseAll()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.paginatedDocument!!.isComplete)
    }


    @Test
    fun `prevChapter and nextChapter retarget across chapter boundaries even when currentReaderPage is not at boundary`() = runTest(testDispatcher) {
        val ch1Body = (1..20).joinToString("") { "<p>Chapter 1 paragraph $it with enough text to span multiple pages.</p>" }
        val ch2Body = (1..20).joinToString("") { "<p>Chapter 2 paragraph $it with enough text to span multiple pages.</p>" }
        val ch3Body = (1..20).joinToString("") { "<p>Chapter 3 paragraph $it with enough text to span multiple pages.</p>" }
        val epubFile = File(tempDir, "chapter_buttons_midpage.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Midpage Chapter Jump",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Body</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Body</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Body</body></html>",
                    ),
                ),
            )
        }
        val book = ReaderDocumentEntity(
            id = "midpage_ch_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Midpage Chapter Jump",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { 1_700_000_000_000L },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partial1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partial1.isComplete)
        assertTrue("Expected multi-page Chapter 1, was ${partial1.pageCount}", partial1.pageCount >= 2)
        // Navigate to page 0 (not last page), then invoke nextChapter() directly
        vm.readerActions.goToReaderPage(0)
        testScheduler.runCurrent()
        assertEquals(0, vm.uiState.value.currentReaderPage)

        vm.readerActions.nextChapter()
        gate.armForNextPartial(partial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partial2 = vm.uiState.value.paginatedDocument!!
        assertTrue(partial2 !== partial1)
        assertFalse(partial2.isComplete)
        assertTrue(partial2.pages.first().startCharOffset > 0)
        assertTrue("Expected multi-page Chapter 2, was ${partial2.pageCount}", partial2.pageCount >= 2)

        // Move to last page of Chapter 2 (not page 0), then invoke prevChapter() directly
        vm.readerActions.goToReaderPage(partial2.pageCount - 1)
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.currentReaderPage > 0)

        vm.readerActions.prevChapter()
        gate.armForNextPartial(partial2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val backToCh1 = vm.uiState.value.paginatedDocument!!
        assertTrue(backToCh1 !== partial2)
        assertEquals(0, backToCh1.pages.first().startCharOffset)

        gate.releaseAll()
        testScheduler.runCurrent()
    }

}
