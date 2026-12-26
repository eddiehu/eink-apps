package com.epod.eink.ui.font

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import com.epod.eink.storage.SafeKey
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CustomFontState(
    val folderUri: String? = null,
    val folderName: String? = null,
    val userFonts: List<EInkFontFamily> = emptyList(),
    val generation: Long = 0L,
    val isScanning: Boolean = false,
    val lastError: String? = null,
)

internal data class CustomFontTreeEntry(
    val docId: String,
    val displayName: String,
    val isDirectory: Boolean,
    val reportedSize: Long,
)

internal interface CustomFontTreeSource {
    fun parseUri(uriString: String): Uri?
    fun isTreeUri(treeUri: Uri): Boolean
    fun takePersistableReadPermission(treeUri: Uri)
    fun releasePersistableReadPermission(treeUri: Uri)
    fun queryFolderDisplayName(treeUri: Uri): String
    fun getTreeDocumentId(treeUri: Uri): String?
    fun listChildren(treeUri: Uri, parentDocId: String): List<CustomFontTreeEntry>
    fun openInputStream(treeUri: Uri, docId: String): InputStream?
}

private class AndroidCustomFontTreeSource(
    private val appContext: Context,
) : CustomFontTreeSource {
    override fun parseUri(uriString: String): Uri? = runCatching { Uri.parse(uriString) }.getOrNull()

    override fun isTreeUri(treeUri: Uri): Boolean = runCatching {
        DocumentsContract.isTreeUri(treeUri)
    }.getOrDefault(false)

    override fun takePersistableReadPermission(treeUri: Uri) {
        appContext.contentResolver.takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
    }

    override fun releasePersistableReadPermission(treeUri: Uri) {
        appContext.contentResolver.releasePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
    }

    override fun queryFolderDisplayName(treeUri: Uri): String {
        val rootDocId = getTreeDocumentId(treeUri)
        if (rootDocId != null) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            val queried = runCatching {
                appContext.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
                }
            }.getOrNull()
            if (queried != null) return queried
        }
        return treeUri.lastPathSegment
            ?.substringAfterLast(':')
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: "Fonts"
    }

    override fun getTreeDocumentId(treeUri: Uri): String? =
        runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()?.takeIf { it.isNotBlank() }

    override fun listChildren(treeUri: Uri, parentDocId: String): List<CustomFontTreeEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            ?: throw IllegalStateException("Unable to build child documents URI")
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val cursor = try {
            appContext.contentResolver.query(childrenUri, projection, null, null, null)
        } catch (err: Exception) {
            throw IllegalStateException("Failed to query font folder", err)
        } ?: throw IllegalStateException("Font folder query returned null cursor")

        return cursor.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (idIdx < 0 || nameIdx < 0) {
                throw IllegalStateException("Font folder cursor missing required columns")
            }
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val entries = ArrayList<CustomFontTreeEntry>()
            while (c.moveToNext()) {
                val childId = c.getString(idIdx) ?: continue
                val displayName = c.getString(nameIdx) ?: continue
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                val reportedSize = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else -1L
                entries += CustomFontTreeEntry(
                    docId = childId,
                    displayName = displayName,
                    isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    reportedSize = reportedSize,
                )
            }
            entries
        }
    }

    override fun openInputStream(treeUri: Uri, docId: String): InputStream? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) ?: return null
        return appContext.contentResolver.openInputStream(docUri)
    }
}

class CustomFontStore internal constructor(
    private val fontCacheDir: File,
    private val prefs: SharedPreferences,
    private val ioDispatcher: CoroutineDispatcher,
    private val treeSource: CustomFontTreeSource,
    private val maxTotalCacheBytes: Long = MAX_TOTAL_CACHE_BYTES,
) {
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        fontCacheDir: File = File((context.applicationContext ?: context).filesDir, CACHE_DIR_NAME),
        prefs: SharedPreferences = (context.applicationContext ?: context).getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE,
        ),
    ) : this(
        fontCacheDir = fontCacheDir,
        prefs = prefs,
        ioDispatcher = ioDispatcher,
        treeSource = AndroidCustomFontTreeSource(context.applicationContext ?: context),
    )

    private val scanMutex = Mutex()

    private val _state = MutableStateFlow(
        CustomFontState(
            folderUri = prefs.getString(KEY_FOLDER_URI, null)?.takeIf { it.isNotBlank() },
            folderName = prefs.getString(KEY_FOLDER_NAME, null)?.takeIf { it.isNotBlank() },
            generation = prefs.getLong(KEY_GENERATION, 0L).coerceAtLeast(0L),
        ),
    )
    val state: StateFlow<CustomFontState> = _state.asStateFlow()

    suspend fun warmFromCache() = withContext(ioDispatcher) {
        scanMutex.withLock {
            val savedUri = prefs.getString(KEY_FOLDER_URI, null)?.takeIf { it.isNotBlank() }
            val savedName = prefs.getString(KEY_FOLDER_NAME, null)?.takeIf { it.isNotBlank() }
            val savedGen = prefs.getLong(KEY_GENERATION, 0L).coerceAtLeast(0L)
            val parsed = readCachedManifest(fontCacheDir)
            val families = OpenTypeTableSniffer.groupFontFilesIntoFamilies(parsed)
            _state.value = CustomFontState(
                folderUri = savedUri,
                folderName = savedName,
                userFonts = families,
                generation = savedGen,
                isScanning = false,
                lastError = null,
            )
        }
    }

    suspend fun selectFolder(treeUri: Uri): CustomFontState = withContext(ioDispatcher) {
        if (!treeSource.isTreeUri(treeUri)) {
            scanMutex.withLock {
                val rejected = _state.value.copy(
                    isScanning = false,
                    lastError = "Selected folder is not a valid document tree",
                )
                _state.value = rejected
                return@withContext rejected
            }
        }
        scanMutex.withLock {
            runCatching { treeSource.takePersistableReadPermission(treeUri) }
            val displayName = runCatching { treeSource.queryFolderDisplayName(treeUri) }.getOrNull()
            executeScanLocked(
                treeUri = treeUri,
                folderName = displayName,
                persistFolderSelection = true,
            )
        }
    }

    suspend fun rescanFolder(): CustomFontState = withContext(ioDispatcher) {
        scanMutex.withLock {
            val savedUri = prefs.getString(KEY_FOLDER_URI, null)?.takeIf { it.isNotBlank() }
                ?: return@withLock _state.value
            val savedName = prefs.getString(KEY_FOLDER_NAME, null)?.takeIf { it.isNotBlank() }
            val treeUri = runCatching { treeSource.parseUri(savedUri) }.getOrNull()
                ?: return@withLock _state.value
            executeScanLocked(
                treeUri = treeUri,
                folderName = savedName,
                persistFolderSelection = false,
            )
        }
    }

    suspend fun clearFolder(): CustomFontState = withContext(ioDispatcher) {
        scanMutex.withLock {
            val previousUri = prefs.getString(KEY_FOLDER_URI, null)?.takeIf { it.isNotBlank() }
            if (previousUri != null) {
                runCatching {
                    treeSource.parseUri(previousUri)?.let(treeSource::releasePersistableReadPermission)
                }
            }
            deleteCacheFiles()
            evictCustomComposeFontCache()
            val nextGen = _state.value.generation + 1L
            prefs.edit()
                .remove(KEY_FOLDER_URI)
                .remove(KEY_FOLDER_NAME)
                .putLong(KEY_GENERATION, nextGen)
                .apply()
            val cleared = CustomFontState(
                folderUri = null,
                folderName = null,
                userFonts = emptyList(),
                generation = nextGen,
                isScanning = false,
                lastError = null,
            )
            _state.value = cleared
            cleared
        }
    }

    private fun executeScanLocked(
        treeUri: Uri,
        folderName: String?,
        persistFolderSelection: Boolean,
    ): CustomFontState {
        val previousUri = prefs.getString(KEY_FOLDER_URI, null)?.takeIf { it.isNotBlank() }
        val uriString = treeUri.toString()
        val resolvedName = folderName?.takeIf { it.isNotBlank() }
            ?: runCatching { treeSource.queryFolderDisplayName(treeUri) }.getOrNull()
            ?: "Fonts"

        _state.value = _state.value.copy(
            isScanning = true,
            lastError = null,
        )

        return try {
            fontCacheDir.mkdirs()
            val scannedFiles = scanTreeIntoCache(treeUri)
            val keptNames = scannedFiles.mapTo(HashSet(scannedFiles.size)) { it.file.name }
            deleteUnusedCachedFonts(keptNames)
            writeManifest(fontCacheDir, scannedFiles)
            evictCustomComposeFontCache()
            val families = OpenTypeTableSniffer.groupFontFilesIntoFamilies(scannedFiles)
            val nextGen = _state.value.generation + 1L
            prefs.edit().apply {
                if (persistFolderSelection) {
                    putString(KEY_FOLDER_URI, uriString)
                    putString(KEY_FOLDER_NAME, resolvedName)
                }
                putLong(KEY_GENERATION, nextGen)
            }.apply()

            if (persistFolderSelection && previousUri != null && previousUri != uriString) {
                runCatching {
                    treeSource.parseUri(previousUri)?.let(treeSource::releasePersistableReadPermission)
                }
            }

            val updated = CustomFontState(
                folderUri = if (persistFolderSelection) uriString else _state.value.folderUri,
                folderName = if (persistFolderSelection) resolvedName else _state.value.folderName,
                userFonts = families,
                generation = nextGen,
                isScanning = false,
                lastError = null,
            )
            _state.value = updated
            updated
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            val failed = _state.value.copy(
                isScanning = false,
                lastError = err.message ?: "Unable to scan font folder",
            )
            _state.value = failed
            failed
        }
    }

    private fun scanTreeIntoCache(treeUri: Uri): List<SniffedFontFile> {
        val rootDocId = treeSource.getTreeDocumentId(treeUri)
            ?: throw IllegalStateException("Missing root document ID")
        val queue = ArrayDeque<TreeNode>()
        val visitedDocIds = HashSet<String>()
        visitedDocIds.add(rootDocId)
        queue.addLast(TreeNode(docId = rootDocId, depth = 0, relativePrefix = ""))

        val sniffed = ArrayList<SniffedFontFile>()
        var inspectedEntries = 0
        var totalCachedBytes = 0L

        while (queue.isNotEmpty() &&
            sniffed.size < MAX_FONT_FILES &&
            inspectedEntries < MAX_INSPECTED_ENTRIES &&
            totalCachedBytes < maxTotalCacheBytes
        ) {
            val current = queue.removeFirst()
            val children = if (current.depth == 0) {
                treeSource.listChildren(treeUri, current.docId)
            } else {
                try {
                    treeSource.listChildren(treeUri, current.docId)
                } catch (err: Exception) {
                    if (err is CancellationException) throw err
                    continue
                }
            }

            for (entry in children) {
                if (sniffed.size >= MAX_FONT_FILES ||
                    inspectedEntries >= MAX_INSPECTED_ENTRIES ||
                    totalCachedBytes >= maxTotalCacheBytes
                ) {
                    break
                }
                inspectedEntries++

                val relativePath = if (current.relativePrefix.isEmpty()) {
                    entry.displayName
                } else {
                    "${current.relativePrefix}/${entry.displayName}"
                }

                if (entry.isDirectory) {
                    if (current.depth < MAX_DEPTH &&
                        visitedDocIds.size < MAX_VISITED_DIRS &&
                        visitedDocIds.add(entry.docId)
                    ) {
                        queue.addLast(
                            TreeNode(
                                docId = entry.docId,
                                depth = current.depth + 1,
                                relativePrefix = relativePath,
                            ),
                        )
                    }
                    continue
                }

                val ext = fontExtensionOrNull(entry.displayName) ?: continue
                if (entry.reportedSize > MAX_FONT_FILE_BYTES) continue
                val remainingBudget = maxTotalCacheBytes - totalCachedBytes
                if (entry.reportedSize > remainingBudget || remainingBudget <= 12L) continue

                val destFile = SafeKey.resolveChildFile(
                    parentDir = fontCacheDir,
                    rawId = relativePath,
                    suffix = ".$ext",
                )
                val maxAllowedForFile = minOf(MAX_FONT_FILE_BYTES, remainingBudget)
                val copied = copyAndSniffBoundedFontFile(
                    treeUri = treeUri,
                    docId = entry.docId,
                    destFile = destFile,
                    fallbackFileName = entry.displayName,
                    maxBytes = maxAllowedForFile,
                ) ?: continue
                totalCachedBytes += copied.first
                sniffed += copied.second
            }
        }
        return sniffed
    }

    private fun copyAndSniffBoundedFontFile(
        treeUri: Uri,
        docId: String,
        destFile: File,
        fallbackFileName: String,
        maxBytes: Long,
    ): Pair<Long, SniffedFontFile>? {
        if (maxBytes <= 12L) return null
        val tempFile = File(fontCacheDir, "${destFile.name}.tmp")
        return try {
            var total = 0L
            treeSource.openInputStream(treeUri, docId)?.use { input ->
                val header = ByteArray(12)
                var headerRead = 0
                while (headerRead < header.size) {
                    val read = input.read(header, headerRead, header.size - headerRead)
                    if (read <= 0) break
                    headerRead += read
                }
                if (headerRead < header.size || !OpenTypeTableSniffer.isSupportedSfntHeader(header)) {
                    return null
                }
                total = headerRead.toLong()
                if (total > maxBytes) return null

                FileOutputStream(tempFile).use { output ->
                    output.write(header, 0, headerRead)
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            return null
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            } ?: return null

            if (total <= 12L) return null
            val parsedTemp = OpenTypeTableSniffer.sniff(tempFile, fallbackFileName = fallbackFileName)
                ?: return null

            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            total to parsedTemp.copy(file = destFile)
        } catch (_: Exception) {
            null
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private fun deleteUnusedCachedFonts(keptNames: Set<String>) {
        val files = fontCacheDir.listFiles() ?: return
        for (f in files) {
            if (f.name == MANIFEST_FILE_NAME) continue
            if (f.name !in keptNames) {
                f.delete()
            }
        }
    }

    private fun deleteCacheFiles() {
        val files = fontCacheDir.listFiles() ?: return
        for (f in files) {
            f.deleteRecursively()
        }
    }

    private fun fontExtensionOrNull(displayName: String): String? {
        val lower = displayName.trim().lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".ttf") -> "ttf"
            lower.endsWith(".otf") -> "otf"
            else -> null
        }
    }

    private data class TreeNode(
        val docId: String,
        val depth: Int,
        val relativePrefix: String,
    )

    companion object {
        const val MAX_DEPTH = 3
        const val MAX_FONT_FILES = 256
        const val MAX_FONT_FILE_BYTES = 32L * 1024L * 1024L
        const val MAX_VISITED_DIRS = 128
        const val MAX_INSPECTED_ENTRIES = 2048
        const val MAX_TOTAL_CACHE_BYTES = 256L * 1024L * 1024L
        private const val CACHE_DIR_NAME = "custom_fonts"
        private const val MANIFEST_FILE_NAME = "manifest.tsv"
        private const val PREFS_NAME = "epod_custom_fonts_prefs"
        const val KEY_FOLDER_URI = "folder_uri"
        const val KEY_FOLDER_NAME = "folder_name"
        const val KEY_GENERATION = "generation"

        internal fun writeManifest(cacheDir: File, files: List<SniffedFontFile>) {
            val dest = File(cacheDir, MANIFEST_FILE_NAME)
            val content = buildString {
                for (item in files) {
                    append(sanitizeField(item.file.name)).append('\t')
                    append(sanitizeField(item.familyName)).append('\t')
                    append(sanitizeField(item.subfamilyName)).append('\t')
                    append(item.category.storageKey).append('\t')
                    append(item.usWeightClass).append('\t')
                    append(item.isItalic).append('\t')
                    append(item.isVariableWght).append('\t')
                    append(item.wghtMin?.toString().orEmpty()).append('\t')
                    append(item.wghtMax?.toString().orEmpty()).append('\t')
                    append(item.isVariableWdth).append('\t')
                    append(item.wdthMin?.toString().orEmpty()).append('\t')
                    append(item.wdthDefault?.toString().orEmpty()).append('\t')
                    append(item.wdthMax?.toString().orEmpty()).append('\n')
                }
            }
            SafeKey.writeTextAtomically(dest, content)
        }

        internal fun readCachedManifest(cacheDir: File): List<SniffedFontFile> {
            val manifest = File(cacheDir, MANIFEST_FILE_NAME)
            if (!manifest.isFile) return emptyList()
            val lines = runCatching { manifest.readLines(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
            val out = ArrayList<SniffedFontFile>(lines.size)
            for (line in lines) {
                if (line.isBlank()) continue
                val parts = line.split('\t')
                if (parts.size < 9) continue
                val fileName = parts[0]
                if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\')) continue
                val fontFile = File(cacheDir, fileName)
                if (!fontFile.isFile) continue
                val hasWdthCols = parts.size >= 13
                out += SniffedFontFile(
                    file = fontFile,
                    familyName = parts[1].ifBlank { "Custom Font" },
                    subfamilyName = parts[2].ifBlank { "Regular" },
                    category = EInkFontCategory.fromStorageKey(parts[3]),
                    usWeightClass = parts[4].toIntOrNull()?.coerceIn(1, 1000) ?: 400,
                    isItalic = parts[5].toBooleanStrictOrNull() ?: false,
                    isVariableWght = parts[6].toBooleanStrictOrNull() ?: false,
                    wghtMin = parts[7].toFloatOrNull(),
                    wghtMax = parts[8].toFloatOrNull(),
                    isVariableWdth = if (hasWdthCols) parts[9].toBooleanStrictOrNull() ?: false else false,
                    wdthMin = if (hasWdthCols) parts[10].toFloatOrNull() else null,
                    wdthDefault = if (hasWdthCols) parts[11].toFloatOrNull() else null,
                    wdthMax = if (hasWdthCols) parts[12].toFloatOrNull() else null,
                )
            }
            return out
        }

        private fun sanitizeField(value: String): String =
            value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
    }
}
