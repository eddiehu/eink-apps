package com.epod.reader.engine.html

import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.engine.html.HtmlBlockParser.ActiveBlockKind
import com.epod.reader.engine.html.HtmlBlockParser.MAX_INLINE_GLYPH_ALT_CHARS
import com.epod.reader.engine.html.HtmlBlockParser.PendingMedia
import com.epod.reader.engine.html.HtmlBlockParser.SCHEME_PREFIX_REGEX
import com.epod.reader.engine.html.HtmlBlockParser.STANDALONE_WRAPPER_EMBED_KINDS
import com.epod.reader.engine.html.HtmlBlockParser.WpEmbedWrapper
import com.epod.reader.engine.html.HtmlBlockParser.decodeUsableAttr
import com.epod.reader.engine.html.HtmlBlockParser.decodedTitleAttr
import com.epod.reader.engine.html.HtmlBlockParser.extractBestImageUrl
import com.epod.reader.engine.html.HtmlBlockParser.isHiddenOrTrackingPixelImage
import com.epod.reader.engine.html.HtmlBlockParser.isInlineGlyphImage
import com.epod.reader.engine.html.HtmlBlockParser.selectBestSrcsetUrl
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_BODY_CHARS
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_PARAGRAPHS_HARD
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.buildSocialEmbedFromCapture
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.buildSubstackTweetBody
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.classifySubstackYoutubeWrapper
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.classifyYoutubeWrapperDiv
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.decodeEmbedAttr
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.isSocialAvatarOrIconImage
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.joinRichTextParagraphs
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.parseSubstackTweetWrapper
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.RichText

internal class HtmlMediaAndSocialCaptureHelper(
    private val session: HtmlBlockParseSession,
) {
    var pictureDepth = 0
    var pendingPictureSrc: String? = null

    var inSocialTable = false
    var inSocialTableCell = false
    var socialCellIsHeader = false
    private val socialRowCells = ArrayList<RichText>()

    // Open <video>/<audio> awaiting a playable URL from a nested <source>; null when none pending
    var pendingMedia: PendingMedia? = null
    var mediaElementDepth = 0

    // Active offline social <blockquote>, Substack <div class="tweet">, WP embed wrapper, and YT placeholder div
    var socialCapture: SocialEmbedCapture? = null
    var substackTweetCapture: SubstackTweetCapture? = null
    var wpEmbedWrapper: WpEmbedWrapper? = null
    var ignoredWrapperDivDepth = 0

    val isCapturingSocial: Boolean
        get() = socialCapture != null || substackTweetCapture != null

    fun resolveEmbedThumb(src: String?): ResolvedImageAsset? =
        if (src != null && session.imageResolver != null) session.imageResolver.invoke(src) else null

    fun emitSocialThumbnailFallback(thumb: String?) {
        if (thumb == null) return
        val resolved = resolveEmbedThumb(thumb)
        val finalSrc = resolved?.resolvedSrc ?: thumb
        session.blocks.add(
            DocBlock.ImageBlock(
                src = finalSrc,
                localPath = resolved?.localPath,
                intrinsicWidth = resolved?.intrinsicWidth ?: 0,
                intrinsicHeight = resolved?.intrinsicHeight ?: 0,
                isAnimated = resolved?.isAnimated == true || GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc),
                unavailableReason = resolved?.unavailableReason ?: ImageUnavailableReason.NOT_CACHED,
            ),
        )
    }

    fun emitFallbackSocialBlockquote(capture: SocialEmbedCapture) {
        if (capture.paragraphs.isEmpty() && capture.thumbnailSrc == null) return
        session.nextQuoteGroupId++
        val groupId = session.nextQuoteGroupId
        val listDepth = currentEnclosingListDepthForSocial()
        for (p in capture.paragraphs) {
            session.blocks.add(DocBlock.Blockquote(p, quoteGroupId = groupId, listDepth = listDepth))
        }
        emitSocialThumbnailFallback(capture.thumbnailSrc)
    }

    private fun currentEnclosingListDepthForSocial(): Int {
        val enclosingListIdx = session.listStack.lastIndex
        if (enclosingListIdx < 0) return -1
        val enclosingList = session.listStack[enclosingListIdx]
        val outerQuoteListIdx = session.listStack.indexOfLast {
            it.openedAtBlockquoteDepth < enclosingList.openedAtBlockquoteDepth
        }
        return (enclosingListIdx - (outerQuoteListIdx + 1)).coerceAtLeast(0)
    }

    fun abortSocialCaptureToBlockquote() {
        val capture = socialCapture ?: return
        socialCapture = null
        if (session.blockquoteDepth == 0) {
            session.nextQuoteGroupId++
            session.currentQuoteGroupId = session.nextQuoteGroupId
        }
        session.blockquoteDepth += capture.depth
        val listDepth = session.currentEnclosingListDepth()
        for (p in capture.paragraphs) {
            session.blocks.add(DocBlock.Blockquote(p, quoteGroupId = session.currentQuoteGroupId, listDepth = listDepth))
        }
        emitSocialThumbnailFallback(capture.thumbnailSrc)
    }

    fun tryCaptureSocialBlock(rich: RichText): Boolean {
        val activeSocial = socialCapture
        if (activeSocial != null) {
            activeSocial.paragraphs.add(rich)
            if (session.activeBlockKind == ActiveBlockKind.HEADING) {
                session.activeBlockKind = ActiveBlockKind.PARAGRAPH
            }
            if ((activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK &&
                    !activeSocial.hasAnyPermalinkCandidate()) ||
                activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_HARD
            ) {
                abortSocialCaptureToBlockquote()
            }
            return true
        }
        val activeSubstackTweet = substackTweetCapture
        if (activeSubstackTweet != null) {
            if (activeSubstackTweet.items.size < MAX_SOCIAL_PARAGRAPHS_HARD) {
                activeSubstackTweet.items.add(
                    CapturedTweetItem(
                        text = rich,
                        isParagraphTag = activeSubstackTweet.inParagraphTag,
                    ),
                )
            }
            if (session.activeBlockKind == ActiveBlockKind.HEADING) {
                session.activeBlockKind = ActiveBlockKind.PARAGRAPH
            }
            return true
        }
        return false
    }

    fun tryCaptureSocialPreBlock(code: String): Boolean {
        val activeSocial = socialCapture
        if (activeSocial != null) {
            activeSocial.paragraphs.add(
                RichText(
                    plainText = code,
                    spans = listOf(InlineStyleSpan(0, code.length, InlineStyle.CODE)),
                ),
            )
            if ((activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK &&
                    !activeSocial.hasAnyPermalinkCandidate()) ||
                activeSocial.paragraphs.size > MAX_SOCIAL_PARAGRAPHS_HARD
            ) {
                abortSocialCaptureToBlockquote()
            }
            return true
        }
        val activeSubstackTweet = substackTweetCapture
        if (activeSubstackTweet != null) {
            if (activeSubstackTweet.items.size < MAX_SOCIAL_PARAGRAPHS_HARD) {
                activeSubstackTweet.items.add(
                    CapturedTweetItem(
                        text = RichText(
                            plainText = code,
                            spans = listOf(InlineStyleSpan(0, code.length, InlineStyle.CODE)),
                        ),
                        isParagraphTag = false,
                    ),
                )
            }
            return true
        }
        return false
    }

    fun flushSocialTableCell() {
        inSocialTableCell = false
        val cellRich = session.inlineHelper.buildNormalizedRichText() ?: return
        session.lastNormalizedInternalLinks.clear()
        if (socialCellIsHeader) {
            val bolded = buildList {
                add(InlineStyleSpan(0, cellRich.length, InlineStyle.BOLD))
                addAll(cellRich.spans)
            }
            socialRowCells.add(RichText(cellRich.plainText, mergeAdjacentSpans(bolded), cellRich.links))
        } else {
            socialRowCells.add(cellRich)
        }
        socialCellIsHeader = false
    }

    fun flushSocialTableRow() {
        if (inSocialTableCell) flushSocialTableCell()
        if (socialRowCells.isEmpty()) return
        val sb = StringBuilder()
        val spans = ArrayList<InlineStyleSpan>()
        val links = ArrayList<InlineLinkSpan>()
        for ((idx, cell) in socialRowCells.withIndex()) {
            if (idx > 0) sb.append(" | ")
            val offset = sb.length
            sb.append(cell.plainText.replace('\n', ' '))
            for (sp in cell.spans) {
                spans.add(sp.copy(start = offset + sp.start, end = offset + sp.end))
            }
            for (lk in cell.links) {
                links.add(InlineLinkSpan(offset + lk.start, offset + lk.end, lk.url))
            }
        }
        socialRowCells.clear()
        if (sb.isNotBlank()) {
            val richRow = RichText(sb.toString(), mergeAdjacentSpans(spans), mergeAdjacentLinks(links))
            val activeSocial = socialCapture
            if (activeSocial != null) {
                activeSocial.paragraphs.add(richRow)
                return
            }
            val activeSubstackTweet = substackTweetCapture
            if (activeSubstackTweet != null) {
                if (activeSubstackTweet.items.size < MAX_SOCIAL_PARAGRAPHS_HARD) {
                    activeSubstackTweet.items.add(CapturedTweetItem(richRow, isParagraphTag = false))
                }
                return
            }
        }
    }

    fun addEmbedBlock(embed: DocBlock.EmbedBlock?) {
        if (embed == null) return
        val tableParser = session.tableBridge.tableParser
        if (tableParser.isInsideNonCellTableGap) return
        if (session.preDepth == 0 && !isCapturingSocial) {
            session.flushActiveBlock()
        }
        val outBlocks = session.targetBlocks()
        if (tableParser.hasActiveCell && !tableParser.canAddBlockToActiveCell()) return
        val previous = outBlocks.lastOrNull()
        if (previous is DocBlock.EmbedBlock && previous.url == embed.url) {
            val upgradedTitle = previous.title ?: embed.title
            val upgradedAuthor = previous.authorLabel ?: embed.authorLabel
            val upgradedBody = previous.quoteBody ?: embed.quoteBody
            val upgradedFooter = previous.footerMeta ?: embed.footerMeta
            val upgradedThumbSrc = previous.thumbnailSrc ?: embed.thumbnailSrc
            var upgradedThumbLocalPath = previous.thumbnailLocalPath
            var upgradedThumbW = previous.thumbnailWidth
            var upgradedThumbH = previous.thumbnailHeight
            if (!tableParser.hasActiveCell && upgradedThumbLocalPath == null) {
                if (embed.thumbnailLocalPath != null) {
                    upgradedThumbLocalPath = embed.thumbnailLocalPath
                    upgradedThumbW = embed.thumbnailWidth
                    upgradedThumbH = embed.thumbnailHeight
                } else if (previous.thumbnailSrc == null && embed.thumbnailSrc != null) {
                    val resolved = resolveEmbedThumb(embed.thumbnailSrc)
                    if (resolved?.localPath != null) {
                        upgradedThumbLocalPath = resolved.localPath
                        upgradedThumbW = resolved.intrinsicWidth
                        upgradedThumbH = resolved.intrinsicHeight
                    }
                }
            }
            if (upgradedTitle != previous.title ||
                upgradedAuthor != previous.authorLabel ||
                upgradedBody != previous.quoteBody ||
                upgradedFooter != previous.footerMeta ||
                upgradedThumbSrc != previous.thumbnailSrc ||
                upgradedThumbLocalPath != previous.thumbnailLocalPath
            ) {
                outBlocks[outBlocks.lastIndex] = previous.copy(
                    title = upgradedTitle,
                    authorLabel = upgradedAuthor,
                    quoteBody = upgradedBody,
                    footerMeta = upgradedFooter,
                    thumbnailSrc = upgradedThumbSrc,
                    thumbnailLocalPath = upgradedThumbLocalPath,
                    thumbnailWidth = upgradedThumbW,
                    thumbnailHeight = upgradedThumbH,
                )
            }
            return
        }
        val resolvedThumb = if (!tableParser.hasActiveCell && embed.thumbnailLocalPath == null) {
            resolveEmbedThumb(embed.thumbnailSrc)
        } else {
            null
        }
        val resolvedEmbed = if (resolvedThumb?.localPath != null) {
            embed.copy(
                thumbnailLocalPath = resolvedThumb.localPath,
                thumbnailWidth = resolvedThumb.intrinsicWidth,
                thumbnailHeight = resolvedThumb.intrinsicHeight,
            )
        } else {
            embed
        }
        if (tableParser.hasActiveCell) {
            tableParser.recordCellBlockChars((resolvedEmbed.title ?: resolvedEmbed.displayUrl).length.coerceAtLeast(1))
        }
        if (tableParser.hasActiveCell || session.asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
            outBlocks.add(resolvedEmbed)
        }
    }

    fun finalizeSocialBlockquote(capture: SocialEmbedCapture) {
        val embed = buildSocialEmbedFromCapture(capture)
        if (embed != null) {
            addEmbedBlock(embed)
        } else {
            emitFallbackSocialBlockquote(capture)
        }
    }

    fun finalizeSubstackTweet(capture: SubstackTweetCapture) {
        val quoteBody = buildSubstackTweetBody(capture)
        addEmbedBlock(
            capture.baseEmbed.copy(
                thumbnailSrc = capture.photoThumb,
                authorLabel = capture.authorLabel,
                quoteBody = quoteBody,
                footerMeta = capture.footerMeta,
            ),
        )
    }

    fun tryConvertWpEmbedWrapper(wrapper: WpEmbedWrapper) {
        if (session.asideCapture != null) return
        if (session.blocks.size != wrapper.startBlockIndex + 1 || session.headingsToc.size != wrapper.startTocSize) {
            return
        }
        val candidate = session.blocks[wrapper.startBlockIndex] as? DocBlock.Paragraph ?: return
        if (candidate.isCaption) return
        val trimmed = candidate.text.plainText.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return
        val embed = EmbedClassifier.classify(trimmed, null, "iframe") ?: return
        if (embed.kind !in STANDALONE_WRAPPER_EMBED_KINDS) return
        session.blocks.removeAt(session.blocks.lastIndex)
        session.rawInternalLinks.removeAll { it.blockIndex >= session.blocks.size }
        addEmbedBlock(embed)
    }

    fun handleMediaOrWrapperDivTag(token: MarkupToken.Tag, tag: String): Boolean {
        if (ignoredWrapperDivDepth > 0) {
            if (token.isClosing) {
                if (tag == "div") {
                    ignoredWrapperDivDepth = (ignoredWrapperDivDepth - 1).coerceAtLeast(0)
                }
            } else if (!token.isSelfClosing && tag == "div") {
                ignoredWrapperDivDepth++
            }
            return true
        }
        if (mediaElementDepth > 0) {
            if (token.isClosing) {
                if (tag == "video" || tag == "audio") {
                    mediaElementDepth = (mediaElementDepth - 1).coerceAtLeast(0)
                    if (mediaElementDepth == 0 || pendingMedia?.tag == tag) {
                        pendingMedia = null
                    }
                }
            } else if (tag == "video" || tag == "audio") {
                if (!token.isSelfClosing) {
                    mediaElementDepth++
                }
            } else if (tag == "source") {
                val pending = pendingMedia
                if (pending != null && !pending.emitted) {
                    val sourceEmbed = decodeEmbedAttr(token.attrs["src"])?.let {
                        EmbedClassifier.classify(rawSrc = it, titleAttr = pending.title, tag = pending.tag)
                    }
                    if (sourceEmbed != null) {
                        addEmbedBlock(sourceEmbed)
                        pending.emitted = true
                    }
                }
            }
            return true
        }
        return false
    }

    fun handleOpenIframeOrLiteEmbed(token: MarkupToken.Tag, tag: String): Boolean {
        if (tag == "iframe") {
            if (isCapturingSocial) {
                if (!token.isSelfClosing) {
                    session.pushIgnoredTag(tag)
                }
                return true
            }
            val embedSrc = decodeEmbedAttr(token.attrs["src"])
                ?: decodeEmbedAttr(token.attrs["data-src"])
                ?: decodeEmbedAttr(token.attrs["data-lazy-src"])
            if (embedSrc != null) {
                addEmbedBlock(
                    EmbedClassifier.classify(
                        rawSrc = embedSrc,
                        titleAttr = decodedTitleAttr(token.attrs),
                        tag = tag,
                        widthAttr = token.attrs["width"],
                        heightAttr = token.attrs["height"],
                    ),
                )
            }
            // Fallback text inside <iframe>…</iframe> must never become stray paragraphs
            if (!token.isSelfClosing) {
                session.pushIgnoredTag(tag)
            }
            return true
        }

        if (tag == "lite-youtube" || tag == "lite-vimeo") {
            if (isCapturingSocial) {
                if (!token.isSelfClosing) {
                    session.pushIgnoredTag(tag)
                }
                return true
            }
            val videoId = decodeEmbedAttr(token.attrs["videoid"])
                ?: decodeEmbedAttr(token.attrs["video-id"])
                ?: decodeEmbedAttr(token.attrs["data-id"])
            val rawLabel = (token.attrs["playlabel"]
                ?: token.attrs["title"]
                ?: token.attrs["data-title"]
                ?: token.attrs["aria-label"])?.let(HtmlEntities::decode)
            val label = EmbedClassifier.cleanPlayLabel(rawLabel)
            val targetUrl = when {
                videoId == null -> null
                tag == "lite-youtube" -> "https://www.youtube.com/watch?v=$videoId"
                else -> "https://vimeo.com/$videoId"
            }
            val embed = targetUrl?.let { EmbedClassifier.classify(it, label, "iframe") }
            if (embed != null) {
                addEmbedBlock(embed)
                if (!token.isSelfClosing) {
                    session.pushIgnoredTag(tag)
                }
            }
            return true
        }
        return false
    }

    fun tryHandleOpenEmbedDiv(token: MarkupToken.Tag, classes: Set<String>): Boolean {
        if ("tweet" in classes) {
            val parsedTweet = parseSubstackTweetWrapper(token.attrs)
            if (parsedTweet != null) {
                if (token.isSelfClosing) {
                    val fallbackBody = parsedTweet.fullText?.let {
                        joinRichTextParagraphs(listOf(RichText.plain(it)), MAX_SOCIAL_BODY_CHARS)
                    }
                    addEmbedBlock(
                        parsedTweet.baseEmbed.copy(
                            thumbnailSrc = parsedTweet.photoThumb,
                            authorLabel = parsedTweet.authorLabel,
                            quoteBody = fallbackBody,
                            footerMeta = parsedTweet.footerMeta,
                        ),
                    )
                } else {
                    substackTweetCapture = parsedTweet
                }
                return true
            }
        }
        val ytWrapper = classifyYoutubeWrapperDiv(token.attrs, classes)
        if (ytWrapper != null) {
            addEmbedBlock(ytWrapper)
            if (!token.isSelfClosing) {
                ignoredWrapperDivDepth = 1
            }
            return true
        }
        if ("youtube-wrap" in classes) {
            addEmbedBlock(classifySubstackYoutubeWrapper(token.attrs))
        }
        if (!token.isSelfClosing) {
            if (wpEmbedWrapper != null) {
                wpEmbedWrapper!!.divDepth++
            } else if ("wp-block-embed__wrapper" in classes) {
                wpEmbedWrapper = WpEmbedWrapper(
                    divDepth = 1,
                    startBlockIndex = session.blocks.size,
                    startTocSize = session.headingsToc.size,
                )
            }
        }
        return false
    }

    fun resolveMediaSourceUrl(rawSrc: String): String? {
        val trimmed = rawSrc.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
        val baseUrl = session.baseUrl
        return when {
            trimmed.startsWith("//") -> resolveExternalHttpUrl(trimmed, baseUrl)
            !baseUrl.isNullOrBlank() -> resolveExternalHttpUrl(trimmed, baseUrl)
            SCHEME_PREFIX_REGEX.containsMatchIn(trimmed) -> resolveExternalHttpUrl(trimmed, baseUrl)
            else -> trimmed
        }
    }

    fun handleOpenPictureTag(token: MarkupToken.Tag) {
        pendingPictureSrc = null
        if (!token.isSelfClosing) {
            pictureDepth++
        }
    }

    fun handleClosePictureTag() {
        if (pictureDepth > 0) {
            pictureDepth--
        }
        pendingPictureSrc = null
    }

    fun handleOpenSourceTag(token: MarkupToken.Tag) {
        if (pictureDepth <= 0 || pendingPictureSrc != null) return
        val mimeType = token.attrs["type"]?.substringBefore(';')?.trim()
        if (mimeType.equals("image/svg+xml", ignoreCase = true)) return
        val candidates = listOfNotNull(
            selectBestSrcsetUrl(token.attrs["srcset"]),
            selectBestSrcsetUrl(token.attrs["data-srcset"]),
            decodeUsableAttr(token.attrs["src"]),
        )
        for (candidate in candidates) {
            val resolved = resolveMediaSourceUrl(candidate)
            if (resolved != null) {
                pendingPictureSrc = resolved
                break
            }
        }
    }

    fun handleOpenImageTag(token: MarkupToken.Tag) {
        val tableParser = session.tableBridge.tableParser
        val rawSrc = extractBestImageUrl(token.attrs) ?: pendingPictureSrc
        pendingPictureSrc = null
        val attrW = token.attrs["width"]?.trim()?.takeUnless { it.endsWith("%") }?.filter(Char::isDigit)?.toIntOrNull() ?: 0
        val attrH = token.attrs["height"]?.trim()?.takeUnless { it.endsWith("%") }?.filter(Char::isDigit)?.toIntOrNull() ?: 0
        val altText = token.attrs["alt"]?.let(HtmlEntities::decode)?.trim()?.takeIf { it.isNotEmpty() }
        val titleText = token.attrs["title"]?.let(HtmlEntities::decode)?.trim()?.takeIf { it.isNotEmpty() }
        if (isHiddenOrTrackingPixelImage(token.attrs, attrW, attrH, altText)) {
            return
        }
        val inTextRun = session.preDepth == 0 && session.activeText.isNotBlank()
        val inlineGlyph = rawSrc != null &&
            isInlineGlyphImage(token.attrs, rawSrc, attrW, attrH, inTextRun)
        val inlineAltText = altText?.takeIf { inlineGlyph && it.length <= MAX_INLINE_GLYPH_ALT_CHARS }
        val activeSocial = socialCapture
        val activeSubstack = substackTweetCapture
        if (inlineAltText != null && session.preDepth == 0) {
            // Emoji/glyph images (™, ®, 🙂 …) flow with the text as their alt glyph.
            session.inlineHelper.appendDecodedText(inlineAltText)
        } else if (activeSocial != null || activeSubstack != null) {
            if (rawSrc != null &&
                !inlineGlyph &&
                !isSocialAvatarOrIconImage(token.attrs, rawSrc, attrW, attrH)
            ) {
                val resolvedHttp = resolveExternalHttpUrl(rawSrc, session.baseUrl)
                if (resolvedHttp != null) {
                    if (activeSocial != null && activeSocial.thumbnailSrc == null) {
                        activeSocial.thumbnailSrc = resolvedHttp
                    } else if (activeSubstack != null && activeSubstack.photoThumb == null) {
                        activeSubstack.photoThumb = resolvedHttp
                    }
                }
            }
        } else if (rawSrc != null && !rawSrc.startsWith("data:", ignoreCase = true)) {
            val decodedSrc = resolveMediaSourceUrl(rawSrc) ?: return
            if (!tableParser.isInsideNonCellTableGap && session.preDepth == 0) {
                session.flushActiveBlock()
            }
            if (tableParser.isInsideNonCellTableGap) {
                return
            }
            if (tableParser.hasActiveCell) {
                if (tableParser.canAddBlockToActiveCell()) {
                    val activeLinkUrl = session.openLinkStack.lastOrNull { it.url != null }?.url
                    val isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(decodedSrc) ||
                        (activeLinkUrl != null && GifFirstFrameExtractor.isLikelyAnimatedUrl(activeLinkUrl))
                    val publisherImageStyle = session.cssCascade.resolveImagePublisherStyle(token.localName, token.attrs)
                    session.targetBlocks().add(
                        DocBlock.ImageBlock(
                            src = decodedSrc,
                            alt = altText,
                            title = titleText,
                            localPath = null,
                            intrinsicWidth = attrW,
                            intrinsicHeight = attrH,
                            isAnimated = isAnimated,
                            isInlineGlyph = inlineGlyph,
                            linkUrl = activeLinkUrl,
                            publisherStyle = publisherImageStyle,
                        ),
                    )
                    tableParser.recordCellBlockChars((altText?.length ?: 7).coerceAtLeast(1))
                }
                return
            }
            val activeLinkUrl = session.openLinkStack.lastOrNull { it.url != null }?.url
            val resolved = session.imageResolver?.invoke(decodedSrc)
            val finalSrc = resolved?.resolvedSrc ?: decodedSrc
            val hasAnimatedLinkUrl =
                activeLinkUrl != null && GifFirstFrameExtractor.isLikelyAnimatedUrl(activeLinkUrl)
            val isAnimated = hasAnimatedLinkUrl || if (resolved?.localPath != null) {
                resolved.isAnimated
            } else {
                (resolved?.isAnimated == true) ||
                    GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc) ||
                    GifFirstFrameExtractor.isLikelyAnimatedUrl(decodedSrc)
            }
            val publisherImageStyle = session.cssCascade.resolveImagePublisherStyle(token.localName, token.attrs)
            val outBlocks = session.targetBlocks()
            if (session.asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
                outBlocks.add(
                    DocBlock.ImageBlock(
                        src = finalSrc,
                        alt = altText,
                        title = titleText,
                        localPath = resolved?.localPath,
                        intrinsicWidth = if ((resolved?.intrinsicWidth ?: 0) > 0) resolved!!.intrinsicWidth else attrW,
                        intrinsicHeight = if ((resolved?.intrinsicHeight ?: 0) > 0) resolved!!.intrinsicHeight else attrH,
                        isAnimated = isAnimated,
                        isInlineGlyph = inlineGlyph,
                        linkUrl = activeLinkUrl,
                        unavailableReason = resolved?.unavailableReason ?: ImageUnavailableReason.NOT_CACHED,
                        publisherStyle = publisherImageStyle,
                    ),
                )
            }
        }
    }

    fun handleOpenVideoTag(token: MarkupToken.Tag) {
        val tableParser = session.tableBridge.tableParser
        if (!tableParser.isInsideNonCellTableGap && session.preDepth == 0) {
            session.flushActiveBlock()
        }
        val activeSocial = socialCapture
        val activeSubstack = substackTweetCapture
        if (activeSocial != null || activeSubstack != null) {
            val posterSrc = decodeUsableAttr(token.attrs["poster"])
            val resolvedPoster = posterSrc?.let { resolveExternalHttpUrl(it, session.baseUrl) }
            if (resolvedPoster != null && !isSocialAvatarOrIconImage(emptyMap(), resolvedPoster, 0, 0)) {
                if (activeSocial != null && activeSocial.thumbnailSrc == null) {
                    activeSocial.thumbnailSrc = resolvedPoster
                } else if (activeSubstack != null && activeSubstack.photoThumb == null) {
                    activeSubstack.photoThumb = resolvedPoster
                }
            }
            if (!token.isSelfClosing) {
                session.pushIgnoredTag("video")
            }
            return
        }
        if (tableParser.isInsideNonCellTableGap) {
            if (!token.isSelfClosing) session.pushIgnoredTag("video")
            return
        }
        val rawPosterSrc = decodeUsableAttr(token.attrs["poster"])
        val posterSrc = rawPosterSrc
            ?.takeUnless { it.startsWith("data:", ignoreCase = true) }
            ?.let(::resolveMediaSourceUrl)
        if (posterSrc != null) {
            val resolved = if (tableParser.hasActiveCell) null else session.imageResolver?.invoke(posterSrc)
            val finalSrc = resolved?.resolvedSrc ?: posterSrc
            val attrW = token.attrs["width"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
            val attrH = token.attrs["height"]?.filter(Char::isDigit)?.toIntOrNull() ?: 0
            val altText = (token.attrs["title"] ?: token.attrs["aria-label"])
                ?.let(HtmlEntities::decode)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val isAnimated = if (resolved?.localPath != null) {
                resolved.isAnimated
            } else {
                (resolved?.isAnimated == true) ||
                    GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc) ||
                    GifFirstFrameExtractor.isLikelyAnimatedUrl(posterSrc)
            }
            val outBlocks = session.targetBlocks()
            if (!tableParser.hasActiveCell && (session.asideCapture == null || outBlocks.size < HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS)) {
                outBlocks.add(
                    DocBlock.ImageBlock(
                        src = finalSrc,
                        alt = altText,
                        localPath = resolved?.localPath,
                        intrinsicWidth = if ((resolved?.intrinsicWidth ?: 0) > 0) resolved!!.intrinsicWidth else attrW,
                        intrinsicHeight = if ((resolved?.intrinsicHeight ?: 0) > 0) resolved!!.intrinsicHeight else attrH,
                        isAnimated = isAnimated,
                        unavailableReason = resolved?.unavailableReason ?: ImageUnavailableReason.NOT_CACHED,
                    ),
                )
            } else if (tableParser.hasActiveCell && tableParser.canAddBlockToActiveCell()) {
                outBlocks.add(
                    DocBlock.ImageBlock(
                        src = posterSrc,
                        alt = altText,
                        localPath = null,
                        intrinsicWidth = attrW,
                        intrinsicHeight = attrH,
                        isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(posterSrc),
                    ),
                )
                tableParser.recordCellBlockChars((altText?.length ?: 7).coerceAtLeast(1))
            }
        }
        val mediaTitle = decodedTitleAttr(token.attrs)
        val directSrc = decodeEmbedAttr(token.attrs["src"])
        val directEmbed = directSrc?.let {
            EmbedClassifier.classify(rawSrc = it, titleAttr = mediaTitle, tag = "video")
        }
        if (directEmbed != null) {
            addEmbedBlock(directEmbed)
        }
        if (token.isSelfClosing) {
            pendingMedia = null
        } else {
            pendingMedia = PendingMedia(tag = "video", title = mediaTitle, emitted = directEmbed != null)
            mediaElementDepth++
        }
    }

    fun handleOpenAudioTag(token: MarkupToken.Tag) {
        val tableParser = session.tableBridge.tableParser
        if (!tableParser.isInsideNonCellTableGap && session.preDepth == 0) {
            session.flushActiveBlock()
        }
        if (isCapturingSocial) {
            if (!token.isSelfClosing) {
                session.pushIgnoredTag("audio")
            }
            return
        }
        if (tableParser.isInsideNonCellTableGap) {
            if (!token.isSelfClosing) session.pushIgnoredTag("audio")
            return
        }
        val mediaTitle = decodedTitleAttr(token.attrs)
        val directEmbed = decodeEmbedAttr(token.attrs["src"])?.let {
            EmbedClassifier.classify(rawSrc = it, titleAttr = mediaTitle, tag = "audio")
        }
        if (directEmbed != null) {
            addEmbedBlock(directEmbed)
        }
        if (token.isSelfClosing) {
            pendingMedia = null
        } else {
            pendingMedia = PendingMedia(tag = "audio", title = mediaTitle, emitted = directEmbed != null)
            mediaElementDepth++
        }
    }
}
