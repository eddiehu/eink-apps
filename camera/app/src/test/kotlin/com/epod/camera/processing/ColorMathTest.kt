package com.epod.camera.processing

import com.epod.camera.model.GrainLevel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorMathTest {

    @Test
    fun `cube parser parses valid LUT with comments and domain`() {
        val text = """
            # Sample 2x2x2 LUT
            TITLE "Test LUT"
            LUT_3D_SIZE 2
            DOMAIN_MIN 0.1 0.2 0.3
            DOMAIN_MAX 0.9 0.8 0.7

            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()
        val lut = CubeLut.parse(text)
        assertEquals(2, lut.size)
        assertEquals("Test LUT", lut.title)
        assertEquals(0.1f, lut.domainMin[0], 1e-6f)
        assertEquals(0.7f, lut.domainMax[2], 1e-6f)
        assertEquals(24, lut.data.size)
        assertEquals(32, lut.toRgba8Bytes().size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `cube parser rejects missing LUT_3D_SIZE`() {
        CubeLut.parse("0.0 0.0 0.0\n")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `cube parser rejects out-of-bounds size`() {
        CubeLut.parse("LUT_3D_SIZE 1\n0 0 0\n")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `cube parser rejects wrong row count`() {
        CubeLut.parse("LUT_3D_SIZE 2\n0 0 0\n1 1 1\n")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `cube parser rejects malformed triplet`() {
        CubeLut.parse("LUT_3D_SIZE 2\n0 0\n")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `cube parser rejects 1D LUT`() {
        CubeLut.parse("LUT_1D_SIZE 16\n")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `cube parser rejects inverted domain`() {
        CubeLut.parse(
            """
            LUT_3D_SIZE 2
            DOMAIN_MIN 1.0 0.0 0.0
            DOMAIN_MAX 0.5 1.0 1.0
            0 0 0
            1 0 0
            0 1 0
            1 1 0
            0 0 1
            1 0 1
            0 1 1
            1 1 1
            """.trimIndent(),
        )
    }

    @Test
    fun `tetrahedral interpolation preserves identity across all 6 tetrahedra and corners`() {
        val lut = CubeLut.identity(size = 5)
        val out = FloatArray(3)
        val samples = listOf(
            floatArrayOf(0f, 0f, 0f),
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f),
            floatArrayOf(0f, 0f, 1f),
            floatArrayOf(1f, 1f, 1f),
            // 6 permutations of (0.8, 0.5, 0.2) within a cell -> hits all 6 tetrahedra
            floatArrayOf(0.83f, 0.52f, 0.21f),
            floatArrayOf(0.83f, 0.21f, 0.52f),
            floatArrayOf(0.52f, 0.83f, 0.21f),
            floatArrayOf(0.21f, 0.83f, 0.52f),
            floatArrayOf(0.52f, 0.21f, 0.83f),
            floatArrayOf(0.21f, 0.52f, 0.83f),
        )
        for (s in samples) {
            lut.sampleTetrahedral(s[0], s[1], s[2], out)
            assertEquals("R mismatch for ${s.toList()}", s[0], out[0], 1e-4f)
            assertEquals("G mismatch for ${s.toList()}", s[1], out[1], 1e-4f)
            assertEquals("B mismatch for ${s.toList()}", s[2], out[2], 1e-4f)
        }
        // Out-of-range inputs clamp cleanly
        lut.sampleTetrahedral(-0.5f, 1.5f, 0.5f, out)
        assertEquals(0f, out[0], 1e-5f)
        assertEquals(1f, out[1], 1e-5f)
        assertEquals(0.5f, out[2], 1e-5f)
    }

    @Test
    fun `bundled 33x33x33 cube assets parse cleanly`() {
        val dir = File("src/main/assets/luts")
        if (!dir.isDirectory) return
        val expected = listOf("gold200.cube", "classic_chrome.cube", "proccd.cube", "trix400.cube")
        for (name in expected) {
            val file = File(dir, name)
            assertTrue("Missing bundled LUT $name", file.isFile)
            val lut = file.inputStream().use { CubeLut.parse(it) }
            assertEquals(33, lut.size)
        }
    }

    @Test
    fun `full-range BT601 YUV to RGB converts neutrals and primaries`() {
        val out = FloatArray(3)
        ColorMath.yuvFullRangeToRgb(0f, 0.5f, 0.5f, out)
        assertEquals(0f, out[0], 1e-5f)
        assertEquals(0f, out[1], 1e-5f)
        assertEquals(0f, out[2], 1e-5f)

        ColorMath.yuvFullRangeToRgb(1f, 0.5f, 0.5f, out)
        assertEquals(1f, out[0], 1e-5f)
        assertEquals(1f, out[1], 1e-5f)
        assertEquals(1f, out[2], 1e-5f)

        // Pure red (R=1,G=0,B=0) in full-range BT.601: Y=0.299, U=0.331264, V=1.0
        ColorMath.yuvFullRangeToRgb(0.299f, 0.331264f, 1.0f, out)
        assertEquals(1f, out[0], 0.01f)
        assertEquals(0f, out[1], 0.01f)
        assertEquals(0f, out[2], 0.01f)
    }

    @Test
    fun `forward and inverse log round-trip with calibrated black floor`() {
        val steps = 100
        for (i in 0..steps) {
            val x = i.toFloat() / steps
            val encoded = ColorMath.forwardLog(x)
            val decoded = ColorMath.inverseLog(encoded)
            assertEquals("Round-trip failed at x=$x", x, decoded, 1e-5f)
        }
        assertEquals(1f, ColorMath.forwardLog(1f), 1e-5f)
        assertTrue(ColorMath.forwardLog(0f) > 0f) // black floor lifted

        val clamped = ColorMath.buildLogTonemapCurvePoints(1024)
        assertEquals(ColorMath.MAX_TONEMAP_CURVE_POINTS * 2, clamped.size)
        val small = ColorMath.buildLogTonemapCurvePoints(8)
        assertEquals(16, small.size)
        val minPts = ColorMath.buildLogTonemapCurvePoints(1)
        assertEquals(4, minPts.size)
    }

    @Test
    fun `ISO-coupled grain scales monotonically and disables on OFF`() {
        assertEquals(0f, ColorMath.effectiveGrainStrength(0.24f, 26f, GrainLevel.OFF, 1600), 0f)
        val iso100 = ColorMath.effectiveGrainStrength(0.24f, 26f, GrainLevel.NORMAL, 100)
        val iso400 = ColorMath.effectiveGrainStrength(0.24f, 26f, GrainLevel.NORMAL, 400)
        val iso1600 = ColorMath.effectiveGrainStrength(0.24f, 26f, GrainLevel.NORMAL, 1600)
        assertTrue(iso100 > 0f)
        assertTrue(iso400 > iso100)
        assertTrue(iso1600 > iso400)

        val subtle = ColorMath.effectiveGrainStrength(0.24f, 26f, GrainLevel.SUBTLE, 200)
        val normal = ColorMath.effectiveGrainStrength(0.24f, 26f, GrainLevel.NORMAL, 200)
        val strong = ColorMath.effectiveGrainStrength(0.24f, 26f, GrainLevel.STRONG, 200)
        assertTrue(subtle < normal && normal < strong)
    }

    @Test
    fun `EXIF orientation math handles sensor and device rotations`() {
        assertEquals(90, ColorMath.computeJpegOrientation(90, 0))
        assertEquals(90, ColorMath.computeJpegOrientation(90, -1)) // ORIENTATION_UNKNOWN
        assertEquals(180, ColorMath.computeJpegOrientation(90, 88))
        assertEquals(270, ColorMath.computeJpegOrientation(90, 180))
        assertEquals(0, ColorMath.computeJpegOrientation(90, 270))
        assertEquals(0, ColorMath.computeJpegOrientation(270, 90))
        assertEquals(180, ColorMath.computeJpegOrientation(270, 90, isFrontFacing = true))

        for (deg in listOf(0, 90, 180, 270)) {
            val exif = ColorMath.rotationDegToExifOrientation(deg)
            assertEquals(deg, ColorMath.exifOrientationToRotationDeg(exif))
        }
    }
}
