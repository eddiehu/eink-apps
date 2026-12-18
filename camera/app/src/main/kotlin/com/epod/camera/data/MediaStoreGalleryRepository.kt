package com.epod.camera.data

import android.annotation.SuppressLint
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.database.ContentObserver
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.epod.camera.model.GalleryItem
import com.epod.camera.model.QueuedShotMeta
import com.epod.eink.storage.SafeKey
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface DeleteMediaResult {
    data object Deleted : DeleteMediaResult
    data class RequiresUserConsent(val intentSender: IntentSender) : DeleteMediaResult
    data object PermissionDenied : DeleteMediaResult
    data class Failed(val message: String) : DeleteMediaResult
}

data class ExistingMediaRow(
    val uri: String,
    val isPending: Boolean,
    val sizeBytes: Long,
)

/**
 * Abstraction over Android [MediaStore] / legacy filesystem export so commit deduplication,
 * orphan cleanup, API 28 vs API 29+ behavior, and permission errors are unit-testable on JVM.
 */
interface MediaStoreGateway {
    val sdkInt: Int
    fun queryDeveloped(): List<GalleryItem.Developed>
    fun findByDisplayName(displayName: String): List<ExistingMediaRow>
    fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String
    fun openOutputStream(uri: String): OutputStream
    fun markNotPending(uri: String, sizeBytes: Long)
    fun deleteByUri(uri: String): DeleteMediaResult
    fun legacyDcimFilmDir(): File
    fun scanLegacyFile(file: File)
    fun registerObserver(onChange: () -> Unit): () -> Unit
}

class AndroidMediaStoreGateway(
    private val context: Context,
    override val sdkInt: Int = Build.VERSION.SDK_INT,
) : MediaStoreGateway {
    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val collectionUri: Uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    override fun queryDeveloped(): List<GalleryItem.Developed> {
        val projection = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.DATE_TAKEN)
            add(MediaStore.Images.Media.DATE_ADDED)
            add(MediaStore.Images.Media.WIDTH)
            add(MediaStore.Images.Media.HEIGHT)
            if (sdkInt >= Build.VERSION_CODES.Q) {
                add(MediaStore.Images.Media.IS_PENDING)
            }
        }.toTypedArray()

        val selection: String
        val selectionArgs: Array<String>
        if (sdkInt >= Build.VERSION_CODES.Q) {
            selection = "${MediaStore.Images.Media.RELATIVE_PATH} IN (?, ?) AND " +
                "${MediaStore.Images.Media.IS_PENDING} = 0"
            selectionArgs = arrayOf(RELATIVE_PATH_NO_SLASH, RELATIVE_PATH_WITH_SLASH)
        } else {
            @Suppress("DEPRECATION")
            selection = "${MediaStore.Images.Media.DATA} LIKE ?"
            selectionArgs = arrayOf("%/$RELATIVE_PATH_NO_SLASH/%")
        }

        val results = ArrayList<GalleryItem.Developed>()
        val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
        runCatching {
            resolver.query(collectionUri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val wCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val hCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
                while (cursor.moveToNext()) {
                    val rowId = cursor.getLong(idCol)
                    val displayName = cursor.getString(nameCol) ?: continue
                    val dateTaken = cursor.getLong(takenCol)
                    val dateAdded = cursor.getLong(addedCol) * 1000L
                    val timestampMs = if (dateTaken > 0L) dateTaken else dateAdded
                    val uri = ContentUris.withAppendedId(collectionUri, rowId).toString()
                    results.add(
                        GalleryItem.Developed(
                            id = "media:$rowId",
                            contentUri = uri,
                            displayName = displayName,
                            timestampMs = timestampMs,
                            width = cursor.getInt(wCol),
                            height = cursor.getInt(hCol),
                            stockLabel = null,
                        ),
                    )
                }
            }
        }
        return results
    }

    @SuppressLint("NewApi") // Guarded by `sdkInt >= Build.VERSION_CODES.Q` / `R` for JVM testability
    override fun findByDisplayName(displayName: String): List<ExistingMediaRow> {
        if (sdkInt < Build.VERSION_CODES.Q) return emptyList()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.IS_PENDING,
            MediaStore.Images.Media.SIZE,
        )
        val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND " +
            "${MediaStore.Images.Media.RELATIVE_PATH} IN (?, ?)"
        val args = arrayOf(displayName, RELATIVE_PATH_NO_SLASH, RELATIVE_PATH_WITH_SLASH)
        val rows = ArrayList<ExistingMediaRow>()
        val cursor = if (sdkInt >= Build.VERSION_CODES.R) {
            val queryArgs = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(collectionUri, projection, queryArgs, null)
        } else {
            val includePendingUri = MediaStore.setIncludePending(collectionUri)
            resolver.query(includePendingUri, projection, selection, args, null)
        }
        cursor?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val pendCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.IS_PENDING)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(collectionUri, c.getLong(idCol)).toString()
                rows.add(
                    ExistingMediaRow(
                        uri = uri,
                        isPending = c.getInt(pendCol) != 0,
                        sizeBytes = c.getLong(sizeCol),
                    ),
                )
            }
        }
        return rows
    }

    override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATE_TAKEN, timestampMs)
            put(MediaStore.Images.Media.DATE_ADDED, timestampMs / 1000L)
            put(MediaStore.Images.Media.WIDTH, width)
            put(MediaStore.Images.Media.HEIGHT, height)
            if (sdkInt >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH_NO_SLASH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collectionUri, values)
            ?: throw IOException("MediaStore.insert returned null for $displayName")
        return uri.toString()
    }

    override fun openOutputStream(uri: String): OutputStream =
        resolver.openOutputStream(Uri.parse(uri), "w")
            ?: throw IOException("Failed to open OutputStream for $uri")

    override fun markNotPending(uri: String, sizeBytes: Long) {
        if (sdkInt < Build.VERSION_CODES.Q) return
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
            put(MediaStore.Images.Media.SIZE, sizeBytes)
        }
        resolver.update(Uri.parse(uri), values, null, null)
    }

    @SuppressLint("NewApi") // Guarded by `sdkInt >= Build.VERSION_CODES.Q`
    override fun deleteByUri(uri: String): DeleteMediaResult {
        val parsed = Uri.parse(uri)
        if (parsed.scheme == "file") {
            if (sdkInt >= Build.VERSION_CODES.Q) {
                return DeleteMediaResult.PermissionDenied
            }
            val file = resolveContainedLegacyFile(parsed.path, legacyDcimFilmDir())
                ?: return DeleteMediaResult.PermissionDenied
            val deleted = !file.exists() || file.delete()
            @Suppress("DEPRECATION")
            runCatching {
                resolver.delete(
                    collectionUri,
                    "${MediaStore.Images.Media.DATA} = ?",
                    arrayOf(file.absolutePath),
                )
            }
            return if (deleted) {
                DeleteMediaResult.Deleted
            } else {
                DeleteMediaResult.Failed("Could not delete ${file.name}")
            }
        }
        return try {
            resolver.delete(parsed, null, null)
            DeleteMediaResult.Deleted
        } catch (e: SecurityException) {
            if (sdkInt >= Build.VERSION_CODES.Q && e is RecoverableSecurityException) {
                DeleteMediaResult.RequiresUserConsent(e.userAction.actionIntent.intentSender)
            } else {
                DeleteMediaResult.PermissionDenied
            }
        } catch (t: Throwable) {
            DeleteMediaResult.Failed(t.message ?: "Delete failed")
        }
    }

    @Suppress("DEPRECATION")
    override fun legacyDcimFilmDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Film")

    override fun scanLegacyFile(file: File) {
        runCatching {
            val latch = CountDownLatch(1)
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(file.absolutePath),
                arrayOf("image/jpeg"),
            ) { _, _ -> latch.countDown() }
            latch.await(LEGACY_SCAN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    override fun registerObserver(onChange: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onChange()
            }
        }
        return try {
            resolver.registerContentObserver(collectionUri, true, observer)
            val unregister: () -> Unit = { runCatching { resolver.unregisterContentObserver(observer) } }
            unregister
        } catch (_: Throwable) {
            {}
        }
    }

    companion object {
        const val RELATIVE_PATH_NO_SLASH = "DCIM/Film"
        const val RELATIVE_PATH_WITH_SLASH = "DCIM/Film/"
        private const val LEGACY_SCAN_TIMEOUT_MS = 3_000L
    }
}

internal fun resolveContainedLegacyFile(path: String?, legacyDir: File): File? {
    if (path.isNullOrBlank()) return null
    return runCatching {
        val dirCanon = legacyDir.canonicalPath.trimEnd(File.separatorChar) + File.separatorChar
        val file = File(path).canonicalFile
        if (file.path.startsWith(dirCanon)) file else null
    }.getOrNull()
}

class MediaStoreGalleryRepository(
    private val queueStore: CaptureQueueStore,
    private val gateway: MediaStoreGateway,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _developedFlow = MutableStateFlow<List<GalleryItem.Developed>>(emptyList())
    val developedFlow: StateFlow<List<GalleryItem.Developed>> = _developedFlow.asStateFlow()

    private val _hasLoadedDevelopedFlow = MutableStateFlow(false)
    val hasLoadedDevelopedFlow: StateFlow<Boolean> = _hasLoadedDevelopedFlow.asStateFlow()

    val itemsFlow: StateFlow<List<GalleryItem>> = combine(
        _developedFlow,
        queueStore.queueFlow,
    ) { developed, queued ->
        mergeGalleryItems(
            developed = developed,
            queued = queued,
            thumbPathResolver = { queueStore.existingThumbPathOrNull(it) },
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val observing = AtomicBoolean(false)
    private val refreshJob = AtomicReference<Job?>(null)
    @Volatile
    private var unregisterObserver: (() -> Unit)? = null

    /**
     * Registers a lifecycle-gated [ContentObserver]. Callers must only keep this active while
     * the UI is `RESUMED` and the screen is interactive (`PowerManager.isInteractive`).
     */
    fun startObserving() {
        if (!observing.compareAndSet(false, true)) return
        unregisterObserver = gateway.registerObserver {
            scheduleDebouncedRefresh()
        }
        scope.launch(ioDispatcher) { refreshDeveloped() }
    }

    fun stopObserving() {
        if (!observing.compareAndSet(true, false)) return
        refreshJob.getAndSet(null)?.cancel()
        unregisterObserver?.invoke()
        unregisterObserver = null
    }

    private fun scheduleDebouncedRefresh() {
        val next = scope.launch(ioDispatcher) {
            delay(OBSERVER_DEBOUNCE_MS)
            refreshDeveloped()
        }
        refreshJob.getAndSet(next)?.cancel()
    }

    suspend fun refreshDeveloped(): List<GalleryItem.Developed> = withContext(ioDispatcher) {
        val result = runCatching { gateway.queryDeveloped() }
        val loaded = result.getOrElse { return@withContext _developedFlow.value }
        _developedFlow.value = loaded
        _hasLoadedDevelopedFlow.value = true
        loaded
    }

    /**
     * Commits a finished JPEG file (with EXIF already written) to `DCIM/Film/` with deterministic
     * `DISPLAY_NAME` deduplication on retry, orphaned `IS_PENDING = 1` cleanup, and atomic rollback
     * on failure.
     */
    suspend fun commitDevelopedJpeg(
        meta: QueuedShotMeta,
        tempJpegFile: File,
    ): String = withContext(ioDispatcher) {
        require(tempJpegFile.isFile && tempJpegFile.length() > 0L) {
            "Temp JPEG file is missing or empty: ${tempJpegFile.name}"
        }
        val displayName = buildDisplayName(meta.timestampMs, meta.id)
        val uri = if (gateway.sdkInt >= Build.VERSION_CODES.Q) {
            commitApi29Plus(displayName, meta, tempJpegFile)
        } else {
            commitApi28Legacy(displayName, tempJpegFile)
        }
        if (!observing.get()) {
            refreshDeveloped()
        }
        uri
    }

    private fun commitApi29Plus(
        displayName: String,
        meta: QueuedShotMeta,
        tempJpegFile: File,
    ): String {
        val existingRows = runCatching { gateway.findByDisplayName(displayName) }.getOrDefault(emptyList())
        for (row in existingRows) {
            if (!row.isPending && row.sizeBytes > 0L) {
                return row.uri
            }
            if (row.isPending) {
                runCatching { gateway.deleteByUri(row.uri) }
            }
        }

        val insertedUri = gateway.insertPendingJpeg(
            displayName = displayName,
            timestampMs = meta.timestampMs,
            width = meta.width,
            height = meta.height,
        )
        return try {
            gateway.openOutputStream(insertedUri).use { out ->
                FileInputStream(tempJpegFile).use { input ->
                    input.copyTo(out, COPY_BUFFER_BYTES)
                }
                out.flush()
            }
            gateway.markNotPending(insertedUri, tempJpegFile.length())
            insertedUri
        } catch (t: Throwable) {
            runCatching { gateway.deleteByUri(insertedUri) }
            throw t
        }
    }

    private fun commitApi28Legacy(
        displayName: String,
        tempJpegFile: File,
    ): String {
        val dir = gateway.legacyDcimFilmDir()
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Failed to create ${dir.absolutePath}")
        }
        val destFile = File(dir, displayName)
        if (destFile.isFile && destFile.length() > 0L) {
            return destFile.toURI().toString()
        }
        val tmpFile = File(dir, ".$displayName.tmp")
        try {
            FileInputStream(tempJpegFile).use { input ->
                FileOutputStream(tmpFile).use { out ->
                    input.copyTo(out, COPY_BUFFER_BYTES)
                    out.flush()
                }
            }
            if (!tmpFile.renameTo(destFile)) {
                throw IOException("Failed to rename ${tmpFile.name} to ${destFile.name}")
            }
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
        gateway.scanLegacyFile(destFile)
        return destFile.toURI().toString()
    }

    suspend fun deleteDeveloped(contentUri: String): DeleteMediaResult = withContext(ioDispatcher) {
        val result = gateway.deleteByUri(contentUri)
        if (result is DeleteMediaResult.Deleted) {
            _developedFlow.value = _developedFlow.value.filterNot { it.contentUri == contentUri }
        }
        result
    }

    companion object {
        private const val COPY_BUFFER_BYTES = 64 * 1024
        const val OBSERVER_DEBOUNCE_MS = 150L

        fun buildDisplayName(timestampMs: Long, shotId: String): String {
            val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val ts = fmt.format(Date(timestampMs))
            val safe = SafeKey.toSafeFileStem(shotId).replace("-", "")
            val shortId = safe.take(8).ifEmpty { "shot0000" }
            return "FILM_${ts}_${shortId}.jpg"
        }

        fun mergeGalleryItems(
            developed: List<GalleryItem.Developed>,
            queued: List<QueuedShotMeta>,
            thumbPathResolver: (String) -> String? = { null },
        ): List<GalleryItem> {
            val queuedItems = queued.map { meta ->
                GalleryItem.Queued(meta = meta, thumbPath = thumbPathResolver(meta.id))
            }
            return (developed + queuedItems).sortedWith(
                compareByDescending<GalleryItem> { it.timestampMs }
                    .thenByDescending { it.id },
            )
        }
    }
}
