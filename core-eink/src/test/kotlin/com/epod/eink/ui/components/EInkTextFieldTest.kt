package com.epod.eink.ui.components

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillTree
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.text.TextRange
import com.epod.eink.ui.theme.resolveEInkStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalComposeUiApi::class)
class EInkTextFieldTest {

    @Test
    fun `EInkAutofillType maps all entries to Compose AutofillType`() {
        assertEquals(AutofillType.EmailAddress, EInkAutofillType.EmailAddress.toComposeAutofillType())
        assertEquals(AutofillType.Username, EInkAutofillType.Username.toComposeAutofillType())
        assertEquals(AutofillType.Password, EInkAutofillType.Password.toComposeAutofillType())
        assertEquals(AutofillType.NewUsername, EInkAutofillType.NewUsername.toComposeAutofillType())
        assertEquals(AutofillType.NewPassword, EInkAutofillType.NewPassword.toComposeAutofillType())
    }

    @Test
    fun `sanitizeSingleLineAutofillText strips line breaks and preserves password whitespace`() {
        assertEquals("user@example.com", sanitizeSingleLineAutofillText("user@example.com"))
        assertEquals(" pass word ! ", sanitizeSingleLineAutofillText(" pass word ! "))
        assertEquals(" secret with spaces ", sanitizeSingleLineAutofillText(" secret\r\n with\n spaces\r "))
        assertEquals("ab", sanitizeSingleLineAutofillText("a\r\nb"))
    }

    @Test
    fun `EInkAutofillSessionTracker handles normal focus, deferred bounds, and clean disposal`() {
        val tracker = EInkAutofillSessionTracker()

        // Initial focus-false callback at composition mount must never emit CANCEL
        assertEquals(AutofillSessionAction.NONE, tracker.onFocusChanged(false))
        assertFalse(tracker.isSessionActive)

        // Normal flow: positioned first, then focused -> REQUEST once, then CANCEL on blur
        assertEquals(AutofillSessionAction.NONE, tracker.onBoundsUpdated(hasValidBounds = true))
        assertEquals(AutofillSessionAction.REQUEST, tracker.onFocusChanged(true))
        assertTrue(tracker.isSessionActive)
        assertEquals(AutofillSessionAction.NONE, tracker.onFocusChanged(true))
        assertEquals(AutofillSessionAction.NONE, tracker.onBoundsUpdated(hasValidBounds = true))
        assertEquals(AutofillSessionAction.CANCEL, tracker.onFocusChanged(false))
        assertFalse(tracker.isSessionActive)
        assertEquals(AutofillSessionAction.NONE, tracker.onFocusChanged(false))

        // Focus before valid layout bounds -> defers REQUEST until valid bounds arrive
        assertEquals(AutofillSessionAction.NONE, tracker.onBoundsUpdated(hasValidBounds = false))
        assertEquals(AutofillSessionAction.NONE, tracker.onFocusChanged(true))
        assertFalse(tracker.isSessionActive)
        assertEquals(AutofillSessionAction.NONE, tracker.onBoundsUpdated(hasValidBounds = false))
        assertEquals(AutofillSessionAction.REQUEST, tracker.onBoundsUpdated(hasValidBounds = true))
        assertTrue(tracker.isSessionActive)

        // Disposal while active emits CANCEL once
        assertEquals(AutofillSessionAction.CANCEL, tracker.onDispose())
        assertFalse(tracker.isSessionActive)
        assertEquals(AutofillSessionAction.NONE, tracker.onDispose())
    }

    @Test
    fun `AutofillTree performAutofill updates TextFieldState and ignores removed node`() {
        val state = TextFieldState("old")
        val tree = AutofillTree()
        val node = AutofillNode(
            autofillTypes = listOf(EInkAutofillType.Password.toComposeAutofillType()),
            onFill = { filled ->
                state.setTextAndPlaceCursorAtEnd(sanitizeSingleLineAutofillText(filled))
            },
        )
        tree += node

        tree.performAutofill(node.id, "new\nsecret pass")
        assertEquals("newsecret pass", state.text.toString())
        assertEquals(TextRange("newsecret pass".length), state.selection)

        tree.children.remove(node.id)
        tree.performAutofill(node.id, "should-not-apply")
        assertEquals("newsecret pass", state.text.toString())
    }

    @Test
    fun `resolveEInkStyle enables native cursor blink only in Non E-Ink mode`() {
        val strictStyle = resolveEInkStyle(nonEInkMode = false)
        assertFalse(strictStyle.useNativeCursorBlink)
        assertEquals(2f, strictStyle.controlBorderWidth.value, 0.001f)

        val tonalStyle = resolveEInkStyle(nonEInkMode = true)
        assertTrue(tonalStyle.useNativeCursorBlink)
        assertEquals(1f, tonalStyle.controlBorderWidth.value, 0.001f)
    }
}
