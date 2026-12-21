package com.epod.camera.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.camera.model.GalleryItem
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.TrashGlyph
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-screen photo previewer with stock label, tabular timestamp, and 1-step confirm Delete.
 * Never photo-inverts images in Night Mode.
 */
@Composable
fun PhotoViewerScreen(
    item: GalleryItem?,
    cachedPreviewLookup: (GalleryItem) -> Bitmap?,
    previewLoader: suspend (GalleryItem) -> Bitmap?,
    onBack: () -> Unit,
    onDeleteConfirmed: (GalleryItem) -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    stockLabelLoader: suspend (GalleryItem.Developed) -> String? = { it.stockLabel },
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    var confirmDelete by remember(item?.id) { mutableStateOf(false) }
    val resolvedStockLabel by produceState(
        initialValue = item?.stockLabel,
        key1 = item?.id,
        key2 = (item as? GalleryItem.Developed)?.contentUri,
    ) {
        value = when (item) {
            null -> null
            is GalleryItem.Queued -> item.stockLabel
            is GalleryItem.Developed -> item.stockLabel ?: stockLabelLoader(item)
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
            baseRowPaddingDp = 12.dp,
        )

        Column(modifier = Modifier.fillMaxSize()) {
            EInkTopBar(
                horizontalPadding = screenPadding.topBarHorizontalDp,
                leftContent = {
                    EInkBackButton(
                        label = resolvedStockLabel ?: "Photo",
                        onClick = onBack,
                    )
                },
                rightContent = {
                    if (item != null && !confirmDelete) {
                        EInkIconButton(
                            contentDescription = "Delete photo",
                            onClick = { confirmDelete = true },
                            buttonSize = 36.dp,
                        ) { fg ->
                            TrashGlyph(color = fg, modifier = Modifier.size(18.dp))
                        }
                    }
                },
            )

            if (item == null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "Photo unavailable",
                        style = EInkTypography.body.copy(color = colors.inkSecondary),
                    )
                }
            } else {
                val initialBitmap = remember(item.id) { cachedPreviewLookup(item) }
                val bitmap by produceState(initialValue = initialBitmap, item.id) {
                    value = cachedPreviewLookup(item) ?: previewLoader(item)
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(colors.background)
                        .padding(8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val loaded = bitmap
                    if (loaded != null) {
                        Image(
                            bitmap = loaded.asImageBitmap(),
                            contentDescription = resolvedStockLabel ?: "Film photo",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .border(1.dp, colors.border),
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CameraLensGlyph(color = colors.inkSecondary, modifier = Modifier.size(32.dp))
                            BasicText(
                                text = "Loading preview…",
                                style = EInkTypography.caption.copy(color = colors.inkSecondary),
                            )
                        }
                    }

                    if (item is GalleryItem.Queued) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(6.dp)
                                .background(Color.Black)
                                .border(1.dp, Color.White)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            BasicText(
                                text = "QUEUED",
                                style = EInkTypography.caption.copy(
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }

                EInkDivider(thickness = style.barDividerWidth)

                if (confirmDelete) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (style.isTonal) colors.surface else colors.background)
                            .defaultMinSize(minHeight = 52.dp)
                            .padding(horizontal = screenPadding.rowHorizontalDp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BasicText(
                            text = "Delete photo?",
                            style = EInkTypography.button.copy(color = colors.ink),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        EInkButton(
                            text = "Yes",
                            onClick = {
                                confirmDelete = false
                                onDeleteConfirmed(item)
                            },
                            filled = true,
                            tone = EInkButtonTone.DESTRUCTIVE,
                            minHeight = 36.dp,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.defaultMinSize(minWidth = 64.dp),
                        )
                        EInkButton(
                            text = "No",
                            onClick = { confirmDelete = false },
                            filled = false,
                            minHeight = 36.dp,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.defaultMinSize(minWidth = 64.dp),
                        )
                    }
                } else {
                    val formattedTime = remember(item.timestampMs) { formatPhotoTimestamp(item.timestampMs) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (style.isTonal) colors.surface else colors.background)
                            .defaultMinSize(minHeight = 52.dp)
                            .padding(horizontal = screenPadding.rowHorizontalDp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        BasicText(
                            text = resolvedStockLabel ?: "Film",
                            style = EInkTypography.button.copy(color = colors.ink),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        BasicText(
                            text = formattedTime,
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

internal fun formatPhotoTimestamp(timestampMs: Long): String {
    if (timestampMs <= 0L) return "—"
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    return fmt.format(Date(timestampMs))
}
