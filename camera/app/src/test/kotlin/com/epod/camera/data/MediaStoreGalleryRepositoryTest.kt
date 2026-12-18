package com.epod.camera.data

import com.epod.camera.model.GalleryItem
import com.epod.camera.model.QueuedShotMeta
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaStoreGalleryRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class MockGateway(
        override val sdkInt: Int,
        private val legacyDir: File,
    ) : MediaStoreGateway {
        var existingRows: List<ExistingMediaRow> = emptyList()
        var developedRows: MutableList<GalleryItem.Developed> = mutableListOf()
        var failWrite = false
        var deleteResult: DeleteMediaResult = DeleteMediaResult.Deleted
        val insertedNames = mutableListOf<String>()
        val deletedUris = mutableListOf<String>()
        val markedNotPending = mutableListOf<String>()
        val scannedFiles = mutableListOf<File>()
        var observerRegistered = false

        override fun queryDeveloped(): List<GalleryItem.Developed> = developedRows.toList()
        override fun findByDisplayName(displayName: String): List<ExistingMediaRow> = existingRows
        override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String {
            insertedNames.add(displayName)
            return "content://media/$displayName"
        }
        override fun openOutputStream(uri: String): OutputStream {
            if (failWrite) throw IOException("disk full")
            return ByteArrayOutputStream()
        }
        override fun markNotPending(uri: String, sizeBytes: Long) {
            markedNotPending.add(uri)
        }
        override fun deleteByUri(uri: String): DeleteMediaResult {
            deletedUris.add(uri)
            return deleteResult
        }
        override fun legacyDcimFilmDir(): File = legacyDir
        override fun scanLegacyFile(file: File) {
            scannedFiles.add(file)
        }
        override fun registerObserver(onChange: () -> Unit): () -> Unit {
            observerRegistered = true
            return { observerRegistered = false }
        }
    }

    private fun meta(id: String = "abcdef12-3456", ts: Long = 1_700_000_000_000L) =
        QueuedShotMeta(id, "gold200", "normal", 4, 4, 24L, false, 100, 1000L, 0, ts, "auto")

    @Test
    fun `buildDisplayName is deterministic`() {
        val a = MediaStoreGalleryRepository.buildDisplayName(1_700_000_000_000L, "abcdef12-3456")
        val b = MediaStoreGalleryRepository.buildDisplayName(1_700_000_000_000L, "abcdef12-3456")
        assertEquals(a, b)
        assertTrue(a.startsWith("FILM_"))
        assertTrue(a.endsWith("_abcdef12.jpg"))
    }

    @Test
    fun `mergeGalleryItems sorts developed and queued newest-first`() {
        val dev = listOf(
            GalleryItem.Developed("media:1", "content://1", "a.jpg", 1000L, 4, 4),
            GalleryItem.Developed("media:2", "content://2", "b.jpg", 3000L, 4, 4),
        )
        val queued = listOf(meta("q1", ts = 2000L))
        val merged = MediaStoreGalleryRepository.mergeGalleryItems(dev, queued)
        assertEquals(listOf("media:2", "queued:q1", "media:1"), merged.map { it.id })
    }

    private fun <T> withRepoScope(block: suspend (CoroutineScope) -> T): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `API 29+ commit deduplicates existing completed row and cleans orphan pending row`() = withRepoScope { scope ->
        val store = CaptureQueueStore(File(tmp.root, "q"), availableBytesProvider = { 128L * 1024 * 1024 })
        val gw = MockGateway(sdkInt = 31, legacyDir = File(tmp.root, "dcim"))
        gw.existingRows = listOf(
            ExistingMediaRow("content://media/orphan", isPending = true, sizeBytes = 0L),
            ExistingMediaRow("content://media/done", isPending = false, sizeBytes = 4096L),
        )
        val repo = MediaStoreGalleryRepository(store, gw, scope, Dispatchers.IO)
        val jpg = File(tmp.root, "tmp.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val uri = repo.commitDevelopedJpeg(meta(), jpg)
        assertEquals("content://media/done", uri)
        assertEquals(listOf("content://media/orphan"), gw.deletedUris)
        assertTrue(gw.insertedNames.isEmpty())
    }

    @Test
    fun `API 29+ commit rolls back inserted row on write failure`() = withRepoScope { scope ->
        val store = CaptureQueueStore(File(tmp.root, "q"), availableBytesProvider = { 128L * 1024 * 1024 })
        val gw = MockGateway(sdkInt = 31, legacyDir = File(tmp.root, "dcim")).apply { failWrite = true }
        val repo = MediaStoreGalleryRepository(store, gw, scope, Dispatchers.IO)
        val jpg = File(tmp.root, "tmp.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val m = meta()
        val failed = runCatching { repo.commitDevelopedJpeg(m, jpg) }.isFailure
        assertTrue(failed)
        assertEquals(1, gw.insertedNames.size)
        assertEquals(1, gw.deletedUris.size)
        assertTrue(gw.markedNotPending.isEmpty())
    }

    @Test
    fun `API 28 legacy commit writes atomically and invokes MediaScannerConnection`() = withRepoScope { scope ->
        val store = CaptureQueueStore(File(tmp.root, "q"), availableBytesProvider = { 128L * 1024 * 1024 })
        val dcim = File(tmp.root, "DCIM/Film")
        val gw = MockGateway(sdkInt = 28, legacyDir = dcim)
        val repo = MediaStoreGalleryRepository(store, gw, scope, Dispatchers.IO)
        val jpg = File(tmp.root, "tmp.jpg").apply { writeBytes(byteArrayOf(5, 6, 7)) }

        val m = meta()
        val expectedName = MediaStoreGalleryRepository.buildDisplayName(m.timestampMs, m.id)
        val uri = repo.commitDevelopedJpeg(m, jpg)
        assertTrue(uri.endsWith(expectedName))
        assertTrue(File(dcim, expectedName).isFile)
        assertFalse(File(dcim, ".$expectedName.tmp").exists())
        assertEquals(1, gw.scannedFiles.size)
    }

    @Test
    fun `deleteDeveloped handles PermissionDenied and observer toggles cleanly`() = withRepoScope { scope ->
        val store = CaptureQueueStore(File(tmp.root, "q"), availableBytesProvider = { 128L * 1024 * 1024 })
        val gw = MockGateway(sdkInt = 31, legacyDir = File(tmp.root, "dcim")).apply {
            deleteResult = DeleteMediaResult.PermissionDenied
        }
        val repo = MediaStoreGalleryRepository(store, gw, scope, Dispatchers.IO)
        assertEquals(DeleteMediaResult.PermissionDenied, repo.deleteDeveloped("content://media/1"))

        repo.startObserving()
        assertTrue(gw.observerRegistered)
        repo.stopObserving()
        assertFalse(gw.observerRegistered)
    }
}
