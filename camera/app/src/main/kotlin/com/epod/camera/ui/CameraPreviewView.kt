package com.epod.camera.ui

import android.graphics.SurfaceTexture
import android.os.Build
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.epod.camera.camera.CameraConfigResolver

/**
 * Camera2 [TextureView] host that preserves viewfinder preview aspect/rotation transform
 * and notifies callers when the underlying [SurfaceTexture] becomes available or is destroyed.
 */
@Composable
fun CameraPreviewView(
    previewSize: Size,
    onSurfaceTextureChanged: (SurfaceTexture?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }
    var activeSurfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
    val latestPreviewSize by rememberUpdatedState(previewSize)
    val latestOnSurfaceTextureChanged by rememberUpdatedState(onSurfaceTextureChanged)

    LaunchedEffect(textureViewRef, previewSize) {
        val tv = textureViewRef ?: return@LaunchedEffect
        if (tv.width > 0 && tv.height > 0) {
            applyTexturePreviewTransform(tv, previewSize.width, previewSize.height)
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        st: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        activeSurfaceTexture = st
                        latestOnSurfaceTextureChanged(st)
                        val size = latestPreviewSize
                        applyTexturePreviewTransform(
                            this@apply,
                            size.width,
                            size.height,
                        )
                    }

                    override fun onSurfaceTextureSizeChanged(
                        st: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        val size = latestPreviewSize
                        applyTexturePreviewTransform(
                            this@apply,
                            size.width,
                            size.height,
                        )
                    }

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        if (activeSurfaceTexture === st) {
                            activeSurfaceTexture = null
                            latestOnSurfaceTextureChanged(null)
                        }
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }.also { textureViewRef = it }
        },
        update = { tv ->
            textureViewRef = tv
            if (tv.width > 0 && tv.height > 0) {
                applyTexturePreviewTransform(
                    tv,
                    previewSize.width,
                    previewSize.height,
                )
            }
        },
    )
}

internal fun applyTexturePreviewTransform(
    textureView: TextureView,
    bufferWidth: Int,
    bufferHeight: Int,
) {
    val w = textureView.width
    val h = textureView.height
    if (w <= 0 || h <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return
    val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        textureView.display?.rotation ?: Surface.ROTATION_0
    } else {
        @Suppress("DEPRECATION")
        textureView.display?.rotation ?: Surface.ROTATION_0
    }
    val matrix = CameraConfigResolver.computePreviewTransform(
        viewWidth = w,
        viewHeight = h,
        bufferWidth = bufferWidth,
        bufferHeight = bufferHeight,
        displayRotation = rotation,
    )
    textureView.setTransform(matrix)
}
