package com.epod.reader.ui

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderShareSheetState
import com.epod.reader.ui.components.tryShareArticleUrl
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.ReaderShareActionSheet
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderMinifluxUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    @Test
    fun `FormattingSheet shows Auto Full Text toggle for Miniflux feed, disables while busy, and hides on books`() {
        var isBook by mutableStateOf(false)
        var showAutoFullText by mutableStateOf(true)
        var autoFullTextEnabled by mutableStateOf(false)
        var autoFullTextBusy by mutableStateOf(false)
        val toggles = mutableListOf<Boolean>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkPickerHost {
                    FormattingSheet(
                        formatting = ReaderFormatting(),
                        nightModeSetting = NightModeSetting.OFF,
                        isBook = isBook,
                        showFeedAutoFullText = showAutoFullText,
                        feedAutoFullTextEnabled = autoFullTextEnabled,
                        feedAutoFullTextBusy = autoFullTextBusy,
                        feedAutoFullTextSourceName = "Lobsters",
                        onSetFeedAutoFullText = {
                            toggles += it
                            autoFullTextEnabled = it
                        },
                        onSetFontSizeSp = {},
                        onSetLineHeightMultiplier = {},
                        onSetHorizontalMarginDp = {},
                        onSetVerticalMarginDp = {},
                        onSetJustified = {},
                        onSetNightModeSetting = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Auto Full Text").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Lobsters").assertIsDisplayed()
        val toggleNode = composeRule.onNodeWithContentDescription("Always fetch full text for Lobsters")
        toggleNode.assertIsEnabled()
        toggleNode.performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(true), toggles)

        // Busy state disables the switch
        autoFullTextBusy = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Always fetch full text for Lobsters").assertIsNotEnabled()

        // Book mode hides the row even if showFeedAutoFullText was true
        autoFullTextBusy = false
        isBook = true
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Auto Full Text").fetchSemanticsNodes().isEmpty())

        // Non-book with showFeedAutoFullText = false hides the row
        isBook = false
        showAutoFullText = false
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Auto Full Text").fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h533dp-hdpi", application = Application::class)
    fun `FormattingSheet shows Auto Full Text toggle cleanly in two-column layout`() {
        val toggles = mutableListOf<Boolean>()
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkPickerHost {
                    Box(modifier = Modifier.width(640.dp)) {
                        FormattingSheet(
                            formatting = ReaderFormatting(),
                            nightModeSetting = NightModeSetting.OFF,
                            isBook = false,
                            showFeedAutoFullText = true,
                            feedAutoFullTextEnabled = true,
                            feedAutoFullTextBusy = false,
                            feedAutoFullTextSourceName = "Example Feed",
                            onSetFeedAutoFullText = { toggles += it },
                            onSetFontSizeSp = {},
                            onSetLineHeightMultiplier = {},
                            onSetHorizontalMarginDp = {},
                            onSetVerticalMarginDp = {},
                            onSetJustified = {},
                            onSetNightModeSetting = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Auto Full Text").assertIsDisplayed()
        composeRule.onNodeWithText("Example Feed").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Always fetch full text for Example Feed")
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(false), toggles)
    }

    @Test
    fun `ReaderShareActionSheet renders unshared, shared, busy, and error states cleanly`() {
        var sheetState by mutableStateOf(
            ReaderShareSheetState(
                docId = "mf_1:401",
                title = "E-Ink Typography Notes",
                originalUrl = "https://blog.example.com/eink",
                publicShareUrl = null,
            ),
        )
        var originalClicks = 0
        var publicClicks = 0
        val copiedUrls = mutableListOf<String>()
        var revokeClicks = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                ReaderShareActionSheet(
                    state = sheetState,
                    onShareOriginal = { originalClicks++ },
                    onSharePublicLink = { publicClicks++ },
                    onCopyPublicLink = { copiedUrls += it },
                    onRevokePublicLink = { revokeClicks++ },
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()

        // 1. Unshared state with original URL
        composeRule.onNodeWithText("Share").assertIsDisplayed()
        composeRule.onNodeWithText("E-Ink Typography Notes").assertIsDisplayed()
        composeRule.onNodeWithText("Share Original Link").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.onNodeWithText("Share Miniflux Link").assertIsDisplayed().assertIsEnabled().performClick()
        assertTrue(composeRule.onAllNodesWithText("Copy Miniflux Link").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Revoke Miniflux Link").fetchSemanticsNodes().isEmpty())
        assertEquals(1, originalClicks)
        assertEquals(1, publicClicks)

        // 2. Shared state without original URL -> hides Original, shows URL preview + Copy + Revoke
        sheetState = sheetState.copy(
            originalUrl = null,
            publicShareUrl = "https://reader.miniflux.app/share/abc123",
        )
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Share Original Link").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("https://reader.miniflux.app/share/abc123").assertIsDisplayed()
        composeRule.onNodeWithText("Copy Miniflux Link").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Revoke Miniflux Link").assertIsDisplayed().performClick()
        assertEquals(listOf("https://reader.miniflux.app/share/abc123"), copiedUrls)
        assertEquals(1, revokeClicks)

        // 3. Busy creating state -> disables actions and updates label
        sheetState = sheetState.copy(
            originalUrl = "https://blog.example.com/eink",
            publicShareUrl = null,
            isCreatingLink = true,
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Share Original Link").assertIsNotEnabled()
        composeRule.onNodeWithText("Creating Miniflux Link\u2026").assertIsDisplayed().assertIsNotEnabled()

        // 4. Error state renders inline error message
        sheetState = sheetState.copy(
            isCreatingLink = false,
            errorMessage = "Miniflux server requires v2.3.6+ for public share links.",
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Miniflux server requires v2.3.6+ for public share links.").assertIsDisplayed()

        // 5. Busy revoking state -> disables all buttons and updates revoke label
        sheetState = sheetState.copy(
            publicShareUrl = "https://reader.miniflux.app/share/abc123",
            isRevokingLink = true,
            errorMessage = null,
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Share Original Link").assertIsNotEnabled()
        composeRule.onNodeWithText("Share Miniflux Link").assertIsNotEnabled()
        composeRule.onNodeWithText("Copy Miniflux Link").assertIsNotEnabled()
        composeRule.onNodeWithText("Revoking Miniflux Link\u2026").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun `ReaderShareActionSheet renders cleanly in tonal nonEInkMode`() {
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                ReaderShareActionSheet(
                    state = ReaderShareSheetState(
                        docId = "mf_1:401",
                        title = "Tonal Share Sheet",
                        originalUrl = "https://blog.example.com/eink",
                        publicShareUrl = "https://reader.miniflux.app/share/tonal123",
                    ),
                    onShareOriginal = {},
                    onSharePublicLink = {},
                    onCopyPublicLink = {},
                    onRevokePublicLink = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Share").assertIsDisplayed()
        composeRule.onNodeWithText("Tonal Share Sheet").assertIsDisplayed()
        composeRule.onNodeWithText("https://reader.miniflux.app/share/tonal123").assertIsDisplayed()
        composeRule.onNodeWithText("Share Original Link").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Share Miniflux Link").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Copy Miniflux Link").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Revoke Miniflux Link").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun `tryShareArticleUrl checks ACTION_SEND activity availability before chooser`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val shareProbe = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
        }

        // 0 ACTION_SEND activities registered -> returns false without launching chooser
        assertFalse(tryShareArticleUrl(app, "Sample Article", "https://example.com/article"))
        assertEquals(null, Shadows.shadowOf(app).nextStartedActivity)

        // Register >=1 ACTION_SEND text/plain activity -> returns true and starts chooser
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.example.sharetarget"
                name = "com.example.sharetarget.ShareActivity"
                exported = true
            }
        }
        shadowPm.addResolveInfoForIntent(shareProbe, resolveInfo)

        assertTrue(tryShareArticleUrl(app, "Sample Article", "https://example.com/article"))
        val launched = Shadows.shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_CHOOSER, launched.action)
    }

    @Test
    fun `ReaderTopOverlayBar shows Share button when onShare provided even without sourceUrl`() {
        var shareClicks = 0
        var provideShare by mutableStateOf(true)
        val docWithoutOriginalUrl = ReaderDocumentEntity(
            id = "mf_1:777",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = "mf_1",
            remoteId = "777",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "URL-less Miniflux Item",
            sourceUrl = null,
        )

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkPickerHost {
                    ReaderTopOverlayBar(
                        doc = docWithoutOriginalUrl,
                        hasToc = false,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        onBack = {},
                        onShare = if (provideShare) ({ shareClicks++ }) else null,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Share article").assertIsDisplayed().performClick()
        assertEquals(1, shareClicks)

        provideShare = false
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithContentDescription("Share article").fetchSemanticsNodes().isEmpty())
    }
}
