package com.epod.camera.processing

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.epod.camera.model.FilmRecipe
import com.epod.camera.model.FilmRecipes
import com.epod.camera.model.FilmStock
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.QueuedShotMeta
import com.epod.eink.storage.SafeKey
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

interface ShotDeveloper {
    /**
     * Develops [i420File] according to [meta] into a newly created JPEG (with EXIF already saved)
     * in temporary storage. Caller owns deleting the returned file in `finally`.
     */
    suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File

    /** Removes leftover temporary develop artifacts. Called under the coordinator drain mutex. */
    fun sweepTempFiles() = Unit
}

/**
 * Film development engine targeting the Helio A22 / PowerVR GE8300 memory budget:
 * - Delegates EGL/GLES 3.0 rendering to [GlesFilmDevelopRenderer] on a dedicated single-thread
 *   executor (no `suspend` thread-hopping; full teardown in `finally`).
 * - Releases all GL/EGL resources *before* `Bitmap.compress(JPEG, 94)`.
 * - Falls back automatically to strip-based CPU [CpuFilmDevelopEngine] on any EGL/GLES3/extension/
 *   FBO/size failure.
 * - Writes 94% JPEG to `cacheDir/develop_tmp/dev_<id>.jpg` and saves EXIF via [ExifInterface].
 */
class FilmDevelopEngine(
    private val context: Context,
    private val cpuEngine: CpuFilmDevelopEngine = CpuFilmDevelopEngine(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ShotDeveloper {
    private val appContext = context.applicationContext
    private val glExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "epod-film-gl").apply { isDaemon = true }
    }
    private val lutLock = Any()
    private val lutCache = HashMap<String, CubeLut>()
    private val closed = AtomicBoolean(false)

    override fun sweepTempFiles() {
        val dir = File(appContext.cacheDir, DEVELOP_TMP_DIR)
        if (!dir.isDirectory) return
        dir.listFiles().orEmpty().forEach { file ->
            if (file.isFile) runCatching { file.delete() }
        }
    }

    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File {
        val recipe = FilmRecipes.forStock(meta.filmStock)
        val lut = withContext(ioDispatcher) {
            recipe.lutAssetPath?.let { loadLutCached(it) }
        }
        val grainLevel = meta.parsedGrainLevel
        val seed = meta.id.hashCode() xor meta.timestampMs.toInt()

        val bitmap: Bitmap = try {
            val future = glExecutor.submit(
                Callable {
                    GlesFilmDevelopRenderer.renderOrNull(
                        i420File = i420File,
                        width = meta.width,
                        height = meta.height,
                        recipe = recipe,
                        lut = lut,
                        grainLevel = grainLevel,
                        tonemapLogApplied = meta.tonemapLogApplied,
                        iso = meta.iso,
                        seed = seed,
                    )
                },
            )
            try {
                runInterruptible(ioDispatcher) { future.get() }
            } catch (ce: CancellationException) {
                future.cancel(true)
                throw ce
            } catch (ee: ExecutionException) {
                val cause = ee.cause
                if (cause is InterruptedException) {
                    throw CancellationException("GL develop interrupted", cause)
                }
                throw cause ?: ee
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "GLES3 develop threw, falling back to CPU", t)
            null
        } ?: runInterruptible(ioDispatcher) {
            renderWithCpu(
                i420File = i420File,
                width = meta.width,
                height = meta.height,
                recipe = recipe,
                lut = lut,
                grainLevel = grainLevel,
                tonemapLogApplied = meta.tonemapLogApplied,
                iso = meta.iso,
                seed = seed,
            )
        }

        val tempDir = File(appContext.cacheDir, DEVELOP_TMP_DIR)
        val tempFile = SafeKey.resolveChildFile(tempDir, "dev_${meta.id}", ".jpg")
        try {
            withContext(ioDispatcher) {
                tempDir.mkdirs()
                BufferedOutputStream(FileOutputStream(tempFile), 64 * 1024).use { out ->
                    val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    out.flush()
                    if (!ok) throw IOException("Bitmap.compress returned false for ${meta.id}")
                }
                writeExifAttributes(tempFile, meta, meta.filmStock)
            }
            return tempFile
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        } finally {
            bitmap.recycle()
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            glExecutor.shutdownNow()
        }
    }

    private fun loadLutCached(assetPath: String): CubeLut {
        synchronized(lutLock) {
            lutCache[assetPath]?.let { return it }
        }
        val parsed = appContext.assets.open(assetPath).use { CubeLut.parse(it) }
        synchronized(lutLock) {
            lutCache[assetPath] = parsed
        }
        return parsed
    }

    private fun renderWithCpu(
        i420File: File,
        width: Int,
        height: Int,
        recipe: FilmRecipe,
        lut: CubeLut?,
        grainLevel: GrainLevel,
        tonemapLogApplied: Boolean,
        iso: Int,
        seed: Int,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            cpuEngine.developFileTiled(
                i420File = i420File,
                width = width,
                height = height,
                recipe = recipe,
                lut = lut,
                grainLevel = grainLevel,
                tonemapLogApplied = tonemapLogApplied,
                iso = iso,
                seed = seed,
            ) { x0, y0, tw, th, tileArgb ->
                bitmap.setPixels(tileArgb, 0, tw, x0, y0, tw, th)
            }
            return bitmap
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
    }

    private fun writeExifAttributes(jpegFile: File, meta: QueuedShotMeta, stock: FilmStock) {
        runCatching {
            val exif = ExifInterface(jpegFile.absolutePath)
            val exifOrientation = ColorMath.rotationDegToExifOrientation(meta.rotationDeg)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation.toString())
            val fmt = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
            val dateStr = fmt.format(Date(meta.timestampMs))
            exif.setAttribute(ExifInterface.TAG_DATETIME, dateStr)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateStr)
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dateStr)
            if (!Build.MANUFACTURER.isNullOrBlank()) {
                exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
            }
            if (!Build.MODEL.isNullOrBlank()) {
                exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
            }
            if (meta.iso > 0) {
                exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, meta.iso.toString())
            }
            if (meta.exposureNs > 0L) {
                val seconds = meta.exposureNs / 1_000_000_000.0
                exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", seconds))
            }
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, "ePod Camera")
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, stock.displayName)
            exif.saveAttributes()
        }
    }

    companion object {
        private const val TAG = "FilmDevelopEngine"
        const val DEVELOP_TMP_DIR = "develop_tmp"
        const val JPEG_QUALITY = 94
        const val STRIP_HEIGHT = 256
    }
}
