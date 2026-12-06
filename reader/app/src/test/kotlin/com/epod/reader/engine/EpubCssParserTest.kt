package com.epod.reader.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubCssParserTest {

    @Test
    fun parse_selectorsSpecificityImportantAndInlineOverrides() {
        val css = """
            /* Body rules parse cleanly and are available to caller */
            p { font-size: 100%; margin-top: 0px; margin-bottom: 0px; text-indent: 1em; }
            p+p { text-align: justify; }
            .h1 { font-size: 120%; margin-top: 1.25em; margin-bottom: 0.25em; text-align: left; font-weight: normal; text-indent: 0em; }
            p.special { font-size: 140%; font-style: italic; }
            .urgent { color: red; font-weight: bold !important; text-transform: uppercase; }
            #lead { text-align: center; font-weight: 400; }
            h1, h2 { font-size: 150%; font-weight: 700; }
            .multi.badge { text-decoration: underline line-through; font-variant: small-caps; }
        """.trimIndent()

        val sheet = EpubCssParser.parse(css)

        val plainP = sheet.resolve("p", emptySet(), prevSiblingTag = null)
        assertEquals(1.0f, plainP.fontSizeScale!!, 0.001f)
        assertEquals(0f, plainP.marginTopEm!!, 0.001f)
        assertEquals(0f, plainP.marginBottomEm!!, 0.001f)
        assertEquals(1.0f, plainP.textIndentEm!!, 0.001f)
        assertNull(plainP.textAlign)

        val adjacentP = sheet.resolve("p", emptySet(), prevSiblingTag = "p")
        assertEquals(BlockTextAlign.JUSTIFY, adjacentP.textAlign)

        val h1Class = sheet.resolve("p", setOf("h1"), prevSiblingTag = "p")
        assertEquals(1.20f, h1Class.fontSizeScale!!, 0.001f)
        assertEquals(1.25f, h1Class.marginTopEm!!, 0.001f)
        assertEquals(0.25f, h1Class.marginBottomEm!!, 0.001f)
        assertEquals(BlockTextAlign.LEFT, h1Class.textAlign)
        assertEquals(CssFontWeight.NORMAL, h1Class.fontWeight)
        assertEquals(0f, h1Class.textIndentEm!!, 0.001f)

        // tag.class (spec 11) beats .class (spec 10) unless .class has !important
        val importantAndId = sheet.resolve("p", setOf("special", "urgent"), id = "lead")
        assertEquals(1.40f, importantAndId.fontSizeScale!!, 0.001f)
        assertEquals(CssFontStyle.ITALIC, importantAndId.fontStyle)
        assertEquals(CssFontWeight.BOLD, importantAndId.fontWeight) // !important beats #lead's 400
        assertEquals(BlockTextAlign.CENTER, importantAndId.textAlign) // #lead (spec 100) wins
        assertEquals(CssTextTransform.UPPERCASE, importantAndId.textTransform)

        // Inline style beats stylesheet non-important rules
        val withInline = sheet.resolve(
            tag = "p",
            classes = setOf("h1", "urgent"),
            inlineStyle = "font-size: 90%; text-align: right; font-weight: normal;",
        )
        assertEquals(0.90f, withInline.fontSizeScale!!, 0.001f)
        assertEquals(BlockTextAlign.RIGHT, withInline.textAlign)
        assertEquals(CssFontWeight.BOLD, withInline.fontWeight) // stylesheet !important beats non-important inline

        // Multi-class selector & comma selector list
        val multi = sheet.resolve("span", setOf("multi", "badge"))
        assertEquals(true, multi.textUnderline)
        assertEquals(true, multi.textStrikethrough)
        assertEquals(true, multi.smallCaps)
        assertEquals(1.50f, sheet.resolve("h2", emptySet()).fontSizeScale!!, 0.001f)
    }

    @Test
    fun parse_skipsAtRulesPseudoElementsAndDescendantCombinators() {
        val css = """
            @charset "utf-8";
            @import url("other.css");
            @page { margin: 2em; }
            @font-face { font-family: Custom; src: url("font.ttf"); }
            @media print { .title { font-size: 160%; } }
            @media screen { .screen-only { font-size: 125%; } }
            p::first-letter { font-size: 200%; font-weight: bold; }
            p:first-child { text-indent: 0em; }
            ol.toc_ol_root li { margin-bottom: 1.5em; text-align: center; }
            div > p { margin-left: 2em; }
            * { margin: 0; }
            p[data-foo="bar"] { font-style: italic; }
            .valid { text-transform: capitalize; }
        """.trimIndent()

        val sheet = EpubCssParser.parse(css)
        assertEquals(2, sheet.ruleCount)
        assertEquals(1.25f, sheet.resolve("div", setOf("screen-only")).fontSizeScale!!, 0.001f)
        assertNull(sheet.resolve("div", setOf("title")).fontSizeScale)
        assertNull(sheet.resolve("p", emptySet()).fontSizeScale)
        assertNull(sheet.resolve("li", emptySet()).marginBottomEm)
        assertEquals(CssTextTransform.CAPITALIZE, sheet.resolve("p", setOf("valid")).textTransform)
    }

    @Test
    fun parse_unitsShorthandsAndClamping() {
        val css = """
            .units-px { font-size: 24px; margin: 16px 32px; text-indent: 16px; }
            .units-pt { font-size: 18pt; padding: 6pt 12pt 18pt; }
            .units-four { margin: 0.5em 1em 1.5em 2em; padding-left: 0.5em; }
            .keywords { font-size: x-large; }
            .percent-horiz { margin-left: 10%; margin-right: 4%; margin-top: 20%; }
            .extreme-high { font-size: 500%; margin: 10em; text-indent: 8em; }
            .extreme-low { font-size: 10%; margin-top: -2em; margin-bottom: -1em; text-indent: -8em; }
            .invalid { font-size: NaNpx; margin-left: auto; text-indent: bogus; }
        """.trimIndent()

        val sheet = EpubCssParser.parse(css)

        val px = sheet.resolve("p", setOf("units-px"))
        assertEquals(1.50f, px.fontSizeScale!!, 0.001f) // 24/16
        assertEquals(1.0f, px.marginTopEm!!, 0.001f)
        assertEquals(1.0f, px.marginBottomEm!!, 0.001f)
        assertEquals(2.0f, px.marginLeftEm!!, 0.001f)
        assertEquals(2.0f, px.marginRightEm!!, 0.001f)
        assertEquals(1.0f, px.textIndentEm!!, 0.001f)

        val pt = sheet.resolve("p", setOf("units-pt"))
        assertEquals(1.50f, pt.fontSizeScale!!, 0.001f) // 18/12
        assertEquals(0.5f, pt.marginTopEm!!, 0.001f)
        assertEquals(1.0f, pt.marginLeftEm!!, 0.001f)
        assertEquals(1.0f, pt.marginRightEm!!, 0.001f)
        assertEquals(1.5f, pt.marginBottomEm!!, 0.001f)

        val four = sheet.resolve("p", setOf("units-four"))
        assertEquals(0.5f, four.marginTopEm!!, 0.001f)
        assertEquals(1.0f, four.marginRightEm!!, 0.001f)
        assertEquals(1.5f, four.marginBottomEm!!, 0.001f)
        assertEquals(2.5f, four.marginLeftEm!!, 0.001f) // 2em + 0.5em

        assertEquals(1.35f, sheet.resolve("p", setOf("keywords")).fontSizeScale!!, 0.001f)

        val pct = sheet.resolve("p", setOf("percent-horiz"))
        assertEquals(2.5f, pct.marginLeftEm!!, 0.001f) // 10 * 0.25
        assertEquals(1.0f, pct.marginRightEm!!, 0.001f) // 4 * 0.25
        assertNull(pct.marginTopEm) // non-zero % ignored for vertical margins

        val high = sheet.resolve("p", setOf("extreme-high"))
        assertEquals(EpubCssParser.MAX_TEXT_SIZE_SCALE, high.fontSizeScale!!, 0.001f)
        assertEquals(EpubCssParser.MAX_VERTICAL_MARGIN_EM, high.marginTopEm!!, 0.001f)
        assertEquals(EpubCssParser.MAX_HORIZONTAL_INDENT_EM, high.marginLeftEm!!, 0.001f)
        assertEquals(EpubCssParser.MAX_HORIZONTAL_INDENT_EM, high.textIndentEm!!, 0.001f)

        val low = sheet.resolve("p", setOf("extreme-low"))
        assertEquals(EpubCssParser.MIN_TEXT_SIZE_SCALE, low.fontSizeScale!!, 0.001f)
        assertNull(low.marginTopEm) // negative vertical margins ignored
        assertNull(low.marginBottomEm)
        assertEquals(-EpubCssParser.MAX_HANGING_INDENT_EM, low.textIndentEm!!, 0.001f)

        val inv = sheet.resolve("p", setOf("invalid"))
        assertNull(inv.fontSizeScale)
        assertNull(inv.marginLeftEm)
        assertNull(inv.textIndentEm)
    }

    @Test
    fun parse_enforcesSizeAndRuleCapsWithoutCrashing() {
        val sb = StringBuilder()
        for (i in 0 until EpubCssParser.MAX_RULES_PER_STYLESHEET + 250) {
            sb.append(".c").append(i).append("{font-size:110%;}")
        }
        val sheet = EpubCssParser.parse(sb.toString())
        assertTrue(sheet.ruleCount <= EpubCssParser.MAX_RULES_PER_STYLESHEET)

        val hugeCss = ".a { font-size: 120%; } ".repeat(30_000)
        val bounded = EpubCssParser.parse(hugeCss)
        assertTrue(bounded.ruleCount > 0)
        assertTrue(bounded.ruleCount <= EpubCssParser.MAX_RULES_PER_STYLESHEET)
    }

    @Test
    fun resolve_capsInlineStyleLengthAtMaxInlineStyleChars() {
        val padding = " ".repeat(EpubCssParser.MAX_INLINE_STYLE_CHARS)
        val oversizedInline = "text-align: right;$padding font-size: 150%;"
        val resolved = EpubCssStylesheet.EMPTY.resolve(
            tag = "p",
            classes = emptySet(),
            inlineStyle = oversizedInline,
        )
        assertEquals(BlockTextAlign.RIGHT, resolved.textAlign)
        assertNull(resolved.fontSizeScale)
    }

    @Test
    fun merge_handlesEmptyLaterSheetCascadeAndRuleCapTruncation() {
        assertSame(EpubCssStylesheet.EMPTY, EpubCssStylesheet.merge(emptyList()))
        assertSame(
            EpubCssStylesheet.EMPTY,
            EpubCssStylesheet.merge(listOf(EpubCssStylesheet.EMPTY, EpubCssParser.parse("/* nothing */"))),
        )

        val sheet1 = EpubCssParser.parse(
            """
            .title { font-size: 120%; text-align: left; }
            .only1 { font-style: italic; }
            """.trimIndent(),
        )
        assertSame(sheet1, EpubCssStylesheet.merge(listOf(EpubCssStylesheet.EMPTY, sheet1)))

        val sheet2 = EpubCssParser.parse(
            """
            .title { font-size: 145%; text-align: center; }
            .only2 { font-weight: bold; }
            """.trimIndent(),
        )
        val merged = EpubCssStylesheet.merge(listOf(sheet1, sheet2))
        val title = merged.resolve("p", setOf("title"))
        assertEquals(1.45f, title.fontSizeScale!!, 0.001f)
        assertEquals(BlockTextAlign.CENTER, title.textAlign)
        assertEquals(CssFontStyle.ITALIC, merged.resolve("p", setOf("only1")).fontStyle)
        assertEquals(CssFontWeight.BOLD, merged.resolve("p", setOf("only2")).fontWeight)

        // Merging sheets exceeding MAX_RULES_PER_STYLESHEET truncates cleanly at 8,192 rules
        val big1 = EpubCssParser.parse((0 until 5_000).joinToString("") { ".a$it{font-size:110%;}" })
        val big2 = EpubCssParser.parse((0 until 5_000).joinToString("") { ".b$it{font-size:120%;}" })
        val capped = EpubCssStylesheet.merge(listOf(big1, big2))
        assertEquals(EpubCssParser.MAX_RULES_PER_STYLESHEET, capped.ruleCount)
        assertEquals(1.10f, capped.resolve("p", setOf("a0")).fontSizeScale!!, 0.001f)
        assertEquals(1.20f, capped.resolve("p", setOf("b0")).fontSizeScale!!, 0.001f)
        assertNull(capped.resolve("p", setOf("b4999")).fontSizeScale)
    }

    @Test
    fun stripCssComments_preservesQuotedCommentTokensEscapedQuotesAndTruncatesUnclosedComment() {
        val raw = """
            p { content: "/*inside-double*/"; font-weight: bold; }
            span { content: '/*inside-single*/'; /* real comment */ font-style: italic; }
            .escaped { content: "keep \" /*escaped*/ quote"; text-transform: uppercase; }
            .trailing { font-size: 125%; } /* unclosed trailing comment should not corrupt earlier rules
        """.trimIndent()
        val stripped = EpubCssParser.stripCssComments(raw)
        assertTrue(stripped.contains("\"/*inside-double*/\""))
        assertTrue(stripped.contains("'/*inside-single*/'"))
        assertTrue(stripped.contains("\"keep \\\" /*escaped*/ quote\""))
        assertTrue(!stripped.contains("real comment"))
        assertTrue(!stripped.contains("unclosed trailing comment"))

        val sheet = EpubCssParser.parse(raw)
        assertEquals(CssFontWeight.BOLD, sheet.resolve("p", emptySet()).fontWeight)
        assertEquals(CssFontStyle.ITALIC, sheet.resolve("span", emptySet()).fontStyle)
        assertEquals(CssTextTransform.UPPERCASE, sheet.resolve("span", setOf("escaped")).textTransform)
        assertEquals(1.25f, sheet.resolve("p", setOf("trailing")).fontSizeScale!!, 0.001f)
    }

    @Test
    fun resolve_inlineImportantOverridesStylesheetImportantAndNormalRules() {
        val sheet = EpubCssParser.parse(
            """
            p.box { font-weight: bold !important; text-align: center !important; font-size: 120%; }
            """.trimIndent(),
        )
        val resolved = sheet.resolve(
            tag = "p",
            classes = setOf("box"),
            inlineStyle = "font-weight: normal !important; text-align: right; font-size: 150%;",
        )
        assertEquals(CssFontWeight.NORMAL, resolved.fontWeight)
        assertEquals(BlockTextAlign.CENTER, resolved.textAlign)
        assertEquals(1.50f, resolved.fontSizeScale!!, 0.001f)
    }

    @Test
    fun parse_marginAndPaddingShorthandWithSingleEdgeImportantAndNegativeGuards() {
        val sheet = EpubCssParser.parse(
            """
            .combo {
              padding: 0.5em 1em 1.5em 2em;
              padding-right: 0.25em;
              margin-left: 0.5em;
            }
            .imp {
              margin: 1em !important;
              margin-left: 0.5em;
              margin-right: 2.0em !important;
            }
            .neg {
              padding: 1em;
              padding-top: -1em;
            }
            """.trimIndent(),
        )

        val combo = sheet.resolve("p", setOf("combo"))
        assertEquals(0.5f, combo.marginTopEm!!, 0.001f)
        assertEquals(1.5f, combo.marginBottomEm!!, 0.001f)
        assertEquals(2.5f, combo.marginLeftEm!!, 0.001f)
        assertEquals(0.25f, combo.marginRightEm!!, 0.001f)

        val imp = sheet.resolve("p", setOf("imp"))
        assertEquals(1.0f, imp.marginTopEm!!, 0.001f)
        assertEquals(1.0f, imp.marginBottomEm!!, 0.001f)
        assertEquals(1.0f, imp.marginLeftEm!!, 0.001f)
        assertEquals(2.0f, imp.marginRightEm!!, 0.001f)

        val neg = sheet.resolve("p", setOf("neg"))
        assertEquals(1.0f, neg.marginTopEm!!, 0.001f)
        assertEquals(1.0f, neg.marginBottomEm!!, 0.001f)
    }

    @Test
    fun adjacentSiblingSelector_doesNotMatchFirstChildInsideNestedContainerAfterRootBlock() {
        val sheet = EpubCssParser.parse(
            """
            p { text-indent: 1.5em; }
            h1 + p { text-indent: 0; }
            """.trimIndent(),
        )
        val html = """<h1>Title</h1><div class="section"><p>First inside div</p></div>"""
        val result = HtmlBlockParser.parseBlocks(html = html, cssStylesheet = sheet)
        val firstPara = result.blocks.filterIsInstance<DocBlock.Paragraph>().first { it.text.plainText == "First inside div" }
        assertEquals(1.5f, firstPara.publisherStyle?.textIndentEm ?: -1f, 0.001f)
    }

    @Test
    fun footnotePillSpan_cachesMetricsAcrossRepeatedGetSizeAndDrawCalls() {
        val span = FootnotePillSpan("1")
        val paint = android.text.TextPaint()
        val w1 = span.getSize(paint, "1", 0, 1, null)
        val w2 = span.getSize(paint, "1", 0, 1, null)
        val w3 = span.getSize(paint, "1", 0, 1, null)
        assertEquals(w1, w2)
        assertEquals(w2, w3)
        assertEquals(1, span.metricsComputationCount)
    }
}
