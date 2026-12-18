package com.epod.camera.processing

import com.epod.camera.model.FilmRecipes
import com.epod.camera.model.FilmStock
import com.epod.camera.model.GrainLevel
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CpuFilmDevelopEngineTest {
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
    fun `neutral stock handles tonemapLogApplied true and false`() {
        val engine = CpuFilmDevelopEngine(tileSize = 8)
        val linearMid = 0.25f
        val logEncodedByte = ColorMath.floatToU8(ColorMath.forwardLog(linearMid))
        val expectedSrgbByte = ColorMath.floatToU8(ColorMath.linearToSrgb(linearMid))

        val logFrame = solidI420(16, 16, logEncodedByte)
        val outLog = engine.developToArgbPixels(
            i420 = logFrame,
            width = 16,
            height = 16,
            recipe = FilmRecipes.NEUTRAL,
            lut = null,
            grainLevel = GrainLevel.OFF,
            tonemapLogApplied = true,
            iso = 100,
        )
        val rLog = (outLog[0] shr 16) and 0xFF
        assertTrue("Expected ~$expectedSrgbByte, got $rLog", abs(rLog - expectedSrgbByte) <= 2)

        val srgbFrame = solidI420(16, 16, 140)
        val outSrgb = engine.developToArgbPixels(
            i420 = srgbFrame,
            width = 16,
            height = 16,
            recipe = FilmRecipes.NEUTRAL,
            lut = null,
            grainLevel = GrainLevel.OFF,
            tonemapLogApplied = false,
            iso = 100,
        )
        val rSrgb = (outSrgb[0] shr 16) and 0xFF
        assertTrue("Expected ~140, got $rSrgb", abs(rSrgb - 140) <= 2)
    }

    @Test
    fun `tiled CPU engine produces zero seams across tile boundaries with bloom and LUT`() {
        val width = 32
        val height = 32
        // Uniform bright gray triggers bloom in Gold 200; single-tile vs 8x8 tiled must match identically.
        val frame = solidI420(width, height, 235)
        val lut = CubeLut.identity(5)

        val tiledEngine = CpuFilmDevelopEngine(tileSize = 8)
        val singleEngine = CpuFilmDevelopEngine(tileSize = 64)

        val tiledOut = tiledEngine.developToArgbPixels(
            i420 = frame,
            width = width,
            height = height,
            recipe = FilmRecipes.GOLD_200,
            lut = lut,
            grainLevel = GrainLevel.OFF,
            tonemapLogApplied = false,
            iso = 200,
        )
        val singleOut = singleEngine.developToArgbPixels(
            i420 = frame,
            width = width,
            height = height,
            recipe = FilmRecipes.GOLD_200,
            lut = lut,
            grainLevel = GrainLevel.OFF,
            tonemapLogApplied = false,
            iso = 200,
        )
        assertArrayEquals(singleOut, tiledOut)
    }

    @Test
    fun `developFileTiled matches in-memory developToArgbPixels`() {
        val width = 16
        val height = 16
        val frame = solidI420(width, height, 180, 120, 136)
        val file = File(tmp.root, "frame.i420").apply { writeBytes(frame) }
        val engine = CpuFilmDevelopEngine(tileSize = 8)

        val expected = engine.developToArgbPixels(
            i420 = frame,
            width = width,
            height = height,
            recipe = FilmRecipes.CLASSIC_CHROME,
            lut = CubeLut.identity(3),
            grainLevel = GrainLevel.SUBTLE,
            tonemapLogApplied = false,
            iso = 400,
            seed = 42,
        )
        val actual = IntArray(width * height)
        engine.developFileTiled(
            i420File = file,
            width = width,
            height = height,
            recipe = FilmRecipes.CLASSIC_CHROME,
            lut = CubeLut.identity(3),
            grainLevel = GrainLevel.SUBTLE,
            tonemapLogApplied = false,
            iso = 400,
            seed = 42,
        ) { x0, y0, tw, th, tile ->
            for (r in 0 until th) {
                System.arraycopy(tile, r * tw, actual, (y0 + r) * width + x0, tw)
            }
        }
        assertArrayEquals(expected, actual)
    }

    @Test
    fun `all 5 film recipes are defined and ProCCD has zero or reduced softening`() {
        assertEquals(5, FilmStock.entries.size)
        assertEquals(5, FilmRecipes.ALL.size)
        assertTrue(FilmRecipes.PROCCD_2004.softenSigma <= 0.35f)
        assertEquals(null, FilmRecipes.NEUTRAL.lutAssetPath)
        assertTrue(FilmStock.TRIX_400.isMonochrome)
    }
}
