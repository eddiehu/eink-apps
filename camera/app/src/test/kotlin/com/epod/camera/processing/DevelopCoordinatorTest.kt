package com.epod.camera.processing

import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.data.DeleteMediaResult
import com.epod.camera.data.ExistingMediaRow
import com.epod.camera.data.MediaStoreGalleryRepository
import com.epod.camera.data.MediaStoreGateway
import com.epod.camera.data.YuvPlaneInput
import com.epod.camera.model.GalleryItem
import com.epod.camera.model.QueuedShotMeta
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DevelopCoordinatorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeScheduler : DevelopJobScheduler {
        var scheduleCount = 0
        var cancelCount = 0
        override fun schedule() { scheduleCount++ }
        override fun cancel() { cancelCount++ }
    }

    private class FakeGateway(private val legacyDir: File) : MediaStoreGateway {
        override val sdkInt: Int = 31
        val committedNames = mutableListOf<String>()
        val deletedUris = mutableListOf<String>()
        override fun queryDeveloped(): List<GalleryItem.Developed> = emptyList()
        override fun findByDisplayName(displayName: String): List<ExistingMediaRow> = emptyList()
        override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String {
            committedNames.add(displayName)
            return "content://media/$displayName"
        }
        override fun openOutputStream(uri: String): OutputStream = ByteArrayOutputStream()
        override fun markNotPending(uri: String, sizeBytes: Long) = Unit
        override fun deleteByUri(uri: String): DeleteMediaResult {
            deletedUris.add(uri)
            return DeleteMediaResult.Deleted
        }
        override fun legacyDcimFilmDir(): File = legacyDir
        override fun scanLegacyFile(file: File) = Unit
        override fun registerObserver(onChange: () -> Unit): () -> Unit = {}
    }

    private fun enqueueDummy(store: CaptureQueueStore, id: String, ts: Long) {
        val y = ByteBuffer.allocate(16)
        val u = ByteBuffer.allocate(4)
        val v = ByteBuffer.allocate(4)
        store.enqueueYuv(
            QueuedShotMeta(id, "neutral", "off", 4, 4, 24L, false, 100, 1000L, 0, ts, "auto"),
            YuvPlaneInput(y, 4, 1),
            YuvPlaneInput(u, 2, 1),
            YuvPlaneInput(v, 2, 1),
        )
    }

    @Test
    fun `background drain skips when viewfinder is open and requests reschedule`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
        val store = CaptureQueueStore(File(tmp.root, "q"), availableBytesProvider = { 128L * 1024 * 1024 })
        enqueueDummy(store, "s1", 1000L)
        val gateway = FakeGateway(File(tmp.root, "dcim"))
        val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
        val guard = ForegroundViewfinderGuard()
        val scheduler = FakeScheduler()
        var devCalls = 0
        val coordinator = DevelopCoordinator(
            queueStore = store,
            galleryRepository = repo,
            developer = object : ShotDeveloper {
                override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File {
                    devCalls++
                    return File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                }
            },
            viewfinderGuard = guard,
            jobScheduler = scheduler,
            scope = this,
            ioDispatcher = Dispatchers.IO,
        )

        coordinator.onViewfinderResumed()
        assertEquals(1, scheduler.cancelCount)
        val bgResult = coordinator.drainQueue(allowForeground = false)
        assertTrue(bgResult.interruptedByForeground)
        assertTrue(bgResult.needsReschedule)
        assertEquals(0, devCalls)
        assertEquals(1, store.pendingCount)

        // Manual develop with allowForeground = true succeeds even while viewfinder open
        val fgResult = coordinator.drainQueue(allowForeground = true)
        assertEquals(1, fgResult.developedCount)
        assertFalse(fgResult.needsReschedule)
        assertEquals(0, store.pendingCount)
        assertEquals(1, gateway.committedNames.size)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `delete-during-develop tombstone prevents committing cancelled shot`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
        val store = CaptureQueueStore(File(tmp.root, "q"), availableBytesProvider = { 128L * 1024 * 1024 })
        enqueueDummy(store, "mid-del", 1000L)
        val gateway = FakeGateway(File(tmp.root, "dcim"))
        val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        lateinit var tempCreated: File
        val coordinator = DevelopCoordinator(
            queueStore = store,
            galleryRepository = repo,
            developer = object : ShotDeveloper {
                override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File {
                    started.complete(Unit)
                    proceed.await()
                    tempCreated = File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(7, 8)) }
                    return tempCreated
                }
            },
            viewfinderGuard = ForegroundViewfinderGuard(),
            jobScheduler = FakeScheduler(),
            scope = this,
            ioDispatcher = Dispatchers.IO,
        )

        val drainJob = async(Dispatchers.IO) { coordinator.drainQueue(allowForeground = false) }
        started.await()
        coordinator.cancelAndDelete("mid-del")
        proceed.complete(Unit)

        val result = drainJob.await()
        assertEquals(0, result.developedCount)
        assertEquals(1, result.droppedCount)
        assertTrue(gateway.committedNames.isEmpty())
        assertFalse(tempCreated.exists())
        assertEquals(0, store.pendingCount)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `drains oldest-first and onAppStopped schedules only when pending`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
        val store = CaptureQueueStore(File(tmp.root, "q"), availableBytesProvider = { 128L * 1024 * 1024 })
        val gateway = FakeGateway(File(tmp.root, "dcim"))
        val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
        val scheduler = FakeScheduler()
        val order = mutableListOf<String>()
        val coordinator = DevelopCoordinator(
            queueStore = store,
            galleryRepository = repo,
            developer = object : ShotDeveloper {
                override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File {
                    order.add(meta.id)
                    return File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(1)) }
                }
            },
            viewfinderGuard = ForegroundViewfinderGuard(),
            jobScheduler = scheduler,
            scope = this,
            ioDispatcher = Dispatchers.IO,
        )

        coordinator.onAppStopped()
        assertEquals(0, scheduler.scheduleCount)

        enqueueDummy(store, "newer", 2000L)
        enqueueDummy(store, "older", 1000L)
        coordinator.onAppStopped()
        assertEquals(1, scheduler.scheduleCount)

        coordinator.drainQueue(allowForeground = false)
        assertEquals(listOf("older", "newer"), order)
        } finally {
            repoScope.cancel()
        }
    }
}
