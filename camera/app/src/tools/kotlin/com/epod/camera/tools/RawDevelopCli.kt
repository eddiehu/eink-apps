package com.epod.camera.tools

import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.model.FilmRecipes
import com.epod.camera.model.FilmStock
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.QueuedShotMeta
import com.epod.camera.processing.CpuFilmDevelopEngine
import com.epod.camera.processing.CubeLut
import java.io.Closeable
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json

enum class TonemapLogMode {
    AUTO,
    TRUE,
    FALSE,
    ;

    companion object {
        fun parse(raw: String): TonemapLogMode = when (raw.trim().lowercase(Locale.US)) {
            "auto" -> AUTO
            "true" -> TRUE
            "false" -> FALSE
            else -> throw IllegalArgumentException(
                "Invalid --tonemap-log '$raw' (expected auto, true, or false)",
            )
        }
    }
}

data class RawDevelopConfig(
    val inputDir: File,
    val outputDir: File,
    val lutsDir: File,
    val stocks: List<FilmStock>,
    val grainOverride: GrainLevel?,
    val tonemapLogMode: TonemapLogMode,
)

data class RawDevelopSummary(
    val shotCount: Int,
    val outputFiles: List<File>,
)

internal data class DecodedJpegImage(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
)

private val cliJson = Json { ignoreUnknownKeys = true }

fun main(args: Array<String>) {
    try {
        val summary = runRawDevelopCli(args)
        println(
            "Developed ${summary.shotCount} shot(s) into ${summary.outputFiles.size} file(s).",
        )
    } catch (t: Throwable) {
        var root: Throwable = t
        while (root is InvocationTargetException && root.targetException != null) {
            root = root.targetException
        }
        System.err.println("Error: ${root.message ?: root::class.java.simpleName}")
        exitProcess(1)
    }
}

fun parseRawDevelopArgs(args: Array<String>): RawDevelopConfig {
    var inputPath: String? = null
    var outputPath: String? = null
    var lutsDirPath: String? = null
    var stocksArg: String? = null
    var grainArg: String? = null
    var tonemapArg = "auto"

    var idx = 0
    while (idx < args.size) {
        val flag = args[idx]
        fun nextValue(): String {
            if (idx + 1 >= args.size) {
                throw IllegalArgumentException("Missing value for $flag")
            }
            return args[++idx]
        }
        when (flag) {
            "--input" -> inputPath = nextValue()
            "--output" -> outputPath = nextValue()
            "--luts-dir" -> lutsDirPath = nextValue()
            "--stocks" -> stocksArg = nextValue()
            "--grain" -> grainArg = nextValue()
            "--tonemap-log" -> tonemapArg = nextValue()
            else -> throw IllegalArgumentException("Unknown argument: $flag")
        }
        idx++
    }

    val inputDir = File(
        inputPath?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("--input <dir> is required"),
    )
    val outputDir = File(
        outputPath?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("--output <dir> is required"),
    )
    val lutsDir = resolveLutsDir(lutsDirPath)
    val stocks = parseStocks(stocksArg)
    val grainOverride = grainArg?.let { parseGrain(it) }
    val tonemapLogMode = TonemapLogMode.parse(tonemapArg)

    return RawDevelopConfig(
        inputDir = inputDir,
        outputDir = outputDir,
        lutsDir = lutsDir,
        stocks = stocks,
        grainOverride = grainOverride,
        tonemapLogMode = tonemapLogMode,
    )
}

fun runRawDevelopCli(args: Array<String>): RawDevelopSummary {
    val config = parseRawDevelopArgs(args)
    return developRawDirectory(config)
}

fun developRawDirectory(config: RawDevelopConfig): RawDevelopSummary {
    require(config.inputDir.isDirectory) {
        "Input directory does not exist: ${config.inputDir.absolutePath}"
    }
    if (!config.outputDir.exists() && !config.outputDir.mkdirs()) {
        throw IllegalStateException("Failed to create output directory: ${config.outputDir.absolutePath}")
    }

    val jsonFiles = config.inputDir.listFiles()
        .orEmpty()
        .filter { it.isFile && it.name.endsWith(".json") }
        .sortedBy { it.name }

    val engine = CpuFilmDevelopEngine()
    val lutCache = HashMap<String, CubeLut>()
    val outputs = ArrayList<File>()
    var shotCount = 0

    for (jsonFile in jsonFiles) {
        val stem = jsonFile.name.removeSuffix(".json")
        val i420File = File(config.inputDir, "$stem.i420")
        if (!i420File.isFile) continue

        val meta = cliJson.decodeFromString<QueuedShotMeta>(jsonFile.readText())
        require(meta.width > 0 && meta.height > 0 && meta.width % 2 == 0 && meta.height % 2 == 0) {
            "I420 dimensions must be positive even integers for ${jsonFile.name}: ${meta.width}x${meta.height}"
        }
        val expectedBytes = CaptureQueueStore.expectedI420Bytes(meta.width, meta.height)
        require(i420File.length() >= expectedBytes) {
            "I420 payload too small for ${i420File.name}: ${i420File.length()} < $expectedBytes"
        }

        val tonemapLog = when (config.tonemapLogMode) {
            TonemapLogMode.AUTO -> meta.tonemapLogApplied
            TonemapLogMode.TRUE -> true
            TonemapLogMode.FALSE -> false
        }
        val grainLevel = config.grainOverride ?: meta.parsedGrainLevel
        val seed = meta.id.hashCode() xor meta.timestampMs.toInt()
        val sheetTiles = ArrayList<AwtImageBridge.SheetTile>(config.stocks.size)

        for (stock in config.stocks) {
            val recipe = FilmRecipes.forStock(stock)
            val lut = recipe.lutAssetPath?.let { relPath ->
                lutCache.getOrPut(relPath) {
                    val lutFile = File(config.lutsDir, relPath)
                    require(lutFile.isFile) {
                        "Missing LUT file: ${lutFile.absolutePath}"
                    }
                    lutFile.inputStream().use { CubeLut.parse(it) }
                }
            }

            val rawArgb = IntArray(meta.width * meta.height)
            engine.developFileTiled(
                i420File = i420File,
                width = meta.width,
                height = meta.height,
                recipe = recipe,
                lut = lut,
                grainLevel = grainLevel,
                tonemapLogApplied = tonemapLog,
                iso = meta.iso,
                seed = seed,
            ) { x0, y0, tw, th, tileArgb ->
                for (row in 0 until th) {
                    System.arraycopy(tileArgb, row * tw, rawArgb, (y0 + row) * meta.width + x0, tw)
                }
            }

            val (uprightPixels, uprightW, uprightH) = rotateArgbPixels(
                pixels = rawArgb,
                width = meta.width,
                height = meta.height,
                rotationDeg = meta.rotationDeg,
            )
            val image = AwtImageBridge.createRgbImage(uprightW, uprightH, uprightPixels)
            val outJpeg = File(config.outputDir, "${stem}_${stock.id}.jpg")
            AwtImageBridge.writeJpeg94(image, outJpeg)
            outputs.add(outJpeg)
            sheetTiles.add(AwtImageBridge.SheetTile(stock.displayName, uprightW, uprightH, image))
        }

        if (sheetTiles.isNotEmpty()) {
            val sheetImage = AwtImageBridge.buildContactSheet(sheetTiles)
            val sheetFile = File(config.outputDir, "${stem}_sheet.jpg")
            AwtImageBridge.writeJpeg94(sheetImage, sheetFile)
            outputs.add(sheetFile)
        }
        shotCount++
    }

    return RawDevelopSummary(shotCount = shotCount, outputFiles = outputs)
}

internal fun rotateArgbPixels(
    pixels: IntArray,
    width: Int,
    height: Int,
    rotationDeg: Int,
): Triple<IntArray, Int, Int> {
    val norm = ((rotationDeg % 360) + 360) % 360
    return when (norm) {
        0 -> Triple(pixels, width, height)
        90 -> {
            val outW = height
            val outH = width
            val out = IntArray(outW * outH)
            for (sy in 0 until height) {
                val dx = height - 1 - sy
                val rowOff = sy * width
                for (sx in 0 until width) {
                    out[sx * outW + dx] = pixels[rowOff + sx]
                }
            }
            Triple(out, outW, outH)
        }
        180 -> {
            val out = IntArray(width * height)
            for (sy in 0 until height) {
                val dy = height - 1 - sy
                val srcRow = sy * width
                val dstRow = dy * width
                for (sx in 0 until width) {
                    out[dstRow + (width - 1 - sx)] = pixels[srcRow + sx]
                }
            }
            Triple(out, width, height)
        }
        270 -> {
            val outW = height
            val outH = width
            val out = IntArray(outW * outH)
            for (sy in 0 until height) {
                val srcRow = sy * width
                for (sx in 0 until width) {
                    val dy = width - 1 - sx
                    out[dy * outW + sy] = pixels[srcRow + sx]
                }
            }
            Triple(out, outW, outH)
        }
        else -> Triple(pixels, width, height)
    }
}

/**
 * Pure-JVM `java.awt.image.BufferedImage` + `javax.imageio.ImageIO` bridge invoked reflectively so
 * this test-only CLI compiles cleanly under AGP's `android.jar` bootclasspath without putting AWT
 * stubs on the Android classpath or shipping any AWT references in the APK.
 */
internal object AwtImageBridge {
    data class SheetTile(
        val label: String,
        val width: Int,
        val height: Int,
        val bufferedImage: Any,
    )

    private const val TYPE_INT_RGB = 1
    private const val FONT_BOLD = 1
    private const val MODE_EXPLICIT = 2

    private val bufferedImageClass by lazy { Class.forName("java.awt.image.BufferedImage") }
    private val renderedImageClass by lazy { Class.forName("java.awt.image.RenderedImage") }
    private val imageClass by lazy { Class.forName("java.awt.Image") }
    private val imageObserverClass by lazy { Class.forName("java.awt.image.ImageObserver") }
    private val graphicsClass by lazy { Class.forName("java.awt.Graphics") }
    private val graphics2DClass by lazy { Class.forName("java.awt.Graphics2D") }
    private val renderingHintsClass by lazy { Class.forName("java.awt.RenderingHints") }
    private val renderingKeyClass by lazy { Class.forName("java.awt.RenderingHints\$Key") }
    private val colorClass by lazy { Class.forName("java.awt.Color") }
    private val fontClass by lazy { Class.forName("java.awt.Font") }
    private val fontMetricsClass by lazy { Class.forName("java.awt.FontMetrics") }
    private val imageIoClass by lazy { Class.forName("javax.imageio.ImageIO") }
    private val imageWriterClass by lazy { Class.forName("javax.imageio.ImageWriter") }
    private val imageWriteParamClass by lazy { Class.forName("javax.imageio.ImageWriteParam") }
    private val iioImageClass by lazy { Class.forName("javax.imageio.IIOImage") }
    private val iioMetadataClass by lazy { Class.forName("javax.imageio.metadata.IIOMetadata") }
    private val fileImageOutputStreamClass by lazy { Class.forName("javax.imageio.stream.FileImageOutputStream") }
    private val imageOutputStreamClass by lazy { Class.forName("javax.imageio.stream.ImageOutputStream") }

    private val biCtor by lazy {
        bufferedImageClass.getConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }
    private val biSetRgb by lazy {
        bufferedImageClass.getMethod(
            "setRGB",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            IntArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }
    private val biGetRgbRegion by lazy {
        bufferedImageClass.getMethod(
            "getRGB",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            IntArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }
    private val biWidth by lazy { bufferedImageClass.getMethod("getWidth") }
    private val biHeight by lazy { bufferedImageClass.getMethod("getHeight") }
    private val biCreateGraphics by lazy { bufferedImageClass.getMethod("createGraphics") }

    fun createRgbImage(width: Int, height: Int, rgbPixels: IntArray): Any {
        val img = biCtor.newInstance(width, height, TYPE_INT_RGB)
        biSetRgb.invoke(img, 0, 0, width, height, rgbPixels, 0, width)
        return img
    }

    fun readJpeg(file: File): DecodedJpegImage {
        val readMethod = imageIoClass.getMethod("read", File::class.java)
        val img = readMethod.invoke(null, file)
            ?: throw IllegalStateException("Failed to decode image: ${file.absolutePath}")
        val w = biWidth.invoke(img) as Int
        val h = biHeight.invoke(img) as Int
        val pixels = IntArray(w * h)
        biGetRgbRegion.invoke(img, 0, 0, w, h, pixels, 0, w)
        return DecodedJpegImage(width = w, height = h, pixels = pixels)
    }

    fun buildContactSheet(tiles: List<SheetTile>): Any {
        val targetTileHeight = 600
        val bannerHeight = 36
        val gapPx = 4
        val scaledDims = tiles.map { tile ->
            val tileW = max(1, (tile.width.toDouble() * targetTileHeight / max(1, tile.height)).roundToInt())
            tileW to targetTileHeight
        }
        val totalWidth = max(1, scaledDims.sumOf { it.first } + gapPx * max(0, tiles.size - 1))
        val totalHeight = targetTileHeight + bannerHeight

        val sheet = biCtor.newInstance(totalWidth, totalHeight, TYPE_INT_RGB)
        val g = biCreateGraphics.invoke(sheet)

        val setRenderingHint = graphics2DClass.getMethod("setRenderingHint", renderingKeyClass, Any::class.java)
        val setColor = graphicsClass.getMethod("setColor", colorClass)
        val fillRect = graphicsClass.getMethod(
            "fillRect",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val setFont = graphicsClass.getMethod("setFont", fontClass)
        val getFontMetrics = graphicsClass.getMethod("getFontMetrics")
        val fmStringWidth = fontMetricsClass.getMethod("stringWidth", String::class.java)
        val fmHeight = fontMetricsClass.getMethod("getHeight")
        val fmAscent = fontMetricsClass.getMethod("getAscent")
        val drawString = graphics2DClass.getMethod(
            "drawString",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val drawImage = graphicsClass.getMethod(
            "drawImage",
            imageClass,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            imageObserverClass,
        )
        val dispose = graphicsClass.getMethod("dispose")

        val colorCtor = colorClass.getConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val black = colorCtor.newInstance(0, 0, 0)
        val bannerBg = colorCtor.newInstance(0x16, 0x16, 0x16)
        val white = colorCtor.newInstance(255, 255, 255)
        val font = fontClass.getConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).newInstance("SansSerif", FONT_BOLD, 16)

        try {
            setRenderingHint.invoke(
                g,
                renderingHintsClass.getField("KEY_INTERPOLATION").get(null),
                renderingHintsClass.getField("VALUE_INTERPOLATION_BILINEAR").get(null),
            )
            setRenderingHint.invoke(
                g,
                renderingHintsClass.getField("KEY_TEXT_ANTIALIASING").get(null),
                renderingHintsClass.getField("VALUE_TEXT_ANTIALIAS_ON").get(null),
            )
            setColor.invoke(g, black)
            fillRect.invoke(g, 0, 0, totalWidth, totalHeight)
            setFont.invoke(g, font)
            val fm = getFontMetrics.invoke(g)
            val lineHeight = fmHeight.invoke(fm) as Int
            val ascent = fmAscent.invoke(fm) as Int

            var x = 0
            for (i in tiles.indices) {
                val tile = tiles[i]
                val (tileW, tileH) = scaledDims[i]
                setColor.invoke(g, bannerBg)
                fillRect.invoke(g, x, 0, tileW, bannerHeight)
                setColor.invoke(g, white)
                val labelW = fmStringWidth.invoke(fm, tile.label) as Int
                val textX = x + max(8, (tileW - labelW) / 2)
                val textY = ((bannerHeight - lineHeight) / 2) + ascent
                drawString.invoke(g, tile.label, textX, textY)
                drawImage.invoke(g, tile.bufferedImage, x, bannerHeight, tileW, tileH, null)
                x += tileW + gapPx
            }
        } finally {
            dispose.invoke(g)
        }
        return sheet
    }

    fun writeJpeg94(image: Any, dest: File) {
        val parent = dest.parentFile ?: File(".")
        parent.mkdirs()
        val tempFile = File.createTempFile(".${dest.name}.", ".tmp", parent)
        val getWriters = imageIoClass.getMethod("getImageWritersByFormatName", String::class.java)
        val writers = getWriters.invoke(null, "jpeg") as Iterator<*>
        check(writers.hasNext()) { "No JPEG ImageWriter available" }
        val writer = writers.next()!!
        val disposeWriter = imageWriterClass.getMethod("dispose")
        try {
            val param = imageWriterClass.getMethod("getDefaultWriteParam").invoke(writer)
            val canCompress = imageWriteParamClass.getMethod("canWriteCompressed").invoke(param) as Boolean
            if (canCompress) {
                imageWriteParamClass.getMethod("setCompressionMode", Int::class.javaPrimitiveType)
                    .invoke(param, MODE_EXPLICIT)
                imageWriteParamClass.getMethod("setCompressionQuality", Float::class.javaPrimitiveType)
                    .invoke(param, 0.94f)
            }
            val stream = fileImageOutputStreamClass.getConstructor(File::class.java).newInstance(tempFile)
            (stream as Closeable).use {
                imageWriterClass.getMethod("setOutput", Any::class.java).invoke(writer, stream)
                val iioImage = iioImageClass.getConstructor(
                    renderedImageClass,
                    java.util.List::class.java,
                    iioMetadataClass,
                ).newInstance(image, null, null)
                imageWriterClass.getMethod(
                    "write",
                    iioMetadataClass,
                    iioImageClass,
                    imageWriteParamClass,
                ).invoke(writer, null, iioImage, param)
                imageOutputStreamClass.getMethod("flush").invoke(stream)
            }
            try {
                Files.move(
                    tempFile.toPath(),
                    dest.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempFile.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            if (t is InvocationTargetException && t.targetException != null) {
                throw t.targetException
            }
            throw t
        } finally {
            disposeWriter.invoke(writer)
        }
    }
}

private fun parseStocks(raw: String?): List<FilmStock> {
    if (raw.isNullOrBlank()) return FilmStock.entries
    val byId = FilmStock.entries.associateBy { it.id }
    val tokens = raw.split(',').map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
    require(tokens.isNotEmpty()) { "--stocks must not be empty" }
    return tokens.map { token ->
        byId[token] ?: throw IllegalArgumentException(
            "Unknown stock '$token' (valid: ${FilmStock.entries.joinToString(",") { it.id }})",
        )
    }
}

private fun parseGrain(raw: String): GrainLevel {
    val key = raw.trim().lowercase(Locale.US)
    return GrainLevel.entries.firstOrNull { it.storageKey == key }
        ?: throw IllegalArgumentException(
            "Unknown --grain '$raw' (valid: ${GrainLevel.entries.joinToString(",") { it.storageKey }})",
        )
}

private fun resolveLutsDir(explicitPath: String?): File {
    if (!explicitPath.isNullOrBlank()) {
        val dir = File(explicitPath)
        require(dir.isDirectory) { "LUTs directory not found: ${dir.absolutePath}" }
        return dir
    }
    val candidates = listOf(
        File("src/main/assets"),
        File("app/src/main/assets"),
        File("camera/app/src/main/assets"),
    )
    return candidates.firstOrNull { File(it, "luts").isDirectory }
        ?: File("src/main/assets")
}
