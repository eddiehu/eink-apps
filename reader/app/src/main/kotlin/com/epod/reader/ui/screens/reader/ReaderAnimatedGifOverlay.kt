package com.epod.reader.ui.components

import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.drawable.AnimatedImageDrawable
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.viewinterop.AndroidView
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.engine.model.PageSlice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

@Composable
internal fun AnimatedGifSliceOverlay(
    slice: PageSlice.ImageSlice,
    yOffsetPx: Int = 0,
    shouldPlay: Boolean,
    badgeTextPaint: Paint,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
) {
    val density = LocalDensity.current
    var loadAttempt by remember(slice.src, slice.localPath, slice.linkUrl) { mutableIntStateOf(0) }
    var lastLoadReturnedNull by remember(slice.src, slice.localPath, slice.linkUrl) { mutableStateOf(false) }
    LaunchedEffect(shouldPlay) {
        if (shouldPlay && lastLoadReturnedNull) {
            lastLoadReturnedNull = false
            loadAttempt++
        }
    }
    val drawable by produceState<AnimatedImageDrawable?>(
        initialValue = null,
        slice.src,
        slice.localPath,
        slice.linkUrl,
        slice.widthPx,
        slice.heightPx,
        loadAttempt,
    ) {
        val loaded = withContext(Dispatchers.IO) {
            val file = loadAnimatedMediaFile(slice.src, slice.localPath, slice.linkUrl)
                ?: return@withContext null
            decodeAnimatedImageDrawable(
                file = file,
                maxWidthPx = slice.widthPx.coerceAtLeast(1),
                maxHeightPx = slice.heightPx.coerceAtLeast(1),
            )
        }
        lastLoadReturnedNull = loaded == null
        value = loaded
    }

    val viewController = remember { AnimatedImageViewController() }

    DisposableEffect(viewController, drawable) {
        onDispose {
            drawable?.stop()
        }
    }

    DisposableEffect(viewController, drawable, shouldPlay) {
        val current = drawable
        viewController.shouldPlay = shouldPlay
        if (current != null) {
            viewController.syncCurrentPlayback()
        }
        onDispose {
            current?.stop()
        }
    }

    val colors = EInkTheme.colors
    val bgArgb = colors.background.toArgb()
    val activeDrawable = drawable
    if (activeDrawable != null) {
        val showOverlayAltBadge = slice.showAltBadge && slice.widthPx >= 64 && slice.heightPx >= 40
        Box(
            modifier = Modifier
                .offset { IntOffset(slice.xPx, slice.yPx + yOffsetPx) }
                .size(
                    width = with(density) { slice.widthPx.toDp() },
                    height = with(density) { slice.heightPx.toDp() },
                ),
        ) {
            AndroidView(
                factory = { ctx ->
                    ImageView(ctx).apply {
                        setBackgroundColor(bgArgb)
                        isClickable = false
                        isLongClickable = false
                        isFocusable = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        scaleType = ImageView.ScaleType.FIT_XY
                        viewController.bind(this, activeDrawable, shouldPlay)
                    }
                },
                update = { view ->
                    view.setBackgroundColor(bgArgb)
                    viewController.bind(view, activeDrawable, shouldPlay)
                },
                onRelease = {
                    viewController.release()
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (showOverlayAltBadge) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawImageCornerBadge(
                        label = "ALT",
                        sliceX = 0f,
                        sliceY = 0f,
                        sliceWidth = size.width,
                        sliceHeight = size.height,
                        alignRight = false,
                        surfaceColor = colors.surfaceSubtle,
                        borderColor = colors.border,
                        textPaint = badgeTextPaint,
                    )
                }
            }
        }
    }
}

private fun decodeAnimatedImageDrawable(
    file: File,
    maxWidthPx: Int,
    maxHeightPx: Int,
): AnimatedImageDrawable? {
    val resized = runCatching {
        val source = ImageDecoder.createSource(file)
        ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
            val srcW = info.size.width
            val srcH = info.size.height
            if (!MonochromeLuminanceConverter.isWithinSourcePixelLimits(
                    widthPx = srcW,
                    heightPx = srcH,
                    maxDimPx = ContentDownloadManager.MAX_ANIMATED_SOURCE_DIM_PX,
                    maxPixels = ContentDownloadManager.MAX_ANIMATED_SOURCE_PIXELS,
                )
            ) {
                throw IllegalArgumentException("Animated image dimensions exceed limit: ${srcW}x${srcH}")
            }
            val scaled = computeAspectPreservingGifTargetSize(
                srcWidth = srcW,
                srcHeight = srcH,
                maxWidth = maxWidthPx,
                maxHeight = maxHeightPx,
            )
            if (scaled != null) {
                decoder.setTargetSize(scaled.first, scaled.second)
            }
        } as? AnimatedImageDrawable
    }.getOrNull()
    return resized?.apply {
        repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
    }
}

private class AnimatedImageViewController : View.OnAttachStateChangeListener {
    var activeDrawable: AnimatedImageDrawable? = null
    var shouldPlay: Boolean = false
    private var attachedView: ImageView? = null

    fun bind(view: ImageView, drawable: AnimatedImageDrawable, play: Boolean) {
        if (attachedView !== view) {
            attachedView?.removeOnAttachStateChangeListener(this)
            attachedView = view
            view.addOnAttachStateChangeListener(this)
        }
        val prev = activeDrawable
        if (prev !== drawable) {
            prev?.stop()
            activeDrawable = drawable
        }
        shouldPlay = play
        if (view.drawable !== drawable) {
            view.setImageDrawable(drawable)
        }
        syncPlaybackOnView(view)
    }

    fun syncCurrentPlayback() {
        val view = attachedView
        if (view != null) {
            syncPlaybackOnView(view)
        } else {
            activeDrawable?.stop()
        }
    }

    private fun syncPlaybackOnView(view: ImageView) {
        val drawable = activeDrawable ?: return
        if (shouldPlay && view.isAttachedToWindow) {
            if (!drawable.isRunning) {
                drawable.start()
            }
            view.post {
                if (shouldPlay && activeDrawable === drawable && view.isAttachedToWindow && !drawable.isRunning) {
                    drawable.start()
                }
            }
        } else {
            drawable.stop()
        }
    }

    fun release() {
        shouldPlay = false
        val view = attachedView
        attachedView = null
        view?.removeOnAttachStateChangeListener(this)
        activeDrawable?.stop()
        activeDrawable = null
        view?.setImageDrawable(null)
    }

    override fun onViewAttachedToWindow(v: View) {
        val view = v as? ImageView ?: return
        syncPlaybackOnView(view)
    }

    override fun onViewDetachedFromWindow(v: View) {
        activeDrawable?.stop()
    }
}

internal fun computeAspectPreservingGifTargetSize(
    srcWidth: Int,
    srcHeight: Int,
    maxWidth: Int,
    maxHeight: Int,
): Pair<Int, Int>? {
    val safeMaxW = maxWidth.coerceAtLeast(1)
    val safeMaxH = maxHeight.coerceAtLeast(1)
    if (srcWidth <= 0 || srcHeight <= 0) return null
    if (srcWidth <= safeMaxW && srcHeight <= safeMaxH) return null
    val scale = minOf(
        safeMaxW.toFloat() / srcWidth.toFloat(),
        safeMaxH.toFloat() / srcHeight.toFloat(),
    )
    val scaledW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
    val scaledH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
    return scaledW to scaledH
}
