package com.epod.reader.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.LaunchedEffect
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.theme.DefaultEInkTypography
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.EInkTypographySpec
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayEntityTimelineEntry
import com.epod.reader.engine.xray.XRayMentionExcerpt
import com.epod.reader.ui.screens.EntityCardPageItem
import com.epod.reader.ui.screens.RecapBlockItem
import com.epod.reader.ui.screens.WordLookupPageItem
import com.epod.reader.ui.screens.WordLookupSheet
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.paginateEntityCardContent
import com.epod.reader.ui.screens.paginateMatchPillPages
import com.epod.reader.ui.screens.paginateRecapItems
import com.epod.reader.ui.screens.paginateWordLookupContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.state.WordLookupSheetState

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class XRayPaginationTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true)

    private data class MeasureEnv(
        val textMeasurer: TextMeasurer,
        val typography: EInkTypographySpec,
        val densityScale: Float,
    )

    private fun captureMeasureEnv(): MeasureEnv {
        var measurer: TextMeasurer? = null
        var typography = DefaultEInkTypography
        var densityScale = 1.5f
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                measurer = rememberTextMeasurer(cacheSize = 64)
                typography = EInkTheme.typography
                densityScale = LocalDensity.current.density
            }
        }
        composeRule.waitForIdle()
        return MeasureEnv(measurer!!, typography, densityScale)
    }

    @Test
    fun `paginateRecapItems flows paragraph 2 onto same page after paragraph 1 ends partway down`() {
        val env = captureMeasureEnv()
        val tm = env.textMeasurer
        val bodyStyle = env.typography.body
        val headingStyle = env.typography.rowTitle.copy(
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        )
        val captionStyle = env.typography.caption
        val buttonStyle = env.typography.button
        val densityScale = env.densityScale

        // Paragraph 1 takes ~1.25 pages (ends near top of page 2), paragraph 2 takes ~0.55 pages.
        // Previously paragraph 2 was pushed to page 3; greedy packing keeps it on page 2.
        val para1 = (1..14).joinToString(" ") { "ParaOneSentence$it moves across the Shattered Plains." }
        val para2 = (1..6).joinToString(" ") { "ParaTwoSentence$it flows right below paragraph one." }

        val innerWidthPx = (292f * densityScale).toInt()
        val gapPx = (10f * densityScale).toInt()
        val headingGapPx = (4f * densityScale).toInt()
        val headingHeightPx = tm.measure(
            text = AnnotatedString("Up through Chapter 2"),
            style = headingStyle,
            constraints = androidx.compose.ui.unit.Constraints(maxWidth = innerWidthPx),
        ).size.height + headingGapPx
        val para1HeightPx = tm.measure(
            text = AnnotatedString(para1),
            style = bodyStyle,
            constraints = androidx.compose.ui.unit.Constraints(maxWidth = innerWidthPx),
        ).size.height
        val pageHeightPx = headingHeightPx + (para1HeightPx * 0.78f).toInt()

        val pages = paginateRecapItems(
            items = listOf(
                RecapBlockItem.SectionText(
                    heading = "Up through Chapter 2",
                    body = "$para1\n\n$para2",
                ),
            ),
            innerWidthPx = innerWidthPx,
            safePageHeightPx = pageHeightPx,
            gapPx = gapPx,
            headingGapPx = headingGapPx,
            buttonMinHeightPx = (40f * densityScale).toInt(),
            buttonPadPx = (16f * densityScale).toInt(),
            bodyStyle = bodyStyle,
            headingStyle = headingStyle,
            captionStyle = captionStyle,
            buttonStyle = buttonStyle,
            textMeasurer = tm,
        )

        assertEquals(
            "Expected para 1 tail and para 2 to share page 2 instead of forcing a blank gap (pages=${pages.size})",
            2,
            pages.size,
        )
        val page2Sections = pages[1].filterIsInstance<RecapBlockItem.SectionText>()
        assertEquals(
            "Expected exactly 2 slices on page 2 (para 1 tail + para 2), got ${page2Sections.size}",
            2,
            page2Sections.size,
        )
        assertTrue(page2Sections[0].body.contains("ParaOneSentence"))
        assertTrue(page2Sections[1].body.contains("ParaTwoSentence1"))

        val joined = pages.flatten()
            .filterIsInstance<RecapBlockItem.SectionText>()
            .joinToString(" ") { it.body }
        assertTrue(joined.contains("ParaOneSentence1 "))
        assertTrue(joined.contains("ParaOneSentence14 "))
        assertTrue(joined.contains("ParaTwoSentence1 "))
        assertTrue(joined.contains("ParaTwoSentence6 "))
    }

    @Test
    fun `paginateRecapItems prevents orphan headings and places OnlineAction according to remaining space`() {
        val env = captureMeasureEnv()
        val tm = env.textMeasurer
        val bodyStyle = env.typography.body
        val headingStyle = env.typography.rowTitle.copy(
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        )
        val captionStyle = env.typography.caption
        val buttonStyle = env.typography.button
        val densityScale = env.densityScale

        val innerWidthPx = (292f * densityScale).toInt()
        val gapPx = (10f * densityScale).toInt()
        val headingGapPx = (4f * densityScale).toInt()
        val btnMinPx = (40f * densityScale).toInt()
        val btnPadPx = (16f * densityScale).toInt()

        // Measure a 3-line paragraph height so we can leave < (heading + 1 line) at bottom of page 1
        val fillerBody = (1..8).joinToString(" ") { "FillerWord$it fills page one nicely." }
        val fillerLayout = tm.measure(
            text = AnnotatedString(fillerBody),
            style = bodyStyle,
            constraints = androidx.compose.ui.unit.Constraints(maxWidth = innerWidthPx),
        )
        val tinyPageHeightPx = fillerLayout.size.height + (14f * densityScale).toInt()

        val pages = paginateRecapItems(
            items = listOf(
                RecapBlockItem.SectionText(heading = null, body = fillerBody),
                RecapBlockItem.SectionText(
                    heading = "Chapter 3 Heading",
                    body = "First line after heading should stay attached to the heading.",
                ),
                RecapBlockItem.OnlineAction(
                    label = "Include current chapter",
                    enabled = true,
                    hint = null,
                    error = null,
                ),
            ),
            innerWidthPx = innerWidthPx,
            safePageHeightPx = tinyPageHeightPx,
            gapPx = gapPx,
            headingGapPx = headingGapPx,
            buttonMinHeightPx = btnMinPx,
            buttonPadPx = btnPadPx,
            bodyStyle = bodyStyle,
            headingStyle = headingStyle,
            captionStyle = captionStyle,
            buttonStyle = buttonStyle,
            textMeasurer = tm,
        )

        assertTrue(pages.size >= 2)
        // Page 1 must NOT end with an orphan heading-only SectionText
        val p1Last = pages[0].last() as RecapBlockItem.SectionText
        assertTrue(p1Last.heading == null)
        // Page 2 must have the heading AND its first body line together
        val p2First = pages[1].first() as RecapBlockItem.SectionText
        assertEquals("Chapter 3 Heading", p2First.heading)
        assertTrue(p2First.body.contains("First line after heading"))

        // When space remains on a generous page, OnlineAction stays on the same page
        val generousPages = paginateRecapItems(
            items = listOf(
                RecapBlockItem.SectionText(heading = "Short", body = "One line summary."),
                RecapBlockItem.OnlineAction(
                    label = "Include current chapter",
                    enabled = true,
                    hint = null,
                    error = null,
                ),
            ),
            innerWidthPx = innerWidthPx,
            safePageHeightPx = (320f * densityScale).toInt(),
            gapPx = gapPx,
            headingGapPx = headingGapPx,
            buttonMinHeightPx = btnMinPx,
            buttonPadPx = btnPadPx,
            bodyStyle = bodyStyle,
            headingStyle = headingStyle,
            captionStyle = captionStyle,
            buttonStyle = buttonStyle,
            textMeasurer = tm,
        )
        assertEquals(1, generousPages.size)
        assertTrue(generousPages[0].last() is RecapBlockItem.OnlineAction)
    }

    @Test
    fun `XRayEntityCardSheet paginates in E-Ink mode without verticalScroll, supports Next-Prev-Swipe, SelectionContainer, and resets page on entity change`() {
        val longBioPara1 = (1..24).joinToString(" ") { "BioOneSentence$it Kaladin survived the bridge run." }
        val longBioPara2 = (1..18).joinToString(" ") { "BioTwoSentence$it Syl stayed beside him." }
        val longCard = XRayEntityCard(
            entityId = "kaladin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin Stormblessed",
            aliases = listOf("Bridgeboy"),
            firstBlockIndex = 0,
            latestBio = "$longBioPara1\n\n$longBioPara2",
            timeline = (1..6).map { idx ->
                XRayEntityTimelineEntry(
                    blockIndex = idx,
                    blockTitle = "Chapter $idx: Timeline Milestone $idx",
                    bioSnapshot = "",
                    eventInBlock = "TimelineDetail$idx Kaladin led Bridge Four through obstacle $idx on the plateau.",
                )
            },
            lastSeenBlockIndex = 6,
        )
        val otherCard = XRayEntityCard(
            entityId = "shallan",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Shallan Davar",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "ShallanPageZeroBio studying in Kharbranth.",
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 1,
                    blockTitle = "Chapter 1: Kharbranth",
                    bioSnapshot = "",
                    eventInBlock = "Met Jasnah Kholin.",
                ),
            ),
            lastSeenBlockIndex = 1,
        )

        var activeCard by mutableStateOf(longCard)
        val inSelectionContainer = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.Focused))

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                XRayEntityCardSheet(
                    card = activeCard,
                    onDismiss = {},
                    nonEInkMode = false,
                )
            }
        }
        composeRule.waitForIdle()

        // No vertical scroll container anywhere in Strict E-Ink mode
        assertTrue(
            composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Displays 1 / N and Next button, keeps SelectionContainer
        composeRule.onNodeWithText("SO FAR").assertIsDisplayed().assert(inSelectionContainer)
        composeRule.onNodeWithText("1 / ", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Next").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Prev").fetchSemanticsNodes().isEmpty())

        // Trailing timeline entry is not visible on page 1
        assertTrue(
            composeRule.onAllNodesWithText("TimelineDetail6", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Flip to page 2 via Next
        composeRule.onNodeWithText("Next").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / ", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Prev").assertIsDisplayed()

        // Flip back to page 1 via Prev
        composeRule.onNodeWithText("Prev").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 / ", substring = true).assertIsDisplayed()

        // Swipe left across body to flip forward until trailing timeline entry appears
        var foundLastTimeline = false
        for (step in 0 until 8) {
            if (composeRule.onAllNodesWithText("TimelineDetail6", substring = true).fetchSemanticsNodes().isNotEmpty()) {
                composeRule.onNodeWithText("TimelineDetail6", substring = true)
                    .assertIsDisplayed()
                    .assert(inSelectionContainer)
                foundLastTimeline = true
                break
            }
            if (composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty()) break
            val bounds = composeRule.onNodeWithText("1 / ", substring = true).let {
                // Swipe on the visible body node
                composeRule.onNodeWithText("Kaladin Stormblessed").getBoundsInRoot()
            }
            // Perform horizontal swipe in the middle of the sheet body
            composeRule.onNodeWithText(" / ", substring = true).performTouchInput {
                // Use root sheet coordinates below header
                val yOffset = -(bounds.bottom.value)
                down(Offset(centerX + 120f, yOffset.coerceAtMost(-40f)))
                moveTo(Offset(centerX - 120f, yOffset.coerceAtMost(-40f)))
                up()
            }
            composeRule.waitForIdle()
        }
        assertTrue("Expected TimelineDetail6 on later page via horizontal swipe", foundLastTimeline)

        // Switching card.entityId resets currentPage back to 0
        activeCard = otherCard
        composeRule.waitForIdle()
        composeRule.onNodeWithText("ShallanPageZeroBio", substring = true).assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText(" / ", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `XRayEntityCardSheet hides pager bar on single-page E-Ink card and enables verticalScroll in Non-E-Ink mode`() {
        val shortCard = XRayEntityCard(
            entityId = "syl",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Sylphrena",
            aliases = listOf("Syl"),
            firstBlockIndex = 0,
            latestBio = "Ancient honorspren bonded to Kaladin.",
            timeline = emptyList(),
            lastSeenBlockIndex = 0,
        )
        val longTonalCard = XRayEntityCard(
            entityId = "dalinar",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Dalinar Kholin",
            aliases = listOf("Blackthorn"),
            firstBlockIndex = 0,
            latestBio = (1..25).joinToString(" ") { "DalinarSentence$it leads the Alethi armies." },
            timeline = emptyList(),
            lastSeenBlockIndex = 4,
        )

        var nonEInkMode by mutableStateOf(false)
        var card by mutableStateOf(shortCard)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                XRayEntityCardSheet(
                    card = card,
                    onDismiss = {},
                    nonEInkMode = nonEInkMode,
                )
            }
        }
        composeRule.waitForIdle()

        // Single-page E-Ink: no pager bar, no verticalScroll
        composeRule.onNodeWithText("Ancient honorspren bonded to Kaladin.").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty())
        assertTrue(
            composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Non-E-Ink mode with long card: scrollable and NO pager bar
        nonEInkMode = true
        card = longTonalCard
        composeRule.waitForIdle()
        assertFalse(
            composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("1 / ", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `paginateWordLookupContent splits long excerpt across pages while preserving bold and underline highlight spans`() {
        val env = captureMeasureEnv()
        val sectionLabelStyle = env.typography.sectionLabel
        val bodyStyle = env.typography.body
        val captionStyle = env.typography.caption
        val buttonStyle = env.typography.button
        val densityScale = env.densityScale
        val measurer = env.textMeasurer

        val prefix = (1..25).joinToString(" ") { "PrecedingContext$it" }
        val longSnippet = "$prefix Highstorm roared across the plateau."
        val matchStart = longSnippet.indexOf("Highstorm")
        val matchEnd = matchStart + "Highstorm".length
        val highlighted = buildAnnotatedString {
            append(longSnippet)
            addStyle(
                SpanStyle(
                    fontWeight = FontWeight.Bold,
                    textDecoration = TextDecoration.Underline,
                ),
                matchStart,
                matchEnd,
            )
        }
        val lookupPages = paginateWordLookupContent(
            state = WordLookupSheetState(
                docId = "book_1",
                tappedWord = "Highstorm",
                expandedPhrase = "Highstorm",
                globalCharOffset = 2000,
                priorExcerpts = listOf(
                    XRayMentionExcerpt(
                        blockIndex = 0,
                        globalCharOffset = 200,
                        chapterTitle = "Prologue",
                        snippet = longSnippet,
                        matchStartInSnippet = matchStart,
                        matchEndInSnippet = matchEnd,
                    ),
                ),
                hasApiKey = true,
                isOnline = true,
            ),
            highlightedExcerpts = listOf("Prologue" to highlighted),
            innerWidthPx = (292f * densityScale).toInt(),
            safePageHeightPx = (110f * densityScale).toInt(),
            itemGapPx = (10f * densityScale).toInt(),
            titleGapPx = (2f * densityScale).toInt(),
            dividerPx = 2,
            buttonMinHeightPx = (40f * densityScale).toInt(),
            buttonPadVPx = (16f * densityScale).toInt(),
            buttonPadHPx = (20f * densityScale).toInt(),
            boxPadPx = (20f * densityScale).toInt(),
            boxInnerGapPx = (4f * densityScale).toInt(),
            sectionLabelStyle = sectionLabelStyle,
            bodyStyle = bodyStyle,
            captionStyle = captionStyle,
            captionBoldStyle = captionStyle.copy(fontWeight = FontWeight.Bold),
            buttonStyle = buttonStyle,
            textMeasurer = measurer,
        )
        assertTrue(lookupPages.size >= 2)
        val matchedSlice = lookupPages.flatten()
            .filterIsInstance<WordLookupPageItem.ExcerptSlice>()
            .firstOrNull { it.snippet.text.contains("Highstorm") }
        assertNotNull("Expected Highstorm slice across pages", matchedSlice)
        val sliceText = matchedSlice!!.snippet.text
        val localStart = sliceText.indexOf("Highstorm")
        val matchingSpan = matchedSlice.snippet.spanStyles.firstOrNull {
            it.start <= localStart && it.end >= localStart + "Highstorm".length
        }
        assertNotNull("Expected preserved SpanStyle on Highstorm", matchingSpan)
        assertEquals(FontWeight.Bold, matchingSpan!!.item.fontWeight)
        assertEquals(TextDecoration.Underline, matchingSpan.item.textDecoration)
    }

    @Test
    fun `WordLookupSheet E-Ink pagination supports hosted blank-tap consumption, Explain with AI, and multi-page AI explanation`() {
        // Multi-page WordLookupSheet inside EInkAnimatedBottomSheet consumes blank taps,
        // allows tapping "Explain with AI", and paginates long multi-paragraph AI explanation.
        var dismissCount = 0
        var explainCalls = 0
        val manyExcerpts = (1..4).map { idx ->
            val snip = "Mention $idx: sheltered beneath the leeward stone before the Highstorm wall struck ridge $idx."
            val ms = snip.indexOf("Highstorm")
            XRayMentionExcerpt(
                blockIndex = idx,
                globalCharOffset = idx * 300,
                chapterTitle = "Chapter $idx",
                snippet = snip,
                matchStartInSnippet = ms,
                matchEndInSnippet = ms + "Highstorm".length,
            )
        }
        var sheetState by mutableStateOf<WordLookupSheetState?>(
            WordLookupSheetState(
                docId = "book_1",
                tappedWord = "Highstorm",
                expandedPhrase = "Highstorm",
                globalCharOffset = 4000,
                priorExcerpts = manyExcerpts,
                hasApiKey = true,
                isOnline = true,
            ),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkAnimatedBottomSheet(
                        visible = sheetState != null,
                        onDismiss = { dismissCount++ },
                    ) {
                        sheetState?.let { st ->
                            WordLookupSheet(
                                state = st,
                                onExplainOnline = {
                                    explainCalls++
                                    val p1 = (1..12).joinToString(" ") { "ExplainParaOne$it magical storm." }
                                    val p2 = (1..12).joinToString(" ") { "ExplainParaTwo$it infuses spheres." }
                                    sheetState = st.copy(onlineExplanation = "$p1\n\n$p2")
                                },
                                onDismiss = { dismissCount++ },
                                hostedInSheet = true,
                                nonEInkMode = false,
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // No vertical scroll in E-Ink mode
        assertTrue(
            composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithText("EARLIER MENTIONS").assertIsDisplayed()

        // Tapping header title area (inside hosted sheet) must NOT dismiss sheet
        val headerBounds = composeRule.onNodeWithText("Prior mentions in book").getBoundsInRoot()
        composeRule.onNodeWithText("Prior mentions in book").performTouchInput {
            down(Offset(centerX, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(0, dismissCount)
        assertTrue(headerBounds.height > 0.dp)

        // Navigate to Explain with AI (flip pages if not on page 1) and tap it
        var guard = 0
        while (composeRule.onAllNodesWithText("Explain with AI").fetchSemanticsNodes().isEmpty() && guard < 6) {
            composeRule.onNodeWithText("Next").performClick()
            composeRule.waitForIdle()
            guard++
        }
        composeRule.onNodeWithText("Explain with AI").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(1, explainCalls)

        // Navigate to AI EXPLANATION and trailing ExplainParaTwo text across pages
        var foundExpHeading = false
        var foundExpTail = false
        for (i in 0 until 8) {
            if (composeRule.onAllNodesWithText("AI EXPLANATION").fetchSemanticsNodes().isNotEmpty()) {
                foundExpHeading = true
            }
            if (composeRule.onAllNodesWithText("ExplainParaTwo12", substring = true).fetchSemanticsNodes().isNotEmpty()) {
                foundExpTail = true
                break
            }
            if (composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty()) break
            composeRule.onNodeWithText("Next").performClick()
            composeRule.waitForIdle()
        }
        assertTrue("Expected AI EXPLANATION heading", foundExpHeading)
        assertTrue("Expected trailing ExplainParaTwo12 across pages", foundExpTail)
    }

    @Test
    fun `tiny viewport and empty or blank bio and timeline never crash or infinite loop`() {
        val env = captureMeasureEnv()
        val tm = env.textMeasurer
        val sectionLabelStyle = env.typography.sectionLabel
        val bodyStyle = env.typography.body
        val captionStyle = env.typography.caption
        val headingStyle = env.typography.rowTitle
        val buttonStyle = env.typography.button

        // 1. Empty recap & tiny viewport
        val emptyRecap = paginateRecapItems(
            items = emptyList(),
            innerWidthPx = 4,
            safePageHeightPx = 4,
            gapPx = 10,
            headingGapPx = 4,
            buttonMinHeightPx = 40,
            buttonPadPx = 16,
            bodyStyle = bodyStyle,
            headingStyle = headingStyle,
            captionStyle = captionStyle,
            buttonStyle = buttonStyle,
            textMeasurer = tm,
        )
        assertEquals(listOf(emptyList<RecapBlockItem>()), emptyRecap)

        val tinyRecap = paginateRecapItems(
            items = listOf(
                RecapBlockItem.SectionText(heading = "Huge Heading", body = "Word1 Word2 Word3 Word4"),
                RecapBlockItem.OnlineAction(label = "Refine", enabled = true, hint = "Hint text", error = null),
            ),
            innerWidthPx = 10,
            safePageHeightPx = 10,
            gapPx = 10,
            headingGapPx = 4,
            buttonMinHeightPx = 40,
            buttonPadPx = 16,
            bodyStyle = bodyStyle,
            headingStyle = headingStyle,
            captionStyle = captionStyle,
            buttonStyle = buttonStyle,
            textMeasurer = tm,
        )
        assertTrue(tinyRecap.isNotEmpty())

        // 2. Empty/blank entity card bio & timeline + tiny viewport
        val emptyCard = XRayEntityCard(
            entityId = "empty",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Blank",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "   ",
            timeline = emptyList(),
            lastSeenBlockIndex = 0,
        )
        val emptyCardPages = paginateEntityCardContent(
            card = emptyCard,
            innerWidthPx = 10,
            safePageHeightPx = 10,
            itemGapPx = 10,
            headingGapPx = 4,
            titleGapPx = 2,
            dividerPx = 1,
            sectionLabelStyle = sectionLabelStyle,
            bodyStyle = bodyStyle,
            entryTitleStyle = captionStyle,
            textMeasurer = tm,
        )
        assertEquals(listOf(emptyList<EntityCardPageItem>()), emptyCardPages)

        val blankTimelineDetailCard = XRayEntityCard(
            entityId = "blank_detail",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Urithiru",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "Tower city",
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 1,
                    blockTitle = "Chapter 1",
                    bioSnapshot = "",
                    eventInBlock = "   ",
                ),
            ),
            lastSeenBlockIndex = 1,
        )
        val tinyCardPages = paginateEntityCardContent(
            card = blankTimelineDetailCard,
            innerWidthPx = 10,
            safePageHeightPx = 10,
            itemGapPx = 10,
            headingGapPx = 4,
            titleGapPx = 2,
            dividerPx = 1,
            sectionLabelStyle = sectionLabelStyle,
            bodyStyle = bodyStyle,
            entryTitleStyle = captionStyle,
            textMeasurer = tm,
        )
        assertTrue(tinyCardPages.isNotEmpty())
    }

    @Test
    fun `XRayEntityCardSheet renders blank card in tiny viewport without crashing`() {
        val emptyCard = XRayEntityCard(
            entityId = "empty",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Blank",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "   ",
            timeline = emptyList(),
            lastSeenBlockIndex = 0,
        )
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                Box(modifier = Modifier.size(width = 120.dp, height = 140.dp)) {
                    XRayEntityCardSheet(
                        card = emptyCard,
                        onDismiss = {},
                        nonEInkMode = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Blank").assertIsDisplayed()
    }

    @Test
    fun `paginateWordLookupContent reserves boxPadPx on multi-page ExplanationBox continuation pages`() {
        val env = captureMeasureEnv()
        val measurer = env.textMeasurer
        val sectionLabelStyle = env.typography.sectionLabel
        val bodyStyle = env.typography.body
        val captionStyle = env.typography.caption
        val buttonStyle = env.typography.button
        val densityScale = env.densityScale

        val innerWidthPx = (292f * densityScale).toInt()
        val boxPadPx = (20f * densityScale).toInt()
        val boxInnerGapPx = (4f * densityScale).toInt()
        val boxInnerWidth = (innerWidthPx - boxPadPx).coerceAtLeast(32)

        // Single long paragraph (no double-newline break) so continuation page hits firstLine > 0.
        val longSinglePara = (1..40).joinToString(" ") {
            "ExplanationSentence$it explains how stormlight behaves during a highstorm."
        }
        val lineHeightPx = kotlin.math.ceil(
            measurer.measure(
                text = AnnotatedString("Sample line"),
                style = bodyStyle,
                constraints = Constraints(maxWidth = boxInnerWidth),
            ).size.height.toFloat(),
        ).toInt()
        // Pick a budget large enough for ~5 lines + boxPadPx, so any missing boxPadPx would pack
        // an extra line and cause renderedHeight > safePageHeightPx.
        val safePageHeightPx = boxPadPx + lineHeightPx * 5

        val pages = paginateWordLookupContent(
            state = WordLookupSheetState(
                docId = "book_1",
                tappedWord = "Highstorm",
                expandedPhrase = "Highstorm",
                globalCharOffset = 2000,
                priorExcerpts = emptyList(),
                hasApiKey = true,
                isOnline = true,
                onlineExplanation = longSinglePara,
            ),
            highlightedExcerpts = emptyList(),
            innerWidthPx = innerWidthPx,
            safePageHeightPx = safePageHeightPx,
            itemGapPx = (10f * densityScale).toInt(),
            titleGapPx = (2f * densityScale).toInt(),
            dividerPx = 2,
            buttonMinHeightPx = (40f * densityScale).toInt(),
            buttonPadVPx = (16f * densityScale).toInt(),
            buttonPadHPx = (20f * densityScale).toInt(),
            boxPadPx = boxPadPx,
            boxInnerGapPx = boxInnerGapPx,
            sectionLabelStyle = sectionLabelStyle,
            bodyStyle = bodyStyle,
            captionStyle = captionStyle,
            captionBoldStyle = captionStyle.copy(fontWeight = FontWeight.Bold),
            buttonStyle = buttonStyle,
            textMeasurer = measurer,
        )

        val continuationBoxes = pages
            .flatMap { page -> page.filterIsInstance<WordLookupPageItem.ExplanationBox>() }
            .filter { it.heading == null }
        assertTrue(
            "Expected at least one continuation ExplanationBox page without heading",
            continuationBoxes.isNotEmpty(),
        )

        for (box in continuationBoxes) {
            var renderedHeight = boxPadPx
            box.paragraphs.forEachIndexed { idx, para ->
                if (idx > 0) renderedHeight += boxInnerGapPx
                renderedHeight += kotlin.math.ceil(
                    measurer.measure(
                        text = AnnotatedString(para),
                        style = bodyStyle,
                        constraints = Constraints(maxWidth = boxInnerWidth),
                    ).size.height.toFloat(),
                ).toInt()
            }
            assertTrue(
                "Continuation ExplanationBox height ($renderedHeight) exceeded budget ($safePageHeightPx)",
                renderedHeight <= safePageHeightPx,
            )
        }
    }

    @Test
    fun `hosted XRayEntityCardSheet subtracts navigationBars bottom inset from E-Ink pagination budget`() {
        val longBio = (1..26).joinToString(" ") {
            "NavInsetSentence$it Kaladin guards the chasm bridgehead through the storm."
        }
        val card = XRayEntityCard(
            entityId = "kaladin_nav",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin Stormblessed",
            aliases = listOf("Bridgeboy"),
            firstBlockIndex = 0,
            latestBio = longBio,
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 1,
                    blockTitle = "Chapter 1: Honor Is Dead",
                    bioSnapshot = "",
                    eventInBlock = "Survived the bridge run.",
                ),
            ),
            lastSeenBlockIndex = 1,
        )

        composeRule.setContent {
            val view = LocalView.current
            LaunchedEffect(view) {
                val insets = WindowInsetsCompat.Builder()
                    .setInsets(
                        WindowInsetsCompat.Type.navigationBars(),
                        Insets.of(0, 0, 0, 90), // 60dp at 1.5x density
                    )
                    .build()
                ViewCompat.setOnApplyWindowInsetsListener(view.rootView) { _, _ -> insets }
                ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
            }
            androidx.compose.runtime.CompositionLocalProvider(LocalKompaktViewportSpec provides null) {
                EInkTheme(nightMode = false, nonEInkMode = false) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        XRayEntityCardSheet(
                            card = card,
                            onDismiss = {},
                            hostedInSheet = true,
                            nonEInkMode = false,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val pagerBounds = composeRule.onNodeWithText("1 / ", substring = true).getBoundsInRoot()
        // Root height is 533dp; 60dp bottom nav inset means pager bar bottom must sit <= 473dp.
        assertTrue(
            "Expected pager bar bottom (${pagerBounds.bottom}) above 60dp nav bar (<= 473.dp)",
            pagerBounds.bottom <= 473.5.dp,
        )

        // Last line of page 1 bio text must not overlap or clip behind the pager bar
        val bioNode = composeRule.onNodeWithText("NavInsetSentence1", substring = true).fetchSemanticsNode()
        val bioBounds = bioNode.boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        bioNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertFalse(
            "Expected page 1 bio not to overflow vertically",
            layouts.first().didOverflowHeight,
        )
        assertTrue(
            "Expected page 1 bio bottom (${bioBounds.bottom}) above pager bar top (${pagerBounds.top * 1.5f})",
            bioBounds.bottom <= pagerBounds.top.value * 1.5f + 1f,
        )
    }

    @Test
    fun `paginateMatchPillPages fits single row without chevrons when narrow and packs multi-page chevrons plus oversized labels`() {
        val env = captureMeasureEnv()
        val tm = env.textMeasurer
        val captionBold = env.typography.caption.copy(fontWeight = FontWeight.Bold)
        val densityScale = env.densityScale
        val availWidthPx = (292f * densityScale).toInt()
        val chevronReservePx = (68f * densityScale).toInt()
        val padPx = (20f * densityScale).toInt()
        val gapPx = (6f * densityScale).toInt()

        // 1. Short labels fit in availableWidthPx on 1 page without chevrons
        val fitPages = paginateMatchPillPages(
            labels = listOf("Jari", "Pavitar"),
            availableWidthPx = availWidthPx,
            chevronReservePx = chevronReservePx,
            pillHorizontalPadPx = padPx,
            pillGapPx = gapPx,
            textStyle = captionBold,
            textMeasurer = tm,
        )
        assertEquals(listOf(listOf(0, 1)), fitPages)

        // 2. Many names overflow availableWidthPx and pack into multiple pages within chevron budget
        val overflowPages = paginateMatchPillPages(
            labels = listOf(
                "Dalinar Kholin",
                "Adolin Kholin",
                "Jasnah Kholin",
                "Navani Kholin",
                "Renarin Kholin",
            ),
            availableWidthPx = availWidthPx,
            chevronReservePx = chevronReservePx,
            pillHorizontalPadPx = padPx,
            pillGapPx = gapPx,
            textStyle = captionBold,
            textMeasurer = tm,
        )
        assertTrue("Expected >= 2 pill pages, got $overflowPages", overflowPages.size >= 2)
        assertEquals((0..4).toList(), overflowPages.flatten())

        // 3. Single oversized label exceeding budget still places 1 pill per page without looping
        val oversizedPages = paginateMatchPillPages(
            labels = listOf(
                "VeryLongSupercalifragilisticCharacterNameThatExceedsWidth",
                "Short",
            ),
            availableWidthPx = availWidthPx,
            chevronReservePx = chevronReservePx,
            pillHorizontalPadPx = padPx,
            pillGapPx = gapPx,
            textStyle = captionBold,
            textMeasurer = tm,
        )
        assertEquals(listOf(listOf(0), listOf(1)), oversizedPages)
    }
}
