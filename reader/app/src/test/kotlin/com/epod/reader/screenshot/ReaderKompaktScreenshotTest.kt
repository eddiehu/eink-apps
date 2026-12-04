package com.epod.reader.screenshot

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.prewarmComposeFontFamily
import com.epod.reader.ui.components.HomeFaviconBadgeEInkDayPreview
import com.epod.reader.ui.components.HomeFaviconBadgeEInkNightPreview
import com.epod.reader.ui.components.HomeFaviconBadgeNavyDarkPreview
import com.epod.reader.ui.components.HomeFaviconBadgeSepiaLargeFontPreview
import com.epod.reader.ui.components.ReaderInlineTableKompaktPreview
import com.epod.reader.ui.components.ReaderSocialEmbedCardKompaktPreview
import com.epod.reader.ui.screens.AccountsKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkDayKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkNightKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageNavyDarkKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageSepiaLargeFontKompaktPreview
import com.epod.reader.ui.screens.BookDetailsSheetKompaktPreview
import com.epod.reader.ui.screens.BooksContinueReadingHomeKompaktPreview
import com.epod.reader.ui.screens.BooksListContinueReadingKompaktPreview
import com.epod.reader.ui.screens.BooksSixRowListPageKompaktPreview
import com.epod.reader.ui.screens.BooksSortAndViewSheetKompaktPreview
import com.epod.reader.ui.screens.BooksTwoByTwoGridPageKompaktPreview
import com.epod.reader.ui.screens.ConnectFeedbinKompaktPreview
import com.epod.reader.ui.screens.ConnectGReaderKompaktPreview
import com.epod.reader.ui.screens.ConnectReadwiseKompaktPreview
import com.epod.reader.ui.screens.ConnectReadwiseMismatchKompaktPreview
import com.epod.reader.ui.screens.FinalPageInlineActionBarKompaktPreview
import com.epod.reader.ui.screens.HomeArchiveInlineActionsLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.HomeFeedInlineActionsEInkDayKompaktPreview
import com.epod.reader.ui.screens.HomeFeedInlineActionsEInkNightKompaktPreview
import com.epod.reader.ui.screens.HomeLaterInlineActionsSepiaKompaktPreview
import com.epod.reader.ui.screens.LaterContinueReadingHomeKompaktPreview
import com.epod.reader.ui.screens.LaterContinueReadingLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.ReaderFootnoteBoxEInkKompaktPreview
import com.epod.reader.ui.screens.ReaderFootnoteBoxNonEInkDarkKompaktPreview
import com.epod.reader.ui.screens.ReaderLinkActionSheetKompaktPreview
import com.epod.reader.ui.screens.ReaderTableViewerDayEInkPreview
import com.epod.reader.ui.screens.ReaderTableViewerNonEInkDarkPreview
import com.epod.reader.ui.screens.ReaderTopOverlayBarBookStatusKompaktPreview
import com.epod.reader.ui.screens.ReaderTopOverlayBarConfirmKompaktPreview
import com.epod.reader.ui.screens.ReaderTopOverlayBarFeedSixActionsKompaktPreview
import com.epod.reader.ui.screens.UnconfiguredFeedHomeKompaktPreview
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderKompaktScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var previousLocale: Locale
    private lateinit var previousTimeZone: TimeZone

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        previousTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        for (font in EInkFontCatalog.bundledFonts) {
            prewarmComposeFontFamily(
                family = font,
                preferredWeight = EInkFontWeight.REGULAR,
                context = context,
            )
            if (font.supportsMedium) {
                prewarmComposeFontFamily(
                    family = font,
                    preferredWeight = EInkFontWeight.MEDIUM,
                    context = context,
                )
            }
        }
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
        TimeZone.setDefault(previousTimeZone)
    }

    private fun captureFullScreen(content: @Composable () -> Unit) {
        composeRule.setContent(content)
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    private fun captureSized(heightDp: Int, content: @Composable () -> Unit) {
        composeRule.setContent {
            Box(
                modifier = Modifier
                    .size(width = 320.dp, height = heightDp.dp)
                    .testTag(CAPTURE_TAG),
            ) {
                content()
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CAPTURE_TAG, useUnmergedTree = true).captureRoboImage()
    }

    private fun captureWrapped(content: @Composable () -> Unit) {
        composeRule.setContent {
            Box(
                modifier = Modifier
                    .wrapContentSize()
                    .testTag(CAPTURE_TAG),
            ) {
                content()
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CAPTURE_TAG, useUnmergedTree = true).captureRoboImage()
    }

    @Test
    fun readerInlineTableKompakt() = captureFullScreen {
        ReaderInlineTableKompaktPreview()
    }

    @Test
    fun readerSocialEmbedCardKompakt() = captureFullScreen {
        ReaderSocialEmbedCardKompaktPreview()
    }

    @Test
    fun homeFaviconBadgeEInkDay() = captureWrapped {
        HomeFaviconBadgeEInkDayPreview()
    }

    @Test
    fun homeFaviconBadgeEInkNight() = captureWrapped {
        HomeFaviconBadgeEInkNightPreview()
    }

    @Test
    fun homeFaviconBadgeSepiaLargeFont() = captureWrapped {
        HomeFaviconBadgeSepiaLargeFontPreview()
    }

    @Test
    fun homeFaviconBadgeNavyDark() = captureWrapped {
        HomeFaviconBadgeNavyDarkPreview()
    }

    @Test
    fun bookDetailsSheetKompakt() = captureFullScreen {
        BookDetailsSheetKompaktPreview()
    }

    @Test
    fun booksSixRowListPageKompakt() = captureSized(heightDp = 437) {
        BooksSixRowListPageKompaktPreview()
    }

    @Test
    fun booksTwoByTwoGridPageKompakt() = captureSized(heightDp = 437) {
        BooksTwoByTwoGridPageKompaktPreview()
    }

    @Test
    fun articleRowPageEInkDayKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageEInkDayKompaktPreview()
    }

    @Test
    fun articleRowPageEInkNightKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageEInkNightKompaktPreview()
    }

    @Test
    fun articleRowPageSepiaLargeFontKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageSepiaLargeFontKompaktPreview()
    }

    @Test
    fun articleRowPageNavyDarkKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageNavyDarkKompaktPreview()
    }

    @Test
    fun articleRowPageEInkLargeUiFontKompakt() = captureSized(heightDp = 413) {
        ArticleRowPageEInkLargeUiFontKompaktPreview()
    }

    @Test
    fun readerTableViewerDayEInk() = captureFullScreen {
        ReaderTableViewerDayEInkPreview()
    }

    @Test
    fun readerTableViewerNonEInkDark() = captureFullScreen {
        ReaderTableViewerNonEInkDarkPreview()
    }

    @Test
    fun connectReadwiseKompakt() = captureFullScreen {
        ConnectReadwiseKompaktPreview()
    }

    @Test
    fun connectFeedbinKompakt() = captureFullScreen {
        ConnectFeedbinKompaktPreview()
    }

    @Test
    fun connectGReaderKompakt() = captureFullScreen {
        ConnectGReaderKompaktPreview()
    }

    @Test
    fun connectReadwiseMismatchKompakt() = captureFullScreen {
        ConnectReadwiseMismatchKompaktPreview()
    }

    @Test
    fun readerFootnoteBoxEInkKompakt() = captureFullScreen {
        ReaderFootnoteBoxEInkKompaktPreview()
    }

    @Test
    fun readerFootnoteBoxNonEInkDarkKompakt() = captureFullScreen {
        ReaderFootnoteBoxNonEInkDarkKompaktPreview()
    }

    @Test
    fun accountsKompakt() = captureFullScreen {
        AccountsKompaktPreview()
    }

    @Test
    fun finalPageInlineActionBarKompakt() = captureSized(heightDp = 320) {
        FinalPageInlineActionBarKompaktPreview()
    }

    @Test
    fun readerTopOverlayBarFeedSixActionsKompakt() = captureSized(heightDp = 56) {
        ReaderTopOverlayBarFeedSixActionsKompaktPreview()
    }

    @Test
    fun readerTopOverlayBarBookStatusKompakt() = captureSized(heightDp = 56) {
        ReaderTopOverlayBarBookStatusKompaktPreview()
    }

    @Test
    fun readerTopOverlayBarConfirmKompakt() = captureSized(heightDp = 56) {
        ReaderTopOverlayBarConfirmKompaktPreview()
    }

    @Test
    fun readerLinkActionSheetKompakt() = captureFullScreen {
        ReaderLinkActionSheetKompaktPreview()
    }

    @Test
    fun booksSortAndViewSheetKompakt() = captureFullScreen {
        BooksSortAndViewSheetKompaktPreview()
    }

    @Test
    fun booksContinueReadingHomeKompakt() = captureFullScreen {
        BooksContinueReadingHomeKompaktPreview()
    }

    @Test
    fun booksListContinueReadingKompakt() = captureFullScreen {
        BooksListContinueReadingKompaktPreview()
    }

    @Test
    fun laterContinueReadingHomeKompakt() = captureFullScreen {
        LaterContinueReadingHomeKompaktPreview()
    }

    @Test
    fun laterContinueReadingLargeUiFontKompakt() = captureFullScreen {
        LaterContinueReadingLargeUiFontKompaktPreview()
    }

    @Test
    fun unconfiguredFeedHomeKompakt() = captureFullScreen {
        UnconfiguredFeedHomeKompaktPreview()
    }

    @Test
    fun homeFeedInlineActionsEInkDayKompakt() = captureFullScreen {
        HomeFeedInlineActionsEInkDayKompaktPreview()
    }

    @Test
    fun homeFeedInlineActionsEInkNightKompakt() = captureFullScreen {
        HomeFeedInlineActionsEInkNightKompaktPreview()
    }

    @Test
    fun homeLaterInlineActionsSepiaKompakt() = captureFullScreen {
        HomeLaterInlineActionsSepiaKompaktPreview()
    }

    @Test
    fun homeArchiveInlineActionsLargeUiFontKompakt() = captureFullScreen {
        HomeArchiveInlineActionsLargeUiFontKompaktPreview()
    }

    private companion object {
        const val CAPTURE_TAG = "screenshot_target"
    }
}
