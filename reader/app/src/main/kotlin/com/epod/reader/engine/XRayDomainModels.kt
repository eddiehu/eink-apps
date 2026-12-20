package com.epod.reader.engine

import java.util.Locale

enum class XRayEntityCategory(val displayLabel: String) {
    CHARACTER("People"),
    CONCEPT("Lore"),
    PLACE("Places");

    companion object {
        fun fromWireOrNull(raw: String?): XRayEntityCategory? = when (raw?.trim()?.uppercase(Locale.US)) {
            "CHARACTER", "PERSON", "PEOPLE" -> CHARACTER
            "CONCEPT", "LORE", "FACTION", "ARTIFACT", "TERM" -> CONCEPT
            "PLACE", "LOCATION", "PLACES" -> PLACE
            else -> null
        }

        fun fromStorageOrDefault(raw: String?): XRayEntityCategory =
            fromWireOrNull(raw) ?: CONCEPT
    }
}

enum class XRayBookIndexStatus {
    NOT_INDEXED,
    QUEUED,
    INDEXING,
    PAUSED,
    READY,
    FAILED,
    STALE;

    val isActiveOrPending: Boolean
        get() = this == QUEUED || this == INDEXING

    companion object {
        fun fromStorage(raw: String?): XRayBookIndexStatus =
            entries.firstOrNull { it.name == raw } ?: NOT_INDEXED
    }
}

data class XRayBlockChunk(
    val blockIndex: Int,
    val title: String,
    val startDocBlockIndex: Int,
    val endDocBlockIndexExclusive: Int,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val wordCount: Int,
    val text: String,
    val actIndex: Int = 0,
)

data class XRayIndexingEstimate(
    val blockCount: Int,
    val totalWords: Int,
    val estimatedInputTokens: Int,
    val estimatedOutputTokens: Int,
    val estimatedTotalTokens: Int,
    val estimatedApiCalls: Int,
)

data class XRayChunkedBook(
    val docId: String,
    val contentHash: String,
    val chunks: List<XRayBlockChunk>,
    val estimate: XRayIndexingEstimate,
)

data class XRayBlockSummary(
    val blockIndex: Int,
    val title: String,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val blockSummary: String?,
    val storySoFar: String?,
    val actIndex: Int = 0,
)

data class XRayEntityTimelineEntry(
    val blockIndex: Int,
    val blockTitle: String,
    val bioSnapshot: String,
    val eventInBlock: String,
)

data class XRayEntityCard(
    val entityId: String,
    val category: XRayEntityCategory,
    val canonicalName: String,
    val aliases: List<String>,
    val firstBlockIndex: Int,
    val latestBio: String,
    val timeline: List<XRayEntityTimelineEntry>,
    val lastSeenBlockIndex: Int,
)

data class XRayMentionExcerpt(
    val blockIndex: Int,
    val globalCharOffset: Int,
    val chapterTitle: String?,
    val snippet: String,
    val matchStartInSnippet: Int,
    val matchEndInSnippet: Int,
)

data class XRaySessionRecapRange(
    val sessionId: Long,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val startCharOffset: Int?,
    val endCharOffset: Int?,
    val startBlockIndex: Int,
    val endBlockIndexExclusive: Int,
)

data class XRayRecapSnapshot(
    val docId: String,
    val status: XRayBookIndexStatus,
    val totalBlocks: Int,
    val completedBlocks: Int,
    val cutoffBlockExclusive: Int,
    val effectiveCutoff: Int,
    val currentChapterTitle: String?,
    val lastCompletedBlockTitle: String?,
    val isStale: Boolean,
    val lastSession: XRaySessionRecapRange?,
    val lastSessionSummaries: List<XRayBlockSummary>,
    val recentBlocks: List<XRayBlockSummary>,
    val storySoFar: String?,
    val lastError: String? = null,
    val currentChapterStartCharOffset: Int? = null,
    val leftPageStartCharOffset: Int = 0,
    val targetBlocks: Int? = null,
) {
    val isFullBookIndexed: Boolean
        get() = totalBlocks > 0 && completedBlocks >= totalBlocks

    val isPartiallyIndexed: Boolean
        get() = totalBlocks > 0 && completedBlocks < totalBlocks
}

/** Lightweight persistence-agnostic inputs for [XRayLocalSearch]. */
data class XRayBookStateRecord(
    val docId: String,
    val contentHash: String,
    val status: XRayBookIndexStatus,
    val totalBlocks: Int,
    val completedBlocks: Int,
    val lastError: String? = null,
    val targetBlocks: Int? = null,
)

data class XRayEntityRecord(
    val entityId: String,
    val category: XRayEntityCategory,
    val canonicalName: String,
    val firstBlockIndex: Int,
)

data class XRayEntityAliasRecord(
    val entityId: String,
    val alias: String,
    val firstBlockIndex: Int,
)

data class XRayEntityDeltaRecord(
    val entityId: String,
    val blockIndex: Int,
    val bioSnapshot: String,
    val eventInBlock: String,
)

data class XRayAliasMergeRecord(
    val sourceEntityId: String,
    val targetEntityId: String,
    val revealedAtBlock: Int,
)

data class XRayReadingSessionRecord(
    val sessionId: Long,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val startCharOffset: Int? = null,
    val endCharOffset: Int? = null,
)
