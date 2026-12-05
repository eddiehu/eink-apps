package com.epod.reader.ui

import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.SyncCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Serializes rapid favorite toggles across documents while preserving per-document optimistic
 * overrides until Room reflects each latest persisted toggle sequence.
 */
internal class FavoriteMutationQueue(
    private val scope: CoroutineScope,
    private val syncCoordinator: SyncCoordinator,
    private val documentDao: ReaderDocumentDao,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private data class FavoriteOverride(
        val docId: String,
        val tabSlot: TabSlot,
        val isFavorite: Boolean,
        val seq: Long,
        val writeCompleted: Boolean = false,
    )

    private data class PendingFavoriteWrite(
        val docId: String,
        val tabSlot: TabSlot,
        val isFavorite: Boolean,
        val seq: Long,
        val onDrainedMatch: (docId: String, latestDoc: ReaderDocumentEntity) -> Unit,
    )

    private val favoriteWriteLock = Any()
    private val pendingFavoriteOverrides = LinkedHashMap<String, FavoriteOverride>()
    @Volatile
    private var overrideSnapshot: Map<String, FavoriteOverride> = emptyMap()
    private val pendingFavoriteWrites = LinkedHashMap<String, PendingFavoriteWrite>()
    private var nextFavoriteSeq: Long = 0L
    private var favoritePersistJob: Job? = null
    private var inFlightTabSlot: TabSlot? = null
    private var inFlightDocId: String? = null

    fun enqueueToggle(
        doc: ReaderDocumentEntity,
        onDrainedMatch: (docId: String, latestDoc: ReaderDocumentEntity) -> Unit,
    ): Boolean {
        val tabSlot = doc.resolvedTabSlot
        return synchronized(favoriteWriteLock) {
            val currentFavorite = pendingFavoriteOverrides[doc.id]?.isFavorite ?: doc.isFavorite
            val nextFavorite = !currentFavorite
            val seq = ++nextFavoriteSeq
            pendingFavoriteOverrides[doc.id] = FavoriteOverride(
                docId = doc.id,
                tabSlot = tabSlot,
                isFavorite = nextFavorite,
                seq = seq,
            )
            overrideSnapshot = HashMap(pendingFavoriteOverrides)
            pendingFavoriteWrites[doc.id] = PendingFavoriteWrite(
                docId = doc.id,
                tabSlot = tabSlot,
                isFavorite = nextFavorite,
                seq = seq,
                onDrainedMatch = onDrainedMatch,
            )
            if (favoritePersistJob?.isActive != true) {
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    drainPendingWrites()
                }
                favoritePersistJob = job
                job.start()
            }
            nextFavorite
        }
    }

    fun applyOverrideIfActive(resolved: ReaderDocumentEntity): ReaderDocumentEntity {
        val favOverride = overrideSnapshot[resolved.id] ?: return resolved
        val isCompletedAndMatched = synchronized(favoriteWriteLock) {
            val cur = pendingFavoriteOverrides[resolved.id]
            if (cur === favOverride && cur.writeCompleted && resolved.isFavorite == cur.isFavorite) {
                pendingFavoriteOverrides.remove(resolved.id)
                overrideSnapshot = HashMap(pendingFavoriteOverrides)
                true
            } else {
                false
            }
        }
        if (isCompletedAndMatched) return resolved
        return if (favOverride.writeCompleted && resolved.isFavorite == favOverride.isFavorite) {
            resolved
        } else {
            resolved.copy(isFavorite = favOverride.isFavorite)
        }
    }

    fun applyOverrides(docs: List<ReaderDocumentEntity>): List<ReaderDocumentEntity> {
        if (overrideSnapshot.isEmpty() || docs.isEmpty()) return docs
        var mutated = false
        val updated = ArrayList<ReaderDocumentEntity>(docs.size)
        for (doc in docs) {
            val resolved = applyOverrideIfActive(doc)
            if (resolved !== doc) {
                mutated = true
            }
            updated.add(resolved)
        }
        return if (mutated) updated else docs
    }

    fun cancelForTab(tab: TabSlot) {
        synchronized(favoriteWriteLock) {
            pendingFavoriteWrites.entries.removeAll { it.value.tabSlot == tab }
            val removedOverrides = pendingFavoriteOverrides.entries.removeAll { it.value.tabSlot == tab }
            if (removedOverrides) {
                overrideSnapshot = HashMap(pendingFavoriteOverrides)
            }
            if (inFlightTabSlot == tab) {
                favoritePersistJob?.cancel()
                favoritePersistJob = null
                inFlightTabSlot = null
                inFlightDocId = null
                if (pendingFavoriteWrites.isNotEmpty()) {
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        drainPendingWrites()
                    }
                    favoritePersistJob = job
                    job.start()
                }
            }
        }
    }

    fun cancelAndClear() {
        synchronized(favoriteWriteLock) {
            favoritePersistJob?.cancel()
            favoritePersistJob = null
            inFlightTabSlot = null
            inFlightDocId = null
            pendingFavoriteWrites.clear()
            pendingFavoriteOverrides.clear()
            overrideSnapshot = emptyMap()
        }
    }

    private suspend fun drainPendingWrites() {
        val myJob = currentCoroutineContext()[Job]
        try {
            while (true) {
                val next = synchronized(favoriteWriteLock) {
                    if (favoritePersistJob !== myJob) return@synchronized null
                    val entry = pendingFavoriteWrites.entries.firstOrNull()
                    if (entry == null) {
                        favoritePersistJob = null
                        inFlightTabSlot = null
                        inFlightDocId = null
                        null
                    } else {
                        val key = entry.key
                        val pending = entry.value
                        pendingFavoriteWrites.remove(key)
                        inFlightTabSlot = pending.tabSlot
                        inFlightDocId = pending.docId
                        pending
                    }
                } ?: return
                val docId = next.docId
                val isFavorite = next.isFavorite
                val seq = next.seq
                syncCoordinator.setDocumentFavorite(docId, isFavorite)
                val latestDoc = withContext(ioDispatcher) { documentDao.getById(docId) }
                val clearedOrReady = synchronized(favoriteWriteLock) {
                    if (favoritePersistJob !== myJob) return@synchronized false
                    val hasQueuedForDoc = docId in pendingFavoriteWrites
                    val curOverride = pendingFavoriteOverrides[docId]
                    if (!hasQueuedForDoc && curOverride != null && curOverride.seq == seq) {
                        if (latestDoc == null || latestDoc.isFavorite == isFavorite) {
                            pendingFavoriteOverrides.remove(docId)
                            overrideSnapshot = HashMap(pendingFavoriteOverrides)
                            latestDoc != null
                        } else {
                            pendingFavoriteOverrides[docId] = curOverride.copy(writeCompleted = true)
                            overrideSnapshot = HashMap(pendingFavoriteOverrides)
                            false
                        }
                    } else {
                        false
                    }
                }
                if (clearedOrReady && latestDoc != null) {
                    next.onDrainedMatch(docId, latestDoc)
                }
            }
        } catch (err: CancellationException) {
            throw err
        } finally {
            synchronized(favoriteWriteLock) {
                if (favoritePersistJob === myJob) {
                    favoritePersistJob = null
                    inFlightTabSlot = null
                    inFlightDocId = null
                }
            }
        }
    }
}
