package com.epod.reader.data.content

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.engine.html.GifFirstFrameExtractor
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns on-demand downloading, resumable `.animbin.part` caching, failure-marker tracking,
 * and bounded LRU eviction for animated GIF/WebP media viewed in the full-screen image viewer.
 */
internal class AnimatedMediaCache(
    private val assetDownloader: AssetDownloader,
    private val ioDispatcher: CoroutineDispatcher,
    private val animatedMediaCacheDir: File,
    private val maxAnimatedCacheTotalBytes: Long,
    private val nowMs: () -> Long,
    private val animatedMutexFor: (String) -> Mutex,
    private val animatedCachePruneMutex: Mutex,
    private val currentDownloadGeneration: () -> Long,
) {
    suspend fun getOrFetchAnimatedMediaFile(
        src: String,
        localPath: String?,
        fallbackAnimatedUrl: String? = null,
        docAccount: AccountRecord? = null,
    ): File? {
        val expectedGen = currentDownloadGeneration()
        return withContext(ioDispatcher) {
            if (currentDownloadGeneration() != expectedGen) return@withContext null
            if (!localPath.isNullOrBlank()) {
                val localFile = File(localPath)
                if (localFile.exists() && localFile.isFile &&
                    !MonochromeArtworkRepository.isTranscodedPngName(localFile.name) &&
                    GifFirstFrameExtractor.isAnimatedFile(localFile)
                ) {
                    return@withContext localFile
                }
                val parent = localFile.parentFile
                if (parent != null && parent.exists()) {
                    val stem = MonochromeArtworkRepository.stripTranscodedPngSuffix(localFile.name)
                        ?: localFile.nameWithoutExtension
                    val siblingAnimated = parent.listFiles()?.firstOrNull { candidate ->
                        candidate.isFile &&
                            candidate != localFile &&
                            !MonochromeArtworkRepository.isTranscodedPngName(candidate.name) &&
                            !candidate.name.endsWith(ContentDownloadManager.ANIMATED_MARKER_SUFFIX) &&
                            !candidate.name.endsWith(ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX) &&
                            !candidate.name.endsWith(ContentDownloadManager.LEGACY_INLINE_FAIL_MARKER_SUFFIX) &&
                            candidate.nameWithoutExtension == stem &&
                            GifFirstFrameExtractor.isAnimatedFile(candidate)
                    }
                    if (siblingAnimated != null) {
                        return@withContext siblingAnimated
                    }
                }
            }

            val candidates = GifFirstFrameExtractor.buildAnimatedMediaCandidateUrls(
                src = src,
                fallbackAnimatedUrl = fallbackAnimatedUrl,
            )
            if (candidates.isEmpty()) {
                return@withContext null
            }
            val trimmedSrc = src.trim()
            val trimmedFallback = fallbackAnimatedUrl?.trim()?.takeIf {
                isSupportedHttpMediaUrl(it, ContentDownloadManager.MAX_IMAGE_URL_CHARS) &&
                    GifFirstFrameExtractor.isLikelyAnimatedUrl(it)
            }
            val cacheKeyUrl = when {
                isSupportedHttpMediaUrl(trimmedSrc, ContentDownloadManager.MAX_IMAGE_URL_CHARS) &&
                    (trimmedFallback == null || GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmedSrc)) -> trimmedSrc
                trimmedFallback != null -> trimmedFallback
                else -> candidates.first()
            }

            animatedMediaCacheDir.mkdirs()
            val dest = runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, cacheKeyUrl, ContentDownloadManager.ANIMATED_MEDIA_SUFFIX)
            }.getOrNull() ?: return@withContext null
            val failMarker = runCatching {
                SafeKey.resolveChildFile(
                    animatedMediaCacheDir,
                    cacheKeyUrl,
                    ContentDownloadManager.ANIMATED_FAIL_MARKER_SUFFIX,
                )
            }.getOrNull() ?: return@withContext null
            deleteLegacyAnimatedFailMarkers(cacheKeyUrl, trimmedSrc)
            if (hasFreshFailureMarker(failMarker)) {
                return@withContext null
            }
            val stemKey = SafeKey.toSafeFileStem(cacheKeyUrl)

            animatedMutexFor(stemKey).withLock {
                currentCoroutineContext().ensureActive()
                if (currentDownloadGeneration() != expectedGen) return@withLock null
                deleteLegacyAnimatedFailMarkers(cacheKeyUrl, trimmedSrc)
                if (dest.exists() && dest.length() > 0L) {
                    if (GifFirstFrameExtractor.isAnimatedFile(dest)) {
                        runCatching { failMarker.delete() }
                        runCatching { dest.setLastModified(nowMs()) }
                        return@withLock dest
                    } else {
                        dest.delete()
                    }
                }
                if (hasFreshFailureMarker(failMarker)) {
                    return@withLock null
                }

                var sawTransientFailure = false
                for (candidateUrl in candidates) {
                    currentCoroutineContext().ensureActive()
                    if (currentDownloadGeneration() != expectedGen) return@withLock null
                    val candidatePart = runCatching {
                        SafeKey.resolveChildFile(
                            animatedMediaCacheDir,
                            candidateUrl,
                            ContentDownloadManager.ANIMATED_MEDIA_PART_SUFFIX,
                        )
                    }.getOrNull() ?: continue

                    var attempt = 0
                    while (attempt < 2) {
                        currentCoroutineContext().ensureActive()
                        if (currentDownloadGeneration() != expectedGen) return@withLock null
                        val hadExistingPart = candidatePart.exists() && candidatePart.length() > 0L
                        var errorForCandidate: Throwable? = null
                        val localOriginAccount = docAccount?.takeIf {
                            it.provider == ProviderType.GREADER || it.provider == ProviderType.MINIFLUX
                        }
                        val downloaded = try {
                            assetDownloader.downloadToFile(
                                url = candidateUrl,
                                destFile = dest,
                                resumePartFile = candidatePart,
                                maxBytes = ContentDownloadManager.MAX_ANIMATED_MEDIA_BYTES,
                                account = localOriginAccount,
                                includeAccountAuthIfSameOrigin = false,
                                acceptHeader = ContentDownloadManager.ANIMATED_MEDIA_ACCEPT_HEADER,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            errorForCandidate = t
                            null
                        }

                        if (downloaded == null) {
                            dest.delete()
                            if (currentDownloadGeneration() != expectedGen) {
                                candidatePart.delete()
                                return@withLock null
                            }
                            val err = errorForCandidate
                            if (err == null || isPermanentAssetFailure(err)) {
                                candidatePart.delete()
                            } else {
                                sawTransientFailure = true
                            }
                            break
                        }

                        if (currentDownloadGeneration() != expectedGen) {
                            downloaded.delete()
                            dest.delete()
                            candidatePart.delete()
                            return@withLock null
                        }
                        currentCoroutineContext().ensureActive()

                        val animatedDims = ImageHeaderSniffer.sniffFile(downloaded)
                        val animatedWithinBounds = animatedDims != null &&
                            MonochromeLuminanceConverter.isWithinSourcePixelLimits(
                                widthPx = animatedDims.first,
                                heightPx = animatedDims.second,
                                maxDimPx = ContentDownloadManager.MAX_ANIMATED_SOURCE_DIM_PX,
                                maxPixels = ContentDownloadManager.MAX_ANIMATED_SOURCE_PIXELS,
                            )
                        if (animatedWithinBounds && GifFirstFrameExtractor.isAnimatedFile(downloaded)) {
                            runCatching { failMarker.delete() }
                            runCatching { downloaded.setLastModified(nowMs()) }
                            pruneAnimatedMediaCacheIfNeeded(keepFile = downloaded)
                            return@withLock downloaded
                        }

                        downloaded.delete()
                        dest.delete()
                        candidatePart.delete()
                        if (hadExistingPart && attempt == 0) {
                            attempt++
                            continue
                        }
                        break
                    }
                }

                val shouldPersistFailureMarker = !sawTransientFailure && currentDownloadGeneration() == expectedGen
                if (shouldPersistFailureMarker) {
                    writeFailureMarker(failMarker)
                    pruneAnimatedMediaCacheIfNeeded(keepFile = null, keepMarkerFile = failMarker)
                } else {
                    pruneAnimatedMediaCacheIfNeeded(keepFile = null, keepMarkerFile = null)
                }
                null
            }
        }
    }

    private fun hasFreshFailureMarker(markerFile: File, currentMs: Long = nowMs()): Boolean =
        CacheFailureMarkers.isFresh(markerFile, currentMs, ContentDownloadManager.FAILURE_MARKER_TTL_MS)

    private fun writeFailureMarker(markerFile: File, currentMs: Long = nowMs()) {
        runCatching {
            CacheFailureMarkers.writeTimestampAtomically(markerFile, currentMs, syncFd = false)
        }
    }

    private fun isPermanentAssetFailure(error: Throwable): Boolean = when (error) {
        is BackendException.PermanentProtocol,
        is BackendException.Unauthorized,
        -> true
        else -> false
    }

    private fun deleteLegacyAnimatedFailMarkers(cacheKeyUrl: String, rawSrc: String) {
        runCatching {
            SafeKey.resolveChildFile(
                animatedMediaCacheDir,
                cacheKeyUrl,
                ContentDownloadManager.LEGACY_ANIMATED_FAIL_MARKER_SUFFIX,
            ).delete()
        }
        if (rawSrc.isNotEmpty() &&
            rawSrc != cacheKeyUrl &&
            isSupportedHttpMediaUrl(rawSrc, ContentDownloadManager.MAX_IMAGE_URL_CHARS)
        ) {
            runCatching {
                SafeKey.resolveChildFile(
                    animatedMediaCacheDir,
                    rawSrc,
                    ContentDownloadManager.LEGACY_ANIMATED_FAIL_MARKER_SUFFIX,
                ).delete()
            }
        }
    }

    private suspend fun pruneAnimatedMediaCacheIfNeeded(
        keepFile: File?,
        keepMarkerFile: File? = null,
    ) {
        animatedCachePruneMutex.withLock {
            val now = nowMs()
            val allFiles = animatedMediaCacheDir.listFiles()?.filter { it.isFile }.orEmpty()
            val remainingFiles = ArrayList<File>(allFiles.size)
            for (file in allFiles) {
                val name = file.name
                if (name.endsWith(ContentDownloadManager.ANIMATED_MEDIA_PART_SUFFIX)) {
                    if (now - file.lastModified() > ContentDownloadManager.STALE_ANIMATED_PART_TTL_MS) {
                        file.delete()
                        continue
                    }
                } else if (name.endsWith(ContentDownloadManager.LEGACY_ANIMATED_FAIL_MARKER_SUFFIX)) {
                    file.delete()
                    continue
                } else if (name.endsWith(ContentDownloadManager.ANIMATED_FAIL_MARKER_SUFFIX)) {
                    if (!hasFreshFailureMarker(file, now)) {
                        file.delete()
                        continue
                    }
                }
                remainingFiles.add(file)
            }

            var totalBytes = remainingFiles.sumOf { it.length() }
            if (totalBytes <= maxAnimatedCacheTotalBytes) return@withLock

            val evictionOrder = remainingFiles
                .filter {
                    it != keepFile &&
                        it != keepMarkerFile &&
                        !it.name.endsWith(ContentDownloadManager.ANIMATED_MEDIA_PART_SUFFIX)
                }
                .sortedWith(
                    compareBy<File> { !it.name.endsWith(ContentDownloadManager.ANIMATED_MEDIA_SUFFIX) }
                        .thenBy { it.lastModified() }
                        .thenBy { it.name },
                )
            for (victim in evictionOrder) {
                if (totalBytes <= maxAnimatedCacheTotalBytes) break
                val victimBytes = victim.length()
                if (victim.delete()) {
                    totalBytes -= victimBytes
                }
            }
        }
    }
}
