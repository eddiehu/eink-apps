package com.epod.reader.engine.epub

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import com.epod.reader.engine.html.AnchorBlockScope
import com.epod.reader.engine.html.GifFirstFrameExtractor
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.html.HtmlFootnoteExtractor
import com.epod.reader.engine.html.OutOfFlowNoteTarget
import com.epod.reader.engine.html.RawInternalLink
import com.epod.reader.engine.html.ResolvedImageAsset
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.TocEntry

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

    internal const val MAX_SINGLE_ASSET_BYTES = 16L * 1024L * 1024L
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
        isCancelled: () -> Boolean = { false },
        extractImages: Boolean = true,
        parseCss: Boolean = true,
    ): EpubParseResult {
        val docAssetDir = if (extractImages) {
            SafeKey.resolveChildDir(assetCacheRootDir, docId).also { it.mkdirs() }
        } else {
            null
        }
        val canonicalAssetRoot = docAssetDir?.canonicalPath

        ZipFile(epubFile).use { zip ->
            val entryIndex = ZipEntryIndex(zip)

            // 1. Locate OPF package file via META-INF/container.xml (or fallback scan)
            val opfPath = EpubOpfAndTocParser.findOpfPath(entryIndex)
                ?: throw IllegalArgumentException("No OPF package document found in EPUB: ${epubFile.name}")
            val opfXml = entryIndex.readUtf8Text(opfPath, MAX_XHTML_BYTES)
                ?: throw IllegalArgumentException("Cannot read OPF package at $opfPath")
            val opfDir = parentZipDir(opfPath)

            // 2. Parse OPF metadata, manifest, and spine
            val opfData = EpubOpfAndTocParser.parseOpfPackage(opfXml, opfDir)
            val resolvedTitle = opfData.title?.takeIf { it.isNotBlank() }
                ?: fallbackTitle?.takeIf { it.isNotBlank() }
                ?: epubFile.nameWithoutExtension
            val resolvedAuthor = opfData.creator?.takeIf { it.isNotBlank() }
                ?: fallbackAuthor?.takeIf { it.isNotBlank() }

            var totalExtractedBytes = 0L
            val extractedAssetsCache = HashMap<String, ResolvedImageAsset>()

            fun extractImageEntry(zipPath: String): ResolvedImageAsset? {
                val assetDir = docAssetDir ?: return null
                val canonicalRoot = canonicalAssetRoot ?: return null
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

                val outFile = File(assetDir, safeRelPath)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith("$canonicalRoot${File.separator}")) {
                    throw SecurityException("Zip-slip path rejected: $zipPath")
                }

                val siblingPng = File(outFile.parentFile, "${outFile.nameWithoutExtension}$preferredImageSuffix")
                val siblingCanonical = siblingPng.canonicalPath
                val useExistingSibling = siblingCanonical.startsWith("$canonicalRoot${File.separator}") &&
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

            // 3. Resolve & extract cover image if present (skipped when extractImages = false)
            val extractedCoverFile = if (extractImages) {
                val coverZipPath = EpubOpfAndTocParser.resolveCoverZipPath(opfData, entryIndex)
                coverZipPath?.let { path ->
                    extractImageEntry(path)?.localPath?.let(::File)?.takeIf { it.exists() }
                }
            } else {
                null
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

            fun resolveChapterImage(chapterDir: String, rawImgSrc: String): ResolvedImageAsset {
                val asset = if (rawImgSrc.startsWith("http://", ignoreCase = true) ||
                    rawImgSrc.startsWith("https://", ignoreCase = true) ||
                    rawImgSrc.startsWith("data:", ignoreCase = true)
                ) {
                    null
                } else {
                    val cleanHref = EpubOpfAndTocParser.stripFragmentAndQuery(decodeUrlComponent(rawImgSrc))
                    val imgZipPath = resolveRelativeZipPath(chapterDir, cleanHref)
                    extractImageEntry(imgZipPath)
                }
                return asset ?: ResolvedImageAsset(
                    resolvedSrc = rawImgSrc,
                    localPath = null,
                    isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(rawImgSrc),
                    unavailableReason = ImageUnavailableReason.UNAVAILABLE,
                )
            }

            for (spineIdRef in opfData.spineIdRefs) {
                if (isCancelled()) {
                    throw CancellationException("EPUB parse cancelled")
                }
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
                val chapterStylesheet = if (parseCss) {
                    val (sheet, consumedCssBytes) = EpubStylesheetAndSvgHelper.extractChapterStylesheet(
                        chapterHtml = chapterHtml,
                        chapterDir = chapterDir,
                        entryIndex = entryIndex,
                        parsedCssCache = parsedCssCache,
                        remainingTotalCssBudget = (EpubCssParser.MAX_TOTAL_CSS_BYTES.toLong() - totalCssBytes)
                            .coerceAtLeast(0L),
                    )
                    totalCssBytes += consumedCssBytes
                    sheet
                } else {
                    null
                }

                val chapterImageResolver: ((String) -> ResolvedImageAsset?)? = if (extractImages) {
                    { rawImgSrc -> resolveChapterImage(chapterDir, rawImgSrc) }
                } else {
                    null
                }
                val parsedChapter = HtmlBlockParser.parseBlocks(
                    html = chapterHtml,
                    cssStylesheet = chapterStylesheet,
                    chapterZipPath = chapterPath,
                    imageResolver = chapterImageResolver,
                )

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
                val htmlManifestByLowerPath = HashMap<String, EpubManifestItem>()
                for (item in opfData.manifestById.values) {
                    if (item.isHtmlLike()) {
                        htmlManifestByLowerPath.putIfAbsent(item.zipPath.lowercase(), item)
                    }
                }
                val nonLinearQueue = LinkedHashMap<String, EpubManifestItem>()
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
                    if (isCancelled()) {
                        throw CancellationException("EPUB parse cancelled")
                    }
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
                    val noteStylesheet = if (parseCss) {
                        val (sheet, consumedCssBytes) = EpubStylesheetAndSvgHelper.extractChapterStylesheet(
                            chapterHtml = noteHtml,
                            chapterDir = noteDir,
                            entryIndex = entryIndex,
                            parsedCssCache = parsedCssCache,
                            remainingTotalCssBudget = (EpubCssParser.MAX_TOTAL_CSS_BYTES.toLong() - totalCssBytes)
                                .coerceAtLeast(0L),
                        )
                        totalCssBytes += consumedCssBytes
                        sheet
                    } else {
                        null
                    }

                    val noteImageResolver: ((String) -> ResolvedImageAsset?)? = if (extractImages) {
                        { rawImgSrc -> resolveChapterImage(noteDir, rawImgSrc) }
                    } else {
                        null
                    }
                    val parsedNote = HtmlBlockParser.parseBlocks(
                        html = noteHtml,
                        cssStylesheet = noteStylesheet,
                        chapterZipPath = notePath,
                        imageResolver = noteImageResolver,
                    )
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
            val resolvedToc = EpubOpfAndTocParser.resolveToc(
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
            val opfPath = EpubOpfAndTocParser.findOpfPath(entryIndex) ?: return null
            val opfXml = entryIndex.readUtf8Text(opfPath, MAX_XHTML_BYTES) ?: return null
            parseOpfSeriesMetadata(opfXml)
        }
    }.getOrNull()

    fun parseOpfSeriesMetadata(opfXml: String): EpubSeriesMetadata =
        EpubOpfAndTocParser.extractSeriesMetadataFromTree(XmlLite.parseTree(opfXml))

    internal fun findOpfPathInContainerXml(containerXml: String): String? =
        EpubOpfAndTocParser.findOpfPathInContainerXml(containerXml)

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
            val opfPath = EpubOpfAndTocParser.findOpfPath(entryIndex) ?: return null
            val opfXml = entryIndex.readUtf8Text(opfPath, MAX_XHTML_BYTES) ?: return null
            val opfData = EpubOpfAndTocParser.parseOpfPackage(opfXml, parentZipDir(opfPath))
            val coverPath = EpubOpfAndTocParser.resolveCoverZipPath(opfData, entryIndex) ?: return null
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

    internal fun unwrapSvgCoverImages(html: String): String =
        EpubStylesheetAndSvgHelper.unwrapSvgCoverImages(html)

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

    internal fun decodeUrlComponent(raw: String): String {
        if (!raw.contains('%')) return raw
        return runCatching {
            URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(raw)
    }

    private val UNSAFE_FILENAME_REGEX = Regex("[^A-Za-z0-9._-]")
}
