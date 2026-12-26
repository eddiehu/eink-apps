package com.epod.eink.artwork

import com.epod.eink.test.allocateTestBitmap
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MonochromeArtworkAndHeaderSnifferTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `MonochromeLuminanceConverter preserves extremes, monotonic S-curve, and white alpha matte`() {
        assertEquals(0, MonochromeLuminanceConverter.rgbToCarta1300Gray(0, 0, 0))
        assertEquals(255, MonochromeLuminanceConverter.rgbToCarta1300Gray(255, 255, 255))

        var prev = 0
        for (v in 0..255) {
            val mapped = MonochromeLuminanceConverter.rgbToCarta1300Gray(v, v, v)
            assertTrue("Expected monotonic LUT at $v ($mapped >= $prev)", mapped >= prev)
            prev = mapped
        }

        // Rec. 601 weights green > red > blue
        val pureG = MonochromeLuminanceConverter.rgbToCarta1300Gray(0, 200, 0)
        val pureR = MonochromeLuminanceConverter.rgbToCarta1300Gray(200, 0, 0)
        val pureB = MonochromeLuminanceConverter.rgbToCarta1300Gray(0, 0, 200)
        assertTrue(pureG > pureR && pureR > pureB)

        // Fully transparent black composites over white -> opaque #FFFFFF for RGB_565
        assertEquals(0xFFFFFFFF.toInt(), MonochromeLuminanceConverter.argbToMonochromeArgb(0x00000000))
        assertEquals(0xFF000000.toInt(), MonochromeLuminanceConverter.argbToMonochromeArgb(0xFF000000.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), MonochromeLuminanceConverter.argbToMonochromeArgb(0xFFFFFFFF.toInt()))

        val pixels = intArrayOf(0x00000000, (0x80 shl 24) or (40 shl 16) or (20 shl 8) or 0)
        MonochromeLuminanceConverter.convertPixelsInPlace(pixels)
        assertEquals(0xFFFFFFFF.toInt(), pixels[0])
        val semi = pixels[1]
        assertEquals(0xFF, semi ushr 24)
        val r = (semi shr 16) and 0xFF
        val g = (semi shr 8) and 0xFF
        val b = semi and 0xFF
        assertEquals(r, g)
        assertEquals(g, b)
        assertTrue(r in 120..180)
    }

    @Test
    fun `computePowerOfTwoSampleSize and JVM fallback transcode validate raster headers`() {
        assertEquals(1, MonochromeLuminanceConverter.computePowerOfTwoSampleSize(960, 960, 480, 720))
        assertEquals(2, MonochromeLuminanceConverter.computePowerOfTwoSampleSize(1600, 1600, 480, 720))
        assertEquals(4, MonochromeLuminanceConverter.computePowerOfTwoSampleSize(2400, 2400, 480, 720))

        val png = byteArrayOf(
            0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
            0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
            'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
            0x00, 0x00, 0x01, 0xE0.toByte(), // 480
            0x00, 0x00, 0x03, 0x20, // 800
        )
        assertEquals(480 to 800, ImageHeaderSniffer.sniffBytes(png))
        assertArrayEquals(png, MonochromeLuminanceConverter.transcodeToMonochromePng(png, 480, 800))
        assertNull(MonochromeLuminanceConverter.transcodeToMonochromePng(byteArrayOf(1, 2, 3, 4), 480, 800))
        assertArrayEquals(png, MonochromeLuminanceConverter.transcodeToColorPng(png, 480, 800))
        assertNull(MonochromeLuminanceConverter.transcodeToColorPng(byteArrayOf(1, 2, 3, 4), 480, 800))
        assertNull(MonochromeLuminanceConverter.transcodeToColorPng(byteArrayOf(), 480, 800))
    }

    @Test
    fun `argbToOpaqueColorArgb preserves opaque RGB and composites transparency over white`() {
        assertEquals(".color.png", MonochromeLuminanceConverter.COLOR_PNG_SUFFIX)

        // Opaque color stays identical
        val opaqueCoral = (0xFF shl 24) or (220 shl 16) or (80 shl 8) or 40
        assertEquals(opaqueCoral, MonochromeLuminanceConverter.argbToOpaqueColorArgb(opaqueCoral))

        // Fully transparent black composites over white -> opaque #FFFFFF
        assertEquals(0xFFFFFFFF.toInt(), MonochromeLuminanceConverter.argbToOpaqueColorArgb(0x00000000))

        // Semi-transparent color blends over white with opaque alpha
        val semiRed = (0x80 shl 24) or (200 shl 16) or (0 shl 8) or 0
        val blended = MonochromeLuminanceConverter.argbToOpaqueColorArgb(semiRed)
        assertEquals(0xFF, blended ushr 24)
        val r = (blended shr 16) and 0xFF
        val g = (blended shr 8) and 0xFF
        val b = blended and 0xFF
        assertTrue(r > g && g == b && g in 120..135)

        val pixels = intArrayOf(0x00000000, opaqueCoral)
        MonochromeLuminanceConverter.convertPixelsToOpaqueColorInPlace(pixels)
        assertEquals(0xFFFFFFFF.toInt(), pixels[0])
        assertEquals(opaqueCoral, pixels[1])
    }

    @Test
    fun `ImageHeaderSniffer parses GIF, JPEG across large APP segment, and WebP VP8 VP8L VP8X`() {
        val gif = "GIF89a".toByteArray(StandardCharsets.US_ASCII) +
            byteArrayOf(0x80.toByte(), 0x02, 0xE0.toByte(), 0x01)
        assertEquals(640 to 480, ImageHeaderSniffer.sniffBytes(gif))

        // JPEG with >4KB APP1 EXIF segment on disk to exercise sniffFile 64KB fallback
        val app1PayloadLen = 5_000
        val app1SegLen = app1PayloadLen + 2
        val jpeg = ByteArray(2 + 2 + app1SegLen + 11)
        var p = 0
        jpeg[p++] = 0xFF.toByte(); jpeg[p++] = 0xD8.toByte()
        jpeg[p++] = 0xFF.toByte(); jpeg[p++] = 0xE1.toByte()
        jpeg[p++] = ((app1SegLen ushr 8) and 0xFF).toByte()
        jpeg[p++] = (app1SegLen and 0xFF).toByte()
        p += app1PayloadLen
        jpeg[p++] = 0xFF.toByte(); jpeg[p++] = 0xC0.toByte()
        jpeg[p++] = 0x00; jpeg[p++] = 0x09; jpeg[p++] = 0x08
        jpeg[p++] = 0x02; jpeg[p++] = 0x58 // height = 600
        jpeg[p++] = 0x03; jpeg[p] = 0x20 // width = 800

        val tmpFile = tempFolder.newFile("header_sniff.jpg")
        tmpFile.writeBytes(jpeg)
        assertEquals(800 to 600, ImageHeaderSniffer.sniffFile(tmpFile))

        val vp8 = ByteArray(30)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8, 0)
        "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8, 8)
        "VP8 ".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8, 12)
        vp8[26] = 0xE0.toByte(); vp8[27] = 0x01
        vp8[28] = 0xD0.toByte(); vp8[29] = 0x02
        assertEquals(480 to 720, ImageHeaderSniffer.sniffBytes(vp8))

        val vp8l = ByteArray(30)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8l, 0)
        "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8l, 8)
        "VP8L".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8l, 12)
        vp8l[21] = 0x3F; vp8l[22] = 0xC1.toByte(); vp8l[23] = 0x3B; vp8l[24] = 0x00
        assertEquals(320 to 240, ImageHeaderSniffer.sniffBytes(vp8l))

        val vp8x = ByteArray(30)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8x, 0)
        "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8x, 8)
        "VP8X".toByteArray(StandardCharsets.US_ASCII).copyInto(vp8x, 12)
        vp8x[24] = 0xFF.toByte(); vp8x[25] = 0x03; vp8x[26] = 0x00
        vp8x[27] = 0xFF.toByte(); vp8x[28] = 0x02; vp8x[29] = 0x00
        assertEquals(1024 to 768, ImageHeaderSniffer.sniffBytes(vp8x))
    }

    @Test
    fun `MonochromeArtworkCache strips preview suffixes before full-res suffixes`() {
        assertEquals(".sm.v2.png", MonochromeArtworkCache.PREVIEW_PNG_SUFFIX)
        assertEquals(".sm.color.png", MonochromeArtworkCache.COLOR_PREVIEW_PNG_SUFFIX)
        assertEquals(".v2.png", MonochromeArtworkCache.PNG_SUFFIX)
        assertEquals(".color.png", MonochromeArtworkCache.COLOR_PNG_SUFFIX)

        val dir = tempFolder.newFolder("artwork_cache_suffix_test")
        val cache = MonochromeArtworkCache(
            cacheDir = dir,
            bitmapDecoder = { null },
        )
        assertEquals(".sm.v2.png", cache.previewSuffixFor(colorMode = false))
        assertEquals(".sm.color.png", cache.previewSuffixFor(colorMode = true))

        assertTrue(MonochromeArtworkCache.isTranscodedPngName("hero.sm.v2.png"))
        assertTrue(MonochromeArtworkCache.isTranscodedPngName("hero.sm.color.png"))
        assertTrue(MonochromeArtworkCache.isTranscodedPngName("hero.v2.png"))
        assertTrue(MonochromeArtworkCache.isTranscodedPngName("hero.color.png"))
        assertFalse(MonochromeArtworkCache.isTranscodedPngName("hero.png"))

        assertEquals("hero", MonochromeArtworkCache.stripTranscodedPngSuffix("hero.sm.v2.png"))
        assertEquals("hero", MonochromeArtworkCache.stripTranscodedPngSuffix("hero.sm.color.png"))
        assertEquals("hero", MonochromeArtworkCache.stripTranscodedPngSuffix("hero.v2.png"))
        assertEquals("hero", MonochromeArtworkCache.stripTranscodedPngSuffix("hero.color.png"))
        assertNull(MonochromeArtworkCache.stripTranscodedPngSuffix("hero.png"))
    }

    @Test
    fun `compressed monochrome and color helpers validate headers and reject corrupt bytes`() {
        assertEquals(80, MonochromeLuminanceConverter.PREVIEW_IMAGE_JPEG_QUALITY)
        val gif = "GIF89a".toByteArray(StandardCharsets.US_ASCII) +
            byteArrayOf(0x80.toByte(), 0x02, 0xE0.toByte(), 0x01)
        assertNotNull(MonochromeLuminanceConverter.transcodeToCompressedMonochrome(gif, 480, 720))
        assertNotNull(MonochromeLuminanceConverter.transcodeToCompressedColor(gif, 640, 960, quality = 75))
        assertNull(MonochromeLuminanceConverter.transcodeToCompressedMonochrome(byteArrayOf(1, 2, 3), 480, 720))
        assertNull(MonochromeLuminanceConverter.transcodeToCompressedColor(byteArrayOf(1, 2, 3), 640, 960))
        assertNull(MonochromeLuminanceConverter.transcodeToMonochromePng(byteArrayOf(), 480, 800))
        assertNull(MonochromeLuminanceConverter.transcodeToCompressedMonochrome(byteArrayOf(), 480, 720))
        assertNull(MonochromeLuminanceConverter.transcodeToCompressedColor(byteArrayOf(), 640, 960))
        assertNull(MonochromeLuminanceConverter.decodeSampledRgb565(byteArrayOf(), 480, 800))
        assertNull(MonochromeLuminanceConverter.decodeSampledRgb565(byteArrayOf(1, 2, 3), 480, 800))
    }

    @Test
    fun `MonochromeArtworkCache fetches distinct keys concurrently, coalesces same-key callers, and respects clearCache generation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("artwork_cache_concurrency_test")
        val cache = MonochromeArtworkCache(
            cacheDir = dir,
            ioDispatcher = dispatcher,
            bitmapDecoder = { null },
        )

        // 1. Distinct keys must run concurrently without serializing on a global lock
        val keyAEntered = CompletableDeferred<Unit>()
        val keyBEntered = CompletableDeferred<Unit>()
        val releaseBoth = CompletableDeferred<Unit>()

        val fetchA = async {
            cache.getOrFetchBytesWithModeMatch("key-alpha") { _, _ ->
                keyAEntered.complete(Unit)
                releaseBoth.await()
                byteArrayOf(1, 2, 3)
            }
        }
        val fetchB = async {
            cache.getOrFetchBytesWithModeMatch("key-beta") { _, _ ->
                keyBEntered.complete(Unit)
                releaseBoth.await()
                byteArrayOf(4, 5, 6)
            }
        }
        testScheduler.runCurrent()
        assertTrue("key-alpha should enter fetch concurrently", keyAEntered.isCompleted)
        assertTrue("key-beta should enter fetch concurrently without waiting for key-alpha", keyBEntered.isCompleted)
        releaseBoth.complete(Unit)
        assertArrayEquals(byteArrayOf(1, 2, 3), fetchA.await()?.first)
        assertArrayEquals(byteArrayOf(4, 5, 6), fetchB.await()?.first)

        // 2. Same-key callers coalesce so only one network/transcode runs
        val sameKeyCalls = AtomicInteger(0)
        val sameKeyEntered = CompletableDeferred<Unit>()
        val releaseSameKey = CompletableDeferred<Unit>()
        val firstSame = async {
            cache.getOrFetchFile("key-same") { _, _ ->
                sameKeyCalls.incrementAndGet()
                sameKeyEntered.complete(Unit)
                releaseSameKey.await()
                byteArrayOf(7, 8, 9)
            }
        }
        val secondSame = async {
            sameKeyEntered.await()
            cache.getOrFetchFile("key-same") { _, _ ->
                sameKeyCalls.incrementAndGet()
                byteArrayOf(9, 9, 9)
            }
        }
        testScheduler.runCurrent()
        releaseSameKey.complete(Unit)
        val file1 = firstSame.await()
        val file2 = secondSame.await()
        assertNotNull(file1)
        assertEquals(file1, file2)
        assertEquals(1, sameKeyCalls.get())

        // 3. clearCache() invalidates in-flight fetch via artworkGeneration so nothing is written to disk
        val staleEntered = CompletableDeferred<Unit>()
        val releaseStale = CompletableDeferred<Unit>()
        val staleFetch = async {
            cache.getOrFetchFile("key-stale") { _, _ ->
                staleEntered.complete(Unit)
                releaseStale.await()
                byteArrayOf(10, 11, 12)
            }
        }
        testScheduler.runCurrent()
        assertTrue(staleEntered.isCompleted)
        cache.clearCache()
        releaseStale.complete(Unit)
        assertNull(staleFetch.await())
        assertFalse(cache.cachedFileFor("key-stale").exists())
    }

    @Test
    fun `MonochromeArtworkCache isPreview isolates thumb memory keys, sm files, key locks, and removeModeEntry`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("artwork_cache_preview_test")
        var isColor = false
        val cache = MonochromeArtworkCache(
            cacheDir = dir,
            ioDispatcher = dispatcher,
            colorModeProvider = { isColor },
            bitmapDecoder = { null },
        )

        assertEquals("mono:pod-1", cache.memoryKey("pod-1", colorMode = false, isPreview = false))
        assertEquals("color:pod-1", cache.memoryKey("pod-1", colorMode = true, isPreview = false))
        assertEquals("thumb:mono:pod-1", cache.memoryKey("pod-1", colorMode = false, isPreview = true))
        assertEquals("thumb:color:pod-1", cache.memoryKey("pod-1", colorMode = true, isPreview = true))

        assertTrue(cache.cachedFileFor("pod-1", colorMode = false, isPreview = true).name.endsWith(".sm.v2.png"))
        assertTrue(cache.cachedFileFor("pod-1", colorMode = true, isPreview = true).name.endsWith(".sm.color.png"))

        // Full-res and preview fetches for the SAME cacheKey use distinct key locks ("stem" vs "sm:stem") and run concurrently
        val fullEntered = CompletableDeferred<Unit>()
        val previewEntered = CompletableDeferred<Unit>()
        val releaseBoth = CompletableDeferred<Unit>()

        val fullJob = async {
            cache.getOrFetchBytesWithModeMatch("pod-1", colorMode = false, isPreview = false) { _, _ ->
                fullEntered.complete(Unit)
                releaseBoth.await()
                byteArrayOf(1, 1, 1)
            }
        }
        val previewJob = async {
            cache.getOrFetchBytesWithModeMatch("pod-1", colorMode = false, isPreview = true) { _, _ ->
                previewEntered.complete(Unit)
                releaseBoth.await()
                byteArrayOf(2, 2, 2)
            }
        }
        testScheduler.runCurrent()
        assertTrue("Full fetch should enter concurrently with preview fetch", fullEntered.isCompleted)
        assertTrue("Preview fetch should enter concurrently without waiting for full fetch", previewEntered.isCompleted)
        releaseBoth.complete(Unit)

        assertArrayEquals(byteArrayOf(1, 1, 1), fullJob.await()?.first)
        assertArrayEquals(byteArrayOf(2, 2, 2), previewJob.await()?.first)
        assertTrue(cache.cachedFileFor("pod-1", colorMode = false, isPreview = false).exists())
        assertTrue(cache.cachedFileFor("pod-1", colorMode = false, isPreview = true).exists())

        // getOrFetchFile(isPreview = true) reads .sm.v2.png directly and offline color fallback serves .sm.v2.png
        val previewFile = cache.getOrFetchFile("pod-1", colorMode = false, isPreview = true) { _, _ ->
            error("Should hit disk preview file")
        }
        assertEquals(cache.cachedFileFor("pod-1", colorMode = false, isPreview = true), previewFile)

        val offlineColorFallback = cache.getOrFetchBytesWithModeMatch("pod-1", colorMode = true, isPreview = true) { _, _ ->
            null
        }
        assertArrayEquals(byteArrayOf(2, 2, 2), offlineColorFallback?.first)
        assertEquals(false, offlineColorFallback?.second)

        // removeModeEntry(isPreview = true) removes only the preview file and preserves the full-res file
        val removedKeys = mutableListOf<String>()
        cache.removeModeEntry("pod-1", colorMode = false, isPreview = true) { removedKeys += it }
        assertEquals(listOf("thumb:mono:pod-1"), removedKeys)
        assertFalse(cache.cachedFileFor("pod-1", colorMode = false, isPreview = true).exists())
        assertTrue(cache.cachedFileFor("pod-1", colorMode = false, isPreview = false).exists())
    }

    @Test
    fun `MonochromeArtworkCache custom previewSuffixTag isolates sm480 files and prunes stale legacy sm files`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("artwork_cache_custom_preview_tag_test")
        val cache = MonochromeArtworkCache(
            cacheDir = dir,
            ioDispatcher = dispatcher,
            bitmapDecoder = { null },
            previewSuffixTag = "sm480",
        )
        assertEquals(".sm480.v2.png", cache.previewSuffixFor(colorMode = false))
        assertEquals(".sm480.color.png", cache.previewSuffixFor(colorMode = true))

        val invalidBlankCache = MonochromeArtworkCache(
            cacheDir = dir,
            ioDispatcher = dispatcher,
            bitmapDecoder = { null },
            previewSuffixTag = "  ",
        )
        assertEquals(".sm.v2.png", invalidBlankCache.previewSuffixFor(colorMode = false))
        val invalidSlashCache = MonochromeArtworkCache(
            cacheDir = dir,
            ioDispatcher = dispatcher,
            bitmapDecoder = { null },
            previewSuffixTag = "sm/480",
        )
        assertEquals(".sm.color.png", invalidSlashCache.previewSuffixFor(colorMode = true))

        assertEquals("pod-keep", cache.stripActiveTranscodedPngSuffix("pod-keep.sm480.v2.png"))
        assertEquals("pod-keep", cache.stripActiveTranscodedPngSuffix("pod-keep.sm480.color.png"))
        assertEquals("pod-keep", cache.stripActiveTranscodedPngSuffix("pod-keep.color.png"))
        assertEquals("pod-keep.sm", cache.stripActiveTranscodedPngSuffix("pod-keep.sm.color.png"))
        assertEquals("pod-keep.sm", cache.stripActiveTranscodedPngSuffix("pod-keep.sm.v2.png"))

        val activeHiResColorThumb = cache.cachedFileFor("pod-keep", colorMode = true, isPreview = true)
        val activeHiResMonoThumb = cache.cachedFileFor("pod-keep", colorMode = false, isPreview = true)
        val activeFullColor = cache.cachedFileFor("pod-keep", colorMode = true, isPreview = false)
        val legacySmColor = java.io.File(dir, "pod-keep.sm.color.png")
        val legacySmMono = java.io.File(dir, "pod-keep.sm.v2.png")
        val orphanHiResThumb = cache.cachedFileFor("pod-drop", colorMode = true, isPreview = true)

        listOf(
            activeHiResColorThumb,
            activeHiResMonoThumb,
            activeFullColor,
            legacySmColor,
            legacySmMono,
            orphanHiResThumb,
        ).forEach { file ->
            file.parentFile?.mkdirs()
            file.writeBytes(byteArrayOf(1, 2, 3))
        }

        cache.pruneOrphanedFiles(
            retainMemoryKeyPredicate = { true },
            retainStemPredicate = { stem -> stem == "pod-keep" },
        )

        assertTrue(activeHiResColorThumb.exists())
        assertTrue(activeHiResMonoThumb.exists())
        assertTrue(activeFullColor.exists())
        assertFalse(legacySmColor.exists())
        assertFalse(legacySmMono.exists())
        assertFalse(orphanHiResThumb.exists())
    }

    @Test
    fun `MonochromeArtworkCache clearCache bumps generation and clears RAM after disk deletion`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("artwork_cache_clear_post_delete_test")
        val cache = MonochromeArtworkCache(
            cacheDir = dir,
            ioDispatcher = dispatcher,
            bitmapDecoder = { null },
        )
        val preExistingFile = cache.cachedFileFor("key-raced")
        preExistingFile.writeBytes(byteArrayOf(1, 2, 3, 4))

        var genAfterPreLockBump = -1L
        var fileExistedAtPreLockCallback = false
        var fileExistedAtPostDeleteCallback = true
        var callbackCount = 0
        val ramMirror = mutableMapOf<String, ByteArray>()

        val clearJob = async {
            cache.clearCache {
                callbackCount++
                if (callbackCount == 1) {
                    genAfterPreLockBump = cache.currentGeneration()
                    fileExistedAtPreLockCallback = preExistingFile.exists()
                } else {
                    fileExistedAtPostDeleteCallback = preExistingFile.exists()
                    ramMirror.clear()
                }
            }
        }

        // Simulate a concurrent reader that starts AFTER the pre-lock generation bump
        // and reads the still-present file before maintenanceMutex deletes it.
        val midClearGen = cache.currentGeneration()
        assertTrue(preExistingFile.exists())
        val racedBytes = cache.readBoundedFileBytes(preExistingFile)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), racedBytes)
        ramMirror["mono:key-raced"] = racedBytes!!

        testScheduler.advanceUntilIdle()
        clearJob.await()

        assertEquals(2, callbackCount)
        assertTrue("File should still exist at pre-lock callback", fileExistedAtPreLockCallback)
        assertFalse("File must be deleted before post-delete callback", fileExistedAtPostDeleteCallback)
        assertFalse(preExistingFile.exists())
        assertTrue("clearCache must bump generation again after disk deletion", cache.currentGeneration() > genAfterPreLockBump)
        assertFalse("Mid-clear generation must be invalidated after clearCache completes", cache.isGenerationCurrent(midClearGen))
        assertTrue("Post-delete clear callback must wipe entries inserted during clear window", ramMirror.isEmpty())
        assertNull(
            cache.decodeAndCacheBitmap(
                memKey = "mono:key-raced",
                expectedGeneration = midClearGen,
                isExactModeMatch = true,
                bytes = racedBytes,
            ),
        )
    }

    @Test
    fun `MonochromeArtworkCache replaceModeEntry atomically swaps disk bytes, evicts RAM entry, and honors generation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("artwork_cache_replace_test")
        val oldBmp = allocateTestBitmap()

        val cache = MonochromeArtworkCache(
            cacheDir = dir,
            ioDispatcher = dispatcher,
            bitmapDecoder = { oldBmp },
        )
        val monoFile = cache.cachedFileFor("pod-rep", colorMode = false, isPreview = false)
        val siblingColorFile = cache.cachedFileFor("pod-rep", colorMode = true, isPreview = false)
        monoFile.writeBytes(byteArrayOf(1, 2, 3))
        siblingColorFile.writeBytes(byteArrayOf(9, 9, 9))
        assertNotNull(cache.warmDiskCachedBitmapIfPresent("pod-rep"))
        assertNotNull(cache.peekCachedBitmapOrNull("pod-rep"))

        val evictedKeys = mutableListOf<String>()
        val replaced = cache.replaceModeEntry(
            cacheKey = "pod-rep",
            colorMode = false,
            isPreview = false,
            transcodedBytes = byteArrayOf(4, 5, 6, 7),
            expectedGeneration = cache.currentGeneration(),
            onReplacedLocked = { evictedKeys.add(it) },
        )
        assertTrue(replaced)
        assertArrayEquals(byteArrayOf(4, 5, 6, 7), monoFile.readBytes())
        assertArrayEquals(byteArrayOf(9, 9, 9), siblingColorFile.readBytes())
        assertNull("Stale RAM bitmap must be evicted on replaceModeEntry", cache.peekCachedBitmapOrNull("pod-rep"))
        assertEquals(listOf("mono:pod-rep"), evictedKeys)

        // Rejects stale generation and empty/blank inputs
        val staleGen = cache.currentGeneration()
        cache.clearCache()
        assertFalse(
            cache.replaceModeEntry(
                cacheKey = "pod-rep",
                colorMode = false,
                transcodedBytes = byteArrayOf(8, 8),
                expectedGeneration = staleGen,
            ),
        )
        assertFalse(monoFile.exists())
        assertFalse(
            cache.replaceModeEntry(
                cacheKey = "pod-rep",
                colorMode = false,
                transcodedBytes = ByteArray(0),
            ),
        )
        assertFalse(
            cache.replaceModeEntry(
                cacheKey = "   ",
                colorMode = false,
                transcodedBytes = byteArrayOf(1, 2),
            ),
        )
    }

    @Test
    fun `MonochromeLuminanceConverter enforces source image dimension and pixel ceilings before decoding`() {
        assertEquals(32_768, MonochromeLuminanceConverter.MAX_SOURCE_IMAGE_DIM_PX)
        assertEquals(48_000_000L, MonochromeLuminanceConverter.MAX_SOURCE_IMAGE_PIXELS)
        assertEquals(16_384, MonochromeLuminanceConverter.MAX_TALL_OUTPUT_HEIGHT_PX)
        assertTrue(MonochromeLuminanceConverter.isWithinSourcePixelLimits(100, 100))
        assertTrue(MonochromeLuminanceConverter.isWithinSourcePixelLimits(8_192, 4_000))
        assertTrue(MonochromeLuminanceConverter.isWithinSourcePixelLimits(1_480, 24_866)) // xkcd #3338 2x (~36.8M px)
        assertTrue(MonochromeLuminanceConverter.isWithinSourcePixelLimits(32_768, 1_400))
        assertFalse(MonochromeLuminanceConverter.isWithinSourcePixelLimits(32_769, 100))
        assertFalse(MonochromeLuminanceConverter.isWithinSourcePixelLimits(100, 32_769))
        assertFalse(MonochromeLuminanceConverter.isWithinSourcePixelLimits(7_000, 7_000)) // 49M > 48M
        assertFalse(MonochromeLuminanceConverter.isWithinSourcePixelLimits(0, 100))

        fun syntheticPngHeader(width: Int, height: Int): ByteArray = ByteArray(24).apply {
            this[0] = 0x89.toByte()
            this[1] = 'P'.code.toByte()
            this[2] = 'N'.code.toByte()
            this[3] = 'G'.code.toByte()
            this[16] = (width ushr 24).toByte()
            this[17] = (width ushr 16).toByte()
            this[18] = (width ushr 8).toByte()
            this[19] = width.toByte()
            this[20] = (height ushr 24).toByte()
            this[21] = (height ushr 16).toByte()
            this[22] = (height ushr 8).toByte()
            this[23] = height.toByte()
        }

        val okPng = syntheticPngHeader(1200, 1600)
        assertNotNull(MonochromeLuminanceConverter.transcodeToMonochromePng(okPng, 800, 800))

        val tallComicPng = syntheticPngHeader(1_480, 24_866)
        assertNotNull(MonochromeLuminanceConverter.transcodeToMonochromePng(tallComicPng, 1080, 16_384))

        val tooWidePng = syntheticPngHeader(32_769, 100)
        assertNull(MonochromeLuminanceConverter.transcodeToMonochromePng(tooWidePng, 800, 800))
        assertNull(MonochromeLuminanceConverter.transcodeToColorPng(tooWidePng, 800, 800))

        val pixelBombPng = syntheticPngHeader(7_000, 7_000)
        assertNull(MonochromeLuminanceConverter.transcodeToMonochromePng(pixelBombPng, 800, 800))
        assertNull(MonochromeLuminanceConverter.transcodeToCompressedColor(pixelBombPng, 800, 800))
    }

    @Test
    fun `computeTallAwareTargetBounds, clampRegionBounds, and strict sample size enforce tall and texture bounds`() {
        // Non-tall images keep exact base bounds
        assertEquals(
            1080 to 1620,
            MonochromeLuminanceConverter.computeTallAwareTargetBounds(1200, 2400, 1080, 1620),
        )
        assertEquals(
            480 to 720,
            MonochromeLuminanceConverter.computeTallAwareTargetBounds(0, 6000, 480, 720),
        )

        // 357 x 6000 xkcd comic keeps full height under both preview (2.5MP) and full-res (8MP) budgets
        val (xkcdPreviewW, xkcdPreviewH) = MonochromeLuminanceConverter.computeTallAwareTargetBounds(
            srcWidthPx = 357,
            srcHeightPx = 6000,
            baseMaxWidthPx = 480,
            baseMaxHeightPx = 720,
            maxTotalPixels = MonochromeLuminanceConverter.PREVIEW_TALL_TRANSCODE_MAX_PIXELS,
        )
        assertEquals(480, xkcdPreviewW)
        assertTrue("Expected tall preview height >= 6000, got $xkcdPreviewH", xkcdPreviewH >= 6000)

        val (xkcdFullW, xkcdFullH) = MonochromeLuminanceConverter.computeTallAwareTargetBounds(
            srcWidthPx = 357,
            srcHeightPx = 6000,
            baseMaxWidthPx = 1080,
            baseMaxHeightPx = 1620,
            maxTotalPixels = MonochromeLuminanceConverter.DEFAULT_TALL_TRANSCODE_MAX_PIXELS,
        )
        assertEquals(1080, xkcdFullW)
        assertEquals(16_384, xkcdFullH)

        // Wide tall strip (2000 x 12000) is width-bound: caps width to 1080 and keeps exact 7407 height
        val (wideFullW, wideFullH) = MonochromeLuminanceConverter.computeTallAwareTargetBounds(
            srcWidthPx = 2000,
            srcHeightPx = 12_000,
            baseMaxWidthPx = 1080,
            baseMaxHeightPx = 1620,
            maxTotalPixels = 8_000_000L,
        )
        assertEquals(1080, wideFullW)
        assertEquals(8_000_000L / 1080L, wideFullH.toLong())

        // Height-bound ultra-tall retina comic (1480 x 24866) uses full 8MP full-res and 2.5MP preview budgets
        val (xkcd2xFullW, xkcd2xFullH) = MonochromeLuminanceConverter.computeTallAwareTargetBounds(
            srcWidthPx = 1480,
            srcHeightPx = 24_866,
            baseMaxWidthPx = 1080,
            baseMaxHeightPx = 1620,
            maxTotalPixels = 8_000_000L,
        )
        assertEquals(1080, xkcd2xFullW)
        assertEquals(11_593, xkcd2xFullH)

        val (xkcd2xPreviewW, xkcd2xPreviewH) = MonochromeLuminanceConverter.computeTallAwareTargetBounds(
            srcWidthPx = 1480,
            srcHeightPx = 24_866,
            baseMaxWidthPx = 480,
            baseMaxHeightPx = 720,
            maxTotalPixels = 2_500_000L,
        )
        assertEquals(480, xkcd2xPreviewW)
        assertEquals(6_481, xkcd2xPreviewH)

        // clampRegionBounds clamps overflow/negative coords and rejects empty/disjoint rects
        assertEquals(
            MonochromeLuminanceConverter.ClampedRegionPx(left = 0, top = 100, right = 357, bottom = 500),
            MonochromeLuminanceConverter.clampRegionBounds(357, 6000, -20, 100, 500, 400),
        )
        assertEquals(
            MonochromeLuminanceConverter.ClampedRegionPx(left = 0, top = 5800, right = 357, bottom = 6000),
            MonochromeLuminanceConverter.clampRegionBounds(357, 6000, 0, 5800, 357, 1000),
        )
        assertNull(MonochromeLuminanceConverter.clampRegionBounds(357, 6000, 0, 6000, 357, 500))
        assertNull(MonochromeLuminanceConverter.clampRegionBounds(357, 6000, 0, 100, 0, 500))
        assertNull(MonochromeLuminanceConverter.clampRegionBounds(0, 6000, 0, 100, 100, 500))

        // computeStrictPowerOfTwoSampleSize guarantees ceil(dim / sampleSize) <= max
        assertEquals(1, MonochromeLuminanceConverter.computeStrictPowerOfTwoSampleSize(480, 720, 480, 720))
        assertEquals(2, MonochromeLuminanceConverter.computeStrictPowerOfTwoSampleSize(481, 720, 480, 720))
        assertEquals(4, MonochromeLuminanceConverter.computeStrictPowerOfTwoSampleSize(357, 6000, 2048, 2048))
    }

    @Test
    fun `computeViewerTargetBounds caps standard, 48MP, and tall comic images cleanly without upscaling`() {
        assertEquals(92, MonochromeLuminanceConverter.VIEWER_COLOR_JPEG_QUALITY)
        assertEquals(3_200, MonochromeLuminanceConverter.VIEWER_MAX_STANDARD_DIM_PX)
        assertEquals(2_048, MonochromeLuminanceConverter.VIEWER_TALL_BASE_WIDTH_PX)
        assertEquals(12_000_000L, MonochromeLuminanceConverter.VIEWER_STANDARD_MAX_PIXELS)
        assertEquals(16_000_000L, MonochromeLuminanceConverter.VIEWER_TALL_MAX_PIXELS)

        // Invalid/non-positive dimensions fall back safely to standard max box
        assertEquals(3_200 to 3_200, MonochromeLuminanceConverter.computeViewerTargetBounds(0, 1000))
        assertEquals(3_200 to 3_200, MonochromeLuminanceConverter.computeViewerTargetBounds(1000, -1))

        // Small image: never upscales beyond source dimensions
        assertEquals(800 to 600, MonochromeLuminanceConverter.computeViewerTargetBounds(800, 600))
        assertEquals(1600 to 3200, MonochromeLuminanceConverter.computeViewerTargetBounds(1600, 3200))

        // Wide landscape (> 3200px wide): caps long edge to 3200 preserving aspect ratio
        assertEquals(3_200 to 1_600, MonochromeLuminanceConverter.computeViewerTargetBounds(6_400, 3_200))
        assertEquals(3_200 to 2_400, MonochromeLuminanceConverter.computeViewerTargetBounds(4_000, 3_000))

        // 48MP standard image (8000x6000): respects both 3200px dim cap and 12MP pixel budget
        val (hugeW, hugeH) = MonochromeLuminanceConverter.computeViewerTargetBounds(8_000, 6_000)
        assertEquals(3_200, hugeW)
        assertEquals(2_400, hugeH)
        assertTrue(hugeW.toLong() * hugeH.toLong() <= MonochromeLuminanceConverter.VIEWER_STANDARD_MAX_PIXELS)

        // Tall comic (srcH > srcW * 2): uses 2048 base width & 16MP tall pixel budget
        val (tallW, tallH) = MonochromeLuminanceConverter.computeViewerTargetBounds(2_000, 12_000)
        assertEquals(2_048, tallW)
        assertEquals(9_797, tallH) // floor(sqrt(16_000_000 * 6))
        val scaledTallW = (2_000.0 * tallH / 12_000.0).toLong()
        assertTrue(scaledTallW * tallH.toLong() <= MonochromeLuminanceConverter.VIEWER_TALL_MAX_PIXELS)

        val (xkcd2xW, xkcd2xH) = MonochromeLuminanceConverter.computeViewerTargetBounds(1_480, 24_866)
        assertEquals(2_048, xkcd2xW)
        assertEquals(MonochromeLuminanceConverter.MAX_TALL_OUTPUT_HEIGHT_PX, xkcd2xH)
    }
}
