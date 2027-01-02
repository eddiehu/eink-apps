package com.epod.eink.ui.font

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font as PlatformFont
import android.graphics.fonts.FontFamily as PlatformFontFamily
import android.graphics.fonts.FontStyle as PlatformFontStyle
import android.os.Build
import android.util.TypedValue
import androidx.annotation.RequiresApi
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.res.ResourcesCompat
import java.io.File

@OptIn(ExperimentalTextApi::class)
internal fun toComposeResourceFont(slot: ResolvedFontSlot): Font {
    val weight = FontWeight(slot.slotWeight)
    val style = if (slot.isItalic) FontStyle.Italic else FontStyle.Normal
    val variation = buildVariableComposeSettings(
        weight = slot.variationWeight,
        opticalSize = slot.opticalSize,
        slant = slot.slant,
        width = slot.width,
    )
    return if (variation != null) {
        Font(
            resId = slot.resId,
            weight = weight,
            style = style,
            variationSettings = variation,
        )
    } else {
        Font(resId = slot.resId, weight = weight, style = style)
    }
}

@OptIn(ExperimentalTextApi::class)
internal fun toComposeFileFont(slot: ResolvedFontSlot): Font {
    val file = requireNotNull(slot.file)
    val weight = FontWeight(slot.slotWeight)
    val style = if (slot.isItalic) FontStyle.Italic else FontStyle.Normal
    val variation = buildVariableComposeSettings(
        weight = slot.variationWeight,
        opticalSize = slot.opticalSize,
        slant = slot.slant,
        width = slot.width,
    )
    return if (variation != null) {
        Font(
            file = file,
            weight = weight,
            style = style,
            variationSettings = variation,
        )
    } else {
        Font(file = file, weight = weight, style = style)
    }
}

@OptIn(ExperimentalTextApi::class)
internal class PlatformSlotComposeFont(
    val slot: ResolvedFontSlot,
    val fileStamp: Long = 0L,
    private val preloadedTypeface: Typeface? = null,
) : AndroidFont(FontLoadingStrategy.Blocking, PlatformSlotTypefaceLoader, FontVariation.Settings()) {
    override val weight: FontWeight = FontWeight(slot.slotWeight)
    override val style: FontStyle = if (slot.isItalic) FontStyle.Italic else FontStyle.Normal

    internal fun resolveTypeface(context: Context): Typeface? =
        preloadedTypeface ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            buildPlatformSlotTypeface(context, slot)
        } else {
            null
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlatformSlotComposeFont) return false
        return slot == other.slot && fileStamp == other.fileStamp
    }

    override fun hashCode(): Int {
        var result = slot.hashCode()
        result = 31 * result + fileStamp.hashCode()
        return result
    }
}

private object PlatformSlotTypefaceLoader : AndroidFont.TypefaceLoader {
    override fun loadBlocking(context: Context, font: AndroidFont): Typeface? =
        (font as? PlatformSlotComposeFont)?.resolveTypeface(context)

    override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface? =
        loadBlocking(context, font)
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildPlatformSlotTypeface(
    context: Context,
    slot: ResolvedFontSlot,
): Typeface? = runCatching {
    val appCtx = context.applicationContext ?: context
    val slant = if (slot.isItalic) {
        PlatformFontStyle.FONT_SLANT_ITALIC
    } else {
        PlatformFontStyle.FONT_SLANT_UPRIGHT
    }
    if (slot.resId != 0) {
        val builder = PlatformFont.Builder(appCtx.resources, slot.resId)
            .setWeight(slot.slotWeight)
            .setSlant(slant)
        val varSettings = buildFontVariationSettingsString(
            weight = slot.variationWeight,
            opticalSize = slot.opticalSize,
            slant = slot.slant,
            width = slot.width,
        )
        if (varSettings.isNotEmpty()) {
            builder.setFontVariationSettings(varSettings)
        }
        val platformFont = builder.build()
        Typeface.CustomFallbackBuilder(PlatformFontFamily.Builder(platformFont).build())
            .setStyle(PlatformFontStyle(slot.slotWeight, slant))
            .build()
    } else {
        val file = slot.file?.takeIf { it.isFile } ?: return@runCatching null
        val platformFont = buildCustomPlatformFont(
            file = file,
            slotWeight = slot.slotWeight,
            slant = slant,
            variationWeight = slot.variationWeight,
            width = slot.width,
        )
        Typeface.CustomFallbackBuilder(PlatformFontFamily.Builder(platformFont).build())
            .setStyle(PlatformFontStyle(slot.slotWeight, slant))
            .build()
    }
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
internal fun buildVariableResourceComposeFontFamily(
    context: Context,
    src: EInkFontSource.VariableResources,
    effectiveWeight: EInkFontWeight,
    effectiveWidthPercent: Int?,
): FontFamily? = runCatching {
    val slots = resolveVariableResourceSlots(src, effectiveWeight, effectiveWidthPercent)
    val fonts = ArrayList<Font>(slots.size)
    for (slot in slots) {
        val preloaded = buildPlatformSlotTypeface(context, slot) ?: return@runCatching null
        fonts += PlatformSlotComposeFont(
            slot = slot,
            preloadedTypeface = preloaded,
        )
    }
    if (fonts.isEmpty()) null else FontFamily(fonts)
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
internal fun buildCustomComposeFontFamily(
    context: Context,
    src: EInkFontSource.CustomFiles,
    effectiveWeight: EInkFontWeight,
    effectiveWidthPercent: Int?,
): FontFamily? = runCatching {
    if (!src.regularFile.isFile && src.mediumFile?.isFile != true && src.semiBoldFile?.isFile != true) return@runCatching null
    val slots = resolveCustomFileSlots(
        src = src,
        effectiveWeight = effectiveWeight,
        requireExistingFiles = true,
        preferredWidthPercent = effectiveWidthPercent,
    )
    if (slots.isEmpty()) return@runCatching null
    val fonts = ArrayList<Font>(slots.size)
    for (slot in slots) {
        val preloaded = buildPlatformSlotTypeface(context, slot) ?: continue
        fonts += PlatformSlotComposeFont(
            slot = slot,
            fileStamp = src.fileStamp,
            preloadedTypeface = preloaded,
        )
    }
    if (fonts.isEmpty()) null else FontFamily(fonts)
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildCustomPlatformFont(
    file: File,
    slotWeight: Int,
    slant: Int,
    variationWeight: Int?,
    width: Float? = null,
): PlatformFont {
    val builder = PlatformFont.Builder(file)
        .setWeight(slotWeight)
        .setSlant(slant)
    val varSettings = buildFontVariationSettingsString(
        weight = variationWeight,
        width = width,
    )
    if (varSettings.isNotEmpty()) {
        builder.setFontVariationSettings(varSettings)
    }
    return builder.build()
}

@OptIn(ExperimentalTextApi::class)
private fun buildVariableComposeSettings(
    weight: Int? = null,
    opticalSize: Float? = null,
    slant: Float? = null,
    width: Float? = null,
): FontVariation.Settings? {
    val settings = ArrayList<FontVariation.Setting>(4)
    if (weight != null) {
        settings += FontVariation.weight(weight)
    }
    val opsz = opticalSize?.takeIf { it.isFinite() && it > 0f }
    if (opsz != null) {
        settings += FontVariation.Setting("opsz", opsz)
    }
    val wdth = width?.takeIf { it.isFinite() && it > 0f }
    if (wdth != null) {
        settings += FontVariation.Setting("wdth", wdth)
    }
    val slnt = slant?.takeIf { it.isFinite() && it != 0f }
    if (slnt != null) {
        settings += FontVariation.Setting("slnt", slnt)
    }
    return if (settings.isEmpty()) null else FontVariation.Settings(*settings.toTypedArray())
}

internal fun resolveAndroidTypefaceOrNullImpl(
    family: EInkFontFamily,
    context: Context?,
    preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    styleFlags: Int = Typeface.NORMAL,
    preferredWidthPercent: Int? = null,
): Typeface? {
    val isBold = (styleFlags and 1) != 0
    val isItalic = (styleFlags and 2) != 0
    val cleanFlags = when {
        isBold && isItalic -> Typeface.BOLD_ITALIC
        isBold -> Typeface.BOLD
        isItalic -> Typeface.ITALIC
        else -> Typeface.NORMAL
    }
    val effective = family.effectiveWeight(preferredWeight)
    val effectiveWidth = family.effectiveWidthPercent(preferredWidthPercent)
    val fallbackBase = when (family.category) {
        EInkFontCategory.SERIF -> Typeface.SERIF
        EInkFontCategory.SANS -> Typeface.SANS_SERIF
        EInkFontCategory.MONO -> Typeface.MONOSPACE
    }

    val resolved: Typeface? = when (val src = family.source) {
        is EInkFontSource.System -> {
            val spec = resolveSystemTypefaceSpec(src.category, effective, isBold, isItalic)
            val systemBase = when (spec.category) {
                EInkFontCategory.SERIF -> Typeface.SERIF
                EInkFontCategory.SANS -> Typeface.SANS_SERIF
                EInkFontCategory.MONO -> Typeface.MONOSPACE
            }
            if (spec.useMediumWeight) {
                runCatching {
                    Typeface.create(Typeface.SANS_SERIF, EInkFontWeight.MEDIUM.cssWeight, isItalic)
                }.getOrNull() ?: run {
                    val medBase = runCatching { Typeface.create("sans-serif-medium", Typeface.NORMAL) }.getOrNull()
                    if (medBase != null && isItalic) {
                        runCatching { Typeface.create(medBase, Typeface.ITALIC) }.getOrNull() ?: medBase
                    } else {
                        medBase
                    }
                }
            } else {
                runCatching { Typeface.create(systemBase, spec.cleanFlags) }.getOrNull()
            }
        }

        is EInkFontSource.StaticResources -> {
            val appCtx = context?.applicationContext ?: context
            if (appCtx == null) {
                null
            } else {
                val chosen = selectStaticResource(src, effective, isBold, isItalic)
                val loaded = runCatching { ResourcesCompat.getFont(appCtx, chosen.resId) }.getOrNull()
                applyMissingStyleIfNeeded(loaded, chosen.missingStyleFlags)
            }
        }

        is EInkFontSource.VariableResources -> {
            val appCtx = context?.applicationContext ?: context
            if (appCtx == null) {
                null
            } else {
                val spec = resolveVariableResourceSpec(src, effective, isBold, isItalic, effectiveWidth)
                val built = buildVariableResourceTypeface(appCtx, spec)
                    ?: runCatching { ResourcesCompat.getFont(appCtx, spec.resId) }.getOrNull()
                applyMissingStyleIfNeeded(built, spec.missingStyleFlags)
            }
        }

        is EInkFontSource.CustomFiles -> {
            val chosen = selectCustomFile(src, effective, isBold, isItalic)
            if (!chosen.file.isFile) {
                null
            } else {
                val varSettings = resolveCustomFileVariationSettings(
                    chosen = chosen,
                    effectiveWeight = effective,
                    effectiveWidthPercent = effectiveWidth,
                    isBold = isBold,
                )
                val built = if (varSettings.isNotEmpty()) {
                    runCatching {
                        Typeface.Builder(chosen.file)
                            .setFontVariationSettings(varSettings)
                            .build()
                    }.getOrNull() ?: runCatching { Typeface.createFromFile(chosen.file) }.getOrNull()
                } else {
                    runCatching { Typeface.createFromFile(chosen.file) }.getOrNull()
                }
                applyMissingStyleIfNeeded(built, chosen.missingStyleFlags)
            }
        }
    }

    return resolved ?: runCatching { Typeface.create(fallbackBase, cleanFlags) }.getOrNull() ?: fallbackBase
}

private fun applyMissingStyleIfNeeded(base: Typeface?, missingFlags: Int): Typeface? {
    if (base == null || missingFlags == Typeface.NORMAL) return base
    return runCatching { Typeface.create(base, missingFlags) }.getOrNull() ?: base
}

private fun buildVariableResourceTypeface(
    context: Context,
    spec: ResolvedVariableTypefaceSpec,
): Typeface? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val platformSlant = if (spec.isItalic) {
            PlatformFontStyle.FONT_SLANT_ITALIC
        } else {
            PlatformFontStyle.FONT_SLANT_UPRIGHT
        }
        val builtApi29 = runCatching {
            val font = PlatformFont.Builder(context.resources, spec.resId)
                .setWeight(spec.targetWeight)
                .setSlant(platformSlant)
                .setFontVariationSettings(spec.variationSettings)
                .build()
            Typeface.CustomFallbackBuilder(PlatformFontFamily.Builder(font).build())
                .setStyle(PlatformFontStyle(spec.targetWeight, platformSlant))
                .build()
        }.getOrNull()
        if (builtApi29 != null) return builtApi29
    }
    return runCatching {
        val tv = TypedValue()
        context.resources.getValue(spec.resId, tv, true)
        val assetPath = tv.string?.toString()?.takeIf { it.isNotBlank() } ?: return@runCatching null
        Typeface.Builder(context.assets, assetPath)
            .setWeight(spec.targetWeight)
            .setItalic(spec.isItalic)
            .setFontVariationSettings(spec.variationSettings)
            .build()
    }.getOrNull()
}
