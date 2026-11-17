package com.epod.podcasts.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            val scope = TestScope(dispatcher)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val manager = EpisodeDownloadManager(
                episodesDir = tempDir,
                localStore = localStore,
                appPreferences = prefs,
                networkMonitor = network,
                httpClient = OkHttpClient(),
                scope = scope,
                ioDispatcher = dispatcher,
            )

            // Seed an orphaned audio file and a partial .part file for ep-1
            val orphanAudio = File(tempDir, "orphan-ep.audio").apply { writeBytes(byteArrayOf(9, 9, 9)) }
            val orphanPart = File(tempDir, "orphan-ep-2.part").apply { writeBytes(byteArrayOf(1, 2)) }

            val fullEp1Bytes = "ABCDEFGHIJ0123456789".encodeToByteArray()
            val fullEp2Bytes = "SECOND-EPISODE-AUDIO-PAYLOAD".encodeToByteArray()
            // Write first 10 bytes of ep-1 to .part to verify Range: bytes=10- resume!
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

            // Orphaned files were pruned immediately
            assertFalse(orphanAudio.exists())
            assertFalse(orphanPart.exists())

            // Verify Range header was sent for ep-1
            val req1 = server.takeRequest()
            assertEquals("/ep-1.mp3", req1.path)
            assertEquals("bytes=10-", req1.getHeader("Range"))

            val req2 = server.takeRequest()
            assertEquals("/ep-2.mp3", req2.path)

            // Verify final atomic .audio files & DB state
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

            // Remove ep-1 from queue -> reconcile prunes ep-1.audio immediately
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
        val scope = TestScope(dispatcher)
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
        // Connected on metered cellular (isUnmeteredWifi = false)
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))

        val manager = EpisodeDownloadManager(
            episodesDir = tempDir,
            localStore = localStore,
            appPreferences = prefs,
            networkMonitor = network,
            httpClient = OkHttpClient(),
            scope = scope,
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
}
