package com.epod.eink.ui.font

import com.epod.eink.storage.SafeKey
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class SniffedFontFile(
    val file: File,
    val familyName: String,
    val subfamilyName: String,
    val category: EInkFontCategory,
    val usWeightClass: Int,
    val isItalic: Boolean,
    val isVariableWght: Boolean,
    val wghtMin: Float?,
    val wghtMax: Float?,
    val isVariableWdth: Boolean = false,
    val wdthMin: Float? = null,
    val wdthDefault: Float? = null,
    val wdthMax: Float? = null,
)

object OpenTypeTableSniffer {
    private const val SFNT_TTF = 0x00010000
    private const val SFNT_TRUE = 0x74727565 // "true"
    private const val SFNT_OTTO = 0x4F54544F // "OTTO"

    private const val MAX_TABLES = 256
    private const val MAX_NAME_TABLE_BYTES = 256 * 1024
    private const val MAX_NAME_STRING_CHARS = 128
    private const val MAX_NAME_DECODE_BYTES = 1024
    private const val MAX_OS2_TABLE_BYTES = 256
    private const val MAX_POST_TABLE_BYTES = 64
    private const val MAX_HEAD_TABLE_BYTES = 64
    private const val MAX_FVAR_TABLE_BYTES = 16 * 1024

    private val WHITESPACE_REGEX = Regex("\\s+")

    internal fun isSupportedSfntHeader(header: ByteArray): Boolean {
        if (header.size < 12) return false
        val sfntVersion = readInt32(header, 0)
        if (sfntVersion != SFNT_TTF &&
            sfntVersion != SFNT_TRUE &&
            sfntVersion != SFNT_OTTO
        ) {
            return false
        }
        val numTables = readUInt16(header, 4)
        return numTables in 1..MAX_TABLES
    }

    private val MONO_TOKENS = setOf("mono", "monospace", "code", "console", "typewriter", "courier")
    private val SANS_TOKENS = setOf("sans", "grotesk", "grotesque", "gothic", "ui")
    private val SERIF_TOKENS = setOf(
        "serif",
        "slab",
        "roman",
        "antiqua",
        "book",
        "bookerly",
        "garamond",
        "caslon",
        "charter",
    )
    private val STRIP_STYLE_TOKENS = setOf(
        "regular",
        "reg",
        "normal",
        "roman",
        "medium",
        "med",
        "semibold",
        "semi-bold",
        "demibold",
        "demi-bold",
        "bold",
        "extrabold",
        "extra-bold",
        "ultrabold",
        "ultra-bold",
        "black",
        "heavy",
        "light",
        "extralight",
        "extra-light",
        "ultralight",
        "ultra-light",
        "thin",
        "hairline",
        "italic",
        "ital",
        "oblique",
        "bolditalic",
        "boldoblique",
        "vf",
        "variable",
    )

    private interface BinarySource {
        val length: Long
        fun readRange(offset: Long, size: Int): ByteArray?
    }

    private class ByteArraySource(private val data: ByteArray) : BinarySource {
        override val length: Long get() = data.size.toLong()

        override fun readRange(offset: Long, size: Int): ByteArray? {
            if (offset < 0L || size < 0 || offset + size > data.size.toLong()) return null
            val start = offset.toInt()
            return data.copyOfRange(start, start + size)
        }
    }

    private class RandomAccessSource(private val raf: RandomAccessFile, override val length: Long) : BinarySource {
        override fun readRange(offset: Long, size: Int): ByteArray? {
            if (offset < 0L || size < 0 || offset + size > length) return null
            val out = ByteArray(size)
            raf.seek(offset)
            raf.readFully(out)
            return out
        }
    }

    private data class TableEntry(val offset: Long, val length: Long)

    fun sniff(file: File, fallbackFileName: String = file.name): SniffedFontFile? {
        if (!file.isFile) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                sniffSource(RandomAccessSource(raf, fileLen), file, fallbackFileName)
            }
        }.getOrNull()
    }

    fun sniffBytes(
        bytes: ByteArray,
        file: File = File("font.ttf"),
        fallbackFileName: String = file.name,
    ): SniffedFontFile? = runCatching {
        sniffSource(ByteArraySource(bytes), file, fallbackFileName)
    }.getOrNull()

    private fun sniffSource(
        source: BinarySource,
        file: File,
        fallbackFileName: String,
    ): SniffedFontFile? {
        val totalLen = source.length
        if (totalLen < 12L) return null
        val header = source.readRange(0L, 12) ?: return null
        if (!isSupportedSfntHeader(header)) return null
        val numTables = readUInt16(header, 4)

        val dirBytesLen = numTables * 16
        if (12L + dirBytesLen > totalLen) return null
        val dirBytes = source.readRange(12L, dirBytesLen) ?: return null

        val wantedTags = setOf("name", "OS/2", "post", "head", "fvar")
        val tables = HashMap<String, TableEntry>(5)
        for (i in 0 until numTables) {
            val pos = i * 16
            val tag = String(dirBytes, pos, 4, StandardCharsets.ISO_8859_1)
            if (tag !in wantedTags) continue
            val tableOffset = readUInt32(dirBytes, pos + 8)
            val tableLength = readUInt32(dirBytes, pos + 12)
            if (tableOffset < 12L || tableLength <= 0L || tableOffset + tableLength > totalLen) {
                return null
            }
            tables[tag] = TableEntry(tableOffset, tableLength)
        }

        val nameBytes = tables["name"]?.let {
            source.readRange(it.offset, minOf(it.length, MAX_NAME_TABLE_BYTES.toLong()).toInt())
        }
        val os2Bytes = tables["OS/2"]?.let {
            source.readRange(it.offset, minOf(it.length, MAX_OS2_TABLE_BYTES.toLong()).toInt())
        }
        val postBytes = tables["post"]?.let {
            source.readRange(it.offset, minOf(it.length, MAX_POST_TABLE_BYTES.toLong()).toInt())
        }
        val headBytes = tables["head"]?.let {
            source.readRange(it.offset, minOf(it.length, MAX_HEAD_TABLE_BYTES.toLong()).toInt())
        }
        val fvarBytes = tables["fvar"]?.let {
            source.readRange(it.offset, minOf(it.length, MAX_FVAR_TABLE_BYTES.toLong()).toInt())
        }

        val parsedNames = parseNameTable(nameBytes)
        val subfamily = (
            parsedNames.subfamily17
                ?.takeIf { it.isNotBlank() }
                ?: parsedNames.subfamily2?.takeIf { it.isNotBlank() }
                ?: "Regular"
            ).take(MAX_NAME_STRING_CHARS).trim().ifEmpty { "Regular" }

        val familyName = resolveCleanFamilyName(
            typographic16 = parsedNames.family16,
            legacy1 = parsedNames.family1,
            subfamily = subfamily,
            fallbackFileName = fallbackFileName,
        )

        val usWeightClass = if (os2Bytes != null && os2Bytes.size >= 6) {
            readUInt16(os2Bytes, 4).takeIf { it in 1..1000 } ?: 400
        } else {
            inferWeightFromSubfamily(subfamily)
        }
        val sFamilyClass = if (os2Bytes != null && os2Bytes.size >= 32) {
            readInt16(os2Bytes, 30)
        } else {
            0
        }
        val panose = if (os2Bytes != null && os2Bytes.size >= 42) {
            IntArray(10) { idx -> os2Bytes[32 + idx].toInt() and 0xFF }
        } else {
            null
        }
        val fsSelection = if (os2Bytes != null && os2Bytes.size >= 64) {
            readUInt16(os2Bytes, 62)
        } else {
            0
        }
        val isFixedPitch = if (postBytes != null && postBytes.size >= 16) {
            readUInt32(postBytes, 12) != 0L
        } else {
            false
        }
        val macStyle = if (headBytes != null && headBytes.size >= 46) {
            readUInt16(headBytes, 44)
        } else {
            0
        }

        val subLower = subfamily.lowercase(Locale.ROOT)
        val isItalic = (fsSelection and 0x01) != 0 ||
            (fsSelection and 0x0200) != 0 ||
            (macStyle and 0x02) != 0 ||
            subLower.contains("italic") ||
            subLower.contains("oblique")

        val fvarAxes = parseFvarAxes(fvarBytes)
        val wghtBounds = fvarAxes.wght
        val isVariableWght = wghtBounds != null && wghtBounds.max > wghtBounds.min
        val wdthBounds = fvarAxes.wdth
        val isVariableWdth = wdthBounds != null && wdthBounds.min > 0f && wdthBounds.max > wdthBounds.min

        val category = classifyCategory(
            familyName = familyName,
            isFixedPitch = isFixedPitch,
            sFamilyClass = sFamilyClass,
            panose = panose,
        )

        return SniffedFontFile(
            file = file,
            familyName = familyName,
            subfamilyName = subfamily,
            category = category,
            usWeightClass = usWeightClass,
            isItalic = isItalic,
            isVariableWght = isVariableWght,
            wghtMin = wghtBounds?.min,
            wghtMax = wghtBounds?.max,
            isVariableWdth = isVariableWdth,
            wdthMin = wdthBounds?.min,
            wdthDefault = wdthBounds?.default,
            wdthMax = wdthBounds?.max,
        )
    }

    internal fun classifyCategory(
        familyName: String,
        isFixedPitch: Boolean,
        sFamilyClass: Int,
        panose: IntArray?,
    ): EInkFontCategory {
        val tokens = tokenizeNameWords(familyName)
        val bFamilyType = panose?.getOrNull(0) ?: -1
        val bSerifStyle = panose?.getOrNull(1) ?: -1
        val bProportion = panose?.getOrNull(3) ?: -1

        // 1. Monospace signals
        if (isFixedPitch ||
            ((bFamilyType == 2 || bFamilyType == 0) && bProportion == 9) ||
            tokens.any { it in MONO_TOKENS }
        ) {
            return EInkFontCategory.MONO
        }

        // 2. OS/2 sFamilyClass high byte
        val classHigh = (sFamilyClass ushr 8) and 0xFF
        if (classHigh in setOf(1, 2, 3, 4, 5, 7)) {
            return EInkFontCategory.SERIF
        }
        if (classHigh == 8) {
            return EInkFontCategory.SANS
        }

        // 3. OS/2 PANOSE Latin Text serif style
        if (bFamilyType == 2 || bFamilyType == 0) {
            if (bSerifStyle in 11..13) {
                return EInkFontCategory.SANS
            }
            if (bSerifStyle in 2..10 || bSerifStyle in 14..15) {
                return EInkFontCategory.SERIF
            }
        }

        // 4. Name word-token fallback
        if (tokens.any { it in SANS_TOKENS }) {
            return EInkFontCategory.SANS
        }
        if (tokens.any { it in SERIF_TOKENS }) {
            return EInkFontCategory.SERIF
        }
        return EInkFontCategory.SERIF
    }

    fun groupFontFilesIntoFamilies(parsedFiles: List<SniffedFontFile>): List<EInkFontFamily> {
        if (parsedFiles.isEmpty()) return emptyList()

        val grouped = LinkedHashMap<String, MutableList<SniffedFontFile>>()
        for (item in parsedFiles) {
            val normalizedKey = normalizeFamilyName(item.familyName).lowercase(Locale.ROOT)
            grouped.getOrPut(normalizedKey) { ArrayList(4) }.add(item)
        }

        val families = ArrayList<EInkFontFamily>(grouped.size)
        for ((normalizedKey, files) in grouped) {
            val displayName = files
                .map { normalizeFamilyName(it.familyName) }
                .minWithOrNull(compareBy<String> { it.length }.thenBy { it })
                ?: "Custom Font"

            val id = "user_${SafeKey.toSafeFileStem(normalizedKey)}"
            val category = resolveGroupCategory(files)

            val uprights = files.filterNot { it.isItalic }
            val italics = files.filter { it.isItalic }

            val regularCandidate = pickRegularUpright(uprights) ?: files.first()
            val boldCandidate = pickBoldCandidate(uprights, exclude = regularCandidate)
            val mediumCandidate = pickMediumCandidate(uprights, regular = regularCandidate)
            val semiBoldCandidate = pickSemiBoldCandidate(uprights, regular = regularCandidate, bold = boldCandidate)

            val italicCandidate = pickRegularItalic(italics)
            val boldItalicCandidate = pickBoldCandidate(italics, exclude = italicCandidate)
            val mediumItalicCandidate = pickMediumCandidate(italics, regular = italicCandidate)
            val semiBoldItalicCandidate = pickSemiBoldCandidate(italics, regular = italicCandidate, bold = boldItalicCandidate)

            val isVariableUpright = regularCandidate.isVariableWght
            val isVariableItalic = italicCandidate?.isVariableWght == true

            val uprightMinW = regularCandidate.wghtMin?.roundToInt()?.coerceIn(100, 900) ?: 400
            val uprightMaxW = regularCandidate.wghtMax?.roundToInt()?.coerceIn(uprightMinW, 1000) ?: 700
            val italicMinW = italicCandidate?.wghtMin?.roundToInt()?.coerceIn(100, 900) ?: 400
            val italicMaxW = italicCandidate?.wghtMax?.roundToInt()?.coerceIn(italicMinW, 1000) ?: 700

            val uprightWidthRange = resolveWidthRange(regularCandidate)
            val italicWidthRange = italicCandidate?.let(::resolveWidthRange)
            val isVariableWdthUpright = uprightWidthRange != null
            val isVariableWdthItalic = italicWidthRange != null
            val familyWidthRange = resolveFamilyWidthRange(uprightWidthRange, italicWidthRange)

            val supportsMedium = files.any { f ->
                val staticMedium = !f.isVariableWght && f.usWeightClass in 450..560
                val variableMedium = f.isVariableWght &&
                    (f.wghtMin ?: 1000f) <= 450f &&
                    (f.wghtMax ?: 0f) >= 550f
                staticMedium || variableMedium
            }
            val supportsSemiBold = files.any { f ->
                val staticSemiBold = !f.isVariableWght && f.usWeightClass in 570..640
                val variableSemiBold = f.isVariableWght &&
                    (f.wghtMin ?: 1000f) <= 550f &&
                    (f.wghtMax ?: 0f) >= 600f
                staticSemiBold || variableSemiBold
            }

            val fileStamp = computeCustomFilesStamp(
                regularCandidate.file,
                italicCandidate?.file,
                mediumCandidate?.file,
                mediumItalicCandidate?.file,
                semiBoldCandidate?.file,
                semiBoldItalicCandidate?.file,
                boldCandidate?.file,
                boldItalicCandidate?.file,
            )

            val source = EInkFontSource.CustomFiles(
                regularFile = regularCandidate.file,
                italicFile = italicCandidate?.file,
                mediumFile = mediumCandidate?.file,
                mediumItalicFile = mediumItalicCandidate?.file,
                boldFile = boldCandidate?.file,
                boldItalicFile = boldItalicCandidate?.file,
                isVariableUpright = isVariableUpright,
                isVariableItalic = isVariableItalic,
                uprightMinWeight = uprightMinW,
                uprightMaxWeight = uprightMaxW,
                italicMinWeight = italicMinW,
                italicMaxWeight = italicMaxW,
                supportsMedium = supportsMedium,
                fileStamp = fileStamp,
                semiBoldFile = semiBoldCandidate?.file,
                semiBoldItalicFile = semiBoldItalicCandidate?.file,
                supportsSemiBold = supportsSemiBold,
                uprightWidthRange = uprightWidthRange,
                italicWidthRange = italicWidthRange,
                isVariableWdthUpright = isVariableWdthUpright,
                isVariableWdthItalic = isVariableWdthItalic,
            )

            families += EInkFontFamily(
                id = id,
                displayName = displayName,
                category = category,
                isUserFont = true,
                supportsMedium = supportsMedium,
                source = source,
                supportsSemiBold = supportsSemiBold,
                widthRange = familyWidthRange,
            )
        }

        return families.sortedWith(
            compareBy<EInkFontFamily> { it.displayName.lowercase(Locale.ROOT) }.thenBy { it.id },
        )
    }

    private fun resolveGroupCategory(files: List<SniffedFontFile>): EInkFontCategory {
        if (files.size == 1) return files[0].category
        val counts = files.groupingBy { it.category }.eachCount()
        val maxCount = counts.values.maxOrNull() ?: 1
        val topCategories = counts.filterValues { it == maxCount }.keys
        if (topCategories.size == 1) return topCategories.first()
        val regularUpright = files.firstOrNull { !it.isItalic && it.usWeightClass in 350..450 }
        if (regularUpright != null && regularUpright.category in topCategories) {
            return regularUpright.category
        }
        return EInkFontCategory.entries.first { it in topCategories }
    }

    private fun resolveWidthRange(file: SniffedFontFile): EInkFontWidthRange? {
        if (!file.isVariableWdth) return null
        val min = file.wdthMin ?: return null
        val max = file.wdthMax ?: return null
        val def = file.wdthDefault ?: EInkFontWidth.DEFAULT_PERCENT.toFloat()
        return EInkFontWidthRange.fromAxisBounds(minAxis = min, maxAxis = max, defaultAxis = def)
    }

    private fun resolveFamilyWidthRange(
        upright: EInkFontWidthRange?,
        italic: EInkFontWidthRange?,
    ): EInkFontWidthRange? {
        if (upright == null) return italic
        if (italic == null) return upright
        val min = maxOf(upright.minPercent, italic.minPercent)
        val max = minOf(upright.maxPercent, italic.maxPercent)
        return if (max > min) {
            EInkFontWidthRange(
                minPercent = min,
                maxPercent = max,
                defaultPercent = upright.defaultPercent.coerceIn(min, max),
            )
        } else {
            upright
        }
    }

    private fun pickRegularUpright(uprights: List<SniffedFontFile>): SniffedFontFile? =
        pickRegularCandidate(uprights)

    private fun pickRegularItalic(italics: List<SniffedFontFile>): SniffedFontFile? =
        pickRegularCandidate(italics)

    private fun pickRegularCandidate(candidates: List<SniffedFontFile>): SniffedFontFile? {
        if (candidates.isEmpty()) return null
        val variableWght = candidates.filter {
            it.isVariableWght && (it.wghtMin ?: 1000f) <= 400f && (it.wghtMax ?: 0f) >= 400f
        }
        if (variableWght.isNotEmpty()) {
            return variableWght.minWithOrNull(
                compareBy<SniffedFontFile> { !it.isVariableWdth }
                    .thenBy { it.file.name },
            )
        }
        return candidates.minWithOrNull(
            compareBy<SniffedFontFile> { it.usWeightClass >= 570 }
                .thenBy { abs(it.usWeightClass - 400) }
                .thenBy { !it.isVariableWdth }
                .thenBy { it.file.name },
        )
    }

    private fun pickMediumCandidate(
        candidates: List<SniffedFontFile>,
        regular: SniffedFontFile?,
    ): SniffedFontFile? = candidates
        .filter { !it.isVariableWght && it.usWeightClass in 450..560 && it != regular }
        .minWithOrNull(compareBy<SniffedFontFile> { abs(it.usWeightClass - 500) }.thenBy { it.file.name })
        ?: candidates.firstOrNull { !it.isVariableWght && it.usWeightClass in 450..560 }

    private fun pickSemiBoldCandidate(
        candidates: List<SniffedFontFile>,
        regular: SniffedFontFile?,
        bold: SniffedFontFile?,
    ): SniffedFontFile? = candidates
        .filter {
            !it.isVariableWght &&
                it.usWeightClass in 570..640 &&
                it != regular &&
                (bold == null || bold.usWeightClass >= 650 || it == bold)
        }
        .minWithOrNull(compareBy<SniffedFontFile> { abs(it.usWeightClass - 600) }.thenBy { it.file.name })
        ?: candidates.firstOrNull {
            !it.isVariableWght &&
                it.usWeightClass in 570..640 &&
                (bold == null || bold.usWeightClass >= 650 || it == bold)
        }

    private fun pickBoldCandidate(
        candidates: List<SniffedFontFile>,
        exclude: SniffedFontFile?,
    ): SniffedFontFile? = candidates
        .filter { it != exclude && !it.isVariableWght && it.usWeightClass >= 600 }
        .minWithOrNull(
            compareBy<SniffedFontFile> { it.usWeightClass < 650 }
                .thenBy { abs(it.usWeightClass - 700) }
                .thenBy { it.file.name },
        )

    private data class ParsedNameRecords(
        val family1: String? = null,
        val subfamily2: String? = null,
        val family16: String? = null,
        val subfamily17: String? = null,
    )

    private fun parseNameTable(nameBytes: ByteArray?): ParsedNameRecords {
        if (nameBytes == null || nameBytes.size < 6) return ParsedNameRecords()
        val count = readUInt16(nameBytes, 2)
        val stringOffset = readUInt16(nameBytes, 4)
        if (stringOffset >= nameBytes.size || 6 + count * 12 > nameBytes.size) {
            return ParsedNameRecords()
        }

        val bestScore = IntArray(4) { -1 }
        val bestValues = arrayOfNulls<String>(4)

        for (i in 0 until count) {
            val rec = 6 + i * 12
            val platformId = readUInt16(nameBytes, rec)
            val encodingId = readUInt16(nameBytes, rec + 2)
            val languageId = readUInt16(nameBytes, rec + 4)
            val nameId = readUInt16(nameBytes, rec + 6)
            val len = readUInt16(nameBytes, rec + 8)
            val off = readUInt16(nameBytes, rec + 10)

            val slot = when (nameId) {
                1 -> 0
                2 -> 1
                16 -> 2
                17 -> 3
                else -> continue
            }
            if (len <= 0 || stringOffset + off + len > nameBytes.size) continue

            val priority = when {
                platformId == 3 && (encodingId == 1 || encodingId == 10) && languageId == 0x0409 -> 4
                platformId == 3 && (encodingId == 1 || encodingId == 10) -> 3
                platformId == 0 -> 2
                platformId == 1 && encodingId == 0 -> 1
                else -> 0
            }
            if (priority <= bestScore[slot]) continue

            val isUtf16Be = platformId == 3 || platformId == 0
            val charset = if (isUtf16Be) StandardCharsets.UTF_16BE else StandardCharsets.ISO_8859_1
            val safeByteLen = if (len > MAX_NAME_DECODE_BYTES) {
                if (isUtf16Be) MAX_NAME_DECODE_BYTES and 0x7FFE else MAX_NAME_DECODE_BYTES
            } else {
                len
            }
            val decoded = String(nameBytes, stringOffset + off, safeByteLen, charset)
                .replace("\u0000", "")
                .trim()
                .take(MAX_NAME_STRING_CHARS)
                .trimEnd()
            if (decoded.isNotEmpty()) {
                bestScore[slot] = priority
                bestValues[slot] = decoded
            }
        }

        return ParsedNameRecords(
            family1 = bestValues[0],
            subfamily2 = bestValues[1],
            family16 = bestValues[2],
            subfamily17 = bestValues[3],
        )
    }

    private data class ParsedAxisBounds(
        val min: Float,
        val default: Float,
        val max: Float,
    )

    private data class ParsedFvarAxes(
        val wght: ParsedAxisBounds? = null,
        val wdth: ParsedAxisBounds? = null,
    )

    private fun parseFvarAxes(fvarBytes: ByteArray?): ParsedFvarAxes {
        if (fvarBytes == null || fvarBytes.size < 16) return ParsedFvarAxes()
        val axesArrayOffset = readUInt16(fvarBytes, 4)
        val axisCount = readUInt16(fvarBytes, 8)
        val axisSize = readUInt16(fvarBytes, 10)
        if (axisSize < 20 || axisCount <= 0) return ParsedFvarAxes()

        var wght: ParsedAxisBounds? = null
        var wdth: ParsedAxisBounds? = null
        val safeCount = minOf(axisCount, 32)
        for (i in 0 until safeCount) {
            val pos = axesArrayOffset + i * axisSize
            if (pos + 20 > fvarBytes.size) break
            val tag = String(fvarBytes, pos, 4, StandardCharsets.ISO_8859_1)
            if (tag == "wght" && wght == null) {
                val minVal = readInt32(fvarBytes, pos + 4) / 65536f
                val defVal = readInt32(fvarBytes, pos + 8) / 65536f
                val maxVal = readInt32(fvarBytes, pos + 12) / 65536f
                wght = ParsedAxisBounds(min = minVal, default = defVal, max = maxVal)
            } else if (tag == "wdth" && wdth == null) {
                val minVal = readInt32(fvarBytes, pos + 4) / 65536f
                val defVal = readInt32(fvarBytes, pos + 8) / 65536f
                val maxVal = readInt32(fvarBytes, pos + 12) / 65536f
                wdth = ParsedAxisBounds(min = minVal, default = defVal, max = maxVal)
            }
        }
        return ParsedFvarAxes(wght = wght, wdth = wdth)
    }

    private fun resolveCleanFamilyName(
        typographic16: String?,
        legacy1: String?,
        subfamily: String,
        fallbackFileName: String,
    ): String {
        val cleaned16 = typographic16
            ?.let(::normalizeFamilyName)
            ?.take(MAX_NAME_STRING_CHARS)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (cleaned16 != null) return cleaned16

        val cleaned1 = legacy1?.let { stripTrailingStyleSuffix(it, subfamily) }
            ?.let(::normalizeFamilyName)
            ?.take(MAX_NAME_STRING_CHARS)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (cleaned1 != null) return cleaned1

        val stem = fallbackFileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
            .replace('_', ' ')
            .replace('-', ' ')
        return stripTrailingStyleSuffix(stem, subfamily)
            .let(::normalizeFamilyName)
            .take(MAX_NAME_STRING_CHARS)
            .trim()
            .ifEmpty { "Custom Font" }
    }

    internal fun stripTrailingStyleSuffix(rawName: String, subfamily: String = ""): String {
        val tokens = rawName.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }.toMutableList()
        val subLower = subfamily.trim().lowercase(Locale.ROOT)
        while (tokens.size > 1) {
            val last = tokens.last().lowercase(Locale.ROOT)
            val isSubfamilyBook = last == "book" && subLower == "book"
            if (last in STRIP_STYLE_TOKENS || isSubfamilyBook) {
                tokens.removeAt(tokens.lastIndex)
            } else {
                break
            }
        }
        return tokens.joinToString(" ")
    }

    internal fun tokenizeNameWords(name: String): List<String> {
        if (name.isEmpty()) return emptyList()
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        val len = name.length
        for (i in 0 until len) {
            val ch = name[i]
            val lower = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
            val isAlnum = lower in 'a'..'z' || lower in '0'..'9'
            if (!isAlnum) {
                if (current.isNotEmpty()) {
                    tokens += current.toString()
                    current.setLength(0)
                }
                continue
            }
            if (ch in 'A'..'Z' && i > 0) {
                val prev = name[i - 1]
                val splitAfterLowerOrDigit = prev in 'a'..'z' || prev in '0'..'9'
                val splitAcronymBoundary = prev in 'A'..'Z' && i + 1 < len && name[i + 1] in 'a'..'z'
                if ((splitAfterLowerOrDigit || splitAcronymBoundary) && current.isNotEmpty()) {
                    tokens += current.toString()
                    current.setLength(0)
                }
            }
            current.append(lower)
        }
        if (current.isNotEmpty()) {
            tokens += current.toString()
        }
        return tokens
    }

    private fun normalizeFamilyName(name: String): String =
        name.trim().replace(WHITESPACE_REGEX, " ")

    private fun computeCustomFilesStamp(
        regularFile: File,
        italicFile: File?,
        mediumFile: File?,
        mediumItalicFile: File?,
        semiBoldFile: File?,
        semiBoldItalicFile: File?,
        boldFile: File?,
        boldItalicFile: File?,
    ): Long {
        var acc = 17L
        for (file in listOfNotNull(
            regularFile,
            mediumFile,
            semiBoldFile,
            boldFile,
            italicFile,
            mediumItalicFile,
            semiBoldItalicFile,
            boldItalicFile,
        )) {
            acc = acc * 31L + file.lastModified()
            acc = acc * 31L + file.length()
        }
        return acc
    }

    private fun inferWeightFromSubfamily(subfamily: String): Int {
        val lower = subfamily.lowercase(Locale.ROOT)
        return when {
            lower.contains("semibold") || lower.contains("demibold") -> 600
            lower.contains("extrabold") || lower.contains("ultrabold") -> 800
            lower.contains("bold") -> 700
            lower.contains("medium") -> 500
            lower.contains("light") -> 300
            lower.contains("thin") -> 100
            else -> 400
        }
    }

    private fun readUInt16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readInt16(bytes: ByteArray, offset: Int): Int =
        readUInt16(bytes, offset).toShort().toInt()

    private fun readInt32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readUInt32(bytes: ByteArray, offset: Int): Long =
        readInt32(bytes, offset).toLong() and 0xFFFFFFFFL
}
