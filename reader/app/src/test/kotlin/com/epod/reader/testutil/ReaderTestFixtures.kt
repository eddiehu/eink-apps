package com.epod.reader.testutil

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ReaderTestFixtures {
    fun makeValidPngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(StandardCharsets.US_ASCII))
        out.write(
            byteArrayOf(
                (width ushr 24).toByte(),
                (width ushr 16).toByte(),
                (width ushr 8).toByte(),
                width.toByte(),
                (height ushr 24).toByte(),
                (height ushr 16).toByte(),
                (height ushr 8).toByte(),
                height.toByte(),
            ),
        )
        out.write(byteArrayOf(8, 2, 0, 0, 0, 0, 0, 0, 0))
        return out.toByteArray()
    }

    fun makeValidGif89a(
        width: Int,
        height: Int,
        frameCount: Int = 2,
        includeNetscapeLoop: Boolean = frameCount > 1,
        extraFrame1PaddingSubBlocks: Int = 0,
    ): ByteArray {
        require(frameCount >= 1)
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(StandardCharsets.US_ASCII))
        // Logical Screen Descriptor: width LE, height LE, GCT flag (2 colors = 6 bytes), bg=0, aspect=0
        out.write(
            byteArrayOf(
                (width and 0xFF).toByte(),
                ((width ushr 8) and 0xFF).toByte(),
                (height and 0xFF).toByte(),
                ((height ushr 8) and 0xFF).toByte(),
                0x80.toByte(),
                0x00,
                0x00,
            ),
        )
        // Global Color Table (white, black)
        out.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00, 0x00))
        if (includeNetscapeLoop) {
            out.write(byteArrayOf(0x21, 0xFF.toByte(), 0x0B))
            out.write("NETSCAPE2.0".toByteArray(StandardCharsets.US_ASCII))
            out.write(byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00))
        }
        val padBlock = ByteArray(255) { 0x55 }
        for (f in 0 until frameCount) {
            // Graphic Control Extension
            out.write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x00, 0x08, 0x00, 0x00, 0x00))
            // Image Descriptor
            out.write(
                byteArrayOf(
                    0x2C,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    (width and 0xFF).toByte(),
                    ((width ushr 8) and 0xFF).toByte(),
                    (height and 0xFF).toByte(),
                    ((height ushr 8) and 0xFF).toByte(),
                    0x00,
                ),
            )
            // LZW min code size + minimal sub-block + optional padding on later frames + 0x00 terminator
            out.write(byteArrayOf(0x02, 0x02, 0x4C, 0x01))
            if (f >= 1 && extraFrame1PaddingSubBlocks > 0) {
                repeat(extraFrame1PaddingSubBlocks) {
                    out.write(255)
                    out.write(padBlock)
                }
            }
            out.write(0x00)
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    fun openLargeMultiFrameGifStream(
        width: Int,
        height: Int,
        trailingBytes: Long,
    ): java.io.InputStream {
        // Build Frame 0 + Frame 1 header up to LZW sub-blocks, then stream `trailingBytes` without allocating 12 MB RAM
        val twoFrame = makeValidGif89a(width = width, height = height, frameCount = 2)
        // Strip final 0x00 + 0x3B from Frame 1 so virtual tail continues Frame 1 LZW sub-blocks
        val prefix = twoFrame.copyOf(twoFrame.size - 2)
        return object : java.io.InputStream() {
            private var prefixPos = 0
            private var tailRemaining = trailingBytes
            private var emittedTerminator = false
            private var emittedTrailer = false

            override fun read(): Int {
                if (prefixPos < prefix.size) {
                    return prefix[prefixPos++].toInt() and 0xFF
                }
                if (tailRemaining > 0L) {
                    tailRemaining--
                    return 0x42
                }
                if (!emittedTerminator) {
                    emittedTerminator = true
                    return 0x00
                }
                if (!emittedTrailer) {
                    emittedTrailer = true
                    return 0x3B
                }
                return -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (prefixPos < prefix.size) {
                    val n = minOf(len, prefix.size - prefixPos)
                    System.arraycopy(prefix, prefixPos, b, off, n)
                    prefixPos += n
                    return n
                }
                if (tailRemaining > 0L) {
                    val n = minOf(len.toLong(), tailRemaining).toInt()
                    java.util.Arrays.fill(b, off, off + n, 0x42.toByte())
                    tailRemaining -= n
                    return n
                }
                val single = read()
                if (single < 0) return -1
                b[off] = single.toByte()
                return 1
            }
        }
    }

    fun makeValidWebpVp8x(
        width: Int,
        height: Int,
        animated: Boolean,
    ): ByteArray {
        val bytes = ByteArray(30)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(bytes, 0)
        bytes[4] = 22
        "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(bytes, 8)
        "VP8X".toByteArray(StandardCharsets.US_ASCII).copyInto(bytes, 12)
        bytes[16] = 10
        bytes[20] = if (animated) 0x02 else 0x00
        val wMinus1 = (width - 1).coerceAtLeast(0)
        val hMinus1 = (height - 1).coerceAtLeast(0)
        bytes[24] = (wMinus1 and 0xFF).toByte()
        bytes[25] = ((wMinus1 ushr 8) and 0xFF).toByte()
        bytes[26] = ((wMinus1 ushr 16) and 0xFF).toByte()
        bytes[27] = (hMinus1 and 0xFF).toByte()
        bytes[28] = ((hMinus1 ushr 8) and 0xFF).toByte()
        bytes[29] = ((hMinus1 ushr 16) and 0xFF).toByte()
        return bytes
    }

    fun writeZip(dest: File, entries: Map<String, ByteArray>) {
        dest.outputStream().use { out -> writeZip(out, entries) }
    }

    fun writeZip(dest: OutputStream, entries: Map<String, ByteArray>) {
        ZipOutputStream(dest).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    fun buildMinimalEpubEntries(
        title: String = "Test Book",
        author: String? = null,
        chapters: List<Pair<String, String>> = listOf("Chapter 1" to "<html><body><p>Body text.</p></body></html>"),
        includeNav: Boolean = chapters.size > 1,
        includeNcx: Boolean = false,
        coverBytes: ByteArray? = null,
        extraAssets: Map<String, Pair<String, ByteArray>> = emptyMap(),
        seriesName: String? = null,
        seriesIndex: Float? = null,
        useEpub3Series: Boolean = false,
    ): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        entries["META-INF/container.xml"] =
            """<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray()

        val manifestItems = ArrayList<String>()
        val spineRefs = ArrayList<String>()

        if (coverBytes != null) {
            manifestItems += """<item id="cov" href="cover.png" media-type="image/png" properties="cover-image"/>"""
            entries["cover.png"] = coverBytes
        }
        extraAssets.entries.forEachIndexed { idx, (path, mediaAndBytes) ->
            manifestItems += """<item id="asset_$idx" href="$path" media-type="${mediaAndBytes.first}"/>"""
            entries[path] = mediaAndBytes.second
        }
        if (includeNav) {
            manifestItems += """<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>"""
            val navItems = chapters.mapIndexed { idx, (chTitle, _) ->
                """<li><a href="ch${idx + 1}.xhtml">$chTitle</a></li>"""
            }.joinToString("")
            entries["nav.xhtml"] = """
                <html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                  <nav epub:type="toc"><ol>$navItems</ol></nav>
                </body></html>
            """.trimIndent().toByteArray()
        }
        if (includeNcx) {
            manifestItems += """<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>"""
            val navPoints = chapters.mapIndexed { idx, (chTitle, _) ->
                """<navPoint id="n${idx + 1}" playOrder="${idx + 1}"><navLabel><text>$chTitle</text></navLabel><content src="ch${idx + 1}.xhtml"/></navPoint>"""
            }.joinToString("")
            entries["toc.ncx"] = """<ncx><navMap>$navPoints</navMap></ncx>""".toByteArray()
        }

        chapters.forEachIndexed { idx, (_, xhtml) ->
            val id = "c${idx + 1}"
            val href = "ch${idx + 1}.xhtml"
            manifestItems += """<item id="$id" href="$href" media-type="application/xhtml+xml"/>"""
            spineRefs += """<itemref idref="$id"/>"""
            entries[href] = xhtml.toByteArray()
        }

        val authorXml = author?.let { "<dc:creator>$it</dc:creator>" } ?: ""
        val seriesXml = if (!seriesName.isNullOrBlank()) {
            if (useEpub3Series) {
                buildString {
                    append("""<meta property="belongs-to-collection" id="series_col">$seriesName</meta>""")
                    append("""<meta refines="#series_col" property="collection-type">series</meta>""")
                    if (seriesIndex != null) {
                        append("""<meta refines="#series_col" property="group-position">$seriesIndex</meta>""")
                    }
                }
            } else {
                buildString {
                    append("""<meta name="calibre:series" content="$seriesName"/>""")
                    if (seriesIndex != null) {
                        append("""<meta name="calibre:series_index" content="$seriesIndex"/>""")
                    }
                }
            }
        } else {
            ""
        }
        val spineAttr = if (includeNcx) """ toc="ncx"""" else ""
        entries["content.opf"] = """
            <package version="3.0">
              <metadata><dc:title>$title</dc:title>$authorXml$seriesXml</metadata>
              <manifest>${manifestItems.joinToString("\n")}</manifest>
              <spine$spineAttr>${spineRefs.joinToString("")}</spine>
            </package>
        """.trimIndent().toByteArray()

        return entries
    }

    fun writeMinimalEpub(
        dest: File,
        title: String = "Test Book",
        author: String? = null,
        chapters: List<Pair<String, String>> = listOf("Chapter 1" to "<html><body><p>Body text.</p></body></html>"),
        includeNav: Boolean = chapters.size > 1,
        includeNcx: Boolean = false,
        coverBytes: ByteArray? = null,
        extraAssets: Map<String, Pair<String, ByteArray>> = emptyMap(),
        seriesName: String? = null,
        seriesIndex: Float? = null,
        useEpub3Series: Boolean = false,
    ): File {
        writeZip(
            dest,
            buildMinimalEpubEntries(
                title = title,
                author = author,
                chapters = chapters,
                includeNav = includeNav,
                includeNcx = includeNcx,
                coverBytes = coverBytes,
                extraAssets = extraAssets,
                seriesName = seriesName,
                seriesIndex = seriesIndex,
                useEpub3Series = useEpub3Series,
            ),
        )
        return dest
    }

    fun minimalEpubBytes(
        title: String = "Test Book",
        author: String? = null,
        chapters: List<Pair<String, String>> = listOf("Chapter 1" to "<html><body><p>Body text.</p></body></html>"),
        includeNav: Boolean = chapters.size > 1,
        includeNcx: Boolean = false,
        coverBytes: ByteArray? = null,
        extraAssets: Map<String, Pair<String, ByteArray>> = emptyMap(),
        seriesName: String? = null,
        seriesIndex: Float? = null,
        useEpub3Series: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeZip(
            out,
            buildMinimalEpubEntries(
                title = title,
                author = author,
                chapters = chapters,
                includeNav = includeNav,
                includeNcx = includeNcx,
                coverBytes = coverBytes,
                extraAssets = extraAssets,
                seriesName = seriesName,
                seriesIndex = seriesIndex,
                useEpub3Series = useEpub3Series,
            ),
        )
        return out.toByteArray()
    }
}

const val DEFAULT_TEST_NOW_MS = 1_763_500_000_000L

val KOMPAKT_TEST_VIEWPORTS = listOf(
    650f,     // tall phone
    437.33f,  // KompaktPreview (533dp - header/footer)
    413.33f,  // Mudita Kompakt with status bar
    374.33f,  // Mudita Kompakt with sync banner
    365.33f,  // 3-button nav
)

