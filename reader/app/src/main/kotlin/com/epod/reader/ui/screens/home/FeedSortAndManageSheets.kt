package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingRow
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.ui.state.FeedManageSheetState
import com.epod.reader.ui.state.FeedMarkReadConfirmTarget
import kotlinx.coroutines.flow.drop

@Composable
private fun FeedBottomSheetFrame(
    onDismiss: () -> Unit,
    hostedInSheet: Boolean,
    content: @Composable () -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val uiSpacing = rememberResponsiveUiSpacing()
    if (!hostedInSheet) {
        BackHandler(enabled = true, onBack = onDismiss)
    }
    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
    val shadowTint = colors.shadowTint()
    val sheetShadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = sheetShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }
    Column(
        modifier = Modifier
            .widthIn(max = if (uiSpacing.isExpanded) 720.dp else 680.dp)
            .fillMaxWidth()
            .imePadding()
            .then(sheetShadowModifier)
            .background(sheetBg, sheetShape)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume taps inside sheet */ }
            },
    ) {
        if (style.isTonal) {
            EInkSheetHandle()
        } else {
            EInkDivider(thickness = style.barDividerWidth)
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(
                    horizontal = uiSpacing.sheetHorizontalPaddingDp,
                    vertical = uiSpacing.sheetVerticalPaddingDp,
                ),
            verticalArrangement = Arrangement.spacedBy(uiSpacing.sectionSpacingDp),
        ) {
            content()
        }
    }
}

@Composable
internal fun FeedSortAndOptionsSheet(
    sortOrder: FeedSortOrder,
    autoMarkRead: Boolean,
    onSelectSortOrder: (FeedSortOrder) -> Unit,
    onSetAutoMarkRead: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    hostedInSheet: Boolean = true,
) {
    val colors = EInkTheme.colors
    FeedBottomSheetFrame(
        onDismiss = onDismiss,
        hostedInSheet = hostedInSheet,
    ) {
        EInkSettingRow(
            title = "UNREAD SORT",
            minControlWidth = 148.dp,
            maxControlWidth = 188.dp,
        ) {
            EInkSegmentedToggle(
                options = listOf("Oldest", "Newest"),
                selectedIndex = if (sortOrder == FeedSortOrder.OLDEST_FIRST) 0 else 1,
                onSelect = { idx ->
                    onSelectSortOrder(
                        if (idx == 0) FeedSortOrder.OLDEST_FIRST else FeedSortOrder.NEWEST_FIRST,
                    )
                },
                minHeight = 36.dp,
                maxLines = 1,
                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
            )
        }
        BasicText(
            text = if (sortOrder == FeedSortOrder.OLDEST_FIRST) {
                "Read items are sorted newest first."
            } else {
                "Read items are sorted oldest first."
            },
            style = EInkTypography.caption.copy(color = colors.inkSecondary),
        )
        EInkSwitchSettingRow(
            title = "AUTO-MARK READ",
            checked = autoMarkRead,
            onCheckedChange = onSetAutoMarkRead,
            minHeight = 36.dp,
            contentDescription = "Auto-mark read",
        )
        BasicText(
            text = "Mark unread items read on page turn or scroll.",
            style = EInkTypography.caption.copy(color = colors.inkSecondary),
        )
    }
}

@Composable
internal fun FeedMarkReadConfirmSheet(
    target: FeedMarkReadConfirmTarget,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    hostedInSheet: Boolean = true,
) {
    val colors = EInkTheme.colors
    FeedBottomSheetFrame(
        onDismiss = onDismiss,
        hostedInSheet = hostedInSheet,
    ) {
        BasicText(
            text = "Mark \"${target.title}\" as read?",
            style = EInkTypography.rowTitle.copy(color = colors.ink, fontWeight = FontWeight.Bold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val itemWord = if (target.unreadCount == 1) "article" else "articles"
        BasicText(
            text = "${target.unreadCount} unread $itemWord will be marked read.",
            style = EInkTypography.body.copy(
                color = colors.inkSecondary,
                fontFeatureSettings = "tnum",
            ),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EInkButton(
                text = "Cancel",
                onClick = onDismiss,
                filled = false,
                minHeight = 40.dp,
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = "Mark Read",
                onClick = onConfirm,
                filled = true,
                minHeight = 40.dp,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun FeedManageSheet(
    sheet: FeedManageSheetState,
    folders: List<FeedFolderEntity>,
    capabilities: BackendCapabilities,
    onOpenAddFeed: () -> Unit,
    onOpenCreateFolder: () -> Unit,
    onUpdateSheet: ((FeedManageSheetState) -> FeedManageSheetState) -> Unit,
    onSubmitAddFeed: (String?) -> Unit,
    onSubmitCreateFolder: () -> Unit,
    onSubmitEditFeed: () -> Unit,
    onSubmitUnsubscribeFeed: () -> Unit,
    onSubmitRenameFolder: () -> Unit,
    onSubmitDeleteFolder: () -> Unit,
    onDismiss: () -> Unit,
    hostedInSheet: Boolean = true,
) {
    FeedBottomSheetFrame(
        onDismiss = onDismiss,
        hostedInSheet = hostedInSheet,
    ) {
        when (sheet) {
            FeedManageSheetState.AddMenu -> {
                BasicText(
                    text = "Add to Feeds",
                    style = EInkTypography.rowTitle.copy(
                        color = EInkTheme.colors.ink,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                EInkButton(
                    text = "Add Feed",
                    onClick = onOpenAddFeed,
                    filled = true,
                    minHeight = 42.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (capabilities.supportsStandaloneFolderCreation) {
                    EInkButton(
                        text = "New Folder",
                        onClick = onOpenCreateFolder,
                        filled = false,
                        minHeight = 42.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            is FeedManageSheetState.AddFeed -> {
                AddFeedSheetContent(
                    sheet = sheet,
                    folders = folders,
                    multiFolder = capabilities.supportsMultipleFoldersPerFeed,
                    onUpdateSheet = onUpdateSheet,
                    onSubmit = onSubmitAddFeed,
                    onDismiss = onDismiss,
                )
            }

            is FeedManageSheetState.CreateFolder -> {
                CreateFolderSheetContent(
                    sheet = sheet,
                    onUpdateSheet = onUpdateSheet,
                    onSubmit = onSubmitCreateFolder,
                    onDismiss = onDismiss,
                )
            }

            is FeedManageSheetState.EditFeed -> {
                key(sheet.feed.feedId) {
                    EditFeedSheetContent(
                        sheet = sheet,
                        folders = folders,
                        multiFolder = capabilities.supportsMultipleFoldersPerFeed,
                        onUpdateSheet = onUpdateSheet,
                        onSave = onSubmitEditFeed,
                        onUnsubscribe = onSubmitUnsubscribeFeed,
                        onDismiss = onDismiss,
                    )
                }
            }

            is FeedManageSheetState.EditFolder -> {
                key(sheet.folder.folderId) {
                    EditFolderSheetContent(
                        sheet = sheet,
                        folders = folders,
                        requiresMoveOnDelete = capabilities.supportsStandaloneFolderCreation && sheet.feedCount > 0,
                        onUpdateSheet = onUpdateSheet,
                        onRename = onSubmitRenameFolder,
                        onDelete = onSubmitDeleteFolder,
                        onDismiss = onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun AddFeedSheetContent(
    sheet: FeedManageSheetState.AddFeed,
    folders: List<FeedFolderEntity>,
    multiFolder: Boolean,
    onUpdateSheet: ((FeedManageSheetState) -> FeedManageSheetState) -> Unit,
    onSubmit: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    val urlState = rememberTextFieldState(initialText = sheet.urlDraft)
    val newFolderState = rememberTextFieldState(initialText = sheet.newFolderDraft)
    val latestUpdate by rememberUpdatedState(onUpdateSheet)

    LaunchedEffect(urlState) {
        snapshotFlow { urlState.text.toString() }.drop(1).collect { text ->
            latestUpdate {
                (it as? FeedManageSheetState.AddFeed)?.copy(
                    urlDraft = text,
                    discoveredChoices = emptyList(),
                    errorMessage = null,
                ) ?: it
            }
        }
    }
    LaunchedEffect(newFolderState) {
        snapshotFlow { newFolderState.text.toString() }.drop(1).collect { text ->
            latestUpdate {
                (it as? FeedManageSheetState.AddFeed)?.copy(newFolderDraft = text, errorMessage = null) ?: it
            }
        }
    }

    BasicText(
        text = "Add Feed",
        style = EInkTypography.rowTitle.copy(color = colors.ink, fontWeight = FontWeight.Bold),
    )

    if (sheet.discoveredChoices.isNotEmpty()) {
        BasicText(
            text = "Multiple feeds found. Choose one:",
            style = EInkTypography.caption.copy(color = colors.inkSecondary),
        )
        for (candidate in sheet.discoveredChoices) {
            EInkButton(
                text = candidate.title,
                onClick = { onSubmit(candidate.feedUrl) },
                enabled = !sheet.isSubmitting,
                filled = false,
                minHeight = 40.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        SheetFieldLabel("FEED OR SITE URL")
        EInkTextField(
            state = urlState,
            contentDescription = "Feed or website URL",
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            onKeyboardAction = KeyboardActionHandler { onSubmit(null) },
            modifier = Modifier.fillMaxWidth(),
        )
        FolderSelectorSection(
            folders = folders,
            selectedFolderIds = sheet.selectedFolderIds,
            multiSelect = multiFolder,
            enabled = !sheet.isSubmitting,
            onToggleFolder = { folderId ->
                onUpdateSheet { cur ->
                    val add = cur as? FeedManageSheetState.AddFeed ?: return@onUpdateSheet cur
                    val nextSet = if (multiFolder) {
                        if (folderId in add.selectedFolderIds) add.selectedFolderIds - folderId else add.selectedFolderIds + folderId
                    } else {
                        setOf(folderId)
                    }
                    add.copy(selectedFolderIds = nextSet)
                }
            },
        )
        SheetFieldLabel("NEW FOLDER (OPTIONAL)")
        EInkTextField(
            state = newFolderState,
            contentDescription = "New folder name",
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Done,
            ),
            onKeyboardAction = KeyboardActionHandler { onSubmit(null) },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    sheet.errorMessage?.let { err ->
        BasicText(
            text = err,
            style = EInkTypography.caption.copy(color = colors.danger),
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EInkButton(
            text = "Cancel",
            onClick = onDismiss,
            enabled = !sheet.isSubmitting,
            filled = false,
            minHeight = 40.dp,
            modifier = Modifier.weight(1f),
        )
        if (sheet.discoveredChoices.isEmpty()) {
            EInkButton(
                text = if (sheet.isSubmitting) "Subscribing…" else "Subscribe",
                onClick = { onSubmit(null) },
                enabled = !sheet.isSubmitting && sheet.urlDraft.isNotBlank(),
                filled = true,
                minHeight = 40.dp,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CreateFolderSheetContent(
    sheet: FeedManageSheetState.CreateFolder,
    onUpdateSheet: ((FeedManageSheetState) -> FeedManageSheetState) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    val titleState = rememberTextFieldState(initialText = sheet.titleDraft)
    val latestUpdate by rememberUpdatedState(onUpdateSheet)
    LaunchedEffect(titleState) {
        snapshotFlow { titleState.text.toString() }.drop(1).collect { text ->
            latestUpdate {
                (it as? FeedManageSheetState.CreateFolder)?.copy(titleDraft = text, errorMessage = null) ?: it
            }
        }
    }
    BasicText(
        text = "New Folder",
        style = EInkTypography.rowTitle.copy(color = colors.ink, fontWeight = FontWeight.Bold),
    )
    SheetFieldLabel("FOLDER NAME")
    EInkTextField(
        state = titleState,
        contentDescription = "Folder name",
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        onKeyboardAction = KeyboardActionHandler { onSubmit() },
        modifier = Modifier.fillMaxWidth(),
    )
    sheet.errorMessage?.let { err ->
        BasicText(text = err, style = EInkTypography.caption.copy(color = colors.danger))
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EInkButton(
            text = "Cancel",
            onClick = onDismiss,
            enabled = !sheet.isSubmitting,
            filled = false,
            minHeight = 40.dp,
            modifier = Modifier.weight(1f),
        )
        EInkButton(
            text = if (sheet.isSubmitting) "Creating…" else "Create",
            onClick = onSubmit,
            enabled = !sheet.isSubmitting && sheet.titleDraft.isNotBlank(),
            filled = true,
            minHeight = 40.dp,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun EditFeedSheetContent(
    sheet: FeedManageSheetState.EditFeed,
    folders: List<FeedFolderEntity>,
    multiFolder: Boolean,
    onUpdateSheet: ((FeedManageSheetState) -> FeedManageSheetState) -> Unit,
    onSave: () -> Unit,
    onUnsubscribe: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    if (sheet.confirmUnsubscribe) {
        BasicText(
            text = "Unsubscribe from \"${sheet.feed.title}\"?",
            style = EInkTypography.rowTitle.copy(color = colors.ink, fontWeight = FontWeight.Bold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = "This removes the subscription on the server and clears its cached feed articles.",
            style = EInkTypography.body.copy(color = colors.inkSecondary),
        )
        sheet.errorMessage?.let { err ->
            BasicText(text = err, style = EInkTypography.caption.copy(color = colors.danger))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EInkButton(
                text = "Cancel",
                onClick = {
                    onUpdateSheet {
                        (it as? FeedManageSheetState.EditFeed)?.copy(confirmUnsubscribe = false, errorMessage = null) ?: it
                    }
                },
                enabled = !sheet.isSubmitting,
                filled = false,
                minHeight = 40.dp,
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = if (sheet.isSubmitting) "Removing…" else "Unsubscribe",
                onClick = onUnsubscribe,
                enabled = !sheet.isSubmitting,
                filled = true,
                tone = EInkButtonTone.DESTRUCTIVE,
                minHeight = 40.dp,
                modifier = Modifier.weight(1f),
            )
        }
        return
    }

    val titleState = rememberTextFieldState(initialText = sheet.titleDraft)
    val newFolderState = rememberTextFieldState(initialText = sheet.newFolderDraft)
    val latestUpdate by rememberUpdatedState(onUpdateSheet)
    LaunchedEffect(titleState) {
        snapshotFlow { titleState.text.toString() }.drop(1).collect { text ->
            latestUpdate {
                (it as? FeedManageSheetState.EditFeed)?.copy(titleDraft = text, errorMessage = null) ?: it
            }
        }
    }
    LaunchedEffect(newFolderState) {
        snapshotFlow { newFolderState.text.toString() }.drop(1).collect { text ->
            latestUpdate {
                (it as? FeedManageSheetState.EditFeed)?.copy(newFolderDraft = text, errorMessage = null) ?: it
            }
        }
    }

    BasicText(
        text = "Manage Feed",
        style = EInkTypography.rowTitle.copy(color = colors.ink, fontWeight = FontWeight.Bold),
    )
    SheetFieldLabel("TITLE")
    EInkTextField(
        state = titleState,
        contentDescription = "Feed title",
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        onKeyboardAction = KeyboardActionHandler { onSave() },
        modifier = Modifier.fillMaxWidth(),
    )
    FolderSelectorSection(
        folders = folders,
        selectedFolderIds = sheet.selectedFolderIds,
        multiSelect = multiFolder,
        enabled = !sheet.isSubmitting,
        onToggleFolder = { folderId ->
            onUpdateSheet { cur ->
                val edit = cur as? FeedManageSheetState.EditFeed ?: return@onUpdateSheet cur
                val nextSet = if (multiFolder) {
                    if (folderId in edit.selectedFolderIds) edit.selectedFolderIds - folderId else edit.selectedFolderIds + folderId
                } else {
                    setOf(folderId)
                }
                edit.copy(selectedFolderIds = nextSet)
            }
        },
    )
    SheetFieldLabel("NEW FOLDER (OPTIONAL)")
    EInkTextField(
        state = newFolderState,
        contentDescription = "New folder name",
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        onKeyboardAction = KeyboardActionHandler { onSave() },
        modifier = Modifier.fillMaxWidth(),
    )
    sheet.errorMessage?.let { err ->
        BasicText(text = err, style = EInkTypography.caption.copy(color = colors.danger))
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EInkButton(
            text = "Cancel",
            onClick = onDismiss,
            enabled = !sheet.isSubmitting,
            filled = false,
            minHeight = 40.dp,
            modifier = Modifier.weight(1f),
        )
        EInkButton(
            text = if (sheet.isSubmitting) "Saving…" else "Save",
            onClick = onSave,
            enabled = !sheet.isSubmitting && sheet.titleDraft.isNotBlank(),
            filled = true,
            minHeight = 40.dp,
            modifier = Modifier.weight(1f),
        )
    }
    EInkDivider(thickness = 1.dp)
    EInkButton(
        text = "Unsubscribe",
        onClick = {
            onUpdateSheet {
                (it as? FeedManageSheetState.EditFeed)?.copy(confirmUnsubscribe = true, errorMessage = null) ?: it
            }
        },
        enabled = !sheet.isSubmitting,
        filled = false,
        tone = EInkButtonTone.DESTRUCTIVE,
        minHeight = 40.dp,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun EditFolderSheetContent(
    sheet: FeedManageSheetState.EditFolder,
    folders: List<FeedFolderEntity>,
    requiresMoveOnDelete: Boolean,
    onUpdateSheet: ((FeedManageSheetState) -> FeedManageSheetState) -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    if (sheet.confirmDelete) {
        val otherFolders = folders.filter { it.folderId != sheet.folder.folderId }
        BasicText(
            text = "Delete folder \"${sheet.folder.title}\"?",
            style = EInkTypography.rowTitle.copy(color = colors.ink, fontWeight = FontWeight.Bold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (requiresMoveOnDelete) {
            if (otherFolders.isEmpty()) {
                BasicText(
                    text = "Miniflux requires every feed to belong to a folder. Create another folder first before deleting this one.",
                    style = EInkTypography.body.copy(color = colors.inkSecondary),
                )
            } else {
                BasicText(
                    text = "Choose where to move ${sheet.feedCount} feed(s) before deleting:",
                    style = EInkTypography.body.copy(color = colors.inkSecondary),
                )
                FolderSelectorSection(
                    folders = otherFolders,
                    selectedFolderIds = setOfNotNull(sheet.moveTargetFolderId),
                    multiSelect = false,
                    enabled = !sheet.isSubmitting,
                    label = "MOVE FEEDS TO",
                    onToggleFolder = { targetId ->
                        onUpdateSheet { cur ->
                            (cur as? FeedManageSheetState.EditFolder)?.copy(moveTargetFolderId = targetId) ?: cur
                        }
                    },
                )
            }
        } else {
            BasicText(
                text = "Feeds in this folder will remain subscribed without this folder.",
                style = EInkTypography.body.copy(color = colors.inkSecondary),
            )
        }
        sheet.errorMessage?.let { err ->
            BasicText(text = err, style = EInkTypography.caption.copy(color = colors.danger))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EInkButton(
                text = "Cancel",
                onClick = {
                    onUpdateSheet {
                        (it as? FeedManageSheetState.EditFolder)?.copy(confirmDelete = false, errorMessage = null) ?: it
                    }
                },
                enabled = !sheet.isSubmitting,
                filled = false,
                minHeight = 40.dp,
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = if (sheet.isSubmitting) "Deleting…" else "Delete",
                onClick = onDelete,
                enabled = !sheet.isSubmitting && (!requiresMoveOnDelete || sheet.moveTargetFolderId != null),
                filled = true,
                tone = EInkButtonTone.DESTRUCTIVE,
                minHeight = 40.dp,
                modifier = Modifier.weight(1f),
            )
        }
        return
    }

    val titleState = rememberTextFieldState(initialText = sheet.titleDraft)
    val latestUpdate by rememberUpdatedState(onUpdateSheet)
    LaunchedEffect(titleState) {
        snapshotFlow { titleState.text.toString() }.drop(1).collect { text ->
            latestUpdate {
                (it as? FeedManageSheetState.EditFolder)?.copy(titleDraft = text, errorMessage = null) ?: it
            }
        }
    }
    BasicText(
        text = "Manage Folder",
        style = EInkTypography.rowTitle.copy(color = colors.ink, fontWeight = FontWeight.Bold),
    )
    SheetFieldLabel("FOLDER NAME")
    EInkTextField(
        state = titleState,
        contentDescription = "Folder name",
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        onKeyboardAction = KeyboardActionHandler { onRename() },
        modifier = Modifier.fillMaxWidth(),
    )
    sheet.errorMessage?.let { err ->
        BasicText(text = err, style = EInkTypography.caption.copy(color = colors.danger))
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EInkButton(
            text = "Cancel",
            onClick = onDismiss,
            enabled = !sheet.isSubmitting,
            filled = false,
            minHeight = 40.dp,
            modifier = Modifier.weight(1f),
        )
        EInkButton(
            text = if (sheet.isSubmitting) "Saving…" else "Rename",
            onClick = onRename,
            enabled = !sheet.isSubmitting && sheet.titleDraft.isNotBlank(),
            filled = true,
            minHeight = 40.dp,
            modifier = Modifier.weight(1f),
        )
    }
    EInkDivider(thickness = 1.dp)
    EInkButton(
        text = "Delete Folder",
        onClick = {
            onUpdateSheet {
                (it as? FeedManageSheetState.EditFolder)?.copy(confirmDelete = true, errorMessage = null) ?: it
            }
        },
        enabled = !sheet.isSubmitting,
        filled = false,
        tone = EInkButtonTone.DESTRUCTIVE,
        minHeight = 40.dp,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun FolderSelectorSection(
    folders: List<FeedFolderEntity>,
    selectedFolderIds: Set<String>,
    multiSelect: Boolean,
    enabled: Boolean,
    label: String = if (multiSelect) "FOLDERS" else "FOLDER",
    onToggleFolder: (String) -> Unit,
) {
    if (folders.isEmpty()) return
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    SheetFieldLabel(label)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(style.controlBorderWidth, colors.border, EInkButtonShape),
    ) {
        folders.forEachIndexed { idx, folder ->
            if (idx > 0) EInkDivider(thickness = 1.dp)
            val selected = folder.folderId in selectedFolderIds
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        if (multiSelect) {
                            toggleableState = ToggleableState(selected)
                        } else {
                            this.selected = selected
                        }
                    }
                    .eInkClickable(
                        enabled = enabled,
                        role = if (multiSelect) Role.Checkbox else Role.RadioButton,
                    ) { onToggleFolder(folder.folderId) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .background(
                            if (selected) colors.accent else colors.background,
                            EInkButtonShape,
                        )
                        .border(style.controlBorderWidth, if (selected) colors.accent else colors.border, EInkButtonShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        CheckmarkGlyph(
                            color = colors.onAccent,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
                BasicText(
                    text = folder.title,
                    style = EInkTypography.body.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun SheetFieldLabel(text: String) {
    BasicText(
        text = text,
        style = EInkTypography.caption.copy(
            color = EInkTheme.colors.inkSecondary,
            fontWeight = FontWeight.Bold,
        ),
    )
}
