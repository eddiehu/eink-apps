package com.epod.reader.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.ui.screens.RemoteProgressSyncSheet
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.ui.state.RemoteProgressSyncSheetState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class RemoteProgressSyncSheetUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun remoteProgressSyncSheet_rendersDetailsAndTriggersJumpAndDismissAt140Scale() {
        var jumpClicks = 0
        var dismissClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.fillMaxSize()) {
                    RemoteProgressSyncSheet(
                        state = RemoteProgressSyncSheetState(
                            docId = "book_1",
                            currentProgress = 0.14f,
                            remoteProgress = 0.42f,
                            currentChapterTitle = "Chapter 3: The Long Road",
                            targetChapterTitle = "Chapter 8: Across the Northern Sea",
                        ),
                        onJumpToRemoteProgress = { jumpClicks++ },
                        onDismiss = { dismissClicks++ },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Sync Reading Position").assertIsDisplayed()
        composeRule.onNodeWithText("Further ahead on another device").assertIsDisplayed()
        composeRule.onNodeWithText("14%").assertIsDisplayed()
        composeRule.onNodeWithText("42%").assertIsDisplayed()
        composeRule.onNodeWithText("Chapter 3: The Long Road").assertIsDisplayed()
        composeRule.onNodeWithText("Chapter 8: Across the Northern Sea").assertIsDisplayed()

        composeRule.onNodeWithText("Jump to 42%").assertIsDisplayed().performClick()
        assertEquals(1, jumpClicks)

        composeRule.onNodeWithText("Stay Here").assertIsDisplayed().performClick()
        assertEquals(1, dismissClicks)
    }

    @Test
    fun remoteProgressSyncSheet_rendersCleanlyInTonalModeWithoutChapters() {
        var jumpClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100) {
                Box(modifier = Modifier.fillMaxSize()) {
                    RemoteProgressSyncSheet(
                        state = RemoteProgressSyncSheetState(
                            docId = "book_2",
                            currentProgress = 0.421f,
                            remoteProgress = 0.424f,
                        ),
                        onJumpToRemoteProgress = { jumpClicks++ },
                        onDismiss = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText("42.1%").assertIsDisplayed()
        composeRule.onNodeWithText("42.4%").assertIsDisplayed()
        composeRule.onNodeWithText("Jump to 42.4%").assertIsDisplayed().performClick()
        assertEquals(1, jumpClicks)
    }
}
