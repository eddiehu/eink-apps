package com.epod.reader.data

import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.xray.PendingXRayJobSpec
import com.epod.reader.data.xray.XRayJobSchedulerOps

internal class FakeXRayJobSchedulerOps(
    var pendingJob: PendingXRayJobSpec? = null,
) : XRayJobSchedulerOps {
    val scheduledSpecs = ArrayList<PendingXRayJobSpec>()
    val cancelledJobIds = ArrayList<Int>()

    override fun getPendingJob(jobId: Int): PendingXRayJobSpec? =
        pendingJob?.takeIf { it.jobId == jobId }

    override fun scheduleOneShotJob(spec: PendingXRayJobSpec): Int {
        scheduledSpecs.add(spec)
        pendingJob = spec
        return 1
    }

    override fun cancel(jobId: Int) {
        cancelledJobIds.add(jobId)
        if (pendingJob?.jobId == jobId) pendingJob = null
    }
}

internal fun sampleBookEntity(id: String = "book_1"): ReaderDocumentEntity = ReaderDocumentEntity(
    id = id,
    tabSlot = TabSlot.BOOKS.name,
    accountId = "readwise_legacy",
    remoteId = id,
    kind = DocumentKinds.BOOK,
    location = DocumentLocations.LATER,
    shelf = BookStatus.READING.mcpShelf,
    title = "The Way of Kings",
    author = "Brandon Sanderson",
    isDownloaded = true,
    localContentPath = "/books/$id.epub",
)

internal fun sampleParsedBook(
    docId: String = "book_1",
    chapterCount: Int = 3,
    suffix: String = "v1",
): ParsedDocument {
    val blocks = ArrayList<DocBlock>()
    val toc = ArrayList<TocEntry>()
    for (i in 0 until chapterCount) {
        toc.add(TocEntry("Chapter ${i + 1}", blockIndex = blocks.size, charOffset = 0))
        blocks.add(DocBlock.Heading(1, RichText.plain("Chapter ${i + 1}")))
        blocks.add(
            DocBlock.Paragraph(
                RichText.plain("Chapter ${i + 1} narrative prose ($suffix) featuring Kaladin and Shallan."),
            ),
        )
        if (i + 1 < chapterCount) blocks.add(DocBlock.PageBreak)
    }
    return ParsedDocument.create(docId, "The Way of Kings", "Brandon Sanderson", blocks, toc)
}

