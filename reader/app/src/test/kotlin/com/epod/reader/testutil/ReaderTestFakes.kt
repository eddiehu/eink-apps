package com.epod.reader.testutil

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.reader.api.BookSessionPayload
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReaderBulkUpdateItem
import com.epod.reader.api.ReaderListResponse
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.TokenStorage
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.NetworkMonitor
import com.epod.reader.data.NetworkState
import com.epod.reader.data.OutboxDao
import com.epod.reader.data.OutboxMutationEntity
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.MeasureRequest
import com.epod.reader.engine.MeasuredParagraph
import com.epod.reader.engine.ParagraphMeasurer
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

class InMemoryAuthStore(initialToken: String? = null) : TokenStorage {
    private val _tokenFlow = MutableStateFlow(
        initialToken?.let(TokenStorage::sanitizeToken)?.takeIf { it.isNotBlank() },
    )
    override val tokenFlow: StateFlow<String?> = _tokenFlow.asStateFlow()

    override val currentToken: String?
        get() = _tokenFlow.value

    @Synchronized
    override fun saveToken(token: String) {
        val cleaned = TokenStorage.sanitizeToken(token)
        _tokenFlow.value = cleaned.takeIf { it.isNotBlank() }
    }

    @Synchronized
    override fun clear() {
        _tokenFlow.value = null
    }
}

class FakeNetworkMonitor(
    initialState: NetworkState = NetworkState(isConnected = true, isUnmeteredWifi = true),
) : NetworkMonitor {
    private val _networkStateFlow = MutableStateFlow(initialState)
    override val networkStateFlow: StateFlow<NetworkState> = _networkStateFlow.asStateFlow()

    fun setState(isConnected: Boolean, isUnmeteredWifi: Boolean = isConnected) {
        _networkStateFlow.value = NetworkState(
            isConnected = isConnected,
            isUnmeteredWifi = isConnected && isUnmeteredWifi,
        )
    }
}

class InMemoryAppPreferences(
    nightMode: Boolean = false,
    darkAppIcon: Boolean = false,
    wifiOnlyDownloads: Boolean = true,
    postSessionsToFeed: Boolean = false,
    selectedHomeTab: HomeTabKey = HomeTabKey.FEED,
    feedMarkSeenOnFlip: Boolean = true,
    fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    fontSizeSp: Int = AppPreferences.DEFAULT_FONT_SIZE_SP,
    lineHeightMultiplier: Float = AppPreferences.DEFAULT_LINE_HEIGHT,
    marginPreset: MarginPreset = MarginPreset.SMALL,
    justified: Boolean = ReaderFormatting.DEFAULT_JUSTIFIED,
    footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
    kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    lastSyncEpochMs: Long? = null,
    readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    override var lastReaderSyncIso: String? = null,
    override var lastFullSyncEpochMs: Long = 0L,
    override var persistedBookSessionJson: String? = null,
) : AppPreferences {

    private val clampedSize = fontSizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
    private val clampedLineHeight = ReaderFormatting.normalizeLineHeight(lineHeightMultiplier)

    private val _nightModeFlow = MutableStateFlow(nightMode)
    private val _darkAppIconFlow = MutableStateFlow(darkAppIcon)
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(wifiOnlyDownloads)
    private val _postSessionsToFeedFlow = MutableStateFlow(postSessionsToFeed)
    private val _selectedHomeTabFlow = MutableStateFlow(selectedHomeTab)
    private val _feedMarkSeenOnFlipFlow = MutableStateFlow(feedMarkSeenOnFlip)
    private val _fontFamilyFlow = MutableStateFlow(fontFamily)
    private val _fontSizeSpFlow = MutableStateFlow(clampedSize)
    private val _lineHeightMultiplierFlow = MutableStateFlow(clampedLineHeight)
    private val _marginPresetFlow = MutableStateFlow(marginPreset)
    private val _justifiedFlow = MutableStateFlow(justified)
    private val _formattingFlow = MutableStateFlow(
        ReaderFormatting(
            fontFamily = fontFamily,
            fontSizeSp = clampedSize,
            lineHeightMultiplier = clampedLineHeight,
            marginPreset = marginPreset,
            justified = justified,
        ),
    )
    private val _footerMetricModeFlow = MutableStateFlow(footerMetricMode)
    private val _kompaktPreviewModeFlow = MutableStateFlow(kompaktPreviewMode)
    private val _lastSyncEpochMsFlow = MutableStateFlow(lastSyncEpochMs)
    private val _readingCharsPerMinuteFlow = MutableStateFlow(
        (readingCharsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE),
    )

    override val nightModeFlow: StateFlow<Boolean> = _nightModeFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val selectedHomeTabFlow: StateFlow<HomeTabKey> = _selectedHomeTabFlow.asStateFlow()
    override val feedMarkSeenOnFlipFlow: StateFlow<Boolean> = _feedMarkSeenOnFlipFlow.asStateFlow()
    override val fontFamilyFlow: StateFlow<ReaderFontFamily> = _fontFamilyFlow.asStateFlow()
    override val fontSizeSpFlow: StateFlow<Int> = _fontSizeSpFlow.asStateFlow()
    override val lineHeightMultiplierFlow: StateFlow<Float> = _lineHeightMultiplierFlow.asStateFlow()
    override val marginPresetFlow: StateFlow<MarginPreset> = _marginPresetFlow.asStateFlow()
    override val justifiedFlow: StateFlow<Boolean> = _justifiedFlow.asStateFlow()
    override val formattingFlow: StateFlow<ReaderFormatting> = _formattingFlow.asStateFlow()
    override val footerMetricModeFlow: StateFlow<ReaderFooterMetricMode> = _footerMetricModeFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> = _kompaktPreviewModeFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val readingCharsPerMinuteFlow: StateFlow<Float> = _readingCharsPerMinuteFlow.asStateFlow()

    override fun setNightMode(enabled: Boolean) {
        _nightModeFlow.value = enabled
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        _darkAppIconFlow.value = darkIcon
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        _postSessionsToFeedFlow.value = postToFeed
    }

    override fun setSelectedHomeTab(tab: HomeTabKey) {
        _selectedHomeTabFlow.value = tab
    }

    override fun setFeedMarkSeenOnFlip(enabled: Boolean) {
        _feedMarkSeenOnFlipFlow.value = enabled
    }

    override fun setFontFamily(family: ReaderFontFamily) {
        _fontFamilyFlow.value = family
        rebuildFormatting()
    }

    override fun setFontSizeSp(sizeSp: Int) {
        _fontSizeSpFlow.value = sizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
        rebuildFormatting()
    }

    override fun setLineHeightMultiplier(multiplier: Float) {
        _lineHeightMultiplierFlow.value = ReaderFormatting.normalizeLineHeight(multiplier)
        rebuildFormatting()
    }

    override fun setMarginPreset(preset: MarginPreset) {
        _marginPresetFlow.value = preset
        rebuildFormatting()
    }

    override fun setJustified(justified: Boolean) {
        _justifiedFlow.value = justified
        rebuildFormatting()
    }

    override fun setFooterMetricMode(mode: ReaderFooterMetricMode) {
        _footerMetricModeFlow.value = mode
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        _kompaktPreviewModeFlow.value = mode
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun setReadingCharsPerMinute(charsPerMinute: Float) {
        _readingCharsPerMinuteFlow.value =
            (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
                .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)
    }

    override fun resetSyncState() {
        lastReaderSyncIso = null
        lastFullSyncEpochMs = 0L
        persistedBookSessionJson = null
        _lastSyncEpochMsFlow.value = null
    }

    private fun rebuildFormatting() {
        _formattingFlow.value = ReaderFormatting(
            fontFamily = _fontFamilyFlow.value,
            fontSizeSp = _fontSizeSpFlow.value,
            lineHeightMultiplier = _lineHeightMultiplierFlow.value,
            marginPreset = _marginPresetFlow.value,
            justified = _justifiedFlow.value,
        )
    }
}

class InMemoryReaderDocumentDao(
    initial: List<ReaderDocumentEntity> = emptyList(),
) : ReaderDocumentDao {
    private val state = MutableStateFlow(initial.associateBy { it.id })

    override fun observeArticles(location: String): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter { it.kind == DocumentKinds.ARTICLE && it.location == location }
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
        }

    override fun observeFeedArticles(): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter { it.kind == DocumentKinds.ARTICLE && it.location == DocumentLocations.FEED }
                .sortedWith(
                    compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }
                        .thenBy { it.id },
                )
        }

    override fun observeActiveBooks(): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter {
                    it.kind == DocumentKinds.BOOK &&
                        it.location != DocumentLocations.ARCHIVE &&
                        (it.shelf == null || it.shelf != "finished")
                }
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
        }

    override fun observeById(id: String): Flow<ReaderDocumentEntity?> =
        state.map { it[id] }

    override suspend fun getById(id: String): ReaderDocumentEntity? = state.value[id]

    override suspend fun getAll(): List<ReaderDocumentEntity> = state.value.values.toList()

    override suspend fun getTopActiveBookIds(limit: Int): List<String> =
        state.value.values
            .filter {
                it.kind == DocumentKinds.BOOK &&
                    it.location != DocumentLocations.ARCHIVE &&
                    (it.shelf == null || it.shelf != "finished")
            }
            .sortedWith(
                compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                    .thenBy { it.id },
            )
            .take(limit)
            .map { it.id }

    override suspend fun upsert(entity: ReaderDocumentEntity) {
        state.update { current ->
            val next = LinkedHashMap(current)
            next[entity.id] = entity
            next
        }
    }

    override suspend fun upsertAll(entities: List<ReaderDocumentEntity>) {
        if (entities.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (e in entities) {
                next[e.id] = e
            }
            next
        }
    }

    override suspend fun deleteByIds(ids: List<String>) {
        if (ids.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in ids) {
                next.remove(id)
            }
            next
        }
    }

    override suspend fun clearAll() {
        state.value = emptyMap()
    }

    override suspend fun updateDownloadState(
        id: String,
        isDownloaded: Boolean,
        localContentPath: String?,
        localCoverPath: String?,
        clearCover: Boolean,
        charCount: Int,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                isDownloaded = isDownloaded,
                localContentPath = localContentPath,
                localCoverPath = if (clearCover) null else (localCoverPath ?: cur.localCoverPath),
                charCount = if (charCount > 0) charCount else cur.charCount,
            )
            next
        }
    }

    override suspend fun updateCharCount(id: String, charCount: Int) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(charCount = charCount)
            next
        }
    }

    override suspend fun updateLocalCoverPath(id: String, localCoverPath: String?) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(localCoverPath = localCoverPath)
            next
        }
    }

    override suspend fun updateLocalProgress(
        id: String,
        readingProgress: Float,
        lastReadAtMs: Long,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                readingProgress = readingProgress,
                lastReadAtMs = lastReadAtMs,
                sortTimestampMs = maxOf(lastReadAtMs, cur.addedAtMs),
            )
            next
        }
    }

    override suspend fun updateSeenState(ids: List<String>, isSeen: Boolean) {
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in idSet) {
                val cur = next[id] ?: continue
                next[id] = cur.copy(isSeen = isSeen)
            }
            next
        }
    }
}

class InMemoryOutboxDao : OutboxDao {
    private val nextId = AtomicLong(1L)
    private val state = MutableStateFlow<List<OutboxMutationEntity>>(emptyList())

    override fun observePendingCount(): Flow<Int> = state.map { it.size }

    override suspend fun getAllOrdered(): List<OutboxMutationEntity> =
        state.value.sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })

    override suspend fun insert(mutation: OutboxMutationEntity): Long {
        val assignedId = if (mutation.id > 0L) mutation.id else nextId.getAndIncrement()
        val entry = mutation.copy(id = assignedId)
        state.update { current ->
            current.filterNot { it.id == assignedId } + entry
        }
        return assignedId
    }

    override suspend fun deleteByIds(ids: List<Long>) {
        if (ids.isEmpty()) return
        val set = ids.toHashSet()
        state.update { current -> current.filterNot { it.id in set } }
    }

    override suspend fun deleteByDocAndTypes(docId: String, types: List<String>) {
        if (types.isEmpty()) return
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.docId == docId && it.mutationType in typeSet }
        }
    }

    override suspend fun incrementAttemptCount(id: Long) {
        state.update { current ->
            current.map { item ->
                if (item.id == id) item.copy(attemptCount = item.attemptCount + 1) else item
            }
        }
    }

    override suspend fun clearAll() {
        state.value = emptyList()
    }
}

class DeterministicTestMeasurer(
    private val averageCharWidthFactor: Float = 0.54f,
) : ParagraphMeasurer {

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val text = request.text.plainText
        val charWidthPx = (request.style.textSizePx * averageCharWidthFactor).coerceAtLeast(4f)
        val maxCharsPerLine = (request.maxWidthPx / charWidthPx).toInt().coerceAtLeast(6)
        val lineHeightPx = ceil(request.style.textSizePx * request.style.lineHeightMultiplier)
            .toInt()
            .coerceAtLeast(10)

        val lineRanges = ArrayList<IntRange>()
        if (text.isEmpty()) {
            lineRanges.add(0..0)
        } else {
            var pos = 0
            val len = text.length
            while (pos < len) {
                val nl = text.indexOf('\n', startIndex = pos)
                val hardLimit = minOf(len, pos + maxCharsPerLine)
                if (nl in pos until hardLimit) {
                    lineRanges.add(pos..(nl + 1))
                    pos = nl + 1
                    continue
                }
                if (hardLimit >= len) {
                    lineRanges.add(pos..len)
                    break
                }
                var breakAt = -1
                if (!request.style.isCodeBlock) {
                    for (k in hardLimit downTo (pos + 1)) {
                        if (text[k - 1] == ' ') {
                            breakAt = k
                            break
                        }
                    }
                }
                val end = if (breakAt > pos) breakAt else hardLimit
                lineRanges.add(pos..end)
                pos = end
            }
            if (lineRanges.isEmpty()) {
                lineRanges.add(0..len)
            }
        }

        return DeterministicMeasuredParagraph(
            ranges = lineRanges,
            lineHeightPx = lineHeightPx,
        )
    }

    private class DeterministicMeasuredParagraph(
        private val ranges: List<IntRange>,
        private val lineHeightPx: Int,
    ) : MeasuredParagraph {
        override val lineCount: Int = ranges.size
        override val totalHeightPx: Int = ranges.size * lineHeightPx
        override val renderHandle: Any? = null

        override fun getLineTop(line: Int): Int = line * lineHeightPx
        override fun getLineBottom(line: Int): Int = (line + 1) * lineHeightPx
        override fun getLineCharStart(line: Int): Int = ranges[line].first
        override fun getLineCharEnd(line: Int): Int = ranges[line].last
    }
}

class FakeReaderApi(
    var validToken: String? = null,
    var feedDocs: List<ReaderApiDocument> = emptyList(),
    var laterDocs: List<ReaderApiDocument> = emptyList(),
    var archiveDocs: List<ReaderApiDocument> = emptyList(),
    var epubDocs: List<ReaderApiDocument> = emptyList(),
    var otherDocs: List<ReaderApiDocument> = emptyList(),
    val docById: MutableMap<String, ReaderApiDocument> = mutableMapOf(),
    val binaryAssets: MutableMap<String, ByteArray> = mutableMapOf(),
    val failFetchIds: MutableSet<String> = mutableSetOf(),
    var failBulkUpdateException: Exception? = null,
    var onListHook: (suspend (location: String?, category: String?, updatedAfter: String?) -> Unit)? = null,
) : ReaderApi {
    data class ListCall(
        val location: String?,
        val category: String?,
        val updatedAfter: String?,
        val withHtmlContent: Boolean,
        val withRawSourceUrl: Boolean,
    )

    val listCalls = ArrayList<ListCall>()
    val updates = ArrayList<Triple<String, Float?, String?>>()
    val bulkUpdateCalls = ArrayList<List<ReaderBulkUpdateItem>>()
    val updatedLocations = HashMap<String, String>()
    val updatedProgress = HashMap<String, Float>()
    val updatedSeen = HashMap<String, Boolean>()
    val lastFetchIncludeAuthByUrl = HashMap<String, Boolean>()

    override suspend fun verifyToken(token: String?): Boolean =
        if (validToken == null) true else token == validToken

    override suspend fun listDocuments(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        pageCursor: String?,
    ): ReaderListResponse {
        listCalls.add(ListCall(location, category, updatedAfter, withHtmlContent, withRawSourceUrl))
        onListHook?.invoke(location, category, updatedAfter)
        val results = when {
            category == "epub" -> epubDocs
            location == "feed" -> feedDocs
            location == "later" -> laterDocs
            location == "archive" -> archiveDocs
            location == null && category == null -> {
                (laterDocs + archiveDocs + feedDocs + epubDocs + otherDocs).distinctBy { it.id }
            }
            else -> emptyList()
        }
        return ReaderListResponse(count = results.size, nextPageCursor = null, results = results)
    }

    override suspend fun listAllDocuments(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        maxPages: Int,
        onProgress: ((loadedCount: Int, totalCount: Int) -> Unit)?,
    ): List<ReaderApiDocument> {
        val page = listDocuments(location, category, updatedAfter, withHtmlContent, withRawSourceUrl, null)
        onProgress?.invoke(page.results.size, maxOf(page.count, page.results.size))
        return page.results
    }

    override suspend fun fetchDocumentById(
        docId: String,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
    ): ReaderApiDocument? {
        if (docId in failFetchIds) {
            throw ReadwiseApiException(503, "Offline")
        }
        docById[docId]?.let { return it }
        return (laterDocs + archiveDocs + feedDocs + epubDocs + otherDocs).firstOrNull { it.id == docId }
    }

    override suspend fun updateDocument(
        docId: String,
        readingProgress: Float?,
        location: String?,
        seen: Boolean?,
    ) {
        updates.add(Triple(docId, readingProgress, location))
        readingProgress?.let { updatedProgress[docId] = it }
        location?.let { updatedLocations[docId] = it }
        seen?.let { updatedSeen[docId] = it }
    }

    override suspend fun bulkUpdateDocuments(updates: List<ReaderBulkUpdateItem>) {
        failBulkUpdateException?.let { throw it }
        if (updates.isEmpty()) return
        bulkUpdateCalls.add(updates.toList())
        for (item in updates) {
            item.seen?.let { updatedSeen[item.id] = it }
            item.location?.let { updatedLocations[item.id] = it }
            item.readingProgress?.let { updatedProgress[item.id] = it }
        }
    }

    override suspend fun fetchRawBytes(url: String, maxBytes: Int, includeAuth: Boolean): ByteArray {
        lastFetchIncludeAuthByUrl[url] = includeAuth
        return binaryAssets[url] ?: throw ReadwiseApiException(404, "Not found: $url")
    }

    override suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File,
        maxBytes: Long,
    ): File {
        val bytes = binaryAssets[url] ?: throw ReadwiseApiException(404, "Missing fixture: $url")
        if (bytes.size.toLong() > maxBytes) {
            resumePartFile.delete()
            throw java.io.IOException("Download exceeds maxBytes")
        }
        destFile.parentFile?.mkdirs()
        resumePartFile.parentFile?.mkdirs()
        resumePartFile.writeBytes(bytes)
        resumePartFile.copyTo(destFile, overwrite = true)
        resumePartFile.delete()
        return destFile
    }
}

class FakeBooksMcpApi(
    val initialBooks: MutableList<ReadwiseBook> = mutableListOf(),
) : BooksMcpApi {
    val createdBooks = ArrayList<ReadwiseBook>()
    val updatedShelves = ArrayList<Pair<String, String?>>()
    val updatedPageCounts = ArrayList<Pair<String, Int?>>()
    val updatedShelvesByBookId = HashMap<String, String>()
    val recordedSessions = ArrayList<BookSessionPayload>()
    var failListBooksException: Exception? = null
    var failCreateBookException: Exception? = null
    var failCreateSessionException: Exception? = null
    private var nextId = 500

    override suspend fun listBooks(shelf: String?, updatedAfter: String?): List<ReadwiseBook> {
        failListBooksException?.let { throw it }
        return initialBooks.toList()
    }

    override suspend fun createBook(title: String, author: String?, isbn: String?): ReadwiseBook {
        failCreateBookException?.let { throw it }
        val created = ReadwiseBook(
            id = "${nextId++}",
            title = title,
            author = author,
            isbn = isbn,
            shelf = "currently_reading",
        )
        createdBooks.add(created)
        initialBooks.add(created)
        return created
    }

    override suspend fun updateBook(
        bookId: String,
        shelf: String?,
        pageCount: Int?,
        finishedReadingAt: String?,
    ): ReadwiseBook? {
        updatedShelves.add(bookId to shelf)
        updatedPageCounts.add(bookId to pageCount)
        if (shelf != null) updatedShelvesByBookId[bookId] = shelf
        val idx = initialBooks.indexOfFirst { it.id == bookId }
        if (idx >= 0) {
            val updated = initialBooks[idx].copy(
                shelf = shelf ?: initialBooks[idx].shelf,
                pageCount = pageCount ?: initialBooks[idx].pageCount,
            )
            initialBooks[idx] = updated
            return updated
        }
        return ReadwiseBook(id = bookId, title = "Book", shelf = shelf, pageCount = pageCount)
    }

    override suspend fun createSession(session: BookSessionPayload) {
        failCreateSessionException?.let { throw it }
        recordedSessions.add(session)
    }
}

object ReaderTestFixtures {
    fun makeValidPngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(StandardCharsets.US_ASCII))
        out.write(
            byteArrayOf(
                (width ushr 24).toByte(),
                (width ushr 16).toByte(),
                (width ushr 8).toByte(),
                width.toByte(),
                (height ushr 24).toByte(),
                (height ushr 16).toByte(),
                (height ushr 8).toByte(),
                height.toByte(),
            ),
        )
        out.write(byteArrayOf(8, 2, 0, 0, 0, 0, 0, 0, 0))
        return out.toByteArray()
    }

    fun writeZip(dest: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(dest.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }
}
