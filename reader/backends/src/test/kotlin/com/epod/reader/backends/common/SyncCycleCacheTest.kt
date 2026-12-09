package com.epod.reader.backends.common

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCycleCacheTest {

    private data class CachedSnapshot(
        val withRaw: Boolean,
        val payload: String,
    )

    @Test
    fun `coalesces concurrent identical fetches and caches compatible hits`() = runTest {
        val cache = SyncCycleCache<String, CachedSnapshot>(maxEntries = 4)
        val fetchCount = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()

        val first = async {
            cache.getOrFetch(
                key = "k1",
                isValueCompatible = { it.withRaw },
                inFlightMetadata = true,
                isInFlightCompatible = { it == true },
            ) {
                fetchCount.incrementAndGet()
                gate.await()
                CachedSnapshot(withRaw = true, payload = "ok")
            }
        }
        val second = async {
            cache.getOrFetch(
                key = "k1",
                isValueCompatible = { it.withRaw },
                inFlightMetadata = true,
                isInFlightCompatible = { it == true },
            ) {
                fetchCount.incrementAndGet()
                CachedSnapshot(withRaw = true, payload = "duplicate")
            }
        }
        testScheduler.advanceUntilIdle()
        gate.complete(Unit)

        val results = awaitAll(first, second)
        assertEquals(listOf("ok", "ok"), results.map { it.payload })
        assertEquals(1, fetchCount.get())

        val cached = cache.getOrFetch(key = "k1") {
            fetchCount.incrementAndGet()
            CachedSnapshot(withRaw = false, payload = "miss")
        }
        assertEquals("ok", cached.payload)
        assertEquals(1, fetchCount.get())
    }

    @Test
    fun `awaits incompatible in-flight fetch then upgrades cache and recovers from cancellation`() = runTest {
        val cache = SyncCycleCache<String, CachedSnapshot>(maxEntries = 2)
        val fetchCalls = AtomicInteger(0)
        val startedBasic = CompletableDeferred<Unit>()
        val finishBasic = CompletableDeferred<Unit>()

        val basicJob = async {
            cache.getOrFetch(
                key = "k1",
                isValueCompatible = { true },
                inFlightMetadata = false,
                isInFlightCompatible = { true },
            ) {
                fetchCalls.incrementAndGet()
                startedBasic.complete(Unit)
                finishBasic.await()
                CachedSnapshot(withRaw = false, payload = "basic")
            }
        }
        startedBasic.await()

        val upgradedJob = async {
            cache.getOrFetch(
                key = "k1",
                isValueCompatible = { it.withRaw },
                inFlightMetadata = true,
                isInFlightCompatible = { it == true },
            ) {
                fetchCalls.incrementAndGet()
                CachedSnapshot(withRaw = true, payload = "upgraded")
            }
        }
        testScheduler.advanceUntilIdle()
        finishBasic.complete(Unit)

        assertEquals("basic", basicJob.await().payload)
        assertEquals("upgraded", upgradedJob.await().payload)
        assertEquals(2, fetchCalls.get())

        // Owner cancellation notifies waiters cleanly and next fetch runs cleanly.
        val cancelGate = CompletableDeferred<Unit>()
        val cancelStarted = CompletableDeferred<Unit>()
        val doomedOwner = launch {
            cache.getOrFetch(key = "k2") {
                cancelStarted.complete(Unit)
                cancelGate.await()
                CachedSnapshot(withRaw = false, payload = "never")
            }
        }
        cancelStarted.await()
        val waiter = async {
            cache.getOrFetch(key = "k2") {
                CachedSnapshot(withRaw = true, payload = "recovered")
            }
        }
        testScheduler.advanceUntilIdle()
        doomedOwner.cancelAndJoin()
        assertEquals("recovered", waiter.await().payload)

        // Bound check: maxEntries=2 evicts oldest when inserting third key ("k3" keeps "k2","k3" and evicts "k1")
        cache.getOrFetch(key = "k3") { CachedSnapshot(false, "three") }
        val refetchedK1 = cache.getOrFetch(key = "k1") {
            fetchCalls.incrementAndGet()
            CachedSnapshot(true, "refetched-k1")
        }
        assertEquals("refetched-k1", refetchedK1.payload)
        assertTrue(fetchCalls.get() >= 3)
    }

    @Test
    fun `sameScope evicts older cycles for the same account while preserving other accounts`() = runTest {
        val cache = SyncCycleCache<Pair<String, String>, String>(
            maxEntries = 8,
            sameScope = { existing, incoming -> existing.first == incoming.first },
        )
        val fetches = AtomicInteger(0)

        assertEquals("a-c1", cache.getOrFetch("accA" to "cycle1") { fetches.incrementAndGet(); "a-c1" })
        assertEquals("b-c1", cache.getOrFetch("accB" to "cycle1") { fetches.incrementAndGet(); "b-c1" })
        // Starting cycle2 for accA must evict (accA, cycle1) without touching (accB, cycle1)
        assertEquals("a-c2", cache.getOrFetch("accA" to "cycle2") { fetches.incrementAndGet(); "a-c2" })
        assertEquals(3, fetches.get())

        // accB cycle1 is still cached
        assertEquals("b-c1", cache.getOrFetch("accB" to "cycle1") { fetches.incrementAndGet(); "b-c1-miss" })
        assertEquals(3, fetches.get())

        // accA cycle1 was evicted, so requesting it re-fetches
        assertEquals("a-c1-refetched", cache.getOrFetch("accA" to "cycle1") { fetches.incrementAndGet(); "a-c1-refetched" })
        assertEquals(4, fetches.get())
    }
}
