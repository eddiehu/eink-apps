package com.epod.reader.engine

import com.epod.reader.backends.common.HtmlEntities

internal sealed interface MarkupToken {
    data class Text(val text: String) : MarkupToken
    data class CData(val content: String) : MarkupToken
    data class Tag(
        val rawName: String,
        val localName: String,
        val isClosing: Boolean,
        val isSelfClosing: Boolean,
        val attrs: Map<String, String>,
    ) : MarkupToken
}

internal object MarkupTokenizer {

    val XML_VOID_TAGS: Set<String> = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "param", "source", "track", "wbr",
    )

    val HTML_VOID_TAGS: Set<String> = XML_VOID_TAGS + "meta"

    val HTML_RAW_TEXT_TAGS: Set<String> = setOf("script", "style")

    inline fun tokenize(
        input: String,
        rawTextTags: Set<String> = emptySet(),
        voidTags: Set<String> = HTML_VOID_TAGS,
        allowDotInTagName: Boolean = false,
        decodeEntities: Boolean = false,
        emitStrayLtAsText: Boolean = true,
        onToken: (MarkupToken) -> Unit,
    ) {
        val len = input.length
        var i = 0
        var activeRawTextTag: String? = null

        while (i < len) {
            if (activeRawTextTag != null) {
                val closePattern = "</$activeRawTextTag"
                var searchFrom = i
                var closeIdx = -1
                while (true) {
                    val candidate = input.indexOf(closePattern, startIndex = searchFrom, ignoreCase = true)
                    if (candidate < 0) break
                    val afterIdx = candidate + closePattern.length
                    if (afterIdx == len || isRawTextCloseBoundary(input[afterIdx])) {
                        closeIdx = candidate
                        break
                    }
                    searchFrom = afterIdx
                }
                if (closeIdx < 0) {
                    val tail = input.substring(i)
                    val outTail = if (decodeEntities) HtmlEntities.decode(tail) else tail
                    if (outTail.isNotEmpty()) onToken(MarkupToken.Text(outTail))
                    return
                }
                if (closeIdx > i) {
                    val rawChunk = input.substring(i, closeIdx)
                    val outChunk = if (decodeEntities) HtmlEntities.decode(rawChunk) else rawChunk
                    if (outChunk.isNotEmpty()) onToken(MarkupToken.Text(outChunk))
                }
                val endBracket = input.indexOf('>', startIndex = closeIdx + closePattern.length)
                val closedTag = activeRawTextTag
                activeRawTextTag = null
                if (endBracket < 0) return
                onToken(
                    MarkupToken.Tag(
                        rawName = closedTag,
                        localName = closedTag,
                        isClosing = true,
                        isSelfClosing = false,
                        attrs = emptyMap(),
                    ),
                )
                i = endBracket + 1
                continue
            }

            val lt = input.indexOf('<', startIndex = i)
            if (lt < 0) {
                val rawTail = input.substring(i)
                val outTail = if (decodeEntities) HtmlEntities.decode(rawTail) else rawTail
                if (outTail.isNotEmpty()) {
                    onToken(MarkupToken.Text(outTail))
                }
                break
            }
            if (lt > i) {
                val rawChunk = input.substring(i, lt)
                val outChunk = if (decodeEntities) HtmlEntities.decode(rawChunk) else rawChunk
                if (outChunk.isNotEmpty()) {
                    onToken(MarkupToken.Text(outChunk))
                }
            }

            if (lt + 1 >= len) {
                if (emitStrayLtAsText) {
                    onToken(MarkupToken.Text("<"))
                }
                break
            }

            // Comments <!-- ... -->
            if (input.startsWith("<!--", startIndex = lt)) {
                val endComment = input.indexOf("-->", startIndex = lt + 4)
                i = if (endComment >= 0) endComment + 3 else len
                continue
            }

            // CDATA <![CDATA[ ... ]]>
            if (input.startsWith("<![CDATA[", startIndex = lt, ignoreCase = true)) {
                val endCdata = input.indexOf("]]>", startIndex = lt + 9)
                val cdata = if (endCdata >= 0) input.substring(lt + 9, endCdata) else input.substring(lt + 9)
                onToken(MarkupToken.CData(cdata))
                i = if (endCdata >= 0) endCdata + 3 else len
                continue
            }

            // Processing instruction <?...?> or <!DOCTYPE ...>
            val nextCh = input[lt + 1]
            if (nextCh == '?' || nextCh == '!') {
                val gt = input.indexOf('>', startIndex = lt + 2)
                i = if (gt >= 0) gt + 1 else len
                continue
            }

            val isClosing = (nextCh == '/')
            var cursor = if (isClosing) lt + 2 else lt + 1
            while (cursor < len && input[cursor].isWhitespace()) cursor++

            val nameStart = cursor
            while (cursor < len && isTagNameChar(input[cursor], allowDotInTagName)) cursor++
            if (cursor == nameStart) {
                if (emitStrayLtAsText) {
                    onToken(MarkupToken.Text("<"))
                }
                i = lt + 1
                continue
            }

            val rawName = input.substring(nameStart, cursor).lowercase()
            val localName = rawName.substringAfterLast(':')

            var isSelfClosing = false
            val attrs = LinkedHashMap<String, String>()

            while (cursor < len) {
                while (cursor < len && input[cursor].isWhitespace()) cursor++
                if (cursor >= len) break
                val ch = input[cursor]
                if (ch == '>') {
                    cursor++
                    break
                }
                if (ch == '/' && cursor + 1 < len && input[cursor + 1] == '>') {
                    isSelfClosing = true
                    cursor += 2
                    break
                }

                val attrStart = cursor
                while (cursor < len && !input[cursor].isWhitespace() && input[cursor] != '=' && input[cursor] != '>' &&
                    !(input[cursor] == '/' && cursor + 1 < len && input[cursor + 1] == '>')
                ) {
                    cursor++
                }
                if (cursor == attrStart) {
                    cursor++
                    continue
                }
                val attrName = input.substring(attrStart, cursor).lowercase()
                while (cursor < len && input[cursor].isWhitespace()) cursor++

                var attrVal = ""
                if (cursor < len && input[cursor] == '=') {
                    cursor++
                    while (cursor < len && input[cursor].isWhitespace()) cursor++
                    if (cursor < len) {
                        val q = input[cursor]
                        if (q == '"' || q == '\'') {
                            cursor++
                            val valStart = cursor
                            val closeQ = input.indexOf(q, startIndex = cursor)
                            val rawVal = if (closeQ >= 0) {
                                cursor = closeQ + 1
                                input.substring(valStart, closeQ)
                            } else {
                                cursor = len
                                input.substring(valStart)
                            }
                            attrVal = if (decodeEntities) HtmlEntities.decode(rawVal) else rawVal
                        } else {
                            val valStart = cursor
                            while (cursor < len && !input[cursor].isWhitespace() && input[cursor] != '>') {
                                cursor++
                            }
                            val rawVal = input.substring(valStart, cursor)
                            attrVal = if (decodeEntities) HtmlEntities.decode(rawVal) else rawVal
                        }
                    }
                }
                if (!isClosing && attrName.isNotEmpty()) {
                    attrs[attrName] = attrVal
                }
            }

            val effectiveSelfClosing = isSelfClosing || localName in voidTags
            onToken(
                MarkupToken.Tag(
                    rawName = rawName,
                    localName = localName,
                    isClosing = isClosing,
                    isSelfClosing = effectiveSelfClosing,
                    attrs = if (attrs.isEmpty()) emptyMap() else attrs,
                ),
            )
            if (!isClosing && !effectiveSelfClosing && rawTextTags.isNotEmpty() && localName in rawTextTags) {
                activeRawTextTag = localName
            }
            i = cursor
        }
    }

    fun isTagNameChar(ch: Char, allowDot: Boolean): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
            ch == '-' || ch == '_' || ch == ':' || (allowDot && ch == '.')

    fun isRawTextCloseBoundary(ch: Char): Boolean =
        ch == '>' || ch == '/' || ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000C'
}
