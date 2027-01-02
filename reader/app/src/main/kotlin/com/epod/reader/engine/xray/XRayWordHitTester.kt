package com.epod.reader.engine.xray

import android.text.Spanned
import android.text.StaticLayout
import java.util.Locale
import com.epod.reader.engine.layout.FootnotePillSpan
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RenderedPage

data class PageWordHit(
    val tappedWord: String,
    val expandedPhrase: String,
    val blockIndex: Int,
    val localWordStart: Int,
    val localWordEnd: Int,
    val globalCharOffset: Int,
)

/**
 * Resolves long-press taps on a [RenderedPage] into exact source words and adjacent capitalized
 * proper-noun phrases (1–3 words) with original casing from [ParsedDocument] and exact
 * [ParsedDocument.globalCharOffset].
 */
object XRayWordHitTester {

    private const val MAX_PHRASE_WORDS = 3

    private val SENTENCE_INITIAL_STOPWORDS = setOf(
        "the", "a", "an", "in", "on", "at", "to", "for", "of", "by", "from", "with",
        "and", "but", "or", "nor", "so", "yet", "as", "if", "when", "while", "where",
        "after", "before", "until", "since", "because", "although", "though", "then",
        "he", "she", "it", "they", "we", "you", "his", "her", "its", "their", "our",
        "this", "that", "these", "those", "there", "here", "what", "who", "which",
        "not", "no", "yes", "now", "still", "even", "only", "just", "perhaps", "maybe",
    )

    private val PROPER_NOUN_CONNECTORS = setOf("of", "the", "de", "da", "del", "von", "van", "al", "bin", "ibn", "la", "le")

    internal interface WordHitLayout {
        val textLength: Int
        fun getLineForVertical(vertical: Int): Int
        fun getLineTop(line: Int): Int
        fun getLineBottom(line: Int): Int
        fun getLineLeft(line: Int): Float
        fun getLineRight(line: Int): Float
        fun getLineStart(line: Int): Int
        fun getLineEnd(line: Int): Int
        fun getOffsetForHorizontal(line: Int, horiz: Float): Int
        fun getPrimaryHorizontal(offset: Int): Float
        fun isInsideFootnotePillSpan(offset: Int): Boolean
    }

    private class StaticLayoutWordHitLayout(
        private val layout: StaticLayout,
    ) : WordHitLayout {
        override val textLength: Int get() = layout.text.length
        override fun getLineForVertical(vertical: Int): Int = layout.getLineForVertical(vertical)
        override fun getLineTop(line: Int): Int = layout.getLineTop(line)
        override fun getLineBottom(line: Int): Int = layout.getLineBottom(line)
        override fun getLineLeft(line: Int): Float = layout.getLineLeft(line)
        override fun getLineRight(line: Int): Float = layout.getLineRight(line)
        override fun getLineStart(line: Int): Int = layout.getLineStart(line)
        override fun getLineEnd(line: Int): Int = layout.getLineEnd(line)
        override fun getOffsetForHorizontal(line: Int, horiz: Float): Int =
            layout.getOffsetForHorizontal(line, horiz)
        override fun getPrimaryHorizontal(offset: Int): Float = layout.getPrimaryHorizontal(offset)
        override fun isInsideFootnotePillSpan(offset: Int): Boolean {
            val spanned = layout.text as? Spanned ?: return false
            if (offset < 0 || offset >= spanned.length) return false
            val spans = spanned.getSpans(offset, (offset + 1).coerceAtMost(spanned.length), FootnotePillSpan::class.java)
            return !spans.isNullOrEmpty()
        }
    }

    fun findPageWordAt(
        page: RenderedPage,
        parsedDoc: ParsedDocument,
        pageTapX: Float,
        pageTapY: Float,
    ): PageWordHit? {
        if (!pageTapX.isFinite() || !pageTapY.isFinite()) return null
        if (parsedDoc.blocks.isEmpty()) return null

        for (slice in page.items) {
            if (slice !is PageSlice.TextSlice) continue
            if (slice.widthPx <= 0 || slice.heightPx <= 0) continue
            if (pageTapX < slice.xPx || pageTapX > slice.xPx + slice.widthPx) continue
            if (pageTapY < slice.yPx || pageTapY > slice.yPx + slice.heightPx) continue
            if (slice.firstLine < 0 ||
                slice.lastLine < slice.firstLine ||
                slice.lastLine >= slice.measuredParagraph.lineCount
            ) {
                continue
            }

            val hitLayout: WordHitLayout = when (val handle = slice.measuredParagraph.renderHandle) {
                is StaticLayout -> StaticLayoutWordHitLayout(handle)
                is WordHitLayout -> handle
                else -> continue
            }

            val sourceText = originalBlockText(parsedDoc.blocks.getOrNull(slice.blockIndex))
            if (sourceText.isEmpty()) continue

            val layoutX = pageTapX - slice.xPx
            val sliceTop = slice.measuredParagraph.getLineTop(slice.firstLine)
            val layoutY = (pageTapY - slice.yPx) + sliceTop

            val firstLineTop = hitLayout.getLineTop(slice.firstLine).toFloat()
            val lastLineBottom = hitLayout.getLineBottom(slice.lastLine).toFloat()
            if (layoutY < firstLineTop || layoutY > lastLineBottom) continue

            val line = hitLayout.getLineForVertical(layoutY.toInt())
            if (line !in slice.firstLine..slice.lastLine) continue
            val lineTop = hitLayout.getLineTop(line).toFloat()
            val lineBottom = hitLayout.getLineBottom(line).toFloat()
            if (layoutY < lineTop || layoutY > lineBottom) continue

            val lineLeft = hitLayout.getLineLeft(line)
            val lineRight = hitLayout.getLineRight(line)
            if (layoutX < lineLeft || layoutX > lineRight) continue

            val lineStart = hitLayout.getLineStart(line).coerceIn(0, sourceText.length)
            val rawLineEnd = hitLayout.getLineEnd(line).coerceIn(lineStart, sourceText.length)
            val lineEnd = if (rawLineEnd > lineStart && sourceText[rawLineEnd - 1] == '\n') {
                rawLineEnd - 1
            } else {
                rawLineEnd
            }
            if (lineEnd <= lineStart) continue

            val rawOffset = hitLayout.getOffsetForHorizontal(line, layoutX)
                .coerceIn(lineStart, lineEnd)

            // Reject taps landing on or immediately trailing a FootnotePillSpan / footnote range
            if (isFootnoteOffset(rawOffset, slice.footnotes, hitLayout)) return null
            if (rawOffset > lineStart &&
                isFootnoteOffset(rawOffset - 1, slice.footnotes, hitLayout) &&
                (rawOffset >= lineEnd || !isWordChar(sourceText[rawOffset]))
            ) {
                return null
            }

            val charIdx = resolveWordCharIndex(
                sourceText = sourceText,
                line = line,
                lineStart = lineStart,
                lineEnd = lineEnd,
                rawOffset = rawOffset,
                layoutX = layoutX,
                hitLayout = hitLayout,
            ) ?: return null

            if (isFootnoteOffset(charIdx, slice.footnotes, hitLayout)) return null

            val wordRange = extractWordRange(sourceText, charIdx) ?: return null
            for (idx in wordRange.first until wordRange.second) {
                if (isFootnoteOffset(idx, slice.footnotes, hitLayout)) return null
            }

            val tappedWord = sourceText.substring(wordRange.first, wordRange.second)
            if (tappedWord.none { it.isLetter() }) return null

            val (phraseStart, phraseEnd) = expandCapitalizedPhrase(
                sourceText = sourceText,
                wordStart = wordRange.first,
                wordEnd = wordRange.second,
                footnotes = slice.footnotes,
                hitLayout = hitLayout,
            )
            val expandedPhrase = sourceText.substring(phraseStart, phraseEnd)
            val globalOffset = parsedDoc.globalCharOffset(
                blockIndex = slice.blockIndex,
                localCharOffset = minOf(wordRange.first, phraseStart),
            )
            return PageWordHit(
                tappedWord = tappedWord,
                expandedPhrase = expandedPhrase,
                blockIndex = slice.blockIndex,
                localWordStart = wordRange.first,
                localWordEnd = wordRange.second,
                globalCharOffset = globalOffset,
            )
        }
        return null
    }

    private fun resolveWordCharIndex(
        sourceText: String,
        line: Int,
        lineStart: Int,
        lineEnd: Int,
        rawOffset: Int,
        layoutX: Float,
        hitLayout: WordHitLayout,
    ): Int? {
        if (rawOffset in lineStart until lineEnd && isWordChar(sourceText[rawOffset])) {
            return rawOffset
        }
        val prev = rawOffset - 1
        if (prev in lineStart until lineEnd && isWordChar(sourceText[prev])) {
            val edgeX = if (rawOffset < hitLayout.textLength && rawOffset < lineEnd) {
                hitLayout.getPrimaryHorizontal(rawOffset)
            } else {
                hitLayout.getLineRight(line)
            }
            if (!edgeX.isFinite() || layoutX <= edgeX + 1.5f) {
                return prev
            }
        }
        return null
    }

    private fun isFootnoteOffset(
        offset: Int,
        footnotes: List<InlineFootnoteSpan>,
        hitLayout: WordHitLayout,
    ): Boolean {
        if (footnotes.any { offset >= it.start && offset < it.end }) return true
        return hitLayout.isInsideFootnotePillSpan(offset)
    }

    private fun extractWordRange(text: String, centerIdx: Int): Pair<Int, Int>? {
        if (centerIdx !in text.indices || !isWordChar(text[centerIdx])) return null
        var start = centerIdx
        while (start > 0 && isWordInteriorChar(text, start - 1)) {
            start--
        }
        var end = centerIdx + 1
        while (end < text.length && isWordInteriorChar(text, end)) {
            end++
        }
        while (start < end && !isWordChar(text[start])) start++
        while (end > start && !isWordChar(text[end - 1])) end--
        if (end <= start) return null
        return start to end
    }

    private fun expandCapitalizedPhrase(
        sourceText: String,
        wordStart: Int,
        wordEnd: Int,
        footnotes: List<InlineFootnoteSpan>,
        hitLayout: WordHitLayout,
    ): Pair<Int, Int> {
        val centerWord = sourceText.substring(wordStart, wordEnd)
        if (!startsWithUppercase(centerWord)) {
            return wordStart to wordEnd
        }

        data class TokenSpan(val start: Int, val end: Int, val text: String)

        val words = ArrayDeque<TokenSpan>()
        words.addLast(TokenSpan(wordStart, wordEnd, centerWord))

        // Try expanding left (across single horizontal space, no punctuation or sentence-initial stopword)
        var cursorStart = wordStart
        while (words.size < MAX_PHRASE_WORDS) {
            val leftToken = findAdjacentWordLeft(sourceText, cursorStart) ?: break
            if (overlapsFootnote(leftToken.first, leftToken.second, footnotes, hitLayout)) break
            val tokenText = sourceText.substring(leftToken.first, leftToken.second)
            if (startsWithUppercase(tokenText)) {
                if (isSentenceStart(sourceText, leftToken.first) &&
                    tokenText.lowercase(Locale.US) in SENTENCE_INITIAL_STOPWORDS
                ) {
                    break
                }
                words.addFirst(TokenSpan(leftToken.first, leftToken.second, tokenText))
                cursorStart = leftToken.first
            } else if (tokenText.lowercase(Locale.US) in PROPER_NOUN_CONNECTORS &&
                words.size + 2 <= MAX_PHRASE_WORDS
            ) {
                val furtherLeft = findAdjacentWordLeft(sourceText, leftToken.first) ?: break
                if (overlapsFootnote(furtherLeft.first, furtherLeft.second, footnotes, hitLayout)) break
                val furtherText = sourceText.substring(furtherLeft.first, furtherLeft.second)
                if (!startsWithUppercase(furtherText)) break
                if (isSentenceStart(sourceText, furtherLeft.first) &&
                    furtherText.lowercase(Locale.US) in SENTENCE_INITIAL_STOPWORDS
                ) {
                    break
                }
                words.addFirst(TokenSpan(leftToken.first, leftToken.second, tokenText))
                words.addFirst(TokenSpan(furtherLeft.first, furtherLeft.second, furtherText))
                cursorStart = furtherLeft.first
            } else {
                break
            }
        }

        // Try expanding right (across single horizontal space, up to MAX_PHRASE_WORDS)
        var cursorEnd = wordEnd
        while (words.size < MAX_PHRASE_WORDS) {
            val rightToken = findAdjacentWordRight(sourceText, cursorEnd) ?: break
            if (overlapsFootnote(rightToken.first, rightToken.second, footnotes, hitLayout)) break
            val tokenText = sourceText.substring(rightToken.first, rightToken.second)
            if (startsWithUppercase(tokenText)) {
                words.addLast(TokenSpan(rightToken.first, rightToken.second, tokenText))
                cursorEnd = rightToken.second
            } else if (tokenText.lowercase(Locale.US) in PROPER_NOUN_CONNECTORS &&
                words.size + 2 <= MAX_PHRASE_WORDS
            ) {
                val furtherRight = findAdjacentWordRight(sourceText, rightToken.second) ?: break
                if (overlapsFootnote(furtherRight.first, furtherRight.second, footnotes, hitLayout)) break
                val furtherText = sourceText.substring(furtherRight.first, furtherRight.second)
                if (!startsWithUppercase(furtherText)) break
                words.addLast(TokenSpan(rightToken.first, rightToken.second, tokenText))
                words.addLast(TokenSpan(furtherRight.first, furtherRight.second, furtherText))
                cursorEnd = furtherRight.second
            } else {
                break
            }
        }

        return words.first().start to words.last().end
    }

    private fun findAdjacentWordLeft(text: String, beforeIdx: Int): Pair<Int, Int>? {
        var i = beforeIdx - 1
        if (i < 0 || text[i] != ' ') return null
        while (i >= 0 && text[i] == ' ') i--
        if (i < 0 || !isWordChar(text[i])) return null
        return extractWordRange(text, i)
    }

    private fun findAdjacentWordRight(text: String, afterIdx: Int): Pair<Int, Int>? {
        var i = afterIdx
        if (i >= text.length || text[i] != ' ') return null
        while (i < text.length && text[i] == ' ') i++
        if (i >= text.length || !isWordChar(text[i])) return null
        return extractWordRange(text, i)
    }

    private fun isSentenceStart(text: String, wordStart: Int): Boolean {
        var i = wordStart - 1
        while (i >= 0 && (text[i] == ' ' || text[i] == '\t' || text[i] == '"' || text[i] == '\u201C' || text[i] == '(')) {
            i--
        }
        if (i < 0) return true
        val ch = text[i]
        return ch == '.' || ch == '!' || ch == '?' || ch == '\n' || ch == '\u2014'
    }

    private fun overlapsFootnote(
        start: Int,
        end: Int,
        footnotes: List<InlineFootnoteSpan>,
        hitLayout: WordHitLayout,
    ): Boolean {
        for (idx in start until end) {
            if (isFootnoteOffset(idx, footnotes, hitLayout)) return true
        }
        return false
    }

    private fun startsWithUppercase(word: String): Boolean =
        word.firstOrNull()?.isUpperCase() == true

    private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit()

    private fun isWordInteriorChar(text: String, idx: Int): Boolean {
        val ch = text[idx]
        if (ch.isLetterOrDigit()) return true
        if (ch == '-' || ch == '\'' || ch == '\u2019') {
            val prevOk = idx > 0 && text[idx - 1].isLetterOrDigit()
            val nextOk = idx + 1 < text.length && text[idx + 1].isLetterOrDigit()
            return prevOk && nextOk
        }
        return false
    }

    private fun originalBlockText(block: DocBlock?): String = when (block) {
        is DocBlock.Heading -> block.text.plainText
        is DocBlock.Paragraph -> block.text.plainText
        is DocBlock.Blockquote -> block.text.plainText
        is DocBlock.ListItem -> block.text.plainText
        is DocBlock.CodeBlock -> block.code
        is DocBlock.ArticleMeta -> block.text.plainText
        else -> ""
    }
}
