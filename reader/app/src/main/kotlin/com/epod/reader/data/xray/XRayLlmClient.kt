package com.epod.reader.data.xray

/**
 * Provider-agnostic LLM contract for Offline-First AI X-Ray indexing and on-demand online
 * spoiler-safe refinement/explanation.
 */
interface XRayLlmClient {
    suspend fun testConnection(
        apiKey: String,
        modelId: String,
        thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
    ): String

    suspend fun listModels(
        apiKey: String,
    ): List<XRayAvailableModel>

    suspend fun indexBlock(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        blockIndex: Int,
        totalBlocks: Int,
        blockTitle: String,
        blockText: String,
        priorBlockSummaries: List<String>,
        priorStorySoFar: String?,
        activeEntities: List<XRayLlmActiveEntitySeed>,
        deadlineEpochMs: Long? = null,
        compactEntityRoster: List<XRayLlmCompactEntitySeed> = emptyList(),
        includeStorySoFar: Boolean = true,
        knownEntityIds: Set<String> = emptySet(),
        thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
        priorStorySoFarThroughBlockIndex: Int? = null,
    ): XRayLlmBlockResult

    suspend fun refineRecap(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        priorStorySoFar: String?,
        excerptLabel: String,
        excerptText: String,
        thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
    ): String

    suspend fun explainFromExcerpts(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        term: String,
        priorExcerpts: List<String>,
        currentPageContext: String?,
        thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
    ): String
}
