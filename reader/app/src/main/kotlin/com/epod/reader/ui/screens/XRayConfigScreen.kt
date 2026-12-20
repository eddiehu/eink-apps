package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPasswordFieldRow
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.XRayCacheStats
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.data.XRayModelPresetKind
import com.epod.reader.data.validateGeminiModelId
import com.epod.reader.ui.XRayConfigTestStatus
import com.epod.reader.ui.components.EInkFormatters
import kotlinx.coroutines.flow.drop

@Composable
fun XRayConfigScreen(
    hasApiKey: Boolean,
    apiKeyInput: String,
    modelId: String,
    autoIndexOnWifi: Boolean,
    testStatus: XRayConfigTestStatus,
    cacheStats: XRayCacheStats?,
    isClearingAllData: Boolean,
    onApiKeyInputChanged: (String) -> Unit,
    onSaveApiKey: () -> Unit,
    onClearApiKey: () -> Unit,
    onTestApiKey: () -> Unit,
    onSelectModelPreset: (XRayModelPresetKind) -> Unit,
    onApplyCustomModelId: (String) -> Boolean,
    onSetAutoIndexOnWifi: (Boolean) -> Unit,
    onClearAllData: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val activePreset = XRayModelCatalog.presetKindFor(modelId)
    var showCustomInput by remember(activePreset) {
        mutableStateOf(activePreset == XRayModelPresetKind.CUSTOM)
    }
    var customModelError by remember(modelId) { mutableStateOf<String?>(null) }
    var confirmClearAll by remember { mutableStateOf(false) }

    val apiKeyFieldState = remember { TextFieldState(initialText = apiKeyInput) }
    LaunchedEffect(apiKeyInput) {
        if (apiKeyFieldState.text.toString() != apiKeyInput) {
            apiKeyFieldState.setTextAndPlaceCursorAtEnd(apiKeyInput)
        }
    }
    LaunchedEffect(apiKeyFieldState) {
        snapshotFlow { apiKeyFieldState.text.toString() }
            .drop(1)
            .collect { onApiKeyInputChanged(it) }
    }

    val customModelFieldState = remember {
        TextFieldState(
            initialText = if (activePreset == XRayModelPresetKind.CUSTOM) modelId else "",
        )
    }
    LaunchedEffect(modelId, activePreset) {
        if (activePreset == XRayModelPresetKind.CUSTOM &&
            customModelFieldState.text.toString() != modelId
        ) {
            customModelFieldState.setTextAndPlaceCursorAtEnd(modelId)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            baseRowPaddingDp = 14.dp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val contentHorizPadDp = screenPadding.rowHorizontalDp

        Column(modifier = Modifier.fillMaxSize()) {
            EInkTopBar(
                horizontalPadding = topBarHorizPadDp,
                leftContent = {
                    EInkBackButton(
                        label = "AI X-Ray",
                        onClick = onBack,
                        textStyle = EInkTypography.headerTitle,
                    )
                },
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = contentHorizPadDp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    EInkSettingSection(title = "GEMINI API KEY") {
                        BasicText(
                            text = if (hasApiKey) {
                                "Key saved encrypted on device. Enter a new key to replace it."
                            } else {
                                "Enter your Gemini API key (stored encrypted on device)."
                            },
                            style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        EInkPasswordFieldRow(
                            state = apiKeyFieldState,
                            contentDescription = "Gemini API Key",
                            onSubmit = onSaveApiKey,
                            imeAction = ImeAction.Done,
                            autofillTypes = emptyList(),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            EInkButton(
                                text = "Save",
                                onClick = onSaveApiKey,
                                filled = true,
                                enabled = apiKeyInput.isNotBlank(),
                                minHeight = 40.dp,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                modifier = Modifier.weight(1f),
                            )
                            EInkButton(
                                text = if (testStatus is XRayConfigTestStatus.Testing) "Testing…" else "Test Key",
                                onClick = onTestApiKey,
                                filled = false,
                                enabled = testStatus !is XRayConfigTestStatus.Testing &&
                                    (apiKeyInput.isNotBlank() || hasApiKey),
                                minHeight = 40.dp,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                modifier = Modifier.weight(1f),
                            )
                            EInkButton(
                                text = "Clear",
                                onClick = onClearApiKey,
                                filled = false,
                                tone = EInkButtonTone.DESTRUCTIVE,
                                enabled = hasApiKey || apiKeyInput.isNotBlank(),
                                minHeight = 40.dp,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        when (testStatus) {
                            XRayConfigTestStatus.Idle -> Unit
                            XRayConfigTestStatus.Testing -> {
                                Spacer(modifier = Modifier.height(6.dp))
                                BasicText(
                                    text = "Testing Gemini connection…",
                                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                )
                            }
                            is XRayConfigTestStatus.Success -> {
                                Spacer(modifier = Modifier.height(6.dp))
                                BasicText(
                                    text = testStatus.message,
                                    style = EInkTypography.caption.copy(
                                        color = colors.ink,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                            is XRayConfigTestStatus.Error -> {
                                Spacer(modifier = Modifier.height(6.dp))
                                BasicText(
                                    text = testStatus.message,
                                    style = EInkTypography.caption.copy(
                                        color = colors.danger,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                    }

                    EInkDivider(thickness = 1.dp)

                    EInkSettingSection(title = "GEMINI MODEL") {
                        val selectedIdx = when {
                            showCustomInput || activePreset == XRayModelPresetKind.CUSTOM -> 2
                            activePreset == XRayModelPresetKind.PRO -> 1
                            else -> 0
                        }
                        EInkSegmentedToggle(
                            options = listOf("Flash", "Pro", "Custom"),
                            selectedIndex = selectedIdx,
                            onSelect = { idx ->
                                customModelError = null
                                when (idx) {
                                    0 -> {
                                        showCustomInput = false
                                        onSelectModelPreset(XRayModelPresetKind.FLASH)
                                    }
                                    1 -> {
                                        showCustomInput = false
                                        onSelectModelPreset(XRayModelPresetKind.PRO)
                                    }
                                    else -> {
                                        showCustomInput = true
                                    }
                                }
                            },
                            minHeight = 40.dp,
                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        BasicText(
                            text = "Active model: $modelId",
                            style = EInkTypography.caption.copy(color = colors.inkSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (showCustomInput) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val submitCustom = {
                                    val candidate = customModelFieldState.text.toString().trim()
                                    if (validateGeminiModelId(candidate) == null) {
                                        customModelError = "Invalid model ID (1–64 chars: a-z, 0-9, ., _, -)."
                                    } else {
                                        customModelError = null
                                        onApplyCustomModelId(candidate)
                                    }
                                    Unit
                                }
                                EInkTextField(
                                    state = customModelFieldState,
                                    contentDescription = "Custom Gemini model ID",
                                    keyboardOptions = KeyboardOptions(
                                        autoCorrectEnabled = false,
                                        imeAction = ImeAction.Done,
                                    ),
                                    onKeyboardAction = KeyboardActionHandler { submitCustom() },
                                    autofillTypes = emptyList(),
                                    modifier = Modifier.weight(1f),
                                )
                                EInkButton(
                                    text = "Apply",
                                    onClick = submitCustom,
                                    filled = true,
                                    minHeight = 48.dp,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                            }
                            customModelError?.let { err ->
                                Spacer(modifier = Modifier.height(4.dp))
                                BasicText(
                                    text = err,
                                    style = EInkTypography.caption.copy(
                                        color = colors.danger,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                    }

                    EInkDivider(thickness = 1.dp)

                    EInkSwitchSettingRow(
                        title = "AUTO-INDEX ON WI-FI",
                        checked = autoIndexOnWifi,
                        onCheckedChange = onSetAutoIndexOnWifi,
                        minHeight = 40.dp,
                        contentDescription = "Auto-Index on Wi-Fi",
                    )
                    BasicText(
                        text = "Prepare X-Ray on unmetered Wi-Fi once you read 2 min or 1% of a downloaded book.",
                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                    )

                    EInkDivider(thickness = 1.dp)

                    EInkSettingSection(title = "OFFLINE CACHE") {
                        val summaryText = if (cacheStats == null) {
                            "Loading X-Ray cache…"
                        } else if (cacheStats.indexedBookCount == 0 && cacheStats.totalTrackedBookCount == 0) {
                            "No books indexed yet (0 B)"
                        } else if (cacheStats.indexedBookCount == 0) {
                            "${cacheStats.totalTrackedBookCount} tracked (pending/0 sections) \u00B7 0 B"
                        } else {
                            val sizeLabel = EInkFormatters.formatByteSize(cacheStats.estimatedBytes)
                            "${cacheStats.indexedBookCount} books (${cacheStats.readyBookCount} ready) \u00B7 " +
                                "${cacheStats.totalBlockCount} sections \u00B7 " +
                                "${cacheStats.totalEntityCount} entries \u00B7 $sizeLabel"
                        }
                        BasicText(
                            text = summaryText,
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (!confirmClearAll) {
                            EInkButton(
                                text = if (isClearingAllData) "Clearing…" else "Clear All X-Ray Data",
                                onClick = { confirmClearAll = true },
                                filled = false,
                                tone = EInkButtonTone.DESTRUCTIVE,
                                enabled = !isClearingAllData &&
                                    (cacheStats == null || cacheStats.totalTrackedBookCount > 0),
                                minHeight = 40.dp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                BasicText(
                                    text = "Clear all X-Ray data?",
                                    style = EInkTypography.caption.copy(
                                        color = colors.ink,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                EInkButton(
                                    text = "Yes",
                                    onClick = {
                                        confirmClearAll = false
                                        onClearAllData()
                                    },
                                    filled = true,
                                    tone = EInkButtonTone.DESTRUCTIVE,
                                    minHeight = 40.dp,
                                    modifier = Modifier.defaultMinSize(minWidth = 60.dp),
                                )
                                EInkButton(
                                    text = "No",
                                    onClick = { confirmClearAll = false },
                                    filled = false,
                                    minHeight = 40.dp,
                                    modifier = Modifier.defaultMinSize(minWidth = 60.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Preview(name = "XRay Config · Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayConfigScreenKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        XRayConfigScreen(
            hasApiKey = true,
            apiKeyInput = "AIzaDemoKey",
            modelId = XRayModelCatalog.FLASH_MODEL_ID,
            autoIndexOnWifi = true,
            testStatus = XRayConfigTestStatus.Success("Connection verified"),
            cacheStats = XRayCacheStats(
                indexedBookCount = 3,
                readyBookCount = 2,
                totalBlockCount = 42,
                totalEntityCount = 118,
                estimatedBytes = 94_208L,
            ),
            isClearingAllData = false,
            onApiKeyInputChanged = {},
            onSaveApiKey = {},
            onClearApiKey = {},
            onTestApiKey = {},
            onSelectModelPreset = {},
            onApplyCustomModelId = { true },
            onSetAutoIndexOnWifi = {},
            onClearAllData = {},
            onBack = {},
        )
    }
}
