package com.epod.podcasts.data

import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterExtractorAndShowNotesTest {

    @Test
    fun `parses synthetic MP3 ID3v2_3 CHAP frames with TIT2 titles and WXXX URLs`() {
        val chap1 = buildId3v23ChapFrame(
            elementId = "chp0",
            startMs = 0L,
            endMs = 95_000L,
            title = "Cold Open",
            url = "https://example.com/intro",
        )
        val chap2 = buildId3v23ChapFrame(
            elementId = "chp1",
            startMs = 95_000L,
            endMs = 420_000L,
            title = "Main Discussion",
            url = null,
        )
        val mp3Bytes = buildId3v23Tag(listOf(chap2, chap1)) + ByteArray(64) { 0xFF.toByte() }

        val chapters = BinaryMediaChapterParser.parseBytes("ep-mp3", mp3Bytes)
        assertEquals(2, chapters.size)

        assertEquals(0, chapters[0].chapterIndex)
        assertEquals(0L, chapters[0].startTimeMs)
        assertEquals(95_000L, chapters[0].endTimeMs)
        assertEquals("Cold Open", chapters[0].title)
        assertEquals("https://example.com/intro", chapters[0].url)
        assertEquals(ChapterSource.EMBEDDED_ID3, chapters[0].source)

        assertEquals(1, chapters[1].chapterIndex)
        assertEquals(95_000L, chapters[1].startTimeMs)
        assertEquals(420_000L, chapters[1].endTimeMs)
        assertEquals("Main Discussion", chapters[1].title)
    }

    @Test
    fun `parses synthetic M4A chpl chapter atom inside moov udta hierarchy`() {
        val chplPayload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeByte(1) // version = 1
            out.writeByte(0) // flags
            out.writeByte(0)
            out.writeByte(0)
            out.writeInt(0) // 4-byte reserved in v1
            out.writeByte(2) // 2 chapters

            // Chapter 0: 0.0s (0 * 10,000 in 100ns units)
            out.writeLong(0L)
            val t0 = "Prologue".toByteArray(StandardCharsets.UTF_8)
            out.writeByte(t0.size)
            out.write(t0)

            // Chapter 1: 125.5s (125,500 ms * 10,000 = 1,255,000,000 in 100ns units)
            out.writeLong(1_255_000_000L)
            val t1 = "Act I: The Republic".toByteArray(StandardCharsets.UTF_8)
            out.writeByte(t1.size)
            out.write(t1)
        }.toByteArray()

        val ftyp = mp4Box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(StandardCharsets.ISO_8859_1))
        val chpl = mp4Box("chpl", chplPayload)
        val udta = mp4Box("udta", chpl)
        val moov = mp4Box("moov", udta)
        val mdat = mp4Box("mdat", ByteArray(32))
        val m4aBytes = ftyp + moov + mdat

        val chapters = BinaryMediaChapterParser.parseBytes("ep-m4a", m4aBytes)
        assertEquals(2, chapters.size)
        assertEquals(0L, chapters[0].startTimeMs)
        assertEquals(125_500L, chapters[0].endTimeMs)
        assertEquals("Prologue", chapters[0].title)
        assertEquals(ChapterSource.EMBEDDED_MP4, chapters[0].source)

        assertEquals(125_500L, chapters[1].startTimeMs)
        assertEquals("Act I: The Republic", chapters[1].title)
    }

    @Test
    fun `ChapterExtractor resolves Tier 1 Podcasting 2_0 JSON and falls back to Tier 2 audio file`() = runTest {
        val tempDir = Files.createTempDirectory("epod-chap-test").toFile()
        try {
            val localStore = InMemoryPodcastLocalStore()
            val fakeApi = object : PocketCastsApi {
                var showNotes: ShowNotesResponse? = ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-1",
                        episodes = listOf(
                            ShowNotesEpisodeDto(
                                uuid = "ep-tier1",
                                showNotes = "<h2>Notes</h2><p>Jump to 04:15 or 1:02:03!</p>",
                                chaptersUrl = "https://cdn.example.com/ep-tier1-chapters.json",
                            ),
                            ShowNotesEpisodeDto(
                                uuid = "ep-tier2",
                                showNotes = "<p>Embedded chapters episode</p>",
                            ),
                        ),
                    ),
                )

                override suspend fun login(email: String, password: String): AuthSession =
                    error("unused")
                override suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult =
                    UpNextSyncResult.NotModified
                override suspend fun updateEpisodeProgress(request: EpisodeSyncRequest) = Unit
                override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> =
                    emptyList()
                override suspend fun fetchPodcastMetadata(
                    podcastUuid: String,
                    episodeUuid: String?,
                ): PodcastCacheInfoDto? = null
                override suspend fun fetchPodcastShowNotes(podcastUuid: String): ShowNotesResponse? = showNotes
                override suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto> =
                    listOf(
                        PodcastIndexChapterDto(startTime = 0.0, title = "Intro"),
                        PodcastIndexChapterDto(startTime = 60.0, title = "Hidden Ad", toc = false),
                        PodcastIndexChapterDto(startTime = 180.5, title = "Deep Dive"),
                    )
                override suspend fun fetchRawBytes(url: String): ByteArray = ByteArray(0)
                override fun podcastArtworkUrl(podcastUuid: String, size: Int): String = ""
            }

            val extractor = ChapterExtractor(api = fakeApi, localStore = localStore)

            // Tier 1 test (filters out toc=false, converts seconds to ms)
            val ep1 = QueuedEpisodeEntity(uuid = "ep-tier1", queuePosition = 0, podcastUuid = "pod-1")
            localStore.replaceQueue(listOf(ep1))
            val result1 = extractor.loadNotesAndChapters(ep1)
            assertEquals(2, result1.chapters.size)
            assertEquals("Intro", result1.chapters[0].title)
            assertEquals(180_500L, result1.chapters[1].startTimeMs)
            assertEquals("Deep Dive", result1.chapters[1].title)
            assertEquals(2, result1.showNotes.allTimestamps.size)
            assertEquals(255_000L, result1.showNotes.allTimestamps[0].positionMs)
            assertEquals(3_723_000L, result1.showNotes.allTimestamps[1].positionMs)

            // Tier 2 fallback test when Podcasting 2.0 JSON has no chapters
            val mp3File = File(tempDir, "ep-tier2.audio")
            val mp3Bytes = buildId3v23Tag(
                listOf(buildId3v23ChapFrame("c0", 0L, 30_000L, "Embedded MP3 Intro", null)),
            )
            mp3File.writeBytes(mp3Bytes)

            val ep2 = QueuedEpisodeEntity(
                uuid = "ep-tier2",
                queuePosition = 1,
                podcastUuid = "pod-1",
                localAudioPath = mp3File.absolutePath,
                downloadStatus = DownloadStatus.DOWNLOADED,
            )
            localStore.upsertEpisode(ep2)

            val result2 = extractor.loadNotesAndChapters(ep2)
            assertEquals(1, result2.chapters.size)
            assertEquals("Embedded MP3 Intro", result2.chapters[0].title)
            assertEquals(ChapterSource.EMBEDDED_ID3, result2.chapters[0].source)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ShowNotesParser strips scripts, formats bullets, and extracts valid timestamps only`() {
        val html = """
            <style>body { color: red; }</style>
            <script>alert('xss');</script>
            <h3>Episode Highlights &amp; Links</h3>
            <ul>
              <li>00:45 &mdash; Opening remarks</li>
              <li>12:30 Roman Senate debate (see https://pca.st/12:34/ignore)</li>
              <li>1:05:20 Final verdict &amp; Q&#38;A (not 99:99 invalid)</li>
            </ul>
        """.trimIndent()

        val parsed = ShowNotesParser.parse(html)
        assertEquals(4, parsed.blocks.size)
        assertTrue(parsed.blocks[0].isHeading)
        assertEquals("Episode Highlights & Links", parsed.blocks[0].text)
        assertTrue(parsed.blocks[1].isBullet)
        assertTrue(parsed.blocks[1].text.startsWith("• 00:45 — Opening remarks"))

        val timestamps = parsed.allTimestamps
        assertEquals(listOf("00:45", "12:30", "1:05:20"), timestamps.map { it.label })
        assertEquals(listOf(45_000L, 750_000L, 3_920_000L), timestamps.map { it.positionMs })
    }

    @Test
    fun `MonochromeLuminanceConverter preserves black-white endpoints and grayscale RGB equality`() {
        assertEquals(0, MonochromeLuminanceConverter.rgbToCarta1300Gray(0, 0, 0))
        assertEquals(255, MonochromeLuminanceConverter.rgbToCarta1300Gray(255, 255, 255))

        val argb = (0xE0 shl 24) or (200 shl 16) or (100 shl 8) or 50
        val mono = MonochromeLuminanceConverter.argbToMonochromeArgb(argb)
        val a = mono ushr 24
        val r = (mono shr 16) and 0xFF
        val g = (mono shr 8) and 0xFF
        val b = mono and 0xFF
        assertEquals(0xE0, a)
        assertEquals(r, g)
        assertEquals(g, b)
        assertTrue(r in 1..254)
    }

    // =========================================================================
    // Test Binary Builders
    // =========================================================================

    private fun buildId3v23Tag(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream().apply {
            frames.forEach { write(it) }
        }.toByteArray()
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 3 // ID3v2.3
        header[4] = 0
        header[5] = 0
        val size = body.size
        header[6] = ((size ushr 21) and 0x7F).toByte()
        header[7] = ((size ushr 14) and 0x7F).toByte()
        header[8] = ((size ushr 7) and 0x7F).toByte()
        header[9] = (size and 0x7F).toByte()
        return header + body
    }

    private fun buildId3v23ChapFrame(
        elementId: String,
        startMs: Long,
        endMs: Long,
        title: String,
        url: String?,
    ): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write(elementId.toByteArray(StandardCharsets.ISO_8859_1))
            out.writeByte(0)
            out.writeInt(startMs.toInt())
            out.writeInt(endMs.toInt())
            out.writeInt(-1)
            out.writeInt(-1)

            // TIT2 UTF-8 sub-frame
            val titlePayload = byteArrayOf(3) + title.toByteArray(StandardCharsets.UTF_8)
            out.write(id3v23Frame("TIT2", titlePayload))

            if (url != null) {
                val wxxxPayload = byteArrayOf(0, 0) + url.toByteArray(StandardCharsets.ISO_8859_1)
                out.write(id3v23Frame("WXXX", wxxxPayload))
            }
        }.toByteArray()
        return id3v23Frame("CHAP", payload)
    }

    private fun id3v23Frame(id: String, payload: ByteArray): ByteArray {
        return ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write(id.toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(payload.size)
            out.writeShort(0) // flags
            out.write(payload)
        }.toByteArray()
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        return ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeInt(8 + payload.size)
            out.write(type.toByteArray(StandardCharsets.ISO_8859_1))
            out.write(payload)
        }.toByteArray()
    }
}
