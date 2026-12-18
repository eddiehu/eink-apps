package com.epod.camera.data

import com.epod.camera.model.QueuedShotMeta
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureQueueStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sampleMeta(id: String, width: Int = 4, height: Int = 4, ts: Long = 1000L, retry: Int = 0) =
        QueuedShotMeta(
            id = id,
            stockId = "gold200",
            grainLevel = "normal",
            width = width,
            height = height,
            i420Bytes = CaptureQueueStore.expectedI420Bytes(width, height),
            tonemapLogApplied = true,
            iso = 100,
            exposureNs = 10_000_000L,
            rotationDeg = 90,
            timestampMs = ts,
            wbMode = "auto",
            retryCount = retry,
        )

    private fun stridedYuv(width: Int, height: Int): Triple<YuvPlaneInput, YuvPlaneInput, YuvPlaneInput> {
        // Y plane with 2 bytes row padding
        val yStride = width + 2
        val yBuf = ByteBuffer.allocate(yStride * height)
        for (r in 0 until height) {
            for (c in 0 until width) yBuf.put(r * yStride + c, (r * 10 + c).toByte())
            yBuf.put(r * yStride + width, 0x7F.toByte())
        }
        // U & V planes with pixelStride = 2 (semi-planar) + row padding
        val cw = width / 2
        val ch = height / 2
        val cStride = cw * 2 + 2
        val uBuf = ByteBuffer.allocate(cStride * ch)
        val vBuf = ByteBuffer.allocate(cStride * ch)
        for (r in 0 until ch) {
            for (c in 0 until cw) {
                uBuf.put(r * cStride + c * 2, (100 + r * 4 + c).toByte())
                vBuf.put(r * cStride + c * 2, (200 + r * 4 + c).toByte())
            }
        }
        return Triple(
            YuvPlaneInput(yBuf, yStride, 1),
            YuvPlaneInput(uBuf, cStride, 2),
            YuvPlaneInput(vBuf, cStride, 2),
        )
    }

    @Test
    fun `enqueueYuv strips row and pixel strides and writes thumb and json`() {
        val dir = File(tmp.root, "queue")
        val store = CaptureQueueStore(dir, availableBytesProvider = { 128L * 1024 * 1024 })
        val (y, u, v) = stridedYuv(4, 4)
        val thumb = byteArrayOf(1, 2, 3, 4)

        val committed = store.enqueueYuv(sampleMeta("shot-1"), y, u, v, thumbPngBytes = thumb)
        assertEquals(24L, committed.i420Bytes)
        assertEquals(1, store.pendingCount)
        assertTrue(store.metaFileFor("shot-1").isFile)
        assertTrue(store.i420FileFor("shot-1").isFile)
        assertTrue(store.thumbFileFor("shot-1").isFile)
        assertArrayEquals(thumb, store.thumbFileFor("shot-1").readBytes())

        val i420 = store.i420FileFor("shot-1").readBytes()
        assertEquals(24, i420.size)
        // Verify Y plane row 1 col 2 == 12
        assertEquals(12, i420[1 * 4 + 2].toInt() and 0xFF)
        // Verify U plane (0,1) == 101
        assertEquals(101, i420[16 + 1].toInt() and 0xFF)
        // Verify V plane (1,0) == 204
        assertEquals(204, i420[20 + 2].toInt() and 0xFF)
    }

    @Test(expected = InsufficientStorageException::class)
    fun `enqueueYuv rejects capture when free space below 32 MB`() {
        val dir = File(tmp.root, "queue")
        val store = CaptureQueueStore(dir, availableBytesProvider = { 10L * 1024 * 1024 })
        val (y, u, v) = stridedYuv(4, 4)
        store.enqueueYuv(sampleMeta("shot-low"), y, u, v)
    }

    @Test
    fun `deleteShot removes json, i420, and thumb`() {
        val dir = File(tmp.root, "queue")
        val store = CaptureQueueStore(dir, availableBytesProvider = { 128L * 1024 * 1024 })
        val (y, u, v) = stridedYuv(4, 4)
        store.enqueueYuv(sampleMeta("shot-del"), y, u, v, thumbPngBytes = byteArrayOf(9))
        store.deleteShot("shot-del")
        assertFalse(store.metaFileFor("shot-del").exists())
        assertFalse(store.i420FileFor("shot-del").exists())
        assertFalse(store.thumbFileFor("shot-del").exists())
        assertEquals(0, store.pendingCount)
    }

    @Test
    fun `recoverAndRefresh prunes tmp, orphans, malformed json, corrupt i420, and poison pills`() {
        val dir = File(tmp.root, "queue").apply { mkdirs() }
        val store = CaptureQueueStore(dir, availableBytesProvider = { 128L * 1024 * 1024 })
        val (y, u, v) = stridedYuv(4, 4)
        store.enqueueYuv(sampleMeta("good", ts = 2000L), y, u, v)
        store.enqueueYuv(sampleMeta("corrupt", ts = 1000L), y, u, v)
        store.enqueueYuv(sampleMeta("poison", ts = 1500L, retry = 3), y, u, v)

        // Corrupt i420 length
        store.i420FileFor("corrupt").writeBytes(byteArrayOf(1, 2, 3))
        // Leftover tmp, orphan i420, orphan thumb, malformed json
        File(dir, "leftover.i420.tmp").writeBytes(byteArrayOf(0))
        File(dir, "orphan.i420").writeBytes(byteArrayOf(0))
        File(dir, "orphan.thumb.png").writeBytes(byteArrayOf(0))
        File(dir, "broken.json").writeText("{not valid json")

        val recovered = store.recoverAndRefresh()
        assertEquals(listOf("good"), recovered.map { it.id })
        assertFalse(File(dir, "leftover.i420.tmp").exists())
        assertFalse(File(dir, "orphan.i420").exists())
        assertFalse(File(dir, "orphan.thumb.png").exists())
        assertFalse(File(dir, "broken.json").exists())
        assertFalse(store.metaFileFor("corrupt").exists())
        assertFalse(store.i420FileFor("corrupt").exists())
        assertFalse(store.metaFileFor("poison").exists())
    }

    @Test
    fun `recordTransientFailure drops shot on 3rd failure`() {
        val dir = File(tmp.root, "queue")
        val store = CaptureQueueStore(dir, availableBytesProvider = { 128L * 1024 * 1024 })
        val (y, u, v) = stridedYuv(4, 4)
        store.enqueueYuv(sampleMeta("retry-me"), y, u, v)

        assertTrue(store.recordTransientFailure("retry-me"))
        assertEquals(1, store.getMeta("retry-me")?.retryCount)
        assertTrue(store.recordTransientFailure("retry-me"))
        assertEquals(2, store.getMeta("retry-me")?.retryCount)
        assertFalse(store.recordTransientFailure("retry-me"))
        assertEquals(0, store.pendingCount)
        assertFalse(store.metaFileFor("retry-me").exists())
    }
}
