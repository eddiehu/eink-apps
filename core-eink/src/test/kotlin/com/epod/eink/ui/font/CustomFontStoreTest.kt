package com.epod.eink.ui.font

import android.net.TestTreeUri
import android.net.Uri
import com.epod.eink.security.EphemeralMemorySharedPreferences
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CustomFontStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        clearComposeFontCacheForTest()
    }

    private class FakeTreeSource : CustomFontTreeSource {
        val validTreeUris = HashSet<String>()
        val folderNames = HashMap<String, String>()
        val rootDocIds = HashMap<String, String>()
        val childrenByKey = HashMap<Pair<String, String>, List<CustomFontTreeEntry>>()
        val streamsByKey = HashMap<Pair<String, String>, ByteArray>()
        val rootErrors = HashMap<String, Throwable>()
        val dirErrors = HashMap<Pair<String, String>, Throwable>()

        val takenPermissions = mutableListOf<String>()
        val releasedPermissions = mutableListOf<String>()
        val queriedParents = mutableListOf<Pair<String, String>>()
        val openedDocIds = mutableListOf<String>()
        val bytesReadByDocId = HashMap<String, Int>()

        override fun parseUri(uriString: String): Uri? =
            uriString.takeIf { it.isNotBlank() }?.let(::TestTreeUri)

        override fun isTreeUri(treeUri: Uri): Boolean = treeUri.toString() in validTreeUris

        override fun takePersistableReadPermission(treeUri: Uri) {
            takenPermissions += treeUri.toString()
        }

        override fun releasePersistableReadPermission(treeUri: Uri) {
            releasedPermissions += treeUri.toString()
        }

        override fun queryFolderDisplayName(treeUri: Uri): String =
            folderNames[treeUri.toString()] ?: "Fonts"

        override fun getTreeDocumentId(treeUri: Uri): String? =
            rootDocIds[treeUri.toString()]

        override fun listChildren(treeUri: Uri, parentDocId: String): List<CustomFontTreeEntry> {
            val uriStr = treeUri.toString()
            queriedParents += uriStr to parentDocId
            if (parentDocId == rootDocIds[uriStr]) {
                rootErrors[uriStr]?.let { throw it }
            }
            dirErrors[uriStr to parentDocId]?.let { throw it }
            return childrenByKey[uriStr to parentDocId] ?: emptyList()
        }

        override fun openInputStream(treeUri: Uri, docId: String): InputStream? {
            openedDocIds += docId
            val payload = streamsByKey[treeUri.toString() to docId] ?: return null
            val base = ByteArrayInputStream(payload)
            return object : FilterInputStream(base) {
                override fun read(): Int {
                    val b = super.read()
                    if (b >= 0) {
                        bytesReadByDocId[docId] = (bytesReadByDocId[docId] ?: 0) + 1
                    }
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val count = super.read(b, off, len)
                    if (count > 0) {
                        bytesReadByDocId[docId] = (bytesReadByDocId[docId] ?: 0) + count
                    }
                    return count
                }
            }
        }
    }

    @Test
    fun warmFromCache_loadsManifestFamiliesAndPrecomputesFileStamp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempFolder.newFolder("cache_warm")
        val prefs = EphemeralMemorySharedPreferences()
        val fontFile = File(cacheDir, "WarmSerif.ttf").apply {
            writeBytes(buildMinimalSfnt(family1 = "Warm Serif"))
        }
        CustomFontStore.writeManifest(
            cacheDir = cacheDir,
            files = listOf(
                SniffedFontFile(
                    file = fontFile,
                    familyName = "Warm Serif",
                    subfamilyName = "Regular",
                    category = EInkFontCategory.SERIF,
                    usWeightClass = 400,
                    isItalic = false,
                    isVariableWght = false,
                    wghtMin = null,
                    wghtMax = null,
                ),
            ),
        )
        prefs.edit()
            .putString(CustomFontStore.KEY_FOLDER_URI, "content://tree/warm")
            .putString(CustomFontStore.KEY_FOLDER_NAME, "WarmFonts")
            .putLong(CustomFontStore.KEY_GENERATION, 3L)
            .apply()

        val store = CustomFontStore(
            fontCacheDir = cacheDir,
            prefs = prefs,
            ioDispatcher = dispatcher,
            treeSource = FakeTreeSource(),
        )
        store.warmFromCache()

        val state = store.state.value
        assertEquals("content://tree/warm", state.folderUri)
        assertEquals("WarmFonts", state.folderName)
        assertEquals(3L, state.generation)
        assertEquals(1, state.userFonts.size)
        val family = state.userFonts.single()
        assertEquals("Warm Serif", family.displayName)
        val src = family.source as EInkFontSource.CustomFiles
        assertNotEquals(0L, src.fileStamp)
    }

    @Test
    fun selectFolder_switchesFoldersReleasesOldUriOnSwitchAndRetainsOnSameUri() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempFolder.newFolder("cache_switch")
        val prefs = EphemeralMemorySharedPreferences()
        val source = FakeTreeSource()

        val uriA = "content://tree/folderA"
        val uriB = "content://tree/folderB"
        source.validTreeUris += listOf(uriA, uriB)
        source.folderNames[uriA] = "FolderA"
        source.folderNames[uriB] = "FolderB"
        source.rootDocIds[uriA] = "rootA"
        source.rootDocIds[uriB] = "rootB"
        source.childrenByKey[uriA to "rootA"] = listOf(
            CustomFontTreeEntry("docA1", "AlphaSerif.ttf", isDirectory = false, reportedSize = 256L),
        )
        source.streamsByKey[uriA to "docA1"] = buildMinimalSfnt(family1 = "Alpha Serif")
        source.childrenByKey[uriB to "rootB"] = listOf(
            CustomFontTreeEntry("docB1", "BetaSans.otf", isDirectory = false, reportedSize = 256L),
        )
        source.streamsByKey[uriB to "docB1"] = buildMinimalSfnt(
            sfntVersion = 0x4F54544F,
            family1 = "Beta Sans",
            sFamilyClass = 8 shl 8,
        )

        val store = CustomFontStore(cacheDir, prefs, dispatcher, source)
        val stateA = store.selectFolder(TestTreeUri(uriA))
        assertEquals(uriA, stateA.folderUri)
        assertEquals("FolderA", stateA.folderName)
        assertEquals(1L, stateA.generation)
        assertEquals(listOf("Alpha Serif"), stateA.userFonts.map { it.displayName })
        assertNull(stateA.lastError)
        assertEquals(listOf(uriA), source.takenPermissions)
        assertTrue(source.releasedPermissions.isEmpty())

        // Populate Compose cache with Alpha Serif so switch must evict it
        val alphaFirst = stateA.userFonts.single().toComposeFontFamily()
        assertEquals(1, composeFontCacheSizeForTest())

        // Reselecting same URI must NOT release its permission
        val stateAReselect = store.selectFolder(TestTreeUri(uriA))
        assertEquals(2L, stateAReselect.generation)
        assertTrue(source.releasedPermissions.isEmpty())

        // Switching to FolderB releases uriA and deletes AlphaSerif from disk cache
        val stateB = store.selectFolder(TestTreeUri(uriB))
        assertEquals(uriB, stateB.folderUri)
        assertEquals("FolderB", stateB.folderName)
        assertEquals(3L, stateB.generation)
        assertEquals(listOf("Beta Sans"), stateB.userFonts.map { it.displayName })
        assertEquals(listOf(uriA), source.releasedPermissions)
        assertEquals(uriB, prefs.getString(CustomFontStore.KEY_FOLDER_URI, null))
        assertEquals("FolderB", prefs.getString(CustomFontStore.KEY_FOLDER_NAME, null))
        assertEquals(0, composeFontCacheSizeForTest())
        assertEquals(1, CustomFontStore.readCachedManifest(cacheDir).size)
        val cachedFiles = cacheDir.listFiles { f -> f.name != "manifest.tsv" }.orEmpty()
        assertEquals(1, cachedFiles.size)
        assertNotEquals(alphaFirst, stateB.userFonts.single().toComposeFontFamily())
    }

    @Test
    fun selectFolder_rejectsNonTreeUriAndRetainsPriorStateOnScanFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempFolder.newFolder("cache_fail")
        val prefs = EphemeralMemorySharedPreferences()
        val source = FakeTreeSource()

        val uriA = "content://tree/folderA"
        val uriBadTree = "content://doc/notATree"
        val uriBroken = "content://tree/broken"
        source.validTreeUris += listOf(uriA, uriBroken)
        source.folderNames[uriA] = "FolderA"
        source.folderNames[uriBroken] = "BrokenFolder"
        source.rootDocIds[uriA] = "rootA"
        source.rootDocIds[uriBroken] = "rootBroken"
        source.childrenByKey[uriA to "rootA"] = listOf(
            CustomFontTreeEntry("docA1", "AlphaSerif.ttf", isDirectory = false, reportedSize = 256L),
        )
        source.streamsByKey[uriA to "docA1"] = buildMinimalSfnt(family1 = "Alpha Serif")
        source.rootErrors[uriBroken] = IllegalStateException("Provider permission revoked")

        val store = CustomFontStore(cacheDir, prefs, dispatcher, source)
        val initial = store.selectFolder(TestTreeUri(uriA))
        assertEquals(1, initial.userFonts.size)

        // Non-tree URI rejected before taking permissions or modifying prefs/fonts
        val invalidState = store.selectFolder(TestTreeUri(uriBadTree))
        assertNotNull(invalidState.lastError)
        assertEquals(uriA, invalidState.folderUri)
        assertEquals("FolderA", invalidState.folderName)
        assertEquals(1, invalidState.userFonts.size)
        assertEquals(listOf(uriA), source.takenPermissions)
        assertTrue(source.releasedPermissions.isEmpty())

        // Failed switch keeps previous FolderA metadata, prefs, cached files, and permission
        val failedSwitch = store.selectFolder(TestTreeUri(uriBroken))
        assertFalse(failedSwitch.isScanning)
        assertNotNull(failedSwitch.lastError)
        assertEquals(uriA, failedSwitch.folderUri)
        assertEquals("FolderA", failedSwitch.folderName)
        assertEquals(1L, failedSwitch.generation)
        assertEquals(listOf("Alpha Serif"), failedSwitch.userFonts.map { it.displayName })
        assertEquals(uriA, prefs.getString(CustomFontStore.KEY_FOLDER_URI, null))
        assertEquals("FolderA", prefs.getString(CustomFontStore.KEY_FOLDER_NAME, null))
        assertTrue(source.releasedPermissions.isEmpty())
        assertEquals(1, CustomFontStore.readCachedManifest(cacheDir).size)
    }

    @Test
    fun rescanFolder_rootFailurePreservesExistingCacheAndClearFolderWipesAll() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempFolder.newFolder("cache_rescan_clear")
        val prefs = EphemeralMemorySharedPreferences()
        val source = FakeTreeSource()

        val uriA = "content://tree/folderA"
        source.validTreeUris += uriA
        source.folderNames[uriA] = "FolderA"
        source.rootDocIds[uriA] = "rootA"
        source.childrenByKey[uriA to "rootA"] = listOf(
            CustomFontTreeEntry("docA1", "AlphaSerif.ttf", isDirectory = false, reportedSize = 256L),
            CustomFontTreeEntry("subBad", "BrokenSubdir", isDirectory = true, reportedSize = 0L),
        )
        source.streamsByKey[uriA to "docA1"] = buildMinimalSfnt(family1 = "Alpha Serif")
        source.dirErrors[uriA to "subBad"] = SecurityException("Subdir blocked")

        val store = CustomFontStore(cacheDir, prefs, dispatcher, source)
        val scanned = store.selectFolder(TestTreeUri(uriA))
        assertEquals(1, scanned.userFonts.size)
        assertNull(scanned.lastError)

        // Root failure on rescan preserves cached fonts & manifest
        source.rootErrors[uriA] = IllegalStateException("Null cursor")
        val rescanFailed = store.rescanFolder()
        assertNotNull(rescanFailed.lastError)
        assertEquals(1, rescanFailed.userFonts.size)
        assertEquals(1, CustomFontStore.readCachedManifest(cacheDir).size)

        // Null rootDocId also triggers root failure & preserves cache
        source.rootErrors.remove(uriA)
        source.rootDocIds.remove(uriA)
        val nullRootFailed = store.rescanFolder()
        assertNotNull(nullRootFailed.lastError)
        assertEquals(1, nullRootFailed.userFonts.size)
        assertEquals(1, CustomFontStore.readCachedManifest(cacheDir).size)

        // clearFolder releases permission, deletes cache, evicts custom Compose cache, bumps generation
        val bundledFamily = EInkFontCatalog.findById("literata")!!
        val bundledCached = bundledFamily.toComposeFontFamily()
        val customCached = rescanFailed.userFonts.single().toComposeFontFamily()
        assertEquals(2, composeFontCacheSizeForTest())

        val cleared = store.clearFolder()
        assertNull(cleared.folderUri)
        assertNull(cleared.folderName)
        assertTrue(cleared.userFonts.isEmpty())
        assertEquals(2L, cleared.generation)
        assertEquals(listOf(uriA), source.releasedPermissions)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, composeFontCacheSizeForTest())
        assertSame(bundledCached, peekCachedComposeFontFamily(bundledFamily))
        assertNull(peekCachedComposeFontFamily(rescanFailed.userFonts.single()))
        assertNotEquals(bundledCached, customCached)
    }

    @Test
    fun scanTreeIntoCache_enforcesVisitedDocIdsCycleGuardAndInspectedEntryCap() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempFolder.newFolder("cache_cycles_cap")
        val prefs = EphemeralMemorySharedPreferences()
        val source = FakeTreeSource()

        val uriCycle = "content://tree/cycle"
        source.validTreeUris += uriCycle
        source.rootDocIds[uriCycle] = "root"
        val manyDirs = (1..200).map { idx ->
            CustomFontTreeEntry("dir_$idx", "Dir$idx", isDirectory = true, reportedSize = 0L)
        }
        source.childrenByKey[uriCycle to "root"] = listOf(
            CustomFontTreeEntry("root", "SelfLoop", isDirectory = true, reportedSize = 0L),
            CustomFontTreeEntry("dir_1", "Dir1", isDirectory = true, reportedSize = 0L),
        ) + manyDirs
        source.childrenByKey[uriCycle to "dir_1"] = listOf(
            CustomFontTreeEntry("root", "BackToRoot", isDirectory = true, reportedSize = 0L),
            CustomFontTreeEntry("dir_1", "BackToSelf", isDirectory = true, reportedSize = 0L),
            CustomFontTreeEntry("ok_font", "CycleOk.ttf", isDirectory = false, reportedSize = 256L),
        )
        source.streamsByKey[uriCycle to "ok_font"] = buildMinimalSfnt(family1 = "Cycle Serif")

        val store = CustomFontStore(cacheDir, prefs, dispatcher, source)
        val cycleResult = store.selectFolder(TestTreeUri(uriCycle))
        assertEquals(listOf("Cycle Serif"), cycleResult.userFonts.map { it.displayName })
        val queriedDocIds = source.queriedParents.map { it.second }
        assertTrue(queriedDocIds.size <= CustomFontStore.MAX_VISITED_DIRS)
        assertEquals(1, queriedDocIds.count { it == "root" })
        assertEquals(1, queriedDocIds.count { it == "dir_1" })

        // Flood of > MAX_INSPECTED_ENTRIES non-font entries stops at MAX_INSPECTED_ENTRIES
        val uriFlood = "content://tree/flood"
        source.validTreeUris += uriFlood
        source.rootDocIds[uriFlood] = "floodRoot"
        val floodEntries = (1..(CustomFontStore.MAX_INSPECTED_ENTRIES + 50)).map { idx ->
            CustomFontTreeEntry("txt_$idx", "readme_$idx.txt", isDirectory = false, reportedSize = 10L)
        } + CustomFontTreeEntry("late_font", "AfterCap.ttf", isDirectory = false, reportedSize = 256L)
        source.childrenByKey[uriFlood to "floodRoot"] = floodEntries
        source.streamsByKey[uriFlood to "late_font"] = buildMinimalSfnt(family1 = "Late Serif")

        val floodResult = store.selectFolder(TestTreeUri(uriFlood))
        assertTrue(floodResult.userFonts.isEmpty())
        assertFalse("late_font" in source.openedDocIds)
    }

    @Test
    fun scanTreeIntoCache_rejectsNonSfntHeaderAfter12BytesAndEnforcesTotalByteCap() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempFolder.newFolder("cache_bytes_cap")
        val prefs = EphemeralMemorySharedPreferences()
        val source = FakeTreeSource()

        val uri = "content://tree/budget"
        source.validTreeUris += uri
        source.rootDocIds[uri] = "root"

        val goodFont = buildMinimalSfnt(family1 = "First Font")
        val oversizedSecondFont = buildMinimalSfnt(family1 = "Second Font")
        val fakeGarbageFont = ("GIF89a" + "X".repeat(64 * 1024)).toByteArray(StandardCharsets.ISO_8859_1)
        val typ1Font = buildMinimalSfnt(sfntVersion = 0x74797031, family1 = "Legacy Typ1")

        source.childrenByKey[uri to "root"] = listOf(
            CustomFontTreeEntry("too_big_reported", "Huge.ttf", isDirectory = false, reportedSize = CustomFontStore.MAX_FONT_FILE_BYTES + 1L),
            CustomFontTreeEntry("garbage", "Fake.ttf", isDirectory = false, reportedSize = fakeGarbageFont.size.toLong()),
            CustomFontTreeEntry("typ1", "LegacyTyp1.ttf", isDirectory = false, reportedSize = typ1Font.size.toLong()),
            CustomFontTreeEntry("good1", "First.ttf", isDirectory = false, reportedSize = goodFont.size.toLong()),
            CustomFontTreeEntry("good2", "Second.ttf", isDirectory = false, reportedSize = -1L),
        )
        source.streamsByKey[uri to "garbage"] = fakeGarbageFont
        source.streamsByKey[uri to "typ1"] = typ1Font
        source.streamsByKey[uri to "good1"] = goodFont
        source.streamsByKey[uri to "good2"] = oversizedSecondFont

        // Budget allows goodFont (~250B), blocks goodFont + oversizedSecondFont (> budget)
        val tightBudget = goodFont.size.toLong() + 32L
        val store = CustomFontStore(
            fontCacheDir = cacheDir,
            prefs = prefs,
            ioDispatcher = dispatcher,
            treeSource = source,
            maxTotalCacheBytes = tightBudget,
        )
        val result = store.selectFolder(TestTreeUri(uri))

        assertEquals(listOf("First Font"), result.userFonts.map { it.displayName })
        assertFalse("too_big_reported" in source.openedDocIds)
        val garbageBytesRead = source.bytesReadByDocId["garbage"] ?: 0
        assertTrue("Expected <= 12 bytes read for invalid SFNT header, got $garbageBytesRead", garbageBytesRead <= 12)
        val typ1BytesRead = source.bytesReadByDocId["typ1"] ?: 0
        assertTrue("Expected <= 12 bytes read for rejected typ1 SFNT header, got $typ1BytesRead", typ1BytesRead <= 12)
        assertTrue(cacheDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())
    }

    @Test
    fun rescanFolder_corruptOrUnreadableReplacementDoesNotOverwriteExistingCachedFileBeforeSniffSucceeds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempFolder.newFolder("cache_preserve_on_corrupt")
        val prefs = EphemeralMemorySharedPreferences()
        val source = FakeTreeSource()

        val uri = "content://tree/preserve"
        source.validTreeUris += uri
        source.folderNames[uri] = "PreserveFonts"
        source.rootDocIds[uri] = "root"

        val validBytes = buildMinimalSfnt(family1 = "Preserve Serif")
        source.childrenByKey[uri to "root"] = listOf(
            CustomFontTreeEntry("doc1", "PreserveSerif.ttf", isDirectory = false, reportedSize = validBytes.size.toLong()),
        )
        source.streamsByKey[uri to "doc1"] = validBytes

        val store = CustomFontStore(cacheDir, prefs, dispatcher, source)
        val initial = store.selectFolder(TestTreeUri(uri))
        assertEquals(listOf("Preserve Serif"), initial.userFonts.map { it.displayName })
        val cachedFontFile = cacheDir.listFiles { f -> f.name.endsWith(".ttf") }.orEmpty().single()
        assertTrue(cachedFontFile.exists())
        val originalCachedBytes = cachedFontFile.readBytes()

        // Corrupt replacement passes the 12-byte SFNT header check (valid magic + 1 table)
        // but fails full OpenTypeTableSniffer.sniff because the table directory is truncated/invalid.
        val corruptWithValidHeader = byteArrayOf(
            0x00, 0x01, 0x00, 0x00, // SFNT_TTF
            0x00, 0x01,             // numTables = 1
            0x00, 0x10, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, // truncated table record
        )
        source.streamsByKey[uri to "doc1"] = corruptWithValidHeader

        var observedOriginalIntactAfterCorrupt = false
        var observedOriginalIntactAfterUnreadable = false
        val inspectingSource = object : CustomFontTreeSource by source {
            override fun openInputStream(treeUri: Uri, docId: String): InputStream? {
                when (docId) {
                    "doc_unreadable" -> {
                        observedOriginalIntactAfterCorrupt =
                            cachedFontFile.exists() && cachedFontFile.readBytes().contentEquals(originalCachedBytes)
                        return null
                    }
                    "doc_check" -> {
                        observedOriginalIntactAfterUnreadable =
                            cachedFontFile.exists() && cachedFontFile.readBytes().contentEquals(originalCachedBytes)
                        return null
                    }
                }
                return source.openInputStream(treeUri, docId)
            }
        }
        source.childrenByKey[uri to "root"] = listOf(
            CustomFontTreeEntry("doc1", "PreserveSerif.ttf", isDirectory = false, reportedSize = corruptWithValidHeader.size.toLong()),
            CustomFontTreeEntry("doc_unreadable", "PreserveSerif.ttf", isDirectory = false, reportedSize = 100L),
            CustomFontTreeEntry("doc_check", "Check.ttf", isDirectory = false, reportedSize = 100L),
        )

        val storeWithInspect = CustomFontStore(cacheDir, prefs, dispatcher, inspectingSource)
        storeWithInspect.warmFromCache()
        assertEquals(listOf("Preserve Serif"), storeWithInspect.state.value.userFonts.map { it.displayName })

        storeWithInspect.rescanFolder()
        assertTrue(
            "Existing valid cached font file must remain intact after corrupt replacement fails sniffing",
            observedOriginalIntactAfterCorrupt,
        )
        assertTrue(
            "Existing valid cached font file must remain intact after unreadable replacement stream",
            observedOriginalIntactAfterUnreadable,
        )
        assertTrue(cacheDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())
    }
}
