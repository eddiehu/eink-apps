package com.epod.reader.engine.epub

import java.util.Locale
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.CssLength
import com.epod.reader.engine.model.CssLengthUnit
import com.epod.reader.engine.model.CssTextTransform

/**
 * Resolved CSS typographic properties for an element after specificity and `!important` cascading.
 */
data class CssComputedDeclaration(
    val fontSizeScale: Float? = null,
    val fontWeight: CssFontWeight? = null,
    val fontStyle: CssFontStyle? = null,
    val textUnderline: Boolean? = null,
    val textStrikethrough: Boolean? = null,
    val textTransform: CssTextTransform? = null,
    val smallCaps: Boolean? = null,
    val textAlign: BlockTextAlign? = null,
    val marginTopEm: Float? = null,
    val marginBottomEm: Float? = null,
    val marginLeftEm: Float? = null,
    val marginRightEm: Float? = null,
    val textIndentEm: Float? = null,
    val width: CssLength? = null,
    val maxWidth: CssLength? = null,
    val height: CssLength? = null,
    val maxHeight: CssLength? = null,
    val widthExplicitAuto: Boolean = false,
    val heightExplicitAuto: Boolean = false,
)

internal sealed interface CssLengthSpec {
    data object Auto : CssLengthSpec
    data class Fixed(val length: CssLength) : CssLengthSpec
}

internal data class CssParsedSelector(
    val tag: String?,
    val prevSiblingTag: String?,
    val id: String?,
    val classes: List<String>,
    val specificity: Int,
) {
    fun matches(
        elemTag: String,
        elemClasses: Set<String>,
        elemId: String?,
        elemPrevSiblingTag: String?,
    ): Boolean {
        if (prevSiblingTag != null && prevSiblingTag != elemPrevSiblingTag) return false
        if (tag != null && tag != elemTag) return false
        if (id != null && id != elemId) return false
        for (cls in classes) {
            if (cls !in elemClasses) return false
        }
        return true
    }
}

internal data class CssDeclarationSet(
    val fontSizeScale: Float? = null,
    val fontSizeImportant: Boolean = false,
    val fontWeight: CssFontWeight? = null,
    val fontWeightImportant: Boolean = false,
    val fontStyle: CssFontStyle? = null,
    val fontStyleImportant: Boolean = false,
    val textUnderline: Boolean? = null,
    val textStrikethrough: Boolean? = null,
    val textDecorationImportant: Boolean = false,
    val textTransform: CssTextTransform? = null,
    val textTransformImportant: Boolean = false,
    val smallCaps: Boolean? = null,
    val smallCapsImportant: Boolean = false,
    val textAlign: BlockTextAlign? = null,
    val textAlignImportant: Boolean = false,
    val marginTopEm: Float? = null,
    val marginTopImportant: Boolean = false,
    val marginBottomEm: Float? = null,
    val marginBottomImportant: Boolean = false,
    val marginLeftEm: Float? = null,
    val marginLeftImportant: Boolean = false,
    val marginRightEm: Float? = null,
    val marginRightImportant: Boolean = false,
    val textIndentEm: Float? = null,
    val textIndentImportant: Boolean = false,
    val paddingTopEm: Float? = null,
    val paddingTopImportant: Boolean = false,
    val paddingBottomEm: Float? = null,
    val paddingBottomImportant: Boolean = false,
    val paddingLeftEm: Float? = null,
    val paddingLeftImportant: Boolean = false,
    val paddingRightEm: Float? = null,
    val paddingRightImportant: Boolean = false,
    val width: CssLengthSpec? = null,
    val widthImportant: Boolean = false,
    val maxWidth: CssLengthSpec? = null,
    val maxWidthImportant: Boolean = false,
    val height: CssLengthSpec? = null,
    val heightImportant: Boolean = false,
    val maxHeight: CssLengthSpec? = null,
    val maxHeightImportant: Boolean = false,
) {
    fun isEmpty(): Boolean =
        fontSizeScale == null &&
            fontWeight == null &&
            fontStyle == null &&
            textUnderline == null &&
            textStrikethrough == null &&
            textTransform == null &&
            smallCaps == null &&
            textAlign == null &&
            marginTopEm == null &&
            marginBottomEm == null &&
            marginLeftEm == null &&
            marginRightEm == null &&
            textIndentEm == null &&
            paddingTopEm == null &&
            paddingBottomEm == null &&
            paddingLeftEm == null &&
            paddingRightEm == null &&
            width == null &&
            maxWidth == null &&
            height == null &&
            maxHeight == null
}

internal data class CssRule(
    val selector: CssParsedSelector,
    val declarations: CssDeclarationSet,
    val orderIndex: Int,
)

/**
 * Immutable, indexed EPUB stylesheet supporting safe typographic subset cascading.
 */
class EpubCssStylesheet internal constructor(
    internal val rules: List<CssRule>,
) {
    private val byTag: Map<String, List<CssRule>>
    private val byAdjacentTag: Map<String, List<CssRule>>
    private val byClass: Map<String, List<CssRule>>
    private val byId: Map<String, List<CssRule>>

    init {
        val tagMap = HashMap<String, ArrayList<CssRule>>()
        val adjMap = HashMap<String, ArrayList<CssRule>>()
        val clsMap = HashMap<String, ArrayList<CssRule>>()
        val idMap = HashMap<String, ArrayList<CssRule>>()
        for (rule in rules) {
            val sel = rule.selector
            when {
                sel.id != null -> idMap.getOrPut(sel.id) { ArrayList(2) }.add(rule)
                sel.classes.isNotEmpty() -> clsMap.getOrPut(sel.classes[0]) { ArrayList(4) }.add(rule)
                sel.prevSiblingTag != null && sel.tag != null ->
                    adjMap.getOrPut(sel.tag) { ArrayList(2) }.add(rule)
                sel.tag != null -> tagMap.getOrPut(sel.tag) { ArrayList(4) }.add(rule)
            }
        }
        byTag = tagMap
        byAdjacentTag = adjMap
        byClass = clsMap
        byId = idMap
    }

    val ruleCount: Int
        get() = rules.size

    fun resolve(
        tag: String,
        classes: Set<String>,
        id: String? = null,
        inlineStyle: String? = null,
        prevSiblingTag: String? = null,
    ): CssComputedDeclaration {
        if (rules.isEmpty() && inlineStyle.isNullOrBlank()) {
            return EMPTY_DECLARATION
        }
        val candidates = if (rules.isEmpty()) {
            emptyList()
        } else {
            val normTag = tag.lowercase(Locale.US)
            val normId = id?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.US)
            val normPrevTag = prevSiblingTag?.lowercase(Locale.US)

            ArrayList<CssRule>(8).also { list ->
                byTag[normTag]?.forEach { rule ->
                    if (rule.selector.matches(normTag, classes, normId, normPrevTag)) {
                        list.add(rule)
                    }
                }
                if (normPrevTag != null) {
                    byAdjacentTag[normTag]?.forEach { rule ->
                        if (rule.selector.matches(normTag, classes, normId, normPrevTag)) {
                            list.add(rule)
                        }
                    }
                }
                for (cls in classes) {
                    byClass[cls]?.forEach { rule ->
                        if (rule.selector.matches(normTag, classes, normId, normPrevTag)) {
                            list.add(rule)
                        }
                    }
                }
                if (normId != null) {
                    byId[normId]?.forEach { rule ->
                        if (rule.selector.matches(normTag, classes, normId, normPrevTag)) {
                            list.add(rule)
                        }
                    }
                }
            }
        }

        val inlineDecls = if (!inlineStyle.isNullOrBlank()) {
            EpubCssParser.parseDeclarations(inlineStyle)
        } else {
            null
        }
        if (candidates.isEmpty() && (inlineDecls == null || inlineDecls.isEmpty())) {
            return EMPTY_DECLARATION
        }

        val uniqueSorted = if (candidates.size > 1) {
            val seenOrder = HashSet<Int>(candidates.size * 2)
            candidates
                .filter { seenOrder.add(it.orderIndex) }
                .sortedWith(compareBy<CssRule> { it.selector.specificity }.thenBy { it.orderIndex })
        } else {
            candidates
        }

        val acc = CssAccumulator()
        for (rule in uniqueSorted) {
            acc.apply(rule.declarations, importantPass = false)
        }
        if (inlineDecls != null && !inlineDecls.isEmpty()) {
            acc.apply(inlineDecls, importantPass = false)
        }
        for (rule in uniqueSorted) {
            acc.apply(rule.declarations, importantPass = true)
        }
        if (inlineDecls != null && !inlineDecls.isEmpty()) {
            acc.apply(inlineDecls, importantPass = true)
        }
        return acc.toComputed()
    }

    private class CssAccumulator {
        var fontSizeScale: Float? = null
        var fontWeight: CssFontWeight? = null
        var fontStyle: CssFontStyle? = null
        var textUnderline: Boolean? = null
        var textStrikethrough: Boolean? = null
        var textTransform: CssTextTransform? = null
        var smallCaps: Boolean? = null
        var textAlign: BlockTextAlign? = null
        var marginTopEm: Float? = null
        var marginBottomEm: Float? = null
        var marginLeftEm: Float? = null
        var marginRightEm: Float? = null
        var paddingTopEm: Float? = null
        var paddingBottomEm: Float? = null
        var paddingLeftEm: Float? = null
        var paddingRightEm: Float? = null
        var textIndentEm: Float? = null
        var width: CssLengthSpec? = null
        var maxWidth: CssLengthSpec? = null
        var height: CssLengthSpec? = null
        var maxHeight: CssLengthSpec? = null

        fun apply(decls: CssDeclarationSet, importantPass: Boolean) {
            if (decls.fontSizeScale != null && decls.fontSizeImportant == importantPass) {
                fontSizeScale = decls.fontSizeScale
            }
            if (decls.fontWeight != null && decls.fontWeightImportant == importantPass) {
                fontWeight = decls.fontWeight
            }
            if (decls.fontStyle != null && decls.fontStyleImportant == importantPass) {
                fontStyle = decls.fontStyle
            }
            if ((decls.textUnderline != null || decls.textStrikethrough != null) &&
                decls.textDecorationImportant == importantPass
            ) {
                if (decls.textUnderline != null) textUnderline = decls.textUnderline
                if (decls.textStrikethrough != null) textStrikethrough = decls.textStrikethrough
            }
            if (decls.textTransform != null && decls.textTransformImportant == importantPass) {
                textTransform = decls.textTransform
            }
            if (decls.smallCaps != null && decls.smallCapsImportant == importantPass) {
                smallCaps = decls.smallCaps
            }
            if (decls.textAlign != null && decls.textAlignImportant == importantPass) {
                textAlign = decls.textAlign
            }
            if (decls.marginTopEm != null && decls.marginTopImportant == importantPass) {
                marginTopEm = decls.marginTopEm
            }
            if (decls.marginBottomEm != null && decls.marginBottomImportant == importantPass) {
                marginBottomEm = decls.marginBottomEm
            }
            if (decls.marginLeftEm != null && decls.marginLeftImportant == importantPass) {
                marginLeftEm = decls.marginLeftEm
            }
            if (decls.marginRightEm != null && decls.marginRightImportant == importantPass) {
                marginRightEm = decls.marginRightEm
            }
            if (decls.paddingTopEm != null && decls.paddingTopImportant == importantPass) {
                paddingTopEm = decls.paddingTopEm
            }
            if (decls.paddingBottomEm != null && decls.paddingBottomImportant == importantPass) {
                paddingBottomEm = decls.paddingBottomEm
            }
            if (decls.paddingLeftEm != null && decls.paddingLeftImportant == importantPass) {
                paddingLeftEm = decls.paddingLeftEm
            }
            if (decls.paddingRightEm != null && decls.paddingRightImportant == importantPass) {
                paddingRightEm = decls.paddingRightEm
            }
            if (decls.textIndentEm != null && decls.textIndentImportant == importantPass) {
                textIndentEm = decls.textIndentEm
            }
            if (decls.width != null && decls.widthImportant == importantPass) {
                width = decls.width
            }
            if (decls.maxWidth != null && decls.maxWidthImportant == importantPass) {
                maxWidth = decls.maxWidth
            }
            if (decls.height != null && decls.heightImportant == importantPass) {
                height = decls.height
            }
            if (decls.maxHeight != null && decls.maxHeightImportant == importantPass) {
                maxHeight = decls.maxHeight
            }
        }

        fun toComputed(): CssComputedDeclaration {
            val effTop = combineSpaces(marginTopEm, paddingTopEm, EpubCssParser.MAX_VERTICAL_MARGIN_EM)
            val effBottom = combineSpaces(marginBottomEm, paddingBottomEm, EpubCssParser.MAX_VERTICAL_MARGIN_EM)
            val effLeft = combineSpaces(marginLeftEm, paddingLeftEm, EpubCssParser.MAX_HORIZONTAL_INDENT_EM)
            val effRight = combineSpaces(marginRightEm, paddingRightEm, EpubCssParser.MAX_HORIZONTAL_INDENT_EM)
            return CssComputedDeclaration(
                fontSizeScale = fontSizeScale,
                fontWeight = fontWeight,
                fontStyle = fontStyle,
                textUnderline = textUnderline,
                textStrikethrough = textStrikethrough,
                textTransform = textTransform,
                smallCaps = smallCaps,
                textAlign = textAlign,
                marginTopEm = effTop,
                marginBottomEm = effBottom,
                marginLeftEm = effLeft,
                marginRightEm = effRight,
                textIndentEm = textIndentEm,
                width = (width as? CssLengthSpec.Fixed)?.length,
                maxWidth = (maxWidth as? CssLengthSpec.Fixed)?.length,
                height = (height as? CssLengthSpec.Fixed)?.length,
                maxHeight = (maxHeight as? CssLengthSpec.Fixed)?.length,
                widthExplicitAuto = width === CssLengthSpec.Auto,
                heightExplicitAuto = height === CssLengthSpec.Auto,
            )
        }

        private fun combineSpaces(a: Float?, b: Float?, maxEm: Float): Float? {
            if (a == null && b == null) return null
            return ((a ?: 0f) + (b ?: 0f)).coerceIn(0f, maxEm)
        }
    }

    companion object {
        val EMPTY = EpubCssStylesheet(emptyList())
        private val EMPTY_DECLARATION = CssComputedDeclaration()

        fun merge(sheets: List<EpubCssStylesheet>): EpubCssStylesheet {
            if (sheets.isEmpty()) return EMPTY
            val nonEmpty = sheets.filter { it.rules.isNotEmpty() }
            if (nonEmpty.isEmpty()) return EMPTY
            if (nonEmpty.size == 1) return nonEmpty[0]

            val combined = ArrayList<CssRule>(nonEmpty.sumOf { it.rules.size }.coerceAtMost(EpubCssParser.MAX_RULES_PER_STYLESHEET))
            var nextOrder = 0
            for (sheet in nonEmpty) {
                for (rule in sheet.rules) {
                    if (combined.size >= EpubCssParser.MAX_RULES_PER_STYLESHEET) {
                        return EpubCssStylesheet(combined)
                    }
                    combined.add(rule.copy(orderIndex = nextOrder++))
                }
            }
            return EpubCssStylesheet(combined)
        }
    }
}

/**
 * Bounded, E-Ink-safe EPUB CSS subset parser. Parses relative typographic properties while
 * ignoring colors, fonts, positioning, pseudo-selectors, and unsafe or unbounded CSS constructs.
 */
object EpubCssParser {

    const val MAX_SINGLE_CSS_BYTES = 512 * 1024
    const val MAX_TOTAL_CSS_BYTES = 2 * 1024 * 1024
    const val MAX_RULES_PER_STYLESHEET = 8_192
    const val MAX_INLINE_STYLE_CHARS = 4_096

    const val MIN_TEXT_SIZE_SCALE = 0.70f
    const val MAX_TEXT_SIZE_SCALE = 1.65f
    const val MAX_VERTICAL_MARGIN_EM = 2.5f
    const val MAX_HORIZONTAL_INDENT_EM = 3.0f
    const val MAX_HANGING_INDENT_EM = 2.5f

    private const val MAX_MEDIA_DEPTH = 4

    fun parse(cssText: String): EpubCssStylesheet {
        if (cssText.isBlank()) return EpubCssStylesheet.EMPTY
        val bounded = if (cssText.length > MAX_SINGLE_CSS_BYTES) {
            cssText.substring(0, MAX_SINGLE_CSS_BYTES)
        } else {
            cssText
        }
        val stripped = stripCssComments(bounded)
        val rules = ArrayList<CssRule>()
        parseBlockStatements(
            css = stripped,
            start = 0,
            end = stripped.length,
            depth = 0,
            outRules = rules,
        )
        return if (rules.isEmpty()) EpubCssStylesheet.EMPTY else EpubCssStylesheet(rules)
    }

    internal fun stripCssComments(css: String): String {
        if (!css.contains("/*")) return css
        val len = css.length
        val out = StringBuilder(len)
        var i = 0
        var activeQuote = '\u0000'
        while (i < len) {
            val ch = css[i]
            if (activeQuote != '\u0000') {
                out.append(ch)
                if (ch == '\\' && i + 1 < len) {
                    out.append(css[i + 1])
                    i += 2
                    continue
                }
                if (ch == activeQuote) {
                    activeQuote = '\u0000'
                }
                i++
                continue
            }
            if (ch == '"' || ch == '\'') {
                activeQuote = ch
                out.append(ch)
                i++
                continue
            }
            if (ch == '/' && i + 1 < len && css[i + 1] == '*') {
                val closeIdx = css.indexOf("*/", startIndex = i + 2)
                if (closeIdx < 0) {
                    break
                }
                out.append(' ')
                i = closeIdx + 2
                continue
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun parseBlockStatements(
        css: String,
        start: Int,
        end: Int,
        depth: Int,
        outRules: ArrayList<CssRule>,
    ) {
        if (depth > MAX_MEDIA_DEPTH || outRules.size >= MAX_RULES_PER_STYLESHEET) return
        var cursor = start
        while (cursor < end && outRules.size < MAX_RULES_PER_STYLESHEET) {
            while (cursor < end && css[cursor].isWhitespace()) cursor++
            if (cursor >= end) break

            if (css[cursor] == '@') {
                cursor = handleAtRule(css, cursor, end, depth, outRules)
                continue
            }

            val braceIdx = findNextUnquotedTopLevelChar(css, cursor, end, '{', ';')
            if (braceIdx < 0) break
            if (css[braceIdx] == ';') {
                cursor = braceIdx + 1
                continue
            }

            val rawPrelude = css.substring(cursor, braceIdx).trim()
            val closeBrace = findMatchingBrace(css, braceIdx, end)
            if (closeBrace < 0) break
            val body = css.substring(braceIdx + 1, closeBrace)
            cursor = closeBrace + 1

            if (rawPrelude.isEmpty() || body.isBlank()) continue
            val selectors = parseSelectorList(rawPrelude)
            if (selectors.isEmpty()) continue
            val decls = parseDeclarations(body)
            if (decls.isEmpty()) continue

            for (selector in selectors) {
                if (outRules.size >= MAX_RULES_PER_STYLESHEET) break
                outRules.add(
                    CssRule(
                        selector = selector,
                        declarations = decls,
                        orderIndex = outRules.size,
                    ),
                )
            }
        }
    }

    private fun handleAtRule(
        css: String,
        atStart: Int,
        end: Int,
        depth: Int,
        outRules: ArrayList<CssRule>,
    ): Int {
        val delim = findNextUnquotedTopLevelChar(css, atStart + 1, end, '{', ';')
        if (delim < 0) return end
        if (css[delim] == ';') {
            return delim + 1
        }
        val prelude = css.substring(atStart + 1, delim).trim().lowercase(Locale.US)
        val closeBrace = findMatchingBrace(css, delim, end)
        if (closeBrace < 0) return end

        val isMediaRule = prelude == "media" ||
            prelude.startsWith("media ") ||
            prelude.startsWith("media\t") ||
            prelude.startsWith("media(")
        if (isMediaRule && shouldDescendMediaRule(prelude)) {
            parseBlockStatements(
                css = css,
                start = delim + 1,
                end = closeBrace,
                depth = depth + 1,
                outRules = outRules,
            )
        }
        return closeBrace + 1
    }

    private fun shouldDescendMediaRule(lowerPrelude: String): Boolean {
        val tokens = lowerPrelude.split(' ', '\t', '\r', '\n', ',', '(', ')', ':')
            .filter { it.isNotEmpty() }
        if ("print" in tokens || "speech" in tokens || "aural" in tokens) {
            return false
        }
        return true
    }

    private fun findNextUnquotedTopLevelChar(
        text: String,
        start: Int,
        end: Int,
        target1: Char,
        target2: Char,
    ): Int {
        var i = start
        var quote = '\u0000'
        while (i < end) {
            val ch = text[i]
            if (quote != '\u0000') {
                if (ch == '\\' && i + 1 < end) {
                    i += 2
                    continue
                }
                if (ch == quote) quote = '\u0000'
            } else {
                if (ch == '"' || ch == '\'') {
                    quote = ch
                } else if (ch == target1 || ch == target2) {
                    return i
                }
            }
            i++
        }
        return -1
    }

    private fun findMatchingBrace(text: String, openBraceIdx: Int, end: Int): Int {
        var depth = 0
        var i = openBraceIdx
        var quote = '\u0000'
        while (i < end) {
            val ch = text[i]
            if (quote != '\u0000') {
                if (ch == '\\' && i + 1 < end) {
                    i += 2
                    continue
                }
                if (ch == quote) quote = '\u0000'
            } else {
                when (ch) {
                    '"', '\'' -> quote = ch
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    internal fun parseSelectorList(rawPrelude: String): List<CssParsedSelector> {
        if (rawPrelude.isBlank()) return emptyList()
        val parts = rawPrelude.split(',')
        val parsed = ArrayList<CssParsedSelector>(parts.size)
        for (rawPart in parts) {
            parseSingleSelector(rawPart)?.let(parsed::add)
        }
        return parsed
    }

    private fun parseSingleSelector(rawSelector: String): CssParsedSelector? {
        val trimmed = rawSelector.trim()
        if (trimmed.isEmpty()) return null
        // Reject pseudo-classes/elements, attribute selectors, universal selector, child/general combinators
        for (ch in trimmed) {
            if (ch == ':' || ch == '[' || ch == ']' || ch == '*' || ch == '>' || ch == '~') {
                return null
            }
        }

        val plusIdx = trimmed.indexOf('+')
        if (plusIdx >= 0) {
            if (trimmed.indexOf('+', startIndex = plusIdx + 1) >= 0) return null
            val leftRaw = trimmed.substring(0, plusIdx).trim()
            val rightRaw = trimmed.substring(plusIdx + 1).trim()
            if (!isSimpleTagToken(leftRaw)) return null
            val rightCompound = parseCompoundSelector(rightRaw) ?: return null
            return CssParsedSelector(
                tag = rightCompound.tag,
                prevSiblingTag = leftRaw.lowercase(Locale.US),
                id = rightCompound.id,
                classes = rightCompound.classes,
                specificity = 1 + rightCompound.specificity,
            )
        }

        return parseCompoundSelector(trimmed)
    }

    private fun parseCompoundSelector(raw: String): CssParsedSelector? {
        if (raw.isEmpty()) return null
        for (ch in raw) {
            if (ch.isWhitespace()) return null
        }

        var tag: String? = null
        var id: String? = null
        val classes = ArrayList<String>(2)
        var i = 0
        val len = raw.length

        if (raw[0] != '.' && raw[0] != '#') {
            val start = 0
            while (i < len && raw[i] != '.' && raw[i] != '#') {
                if (!isCssIdentifierChar(raw[i])) return null
                i++
            }
            val rawTag = raw.substring(start, i)
            if (rawTag.isEmpty()) return null
            tag = rawTag.lowercase(Locale.US)
        }

        while (i < len) {
            val prefix = raw[i]
            if (prefix != '.' && prefix != '#') return null
            i++
            val tokStart = i
            while (i < len && raw[i] != '.' && raw[i] != '#') {
                if (!isCssIdentifierChar(raw[i])) return null
                i++
            }
            val token = raw.substring(tokStart, i).lowercase(Locale.US)
            if (token.isEmpty()) return null
            if (prefix == '#') {
                if (id != null) return null
                id = token
            } else {
                classes.add(token)
            }
        }

        if (tag == null && id == null && classes.isEmpty()) return null
        val specificity = (if (id != null) 100 else 0) +
            (classes.size * 10) +
            (if (tag != null) 1 else 0)
        return CssParsedSelector(
            tag = tag,
            prevSiblingTag = null,
            id = id,
            classes = classes,
            specificity = specificity,
        )
    }

    private fun isSimpleTagToken(raw: String): Boolean {
        if (raw.isEmpty()) return false
        for (ch in raw) {
            if (!isCssIdentifierChar(ch)) return false
        }
        return true
    }

    private fun isCssIdentifierChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_'

    internal fun parseDeclarations(rawStyle: String): CssDeclarationSet {
        if (rawStyle.isBlank()) return CssDeclarationSet()
        val bounded = if (rawStyle.length > MAX_INLINE_STYLE_CHARS) {
            rawStyle.substring(0, MAX_INLINE_STYLE_CHARS)
        } else {
            rawStyle
        }
        val clean = stripCssComments(bounded)

        var fontSizeScale: Float? = null
        var fontSizeImportant = false
        var fontWeight: CssFontWeight? = null
        var fontWeightImportant = false
        var fontStyle: CssFontStyle? = null
        var fontStyleImportant = false
        var textUnderline: Boolean? = null
        var textStrikethrough: Boolean? = null
        var textDecorationImportant = false
        var textTransform: CssTextTransform? = null
        var textTransformImportant = false
        var smallCaps: Boolean? = null
        var smallCapsImportant = false
        var textAlign: BlockTextAlign? = null
        var textAlignImportant = false
        val marginBox = MutableCssBox()
        val paddingBox = MutableCssBox()
        var textIndentEm: Float? = null
        var textIndentImportant = false
        var width: CssLengthSpec? = null
        var widthImportant = false
        var maxWidth: CssLengthSpec? = null
        var maxWidthImportant = false
        var height: CssLengthSpec? = null
        var heightImportant = false
        var maxHeight: CssLengthSpec? = null
        var maxHeightImportant = false

        var cursor = 0
        val len = clean.length
        while (cursor < len) {
            val semi = findNextUnquotedTopLevelChar(clean, cursor, len, ';', ';')
            val endIdx = if (semi < 0) len else semi
            val decl = clean.substring(cursor, endIdx).trim()
            cursor = if (semi < 0) len else semi + 1
            if (decl.isEmpty()) continue

            val colon = decl.indexOf(':')
            if (colon <= 0) continue
            val prop = decl.substring(0, colon).trim().lowercase(Locale.US)
            var rawVal = decl.substring(colon + 1).trim()
            if (rawVal.isEmpty()) continue

            val (valueStr, isImportant) = stripImportant(rawVal)
            if (valueStr.isEmpty()) continue

            when (prop) {
                "font-size" -> {
                    val parsed = parseFontSizeScale(valueStr)
                    if (parsed != null && (isImportant || !fontSizeImportant)) {
                        fontSizeScale = parsed
                        fontSizeImportant = isImportant
                    }
                }
                "font-weight" -> {
                    val parsed = parseFontWeight(valueStr)
                    if (parsed != null && (isImportant || !fontWeightImportant)) {
                        fontWeight = parsed
                        fontWeightImportant = isImportant
                    }
                }
                "font-style" -> {
                    val parsed = parseFontStyle(valueStr)
                    if (parsed != null && (isImportant || !fontStyleImportant)) {
                        fontStyle = parsed
                        fontStyleImportant = isImportant
                    }
                }
                "text-decoration", "text-decoration-line" -> {
                    val parsed = parseTextDecoration(valueStr)
                    if (parsed != null && (isImportant || !textDecorationImportant)) {
                        textUnderline = parsed.first
                        textStrikethrough = parsed.second
                        textDecorationImportant = isImportant
                    }
                }
                "text-transform" -> {
                    val parsed = parseTextTransform(valueStr)
                    if (parsed != null && (isImportant || !textTransformImportant)) {
                        textTransform = parsed
                        textTransformImportant = isImportant
                    }
                }
                "font-variant", "font-variant-caps" -> {
                    val parsed = parseSmallCaps(valueStr)
                    if (parsed != null && (isImportant || !smallCapsImportant)) {
                        smallCaps = parsed
                        smallCapsImportant = isImportant
                    }
                }
                "text-align" -> {
                    val parsed = parseTextAlign(valueStr)
                    if (parsed != null && (isImportant || !textAlignImportant)) {
                        textAlign = parsed
                        textAlignImportant = isImportant
                    }
                }
                "margin" -> marginBox.applyShorthand(valueStr, isImportant)
                "margin-top" -> marginBox.applySingleEdge(CssEdge.TOP, valueStr, isImportant)
                "margin-bottom" -> marginBox.applySingleEdge(CssEdge.BOTTOM, valueStr, isImportant)
                "margin-left" -> marginBox.applySingleEdge(CssEdge.LEFT, valueStr, isImportant)
                "margin-right" -> marginBox.applySingleEdge(CssEdge.RIGHT, valueStr, isImportant)
                "padding" -> paddingBox.applyShorthand(valueStr, isImportant)
                "padding-top" -> paddingBox.applySingleEdge(CssEdge.TOP, valueStr, isImportant)
                "padding-bottom" -> paddingBox.applySingleEdge(CssEdge.BOTTOM, valueStr, isImportant)
                "padding-left" -> paddingBox.applySingleEdge(CssEdge.LEFT, valueStr, isImportant)
                "padding-right" -> paddingBox.applySingleEdge(CssEdge.RIGHT, valueStr, isImportant)
                "text-indent" -> {
                    parseLengthEm(valueStr, allowPercentAsHorizontal = true)?.let { v ->
                        if (isImportant || !textIndentImportant) {
                            textIndentEm = v.coerceIn(-MAX_HANGING_INDENT_EM, MAX_HORIZONTAL_INDENT_EM)
                            textIndentImportant = isImportant
                        }
                    }
                }
                "width" -> {
                    parseDimension(valueStr, isHorizontal = true, allowAuto = true, allowNone = false)?.let { parsed ->
                        if (isImportant || !widthImportant) {
                            width = parsed
                            widthImportant = isImportant
                        }
                    }
                }
                "max-width" -> {
                    parseDimension(valueStr, isHorizontal = true, allowAuto = false, allowNone = true)?.let { parsed ->
                        if (isImportant || !maxWidthImportant) {
                            maxWidth = parsed
                            maxWidthImportant = isImportant
                        }
                    }
                }
                "height" -> {
                    parseDimension(valueStr, isHorizontal = false, allowAuto = true, allowNone = false)?.let { parsed ->
                        if (isImportant || !heightImportant) {
                            height = parsed
                            heightImportant = isImportant
                        }
                    }
                }
                "max-height" -> {
                    parseDimension(valueStr, isHorizontal = false, allowAuto = false, allowNone = true)?.let { parsed ->
                        if (isImportant || !maxHeightImportant) {
                            maxHeight = parsed
                            maxHeightImportant = isImportant
                        }
                    }
                }
            }
        }

        return CssDeclarationSet(
            fontSizeScale = fontSizeScale,
            fontSizeImportant = fontSizeImportant,
            fontWeight = fontWeight,
            fontWeightImportant = fontWeightImportant,
            fontStyle = fontStyle,
            fontStyleImportant = fontStyleImportant,
            textUnderline = textUnderline,
            textStrikethrough = textStrikethrough,
            textDecorationImportant = textDecorationImportant,
            textTransform = textTransform,
            textTransformImportant = textTransformImportant,
            smallCaps = smallCaps,
            smallCapsImportant = smallCapsImportant,
            textAlign = textAlign,
            textAlignImportant = textAlignImportant,
            marginTopEm = marginBox.top,
            marginTopImportant = marginBox.topImportant,
            marginBottomEm = marginBox.bottom,
            marginBottomImportant = marginBox.bottomImportant,
            marginLeftEm = marginBox.left,
            marginLeftImportant = marginBox.leftImportant,
            marginRightEm = marginBox.right,
            marginRightImportant = marginBox.rightImportant,
            textIndentEm = textIndentEm,
            textIndentImportant = textIndentImportant,
            paddingTopEm = paddingBox.top,
            paddingTopImportant = paddingBox.topImportant,
            paddingBottomEm = paddingBox.bottom,
            paddingBottomImportant = paddingBox.bottomImportant,
            paddingLeftEm = paddingBox.left,
            paddingLeftImportant = paddingBox.leftImportant,
            paddingRightEm = paddingBox.right,
            paddingRightImportant = paddingBox.rightImportant,
            width = width,
            widthImportant = widthImportant,
            maxWidth = maxWidth,
            maxWidthImportant = maxWidthImportant,
            height = height,
            heightImportant = heightImportant,
            maxHeight = maxHeight,
            maxHeightImportant = maxHeightImportant,
        )
    }

    private fun stripImportant(rawValue: String): Pair<String, Boolean> {
        val bangIdx = rawValue.lastIndexOf('!')
        if (bangIdx < 0) return rawValue.trim() to false
        val after = rawValue.substring(bangIdx + 1).trim().lowercase(Locale.US)
        return if (after == "important") {
            rawValue.substring(0, bangIdx).trim() to true
        } else {
            rawValue.trim() to false
        }
    }

    internal fun parseFontSizeScale(raw: String): Float? {
        val token = raw.trim().lowercase(Locale.US)
        if (token.isEmpty()) return null
        val keyword = when (token) {
            "xx-small" -> 0.70f
            "x-small" -> 0.75f
            "small" -> 0.85f
            "smaller" -> 0.83f
            "medium" -> 1.0f
            "large" -> 1.15f
            "larger" -> 1.20f
            "x-large" -> 1.35f
            "xx-large" -> 1.55f
            else -> null
        }
        if (keyword != null) return keyword

        val rawScale: Float = when {
            token.endsWith("%") -> {
                val n = token.dropLast(1).trim().toFloatOrNull() ?: return null
                n / 100f
            }
            token.endsWith("rem") -> {
                token.dropLast(3).trim().toFloatOrNull() ?: return null
            }
            token.endsWith("em") -> {
                token.dropLast(2).trim().toFloatOrNull() ?: return null
            }
            token.endsWith("px") -> {
                val n = token.dropLast(2).trim().toFloatOrNull() ?: return null
                n / 16f
            }
            token.endsWith("pt") -> {
                val n = token.dropLast(2).trim().toFloatOrNull() ?: return null
                n / 12f
            }
            else -> return null
        }
        if (!rawScale.isFinite() || rawScale <= 0f) return null
        return rawScale.coerceIn(MIN_TEXT_SIZE_SCALE, MAX_TEXT_SIZE_SCALE)
    }

    private fun parseFontWeight(raw: String): CssFontWeight? {
        val token = raw.trim().lowercase(Locale.US)
        return when (token) {
            "bold", "bolder" -> CssFontWeight.BOLD
            "normal", "lighter" -> CssFontWeight.NORMAL
            else -> {
                val numeric = token.toFloatOrNull() ?: return null
                if (!numeric.isFinite() || numeric <= 0f) return null
                if (numeric >= 600f) CssFontWeight.BOLD else CssFontWeight.NORMAL
            }
        }
    }

    private fun parseFontStyle(raw: String): CssFontStyle? = when (raw.trim().lowercase(Locale.US)) {
        "italic", "oblique" -> CssFontStyle.ITALIC
        "normal" -> CssFontStyle.NORMAL
        else -> null
    }

    private fun parseTextDecoration(raw: String): Pair<Boolean, Boolean>? {
        val tokens = raw.trim().lowercase(Locale.US).split(' ', '\t', '\r', '\n').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        if ("none" in tokens) return false to false
        val hasUnderline = "underline" in tokens
        val hasStrike = "line-through" in tokens
        if (!hasUnderline && !hasStrike) return null
        return hasUnderline to hasStrike
    }

    private fun parseTextTransform(raw: String): CssTextTransform? = when (raw.trim().lowercase(Locale.US)) {
        "uppercase" -> CssTextTransform.UPPERCASE
        "lowercase" -> CssTextTransform.LOWERCASE
        "capitalize" -> CssTextTransform.CAPITALIZE
        "none" -> CssTextTransform.NONE
        else -> null
    }

    private fun parseSmallCaps(raw: String): Boolean? {
        val tokens = raw.trim().lowercase(Locale.US).split(' ', '\t', '\r', '\n').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return when {
            "small-caps" in tokens || "all-small-caps" in tokens -> true
            "normal" in tokens || "none" in tokens -> false
            else -> null
        }
    }

    private fun parseTextAlign(raw: String): BlockTextAlign? = when (raw.trim().lowercase(Locale.US)) {
        "left", "start" -> BlockTextAlign.LEFT
        "center" -> BlockTextAlign.CENTER
        "right", "end" -> BlockTextAlign.RIGHT
        "justify" -> BlockTextAlign.JUSTIFY
        else -> null
    }

    private enum class CssEdge(val isHorizontal: Boolean, val maxEm: Float) {
        TOP(false, MAX_VERTICAL_MARGIN_EM),
        RIGHT(true, MAX_HORIZONTAL_INDENT_EM),
        BOTTOM(false, MAX_VERTICAL_MARGIN_EM),
        LEFT(true, MAX_HORIZONTAL_INDENT_EM),
    }

    private class MutableCssBox {
        var top: Float? = null
        var topImportant = false
        var right: Float? = null
        var rightImportant = false
        var bottom: Float? = null
        var bottomImportant = false
        var left: Float? = null
        var leftImportant = false

        fun applySingleEdge(edge: CssEdge, rawValue: String, isImportant: Boolean) {
            val parsed = parseLengthEm(rawValue, allowPercentAsHorizontal = edge.isHorizontal) ?: return
            applyEdgeValue(edge, parsed, isImportant)
        }

        fun applyShorthand(rawValue: String, isImportant: Boolean) {
            val box = parseBoxShorthand(rawValue) ?: return
            box.top?.let { applyEdgeValue(CssEdge.TOP, it, isImportant) }
            box.right?.let { applyEdgeValue(CssEdge.RIGHT, it, isImportant) }
            box.bottom?.let { applyEdgeValue(CssEdge.BOTTOM, it, isImportant) }
            box.left?.let { applyEdgeValue(CssEdge.LEFT, it, isImportant) }
        }

        private fun applyEdgeValue(edge: CssEdge, rawEm: Float, isImportant: Boolean) {
            if (rawEm < 0f) return
            val clamped = rawEm.coerceIn(0f, edge.maxEm)
            when (edge) {
                CssEdge.TOP -> if (isImportant || !topImportant) {
                    top = clamped
                    topImportant = isImportant
                }
                CssEdge.RIGHT -> if (isImportant || !rightImportant) {
                    right = clamped
                    rightImportant = isImportant
                }
                CssEdge.BOTTOM -> if (isImportant || !bottomImportant) {
                    bottom = clamped
                    bottomImportant = isImportant
                }
                CssEdge.LEFT -> if (isImportant || !leftImportant) {
                    left = clamped
                    leftImportant = isImportant
                }
            }
        }
    }

    private data class BoxShorthand(
        val top: Float?,
        val right: Float?,
        val bottom: Float?,
        val left: Float?,
    )

    private fun parseBoxShorthand(raw: String): BoxShorthand? {
        val tokens = raw.trim().split(' ', '\t', '\r', '\n').filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens.size > 4) return null
        return when (tokens.size) {
            1 -> BoxShorthand(
                top = parseLengthEm(tokens[0], allowPercentAsHorizontal = false),
                right = parseLengthEm(tokens[0], allowPercentAsHorizontal = true),
                bottom = parseLengthEm(tokens[0], allowPercentAsHorizontal = false),
                left = parseLengthEm(tokens[0], allowPercentAsHorizontal = true),
            )
            2 -> BoxShorthand(
                top = parseLengthEm(tokens[0], allowPercentAsHorizontal = false),
                right = parseLengthEm(tokens[1], allowPercentAsHorizontal = true),
                bottom = parseLengthEm(tokens[0], allowPercentAsHorizontal = false),
                left = parseLengthEm(tokens[1], allowPercentAsHorizontal = true),
            )
            3 -> BoxShorthand(
                top = parseLengthEm(tokens[0], allowPercentAsHorizontal = false),
                right = parseLengthEm(tokens[1], allowPercentAsHorizontal = true),
                bottom = parseLengthEm(tokens[2], allowPercentAsHorizontal = false),
                left = parseLengthEm(tokens[1], allowPercentAsHorizontal = true),
            )
            else -> BoxShorthand(
                top = parseLengthEm(tokens[0], allowPercentAsHorizontal = false),
                right = parseLengthEm(tokens[1], allowPercentAsHorizontal = true),
                bottom = parseLengthEm(tokens[2], allowPercentAsHorizontal = false),
                left = parseLengthEm(tokens[3], allowPercentAsHorizontal = true),
            )
        }
    }

    internal fun parseLengthEm(raw: String, allowPercentAsHorizontal: Boolean): Float? {
        val token = raw.trim().lowercase(Locale.US)
        if (token.isEmpty() || token == "auto" || token == "inherit" || token == "initial") return null
        if (token == "0" || token == "+0" || token == "-0") return 0f

        val value: Float = when {
            token.endsWith("rem") -> token.dropLast(3).trim().toFloatOrNull() ?: return null
            token.endsWith("em") -> token.dropLast(2).trim().toFloatOrNull() ?: return null
            token.endsWith("px") -> (token.dropLast(2).trim().toFloatOrNull() ?: return null) / 16f
            token.endsWith("pt") -> (token.dropLast(2).trim().toFloatOrNull() ?: return null) / 12f
            token.endsWith("%") -> {
                val n = token.dropLast(1).trim().toFloatOrNull() ?: return null
                if (!n.isFinite()) return null
                if (n == 0f) 0f else if (allowPercentAsHorizontal) n * 0.25f else return null
            }
            else -> return null
        }
        return value.takeIf { it.isFinite() }
    }

    internal fun parseDimension(
        raw: String,
        isHorizontal: Boolean,
        allowAuto: Boolean = false,
        allowNone: Boolean = false,
    ): CssLengthSpec? {
        val token = raw.trim().lowercase(Locale.US)
        if (token.isEmpty()) return null
        if (token == "auto") return if (allowAuto) CssLengthSpec.Auto else null
        if (token == "none") return if (allowNone) CssLengthSpec.Auto else null
        if (token.contains("calc(")) return null

        val length = when {
            token.endsWith("rem") -> {
                val n = parsePositiveCssNumber(token.dropLast(3)) ?: return null
                CssLength(n.coerceIn(MIN_DIMENSION_EM, MAX_DIMENSION_EM), CssLengthUnit.EM)
            }
            token.endsWith("em") -> {
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength(n.coerceIn(MIN_DIMENSION_EM, MAX_DIMENSION_EM), CssLengthUnit.EM)
            }
            token.endsWith("%") -> {
                val n = parsePositiveCssNumber(token.dropLast(1)) ?: return null
                CssLength((n / 100f).coerceIn(MIN_DIMENSION_PERCENT, MAX_DIMENSION_PERCENT), CssLengthUnit.PERCENT)
            }
            token.endsWith("vw") -> {
                if (!isHorizontal) return null
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength((n / 100f).coerceIn(MIN_DIMENSION_PERCENT, MAX_DIMENSION_PERCENT), CssLengthUnit.PERCENT)
            }
            token.endsWith("vh") -> {
                if (isHorizontal) return null
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength((n / 100f).coerceIn(MIN_DIMENSION_PERCENT, MAX_DIMENSION_PERCENT), CssLengthUnit.PERCENT)
            }
            token.endsWith("px") -> {
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength(n.coerceIn(MIN_DIMENSION_PX, MAX_DIMENSION_PX), CssLengthUnit.PX)
            }
            token.endsWith("pt") -> {
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength((n * 4f / 3f).coerceIn(MIN_DIMENSION_PX, MAX_DIMENSION_PX), CssLengthUnit.PX)
            }
            token.endsWith("in") -> {
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength((n * 96f).coerceIn(MIN_DIMENSION_PX, MAX_DIMENSION_PX), CssLengthUnit.PX)
            }
            token.endsWith("cm") -> {
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength((n * 96f / 2.54f).coerceIn(MIN_DIMENSION_PX, MAX_DIMENSION_PX), CssLengthUnit.PX)
            }
            token.endsWith("mm") -> {
                val n = parsePositiveCssNumber(token.dropLast(2)) ?: return null
                CssLength((n * 96f / 25.4f).coerceIn(MIN_DIMENSION_PX, MAX_DIMENSION_PX), CssLengthUnit.PX)
            }
            else -> return null
        }
        return CssLengthSpec.Fixed(length)
    }

    internal fun parsePercentAttribute(raw: String?): CssLength? {
        val token = raw?.trim() ?: return null
        if (!token.endsWith("%")) return null
        val n = parsePositiveCssNumber(token.dropLast(1)) ?: return null
        return CssLength((n / 100f).coerceIn(MIN_DIMENSION_PERCENT, MAX_DIMENSION_PERCENT), CssLengthUnit.PERCENT)
    }

    private fun parsePositiveCssNumber(rawNum: String): Float? {
        if (rawNum.isEmpty()) return null
        for (ch in rawNum) {
            if (ch !in '0'..'9' && ch != '.' && ch != '+' && ch != '-' && ch != 'e' && ch != 'E') {
                return null
            }
        }
        val n = rawNum.toFloatOrNull() ?: return null
        return if (n.isFinite() && n > 0f) n else null
    }

    const val MIN_DIMENSION_EM = 0.05f
    const val MAX_DIMENSION_EM = 60f
    const val MIN_DIMENSION_PERCENT = 0.01f
    const val MAX_DIMENSION_PERCENT = 1.0f
    const val MIN_DIMENSION_PX = 1f
    const val MAX_DIMENSION_PX = 4096f
}
