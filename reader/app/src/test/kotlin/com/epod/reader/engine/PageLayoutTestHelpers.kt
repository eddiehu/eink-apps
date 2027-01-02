package com.epod.reader.engine

import org.junit.Assert.assertEquals
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument

internal fun assertPaginatedDocumentsEqual(
    expected: PaginatedDocument,
    actual: PaginatedDocument,
    context: String,
) {
    assertEquals("$context: docId", expected.docId, actual.docId)
    assertEquals("$context: totalChars", expected.totalChars, actual.totalChars)
    assertEquals("$context: chapterStartPages", expected.chapterStartPages, actual.chapterStartPages)
    assertEquals("$context: layoutMetrics", expected.layoutMetrics, actual.layoutMetrics)
    assertEquals("$context: contentStamp", expected.contentStamp, actual.contentStamp)
    assertEquals("$context: isComplete", expected.isComplete, actual.isComplete)
    assertEquals("$context: provisionalBookPageEstimate", expected.provisionalBookPageEstimate, actual.provisionalBookPageEstimate)
    assertEquals("$context: pageCount", expected.pages.size, actual.pages.size)
    for (i in expected.pages.indices) {
        val ep = expected.pages[i]
        val ap = actual.pages[i]
        assertEquals("$context page[$i]: pageIndex", ep.pageIndex, ap.pageIndex)
        assertEquals("$context page[$i]: startCharOffset", ep.startCharOffset, ap.startCharOffset)
        assertEquals("$context page[$i]: endCharOffset", ep.endCharOffset, ap.endCharOffset)
        assertEquals("$context page[$i]: activeChapterTitle", ep.activeChapterTitle, ap.activeChapterTitle)
        assertEquals("$context page[$i]: isFinalPage", ep.isFinalPage, ap.isFinalPage)
        assertEquals("$context page[$i]: contentBottomPx", ep.contentBottomPx, ap.contentBottomPx)
        assertEquals("$context page[$i]: items.size", ep.items.size, ap.items.size)
        for (j in ep.items.indices) {
            val es = ep.items[j]
            val as_ = ap.items[j]
            if (es is PageSlice.TextSlice && as_ is PageSlice.TextSlice) {
                assertEquals(
                    "$context page[$i] slice[$j]",
                    es.copy(measuredParagraph = as_.measuredParagraph),
                    as_,
                )
                assertEquals("$context page[$i] slice[$j]: lineCount", es.measuredParagraph.lineCount, as_.measuredParagraph.lineCount)
                assertEquals("$context page[$i] slice[$j]: totalHeightPx", es.measuredParagraph.totalHeightPx, as_.measuredParagraph.totalHeightPx)
            } else {
                assertEquals("$context page[$i] slice[$j]", es, as_)
            }
        }
    }
}
