package com.epod.reader.engine.epub

import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.TocEntry

internal data class EpubManifestItem(
    val id: String,
    val href: String,
    val zipPath: String,
    val mediaType: String,
    val properties: Set<String>,
) {
    fun isHtmlLike(): Boolean =
        mediaType.contains("html") ||
            mediaType.contains("xml") && (
                zipPath.endsWith(".xhtml", true) ||
                    zipPath.endsWith(".html", true) ||
                    zipPath.endsWith(".htm", true)
                ) ||
            zipPath.endsWith(".xhtml", true) ||
            zipPath.endsWith(".html", true) ||
            zipPath.endsWith(".htm", true)

    fun isImageLike(): Boolean =
        mediaType.startsWith("image/") && !mediaType.contains("svg") ||
            zipPath.endsWith(".jpg", true) ||
            zipPath.endsWith(".jpeg", true) ||
            zipPath.endsWith(".png", true) ||
            zipPath.endsWith(".webp", true) ||
            zipPath.endsWith(".gif", true)
}

internal data class EpubOpfPackageData(
    val title: String?,
    val creator: String?,
    val isbn: String?,
    val metaCoverId: String?,
    val spineTocId: String?,
    val manifestById: Map<String, EpubManifestItem>,
    val spineIdRefs: List<String>,
    val nonLinearSpineIdRefs: List<String>,
    val seriesMetadata: EpubSeriesMetadata,
)

internal object EpubOpfAndTocParser {
    private const val MAX_XHTML_BYTES = 8 * 1024 * 1024
    private const val MAX_SERIES_NAME_CHARS = 160
    private val WHITESPACE_REGEX = Regex("\\s+")

    private data class Epub3CollectionEntry(
        val id: String?,
        val name: String,
    )

    internal fun findOpfPathInContainerXml(containerXml: String): String? {
        val rootFileTag = XmlLite.parseElements(containerXml)
            .firstOrNull { it.localName == "rootfile" && !it.isClosing }
        val fullPath = rootFileTag?.attr("full-path")?.trim() ?: return null
        if (fullPath.isEmpty()) return null
        return EpubParser.normalizeZipPath(EpubParser.decodeUrlComponent(fullPath))
    }

    internal fun findOpfPath(index: ZipEntryIndex): String? {
        val containerXml = index.readUtf8Text("META-INF/container.xml", 256 * 1024)
        if (containerXml != null) {
            val normalized = findOpfPathInContainerXml(containerXml)
            if (normalized != null && index.find(normalized) != null) return normalized
        }
        return index.firstOpfPath
    }

    internal fun parseOpfPackage(opfXml: String, opfDir: String): EpubOpfPackageData {
        var title: String? = null
        var creator: String? = null
        var isbn: String? = null
        var metaCoverId: String? = null
        var spineTocId: String? = null
        val manifestById = LinkedHashMap<String, EpubManifestItem>()
        val primarySpine = ArrayList<String>()
        val nonLinearSpine = ArrayList<String>()

        val elements = XmlLite.parseTree(opfXml)
        fun walk(node: XmlNode) {
            when (node.localName) {
                "title" -> {
                    if (title.isNullOrBlank()) {
                        title = node.textContent().trim().takeIf { it.isNotEmpty() }
                    }
                }
                "creator" -> {
                    if (creator.isNullOrBlank()) {
                        creator = node.textContent().trim().takeIf { it.isNotEmpty() }
                    }
                }
                "identifier" -> {
                    val rawId = node.textContent().trim()
                    val cleanedIsbn = extractIsbnCandidate(rawId, node.attrs)
                    if (cleanedIsbn != null && isbn == null) {
                        isbn = cleanedIsbn
                    }
                }
                "meta" -> {
                    val nameAttr = node.attr("name")?.lowercase()
                    val contentAttr = node.attr("content")?.trim()
                    if (nameAttr == "cover" && !contentAttr.isNullOrEmpty()) {
                        metaCoverId = contentAttr
                    }
                }
                "item" -> {
                    val id = node.attr("id")?.trim()
                    val href = node.attr("href")?.trim()
                    if (!id.isNullOrEmpty() && !href.isNullOrEmpty()) {
                        val cleanHref = stripFragmentAndQuery(EpubParser.decodeUrlComponent(href))
                        val zipPath = EpubParser.resolveRelativeZipPath(opfDir, cleanHref)
                        val mediaType = node.attr("media-type")?.trim()?.lowercase().orEmpty()
                        val properties = node.attr("properties")
                            ?.trim()
                            ?.lowercase()
                            ?.split(WHITESPACE_REGEX)
                            ?.filter { it.isNotEmpty() }
                            ?.toSet()
                            .orEmpty()
                        manifestById[id] = EpubManifestItem(
                            id = id,
                            href = href,
                            zipPath = zipPath,
                            mediaType = mediaType,
                            properties = properties,
                        )
                    }
                }
                "spine" -> {
                    spineTocId = node.attr("toc")?.trim()?.takeIf { it.isNotEmpty() }
                }
                "itemref" -> {
                    val idref = node.attr("idref")?.trim()
                    if (!idref.isNullOrEmpty()) {
                        val linear = node.attr("linear")?.trim()?.lowercase()
                        if (linear == "no") {
                            nonLinearSpine.add(idref)
                        } else {
                            primarySpine.add(idref)
                        }
                    }
                }
            }
            for (child in node.children) {
                walk(child)
            }
        }
        elements.forEach(::walk)

        val finalSpine = if (primarySpine.isNotEmpty()) primarySpine else nonLinearSpine
        val extraNonLinear = if (primarySpine.isNotEmpty()) nonLinearSpine else emptyList()
        return EpubOpfPackageData(
            title = title,
            creator = creator,
            isbn = isbn,
            metaCoverId = metaCoverId,
            spineTocId = spineTocId,
            manifestById = manifestById,
            spineIdRefs = finalSpine,
            nonLinearSpineIdRefs = extraNonLinear,
            seriesMetadata = extractSeriesMetadataFromTree(elements),
        )
    }

    internal fun extractSeriesMetadataFromTree(roots: List<XmlNode>): EpubSeriesMetadata {
        var calibreSeries: String? = null
        var calibreIndex: Float? = null
        val epub3Collections = ArrayList<Epub3CollectionEntry>()
        val collectionTypeById = HashMap<String, String>()
        val groupPosById = HashMap<String, Float>()

        fun walk(node: XmlNode) {
            if (node.localName == "meta") {
                val nameAttr = node.attr("name")?.trim()?.lowercase()
                val contentAttr = node.attr("content")
                if (nameAttr == "calibre:series" && !contentAttr.isNullOrBlank()) {
                    val sanitized = PlainTextSanitizer.sanitizePlainText(contentAttr, maxChars = MAX_SERIES_NAME_CHARS)
                    if (sanitized.isNotEmpty() && calibreSeries == null) {
                        calibreSeries = sanitized
                    }
                } else if (nameAttr == "calibre:series_index" && !contentAttr.isNullOrBlank()) {
                    if (calibreIndex == null) {
                        calibreIndex = parseValidSeriesIndex(contentAttr)
                    }
                }

                val propertyAttr = node.attr("property")?.trim()?.lowercase()?.substringAfterLast(':')
                val refinesAttr = node.attr("refines")?.trim()?.removePrefix("#")?.trim().orEmpty()
                when (propertyAttr) {
                    "belongs-to-collection" -> {
                        val name = PlainTextSanitizer.sanitizePlainText(
                            node.textContent(),
                            maxChars = MAX_SERIES_NAME_CHARS,
                        )
                        if (name.isNotEmpty()) {
                            val id = node.attr("id")?.trim()?.takeIf { it.isNotEmpty() }
                            epub3Collections.add(Epub3CollectionEntry(id = id, name = name))
                        }
                    }
                    "collection-type" -> {
                        if (refinesAttr.isNotEmpty()) {
                            val colType = node.textContent().trim().lowercase()
                            if (colType.isNotEmpty()) {
                                collectionTypeById[refinesAttr] = colType
                            }
                        }
                    }
                    "group-position" -> {
                        if (refinesAttr.isNotEmpty()) {
                            parseValidSeriesIndex(node.textContent())?.let { idx ->
                                groupPosById[refinesAttr] = idx
                            }
                        }
                    }
                }
            }
            for (child in node.children) {
                walk(child)
            }
        }
        roots.forEach(::walk)

        var explicitEpub3Series: EpubSeriesMetadata? = null
        var implicitEpub3Series: EpubSeriesMetadata? = null
        var setFallback: EpubSeriesMetadata? = null
        var untypedCollectionFallback: EpubSeriesMetadata? = null

        for (col in epub3Collections) {
            val cType = col.id?.let { collectionTypeById[it] }
            val gPos = col.id?.let { groupPosById[it] }
            when {
                cType == "series" -> {
                    if (explicitEpub3Series == null) {
                        explicitEpub3Series = EpubSeriesMetadata(col.name, gPos)
                    }
                }
                cType == null && gPos != null -> {
                    if (implicitEpub3Series == null) {
                        implicitEpub3Series = EpubSeriesMetadata(col.name, gPos)
                    }
                }
                cType == "set" -> {
                    if (setFallback == null) {
                        setFallback = EpubSeriesMetadata(col.name, gPos)
                    }
                }
                cType == null && gPos == null -> {
                    if (untypedCollectionFallback == null) {
                        untypedCollectionFallback = EpubSeriesMetadata(col.name, null)
                    }
                }
            }
        }

        val resolved = when {
            explicitEpub3Series != null -> explicitEpub3Series.copy(
                seriesIndex = explicitEpub3Series.seriesIndex ?: calibreIndex,
            )
            calibreSeries != null -> EpubSeriesMetadata(
                seriesName = calibreSeries!!,
                seriesIndex = calibreIndex ?: implicitEpub3Series?.seriesIndex,
            )
            implicitEpub3Series != null -> implicitEpub3Series
            setFallback != null -> setFallback
            untypedCollectionFallback != null -> untypedCollectionFallback
            else -> EpubSeriesMetadata(seriesName = "", seriesIndex = null)
        }
        return if (resolved.seriesName.isEmpty()) {
            EpubSeriesMetadata(seriesName = "", seriesIndex = null)
        } else {
            resolved
        }
    }

    internal fun resolveCoverZipPath(opfData: EpubOpfPackageData, index: ZipEntryIndex): String? {
        val items = opfData.manifestById.values

        // 1. EPUB3 properties="cover-image"
        items.firstOrNull { "cover-image" in it.properties && it.isImageLike() }
            ?.let { return it.zipPath }

        // 2. EPUB2 <meta name="cover" content="..."/>
        val metaId = opfData.metaCoverId
        if (!metaId.isNullOrEmpty()) {
            val item = opfData.manifestById[metaId]
                ?: items.firstOrNull { it.href == metaId || it.zipPath.endsWith("/$metaId") }
            if (item != null) {
                if (item.isImageLike()) return item.zipPath
                if (item.isHtmlLike()) {
                    extractFirstImageFromHtmlWrapper(item.zipPath, index)?.let { return it }
                }
            }
        }

        // 3. Heuristic: image item whose id or href mentions "cover"
        items.firstOrNull { item ->
            item.isImageLike() && (
                item.id.contains("cover", ignoreCase = true) ||
                    item.href.contains("cover", ignoreCase = true)
                )
        }?.let { return it.zipPath }

        // 4. First spine XHTML named "cover" containing an image
        val firstSpineItem = opfData.spineIdRefs.firstOrNull()?.let { opfData.manifestById[it] }
        if (firstSpineItem != null && firstSpineItem.href.contains("cover", ignoreCase = true)) {
            extractFirstImageFromHtmlWrapper(firstSpineItem.zipPath, index)?.let { return it }
        }

        return null
    }

    internal fun resolveToc(
        opfData: EpubOpfPackageData,
        entryIndex: ZipEntryIndex,
        chapterStartMap: Map<String, AnchorPosition>,
        chapterAnchorMap: Map<String, AnchorPosition>,
        maxBlockIndex: Int,
    ): List<TocEntry> {
        // 1. Prefer EPUB3 <nav epub:type="toc">
        val navItem = opfData.manifestById.values.firstOrNull { "nav" in it.properties }
        if (navItem != null) {
            val navHtml = entryIndex.readUtf8Text(navItem.zipPath, MAX_XHTML_BYTES)
            if (navHtml != null) {
                val navEntries = parseEpub3NavToc(
                    navHtml = navHtml,
                    navDir = EpubParser.parentZipDir(navItem.zipPath),
                    chapterStartMap = chapterStartMap,
                    chapterAnchorMap = chapterAnchorMap,
                    maxBlockIndex = maxBlockIndex,
                )
                if (navEntries.isNotEmpty()) return navEntries
            }
        }

        // 2. Fallback to EPUB2 .ncx
        val ncxItem = opfData.spineTocId?.let { opfData.manifestById[it] }
            ?: opfData.manifestById.values.firstOrNull {
                it.mediaType == "application/x-dtbncx+xml" || it.zipPath.endsWith(".ncx", ignoreCase = true)
            }
        if (ncxItem != null) {
            val ncxXml = entryIndex.readUtf8Text(ncxItem.zipPath, MAX_XHTML_BYTES)
            if (ncxXml != null) {
                val ncxEntries = parseEpub2NcxToc(
                    ncxXml = ncxXml,
                    ncxDir = EpubParser.parentZipDir(ncxItem.zipPath),
                    chapterStartMap = chapterStartMap,
                    chapterAnchorMap = chapterAnchorMap,
                    maxBlockIndex = maxBlockIndex,
                )
                if (ncxEntries.isNotEmpty()) return ncxEntries
            }
        }

        return emptyList()
    }

    internal fun stripFragmentAndQuery(href: String): String {
        var end = href.length
        val hash = href.indexOf('#')
        if (hash in 0 until end) end = hash
        val q = href.indexOf('?')
        if (q in 0 until end) end = q
        return href.substring(0, end)
    }

    private fun parseValidSeriesIndex(raw: String?): Float? {
        val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val value = cleaned.toFloatOrNull() ?: return null
        return value.takeIf { it.isFinite() && it >= 0f }
    }

    private fun extractFirstImageFromHtmlWrapper(htmlZipPath: String, index: ZipEntryIndex): String? {
        val html = index.readUtf8Text(htmlZipPath, 512 * 1024) ?: return null
        val dir = EpubParser.parentZipDir(htmlZipPath)
        for (el in XmlLite.parseElements(html)) {
            if (!el.isClosing && (el.localName == "img" || el.localName == "image")) {
                val rawHref = el.attr("src") ?: el.attr("href") ?: el.attr("xlink:href")
                if (!rawHref.isNullOrBlank()) {
                    val resolved = EpubParser.resolveRelativeZipPath(
                        dir,
                        stripFragmentAndQuery(EpubParser.decodeUrlComponent(rawHref)),
                    )
                    if (index.find(resolved) != null) return resolved
                }
            }
        }
        return null
    }

    private fun parseEpub3NavToc(
        navHtml: String,
        navDir: String,
        chapterStartMap: Map<String, AnchorPosition>,
        chapterAnchorMap: Map<String, AnchorPosition>,
        maxBlockIndex: Int,
    ): List<TocEntry> {
        val roots = XmlLite.parseTree(navHtml)
        val allNavs = ArrayList<XmlNode>()
        fun collectNavs(node: XmlNode) {
            if (node.localName == "nav") allNavs.add(node)
            node.children.forEach(::collectNavs)
        }
        roots.forEach(::collectNavs)

        val tocNav = allNavs.firstOrNull { nav ->
            val epubType = nav.attr("epub:type") ?: nav.attr("type") ?: ""
            val role = nav.attr("role") ?: ""
            epubType.split(WHITESPACE_REGEX).any { it.equals("toc", ignoreCase = true) } ||
                role.equals("doc-toc", ignoreCase = true)
        } ?: allNavs.firstOrNull() ?: return emptyList()

        val out = ArrayList<TocEntry>()
        fun walkList(node: XmlNode, depth: Int) {
            if (out.size >= EpubParser.MAX_TOC_ENTRIES) return
            for (child in node.children) {
                if (out.size >= EpubParser.MAX_TOC_ENTRIES) return
                when (child.localName) {
                    "ol", "ul" -> walkList(child, depth)
                    "li" -> {
                        val linkNode = child.children.firstOrNull { it.localName == "a" }
                            ?: child.findFirstDescendant { it.localName == "a" && it.parentLocalName != "li" }
                        if (linkNode != null) {
                            val title = linkNode.textContent().replace(WHITESPACE_REGEX, " ").trim()
                            val href = linkNode.attr("href")?.trim()
                            if (title.isNotEmpty() && !href.isNullOrEmpty()) {
                                val pos = resolveHrefToPosition(
                                    baseDir = navDir,
                                    rawHref = href,
                                    chapterStartMap = chapterStartMap,
                                    chapterAnchorMap = chapterAnchorMap,
                                    maxBlockIndex = maxBlockIndex,
                                )
                                if (pos != null) {
                                    out.add(
                                        TocEntry(
                                            title = title,
                                            blockIndex = pos.blockIndex,
                                            charOffset = pos.charOffset,
                                            depth = depth,
                                        ),
                                    )
                                }
                            }
                        }
                        for (sub in child.children) {
                            if (sub.localName == "ol" || sub.localName == "ul") {
                                walkList(sub, depth + 1)
                            }
                        }
                    }
                    else -> walkList(child, depth)
                }
            }
        }
        walkList(tocNav, 0)
        return out
    }

    private fun parseEpub2NcxToc(
        ncxXml: String,
        ncxDir: String,
        chapterStartMap: Map<String, AnchorPosition>,
        chapterAnchorMap: Map<String, AnchorPosition>,
        maxBlockIndex: Int,
    ): List<TocEntry> {
        val roots = XmlLite.parseTree(ncxXml)
        val navMap = roots.firstNotNullOfOrNull { root ->
            if (root.localName == "navmap") root else root.findFirstDescendant { it.localName == "navmap" }
        } ?: return emptyList()

        val out = ArrayList<TocEntry>()
        fun walkNavPoint(point: XmlNode, depth: Int) {
            if (out.size >= EpubParser.MAX_TOC_ENTRIES) return
            val labelNode = point.children.firstOrNull { it.localName == "navlabel" }
            val labelText = (
                labelNode?.findFirstDescendant { it.localName == "text" }?.textContent()
                    ?: labelNode?.textContent()
                )?.replace(WHITESPACE_REGEX, " ")?.trim()
            val contentSrc = point.children.firstOrNull { it.localName == "content" }?.attr("src")?.trim()

            if (!labelText.isNullOrEmpty() && !contentSrc.isNullOrEmpty()) {
                val pos = resolveHrefToPosition(
                    baseDir = ncxDir,
                    rawHref = contentSrc,
                    chapterStartMap = chapterStartMap,
                    chapterAnchorMap = chapterAnchorMap,
                    maxBlockIndex = maxBlockIndex,
                )
                if (pos != null) {
                    out.add(
                        TocEntry(
                            title = labelText,
                            blockIndex = pos.blockIndex,
                            charOffset = pos.charOffset,
                            depth = depth,
                        ),
                    )
                }
            }
            for (child in point.children) {
                if (child.localName == "navpoint") {
                    walkNavPoint(child, depth + 1)
                }
            }
        }

        for (child in navMap.children) {
            if (child.localName == "navpoint") {
                walkNavPoint(child, 0)
            }
        }
        return out
    }

    private fun resolveHrefToPosition(
        baseDir: String,
        rawHref: String,
        chapterStartMap: Map<String, AnchorPosition>,
        chapterAnchorMap: Map<String, AnchorPosition>,
        maxBlockIndex: Int,
    ): AnchorPosition? {
        val clean = HtmlEntities.decode(rawHref.trim())
        val hashIdx = clean.indexOf('#')
        val pathPart = if (hashIdx >= 0) clean.substring(0, hashIdx) else clean
        val fragment = if (hashIdx >= 0) EpubParser.decodeUrlComponent(clean.substring(hashIdx + 1)).trim() else null

        val targetZipPath = EpubParser.resolveRelativeZipPath(
            baseDir,
            stripFragmentAndQuery(EpubParser.decodeUrlComponent(pathPart)),
        )
        if (targetZipPath.isEmpty()) return null

        if (!fragment.isNullOrEmpty()) {
            val exact = chapterAnchorMap["$targetZipPath#$fragment"]
                ?: chapterAnchorMap["${targetZipPath.lowercase()}#$fragment"]
            if (exact != null) {
                return exact.copy(blockIndex = exact.blockIndex.coerceIn(0, maxBlockIndex))
            }
        }

        val chapterStart = chapterStartMap[targetZipPath]
            ?: chapterStartMap[targetZipPath.lowercase()]
        return chapterStart?.copy(blockIndex = chapterStart.blockIndex.coerceIn(0, maxBlockIndex))
    }

    private fun extractIsbnCandidate(raw: String, attrs: Map<String, String>): String? {
        val scheme = attrs.entries.firstOrNull { it.key.endsWith("scheme") }?.value?.lowercase().orEmpty()
        val stripped = raw.removePrefix("urn:isbn:").removePrefix("URN:ISBN:")
            .replace("-", "")
            .replace(" ", "")
            .trim()
        val isIsbn13 = stripped.length == 13 && stripped.all(Char::isDigit) &&
            (stripped.startsWith("978") || stripped.startsWith("979"))
        val isIsbn10 = stripped.length == 10 &&
            stripped.substring(0, 9).all(Char::isDigit) &&
            (stripped[9].isDigit() || stripped[9] == 'X' || stripped[9] == 'x')
        return if (isIsbn13 || (isIsbn10 && (scheme.contains("isbn") || raw.contains("isbn", ignoreCase = true)))) {
            stripped.uppercase()
        } else {
            null
        }
    }
}
