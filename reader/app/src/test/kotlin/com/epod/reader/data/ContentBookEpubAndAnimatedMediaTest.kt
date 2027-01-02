package com.epod.reader.data

import android.content.ComponentCallbacks2
import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

@OptIn(ExperimentalCoroutinesApi::class)
class ContentBookEpubAndAnimatedMediaTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun loadParsedDocument_bookEpubCacheHitsBackfillsAndEvictsAcrossAllInvalidationTriggers() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_book_parse_cache")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        var colorMode = false
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            colorModeProvider = { colorMode },
            imageTranscoder = { raw, _, _ -> raw },
            colorImageTranscoder = { raw, _, _ -> raw },
        )
        val docDao = InMemoryReaderDocumentDao()
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
        )

        fun writeSampleBookEpub(dest: File, title: String, withInlineImage: Boolean) {
            dest.parentFile?.mkdirs()
            val pngBytes = ReaderTestFixtures.makeValidPngHeader(120, 180)
            val imgTag = if (withInlineImage) """<p><img src="img.png" alt="Figure"/></p>""" else ""
            val entries = linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>$title</dc:title>
                        <dc:creator>Test Author</dc:creator>
                        <meta name="cover" content="cover-img"/>
                        <meta name="calibre:series" content="Foundation"/>
                        <meta name="calibre:series_index" content="2"/>
                      </metadata>
                      <manifest>
                        <item id="cover-img" href="cover.png" media-type="image/png"/>
                        <item id="inline-img" href="img.png" media-type="image/png"/>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/cover.png" to pngBytes,
                "OEBPS/img.png" to pngBytes,
                "OEBPS/ch1.xhtml" to """
                    <html><body><h1>$title</h1><p>Opening paragraph of $title.</p>$imgTag</body></html>
                """.trimIndent().toByteArray(),
            )
            ReaderTestFixtures.writeZip(dest, entries)
        }

        fun makeBookEntity(
            id: String,
            epubFile: File,
            localCoverPath: String? = "existing_cover",
            seriesScanned: Boolean = true,
        ) = ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = "rw_1",
            remoteId = id,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book $id",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            localCoverPath = localCoverPath,
            seriesMetadataScanned = seriesScanned,
        )

        val bookAFile = dm.bookEpubFile("book_a")
        val bookBFile = dm.bookEpubFile("book_b")
        val bookCFile = dm.bookEpubFile("book_c")
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        writeSampleBookEpub(bookBFile, "Book B", withInlineImage = false)
        writeSampleBookEpub(bookCFile, "Book C", withInlineImage = false)

        val bookAScanned = makeBookEntity("book_a", bookAFile, localCoverPath = "preexisting", seriesScanned = true)
        val bookB = makeBookEntity("book_b", bookBFile)
        val bookC = makeBookEntity("book_c", bookCFile)
        docDao.upsert(bookAScanned)
        docDao.upsert(bookB)
        docDao.upsert(bookC)

        // 1. First load parses & caches; second load with missing cover/series hits cache AND backfills DB
        val parsedA1 = dm.loadParsedDocument(bookAScanned)
        val bookANeedingBackfill = bookAScanned.copy(localCoverPath = null, seriesMetadataScanned = false)
        docDao.upsert(bookANeedingBackfill)
        val parsedA2 = dm.loadParsedDocument(bookANeedingBackfill)
        assertSame("Second load of identical EPUB must hit in-memory LRU cache", parsedA1, parsedA2)
        val updatedRow = docDao.getById("book_a")!!
        assertNotNull("Cover path should backfill on cache hit", updatedRow.localCoverPath)
        assertTrue("Series metadata should backfill on cache hit", updatedRow.seriesMetadataScanned)
        assertEquals("Foundation", updatedRow.seriesName)
        assertEquals(2f, updatedRow.seriesIndex)

        // 2. isColorMode toggle keys cache separately
        colorMode = true
        val parsedAColor = dm.loadParsedDocument(bookAScanned)
        assertNotSame("Color mode toggle must miss mono cache entry", parsedA1, parsedAColor)
        colorMode = false
        assertSame("Mono cache entry remains warm in 2-entry LRU", parsedA1, dm.loadParsedDocument(bookAScanned))

        // 3. Purging epubAssetsCacheDir for an image-bearing book invalidates cache hit
        SafeKey.resolveChildDir(dm.epubAssetsCacheDir, "book_a").deleteRecursively()
        val parsedAAfterPurge = dm.loadParsedDocument(bookAScanned)
        assertNotSame("Purged epubAssetsCacheDir must force re-parse", parsedA1, parsedAAfterPurge)

        // 4. File mtime change invalidates cache entry
        bookAFile.setLastModified(bookAFile.lastModified() + 5_000L)
        val parsedAAfterMtime = dm.loadParsedDocument(bookAScanned)
        assertNotSame("Modified file mtime must force re-parse", parsedAAfterPurge, parsedAAfterMtime)

        // 5. invalidateTabDownloads(BOOKS) clears cache
        dm.invalidateTabDownloads(TabSlot.BOOKS)
        val parsedAAfterTabInv = dm.loadParsedDocument(bookAScanned)
        assertNotSame("invalidateTabDownloads(BOOKS) must clear book parse cache", parsedAAfterMtime, parsedAAfterTabInv)

        // 6. clearUnpinnedCache keeps pinned book cached and evicts unpinned book
        val parsedB1 = dm.loadParsedDocument(bookB)
        dm.clearUnpinnedCache(pinnedDocIds = setOf("book_a"))
        assertSame("Pinned book stays in parse cache", parsedAAfterTabInv, dm.loadParsedDocument(bookAScanned))
        // Re-write book B on disk and reload -> must be a cache miss
        writeSampleBookEpub(bookBFile, "Book B", withInlineImage = false)
        docDao.upsert(bookB)
        assertNotSame("Unpinned book must be evicted from parse cache", parsedB1, dm.loadParsedDocument(bookB))

        // 7. 2-entry LRU evicts eldest when 3rd book is parsed
        writeSampleBookEpub(bookCFile, "Book C", withInlineImage = false)
        docDao.upsert(bookC)
        val parsedAForLru = dm.loadParsedDocument(bookAScanned)
        val parsedBForLru = dm.loadParsedDocument(bookB)
        dm.loadParsedDocument(bookC)
        assertSame(parsedBForLru, dm.loadParsedDocument(bookB))
        assertNotSame("Eldest book_a should have been evicted by 2-entry LRU", parsedAForLru, dm.loadParsedDocument(bookAScanned))

        // 8. pruneDocumentContent, deleteDocumentLocalFiles, and clearAllLocalFiles evict cached entries
        val parsedABeforePrune = dm.loadParsedDocument(bookAScanned)
        dm.pruneDocumentContent("book_a")
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        docDao.upsert(bookAScanned)
        val parsedAAfterPrune = dm.loadParsedDocument(bookAScanned)
        assertNotSame("pruneDocumentContent must evict parse cache", parsedABeforePrune, parsedAAfterPrune)

        dm.deleteDocumentLocalFiles("book_a")
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        val parsedAAfterDelete = dm.loadParsedDocument(bookAScanned)
        assertNotSame("deleteDocumentLocalFiles must evict parse cache", parsedAAfterPrune, parsedAAfterDelete)

        dm.clearAllLocalFiles()
        writeSampleBookEpub(bookAFile, "Book A", withInlineImage = true)
        val parsedAAfterClearAll = dm.loadParsedDocument(bookAScanned)
        assertNotSame("clearAllLocalFiles must evict parse cache", parsedAAfterDelete, parsedAAfterClearAll)
    }


    @Test
    fun loadParsedDocument_accountIsolationMidParseInvalidationTrimMemoryCharCapAndRedownloadEviction() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_book_cache_hardening")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }
        val assetDownloader = FakeAssetDownloader()
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
            colorImageTranscoder = { raw, _, _ -> raw },
        )
        val docDao = InMemoryReaderDocumentDao()
        var parseHook: (() -> Unit)? = null
        var parseCalls = 0
        lateinit var dm: ContentDownloadManager
        dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
            maxParsedBookCacheChars = 150L,
            epubParser = { docId, epubFile, assetCacheRootDir, fallbackTitle, fallbackAuthor, preferredImageSuffix, isCancelled ->
                parseCalls++
                parseHook?.invoke()
                EpubParser.parse(
                    docId = docId,
                    epubFile = epubFile,
                    assetCacheRootDir = assetCacheRootDir,
                    fallbackTitle = fallbackTitle,
                    fallbackAuthor = fallbackAuthor,
                    preferredImageSuffix = preferredImageSuffix,
                    isCancelled = isCancelled,
                )
            },
        )

        fun writeBookEpub(dest: File, title: String, body: String) {
            dest.parentFile?.mkdirs()
            val entries = linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>$title</dc:title>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/ch1.xhtml" to "<html><body><p>$body</p></body></html>".toByteArray(),
            )
            ReaderTestFixtures.writeZip(dest, entries)
        }

        fun makeBook(id: String, accountId: String, epubFile: File) = ReaderDocumentEntity(
            id = id,
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = accountId,
            remoteId = id,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book $id",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            localCoverPath = "preexisting",
            seriesMetadataScanned = true,
        )

        val bookAFile = dm.bookEpubFile("book_a")
        val bookBFile = dm.bookEpubFile("book_b")
        writeBookEpub(bookAFile, "Book A", "A".repeat(100))
        writeBookEpub(bookBFile, "Book B", "B".repeat(100))

        val bookAAcct1 = makeBook("book_a", "acct_1", bookAFile)
        val bookAAcct2 = makeBook("book_a", "acct_2", bookAFile)
        val bookB = makeBook("book_b", "acct_1", bookBFile)
        docDao.upsert(bookAAcct1)
        docDao.upsert(bookB)

        // 1. Cross-account accountId isolates parsedBookCache keys
        val parsedAcct1 = dm.loadParsedDocument(bookAAcct1)
        docDao.upsert(bookAAcct2)
        val parsedAcct2 = dm.loadParsedDocument(bookAAcct2)
        assertNotSame("Different accountId must not share parsedBookCache entry", parsedAcct1, parsedAcct2)

        // 2. Char budget (150L) retains most-recent entry and evicts older entry when combined > budget
        docDao.upsert(bookAAcct1)
        val cachedA = dm.loadParsedDocument(bookAAcct1)
        val cachedB = dm.loadParsedDocument(bookB)
        assertSame("Most-recent book B must remain cached", cachedB, dm.loadParsedDocument(bookB))
        val reloadedA = dm.loadParsedDocument(bookAAcct1)
        assertNotSame("Older book A should be evicted when combined chars exceed 150", cachedA, reloadedA)

        // 3. Single oversized book (> 150 chars) still stays cached as the 1 most-recent entry
        val giantFile = dm.bookEpubFile("book_giant")
        writeBookEpub(giantFile, "Giant", "G".repeat(250))
        val bookGiant = makeBook("book_giant", "acct_1", giantFile)
        docDao.upsert(bookGiant)
        val parsedGiant = dm.loadParsedDocument(bookGiant)
        assertSame("Single oversized book must stay cached", parsedGiant, dm.loadParsedDocument(bookGiant))

        // 4. trimMemory below TRIM_MEMORY_RUNNING_LOW preserves cache; >= TRIM_MEMORY_RUNNING_LOW clears it
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertSame("TRIM_MEMORY_RUNNING_MODERATE must not clear parsedBookCache", parsedGiant, dm.loadParsedDocument(bookGiant))
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        val parsedGiantAfterTrim = dm.loadParsedDocument(bookGiant)
        assertNotSame("TRIM_MEMORY_RUNNING_LOW must clear parsedBookCache", parsedGiant, parsedGiantAfterTrim)

        // 5. Mid-parse trimMemory / eviction bumps epoch and skips stale cache insertion
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        parseHook = {
            parseHook = null
            dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        }
        val midTrimParsed = dm.loadParsedDocument(bookGiant)
        val afterMidTrimParsed = dm.loadParsedDocument(bookGiant)
        assertNotSame("Mid-parse trimMemory must prevent caching stale parse result", midTrimParsed, afterMidTrimParsed)

        // 6. Mid-parse tab invalidation prevents caching stale result & throws CancellationException
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        val callsBeforeInv = parseCalls
        parseHook = {
            parseHook = null
            dm.invalidateTabDownloads(TabSlot.BOOKS)
        }
        var caughtInvCancel = false
        try {
            dm.loadParsedDocument(bookGiant)
        } catch (_: CancellationException) {
            caughtInvCancel = true
        }
        assertTrue("Mid-parse invalidateTabDownloads must cancel", caughtInvCancel)
        assertEquals(callsBeforeInv + 1, parseCalls)
        dm.loadParsedDocument(bookGiant)
        assertEquals("Stale invalidated parse must not have been cached", callsBeforeInv + 2, parseCalls)

        // 7. Mid-parse coroutine cancellation throws CancellationException and does not cache
        dm.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        var cancelJob: Job? = null
        var caughtCoroutineCancel = false
        parseHook = {
            parseHook = null
            cancelJob?.cancel(CancellationException("User left reader mid-parse"))
        }
        cancelJob = launch(ioDispatcher) {
            try {
                dm.loadParsedDocument(bookGiant)
            } catch (_: CancellationException) {
                caughtCoroutineCancel = true
            }
        }
        advanceUntilIdle()
        assertTrue("Mid-parse coroutine cancel must throw CancellationException", caughtCoroutineCancel)
        val callsBeforeReload = parseCalls
        dm.loadParsedDocument(bookGiant)
        assertEquals("Cancelled parse must not populate cache", callsBeforeReload + 1, parseCalls)

        // 8. downloadBookEpub re-download evicts stale parsedBookCache entry
        val redownloadUrl = "https://cdn.example.com/book_redownload.epub"
        val freshEpubFile = File(tempDir, "fresh.epub")
        writeBookEpub(freshEpubFile, "Fresh Edition", "Updated content after re-download.")
        assetDownloader.binaryAssets[redownloadUrl] = freshEpubFile.readBytes()

        val cachedBeforeRedownload = dm.loadParsedDocument(bookAAcct1)
        val uncachedRow = bookAAcct1.copy(isDownloaded = false, localContentPath = null)
        docDao.upsert(uncachedRow)
        val redownloaded = dm.downloadBookEpub(uncachedRow, preloadedRawSourceUrl = redownloadUrl)
        assertNotNull(redownloaded)
        val parsedAfterRedownload = dm.loadParsedDocument(redownloaded!!)
        assertNotSame("downloadBookEpub must evict stale parsedBookCache entry", cachedBeforeRedownload, parsedAfterRedownload)
        assertEquals("Fresh Edition", parsedAfterRedownload.title)
    }


    @Test
    fun sniffRemoteBookSeriesMetadata_rethrowsAuthAndRateLimitFromUrlRefreshAndRateLimitFromRangeNotS3401() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_series_sniff_errors")
        val docDao = InMemoryReaderDocumentDao()
        val assetDownloader = FakeAssetDownloader()
        val booksBackend = FakeBooksBackend()
        val account = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single()
        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = assetDownloader,
            resolveBackend = { tab, _ ->
                if (tab == TabSlot.BOOKS) ResolvedTabBackend(account = account, booksBackend = booksBackend) else null
            },
            documentDao = docDao,
            artworkRepository = MonochromeArtworkRepository(File(tempDir, "covers"), assetDownloader, ioDispatcher),
            ioDispatcher = ioDispatcher,
        )

        val book = ReaderDocumentEntity(
            id = "rw_book_sniff",
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = "book_sniff",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Sniff Book",
            seriesMetadataScanned = false,
        )
        docDao.upsert(book)

        // 1. Unauthorized from booksBackend.refreshBookDownloadUrl must propagate (not be swallowed)
        booksBackend.refreshUrlHandler = { throw BackendException.Unauthorized(401, "Token expired") }
        val unauthErr = runCatching { dm.sniffRemoteBookSeriesMetadata(book) }.exceptionOrNull()
        assertTrue("Expected Unauthorized to propagate, got $unauthErr", unauthErr is BackendException.Unauthorized)

        // 2. RateLimited from booksBackend.refreshBookDownloadUrl must propagate
        booksBackend.refreshUrlHandler = { throw BackendException.RateLimited(30_000L, "Slow down") }
        val rateErr = runCatching { dm.sniffRemoteBookSeriesMetadata(book) }.exceptionOrNull()
        assertTrue("Expected RateLimited to propagate, got $rateErr", rateErr is BackendException.RateLimited)

        // 3. RateLimited from Range request on preloaded URL must propagate
        booksBackend.refreshUrlHandler = null
        val rateUrl = "https://s3.example.com/rate_limited.epub"
        assetDownloader.fetchRangeHandler = { url, _, _, _, _ ->
            when (url) {
                rateUrl -> throw BackendException.RateLimited(10_000L, "Rate limited")
                else -> throw BackendException.Unauthorized(401, "S3 401")
            }
        }
        val rangeRateErr = runCatching {
            dm.sniffRemoteBookSeriesMetadata(book, preloadedRawSourceUrl = rateUrl)
        }.exceptionOrNull()
        assertTrue("Expected Range 429 to propagate as RateLimited, got $rangeRateErr", rangeRateErr is BackendException.RateLimited)

        // 4. Unauthorized (401) from unauthenticated S3 presigned Range request must NOT propagate as Unauthorized
        val s3UnauthUrl = "https://s3.example.com/s3_401.epub"
        val s3Result = runCatching {
            dm.sniffRemoteBookSeriesMetadata(book, preloadedRawSourceUrl = s3UnauthUrl)
        }
        assertTrue("S3 401 on Range request must NOT throw Unauthorized: ${s3Result.exceptionOrNull()}", s3Result.isSuccess)
        assertNull(s3Result.getOrNull())
    }


    @Test
    fun getOrFetchAnimatedMediaFile_rejectsOversizedAnimatedGifDimensionsBeforeCaching() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_anim_dim_cap")
        val docDao = InMemoryReaderDocumentDao()
        val assetDownloader = FakeAssetDownloader()
        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = assetDownloader,
            resolveBackend = { _, _ -> null },
            documentDao = docDao,
            artworkRepository = MonochromeArtworkRepository(File(tempDir, "covers"), assetDownloader, ioDispatcher),
            ioDispatcher = ioDispatcher,
        )

        // Build a minimal animated GIF89a with 2 graphic control extension frames and 3000x3000 dimensions (> 2048 dim & > 4M px)
        val hugeGif = byteArrayOf(
            'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
            (3000 and 0xFF).toByte(), ((3000 ushr 8) and 0xFF).toByte(),
            (3000 and 0xFF).toByte(), ((3000 ushr 8) and 0xFF).toByte(),
            0x00, 0x00, 0x00,
            // Frame 1 GCE + Image Descriptor
            0x21, 0xF9.toByte(), 0x04, 0x00, 0x05, 0x00, 0x00, 0x00,
            0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00,
            // Frame 2 GCE + Image Descriptor
            0x21, 0xF9.toByte(), 0x04, 0x00, 0x05, 0x00, 0x00, 0x00,
            0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00,
            0x3B,
        )
        val url = "https://cdn.example.com/pixelbomb.gif"
        assetDownloader.binaryAssets[url] = hugeGif

        val fetched = dm.getOrFetchAnimatedMediaFile(src = url, localPath = null)
        assertNull("Animated GIF exceeding 2048px / 4M px ceiling must be rejected", fetched)
    }


    @Test
    fun networkIoRunsOutsideMutexForStripe_andConcurrentSameBookDownloadCoalescesSafely() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cdm_lock_free_network")
        val docDao = InMemoryReaderDocumentDao()
        val baseDownloader = FakeAssetDownloader()
        val account = InMemoryAccountStore.readwiseLegacySnapshot().accounts.single()

        // Find two distinct doc IDs that collide on the exact same mutexFor(docId) 64-stripe
        val idA = "stripe_doc_0"
        val stripeA = (idA.hashCode() and 0x7FFFFFFF) % 64
        val idB = (1..500).map { "stripe_doc_$it" }.first { (it.hashCode() and 0x7FFFFFFF) % 64 == stripeA }

        val slowHtmlStarted = CompletableDeferred<Unit>()
        val releaseSlowHtml = CompletableDeferred<Unit>()
        val slowFeedBackend = object : FakeFeedBackend() {
            override suspend fun fetchArticleHtml(
                account: AccountRecord,
                remoteId: String,
            ): com.epod.reader.backends.model.NormalizedDocument {
                if (remoteId == idA) {
                    slowHtmlStarted.complete(Unit)
                    releaseSlowHtml.await()
                }
                return com.epod.reader.testutil.testNormalizedDocument(
                    remoteId = remoteId,
                    tabSlot = TabSlot.FEED,
                    location = com.epod.reader.backends.model.NormalizedArticleLocation.FEED,
                    title = "Title $remoteId",
                    htmlContent = "<p>Body $remoteId <img src=\"https://cdn.example.com/img_$remoteId.png\"/></p>",
                )
            }
        }

        // Prepare EPUB bytes and a gated downloader for same-book concurrency test
        val epubBytesFile = File(tempDir, "sample_coalesce.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubBytesFile,
            title = "Coalesced Book",
            chapters = listOf("Ch 1" to "<html><body><p>Hello world</p></body></html>"),
        )
        val epubUrl = "https://cdn.example.com/coalesce.epub"
        baseDownloader.binaryAssets[epubUrl] = epubBytesFile.readBytes()

        val epubTransferStarted = CompletableDeferred<Unit>()
        val releaseEpubTransfer = CompletableDeferred<Unit>()
        var epubDownloadCalls = 0
        val gatedDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
            override suspend fun downloadToFile(
                url: String,
                destFile: File,
                resumePartFile: File,
                maxBytes: Long,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
            ): File {
                if (url == epubUrl) {
                    epubDownloadCalls++
                    epubTransferStarted.complete(Unit)
                    releaseEpubTransfer.await()
                }
                return baseDownloader.downloadToFile(
                    url = url,
                    destFile = destFile,
                    resumePartFile = resumePartFile,
                    maxBytes = maxBytes,
                    account = account,
                    includeAccountAuthIfSameOrigin = includeAccountAuthIfSameOrigin,
                    acceptHeader = acceptHeader,
                )
            }
        }

        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = gatedDownloader,
            resolveBackend = { tab, _ ->
                when (tab) {
                    TabSlot.FEED -> ResolvedTabBackend(account = account, feedBackend = slowFeedBackend)
                    TabSlot.BOOKS -> ResolvedTabBackend(account = account, booksBackend = FakeBooksBackend())
                    else -> null
                }
            },
            documentDao = docDao,
            artworkRepository = MonochromeArtworkRepository(File(tempDir, "covers"), gatedDownloader, ioDispatcher),
            ioDispatcher = ioDispatcher,
        )

        val docA = ReaderDocumentEntity(
            id = idA,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = idA,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Doc A",
        )
        val docB = docA.copy(id = idB, remoteId = idB, title = "Doc B")
        docDao.upsert(docA)
        docDao.upsert(docB)

        // 1. Slow download on docA must NOT block docB even though both hash to the same 64-stripe mutex!
        // Also downloadInlineImages = false returns HTML immediately without waiting for inline images.
        val jobA = async { dm.downloadArticle(docA, downloadInlineImages = false) }
        testScheduler.runCurrent()
        assertTrue("Expected docA remote fetch to start", slowHtmlStarted.isCompleted)

        val resultB = dm.downloadArticle(docB, downloadInlineImages = false)
        assertNotNull("docB on same mutex stripe must complete while docA is stalled on network", resultB)
        assertTrue(resultB!!.isDownloaded)
        assertEquals(0, baseDownloader.streamedBytesReadByUrl.size)

        releaseSlowHtml.complete(Unit)
        val resultA = jobA.await()
        assertNotNull(resultA)
        assertTrue(resultA!!.isDownloaded)

        // 2. Concurrent downloadBookEpub for the SAME book coalesces safely via per-book transfer lock (only 1 transfer)
        val bookDoc = ReaderDocumentEntity(
            id = "book_coalesce",
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = account.id.value,
            remoteId = "book_coalesce",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Coalesced Book",
        )
        docDao.upsert(bookDoc)

        val dl1 = async { dm.downloadBookEpub(bookDoc, preloadedRawSourceUrl = epubUrl) }
        testScheduler.runCurrent()
        assertTrue(epubTransferStarted.isCompleted)

        val dl2 = async { dm.downloadBookEpub(bookDoc, preloadedRawSourceUrl = epubUrl) }
        testScheduler.runCurrent()
        assertEquals("Second concurrent download of same book must wait on per-book lock", 1, epubDownloadCalls)

        releaseEpubTransfer.complete(Unit)
        val r1 = dl1.await()
        val r2 = dl2.await()
        assertNotNull(r1)
        assertNotNull(r2)
        assertTrue(r1!!.isDownloaded)
        assertTrue(r2!!.isDownloaded)
        assertEquals("Second caller must observe downloaded book and skip redundant transfer", 1, epubDownloadCalls)
    }


    @Test
    fun animatedMedia_streamsGifFirstFrameCapsTotalCacheHandlesFallbackMarkersAndCorruptPart() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("anim_cache_and_fallback")
        var now = 1_700_800_000_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val largeGif = ReaderTestFixtures.makeValidGif89a(width = 40, height = 40, frameCount = 2, extraFrame1PaddingSubBlocks = 250)
        val animGif = ReaderTestFixtures.makeValidGif89a(12, 12, frameCount = 2)
        val animWebp = ReaderTestFixtures.makeValidWebpVp8x(12, 12, animated = true)
        val staticPng = ReaderTestFixtures.makeValidPngHeader(12, 12)
        val hugeGifUrl = "https://cdn.example.com/huge_anim.gif"
        val anim1Url = "https://cdn.example.com/a1.gif"
        val anim2Url = "https://cdn.example.com/a2.gif"
        val staticThumbUrl = "https://readwise-assets.s3.amazonaws.com/still_thumb.png"
        val substackGifUrl = "https://substackcdn.com/image/fetch/\$s_!He7O!,f_auto,q_auto:good,fl_progressive:steep/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fclip_550x367.gif"
        val substackWebpUrl = "https://substackcdn.com/image/fetch/\$s_!He7O!,f_webp,q_auto:good,fl_lossy/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fclip_550x367.gif"
        val directSubstackWebpOnly = "https://substackcdn.com/image/fetch/\$s_!Abc!,f_auto/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fwebp_only.gif"
        val directWebpRewritten = "https://substackcdn.com/image/fetch/\$s_!Abc!,f_webp,fl_lossy/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fwebp_only.gif"
        val transientUrl = "https://cdn.example.com/transient.gif"
        val permMissingUrl = "https://cdn.example.com/perm_404.gif"
        val resumeRetryUrl = "https://cdn.example.com/resume_retry.gif"

        val baseDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                hugeGifUrl to largeGif,
                anim1Url to animGif,
                anim2Url to animGif,
                staticThumbUrl to staticPng,
                substackGifUrl to animGif,
                directWebpRewritten to animWebp,
                directSubstackWebpOnly to animGif,
                transientUrl to animGif,
                resumeRetryUrl to animGif,
            ),
            failDownloadStatusByUrl = mutableMapOf(substackWebpUrl to 404, permMissingUrl to 404),
        )
        var throwIoOnceForUrl: String? = null
        var corruptedPartAttempted = false
        val flakyDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
            override suspend fun downloadToFile(
                url: String,
                destFile: File,
                resumePartFile: File,
                maxBytes: Long,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
            ): File {
                if (throwIoOnceForUrl == url) {
                    throwIoOnceForUrl = null
                    throw BackendException.Network("Temporary connection reset", IOException("reset"))
                }
                if (resumePartFile.exists() && resumePartFile.length() > 0L && !corruptedPartAttempted) {
                    corruptedPartAttempted = true
                    destFile.parentFile?.mkdirs()
                    destFile.writeBytes("CORRUPT".toByteArray(StandardCharsets.UTF_8))
                    return destFile
                }
                return baseDownloader.downloadToFile(url, destFile, resumePartFile, maxBytes, account, includeAccountAuthIfSameOrigin, acceptHeader)
            }
        }
        val dao = InMemoryReaderDocumentDao()
        val artwork = MonochromeArtworkRepository(
            coversDir = File(tempDir, "covers"),
            assetDownloader = flakyDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
            colorImageTranscoder = { raw, _, _ -> raw },
        )
        val dm = ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = flakyDownloader,
            resolveBackend = { _, _ -> ResolvedTabBackend(account = acc) },
            documentDao = dao,
            artworkRepository = artwork,
            ioDispatcher = ioDispatcher,
            maxAnimatedCacheTotalBytes = 150L,
            nowMs = { now },
        )

        // 1. Huge GIF streams fewer than full file bytes during inline backfill
        val htmlFile = dm.articleHtmlFile("art_gif").apply {
            parentFile?.mkdirs()
            writeText("""<p>See <img src="$hugeGifUrl"></p>""")
        }
        val doc = ReaderDocumentEntity(
            id = "art_gif", tabSlot = TabSlot.LATER.name, accountId = acc.id.value,
            kind = DocumentKinds.ARTICLE, location = DocumentLocations.LATER,
            title = "GIF Article", isDownloaded = true, localContentPath = htmlFile.absolutePath,
        )
        dao.upsert(doc)
        assertTrue(dm.backfillMissingInlineImages(doc))
        assertTrue((baseDownloader.streamedBytesReadByUrl[hugeGifUrl] ?: Long.MAX_VALUE) < largeGif.size.toLong())

        // 2. Legacy .animfail marker purged + fallbackAnimatedUrl succeeds; Substack f_webp preferred
        dm.animatedMediaCacheDir.mkdirs()
        val legacyMarker = SafeKey.resolveChildFile(dm.animatedMediaCacheDir, substackGifUrl, ".animfail").apply { writeText(now.toString()) }
        val resolvedFallback = dm.getOrFetchAnimatedMediaFile(staticThumbUrl, localPath = null, fallbackAnimatedUrl = substackGifUrl)
        assertNotNull(resolvedFallback)
        assertFalse(legacyMarker.exists())
        assertTrue(resolvedFallback!!.readBytes().contentEquals(animGif))
        assertTrue(dm.getOrFetchAnimatedMediaFile(directSubstackWebpOnly, localPath = null)!!.readBytes().contentEquals(animWebp))

        // 3. Transient network error skips .animfail2 and retries; permanent 404 writes .animfail2
        throwIoOnceForUrl = transientUrl
        assertNull(dm.getOrFetchAnimatedMediaFile(transientUrl, localPath = null))
        assertFalse(SafeKey.resolveChildFile(dm.animatedMediaCacheDir, transientUrl, ".animfail2").exists())
        assertNotNull(dm.getOrFetchAnimatedMediaFile(transientUrl, localPath = null))
        assertNull(dm.getOrFetchAnimatedMediaFile(permMissingUrl, localPath = null))
        assertTrue(SafeKey.resolveChildFile(dm.animatedMediaCacheDir, permMissingUrl, ".animfail2").exists())

        // 4. Corrupted .animbin.part deletes part and retries cleanly from byte 0
        SafeKey.resolveChildFile(dm.animatedMediaCacheDir, resumeRetryUrl, ".animbin.part").writeBytes("BAD_PART".toByteArray(StandardCharsets.UTF_8))
        val cleanRetry = dm.getOrFetchAnimatedMediaFile(resumeRetryUrl, localPath = null)
        assertTrue(corruptedPartAttempted)
        assertTrue(cleanRetry!!.readBytes().contentEquals(animGif))

        // 5. Animated cache 150B budget evicts oldest sibling
        val f1 = dm.getOrFetchAnimatedMediaFile(anim1Url, localPath = null)!!
        now += 1_000L
        val f2 = dm.getOrFetchAnimatedMediaFile(anim2Url, localPath = null)!!
        assertFalse(f1.exists())
        assertTrue(f2.exists())
    }


    @Test
    fun seriesSniffClassification_marksPermanentFailuresScannedPreservesTransientAndHandlesDeleted() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("series_sniff_classification")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val noOpfZipBytes = ByteArrayOutputStream().also { out ->
            ReaderTestFixtures.writeZip(out, mapOf("mimetype" to "application/epub+zip".toByteArray(StandardCharsets.UTF_8)))
        }.toByteArray()
        val urlCorrupt = "https://s3.example.com/corrupt.epub"
        val urlOversized200 = "https://s3.example.com/oversized200.epub"
        val url410 = "https://s3.example.com/gone410.epub"
        val url503 = "https://s3.example.com/flaky503.epub"
        val urlIo = "https://s3.example.com/neterr.epub"
        val url403Expired = "https://s3.example.com/expired403.epub"
        val booksBackend = FakeBooksBackend(
            rawDownloadUrlByDocId = mutableMapOf(
                "b_null_url" to null,
                "b_410_post_refresh" to url410,
                "b_503" to url503,
                "b_io" to urlIo,
                "b_403_no_refresh_url" to null,
            ),
            deletedRemoteIds = mutableSetOf("b_deleted"),
            failFetchIds = mutableSetOf("b_refresh_503"),
        )
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(urlCorrupt to "not-a-zip".toByteArray(StandardCharsets.UTF_8)),
            serveRangeFromBinaryAssets = true,
            fetchRangeHandler = { url, rangeHeader, maxBytes, account, includeAuth ->
                when (url) {
                    urlOversized200 -> null
                    url410 -> throw BackendException.PermanentProtocol(410, "Gone")
                    url503 -> throw BackendException.TransientServer(503, "Unavailable")
                    urlIo -> throw IOException("Connection reset")
                    url403Expired -> throw BackendException.PermanentProtocol(403, "Expired")
                    else -> FakeAssetDownloader(
                        binaryAssets = mutableMapOf(urlCorrupt to "not-a-zip".toByteArray(StandardCharsets.UTF_8)),
                        serveRangeFromBinaryAssets = true,
                    ).fetchRangeBytes(url, rangeHeader, maxBytes, account, includeAuth)
                }
            },
        )
        val localNoOpfFile = File(tempDir, "local_noopf.epub").apply { writeBytes(noOpfZipBytes) }
        fun bookDoc(id: String, seriesName: String = "KeepSeries", seriesIndex: Float? = 4f, localPath: String? = null) =
            ReaderDocumentEntity(
                id = id, tabSlot = TabSlot.BOOKS.name, accountId = acc.id.value, remoteId = id,
                kind = DocumentKinds.BOOK, location = DocumentLocations.LATER, shelf = "want_to_read", title = id,
                seriesName = seriesName, seriesIndex = seriesIndex, seriesMetadataScanned = false,
                isDownloaded = localPath != null, localContentPath = localPath,
            )
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                bookDoc("b_null_url"), bookDoc("b_blank_preloaded"), bookDoc("b_corrupt_zip"),
                bookDoc("b_oversized_200"), bookDoc("b_410_post_refresh"), bookDoc("b_403_no_refresh_url"),
                bookDoc("b_local_no_opf", localPath = localNoOpfFile.absolutePath),
                bookDoc("b_503", seriesName = "", seriesIndex = null),
                bookDoc("b_io", seriesName = "", seriesIndex = null),
                bookDoc("b_refresh_503", seriesName = "", seriesIndex = null),
                bookDoc("b_deleted", seriesName = "", seriesIndex = null),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir, ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
            documentDao = docDao, preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            assetDownloader = assetDownloader, booksBackend = booksBackend,
        )

        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_null_url")!!))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_blank_preloaded")!!, preloadedRawSourceUrl = "   "))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_corrupt_zip")!!, preloadedRawSourceUrl = urlCorrupt))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_oversized_200")!!, preloadedRawSourceUrl = urlOversized200))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_410_post_refresh")!!, preloadedRawSourceUrl = url403Expired))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_403_no_refresh_url")!!, preloadedRawSourceUrl = url403Expired))
        assertNull(harness.downloadManager.scanLocalBookSeriesMetadata(docDao.getById("b_local_no_opf")!!))
        for (permId in listOf("b_null_url", "b_blank_preloaded", "b_corrupt_zip", "b_oversized_200", "b_410_post_refresh", "b_403_no_refresh_url", "b_local_no_opf")) {
            val entity = docDao.getById(permId)!!
            assertTrue(entity.seriesMetadataScanned)
            assertEquals("KeepSeries", entity.seriesName)
            assertEquals(4f, entity.seriesIndex!!, 0.001f)
        }
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_503")!!))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_io")!!))
        assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_refresh_503")!!))
        for (transId in listOf("b_503", "b_io", "b_refresh_503")) {
            assertFalse(docDao.getById(transId)!!.seriesMetadataScanned)
        }
        assertTrue(runCatching { harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_deleted")!!) }.exceptionOrNull() is BackendException.Deleted)
    }


    @Test
    fun downloadBookEpub_skipsMeteredWifiOnlyRefreshes403WithoutAuthAndRejectsCorruptZip() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val expiredUrl = "https://s3.example.com/books/expired.epub"
        val freshUrl = "https://s3.example.com/books/fresh.epub"
        val corruptUrl = "https://s3.example.com/books/corrupt.epub"
        val book = ReaderDocumentEntity(
            id = "b_1", tabSlot = TabSlot.BOOKS.name, accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "b_1", kind = DocumentKinds.BOOK, location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf, title = "Good EPUB",
        )
        val docDao = InMemoryReaderDocumentDao(listOf(book))
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(freshUrl to ReaderTestFixtures.minimalEpubBytes("Good EPUB"), corruptUrl to "not-a-zip".toByteArray()),
            failDownloadStatusByUrl = mutableMapOf(expiredUrl to 403),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(testNormalizedBook(remoteDocId = "b_1", shelf = NormalizedBookShelf.CURRENTLY_READING, rawDownloadUrl = freshUrl)),
            rawDownloadUrlByDocId = mutableMapOf("b_1" to freshUrl),
        )
        val harness = TestSyncHarness(
            tempDir = tempFolder.newFolder("dm_wifi_403_corrupt"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
            documentDao = docDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = true),
            networkMonitor = network,
            assetDownloader = assetDownloader,
            booksBackend = booksBackend,
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
        assertFalse("Metered wifiOnly must skip EPUB download", docDao.getById("b_1")!!.isDownloaded)

        network.setState(isConnected = true, isUnmeteredWifi = true)
        val downloaded = harness.downloadManager.downloadBookEpub(book, preloadedRawSourceUrl = expiredUrl)
        assertTrue(downloaded!!.isDownloaded)
        assertEquals(listOf("b_1"), booksBackend.refreshedUrlDocIds)
        assertEquals(false, assetDownloader.lastFetchIncludeAuthByUrl[freshUrl])

        val corruptErr = runCatching {
            harness.downloadManager.downloadBookEpub(book.copy(id = "b_corrupt", remoteId = "b_corrupt", isDownloaded = false, localContentPath = null), preloadedRawSourceUrl = corruptUrl)
        }.exceptionOrNull()
        assertTrue(corruptErr is IllegalStateException)
        assertFalse(harness.downloadManager.bookEpubFile("b_corrupt").exists())
    }

}
