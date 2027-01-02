package com.epod.reader.ui.screens

import androidx.compose.ui.graphics.ImageBitmap
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.model.resolveImageAltDisplay
import com.epod.reader.ui.state.ReaderImageLoadContext

internal sealed interface DecodedBitmapState {
    data object Loading : DecodedBitmapState
    data class Loaded(val bitmap: ImageBitmap) : DecodedBitmapState
    data object Failed : DecodedBitmapState
}

/**
 * Resolves placeholder text for an unrendered reader image or image-viewer sheet.
 *
 * Returns `null` while a local cached/EPUB file is actively decoding (`Loading`) so E-Ink
 * avoids double-refresh text flicker, and renders in-progress download status without alt text.
 */
internal fun resolveImagePlaceholderText(
    localPath: String?,
    decodeState: DecodedBitmapState?,
    unavailableReason: ImageUnavailableReason,
    isAnimated: Boolean,
    alt: String?,
    title: String?,
    loadContext: ReaderImageLoadContext,
    allowMultiline: Boolean,
): String? {
    val noun = if (isAnimated) "GIF" else "image"
    val capitalizedNoun = if (isAnimated) "GIF" else "Image"
    val statusText: String
    val includeAltText: Boolean

    if (!localPath.isNullOrBlank()) {
        when (decodeState) {
            is DecodedBitmapState.Loaded -> return null
            DecodedBitmapState.Loading, null -> return null
            DecodedBitmapState.Failed -> {
                statusText = "Unable to render $noun"
                includeAltText = true
            }
        }
    } else {
        when {
            loadContext.isLocalBook || unavailableReason == ImageUnavailableReason.UNAVAILABLE -> {
                statusText = "$capitalizedNoun unavailable"
                includeAltText = true
            }
            unavailableReason == ImageUnavailableReason.DOWNLOAD_FAILED -> {
                statusText = "Failed to load $noun"
                includeAltText = true
            }
            loadContext.isDownloadingImages && loadContext.isOnline -> {
                statusText = "Downloading $noun\u2026"
                includeAltText = false
            }
            !loadContext.isOnline -> {
                statusText = "$capitalizedNoun unavailable offline"
                includeAltText = true
            }
            loadContext.isWifiOnlyBlocked -> {
                statusText = "$capitalizedNoun waiting for Wi-Fi"
                includeAltText = true
            }
            else -> {
                statusText = "$capitalizedNoun unavailable"
                includeAltText = true
            }
        }
    }

    if (!includeAltText) return statusText
    val altPrimary = resolveImageAltDisplay(alt, title)?.primary ?: return statusText
    return if (allowMultiline) {
        "$statusText\n$altPrimary"
    } else {
        "$statusText \u00B7 $altPrimary"
    }
}
