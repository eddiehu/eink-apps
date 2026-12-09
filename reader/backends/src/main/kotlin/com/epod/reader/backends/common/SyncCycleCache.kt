package com.epod.reader.backends.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Deduplicates concurrent and sequential per-cycle fetches keyed by [K],
 * bounding cached entries and safely completing waiters on cancellation or failure.
 */
internal class SyncCycleCache<K : Any, V : Any>(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val sameScope: (existingKey: K, newKey: K) -> Boolean = { _, _ -> false },
) {
    init {
        require(maxEntries > 0) { "maxEntries must be > 0" }
    }

    private data class InFlightEntry<V>(
        val metadata: Any?,
        val deferred: CompletableDeferred<V>,
    )

    private val mutex = Mutex()
    private val cache = LinkedHashMap<K, V>()
    private val inFlight = HashMap<K, InFlightEntry<V>>()

    suspend fun getOrFetch(
        key: K,
        isValueCompatible: (V) -> Boolean = { true },
        inFlightMetadata: Any? = null,
        isInFlightCompatible: (Any?) -> Boolean = { true },
        fetch: suspend () -> V,
    ): V {
        while (true) {
            var reusableWaiter: CompletableDeferred<V>? = null
            var incompatibleWaiter: CompletableDeferred<V>? = null
            var ownerEntry: InFlightEntry<V>? = null

            val cachedHit = mutex.withLock {
                val cached = cache[key]
                if (cached != null && isValueCompatible(cached)) {
                    return@withLock cached
                }
                val existing = inFlight[key]
                if (existing != null) {
                    if (isInFlightCompatible(existing.metadata)) {
                        reusableWaiter = existing.deferred
                    } else {
                        incompatibleWaiter = existing.deferred
                    }
                    null
                } else {
                    evictOlderSameScopeLocked(key)
                    val created = InFlightEntry(
                        metadata = inFlightMetadata,
                        deferred = CompletableDeferred<V>(),
                    )
                    inFlight[key] = created
                    ownerEntry = created
                    null
                }
            }
            if (cachedHit != null) return cachedHit

            val toReuse = reusableWaiter
            if (toReuse != null) {
                try {
                    return toReuse.await()
                } catch (err: Throwable) {
                    if (err is CancellationException) {
                        currentCoroutineContext().ensureActive()
                        continue
                    }
                    throw err
                }
            }

            val toAwaitBeforeRetry = incompatibleWaiter
            if (toAwaitBeforeRetry != null) {
                try {
                    toAwaitBeforeRetry.await()
                } catch (_: Throwable) {
                    currentCoroutineContext().ensureActive()
                }
                continue
            }

            val entry = ownerEntry!!
            var fetched: V? = null
            var failure: Throwable? = null
            try {
                val result = fetch()
                fetched = result
                return result
            } catch (err: Throwable) {
                failure = err
                throw err
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        val result = fetched
                        if (result != null) {
                            evictOlderSameScopeLocked(key)
                            if (key !in cache && cache.size >= maxEntries) {
                                val oldestKey = cache.keys.firstOrNull()
                                if (oldestKey != null) cache.remove(oldestKey)
                            }
                            cache[key] = result
                        }
                        if (inFlight[key] === entry) {
                            inFlight.remove(key)
                        }
                    }
                    val result = fetched
                    if (result != null) {
                        entry.deferred.complete(result)
                    } else {
                        entry.deferred.completeExceptionally(
                            failure ?: CancellationException("Sync cycle fetch cancelled"),
                        )
                    }
                }
            }
        }
    }

    private fun evictOlderSameScopeLocked(newKey: K) {
        val iter = cache.keys.iterator()
        while (iter.hasNext()) {
            val existing = iter.next()
            if (existing != newKey && sameScope(existing, newKey)) {
                iter.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 8
    }
}
