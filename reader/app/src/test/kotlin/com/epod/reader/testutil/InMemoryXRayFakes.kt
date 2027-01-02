package com.epod.reader.testutil

import com.epod.reader.data.db.XRayAliasMergeRow
import com.epod.reader.data.xray.XRayApiKeyStore
import com.epod.reader.data.db.XRayBlockEntity
import com.epod.reader.data.xray.XRayAvailableModel
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.db.XRayEntityAliasRow
import com.epod.reader.data.db.XRayEntityDeltaRow
import com.epod.reader.data.db.XRayEntityRow
import com.epod.reader.data.xray.XRayIndexSchedulerPort
import com.epod.reader.data.xray.XRayLlmActiveEntitySeed
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmClient
import com.epod.reader.data.xray.XRayLlmCompactEntitySeed
import com.epod.reader.data.xray.XRayThinkingLevel
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

class InMemoryXRayApiKeyStore(initialKey: String? = null) : XRayApiKeyStore {
    @Volatile
    private var key: String? = initialKey?.trim()?.takeIf { it.isNotEmpty() }

    override fun getGeminiApiKey(): String? = key

    override fun setGeminiApiKey(apiKey: String?) {
        key = apiKey?.trim()?.takeIf { it.isNotEmpty() }
    }
}

class RecordingXRaySchedulerPort : XRayIndexSchedulerPort {
    data class ScheduleCall(val requiresUnmetered: Boolean, val requiresBatteryNotLow: Boolean)

    val scheduleCalls = ArrayList<ScheduleCall>()
    val cancelCalls = ArrayList<Boolean>()

    @Synchronized
    override fun schedule(requiresUnmetered: Boolean, requiresBatteryNotLow: Boolean) {
        scheduleCalls.add(ScheduleCall(requiresUnmetered, requiresBatteryNotLow))
    }

    @Synchronized
    override fun cancel(force: Boolean) {
        cancelCalls.add(force)
    }
}

class InMemoryXRayDao : XRayDao {
    private val lock = Any()
    private val bookStates = MutableStateFlow<Map<String, XRayBookStateEntity>>(emptyMap())
    private val blocks = LinkedHashMap<Pair<String, Int>, XRayBlockEntity>()
    private val entities = LinkedHashMap<Pair<String, String>, XRayEntityRow>()
    private val aliases = LinkedHashMap<Triple<String, String, String>, XRayEntityAliasRow>()
    private val deltas = LinkedHashMap<Triple<String, String, Int>, XRayEntityDeltaRow>()
    private val merges = LinkedHashMap<Triple<String, String, String>, XRayAliasMergeRow>()

    override fun observeBookState(docId: String): Flow<XRayBookStateEntity?> =
        bookStates.map { it[docId] }

    override fun observeAllBookStates(): Flow<List<XRayBookStateEntity>> =
        bookStates.map { map -> map.values.sortedByDescending { it.updatedAtMs } }

    override suspend fun getBookState(docId: String): XRayBookStateEntity? = synchronized(lock) {
        bookStates.value[docId]
    }

    override suspend fun getAllBookStates(): List<XRayBookStateEntity> = synchronized(lock) {
        bookStates.value.values.sortedByDescending { it.updatedAtMs }
    }

    override suspend fun getAllBookStateDocIds(): List<String> = synchronized(lock) {
        bookStates.value.keys.toList()
    }

    override suspend fun getPendingBookStates(): List<XRayBookStateEntity> = synchronized(lock) {
        bookStates.value.values
            .filter { it.status == "QUEUED" || it.status == "INDEXING" }
            .sortedWith(
                compareByDescending<XRayBookStateEntity> { it.requestedOnCellular }
                    .thenBy { it.updatedAtMs }
                    .thenBy { it.docId },
            )
    }

    override suspend fun hasAnyBookState(): Boolean = synchronized(lock) {
        bookStates.value.isNotEmpty()
    }

    override suspend fun insertBookStateIfAbsent(state: XRayBookStateEntity): Long = synchronized(lock) {
        if (bookStates.value.containsKey(state.docId)) return -1L
        bookStates.value = bookStates.value + (state.docId to state)
        1L
    }

    override suspend fun updateBookState(state: XRayBookStateEntity) = synchronized(lock) {
        if (bookStates.value.containsKey(state.docId)) {
            bookStates.value = bookStates.value + (state.docId to state)
        }
    }

    override suspend fun updateBookStatus(
        docId: String,
        status: String,
        lastError: String?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(status = status, lastError = lastError, updatedAtMs = updatedAtMs)
        )
    }

    override suspend fun updateBookQueueState(
        docId: String,
        status: String,
        modelId: String,
        requestedOnCellular: Boolean,
        targetBlocks: Int?,
        lastError: String?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(
                status = status,
                modelId = modelId,
                requestedOnCellular = requestedOnCellular,
                targetBlocks = targetBlocks,
                lastError = lastError,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    override suspend fun updateBookTargetBlocks(
        docId: String,
        targetBlocks: Int?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(
                targetBlocks = targetBlocks,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    override suspend fun updateBookProgress(
        docId: String,
        completedBlocks: Int,
        status: String,
        targetBlocks: Int?,
        lastError: String?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(
                completedBlocks = completedBlocks,
                status = status,
                targetBlocks = targetBlocks,
                lastError = lastError,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    override suspend fun getBlocks(docId: String): List<XRayBlockEntity> = synchronized(lock) {
        blocks.values.filter { it.docId == docId }.sortedBy { it.blockIndex }
    }

    override suspend fun getCompletedBlocksUpTo(docId: String, cutoffExclusive: Int): List<XRayBlockEntity> =
        synchronized(lock) {
            blocks.values
                .filter { it.docId == docId && it.blockIndex < cutoffExclusive && it.blockSummary != null }
                .sortedBy { it.blockIndex }
        }

    override suspend fun insertBlocks(blocks: List<XRayBlockEntity>) = synchronized(lock) {
        for (b in blocks) {
            this.blocks[b.docId to b.blockIndex] = b
        }
    }

    override suspend fun updateBlockSummary(
        docId: String,
        blockIndex: Int,
        blockSummary: String,
        storySoFar: String?,
    ) = synchronized(lock) {
        val key = docId to blockIndex
        val cur = blocks[key] ?: return
        blocks[key] = cur.copy(blockSummary = blockSummary, storySoFar = storySoFar)
    }

    override suspend fun getEntities(docId: String): List<XRayEntityRow> = synchronized(lock) {
        entities.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayEntityRow> { it.firstBlockIndex }.thenBy { it.entityId })
    }

    override suspend fun getEntitiesUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityRow> =
        getEntities(docId).filter { it.firstBlockIndex < cutoffExclusive }

    override suspend fun insertEntitiesIgnore(entities: List<XRayEntityRow>) = synchronized(lock) {
        for (e in entities) {
            this.entities.putIfAbsent(e.docId to e.entityId, e)
        }
    }

    override suspend fun getAliases(docId: String): List<XRayEntityAliasRow> = synchronized(lock) {
        aliases.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayEntityAliasRow> { it.firstBlockIndex }.thenBy { it.aliasLower })
    }

    override suspend fun getAliasesUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityAliasRow> =
        getAliases(docId).filter { it.firstBlockIndex < cutoffExclusive }

    override suspend fun insertAliasesIgnore(aliases: List<XRayEntityAliasRow>) = synchronized(lock) {
        for (a in aliases) {
            this.aliases.putIfAbsent(Triple(a.docId, a.entityId, a.aliasLower), a)
        }
    }

    override suspend fun getDeltas(docId: String): List<XRayEntityDeltaRow> = synchronized(lock) {
        deltas.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayEntityDeltaRow> { it.blockIndex }.thenBy { it.entityId })
    }

    override suspend fun getDeltasUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityDeltaRow> =
        getDeltas(docId).filter { it.blockIndex < cutoffExclusive }

    override suspend fun insertDeltas(deltas: List<XRayEntityDeltaRow>) = synchronized(lock) {
        for (d in deltas) {
            this.deltas[Triple(d.docId, d.entityId, d.blockIndex)] = d
        }
    }

    override suspend fun getAliasMerges(docId: String): List<XRayAliasMergeRow> = synchronized(lock) {
        merges.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayAliasMergeRow> { it.revealedAtBlock }.thenBy { it.sourceEntityId })
    }

    override suspend fun getAliasMergesUpTo(docId: String, cutoffExclusive: Int): List<XRayAliasMergeRow> =
        getAliasMerges(docId).filter { it.revealedAtBlock < cutoffExclusive }

    override suspend fun insertAliasMergesIgnore(merges: List<XRayAliasMergeRow>) = synchronized(lock) {
        for (m in merges) {
            this.merges.putIfAbsent(Triple(m.docId, m.sourceEntityId, m.targetEntityId), m)
        }
    }

    override suspend fun deleteAliasMergesForDoc(docId: String) = synchronized(lock) {
        merges.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteDeltasForDoc(docId: String) = synchronized(lock) {
        deltas.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteAliasesForDoc(docId: String) = synchronized(lock) {
        aliases.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteEntitiesForDoc(docId: String) = synchronized(lock) {
        entities.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteBlocksForDoc(docId: String) = synchronized(lock) {
        blocks.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteBookStateForDoc(docId: String) = synchronized(lock) {
        bookStates.value = bookStates.value - docId
    }

    override suspend fun clearAllAliasMerges() = synchronized(lock) {
        merges.clear()
    }

    override suspend fun clearAllDeltas() = synchronized(lock) {
        deltas.clear()
    }

    override suspend fun clearAllAliases() = synchronized(lock) {
        aliases.clear()
    }

    override suspend fun clearAllEntities() = synchronized(lock) {
        entities.clear()
    }

    override suspend fun clearAllBlocks() = synchronized(lock) {
        blocks.clear()
    }

    override suspend fun clearAllBookStates() = synchronized(lock) {
        bookStates.value = emptyMap()
    }

    override suspend fun getCompletedBlockCount(): Int = synchronized(lock) {
        blocks.values.count { it.blockSummary != null }
    }

    override suspend fun getTotalEntityCount(): Int = synchronized(lock) {
        entities.size
    }

    override suspend fun getEstimatedTextBytes(): Long = synchronized(lock) {
        val blockBytes = blocks.values.sumOf {
            it.title.toByteArray(StandardCharsets.UTF_8).size.toLong() +
                (it.blockSummary?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0).toLong() +
                (it.storySoFar?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0).toLong()
        }
        val entityBytes = entities.values.sumOf { it.canonicalName.toByteArray(StandardCharsets.UTF_8).size.toLong() }
        val aliasBytes = aliases.values.sumOf { it.alias.toByteArray(StandardCharsets.UTF_8).size.toLong() }
        val deltaBytes = deltas.values.sumOf {
            it.bioSnapshot.toByteArray(StandardCharsets.UTF_8).size.toLong() +
                it.eventInBlock.toByteArray(StandardCharsets.UTF_8).size.toLong()
        }
        blockBytes + entityBytes + aliasBytes + deltaBytes
    }
}


class FakeXRayLlmClient(
    var onTestConnection: suspend (apiKey: String, modelId: String) -> String = { _, modelId -> modelId },
    var onListModels: suspend (apiKey: String) -> List<XRayAvailableModel> = { emptyList() },
    var onIndexBlock: suspend (
        blockIndex: Int,
        blockTitle: String,
        blockText: String,
        priorSummaries: List<String>,
        priorStorySoFar: String?,
        activeEntities: List<XRayLlmActiveEntitySeed>,
    ) -> XRayLlmBlockResult = { blockIndex, blockTitle, _, _, _, _ ->
        XRayLlmBlockResult(
            blockSummary = "Summary of $blockTitle (#$blockIndex).",
            storySoFar = "Story through #$blockIndex.",
            entityDeltas = emptyList(),
            aliasMerges = emptyList(),
        )
    },
    var onRefineRecap: suspend (excerptLabel: String, excerptText: String) -> String = { label, _ ->
        "Refined recap for $label"
    },
    var onExplain: suspend (term: String, excerpts: List<String>) -> String = { term, _ ->
        "Explanation for $term"
    },
) : XRayLlmClient {
    val indexedBlockIndices = ArrayList<Int>()
    val observedPriorSummariesByBlock = LinkedHashMap<Int, List<String>>()
    val observedPriorStoryByBlock = LinkedHashMap<Int, String?>()
    val observedActiveSeedsByBlock = LinkedHashMap<Int, List<XRayLlmActiveEntitySeed>>()
    val observedCompactRosterByBlock = LinkedHashMap<Int, List<XRayLlmCompactEntitySeed>>()
    val observedIncludeStorySoFarByBlock = LinkedHashMap<Int, Boolean>()
    val observedPriorStoryThroughBlockByBlock = LinkedHashMap<Int, Int?>()
    val observedKnownEntityIdsByBlock = LinkedHashMap<Int, Set<String>>()
    val observedThinkingLevels = ArrayList<XRayThinkingLevel>()
    val observedApiKeys = ArrayList<String>()

    override suspend fun testConnection(
        apiKey: String,
        modelId: String,
        thinkingLevel: XRayThinkingLevel,
    ): String {
        observedThinkingLevels.add(thinkingLevel)
        return onTestConnection(apiKey, modelId)
    }

    override suspend fun listModels(apiKey: String): List<XRayAvailableModel> =
        onListModels(apiKey)

    override suspend fun indexBlock(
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
        deadlineEpochMs: Long?,
        compactEntityRoster: List<XRayLlmCompactEntitySeed>,
        includeStorySoFar: Boolean,
        knownEntityIds: Set<String>,
        thinkingLevel: XRayThinkingLevel,
        priorStorySoFarThroughBlockIndex: Int?,
    ): XRayLlmBlockResult {
        indexedBlockIndices.add(blockIndex)
        observedApiKeys.add(apiKey)
        observedPriorSummariesByBlock[blockIndex] = priorBlockSummaries
        observedPriorStoryByBlock[blockIndex] = priorStorySoFar
        observedActiveSeedsByBlock[blockIndex] = activeEntities
        observedCompactRosterByBlock[blockIndex] = compactEntityRoster
        observedIncludeStorySoFarByBlock[blockIndex] = includeStorySoFar
        observedPriorStoryThroughBlockByBlock[blockIndex] = priorStorySoFarThroughBlockIndex
        observedKnownEntityIdsByBlock[blockIndex] = knownEntityIds
        observedThinkingLevels.add(thinkingLevel)
        return onIndexBlock(blockIndex, blockTitle, blockText, priorBlockSummaries, priorStorySoFar, activeEntities)
    }

    override suspend fun refineRecap(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        priorStorySoFar: String?,
        excerptLabel: String,
        excerptText: String,
        thinkingLevel: XRayThinkingLevel,
    ): String {
        observedThinkingLevels.add(thinkingLevel)
        return onRefineRecap(excerptLabel, excerptText)
    }

    override suspend fun explainFromExcerpts(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        term: String,
        priorExcerpts: List<String>,
        currentPageContext: String?,
        thinkingLevel: XRayThinkingLevel,
    ): String {
        observedThinkingLevels.add(thinkingLevel)
        return onExplain(term, priorExcerpts)
    }
}
