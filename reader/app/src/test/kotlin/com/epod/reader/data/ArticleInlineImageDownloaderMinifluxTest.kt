package com.epod.reader.data

import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testMinifluxAccount
import com.epod.reader.testutil.testMinifluxFeedCapabilities
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

@OptIn(ExperimentalCoroutinesApi::class)
class ArticleInlineImageDownloaderMinifluxTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun minifluxLocalOriginAccount_isForwardedWithoutAuthFlagAcrossAllInlineAndAnimatedPaths() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("miniflux_inline_media")
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val coversDir = File(filesDir, "covers").apply { mkdirs() }

        val minifluxAccount = testMinifluxAccount(serverBaseUrl = "http://miniflux.lan:8080")
        val inlineImgUrl = "http://miniflux.lan:8080/media/inline-photo.png"
        val prefetchImgUrl = "http://miniflux.lan:8080/media/prefetch-photo.png"
        val animatedGifUrl = "http://miniflux.lan:8080/media/anim.gif"

        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                inlineImgUrl to ReaderTestFixtures.makeValidPngHeader(120, 80),
                prefetchImgUrl to ReaderTestFixtures.makeValidPngHeader(160, 100),
                animatedGifUrl to ReaderTestFixtures.makeValidGif89a(width = 80, height = 60, frameCount = 2),
            ),
        )
        val artworkRepo = MonochromeArtworkRepository(
            coversDir = coversDir,
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            imageTranscoder = { raw, _, _ -> raw },
        )
        val docDao = InMemoryReaderDocumentDao()
        val feedBackend = FakeFeedBackend(capabilities = testMinifluxFeedCapabilities())
        val resolvedBackend = ResolvedTabBackend(
            account = minifluxAccount,
            feedBackend = feedBackend,
        )
        val dm = ContentDownloadManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { tab, accountId ->
                if (tab == TabSlot.FEED && accountId == minifluxAccount.id) resolvedBackend else null
            },
            documentDao = docDao,
            artworkRepository = artworkRepo,
            ioDispatcher = ioDispatcher,
        )

        // 1. downloadInlineImages path (persistInlineArticleHtml with downloadInlineImages = true)
        val inlineDoc = ReaderDocumentEntity(
            id = buildLocalDocId(minifluxAccount, "101"),
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = minifluxAccount.id.value,
            remoteId = "101",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Miniflux Inline",
            sourceUrl = "http://miniflux.lan:8080/posts/101",
            isFullTextFetched = false,
        )
        docDao.upsert(inlineDoc)
        val persistedInline = dm.persistInlineArticleHtml(
            doc = inlineDoc,
            rawHtmlContent = """<p>Body</p><img src="$inlineImgUrl" alt="Inline"/>""",
            isFullText = false,
            downloadInlineImages = true,
        )
        assertNotNull(persistedInline)
        assertTrue(dm.articleInlineImageFile(inlineDoc.id, inlineImgUrl).exists())
        assertEquals(minifluxAccount, assetDownloader.lastFetchAccountByUrl[inlineImgUrl])
        assertEquals(false, assetDownloader.lastFetchIncludeAuthByUrl[inlineImgUrl])

        // 2. prefetchFeedArticleImages path (persist HTML without inline images, then prefetch)
        val prefetchDoc = ReaderDocumentEntity(
            id = buildLocalDocId(minifluxAccount, "102"),
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = minifluxAccount.id.value,
            remoteId = "102",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Miniflux Prefetch",
            sourceUrl = "http://miniflux.lan:8080/posts/102",
            isFullTextFetched = false,
        )
        docDao.upsert(prefetchDoc)
        val persistedForPrefetch = dm.persistInlineArticleHtml(
            doc = prefetchDoc,
            rawHtmlContent = """<p>RSS</p><img src="$prefetchImgUrl" alt="Prefetch"/>""",
            isFullText = false,
            downloadInlineImages = false,
        )
        assertNotNull(persistedForPrefetch)
        assertTrue(dm.prefetchFeedArticleImages(persistedForPrefetch!!, colorMode = false))
        assertEquals(minifluxAccount, assetDownloader.lastFetchAccountByUrl[prefetchImgUrl])
        assertEquals(false, assetDownloader.lastFetchIncludeAuthByUrl[prefetchImgUrl])

        // 3. downloadAnimatedMedia path (getOrFetchAnimatedMediaFile)
        val animatedFile = dm.getOrFetchAnimatedMediaFile(
            src = animatedGifUrl,
            localPath = null,
            doc = persistedForPrefetch,
        )
        assertNotNull(animatedFile)
        assertTrue(animatedFile!!.exists())
        assertEquals(minifluxAccount, assetDownloader.lastFetchAccountByUrl[animatedGifUrl])
        assertEquals(false, assetDownloader.lastFetchIncludeAuthByUrl[animatedGifUrl])
        assertFalse(assetDownloader.lastFetchIncludeAuthByUrl.values.any { it })
    }
}
