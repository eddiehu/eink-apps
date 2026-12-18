package com.epod.camera.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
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

private const val CAPTURE_FLASH_OVERLAY_MS = 100L

/**
 * Stateless viewfinder screen fitting `320×533 dp` even at `140%` font scale.
 *
 * Accepts a [previewContent] slot so unit/Roborazzi tests can render deterministically without live
 * Camera2 hardware while production hosts a `TextureView` inside the `3:4` optical frame.
 * Viewfinder imagery is never photo-inverted in Night Mode.
 */
@Composable
fun ViewfinderScreen(
    stock: FilmStock,
    flashMode: FlashMode,
    evBias: EvBias,
    gridEnabled: Boolean,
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        // Compact Top Bar: FLASH, EV, optional •N pending badge, Settings gear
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
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ViewfinderTopPill(
                    onClick = onCycleFlash,
                    contentDescription = "Flash: ${flashMode.label}",
                ) { fg ->
                    FlashGlyph(mode = flashMode, color = fg, modifier = Modifier.size(14.dp))
                    BasicText(
                        text = flashMode.label,
                        style = EInkTypography.caption.copy(
                            color = fg,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                ViewfinderTopPill(
                    onClick = onCycleEv,
                    contentDescription = "Exposure: ${evBias.label}",
                ) { fg ->
                    BasicText(
                        text = evBias.label,
                        style = EInkTypography.caption.copy(
                            color = fg,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                if (pendingCount > 0) {
                    Box(
                        modifier = Modifier
                            .clip(EInkButtonShape)
                            .border(1.dp, colors.border, EInkButtonShape)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "\u2022$pendingCount",
                            style = EInkTypography.caption.copy(
                                color = colors.ink,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                        )
                    }
                }

                EInkIconButton(
                    contentDescription = "Settings",
                    onClick = onOpenSettings,
                    buttonSize = 36.dp,
                ) { fg ->
                    GearGlyph(color = fg, modifier = Modifier.size(18.dp))
                }
            }
            EInkDivider(thickness = style.barDividerWidth)
        }

        // Center Optical Viewfinder Frame (centered upright 3:4, never photo-inverted)
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black)
                .padding(4.dp),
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

                    if (gridEnabled) {
                        RuleOfThirdsGridOverlay(modifier = Modifier.fillMaxSize())
                    }

                    if (!isCameraReady) {
                        BasicText(
                            text = "Starting camera…",
                            style = EInkTypography.caption.copy(color = Color.White),
                            maxLines = 1,
                        )
                    }

                    if (showCaptureFlash) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.White),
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

        // Bottom Deck: Gallery icon | SHUTTER | STOCK pill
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
                    EInkIconButton(
                        contentDescription = "Gallery",
                        onClick = onOpenGallery,
                        buttonSize = 46.dp,
                    ) { fg ->
                        GalleryGridGlyph(color = fg, modifier = Modifier.size(20.dp))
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
                    EInkButton(
                        text = stock.shortLabel,
                        onClick = onOpenStockPicker,
                        filled = false,
                        minHeight = 40.dp,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        textStyle = EInkTypography.caption.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        ),
                        contentDescription = "Film Stock: ${stock.displayName}",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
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
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        content(colors.ink)
    }
}

@Composable
private fun RuleOfThirdsGridOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val gridColor = Color.White.copy(alpha = 0.65f)
        val stroke = 1f
        val x1 = size.width / 3f
        val x2 = size.width * 2f / 3f
        val y1 = size.height / 3f
        val y2 = size.height * 2f / 3f

        drawLine(gridColor, Offset(x1, 0f), Offset(x1, size.height), strokeWidth = stroke)
        drawLine(gridColor, Offset(x2, 0f), Offset(x2, size.height), strokeWidth = stroke)
        drawLine(gridColor, Offset(0f, y1), Offset(size.width, y1), strokeWidth = stroke)
        drawLine(gridColor, Offset(0f, y2), Offset(size.width, y2), strokeWidth = stroke)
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
