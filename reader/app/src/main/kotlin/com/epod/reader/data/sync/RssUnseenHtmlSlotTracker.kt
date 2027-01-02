package com.epod.reader.data.sync

import java.util.PriorityQueue
import com.epod.reader.data.db.RssFeedBackfillRow

internal class RssUnseenHtmlSlotTracker(
    private val maxHtmlDocs: Int,
    initialRows: List<RssFeedBackfillRow>,
) {
    data class SlotKey(
        val isFullTextFetched: Boolean,
        val feedPublishedAtMs: Long,
        val id: String,
    )

    data class AdmitOutcome(
        val admitted: Boolean,
        val displacedTentativeId: String? = null,
    )

    private val activeSlots = HashMap<String, SlotKey>(maxOf(maxHtmlDocs, 16))
    private val worstFirstQueue = PriorityQueue<SlotKey>(
        maxOf(maxHtmlDocs, 16),
        Comparator { a, b ->
            // Reversed order of RSS_UNSEEN_ORDER_COMPARATOR so worst (lowest-priority) is polled first
            val ftCmp = a.isFullTextFetched.compareTo(b.isFullTextFetched)
            if (ftCmp != 0) return@Comparator ftCmp
            val tsCmp = b.feedPublishedAtMs.compareTo(a.feedPublishedAtMs)
            if (tsCmp != 0) return@Comparator tsCmp
            b.id.compareTo(a.id)
        },
    )

    init {
        for (row in initialRows) {
            val key = SlotKey(
                isFullTextFetched = row.isFullTextFetched,
                feedPublishedAtMs = row.feedPublishedAtMs,
                id = row.id,
            )
            if (activeSlots.size < maxHtmlDocs) {
                activeSlots[row.id] = key
                worstFirstQueue.add(key)
            }
        }
    }

    fun markRemovedFromUnseen(id: String) {
        activeSlots.remove(id)
    }

    fun tryAdmit(
        candidate: SlotKey,
        isTentativeStreamed: (String) -> Boolean,
    ): AdmitOutcome {
        if (maxHtmlDocs <= 0) return AdmitOutcome(admitted = false)
        while (worstFirstQueue.isNotEmpty() && activeSlots[worstFirstQueue.peek()!!.id] !== worstFirstQueue.peek()) {
            worstFirstQueue.poll()
        }
        val existing = activeSlots[candidate.id]
        if (existing != null) {
            if (compareForward(candidate, existing) < 0) {
                activeSlots[candidate.id] = candidate
                worstFirstQueue.add(candidate)
            }
            return AdmitOutcome(admitted = true)
        }
        if (activeSlots.size < maxHtmlDocs) {
            activeSlots[candidate.id] = candidate
            worstFirstQueue.add(candidate)
            return AdmitOutcome(admitted = true)
        }
        val worst = worstFirstQueue.peek() ?: return AdmitOutcome(admitted = false)
        if (compareForward(candidate, worst) >= 0) {
            return AdmitOutcome(admitted = false)
        }
        worstFirstQueue.poll()
        activeSlots.remove(worst.id)
        activeSlots[candidate.id] = candidate
        worstFirstQueue.add(candidate)
        return AdmitOutcome(
            admitted = true,
            displacedTentativeId = worst.id.takeIf(isTentativeStreamed),
        )
    }

    private fun compareForward(a: SlotKey, b: SlotKey): Int {
        val ftCmp = b.isFullTextFetched.compareTo(a.isFullTextFetched)
        if (ftCmp != 0) return ftCmp
        val tsCmp = a.feedPublishedAtMs.compareTo(b.feedPublishedAtMs)
        if (tsCmp != 0) return tsCmp
        return a.id.compareTo(b.id)
    }
}
