package com.epod.camera.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.exifinterface.media.ExifInterface
import com.epod.camera.model.GalleryItem
import com.epod.camera.processing.ColorMath
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.URI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Loads and caches monochrome/color gallery thumbnails (`isPreview = true`, 1:1 square crop) and
 * viewer previews (`isPreview = false`, aspect-preserving) via [MonochromeArtworkCache], handling
 * EXIF orientation and orphan pruning without ever photo-inverting in Night Mode.
 */
class GalleryArtworkLoader(
    private val context: Context,
    private val cache: MonochromeArtworkCache,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    @Suppress("DEPRECATION")
    private val legacyDcimFilmDir: () -> File = {
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Film")
    },
) {
    private val appContext = context.applicationContext
    private val thumbSemaphore = Semaphore(MAX_CONCURRENT_THUMB_LOADS)

    fun cacheKeyFor(item: GalleryItem): String = when (item) {
        is GalleryItem.Developed -> "dev:${item.id}"
        is GalleryItem.Queued -> "q:${item.meta.id}"
    }

    fun peekCachedBitmapOrNull(item: GalleryItem, isPreview: Boolean): Bitmap? {
        val key = cacheKeyFor(item)
        return cache.peekCachedBitmapOrNull(key, isPreview = isPreview)
    }

    suspend fun loadBitmap(item: GalleryItem, isPreview: Boolean): Bitmap? {
        val cacheKey = cacheKeyFor(item)
        val expectedGen = cache.currentGeneration()
        return withContext(ioDispatcher) {
            if (!cache.isGenerationCurrent(expectedGen)) return@withContext null
            val colorMode = cache.isColorMode
            val memKey = cache.memoryKey(cacheKey, colorMode = colorMode, isPreview = isPreview)
            cache.memoryBitmapCache.get(memKey)?.let { return@withContext it }

            val loadBlock: suspend () -> Bitmap? = {
                cache.memoryBitmapCache.get(memKey) ?: run {
                    val result = cache.getOrFetchBytesWithModeMatch(
                        cacheKey = cacheKey,
                        colorMode = colorMode,
                        isPreview = isPreview,
                    ) { mode, gen ->
                        if (!cache.isGenerationCurrent(gen)) return@getOrFetchBytesWithModeMatch null
                        transcodeItem(item, colorMode = mode, isPreview = isPreview)
                    } ?: return@run null

                    cache.decodeAndCacheBitmap(
                        memKey = memKey,
                        expectedGeneration = expectedGen,
                        isExactModeMatch = result.second,
                        bytes = result.first,
                    )
                }
            }

            if (isPreview) {
                thumbSemaphore.withPermit { loadBlock() }
            } else {
                loadBlock()
            }
        }
    }

    fun totalDiskBytes(): Long = cache.totalDiskBytes()

    suspend fun pruneOrphanedFiles(activeItems: List<GalleryItem>) = withContext(ioDispatcher) {
        val activeKeys = activeItems.mapTo(HashSet(activeItems.size)) { cacheKeyFor(it) }
        val activeStems = activeKeys.mapTo(HashSet(activeKeys.size)) { SafeKey.toSafeFileStem(it) }
        val retainKeyPredicate: (String) -> Boolean = { key ->
            val rawKey = key
                .removePrefix("thumb:")
                .removePrefix("mono:")
                .removePrefix("color:")
            rawKey in activeKeys
        }
        cache.pruneOrphanedFiles(
            retainMemoryKeyPredicate = retainKeyPredicate,
            retainStemPredicate = { stem -> stem in activeStems },
        )
    }

    /** Lazily reads the developed photo's film stock label from EXIF `TAG_IMAGE_DESCRIPTION`. */
    suspend fun readStockLabel(item: GalleryItem.Developed): String? = withContext(ioDispatcher) {
        runCatching {
            openDevelopedStream(item.contentUri)?.use { stream ->
                ExifInterface(stream)
                    .getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
            }
        }.getOrNull()
    }

    private fun transcodeItem(
        item: GalleryItem,
        colorMode: Boolean,
        isPreview: Boolean,
    ): ByteArray? {
        val targetMaxPx = if (isPreview) {
            THUMBNAIL_SIZE_PX
        } else if (colorMode) {
            VIEWER_COLOR_MAX_PX
        } else {
            VIEWER_EINK_MAX_PX
        }

        val decoded = when (item) {
            is GalleryItem.Queued -> {
                val thumbPath = item.thumbPath ?: return null
                val file = File(thumbPath)
                if (!file.isFile) return null
                decodeSampledFromStream(
                    openStream = { FileInputStream(file) },
                    rotationDeg = item.rotationDeg,
                    targetMaxPx = targetMaxPx,
                )
            }
            is GalleryItem.Developed -> {
                val exifRot = readExifRotationDeg { openDevelopedStream(item.contentUri) }
                val effectiveRot = if (exifRot != 0) exifRot else item.rotationDeg
                decodeSampledFromStream(
                    openStream = { openDevelopedStream(item.contentUri) },
                    rotationDeg = effectiveRot,
                    targetMaxPx = targetMaxPx,
                )
            }
        } ?: return null

        val shaped = try {
            if (isPreview) {
                centerCropSquare(decoded, THUMBNAIL_SIZE_PX)
            } else {
                scaleDownMaxDimension(decoded, targetMaxPx)
            }
        } finally {
            // If shaped returned a new bitmap, decoded is recycled below.
        }
        if (shaped !== decoded) {
            decoded.recycle()
        }

        val argb = if (shaped.isMutable && shaped.config == Bitmap.Config.ARGB_8888) {
            shaped
        } else {
            val copy = shaped.copy(Bitmap.Config.ARGB_8888, true)
            shaped.recycle()
            copy ?: return null
        }

        return try {
            val w = argb.width
            val h = argb.height
            val row = IntArray(w)
            for (y in 0 until h) {
                argb.getPixels(row, 0, w, 0, y, w, 1)
                if (colorMode) {
                    MonochromeLuminanceConverter.convertPixelsToOpaqueColorInPlace(row)
                } else {
                    MonochromeLuminanceConverter.convertPixelsInPlace(row)
                }
                argb.setPixels(row, 0, w, 0, y, w, 1)
            }
            argb.setHasAlpha(false)
            val out = ByteArrayOutputStream(16 * 1024)
            val ok = if (colorMode) {
                argb.compress(Bitmap.CompressFormat.JPEG, COLOR_JPEG_QUALITY, out)
            } else {
                argb.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (ok && out.size() > 0) out.toByteArray() else null
        } finally {
            argb.recycle()
        }
    }

    private fun openDevelopedStream(uriString: String): InputStream? = runCatching {
        val uri = Uri.parse(uriString)
        if (uri.scheme == "file") {
            if (sdkInt >= Build.VERSION_CODES.Q) return@runCatching null
            val path = uri.path ?: URI(uriString).path
            resolveContainedLegacyFile(path, legacyDcimFilmDir())?.let(::FileInputStream)
        } else {
            appContext.contentResolver.openInputStream(uri)
        }
    }.getOrNull()

    private fun readExifRotationDeg(openStream: () -> InputStream?): Int = runCatching {
        openStream()?.use { stream ->
            val exif = ExifInterface(stream)
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            ColorMath.exifOrientationToRotationDeg(orientation)
        } ?: 0
    }.getOrDefault(0)

    private fun decodeSampledFromStream(
        openStream: () -> InputStream?,
        rotationDeg: Int,
        targetMaxPx: Int,
    ): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = openStream() ?: return null
        boundsStream.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        val sampleSize = MonochromeLuminanceConverter.computePowerOfTwoSampleSize(
            outWidth = boundsOpts.outWidth,
            outHeight = boundsOpts.outHeight,
            maxWidthPx = targetMaxPx,
            maxHeightPx = targetMaxPx,
        )
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val raw = openStream()?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val normRot = ((rotationDeg % 360) + 360) % 360
        if (normRot == 0) return raw

        val matrix = Matrix().apply { postRotate(normRot.toFloat()) }
        val rotated = runCatching {
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        }.getOrNull()
        if (rotated != null && rotated !== raw) {
            raw.recycle()
        }
        return rotated ?: raw
    }

    private fun centerCropSquare(src: Bitmap, targetSizePx: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val side = min(w, h)
        val left = (w - side) / 2
        val top = (h - side) / 2
        val cropped = if (w != h) {
            Bitmap.createBitmap(src, left, top, side, side)
        } else {
            src
        }
        if (cropped.width <= targetSizePx && cropped.height <= targetSizePx) {
            return cropped
        }
        val scaled = Bitmap.createScaledBitmap(cropped, targetSizePx, targetSizePx, true)
        if (scaled !== cropped && cropped !== src) {
            cropped.recycle()
        }
        return scaled
    }

    private fun scaleDownMaxDimension(src: Bitmap, maxDimPx: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDimPx && h <= maxDimPx) return src
        val scale = min(maxDimPx.toFloat() / w.toFloat(), maxDimPx.toFloat() / h.toFloat())
        val tw = (w * scale).roundToInt().coerceAtLeast(1)
        val th = (h * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, tw, th, true)
    }

    companion object {
        const val THUMBNAIL_SIZE_PX = 200
        const val VIEWER_EINK_MAX_PX = 480
        const val VIEWER_COLOR_MAX_PX = 800
        private const val COLOR_JPEG_QUALITY = 88
        private const val MAX_CONCURRENT_THUMB_LOADS = 4
    }
}
