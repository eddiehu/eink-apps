package com.epod.eink.ui.font

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

internal fun buildMinimalSfnt(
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
    if (fvarWghtRange != null) {
        tables["fvar"] = buildFvarTable(fvarWghtRange.first, fvarWghtRange.second)
    }
    return buildSfntWithTables(tables = tables, sfntVersion = sfntVersion)
}

internal fun buildSfntWithTables(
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

internal fun buildNameTable(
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

internal fun buildOs2Table(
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

internal fun buildPostTable(isFixedPitch: Long): ByteArray {
    val bytes = ByteArray(32)
    putInt32(bytes, 12, isFixedPitch.toInt())
    return bytes
}

internal fun buildHeadTable(macStyle: Int): ByteArray {
    val bytes = ByteArray(54)
    putUInt16(bytes, 44, macStyle)
    return bytes
}

internal fun buildFvarTable(minWght: Float, maxWght: Float): ByteArray {
    val bytes = ByteArray(16 + 20)
    putUInt16(bytes, 4, 16) // axesArrayOffset
    putUInt16(bytes, 8, 1) // axisCount
    putUInt16(bytes, 10, 20) // axisSize
    "wght".toByteArray(StandardCharsets.ISO_8859_1).copyInto(bytes, 16)
    putInt32(bytes, 20, (minWght * 65536f).toInt())
    putInt32(bytes, 24, (400f * 65536f).toInt())
    putInt32(bytes, 28, (maxWght * 65536f).toInt())
    return bytes
}

internal fun writeUInt16(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
}

internal fun writeInt32(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 24) and 0xFF)
    out.write((value ushr 16) and 0xFF)
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
}

internal fun putUInt16(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = ((value ushr 8) and 0xFF).toByte()
    buf[offset + 1] = (value and 0xFF).toByte()
}

internal fun putInt32(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = ((value ushr 24) and 0xFF).toByte()
    buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    buf[offset + 3] = (value and 0xFF).toByte()
}
