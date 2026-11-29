package com.epod.eink.ui.components

import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAutofill
import androidx.compose.ui.platform.LocalAutofillTree
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlinx.coroutines.flow.drop

/**
 * Stable public autofill hint classification for [EInkTextField] without leaking Compose's
 * experimental autofill types onto callers.
 */
enum class EInkAutofillType {
    EmailAddress,
    Username,
    Password,
    NewUsername,
    NewPassword,
}

internal enum class AutofillSessionAction {
    NONE,
    REQUEST,
    CANCEL,
}

/**
 * Coordinates focus, non-empty window bounds, and disposal transitions so [Autofill] requests
 * only fire once positioned and never issue spurious exits on initial mount.
 */
internal class EInkAutofillSessionTracker {
    private var hasBounds = false
    private var isFocused = false

    var isSessionActive: Boolean = false
        private set

    fun onBoundsUpdated(hasValidBounds: Boolean): AutofillSessionAction {
        hasBounds = hasValidBounds
        if (hasBounds && isFocused && !isSessionActive) {
            isSessionActive = true
            return AutofillSessionAction.REQUEST
        }
        return AutofillSessionAction.NONE
    }

    fun onFocusChanged(focused: Boolean): AutofillSessionAction {
        isFocused = focused
        if (focused && !isSessionActive && hasBounds) {
            isSessionActive = true
            return AutofillSessionAction.REQUEST
        }
        if (!focused && isSessionActive) {
            isSessionActive = false
            return AutofillSessionAction.CANCEL
        }
        return AutofillSessionAction.NONE
    }

    fun onDispose(): AutofillSessionAction {
        hasBounds = false
        isFocused = false
        if (isSessionActive) {
            isSessionActive = false
            return AutofillSessionAction.CANCEL
        }
        return AutofillSessionAction.NONE
    }
}

internal fun sanitizeSingleLineAutofillText(raw: String): String =
    raw.replace("\r", "").replace("\n", "")

@OptIn(ExperimentalComposeUiApi::class)
internal fun EInkAutofillType.toComposeAutofillType(): AutofillType = when (this) {
    EInkAutofillType.EmailAddress -> AutofillType.EmailAddress
    EInkAutofillType.Username -> AutofillType.Username
    EInkAutofillType.Password -> AutofillType.Password
    EInkAutofillType.NewUsername -> AutofillType.NewUsername
    EInkAutofillType.NewPassword -> AutofillType.NewPassword
}

/**
 * Shared single-line E-Ink text field with horizontal scroll tracking, optional Android autofill
 * node registration, and static cursor drawing (suppresses Compose's 2 Hz cursor blink coroutine
 * via `Color.Unspecified`).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun EInkTextField(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    outputTransformation: OutputTransformation? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: KeyboardActionHandler? = null,
    autofillTypes: List<EInkAutofillType> = emptyList(),
    isPassword: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val scrollState = rememberScrollState()
    var isFocused by remember { mutableStateOf(false) }
    var textLayoutProvider by remember { mutableStateOf<(() -> TextLayoutResult?)?>(null) }

    val currentState by rememberUpdatedState(state)
    val composeAutofillTypes = remember(autofillTypes) {
        autofillTypes.map { it.toComposeAutofillType() }
    }

    val hasAutofill = composeAutofillTypes.isNotEmpty()
    val autofill = if (hasAutofill) LocalAutofill.current else null
    val autofillTree = if (hasAutofill) LocalAutofillTree.current else null
    val view = if (hasAutofill) LocalView.current else null
    val autofillManager = remember(view) {
        view?.context?.getSystemService(AutofillManager::class.java)
    }
    val autofillNode = remember(composeAutofillTypes) {
        if (composeAutofillTypes.isEmpty()) {
            null
        } else {
            AutofillNode(
                autofillTypes = composeAutofillTypes,
                onFill = { filled ->
                    currentState.setTextAndPlaceCursorAtEnd(sanitizeSingleLineAutofillText(filled))
                },
            )
        }
    }
    val sessionTracker = remember(autofillNode) {
        if (autofillNode == null) null else EInkAutofillSessionTracker()
    }

    if (autofillNode != null && autofillTree != null && sessionTracker != null) {
        DisposableEffect(autofillTree, autofill, autofillNode, sessionTracker) {
            autofillTree += autofillNode
            onDispose {
                if (sessionTracker.onDispose() == AutofillSessionAction.CANCEL) {
                    runCatching { autofill?.cancelAutofillForNode(autofillNode) }
                }
                autofillTree.children.remove(autofillNode.id)
            }
        }

        if (view != null) {
            LaunchedEffect(state, autofillManager, view, autofillNode) {
                snapshotFlow { state.text.toString() }
                    .drop(1)
                    .collect { text ->
                        if (autofillManager != null) {
                            runCatching {
                                if (autofillManager.isEnabled) {
                                    autofillManager.notifyValueChanged(
                                        view,
                                        autofillNode.id,
                                        AutofillValue.forText(text),
                                    )
                                }
                            }
                        }
                    }
            }
        }
    }

    BasicTextField(
        state = state,
        lineLimits = TextFieldLineLimits.SingleLine,
        scrollState = scrollState,
        textStyle = EInkTypography.body.copy(color = colors.ink),
        // Color.Unspecified suppresses Compose Foundation's 2 Hz cursor blink coroutine on E-Ink
        cursorBrush = SolidColor(if (style.useNativeCursorBlink) colors.accent else Color.Unspecified),
        outputTransformation = outputTransformation,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onKeyboardAction,
        onTextLayout = { getResult -> textLayoutProvider = getResult },
        decorator = { innerTextField ->
            val borderWidth = if (isFocused && style.isTonal) 2.dp else style.controlBorderWidth
            val borderColor = if (isFocused && style.isTonal) colors.accent else colors.border
            val cursorModifier = if (!style.useNativeCursorBlink) {
                Modifier
                    .fillMaxWidth()
                    .drawWithContent {
                        drawContent()
                        if (isFocused) {
                            val layout = textLayoutProvider?.invoke()
                            val cursorWidthPx = 2.dp.toPx()
                            if (layout != null && state.selection.collapsed) {
                                val len = layout.layoutInput.text.length
                                val offset = state.selection.start.coerceIn(0, len)
                                val rect = layout.getCursorRect(offset)
                                val x = (rect.left - scrollState.value)
                                    .coerceIn(0f, (size.width - cursorWidthPx).coerceAtLeast(0f))
                                drawRect(
                                    color = colors.ink,
                                    topLeft = Offset(x, rect.top),
                                    size = Size(cursorWidthPx, (rect.bottom - rect.top).coerceAtLeast(1f)),
                                )
                            } else if (layout == null) {
                                drawRect(
                                    color = colors.ink,
                                    topLeft = Offset(0f, 0f),
                                    size = Size(cursorWidthPx, size.height),
                                )
                            }
                        }
                    }
            } else {
                Modifier.fillMaxWidth()
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(EInkButtonShape)
                    .background(colors.surface, EInkButtonShape)
                    .border(width = borderWidth, color = borderColor, shape = EInkButtonShape)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(modifier = cursorModifier) {
                    innerTextField()
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (autofillNode != null && sessionTracker != null) {
                    Modifier.onGloballyPositioned { coordinates ->
                        if (coordinates.isAttached) {
                            val bounds = coordinates.boundsInWindow()
                            autofillNode.boundingBox = bounds
                            val hasValidBounds = bounds.width > 0f && bounds.height > 0f
                            if (sessionTracker.onBoundsUpdated(hasValidBounds) == AutofillSessionAction.REQUEST) {
                                runCatching { autofill?.requestAutofillForNode(autofillNode) }
                            }
                        }
                    }
                } else {
                    Modifier
                },
            )
            .then(
                if (contentDescription != null || isPassword) {
                    Modifier.semantics {
                        if (contentDescription != null) {
                            this.contentDescription = contentDescription
                        }
                        if (isPassword) {
                            password()
                        }
                    }
                } else {
                    Modifier
                },
            )
            .onFocusChanged { focusState ->
                isFocused = focusState.isFocused
                if (autofillNode != null && sessionTracker != null) {
                    when (sessionTracker.onFocusChanged(focusState.isFocused)) {
                        AutofillSessionAction.REQUEST ->
                            runCatching { autofill?.requestAutofillForNode(autofillNode) }
                        AutofillSessionAction.CANCEL ->
                            runCatching { autofill?.cancelAutofillForNode(autofillNode) }
                        AutofillSessionAction.NONE -> Unit
                    }
                }
            },
    )
}

/**
 * Masked password input row pairing [EInkTextField] (`\u2022` masking when hidden) with a
 * Show/Hide [EInkButton] toggle.
 */
@Composable
fun EInkPasswordFieldRow(
    state: TextFieldState,
    contentDescription: String,
    modifier: Modifier = Modifier,
    onSubmit: (() -> Unit)? = null,
    imeAction: ImeAction = ImeAction.Done,
    autofillTypes: List<EInkAutofillType> = listOf(EInkAutofillType.Password),
) {
    var passwordVisible by remember { mutableStateOf(false) }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EInkTextField(
            state = state,
            contentDescription = contentDescription,
            outputTransformation = if (passwordVisible) {
                null
            } else {
                OutputTransformation {
                    for (i in 0 until length) {
                        replace(i, i + 1, "\u2022")
                    }
                }
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = imeAction,
            ),
            onKeyboardAction = onSubmit?.let { action -> KeyboardActionHandler { action() } },
            autofillTypes = autofillTypes,
            isPassword = !passwordVisible,
            modifier = Modifier.weight(1f),
        )
        EInkButton(
            text = if (passwordVisible) "Hide" else "Show",
            onClick = { passwordVisible = !passwordVisible },
            minHeight = 48.dp,
            contentDescription = if (passwordVisible) "Hide password" else "Show password",
            modifier = Modifier.defaultMinSize(minWidth = 64.dp),
        )
    }
}

/**
 * Convenience overload of [EInkPasswordFieldRow] managing an internal [TextFieldState] seeded from
 * [initialPassword] and notifying [onPasswordChanged] on edits.
 */
@Composable
fun EInkPasswordFieldRow(
    initialPassword: String,
    contentDescription: String,
    onPasswordChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    imeAction: ImeAction = ImeAction.Done,
    autofillTypes: List<EInkAutofillType> = listOf(EInkAutofillType.Password),
) {
    val passwordState = rememberTextFieldState(initialText = initialPassword)
    val latestOnPasswordChanged by rememberUpdatedState(onPasswordChanged)

    LaunchedEffect(passwordState) {
        snapshotFlow { passwordState.text.toString() }
            .drop(1)
            .collect { latestOnPasswordChanged(it) }
    }

    EInkPasswordFieldRow(
        state = passwordState,
        contentDescription = contentDescription,
        modifier = modifier,
        onSubmit = onSubmit,
        imeAction = imeAction,
        autofillTypes = autofillTypes,
    )
}
