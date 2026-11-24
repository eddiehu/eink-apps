package com.epod.eink.ui.font

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import com.epod.eink.storage.SafeKey
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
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

class CustomFontStore(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fontCacheDir: File = File(context.applicationContext.filesDir, CACHE_DIR_NAME),
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    ),
) {
    private val appContext = context.applicationContext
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
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val displayName = queryFolderDisplayName(treeUri)
        scanMutex.withLock {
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
            val treeUri = runCatching { Uri.parse(savedUri) }.getOrNull()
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
                    appContext.contentResolver.releasePersistableUriPermission(
                        Uri.parse(previousUri),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            deleteCacheFiles()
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
        val resolvedName = folderName ?: queryFolderDisplayName(treeUri)
        val uriString = treeUri.toString()
        if (persistFolderSelection) {
            prefs.edit()
                .putString(KEY_FOLDER_URI, uriString)
                .putString(KEY_FOLDER_NAME, resolvedName)
                .apply()
        }
        _state.value = _state.value.copy(
            folderUri = uriString,
            folderName = resolvedName,
            isScanning = true,
            lastError = null,
        )

        return try {
            fontCacheDir.mkdirs()
            val scannedFiles = scanTreeIntoCache(treeUri)
            val keptNames = scannedFiles.mapTo(HashSet(scannedFiles.size)) { it.file.name }
            deleteUnusedCachedFonts(keptNames)
            writeManifest(fontCacheDir, scannedFiles)
            val families = OpenTypeTableSniffer.groupFontFilesIntoFamilies(scannedFiles)
            val nextGen = _state.value.generation + 1L
            prefs.edit()
                .putLong(KEY_GENERATION, nextGen)
                .apply()
            val updated = CustomFontState(
                folderUri = uriString,
                folderName = resolvedName,
                userFonts = families,
                generation = nextGen,
                isScanning = false,
                lastError = null,
            )
            _state.value = updated
            updated
        } catch (err: Exception) {
            val failed = _state.value.copy(
                isScanning = false,
                lastError = err.message ?: "Unable to scan font folder",
            )
            _state.value = failed
            failed
        }
    }

    private fun scanTreeIntoCache(treeUri: Uri): List<SniffedFontFile> {
        val resolver = appContext.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val queue = ArrayDeque<TreeNode>()
        queue.addLast(TreeNode(docId = rootDocId, depth = 0, relativePrefix = ""))

        val sniffed = ArrayList<SniffedFontFile>()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )

        while (queue.isNotEmpty() && sniffed.size < MAX_FONT_FILES) {
            val current = queue.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, current.docId)
            val cursor = runCatching {
                resolver.query(childrenUri, projection, null, null, null)
            }.getOrNull() ?: continue

            cursor.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (idIdx < 0 || nameIdx < 0) return@use

                while (c.moveToNext() && sniffed.size < MAX_FONT_FILES) {
                    val childId = c.getString(idIdx) ?: continue
                    val displayName = c.getString(nameIdx) ?: continue
                    val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                    val reportedSize = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else -1L
                    val relativePath = if (current.relativePrefix.isEmpty()) {
                        displayName
                    } else {
                        "${current.relativePrefix}/$displayName"
                    }

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (current.depth < MAX_DEPTH) {
                            queue.addLast(
                                TreeNode(
                                    docId = childId,
                                    depth = current.depth + 1,
                                    relativePrefix = relativePath,
                                ),
                            )
                        }
                        continue
                    }

                    val ext = fontExtensionOrNull(displayName) ?: continue
                    if (reportedSize > MAX_FONT_FILE_BYTES) continue

                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    val destFile = SafeKey.resolveChildFile(
                        parentDir = fontCacheDir,
                        rawId = relativePath,
                        suffix = ".$ext",
                    )
                    if (!copyBoundedFontFile(docUri, destFile)) {
                        destFile.delete()
                        continue
                    }
                    val parsed = OpenTypeTableSniffer.sniff(destFile, fallbackFileName = displayName)
                    if (parsed == null) {
                        destFile.delete()
                        continue
                    }
                    sniffed += parsed
                }
            }
        }
        return sniffed
    }

    private fun copyBoundedFontFile(sourceUri: Uri, destFile: File): Boolean {
        val tempFile = File(fontCacheDir, "${destFile.name}.tmp")
        return try {
            appContext.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_FONT_FILE_BYTES) {
                            return false
                        }
                        output.write(buffer, 0, read)
                    }
                    if (total <= 12L) return false
                    output.flush()
                }
            } ?: return false

            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private fun queryFolderDisplayName(treeUri: Uri): String {
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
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
        private const val CACHE_DIR_NAME = "custom_fonts"
        private const val MANIFEST_FILE_NAME = "manifest.tsv"
        private const val PREFS_NAME = "epod_custom_fonts_prefs"
        private const val KEY_FOLDER_URI = "folder_uri"
        private const val KEY_FOLDER_NAME = "folder_name"
        private const val KEY_GENERATION = "generation"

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
                    append(item.wghtMax?.toString().orEmpty()).append('\n')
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
                )
            }
            return out
        }

        private fun sanitizeField(value: String): String =
            value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
    }
}
