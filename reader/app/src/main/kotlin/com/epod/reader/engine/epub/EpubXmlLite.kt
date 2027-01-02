package com.epod.reader.engine.epub

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import com.epod.reader.engine.html.MarkupToken
import com.epod.reader.engine.html.MarkupTokenizer

internal class ZipEntryIndex(private val zip: ZipFile) {
    private val exactMap = LinkedHashMap<String, ZipEntry>()
    private val lowerMap = HashMap<String, ZipEntry>()
    var firstOpfPath: String? = null
        private set

    init {
        val entries = zip.entries()
        var entryCount = 0
        while (entries.hasMoreElements()) {
            entryCount++
            if (entryCount > EpubParser.MAX_ZIP_ENTRIES) {
                throw IllegalArgumentException(
                    "EPUB archive exceeds maximum entry count (${EpubParser.MAX_ZIP_ENTRIES})",
                )
            }
            val entry = entries.nextElement()
            if (entry.name.length > EpubParser.MAX_ZIP_ENTRY_NAME_CHARS) continue
            val norm = EpubParser.normalizeZipPath(entry.name)
            if (norm.isEmpty()) continue
            exactMap[norm] = entry
            lowerMap.putIfAbsent(norm.lowercase(), entry)
            if (firstOpfPath == null && !entry.isDirectory && norm.endsWith(".opf", ignoreCase = true)) {
                firstOpfPath = norm
            }
        }
    }

    fun find(path: String): ZipEntry? {
        val norm = EpubParser.normalizeZipPath(path)
        return exactMap[norm] ?: lowerMap[norm.lowercase()]
    }

    fun readUtf8Text(path: String, maxBytes: Int): String? =
        readUtf8TextAndSize(path, maxBytes)?.first

    fun readUtf8TextAndSize(path: String, maxBytes: Int): Pair<String, Int>? {
        val entry = find(path) ?: return null
        if (entry.isDirectory) return null
        return zip.getInputStream(entry).use { input ->
            val bytes = readBoundedBytes(input, maxBytes) ?: return null
            EpubParser.decodeUtf8StrippingBom(bytes) to bytes.size
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val buf = ByteArray(8_192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            total += r
            if (total > maxBytes) return null
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }
}

internal data class XmlElementToken(
    val rawName: String,
    val localName: String,
    val isClosing: Boolean,
    val isSelfClosing: Boolean,
    val attrs: Map<String, String>,
    val text: String? = null,
) {
    fun attr(name: String): String? =
        attrs[name.lowercase()] ?: attrs[name.substringAfterLast(':').lowercase()]
}

internal class XmlNode(
    val localName: String,
    val parentLocalName: String?,
    val attrs: Map<String, String>,
) {
    val children = ArrayList<XmlNode>()
    val ownText = StringBuilder()

    fun attr(name: String): String? =
        attrs[name.lowercase()] ?: attrs[name.substringAfterLast(':').lowercase()]

    fun textContent(): String {
        if (children.isEmpty()) return ownText.toString()
        val sb = StringBuilder(ownText)
        for (child in children) {
            sb.append(child.textContent())
        }
        return sb.toString()
    }

    fun findFirstDescendant(predicate: (XmlNode) -> Boolean): XmlNode? {
        for (child in children) {
            if (predicate(child)) return child
            child.findFirstDescendant(predicate)?.let { return it }
        }
        return null
    }
}

internal object XmlLite {
    private const val MAX_XML_DEPTH = 256
    private const val MAX_OVERFLOW_TAG_STACK = 8_192

    fun parseElements(xml: String): List<XmlElementToken> {
        val out = ArrayList<XmlElementToken>()
        tokenize(xml) { out.add(it) }
        return out
    }

    fun parseTree(xml: String): List<XmlNode> {
        val roots = ArrayList<XmlNode>()
        val stack = ArrayList<XmlNode>()
        val overflowTags = ArrayList<String>()
        var extraOverflowDepth = 0
        var activeOverflowLeaf: XmlNode? = null

        tokenize(xml) { tok ->
            if (tok.text != null) {
                val target = if (overflowTags.isNotEmpty() || extraOverflowDepth > 0) {
                    activeOverflowLeaf ?: stack.lastOrNull()
                } else {
                    stack.lastOrNull()
                }
                target?.ownText?.append(tok.text)
                return@tokenize
            }
            if (!tok.isClosing) {
                if (stack.size >= MAX_XML_DEPTH - 1) {
                    val cappedParent = stack.last()
                    val leaf = XmlNode(
                        localName = tok.localName,
                        parentLocalName = cappedParent.localName,
                        attrs = tok.attrs,
                    )
                    cappedParent.children.add(leaf)
                    if (!tok.isSelfClosing) {
                        activeOverflowLeaf = leaf
                        if (overflowTags.size < MAX_OVERFLOW_TAG_STACK) {
                            overflowTags.add(tok.localName)
                        } else {
                            extraOverflowDepth++
                        }
                    }
                    return@tokenize
                }

                val node = XmlNode(
                    localName = tok.localName,
                    parentLocalName = stack.lastOrNull()?.localName,
                    attrs = tok.attrs,
                )
                val parent = stack.lastOrNull()
                if (parent != null) {
                    parent.children.add(node)
                } else {
                    roots.add(node)
                }
                if (!tok.isSelfClosing) {
                    stack.add(node)
                }
            } else {
                if (extraOverflowDepth > 0) {
                    extraOverflowDepth--
                    return@tokenize
                }
                if (overflowTags.isNotEmpty()) {
                    val ovIdx = overflowTags.indexOfLast { it == tok.localName }
                    if (ovIdx >= 0) {
                        while (overflowTags.size > ovIdx) {
                            overflowTags.removeAt(overflowTags.lastIndex)
                        }
                        if (overflowTags.isEmpty()) activeOverflowLeaf = null
                        return@tokenize
                    }
                }
                val idx = stack.indexOfLast { it.localName == tok.localName }
                if (idx >= 0) {
                    overflowTags.clear()
                    extraOverflowDepth = 0
                    activeOverflowLeaf = null
                    while (stack.size > idx) {
                        stack.removeAt(stack.lastIndex)
                    }
                }
            }
        }
        return roots
    }

    private inline fun tokenize(xml: String, onToken: (XmlElementToken) -> Unit) {
        MarkupTokenizer.tokenize(
            input = xml,
            rawTextTags = emptySet(),
            voidTags = MarkupTokenizer.XML_VOID_TAGS,
            allowDotInTagName = true,
            decodeEntities = true,
            emitStrayLtAsText = false,
        ) { token ->
            when (token) {
                is MarkupToken.Text -> {
                    onToken(XmlElementToken("", "", false, false, emptyMap(), text = token.text))
                }
                is MarkupToken.CData -> {
                    onToken(XmlElementToken("", "", false, false, emptyMap(), text = token.content))
                }
                is MarkupToken.Tag -> {
                    onToken(
                        XmlElementToken(
                            rawName = token.rawName,
                            localName = token.localName,
                            isClosing = token.isClosing,
                            isSelfClosing = token.isSelfClosing,
                            attrs = token.attrs,
                        ),
                    )
                }
            }
        }
    }
}
