package com.epod.camera.processing

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import com.epod.camera.model.FilmRecipe
import com.epod.camera.model.GrainLevel
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Single-call EGL/GLES 3.0 film development renderer extracted from [FilmDevelopEngine].
 *
 * Must be invoked on a dedicated non-main thread without suspending mid-pipeline. All GL/EGL
 * objects are torn down in `finally` before returning the finished [Bitmap]. Returns `null` on
 * unsupported EGL/GLES3/extension/FBO/size limits so the caller can fall back to CPU; propagates
 * [InterruptedException] immediately when the calling coroutine cancels.
 */
internal object GlesFilmDevelopRenderer {
    private const val TAG = "GlesFilmDevelopRenderer"
    private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    private const val MAX_GL_BLUR_RADIUS = 32

    private val QUAD_VERTS = floatArrayOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )

    fun renderOrNull(
        i420File: File,
        width: Int,
        height: Int,
        recipe: FilmRecipe,
        lut: CubeLut?,
        grainLevel: GrainLevel,
        tonemapLogApplied: Boolean,
        iso: Int,
        seed: Int,
    ): Bitmap? {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("GL develop interrupted before start")
        }
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        val textures = ArrayList<Int>()
        val fbos = ArrayList<Int>()
        val programs = ArrayList<Int>()

        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return null
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) {
                return null
            }
            val config = configs[0] ?: return null

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == EGL14.EGL_NO_CONTEXT) return null

            val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            surface = EGL14.eglCreatePbufferSurface(display, config, pbufAttribs, 0)
            if (surface == EGL14.EGL_NO_SURFACE) return null
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return null

            val maxTex = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            if (maxTex[0] < max(width, height)) return null

            if (lut != null) {
                val max3d = IntArray(1)
                GLES30.glGetIntegerv(GLES30.GL_MAX_3D_TEXTURE_SIZE, max3d, 0)
                if (max3d[0] < lut.size) return null
            }

            if (recipe.hasBloom) {
                val exts = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
                if (!exts.contains("GL_EXT_color_buffer_float") &&
                    !exts.contains("GL_EXT_color_buffer_half_float")
                ) {
                    return null
                }
            }

            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)

            // Upload tightly packed I420 planes as GL_R8 textures, reusing a single ySize buffer.
            val ySize = width * height
            val cw = width / 2
            val ch = height / 2
            val cSize = cw * ch
            val uploadBuf = ByteBuffer.allocateDirect(ySize)
            val yTex = createAndUploadR8(i420File, 0L, width, height, ySize, uploadBuf)
            val uTex = createAndUploadR8(i420File, ySize.toLong(), cw, ch, cSize, uploadBuf)
            val vTex = createAndUploadR8(i420File, (ySize + cSize).toLong(), cw, ch, cSize, uploadBuf)
            textures.addAll(listOf(yTex, uTex, vTex))

            val lutTex = if (lut != null) {
                createAndUploadLut3d(lut).also { textures.add(it) }
            } else {
                createDummyLut3d().also { textures.add(it) }
            }

            val quadBuf = ByteBuffer.allocateDirect(QUAD_VERTS.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(QUAD_VERTS)
                .apply { position(0) }

            // 1/4-res RGBA16F bloom (extract + separable H/V blur).
            val bloomTex: Int
            if (recipe.hasBloom) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("GL develop interrupted before bloom")
                }
                val bw = max(1, (width + 3) / 4)
                val bh = max(1, (height + 3) / 4)
                val texA = createRenderTexture2d(bw, bh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
                val texB = createRenderTexture2d(bw, bh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
                textures.addAll(listOf(texA, texB))
                val fboA = createFbo(texA) ?: return null
                val fboB = createFbo(texB) ?: return null
                fbos.addAll(listOf(fboA, fboB))

                val extractProg = compileProgram(VERT_SHADER, BLOOM_EXTRACT_FRAG) ?: return null
                val blurProg = compileProgram(VERT_SHADER, BLOOM_BLUR_FRAG) ?: return null
                programs.addAll(listOf(extractProg, blurProg))

                // Extract highlights into texA.
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA)
                GLES30.glViewport(0, 0, bw, bh)
                GLES30.glUseProgram(extractProg)
                bindTex2d(extractProg, "uTexY", 0, yTex)
                bindTex2d(extractProg, "uTexU", 1, uTex)
                bindTex2d(extractProg, "uTexV", 2, vTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(extractProg, "uUseLog"), if (tonemapLogApplied) 1 else 0)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(extractProg, "uThresh"), recipe.bloomThreshold)
                GLES30.glUniform3f(
                    GLES30.glGetUniformLocation(extractProg, "uTint"),
                    recipe.bloomR,
                    recipe.bloomG,
                    recipe.bloomB,
                )
                drawQuad(extractProg, quadBuf)

                val (weights, radius) = buildGaussianWeights(recipe.bloomSigmaQuarterPx, MAX_GL_BLUR_RADIUS)
                // Horizontal blur: texA -> texB.
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboB)
                GLES30.glUseProgram(blurProg)
                bindTex2d(blurProg, "uTex", 0, texA)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(blurProg, "uDir"), 1f / bw, 0f)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(blurProg, "uRadius"), radius)
                GLES30.glUniform1fv(GLES30.glGetUniformLocation(blurProg, "uWeights"), weights.size, weights, 0)
                drawQuad(blurProg, quadBuf)

                // Vertical blur: texB -> texA.
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA)
                bindTex2d(blurProg, "uTex", 0, texB)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(blurProg, "uDir"), 0f, 1f / bh)
                drawQuad(blurProg, quadBuf)

                // Release scratch ping-pong target immediately before allocating the strip FBO.
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                GLES30.glDeleteFramebuffers(1, intArrayOf(fboB), 0)
                GLES30.glDeleteTextures(1, intArrayOf(texB), 0)
                fbos.remove(fboB)
                textures.remove(texB)

                bloomTex = texA
            } else {
                bloomTex = createBlack1x1Texture().also { textures.add(it) }
            }

            // Fused final pass rendered into a reusable width x STRIP_HEIGHT RGBA8 FBO.
            val stripHMax = min(FilmDevelopEngine.STRIP_HEIGHT, height)
            val stripTex = createRenderTexture2d(width, stripHMax, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
            textures.add(stripTex)
            val stripFbo = createFbo(stripTex) ?: return null
            fbos.add(stripFbo)

            val finalProg = compileProgram(VERT_SHADER, FINAL_FRAG) ?: return null
            programs.add(finalProg)

            val grainStrength = ColorMath.effectiveGrainStrength(
                recipeStrength = recipe.grainStrength,
                recipeAmp = recipe.grainAmp,
                level = grainLevel,
                iso = iso,
            )

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stripFbo)
            GLES30.glUseProgram(finalProg)
            bindTex2d(finalProg, "uTexY", 0, yTex)
            bindTex2d(finalProg, "uTexU", 1, uTex)
            bindTex2d(finalProg, "uTexV", 2, vTex)
            bindTex2d(finalProg, "uTexBloom", 3, bloomTex)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(finalProg, "uTexLut"), 4)

            GLES30.glUniform1i(GLES30.glGetUniformLocation(finalProg, "uUseLog"), if (tonemapLogApplied) 1 else 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(finalProg, "uHasBloom"), if (recipe.hasBloom) 1 else 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(finalProg, "uHasLut"), if (lut != null) 1 else 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProg, "uLutSize"), (lut?.size ?: 2).toFloat())
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProg, "uVignetteAngle"), recipe.vignetteAngleRad)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProg, "uGrainStrength"), grainStrength)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProg, "uSeed"), (seed and 0xFFFF).toFloat())
            GLES30.glUniform2f(GLES30.glGetUniformLocation(finalProg, "uFullSize"), width.toFloat(), height.toFloat())
            val stripLoc = GLES30.glGetUniformLocation(finalProg, "uStripRange")

            val readBuf = ByteBuffer.allocateDirect(width * stripHMax * 4).order(ByteOrder.nativeOrder())
            val rowRgba = ByteArray(width * 4)
            val stripArgb = IntArray(width * stripHMax)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

            try {
                var y0 = 0
                while (y0 < height) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedException("GL develop interrupted at strip y=$y0")
                    }
                    val sh = min(stripHMax, height - y0)
                    GLES30.glViewport(0, 0, width, sh)
                    GLES30.glUniform2f(stripLoc, y0.toFloat(), sh.toFloat())
                    drawQuad(finalProg, quadBuf)

                    readBuf.clear()
                    GLES30.glReadPixels(0, 0, width, sh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf)
                    if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                        bitmap.recycle()
                        return null
                    }
                    // Swap R<->B and flip Y from GL bottom-left strip origin into top-down ARGB_8888.
                    for (sy in 0 until sh) {
                        readBuf.position(sy * width * 4)
                        readBuf.get(rowRgba, 0, width * 4)
                        var si = 0
                        var di = (sh - 1 - sy) * width
                        for (x in 0 until width) {
                            val r = rowRgba[si++].toInt() and 0xFF
                            val g = rowRgba[si++].toInt() and 0xFF
                            val b = rowRgba[si++].toInt() and 0xFF
                            si++ // alpha
                            stripArgb[di++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                    bitmap.setPixels(stripArgb, 0, width, 0, y0, width, sh)
                    y0 += sh
                }
                return bitmap
            } catch (t: Throwable) {
                bitmap.recycle()
                throw t
            }
        } catch (ie: InterruptedException) {
            throw ie
        } catch (t: Throwable) {
            Log.w(TAG, "GLES3 pipeline error: ${t.message}")
            return null
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT) {
                if (programs.isNotEmpty()) {
                    programs.forEach { runCatching { GLES30.glDeleteProgram(it) } }
                }
                if (fbos.isNotEmpty()) {
                    val arr = fbos.toIntArray()
                    runCatching { GLES30.glDeleteFramebuffers(arr.size, arr, 0) }
                }
                if (textures.isNotEmpty()) {
                    val arr = textures.toIntArray()
                    runCatching { GLES30.glDeleteTextures(arr.size, arr, 0) }
                }
                runCatching {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
                if (context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
                runCatching { EGL14.eglTerminate(display) }
            }
        }
    }

    private fun createAndUploadR8(
        file: File,
        offset: Long,
        w: Int,
        h: Int,
        size: Int,
        scratchBuf: ByteBuffer,
    ): Int {
        scratchBuf.clear()
        scratchBuf.limit(size)
        FileInputStream(file).channel.use { ch ->
            ch.position(offset)
            while (scratchBuf.hasRemaining()) {
                if (ch.read(scratchBuf) < 0) throw IOException("Unexpected EOF reading I420 plane")
            }
        }
        scratchBuf.flip()
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, w, h, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, scratchBuf)
        return id
    }

    private fun createAndUploadLut3d(lut: CubeLut): Int {
        val bytes = lut.toRgba8Bytes()
        val buf = ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { flip() }
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGBA8,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            buf,
        )
        return id
    }

    private fun createDummyLut3d(): Int = createAndUploadLut3d(CubeLut.identity(2))

    private fun createBlack1x1Texture(): Int {
        val buf = ByteBuffer.allocateDirect(4).put(byteArrayOf(0, 0, 0, 0)).apply { flip() }
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        return id
    }

    private fun createRenderTexture2d(w: Int, h: Int, internalFormat: Int, format: Int, type: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, type, null)
        return id
    }

    private fun createFbo(colorTex: Int): Int? {
        val ids = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        val id = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, id)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, colorTex, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glDeleteFramebuffers(1, ids, 0)
            return null
        }
        return id
    }

    private fun compileShader(type: Int, src: String): Int? {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.w(TAG, "Shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return null
        }
        return shader
    }

    private fun compileProgram(vertSrc: String, fragSrc: String): Int? {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc) ?: return null
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        if (fs == null) {
            GLES30.glDeleteShader(vs)
            return null
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.w(TAG, "Program link failed: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return null
        }
        return prog
    }

    private fun bindTex2d(program: Int, name: String, unit: Int, texId: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, name), unit)
    }

    private fun drawQuad(program: Int, quadBuf: FloatBuffer) {
        val loc = GLES30.glGetAttribLocation(program, "aPos")
        GLES30.glEnableVertexAttribArray(loc)
        GLES30.glVertexAttribPointer(loc, 2, GLES30.GL_FLOAT, false, 0, quadBuf)
        GLES30.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(loc)
    }

    private fun buildGaussianWeights(sigma: Float, maxRadius: Int): Pair<FloatArray, Int> {
        val radius = ceil(sigma * 2.5f).toInt().coerceIn(1, maxRadius)
        val weights = FloatArray(maxRadius + 1)
        val denom = 2.0 * sigma * sigma
        var sum = 1.0
        weights[0] = 1f
        for (i in 1..radius) {
            val w = exp(-(i * i) / denom)
            weights[i] = w.toFloat()
            sum += 2.0 * w
        }
        val inv = (1.0 / sum).toFloat()
        for (i in 0..radius) weights[i] *= inv
        return weights to radius
    }

    private val VERT_SHADER = """
        #version 300 es
        in vec2 aPos;
        out vec2 vUv;
        void main() {
            vUv = aPos * 0.5 + 0.5;
            gl_Position = vec4(aPos, 0.0, 1.0);
        }
    """.trimIndent()

    private val COMMON_COLOR_GLSL = """
        vec3 yuvToRgb(float y, float u, float v) {
            float cb = u - 0.5;
            float cr = v - 0.5;
            return clamp(vec3(
                y + 1.402 * cr,
                y - 0.344136 * cb - 0.714136 * cr,
                y + 1.772 * cb
            ), 0.0, 1.0);
        }
        vec3 srgbToLin(vec3 c) {
            vec3 lo = c / 12.92;
            vec3 hi = pow((c + 0.055) / 1.055, vec3(2.4));
            return mix(lo, hi, step(vec3(0.04045), c));
        }
        vec3 linToSrgb(vec3 c) {
            vec3 x = clamp(c, 0.0, 1.0);
            vec3 lo = x * 12.92;
            vec3 hi = 1.055 * pow(max(x, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055;
            return mix(lo, hi, step(vec3(0.0031308), x));
        }
        vec3 invLog(vec3 y) {
            const float LOG_K = 15.0;
            const float LN_1_PLUS_K = 2.7725887;
            const float FLOOR = 0.004;
            vec3 lifted = (exp(clamp(y, 0.0, 1.0) * LN_1_PLUS_K) - 1.0) / LOG_K;
            return clamp((lifted - FLOOR) / (1.0 - FLOOR), 0.0, 1.0);
        }
    """.trimIndent()

    private val BLOOM_EXTRACT_FRAG = """
        #version 300 es
        precision highp float;
        in vec2 vUv;
        out vec4 fragColor;
        uniform sampler2D uTexY;
        uniform sampler2D uTexU;
        uniform sampler2D uTexV;
        uniform int uUseLog;
        uniform float uThresh;
        uniform vec3 uTint;
        $COMMON_COLOR_GLSL
        void main() {
            float y = texture(uTexY, vUv).r;
            float u = texture(uTexU, vUv).r;
            float v = texture(uTexV, vUv).r;
            vec3 rgb = yuvToRgb(y, u, v);
            vec3 lin = (uUseLog == 1) ? invLog(rgb) : srgbToLin(rgb);
            float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
            float t = clamp((luma - uThresh) / max(0.0001, 1.0 - uThresh), 0.0, 1.0);
            float excess = t * t;
            fragColor = vec4(lin * excess * uTint, 1.0);
        }
    """.trimIndent()

    private val BLOOM_BLUR_FRAG = """
        #version 300 es
        precision highp float;
        in vec2 vUv;
        out vec4 fragColor;
        uniform sampler2D uTex;
        uniform vec2 uDir;
        uniform int uRadius;
        uniform float uWeights[${MAX_GL_BLUR_RADIUS + 1}];
        void main() {
            vec3 acc = texture(uTex, vUv).rgb * uWeights[0];
            for (int i = 1; i <= $MAX_GL_BLUR_RADIUS; i++) {
                if (i > uRadius) break;
                vec2 off = uDir * float(i);
                acc += (texture(uTex, vUv + off).rgb + texture(uTex, vUv - off).rgb) * uWeights[i];
            }
            fragColor = vec4(acc, 1.0);
        }
    """.trimIndent()

    private val FINAL_FRAG = """
        #version 300 es
        precision highp float;
        in vec2 vUv;
        out vec4 fragColor;
        uniform sampler2D uTexY;
        uniform sampler2D uTexU;
        uniform sampler2D uTexV;
        uniform sampler2D uTexBloom;
        uniform mediump sampler3D uTexLut;
        uniform int uUseLog;
        uniform int uHasBloom;
        uniform int uHasLut;
        uniform float uLutSize;
        uniform float uVignetteAngle;
        uniform float uGrainStrength;
        uniform float uSeed;
        uniform vec2 uFullSize;
        uniform vec2 uStripRange;
        $COMMON_COLOR_GLSL
        float hash12(vec2 p) {
            vec3 p3 = fract(vec3(p.xyx + uSeed) * 0.1031);
            p3 += dot(p3, p3.yzx + 33.33);
            return fract((p3.x + p3.y) * p3.z) * 2.0 - 1.0;
        }
        void main() {
            // vUv.y = 0 at GL bottom, 1 at GL top. Map strip top-down into image UV so flipping
            // on readback writes exact top-down rows into Bitmap.
            float stripRowFromTop = (1.0 - vUv.y) * uStripRange.y;
            float fullY = uStripRange.x + stripRowFromTop;
            vec2 uv = vec2(vUv.x, clamp(fullY / uFullSize.y, 0.0, 1.0));
            float y = texture(uTexY, uv).r;
            float u = texture(uTexU, uv).r;
            float v = texture(uTexV, uv).r;
            vec3 rgb = yuvToRgb(y, u, v);
            vec3 lin = (uUseLog == 1) ? invLog(rgb) : srgbToLin(rgb);
            if (uHasBloom == 1) {
                vec3 bloom = texture(uTexBloom, uv).rgb;
                lin = clamp(lin + bloom * (1.0 - lin * 0.7), 0.0, 1.0);
            }
            vec3 srgb = linToSrgb(lin);
            if (uVignetteAngle > 0.0) {
                vec2 nc = uv * 2.0 - 1.0;
                float r = min(1.0, length(nc) / 1.41421356);
                float c = cos(r * uVignetteAngle);
                float c2 = c * c;
                srgb *= (c2 * c2);
            }
            if (uHasLut == 1) {
                float scale = (uLutSize - 1.0) / uLutSize;
                float offset = 0.5 / uLutSize;
                srgb = texture(uTexLut, srgb * scale + offset).rgb;
            }
            if (uGrainStrength > 0.0) {
                float luma = dot(srgb, vec3(0.2126, 0.7152, 0.0722));
                float weight = 0.22 + 3.1 * luma * (1.0 - luma);
                float n = hash12(vec2(vUv.x * uFullSize.x, fullY));
                srgb = clamp(srgb + n * uGrainStrength * weight, 0.0, 1.0);
            }
            fragColor = vec4(clamp(srgb, 0.0, 1.0), 1.0);
        }
    """.trimIndent()
}
