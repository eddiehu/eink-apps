package com.epod.eink.storage

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeKeyAndBoundedMemoryCacheTest {

    @Test
    fun `SafeKey preserves standard stems and hashes path traversal or oversized inputs`() {
        assertEquals("ep-123_ABC", SafeKey.toSafeFileStem("ep-123_ABC"))
        assertEquals("A", SafeKey.toSafeFileStem("A"))
        assertEquals("a".repeat(128), SafeKey.toSafeFileStem("a".repeat(128)))

        val traversalStem = SafeKey.toSafeFileStem("../../etc/passwd")
        assertTrue(traversalStem.startsWith("id_"))
        assertEquals(67, traversalStem.length)
        assertFalse(traversalStem.contains('/'))
        assertFalse(traversalStem.contains('.'))

        assertTrue(SafeKey.toSafeFileStem("").startsWith("id_"))
        assertTrue(SafeKey.toSafeFileStem("a".repeat(129)).startsWith("id_"))
        assertTrue(SafeKey.toSafeFileStem("https://example.com/cover.png").startsWith("id_"))
    }

    @Test
    fun `SafeKey confines child files and dirs inside parentDir and writes atomically`() {
        val tempDir = Files.createTempDirectory("safekey_test").toFile()
        try {
            val childFile = SafeKey.resolveChildFile(tempDir, "../evil/id", ".v2.png")
            assertEquals(tempDir.canonicalFile, childFile.canonicalFile.parentFile)
            assertTrue(childFile.name.endsWith(".v2.png"))

            val childDir = SafeKey.resolveChildDir(tempDir, "../evil/dir")
            assertEquals(tempDir.canonicalFile, childDir.canonicalFile.parentFile)

            assertThrows(IllegalArgumentException::class.java) {
                SafeKey.resolveChildFile(tempDir, "valid_id", "/../../escaped.png")
            }

            SafeKey.writeBytesAtomically(childFile, byteArrayOf(1, 2, 3))
            assertArrayEquals(byteArrayOf(1, 2, 3), childFile.readBytes())
            assertFalse(File(tempDir, "${childFile.name}.tmp").exists())

            val textFile = SafeKey.resolveChildFile(tempDir, "doc-1", ".html")
            SafeKey.writeTextAtomically(textFile, "<p>Hello E-Ink</p>")
            assertEquals("<p>Hello E-Ink</p>", textFile.readText())
            SafeKey.writeTextAtomically(textFile, "<p>Updated</p>")
            assertEquals("<p>Updated</p>", textFile.readText())

            val noSyncFile = SafeKey.resolveChildFile(tempDir, "doc-nosync", ".html")
            SafeKey.writeTextAtomically(noSyncFile, "<p>No fsync</p>", syncFd = false)
            assertEquals("<p>No fsync</p>", noSyncFile.readText())
            assertTrue(tempDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())

            // Single-char filename succeeds with unique temp prefix and leaves no .tmp remnants
            val shortFile = SafeKey.resolveChildFile(tempDir, "a")
            SafeKey.writeBytesAtomically(shortFile, byteArrayOf(7, 8, 9), syncFd = false)
            assertArrayEquals(byteArrayOf(7, 8, 9), shortFile.readBytes())
            assertTrue(tempDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())

            // Concurrent atomic writes to the same destination never fail or leave .tmp files
            val sharedTarget = SafeKey.resolveChildFile(tempDir, "shared-target", ".bin")
            val payloadA = ByteArray(1024) { 0x1A }
            val payloadB = ByteArray(1024) { 0x2B }
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val threads = (0 until 4).map { idx ->
                Thread {
                    val data = if (idx % 2 == 0) payloadA else payloadB
                    repeat(15) {
                        try {
                            SafeKey.writeBytesAtomically(sharedTarget, data, syncFd = false)
                        } catch (t: Throwable) {
                            errors.add(t)
                        }
                    }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            assertTrue("Unexpected concurrent write errors: $errors", errors.isEmpty())
            val finalBytes = sharedTarget.readBytes()
            assertTrue(finalBytes.contentEquals(payloadA) || finalBytes.contentEquals(payloadB))
            assertTrue(tempDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `BoundedMemoryCache enforces byte budget with access-order LRU eviction and key retention`() {
        val cache = BoundedMemoryCache<String, ByteArray>(maxBytes = 10) { it.size }

        cache.put("a", ByteArray(4))
        cache.put("b", ByteArray(4))
        assertEquals(8, cache.sizeBytes)

        // Touch "a" so "b" becomes least-recently-used
        assertEquals(4, cache.get("a")?.size)

        // Adding "c" (4 bytes) exceeds 10 -> evicts "b", keeps "a" and "c"
        cache.put("c", ByteArray(4))
        assertNull(cache.get("b"))
        assertEquals(4, cache.get("a")?.size)
        assertEquals(4, cache.get("c")?.size)
        assertEquals(8, cache.sizeBytes)

        // Oversized entry (> maxBytes) is ignored without evicting existing entries
        cache.put("huge", ByteArray(11))
        assertNull(cache.get("huge"))
        assertEquals(2, cache.entryCount)

        // Replacing an existing key updates byte accounting accurately
        cache.put("a", ByteArray(2))
        assertEquals(6, cache.sizeBytes)

        cache.retainKeys(setOf("c"))
        assertNull(cache.get("a"))
        assertEquals(4, cache.sizeBytes)

        cache.clear()
        assertEquals(0, cache.sizeBytes)
        assertEquals(0, cache.entryCount)
    }
}
