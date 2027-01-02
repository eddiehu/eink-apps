package com.epod.reader.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.ui.screens.DecodedBitmapState
import com.epod.reader.ui.screens.resolveImagePlaceholderText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.epod.reader.ui.state.ReaderImageLoadContext

class ReaderImagePlaceholderTest {

    private val fakeImageBitmap = object : ImageBitmap {
        override val width: Int = 1
        override val height: Int = 1
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = false
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int,
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    private val loadedState = DecodedBitmapState.Loaded(fakeImageBitmap)

    @Test
    fun localCachedOrEpub_loadingSkipsTextEvenWithAltAndTitle() {
        assertNull(
            resolveImagePlaceholderText(
                localPath = "/cache/img.v2.png",
                decodeState = DecodedBitmapState.Loading,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = "Alt description",
                title = "Title punchline",
                loadContext = ReaderImageLoadContext(isDownloadingImages = true, isOnline = true),
                allowMultiline = true,
            ),
        )
        assertNull(
            resolveImagePlaceholderText(
                localPath = "/cache/anim.v2.png",
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = true,
                alt = "Alt description",
                title = null,
                loadContext = ReaderImageLoadContext(),
                allowMultiline = false,
            ),
        )
        assertNull(
            resolveImagePlaceholderText(
                localPath = "/cache/img.v2.png",
                decodeState = loadedState,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = "Alt",
                title = null,
                loadContext = ReaderImageLoadContext(),
                allowMultiline = true,
            ),
        )
    }

    @Test
    fun localDecodeFailed_rendersUnableToRenderWithOptionalAlt() {
        assertEquals(
            "Unable to render image",
            resolveImagePlaceholderText(
                localPath = "/cache/bad.v2.png",
                decodeState = DecodedBitmapState.Failed,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = null,
                title = null,
                loadContext = ReaderImageLoadContext(isOnline = true),
                allowMultiline = true,
            ),
        )
        assertEquals(
            "Unable to render GIF",
            resolveImagePlaceholderText(
                localPath = "/cache/bad.gif",
                decodeState = DecodedBitmapState.Failed,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = true,
                alt = null,
                title = null,
                loadContext = ReaderImageLoadContext(isOnline = false),
                allowMultiline = false,
            ),
        )
        assertEquals(
            "Unable to render image\nHover title",
            resolveImagePlaceholderText(
                localPath = "/cache/bad.v2.png",
                decodeState = DecodedBitmapState.Failed,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = "Fallback alt",
                title = "Hover title",
                loadContext = ReaderImageLoadContext(),
                allowMultiline = true,
            ),
        )
        assertEquals(
            "Unable to render GIF \u00B7 Loop caption",
            resolveImagePlaceholderText(
                localPath = "/cache/bad.gif",
                decodeState = DecodedBitmapState.Failed,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = true,
                alt = "Loop caption",
                title = null,
                loadContext = ReaderImageLoadContext(),
                allowMultiline = false,
            ),
        )
    }

    @Test
    fun downloadingInProgress_takesPrecedenceOverAltText() {
        val ctx = ReaderImageLoadContext(isDownloadingImages = true, isOnline = true)
        assertEquals(
            "Downloading image\u2026",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = "Alt should be hidden while downloading",
                title = "Title should be hidden while downloading",
                loadContext = ctx,
                allowMultiline = true,
            ),
        )
        assertEquals(
            "Downloading GIF\u2026",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = true,
                alt = "Animated alt",
                title = null,
                loadContext = ctx,
                allowMultiline = false,
            ),
        )
        // Downloading while online also takes precedence over isWifiOnlyBlocked
        assertEquals(
            "Downloading image\u2026",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = "Wifi alt",
                title = null,
                loadContext = ReaderImageLoadContext(
                    isDownloadingImages = true,
                    isOnline = true,
                    isWifiOnlyBlocked = true,
                ),
                allowMultiline = true,
            ),
        )
    }

    @Test
    fun offlineAndWifiOnlyBlocked_renderWithAltText() {
        val offline = ReaderImageLoadContext(isOnline = false)
        assertEquals(
            "Image unavailable offline",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = null,
                title = null,
                loadContext = offline,
                allowMultiline = true,
            ),
        )
        assertEquals(
            "GIF unavailable offline \u00B7 Cat gif",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = true,
                alt = "Cat gif",
                title = null,
                loadContext = offline,
                allowMultiline = false,
            ),
        )

        val wifiBlocked = ReaderImageLoadContext(isOnline = true, isWifiOnlyBlocked = true)
        assertEquals(
            "Image waiting for Wi-Fi\nDiagram alt",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = "Diagram alt",
                title = null,
                loadContext = wifiBlocked,
                allowMultiline = true,
            ),
        )
        assertEquals(
            "GIF waiting for Wi-Fi",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = true,
                alt = null,
                title = null,
                loadContext = wifiBlocked,
                allowMultiline = false,
            ),
        )
    }

    @Test
    fun downloadFailedAndUnavailableAndOnlineFallback_renderWithAltText() {
        val downloadingOnline = ReaderImageLoadContext(isDownloadingImages = true, isOnline = true)

        assertEquals(
            "Failed to load image\nBroken chart",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.DOWNLOAD_FAILED,
                isAnimated = false,
                alt = "Broken chart",
                title = null,
                loadContext = downloadingOnline,
                allowMultiline = true,
            ),
        )
        assertEquals(
            "Failed to load GIF \u00B7 Broken loop",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.DOWNLOAD_FAILED,
                isAnimated = true,
                alt = "Broken loop",
                title = null,
                loadContext = ReaderImageLoadContext(isOnline = false),
                allowMultiline = false,
            ),
        )

        assertEquals(
            "Image unavailable\nUnsupported src",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.UNAVAILABLE,
                isAnimated = false,
                alt = "Unsupported src",
                title = null,
                loadContext = downloadingOnline,
                allowMultiline = true,
            ),
        )
        assertEquals(
            "GIF unavailable",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = true,
                alt = null,
                title = null,
                loadContext = ReaderImageLoadContext(isOnline = false, isLocalBook = true),
                allowMultiline = true,
            ),
        )

        assertEquals(
            "Image unavailable\nOnline idle",
            resolveImagePlaceholderText(
                localPath = null,
                decodeState = null,
                unavailableReason = ImageUnavailableReason.NOT_CACHED,
                isAnimated = false,
                alt = "Online idle",
                title = null,
                loadContext = ReaderImageLoadContext(isOnline = true, isWifiOnlyBlocked = false, isDownloadingImages = false),
                allowMultiline = true,
            ),
        )
    }
}
