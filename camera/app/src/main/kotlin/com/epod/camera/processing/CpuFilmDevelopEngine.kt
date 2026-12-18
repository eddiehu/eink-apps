package com.epod.camera.processing

import com.epod.camera.model.FilmRecipe
import com.epod.camera.model.GrainLevel
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Strip-based CPU film development engine (`width × 256` default horizontal strips) that samples a
 * single full-frame 1/4-res bloom buffer so there are zero seams, reuses 3 plane buffers across
 * strips, and never uses linear `RGBA8` intermediates.
 *
 * Used automatically whenever EGL/GLES 3.0/`EXT_color_buffer_float`/FBO/texture limits fail,
 * and directly exercisable from pure-JVM unit tests.
 */
class CpuFilmDevelopEngine(
    private val tileSize: Int = DEFAULT_TILE_SIZE,
) {
    /**
     * Pure-JVM helper developing an in-memory tightly packed I420 frame into an ARGB_8888 `IntArray`.
     */
    fun developToArgbPixels(
        i420: ByteArray,
        width: Int,
        height: Int,
        recipe: FilmRecipe,
        lut: CubeLut?,
        grainLevel: GrainLevel,
        tonemapLogApplied: Boolean,
        iso: Int,
        seed: Int = 1337,
    ): IntArray {
        val expected = width * height * 3 / 2
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0) {
            "Invalid even dimensions: ${width}x$height"
        }
        require(i420.size >= expected) { "I420 buffer too small: ${i420.size} < $expected" }
        val out = IntArray(width * height)
        val source = ByteArrayI420Source(i420, width, height)
        developStripped(
            source = source,
            width = width,
            height = height,
            recipe = recipe,
            lut = lut,
            grainLevel = grainLevel,
            tonemapLogApplied = tonemapLogApplied,
            iso = iso,
            seed = seed,
        ) { x0, y0, tw, th, tileArgb ->
            for (row in 0 until th) {
                System.arraycopy(tileArgb, row * tw, out, (y0 + row) * width + x0, tw)
            }
        }
        return out
    }

    /**
     * Streams a tightly packed I420 file from disk in full-width horizontal strips and delivers
     * each finished ARGB_8888 strip to [onTileReady], avoiding a full-frame I420 copy in RAM.
     */
    fun developFileTiled(
        i420File: File,
        width: Int,
        height: Int,
        recipe: FilmRecipe,
        lut: CubeLut?,
        grainLevel: GrainLevel,
        tonemapLogApplied: Boolean,
        iso: Int,
        seed: Int,
        onTileReady: (x0: Int, y0: Int, tw: Int, th: Int, tileArgb: IntArray) -> Unit,
    ) {
        RandomAccessFile(i420File, "r").use { raf ->
            val source = FileI420Source(raf, width, height)
            developStripped(
                source = source,
                width = width,
                height = height,
                recipe = recipe,
                lut = lut,
                grainLevel = grainLevel,
                tonemapLogApplied = tonemapLogApplied,
                iso = iso,
                seed = seed,
                onTileReady = onTileReady,
            )
        }
    }

    private fun developStripped(
        source: I420Source,
        width: Int,
        height: Int,
        recipe: FilmRecipe,
        lut: CubeLut?,
        grainLevel: GrainLevel,
        tonemapLogApplied: Boolean,
        iso: Int,
        seed: Int,
        onTileReady: (x0: Int, y0: Int, tw: Int, th: Int, tileArgb: IntArray) -> Unit,
    ) {
        val cw = width / 2
        val stripHMax = min(height, max(2, tileSize and 1.inv()))
        val cStripHMax = (stripHMax + 1) / 2
        val yBuf = ByteArray(width * stripHMax)
        val uBuf = ByteArray(cw * cStripHMax)
        val vBuf = ByteArray(cw * cStripHMax)

        val bloom = if (recipe.hasBloom) {
            buildQuarterResBloom(source, width, height, stripHMax, yBuf, uBuf, vBuf, recipe, tonemapLogApplied)
        } else {
            null
        }
        val bloomW = max(1, (width + 3) / 4)
        val bloomH = max(1, (height + 3) / 4)

        val grainStrength = ColorMath.effectiveGrainStrength(
            recipeStrength = recipe.grainStrength,
            recipeAmp = recipe.grainAmp,
            level = grainLevel,
            iso = iso,
        )
        val vignetteAngle = recipe.vignetteAngleRad
        val invW = if (width > 1) 2f / (width - 1) else 0f
        val invH = if (height > 1) 2f / (height - 1) else 0f
        val rgb = FloatArray(3)
        val lutOut = FloatArray(3)
        val stripArgb = IntArray(width * stripHMax)
        val inv255 = 1f / 255f

        var y0 = 0
        while (y0 < height) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("CPU develop interrupted at strip y=$y0")
            }
            val sh = min(stripHMax, height - y0)
            val cy0 = y0 / 2
            val csh = (sh + 1) / 2
            source.readYStrip(y0, sh, yBuf)
            source.readUStrip(cy0, csh, uBuf)
            source.readVStrip(cy0, csh, vBuf)

            for (ly in 0 until sh) {
                val gy = y0 + ly
                val ny = gy * invH - 1f
                val yRowOff = ly * width
                val cRowOff = (ly / 2) * cw
                for (gx in 0 until width) {
                    val yv = (yBuf[yRowOff + gx].toInt() and 0xFF) * inv255
                    val cIdx = cRowOff + (gx / 2)
                    val uv = (uBuf[cIdx].toInt() and 0xFF) * inv255
                    val vv = (vBuf[cIdx].toInt() and 0xFF) * inv255

                    ColorMath.yuvFullRangeToRgb(yv, uv, vv, rgb)

                    var r = if (tonemapLogApplied) ColorMath.inverseLogFast(rgb[0]) else ColorMath.srgbToLinearFast(rgb[0])
                    var g = if (tonemapLogApplied) ColorMath.inverseLogFast(rgb[1]) else ColorMath.srgbToLinearFast(rgb[1])
                    var b = if (tonemapLogApplied) ColorMath.inverseLogFast(rgb[2]) else ColorMath.srgbToLinearFast(rgb[2])

                    if (bloom != null) {
                        val bx = (gx + 0.5f) * 0.25f - 0.5f
                        val by = (gy + 0.5f) * 0.25f - 0.5f
                        sampleBilinearRgb(bloom, bloomW, bloomH, bx, by, lutOut)
                        r = (r + lutOut[0] * (1f - r * 0.7f)).coerceIn(0f, 1f)
                        g = (g + lutOut[1] * (1f - g * 0.7f)).coerceIn(0f, 1f)
                        b = (b + lutOut[2] * (1f - b * 0.7f)).coerceIn(0f, 1f)
                    }

                    var rs = ColorMath.linearToSrgbFast(r)
                    var gs = ColorMath.linearToSrgbFast(g)
                    var bs = ColorMath.linearToSrgbFast(b)

                    if (vignetteAngle > 0f) {
                        val nx = gx * invW - 1f
                        val vf = ColorMath.vignetteFactor(nx, ny, vignetteAngle)
                        rs *= vf
                        gs *= vf
                        bs *= vf
                    }

                    if (lut != null) {
                        lut.sampleTetrahedral(rs, gs, bs, lutOut)
                        rs = lutOut[0]
                        gs = lutOut[1]
                        bs = lutOut[2]
                    }

                    if (grainStrength > 0f) {
                        val luma = 0.2126f * rs + 0.7152f * gs + 0.0722f * bs
                        val delta = ColorMath.grainHash(gx, gy, seed) *
                            grainStrength *
                            ColorMath.midtoneGrainWeight(luma)
                        rs = (rs + delta).coerceIn(0f, 1f)
                        gs = (gs + delta).coerceIn(0f, 1f)
                        bs = (bs + delta).coerceIn(0f, 1f)
                    }

                    stripArgb[yRowOff + gx] = (0xFF shl 24) or
                        (ColorMath.floatToU8(rs) shl 16) or
                        (ColorMath.floatToU8(gs) shl 8) or
                        ColorMath.floatToU8(bs)
                }
            }
            onTileReady(0, y0, width, sh, stripArgb)
            y0 += sh
        }
    }

    private fun buildQuarterResBloom(
        source: I420Source,
        width: Int,
        height: Int,
        stripHMax: Int,
        yBuf: ByteArray,
        uBuf: ByteArray,
        vBuf: ByteArray,
        recipe: FilmRecipe,
        tonemapLogApplied: Boolean,
    ): FloatArray {
        val bw = max(1, (width + 3) / 4)
        val bh = max(1, (height + 3) / 4)
        val buf = FloatArray(bw * bh * 3)
        val thresh = recipe.bloomThreshold
        val invRange = 1f / max(1e-4f, 1f - thresh)
        val rgb = FloatArray(3)
        val cw = width / 2
        val inv255 = 1f / 255f

        var loadedY0 = -1
        var loadedYEnd = -1
        for (by in 0 until bh) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("CPU bloom extract interrupted at row $by")
            }
            val gy = min(height - 1, by * 4 + 1)
            if (gy !in loadedY0 until loadedYEnd) {
                loadedY0 = gy and 1.inv()
                val sh = min(stripHMax, height - loadedY0)
                loadedYEnd = loadedY0 + sh
                source.readYStrip(loadedY0, sh, yBuf)
                source.readUStrip(loadedY0 / 2, (sh + 1) / 2, uBuf)
                source.readVStrip(loadedY0 / 2, (sh + 1) / 2, vBuf)
            }
            val ly = gy - loadedY0
            val yRowOff = ly * width
            val cRowOff = (ly / 2) * cw
            val rowOff = by * bw * 3
            for (bx in 0 until bw) {
                val gx = min(width - 1, bx * 4 + 1)
                val yv = (yBuf[yRowOff + gx].toInt() and 0xFF) * inv255
                val uv = (uBuf[cRowOff + gx / 2].toInt() and 0xFF) * inv255
                val vv = (vBuf[cRowOff + gx / 2].toInt() and 0xFF) * inv255
                ColorMath.yuvFullRangeToRgb(yv, uv, vv, rgb)
                val r = if (tonemapLogApplied) ColorMath.inverseLogFast(rgb[0]) else ColorMath.srgbToLinearFast(rgb[0])
                val g = if (tonemapLogApplied) ColorMath.inverseLogFast(rgb[1]) else ColorMath.srgbToLinearFast(rgb[1])
                val b = if (tonemapLogApplied) ColorMath.inverseLogFast(rgb[2]) else ColorMath.srgbToLinearFast(rgb[2])
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val t = ((luma - thresh) * invRange).coerceIn(0f, 1f)
                val excess = t * t
                val idx = rowOff + bx * 3
                buf[idx] = r * excess * recipe.bloomR
                buf[idx + 1] = g * excess * recipe.bloomG
                buf[idx + 2] = b * excess * recipe.bloomB
            }
        }

        val sigma = recipe.bloomSigmaQuarterPx
        if (sigma > 0.25f) {
            separableGaussianBlur(buf, bw, bh, sigma)
        }
        return buf
    }

    private fun separableGaussianBlur(buf: FloatArray, w: Int, h: Int, sigma: Float) {
        val radius = ceil(sigma * 2.5f).toInt().coerceIn(1, MAX_BLUR_RADIUS)
        val kernel = FloatArray(radius * 2 + 1)
        val denom = 2.0 * sigma * sigma
        var sum = 0.0
        for (i in -radius..radius) {
            val v = exp(-(i * i) / denom)
            kernel[i + radius] = v.toFloat()
            sum += v
        }
        val invSum = (1.0 / sum).toFloat()
        for (i in kernel.indices) kernel[i] *= invSum

        val rowLen = w * 3
        val tmpRow = FloatArray(rowLen)

        // Horizontal pass (in-place per row using 1-row scratch buffer).
        for (y in 0 until h) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("CPU horizontal blur interrupted at row $y")
            }
            val rowOff = y * rowLen
            for (x in 0 until w) {
                var ar = 0f
                var ag = 0f
                var ab = 0f
                for (k in -radius..radius) {
                    val sx = (x + k).coerceIn(0, w - 1)
                    val sIdx = rowOff + sx * 3
                    val kw = kernel[k + radius]
                    ar += buf[sIdx] * kw
                    ag += buf[sIdx + 1] * kw
                    ab += buf[sIdx + 2] * kw
                }
                val tIdx = x * 3
                tmpRow[tIdx] = ar
                tmpRow[tIdx + 1] = ag
                tmpRow[tIdx + 2] = ab
            }
            System.arraycopy(tmpRow, 0, buf, rowOff, rowLen)
        }

        // Vertical pass with outer loop over y and sequential inner row sweep for L1/L2 locality,
        // using a (radius + 1)-row rolling ring buffer so source rows are never overwritten early.
        val ringSize = radius + 1
        val ring = FloatArray(ringSize * rowLen)
        for (y in 0 until h) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("CPU vertical blur interrupted at row $y")
            }
            val ringOff = (y % ringSize) * rowLen
            val k0 = -radius
            val sy0 = (y + k0).coerceIn(0, h - 1)
            val sOff0 = sy0 * rowLen
            val kw0 = kernel[0]
            for (i in 0 until rowLen) {
                ring[ringOff + i] = buf[sOff0 + i] * kw0
            }
            for (k in (-radius + 1)..radius) {
                val sy = (y + k).coerceIn(0, h - 1)
                val sOff = sy * rowLen
                val kw = kernel[k + radius]
                for (i in 0 until rowLen) {
                    ring[ringOff + i] += buf[sOff + i] * kw
                }
            }
            val flushY = y - radius
            if (flushY >= 0) {
                System.arraycopy(ring, (flushY % ringSize) * rowLen, buf, flushY * rowLen, rowLen)
            }
        }
        val flushStart = max(0, h - radius)
        for (fy in flushStart until h) {
            System.arraycopy(ring, (fy % ringSize) * rowLen, buf, fy * rowLen, rowLen)
        }
    }

    internal fun sampleBilinearRgb(buf: FloatArray, w: Int, h: Int, fx: Float, fy: Float, out: FloatArray) {
        val cx = fx.coerceIn(0f, (w - 1).toFloat())
        val cy = fy.coerceIn(0f, (h - 1).toFloat())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = cx - x0
        val ty = cy - y0

        val i00 = (y0 * w + x0) * 3
        val i10 = (y0 * w + x1) * 3
        val i01 = (y1 * w + x0) * 3
        val i11 = (y1 * w + x1) * 3

        val w00 = (1f - tx) * (1f - ty)
        val w10 = tx * (1f - ty)
        val w01 = (1f - tx) * ty
        val w11 = tx * ty

        out[0] = buf[i00] * w00 + buf[i10] * w10 + buf[i01] * w01 + buf[i11] * w11
        out[1] = buf[i00 + 1] * w00 + buf[i10 + 1] * w10 + buf[i01 + 1] * w01 + buf[i11 + 1] * w11
        out[2] = buf[i00 + 2] * w00 + buf[i10 + 2] * w10 + buf[i01 + 2] * w01 + buf[i11 + 2] * w11
    }

    private interface I420Source {
        fun readYStrip(y0: Int, rows: Int, dst: ByteArray)
        fun readUStrip(cy0: Int, rows: Int, dst: ByteArray)
        fun readVStrip(cy0: Int, rows: Int, dst: ByteArray)
    }

    private class ByteArrayI420Source(
        private val data: ByteArray,
        private val width: Int,
        private val height: Int,
    ) : I420Source {
        private val cw = width / 2
        private val uOff = width * height
        private val vOff = uOff + cw * (height / 2)

        override fun readYStrip(y0: Int, rows: Int, dst: ByteArray) =
            System.arraycopy(data, y0 * width, dst, 0, rows * width)

        override fun readUStrip(cy0: Int, rows: Int, dst: ByteArray) =
            System.arraycopy(data, uOff + cy0 * cw, dst, 0, rows * cw)

        override fun readVStrip(cy0: Int, rows: Int, dst: ByteArray) =
            System.arraycopy(data, vOff + cy0 * cw, dst, 0, rows * cw)
    }

    private class FileI420Source(
        private val raf: RandomAccessFile,
        private val width: Int,
        private val height: Int,
    ) : I420Source {
        private val cw = width / 2
        private val uOff = width.toLong() * height.toLong()
        private val vOff = uOff + cw.toLong() * (height / 2).toLong()

        override fun readYStrip(y0: Int, rows: Int, dst: ByteArray) {
            raf.seek(y0.toLong() * width)
            raf.readFully(dst, 0, rows * width)
        }

        override fun readUStrip(cy0: Int, rows: Int, dst: ByteArray) {
            raf.seek(uOff + cy0.toLong() * cw)
            raf.readFully(dst, 0, rows * cw)
        }

        override fun readVStrip(cy0: Int, rows: Int, dst: ByteArray) {
            raf.seek(vOff + cy0.toLong() * cw)
            raf.readFully(dst, 0, rows * cw)
        }
    }

    companion object {
        const val DEFAULT_TILE_SIZE = 256
        private const val MAX_BLUR_RADIUS = 48
    }
}
