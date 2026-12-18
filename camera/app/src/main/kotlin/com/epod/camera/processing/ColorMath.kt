package com.epod.camera.processing

import com.epod.camera.model.GrainLevel
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure-JVM 3D `.cube` LUT stored in standard R-fastest order (`((b * size + g) * size + r) * 3`).
 */
class CubeLut(
    val size: Int,
    val title: String?,
    val domainMin: FloatArray,
    val domainMax: FloatArray,
    val data: FloatArray,
) {
    init {
        require(size in MIN_LUT_SIZE..MAX_LUT_SIZE) { "LUT size out of range: $size" }
        require(domainMin.size == 3 && domainMax.size == 3) { "Domain arrays must have length 3" }
        for (i in 0 until 3) {
            require(domainMin[i].isFinite() && domainMax[i].isFinite() && domainMax[i] > domainMin[i]) {
                "Invalid domain bounds at axis $i: [${domainMin[i]}, ${domainMax[i]}]"
            }
        }
        require(data.size == size * size * size * 3) {
            "Expected ${size * size * size * 3} floats, got ${data.size}"
        }
    }

    /**
     * Evaluates the 3D LUT using standard 6-tetrahedra interpolation (Sakamoto / Adobe `.cube`
     * convention) and writes the resulting RGB into [out] (length >= 3).
     */
    fun sampleTetrahedral(rIn: Float, gIn: Float, bIn: Float, out: FloatArray) {
        val rn = ((rIn - domainMin[0]) / (domainMax[0] - domainMin[0])).coerceIn(0f, 1f)
        val gn = ((gIn - domainMin[1]) / (domainMax[1] - domainMin[1])).coerceIn(0f, 1f)
        val bn = ((bIn - domainMin[2]) / (domainMax[2] - domainMin[2])).coerceIn(0f, 1f)

        val maxIdx = size - 1
        val rf = rn * maxIdx
        val gf = gn * maxIdx
        val bf = bn * maxIdx

        val r0 = floor(rf).toInt().coerceIn(0, maxIdx)
        val g0 = floor(gf).toInt().coerceIn(0, maxIdx)
        val b0 = floor(bf).toInt().coerceIn(0, maxIdx)
        val r1 = (r0 + 1).coerceAtMost(maxIdx)
        val g1 = (g0 + 1).coerceAtMost(maxIdx)
        val b1 = (b0 + 1).coerceAtMost(maxIdx)

        val dr = rf - r0
        val dg = gf - g0
        val db = bf - b0

        val s = size
        val s2 = s * s
        val i000 = (b0 * s2 + g0 * s + r0) * 3
        val i111 = (b1 * s2 + g1 * s + r1) * 3

        val iA: Int
        val iB: Int
        val w1: Float
        val w2: Float
        val w3: Float

        if (dr >= dg) {
            if (dg >= db) {
                // dr >= dg >= db
                iA = (b0 * s2 + g0 * s + r1) * 3
                iB = (b0 * s2 + g1 * s + r1) * 3
                w1 = dr; w2 = dg; w3 = db
            } else if (dr >= db) {
                // dr >= db > dg
                iA = (b0 * s2 + g0 * s + r1) * 3
                iB = (b1 * s2 + g0 * s + r1) * 3
                w1 = dr; w2 = db; w3 = dg
            } else {
                // db > dr >= dg
                iA = (b1 * s2 + g0 * s + r0) * 3
                iB = (b1 * s2 + g0 * s + r1) * 3
                w1 = db; w2 = dr; w3 = dg
            }
        } else {
            if (db >= dg) {
                // db >= dg > dr
                iA = (b1 * s2 + g0 * s + r0) * 3
                iB = (b1 * s2 + g1 * s + r0) * 3
                w1 = db; w2 = dg; w3 = dr
            } else if (db >= dr) {
                // dg > db >= dr
                iA = (b0 * s2 + g1 * s + r0) * 3
                iB = (b1 * s2 + g1 * s + r0) * 3
                w1 = dg; w2 = db; w3 = dr
            } else {
                // dg > dr > db
                iA = (b0 * s2 + g1 * s + r0) * 3
                iB = (b0 * s2 + g1 * s + r1) * 3
                w1 = dg; w2 = dr; w3 = db
            }
        }

        val c0 = 1f - w1
        val c1 = w1 - w2
        val c2 = w2 - w3
        val c3 = w3
        val d = data
        out[0] = (c0 * d[i000] + c1 * d[iA] + c2 * d[iB] + c3 * d[i111]).coerceIn(0f, 1f)
        out[1] = (c0 * d[i000 + 1] + c1 * d[iA + 1] + c2 * d[iB + 1] + c3 * d[i111 + 1]).coerceIn(0f, 1f)
        out[2] = (c0 * d[i000 + 2] + c1 * d[iA + 2] + c2 * d[iB + 2] + c3 * d[i111 + 2]).coerceIn(0f, 1f)
    }

    /** Packs the LUT as tightly packed RGBA8 bytes (alpha = 255) for GLES 3.0 `GL_TEXTURE_3D`. */
    fun toRgba8Bytes(): ByteArray {
        val count = size * size * size
        val bytes = ByteArray(count * 4)
        var si = 0
        var di = 0
        for (i in 0 until count) {
            bytes[di++] = ColorMath.floatToU8(data[si++]).toByte()
            bytes[di++] = ColorMath.floatToU8(data[si++]).toByte()
            bytes[di++] = ColorMath.floatToU8(data[si++]).toByte()
            bytes[di++] = 0xFF.toByte()
        }
        return bytes
    }

    companion object {
        const val MIN_LUT_SIZE = 2
        const val MAX_LUT_SIZE = 65

        fun parse(input: InputStream): CubeLut =
            parse(BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)))

        fun parse(text: String): CubeLut =
            parse(BufferedReader(text.reader()))

        fun parse(reader: BufferedReader): CubeLut {
            var size = -1
            var title: String? = null
            var domainMin = floatArrayOf(0f, 0f, 0f)
            var domainMax = floatArrayOf(1f, 1f, 1f)
            var data: FloatArray? = null
            var cursor = 0

            var line = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    when {
                        trimmed.startsWith("TITLE", ignoreCase = true) -> {
                            title = trimmed.substring(5).trim().trim('"')
                        }
                        trimmed.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                            require(size < 0) { "Duplicate LUT_3D_SIZE header" }
                            val parts = trimmed.split(WHITESPACE)
                            require(parts.size == 2) { "Malformed LUT_3D_SIZE line: $trimmed" }
                            size = parts[1].toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE: ${parts[1]}")
                            require(size in MIN_LUT_SIZE..MAX_LUT_SIZE) {
                                "LUT_3D_SIZE out of bounds: $size"
                            }
                            data = FloatArray(size * size * size * 3)
                        }
                        trimmed.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                            domainMin = parseTriplet(trimmed.substring(10).trim(), "DOMAIN_MIN")
                        }
                        trimmed.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                            domainMax = parseTriplet(trimmed.substring(10).trim(), "DOMAIN_MAX")
                        }
                        trimmed.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                            throw IllegalArgumentException("1D .cube LUTs are not supported")
                        }
                        else -> {
                            val target = data
                                ?: throw IllegalArgumentException("LUT data encountered before LUT_3D_SIZE")
                            val parts = trimmed.split(WHITESPACE)
                            require(parts.size == 3) { "Malformed RGB triplet: $trimmed" }
                            require(cursor + 3 <= target.size) { "Too many LUT data rows" }
                            for (i in 0 until 3) {
                                val v = parts[i].toFloatOrNull()
                                    ?: throw IllegalArgumentException("Invalid float in LUT: ${parts[i]}")
                                require(v.isFinite()) { "Non-finite value in LUT" }
                                target[cursor++] = v
                            }
                        }
                    }
                }
                line = reader.readLine()
            }

            val finalData = data ?: throw IllegalArgumentException("Missing LUT_3D_SIZE header")
            require(cursor == finalData.size) {
                "Incomplete LUT data: expected ${finalData.size / 3} rows, got ${cursor / 3}"
            }
            return CubeLut(
                size = size,
                title = title,
                domainMin = domainMin,
                domainMax = domainMax,
                data = finalData,
            )
        }

        private fun parseTriplet(raw: String, label: String): FloatArray {
            val parts = raw.split(WHITESPACE)
            require(parts.size == 3) { "Malformed $label: $raw" }
            return FloatArray(3) { i ->
                val v = parts[i].toFloatOrNull()
                    ?: throw IllegalArgumentException("Invalid float in $label: ${parts[i]}")
                require(v.isFinite()) { "Non-finite value in $label" }
                v
            }
        }

        private val WHITESPACE = Regex("\\s+")

        fun identity(size: Int = 5): CubeLut {
            val data = FloatArray(size * size * size * 3)
            val inv = 1f / (size - 1)
            var idx = 0
            for (b in 0 until size) {
                for (g in 0 until size) {
                    for (r in 0 until size) {
                        data[idx++] = r * inv
                        data[idx++] = g * inv
                        data[idx++] = b * inv
                    }
                }
            }
            return CubeLut(size, "identity", floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f), data)
        }
    }
}

object ColorMath {
    const val LOG_K: Float = 15.0f
    val LN_1_PLUS_LOG_K: Float = ln(1.0 + LOG_K.toDouble()).toFloat()
    const val LOG_BLACK_FLOOR: Float = 0.004f
    const val MAX_TONEMAP_CURVE_POINTS: Int = 33
    private val SQRT_2: Float = sqrt(2.0).toFloat()
    private val LN_2: Float = ln(2.0).toFloat()

    // EXIF orientation constants (matching androidx.exifinterface.media.ExifInterface)
    const val EXIF_ORIENTATION_NORMAL = 1
    const val EXIF_ORIENTATION_ROTATE_180 = 3
    const val EXIF_ORIENTATION_ROTATE_90 = 6
    const val EXIF_ORIENTATION_ROTATE_270 = 8

    fun floatToU8(v: Float): Int =
        (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)

    private const val TRANSFER_LUT_SIZE = 4096
    private const val TRANSFER_LUT_MAX = TRANSFER_LUT_SIZE - 1

    private val srgbToLinearLut: FloatArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        FloatArray(TRANSFER_LUT_SIZE) { i -> srgbToLinear(i.toFloat() / TRANSFER_LUT_MAX) }
    }

    private val linearToSrgbLut: FloatArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        FloatArray(TRANSFER_LUT_SIZE) { i -> linearToSrgb(i.toFloat() / TRANSFER_LUT_MAX) }
    }

    private val inverseLogLut: FloatArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        FloatArray(TRANSFER_LUT_SIZE) { i -> inverseLog(i.toFloat() / TRANSFER_LUT_MAX) }
    }

    private fun sampleLut1d(lut: FloatArray, x: Float): Float {
        val clamped = x.coerceIn(0f, 1f)
        val pos = clamped * TRANSFER_LUT_MAX
        val i0 = pos.toInt()
        if (i0 >= TRANSFER_LUT_MAX) return lut[TRANSFER_LUT_MAX]
        val frac = pos - i0
        val v0 = lut[i0]
        return v0 + (lut[i0 + 1] - v0) * frac
    }

    fun srgbToLinearFast(c: Float): Float = sampleLut1d(srgbToLinearLut, c)

    fun linearToSrgbFast(c: Float): Float = sampleLut1d(linearToSrgbLut, c)

    fun inverseLogFast(encoded: Float): Float = sampleLut1d(inverseLogLut, encoded)

    fun srgbToLinear(c: Float): Float {
        val x = c.coerceIn(0f, 1f)
        return if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
    }

    fun linearToSrgb(c: Float): Float {
        val x = c.coerceIn(0f, 1f)
        return if (x <= 0.0031308f) 12.92f * x else 1.055f * x.pow(1f / 2.4f) - 0.055f
    }

    /**
     * Full-range BT.601 (JFIF) YUV→RGB conversion from normalized `[0, 1]` Y, U, V values.
     */
    fun yuvFullRangeToRgb(y: Float, u: Float, v: Float, out: FloatArray) {
        val cb = u - 0.5f
        val cr = v - 0.5f
        out[0] = (y + 1.402f * cr).coerceIn(0f, 1f)
        out[1] = (y - 0.344136f * cb - 0.714136f * cr).coerceIn(0f, 1f)
        out[2] = (y + 1.772f * cb).coerceIn(0f, 1f)
    }

    /**
     * Forward log curve applied during Camera2 still capture (`TONEMAP_MODE_CONTRAST_CURVE`).
     * Lifts the calibrated black floor slightly so 8-bit YUV shadows retain tonal headroom.
     */
    fun forwardLog(linear: Float, blackFloor: Float = LOG_BLACK_FLOOR): Float {
        val x = linear.coerceIn(0f, 1f)
        val lifted = blackFloor + x * (1f - blackFloor)
        return (ln(1f + LOG_K * lifted) / LN_1_PLUS_LOG_K).coerceIn(0f, 1f)
    }

    /**
     * Exact inverse of [forwardLog], restoring linear `[0, 1]` scene-referred values and removing
     * the calibrated black floor.
     */
    fun inverseLog(encoded: Float, blackFloor: Float = LOG_BLACK_FLOOR): Float {
        val y = encoded.coerceIn(0f, 1f)
        val lifted = (exp(y * LN_1_PLUS_LOG_K) - 1f) / LOG_K
        val denom = (1f - blackFloor).coerceAtLeast(1e-5f)
        return ((lifted - blackFloor) / denom).coerceIn(0f, 1f)
    }

    /**
     * Generates interleaved `(in, out)` control points for Camera2 `TonemapCurve`, clamped to
     * `min(33, maxCurvePoints)`.
     */
    fun buildLogTonemapCurvePoints(maxCurvePoints: Int): FloatArray {
        val count = maxCurvePoints.coerceIn(2, MAX_TONEMAP_CURVE_POINTS)
        val points = FloatArray(count * 2)
        val inv = 1f / (count - 1)
        for (i in 0 until count) {
            val x = i * inv
            points[i * 2] = x
            points[i * 2 + 1] = forwardLog(x)
        }
        return points
    }

    /**
     * Computes ISO-coupled grain amplitude in sRGB `[0, 1]` units.
     * Base ISO 100 maps to `1.0x`; higher ISOs scale logarithmically up to `2.2x`.
     */
    fun effectiveGrainStrength(
        recipeStrength: Float,
        recipeAmp: Float,
        level: GrainLevel,
        iso: Int,
    ): Float {
        if (level == GrainLevel.OFF || recipeStrength <= 0f || recipeAmp <= 0f) return 0f
        val safeIso = iso.coerceIn(50, 6400).toFloat()
        val stopsAbove100 = ln(safeIso / 100f) / LN_2
        val isoFactor = (1.0f + 0.35f * stopsAbove100).coerceIn(0.75f, 2.2f)
        return recipeStrength * (recipeAmp / 128f) * level.multiplier * isoFactor
    }

    /** Midtone bell curve matching prototype grain weighting (`0.22 + 3.1 * y * (1 - y)`). */
    fun midtoneGrainWeight(luma: Float): Float {
        val y = luma.coerceIn(0f, 1f)
        return 0.22f + 3.1f * y * (1f - y)
    }

    /** Fast deterministic 2D integer hash returning a value in `[-1, 1]`. */
    fun grainHash(x: Int, y: Int, seed: Int): Float {
        var h = x * 374761393 + y * 668265263 + seed * 1442695041
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return ((h and 0xFFFF) / 32767.5f) - 1f
    }

    /** Radial optical vignette matching `cos^4(r * angleRad)` where `nx, ny` are in `[-1, 1]`. */
    fun vignetteFactor(nx: Float, ny: Float, angleRad: Float): Float {
        if (angleRad <= 0f) return 1f
        val r = (sqrt(nx * nx + ny * ny) / SQRT_2).coerceIn(0f, 1f)
        val c = cos((r * angleRad).toDouble()).toFloat()
        val c2 = c * c
        return c2 * c2
    }

    /**
     * Computes JPEG/EXIF clockwise rotation in degrees (`0`, `90`, `180`, `270`) from sensor
     * orientation and `OrientationEventListener` device orientation.
     */
    fun computeJpegOrientation(
        sensorOrientationDeg: Int,
        deviceOrientationDeg: Int,
        isFrontFacing: Boolean = false,
    ): Int {
        val snappedDevice = if (deviceOrientationDeg < 0) {
            0
        } else {
            ((deviceOrientationDeg + 45) / 90 * 90) % 360
        }
        val sign = if (isFrontFacing) -1 else 1
        return (sensorOrientationDeg + sign * snappedDevice + 360) % 360
    }

    fun rotationDegToExifOrientation(rotationDeg: Int): Int =
        when (((rotationDeg % 360) + 360) % 360) {
            90 -> EXIF_ORIENTATION_ROTATE_90
            180 -> EXIF_ORIENTATION_ROTATE_180
            270 -> EXIF_ORIENTATION_ROTATE_270
            else -> EXIF_ORIENTATION_NORMAL
        }

    fun exifOrientationToRotationDeg(exifOrientation: Int): Int = when (exifOrientation) {
        EXIF_ORIENTATION_ROTATE_90 -> 90
        EXIF_ORIENTATION_ROTATE_180 -> 180
        EXIF_ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }
}
