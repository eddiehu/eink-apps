package com.epod.camera.tools

import com.epod.camera.model.FilmStock
import com.epod.camera.model.QueuedShotMeta
import com.epod.camera.processing.ColorMath
import java.io.File
import kotlin.math.abs
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RawDevelopCliTest {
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

    private fun resolveAssetsDir(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("camera/app/src/main/assets"),
        )
        return candidates.first { File(it, "luts").isDirectory }
    }

    @Test
    fun `develops synthetic i420 and json into all 5 stocks plus contact sheet with rotation 90 and tonemap-log override`() {
        val inputDir = File(tmp.root, "in").apply { mkdirs() }
        val outAutoDir = File(tmp.root, "out_auto")
        val outNoLogDir = File(tmp.root, "out_nolog")

        val width = 32
        val height = 24
        val logByte = ColorMath.floatToU8(ColorMath.forwardLog(0.25f))
        val stem = "RAW_20261218_000000_abcd1234"
        File(inputDir, "$stem.i420").writeBytes(solidI420(width, height, logByte))
        val meta = QueuedShotMeta(
            id = "abcd1234-0000-0000-0000-000000000000",
            stockId = FilmStock.GOLD_200.id,
            grainLevel = "off",
            width = width,
            height = height,
            i420Bytes = (width * height * 3 / 2).toLong(),
            tonemapLogApplied = true,
            iso = 100,
            exposureNs = 10_000_000L,
            rotationDeg = 90,
            timestampMs = 1_797_552_000_000L,
            wbMode = "auto",
        )
        File(inputDir, "$stem.json").writeText(
            Json { encodeDefaults = true }.encodeToString(meta),
        )

        val lutsDir = resolveAssetsDir()
        val autoSummary = runRawDevelopCli(
            arrayOf(
                "--input",
                inputDir.absolutePath,
                "--output",
                outAutoDir.absolutePath,
                "--luts-dir",
                lutsDir.absolutePath,
            ),
        )
        assertEquals(1, autoSummary.shotCount)
        assertEquals(6, autoSummary.outputFiles.size)

        for (stock in FilmStock.entries) {
            val jpegFile = File(outAutoDir, "${stem}_${stock.id}.jpg")
            assertTrue("Missing ${jpegFile.name}", jpegFile.isFile && jpegFile.length() > 0L)
            val img = AwtImageBridge.readJpeg(jpegFile)
            // rotationDeg = 90 swaps 32x24 -> 24x32 upright
            assertEquals(height, img.width)
            assertEquals(width, img.height)
        }

        val sheetFile = File(outAutoDir, "${stem}_sheet.jpg")
        assertTrue(sheetFile.isFile && sheetFile.length() > 0L)
        val sheetImg = AwtImageBridge.readJpeg(sheetFile)
        assertTrue(sheetImg.width > 1000)
        assertEquals(636, sheetImg.height)

        // Override --tonemap-log false on the same frame and compare Neutral luma
        val noLogSummary = runRawDevelopCli(
            arrayOf(
                "--input",
                inputDir.absolutePath,
                "--output",
                outNoLogDir.absolutePath,
                "--luts-dir",
                lutsDir.absolutePath,
                "--stocks",
                "neutral",
                "--grain",
                "off",
                "--tonemap-log",
                "false",
            ),
        )
        assertEquals(1, noLogSummary.shotCount)
        val autoNeutral = AwtImageBridge.readJpeg(File(outAutoDir, "${stem}_neutral.jpg"))
        val noLogNeutral = AwtImageBridge.readJpeg(File(outNoLogDir, "${stem}_neutral.jpg"))
        val centerIdx = 16 * autoNeutral.width + 12
        val autoRed = (autoNeutral.pixels[centerIdx] shr 16) and 0xFF
        val noLogRed = (noLogNeutral.pixels[centerIdx] shr 16) and 0xFF
        val expectedAuto = ColorMath.floatToU8(ColorMath.linearToSrgb(0.25f))
        assertTrue(
            "Expected auto ($autoRed) near $expectedAuto and --tonemap-log false ($noLogRed) near $logByte",
            abs(autoRed - expectedAuto) <= 3 && abs(noLogRed - logByte) <= 3 && autoRed != noLogRed,
        )
    }

    @Test
    fun `rotateArgbPixels maps asymmetric pixel coordinates accurately for 0, 90, 180, and 270`() {
        // 3x2 asymmetric grid:
        // (0,0)=1  (1,0)=2  (2,0)=3
        // (0,1)=4  (1,1)=5  (2,1)=6
        val src = intArrayOf(1, 2, 3, 4, 5, 6)

        val (p0, w0, h0) = rotateArgbPixels(src, 3, 2, 0)
        assertEquals(3, w0)
        assertEquals(2, h0)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), p0.toList())

        // 90 CW -> 2x3:
        // 4 1
        // 5 2
        // 6 3
        val (p90, w90, h90) = rotateArgbPixels(src, 3, 2, 90)
        assertEquals(2, w90)
        assertEquals(3, h90)
        assertEquals(listOf(4, 1, 5, 2, 6, 3), p90.toList())

        // 180 CW -> 3x2:
        // 6 5 4
        // 3 2 1
        val (p180, w180, h180) = rotateArgbPixels(src, 3, 2, 180)
        assertEquals(3, w180)
        assertEquals(2, h180)
        assertEquals(listOf(6, 5, 4, 3, 2, 1), p180.toList())

        // 270 CW -> 2x3:
        // 3 6
        // 2 5
        // 1 4
        val (p270, w270, h270) = rotateArgbPixels(src, 3, 2, 270)
        assertEquals(2, w270)
        assertEquals(3, h270)
        assertEquals(listOf(3, 6, 2, 5, 1, 4), p270.toList())
    }

    @Test
    fun `writeJpeg94 truncates cleanly when overwriting a larger existing JPEG file`() {
        val dest = File(tmp.root, "overwrite.jpg")
        // Write a much larger oversized dummy file with non-JPEG trailing bytes first
        dest.writeBytes(ByteArray(32 * 1024) { 0x55 })
        val oversizedLen = dest.length()

        val smallImg = AwtImageBridge.createRgbImage(8, 8, IntArray(64) { 0x00808080 })
        AwtImageBridge.writeJpeg94(smallImg, dest)

        val newBytes = dest.readBytes()
        assertTrue("Expected file to shrink from $oversizedLen, got ${newBytes.size}", newBytes.size < 4096)
        assertEquals(0xFF.toByte(), newBytes[0])
        assertEquals(0xD8.toByte(), newBytes[1])
        assertEquals(0xFF.toByte(), newBytes[newBytes.size - 2])
        assertEquals(0xD9.toByte(), newBytes[newBytes.size - 1])
        val decoded = AwtImageBridge.readJpeg(dest)
        assertEquals(8, decoded.width)
        assertEquals(8, decoded.height)
    }
}
