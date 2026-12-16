package com.epod.podcasts.data

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.ui.screens.ShowNotesBlockMeasurer
import com.epod.podcasts.ui.screens.ShowNotesLineLayout
import com.epod.podcasts.ui.screens.buildShowNotesAnnotatedString
import com.epod.podcasts.ui.screens.paginateShowNotesBlocksWithMeasurer
import com.epod.podcasts.ui.screens.sliceBlockRangeWithTimestamps
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `parses ID3v2_4 synchsafe CHAP frames with UTF-16 TIT2 and WOAR URL`() {
        val utf16Title = byteArrayOf(1) + "Chapter UTF-16".toByteArray(StandardCharsets.UTF_16)
        val woarUrl = "https://example.org/chapter-link".toByteArray(StandardCharsets.ISO_8859_1)

        val chapPayload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("c24\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(15_000)
            out.writeInt(75_000)
            out.writeInt(-1)
            out.writeInt(-1)
            out.write(id3v24Frame("TIT2", utf16Title))
            out.write(id3v24Frame("WOAR", woarUrl))
        }.toByteArray()

        val tag = buildId3Tag(majorVersion = 4, flags = 0, frames = listOf(id3v24Frame("CHAP", chapPayload)))
        val chapters = BinaryMediaChapterParser.parseBytes("ep-v24", tag)

        assertEquals(1, chapters.size)
        assertEquals(15_000L, chapters[0].startTimeMs)
        assertEquals(75_000L, chapters[0].endTimeMs)
        assertEquals("Chapter UTF-16", chapters[0].title)
        assertEquals("https://example.org/chapter-link", chapters[0].url)
    }

    @Test
    fun `parses synthetic M4A chpl v1 and v0 inside moov udta meta hierarchy`() {
        // Part 1: v1 inside moov -> udta
        val chplV1Payload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeByte(1) // version = 1
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0)
            out.writeInt(0) // 4-byte reserved in v1
            out.writeByte(2)

            out.writeLong(0L)
            val t0 = "Prologue".toByteArray(StandardCharsets.UTF_8)
            out.writeByte(t0.size)
            out.write(t0)

            out.writeLong(1_255_000_000L)
            val t1 = "Act I: The Republic".toByteArray(StandardCharsets.UTF_8)
            out.writeByte(t1.size)
            out.write(t1)
        }.toByteArray()

        val ftyp = mp4Box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(StandardCharsets.ISO_8859_1))
        val m4aV1 = ftyp + mp4Box("moov", mp4Box("udta", mp4Box("chpl", chplV1Payload))) + mp4Box("mdat", ByteArray(16))

        val v1Chapters = BinaryMediaChapterParser.parseBytes("ep-m4a-v1", m4aV1)
        assertEquals(2, v1Chapters.size)
        assertEquals(0L, v1Chapters[0].startTimeMs)
        assertEquals(125_500L, v1Chapters[0].endTimeMs)
        assertEquals("Prologue", v1Chapters[0].title)
        assertEquals(ChapterSource.EMBEDDED_MP4, v1Chapters[0].source)
        assertEquals("Act I: The Republic", v1Chapters[1].title)

        // Part 2: v0 inside moov -> udta -> meta (4-byte FullBox header skipped before child chpl!)
        val chplV0Payload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeByte(0) // version = 0
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0) // 1-byte reserved in v0
            out.writeInt(1) // 4-byte uint32 count in v0
            out.writeLong(600_000_000L) // 60,000 ms
            val titleBytes = "Meta FullBox Chapter".toByteArray(StandardCharsets.UTF_8)
            out.writeByte(titleBytes.size)
            out.write(titleBytes)
        }.toByteArray()

        val metaPayload = ByteArray(4) + mp4Box("chpl", chplV0Payload) // 4-byte FullBox version/flags + child box
        val m4aV0 = ftyp + mp4Box("moov", mp4Box("udta", mp4Box("meta", metaPayload)))
        val v0Chapters = BinaryMediaChapterParser.parseBytes("ep-m4a-v0", m4aV0)
        assertEquals(1, v0Chapters.size)
        assertEquals(60_000L, v0Chapters[0].startTimeMs)
        assertEquals("Meta FullBox Chapter", v0Chapters[0].title)
    }

    @Test(timeout = 1_000L)
    fun `rejects malformed 32-bit subSize, extended header overflow, MP4 64-bit overflow, and deep nesting without hanging`() {
        // 1. ID3v2.3 CHAP with subSize = 0xFFFF_FFF6 (-10 signed Int) -> previously looped infinitely!
        val maliciousChapPayload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("evil\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(0)
            out.writeInt(10_000)
            out.writeInt(-1)
            out.writeInt(-1)
            out.write("TIT2".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(0xFFFF_FFF6.toInt()) // Unsigned 4294967286L, signed -10
            out.writeShort(0)
            out.write(ByteArray(16))
        }.toByteArray()
        val maliciousId3 = buildId3v23Tag(listOf(id3v23Frame("CHAP", maliciousChapPayload)))
        val parsedMaliciousChap = BinaryMediaChapterParser.parseBytes("ep-evil-sub", maliciousId3)
        assertEquals(1, parsedMaliciousChap.size) // Stops sub-frame loop immediately and returns default chapter title

        // 2. ID3v2.3 extended header with extSize = 0xFFFF_FFFE -> returns emptyList() cleanly
        val extOverflowBody = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeInt(0xFFFF_FFFE.toInt())
            out.write(ByteArray(32))
        }.toByteArray()
        val extOverflowTag = buildId3Tag(majorVersion = 3, flags = 0x40, frames = listOf(extOverflowBody))
        assertTrue(BinaryMediaChapterParser.parseBytes("ep-evil-ext", extOverflowTag).isEmpty())

        // 3. MP4 box with 64-bit largesize = Long.MAX_VALUE -> overflow-safe bounds check returns emptyList()
        val ftyp = mp4Box("ftyp", "M4A \u0000\u0000\u0000\u0000".toByteArray(StandardCharsets.ISO_8859_1))
        val overflowMoov = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeInt(1) // size32 == 1 -> 64-bit largesize follows
            out.write("moov".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeLong(Long.MAX_VALUE)
            out.write(ByteArray(16))
        }.toByteArray()
        assertTrue(BinaryMediaChapterParser.parseBytes("ep-evil-mp4", ftyp + overflowMoov).isEmpty())

        // 4. MP4 container nested deeper than MAX_MP4_BOX_DEPTH (24 > 16) -> bounded recursion returns emptyList()
        var nested = mp4Box(
            "chpl",
            byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 'X'.code.toByte()),
        )
        repeat(24) {
            nested = mp4Box("udta", nested)
        }
        val deepM4a = ftyp + mp4Box("moov", nested)
        assertTrue(BinaryMediaChapterParser.parseBytes("ep-deep-mp4", deepM4a).isEmpty())
    }

    @Test
    fun `ChapterExtractor caches sibling episode notes, stores empty-notes sentinel, and keeps Tier 1 precedence over Tier 2`() =
        runTest {
            val tempDir = Files.createTempDirectory("epod-chap-test").toFile()
            try {
                val localStore = InMemoryPodcastLocalStore()
                val fakeApi = FakePocketCastsApi().apply {
                    showNotesResponse = ShowNotesResponse(
                        podcast = ShowNotesPodcastDto(
                            uuid = "pod-1",
                            episodes = listOf(
                                ShowNotesEpisodeDto(
                                    uuid = "ep-tier1",
                                    showNotes = "<h2>Notes</h2><p>Jump to 04:15 or 1:02:03!</p>",
                                    chaptersUrl = "https://cdn.example.com/ep-tier1-chapters.json",
                                ),
                                ShowNotesEpisodeDto(
                                    uuid = "ep-sibling",
                                    showNotes = "<p>Sibling episode notes cached in same batch!</p>",
                                ),
                                ShowNotesEpisodeDto(
                                    uuid = "ep-empty-notes",
                                    showNotes = "",
                                ),
                            ),
                        ),
                    )
                    chaptersJsonList = listOf(
                        PodcastIndexChapterDto(startTime = 0.0, title = "Intro"),
                        PodcastIndexChapterDto(startTime = 60.0, title = "Hidden Ad", toc = false),
                        PodcastIndexChapterDto(startTime = 180.5, title = "Deep Dive"),
                    )
                }

                val extractor = ChapterExtractor(api = fakeApi, localStore = localStore)

                val mp3File = File(tempDir, "ep-empty-notes.audio")
                mp3File.writeBytes(
                    buildId3v23Tag(listOf(buildId3v23ChapFrame("c0", 0L, 30_000L, "Embedded MP3 Intro", null))),
                )

                val ep1 = QueuedEpisodeEntity(uuid = "ep-tier1", queuePosition = 0, podcastUuid = "pod-1")
                val epSibling = QueuedEpisodeEntity(uuid = "ep-sibling", queuePosition = 1, podcastUuid = "pod-1")
                val epEmpty = QueuedEpisodeEntity(
                    uuid = "ep-empty-notes",
                    queuePosition = 2,
                    podcastUuid = "pod-1",
                    localAudioPath = mp3File.absolutePath,
                    downloadStatus = DownloadStatus.DOWNLOADED,
                )
                localStore.replaceQueue(listOf(ep1, epSibling, epEmpty))

                // 1. Open ep1 -> fetches show notes catalog ONCE and populates sibling & empty-sentinel rows!
                val result1 = extractor.loadNotesAndChapters(ep1)
                assertEquals(1, fakeApi.showNotesCallCount)
                assertEquals(2, result1.chapters.size)
                assertEquals("Intro", result1.chapters[0].title)
                assertEquals(180_500L, result1.chapters[1].startTimeMs)
                assertEquals(2, result1.showNotes.allTimestamps.size)

                // Tier 1 precedence: extracting embedded chapters from audio file must NOT overwrite Tier 1 JSON chapters!
                val afterEmbeddedAttempt = extractor.extractEmbeddedFromAudioFile("ep-tier1", mp3File)
                assertEquals(2, afterEmbeddedAttempt.size)
                assertEquals(ChapterSource.PODCAST_INDEX_JSON, afterEmbeddedAttempt[0].source)
                assertEquals("Intro", afterEmbeddedAttempt[0].title)

                // 2. Open sibling episode -> 0 extra fetchPodcastShowNotes network calls!
                val siblingResult = extractor.loadNotesAndChapters(epSibling)
                assertEquals(1, fakeApi.showNotesCallCount)
                assertEquals("Sibling episode notes cached in same batch!", siblingResult.showNotes.plainText)

                // 3. Open empty-notes episode TWICE -> "" sentinel prevents re-fetching show-notes catalog; Tier 2 audio used!
                val emptyOpen1 = extractor.loadNotesAndChapters(epEmpty)
                val emptyOpen2 = extractor.loadNotesAndChapters(epEmpty)
                assertEquals(1, fakeApi.showNotesCallCount)
                assertEquals("", emptyOpen1.showNotes.plainText)
                assertEquals("Embedded MP3 Intro", emptyOpen2.chapters.single().title)
                assertEquals(ChapterSource.EMBEDDED_ID3, emptyOpen2.chapters.single().source)

                // 4. Verify activeChapterIndexAt boundary math
                assertEquals(-1, ChapterExtractor.activeChapterIndexAt(emptyList(), 5_000L))
                assertEquals(0, ChapterExtractor.activeChapterIndexAt(result1.chapters, 0L))
                assertEquals(0, ChapterExtractor.activeChapterIndexAt(result1.chapters, 180_499L))
                assertEquals(1, ChapterExtractor.activeChapterIndexAt(result1.chapters, 180_500L))
                assertEquals(1, ChapterExtractor.activeChapterIndexAt(result1.chapters, 999_000L))
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `ShowNotesParser strips scripts, formats bullets, avoids double-unescaping entities, and extracts valid timestamps`() {
        val html = """
            <style>body { color: red; }</style>
            <script>alert('xss');</script>
            <h3>Episode Highlights &amp; Links</h3>
            <ul>
              <li>00:45 &mdash; Opening remarks</li>
              <li>12:30 Roman Senate debate (see https://pca.st/12:34/ignore)</li>
              <li>1:05:20 Final verdict &amp; Q&#38;A (not 99:99 invalid)</li>
              <li>Escaped tag literal: &amp;lt;script&amp;gt; and &#38;lt;b&#38;gt;</li>
            </ul>
        """.trimIndent()

        val parsed = ShowNotesParser.parse(html)
        assertEquals(5, parsed.blocks.size)
        assertTrue(parsed.blocks[0].isHeading)
        assertEquals("Episode Highlights & Links", parsed.blocks[0].text)
        assertTrue(parsed.blocks[1].isBullet)
        assertTrue(parsed.blocks[1].text.startsWith("• 00:45 — Opening remarks"))
        assertEquals("• Escaped tag literal: &lt;script&gt; and &lt;b&gt;", parsed.blocks[4].text)

        val timestamps = parsed.allTimestamps
        assertEquals(listOf("00:45", "12:30", "1:05:20"), timestamps.map { it.label })
        assertEquals(listOf(45_000L, 750_000L, 3_920_000L), timestamps.map { it.positionMs })
    }

    @Test
    fun `ShowNotesParser preserves angle-bracket URLs and emails while stripping XML namespace tags, and caps chapter and notes sizes`() =
        runTest {
            val plainWithAngleLinks = "Links: <https://example.com/notes> and <host@podcast.org>\n02:15 Intro"
            val parsedPlain = ShowNotesParser.parse(plainWithAngleLinks)
            assertEquals(2, parsedPlain.blocks.size)
            assertEquals("Links: <https://example.com/notes> and <host@podcast.org>", parsedPlain.blocks[0].text)
            assertEquals("02:15 Intro", parsedPlain.blocks[1].text)
            assertEquals(listOf(135_000L), parsedPlain.allTimestamps.map { it.positionMs })

            val htmlWithNamespaceAndAutolinks =
                "<p><itunes:summary>Contact <host@podcast.org> or visit <https://example.com/x></itunes:summary></p>"
            val parsedHtml = ShowNotesParser.parse(htmlWithAngleLinks(htmlWithNamespaceAndAutolinks))
            assertEquals(1, parsedHtml.blocks.size)
            assertEquals("Contact <host@podcast.org> or visit <https://example.com/x>", parsedHtml.blocks[0].text)

            val store = InMemoryPodcastLocalStore()
            val overlongNotes = "A".repeat(ShowNotesParser.MAX_SHOW_NOTES_CHARS + 1024)
            store.saveShowNotes(mapOf("ep-cap-notes" to overlongNotes))
            assertEquals(ShowNotesParser.MAX_SHOW_NOTES_CHARS, store.getShowNotes("ep-cap-notes")?.length)

            val extractor = ChapterExtractor(api = FakePocketCastsApi(), localStore = store)
            val mapped = extractor.mapPodcastIndexChapters(
                episodeUuid = "ep-cap-chap",
                dtos = listOf(
                    PodcastIndexChapterDto(
                        startTime = 0.0,
                        title = "T".repeat(1_000),
                        url = "https://example.com/" + "u".repeat(3_000),
                    ),
                ),
            )
            assertEquals(ChapterExtractor.MAX_CHAPTER_TITLE_CHARS, mapped.single().title.length)
            assertEquals(null, mapped.single().url)
        }

    private fun htmlWithAngleLinks(s: String): String = s

    @Test
    fun `MonochromeArtworkRepository requests 960px first and prunes legacy v1 png cache files`() = runTest {
        val tmpDir = Files.createTempDirectory("art_v2_cache_test").toFile()
        try {
            val requestedUrls = mutableListOf<String>()
            val api = FakePocketCastsApi().apply {
                onFetchRawBytes = { url ->
                    requestedUrls.add(url)
                    byteArrayOf(1, 2, 3, 4)
                }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tmpDir,
                api = api,
                imageTranscoder = { raw -> raw },
            )
            // Pre-populate legacy .png file on disk (same safe stem as pod-1)
            val v2File = repo.cachedFileFor("pod-1")
            assertTrue(v2File.name.endsWith(".v2.png"))
            val legacyV1File = File(tmpDir, v2File.name.removeSuffix(".v2.png") + ".png").apply {
                writeBytes(byteArrayOf(9, 9))
            }

            // Legacy .png file must NOT satisfy v2 lookup; 960px URL is fetched first
            val fetched = repo.getArtworkPngBytes("pod-1")
            assertEquals(listOf(1.toByte(), 2, 3, 4), fetched?.toList())
            assertEquals(
                listOf("https://static.pocketcasts.com/discover/images/webp/960/pod-1.webp"),
                requestedUrls,
            )
            assertTrue(v2File.exists())

            // Pruning cleans up legacy .png files while keeping active .v2.png files
            repo.pruneOrphanedArtwork(setOf("pod-1"))
            assertTrue(v2File.exists())
            assertTrue(!legacyV1File.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `MonochromeArtworkRepository isolates color and mono caches and prunes both suffixes`() = runTest {
        val tmpDir = Files.createTempDirectory("art_color_cache_test").toFile()
        try {
            var isColorMode = false
            var online = true
            val api = FakePocketCastsApi().apply {
                onFetchRawBytes = {
                    if (online) byteArrayOf(7, 8, 9) else throw java.io.IOException("offline")
                }
            }
            val repo = MonochromeArtworkRepository(
                artworkDir = tmpDir,
                api = api,
                colorModeProvider = { isColorMode },
                imageTranscoder = { raw -> raw + byteArrayOf(0x01) },
                colorImageTranscoder = { raw -> raw + byteArrayOf(0x02) },
            )

            // 1. Monochrome mode stores .v2.png
            val monoBytes = repo.getArtworkPngBytes("pod-1")
            assertEquals(listOf<Byte>(7, 8, 9, 1), monoBytes?.toList())
            val monoFile = repo.cachedFileFor("pod-1", colorMode = false)
            assertTrue(monoFile.name.endsWith(".v2.png"))
            assertTrue(monoFile.exists())

            // 2. Toggle color mode while offline falls back to .v2.png without creating .color.png
            isColorMode = true
            online = false
            val colorFile = repo.cachedFileFor("pod-1", colorMode = true)
            assertTrue(colorFile.name.endsWith(".color.png"))
            val fallbackBytes = repo.getArtworkPngBytes("pod-1")
            assertEquals(listOf<Byte>(7, 8, 9, 1), fallbackBytes?.toList())
            assertTrue(!colorFile.exists())

            // 3. Back online: color mode clears failure cooldown and fetches/stores .color.png separately in RAM and disk
            online = true
            repo.clearFailureCooldowns()
            val colorBytes = repo.getArtworkPngBytes("pod-1")
            assertEquals(listOf<Byte>(7, 8, 9, 2), colorBytes?.toList())
            assertTrue(colorFile.exists())
            assertEquals(listOf<Byte>(7, 8, 9, 2), repo.getCachedPngBytesOrNull("pod-1")?.toList())

            isColorMode = false
            assertEquals(listOf<Byte>(7, 8, 9, 1), repo.getCachedPngBytesOrNull("pod-1")?.toList())

            // 4. Orphan pruning retains both .v2.png and .color.png for active pod-1 and removes both for pod-orphan
            val orphanMono = repo.cachedFileFor("pod-orphan", colorMode = false).apply { writeBytes(byteArrayOf(1)) }
            val orphanColor = repo.cachedFileFor("pod-orphan", colorMode = true).apply { writeBytes(byteArrayOf(2)) }
            repo.pruneOrphanedArtwork(setOf("pod-1"))
            assertTrue(monoFile.exists())
            assertTrue(colorFile.exists())
            assertTrue(!orphanMono.exists())
            assertTrue(!orphanColor.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `ShowNotesParser handles 100KB unclosed tags linearly and preserves multiline li and headings`() {
        val maliciousUnclosed = "<".repeat(40_000) +
            "<!-- unclosed comment " + "a".repeat(30_000) +
            "<script>unclosed script " + "b".repeat(30_000)
        val maliciousParsed = ShowNotesParser.parse(maliciousUnclosed)
        assertTrue(maliciousParsed.blocks.isNotEmpty())

        val multilineHtml = """
            <h3>
              Episode
              Highlights
            </h3>
            <ul>
              <li>
                <p>00:45 — Intro</p>
              </li>
              <li>
                <p>12:30 — Deep Dive</p>
              </li>
            </ul>
        """.trimIndent()
        val parsed = ShowNotesParser.parse(multilineHtml)
        assertEquals(3, parsed.blocks.size)
        assertTrue(parsed.blocks[0].isHeading)
        assertEquals("Episode Highlights", parsed.blocks[0].text)
        assertTrue(parsed.blocks[1].isBullet)
        assertEquals("• 00:45 — Intro", parsed.blocks[1].text)
        assertTrue(parsed.blocks[2].isBullet)
        assertEquals("• 12:30 — Deep Dive", parsed.blocks[2].text)
        assertEquals(listOf(45_000L, 750_000L), parsed.allTimestamps.map { it.positionMs })
    }

    @Test
    fun `sibling chapters_url is not suppressed by batch caching and transient fetch failure retries on reopen`() =
        runTest {
            val localStore = InMemoryPodcastLocalStore()
            var failChaptersFetch = true
            val fakeApi = FakePocketCastsApi().apply {
                showNotesResponse = ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-1",
                        episodes = listOf(
                            ShowNotesEpisodeDto(uuid = "ep-1", showNotes = "<p>Ep 1 notes</p>"),
                            ShowNotesEpisodeDto(
                                uuid = "ep-2",
                                showNotes = "<p>Ep 2 notes</p>",
                                chaptersUrl = "https://cdn.example.com/ep2-chapters.json",
                            ),
                        ),
                    ),
                )
                onFetchChaptersJson = {
                    if (failChaptersFetch) throw java.io.IOException("Transient timeout")
                    listOf(PodcastIndexChapterDto(startTime = 10.0, title = "Ep 2 Chapter 1"))
                }
            }

            val extractor = ChapterExtractor(api = fakeApi, localStore = localStore)
            val ep1 = QueuedEpisodeEntity(uuid = "ep-1", queuePosition = 0, podcastUuid = "pod-1")
            val ep2 = QueuedEpisodeEntity(uuid = "ep-2", queuePosition = 1, podcastUuid = "pod-1")

            // 1. Opening ep-1 must NOT pre-cache ep-2 in episode_show_notes because ep-2 has chaptersUrl
            extractor.loadNotesAndChapters(ep1)
            assertEquals("<p>Ep 1 notes</p>", localStore.getShowNotes("ep-1"))
            assertEquals(null, localStore.getShowNotes("ep-2"))

            // 2. First open of ep-2 fails chapters_url -> returns notes in memory WITHOUT caching ep-2 show notes
            val firstEp2 = extractor.loadNotesAndChapters(ep2)
            assertEquals("Ep 2 notes", firstEp2.showNotes.plainText)
            assertTrue(firstEp2.chapters.isEmpty())
            assertEquals(null, localStore.getShowNotes("ep-2"))

            // 3. Reopening ep-2 retries chapters_url and succeeds + caches show notes!
            failChaptersFetch = false
            val secondEp2 = extractor.loadNotesAndChapters(ep2)
            assertEquals(1, secondEp2.chapters.size)
            assertEquals("Ep 2 Chapter 1", secondEp2.chapters.single().title)
            assertEquals("<p>Ep 2 notes</p>", localStore.getShowNotes("ep-2"))
        }

    @Test
    fun `sliceBlockRangeWithTimestamps remaps timestamp indices and preserves bullet only on first slice`() {
        val block = ShowNotesBlock(
            text = "• Intro 00:45 and Main Topic 12:30",
            isHeading = false,
            isBullet = true,
            timestamps = listOf(
                TimestampSpan(startIndex = 8, endIndex = 13, label = "00:45", positionMs = 45_000L),
                TimestampSpan(startIndex = 29, endIndex = 34, label = "12:30", positionMs = 750_000L),
            ),
        )

        val firstSlice = sliceBlockRangeWithTimestamps(
            block = block,
            charStart = 0,
            charEnd = 18,
            isFirstLineOfBlock = true,
        )!!
        assertTrue(firstSlice.isBullet)
        assertEquals("• Intro 00:45 and", firstSlice.text)
        assertEquals(1, firstSlice.timestamps.size)
        assertEquals(8, firstSlice.timestamps[0].startIndex)
        assertEquals(13, firstSlice.timestamps[0].endIndex)
        assertEquals(45_000L, firstSlice.timestamps[0].positionMs)

        val secondSlice = sliceBlockRangeWithTimestamps(
            block = block,
            charStart = 18,
            charEnd = block.text.length,
            isFirstLineOfBlock = false,
        )!!
        assertTrue(!secondSlice.isBullet)
        assertEquals("Main Topic 12:30", secondSlice.text)
        assertEquals(1, secondSlice.timestamps.size)
        assertEquals(11, secondSlice.timestamps[0].startIndex)
        assertEquals(16, secondSlice.timestamps[0].endIndex)
        assertEquals(750_000L, secondSlice.timestamps[0].positionMs)

        assertEquals(
            null,
            sliceBlockRangeWithTimestamps(block, charStart = 17, charEnd = 18, isFirstLineOfBlock = false),
        )
    }

    @Test
    fun `BinaryMediaChapterParser parseFile reads MP4 chpl and enforces MAX_CHAPTER_COUNT cap`() {
        val tmpDir = Files.createTempDirectory("epod-mp4-file-test").toFile()
        try {
            val chplPayload = ByteArrayOutputStream().apply {
                val out = DataOutputStream(this)
                out.writeByte(1)
                out.writeByte(0)
                out.writeByte(0)
                out.writeByte(0)
                out.writeInt(0)
                out.writeByte(1)
                out.writeLong(300_000_000L) // 30,000 ms
                val titleBytes = "File Chapter".toByteArray(StandardCharsets.UTF_8)
                out.writeByte(titleBytes.size)
                out.write(titleBytes)
            }.toByteArray()
            val ftyp = mp4Box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(StandardCharsets.ISO_8859_1))
            val m4aFile = File(tmpDir, "ep.m4a").apply {
                writeBytes(ftyp + mp4Box("moov", mp4Box("udta", mp4Box("chpl", chplPayload))))
            }

            val fileChapters = BinaryMediaChapterParser.parseFile("ep-file", m4aFile)
            assertEquals(1, fileChapters.size)
            assertEquals("File Chapter", fileChapters.single().title)
            assertEquals(30_000L, fileChapters.single().startTimeMs)

            // Cap > MAX_CHAPTER_COUNT (4096) in ID3v2
            val manyFrames = (0 until 4110).map { idx ->
                buildId3v23ChapFrame(
                    elementId = "c$idx",
                    startMs = idx * 1_000L,
                    endMs = (idx + 1) * 1_000L,
                    title = "Ch $idx",
                    url = null,
                )
            }
            val hugeId3 = buildId3v23Tag(manyFrames)
            val capped = BinaryMediaChapterParser.parseBytes("ep-cap", hugeId3)
            assertEquals(ChapterExtractor.MAX_CHAPTER_COUNT, capped.size)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `paginateShowNotesBlocksWithMeasurer handles header overflow, timestamp splits, orphan guard, oversized line, and stopAfterPages`() {
        fun fakeMeasurer(
            charsPerLine: Int,
            lineHeightPx: Int,
            counter: IntArray? = null,
        ): ShowNotesBlockMeasurer = ShowNotesBlockMeasurer { block ->
            counter?.let { it[0]++ }
            val lines = mutableListOf<IntRange>()
            val text = block.text
            if (text.isEmpty()) {
                lines.add(0..0)
            } else {
                var pos = 0
                while (pos < text.length) {
                    val end = minOf(pos + charsPerLine, text.length)
                    lines.add(pos until end)
                    pos = end
                }
            }
            object : ShowNotesLineLayout {
                override val heightPx: Int = lines.size * lineHeightPx
                override val lineCount: Int = lines.size
                override fun getLineTop(lineIndex: Int): Float = (lineIndex * lineHeightPx).toFloat()
                override fun getLineBottom(lineIndex: Int): Float = ((lineIndex + 1) * lineHeightPx).toFloat()
                override fun getLineStart(lineIndex: Int): Int = lines[lineIndex].first
                override fun getLineEnd(lineIndex: Int, visibleEnd: Boolean): Int =
                    if (text.isEmpty()) 0 else lines[lineIndex].last + 1
            }
        }

        // 1. firstPageHeaderHeightPx leaving < 1 line on Page 0 -> emits emptyList() on Page 0 + body on Page 1
        val blocks1 = listOf(ShowNotesBlock(text = "Short body"))
        val headerOnlyPages = paginateShowNotesBlocksWithMeasurer(
            blocks = blocks1,
            measurer = fakeMeasurer(charsPerLine = 20, lineHeightPx = 20),
            maxHeightPx = 100,
            blockSpacingPx = 10,
            firstPageHeaderHeightPx = 85, // 100 - 85 - 10 = 5px < 20px line height
        )
        assertEquals(2, headerOnlyPages.size)
        assertTrue(headerOnlyPages[0].isEmpty())
        assertEquals(listOf("Short body"), headerOnlyPages[1].map { it.text })

        // 2. firstPageHeaderHeightPx splitting multi-line paragraph with TimestampSpans across Page 0 -> Page 1
        // 4 lines of 10 chars each = 40 chars
        val splitText = "012300:459" + "abcdefghij" + "klmno01:23" + "pqrstuvwxy"
        val splitBlock = ShowNotesBlock(
            text = splitText,
            timestamps = listOf(
                TimestampSpan(startIndex = 4, endIndex = 9, label = "00:45", positionMs = 45_000L),
                TimestampSpan(startIndex = 25, endIndex = 30, label = "01:23", positionMs = 83_000L),
            ),
        )
        val splitPages = paginateShowNotesBlocksWithMeasurer(
            blocks = listOf(splitBlock),
            measurer = fakeMeasurer(charsPerLine = 10, lineHeightPx = 20),
            maxHeightPx = 100,
            blockSpacingPx = 10,
            firstPageHeaderHeightPx = 45, // availableForBlock = 100 - 45 - 10 = 45 -> 2 lines (40px) fit on Page 0
        )
        assertEquals(2, splitPages.size)
        assertEquals("012300:459abcdefghij", splitPages[0].single().text)
        assertEquals(4, splitPages[0].single().timestamps.single().startIndex)
        assertEquals(9, splitPages[0].single().timestamps.single().endIndex)
        assertEquals("klmno01:23pqrstuvwxy", splitPages[1].single().text)
        assertEquals(5, splitPages[1].single().timestamps.single().startIndex)
        assertEquals(10, splitPages[1].single().timestamps.single().endIndex)

        // 3. minLinesToSplit = 2 orphan prevention when currentPage.isNotEmpty()
        val orphanBlocks = listOf(
            ShowNotesBlock(text = "1234567890"), // 1 line = 20px; Page 0 used = 20px + 10px spacing -> remaining 30px (fits 1 line only)
            ShowNotesBlock(text = "aaaaaaaaaa" + "bbbbbbbbbb" + "cccccccccc"), // 3 lines = 60px
        )
        val orphanPages = paginateShowNotesBlocksWithMeasurer(
            blocks = orphanBlocks,
            measurer = fakeMeasurer(charsPerLine = 10, lineHeightPx = 20),
            maxHeightPx = 60,
            blockSpacingPx = 10,
        )
        assertEquals(2, orphanPages.size)
        assertEquals(1, orphanPages[0].size) // whole 3-line block moved to Page 1 instead of leaving 1 orphan line
        assertEquals("1234567890", orphanPages[0].single().text)
        assertEquals("aaaaaaaaaabbbbbbbbbbcccccccccc", orphanPages[1].single().text)

        // 4. Oversized single-line forward-progress fallback (1 line > maxHeightPx)
        val oversizedPages = paginateShowNotesBlocksWithMeasurer(
            blocks = listOf(ShowNotesBlock(text = "1234567890" + "abcdefghij")),
            measurer = fakeMeasurer(charsPerLine = 10, lineHeightPx = 60), // 1 line = 60px > maxHeightPx = 50px
            maxHeightPx = 50,
            blockSpacingPx = 10,
        )
        assertEquals(2, oversizedPages.size)
        assertEquals("1234567890", oversizedPages[0].single().text)
        assertEquals("abcdefghij", oversizedPages[1].single().text)

        // 5. stopAfterPages = 2 early exit stops measuring once Page 2 begins
        val measureCount = IntArray(1)
        val manyBlocks = (0 until 10).map { idx -> ShowNotesBlock(text = "Block $idx") }
        val stoppedPages = paginateShowNotesBlocksWithMeasurer(
            blocks = manyBlocks,
            measurer = fakeMeasurer(charsPerLine = 20, lineHeightPx = 30, counter = measureCount),
            maxHeightPx = 40, // 1 block per page
            blockSpacingPx = 10,
            stopAfterPages = 2,
        )
        assertEquals(2, stoppedPages.size)
        assertTrue("Expected early stop to measure < 10 blocks, measured ${measureCount[0]}", measureCount[0] < 10)
    }

    @Test
    fun `ChapterExtractor chapter boundary helpers cover pre-roll, gaps, outro, and offline Tier-2 fallback`() =
        runTest {
            val gappedChapters = listOf(
                ChapterEntity(
                    episodeUuid = "ep-1",
                    chapterIndex = 0,
                    startTimeMs = 10_000L,
                    endTimeMs = 20_000L,
                    title = "Ch 1",
                    source = ChapterSource.PODCAST_INDEX_JSON,
                ),
                ChapterEntity(
                    episodeUuid = "ep-1",
                    chapterIndex = 1,
                    startTimeMs = 30_000L,
                    endTimeMs = 40_000L,
                    title = "Ch 2",
                    source = ChapterSource.PODCAST_INDEX_JSON,
                ),
            )
            // Pre-roll (< first startTimeMs) -> -1
            assertEquals(-1, ChapterExtractor.activeChapterIndexAt(gappedChapters, 5_000L))
            // Inter-chapter gap (between 20s explicit end and 30s next start) -> -1
            assertEquals(-1, ChapterExtractor.activeChapterIndexAt(gappedChapters, 25_000L))
            // Outro past last chapter's explicit endTimeMs -> lastIndex (1)
            assertEquals(1, ChapterExtractor.activeChapterIndexAt(gappedChapters, 50_000L))

            // nextChapterStartMs 500ms lookahead tolerance
            assertEquals(10_000L, ChapterExtractor.nextChapterStartMs(gappedChapters, 0L))
            assertEquals(30_000L, ChapterExtractor.nextChapterStartMs(gappedChapters, 9_600L))
            assertNull(ChapterExtractor.nextChapterStartMs(gappedChapters, 30_000L))

            // previousChapterTargetMs boundaries
            assertNull(ChapterExtractor.previousChapterTargetMs(emptyList(), 15_000L))
            assertNull(ChapterExtractor.previousChapterTargetMs(gappedChapters, 2_000L))
            assertEquals(0L, ChapterExtractor.previousChapterTargetMs(gappedChapters, 5_000L))
            assertEquals(0L, ChapterExtractor.previousChapterTargetMs(gappedChapters, 11_000L))
            assertEquals(10_000L, ChapterExtractor.previousChapterTargetMs(gappedChapters, 15_000L))
            assertEquals(10_000L, ChapterExtractor.previousChapterTargetMs(gappedChapters, 31_000L))
            assertEquals(30_000L, ChapterExtractor.previousChapterTargetMs(gappedChapters, 35_000L))

            // Offline loadNotesAndChapters (fetchPodcastShowNotes -> null) falls back to Tier-2 with hasTransientFailure == true
            val tempDir = Files.createTempDirectory("epod-offline-chap").toFile()
            try {
                val mp3File = File(tempDir, "ep-off.audio").apply {
                    val utf16Wxxx = byteArrayOf(1) +
                        "link".toByteArray(StandardCharsets.UTF_16) +
                        byteArrayOf(0, 0) +
                        "https://example.com/utf16-chap".toByteArray(StandardCharsets.ISO_8859_1)
                    val apicSubframe = id3v23Frame("APIC", ByteArray(512) { 0x42 })
                    val chapPayload = ByteArrayOutputStream().apply {
                        val out = DataOutputStream(this)
                        out.write("ch0\u0000".toByteArray(StandardCharsets.ISO_8859_1))
                        out.writeInt(0)
                        out.writeInt(45_000)
                        out.writeInt(-1)
                        out.writeInt(-1)
                        out.write(apicSubframe)
                        out.write(id3v23Frame("TIT2", byteArrayOf(3) + "Offline Embedded".toByteArray(StandardCharsets.UTF_8)))
                        out.write(id3v23Frame("WXXX", utf16Wxxx))
                    }.toByteArray()
                    writeBytes(buildId3v23Tag(listOf(id3v23Frame("CHAP", chapPayload))))
                }

                // Verify BinaryMediaChapterParser.parseFile skips APIC and decodes UTF-16 WXXX directly
                val parsedFileChapters = BinaryMediaChapterParser.parseFile("ep-off", mp3File)
                assertEquals(1, parsedFileChapters.size)
                assertEquals("Offline Embedded", parsedFileChapters.single().title)
                assertEquals("https://example.com/utf16-chap", parsedFileChapters.single().url)

                val localStore = InMemoryPodcastLocalStore()
                val offlineApi = FakePocketCastsApi().apply { showNotesResponse = null }
                val extractor = ChapterExtractor(api = offlineApi, localStore = localStore)
                val episode = QueuedEpisodeEntity(
                    uuid = "ep-off",
                    queuePosition = 0,
                    podcastUuid = "pod-off",
                    localAudioPath = mp3File.absolutePath,
                    downloadStatus = DownloadStatus.DOWNLOADED,
                )
                val offlineResult = extractor.loadNotesAndChapters(episode)
                assertTrue(offlineResult.hasTransientFailure)
                assertEquals("Offline Embedded", offlineResult.chapters.single().title)
                assertEquals(ChapterSource.EMBEDDED_ID3, offlineResult.chapters.single().source)
                assertFalse(offlineResult.chapters.isEmpty())
            } finally {
                tempDir.deleteRecursively()
            }
        }

    // =========================================================================
    // Test Binary Builders
    // =========================================================================

    private fun buildId3v23Tag(frames: List<ByteArray>): ByteArray =
        buildId3Tag(majorVersion = 3, flags = 0, frames = frames)

    private fun buildId3Tag(majorVersion: Int, flags: Int, frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream().apply {
            frames.forEach { write(it) }
        }.toByteArray()
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = majorVersion.toByte()
        header[4] = 0
        header[5] = flags.toByte()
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
            out.writeShort(0)
            out.write(payload)
        }.toByteArray()
    }

    private fun id3v24Frame(id: String, payload: ByteArray): ByteArray {
        return ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write(id.toByteArray(StandardCharsets.ISO_8859_1))
            val s = payload.size
            out.writeByte((s ushr 21) and 0x7F)
            out.writeByte((s ushr 14) and 0x7F)
            out.writeByte((s ushr 7) and 0x7F)
            out.writeByte(s and 0x7F)
            out.writeShort(0)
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

    @Test
    fun `paginateShowNotesBlocksWithMeasurer measures each block once and preserves slices and timestamps`() {
        val longLines = (1..12).map { i -> "Line %02d text 0%d:00 content".format(i, i % 9) }
        val longText = longLines.joinToString("\n")
        val timestamps = longLines.mapIndexed { idx, line ->
            val lineStart = longText.indexOf(line)
            val tsLabel = "0${(idx + 1) % 9}:00"
            val tsStart = lineStart + line.indexOf(tsLabel)
            TimestampSpan(
                startIndex = tsStart,
                endIndex = tsStart + tsLabel.length,
                label = tsLabel,
                positionMs = (idx + 1) * 60_000L,
            )
        }
        val blocks = listOf(
            ShowNotesBlock(text = "Episode Overview", isHeading = true),
            ShowNotesBlock(text = longText, isHeading = false, isBullet = false, timestamps = timestamps),
        )

        var measureCalls = 0
        val lineHeightPx = 20
        val measurer = com.epod.podcasts.ui.screens.ShowNotesBlockMeasurer { block ->
            measureCalls++
            val lines = block.text.split("\n")
            val starts = IntArray(lines.size)
            val ends = IntArray(lines.size)
            var cursor = 0
            for (i in lines.indices) {
                starts[i] = cursor
                ends[i] = cursor + lines[i].length
                cursor = ends[i] + 1
            }
            object : com.epod.podcasts.ui.screens.ShowNotesLineLayout {
                override val heightPx: Int = lines.size * lineHeightPx
                override val lineCount: Int = lines.size
                override fun getLineTop(lineIndex: Int): Float = (lineIndex * lineHeightPx).toFloat()
                override fun getLineBottom(lineIndex: Int): Float = ((lineIndex + 1) * lineHeightPx).toFloat()
                override fun getLineStart(lineIndex: Int): Int = starts[lineIndex]
                override fun getLineEnd(lineIndex: Int, visibleEnd: Boolean): Int = ends[lineIndex]
            }
        }

        // Page height fits 4 lines (80px) -> 12-line block splits across multiple pages
        val pages = com.epod.podcasts.ui.screens.paginateShowNotesBlocksWithMeasurer(
            blocks = blocks,
            measurer = measurer,
            maxHeightPx = 80,
            blockSpacingPx = 10,
        )

        assertEquals("Each block must be measured exactly once (O(L))", blocks.size, measureCalls)
        assertTrue("Expected multi-page pagination, got ${pages.size} pages", pages.size >= 4)
        val emittedText = pages.flatten().drop(1).joinToString("\n") { it.text }
        assertEquals(longText, emittedText)
        val emittedTimestamps = pages.flatten().flatMap { it.timestamps }
        assertEquals(timestamps.size, emittedTimestamps.size)
        for (pageBlock in pages.flatten()) {
            for (ts in pageBlock.timestamps) {
                assertEquals(ts.label, pageBlock.text.substring(ts.startIndex, ts.endIndex))
            }
        }
    }

    @Test
    fun `ChapterExtractor falls back through JSON, embedded audio, and show-notes timestamps and flags transient failures`() = runTest {
        val tmpDir = Files.createTempDirectory("epod-chap-ext-test").toFile()
        try {
            val localStore = InMemoryPodcastLocalStore()
            val mp3File = File(tmpDir, "ep-embed.mp3").apply {
                val chap = buildId3v23ChapFrame("c0", 0L, 45_000L, "Embedded Opening", null)
                writeBytes(buildId3v23Tag(listOf(chap)) + ByteArray(32))
            }
            val ep = QueuedEpisodeEntity(
                uuid = "ep-1",
                queuePosition = 0,
                podcastUuid = "pod-1",
                title = "Episode 1",
                localAudioPath = mp3File.absolutePath,
            )

            // 1. chaptersUrl JSON wins over embedded MP3 and show-notes timestamps
            val apiWithJson = FakePocketCastsApi().apply {
                chaptersJsonList = listOf(PodcastIndexChapterDto(startTime = 12.0, title = "JSON Chapter"))
                showNotesResponse = ShowNotesResponse(
                    ShowNotesPodcastDto(
                        episodes = listOf(
                            ShowNotesEpisodeDto(
                                uuid = "ep-1",
                                showNotes = "<p>01:00 From Notes</p>",
                                chaptersUrl = "https://cdn.example.com/ch.json",
                            ),
                        ),
                    ),
                )
            }
            val resJson = ChapterExtractor(apiWithJson, localStore).loadNotesAndChapters(ep)
            assertFalse(resJson.hasTransientFailure)
            assertEquals("JSON Chapter", resJson.chapters.single().title)
            assertEquals(ChapterSource.PODCAST_INDEX_JSON, resJson.chapters.single().source)

            // 2. When JSON is absent/empty, embedded audio chapters win over show notes
            val localStore2 = InMemoryPodcastLocalStore()
            val apiNoJson = FakePocketCastsApi().apply {
                showNotesResponse = ShowNotesResponse(
                    ShowNotesPodcastDto(episodes = listOf(ShowNotesEpisodeDto(uuid = "ep-1", showNotes = "<p>01:00 From Notes</p>"))),
                )
            }
            val resEmbed = ChapterExtractor(apiNoJson, localStore2).loadNotesAndChapters(ep)
            assertEquals("Embedded Opening", resEmbed.chapters.single().title)
            assertEquals(ChapterSource.EMBEDDED_ID3, resEmbed.chapters.single().source)

            // 3. When no audio file and show-notes fetch fails transiently, hasTransientFailure = true
            val failingApi = FakePocketCastsApi().apply {
                onFetchPodcastShowNotes = { throw java.io.IOException("timeout") }
            }
            val resFail = ChapterExtractor(failingApi, InMemoryPodcastLocalStore()).loadNotesAndChapters(
                ep.copy(localAudioPath = null),
            )
            assertTrue(resFail.hasTransientFailure)
            assertTrue(resFail.chapters.isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `decodes Windows-1252 smart punctuation in ID3 encoding 0, mis-tagged encoding 3, unsync, and MP4 chpl without U+FFFD`() {
        val cp1252 = Charset.forName("windows-1252")

        // 1. ID3v2.3 with encoding=0 CP1252, mis-tagged encoding=3 CP1252, and trailing bytes after null terminator
        val chapEnc0Payload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("chp0\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(0)
            out.writeInt(60_000)
            out.writeInt(-1)
            out.writeInt(-1)
            val titleBytes = byteArrayOf(0) +
                "The NBA\u2019s East\u2013West Imbalance".toByteArray(cp1252) +
                byteArrayOf(0) +
                "GARBAGE".toByteArray(StandardCharsets.ISO_8859_1)
            out.write(id3v23Frame("TIT2", titleBytes))
        }.toByteArray()

        val chapMisTaggedUtf8Payload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("chp1\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(60_000)
            out.writeInt(120_000)
            out.writeInt(-1)
            out.writeInt(-1)
            val titleBytes = byteArrayOf(3) +
                "A Warriors Fan\u2019s Birth \u2014 Part 2".toByteArray(cp1252)
            out.write(id3v23Frame("TIT2", titleBytes))
        }.toByteArray()

        val id3v23Chapters = BinaryMediaChapterParser.parseBytes(
            "ep-cp1252",
            buildId3v23Tag(
                listOf(
                    id3v23Frame("CHAP", chapEnc0Payload),
                    id3v23Frame("CHAP", chapMisTaggedUtf8Payload),
                ),
            ),
        )
        assertEquals(2, id3v23Chapters.size)
        assertEquals("The NBA\u2019s East\u2013West Imbalance", id3v23Chapters[0].title)
        assertEquals("A Warriors Fan\u2019s Birth \u2014 Part 2", id3v23Chapters[1].title)
        assertTrue(id3v23Chapters.none { '\uFFFD' in it.title })

        // 2. ID3v2.3 tag-level unsynchronisation (flags = 0x80) with unsynced UTF-16LE BOM (FF 00 FE)
        val rawV23Body = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            val chapPayload = ByteArrayOutputStream().apply {
                val cOut = DataOutputStream(this)
                cOut.write("u0\u0000".toByteArray(StandardCharsets.ISO_8859_1))
                cOut.writeInt(0)
                cOut.writeInt(30_000)
                cOut.writeInt(-1)
                cOut.writeInt(-1)
                val tit2Payload = byteArrayOf(1, 0xFF.toByte(), 0xFE.toByte()) +
                    "Adam\u2019s All-GOAT Team".toByteArray(StandardCharsets.UTF_16LE)
                cOut.write(id3v23Frame("TIT2", tit2Payload))
            }.toByteArray()
            out.write(id3v23Frame("CHAP", chapPayload))
        }.toByteArray()
        val unsyncTagBody = applyId3Unsync(rawV23Body)
        assertTrue(unsyncTagBody.size > rawV23Body.size)
        val unsyncV23Chapters = BinaryMediaChapterParser.parseBytes(
            "ep-unsync-v23",
            buildId3Tag(majorVersion = 3, flags = 0x80, frames = listOf(unsyncTagBody)),
        )
        assertEquals("Adam\u2019s All-GOAT Team", unsyncV23Chapters.single().title)

        // 3. ID3v2.4 with frame-level unsync (0x02) + data-length indicator (0x01) + non-synchsafe uint32 CHAP size
        val paddedTitle = "Andrew\u2019s All-GOAT Team".padEnd(240, ' ')
        val v24Tit2Payload = byteArrayOf(1, 0xFF.toByte(), 0xFE.toByte()) +
            paddedTitle.toByteArray(StandardCharsets.UTF_16LE)
        val v24ChapPayload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("c4\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(10_000)
            out.writeInt(40_000)
            out.writeInt(-1)
            out.writeInt(-1)
            // Data length indicator (4 bytes) + frame flags 0x0003 (unsync + data length)
            val unsyncTit2 = applyId3Unsync(v24Tit2Payload)
            out.write("TIT2".toByteArray(StandardCharsets.ISO_8859_1))
            val tit2FrameSize = 4 + unsyncTit2.size
            out.writeByte((tit2FrameSize ushr 21) and 0x7F)
            out.writeByte((tit2FrameSize ushr 14) and 0x7F)
            out.writeByte((tit2FrameSize ushr 7) and 0x7F)
            out.writeByte(tit2FrameSize and 0x7F)
            out.writeShort(0x0003)
            out.writeInt(v24Tit2Payload.size)
            out.write(unsyncTit2)
        }.toByteArray()
        assertTrue(v24ChapPayload.size >= 256)
        // Encode CHAP size as raw 32-bit uint (non-synchsafe!) followed by a second CHAP frame
        val nonSynchChapFrame = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("CHAP".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(v24ChapPayload.size) // non-synchsafe!
            out.writeShort(0)
            out.write(v24ChapPayload)
        }.toByteArray()
        val secondChapPayload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("c5\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(40_000)
            out.writeInt(70_000)
            out.writeInt(-1)
            out.writeInt(-1)
            out.write(id3v24Frame("TIT2", byteArrayOf(3) + "Closing".toByteArray(StandardCharsets.UTF_8)))
        }.toByteArray()
        val v24Chapters = BinaryMediaChapterParser.parseBytes(
            "ep-v24-nonsynch",
            buildId3Tag(
                majorVersion = 4,
                flags = 0,
                frames = listOf(nonSynchChapFrame, id3v24Frame("CHAP", secondChapPayload)),
            ),
        )
        assertEquals(2, v24Chapters.size)
        assertEquals("Andrew\u2019s All-GOAT Team", v24Chapters[0].title)
        assertEquals("Closing", v24Chapters[1].title)

        // 4. MP4 chpl box with Windows-1252 bytes alongside valid UTF-8 title
        val chplMixed = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeByte(1)
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0)
            out.writeInt(0)
            out.writeByte(2)

            val t0 = "The NBA\u2019s Best".toByteArray(cp1252)
            out.writeLong(0L)
            out.writeByte(t0.size)
            out.write(t0)

            val t1 = "East\u2013West Debate".toByteArray(StandardCharsets.UTF_8)
            out.writeLong(300_000_000L)
            out.writeByte(t1.size)
            out.write(t1)
        }.toByteArray()
        val ftyp = mp4Box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(StandardCharsets.ISO_8859_1))
        val mp4Chapters = BinaryMediaChapterParser.parseBytes(
            "ep-mp4-mixed",
            ftyp + mp4Box("moov", mp4Box("udta", mp4Box("chpl", chplMixed))),
        )
        assertEquals(listOf("The NBA\u2019s Best", "East\u2013West Debate"), mp4Chapters.map { it.title })
    }

    @Test
    fun `ChapterExtractor repairs U+FFFD Tier 1 chapters from clean embedded audio and ShowNotesParser remaps C1 entities`() =
        runTest {
            val tmpDir = Files.createTempDirectory("epod-chap-repair-test").toFile()
            try {
                val cp1252 = Charset.forName("windows-1252")
                val cp1252Chap = ByteArrayOutputStream().apply {
                    val out = DataOutputStream(this)
                    out.write("chp0\u0000".toByteArray(StandardCharsets.ISO_8859_1))
                    out.writeInt(0)
                    out.writeInt(60_000)
                    out.writeInt(-1)
                    out.writeInt(-1)
                    out.write(
                        id3v23Frame(
                            "TIT2",
                            byteArrayOf(0) + "The NBA\u2019s Best Teammates".toByteArray(cp1252),
                        ),
                    )
                }.toByteArray()
                val mp3File = File(tmpDir, "ep-repair.audio").apply {
                    writeBytes(buildId3v23Tag(listOf(id3v23Frame("CHAP", cp1252Chap))))
                }

                // Case A: Tier 1 arrives with U+FFFD first, then download finishes and triggers extractEmbeddedFromAudioFile
                val localStore = InMemoryPodcastLocalStore()
                val apiWithCorruptJson = FakePocketCastsApi().apply {
                    showNotesResponse = ShowNotesResponse(
                        ShowNotesPodcastDto(
                            episodes = listOf(
                                ShowNotesEpisodeDto(
                                    uuid = "ep-1",
                                    showNotes = "<p>Notes</p>",
                                    chapters = listOf(
                                        PodcastIndexChapterDto(
                                            startTime = 0.0,
                                            endTime = 60.0,
                                            title = "The NBA\uFFFDs Best Teammates",
                                            url = "https://example.com/ch0",
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }
                val extractor = ChapterExtractor(apiWithCorruptJson, localStore)
                val episodeBeforeDl = QueuedEpisodeEntity(
                    uuid = "ep-1",
                    queuePosition = 0,
                    podcastUuid = "pod-1",
                )
                val initial = extractor.loadNotesAndChapters(episodeBeforeDl)
                assertEquals("The NBA\uFFFDs Best Teammates", initial.chapters.single().title)

                val repairedAfterDl = extractor.extractEmbeddedFromAudioFile("ep-1", mp3File)
                assertEquals("The NBA\u2019s Best Teammates", repairedAfterDl.single().title)
                assertEquals("https://example.com/ch0", repairedAfterDl.single().url)
                assertEquals(ChapterSource.PODCAST_INDEX_JSON, repairedAfterDl.single().source)

                // Case B: Pre-existing stale U+FFFD chapters in SQLite are repaired when Chapters opens with downloaded audio
                val staleStore = InMemoryPodcastLocalStore()
                staleStore.saveShowNotes(mapOf("ep-stale" to "<p>Cached</p>"))
                staleStore.replaceChapters(
                    "ep-stale",
                    listOf(
                        ChapterEntity(
                            episodeUuid = "ep-stale",
                            chapterIndex = 0,
                            startTimeMs = 0L,
                            endTimeMs = 60_000L,
                            title = "The NBA\uFFFDs Best Teammates",
                            url = "https://example.com/stale",
                            source = ChapterSource.PODCAST_INDEX_JSON,
                        ),
                    ),
                )
                val staleExtractor = ChapterExtractor(FakePocketCastsApi(), staleStore)
                val reopened = staleExtractor.loadNotesAndChapters(
                    QueuedEpisodeEntity(
                        uuid = "ep-stale",
                        queuePosition = 0,
                        podcastUuid = "pod-1",
                        localAudioPath = mp3File.absolutePath,
                        downloadStatus = DownloadStatus.DOWNLOADED,
                    ),
                )
                assertEquals("The NBA\u2019s Best Teammates", reopened.chapters.single().title)
                assertEquals("https://example.com/stale", reopened.chapters.single().url)
                assertEquals(
                    "The NBA\u2019s Best Teammates",
                    staleStore.getChapters("ep-stale").single().title,
                )

                // Case C: ShowNotesParser decodes Windows-1252 numeric entities cleanly
                val parsedNotes = ShowNotesParser.parse(
                    "<p>Michael&#146;s &#x92;quote&#x94; &#150; recap &#151; end</p>",
                )
                assertEquals(
                    "Michael\u2019s \u2019quote\u201D \u2013 recap \u2014 end",
                    parsedNotes.plainText,
                )
            } finally {
                tmpDir.deleteRecursively()
            }
        }

    private fun applyId3Unsync(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size)
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            out.write(b)
            if (b == 0xFF && i + 1 < bytes.size) {
                val next = bytes[i + 1].toInt() and 0xFF
                if (next == 0x00 || next >= 0xE0) {
                    out.write(0x00)
                }
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `buildShowNotesAnnotatedString applies linkColor and bold underline to valid timestamp spans`() {
        val block = ShowNotesBlock(
            text = "Intro at 01:23 and wrap at 12:34",
            timestamps = listOf(
                TimestampSpan(startIndex = 9, endIndex = 14, label = "01:23", positionMs = 83_000L),
                TimestampSpan(startIndex = 27, endIndex = 32, label = "12:34", positionMs = 754_000L),
            ),
        )

        val navyAccent = Color(0xFF1A4D7C)
        val styled = buildShowNotesAnnotatedString(block, linkColor = navyAccent)
        assertEquals(2, styled.spanStyles.size)
        styled.spanStyles.forEachIndexed { idx, range ->
            assertEquals(navyAccent, range.item.color)
            assertEquals(FontWeight.Bold, range.item.fontWeight)
            assertEquals(TextDecoration.Underline, range.item.textDecoration)
            assertEquals(block.timestamps[idx].startIndex, range.start)
            assertEquals(block.timestamps[idx].endIndex, range.end)
        }

        val defaultStyled = buildShowNotesAnnotatedString(block)
        assertEquals(Color.Unspecified, defaultStyled.spanStyles.first().item.color)
    }

    @Test
    fun `parses ID3v2_3 and ID3v2_4 extended headers, skips compressed or encrypted frames, and decodes UTF-16BE`() {
        // 1. ID3v2.3 extended header (flags = 0x40, 4-byte uint32 extSize=6 excluding itself -> 10 bytes total)
        val v23ExtHeader = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeInt(6)
            out.write(ByteArray(6))
        }.toByteArray()
        val utf16BeTitlePayload = byteArrayOf(2) + "UTF-16BE Chapter".toByteArray(StandardCharsets.UTF_16BE)
        val v23ChapPayload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("c_be\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(5_000)
            out.writeInt(25_000)
            out.writeInt(-1)
            out.writeInt(-1)
            out.write(id3v23Frame("TIT2", utf16BeTitlePayload))
        }.toByteArray()
        val v23CompressedChap = id3v23FrameWithFlags("CHAP", flags = 0x0080, payload = ByteArray(16))
        val v23EncryptedChap = id3v23FrameWithFlags("CHAP", flags = 0x0040, payload = ByteArray(16))
        val v23Tag = buildId3Tag(
            majorVersion = 3,
            flags = 0x40,
            frames = listOf(v23ExtHeader, v23CompressedChap, v23EncryptedChap, id3v23Frame("CHAP", v23ChapPayload)),
        )

        val v23Chapters = BinaryMediaChapterParser.parseBytes("ep-v23-ext", v23Tag)
        assertEquals(1, v23Chapters.size)
        assertEquals(5_000L, v23Chapters[0].startTimeMs)
        assertEquals(25_000L, v23Chapters[0].endTimeMs)
        assertEquals("UTF-16BE Chapter", v23Chapters[0].title)

        // 2. ID3v2.4 extended header (flags = 0x40, synchsafe size=6 including itself) + compressed/encrypted skip
        val v24ExtHeader = byteArrayOf(0x00, 0x00, 0x00, 0x06, 0x01, 0x00)
        val v24CompressedChap = id3v24FrameWithFlags("CHAP", flags = 0x0008, payload = ByteArray(16))
        val v24EncryptedChap = id3v24FrameWithFlags("CHAP", flags = 0x0004, payload = ByteArray(16))
        val v24SubEncryptedPayload = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write("c24_sub\u0000".toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(10_000)
            out.writeInt(40_000)
            out.writeInt(-1)
            out.writeInt(-1)
            out.write(id3v24FrameWithFlags("TIT2", flags = 0x0004, payload = byteArrayOf(3, 'B'.code.toByte(), 'A'.code.toByte(), 'D'.code.toByte())))
            out.write(id3v24Frame("TIT2", byteArrayOf(3) + "Real Title".toByteArray(StandardCharsets.UTF_8)))
        }.toByteArray()
        val v24Tag = buildId3Tag(
            majorVersion = 4,
            flags = 0x40,
            frames = listOf(v24ExtHeader, v24CompressedChap, v24EncryptedChap, id3v24Frame("CHAP", v24SubEncryptedPayload)),
        )

        val v24Chapters = BinaryMediaChapterParser.parseBytes("ep-v24-ext", v24Tag)
        assertEquals(1, v24Chapters.size)
        assertEquals(10_000L, v24Chapters[0].startTimeMs)
        assertEquals(40_000L, v24Chapters[0].endTimeMs)
        assertEquals("Real Title", v24Chapters[0].title)
    }

    @Test
    fun `ChapterTextDecoding handles UTF-8 BOM, rejects overlong and surrogate sequences, and supports trailing truncate`() {
        // UTF-8 BOM (EF BB BF) stripped cleanly
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "Caf\u00E9\u2014Notes".toByteArray(StandardCharsets.UTF_8)
        assertEquals("Caf\u00E9\u2014Notes", ChapterTextDecoding.decodeUtf8OrWindows1252(bomBytes))

        // Overlong 2-byte and 3-byte UTF-8 sequences fail validation and fall back cleanly
        val overlong2 = byteArrayOf(0xC0.toByte(), 0xAF.toByte())
        val overlong3 = byteArrayOf(0xE0.toByte(), 0x80.toByte(), 0xAF.toByte())
        assertEquals(-1, ChapterTextDecoding.validUtf8PrefixLength(overlong2, 0, overlong2.size))
        assertEquals(-1, ChapterTextDecoding.validUtf8PrefixLength(overlong3, 0, overlong3.size))
        assertFalse(ChapterTextDecoding.decodeUtf8OrWindows1252(overlong3).contains('\uFFFD'))

        // UTF-16 surrogate code point U+D800 (ED A0 80) fails validation
        val surrogate = byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte())
        assertEquals(-1, ChapterTextDecoding.validUtf8PrefixLength(surrogate, 0, surrogate.size))
        assertFalse(ChapterTextDecoding.decodeUtf8OrWindows1252(surrogate).contains('\uFFFD'))

        // Truncated trailing UTF-8 sequence drops cleanly when allowTrailingTruncate = true
        val truncated = "Hello ".toByteArray(StandardCharsets.UTF_8) +
            byteArrayOf(0xE2.toByte(), 0x80.toByte()) // Incomplete U+2019
        assertEquals(-1, ChapterTextDecoding.validUtf8PrefixLength(truncated, 0, truncated.size, allowTrailingTruncate = false))
        assertEquals(6, ChapterTextDecoding.validUtf8PrefixLength(truncated, 0, truncated.size, allowTrailingTruncate = true))
        assertEquals("Hello ", ChapterTextDecoding.decodeUtf8OrWindows1252(truncated, allowTrailingTruncate = true))
    }

    @Test
    fun `ChapterExtractor does not cache empty sentinel for episode UUIDs absent from show notes response`() = runTest {
        val localStore = InMemoryPodcastLocalStore()
        val fakeApi = FakePocketCastsApi().apply {
            showNotesResponse = ShowNotesResponse(
                podcast = ShowNotesPodcastDto(
                    uuid = "pod-1",
                    episodes = listOf(
                        ShowNotesEpisodeDto(uuid = "ep-present", showNotes = "<p>Present notes</p>"),
                    ),
                ),
            )
        }
        val extractor = ChapterExtractor(api = fakeApi, localStore = localStore)
        val epPresent = QueuedEpisodeEntity(uuid = "ep-present", queuePosition = 0, podcastUuid = "pod-1")
        val epAbsent = QueuedEpisodeEntity(uuid = "ep-absent", queuePosition = 1, podcastUuid = "pod-1")
        localStore.replaceQueue(listOf(epPresent, epAbsent))

        // Opening ep-present must NOT write "" sentinel for absent sibling ep-absent
        extractor.loadNotesAndChapters(epPresent)
        assertEquals("<p>Present notes</p>", localStore.getShowNotes("ep-present"))
        assertNull(localStore.getShowNotes("ep-absent"))

        // Opening ep-absent while still absent from catalog must NOT permanently cache "" sentinel
        val absentRes = extractor.loadNotesAndChapters(epAbsent)
        assertEquals(2, fakeApi.showNotesCallCount)
        assertFalse(absentRes.hasTransientFailure)
        assertNull(localStore.getShowNotes("ep-absent"))

        // Once ep-absent appears in catalog, reopening fetches its real notes cleanly
        fakeApi.showNotesResponse = ShowNotesResponse(
            podcast = ShowNotesPodcastDto(
                uuid = "pod-1",
                episodes = listOf(
                    ShowNotesEpisodeDto(uuid = "ep-absent", showNotes = "<p>Newly published notes</p>"),
                ),
            ),
        )
        val populatedRes = extractor.loadNotesAndChapters(epAbsent)
        assertEquals(3, fakeApi.showNotesCallCount)
        assertEquals("Newly published notes", populatedRes.showNotes.plainText)
        assertEquals("<p>Newly published notes</p>", localStore.getShowNotes("ep-absent"))
    }

    @Test
    fun `loadNotesAndChapters supports non-queued EpisodeNotesTarget and bounded show-notes LRU with cap, eviction, forceRefresh, and generation guard`() =
        runTest {
            val localStore = InMemoryPodcastLocalStore()
            val showNotesByPodcast = mutableMapOf(
                "pod-1" to ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-1",
                        episodes = listOf(
                            ShowNotesEpisodeDto(
                                uuid = "nq-1a",
                                showNotes = "<p>Non-queued 1A notes 01:30</p>",
                                chapters = listOf(PodcastIndexChapterDto(startTime = 0.0, title = "Start 1A")),
                            ),
                            ShowNotesEpisodeDto(
                                uuid = "nq-1b",
                                showNotes = "<p>Non-queued 1B notes</p>",
                            ),
                        ),
                    ),
                ),
                "pod-2" to ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-2",
                        episodes = listOf(ShowNotesEpisodeDto(uuid = "nq-2", showNotes = "<p>Pod 2</p>")),
                    ),
                ),
                "pod-3" to ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-3",
                        episodes = listOf(ShowNotesEpisodeDto(uuid = "nq-3", showNotes = "<p>Pod 3</p>")),
                    ),
                ),
                "pod-4" to ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-4",
                        episodes = listOf(ShowNotesEpisodeDto(uuid = "nq-4", showNotes = "<p>Pod 4</p>")),
                    ),
                ),
                "pod-huge" to ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-huge",
                        episodes = listOf(ShowNotesEpisodeDto(uuid = "nq-huge", showNotes = "X".repeat(20_000))),
                    ),
                ),
            )
            val fetchEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
            val fetchGate = kotlinx.coroutines.CompletableDeferred<ShowNotesResponse?>()
            var gatePod: String? = null
            val fetchedPodcasts = mutableListOf<String>()
            val fakeApi = FakePocketCastsApi().apply {
                onFetchPodcastShowNotes = { podUuid ->
                    fetchedPodcasts.add(podUuid)
                    if (podUuid == gatePod) {
                        fetchEntered.complete(Unit)
                        fetchGate.await()
                    } else {
                        showNotesByPodcast[podUuid]
                    }
                }
            }

            // Small byte cap (8 KB) & 3-podcast entry cap to exercise both bounds deterministically
            val extractor = ChapterExtractor(
                api = fakeApi,
                localStore = localStore,
                maxShowNotesLruEntries = 3,
                maxShowNotesLruBytes = 8 * 1024,
            )

            // 1. Non-queued EpisodeNotesTarget works cleanly even with empty queue
            val res1a = extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-1a", "pod-1"))
            assertEquals("Non-queued 1A notes 01:30", res1a.showNotes.plainText)
            assertEquals(1, res1a.chapters.size)
            assertEquals(listOf("pod-1"), fetchedPodcasts)

            // 2. Second non-queued episode in same podcast hits in-memory show-notes LRU (0 extra network calls!)
            val res1b = extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-1b", "pod-1"))
            assertEquals("Non-queued 1B notes", res1b.showNotes.plainText)
            assertEquals(listOf("pod-1"), fetchedPodcasts)

            // 3. forceRefreshRemote = true bypasses LRU and fetches fresh remote payload
            val refreshed1b = extractor.loadNotesAndChapters(
                EpisodeNotesTarget("nq-1b", "pod-1"),
                forceRefreshRemote = true,
            )
            assertEquals("Non-queued 1B notes", refreshed1b.showNotes.plainText)
            assertEquals(listOf("pod-1", "pod-1"), fetchedPodcasts)

            // 4. Entry cap (3 podcasts): populate pod-2, pod-3, touch pod-1, then add pod-4 -> evicts pod-2 (LRU)
            extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-2", "pod-2"))
            extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-3", "pod-3"))
            assertEquals(3, extractor.cachedShowNotesPodcastCount())
            // Touch pod-1 via new episode nq-1b after pruning SQLite so it reads from LRU
            localStore.pruneOrphanedMetadata(emptySet())
            extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-1b", "pod-1"))
            assertEquals("Touching pod-1 must hit LRU", 4, fetchedPodcasts.size)

            extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-4", "pod-4"))
            assertEquals(3, extractor.cachedShowNotesPodcastCount())
            assertEquals(5, fetchedPodcasts.size)

            // pod-2 was evicted (re-fetches), whereas pod-1 survived (0 extra network)
            localStore.pruneOrphanedMetadata(emptySet())
            extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-1a", "pod-1"))
            assertEquals("pod-1 should still be in LRU", 5, fetchedPodcasts.size)
            extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-2", "pod-2"))
            assertEquals("Evicted pod-2 must re-fetch", 6, fetchedPodcasts.size)

            // 5. Oversized podcast (> 8 KB byte cap) is skipped without evicting valid entries
            val countBeforeHuge = extractor.cachedShowNotesPodcastCount()
            val hugeRes = extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-huge", "pod-huge"))
            assertTrue(hugeRes.showNotes.plainText.isNotEmpty())
            assertEquals(countBeforeHuge, extractor.cachedShowNotesPodcastCount())

            // 6. Generation guard: clearCache() while fetch is in-flight prevents both LRU insert and SQLite write!
            localStore.pruneOrphanedMetadata(emptySet())
            gatePod = "pod-race"
            val inFlight = async {
                extractor.loadNotesAndChapters(EpisodeNotesTarget("nq-race", "pod-race"))
            }
            fetchEntered.await()
            extractor.clearCache()
            fetchGate.complete(
                ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-race",
                        episodes = listOf(
                            ShowNotesEpisodeDto(
                                uuid = "nq-race",
                                showNotes = "<p>Stale notes</p>",
                                chapters = listOf(PodcastIndexChapterDto(startTime = 0.0, title = "Stale Ch")),
                            ),
                        ),
                    ),
                ),
            )
            inFlight.await()
            assertEquals(0, extractor.cachedShowNotesPodcastCount())
            assertNull("Generation guard must prevent stale SQLite show-notes write", localStore.getShowNotes("nq-race"))
            assertTrue("Generation guard must prevent stale SQLite chapter write", localStore.getChapters("nq-race").isEmpty())
        }

    @Test
    fun `ChapterExtractor returns empty when logged out and synchronizes Room writes with persistenceMutex on clearCache`() =
        runTest {
            val localStore = InMemoryPodcastLocalStore()
            val persistenceMutex = Mutex()
            var loggedIn = false
            var fetchCalls = 0
            val fetchEntered = CompletableDeferred<Unit>()
            val fetchGate = CompletableDeferred<ShowNotesResponse?>()
            val fakeApi = FakePocketCastsApi().apply {
                onFetchPodcastShowNotes = {
                    fetchCalls++
                    fetchEntered.complete(Unit)
                    fetchGate.await()
                }
            }
            val extractor = ChapterExtractor(
                api = fakeApi,
                localStore = localStore,
                isLoggedInProvider = { loggedIn },
                persistenceMutex = persistenceMutex,
            )

            // 1. Logged-out call must short-circuit with zero network or DB reads/writes
            val loggedOutRes = extractor.loadNotesAndChapters(EpisodeNotesTarget("ep-out", "pod-out"))
            assertEquals("", loggedOutRes.showNotes.plainText)
            assertTrue(loggedOutRes.chapters.isEmpty())
            assertFalse(loggedOutRes.hasTransientFailure)
            assertEquals(0, fetchCalls)
            assertNull(localStore.getShowNotes("ep-out"))

            // 2. Concurrent sign-out + persistenceMutex wipe prevents Room resurrection
            loggedIn = true
            val inFlight = async {
                extractor.loadNotesAndChapters(EpisodeNotesTarget("ep-sync-wipe", "pod-sync-wipe"))
            }
            fetchEntered.await()
            persistenceMutex.withLock {
                loggedIn = false
                extractor.clearCache()
                localStore.clearAllUserData()
            }
            fetchGate.complete(
                ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-sync-wipe",
                        episodes = listOf(
                            ShowNotesEpisodeDto(
                                uuid = "ep-sync-wipe",
                                showNotes = "<p>Should not resurrect</p>",
                                chapters = listOf(PodcastIndexChapterDto(startTime = 0.0, title = "Ghost Chapter")),
                            ),
                        ),
                    ),
                ),
            )
            val raceResult = inFlight.await()
            assertEquals("", raceResult.showNotes.plainText)
            assertTrue(raceResult.chapters.isEmpty())
            assertEquals(0, extractor.cachedShowNotesPodcastCount())
            assertNull(localStore.getShowNotes("ep-sync-wipe"))
            assertTrue(localStore.getChapters("ep-sync-wipe").isEmpty())
        }

    private fun id3v23FrameWithFlags(id: String, flags: Int, payload: ByteArray): ByteArray {
        return ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write(id.toByteArray(StandardCharsets.ISO_8859_1))
            out.writeInt(payload.size)
            out.writeShort(flags)
            out.write(payload)
        }.toByteArray()
    }

    private fun id3v24FrameWithFlags(id: String, flags: Int, payload: ByteArray): ByteArray {
        return ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.write(id.toByteArray(StandardCharsets.ISO_8859_1))
            val s = payload.size
            out.writeByte((s ushr 21) and 0x7F)
            out.writeByte((s ushr 14) and 0x7F)
            out.writeByte((s ushr 7) and 0x7F)
            out.writeByte(s and 0x7F)
            out.writeShort(flags)
            out.write(payload)
        }.toByteArray()
    }
}
