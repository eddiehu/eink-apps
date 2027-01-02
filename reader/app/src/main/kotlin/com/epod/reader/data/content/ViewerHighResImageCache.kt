package com.epod.reader.data.content

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.engine.html.GifFirstFrameExtractor
import com.epod.reader.engine.epub.ZipEntryIndex
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.ReaderDocumentEntity

data class ViewerHighResImage(
    val localPath: String,
    val widthPx: Int,
    val heightPx: Int,
)

/**
 * Bounded disk LRU cache for on-demand full-resolution image viewer upgrades:
 * - EPUB books: extracts original image from the local `.epub` archive (offline).
 * - Web / RSS articles: streams the original remote image once on viewer open and caches it locally.
 *
 * Uses striped per-key single-flight locks and a separate LRU prune lock (never nested inside
 * `tabSyncMutex` or `outboxDb`), and validates download/tab generations before and after I/O.
 */
internal class ViewerHighResImageCache(
    private val viewerImagesCacheDir: File,
    private val maxViewerCacheTotalBytes: Long,
    private val assetDownloader: AssetDownloader,
    private val artworkRepository: MonochromeArtworkRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val bookEpubFile: (String) -> File,
    private val viewerMutexFor: (String) -> Mutex,
    private val viewerCachePruneMutex: Mutex,
    private val currentDownloadGeneration: () -> Long,
    private val currentTabGeneration: (TabSlot) -> Long,
    private val currentViewerCacheGeneration: () -> Long,
    private val isGenerationValid: (Long, TabSlot?, Long) -> Boolean,
    private val resolveAccountForDoc: (ReaderDocumentEntity) -> AccountRecord?,
) {
    private fun isAllGenerationsValid(
        expectedGen: Long,
        expectedTab: TabSlot?,
        expectedTabGen: Long,
        expectedViewerGen: Long,
    ): Boolean = isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
        currentViewerCacheGeneration() == expectedViewerGen
    private data class ExistingInlineInfo(
        val widthPx: Int,
        val heightPx: Int,
        val isPreview: Boolean,
        val isSameModeFullRes: Boolean,
    )

    fun viewerImageFile(
        cacheKey: String,
        colorMode: Boolean = artworkRepository.isColorMode,
    ): File = SafeKey.resolveChildFile(
        viewerImagesCacheDir,
        cacheKey,
        artworkRepository.pngSuffixFor(colorMode),
    )

    fun viewerNoopMarkerFile(
        cacheKey: String,
        colorMode: Boolean = artworkRepository.isColorMode,
    ): File = SafeKey.resolveChildFile(
        viewerImagesCacheDir,
        cacheKey,
        noopSuffixFor(colorMode),
    )

    fun viewerFailMarkerFile(cacheKey: String): File =
        SafeKey.resolveChildFile(
            viewerImagesCacheDir,
            cacheKey,
            VIEWER_FAIL_MARKER_SUFFIX,
        )

    suspend fun getOrFetchViewerHighResImage(
        doc: ReaderDocumentEntity?,
        image: DocBlock.ImageBlock,
    ): ViewerHighResImage? {
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc?.resolvedTabSlot
        val expectedTabGen = expectedTab?.let(currentTabGeneration) ?: 0L
        val expectedViewerGen = currentViewerCacheGeneration()
        return withContext(ioDispatcher) {
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withContext null
            }
            val colorMode = artworkRepository.isColorMode
            if (doc?.kind == DocumentKinds.BOOK) {
                getOrFetchEpubViewerImage(
                    doc = doc,
                    image = image,
                    colorMode = colorMode,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    expectedViewerGen = expectedViewerGen,
                )
            } else {
                getOrFetchArticleViewerImage(
                    doc = doc,
                    image = image,
                    colorMode = colorMode,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    expectedViewerGen = expectedViewerGen,
                )
            }
        }
    }

    private suspend fun getOrFetchEpubViewerImage(
        doc: ReaderDocumentEntity,
        image: DocBlock.ImageBlock,
        colorMode: Boolean,
        expectedGen: Long,
        expectedTab: TabSlot?,
        expectedTabGen: Long,
        expectedViewerGen: Long,
    ): ViewerHighResImage? {
        val normalizedZipPath = validateAndNormalizeEpubZipPath(image.src) ?: return null
        val epubFile = doc.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
            ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
            ?: bookEpubFile(doc.id).takeIf { it.exists() && it.isFile && it.length() > 0L }
            ?: return null

        val cacheKey = "epub:${doc.id}:$normalizedZipPath"
        val destFile = runCatching { viewerImageFile(cacheKey, colorMode) }.getOrNull() ?: return null
        val noopFile = runCatching { viewerNoopMarkerFile(cacheKey, colorMode) }.getOrNull() ?: return null

        tryReadCachedViewerImage(destFile)?.let { hit ->
            return if (isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                hit
            } else {
                null
            }
        }

        val existingInfo = resolveExistingInlineInfo(image, colorMode)
        val lockKey = "$cacheKey:${modeTag(colorMode)}"
        return viewerMutexFor(lockKey).withLock {
            currentCoroutineContext().ensureActive()
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withLock null
            }

            tryReadCachedViewerImage(destFile)?.let { hit ->
                return@withLock if (isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                    hit
                } else {
                    null
                }
            }
            if (isNoopApplicable(noopFile, existingInfo)) return@withLock null

            val rawBytes = extractBoundedEpubImageBytes(epubFile, normalizedZipPath)
                ?: return@withLock null

            currentCoroutineContext().ensureActive()
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withLock null
            }

            val origDims = ImageHeaderSniffer.sniffBytes(rawBytes) ?: return@withLock null
            val (origW, origH) = origDims
            if (!MonochromeLuminanceConverter.isWithinSourcePixelLimits(origW, origH)) {
                return@withLock null
            }

            if (isAlreadyAtOriginalResolution(existingInfo, origW, origH)) {
                commitNoopMarkerLocked(
                    noopFile = noopFile,
                    failFile = null,
                    origW = origW,
                    origH = origH,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    expectedViewerGen = expectedViewerGen,
                )
                return@withLock null
            }

            val (targetW, targetH) = MonochromeLuminanceConverter.computeViewerTargetBounds(origW, origH)
            val transcoded = try {
                artworkRepository.transcodeViewerBytesToByteArray(
                    rawBytes = rawBytes,
                    maxWidthPx = targetW,
                    maxHeightPx = targetH,
                    colorMode = colorMode,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return@withLock null

            currentCoroutineContext().ensureActive()
            commitViewerImageLocked(
                destFile = destFile,
                noopFile = noopFile,
                failFile = null,
                transcodedBytes = transcoded,
                expectedGen = expectedGen,
                expectedTab = expectedTab,
                expectedTabGen = expectedTabGen,
                expectedViewerGen = expectedViewerGen,
            )
        }
    }

    private suspend fun getOrFetchArticleViewerImage(
        doc: ReaderDocumentEntity?,
        image: DocBlock.ImageBlock,
        colorMode: Boolean,
        expectedGen: Long,
        expectedTab: TabSlot?,
        expectedTabGen: Long,
        expectedViewerGen: Long,
    ): ViewerHighResImage? {
        val trimmedUrl = image.src.trim()
        if (!isSupportedHttpMediaUrl(trimmedUrl, ContentDownloadManager.MAX_IMAGE_URL_CHARS)) {
            return null
        }

        val cacheKey = "url:$trimmedUrl"
        val destFile = runCatching { viewerImageFile(cacheKey, colorMode) }.getOrNull() ?: return null
        val noopFile = runCatching { viewerNoopMarkerFile(cacheKey, colorMode) }.getOrNull() ?: return null
        val failFile = runCatching { viewerFailMarkerFile(cacheKey) }.getOrNull() ?: return null

        // Offline-friendly fast path when already cached
        tryReadCachedViewerImage(destFile)?.let { hit ->
            return if (isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                hit
            } else {
                null
            }
        }

        val existingInfo = resolveExistingInlineInfo(image, colorMode)
        val lockKey = "$cacheKey:${modeTag(colorMode)}"
        return viewerMutexFor(lockKey).withLock {
            currentCoroutineContext().ensureActive()
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withLock null
            }

            tryReadCachedViewerImage(destFile)?.let { hit ->
                return@withLock if (isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                    hit
                } else {
                    null
                }
            }
            if (isNoopApplicable(noopFile, existingInfo)) return@withLock null
            if (hasFreshFailureMarker(failFile)) return@withLock null

            val localOriginAccount = doc?.let(resolveAccountForDoc)?.takeIf {
                it.provider == ProviderType.GREADER || it.provider == ProviderType.MINIFLUX
            }
            var fetchError: Throwable? = null
            val extracted = try {
                assetDownloader.streamRemoteAsset(
                    url = trimmedUrl,
                    account = localOriginAccount,
                    includeAccountAuthIfSameOrigin = false,
                    acceptHeader = ContentDownloadManager.INLINE_IMAGE_ACCEPT_HEADER,
                ) { stream ->
                    GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                        input = stream,
                        maxNonGifBytes = MonochromeArtworkRepository.MAX_IMAGE_DOWNLOAD_BYTES,
                        maxGifFrameBytes = MonochromeArtworkRepository.MAX_IMAGE_DOWNLOAD_BYTES,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                fetchError = t
                null
            }

            currentCoroutineContext().ensureActive()
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withLock null
            }

            if (extracted == null) {
                val err = fetchError
                if (err != null && isPermanentAssetFailure(err)) {
                    commitFailureMarkerLocked(
                        failFile = failFile,
                        expectedGen = expectedGen,
                        expectedTab = expectedTab,
                        expectedTabGen = expectedTabGen,
                        expectedViewerGen = expectedViewerGen,
                    )
                }
                return@withLock null
            }

            val rawBytes = extracted.firstFrameBytes
            val origDims = ImageHeaderSniffer.sniffBytes(rawBytes)
            if (origDims == null ||
                !MonochromeLuminanceConverter.isWithinSourcePixelLimits(origDims.first, origDims.second)
            ) {
                commitFailureMarkerLocked(
                    failFile = failFile,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    expectedViewerGen = expectedViewerGen,
                )
                return@withLock null
            }
            val (origW, origH) = origDims

            if (isAlreadyAtOriginalResolution(existingInfo, origW, origH)) {
                commitNoopMarkerLocked(
                    noopFile = noopFile,
                    failFile = failFile,
                    origW = origW,
                    origH = origH,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    expectedViewerGen = expectedViewerGen,
                )
                return@withLock null
            }

            val (targetW, targetH) = MonochromeLuminanceConverter.computeViewerTargetBounds(origW, origH)
            val transcoded = try {
                artworkRepository.transcodeViewerBytesToByteArray(
                    rawBytes = rawBytes,
                    maxWidthPx = targetW,
                    maxHeightPx = targetH,
                    colorMode = colorMode,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return@withLock null

            currentCoroutineContext().ensureActive()
            commitViewerImageLocked(
                destFile = destFile,
                noopFile = noopFile,
                failFile = failFile,
                transcodedBytes = transcoded,
                expectedGen = expectedGen,
                expectedTab = expectedTab,
                expectedTabGen = expectedTabGen,
                expectedViewerGen = expectedViewerGen,
            )
        }
    }

    private suspend fun commitViewerImageLocked(
        destFile: File,
        noopFile: File,
        failFile: File?,
        transcodedBytes: ByteArray,
        expectedGen: Long,
        expectedTab: TabSlot?,
        expectedTabGen: Long,
        expectedViewerGen: Long,
    ): ViewerHighResImage? {
        if (transcodedBytes.isEmpty() ||
            transcodedBytes.size > MonochromeArtworkRepository.MAX_IMAGE_DOWNLOAD_BYTES
        ) {
            return null
        }
        return viewerCachePruneMutex.withLock {
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withLock null
            }
            try {
                viewerImagesCacheDir.mkdirs()
                SafeKey.writeBytesAtomically(destFile, transcodedBytes, syncFd = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                runCatching { destFile.delete() }
                return@withLock null
            }
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                runCatching { destFile.delete() }
                return@withLock null
            }
            val outDims = ImageHeaderSniffer.sniffFile(destFile)
            if (outDims == null || outDims.first <= 0 || outDims.second <= 0) {
                runCatching { destFile.delete() }
                return@withLock null
            }
            runCatching { destFile.setLastModified(nowMs()) }
            runCatching { noopFile.delete() }
            failFile?.let { runCatching { it.delete() } }
            pruneViewerCacheLocked(keepFile = destFile, keepMarkerFile = null)
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                runCatching { destFile.delete() }
                return@withLock null
            }
            ViewerHighResImage(
                localPath = destFile.absolutePath,
                widthPx = outDims.first,
                heightPx = outDims.second,
            )
        }
    }

    private suspend fun commitNoopMarkerLocked(
        noopFile: File,
        failFile: File?,
        origW: Int,
        origH: Int,
        expectedGen: Long,
        expectedTab: TabSlot?,
        expectedTabGen: Long,
        expectedViewerGen: Long,
    ) {
        viewerCachePruneMutex.withLock {
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withLock
            }
            failFile?.let { runCatching { it.delete() } }
            val wrote = try {
                viewerImagesCacheDir.mkdirs()
                val ts = nowMs()
                SafeKey.writeTextAtomically(noopFile, "${origW}x${origH}", syncFd = false)
                runCatching { noopFile.setLastModified(ts) }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                runCatching { noopFile.delete() }
                false
            }
            if (!wrote) return@withLock
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                runCatching { noopFile.delete() }
                return@withLock
            }
            pruneViewerCacheLocked(keepFile = null, keepMarkerFile = noopFile)
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                runCatching { noopFile.delete() }
            }
        }
    }

    private suspend fun commitFailureMarkerLocked(
        failFile: File,
        expectedGen: Long,
        expectedTab: TabSlot?,
        expectedTabGen: Long,
        expectedViewerGen: Long,
    ) {
        viewerCachePruneMutex.withLock {
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                return@withLock
            }
            val wrote = try {
                viewerImagesCacheDir.mkdirs()
                CacheFailureMarkers.writeTimestampAtomically(failFile, nowMs(), syncFd = false)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                runCatching { failFile.delete() }
                false
            }
            if (!wrote) return@withLock
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                runCatching { failFile.delete() }
                return@withLock
            }
            pruneViewerCacheLocked(keepFile = null, keepMarkerFile = failFile)
            if (!isAllGenerationsValid(expectedGen, expectedTab, expectedTabGen, expectedViewerGen)) {
                runCatching { failFile.delete() }
            }
        }
    }

    private fun tryReadCachedViewerImage(destFile: File): ViewerHighResImage? {
        if (!destFile.exists() || !destFile.isFile) return null
        val len = destFile.length()
        if (len <= 0L || len > MonochromeArtworkRepository.MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
            return null
        }
        val dims = ImageHeaderSniffer.sniffFile(destFile)
        if (dims == null || dims.first <= 0 || dims.second <= 0) {
            return null
        }
        runCatching { destFile.setLastModified(nowMs()) }
        return ViewerHighResImage(
            localPath = destFile.absolutePath,
            widthPx = dims.first,
            heightPx = dims.second,
        )
    }

    private fun resolveExistingInlineInfo(
        image: DocBlock.ImageBlock,
        colorMode: Boolean,
    ): ExistingInlineInfo {
        val rawPath = image.localPath?.takeIf { it.isNotBlank() }
            ?: return ExistingInlineInfo(0, 0, isPreview = false, isSameModeFullRes = false)
        val resolvedFile = artworkRepository.resolveExistingImageFile(rawPath, colorMode)
            ?: return ExistingInlineInfo(
                widthPx = 0,
                heightPx = 0,
                isPreview = isPreviewFileName(File(rawPath).name),
                isSameModeFullRes = false,
            )
        val isPreview = isPreviewFileName(resolvedFile.name)
        val isSameModeFullRes = !isPreview && (
            resolvedFile.name.endsWith(artworkRepository.pngSuffixFor(colorMode)) ||
                !MonochromeArtworkRepository.isTranscodedPngName(resolvedFile.name)
            )
        val sniffed = ImageHeaderSniffer.sniffFile(resolvedFile)
        val width = sniffed?.first?.takeIf { it > 0 } ?: image.intrinsicWidth.coerceAtLeast(0)
        val height = sniffed?.second?.takeIf { it > 0 } ?: image.intrinsicHeight.coerceAtLeast(0)
        return ExistingInlineInfo(
            widthPx = width,
            heightPx = height,
            isPreview = isPreview,
            isSameModeFullRes = isSameModeFullRes,
        )
    }

    private fun isAlreadyAtOriginalResolution(
        existing: ExistingInlineInfo,
        origW: Int,
        origH: Int,
    ): Boolean = !existing.isPreview &&
        existing.isSameModeFullRes &&
        existing.widthPx > 0 &&
        existing.heightPx > 0 &&
        origW <= existing.widthPx &&
        origH <= existing.heightPx

    private fun isNoopApplicable(noopFile: File, existing: ExistingInlineInfo): Boolean {
        if (existing.isPreview || !existing.isSameModeFullRes) return false
        if (existing.widthPx <= 0 || existing.heightPx <= 0) return false
        if (!noopFile.exists() || !noopFile.isFile) return false
        val raw = runCatching { noopFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull() ?: return false
        val sep = raw.indexOf('x')
        if (sep <= 0 || sep >= raw.lastIndex) return false
        val origW = raw.substring(0, sep).toIntOrNull() ?: return false
        val origH = raw.substring(sep + 1).toIntOrNull() ?: return false
        if (origW <= 0 || origH <= 0) return false
        return origW <= existing.widthPx && origH <= existing.heightPx
    }

    private fun hasFreshFailureMarker(markerFile: File, currentMs: Long = nowMs()): Boolean =
        CacheFailureMarkers.isFresh(markerFile, currentMs, ContentDownloadManager.FAILURE_MARKER_TTL_MS)

    private fun isPermanentAssetFailure(error: Throwable): Boolean = when (error) {
        is BackendException.PermanentProtocol,
        is BackendException.Unauthorized,
        -> true
        else -> false
    }

    private fun extractBoundedEpubImageBytes(epubFile: File, normalizedZipPath: String): ByteArray? {
        val maxAssetBytes = minOf(
            EpubParser.MAX_SINGLE_ASSET_BYTES,
            MonochromeArtworkRepository.MAX_IMAGE_DOWNLOAD_BYTES.toLong(),
        ).toInt()
        return try {
            ZipFile(epubFile).use { zip ->
                val index = ZipEntryIndex(zip)
                val entry = index.find(normalizedZipPath) ?: return null
                if (entry.isDirectory) return null
                if (entry.size > maxAssetBytes.toLong()) return null
                zip.getInputStream(entry).use { stream ->
                    GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                        input = stream,
                        maxNonGifBytes = maxAssetBytes,
                        maxGifFrameBytes = maxAssetBytes,
                    )?.firstFrameBytes
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun pruneViewerCacheLocked(
        keepFile: File?,
        keepMarkerFile: File? = null,
    ) {
        val now = nowMs()
        val allFiles = viewerImagesCacheDir.listFiles()?.filter { it.isFile }.orEmpty()
        val remainingFiles = ArrayList<File>(allFiles.size)
        for (file in allFiles) {
            val name = file.name
            if (name.endsWith(TEMP_FILE_SUFFIX)) {
                if (now - file.lastModified() > ContentDownloadManager.STALE_ANIMATED_PART_TTL_MS) {
                    file.delete()
                    continue
                }
            } else if (name.endsWith(VIEWER_FAIL_MARKER_SUFFIX) && !hasFreshFailureMarker(file, now)) {
                file.delete()
                continue
            }
            remainingFiles.add(file)
        }

        var totalBytes = remainingFiles.sumOf { it.length() }
        if (totalBytes <= maxViewerCacheTotalBytes) return

        val evictionOrder = remainingFiles
            .filter {
                it != keepFile &&
                    it != keepMarkerFile &&
                    !it.name.endsWith(TEMP_FILE_SUFFIX)
            }
            .sortedWith(
                compareBy<File> { it.lastModified() }
                    .thenBy { it.name },
            )
        for (victim in evictionOrder) {
            if (totalBytes <= maxViewerCacheTotalBytes) break
            val victimBytes = victim.length()
            if (victim.delete()) {
                totalBytes -= victimBytes
            }
        }
    }

    companion object {
        const val VIEWER_FAIL_MARKER_SUFFIX = ".vfail"
        private const val TEMP_FILE_SUFFIX = ".tmp"

        fun noopSuffixFor(colorMode: Boolean): String =
            if (colorMode) ".vnoop.c" else ".vnoop.m"

        private fun modeTag(colorMode: Boolean): String =
            if (colorMode) "c" else "m"

        private fun isPreviewFileName(name: String): Boolean =
            name.endsWith(MonochromeArtworkRepository.MONOCHROME_PREVIEW_SUFFIX) ||
                name.endsWith(MonochromeArtworkRepository.COLOR_PREVIEW_SUFFIX)

        internal fun validateAndNormalizeEpubZipPath(rawSrc: String): String? {
            val trimmed = rawSrc.trim()
            if (trimmed.isEmpty() || trimmed.length > EpubParser.MAX_ZIP_ENTRY_NAME_CHARS) return null
            if (trimmed.indexOf('\u0000') >= 0) return null
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("data:", ignoreCase = true)
            ) {
                return null
            }
            val candidates = listOf(trimmed, EpubParser.decodeUrlComponent(trimmed))
            for (candidate in candidates) {
                if (candidate.indexOf('\u0000') >= 0) return null
                val slashNormalized = candidate.replace('\\', '/')
                if (slashNormalized.startsWith("/")) return null
                if (slashNormalized.split('/').any { it == ".." }) return null
            }
            val normalized = EpubParser.normalizeZipPath(candidates.last())
            return normalized.takeIf { it.isNotEmpty() }
        }
    }
}
