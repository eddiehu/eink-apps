package com.epod.camera.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GalleryItem
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkToastBanner
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlinx.coroutines.delay

enum class CameraPermissionState {
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED,
}

private const val CAPTURE_FLASH_OVERLAY_MS = 200L

/**
 * Stateless viewfinder screen fitting `320×533 dp` even at `140%` font scale.
 *
 * Accepts a [previewContent] slot so unit/Roborazzi tests can render deterministically without live
 * Camera2 hardware while production hosts a `TextureView` inside the `3:4` optical frame.
 * Viewfinder and gallery thumbnail imagery are never photo-inverted in Night Mode.
 */
@Composable
fun ViewfinderScreen(
    stock: FilmStock,
    flashMode: FlashMode,
    evBias: EvBias,
    pendingCount: Int,
    permissionState: CameraPermissionState,
    isCameraReady: Boolean,
    isCapturing: Boolean,
    captureFlashCounter: Int,
    statusMessage: String?,
    onCycleFlash: () -> Unit,
    onCycleEv: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenGallery: () -> Unit,
    onShutterClick: () -> Unit,
    onOpenStockPicker: () -> Unit,
    onRetryPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier,
    isDeveloping: Boolean = false,
    onDevelopNow: () -> Unit = {},
    latestGalleryItem: GalleryItem? = null,
    cachedThumbnailLookup: (GalleryItem) -> Bitmap? = { null },
    thumbnailLoader: suspend (GalleryItem) -> Bitmap? = { null },
    previewContent: @Composable (Modifier) -> Unit = {},
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val haptics = LocalHapticFeedback.current
    var showCaptureFlash by remember { mutableStateOf(false) }
    var lastHandled by remember { mutableIntStateOf(captureFlashCounter) }

    LaunchedEffect(captureFlashCounter) {
        if (captureFlashCounter > lastHandled) {
            lastHandled = captureFlashCounter
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            showCaptureFlash = true
            delay(CAPTURE_FLASH_OVERLAY_MS)
            showCaptureFlash = false
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            // Compact Top Bar: FLASH, EV, optional •N develop-now button, Settings gear
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (style.isTonal) colors.surface else colors.background),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 46.dp)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ViewfinderTopPill(
                        onClick = onCycleFlash,
                        contentDescription = "Flash: ${flashMode.label}",
                    ) { fg ->
                        val labelStyle = EInkTypography.caption.copy(
                            color = fg,
                            fontWeight = FontWeight.Bold,
                        )
                        FlashGlyph(mode = flashMode, color = fg, modifier = Modifier.size(14.dp))
                        Box(contentAlignment = Alignment.Center) {
                            BasicText(
                                text = FlashMode.AUTO.label,
                                style = labelStyle,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .clearAndSetSemantics {}
                                    .drawWithContent {},
                            )
                            BasicText(
                                text = flashMode.label,
                                style = labelStyle,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }

                    ViewfinderTopPill(
                        onClick = onCycleEv,
                        contentDescription = "Exposure: ${evBias.label}",
                    ) { fg ->
                        val labelStyle = EInkTypography.caption.copy(
                            color = fg,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        )
                        Box(contentAlignment = Alignment.Center) {
                            BasicText(
                                text = EvBias.MINUS_HALF.label,
                                style = labelStyle,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .clearAndSetSemantics {}
                                    .drawWithContent {},
                            )
                            BasicText(
                                text = EvBias.PLUS_HALF.label,
                                style = labelStyle,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .clearAndSetSemantics {}
                                    .drawWithContent {},
                            )
                            BasicText(
                                text = evBias.label,
                                style = labelStyle,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    if (pendingCount > 0) {
                        var previousDisplayed by remember { mutableStateOf<Int?>(null) }
                        val displayedCount = resolveDisplayedQueueCount(
                            pendingCount = pendingCount,
                            isDeveloping = isDeveloping,
                            previousDisplayed = previousDisplayed,
                        )
                        SideEffect {
                            previousDisplayed = if (isDeveloping) displayedCount else null
                        }
                        val queueLabel = when {
                            displayedCount > 99 -> "99+"
                            isDeveloping || displayedCount >= 10 -> "$displayedCount"
                            else -> "\u2022$displayedCount"
                        }
                        val queueContentDescription = if (isDeveloping) {
                            "Developing $pendingCount queued photos"
                        } else {
                            "Develop $pendingCount queued photos"
                        }
                        if (isDeveloping) {
                            val activeBg = if (style.isTonal) colors.accent else colors.ink
                            val activeFg = if (style.isTonal) colors.onAccent else colors.background
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(EInkButtonShape)
                                    .background(activeBg, EInkButtonShape)
                                    .border(style.controlBorderWidth, colors.border, EInkButtonShape)
                                    .eInkClickable(
                                        enabled = false,
                                        role = Role.Button,
                                        contentDescription = queueContentDescription,
                                        onClick = {},
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                QueueCountLabel(text = queueLabel, color = activeFg)
                            }
                        } else {
                            EInkIconButton(
                                contentDescription = queueContentDescription,
                                onClick = onDevelopNow,
                                filled = false,
                                enabled = true,
                                buttonSize = 36.dp,
                                modifier = Modifier.size(36.dp),
                            ) { fg ->
                                QueueCountLabel(text = queueLabel, color = fg)
                            }
                        }
                    }

                    EInkIconButton(
                        contentDescription = "Settings",
                        onClick = onOpenSettings,
                        buttonSize = 36.dp,
                        modifier = Modifier.size(36.dp),
                    ) { fg ->
                        GearGlyph(color = fg, modifier = Modifier.size(18.dp))
                    }
                }
                EInkDivider(thickness = style.barDividerWidth)
            }

            // Center Optical Viewfinder Frame (centered upright 3:4, edge-to-edge, never photo-inverted)
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                val targetAspect = 3f / 4f
                val availW = maxWidth.value.coerceAtLeast(1f)
                val availH = maxHeight.value.coerceAtLeast(1f)
                val containerAspect = availW / availH
                val frameW = if (containerAspect > targetAspect) maxHeight * targetAspect else maxWidth
                val frameH = if (containerAspect > targetAspect) maxHeight else maxWidth / targetAspect

                Box(
                    modifier = Modifier
                        .size(frameW, frameH)
                        .background(Color.Black)
                        .border(1.dp, Color.White.copy(alpha = 0.25f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (permissionState == CameraPermissionState.GRANTED) {
                        previewContent(Modifier.fillMaxSize())

                        if (!isCameraReady) {
                            BasicText(
                                text = "Starting camera…",
                                style = EInkTypography.caption.copy(color = Color.White),
                                maxLines = 1,
                            )
                        }
                    } else {
                        CameraPermissionPrompt(
                            permissionState = permissionState,
                            onRetryPermission = onRetryPermission,
                            onOpenAppSettings = onOpenAppSettings,
                        )
                    }

                    if (!statusMessage.isNullOrBlank()) {
                        EInkToastBanner(
                            text = statusMessage,
                            maxLines = 2,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                        )
                    }
                }
            }

            // Bottom Deck: Gallery thumbnail | SHUTTER | Film canister stock button
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (style.isTonal) colors.surface else colors.background),
            ) {
                EInkDivider(thickness = style.barDividerWidth)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        val thumbBitmap = if (latestGalleryItem != null) {
                            key(latestGalleryItem.id) {
                                val initialBitmap = remember(latestGalleryItem.id) {
                                    cachedThumbnailLookup(latestGalleryItem)
                                }
                                val loaded by produceState(initialValue = initialBitmap, latestGalleryItem.id) {
                                    val cached = cachedThumbnailLookup(latestGalleryItem)
                                    value = cached
                                    if (cached == null) {
                                        value = thumbnailLoader(latestGalleryItem)
                                    }
                                }
                                loaded
                            }
                        } else {
                            null
                        }

                        EInkIconButton(
                            contentDescription = "Gallery",
                            onClick = onOpenGallery,
                            buttonSize = 46.dp,
                            modifier = Modifier.size(46.dp),
                        ) { fg ->
                            if (thumbBitmap != null) {
                                Image(
                                    bitmap = thumbBitmap.asImageBitmap(),
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("gallery_thumbnail_image"),
                                )
                            } else {
                                GalleryGridGlyph(color = fg, modifier = Modifier.size(20.dp))
                            }
                        }
                    }

                    val shutterEnabled = permissionState == CameraPermissionState.GRANTED &&
                        isCameraReady &&
                        !isCapturing
                    Box(
                        modifier = Modifier
                            .size(60.dp)
                            .clip(CircleShape)
                            .eInkClickable(
                                enabled = shutterEnabled,
                                role = Role.Button,
                                contentDescription = "Shutter",
                                onClick = onShutterClick,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        ShutterButtonGlyph(
                            ringColor = if (shutterEnabled) colors.ink else colors.inkDisabled,
                            fillColor = colors.accent,
                            modifier = Modifier.size(58.dp),
                            enabled = shutterEnabled,
                        )
                    }

                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        val density = LocalDensity.current
                        val codeFontSize = with(density) { 10.dp.toSp() }
                        val codeLineHeight = with(density) { 12.dp.toSp() }
                        val canisterFill = if (style.isTonal) colors.surfaceElevated else colors.background

                        Box(
                            modifier = Modifier
                                .size(width = 48.dp, height = 46.dp)
                                .eInkClickable(
                                    role = Role.Button,
                                    contentDescription = "Film Stock: ${stock.displayName}",
                                    onClick = onOpenStockPicker,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            FilmRollCanisterGlyph(
                                strokeColor = colors.ink,
                                fillColor = canisterFill,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = 5.dp, end = 11.dp, top = 11.dp, bottom = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = stock.rollCode,
                                    style = EInkTypography.caption.copy(
                                        color = colors.ink,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = codeFontSize,
                                        lineHeight = codeLineHeight,
                                    ),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showCaptureFlash) {
            val flashColor = if (colors.isNightMode) Color.White else Color.Black
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(flashColor)
                    .testTag("capture_flash_overlay"),
            )
        }
    }
}

/**
 * Resolves the queue count displayed while developing to limit redundant E-Ink badge redraws:
 * updates every photo at or below 10 (and immediately when starting or when a new shot is added),
 * and steps down in multiples of 5 above 10 without ever jumping upward.
 */
internal fun resolveDisplayedQueueCount(
    pendingCount: Int,
    isDeveloping: Boolean,
    previousDisplayed: Int?,
): Int {
    if (pendingCount <= 0) return 0
    if (!isDeveloping || pendingCount <= 10) return pendingCount
    if (previousDisplayed == null || pendingCount > previousDisplayed) return pendingCount
    val bucketed = ((pendingCount + 4) / 5) * 5
    return minOf(previousDisplayed, bucketed)
}

@Composable
private fun QueueCountLabel(
    text: String,
    color: Color,
) {
    val density = LocalDensity.current
    val style = if (text.length >= 3) {
        EInkTypography.caption.copy(
            color = color,
            fontSize = with(density) { 11.dp.toSp() },
            lineHeight = with(density) { 13.dp.toSp() },
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        )
    } else {
        EInkTypography.caption.copy(
            color = color,
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        )
    }
    BasicText(
        text = text,
        style = style,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
    )
}

@Composable
private fun ViewfinderTopPill(
    onClick: () -> Unit,
    contentDescription: String,
    content: @Composable (Color) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Row(
        modifier = Modifier
            .defaultMinSize(minHeight = 36.dp)
            .clip(EInkButtonShape)
            .background(if (style.isTonal) colors.surfaceElevated else colors.background, EInkButtonShape)
            .border(style.controlBorderWidth, colors.border, EInkButtonShape)
            .eInkClickable(
                role = Role.Button,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        content(colors.ink)
    }
}

@Composable
private fun CameraPermissionPrompt(
    permissionState: CameraPermissionState,
    onRetryPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val colors = EInkTheme.colors
    val isPermanent = permissionState == CameraPermissionState.PERMANENTLY_DENIED
    Column(
        modifier = Modifier
            .widthIn(max = 260.dp)
            .clip(EInkButtonShape)
            .background(colors.background, EInkButtonShape)
            .border(1.5.dp, colors.border, EInkButtonShape)
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CameraLensGlyph(color = colors.ink, modifier = Modifier.size(28.dp))
        BasicText(
            text = if (isPermanent) {
                "Camera access denied"
            } else {
                "Camera permission required"
            },
            style = EInkTypography.button.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
        BasicText(
            text = if (isPermanent) {
                "Enable Camera in App Settings to take photos."
            } else {
                "Grant Camera access to preview and capture film shots."
            },
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
            ),
        )
        EInkButton(
            text = if (isPermanent) "Open App Settings" else "Retry",
            onClick = if (isPermanent) onOpenAppSettings else onRetryPermission,
            filled = true,
            minHeight = 40.dp,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
