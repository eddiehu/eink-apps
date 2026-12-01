package com.epod.reader.engine

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.common.HtmlEntities
import com.epod.reader.backends.common.PlainTextSanitizer
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

data class EpubSeriesMetadata(
    val seriesName: String,
    val seriesIndex: Float?,
)

data class EpubParseResult(
    val document: ParsedDocument,
    val isbn: String?,
    val extractedCoverFile: File?,
    val seriesMetadata: EpubSeriesMetadata? = null,
)

object EpubParser {

    private const val MAX_SINGLE_ASSET_BYTES = 16L * 1024L * 1024L
    private const val MAX_TOTAL_EXTRACTED_BYTES = 64L * 1024L * 1024L
    private const val MAX_XHTML_BYTES = 8 * 1024 * 1024
    private const val MAX_SPINE_ITEMS = 2_000
    private const val MAX_TOTAL_SPINE_XHTML_BYTES = 48L * 1024L * 1024L
    internal const val MAX_ZIP_ENTRIES = 25_000
    internal const val MAX_ZIP_ENTRY_NAME_CHARS = 1_024
    internal const val MAX_TOC_ENTRIES = 4_096
    private const val MONOCHROME_PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX

    fun parse(
        docId: String,
        epubFile: File,
        assetCacheRootDir: File,
        fallbackTitle: String? = null,
        fallbackAuthor: String? = null,
        imagePostProcessor: ((File) -> File?)? = null,
        preferredImageSuffix: String = MONOCHROME_PNG_SUFFIX,
    ): EpubParseResult {
        val docAssetDir = SafeKey.resolveChildDir(assetCacheRootDir, docId)
        docAssetDir.mkdirs()
        val canonicalAssetRoot = docAssetDir.canonicalPath

        ZipFile(epubFile).use { zip ->
            val entryIndex = ZipEntryIndex(zip)

            // 1. Locate OPF package file via META-INF/container.xml (or fallback scan)
            val opfPath = findOpfPath(entryIndex)
                ?: throw IllegalArgumentException("No OPF package document found in EPUB: ${epubFile.name}")
            val opfXml = entryIndex.readUtf8Text(opfPath, MAX_XHTML_BYTES)
                ?: throw IllegalArgumentException("Cannot read OPF package at $opfPath")
            val opfDir = parentZipDir(opfPath)

            // 2. Parse OPF metadata, manifest, and spine
            val opfData = parseOpfPackage(opfXml, opfDir)
            val resolvedTitle = opfData.title?.takeIf { it.isNotBlank() }
                ?: fallbackTitle?.takeIf { it.isNotBlank() }
                ?: epubFile.nameWithoutExtension
            val resolvedAuthor = opfData.creator?.takeIf { it.isNotBlank() }
                ?: fallbackAuthor?.takeIf { it.isNotBlank() }

            var totalExtractedBytes = 0L
            val extractedAssetsCache = HashMap<String, ResolvedImageAsset>()

            fun extractImageEntry(zipPath: String): ResolvedImageAsset? {
                val normalized = normalizeZipPath(zipPath)
                if (normalized.isEmpty()) return null
                extractedAssetsCache[normalized]?.let { return it }

                val entry = entryIndex.find(normalized) ?: return null
                if (entry.isDirectory) return null
                if (entry.size > MAX_SINGLE_ASSET_BYTES) return null

                val safeRelPath = normalized.split('/')
                    .filter { it.isNotEmpty() && it != "." && it != ".." }
                    .joinToString("_") { seg ->
                        seg.replace(UNSAFE_FILENAME_REGEX, "_")
                    }
                    .takeLast(120)
                    .ifEmpty { "asset.bin" }

                val outFile = File(docAssetDir, safeRelPath)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith("$canonicalAssetRoot${File.separator}")) {
                    throw SecurityException("Zip-slip path rejected: $zipPath")
                }

                val siblingPng = File(outFile.parentFile, "${outFile.nameWithoutExtension}$preferredImageSuffix")
                val siblingCanonical = siblingPng.canonicalPath
                val useExistingSibling = siblingCanonical.startsWith("$canonicalAssetRoot${File.separator}") &&
                    siblingPng.exists() && siblingPng.length() > 0L

                val finalFile = if (useExistingSibling) {
                    siblingPng
                } else {
                    if (!outFile.exists() || outFile.length() == 0L) {
                        var copied = 0L
                        var overflowed = false
                        zip.getInputStream(entry).use { input ->
                            FileOutputStream(outFile).use { fos ->
                                val buf = ByteArray(8_192)
                                while (true) {
                                    val r = input.read(buf)
                                    if (r < 0) break
                                    copied += r
                                    if (copied > MAX_SINGLE_ASSET_BYTES ||
                                        (totalExtractedBytes + copied) > MAX_TOTAL_EXTRACTED_BYTES
                                    ) {
                                        overflowed = true
                                        break
                                    }
                                    fos.write(buf, 0, r)
                                }
                                if (!overflowed) {
                                    fos.flush()
                                }
                            }
                        }
                        if (overflowed) {
                            outFile.delete()
                            return null
                        }
                        totalExtractedBytes += copied
                    }
                    imagePostProcessor?.invoke(outFile) ?: outFile
                }

                val dims = ImageHeaderSniffer.sniffFile(finalFile)
                val isAnimated = when {
                    outFile.exists() -> GifFirstFrameExtractor.isAnimatedFile(outFile)
                    useExistingSibling -> false
                    else -> GifFirstFrameExtractor.isAnimatedFile(finalFile) ||
                        GifFirstFrameExtractor.isLikelyAnimatedUrl(normalized)
                }
                val asset = ResolvedImageAsset(
                    resolvedSrc = normalized,
                    localPath = finalFile.absolutePath,
                    intrinsicWidth = dims?.first ?: 0,
                    intrinsicHeight = dims?.second ?: 0,
                    isAnimated = isAnimated,
                )
                extractedAssetsCache[normalized] = asset
                return asset
            }

            // 3. Resolve & extract cover image if present
            val coverZipPath = resolveCoverZipPath(opfData, entryIndex)
            val extractedCoverFile = coverZipPath?.let { path ->
                extractImageEntry(path)?.localPath?.let(::File)?.takeIf { it.exists() }
            }

            // 4. Parse spine chapters in reading order
            val allBlocks = ArrayList<DocBlock>()
            val chapterStartMap = LinkedHashMap<String, AnchorPosition>()
            val chapterAnchorMap = LinkedHashMap<String, AnchorPosition>()
            val fallbackHeadingToc = ArrayList<TocEntry>()
            val allInternalLinks = ArrayList<RawInternalLink>()
            val allAnchorScopes = LinkedHashMap<String, AnchorBlockScope>()
            val allOutOfFlowTargets = LinkedHashMap<String, OutOfFlowNoteTarget>()
            val allFootnoteContainerBlocks = HashSet<Int>()
            val linearParsedPaths = HashSet<String>()

            var processedSpineItems = 0
            var totalSpineXhtmlBytes = 0L
            val parsedCssCache = HashMap<String, EpubCssStylesheet>()
            var totalCssBytes = 0L

            fun resolveChapterImage(chapterDir: String, rawImgSrc: String): ResolvedImageAsset? =
                if (rawImgSrc.startsWith("http://", ignoreCase = true) ||
                    rawImgSrc.startsWith("https://", ignoreCase = true) ||
                    rawImgSrc.startsWith("data:", ignoreCase = true)
                ) {
                    null
                } else {
                    val cleanHref = stripFragmentAndQuery(decodeUrlComponent(rawImgSrc))
                    val imgZipPath = resolveRelativeZipPath(chapterDir, cleanHref)
                    extractImageEntry(imgZipPath)
                }

            for (spineIdRef in opfData.spineIdRefs) {
                if (processedSpineItems >= MAX_SPINE_ITEMS || totalSpineXhtmlBytes >= MAX_TOTAL_SPINE_XHTML_BYTES) {
                    break
                }
                val item = opfData.manifestById[spineIdRef] ?: continue
                if (!item.isHtmlLike()) continue
                processedSpineItems++
                val chapterPath = item.zipPath
                linearParsedPaths.add(chapterPath.lowercase())
                val remainingBudget = (MAX_TOTAL_SPINE_XHTML_BYTES - totalSpineXhtmlBytes)
                    .coerceAtMost(MAX_XHTML_BYTES.toLong())
                    .toInt()
                if (remainingBudget <= 0) break
                val (rawChapterHtml, chapterBytes) = entryIndex.readUtf8TextAndSize(chapterPath, remainingBudget)
                    ?: continue
                totalSpineXhtmlBytes += chapterBytes
                val chapterHtml = unwrapSvgCoverImages(rawChapterHtml)
                val chapterDir = parentZipDir(chapterPath)
                val (chapterStylesheet, consumedCssBytes) = extractChapterStylesheet(
                    chapterHtml = chapterHtml,
                    chapterDir = chapterDir,
                    entryIndex = entryIndex,
                    parsedCssCache = parsedCssCache,
                    remainingTotalCssBudget = (EpubCssParser.MAX_TOTAL_CSS_BYTES.toLong() - totalCssBytes)
                        .coerceAtLeast(0L),
                )
                totalCssBytes += consumedCssBytes

                val parsedChapter = HtmlBlockParser.parseBlocks(
                    html = chapterHtml,
                    cssStylesheet = chapterStylesheet,
                    chapterZipPath = chapterPath,
                ) { rawImgSrc ->
                    resolveChapterImage(chapterDir, rawImgSrc)
                }

                if (allBlocks.isNotEmpty() && parsedChapter.blocks.isNotEmpty()) {
                    allBlocks.add(DocBlock.PageBreak)
                }

                val baseBlockIdx = allBlocks.size
                chapterStartMap[chapterPath] = AnchorPosition(baseBlockIdx, 0)
                chapterStartMap[chapterPath.lowercase()] = AnchorPosition(baseBlockIdx, 0)

                allBlocks.addAll(parsedChapter.blocks)
                for ((anchorId, localPos) in parsedChapter.anchors) {
                    val globalPos = AnchorPosition(
                        blockIndex = baseBlockIdx + localPos.blockIndex,
                        charOffset = localPos.charOffset,
                    )
                    chapterAnchorMap["$chapterPath#$anchorId"] = globalPos
                    chapterAnchorMap["${chapterPath.lowercase()}#$anchorId"] = globalPos
                }
                for (lk in parsedChapter.internalLinks) {
                    allInternalLinks.add(lk.copy(blockIndex = baseBlockIdx + lk.blockIndex))
                }
                for ((scopeId, scope) in parsedChapter.anchorScopes) {
                    val shiftedScope = scope.copy(
                        startBlockIndex = baseBlockIdx + scope.startBlockIndex,
                        endBlockIndexExclusive = baseBlockIdx + scope.endBlockIndexExclusive,
                    )
                    allAnchorScopes["$chapterPath#$scopeId"] = shiftedScope
                    allAnchorScopes["${chapterPath.lowercase()}#$scopeId"] = shiftedScope
                }
                for ((asideId, aside) in parsedChapter.asideFootnotes) {
                    val target = OutOfFlowNoteTarget(
                        blocks = aside.blocks,
                        startBlockIndex = 0,
                        endBlockIndexExclusive = aside.blocks.size,
                        internalLinks = aside.internalLinks,
                        isExplicitFootnote = aside.isExplicitFootnote,
                        insideFootnotesContainer = true,
                    )
                    allOutOfFlowTargets["$chapterPath#$asideId"] = target
                    allOutOfFlowTargets["${chapterPath.lowercase()}#$asideId"] = target
                }
                for (localIdx in parsedChapter.footnoteContainerBlockIndices) {
                    allFootnoteContainerBlocks.add(baseBlockIdx + localIdx)
                }
                for (h in parsedChapter.headingsToc) {
                    if (fallbackHeadingToc.size >= MAX_TOC_ENTRIES) break
                    fallbackHeadingToc.add(
                        h.copy(blockIndex = baseBlockIdx + h.blockIndex),
                    )
                }
            }

            // 4b. Parse referenced non-linear / out-of-spine XHTML endnote chapters for popup-only lookup
            if (allInternalLinks.isNotEmpty()) {
                val htmlManifestByLowerPath = HashMap<String, ManifestItem>()
                for (item in opfData.manifestById.values) {
                    if (item.isHtmlLike()) {
                        htmlManifestByLowerPath.putIfAbsent(item.zipPath.lowercase(), item)
                    }
                }
                val nonLinearQueue = LinkedHashMap<String, ManifestItem>()
                for (lk in allInternalLinks) {
                    val hashIdx = lk.targetKey.indexOf('#')
                    if (hashIdx <= 0) continue
                    val targetZip = lk.targetKey.substring(0, hashIdx)
                    val lowerZip = targetZip.lowercase()
                    if (lowerZip in linearParsedPaths) continue
                    val item = htmlManifestByLowerPath[lowerZip] ?: continue
                    nonLinearQueue.putIfAbsent(item.zipPath, item)
                }
                for ((notePath, item) in nonLinearQueue) {
                    if (processedSpineItems >= MAX_SPINE_ITEMS || totalSpineXhtmlBytes >= MAX_TOTAL_SPINE_XHTML_BYTES) {
                        break
                    }
                    processedSpineItems++
                    val remainingBudget = (MAX_TOTAL_SPINE_XHTML_BYTES - totalSpineXhtmlBytes)
                        .coerceAtMost(MAX_XHTML_BYTES.toLong())
                        .toInt()
                    if (remainingBudget <= 0) break
                    val (rawNoteHtml, noteBytes) = entryIndex.readUtf8TextAndSize(item.zipPath, remainingBudget)
                        ?: continue
                    totalSpineXhtmlBytes += noteBytes
                    val noteHtml = unwrapSvgCoverImages(rawNoteHtml)
                    val noteDir = parentZipDir(notePath)
                    val (noteStylesheet, consumedCssBytes) = extractChapterStylesheet(
                        chapterHtml = noteHtml,
                        chapterDir = noteDir,
                        entryIndex = entryIndex,
                        parsedCssCache = parsedCssCache,
                        remainingTotalCssBudget = (EpubCssParser.MAX_TOTAL_CSS_BYTES.toLong() - totalCssBytes)
                            .coerceAtLeast(0L),
                    )
                    totalCssBytes += consumedCssBytes

                    val parsedNote = HtmlBlockParser.parseBlocks(
                        html = noteHtml,
                        cssStylesheet = noteStylesheet,
                        chapterZipPath = notePath,
                    ) { rawImgSrc ->
                        resolveChapterImage(noteDir, rawImgSrc)
                    }
                    for ((asideId, aside) in parsedNote.asideFootnotes) {
                        val target = OutOfFlowNoteTarget(
                            blocks = aside.blocks,
                            startBlockIndex = 0,
                            endBlockIndexExclusive = aside.blocks.size,
                            internalLinks = aside.internalLinks,
                            isExplicitFootnote = aside.isExplicitFootnote,
                            insideFootnotesContainer = true,
                        )
                        allOutOfFlowTargets["$notePath#$asideId"] = target
                        allOutOfFlowTargets["${notePath.lowercase()}#$asideId"] = target
                    }
                    for ((scopeId, scope) in parsedNote.anchorScopes) {
                        val keyExact = "$notePath#$scopeId"
                        val keyLower = "${notePath.lowercase()}#$scopeId"
                        if (!allOutOfFlowTargets.containsKey(keyExact) &&
                            !HtmlFootnoteExtractor.isBroadWrapperScopePublic(parsedNote.blocks, scope, parsedNote.anchorScopes)
                        ) {
                            val target = OutOfFlowNoteTarget(
                                blocks = parsedNote.blocks,
                                startBlockIndex = scope.startBlockIndex,
                                endBlockIndexExclusive = scope.endBlockIndexExclusive,
                                internalLinks = parsedNote.internalLinks,
                                isExplicitFootnote = scope.isExplicitFootnote || item.id in opfData.nonLinearSpineIdRefs,
                                insideFootnotesContainer = true,
                            )
                            allOutOfFlowTargets[keyExact] = target
                            allOutOfFlowTargets[keyLower] = target
                        }
                    }
                    for ((anchorId, pos) in parsedNote.anchors) {
                        val keyExact = "$notePath#$anchorId"
                        val keyLower = "${notePath.lowercase()}#$anchorId"
                        if (!allOutOfFlowTargets.containsKey(keyExact) && pos.blockIndex in parsedNote.blocks.indices) {
                            val target = OutOfFlowNoteTarget(
                                blocks = parsedNote.blocks,
                                startBlockIndex = pos.blockIndex,
                                endBlockIndexExclusive = (pos.blockIndex + 1).coerceAtMost(parsedNote.blocks.size),
                                internalLinks = parsedNote.internalLinks,
                                isExplicitFootnote = true,
                                insideFootnotesContainer = true,
                            )
                            allOutOfFlowTargets[keyExact] = target
                            allOutOfFlowTargets[keyLower] = target
                        }
                    }
                }
            }

            val resolvedFootnotes = HtmlFootnoteExtractor.resolveEpubFootnotes(
                blocks = allBlocks,
                internalLinks = allInternalLinks,
                anchors = chapterAnchorMap,
                anchorScopes = allAnchorScopes,
                outOfFlowTargets = allOutOfFlowTargets,
                footnoteContainerBlockIndices = allFootnoteContainerBlocks,
            )

            val finalBlocks = resolvedFootnotes.blocks
            val maxBlockIdx = (finalBlocks.size - 1).coerceAtLeast(0)
            for ((chPath, startPos) in chapterStartMap.entries.toList()) {
                chapterStartMap[chPath] = startPos.copy(
                    blockIndex = startPos.blockIndex.coerceIn(0, maxBlockIdx),
                )
            }

            // 5. Resolve TOC: EPUB3 <nav epub:type="toc"> -> EPUB2 .ncx -> Spine headings
            val resolvedToc = resolveToc(
                opfData = opfData,
                entryIndex = entryIndex,
                chapterStartMap = chapterStartMap,
                chapterAnchorMap = chapterAnchorMap,
                maxBlockIndex = maxBlockIdx,
            ).ifEmpty { fallbackHeadingToc }

            val document = ParsedDocument.create(
                docId = docId,
                title = resolvedTitle,
                author = resolvedAuthor,
                blocks = finalBlocks,
                toc = resolvedToc,
                footnotes = resolvedFootnotes.footnotes,
            )
            return EpubParseResult(
                document = document,
                isbn = opfData.isbn,
                extractedCoverFile = extractedCoverFile,
                seriesMetadata = opfData.seriesMetadata,
            )
        }
    }

    fun extractSeriesMetadata(epubFile: File): EpubSeriesMetadata? = runCatching {
        ZipFile(epubFile).use { zip ->
            val entryIndex = ZipEntryIndex(zip)
            val opfPath = findOpfPath(entryIndex) ?: return null
            val opfXml = entryIndex.readUtf8Text(opfPath, MAX_XHTML_BYTES) ?: return null
            parseOpfSeriesMetadata(opfXml)
        }
    }.getOrNull()

    fun parseOpfSeriesMetadata(opfXml: String): EpubSeriesMetadata =
        extractSeriesMetadataFromTree(XmlLite.parseTree(opfXml))

    internal fun findOpfPathInContainerXml(containerXml: String): String? {
        val rootFileTag = XmlLite.parseElements(containerXml)
            .firstOrNull { it.localName == "rootfile" && !it.isClosing }
        val fullPath = rootFileTag?.attr("full-path")?.trim() ?: return null
        if (fullPath.isEmpty()) return null
        return normalizeZipPath(decodeUrlComponent(fullPath))
    }

    internal fun decodeUtf8StrippingBom(bytes: ByteArray): String =
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        } else {
            String(bytes, StandardCharsets.UTF_8)
        }

    fun extractCoverOnly(
        docId: String,
        epubFile: File,
        assetCacheRootDir: File,
        imagePostProcessor: ((File) -> File?)? = null,
    ): File? = runCatching {
        val docAssetDir = SafeKey.resolveChildDir(assetCacheRootDir, docId)
        docAssetDir.mkdirs()
        val canonicalRoot = docAssetDir.canonicalPath
        ZipFile(epubFile).use { zip ->
            val entryIndex = ZipEntryIndex(zip)
            val opfPath = findOpfPath(entryIndex) ?: return null
            val opfXml = entryIndex.readUtf8Text(opfPath, MAX_XHTML_BYTES) ?: return null
            val opfData = parseOpfPackage(opfXml, parentZipDir(opfPath))
            val coverPath = resolveCoverZipPath(opfData, entryIndex) ?: return null
            val entry = entryIndex.find(coverPath) ?: return null
            if (entry.isDirectory || entry.size > MAX_SINGLE_ASSET_BYTES) return null

            val ext = coverPath.substringAfterLast('/')
                .substringAfterLast('.', "img")
                .lowercase()
                .filter { it in 'a'..'z' || it in '0'..'9' }
                .take(5)
                .ifEmpty { "img" }
            val outFile = File(docAssetDir, "cover.$ext")
            if (!outFile.canonicalPath.startsWith("$canonicalRoot${File.separator}")) return null
            var copied = 0L
            var overflowed = false
            zip.getInputStream(entry).use { input ->
                FileOutputStream(outFile).use { fos ->
                    val buf = ByteArray(8_192)
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        copied += r
                        if (copied > MAX_SINGLE_ASSET_BYTES) {
                            overflowed = true
                            break
                        }
                        fos.write(buf, 0, r)
                    }
                    if (!overflowed) {
                        fos.flush()
                    }
                }
            }
            if (overflowed || copied <= 0L) {
                outFile.delete()
                return null
            }
            imagePostProcessor?.invoke(outFile) ?: outFile
        }
    }.getOrNull()

    private fun findOpfPath(index: ZipEntryIndex): String? {
        val containerXml = index.readUtf8Text("META-INF/container.xml", 256 * 1024)
        if (containerXml != null) {
            val normalized = findOpfPathInContainerXml(containerXml)
            if (normalized != null && index.find(normalized) != null) return normalized
        }
        return index.firstOpfPath
    }

    private fun parseOpfPackage(opfXml: String, opfDir: String): OpfPackageData {
        var title: String? = null
        var creator: String? = null
        var isbn: String? = null
        var metaCoverId: String? = null
        var spineTocId: String? = null
        val manifestById = LinkedHashMap<String, ManifestItem>()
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
                        val cleanHref = stripFragmentAndQuery(decodeUrlComponent(href))
                        val zipPath = resolveRelativeZipPath(opfDir, cleanHref)
                        val mediaType = node.attr("media-type")?.trim()?.lowercase().orEmpty()
                        val properties = node.attr("properties")
                            ?.trim()
                            ?.lowercase()
                            ?.split(WHITESPACE_REGEX)
                            ?.filter { it.isNotEmpty() }
                            ?.toSet()
                            .orEmpty()
                        manifestById[id] = ManifestItem(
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
        return OpfPackageData(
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

    private fun extractSeriesMetadataFromTree(roots: List<XmlNode>): EpubSeriesMetadata {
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

    private fun parseValidSeriesIndex(raw: String?): Float? {
        val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val value = cleaned.toFloatOrNull() ?: return null
        return value.takeIf { it.isFinite() && it >= 0f }
    }

    private fun resolveCoverZipPath(opfData: OpfPackageData, index: ZipEntryIndex): String? {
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

    private fun extractFirstImageFromHtmlWrapper(htmlZipPath: String, index: ZipEntryIndex): String? {
        val html = index.readUtf8Text(htmlZipPath, 512 * 1024) ?: return null
        val dir = parentZipDir(htmlZipPath)
        for (el in XmlLite.parseElements(html)) {
            if (!el.isClosing && (el.localName == "img" || el.localName == "image")) {
                val rawHref = el.attr("src") ?: el.attr("href") ?: el.attr("xlink:href")
                if (!rawHref.isNullOrBlank()) {
                    val resolved = resolveRelativeZipPath(dir, stripFragmentAndQuery(decodeUrlComponent(rawHref)))
                    if (index.find(resolved) != null) return resolved
                }
            }
        }
        return null
    }

    private fun resolveToc(
        opfData: OpfPackageData,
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
                    navDir = parentZipDir(navItem.zipPath),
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
                    ncxDir = parentZipDir(ncxItem.zipPath),
                    chapterStartMap = chapterStartMap,
                    chapterAnchorMap = chapterAnchorMap,
                    maxBlockIndex = maxBlockIndex,
                )
                if (ncxEntries.isNotEmpty()) return ncxEntries
            }
        }

        return emptyList()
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
            if (out.size >= MAX_TOC_ENTRIES) return
            for (child in node.children) {
                if (out.size >= MAX_TOC_ENTRIES) return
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
            if (out.size >= MAX_TOC_ENTRIES) return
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

    private fun extractChapterStylesheet(
        chapterHtml: String,
        chapterDir: String,
        entryIndex: ZipEntryIndex,
        parsedCssCache: MutableMap<String, EpubCssStylesheet>,
        remainingTotalCssBudget: Long,
    ): Pair<EpubCssStylesheet, Long> {
        if (!chapterHtml.contains("<link", ignoreCase = true) &&
            !chapterHtml.contains("<style", ignoreCase = true)
        ) {
            return EpubCssStylesheet.EMPTY to 0L
        }
        val headCloseIdx = chapterHtml.indexOf("</head", ignoreCase = true)
        val scanHtml = if (headCloseIdx >= 0) {
            val headCloseEnd = chapterHtml.indexOf('>', startIndex = headCloseIdx)
            val sliceEnd = if (headCloseEnd >= 0) headCloseEnd + 1 else headCloseIdx + 6
            if (chapterHtml.indexOf("<style", startIndex = sliceEnd, ignoreCase = true) < 0) {
                chapterHtml.substring(0, sliceEnd)
            } else {
                chapterHtml
            }
        } else {
            chapterHtml
        }

        val sheets = ArrayList<EpubCssStylesheet>(4)
        var consumedBytes = 0L
        var accumulatedRules = 0
        var inStyleTag = false
        val styleBuffer = StringBuilder()

        fun appendBoundedSheet(sheet: EpubCssStylesheet) {
            if (sheet.ruleCount <= 0) return
            val headroom = EpubCssParser.MAX_RULES_PER_STYLESHEET - accumulatedRules
            if (headroom <= 0) return
            if (sheet.ruleCount <= headroom) {
                sheets.add(sheet)
                accumulatedRules += sheet.ruleCount
            } else {
                sheets.add(EpubCssStylesheet(sheet.rules.subList(0, headroom).toList()))
                accumulatedRules += headroom
            }
        }

        fun appendStyleChunk(rawChunk: String, decodeEntities: Boolean) {
            if (accumulatedRules >= EpubCssParser.MAX_RULES_PER_STYLESHEET) return
            val budgetChars = (remainingTotalCssBudget - consumedBytes)
                .coerceAtMost(EpubCssParser.MAX_SINGLE_CSS_BYTES.toLong())
                .toInt()
            val remainingChars = budgetChars - styleBuffer.length
            if (remainingChars <= 0) return
            val decoded = if (decodeEntities) HtmlEntities.decode(rawChunk) else rawChunk
            if (decoded.isEmpty()) return
            styleBuffer.append(
                if (decoded.length > remainingChars) decoded.substring(0, remainingChars) else decoded,
            )
        }

        MarkupTokenizer.tokenize(
            input = scanHtml,
            rawTextTags = MarkupTokenizer.HTML_RAW_TEXT_TAGS,
            voidTags = MarkupTokenizer.HTML_VOID_TAGS,
            allowDotInTagName = false,
            decodeEntities = false,
            emitStrayLtAsText = false,
        ) { token ->
            if (accumulatedRules >= EpubCssParser.MAX_RULES_PER_STYLESHEET) return@tokenize
            when (token) {
                is MarkupToken.Text -> if (inStyleTag) {
                    appendStyleChunk(token.text, decodeEntities = true)
                }
                is MarkupToken.CData -> if (inStyleTag) {
                    appendStyleChunk(token.content, decodeEntities = false)
                }
                is MarkupToken.Tag -> {
                    val tag = token.localName
                    if (!token.isClosing) {
                        if (tag == "style" && !token.isSelfClosing) {
                            styleBuffer.setLength(0)
                            inStyleTag = (remainingTotalCssBudget - consumedBytes) > 0L
                        } else if (tag == "link") {
                            val rel = token.attrs["rel"]?.let(HtmlEntities::decode)?.lowercase().orEmpty()
                            val type = token.attrs["type"]?.let(HtmlEntities::decode)?.lowercase().orEmpty()
                            val href = token.attrs["href"]?.let(HtmlEntities::decode)?.trim().orEmpty()
                            val isCssLink = href.isNotEmpty() &&
                                !href.startsWith("http://", ignoreCase = true) &&
                                !href.startsWith("https://", ignoreCase = true) &&
                                !href.startsWith("data:", ignoreCase = true) &&
                                (
                                    "stylesheet" in rel ||
                                        type == "text/css" ||
                                        stripFragmentAndQuery(href).endsWith(".css", ignoreCase = true)
                                    )
                            if (isCssLink) {
                                val cleanHref = stripFragmentAndQuery(decodeUrlComponent(href))
                                val cssZipPath = normalizeZipPath(resolveRelativeZipPath(chapterDir, cleanHref))
                                if (cssZipPath.isNotEmpty()) {
                                    val cached = parsedCssCache[cssZipPath]
                                    if (cached != null) {
                                        appendBoundedSheet(cached)
                                    } else {
                                        val budget = (remainingTotalCssBudget - consumedBytes)
                                            .coerceAtMost(EpubCssParser.MAX_SINGLE_CSS_BYTES.toLong())
                                            .toInt()
                                        if (budget > 0) {
                                            val read = entryIndex.readUtf8TextAndSize(cssZipPath, budget)
                                            if (read != null) {
                                                consumedBytes += read.second
                                                val parsed = EpubCssParser.parse(read.first)
                                                parsedCssCache[cssZipPath] = parsed
                                                appendBoundedSheet(parsed)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (tag == "style" && inStyleTag) {
                        inStyleTag = false
                        if (styleBuffer.isNotEmpty()) {
                            val remainingBudget = (remainingTotalCssBudget - consumedBytes).coerceAtLeast(0L)
                            if (remainingBudget > 0L && accumulatedRules < EpubCssParser.MAX_RULES_PER_STYLESHEET) {
                                val rawText = styleBuffer.toString()
                                val rawBytes = rawText.toByteArray(StandardCharsets.UTF_8)
                                val maxAllowedBytes = minOf(
                                    remainingBudget,
                                    EpubCssParser.MAX_SINGLE_CSS_BYTES.toLong(),
                                ).toInt()
                                val boundedCssText = if (rawBytes.size > maxAllowedBytes) {
                                    consumedBytes += maxAllowedBytes.toLong()
                                    String(rawBytes, 0, maxAllowedBytes, StandardCharsets.UTF_8)
                                } else {
                                    consumedBytes += rawBytes.size.toLong()
                                    rawText
                                }
                                appendBoundedSheet(EpubCssParser.parse(boundedCssText))
                            }
                            styleBuffer.setLength(0)
                        }
                    }
                }
            }
        }
        if (sheets.isEmpty()) return EpubCssStylesheet.EMPTY to consumedBytes
        return EpubCssStylesheet.merge(sheets) to consumedBytes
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
        val fragment = if (hashIdx >= 0) decodeUrlComponent(clean.substring(hashIdx + 1)).trim() else null

        val targetZipPath = resolveRelativeZipPath(baseDir, stripFragmentAndQuery(decodeUrlComponent(pathPart)))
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

    internal fun unwrapSvgCoverImages(html: String): String {
        val firstSvg = findSvgTag(html, startIndex = 0, isClosing = false)
        if (firstSvg < 0) return html

        val len = html.length
        val out = StringBuilder(len)
        var cursor = 0
        var svgStart = firstSvg

        while (svgStart >= 0 && svgStart < len) {
            if (svgStart > cursor) {
                out.append(html, cursor, svgStart)
            }
            val openTagEndInfo = findTagEndRespectingQuotes(html, svgStart + 4)
            if (openTagEndInfo == null) {
                out.append(html, svgStart, len)
                return out.toString()
            }
            val (openTagEnd, isSelfClosing) = openTagEndInfo
            if (isSelfClosing) {
                out.append(html, svgStart, openTagEnd)
                cursor = openTagEnd
                svgStart = findSvgTag(html, startIndex = cursor, isClosing = false)
                continue
            }

            val closeSvgStart = findSvgTag(html, startIndex = openTagEnd, isClosing = true)
            if (closeSvgStart < 0) {
                out.append(html, svgStart, len)
                return out.toString()
            }
            val closeTagEndInfo = findTagEndRespectingQuotes(html, closeSvgStart + 5)
            if (closeTagEndInfo == null) {
                out.append(html, svgStart, len)
                return out.toString()
            }
            val closeTagEnd = closeTagEndInfo.first
            val svgBlock = html.substring(svgStart, closeTagEnd)

            val imageHref = if (svgBlock.contains("<image", ignoreCase = true)) {
                XmlLite.parseElements(svgBlock).firstNotNullOfOrNull { el ->
                    if (!el.isClosing && el.localName == "image") {
                        (el.attr("href") ?: el.attr("xlink:href"))?.trim()?.takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                }
            } else {
                null
            }

            if (imageHref != null) {
                val escapedSrc = imageHref
                    .replace("&", "&amp;")
                    .replace("\"", "&quot;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                out.append("<img src=\"").append(escapedSrc).append("\" />")
            } else {
                out.append(svgBlock)
            }

            cursor = closeTagEnd
            svgStart = findSvgTag(html, startIndex = cursor, isClosing = false)
        }

        if (cursor < len) {
            out.append(html, cursor, len)
        }
        return out.toString()
    }

    private fun findSvgTag(html: String, startIndex: Int, isClosing: Boolean): Int {
        val needle = if (isClosing) "</svg" else "<svg"
        val needleLen = needle.length
        var pos = startIndex
        val len = html.length
        while (pos < len) {
            val idx = html.indexOf(needle, startIndex = pos, ignoreCase = true)
            if (idx < 0) return -1
            val after = idx + needleLen
            if (after < len) {
                val nextCh = html[after]
                if (nextCh.isWhitespace() || nextCh == '>' || (!isClosing && nextCh == '/')) {
                    return idx
                }
            }
            pos = idx + 1
        }
        return -1
    }

    private fun findTagEndRespectingQuotes(html: String, startIndex: Int): Pair<Int, Boolean>? {
        val len = html.length
        var i = startIndex
        var activeQuote: Char = '\u0000'
        var lastNonWs: Char = '\u0000'
        while (i < len) {
            val ch = html[i]
            if (activeQuote != '\u0000') {
                if (ch == activeQuote) activeQuote = '\u0000'
            } else {
                when (ch) {
                    '"', '\'' -> {
                        activeQuote = ch
                        lastNonWs = ch
                    }
                    '>' -> return (i + 1) to (lastNonWs == '/')
                    else -> if (!ch.isWhitespace()) lastNonWs = ch
                }
            }
            i++
        }
        return null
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

    internal fun parentZipDir(zipPath: String): String {
        val norm = normalizeZipPath(zipPath)
        val slash = norm.lastIndexOf('/')
        return if (slash >= 0) norm.substring(0, slash) else ""
    }

    internal fun resolveRelativeZipPath(baseDir: String, relativeHref: String): String {
        val normHref = relativeHref.replace('\\', '/').trim()
        if (normHref.isEmpty()) return normalizeZipPath(baseDir)
        val combined = if (normHref.startsWith("/") || baseDir.isEmpty()) {
            normHref.trimStart('/')
        } else {
            "$baseDir/$normHref"
        }
        return normalizeZipPath(combined)
    }

    internal fun normalizeZipPath(rawPath: String): String {
        val parts = ArrayList<String>()
        for (seg in rawPath.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun stripFragmentAndQuery(href: String): String {
        var end = href.length
        val hash = href.indexOf('#')
        if (hash in 0 until end) end = hash
        val q = href.indexOf('?')
        if (q in 0 until end) end = q
        return href.substring(0, end)
    }

    internal fun decodeUrlComponent(raw: String): String {
        if (!raw.contains('%')) return raw
        return runCatching {
            URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(raw)
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val UNSAFE_FILENAME_REGEX = Regex("[^A-Za-z0-9._-]")
    private const val MAX_SERIES_NAME_CHARS = 160

    private data class Epub3CollectionEntry(
        val id: String?,
        val name: String,
    )

    private data class ManifestItem(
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

    private data class OpfPackageData(
        val title: String?,
        val creator: String?,
        val isbn: String?,
        val metaCoverId: String?,
        val spineTocId: String?,
        val manifestById: Map<String, ManifestItem>,
        val spineIdRefs: List<String>,
        val nonLinearSpineIdRefs: List<String>,
        val seriesMetadata: EpubSeriesMetadata,
    )

    private class ZipEntryIndex(private val zip: ZipFile) {
        private val exactMap = LinkedHashMap<String, ZipEntry>()
        private val lowerMap = HashMap<String, ZipEntry>()
        var firstOpfPath: String? = null
            private set

        init {
            val entries = zip.entries()
            var entryCount = 0
            while (entries.hasMoreElements()) {
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw IllegalArgumentException(
                        "EPUB archive exceeds maximum entry count ($MAX_ZIP_ENTRIES)",
                    )
                }
                val entry = entries.nextElement()
                if (entry.name.length > MAX_ZIP_ENTRY_NAME_CHARS) continue
                val norm = normalizeZipPath(entry.name)
                if (norm.isEmpty()) continue
                exactMap[norm] = entry
                lowerMap.putIfAbsent(norm.lowercase(), entry)
                if (firstOpfPath == null && !entry.isDirectory && norm.endsWith(".opf", ignoreCase = true)) {
                    firstOpfPath = norm
                }
            }
        }

        fun find(path: String): ZipEntry? {
            val norm = normalizeZipPath(path)
            return exactMap[norm] ?: lowerMap[norm.lowercase()]
        }

        fun readUtf8Text(path: String, maxBytes: Int): String? =
            readUtf8TextAndSize(path, maxBytes)?.first

        fun readUtf8TextAndSize(path: String, maxBytes: Int): Pair<String, Int>? {
            val entry = find(path) ?: return null
            if (entry.isDirectory) return null
            return zip.getInputStream(entry).use { input ->
                val bytes = readBoundedBytes(input, maxBytes) ?: return null
                decodeUtf8StrippingBom(bytes) to bytes.size
            }
        }

        private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
            val buf = ByteArray(8_192)
            val out = java.io.ByteArrayOutputStream()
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
}

private data class XmlElementToken(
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

private class XmlNode(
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

private object XmlLite {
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
