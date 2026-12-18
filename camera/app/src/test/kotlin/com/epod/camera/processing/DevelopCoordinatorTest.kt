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

    @Test
    fun `transient failures break loop on retries 1 and 2 then drop on 3rd failure with temp cleanup`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = CaptureQueueStore(File(tmp.root, "q_retry"), availableBytesProvider = { 128L * 1024 * 1024 })
            enqueueDummy(store, "shot-fail", 1000L)
            enqueueDummy(store, "shot-next", 2000L)
            var failCommit = true
            val gateway = object : MediaStoreGateway {
                override val sdkInt: Int = 31
                val committedNames = mutableListOf<String>()
                override fun queryDeveloped(): List<GalleryItem.Developed> = emptyList()
                override fun findByDisplayName(displayName: String): List<ExistingMediaRow> = emptyList()
                override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String {
                    if (failCommit && displayName.contains("shotfail")) {
                        throw IllegalStateException("transient commit failure")
                    }
                    committedNames.add(displayName)
                    return "content://media/$displayName"
                }
                override fun openOutputStream(uri: String): OutputStream = ByteArrayOutputStream()
                override fun markNotPending(uri: String, sizeBytes: Long) = Unit
                override fun deleteByUri(uri: String): DeleteMediaResult = DeleteMediaResult.Deleted
                override fun legacyDcimFilmDir(): File = File(tmp.root, "dcim_retry")
                override fun scanLegacyFile(file: File) = Unit
                override fun registerObserver(onChange: () -> Unit): () -> Unit = {}
            }
            val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
            val createdTemps = mutableListOf<File>()
            val coordinator = DevelopCoordinator(
                queueStore = store,
                galleryRepository = repo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File {
                        return File(tmp.root, "dev_${meta.id}_${createdTemps.size}.jpg").apply {
                            writeBytes(byteArrayOf(1, 2, 3))
                            createdTemps.add(this)
                        }
                    }
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = FakeScheduler(),
                scope = this,
                ioDispatcher = Dispatchers.IO,
            )

            // 1st transient failure: retryCount becomes 1, loop breaks before shot-next
            val r1 = coordinator.drainQueue(allowForeground = false)
            assertEquals(0, r1.developedCount)
            assertEquals(0, r1.droppedCount)
            assertTrue(r1.hadTransientFailure)
            assertTrue(r1.needsReschedule)
            assertEquals(2, r1.remainingPending)
            assertTrue(createdTemps.all { !it.exists() })

            // 2nd transient failure: retryCount becomes 2, still breaks and requests reschedule
            val r2 = coordinator.drainQueue(allowForeground = false)
            assertEquals(0, r2.developedCount)
            assertEquals(0, r2.droppedCount)
            assertTrue(r2.hadTransientFailure)
            assertTrue(r2.needsReschedule)
            assertEquals(2, r2.remainingPending)
            assertTrue(createdTemps.all { !it.exists() })

            // 3rd failure: retryCount reaches MAX_RETRY_COUNT (3) -> drops shot-fail and continues to shot-next
            val r3 = coordinator.drainQueue(allowForeground = false)
            assertEquals(1, r3.developedCount)
            assertEquals(1, r3.droppedCount)
            assertFalse(r3.hadTransientFailure)
            assertFalse(r3.needsReschedule)
            assertEquals(0, r3.remainingPending)
            assertEquals(listOf("FILM_${MediaStoreGalleryRepository.buildDisplayName(2000L, "shot-next").removePrefix("FILM_")}"), gateway.committedNames)
            assertTrue(createdTemps.all { !it.exists() })
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `corrupt i420 payload is dropped and remaining shots continue`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = CaptureQueueStore(File(tmp.root, "q_corrupt"), availableBytesProvider = { 128L * 1024 * 1024 })
            enqueueDummy(store, "corrupt-1", 1000L)
            enqueueDummy(store, "valid-2", 2000L)
            // Truncate corrupt-1's .i420 payload on disk so length != meta.i420Bytes
            store.i420FileFor("corrupt-1").writeBytes(byteArrayOf(1, 2))

            val gateway = FakeGateway(File(tmp.root, "dcim_corrupt"))
            val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
            val developedIds = mutableListOf<String>()
            val coordinator = DevelopCoordinator(
                queueStore = store,
                galleryRepository = repo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File {
                        developedIds.add(meta.id)
                        return File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(9)) }
                    }
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = FakeScheduler(),
                scope = this,
                ioDispatcher = Dispatchers.IO,
            )

            val res = coordinator.drainQueue(allowForeground = false)
            assertEquals(1, res.developedCount)
            assertEquals(1, res.droppedCount)
            assertEquals(0, res.remainingPending)
            assertEquals(listOf("valid-2"), developedIds)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `isStopped mid-drain interrupts cleanly and requests reschedule`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = CaptureQueueStore(File(tmp.root, "q_stop"), availableBytesProvider = { 128L * 1024 * 1024 })
            enqueueDummy(store, "s1", 1000L)
            enqueueDummy(store, "s2", 2000L)
            val gateway = FakeGateway(File(tmp.root, "dcim_stop"))
            val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
            var checks = 0
            val coordinator = DevelopCoordinator(
                queueStore = store,
                galleryRepository = repo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File =
                        File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(1)) }
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = FakeScheduler(),
                scope = this,
                ioDispatcher = Dispatchers.IO,
            )

            val res = coordinator.drainQueue(allowForeground = false, isStopped = { checks++ >= 1 })
            assertEquals(1, res.developedCount)
            assertTrue(res.interruptedByStop)
            assertEquals(1, res.remainingPending)
            assertTrue(res.needsReschedule)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `post-commit cancelAndDelete rolls back committed MediaStore row`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = CaptureQueueStore(File(tmp.root, "q_rollback"), availableBytesProvider = { 128L * 1024 * 1024 })
            enqueueDummy(store, "post-del", 1000L)
            lateinit var coordinator: DevelopCoordinator
            val gateway = object : MediaStoreGateway {
                override val sdkInt: Int = 31
                val deletedUris = mutableListOf<String>()
                override fun queryDeveloped(): List<GalleryItem.Developed> = emptyList()
                override fun findByDisplayName(displayName: String): List<ExistingMediaRow> = emptyList()
                override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String =
                    "content://media/$displayName"
                override fun openOutputStream(uri: String): OutputStream = ByteArrayOutputStream()
                override fun markNotPending(uri: String, sizeBytes: Long) {
                    // Simulate user deleting the shot right before commit returns
                    coordinator.cancelAndDelete("post-del")
                }
                override fun deleteByUri(uri: String): DeleteMediaResult {
                    deletedUris.add(uri)
                    return DeleteMediaResult.Deleted
                }
                override fun legacyDcimFilmDir(): File = File(tmp.root, "dcim_rb")
                override fun scanLegacyFile(file: File) = Unit
                override fun registerObserver(onChange: () -> Unit): () -> Unit = {}
            }
            val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
            coordinator = DevelopCoordinator(
                queueStore = store,
                galleryRepository = repo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File =
                        File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(4, 5)) }
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = FakeScheduler(),
                scope = this,
                ioDispatcher = Dispatchers.IO,
            )

            val res = coordinator.drainQueue(allowForeground = false)
            assertEquals(0, res.developedCount)
            assertEquals(1, res.droppedCount)
            assertEquals(1, gateway.deletedUris.size)
            assertEquals(0, store.pendingCount)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `developNow cancels pending background job and drains even when viewfinder open`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = CaptureQueueStore(File(tmp.root, "q_now"), availableBytesProvider = { 128L * 1024 * 1024 })
            enqueueDummy(store, "now-1", 1000L)
            val gateway = FakeGateway(File(tmp.root, "dcim_now"))
            val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
            val scheduler = FakeScheduler()
            val guard = ForegroundViewfinderGuard().apply { onViewfinderOpened() }
            val coordinator = DevelopCoordinator(
                queueStore = store,
                galleryRepository = repo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File =
                        File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(2)) }
                },
                viewfinderGuard = guard,
                jobScheduler = scheduler,
                scope = this,
                ioDispatcher = Dispatchers.IO,
            )

            val job = coordinator.developNow()
            assertEquals(1, scheduler.cancelCount)
            job.join()
            assertEquals(0, store.pendingCount)
            assertEquals(1, gateway.committedNames.size)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `raw archival runs before queue deletion when enabled and skips when disabled`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = CaptureQueueStore(File(tmp.root, "q_raw"), availableBytesProvider = { 128L * 1024 * 1024 })
            enqueueDummy(store, "raw-on", 1000L)
            enqueueDummy(store, "raw-off", 2000L)
            val gateway = FakeGateway(File(tmp.root, "dcim_raw"))
            val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)

            var archiveEnabled = true
            val archived = mutableListOf<Triple<String, Int, Boolean>>()
            val coordinator = DevelopCoordinator(
                queueStore = store,
                galleryRepository = repo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File =
                        File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(5)) }
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = FakeScheduler(),
                scope = this,
                ioDispatcher = Dispatchers.IO,
                shouldArchiveRaw = { archiveEnabled },
                onArchiveRaw = { meta, file ->
                    archived += Triple(meta.id, store.pendingCount, file.isFile)
                    // Flip off after first shot so second shot verifies disabled path
                    archiveEnabled = false
                },
            )

            val res = coordinator.drainQueue(allowForeground = false)
            assertEquals(2, res.developedCount)
            assertEquals(0, store.pendingCount)
            assertEquals(listOf(Triple("raw-on", 2, true)), archived)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `raw archival is skipped for cancelled shot and swallows archive exceptions safely`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = CaptureQueueStore(File(tmp.root, "q_raw_err"), availableBytesProvider = { 128L * 1024 * 1024 })
            enqueueDummy(store, "cancel-shot", 1000L)
            enqueueDummy(store, "throw-shot", 2000L)

            lateinit var coordinator: DevelopCoordinator
            val gateway = object : MediaStoreGateway {
                override val sdkInt: Int = 31
                val committedNames = mutableListOf<String>()
                override fun queryDeveloped(): List<GalleryItem.Developed> = emptyList()
                override fun findByDisplayName(displayName: String): List<ExistingMediaRow> = emptyList()
                override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String {
                    committedNames.add(displayName)
                    return "content://media/$displayName"
                }
                override fun openOutputStream(uri: String): OutputStream = ByteArrayOutputStream()
                override fun markNotPending(uri: String, sizeBytes: Long) {
                    if (uri.contains("cancelsh")) {
                        coordinator.cancelAndDelete("cancel-shot")
                    }
                }
                override fun deleteByUri(uri: String): DeleteMediaResult = DeleteMediaResult.Deleted
                override fun legacyDcimFilmDir(): File = File(tmp.root, "dcim_raw_err")
                override fun scanLegacyFile(file: File) = Unit
                override fun registerObserver(onChange: () -> Unit): () -> Unit = {}
            }
            val repo = MediaStoreGalleryRepository(store, gateway, repoScope, Dispatchers.IO)
            val archiveCalls = mutableListOf<String>()
            coordinator = DevelopCoordinator(
                queueStore = store,
                galleryRepository = repo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File =
                        File(tmp.root, "dev_${meta.id}.jpg").apply { writeBytes(byteArrayOf(6)) }
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = FakeScheduler(),
                scope = this,
                ioDispatcher = Dispatchers.IO,
                shouldArchiveRaw = { true },
                onArchiveRaw = { meta, _ ->
                    archiveCalls += meta.id
                    error("disk full")
                },
            )

            val res = coordinator.drainQueue(allowForeground = false)
            assertEquals(1, res.developedCount)
            assertEquals(1, res.droppedCount)
            assertEquals(0, store.pendingCount)
            assertEquals(listOf("throw-shot"), archiveCalls)
        } finally {
            repoScope.cancel()
        }
    }
}
