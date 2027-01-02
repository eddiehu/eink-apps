package com.epod.reader.data

import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.testutil.InMemoryAppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.SessionCheckpointStore

class ReadingSessionTrackerTest {

    @Test
    fun readingSessionTracker_enforcesMinimums90sIdleCapScreenPauseAnd10mSplitAndLegacyJsonNames() {
        var clockMs = 1_700_000_000_000L
        val emitted = ArrayList<CompletedBookSession>()
        val tracker = ReadingSessionTracker(
            nowMs = { clockMs },
            onSessionCompleted = { emitted.add(it) },
        )

        // 1. Short <120s session (even with 2 turns) is discarded
        tracker.onBookOpened("doc_b1", "rw_b1", initialProgress = 0.10f, pageCount = 200)
        clockMs += 45_000L
        tracker.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 45_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        assertNull(tracker.closeSession())
        assertTrue(emitted.isEmpty())

        // 2. Active session with 5m idle interval (capped to 90s) + screen lock pause + 2 forward turns
        tracker.onBookOpened("doc_b1", "rw_b1", initialProgress = 0.20f, pageCount = 200)
        clockMs += 300_000L
        tracker.onPageTurn(0.22f, pageDelta = 1)
        clockMs += 30_000L
        tracker.onScreenInteractive(false)
        clockMs += 240_000L
        assertNull(tracker.onScreenInteractive(true))
        clockMs += 20_000L
        tracker.onPageTurn(0.24f, pageDelta = 1)

        // 3. Unlocked >10m gap (15m) finalizes prior session (90s cap + 30s banked + 20s = 140s) without tail time and starts fresh!
        clockMs += 15 * 60_000L
        val splitSession = tracker.onPageTurn(0.26f, pageDelta = 1)
        assertNotNull(splitSession)
        assertEquals(140, splitSession!!.durationSeconds)
        assertEquals(0.20f, splitSession.startProgress, 0.001f)
        assertEquals(0.24f, splitSession.endProgress, 0.001f)
        assertEquals(1, emitted.size)

        // New rolled-over session already has 1 forward turn from split; add 2 more turns >= 120s and close (no tail credited)
        clockMs += 60_000L
        tracker.onPageTurn(0.28f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.30f, pageDelta = 1)
        clockMs += 40_000L
        val secondSession = tracker.closeSession()
        assertNotNull(secondSession)
        assertEquals(130, secondSession!!.durationSeconds)
        assertEquals(0.24f, secondSession.startProgress, 0.001f)
        assertEquals(0.30f, secondSession.endProgress, 0.001f)
        assertEquals(2, emitted.size)

        // 4. Screen lock >10m splits prior session cleanly on unlock
        tracker.onBookOpened("doc_b2", "rw_b2", initialProgress = 0.0f, pageCount = 100)
        clockMs += 70_000L
        tracker.onPageTurn(0.02f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.04f, pageDelta = 1)
        tracker.onScreenInteractive(false)
        clockMs += 11 * 60_000L
        val splitAfterLock = tracker.onScreenInteractive(true)
        assertNotNull(splitAfterLock)
        assertEquals(140, splitAfterLock!!.durationSeconds)
        assertEquals("doc_b2", tracker.activeDocId)

        // 5. Book-to-book switch emits prior book session when >=120s and >=2 turns
        clockMs += 65_000L
        tracker.onPageTurn(0.06f, pageDelta = 1)
        clockMs += 65_000L
        tracker.onPageTurn(0.08f, pageDelta = 1)
        val switchedOut = tracker.onBookOpened("doc_b3", "rw_b3", initialProgress = 0.0f, pageCount = 150)
        assertNotNull(switchedOut)
        assertEquals("doc_b2", switchedOut!!.docId)
        assertEquals(130, switchedOut.durationSeconds)
        assertEquals("doc_b3", tracker.activeDocId)

        // 6. Articles never start book sessions
        tracker.onArticleOpened()
        assertNull(tracker.activeDocId)

        // 7. v7 @JsonNames("readwiseBookId") deserializes cleanly on CompletedBookSession
        val legacyCompletedJson =
            """{"docId":"doc_v7","readwiseBookId":"rw_99","startTimeIso":"2025-01-01T00:00:00Z","endTimeIso":"2025-01-01T00:05:00Z","durationSeconds":300,"startProgress":0.1,"endProgress":0.2}"""
        val decodedCompleted = SharedJson.json.decodeFromString(CompletedBookSession.serializer(), legacyCompletedJson)
        assertEquals("rw_99", decodedCompleted.remoteBookId)
    }

    @Test
    fun readingSessionTracker_filtersPassiveZeroTurnSingleTurnZeroProgressAndSplitsLargeJumps() {
        var clockMs = 1_710_000_000_000L
        val emitted = ArrayList<CompletedBookSession>()
        val tracker = ReadingSessionTracker(
            nowMs = { clockMs },
            onSessionCompleted = { emitted.add(it) },
        )

        // 1. Open book and leave idle 3+ minutes with 0 page turns -> discarded
        tracker.onBookOpened("doc_idle", "rw_idle", initialProgress = 0.10f, pageCount = 200)
        clockMs += 190_000L
        assertNull(tracker.closeSession(0.15f))

        // 2. Only 1 forward page turn over 3+ minutes -> discarded
        tracker.onBookOpened("doc_1turn", "rw_1turn", initialProgress = 0.10f, pageCount = 200)
        clockMs += 100_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 100_000L
        assertNull(tracker.closeSession())

        // 3. 2+ forward turns in < 2 minutes (90s) -> discarded
        tracker.onBookOpened("doc_short", "rw_short", initialProgress = 0.10f, pageCount = 200)
        clockMs += 45_000L
        tracker.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 45_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        assertNull(tracker.closeSession())

        // 4. 2 pages forward then 2 pages back (0% net progress) over 3+ minutes -> discarded
        tracker.onBookOpened("doc_zero_net", "rw_zero", initialProgress = 0.10f, pageCount = 200)
        clockMs += 50_000L
        tracker.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 50_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 50_000L
        tracker.onPageTurn(0.11f, pageDelta = -1)
        clockMs += 50_000L
        tracker.onPageTurn(0.10f, pageDelta = -1)
        assertNull(tracker.closeSession())

        // 5. pageDelta == 0 is a no-op (does not credit time or increment turns)
        tracker.onBookOpened("doc_noop", "rw_noop", initialProgress = 0.10f, pageCount = 200)
        clockMs += 150_000L
        assertNull(tracker.onPageTurn(0.10f, pageDelta = 0, isJump = false))
        assertNull(tracker.closeSession())

        // 6. Large jump right after opening (TOC jump 0% -> 50%) re-anchors startProgress to 50%
        tracker.onBookOpened("doc_jump_open", "rw_jump_open", initialProgress = 0.0f, pageCount = 200)
        clockMs += 5_000L
        assertNull(tracker.onPageTurn(0.50f, pageDelta = 100, isJump = true))
        clockMs += 70_000L
        tracker.onPageTurn(0.525f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.55f, pageDelta = 1)
        val reanchored = tracker.closeSession()
        assertNotNull(reanchored)
        assertEquals(140, reanchored!!.durationSeconds)
        assertEquals(0.50f, reanchored.startProgress, 0.0001f)
        assertEquals(0.55f, reanchored.endProgress, 0.0001f)

        // 7. Large jump mid-session after valid reading splits & emits prior session (capped 90s/turn, no tail), discards short post-jump stub
        tracker.onBookOpened("doc_jump_mid", "rw_jump_mid", initialProgress = 0.20f, pageCount = 200)
        clockMs += 150_000L
        tracker.onPageTurn(0.225f, pageDelta = 1)
        clockMs += 150_000L
        tracker.onPageTurn(0.25f, pageDelta = 1)
        clockMs += 10_000L
        val preJump = tracker.onPageTurn(0.75f, pageDelta = 100, isJump = true)
        assertNotNull(preJump)
        assertEquals(180, preJump!!.durationSeconds)
        assertEquals(0.20f, preJump.startProgress, 0.0001f)
        assertEquals(0.25f, preJump.endProgress, 0.0001f)
        // Short stub at 75% is discarded
        clockMs += 30_000L
        tracker.onPageTurn(0.76f, pageDelta = 1)
        assertNull(tracker.closeSession())

        // 8. Small backward flip (1 page back) does NOT split session
        tracker.onBookOpened("doc_backflip", "rw_back", initialProgress = 0.30f, pageCount = 200)
        clockMs += 50_000L
        tracker.onPageTurn(0.32f, pageDelta = 1)
        clockMs += 50_000L
        assertNull(tracker.onPageTurn(0.30f, pageDelta = -1)) // no split
        clockMs += 50_000L
        tracker.onPageTurn(0.32f, pageDelta = 1)
        clockMs += 50_000L
        tracker.onPageTurn(0.34f, pageDelta = 1)
        val afterBackflip = tracker.closeSession()
        assertNotNull(afterBackflip)
        assertEquals(200, afterBackflip!!.durationSeconds)
        assertEquals(0.30f, afterBackflip.startProgress, 0.0001f)
        assertEquals(0.34f, afterBackflip.endProgress, 0.0001f)

        // 9. Tiny book (15 pages, 1 page = 6.7% > 5%) does NOT falsely split as a jump (with pageDelta=1 or pageDelta=null)
        tracker.onBookOpened("doc_tiny", "rw_tiny", initialProgress = 0.0f, pageCount = 15)
        clockMs += 70_000L
        assertNull(tracker.onPageTurn(1f / 15f, pageDelta = 1, isJump = false))
        clockMs += 70_000L
        assertNull(tracker.onPageTurn(2f / 15f, pageDelta = null, isJump = false))
        val tinyCompleted = tracker.closeSession()
        assertNotNull(tinyCompleted)
        assertEquals(140, tinyCompleted!!.durationSeconds)
        assertEquals(0.0f, tinyCompleted.startProgress, 0.0001f)
        assertEquals(2f / 15f, tinyCompleted.endProgress, 0.0001f)

        // 10. Checkpoint save/restore preserves validPageTurns, and legacy checkpoint without validPageTurns deserializes cleanly
        val prefs = InMemoryAppPreferences()
        val cpTracker1 = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        cpTracker1.onBookOpened("doc_cp", "rw_cp", initialProgress = 0.10f, pageCount = 200)
        clockMs += 70_000L
        cpTracker1.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 70_000L
        cpTracker1.onPageTurn(0.12f, pageDelta = 1)
        val cpJson = prefs.persistedBookSessionJson!!
        assertTrue(cpJson.contains("\"validPageTurns\":2"))

        val cpTracker2 = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        val recovered = cpTracker2.drainRestoredOrExpiredSession()
        assertNotNull(recovered)
        assertEquals(140, recovered!!.durationSeconds)

        // Legacy checkpoint JSON omitting validPageTurns deserializes cleanly (defaults validPageTurns=0) without throwing
        prefs.persistedBookSessionJson =
            """{"docId":"doc_legacy_cp","readwiseBookId":"rw_legacy_cp","pageCount":200,"sessionStartWallMs":${clockMs - 300_000L},"lastActiveWallMs":$clockMs,"startProgress":0.10,"currentProgress":0.20,"accumulatedActiveMs":180000,"isScreenInteractive":true,"lastInteractionMs":$clockMs}"""
        val legacyCpTracker = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        assertNull(legacyCpTracker.drainRestoredOrExpiredSession())
        assertNull(prefs.persistedBookSessionJson)
        assertEquals(4, emitted.size)
    }

    @Test
    fun readingSessionTracker_discardsTailIdleTimeBanksMidPagePausesAndRespectsOverlayVisibility() {
        var clockMs = 1_720_000_000_000L
        val tracker = ReadingSessionTracker(nowMs = { clockMs })

        // 1. Tail idle time after last page turn (2m screen-on before closing) is NOT credited to duration or endTimeIso
        val sessionStartMs = clockMs
        tracker.onBookOpened("doc_tail", "rw_tail", initialProgress = 0.10f, pageCount = 200)
        clockMs += 65_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 65_000L
        tracker.onPageTurn(0.14f, pageDelta = 1)
        val lastTurnMs = clockMs
        clockMs += 120_000L // idle on page 3 without turning
        val tailClosed = tracker.closeSession()
        assertNotNull(tailClosed)
        assertEquals(130, tailClosed!!.durationSeconds)
        assertEquals(IsoTimestamps.formatEpochMs(sessionStartMs), tailClosed.startTimeIso)
        assertEquals(IsoTimestamps.formatEpochMs(lastTurnMs), tailClosed.endTimeIso)

        // 2. Mid-page screen-off pause banks & commits on subsequent page turn (capped at 90s)
        tracker.onBookOpened("doc_bank", "rw_bank", initialProgress = 0.10f, pageCount = 200)
        clockMs += 20_000L
        tracker.onScreenInteractive(false)
        clockMs += 120_000L // 2m lock
        tracker.onScreenInteractive(true)
        clockMs += 20_000L
        tracker.onPageTurn(0.12f, pageDelta = 1) // 20s + 20s = 40s
        clockMs += 90_000L
        tracker.onPageTurn(0.14f, pageDelta = 1) // +90s = 130s
        val bankCommitted = tracker.closeSession()
        assertNotNull(bankCommitted)
        assertEquals(130, bankCommitted!!.durationSeconds)

        // 3. Banked mid-page time is discarded if closed without turning the page
        tracker.onBookOpened("doc_bank_discard", "rw_bank_discard", initialProgress = 0.10f, pageCount = 200)
        clockMs += 70_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.14f, pageDelta = 1)
        clockMs += 25_000L
        tracker.onScreenInteractive(false)
        clockMs += 120_000L
        tracker.onScreenInteractive(true)
        val bankDiscarded = tracker.closeSession()
        assertNotNull(bankDiscarded)
        assertEquals(140, bankDiscarded!!.durationSeconds)

        // 4. Overlay/sheet visibility pause excludes overlay time, preserves banked time, and caps single page at 90s
        tracker.onBookOpened("doc_overlay", "rw_overlay", initialProgress = 0.10f, pageCount = 200)
        clockMs += 30_000L
        assertNull(tracker.onPageVisibilityChanged(false))
        clockMs += 60_000L // 60s on overlay/TOC -> must NOT be counted
        assertNull(tracker.onPageVisibilityChanged(true))
        clockMs += 20_000L
        tracker.onPageTurn(0.12f, pageDelta = 1) // 30s + 20s = 50s
        // Second page has 40s + 10s overlay + 80s = 120s active -> capped at IDLE_CAP_MS = 90s
        clockMs += 40_000L
        assertNull(tracker.onPageVisibilityChanged(false))
        clockMs += 10_000L
        assertNull(tracker.onPageVisibilityChanged(true))
        clockMs += 80_000L
        tracker.onPageTurn(0.14f, pageDelta = 1) // +90s cap = 140s
        val overlaySession = tracker.closeSession()
        assertNotNull(overlaySession)
        assertEquals(140, overlaySession!!.durationSeconds)

        // 5. Overlay open > 10m splits cleanly on dismiss without crediting pre-overlay banked time
        tracker.onBookOpened("doc_overlay_split", "rw_overlay_split", initialProgress = 0.20f, pageCount = 200)
        clockMs += 70_000L
        tracker.onPageTurn(0.22f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.24f, pageDelta = 1)
        clockMs += 25_000L
        assertNull(tracker.onPageVisibilityChanged(false))
        clockMs += 11 * 60_000L
        val splitAfterOverlay = tracker.onPageVisibilityChanged(true)
        assertNotNull(splitAfterOverlay)
        assertEquals(140, splitAfterOverlay!!.durationSeconds)
        assertEquals(0.24f, splitAfterOverlay.endProgress, 0.001f)

        // 6. Checkpoint JSON persists pendingPageActiveMs and backward-compatibly restores legacy JSON
        val prefs = InMemoryAppPreferences()
        val cpTracker = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        cpTracker.onBookOpened("doc_cp_pending", "rw_cp_pending", initialProgress = 0.10f, pageCount = 200)
        clockMs += 35_000L
        cpTracker.onPageVisibilityChanged(false)
        assertTrue(prefs.persistedBookSessionJson!!.contains("\"pendingPageActiveMs\":35000"))
    }
}
