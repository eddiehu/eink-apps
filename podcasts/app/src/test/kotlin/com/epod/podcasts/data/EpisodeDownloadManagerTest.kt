package com.epod.podcasts.data

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeDownloadManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = Files.createTempDirectory("epod-dl-test").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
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
            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = OkHttpClient(),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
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

            assertEquals(1, server.requestCount)
            assertEquals(DownloadStatus.FAILED, localStore.getEpisode("ep-recover")?.downloadStatus)

            // 2. Next reconcileWithQueue resets FAILED -> PENDING and downloads cleanly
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
        }

    @Test
    fun `SafeKey confines path traversal IDs inside episodesDir while preserving standard UUID stems`() {
        assertEquals("ep-1", SafeKey.toSafeFileStem("ep-1"))
        assertEquals("A", SafeKey.toSafeFileStem("A"))

        val hashedTraversal = SafeKey.toSafeFileStem("../../etc/passwd")
        assertTrue(hashedTraversal.startsWith("id_"))
        assertFalse(hashedTraversal.contains("/"))
        assertFalse(hashedTraversal.contains(".."))

        val resolved = SafeKey.resolveChildFile(tempDir, "../evil", ".audio")
        assertEquals(tempDir.canonicalFile, resolved.canonicalFile.parentFile)
        assertNotEquals("../evil.audio", resolved.name)
    }
}
