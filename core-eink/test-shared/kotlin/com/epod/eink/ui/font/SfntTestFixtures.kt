package com.epod.eink.ui.font

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

fun buildMinimalSfnt(
    sfntVersion: Int = 0x00010000,
    family1: String = "Test Font",
    subfamily2: String = "Regular",
    family16: String? = null,
    subfamily17: String? = null,
    usWeightClass: Int = 400,
    sFamilyClass: Int = 0,
    panose: ByteArray = ByteArray(10),
    fsSelection: Int = 0x40,
    isFixedPitch: Long = 0L,
    macStyle: Int = 0,
    fvarWghtRange: Pair<Float, Float>? = null,
    fvarWdthAxis: Triple<Float, Float, Float>? = null,
): ByteArray {
    val tables = LinkedHashMap<String, ByteArray>()
    tables["name"] = buildNameTable(
        family1 = family1,
        subfamily2 = subfamily2,
        family16 = family16,
        subfamily17 = subfamily17,
    )
    tables["OS/2"] = buildOs2Table(usWeightClass, sFamilyClass, panose, fsSelection)
    tables["post"] = buildPostTable(isFixedPitch)
    tables["head"] = buildHeadTable(macStyle)
    val axes = buildList {
        if (fvarWghtRange != null) {
            add(FvarAxisSpec("wght", fvarWghtRange.first, 400f, fvarWghtRange.second))
        }
        if (fvarWdthAxis != null) {
            add(FvarAxisSpec("wdth", fvarWdthAxis.first, fvarWdthAxis.second, fvarWdthAxis.third))
        }
    }
    if (axes.isNotEmpty()) {
        tables["fvar"] = buildFvarTable(axes)
    }
    return buildSfntWithTables(tables = tables, sfntVersion = sfntVersion)
}

data class FvarAxisSpec(
    val tag: String,
    val minValue: Float,
    val defaultValue: Float,
    val maxValue: Float,
)

fun buildSfntWithTables(
    tables: Map<String, ByteArray>,
    sfntVersion: Int = 0x00010000,
): ByteArray {
    val numTables = tables.size
    val headerSize = 12 + numTables * 16
    val out = ByteArrayOutputStream()
    writeInt32(out, sfntVersion)
    writeUInt16(out, numTables)
    writeUInt16(out, 16)
    writeUInt16(out, 0)
    writeUInt16(out, 0)

    var currentOffset = headerSize
    for ((tag, data) in tables) {
        out.write(tag.toByteArray(StandardCharsets.ISO_8859_1))
        writeInt32(out, 0)
        writeInt32(out, currentOffset)
        writeInt32(out, data.size)
        currentOffset += data.size
    }
    for ((_, data) in tables) {
        out.write(data)
    }
    return out.toByteArray()
}

fun buildNameTable(
    family1: String,
    subfamily2: String,
    family16: String? = null,
    subfamily17: String? = null,
): ByteArray {
    val records = buildList {
        add(1 to family1)
        add(2 to subfamily2)
        if (family16 != null) add(16 to family16)
        if (subfamily17 != null) add(17 to subfamily17)
    }
    val stringBuf = ByteArrayOutputStream()
    val encodedOffsets = ArrayList<Pair<Int, Int>>(records.size)
    for ((_, value) in records) {
        val bytes = value.toByteArray(StandardCharsets.UTF_16BE)
        encodedOffsets += stringBuf.size() to bytes.size
        stringBuf.write(bytes)
    }
    val headerSize = 6 + records.size * 12
    val out = ByteArrayOutputStream()
    writeUInt16(out, 0)
    writeUInt16(out, records.size)
    writeUInt16(out, headerSize)
    records.forEachIndexed { idx, (nameId, _) ->
        val (off, len) = encodedOffsets[idx]
        writeUInt16(out, 3) // Windows
        writeUInt16(out, 1) // Unicode BMP
        writeUInt16(out, 0x0409) // en-US
        writeUInt16(out, nameId)
        writeUInt16(out, len)
        writeUInt16(out, off)
    }
    out.write(stringBuf.toByteArray())
    return out.toByteArray()
}

fun buildOs2Table(
    usWeightClass: Int,
    sFamilyClass: Int,
    panose: ByteArray,
    fsSelection: Int,
): ByteArray {
    val bytes = ByteArray(78)
    putUInt16(bytes, 4, usWeightClass)
    putUInt16(bytes, 30, sFamilyClass)
    panose.copyInto(bytes, destinationOffset = 32, startIndex = 0, endIndex = minOf(10, panose.size))
    putUInt16(bytes, 62, fsSelection)
    return bytes
}

fun buildPostTable(isFixedPitch: Long): ByteArray {
    val bytes = ByteArray(32)
    putInt32(bytes, 12, isFixedPitch.toInt())
    return bytes
}

fun buildHeadTable(macStyle: Int): ByteArray {
    val bytes = ByteArray(54)
    putUInt16(bytes, 44, macStyle)
    return bytes
}

fun buildFvarTable(minWght: Float, maxWght: Float): ByteArray =
    buildFvarTable(listOf(FvarAxisSpec("wght", minWght, 400f, maxWght)))

fun buildFvarTable(axes: List<FvarAxisSpec>): ByteArray {
    val bytes = ByteArray(16 + 20 * axes.size)
    putUInt16(bytes, 4, 16) // axesArrayOffset
    putUInt16(bytes, 8, axes.size) // axisCount
    putUInt16(bytes, 10, 20) // axisSize
    axes.forEachIndexed { idx, axis ->
        val pos = 16 + idx * 20
        axis.tag.toByteArray(StandardCharsets.ISO_8859_1).copyInto(bytes, pos, 0, 4)
        putInt32(bytes, pos + 4, (axis.minValue * 65536f).toInt())
        putInt32(bytes, pos + 8, (axis.defaultValue * 65536f).toInt())
        putInt32(bytes, pos + 12, (axis.maxValue * 65536f).toInt())
    }
    return bytes
}

fun writeUInt16(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
}

fun writeInt32(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 24) and 0xFF)
    out.write((value ushr 16) and 0xFF)
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
}

fun putUInt16(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = ((value ushr 8) and 0xFF).toByte()
    buf[offset + 1] = (value and 0xFF).toByte()
}

fun putInt32(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = ((value ushr 24) and 0xFF).toByte()
    buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    buf[offset + 3] = (value and 0xFF).toByte()
}
