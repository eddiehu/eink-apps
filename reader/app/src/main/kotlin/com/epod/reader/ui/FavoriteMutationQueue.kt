package com.epod.reader.ui

import com.epod.reader.api.ReadwiseTags
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.SyncCoordinator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Serializes rapid favorite toggles for the active document while keeping an optimistic override
 * until Room reflects the latest persisted toggle sequence.
 */
internal class FavoriteMutationQueue(
    private val scope: CoroutineScope,
    private val syncCoordinator: SyncCoordinator,
    private val documentDao: ReaderDocumentDao,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private data class FavoriteOverride(
        val docId: String,
        val isFavorite: Boolean,
        val tagsJson: String,
        val seq: Long,
        val writeCompleted: Boolean = false,
    )

    @Volatile
    private var pendingFavoriteOverride: FavoriteOverride? = null
    private val favoriteWriteLock = Any()
    private val pendingFavoriteWrites = LinkedHashMap<String, Pair<Boolean, Long>>()
    private var nextFavoriteSeq: Long = 0L
    private var favoritePersistJob: Job? = null

    fun enqueueToggle(
        doc: ReaderDocumentEntity,
        onDrainedMatch: (docId: String, latestDoc: ReaderDocumentEntity) -> Unit,
    ): Pair<Boolean, String> {
        val nextFavorite = !doc.isFavorite
        val nextTagsJson = ReadwiseTags.encodeTagsJson(
            ReadwiseTags.withFavoriteTag(
                ReadwiseTags.decodeTagsJson(doc.tagsJson),
                nextFavorite,
            ),
        )
        synchronized(favoriteWriteLock) {
            val seq = ++nextFavoriteSeq
            pendingFavoriteOverride = FavoriteOverride(
                docId = doc.id,
                isFavorite = nextFavorite,
                tagsJson = nextTagsJson,
                seq = seq,
            )
            pendingFavoriteWrites[doc.id] = nextFavorite to seq
            if (favoritePersistJob?.isActive != true) {
                favoritePersistJob = scope.launch {
                    drainPendingWrites(onDrainedMatch)
                }
            }
        }
        return nextFavorite to nextTagsJson
    }

    fun applyOverrideIfActive(resolved: ReaderDocumentEntity): ReaderDocumentEntity {
        val favOverride = pendingFavoriteOverride ?: return resolved
        if (favOverride.docId != resolved.id) return resolved
        val isCompletedAndMatched = synchronized(favoriteWriteLock) {
            val cur = pendingFavoriteOverride
            if (cur === favOverride && cur.writeCompleted && resolved.isFavorite == cur.isFavorite) {
                pendingFavoriteOverride = null
                true
            } else {
                false
            }
        }
        if (isCompletedAndMatched) return resolved
        return if (favOverride.writeCompleted && resolved.isFavorite == favOverride.isFavorite) {
            resolved
        } else {
            resolved.copy(
                isFavorite = favOverride.isFavorite,
                tagsJson = if (resolved.isFavorite == favOverride.isFavorite) {
                    resolved.tagsJson
                } else {
                    favOverride.tagsJson
                },
            )
        }
    }

    fun cancelAndClear() {
        synchronized(favoriteWriteLock) {
            favoritePersistJob?.cancel()
            favoritePersistJob = null
            pendingFavoriteWrites.clear()
            pendingFavoriteOverride = null
        }
    }

    private suspend fun drainPendingWrites(
        onDrainedMatch: (docId: String, latestDoc: ReaderDocumentEntity) -> Unit,
    ) {
        while (true) {
            val next = synchronized(favoriteWriteLock) {
                val entry = pendingFavoriteWrites.entries.firstOrNull()
                if (entry == null) {
                    favoritePersistJob = null
                    null
                } else {
                    val key = entry.key
                    val value = entry.value
                    pendingFavoriteWrites.remove(key)
                    Triple(key, value.first, value.second)
                }
            } ?: return
            val (docId, isFavorite, seq) = next
            syncCoordinator.setDocumentFavorite(docId, isFavorite)
            val latestDoc = withContext(ioDispatcher) { documentDao.getById(docId) }
            val clearedOrReady = synchronized(favoriteWriteLock) {
                val hasQueuedForDoc = docId in pendingFavoriteWrites
                val curOverride = pendingFavoriteOverride
                if (!hasQueuedForDoc && curOverride != null && curOverride.docId == docId && curOverride.seq == seq) {
                    if (latestDoc != null && latestDoc.isFavorite == isFavorite) {
                        pendingFavoriteOverride = null
                        true
                    } else {
                        pendingFavoriteOverride = curOverride.copy(writeCompleted = true)
                        false
                    }
                } else {
                    false
                }
            }
            if (clearedOrReady && latestDoc != null) {
                onDrainedMatch(docId, latestDoc)
            }
        }
    }
}
