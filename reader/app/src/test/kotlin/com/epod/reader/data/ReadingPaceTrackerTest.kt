package com.epod.reader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import com.epod.reader.data.prefs.ReadingPaceTracker

class ReadingPaceTrackerTest {

    @Test
    fun onPageChanged_adaptsFastAndSlowReadingViaEwmaAndClampsBounds() {
        var now = 1_000_000L
        val tracker = ReadingPaceTracker(nowMs = { now })

        // Fast reader: 1,000 chars in 25s -> 2,400 CPM sample
        // EWMA: 1280 * 0.8 + 2400 * 0.2 = 1024 + 480 = 1504
        tracker.onPageDisplayed(docId = "doc_1", pageIndex = 0, pageChars = 1_000, isActive = true)
        now += 25_000L
        val afterFast = tracker.onPageChanged(
            docId = "doc_1",
            newPageIndex = 1,
            newPageChars = 900,
            currentCpm = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
            isActive = true,
        )
        assertNotNull(afterFast)
        assertEquals(1504f, afterFast!!, 0.01f)

        // Slow reader: 900 chars in 90s -> 600 CPM sample
        // EWMA from 1504: 1504 * 0.8 + 600 * 0.2 = 1203.2 + 120 = 1323.2
        now += 90_000L
        val afterSlow = tracker.onPageChanged(
            docId = "doc_1",
            newPageIndex = 2,
            newPageChars = 900,
            currentCpm = afterFast,
            isActive = true,
        )
        assertNotNull(afterSlow)
        assertEquals(1323.2f, afterSlow!!, 0.01f)

        // Upper clamp check: starting at MAX (4000) with 4200 CPM stays clamped at 4000
        now += 15_000L // 900 * 60_000 / 15_000 = 3600 CPM; use 1200 chars in 18s -> 4000 CPM
        tracker.onPageDisplayed(docId = "doc_1", pageIndex = 5, pageChars = 1_200, isActive = true)
        now += 18_000L
        val clampedHigh = tracker.onPageChanged(
            docId = "doc_1",
            newPageIndex = 6,
            newPageChars = 500,
            currentCpm = 5_000f,
            isActive = true,
        )
        assertEquals(4_000f, clampedHigh!!, 0.01f)

        // Lower clamp & non-finite currentCpm fallback to DEFAULT (1280)
        tracker.onPageDisplayed(docId = "doc_1", pageIndex = 10, pageChars = 600, isActive = true)
        now += 90_000L // 600 * 60_000 / 90_000 = 400 CPM
        val fromNan = tracker.onPageChanged(
            docId = "doc_1",
            newPageIndex = 11,
            newPageChars = 600,
            currentCpm = Float.NaN,
            isActive = true,
        )
        // 1280 * 0.8 + 400 * 0.2 = 1024 + 80 = 1104
        assertEquals(1_104f, fromNan!!, 0.01f)

        now += 90_000L
        val clampedLow = tracker.onPageChanged(
            docId = "doc_1",
            newPageIndex = 12,
            newPageChars = 500,
            currentCpm = 100f, // coerced to MIN (400)
            isActive = true,
        )
        assertEquals(400f, clampedLow!!, 0.01f)
    }

    @Test
    fun onPageChanged_filtersSkimIdleShortPageBackwardJumpAndSampleCpmOutliers() {
        var now = 2_000_000L
        val tracker = ReadingPaceTracker(nowMs = { now })

        // 1. Rapid skim (< 2.5s) -> ignored
        tracker.onPageDisplayed("doc_a", 0, 800, isActive = true)
        now += 2_400L
        assertNull(tracker.onPageChanged("doc_a", 1, 800, 1280f, isActive = true))

        // 2. Idle stall (> 3 minutes) -> ignored
        now += 181_000L
        assertNull(tracker.onPageChanged("doc_a", 2, 800, 1280f, isActive = true))

        // 3. Short page (< 120 chars, e.g. title/image page) -> ignored
        tracker.onPageDisplayed("doc_a", 2, 119, isActive = true)
        now += 20_000L
        assertNull(tracker.onPageChanged("doc_a", 3, 800, 1280f, isActive = true))

        // 4. Backward turn (-1) -> ignored
        now += 20_000L
        assertNull(tracker.onPageChanged("doc_a", 2, 800, 1280f, isActive = true))

        // 5. Same-page no-op -> ignored
        now += 20_000L
        assertNull(tracker.onPageChanged("doc_a", 2, 800, 1280f, isActive = true))

        // 6. Multi-page TOC jump (+3) -> ignored
        now += 20_000L
        assertNull(tracker.onPageChanged("doc_a", 5, 800, 1280f, isActive = true))

        // 7. Doc mismatch -> ignored
        now += 20_000L
        assertNull(tracker.onPageChanged("doc_b", 6, 800, 1280f, isActive = true))

        // 8. Sample CPM too high (> 4200 CPM: 500 chars in 3s = 10,000 CPM) -> ignored
        tracker.onPageDisplayed("doc_b", 0, 500, isActive = true)
        now += 3_000L
        assertNull(tracker.onPageChanged("doc_b", 1, 500, 1280f, isActive = true))

        // 9. Sample CPM too low (< 350 CPM: 200 chars in 60s = 200 CPM) -> ignored
        tracker.onPageDisplayed("doc_b", 1, 200, isActive = true)
        now += 60_000L
        assertNull(tracker.onPageChanged("doc_b", 2, 500, 1280f, isActive = true))
    }

    @Test
    fun pauseResumeAndClearSession_excludePausedDurationAndInvalidateLongPauses() {
        var now = 3_000_000L
        val tracker = ReadingPaceTracker(nowMs = { now })

        // Read 15s, pause for 60s (< 3m), resume and read 15s more -> total active dwell = 30s!
        // 1000 chars / 30s = 2000 CPM; EWMA(1280, 2000) = 1424
        tracker.onPageDisplayed("doc_p", 0, 1_000, isActive = true)
        now += 15_000L
        tracker.onReaderActiveChanged(false)
        now += 60_000L
        tracker.onReaderActiveChanged(true)
        now += 15_000L
        val afterShortPause = tracker.onPageChanged("doc_p", 1, 1_000, 1_280f, isActive = true)
        assertEquals(1_424f, afterShortPause!!, 0.01f)

        // Same-page onPageDisplayed preserves accumulated activeMs while updating pageChars
        now += 10_000L
        tracker.onPageDisplayed("doc_p", 1, 900, isActive = true)
        now += 20_000L
        val afterRelayout = tracker.onPageChanged("doc_p", 2, 900, 1_000f, isActive = true)
        // 900 chars / 30s = 1800 CPM; 1000 * 0.8 + 1800 * 0.2 = 1160
        assertEquals(1_160f, afterRelayout!!, 0.01f)

        // Pause > 3 minutes invalidates the page even if active dwell is 30s
        now += 15_000L
        tracker.onReaderActiveChanged(false)
        now += 181_000L
        tracker.onReaderActiveChanged(true)
        now += 15_000L
        assertNull(tracker.onPageChanged("doc_p", 3, 900, 1_160f, isActive = true))

        // clearSession drops active page state
        now += 20_000L
        tracker.clearSession()
        assertNull(tracker.onPageChanged("doc_p", 4, 900, 1_160f, isActive = true))
    }

    @Test
    fun dualPaneSpreadTurn_updatesPaceWhenExpectedStepIsTwo() {
        var now = 100_000L
        val tracker = ReadingPaceTracker(nowMs = { now })

        tracker.onPageDisplayed(docId = "dual_doc", pageIndex = 0, pageChars = 1_600, isActive = true)
        now += 60_000L // 1,600 cpm sample

        // Turning from spread 0 -> spread 2 with expectedStep = 2 records sample
        val updated = tracker.onPageChanged(
            docId = "dual_doc",
            newPageIndex = 2,
            newPageChars = 1_600,
            currentCpm = 1_200f,
            isActive = true,
            expectedStep = 2,
        )
        assertNotNull(updated)
        assertEquals(1_280f, updated!!, 1f)

        // Jumping +1 when expectedStep = 2 is ignored
        now += 60_000L
        val skipped = tracker.onPageChanged(
            docId = "dual_doc",
            newPageIndex = 3,
            newPageChars = 1_600,
            currentCpm = updated,
            isActive = true,
            expectedStep = 2,
        )
        assertNull(skipped)
    }

    @Test
    fun rebasePageIndex_preservesActiveMsAndRecordsPaceAfterReindex() {
        var now = 500_000L
        val tracker = ReadingPaceTracker(nowMs = { now })

        // Start on local page 1 of a partial chapter (1,000 chars), dwell 15s
        tracker.onPageDisplayed(docId = "book_prog", pageIndex = 1, pageChars = 1_000, isActive = true)
        now += 15_000L

        // Mismatched docId is a safe no-op
        tracker.rebasePageIndex(docId = "other_doc", newPageIndex = 99)

        // Completion re-indexes page 1 -> global page 42 without resetting activeMs
        tracker.rebasePageIndex(docId = "book_prog", newPageIndex = 42)
        now += 15_000L

        // Next turn 42 -> 43 has total dwell 30s -> 2,000 CPM sample -> EWMA(1280, 2000) = 1424
        val updated = tracker.onPageChanged(
            docId = "book_prog",
            newPageIndex = 43,
            newPageChars = 900,
            currentCpm = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
            isActive = true,
        )
        assertNotNull(updated)
        assertEquals(1_424f, updated!!, 0.01f)
    }
}
