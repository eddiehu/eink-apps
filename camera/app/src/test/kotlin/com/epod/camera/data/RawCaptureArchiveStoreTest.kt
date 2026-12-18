package com.epod.camera.data

import com.epod.camera.model.EvBias
import com.epod.camera.model.FlashMode
import com.epod.camera.model.QueuedShotMeta
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RawCaptureArchiveStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sampleMeta(
        id: String = "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
        timestampMs: Long = 1_797_552_000_000L,
    ) = QueuedShotMeta(
        id = id,
        stockId = "gold200",
        grainLevel = "normal",
        width = 4,
        height = 4,
        i420Bytes = 24L,
        tonemapLogApplied = true,
        iso = 200,
        exposureNs = 10_000_000L,
        rotationDeg = 90,
        timestampMs = timestampMs,
        wbMode = "auto",
        retryCount = 0,
        evBias = EvBias.PLUS_HALF.storageKey,
        flashMode = FlashMode.AUTO.storageKey,
        tonemapModeResult = 0,
    )

    @Test
    fun `archive writes i420 and json with expected stem and legacy meta backward compatibility`() {
        val rawDir = File(tmp.root, "raw")
        val srcFile = File(tmp.root, "source.i420").apply {
            writeBytes(ByteArray(24) { idx -> (idx + 1).toByte() })
        }
        val store = RawCaptureArchiveStore(
            rawDir = rawDir,
            availableBytesProvider = { 128L * 1024L * 1024L },
        )

        val meta = sampleMeta()
        assertTrue(store.archive(meta, srcFile))

        val stem = RawCaptureArchiveStore.buildFileStem(meta.timestampMs, meta.id)
        assertTrue(stem.startsWith("RAW_"))
        assertTrue(stem.endsWith("_a1b2c3d4"))

        val archivedI420 = File(rawDir, "$stem.i420")
        val archivedJson = File(rawDir, "$stem.json")
        val leftoverTmp = File(rawDir, "$stem.i420.tmp")
        assertTrue(archivedI420.isFile)
        assertTrue(archivedJson.isFile)
        assertFalse(leftoverTmp.exists())
        assertArrayEquals(srcFile.readBytes(), archivedI420.readBytes())

        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<QueuedShotMeta>(archivedJson.readText())
        assertEquals(meta, decoded)

        // Legacy JSON missing evBias/flashMode/tonemapModeResult deserializes cleanly with defaults
        val legacyJson = """
            {
              "id": "legacy-1",
              "stockId": "neutral",
              "grainLevel": "off",
              "width": 4,
              "height": 4,
              "i420Bytes": 24,
              "tonemapLogApplied": false,
              "iso": 100,
              "exposureNs": 1000,
              "rotationDeg": 0,
              "timestampMs": 1000,
              "wbMode": "auto"
            }
        """.trimIndent()
        val legacyDecoded = Json { ignoreUnknownKeys = true }.decodeFromString<QueuedShotMeta>(legacyJson)
        assertEquals(EvBias.DEFAULT.storageKey, legacyDecoded.evBias)
        assertEquals(FlashMode.DEFAULT.storageKey, legacyDecoded.flashMode)
        assertEquals(-1, legacyDecoded.tonemapModeResult)
    }

    @Test
    fun `archive writes json last and cleans up i420 if json commit fails`() {
        val rawDir = File(tmp.root, "raw_fail_json").apply { mkdirs() }
        val srcFile = File(tmp.root, "source.i420").apply {
            writeBytes(ByteArray(24) { 7 })
        }
        val meta = sampleMeta()
        val stem = RawCaptureArchiveStore.buildFileStem(meta.timestampMs, meta.id)
        // Create a non-empty directory at <stem>.json so atomic move fails at the JSON step.
        val blockingDir = File(rawDir, "$stem.json").apply { mkdirs() }
        File(blockingDir, "keep").writeText("block")

        val store = RawCaptureArchiveStore(
            rawDir = rawDir,
            availableBytesProvider = { 128L * 1024L * 1024L },
        )
        assertFalse(store.archive(meta, srcFile))
        assertFalse(File(rawDir, "$stem.i420").exists())
        assertFalse(File(rawDir, "$stem.i420.tmp").exists())
    }

    @Test
    fun `archive returns false on low space or missing source file`() {
        val rawDir = File(tmp.root, "raw_low")
        val srcFile = File(tmp.root, "src.i420").apply { writeBytes(ByteArray(24)) }

        val lowSpaceStore = RawCaptureArchiveStore(
            rawDir = rawDir,
            availableBytesProvider = { RawCaptureArchiveStore.MIN_FREE_BYTES - 1L },
        )
        assertFalse(lowSpaceStore.archive(sampleMeta(), srcFile))
        assertEquals(0, lowSpaceStore.stats().count)

        val okStore = RawCaptureArchiveStore(
            rawDir = rawDir,
            availableBytesProvider = { RawCaptureArchiveStore.MIN_FREE_BYTES },
        )
        assertFalse(okStore.archive(sampleMeta(), File(tmp.root, "missing.i420")))
        assertEquals(0, okStore.stats().count)
    }

    @Test
    fun `stats ignores tmp files and clearAll removes json, i420, and tmp`() {
        val rawDir = File(tmp.root, "raw_stats").apply { mkdirs() }
        val srcFile = File(tmp.root, "src.i420").apply { writeBytes(ByteArray(24) { 3 }) }
        val store = RawCaptureArchiveStore(
            rawDir = rawDir,
            availableBytesProvider = { 128L * 1024L * 1024L },
        )
        assertTrue(store.archive(sampleMeta(id = "shot-11111111", timestampMs = 1_797_552_000_000L), srcFile))
        assertTrue(store.archive(sampleMeta(id = "shot-22222222", timestampMs = 1_797_552_001_000L), srcFile))
        File(rawDir, "orphan.i420.tmp").writeBytes(ByteArray(100))

        val stats = store.stats()
        assertEquals(2, stats.count)
        assertTrue(stats.totalBytes > 48L)
        assertTrue(store.formatSummary(stats).startsWith("2 saved · "))

        val removed = store.clearAll()
        assertEquals(2, removed)
        assertEquals(0, store.stats().count)
        assertEquals(0L, store.stats().totalBytes)
        assertEquals("0 saved · 0.0 MB", store.formatSummary(store.stats()))
        assertTrue(rawDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `unsafe and path-traversal shotIds stay strictly inside rawDir`() {
        val rawDir = File(tmp.root, "raw_safe")
        val srcFile = File(tmp.root, "src.i420").apply { writeBytes(ByteArray(24) { 9 }) }
        val store = RawCaptureArchiveStore(
            rawDirProvider = { rawDir },
            availableBytesProvider = { 128L * 1024L * 1024L },
        )

        val unsafeIds = listOf("../escape", "a/b", "___")
        unsafeIds.forEachIndexed { idx, badId ->
            assertTrue(
                "Expected archive to succeed safely for $badId",
                store.archive(sampleMeta(id = badId, timestampMs = 1_797_552_000_000L + idx * 1000L), srcFile),
            )
        }

        val canonicalRaw = rawDir.canonicalFile
        val files = rawDir.listFiles().orEmpty()
        assertEquals(6, files.size)
        for (file in files) {
            assertEquals(canonicalRaw, file.canonicalFile.parentFile)
            assertTrue(file.name.startsWith("RAW_"))
        }
        assertFalse(File(tmp.root, "escape.i420").exists())
        assertEquals(3, store.stats().count)
    }
}
