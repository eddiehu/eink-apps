package com.epod.camera.data

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.epod.camera.model.FilmStock
import com.epod.camera.model.GalleryItem
import com.epod.eink.artwork.MonochromeArtworkCache
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class GalleryArtworkLoaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeJpeg(file: File, width: Int, height: Int, description: String? = null) {
        file.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(120, 150, 180))
        }
        try {
            FileOutputStream(file).use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 92, out))
            }
        } finally {
            bmp.recycle()
        }
        if (description != null) {
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, description)
            exif.saveAttributes()
        }
    }

    private fun createCache(cacheDir: File, colorMode: Boolean = false): MonochromeArtworkCache =
        MonochromeArtworkCache(
            cacheDir = cacheDir,
            ioDispatcher = Dispatchers.IO,
            colorModeProvider = { colorMode },
            bitmapDecoder = { bytes ->
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            },
        )

    @Test
    fun `loads 1-to-1 center-cropped thumbnails and aspect-preserving viewer previews`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dcimDir = File(tmp.root, "DCIM/Film")
        val jpgFile = File(dcimDir, "FILM_1.jpg")
        writeJpeg(jpgFile, width = 800, height = 400, description = FilmStock.CLASSIC_CHROME.displayName)

        val cache = createCache(File(tmp.root, "artwork_cache"))
        val loader = GalleryArtworkLoader(
            context = ctx,
            cache = cache,
            ioDispatcher = Dispatchers.IO,
            sdkInt = 28,
            legacyDcimFilmDir = { dcimDir },
        )

        val item = GalleryItem.Developed(
            id = "legacy:1",
            contentUri = jpgFile.toURI().toString(),
            displayName = jpgFile.name,
            timestampMs = 1_000L,
            width = 800,
            height = 400,
        )

        // isPreview = true -> 1:1 center-crop 200x200 thumbnail
        val thumb = loader.loadBitmap(item, isPreview = true)
        assertNotNull(thumb)
        assertEquals(GalleryArtworkLoader.THUMBNAIL_SIZE_PX, thumb!!.width)
        assertEquals(GalleryArtworkLoader.THUMBNAIL_SIZE_PX, thumb.height)

        // isPreview = false -> aspect-preserving max-480 viewer preview (480x240)
        val viewer = loader.loadBitmap(item, isPreview = false)
        assertNotNull(viewer)
        assertEquals(GalleryArtworkLoader.VIEWER_EINK_MAX_PX, viewer!!.width)
        assertEquals(240, viewer.height)

        // readStockLabel reads EXIF TAG_IMAGE_DESCRIPTION
        assertEquals(FilmStock.CLASSIC_CHROME.displayName, loader.readStockLabel(item))
    }

    @Test
    fun `file URIs are rejected on API 29+ and outside legacyDcimFilmDir`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dcimDir = File(tmp.root, "DCIM/Film")
        val contained = File(dcimDir, "FILM_in.jpg").also { writeJpeg(it, 100, 100, "Gold 200") }
        val outside = File(tmp.root, "outside.jpg").also { writeJpeg(it, 100, 100, "Gold 200") }

        val loaderApi31 = GalleryArtworkLoader(
            context = ctx,
            cache = createCache(File(tmp.root, "c31")),
            ioDispatcher = Dispatchers.IO,
            sdkInt = 31,
            legacyDcimFilmDir = { dcimDir },
        )
        val itemIn = GalleryItem.Developed("legacy:in", contained.toURI().toString(), "FILM_in.jpg", 1L, 100, 100)
        assertNull(loaderApi31.loadBitmap(itemIn, isPreview = true))
        assertNull(loaderApi31.readStockLabel(itemIn))

        val loaderApi28 = GalleryArtworkLoader(
            context = ctx,
            cache = createCache(File(tmp.root, "c28")),
            ioDispatcher = Dispatchers.IO,
            sdkInt = 28,
            legacyDcimFilmDir = { dcimDir },
        )
        val itemOut = GalleryItem.Developed("legacy:out", outside.toURI().toString(), "outside.jpg", 1L, 100, 100)
        assertNull(loaderApi28.loadBitmap(itemOut, isPreview = true))
        assertNull(loaderApi28.readStockLabel(itemOut))
    }

    @Test
    fun `pruneOrphanedFiles strips memory key prefixes and deletes orphaned disk entries`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dcimDir = File(tmp.root, "DCIM/Film")
        val jpg1 = File(dcimDir, "FILM_1.jpg").also { writeJpeg(it, 120, 120) }
        val jpg2 = File(dcimDir, "FILM_2.jpg").also { writeJpeg(it, 120, 120) }

        val cacheDir = File(tmp.root, "artwork_prune")
        val cache = createCache(cacheDir)
        val loader = GalleryArtworkLoader(
            context = ctx,
            cache = cache,
            ioDispatcher = Dispatchers.IO,
            sdkInt = 28,
            legacyDcimFilmDir = { dcimDir },
        )

        val item1 = GalleryItem.Developed("media:1", jpg1.toURI().toString(), "FILM_1.jpg", 1L, 120, 120)
        val item2 = GalleryItem.Developed("media:2", jpg2.toURI().toString(), "FILM_2.jpg", 2L, 120, 120)

        assertNotNull(loader.loadBitmap(item1, isPreview = true))
        assertNotNull(loader.loadBitmap(item1, isPreview = false))
        assertNotNull(loader.loadBitmap(item2, isPreview = true))
        assertNotNull(loader.loadBitmap(item2, isPreview = false))

        // Retain only item1 -> item2's RAM & disk entries must be pruned while item1 remains cached
        loader.pruneOrphanedFiles(listOf(item1))

        assertNotNull(loader.peekCachedBitmapOrNull(item1, isPreview = true))
        assertNotNull(loader.peekCachedBitmapOrNull(item1, isPreview = false))
        assertNull(loader.peekCachedBitmapOrNull(item2, isPreview = true))
        assertNull(loader.peekCachedBitmapOrNull(item2, isPreview = false))

        val remainingFiles = cacheDir.listFiles()?.map { it.name }.orEmpty()
        assertEquals(2, remainingFiles.size)
    }
}
