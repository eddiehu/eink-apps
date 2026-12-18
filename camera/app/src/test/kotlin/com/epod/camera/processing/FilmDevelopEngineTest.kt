package com.epod.camera.processing

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.epod.camera.model.FilmStock
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.QueuedShotMeta
import com.epod.camera.model.WbPreset
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class FilmDevelopEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun solidI420(width: Int, height: Int, y: Int, u: Int = 128, v: Int = 128): ByteArray {
        val ySize = width * height
        val cSize = (width / 2) * (height / 2)
        val data = ByteArray(ySize + cSize * 2)
        data.fill(y.toByte(), 0, ySize)
        data.fill(u.toByte(), ySize, ySize + cSize)
        data.fill(v.toByte(), ySize + cSize, data.size)
        return data
    }

    @Test
    fun `CPU fallback writes valid JPEG with full EXIF metadata and sweeps develop_tmp`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tempDir = File(ctx.cacheDir, FilmDevelopEngine.DEVELOP_TMP_DIR).apply { mkdirs() }
        val staleTmp = File(tempDir, "stale_leftover.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val engine = FilmDevelopEngine(
            context = ctx,
            cpuEngine = CpuFilmDevelopEngine(tileSize = 8),
            ioDispatcher = Dispatchers.IO,
        )
        try {
            assertTrue(staleTmp.exists())
            engine.sweepTempFiles()
            assertFalse(staleTmp.exists())

            val width = 16
            val height = 16
            val i420File = File(tmp.root, "shot.i420").apply {
                writeBytes(solidI420(width, height, 160))
            }
            val meta = QueuedShotMeta(
                id = "exif-shot-1",
                stockId = FilmStock.GOLD_200.id,
                grainLevel = GrainLevel.SUBTLE.storageKey,
                width = width,
                height = height,
                i420Bytes = i420File.length(),
                tonemapLogApplied = true,
                iso = 400,
                exposureNs = 10_000_000L, // 0.010000 s
                rotationDeg = 90,
                timestampMs = 1_797_552_000_000L,
                wbMode = WbPreset.AUTO.storageKey,
            )

            val outJpeg = engine.developToTempJpeg(meta, i420File)
            assertTrue(outJpeg.isFile)
            assertTrue(outJpeg.length() > 0L)
            assertEquals(tempDir.canonicalPath, outJpeg.parentFile?.canonicalPath)

            val decoded = BitmapFactory.decodeFile(outJpeg.absolutePath)
            assertEquals(width, decoded.width)
            assertEquals(height, decoded.height)
            decoded.recycle()

            val exif = ExifInterface(outJpeg.absolutePath)
            assertEquals(
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
                exif.getAttribute(ExifInterface.TAG_ORIENTATION),
            )
            assertEquals("400", exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY))
            assertEquals(0.01, exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0), 1e-6)
            assertEquals("ePod Camera", exif.getAttribute(ExifInterface.TAG_SOFTWARE))
            assertEquals(FilmStock.GOLD_200.displayName, exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION))
            if (!Build.MANUFACTURER.isNullOrBlank()) {
                assertEquals(Build.MANUFACTURER, exif.getAttribute(ExifInterface.TAG_MAKE))
            }
            if (!Build.MODEL.isNullOrBlank()) {
                assertEquals(Build.MODEL, exif.getAttribute(ExifInterface.TAG_MODEL))
            }

            engine.sweepTempFiles()
            assertFalse(outJpeg.exists())
        } finally {
            engine.close()
        }
    }
}
