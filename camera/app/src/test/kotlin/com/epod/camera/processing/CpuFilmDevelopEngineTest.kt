package com.epod.camera.processing

import com.epod.camera.model.FilmRecipes
import com.epod.camera.model.GrainLevel
import com.epod.camera.testutil.solidI420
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
    fun `unaligned non-uniform frame with bloom vignette grain and non-identity LUT matches single-strip vs multi-strip`() {
        val width = 30
        val height = 26
        val ySize = width * height
        val cw = width / 2
        val ch = height / 2
        val cSize = cw * ch
        val i420 = ByteArray(ySize + cSize * 2)
        for (y in 0 until height) {
            for (x in 0 until width) {
                i420[y * width + x] = ((x * 7 + y * 9) % 240 + 10).toByte()
            }
        }
        for (cy in 0 until ch) {
            for (cx in 0 until cw) {
                val idx = cy * cw + cx
                i420[ySize + idx] = (96 + (cx * 5 + cy * 3) % 64).toByte()
                i420[ySize + cSize + idx] = (104 + (cx * 3 + cy * 7) % 56).toByte()
            }
        }

        // Build non-identity asymmetric 3D LUT (3x3x3)
        val size = 3
        val lutData = FloatArray(size * size * size * 3)
        val inv = 1f / (size - 1)
        var cursor = 0
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val rf = r * inv
                    val gf = g * inv
                    val bf = b * inv
                    lutData[cursor++] = (0.85f * rf + 0.12f * gf).coerceIn(0f, 1f)
                    lutData[cursor++] = (0.90f * gf + 0.05f * bf).coerceIn(0f, 1f)
                    lutData[cursor++] = (0.80f * bf + 0.15f * rf).coerceIn(0f, 1f)
                }
            }
        }
        val lut = CubeLut(
            size = size,
            title = "non-identity",
            domainMin = floatArrayOf(0f, 0f, 0f),
            domainMax = floatArrayOf(1f, 1f, 1f),
            data = lutData,
        )

        val multiStrip = CpuFilmDevelopEngine(tileSize = 8).developToArgbPixels(
            i420 = i420,
            width = width,
            height = height,
            recipe = FilmRecipes.GOLD_200,
            lut = lut,
            grainLevel = GrainLevel.NORMAL,
            tonemapLogApplied = true,
            iso = 400,
            seed = 777,
        )
        val singleStrip = CpuFilmDevelopEngine(tileSize = 64).developToArgbPixels(
            i420 = i420,
            width = width,
            height = height,
            recipe = FilmRecipes.GOLD_200,
            lut = lut,
            grainLevel = GrainLevel.NORMAL,
            tonemapLogApplied = true,
            iso = 400,
            seed = 777,
        )
        assertArrayEquals(singleStrip, multiStrip)
    }

    @Test
    fun `sampleBilinearRgb clamps top-left and bottom-right edge coordinates properly`() {
        val engine = CpuFilmDevelopEngine()
        // 2x2 quarter-res bloom buffer with distinct values at every corner
        val buf = floatArrayOf(
            0.2f, 0.3f, 0.4f, // (0,0)
            0.8f, 0.1f, 0.5f, // (1,0)
            0.1f, 0.9f, 0.2f, // (0,1)
            0.6f, 0.7f, 0.9f, // (1,1)
        )
        val out = FloatArray(3)
        // Top-left 2px of full-res maps to fx = -0.375f, fy = -0.375f
        engine.sampleBilinearRgb(buf, 2, 2, -0.375f, -0.375f, out)
        assertEquals(0.2f, out[0], 1e-6f)
        assertEquals(0.3f, out[1], 1e-6f)
        assertEquals(0.4f, out[2], 1e-6f)

        // Bottom-right beyond (w-1, h-1) clamps cleanly to (1, 1)
        engine.sampleBilinearRgb(buf, 2, 2, 1.8f, 2.3f, out)
        assertEquals(0.6f, out[0], 1e-6f)
        assertEquals(0.7f, out[1], 1e-6f)
        assertEquals(0.9f, out[2], 1e-6f)
    }

    @Test
    fun `luminance soft-knee bloom prevents red skin halo while blooming white highlights`() {
        val width = 32
        val height = 32
        val halfW = width / 2
        val engine = CpuFilmDevelopEngine(tileSize = 32)

        // Bright red-dominant skin in linear space: R=0.88 exceeds both ProCCD (0.74) and Gold (0.80)
        // thresholds, but luminance (~0.62) stays below both thresholds -> zero bloom bleed.
        val skinFrame = splitVerticalLinearI420(
            width = width,
            height = height,
            leftLinearRgb = floatArrayOf(0.88f, 0.56f, 0.44f),
            rightLinearRgb = floatArrayOf(0f, 0f, 0f),
        )
        // Pure white highlight: luminance = 1.0 > threshold -> blooms onto adjacent black pixels.
        val whiteFrame = splitVerticalLinearI420(
            width = width,
            height = height,
            leftLinearRgb = floatArrayOf(1f, 1f, 1f),
            rightLinearRgb = floatArrayOf(0f, 0f, 0f),
        )

        for (recipe in listOf(FilmRecipes.PROCCD_2004, FilmRecipes.GOLD_200)) {
            val noBloomRecipe = recipe.copy(bloomSigmaQuarterPx = 0f)
            val noBloomSkinOut = engine.developToArgbPixels(
                i420 = skinFrame,
                width = width,
                height = height,
                recipe = noBloomRecipe,
                lut = null,
                grainLevel = GrainLevel.OFF,
                tonemapLogApplied = false,
                iso = 100,
            )
            val skinOut = engine.developToArgbPixels(
                i420 = skinFrame,
                width = width,
                height = height,
                recipe = recipe,
                lut = null,
                grainLevel = GrainLevel.OFF,
                tonemapLogApplied = false,
                iso = 100,
            )
            assertArrayEquals("${recipe.stock} red-dominant skin must produce zero bloom", noBloomSkinOut, skinOut)

            val whiteOut = engine.developToArgbPixels(
                i420 = whiteFrame,
                width = width,
                height = height,
                recipe = recipe,
                lut = null,
                grainLevel = GrainLevel.OFF,
                tonemapLogApplied = false,
                iso = 100,
            )
            val adjPixel = whiteOut[(height / 2) * width + halfW]
            val adjR = (adjPixel shr 16) and 0xFF
            val adjG = (adjPixel shr 8) and 0xFF
            val adjB = adjPixel and 0xFF
            assertTrue(
                "${recipe.stock} white highlight should bloom onto adjacent dark pixel, got ($adjR,$adjG,$adjB)",
                adjR > 5 && adjG > 5 && adjB > 5,
            )
        }
    }

    private fun splitVerticalLinearI420(
        width: Int,
        height: Int,
        leftLinearRgb: FloatArray,
        rightLinearRgb: FloatArray,
    ): ByteArray {
        fun linearToYuvBytes(lin: FloatArray): Triple<Byte, Byte, Byte> {
            val r = ColorMath.linearToSrgb(lin[0])
            val g = ColorMath.linearToSrgb(lin[1])
            val b = ColorMath.linearToSrgb(lin[2])
            val y = ColorMath.floatToU8(0.299f * r + 0.587f * g + 0.114f * b).toByte()
            val u = ColorMath.floatToU8(0.5f - 0.168736f * r - 0.331264f * g + 0.5f * b).toByte()
            val v = ColorMath.floatToU8(0.5f + 0.5f * r - 0.418688f * g - 0.081312f * b).toByte()
            return Triple(y, u, v)
        }

        val (ly, lu, lv) = linearToYuvBytes(leftLinearRgb)
        val (ry, ru, rv) = linearToYuvBytes(rightLinearRgb)
        val ySize = width * height
        val cw = width / 2
        val ch = height / 2
        val cSize = cw * ch
        val halfW = width / 2
        val halfCw = cw / 2
        val data = ByteArray(ySize + cSize * 2)
        for (y in 0 until height) {
            val rowOff = y * width
            for (x in 0 until width) {
                data[rowOff + x] = if (x < halfW) ly else ry
            }
        }
        for (cy in 0 until ch) {
            val cRowOff = cy * cw
            for (cx in 0 until cw) {
                val left = cx < halfCw
                data[ySize + cRowOff + cx] = if (left) lu else ru
                data[ySize + cSize + cRowOff + cx] = if (left) lv else rv
            }
        }
        return data
    }
}
