package com.epod.reader.ui.state

import android.graphics.Bitmap
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.ViewerHighResImage
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconBitmap
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.engine.model.DocBlock
import java.io.File

/**
 * Facade for non-state-mutating bitmap, favicon, inline image region, high-res viewer,
 * and animated media loaders used by Home and Reader screens.
 */
class ReaderMediaFacade internal constructor(
    private val artworkRepository: MonochromeArtworkRepository,
    private val downloadManager: ContentDownloadManager,
    private val faviconCacheRepository: FaviconCacheRepository?,
    private val currentState: () -> ReaderUiState,
) {
    fun peekCachedCoverBitmap(docId: String): Bitmap? =
        artworkRepository.peekCachedBitmapOrNull(docId)

    fun peekCachedFavicon(doc: ReaderDocumentEntity): FaviconBitmap? =
        faviconCacheRepository?.peekCachedBitmap(doc)

    suspend fun loadFaviconBitmap(doc: ReaderDocumentEntity): FaviconBitmap? =
        faviconCacheRepository?.getOrLoadFavicon(doc)

    suspend fun loadFaviconsForPage(docs: List<ReaderDocumentEntity>): Map<String, FaviconBitmap?> =
        faviconCacheRepository?.loadFaviconsForPage(docs) ?: emptyMap()

    fun peekCachedSubscriptionFavicon(subscription: FeedSubscriptionEntity): FaviconBitmap? {
        val providerId = currentState().boundAccountFor(TabSlot.FEED)?.provider?.id.orEmpty()
        return faviconCacheRepository?.peekCachedBitmapForSubscription(subscription, providerId)
    }

    suspend fun loadSubscriptionFaviconBitmap(subscription: FeedSubscriptionEntity): FaviconBitmap? {
        val providerId = currentState().boundAccountFor(TabSlot.FEED)?.provider?.id.orEmpty()
        return faviconCacheRepository?.getOrLoadFaviconForSubscription(subscription, providerId)
    }

    suspend fun loadSubscriptionFaviconsForPage(
        subscriptions: List<FeedSubscriptionEntity>,
    ): Map<String, FaviconBitmap?> {
        val providerId = currentState().boundAccountFor(TabSlot.FEED)?.provider?.id.orEmpty()
        return faviconCacheRepository?.loadFaviconsForSubscriptions(subscriptions, providerId) ?: emptyMap()
    }

    fun peekLocalFileBitmap(filePath: String): Bitmap? =
        artworkRepository.peekLocalFileBitmap(filePath)

    fun peekViewerImageBitmap(localPath: String): Bitmap? =
        artworkRepository.peekLocalFileBitmap(
            localPath,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
        )

    fun peekLocalFileRegionBitmap(
        filePath: String,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxOutWidthPx: Int,
        maxOutHeightPx: Int,
        expectedSrcWidthPx: Int = 0,
        expectedSrcHeightPx: Int = 0,
    ): Bitmap? = artworkRepository.peekLocalFileRegionBitmap(
        filePath = filePath,
        srcLeft = srcLeft,
        srcTop = srcTop,
        srcWidth = srcWidth,
        srcHeight = srcHeight,
        maxOutWidthPx = maxOutWidthPx,
        maxOutHeightPx = maxOutHeightPx,
        expectedSrcWidthPx = expectedSrcWidthPx,
        expectedSrcHeightPx = expectedSrcHeightPx,
    )

    suspend fun loadCoverBitmap(doc: ReaderDocumentEntity): Bitmap? =
        artworkRepository.getCoverBitmap(
            cacheKey = doc.id,
            remoteUrl = doc.coverUrl,
            localCoverPath = doc.localCoverPath,
        )

    suspend fun loadInlineImageBitmap(localPath: String): Bitmap? =
        artworkRepository.decodeLocalFileBitmap(localPath)

    suspend fun loadViewerImageBitmap(localPath: String): Bitmap? =
        artworkRepository.decodeLocalFileBitmap(
            localPath,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
        )

    suspend fun loadViewerHighResImage(image: DocBlock.ImageBlock): ViewerHighResImage? =
        downloadManager.getOrFetchViewerHighResImage(
            doc = currentState().activeDoc,
            image = image,
        )

    suspend fun loadInlineImageRegionBitmap(
        localPath: String,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxOutWidthPx: Int,
        maxOutHeightPx: Int,
        expectedSrcWidthPx: Int = 0,
        expectedSrcHeightPx: Int = 0,
    ): Bitmap? = artworkRepository.decodeLocalFileRegionBitmap(
        filePath = localPath,
        srcLeft = srcLeft,
        srcTop = srcTop,
        srcWidth = srcWidth,
        srcHeight = srcHeight,
        maxOutWidthPx = maxOutWidthPx,
        maxOutHeightPx = maxOutHeightPx,
        expectedSrcWidthPx = expectedSrcWidthPx,
        expectedSrcHeightPx = expectedSrcHeightPx,
    )

    suspend fun loadAnimatedMediaFile(
        src: String,
        localPath: String?,
        fallbackAnimatedUrl: String? = null,
    ): File? = downloadManager.getOrFetchAnimatedMediaFile(
        src = src,
        localPath = localPath,
        fallbackAnimatedUrl = fallbackAnimatedUrl,
        doc = currentState().activeDoc,
    )
}
