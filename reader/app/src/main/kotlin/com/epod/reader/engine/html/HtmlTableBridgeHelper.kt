package com.epod.reader.engine.html

import com.epod.reader.engine.html.HtmlBlockParser.ActiveBlockKind
import com.epod.reader.engine.table.CellParseSnapshot
import com.epod.reader.engine.table.HtmlTableParser
import com.epod.reader.engine.table.TableSectionKind

internal class HtmlTableBridgeHelper(
    private val session: HtmlBlockParseSession,
) {
    val tableParser = HtmlTableParser()

    val flushActiveCellContent: () -> Unit = {
        if (session.preDepth > 0) {
            session.preDepth = 0
            session.flushPreBlock()
        }
        session.flushActiveBlock()
    }

    fun captureCellSnapshot(): CellParseSnapshot {
        val media = session.mediaAndSocial
        val snap = CellParseSnapshot(
            activeText = session.activeText.toString(),
            openInlineStack = ArrayList(session.openInlineStack),
            closedSpans = ArrayList(session.closedSpans),
            openLinkStack = ArrayList(session.openLinkStack),
            closedLinks = ArrayList(session.closedLinks),
            openInternalLinkStack = ArrayList(session.openInternalLinkStack),
            closedInternalLinks = ArrayList(session.closedInternalLinks),
            openInlineAnchorStack = ArrayList(session.openInlineAnchorStack),
            activeBlockKind = session.activeBlockKind,
            activeHeadingLevel = session.activeHeadingLevel,
            listStack = session.listStack.map { it.copyState() },
            blockquoteDepth = session.blockquoteDepth,
            currentQuoteGroupId = session.currentQuoteGroupId,
            preDepth = session.preDepth,
            preBuffer = session.preBuffer.toString(),
            figureDepth = session.figureDepth,
            figcaptionDepth = session.figcaptionDepth,
            pictureDepth = media.pictureDepth,
            pendingPictureSrc = media.pendingPictureSrc,
            captionTagStack = ArrayList(session.captionTagStack),
            captionTagCounts = HashMap(session.captionTagCounts),
            footnoteContainerStack = ArrayList(session.footnoteContainerStack),
            cssSnapshot = session.cssCascade.captureSnapshotForCell(),
        )
        session.activeText.setLength(0)
        val keptContainerSpans = session.openInlineStack
            .filter { it.ownerId != 0 && session.cssCascade.isContainerOwner(it.ownerId) }
            .map { it.copy(start = 0) }
        session.openInlineStack.clear()
        session.openInlineStack.addAll(keptContainerSpans)
        session.closedSpans.clear()
        session.openLinkStack.clear()
        session.closedLinks.clear()
        session.openInternalLinkStack.clear()
        session.closedInternalLinks.clear()
        session.openInlineAnchorStack.clear()
        session.activeBlockKind = ActiveBlockKind.PARAGRAPH
        session.activeHeadingLevel = 1
        session.listStack.clear()
        session.blockquoteDepth = 0
        session.currentQuoteGroupId = 0
        session.preDepth = 0
        session.preBuffer.setLength(0)
        session.figureDepth = 0
        session.figcaptionDepth = 0
        media.pictureDepth = 0
        media.pendingPictureSrc = null
        session.captionTagStack.clear()
        session.captionTagCounts.clear()
        session.footnoteContainerStack.clear()
        session.cssCascade.resetForIsolatedCell()
        return snap
    }

    fun restoreCellSnapshot(snap: CellParseSnapshot) {
        val media = session.mediaAndSocial
        session.cssCascade.restoreSnapshotAfterCell(snap.cssSnapshot)
        session.activeText.setLength(0)
        session.activeText.append(snap.activeText)
        session.openInlineStack.clear()
        session.openInlineStack.addAll(snap.openInlineStack)
        session.closedSpans.clear()
        session.closedSpans.addAll(snap.closedSpans)
        session.openLinkStack.clear()
        session.openLinkStack.addAll(snap.openLinkStack)
        session.closedLinks.clear()
        session.closedLinks.addAll(snap.closedLinks)
        session.openInternalLinkStack.clear()
        session.openInternalLinkStack.addAll(snap.openInternalLinkStack)
        session.closedInternalLinks.clear()
        session.closedInternalLinks.addAll(snap.closedInternalLinks)
        session.openInlineAnchorStack.clear()
        session.openInlineAnchorStack.addAll(snap.openInlineAnchorStack)
        session.activeBlockKind = snap.activeBlockKind
        session.activeHeadingLevel = snap.activeHeadingLevel
        session.listStack.clear()
        session.listStack.addAll(snap.listStack)
        session.blockquoteDepth = snap.blockquoteDepth
        session.currentQuoteGroupId = snap.currentQuoteGroupId
        session.preDepth = snap.preDepth
        session.preBuffer.setLength(0)
        session.preBuffer.append(snap.preBuffer)
        session.figureDepth = snap.figureDepth
        session.figcaptionDepth = snap.figcaptionDepth
        media.pictureDepth = snap.pictureDepth
        media.pendingPictureSrc = snap.pendingPictureSrc
        session.captionTagStack.clear()
        session.captionTagStack.addAll(snap.captionTagStack)
        session.captionTagCounts.clear()
        session.captionTagCounts.putAll(snap.captionTagCounts)
        session.footnoteContainerStack.clear()
        session.footnoteContainerStack.addAll(snap.footnoteContainerStack)
    }

    fun closeActiveTable(forceAtEof: Boolean = false) {
        val closedPopped = tableParser.closeTable(
            flushActiveCellContent = flushActiveCellContent,
            restoreSnapshot = ::restoreCellSnapshot,
            fallbackOuterBlocks = session.asideCapture?.blocks ?: session.blocks,
            fallbackOuterAnchors = session.asideCapture?.anchors ?: session.rawAnchors,
            fallbackOuterAnchorScopes = session.asideCapture?.anchorScopes ?: session.anchorScopes,
            fallbackOuterInternalLinks = session.asideCapture?.internalLinks ?: session.rawInternalLinks,
            fallbackOuterTocEntries = session.headingsToc,
            outerFootnoteContainerBlockIndices = session.footnoteContainerBlockIndices,
            isInsideAsideCapture = session.asideCapture != null,
            isInsideFootnotesContainer = session.isInsideFootnotesContainer(),
            imageResolver = session.imageResolver,
            forceAtEof = forceAtEof,
        )
        if (closedPopped) {
            session.cssCascade.closeCssContainerElement("table")
            session.popAnchorScopesForTag("table")
        }
    }

    fun handleOpenTableTag(token: MarkupToken.Tag, tag: String, idAttr: String?) {
        val media = session.mediaAndSocial
        when (tag) {
            "table" -> {
                if (media.isCapturingSocial) {
                    session.flushActiveBlock()
                    media.inSocialTable = true
                } else {
                    val canAttachOuter = !tableParser.isInsideNonCellTableGap &&
                        tableParser.ignoredNestedTableDepth == 0
                    if (canAttachOuter) {
                        session.flushActiveBlock()
                        session.cssCascade.closeActiveLeafBlockCss()
                    }
                    if (tableParser.openTable(token.attrs)) {
                        if (canAttachOuter) {
                            session.recordAnchor(idAttr)
                            if (!token.isSelfClosing && idAttr != null && session.preDepth == 0) {
                                session.pushAnchorScope(idAttr, tag, token.attrs)
                            }
                        }
                        session.cssCascade.openCssBlockElement(
                            tag = "table",
                            attrs = token.attrs,
                            isSelfClosing = token.isSelfClosing,
                            isContainer = true,
                        )
                        if (token.isSelfClosing) {
                            closeActiveTable()
                        }
                    } else if (token.isSelfClosing) {
                        tableParser.cancelLastIgnoredOrDiscardedTable()
                    }
                }
            }
            "colgroup" -> {
                if (!media.inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                    tableParser.handleColGroupOpen(token.attrs)
                    if (!token.isSelfClosing) {
                        session.cssCascade.openCssBlockElement(
                            tag = "colgroup",
                            attrs = token.attrs,
                            isSelfClosing = false,
                            isContainer = true,
                        )
                    }
                }
            }
            "col" -> {
                if (!media.inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                    tableParser.handleColTag(token.attrs, session.cssStylesheet)
                }
            }
            "thead", "tbody", "tfoot" -> {
                if (!media.inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                    val section = when (tag) {
                        "thead" -> TableSectionKind.THEAD
                        "tfoot" -> TableSectionKind.TFOOT
                        else -> TableSectionKind.TBODY
                    }
                    tableParser.openSection(section, flushActiveCellContent, ::restoreCellSnapshot)
                    tableParser.recordGapAnchor(idAttr)
                    if (!token.isSelfClosing) {
                        session.cssCascade.openCssBlockElement(
                            tag = tag,
                            attrs = token.attrs,
                            isSelfClosing = false,
                            isContainer = true,
                        )
                    }
                }
            }
            "tr" -> {
                if (media.inSocialTable) {
                    media.flushSocialTableRow()
                } else if (tableParser.isInsideAcceptedTableStructure) {
                    tableParser.openRow(flushActiveCellContent, ::restoreCellSnapshot)
                    tableParser.recordGapAnchor(idAttr)
                    if (!token.isSelfClosing) {
                        session.cssCascade.openCssBlockElement(
                            tag = "tr",
                            attrs = token.attrs,
                            isSelfClosing = false,
                            isContainer = true,
                        )
                    }
                }
            }
            "caption" -> {
                if (!media.inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                    val openedCap = tableParser.openCaption(
                        captureSnapshot = ::captureCellSnapshot,
                        flushActiveCellContent = flushActiveCellContent,
                        restoreSnapshot = ::restoreCellSnapshot,
                    )
                    if (openedCap) {
                        session.cssCascade.openCssBlockElement(
                            tag = "caption",
                            attrs = token.attrs,
                            isSelfClosing = token.isSelfClosing,
                            isContainer = true,
                        )
                        session.recordAnchor(idAttr)
                        if (!token.isSelfClosing && idAttr != null) {
                            session.pushAnchorScope(idAttr, "caption", token.attrs)
                        }
                        if (token.isSelfClosing) {
                            tableParser.closeCaption(flushActiveCellContent, ::restoreCellSnapshot)
                        }
                    }
                }
            }
            "th", "td" -> {
                if (media.inSocialTable) {
                    if (media.inSocialTableCell) media.flushSocialTableCell()
                    media.inSocialTableCell = true
                    media.socialCellIsHeader = (tag == "th")
                } else if (tableParser.isInsideAcceptedTableStructure) {
                    val openedCell = tableParser.openCell(
                        isHeader = (tag == "th"),
                        attrs = token.attrs,
                        cssStylesheet = session.cssStylesheet,
                        captureSnapshot = ::captureCellSnapshot,
                        flushActiveCellContent = flushActiveCellContent,
                        restoreSnapshot = ::restoreCellSnapshot,
                    )
                    if (openedCell) {
                        session.cssCascade.openCssBlockElement(
                            tag = tag,
                            attrs = token.attrs,
                            isSelfClosing = token.isSelfClosing,
                            isContainer = true,
                        )
                        session.recordAnchor(idAttr)
                        if (!token.isSelfClosing && idAttr != null) {
                            session.pushAnchorScope(idAttr, tag, token.attrs)
                        }
                        if (token.isSelfClosing) {
                            tableParser.closeCell(flushActiveCellContent, ::restoreCellSnapshot)
                        }
                    }
                }
            }
        }
    }

    fun handleCloseTableTag(tag: String) {
        val media = session.mediaAndSocial
        when (tag) {
            "th", "td" -> {
                if (media.inSocialTable) {
                    if (media.inSocialTableCell) media.flushSocialTableCell()
                } else if (tableParser.isInsideAcceptedTableStructure) {
                    tableParser.closeCell(flushActiveCellContent, ::restoreCellSnapshot)
                }
            }
            "caption" -> {
                if (!media.inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                    tableParser.closeCaption(flushActiveCellContent, ::restoreCellSnapshot)
                }
            }
            "tr" -> {
                if (media.inSocialTable) {
                    media.flushSocialTableRow()
                } else if (tableParser.isInsideAcceptedTableStructure) {
                    tableParser.closeRow(flushActiveCellContent, ::restoreCellSnapshot)
                    session.cssCascade.closeCssContainerElement("tr")
                }
            }
            "thead", "tbody", "tfoot" -> {
                if (!media.inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                    tableParser.closeSection(flushActiveCellContent, ::restoreCellSnapshot)
                    session.cssCascade.closeCssContainerElement(tag)
                }
            }
            "colgroup" -> {
                if (!media.inSocialTable && tableParser.isInsideAcceptedTableStructure) {
                    session.cssCascade.closeCssContainerElement("colgroup")
                }
            }
            "table" -> {
                if (media.inSocialTable) {
                    media.flushSocialTableRow()
                    media.inSocialTable = false
                } else if (tableParser.isInsideTable) {
                    closeActiveTable()
                }
            }
        }
    }
}
