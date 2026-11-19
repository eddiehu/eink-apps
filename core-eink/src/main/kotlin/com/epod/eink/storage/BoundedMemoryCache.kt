package com.epod.eink.storage

/**
 * Thread-safe, byte-bounded access-order LRU cache.
 */
class BoundedMemoryCache<K, V>(
    private val maxBytes: Int,
    private val sizeOf: (V) -> Int,
) {
    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var currentBytes = 0

    val sizeBytes: Int
        @Synchronized get() = currentBytes

    val entryCount: Int
        @Synchronized get() = map.size

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        val addedSize = sizeOf(value).coerceAtLeast(1)
        if (addedSize > maxBytes) return
        map.remove(key)?.let { prev ->
            currentBytes -= sizeOf(prev).coerceAtLeast(1)
        }
        map[key] = value
        currentBytes += addedSize
        val iter = map.entries.iterator()
        while (currentBytes > maxBytes && iter.hasNext()) {
            val evicted = iter.next()
            currentBytes -= sizeOf(evicted.value).coerceAtLeast(1)
            iter.remove()
        }
    }

    @Synchronized
    fun remove(key: K): V? {
        val removed = map.remove(key) ?: return null
        currentBytes -= sizeOf(removed).coerceAtLeast(1)
        return removed
    }

    @Synchronized
    fun retainIf(predicate: (K) -> Boolean) {
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (!predicate(entry.key)) {
                currentBytes -= sizeOf(entry.value).coerceAtLeast(1)
                iter.remove()
            }
        }
    }

    @Synchronized
    fun retainKeys(allowed: Set<K>) {
        retainIf { it in allowed }
    }

    @Synchronized
    fun clear() {
        map.clear()
        currentBytes = 0
    }
}
