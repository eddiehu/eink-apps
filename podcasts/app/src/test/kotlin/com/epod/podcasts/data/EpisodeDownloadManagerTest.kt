package com.epod.podcasts.data

import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeDownloadManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = tempFolder.newFolder("epod-dl-test")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `downloads queue in order, supports HTTP Range resume, and prunes orphaned files immediately`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = OkHttpClient(),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )

            val orphanAudio = File(tempDir, "orphan-ep.audio").apply { writeBytes(byteArrayOf(9, 9, 9)) }
            val orphanPart = File(tempDir, "orphan-ep-2.part").apply { writeBytes(byteArrayOf(1, 2)) }

            val fullEp1Bytes = "ABCDEFGHIJ0123456789".encodeToByteArray()
            val fullEp2Bytes = "SECOND-EPISODE-AUDIO-PAYLOAD".encodeToByteArray()
            File(tempDir, "ep-1.part").writeBytes(fullEp1Bytes.copyOfRange(0, 10))

            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes 10-19/20")
                    .setBody(Buffer().write(fullEp1Bytes.copyOfRange(10, fullEp1Bytes.size))),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(fullEp2Bytes)),
            )

            localStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(
                        uuid = "ep-1",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        enclosureUrl = server.url("/ep-1.mp3").toString(),
                    ),
                    QueuedEpisodeEntity(
                        uuid = "ep-2",
                        queuePosition = 1,
                        podcastUuid = "pod-1",
                        enclosureUrl = server.url("/ep-2.mp3").toString(),
                    ),
                ),
            )

            manager.downloadPendingNow()

            assertFalse(orphanAudio.exists())
            assertFalse(orphanPart.exists())

            val req1 = server.takeRequest()
            assertEquals("/ep-1.mp3", req1.path)
            assertEquals("bytes=10-", req1.getHeader("Range"))

            val req2 = server.takeRequest()
            assertEquals("/ep-2.mp3", req2.path)

            val ep1Audio = File(tempDir, "ep-1.audio")
            val ep2Audio = File(tempDir, "ep-2.audio")
            assertTrue(ep1Audio.exists())
            assertFalse(File(tempDir, "ep-1.part").exists())
            assertArrayEquals(fullEp1Bytes, ep1Audio.readBytes())
            assertArrayEquals(fullEp2Bytes, ep2Audio.readBytes())

            val storedEp1 = localStore.getEpisode("ep-1")!!
            assertEquals(DownloadStatus.DOWNLOADED, storedEp1.downloadStatus)
            assertEquals(100, storedEp1.downloadProgressPct)
            assertEquals(ep1Audio.absolutePath, storedEp1.localAudioPath)

            val remaining = listOf(localStore.getEpisode("ep-2")!!.copy(queuePosition = 0))
            localStore.replaceQueue(remaining)
            manager.reconcileWithQueue(remaining)

            assertFalse(ep1Audio.exists())
            assertTrue(ep2Audio.exists())
            assertEquals(1, manager.refreshStorageStats().downloadedEpisodeCount)
        }

    @Test
    fun `wifiOnlyDownloads blocks cellular auto-download until Wi-Fi is available`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))

        val manager = EpisodeDownloadManager(
            episodesDir = tempDir,
            localStore = localStore,
            appPreferences = prefs,
            networkMonitor = network,
            httpClient = OkHttpClient(),
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        localStore.replaceQueue(
            listOf(
                QueuedEpisodeEntity(
                    uuid = "cell-ep",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = server.url("/cell-ep.mp3").toString(),
                ),
            ),
        )

        manager.downloadPendingNow()
        assertEquals(0, server.requestCount)
        assertFalse(File(tempDir, "cell-ep.audio").exists())
    }

    @Test
    fun `HTTP 416 on stale part file deletes part and retries immediately without Range, succeeding in one pass`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = OkHttpClient(),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )

            // Seed stale 50-byte .part file
            File(tempDir, "ep-416.part").writeBytes(ByteArray(50) { 0x7F })
            val freshPayload = "FRESH-COMPLETE-AUDIO".encodeToByteArray()

            server.enqueue(MockResponse().setResponseCode(416))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(freshPayload)))

            localStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(
                        uuid = "ep-416",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        enclosureUrl = server.url("/ep-416.mp3").toString(),
                    ),
                ),
            )

            manager.downloadPendingNow()

            val firstReq = server.takeRequest()
            assertEquals("bytes=50-", firstReq.getHeader("Range"))
            val retryReq = server.takeRequest()
            assertEquals(null, retryReq.getHeader("Range"))

            val audioFile = File(tempDir, "ep-416.audio")
            assertTrue(audioFile.exists())
            assertArrayEquals(freshPayload, audioFile.readBytes())
            assertEquals(DownloadStatus.DOWNLOADED, localStore.getEpisode("ep-416")?.downloadStatus)
        }

    @Test
    fun `HTTP 200 on Range request overwrites part file from byte 0 instead of appending duplicate prefix`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val manager = EpisodeDownloadManager(
            episodesDir = tempDir,
            localStore = localStore,
            appPreferences = prefs,
            networkMonitor = network,
            httpClient = OkHttpClient(),
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        File(tempDir, "ep-200.part").writeBytes("STALE-PREFIX".encodeToByteArray())
        val serverFullBody = "AUTHORITATIVE-FULL-AUDIO-STREAM".encodeToByteArray()
        // Server ignores Range and responds with 200 OK + full body
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(serverFullBody)))

        localStore.replaceQueue(
            listOf(
                QueuedEpisodeEntity(
                    uuid = "ep-200",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = server.url("/ep-200.mp3").toString(),
                ),
            ),
        )

        manager.downloadPendingNow()

        val req = server.takeRequest()
        assertEquals("bytes=12-", req.getHeader("Range"))
        assertArrayEquals(serverFullBody, File(tempDir, "ep-200.audio").readBytes())
    }

    @Test
    fun `transient 500 failure recovers on next reconcileWithQueue and missing audio resets DOWNLOADED to PENDING`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var nowMs = 1_000_000L
            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = OkHttpClient(),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )

            // 1. Transient 500 marks FAILED without infinite retry loop in single pass
            server.enqueue(MockResponse().setResponseCode(500))
            val ep = QueuedEpisodeEntity(
                uuid = "ep-recover",
                queuePosition = 0,
                podcastUuid = "pod-1",
                enclosureUrl = server.url("/ep-recover.mp3").toString(),
            )
            localStore.replaceQueue(listOf(ep))
            manager.downloadPendingNow()
            runCurrent()
            advanceUntilIdle()
            runCurrent()

            assertEquals(1, server.requestCount)
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-recover")?.downloadStatus)

            // 2. Reconcile before backoff expires keeps FAILED; after backoff expires resets FAILED -> PENDING and downloads cleanly
            manager.reconcileWithQueue(localStore.getQueue())
            runCurrent()
            advanceUntilIdle()
            runCurrent()
            assertEquals(1, server.requestCount)
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-recover")?.downloadStatus)

            nowMs += EpisodeDownloadManager.INITIAL_RETRY_BACKOFF_MS + 1_000L
            val expectedBytes = "RECOVERED-AUDIO".encodeToByteArray()
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(expectedBytes)))
            manager.reconcileWithQueue(localStore.getQueue())
            runCurrent()
            advanceUntilIdle()
            runCurrent()

            assertEquals(DownloadStatus.DOWNLOADED, localStore.getEpisode("ep-recover")?.downloadStatus)
            assertArrayEquals(expectedBytes, File(tempDir, "ep-recover.audio").readBytes())

            // 3. Delete .audio file behind manager's back -> reconcile resets DOWNLOADED -> PENDING and re-downloads
            File(tempDir, "ep-recover.audio").delete()
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(expectedBytes)))
            manager.reconcileWithQueue(localStore.getQueue())
            runCurrent()
            advanceUntilIdle()
            runCurrent()

            assertEquals(DownloadStatus.DOWNLOADED, localStore.getEpisode("ep-recover")?.downloadStatus)
            assertTrue(File(tempDir, "ep-recover.audio").exists())
        }

    @Test
    fun `mid-stream coroutine cancellation resets status to PENDING via NonCancellable and progress uses 25 pct steps`() =
        runTest {
            val progressSnapshots = mutableListOf<Pair<DownloadStatus, Int>>()
            val baseStore = InMemoryPodcastLocalStore()
            val recordingStore = object : PodcastLocalStore by baseStore {
                override suspend fun updateDownloadState(
                    uuid: String,
                    status: DownloadStatus,
                    progressPct: Int,
                    localAudioPath: String?,
                ) {
                    progressSnapshots.add(status to progressPct)
                    baseStore.updateDownloadState(uuid, status, progressPct, localAudioPath)
                }
            }

            // Part A: Verify 25% coarse progress steps across a 256 KB (8 x 32 KB chunks) stream
            val payload256k = ByteArray(256 * 1024) { (it and 0xFF).toByte() }
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload256k)))

            val dispatcher = StandardTestDispatcher(testScheduler)
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = recordingStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = OkHttpClient(),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )

            recordingStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(
                        uuid = "ep-steps",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        enclosureUrl = server.url("/ep-steps.mp3").toString(),
                    ),
                ),
            )
            manager.downloadPendingNow()
            runCurrent()
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                listOf(
                    DownloadStatus.DOWNLOADING to 0,
                    DownloadStatus.DOWNLOADING to 25,
                    DownloadStatus.DOWNLOADING to 50,
                    DownloadStatus.DOWNLOADING to 75,
                    DownloadStatus.DOWNLOADED to 100,
                ),
                progressSnapshots,
            )

            // Part B: Verify mid-stream coroutine cancellation rolls back DOWNLOADING -> PENDING via NonCancellable
            val firstChunkRead = CountDownLatch(1)
            val allowNextChunk = CountDownLatch(1)
            val blockingClient = OkHttpClient.Builder()
                .addInterceptor(
                    Interceptor { chain ->
                        val stream = object : InputStream() {
                            private var chunksDelivered = 0
                            override fun read(): Int = 0
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (chunksDelivered == 0) {
                                    chunksDelivered++
                                    firstChunkRead.countDown()
                                    return minOf(len, 1024)
                                }
                                allowNextChunk.await(2, TimeUnit.SECONDS)
                                    .also { if (!it) throw IOException("Timed out waiting for allowNextChunk") }
                                return minOf(len, 1024)
                            }
                        }
                        val body = object : ResponseBody() {
                            override fun contentType() = "audio/mpeg".toMediaType()
                            override fun contentLength(): Long = 1024L * 1024L
                            override fun source(): BufferedSource = stream.source().buffer()
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    },
                )
                .build()

            baseStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(
                        uuid = "ep-cancel",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        enclosureUrl = "https://cdn.example.com/ep-cancel.mp3",
                    ),
                ),
            )

            val childJob = Job(backgroundScope.coroutineContext[Job])
            val cancelScope = CoroutineScope(childJob + kotlinx.coroutines.Dispatchers.IO)
            try {
                EpisodeDownloadManager(
                    episodesDir = tempDir,
                    localStore = baseStore,
                    appPreferences = prefs,
                    networkMonitor = network,
                    httpClient = blockingClient,
                    scope = cancelScope,
                    ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
                )

                assertTrue(firstChunkRead.await(2, TimeUnit.SECONDS))
                assertEquals(DownloadStatus.DOWNLOADING, baseStore.getEpisode("ep-cancel")?.downloadStatus)
                childJob.cancel()
                allowNextChunk.countDown()
                childJob.join()

                assertEquals(DownloadStatus.PENDING, baseStore.getEpisode("ep-cancel")?.downloadStatus)
            } finally {
                allowNextChunk.countDown()
                childJob.cancel()
            }
        }

    @Test
    fun `cancelling in-flight ep-1 via deleteEpisodeFiles continues downloading ep-2`() = runBlocking {
        val ep1ChunkRead = CountDownLatch(1)
        val allowEp1Continue = CountDownLatch(1)
        val bgStreamTimedOut = AtomicBoolean(false)
        val ep2Payload = "EP2-CLEAN-PAYLOAD".encodeToByteArray()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.encodedPath
                if (url == "/ep-1.mp3") {
                    val stream = object : InputStream() {
                        private var step = 0
                        override fun read(): Int = 0
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            return when (step++) {
                                0 -> {
                                    ep1ChunkRead.countDown()
                                    minOf(len, 256)
                                }
                                1 -> {
                                    if (!allowEp1Continue.await(2, TimeUnit.SECONDS)) {
                                        bgStreamTimedOut.set(true)
                                        throw IOException("Timed out waiting for allowEp1Continue")
                                    }
                                    minOf(len, 256)
                                }
                                else -> -1
                            }
                        }
                    }
                    val body = object : ResponseBody() {
                        override fun contentType() = "audio/mpeg".toMediaType()
                        override fun contentLength(): Long = 512L
                        override fun source(): BufferedSource = stream.source().buffer()
                    }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body)
                        .build()
                } else {
                    val body = object : ResponseBody() {
                        override fun contentType() = "audio/mpeg".toMediaType()
                        override fun contentLength(): Long = ep2Payload.size.toLong()
                        override fun source(): BufferedSource = Buffer().write(ep2Payload)
                    }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body)
                        .build()
                }
            }
            .build()

        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val testJob = Job()
        val testScope = CoroutineScope(testJob + Dispatchers.IO)
        try {
            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = client,
                scope = testScope,
                ioDispatcher = Dispatchers.IO,
            )

            val ep1 = QueuedEpisodeEntity(uuid = "ep-1", queuePosition = 0, podcastUuid = "pod-1", enclosureUrl = "https://cdn.example.com/ep-1.mp3")
            val ep2 = QueuedEpisodeEntity(uuid = "ep-2", queuePosition = 1, podcastUuid = "pod-1", enclosureUrl = "https://cdn.example.com/ep-2.mp3")
            localStore.replaceQueue(listOf(ep1, ep2))
            manager.reconcileWithQueue(listOf(ep1, ep2))

            assertTrue(ep1ChunkRead.await(2, TimeUnit.SECONDS))
            manager.deleteEpisodeFiles("ep-1")
            allowEp1Continue.countDown()

            kotlinx.coroutines.withTimeout(2_000L) {
                localStore.observeQueue().first { queue ->
                    queue.firstOrNull { it.uuid == "ep-2" }?.downloadStatus == DownloadStatus.DOWNLOADED
                }
            }
            testJob.cancelAndJoin()

            assertFalse(bgStreamTimedOut.get())
            assertFalse(File(tempDir, "ep-1.audio").exists())
            assertFalse(File(tempDir, "ep-1.part").exists())
            assertEquals(DownloadStatus.DOWNLOADED, localStore.getEpisode("ep-2")?.downloadStatus)
            assertArrayEquals(ep2Payload, File(tempDir, "ep-2.audio").readBytes())
        } finally {
            allowEp1Continue.countDown()
            testJob.cancel()
        }
    }

    @Test
    fun `maxEpisodeAudioBytes cap deletes oversized part file while transient IOException preserves part for Range resume`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val flakyClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    if (path == "/ep-big.mp3") {
                        // Chunked/unknown content-length stream that exceeds 1024-byte cap mid-read
                        val bigStream = object : InputStream() {
                            private var remaining = 2048
                            override fun read(): Int = 0
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (remaining <= 0) return -1
                                val n = minOf(len, 512, remaining)
                                remaining -= n
                                return n
                            }
                        }
                        val body = object : ResponseBody() {
                            override fun contentType() = "audio/mpeg".toMediaType()
                            override fun contentLength(): Long = -1L
                            override fun source(): BufferedSource = bigStream.source().buffer()
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    } else {
                        // Writes 512 bytes then throws IOException mid-stream
                        val failingStream = object : InputStream() {
                            private var sent = false
                            override fun read(): Int = 0
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (!sent) {
                                    sent = true
                                    return minOf(len, 512)
                                }
                                throw IOException("Simulated socket drop")
                            }
                        }
                        val body = object : ResponseBody() {
                            override fun contentType() = "audio/mpeg".toMediaType()
                            override fun contentLength(): Long = 1024L
                            override fun source(): BufferedSource = failingStream.source().buffer()
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    }
                }
                .build()

            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = flakyClient,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                maxEpisodeAudioBytes = 1024L,
            )

            localStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(uuid = "ep-big", queuePosition = 0, podcastUuid = "pod-1", enclosureUrl = "https://cdn.example.com/ep-big.mp3"),
                    QueuedEpisodeEntity(uuid = "ep-net", queuePosition = 1, podcastUuid = "pod-1", enclosureUrl = "https://cdn.example.com/ep-net.mp3"),
                ),
            )
            manager.downloadPendingNow()

            // Oversized download deletes .part and marks FAILED
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-big")?.downloadStatus)
            assertFalse(File(tempDir, "ep-big.part").exists())
            assertFalse(File(tempDir, "ep-big.audio").exists())

            // Transient IOException preserves .part with 512 bytes for Range resume
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-net")?.downloadStatus)
            val netPart = File(tempDir, "ep-net.part")
            assertTrue(netPart.exists())
            assertEquals(512L, netPart.length())
        }

    @Test
    fun `rejects 0-byte 200 OK enclosure as FAILED and reconcileWithQueue cancels removed activeDownloadUuid`() =
        runBlocking {
            val ep1ChunkRead = CountDownLatch(1)
            val allowEp1Continue = CountDownLatch(1)
            val bgStreamTimedOut = AtomicBoolean(false)

            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    if (path == "/ep-removed.mp3") {
                        val stream = object : InputStream() {
                            private var step = 0
                            override fun read(): Int = 0
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                return when (step++) {
                                    0 -> {
                                        ep1ChunkRead.countDown()
                                        minOf(len, 128)
                                    }
                                    1 -> {
                                        if (!allowEp1Continue.await(2, TimeUnit.SECONDS)) {
                                            bgStreamTimedOut.set(true)
                                            throw IOException("Timed out waiting for allowEp1Continue")
                                        }
                                        minOf(len, 128)
                                    }
                                    else -> -1
                                }
                            }
                        }
                        val body = object : ResponseBody() {
                            override fun contentType() = "audio/mpeg".toMediaType()
                            override fun contentLength(): Long = 256L
                            override fun source(): BufferedSource = stream.source().buffer()
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    } else {
                        // 0-byte 200 OK enclosure
                        val emptyBody = object : ResponseBody() {
                            override fun contentType() = "audio/mpeg".toMediaType()
                            override fun contentLength(): Long = 0L
                            override fun source(): BufferedSource = Buffer()
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(emptyBody)
                            .build()
                    }
                }
                .build()

            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val testJob = Job()
            val testScope = CoroutineScope(testJob + Dispatchers.IO)
            try {
                val manager = EpisodeDownloadManager(
                    episodesDir = tempDir,
                    localStore = localStore,
                    appPreferences = prefs,
                    networkMonitor = network,
                    httpClient = client,
                    scope = testScope,
                    ioDispatcher = Dispatchers.IO,
                )

                val epRemoved = QueuedEpisodeEntity(
                    uuid = "ep-removed",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-removed.mp3",
                )
                val epEmpty = QueuedEpisodeEntity(
                    uuid = "ep-empty",
                    queuePosition = 1,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-empty.mp3",
                )
                localStore.replaceQueue(listOf(epRemoved, epEmpty))
                manager.reconcileWithQueue(listOf(epRemoved, epEmpty))

                assertTrue(ep1ChunkRead.await(2, TimeUnit.SECONDS))
                // Remote queue sync drops ep-removed WITHOUT calling deleteEpisodeFiles directly
                localStore.replaceQueue(listOf(epEmpty.copy(queuePosition = 0)))
                manager.reconcileWithQueue(listOf(epEmpty.copy(queuePosition = 0)))
                allowEp1Continue.countDown()

                kotlinx.coroutines.withTimeout(2_000L) {
                    localStore.observeQueue().first { queue ->
                        queue.firstOrNull { it.uuid == "ep-empty" }?.downloadStatus == DownloadStatus.FAILED
                    }
                }
                testJob.cancelAndJoin()

                assertFalse(bgStreamTimedOut.get())
                assertFalse(File(tempDir, "ep-removed.audio").exists())
                assertFalse(File(tempDir, "ep-removed.part").exists())
                assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-empty")?.downloadStatus)
                assertFalse(File(tempDir, "ep-empty.audio").exists())
                assertFalse(File(tempDir, "ep-empty.part").exists())
            } finally {
                allowEp1Continue.countDown()
                testJob.cancel()
            }
        }

    @Test
    fun `deleteAllDownloads, mid-stream network pause, upfront Content-Length cap, and stale DOWNLOADING recovery`() =
        runBlocking {
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            // 1. Mid-stream PAUSED_BY_NETWORK keeps .part file and resets DB status to PENDING
            val firstChunkSent = CountDownLatch(1)
            val resumeRead = CountDownLatch(1)
            val bgStreamTimedOut = AtomicBoolean(false)
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    if (path == "/ep-pause.mp3") {
                        val stream = object : InputStream() {
                            private var step = 0
                            override fun read(): Int = 0
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                return when (step++) {
                                    0 -> {
                                        firstChunkSent.countDown()
                                        minOf(len, 128)
                                    }
                                    1 -> {
                                        if (!resumeRead.await(2, TimeUnit.SECONDS)) {
                                            bgStreamTimedOut.set(true)
                                            throw IOException("Timed out waiting for resumeRead")
                                        }
                                        minOf(len, 128)
                                    }
                                    else -> -1
                                }
                            }
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                object : ResponseBody() {
                                    override fun contentType() = "audio/mpeg".toMediaType()
                                    override fun contentLength(): Long = 256L
                                    override fun source(): BufferedSource = stream.source().buffer()
                                },
                            )
                            .build()
                    } else {
                        // Oversized Content-Length (> maxEpisodeAudioBytes = 1024)
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                object : ResponseBody() {
                                    override fun contentType() = "audio/mpeg".toMediaType()
                                    override fun contentLength(): Long = 4096L
                                    override fun source(): BufferedSource = Buffer()
                                },
                            )
                            .build()
                    }
                }
                .build()

            val testJob = Job()
            val testScope = CoroutineScope(testJob + Dispatchers.IO)
            try {
                val manager = EpisodeDownloadManager(
                    episodesDir = tempDir,
                    localStore = localStore,
                    appPreferences = prefs,
                    networkMonitor = network,
                    httpClient = client,
                    scope = testScope,
                    ioDispatcher = Dispatchers.IO,
                    maxEpisodeAudioBytes = 1024L,
                )

                val epPause = QueuedEpisodeEntity(
                    uuid = "ep-pause",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-pause.mp3",
                )
                localStore.replaceQueue(listOf(epPause))
                manager.reconcileWithQueue(listOf(epPause))
                assertTrue(firstChunkSent.await(2, TimeUnit.SECONDS))
                network.setState(isConnected = true, isUnmeteredWifi = false)
                resumeRead.countDown()

                kotlinx.coroutines.withTimeout(2_000L) {
                    localStore.observeQueue().first { queue ->
                        queue.firstOrNull { it.uuid == "ep-pause" }?.downloadStatus == DownloadStatus.PENDING
                    }
                }
                assertFalse(bgStreamTimedOut.get())
                assertTrue(File(tempDir, "ep-pause.part").exists())

                // 2. Upfront Content-Length > maxEpisodeAudioBytes marks FAILED immediately
                val epHuge = QueuedEpisodeEntity(
                    uuid = "ep-huge",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-huge.mp3",
                )
                localStore.replaceQueue(listOf(epHuge))
                network.setState(isConnected = true, isUnmeteredWifi = true)
                manager.reconcileWithQueue(listOf(epHuge))
                kotlinx.coroutines.withTimeout(2_000L) {
                    localStore.observeQueue().first { queue ->
                        queue.firstOrNull { it.uuid == "ep-huge" }?.downloadStatus == DownloadStatus.FAILED
                    }
                }
                assertFalse(File(tempDir, "ep-huge.audio").exists())
                testJob.cancelAndJoin()

                // 3. Stale DOWNLOADING state recovers back to PENDING when no active download matches
                network.setState(isConnected = false, isUnmeteredWifi = false)
                val epStale = QueuedEpisodeEntity(
                    uuid = "ep-stale",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-stale.mp3",
                    downloadStatus = DownloadStatus.DOWNLOADING,
                    downloadProgressPct = 50,
                )
                localStore.replaceQueue(listOf(epStale))
                manager.reconcileWithQueue(listOf(epStale))
                assertEquals(DownloadStatus.PENDING, localStore.getEpisode("ep-stale")?.downloadStatus)

                // 4. deleteAllDownloads wipes all files and resets storage stats
                File(tempDir, "ep-stale.audio").writeBytes(byteArrayOf(1, 2, 3, 4))
                manager.refreshStorageStats()
                assertEquals(1, manager.storageStatsFlow.value.downloadedEpisodeCount)
                manager.deleteAllDownloads()
                assertEquals(0, manager.storageStatsFlow.value.downloadedEpisodeCount)
                assertEquals(0L, manager.storageStatsFlow.value.totalBytes)
                assertFalse(File(tempDir, "ep-stale.audio").exists())
                assertFalse(File(tempDir, "ep-pause.part").exists())
            } finally {
                resumeRead.countDown()
                testJob.cancel()
            }
        }

    @Test
    fun `enforces total audio cache budget for non-index-0 episodes and free-space floor for all episodes`() = runTest {
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences().apply { setWifiOnlyDownloads(false) }
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val payload = ByteArray(1_000) { 0x42 }
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody("audio/mpeg".toMediaType()))
                    .build()
            }
            .build()

        var simulatedFreeBytes = 10_000L
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = EpisodeDownloadManager(
            episodesDir = tempDir,
            localStore = localStore,
            appPreferences = prefs,
            networkMonitor = network,
            httpClient = client,
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            maxTotalAudioCacheBytes = 1_000L,
            minFreeSpaceBytes = 2_000L,
            usableSpaceBytesProvider = { simulatedFreeBytes },
        )

        val ep0 = QueuedEpisodeEntity(
            uuid = "ep-0",
            queuePosition = 0,
            podcastUuid = "pod-1",
            enclosureUrl = "https://cdn.example.com/ep0.mp3",
        )
        val ep1 = QueuedEpisodeEntity(
            uuid = "ep-1",
            queuePosition = 1,
            podcastUuid = "pod-1",
            enclosureUrl = "https://cdn.example.com/ep1.mp3",
        )
        localStore.replaceQueue(listOf(ep0, ep1))

        // 1. Index-0 downloads (1000 bytes), hitting maxTotalAudioCacheBytes=1000 -> ep-1 stays PENDING
        manager.downloadPendingNow()
        assertEquals(DownloadStatus.DOWNLOADED, localStore.getEpisode("ep-0")?.downloadStatus)
        assertEquals(DownloadStatus.PENDING, localStore.getEpisode("ep-1")?.downloadStatus)
        assertTrue(File(tempDir, "ep-0.audio").exists())
        assertFalse(File(tempDir, "ep-1.audio").exists())

        // 2. Even if cache already exceeds budget, index-0 is still permitted when free space >= minFreeSpaceBytes
        val epTop = QueuedEpisodeEntity(
            uuid = "ep-top",
            queuePosition = 0,
            podcastUuid = "pod-1",
            enclosureUrl = "https://cdn.example.com/ep-top.mp3",
        )
        localStore.replaceQueue(listOf(epTop, ep0.copy(queuePosition = 1), ep1.copy(queuePosition = 2)))
        manager.downloadPendingNow()
        assertEquals(DownloadStatus.DOWNLOADED, localStore.getEpisode("ep-top")?.downloadStatus)
        assertEquals(DownloadStatus.PENDING, localStore.getEpisode("ep-1")?.downloadStatus)

        // 3. When free space drops below minFreeSpaceBytes, even index-0 is skipped
        simulatedFreeBytes = 1_000L
        val epBlocked = QueuedEpisodeEntity(
            uuid = "ep-blocked",
            queuePosition = 0,
            podcastUuid = "pod-1",
            enclosureUrl = "https://cdn.example.com/ep-blocked.mp3",
        )
        localStore.replaceQueue(listOf(epBlocked))
        manager.downloadPendingNow()
        assertEquals(DownloadStatus.PENDING, localStore.getEpisode("ep-blocked")?.downloadStatus)
        assertFalse(File(tempDir, "ep-blocked.audio").exists())
    }

    @Test
    fun `cancelling download coroutine immediately cancels underlying OkHttp Call`() = runTest {
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences().apply { setWifiOnlyDownloads(false) }
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val callStarted = CountDownLatch(1)
        val callCanceled = CountDownLatch(1)

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                callStarted.countDown()
                val call = chain.call()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!call.isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(5)
                }
                if (call.isCanceled()) {
                    callCanceled.countDown()
                }
                throw IOException("Canceled")
            }
            .build()

        val idleScope = CoroutineScope(Job().apply { cancel() })
        val manager = EpisodeDownloadManager(
            episodesDir = tempDir,
            localStore = localStore,
            appPreferences = prefs,
            networkMonitor = network,
            httpClient = client,
            scope = idleScope,
            ioDispatcher = Dispatchers.IO,
            usableSpaceBytesProvider = { 10L * 1024L * 1024L * 1024L },
        )
        val ep = QueuedEpisodeEntity(
            uuid = "ep-cancel-call",
            queuePosition = 0,
            podcastUuid = "pod-1",
            enclosureUrl = "https://cdn.example.com/slow.mp3",
        )
        localStore.replaceQueue(listOf(ep))

        val dlJob = launch(Dispatchers.IO) {
            manager.downloadPendingNow()
        }
        try {
            assertTrue(callStarted.await(5, TimeUnit.SECONDS))
            dlJob.cancel()
            assertTrue(
                "Expected OkHttp call.cancel() to fire on coroutine cancel (dlJob.isCancelled=${dlJob.isCancelled}, isActive=${dlJob.isActive})",
                callCanceled.await(2, TimeUnit.SECONDS),
            )
            dlJob.join()
        } finally {
            dlJob.cancel()
        }
    }

    @Test
    fun `validates If-Range and Content-Range on 206 resume, rejects HTML error bodies, and quarantines 404 failures`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var nowMs = 5_000_000L
            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = OkHttpClient(),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )

            // 1. Mismatched Content-Range start on 206 deletes stale .part and retries cleanly without Range (sending If-Range first)
            File(tempDir, "ep-range.part").writeBytes("0123456789".encodeToByteArray())
            File(tempDir, "ep-range.part.meta").writeText("validator=\"etag-v1\"\ntotal=20\n")
            val fullPayload = "FRESH-FULL-AUDIO-BYTES".encodeToByteArray()
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes 0-9/20") // Wrong start (expected 10)
                    .setBody("0123456789"),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(fullPayload)),
            )
            localStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(
                        uuid = "ep-range",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        enclosureUrl = server.url("/ep-range.mp3").toString(),
                    ),
                ),
            )
            manager.downloadPendingNow()

            val firstReq = server.takeRequest()
            assertEquals("bytes=10-", firstReq.getHeader("Range"))
            assertEquals("\"etag-v1\"", firstReq.getHeader("If-Range"))
            val retryReq = server.takeRequest()
            assertEquals(null, retryReq.getHeader("Range"))
            assertArrayEquals(fullPayload, File(tempDir, "ep-range.audio").readBytes())
            assertFalse(File(tempDir, "ep-range.part.meta").exists())

            // 2. HTML error page returned with HTTP 200 is rejected and never saved as .audio
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/octet-stream")
                    .setBody("<!DOCTYPE html><html><body>CDN Captcha</body></html>"),
            )
            localStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(
                        uuid = "ep-html",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        enclosureUrl = server.url("/ep-html.mp3").toString(),
                    ),
                ),
            )
            manager.downloadPendingNow()
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-html")?.downloadStatus)
            assertFalse(File(tempDir, "ep-html.audio").exists())
            assertFalse(File(tempDir, "ep-html.part").exists())
            server.takeRequest()

            // 3. HTTP 404 applies 24h quarantine (reconcile after 1h stays FAILED; manual reset retries)
            server.enqueue(MockResponse().setResponseCode(404))
            localStore.replaceQueue(
                listOf(
                    QueuedEpisodeEntity(
                        uuid = "ep-404",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        enclosureUrl = server.url("/ep-404.mp3").toString(),
                    ),
                ),
            )
            manager.downloadPendingNow()
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-404")?.downloadStatus)
            server.takeRequest()

            nowMs += 60 * 60_000L // +1h < 24h quarantine
            manager.reconcileWithQueue(localStore.getQueue())
            runCurrent()
            advanceUntilIdle()
            runCurrent()
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-404")?.downloadStatus)
            assertEquals(null, server.takeRequest(10, TimeUnit.MILLISECONDS))
        }

    @Test
    fun `HTTP 200 full restart without ETag, Last-Modified, or Content-Length clears stale part meta`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val recordedIfRangeHeaders = mutableListOf<String?>()
        val recordedRangeHeaders = mutableListOf<String?>()
        var requestIndex = 0
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                recordedIfRangeHeaders += req.header("If-Range")
                recordedRangeHeaders += req.header("Range")
                if (requestIndex++ == 0) {
                    val stream = object : InputStream() {
                        private var step = 0
                        override fun read(): Int = 0
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            return when (step++) {
                                0 -> {
                                    val chunk = minOf(len, 64)
                                    java.util.Arrays.fill(b, off, off + chunk, 'A'.code.toByte())
                                    network.setState(isConnected = false, isUnmeteredWifi = false)
                                    chunk
                                }
                                else -> -1
                            }
                        }
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            object : ResponseBody() {
                                override fun contentType() = "audio/mpeg".toMediaType()
                                override fun contentLength(): Long = -1L
                                override fun source(): BufferedSource = stream.source().buffer()
                            },
                        )
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .addHeader("Content-Range", "bytes 64-99/100")
                        .body(ByteArray(36) { 'B'.code.toByte() }.toResponseBody("audio/mpeg".toMediaType()))
                        .build()
                }
            }
            .build()

        val manager = EpisodeDownloadManager(
            episodesDir = tempDir,
            localStore = localStore,
            appPreferences = prefs,
            networkMonitor = network,
            httpClient = client,
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        File(tempDir, "ep-reset.part").writeBytes("OLD-PART".encodeToByteArray())
        File(tempDir, "ep-reset.part.meta").writeText("validator=\"etag-old\"\ntotal=100\n")
        localStore.replaceQueue(
            listOf(
                QueuedEpisodeEntity(
                    uuid = "ep-reset",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-reset.mp3",
                ),
            ),
        )

        manager.downloadPendingNow()

        assertEquals(listOf("\"etag-old\""), recordedIfRangeHeaders)
        assertEquals(listOf("bytes=8-"), recordedRangeHeaders)
        assertFalse(File(tempDir, "ep-reset.part.meta").exists())
        assertEquals(64L, File(tempDir, "ep-reset.part").length())
        assertEquals(DownloadStatus.PENDING, localStore.getEpisode("ep-reset")?.downloadStatus)

        network.setState(isConnected = true, isUnmeteredWifi = true)
        manager.downloadPendingNow()

        assertEquals(listOf("\"etag-old\"", null), recordedIfRangeHeaders)
        assertEquals(listOf("bytes=8-", "bytes=64-"), recordedRangeHeaders)
        assertEquals(DownloadStatus.DOWNLOADED, localStore.getEpisode("ep-reset")?.downloadStatus)
        assertEquals(100L, File(tempDir, "ep-reset.audio").length())
    }

    @Test
    fun `cancelling in-flight download and immediately re-queueing exits cleanly without FAILED and downloads cleanly`() =
        runBlocking {
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val firstRequestEntered = CountDownLatch(1)
            val firstCallCancelled = CountDownLatch(1)
            val requestCount = java.util.concurrent.atomic.AtomicInteger(0)
            val recordedStatuses = java.util.concurrent.CopyOnWriteArrayList<DownloadStatus>()
            val observingStore = object : PodcastLocalStore by localStore {
                override suspend fun updateDownloadState(
                    uuid: String,
                    status: DownloadStatus,
                    progressPct: Int,
                    localAudioPath: String?,
                ) {
                    if (uuid == "ep-requeue") {
                        recordedStatuses.add(status)
                    }
                    localStore.updateDownloadState(uuid, status, progressPct, localAudioPath)
                }
            }

            val server = okhttp3.mockwebserver.MockWebServer()
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    val callNum = requestCount.incrementAndGet()
                    return if (callNum == 1) {
                        firstRequestEntered.countDown()
                        // Slow throttled response so deleteEpisodeFiles cancels it mid-flight
                        okhttp3.mockwebserver.MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "audio/mpeg")
                            .setBody(okio.Buffer().write(ByteArray(128 * 1024) { 'A'.code.toByte() }))
                            .throttleBody(1024, 500, TimeUnit.MILLISECONDS)
                    } else {
                        okhttp3.mockwebserver.MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "audio/mpeg")
                            .setBody(okio.Buffer().write(ByteArray(2048) { 'B'.code.toByte() }))
                    }
                }
            }
            server.start()

            val client = OkHttpClient.Builder()
                .eventListener(
                    object : okhttp3.EventListener() {
                        override fun canceled(call: okhttp3.Call) {
                            firstCallCancelled.countDown()
                        }
                    },
                )
                .build()

            val testJob = Job()
            val testScope = CoroutineScope(testJob + Dispatchers.IO)
            try {
                val manager = EpisodeDownloadManager(
                    episodesDir = tempDir,
                    localStore = observingStore,
                    appPreferences = prefs,
                    networkMonitor = network,
                    httpClient = client,
                    scope = testScope,
                    ioDispatcher = Dispatchers.IO,
                )

                val ep = QueuedEpisodeEntity(
                    uuid = "ep-requeue",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = server.url("/ep-requeue.mp3").toString(),
                )
                localStore.replaceQueue(listOf(ep))
                manager.reconcileWithQueue(listOf(ep))

                assertTrue("First download request should start", firstRequestEntered.await(3, TimeUnit.SECONDS))
                // Cancel & delete files, then immediately re-queue the exact same UUID
                manager.deleteEpisodeFiles("ep-requeue")
                localStore.replaceQueue(listOf(ep))
                manager.reconcileWithQueue(listOf(ep))

                assertTrue("Expected active OkHttp call to be cancelled immediately", firstCallCancelled.await(3, TimeUnit.SECONDS))

                kotlinx.coroutines.withTimeout(5_000L) {
                    localStore.observeQueue().first { queue ->
                        queue.firstOrNull { it.uuid == "ep-requeue" }?.downloadStatus == DownloadStatus.DOWNLOADED
                    }
                }
                assertFalse(
                    "Cancelled in-flight attempt must never mark re-queued episode FAILED; saw $recordedStatuses",
                    DownloadStatus.FAILED in recordedStatuses,
                )
                assertEquals(2048L, File(tempDir, "ep-requeue.audio").length())
            } finally {
                testJob.cancel()
                server.shutdown()
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test
    fun `reconcileWithQueue arriving while draining pass is exiting after cancel schedules rerun and downloads cleanly`() =
        runBlocking {
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val firstRequestEntered = CountDownLatch(1)
            val cancelRequested = AtomicBoolean(false)
            val cleanupFinished = AtomicBoolean(false)
            val inDrainExitWindow = CountDownLatch(1)
            val allowDrainExit = CountDownLatch(1)
            val requestCount = java.util.concurrent.atomic.AtomicInteger(0)

            val observingStore = object : PodcastLocalStore by localStore {
                override suspend fun updateDownloadState(
                    uuid: String,
                    status: DownloadStatus,
                    progressPct: Int,
                    localAudioPath: String?,
                ) {
                    localStore.updateDownloadState(uuid, status, progressPct, localAudioPath)
                    if (uuid == "ep-rerun" && cancelRequested.get() && status == DownloadStatus.PENDING) {
                        cleanupFinished.set(true)
                    }
                }

                override suspend fun getQueue(): List<QueuedEpisodeEntity> {
                    if (cleanupFinished.compareAndSet(true, false)) {
                        inDrainExitWindow.countDown()
                        allowDrainExit.await(3, TimeUnit.SECONDS)
                    }
                    return localStore.getQueue()
                }
            }

            val testServer = okhttp3.mockwebserver.MockWebServer()
            testServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    return if (requestCount.incrementAndGet() == 1) {
                        firstRequestEntered.countDown()
                        okhttp3.mockwebserver.MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "audio/mpeg")
                            .setBody(okio.Buffer().write(ByteArray(128 * 1024) { 'A'.code.toByte() }))
                            .throttleBody(1024, 500, TimeUnit.MILLISECONDS)
                    } else {
                        okhttp3.mockwebserver.MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "audio/mpeg")
                            .setBody(okio.Buffer().write(ByteArray(1024) { 'C'.code.toByte() }))
                    }
                }
            }
            testServer.start()

            val client = OkHttpClient.Builder().build()
            val testJob = Job()
            val testScope = CoroutineScope(testJob + Dispatchers.IO)
            try {
                val manager = EpisodeDownloadManager(
                    episodesDir = tempDir,
                    localStore = observingStore,
                    appPreferences = prefs,
                    networkMonitor = network,
                    httpClient = client,
                    scope = testScope,
                    ioDispatcher = Dispatchers.IO,
                )

                val ep = QueuedEpisodeEntity(
                    uuid = "ep-rerun",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = testServer.url("/ep-rerun.mp3").toString(),
                )
                localStore.replaceQueue(listOf(ep))
                manager.reconcileWithQueue(listOf(ep))

                assertTrue("First request should start", firstRequestEntered.await(3, TimeUnit.SECONDS))
                // Trigger deleteEpisodeFiles first and wait until cleanupCancelledAttempt finishes
                // and drainPendingDownloads loops back to getQueue() while downloadQueueJob is still active.
                cancelRequested.set(true)
                manager.deleteEpisodeFiles("ep-rerun")
                assertTrue(
                    "Drain worker should reach post-cancel loop check before exiting",
                    inDrainExitWindow.await(3, TimeUnit.SECONDS),
                )

                // Now re-queue while downloadQueueJob is still active and exiting its first pass.
                localStore.replaceQueue(listOf(ep))
                manager.reconcileWithQueue(listOf(ep))
                allowDrainExit.countDown()

                kotlinx.coroutines.withTimeout(5_000L) {
                    localStore.observeQueue().first { queue ->
                        queue.firstOrNull { it.uuid == "ep-rerun" }?.downloadStatus == DownloadStatus.DOWNLOADED
                    }
                }
                assertEquals(1024L, File(tempDir, "ep-rerun.audio").length())
            } finally {
                allowDrainExit.countDown()
                testJob.cancel()
                testServer.shutdown()
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test
    fun `deleteEpisodeFiles stays cancelled across queued drain rerun until an explicit subsequent reconcileWithQueue`() =
        runBlocking {
            val ep1ChunkRead = CountDownLatch(1)
            val allowEp1Continue = CountDownLatch(1)
            val ep2Downloaded = AtomicBoolean(false)
            val rerunPassCheckedQueue = CountDownLatch(1)
            val ep1Attempts = java.util.concurrent.atomic.AtomicInteger(0)
            val ep2Payload = "EP2-PAYLOAD".encodeToByteArray()

            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (chain.request().url.encodedPath == "/ep-1.mp3") {
                        val attempt = ep1Attempts.incrementAndGet()
                        val stream = object : InputStream() {
                            private var step = 0
                            override fun read(): Int = 0
                            override fun read(b: ByteArray, off: Int, len: Int): Int = when (step++) {
                                0 -> {
                                    if (attempt == 1) {
                                        ep1ChunkRead.countDown()
                                    }
                                    minOf(len, 256)
                                }
                                1 -> {
                                    if (attempt == 1) {
                                        allowEp1Continue.await(2, TimeUnit.SECONDS)
                                    }
                                    minOf(len, 256)
                                }
                                else -> -1
                            }
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                object : ResponseBody() {
                                    override fun contentType() = "audio/mpeg".toMediaType()
                                    override fun contentLength(): Long = 512L
                                    override fun source(): BufferedSource = stream.source().buffer()
                                },
                            )
                            .build()
                    } else {
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(ep2Payload.toResponseBody("audio/mpeg".toMediaType()))
                            .build()
                    }
                }
                .build()

            val baseStore = InMemoryPodcastLocalStore()
            val postEp2QueueReads = java.util.concurrent.atomic.AtomicInteger(0)
            val localStore = object : PodcastLocalStore by baseStore {
                override suspend fun updateDownloadState(
                    uuid: String,
                    status: DownloadStatus,
                    progressPct: Int,
                    localAudioPath: String?,
                ) {
                    baseStore.updateDownloadState(uuid, status, progressPct, localAudioPath)
                    if (uuid == "ep-2" && status == DownloadStatus.DOWNLOADED) {
                        ep2Downloaded.set(true)
                    }
                }

                override suspend fun getQueue(): List<QueuedEpisodeEntity> {
                    val queue = baseStore.getQueue()
                    if (ep2Downloaded.get() && postEp2QueueReads.incrementAndGet() >= 2) {
                        // Read #1 ends pass 1; read #2 runs inside the queued pass 2 rerun.
                        rerunPassCheckedQueue.countDown()
                    }
                    return queue
                }
            }
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val testJob = Job()
            val testScope = CoroutineScope(testJob + Dispatchers.IO)
            try {
                val manager = EpisodeDownloadManager(
                    episodesDir = tempDir,
                    localStore = localStore,
                    appPreferences = prefs,
                    networkMonitor = network,
                    httpClient = client,
                    scope = testScope,
                    ioDispatcher = Dispatchers.IO,
                )

                val ep1 = QueuedEpisodeEntity(
                    uuid = "ep-1",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-1.mp3",
                )
                val ep2 = QueuedEpisodeEntity(
                    uuid = "ep-2",
                    queuePosition = 1,
                    podcastUuid = "pod-1",
                    enclosureUrl = "https://cdn.example.com/ep-2.mp3",
                )
                localStore.replaceQueue(listOf(ep1, ep2))
                manager.reconcileWithQueue(listOf(ep1, ep2))
                assertTrue(ep1ChunkRead.await(2, TimeUnit.SECONDS))

                // A second reconcileWithQueue while ep-1 is in flight sets drainRerunRequested = true.
                manager.reconcileWithQueue(listOf(ep1, ep2))

                // Cancelling ep-1 must keep ep-1 skipped across the already-queued rerun pass while ep-2 finishes.
                manager.deleteEpisodeFiles("ep-1")
                allowEp1Continue.countDown()

                kotlinx.coroutines.withTimeout(2_000L) {
                    localStore.observeQueue().first { queue ->
                        queue.firstOrNull { it.uuid == "ep-2" }?.downloadStatus == DownloadStatus.DOWNLOADED
                    }
                }
                assertTrue(
                    "Expected queued rerun pass to inspect queue after ep-2 finished",
                    rerunPassCheckedQueue.await(2, TimeUnit.SECONDS),
                )
                assertEquals(1, ep1Attempts.get())
                assertFalse(File(tempDir, "ep-1.audio").exists())
                assertFalse(File(tempDir, "ep-1.part").exists())

                // Explicitly re-queueing ep-1 later clears cancellation and downloads it cleanly.
                localStore.replaceQueue(listOf(ep1, ep2))
                manager.reconcileWithQueue(listOf(ep1, ep2))
                kotlinx.coroutines.withTimeout(2_000L) {
                    localStore.observeQueue().first { queue ->
                        queue.firstOrNull { it.uuid == "ep-1" }?.downloadStatus == DownloadStatus.DOWNLOADED
                    }
                }
                assertEquals(2, ep1Attempts.get())
                assertTrue(File(tempDir, "ep-1.audio").exists())
                testJob.cancelAndJoin()
            } finally {
                allowEp1Continue.countDown()
                testJob.cancel()
            }
        }
}
