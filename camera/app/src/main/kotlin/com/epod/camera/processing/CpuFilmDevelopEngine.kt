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
 * Tiled CPU film development engine (512×512 tiles) that samples a single full-frame 1/4-res
 * bloom buffer so there are zero tile seams, and never uses linear `RGBA8` intermediates.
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
        developTiled(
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
     * Streams a tightly packed I420 file from disk in [tileSize]×[tileSize] tiles and delivers each
     * finished ARGB_8888 tile to [onTileReady], avoiding a full-frame I420 copy in RAM.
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
            developTiled(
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

    private fun developTiled(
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
        val bloom = if (recipe.hasBloom) {
            buildQuarterResBloom(source, width, height, recipe, tonemapLogApplied)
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
        val tileBuf = IntArray(tileSize * tileSize)

        var y0 = 0
        while (y0 < height) {
            val th = min(tileSize, height - y0)
            var x0 = 0
            while (x0 < width) {
                val tw = min(tileSize, width - x0)
                val yTile = source.readYRegion(x0, y0, tw, th)
                val cx0 = x0 / 2
                val cy0 = y0 / 2
                val ctw = ((x0 + tw + 1) / 2) - cx0
                val cth = ((y0 + th + 1) / 2) - cy0
                val uTile = source.readURegion(cx0, cy0, ctw, cth)
                val vTile = source.readVRegion(cx0, cy0, ctw, cth)

                for (ly in 0 until th) {
                    val gy = y0 + ly
                    val ny = gy * invH - 1f
                    val yRowOff = ly * tw
                    val cRowOff = ((gy / 2) - cy0) * ctw
                    for (lx in 0 until tw) {
                        val gx = x0 + lx
                        val yv = (yTile[yRowOff + lx].toInt() and 0xFF) / 255f
                        val cIdx = cRowOff + ((gx / 2) - cx0)
                        val uv = (uTile[cIdx].toInt() and 0xFF) / 255f
                        val vv = (vTile[cIdx].toInt() and 0xFF) / 255f

                        ColorMath.yuvFullRangeToRgb(yv, uv, vv, rgb)

                        var r = if (tonemapLogApplied) ColorMath.inverseLog(rgb[0]) else ColorMath.srgbToLinear(rgb[0])
                        var g = if (tonemapLogApplied) ColorMath.inverseLog(rgb[1]) else ColorMath.srgbToLinear(rgb[1])
                        var b = if (tonemapLogApplied) ColorMath.inverseLog(rgb[2]) else ColorMath.srgbToLinear(rgb[2])

                        if (bloom != null) {
                            val bx = (gx + 0.5f) * 0.25f - 0.5f
                            val by = (gy + 0.5f) * 0.25f - 0.5f
                            sampleBilinearRgb(bloom, bloomW, bloomH, bx, by, lutOut)
                            r = (r + lutOut[0]).coerceIn(0f, 1f)
                            g = (g + lutOut[1]).coerceIn(0f, 1f)
                            b = (b + lutOut[2]).coerceIn(0f, 1f)
                        }

                        var rs = ColorMath.linearToSrgb(r)
                        var gs = ColorMath.linearToSrgb(g)
                        var bs = ColorMath.linearToSrgb(b)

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

                        tileBuf[yRowOff + lx] = (0xFF shl 24) or
                            (ColorMath.floatToU8(rs) shl 16) or
                            (ColorMath.floatToU8(gs) shl 8) or
                            ColorMath.floatToU8(bs)
                    }
                }
                onTileReady(x0, y0, tw, th, tileBuf)
                x0 += tileSize
            }
            y0 += tileSize
        }
    }

    private fun buildQuarterResBloom(
        source: I420Source,
        width: Int,
        height: Int,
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
        // Sample 4x4 grid centers using 4-row horizontal strips to keep RAM tiny.
        val yStrip = ByteArray(width)
        val uStrip = ByteArray(cw)
        val vStrip = ByteArray(cw)
        for (by in 0 until bh) {
            val gy = min(height - 1, by * 4 + 1)
            source.readYRow(gy, yStrip)
            source.readURow(gy / 2, uStrip)
            source.readVRow(gy / 2, vStrip)
            val rowOff = by * bw * 3
            for (bx in 0 until bw) {
                val gx = min(width - 1, bx * 4 + 1)
                val yv = (yStrip[gx].toInt() and 0xFF) / 255f
                val uv = (uStrip[gx / 2].toInt() and 0xFF) / 255f
                val vv = (vStrip[gx / 2].toInt() and 0xFF) / 255f
                ColorMath.yuvFullRangeToRgb(yv, uv, vv, rgb)
                val r = if (tonemapLogApplied) ColorMath.inverseLog(rgb[0]) else ColorMath.srgbToLinear(rgb[0])
                val g = if (tonemapLogApplied) ColorMath.inverseLog(rgb[1]) else ColorMath.srgbToLinear(rgb[1])
                val b = if (tonemapLogApplied) ColorMath.inverseLog(rgb[2]) else ColorMath.srgbToLinear(rgb[2])
                val idx = rowOff + bx * 3
                buf[idx] = ((r - thresh) * invRange).coerceIn(0f, 1f) * recipe.bloomR
                buf[idx + 1] = ((g - thresh) * invRange).coerceIn(0f, 1f) * recipe.bloomG
                buf[idx + 2] = ((b - thresh) * invRange).coerceIn(0f, 1f) * recipe.bloomB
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

        val tmp = FloatArray(max(w, h) * 3)

        // Horizontal pass (in-place per row using 1-row scratch buffer).
        for (y in 0 until h) {
            val rowOff = y * w * 3
            for (x in 0 until w) {
                var ar = 0f; var ag = 0f; var ab = 0f
                for (k in -radius..radius) {
                    val sx = (x + k).coerceIn(0, w - 1)
                    val sIdx = rowOff + sx * 3
                    val kw = kernel[k + radius]
                    ar += buf[sIdx] * kw
                    ag += buf[sIdx + 1] * kw
                    ab += buf[sIdx + 2] * kw
                }
                val tIdx = x * 3
                tmp[tIdx] = ar; tmp[tIdx + 1] = ag; tmp[tIdx + 2] = ab
            }
            System.arraycopy(tmp, 0, buf, rowOff, w * 3)
        }

        // Vertical pass (in-place per column using 1-column scratch buffer).
        for (x in 0 until w) {
            val colOff = x * 3
            for (y in 0 until h) {
                var ar = 0f; var ag = 0f; var ab = 0f
                for (k in -radius..radius) {
                    val sy = (y + k).coerceIn(0, h - 1)
                    val sIdx = sy * w * 3 + colOff
                    val kw = kernel[k + radius]
                    ar += buf[sIdx] * kw
                    ag += buf[sIdx + 1] * kw
                    ab += buf[sIdx + 2] * kw
                }
                val tIdx = y * 3
                tmp[tIdx] = ar; tmp[tIdx + 1] = ag; tmp[tIdx + 2] = ab
            }
            for (y in 0 until h) {
                val dIdx = y * w * 3 + colOff
                val tIdx = y * 3
                buf[dIdx] = tmp[tIdx]; buf[dIdx + 1] = tmp[tIdx + 1]; buf[dIdx + 2] = tmp[tIdx + 2]
            }
        }
    }

    private fun sampleBilinearRgb(buf: FloatArray, w: Int, h: Int, fx: Float, fy: Float, out: FloatArray) {
        val x0 = floor(fx).toInt().coerceIn(0, w - 1)
        val y0 = floor(fy).toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = (fx - floor(fx)).coerceIn(0f, 1f)
        val ty = (fy - floor(fy)).coerceIn(0f, 1f)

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
        fun readYRow(y: Int, dst: ByteArray)
        fun readURow(cy: Int, dst: ByteArray)
        fun readVRow(cy: Int, dst: ByteArray)
        fun readYRegion(x: Int, y: Int, w: Int, h: Int): ByteArray
        fun readURegion(cx: Int, cy: Int, cw: Int, ch: Int): ByteArray
        fun readVRegion(cx: Int, cy: Int, cw: Int, ch: Int): ByteArray
    }

    private class ByteArrayI420Source(
        private val data: ByteArray,
        private val width: Int,
        private val height: Int,
    ) : I420Source {
        private val cw = width / 2
        private val uOff = width * height
        private val vOff = uOff + cw * (height / 2)

        override fun readYRow(y: Int, dst: ByteArray) =
            System.arraycopy(data, y * width, dst, 0, width)

        override fun readURow(cy: Int, dst: ByteArray) =
            System.arraycopy(data, uOff + cy * cw, dst, 0, cw)

        override fun readVRow(cy: Int, dst: ByteArray) =
            System.arraycopy(data, vOff + cy * cw, dst, 0, cw)

        override fun readYRegion(x: Int, y: Int, w: Int, h: Int): ByteArray =
            copyRegion(0, width, x, y, w, h)

        override fun readURegion(cx: Int, cy: Int, cw: Int, ch: Int): ByteArray =
            copyRegion(uOff, this.cw, cx, cy, cw, ch)

        override fun readVRegion(cx: Int, cy: Int, cw: Int, ch: Int): ByteArray =
            copyRegion(vOff, this.cw, cx, cy, cw, ch)

        private fun copyRegion(base: Int, stride: Int, x: Int, y: Int, w: Int, h: Int): ByteArray {
            val out = ByteArray(w * h)
            for (r in 0 until h) {
                System.arraycopy(data, base + (y + r) * stride + x, out, r * w, w)
            }
            return out
        }
    }

    private class FileI420Source(
        private val raf: RandomAccessFile,
        private val width: Int,
        private val height: Int,
    ) : I420Source {
        private val cw = width / 2
        private val uOff = width.toLong() * height.toLong()
        private val vOff = uOff + cw.toLong() * (height / 2).toLong()

        override fun readYRow(y: Int, dst: ByteArray) {
            raf.seek(y.toLong() * width)
            raf.readFully(dst, 0, width)
        }

        override fun readURow(cy: Int, dst: ByteArray) {
            raf.seek(uOff + cy.toLong() * cw)
            raf.readFully(dst, 0, cw)
        }

        override fun readVRow(cy: Int, dst: ByteArray) {
            raf.seek(vOff + cy.toLong() * cw)
            raf.readFully(dst, 0, cw)
        }

        override fun readYRegion(x: Int, y: Int, w: Int, h: Int): ByteArray =
            readRegion(0L, width, x, y, w, h)

        override fun readURegion(cx: Int, cy: Int, cw: Int, ch: Int): ByteArray =
            readRegion(uOff, this.cw, cx, cy, cw, ch)

        override fun readVRegion(cx: Int, cy: Int, cw: Int, ch: Int): ByteArray =
            readRegion(vOff, this.cw, cx, cy, cw, ch)

        private fun readRegion(base: Long, stride: Int, x: Int, y: Int, w: Int, h: Int): ByteArray {
            val out = ByteArray(w * h)
            for (r in 0 until h) {
                raf.seek(base + (y + r).toLong() * stride + x)
                raf.readFully(out, r * w, w)
            }
            return out
        }
    }

    companion object {
        const val DEFAULT_TILE_SIZE = 512
        private const val MAX_BLUR_RADIUS = 48
    }
}
