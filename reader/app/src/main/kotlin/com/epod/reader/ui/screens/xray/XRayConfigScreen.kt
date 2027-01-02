package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPasswordFieldRow
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkPickerAnchor
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.xray.XRayAvailableModel
import com.epod.reader.data.xray.XRayCacheStats
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayModelPresetKind
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.ui.state.XRayConfigTestStatus
import com.epod.reader.ui.components.EInkFormatters
import kotlinx.coroutines.flow.drop

private const val XRAY_MODEL_PICKER_ID = "xray_live_model_picker"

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
    onSelectModelId: (String) -> Unit,
    onSetAutoIndexOnWifi: (Boolean) -> Unit,
    onClearAllData: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    availableModels: List<XRayAvailableModel> = emptyList(),
    isLoadingModels: Boolean = false,
    modelsLoadError: String? = null,
    onLoadAvailableModels: (forceRefresh: Boolean) -> Unit = {},
    thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
    onSelectThinkingLevel: (XRayThinkingLevel) -> Unit = {},
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val captionStyle = EInkTypography.caption
    val activePreset = XRayModelCatalog.presetKindFor(modelId)
    val pickerState = rememberEInkPickerState()
    val isRouteActive = LocalEInkRouteActive.current
    val isModelDropdownOpen = pickerState.activePicker?.id == XRAY_MODEL_PICKER_ID
    var confirmClearAll by remember { mutableStateOf(false) }
    var isReplacingApiKey by remember { mutableStateOf(false) }
    var saveSubmittedWhileReplacing by remember { mutableStateOf(false) }
    var pendingOpenModelsDropdown by remember { mutableStateOf(false) }
    var sawLoadingSinceRequest by remember { mutableStateOf(false) }

    val openModelsPicker: (List<XRayAvailableModel>) -> Unit = { models ->
        val selectedIndex = models.indexOfFirst { it.id == modelId }
        pickerState.open(
            EInkActivePicker(
                id = XRAY_MODEL_PICKER_ID,
                title = "GEMINI MODEL",
                items = models.map { model ->
                    EInkPickerItem(
                        key = model.id,
                        label = model.id,
                        textStyleOverride = captionStyle,
                    )
                },
                selectedIndex = selectedIndex,
                pageSize = 6,
                minWidthDp = 264f,
                onSelectIndex = { idx ->
                    models.getOrNull(idx)?.let { onSelectModelId(it.id) }
                },
            ),
        )
    }

    LaunchedEffect(isRouteActive) {
        if (!isRouteActive) {
            pendingOpenModelsDropdown = false
            sawLoadingSinceRequest = false
            isReplacingApiKey = false
            saveSubmittedWhileReplacing = false
        }
    }
    LaunchedEffect(hasApiKey, apiKeyInput, testStatus, saveSubmittedWhileReplacing) {
        if (!hasApiKey) {
            isReplacingApiKey = false
            saveSubmittedWhileReplacing = false
        } else if (saveSubmittedWhileReplacing && apiKeyInput.isEmpty()) {
            isReplacingApiKey = false
            saveSubmittedWhileReplacing = false
        } else if (saveSubmittedWhileReplacing && testStatus is XRayConfigTestStatus.Error) {
            saveSubmittedWhileReplacing = false
        }
    }
    LaunchedEffect(
        pendingOpenModelsDropdown,
        availableModels,
        isLoadingModels,
        modelsLoadError,
        isRouteActive,
    ) {
        if (!pendingOpenModelsDropdown) return@LaunchedEffect
        if (!isRouteActive) {
            pendingOpenModelsDropdown = false
            sawLoadingSinceRequest = false
            return@LaunchedEffect
        }
        if (isLoadingModels) {
            sawLoadingSinceRequest = true
            return@LaunchedEffect
        }
        if (modelsLoadError != null) {
            pendingOpenModelsDropdown = false
            sawLoadingSinceRequest = false
            return@LaunchedEffect
        }
        if (availableModels.isNotEmpty()) {
            pendingOpenModelsDropdown = false
            sawLoadingSinceRequest = false
            openModelsPicker(availableModels)
        } else if (sawLoadingSinceRequest) {
            pendingOpenModelsDropdown = false
            sawLoadingSinceRequest = false
        }
    }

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

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        BoxWithConstraints(
            modifier = Modifier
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
                            .padding(horizontal = contentHorizPadDp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        EInkSettingSection(title = "GEMINI API KEY") {
                            val showSavedKeyState = hasApiKey && !isReplacingApiKey && apiKeyInput.isEmpty()
                            if (showSavedKeyState) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 48.dp)
                                        .clip(EInkButtonShape)
                                        .background(colors.surface, EInkButtonShape)
                                        .border(
                                            width = style.controlBorderWidth,
                                            color = colors.border,
                                            shape = EInkButtonShape,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    BasicText(
                                        text = "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022",
                                        style = EInkTypography.body.copy(color = colors.ink),
                                        maxLines = 1,
                                        overflow = TextOverflow.Clip,
                                        modifier = Modifier.weight(1f),
                                    )
                                    BasicText(
                                        text = "Saved",
                                        style = EInkTypography.caption.copy(
                                            color = if (style.isTonal) colors.inkSecondary else colors.ink,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    EInkButton(
                                        text = "Replace",
                                        onClick = {
                                            saveSubmittedWhileReplacing = false
                                            isReplacingApiKey = true
                                        },
                                        filled = false,
                                        minHeight = 40.dp,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                        modifier = Modifier.weight(1f),
                                    )
                                    EInkButton(
                                        text = if (testStatus is XRayConfigTestStatus.Testing) "Testing…" else "Test Key",
                                        onClick = onTestApiKey,
                                        filled = false,
                                        enabled = testStatus !is XRayConfigTestStatus.Testing,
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
                                        minHeight = 40.dp,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            } else {
                                val submitApiKey: () -> Unit = {
                                    if (hasApiKey) {
                                        if (apiKeyInput.isNotBlank()) {
                                            saveSubmittedWhileReplacing = true
                                            onSaveApiKey()
                                        }
                                    } else {
                                        onSaveApiKey()
                                    }
                                }
                                EInkPasswordFieldRow(
                                    state = apiKeyFieldState,
                                    contentDescription = "Gemini API Key",
                                    onSubmit = submitApiKey,
                                    imeAction = ImeAction.Done,
                                    autofillTypes = emptyList(),
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (hasApiKey) {
                                        EInkButton(
                                            text = "Save",
                                            onClick = submitApiKey,
                                            filled = true,
                                            enabled = apiKeyInput.isNotBlank(),
                                            minHeight = 40.dp,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                            modifier = Modifier.weight(1f),
                                        )
                                        EInkButton(
                                            text = "Cancel",
                                            onClick = {
                                                saveSubmittedWhileReplacing = false
                                                isReplacingApiKey = false
                                                apiKeyFieldState.setTextAndPlaceCursorAtEnd("")
                                                onApiKeyInputChanged("")
                                            },
                                            filled = false,
                                            minHeight = 40.dp,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                            modifier = Modifier.weight(1f),
                                        )
                                    } else {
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
                                                apiKeyInput.isNotBlank(),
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
                                            enabled = apiKeyInput.isNotBlank(),
                                            minHeight = 40.dp,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 20.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                when (testStatus) {
                                    XRayConfigTestStatus.Idle -> Unit
                                    XRayConfigTestStatus.Testing -> {
                                        BasicText(
                                            text = "Testing Gemini connection…",
                                            style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    is XRayConfigTestStatus.Success -> {
                                        BasicText(
                                            text = testStatus.message,
                                            style = EInkTypography.caption.copy(
                                                color = colors.ink,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    is XRayConfigTestStatus.Error -> {
                                        BasicText(
                                            text = testStatus.message,
                                            style = EInkTypography.caption.copy(
                                                color = colors.danger,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }

                        EInkDivider(thickness = 1.dp)

                        EInkSettingSection(title = "GEMINI MODEL") {
                            XRayModelSelectorRow(
                                activePreset = activePreset,
                                isLoadingModels = isLoadingModels,
                                isDropdownOpen = isModelDropdownOpen,
                                selectAnchorPickerId = XRAY_MODEL_PICKER_ID,
                                onSelectFlash = {
                                    pendingOpenModelsDropdown = false
                                    sawLoadingSinceRequest = false
                                    pickerState.dismiss()
                                    onSelectModelPreset(XRayModelPresetKind.FLASH)
                                },
                                onSelectPro = {
                                    pendingOpenModelsDropdown = false
                                    sawLoadingSinceRequest = false
                                    pickerState.dismiss()
                                    onSelectModelPreset(XRayModelPresetKind.PRO)
                                },
                                onTapSelect = {
                                    if (isModelDropdownOpen) {
                                        pickerState.dismiss()
                                    } else if (availableModels.isNotEmpty() && !isLoadingModels) {
                                        openModelsPicker(availableModels)
                                    } else if (!isLoadingModels) {
                                        pendingOpenModelsDropdown = true
                                        sawLoadingSinceRequest = false
                                        onLoadAvailableModels(false)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                BasicText(
                                    text = "Active: $modelId",
                                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (availableModels.isNotEmpty() && hasApiKey && !isLoadingModels) {
                                    BasicText(
                                        text = "Refresh",
                                        style = EInkTypography.caption.copy(
                                            color = colors.accent,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .eInkClickable(
                                                role = Role.Button,
                                                contentDescription = "Refresh Gemini models",
                                            ) {
                                                pendingOpenModelsDropdown = true
                                                sawLoadingSinceRequest = false
                                                onLoadAvailableModels(true)
                                            }
                                            .padding(horizontal = 2.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            if (!modelsLoadError.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                BasicText(
                                    text = modelsLoadError,
                                    style = EInkTypography.caption.copy(
                                        color = colors.danger,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                            if (activePreset == XRayModelPresetKind.SELECTED) {
                                Spacer(modifier = Modifier.height(8.dp))
                                BasicText(
                                    text = "THINKING",
                                    style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                    maxLines = 1,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                EInkSegmentedToggle(
                                    options = XRayThinkingLevel.entries.map { it.label },
                                    selectedIndex = XRayThinkingLevel.entries.indexOf(thinkingLevel).coerceAtLeast(0),
                                    onSelect = { idx ->
                                        XRayThinkingLevel.entries.getOrNull(idx)?.let(onSelectThinkingLevel)
                                    },
                                    minHeight = 36.dp,
                                    horizontalPadding = 4.dp,
                                    maxLines = 1,
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        EInkDivider(thickness = 1.dp)

                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            EInkSwitchSettingRow(
                                title = "AUTO-INDEX",
                                checked = autoIndexOnWifi,
                                onCheckedChange = onSetAutoIndexOnWifi,
                                minHeight = 40.dp,
                                contentDescription = "Auto-Index",
                            )
                            BasicText(
                                text = "Automatically prepare X-Ray index when reading a new book",
                                style = EInkTypography.caption.copy(color = colors.inkSecondary),
                            )
                        }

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
}

@Composable
private fun XRayModelSelectorRow(
    activePreset: XRayModelPresetKind,
    isLoadingModels: Boolean,
    isDropdownOpen: Boolean,
    selectAnchorPickerId: String,
    onSelectFlash: () -> Unit,
    onSelectPro: () -> Unit,
    onTapSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = EInkButtonShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .height(IntrinsicSize.Min)
            .then(shadowModifier)
            .clip(EInkButtonShape)
            .background(if (style.isTonal) colors.surfaceElevated else Color.Transparent, EInkButtonShape)
            .border(width = style.controlBorderWidth, color = colors.border, shape = EInkButtonShape),
    ) {
        val flashSelected = activePreset == XRayModelPresetKind.FLASH
        Box(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 40.dp)
                .background(if (flashSelected) colors.accent else Color.Transparent)
                .semantics { selected = flashSelected }
                .eInkClickable(
                    role = Role.Tab,
                    contentDescription = "Flash model preset",
                    onClick = onSelectFlash,
                )
                .padding(horizontal = 6.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "Flash",
                style = textStyle.copy(color = if (flashSelected) colors.onAccent else colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Box(
            modifier = Modifier
                .width(style.subtleBorderWidth)
                .fillMaxHeight()
                .background(colors.divider),
        )

        val proSelected = activePreset == XRayModelPresetKind.PRO
        Box(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 40.dp)
                .background(if (proSelected) colors.accent else Color.Transparent)
                .semantics { selected = proSelected }
                .eInkClickable(
                    role = Role.Tab,
                    contentDescription = "Pro model preset",
                    onClick = onSelectPro,
                )
                .padding(horizontal = 6.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "Pro",
                style = textStyle.copy(color = if (proSelected) colors.onAccent else colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Box(
            modifier = Modifier
                .width(style.subtleBorderWidth)
                .fillMaxHeight()
                .background(colors.divider),
        )

        val selectActive = activePreset == XRayModelPresetKind.SELECTED
        val selectFg = if (selectActive) colors.onAccent else colors.ink
        Box(
            modifier = Modifier
                .weight(1f)
                .eInkPickerAnchor(selectAnchorPickerId)
                .defaultMinSize(minHeight = 40.dp)
                .background(if (selectActive) colors.accent else Color.Transparent)
                .semantics { selected = selectActive }
                .eInkClickable(
                    enabled = !isLoadingModels,
                    role = Role.Button,
                    contentDescription = "Select Gemini model",
                    onClick = onTapSelect,
                )
                .padding(horizontal = 6.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicText(
                    text = if (isLoadingModels) "Loading…" else "Select",
                    style = textStyle.copy(color = selectFg),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isLoadingModels) {
                    VerticalChevronGlyph(
                        color = selectFg,
                        directionDown = !isDropdownOpen,
                        modifier = Modifier.size(11.dp),
                    )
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
            apiKeyInput = "",
            modelId = XRayModelCatalog.FLASH_MODEL_ID,
            autoIndexOnWifi = true,
            testStatus = XRayConfigTestStatus.Success("Verified \u00B7 gemini-3-flash-preview"),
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
            onSelectModelId = {},
            onSetAutoIndexOnWifi = {},
            onClearAllData = {},
            onBack = {},
        )
    }
}
