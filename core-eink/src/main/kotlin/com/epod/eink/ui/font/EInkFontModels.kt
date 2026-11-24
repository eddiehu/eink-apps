package com.epod.eink.ui.font

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.graphics.fonts.Font as PlatformFont
import android.graphics.fonts.FontFamily as PlatformFontFamily
import android.os.Build
import android.util.TypedValue
import androidx.annotation.FontRes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.res.ResourcesCompat
import java.io.File
import java.util.Locale

enum class EInkFontCategory(
    val displayName: String,
    val storageKey: String,
) {
    SERIF(displayName = "Serif", storageKey = "serif"),
    SANS(displayName = "Sans", storageKey = "sans"),
    MONO(displayName = "Mono", storageKey = "mono");

    companion object {
        fun fromStorageKey(value: String?): EInkFontCategory =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "serif" -> SERIF
                "sans" -> SANS
                "mono", "monospace" -> MONO
                else -> SERIF
            }
    }
}

enum class EInkFontWeight(
    val cssWeight: Int,
    val shortLabel: String,
    val displayName: String,
    val storageKey: String,
) {
    REGULAR(cssWeight = 400, shortLabel = "Reg", displayName = "Regular", storageKey = "regular"),
    MEDIUM(cssWeight = 500, shortLabel = "Med", displayName = "Medium", storageKey = "medium");

    companion object {
        fun fromStorageKey(value: String?): EInkFontWeight =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "medium", "med", "500" -> MEDIUM
                else -> REGULAR
            }
    }
}

@Immutable
data class EInkFontSelection(
    val fontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
    val weight: EInkFontWeight = EInkFontWeight.REGULAR,
) {
    fun normalized(fallbackFontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID): EInkFontSelection {
        val cleaned = fontId.trim().ifEmpty { fallbackFontId }
        return if (cleaned == fontId) this else copy(fontId = cleaned)
    }

    companion object {
        const val KEY_UI_FONT_ID = "ui_font_id"
        const val KEY_UI_FONT_WEIGHT = "ui_font_weight"

        fun readFromPrefs(
            prefs: SharedPreferences,
            fontIdKey: String = KEY_UI_FONT_ID,
            weightKey: String = KEY_UI_FONT_WEIGHT,
            defaultFontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
        ): EInkFontSelection {
            val rawId = prefs.getString(fontIdKey, null)?.trim()?.takeIf { it.isNotEmpty() } ?: defaultFontId
            val rawWeight = EInkFontWeight.fromStorageKey(prefs.getString(weightKey, null))
            return EInkFontSelection(fontId = rawId, weight = rawWeight)
        }

        fun writeToPrefs(
            prefs: SharedPreferences,
            selection: EInkFontSelection,
            fontIdKey: String = KEY_UI_FONT_ID,
            weightKey: String = KEY_UI_FONT_WEIGHT,
            defaultFontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
        ) {
            val normalized = selection.normalized(defaultFontId)
            prefs.edit()
                .putString(fontIdKey, normalized.fontId)
                .putString(weightKey, normalized.weight.storageKey)
                .apply()
        }
    }
}

fun readUiFontFromPrefs(prefs: SharedPreferences): EInkFontSelection =
    EInkFontSelection.readFromPrefs(prefs)

fun writeUiFontToPrefs(prefs: SharedPreferences, selection: EInkFontSelection) {
    EInkFontSelection.writeToPrefs(prefs, selection)
}

@Immutable
sealed interface EInkFontSource {
    data object SystemSans : EInkFontSource

    data class StaticResources(
        @FontRes val regularRes: Int,
        @FontRes val italicRes: Int = 0,
        @FontRes val mediumRes: Int = 0,
        @FontRes val mediumItalicRes: Int = 0,
        @FontRes val boldRes: Int = 0,
        @FontRes val boldItalicRes: Int = 0,
    ) : EInkFontSource

    data class VariableResources(
        @FontRes val uprightVfRes: Int,
        @FontRes val italicVfRes: Int = 0,
        val minWeight: Int = 400,
        val maxWeight: Int = 700,
        val supportsMedium: Boolean = true,
    ) : EInkFontSource

    data class CustomFiles(
        val regularFile: File,
        val italicFile: File? = null,
        val mediumFile: File? = null,
        val mediumItalicFile: File? = null,
        val boldFile: File? = null,
        val boldItalicFile: File? = null,
        val isVariableUpright: Boolean = false,
        val isVariableItalic: Boolean = false,
        val uprightMinWeight: Int = 400,
        val uprightMaxWeight: Int = 700,
        val italicMinWeight: Int = 400,
        val italicMaxWeight: Int = 700,
        val supportsMedium: Boolean = false,
    ) : EInkFontSource
}

@Immutable
data class EInkFontFamily(
    val id: String,
    val displayName: String,
    val category: EInkFontCategory,
    val isUserFont: Boolean,
    val supportsMedium: Boolean,
    val source: EInkFontSource,
) {
    fun effectiveWeight(preferredWeight: EInkFontWeight): EInkFontWeight =
        if (preferredWeight == EInkFontWeight.MEDIUM && supportsMedium) {
            EInkFontWeight.MEDIUM
        } else {
            EInkFontWeight.REGULAR
        }

    fun toComposeFontFamily(preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR): FontFamily {
        val effective = effectiveWeight(preferredWeight)
        return when (val src = source) {
            EInkFontSource.SystemSans -> FontFamily.SansSerif

            is EInkFontSource.StaticResources -> {
                val fonts = ArrayList<Font>(8)
                val baseUpright = if (effective == EInkFontWeight.MEDIUM && src.mediumRes != 0) {
                    src.mediumRes
                } else {
                    src.regularRes
                }
                fonts += Font(resId = baseUpright, weight = FontWeight.Normal, style = FontStyle.Normal)
                fonts += Font(resId = baseUpright, weight = FontWeight.Medium, style = FontStyle.Normal)
                if (src.boldRes != 0) {
                    fonts += Font(resId = src.boldRes, weight = FontWeight.SemiBold, style = FontStyle.Normal)
                    fonts += Font(resId = src.boldRes, weight = FontWeight.Bold, style = FontStyle.Normal)
                }

                val baseItalic = if (effective == EInkFontWeight.MEDIUM && src.mediumItalicRes != 0) {
                    src.mediumItalicRes
                } else {
                    src.italicRes
                }
                if (baseItalic != 0) {
                    fonts += Font(resId = baseItalic, weight = FontWeight.Normal, style = FontStyle.Italic)
                    fonts += Font(resId = baseItalic, weight = FontWeight.Medium, style = FontStyle.Italic)
                }
                if (src.boldItalicRes != 0) {
                    fonts += Font(resId = src.boldItalicRes, weight = FontWeight.SemiBold, style = FontStyle.Italic)
                    fonts += Font(resId = src.boldItalicRes, weight = FontWeight.Bold, style = FontStyle.Italic)
                }
                FontFamily(fonts)
            }

            is EInkFontSource.VariableResources -> {
                val fonts = ArrayList<Font>(8)
                addVariableResourceFonts(
                    out = fonts,
                    resId = src.uprightVfRes,
                    style = FontStyle.Normal,
                    effectiveWeight = effective,
                    minWeight = src.minWeight,
                    maxWeight = src.maxWeight,
                )
                if (src.italicVfRes != 0) {
                    addVariableResourceFonts(
                        out = fonts,
                        resId = src.italicVfRes,
                        style = FontStyle.Italic,
                        effectiveWeight = effective,
                        minWeight = src.minWeight,
                        maxWeight = src.maxWeight,
                    )
                }
                FontFamily(fonts)
            }

            is EInkFontSource.CustomFiles -> {
                val fonts = ArrayList<Font>(8)
                val baseUprightFile = if (effective == EInkFontWeight.MEDIUM && src.mediumFile != null) {
                    src.mediumFile
                } else {
                    src.regularFile
                }
                if (src.isVariableUpright && baseUprightFile == src.regularFile) {
                    val baseW = effective.cssWeight.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
                    fonts += fileFontWithWeight(src.regularFile, FontWeight.Normal, FontStyle.Normal, baseW)
                    fonts += fileFontWithWeight(src.regularFile, FontWeight.Medium, FontStyle.Normal, baseW)
                    if (src.boldFile != null && src.boldFile != src.regularFile) {
                        fonts += Font(file = src.boldFile, weight = FontWeight.SemiBold, style = FontStyle.Normal)
                        fonts += Font(file = src.boldFile, weight = FontWeight.Bold, style = FontStyle.Normal)
                    } else {
                        val semiW = 600.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
                        val boldW = 700.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
                        fonts += fileFontWithWeight(src.regularFile, FontWeight.SemiBold, FontStyle.Normal, semiW)
                        fonts += fileFontWithWeight(src.regularFile, FontWeight.Bold, FontStyle.Normal, boldW)
                    }
                } else {
                    fonts += Font(file = baseUprightFile, weight = FontWeight.Normal, style = FontStyle.Normal)
                    fonts += Font(file = baseUprightFile, weight = FontWeight.Medium, style = FontStyle.Normal)
                    if (src.boldFile != null) {
                        fonts += Font(file = src.boldFile, weight = FontWeight.SemiBold, style = FontStyle.Normal)
                        fonts += Font(file = src.boldFile, weight = FontWeight.Bold, style = FontStyle.Normal)
                    }
                }

                val baseItalicFile = if (effective == EInkFontWeight.MEDIUM && src.mediumItalicFile != null) {
                    src.mediumItalicFile
                } else {
                    src.italicFile
                }
                if (baseItalicFile != null) {
                    if (src.isVariableItalic && baseItalicFile == src.italicFile) {
                        val baseW = effective.cssWeight.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                        fonts += fileFontWithWeight(baseItalicFile, FontWeight.Normal, FontStyle.Italic, baseW)
                        fonts += fileFontWithWeight(baseItalicFile, FontWeight.Medium, FontStyle.Italic, baseW)
                        if (src.boldItalicFile != null && src.boldItalicFile != baseItalicFile) {
                            fonts += Font(file = src.boldItalicFile, weight = FontWeight.SemiBold, style = FontStyle.Italic)
                            fonts += Font(file = src.boldItalicFile, weight = FontWeight.Bold, style = FontStyle.Italic)
                        } else {
                            val semiW = 600.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                            val boldW = 700.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                            fonts += fileFontWithWeight(baseItalicFile, FontWeight.SemiBold, FontStyle.Italic, semiW)
                            fonts += fileFontWithWeight(baseItalicFile, FontWeight.Bold, FontStyle.Italic, boldW)
                        }
                    } else {
                        fonts += Font(file = baseItalicFile, weight = FontWeight.Normal, style = FontStyle.Italic)
                        fonts += Font(file = baseItalicFile, weight = FontWeight.Medium, style = FontStyle.Italic)
                        if (src.boldItalicFile != null) {
                            fonts += Font(file = src.boldItalicFile, weight = FontWeight.SemiBold, style = FontStyle.Italic)
                            fonts += Font(file = src.boldItalicFile, weight = FontWeight.Bold, style = FontStyle.Italic)
                        }
                    }
                }
                FontFamily(fonts)
            }
        }
    }

    fun resolveAndroidTypeface(
        context: Context?,
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        styleFlags: Int = Typeface.NORMAL,
    ): Typeface = resolveAndroidTypefaceOrNull(context, preferredWeight, styleFlags) ?: Typeface.DEFAULT

    fun resolveAndroidTypefaceOrNull(
        context: Context?,
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        styleFlags: Int = Typeface.NORMAL,
    ): Typeface? {
        val isBold = (styleFlags and 1) != 0
        val isItalic = (styleFlags and 2) != 0
        val cleanFlags = when {
            isBold && isItalic -> Typeface.BOLD_ITALIC
            isBold -> Typeface.BOLD
            isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val effective = effectiveWeight(preferredWeight)
        val fallbackBase = when (category) {
            EInkFontCategory.SERIF -> Typeface.SERIF
            EInkFontCategory.SANS -> Typeface.SANS_SERIF
            EInkFontCategory.MONO -> Typeface.MONOSPACE
        }

        val resolved: Typeface? = when (val src = source) {
            EInkFontSource.SystemSans -> {
                if (!isBold && effective == EInkFontWeight.MEDIUM) {
                    val medBase = runCatching { Typeface.create("sans-serif-medium", Typeface.NORMAL) }.getOrNull()
                    if (medBase != null && isItalic) {
                        runCatching { Typeface.create(medBase, Typeface.ITALIC) }.getOrNull() ?: medBase
                    } else {
                        medBase
                    }
                } else {
                    runCatching { Typeface.create(Typeface.SANS_SERIF, cleanFlags) }.getOrNull()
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
                    val useItalicRes = isItalic && src.italicVfRes != 0
                    val resId = if (useItalicRes) src.italicVfRes else src.uprightVfRes
                    val targetWght = (if (isBold) 700 else effective.cssWeight)
                        .coerceIn(src.minWeight, src.maxWeight)
                    val built = buildVariableResourceTypeface(appCtx, resId, targetWght)
                        ?: runCatching { ResourcesCompat.getFont(appCtx, resId) }.getOrNull()
                    val missingFlags = if (isItalic && !useItalicRes) Typeface.ITALIC else Typeface.NORMAL
                    applyMissingStyleIfNeeded(built, missingFlags)
                }
            }

            is EInkFontSource.CustomFiles -> {
                val chosen = selectCustomFile(src, effective, isBold, isItalic)
                if (!chosen.file.isFile) {
                    null
                } else {
                    val built = if (chosen.isVariable) {
                        val targetWght = (if (isBold) 700 else effective.cssWeight)
                            .coerceIn(chosen.minWeight, chosen.maxWeight)
                        runCatching {
                            Typeface.Builder(chosen.file)
                                .setFontVariationSettings("'wght' $targetWght")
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

    private data class ChosenStaticRes(
        @FontRes val resId: Int,
        val missingStyleFlags: Int,
    )

    private data class ChosenCustomFile(
        val file: File,
        val isVariable: Boolean,
        val minWeight: Int,
        val maxWeight: Int,
        val missingStyleFlags: Int,
    )

    private fun selectStaticResource(
        src: EInkFontSource.StaticResources,
        effective: EInkFontWeight,
        isBold: Boolean,
        isItalic: Boolean,
    ): ChosenStaticRes {
        val mediumDesired = effective == EInkFontWeight.MEDIUM
        return when {
            isBold && isItalic -> when {
                src.boldItalicRes != 0 -> ChosenStaticRes(src.boldItalicRes, Typeface.NORMAL)
                src.boldRes != 0 -> ChosenStaticRes(src.boldRes, Typeface.ITALIC)
                src.italicRes != 0 -> ChosenStaticRes(src.italicRes, Typeface.BOLD)
                else -> ChosenStaticRes(src.regularRes, Typeface.BOLD_ITALIC)
            }
            isBold -> when {
                src.boldRes != 0 -> ChosenStaticRes(src.boldRes, Typeface.NORMAL)
                else -> ChosenStaticRes(src.regularRes, Typeface.BOLD)
            }
            isItalic -> when {
                mediumDesired && src.mediumItalicRes != 0 -> ChosenStaticRes(src.mediumItalicRes, Typeface.NORMAL)
                src.italicRes != 0 -> ChosenStaticRes(src.italicRes, Typeface.NORMAL)
                mediumDesired && src.mediumRes != 0 -> ChosenStaticRes(src.mediumRes, Typeface.ITALIC)
                else -> ChosenStaticRes(src.regularRes, Typeface.ITALIC)
            }
            mediumDesired && src.mediumRes != 0 -> ChosenStaticRes(src.mediumRes, Typeface.NORMAL)
            else -> ChosenStaticRes(src.regularRes, Typeface.NORMAL)
        }
    }

    private fun selectCustomFile(
        src: EInkFontSource.CustomFiles,
        effective: EInkFontWeight,
        isBold: Boolean,
        isItalic: Boolean,
    ): ChosenCustomFile {
        val mediumDesired = effective == EInkFontWeight.MEDIUM
        return when {
            isBold && isItalic -> when {
                src.boldItalicFile != null -> ChosenCustomFile(
                    file = src.boldItalicFile,
                    isVariable = src.isVariableItalic && src.boldItalicFile == src.italicFile,
                    minWeight = src.italicMinWeight,
                    maxWeight = src.italicMaxWeight,
                    missingStyleFlags = Typeface.NORMAL,
                )
                src.italicFile != null && src.isVariableItalic -> ChosenCustomFile(
                    file = src.italicFile,
                    isVariable = true,
                    minWeight = src.italicMinWeight,
                    maxWeight = src.italicMaxWeight,
                    missingStyleFlags = Typeface.NORMAL,
                )
                src.boldFile != null -> ChosenCustomFile(
                    file = src.boldFile,
                    isVariable = src.isVariableUpright && src.boldFile == src.regularFile,
                    minWeight = src.uprightMinWeight,
                    maxWeight = src.uprightMaxWeight,
                    missingStyleFlags = Typeface.ITALIC,
                )
                src.italicFile != null -> ChosenCustomFile(
                    file = src.italicFile,
                    isVariable = false,
                    minWeight = src.italicMinWeight,
                    maxWeight = src.italicMaxWeight,
                    missingStyleFlags = Typeface.BOLD,
                )
                else -> ChosenCustomFile(
                    file = src.regularFile,
                    isVariable = src.isVariableUpright,
                    minWeight = src.uprightMinWeight,
                    maxWeight = src.uprightMaxWeight,
                    missingStyleFlags = if (src.isVariableUpright) Typeface.ITALIC else Typeface.BOLD_ITALIC,
                )
            }
            isBold -> when {
                src.boldFile != null -> ChosenCustomFile(
                    file = src.boldFile,
                    isVariable = src.isVariableUpright && src.boldFile == src.regularFile,
                    minWeight = src.uprightMinWeight,
                    maxWeight = src.uprightMaxWeight,
                    missingStyleFlags = Typeface.NORMAL,
                )
                else -> ChosenCustomFile(
                    file = src.regularFile,
                    isVariable = src.isVariableUpright,
                    minWeight = src.uprightMinWeight,
                    maxWeight = src.uprightMaxWeight,
                    missingStyleFlags = if (src.isVariableUpright) Typeface.NORMAL else Typeface.BOLD,
                )
            }
            isItalic -> when {
                mediumDesired && src.mediumItalicFile != null -> ChosenCustomFile(
                    file = src.mediumItalicFile,
                    isVariable = false,
                    minWeight = src.italicMinWeight,
                    maxWeight = src.italicMaxWeight,
                    missingStyleFlags = Typeface.NORMAL,
                )
                src.italicFile != null -> ChosenCustomFile(
                    file = src.italicFile,
                    isVariable = src.isVariableItalic,
                    minWeight = src.italicMinWeight,
                    maxWeight = src.italicMaxWeight,
                    missingStyleFlags = Typeface.NORMAL,
                )
                mediumDesired && src.mediumFile != null -> ChosenCustomFile(
                    file = src.mediumFile,
                    isVariable = false,
                    minWeight = src.uprightMinWeight,
                    maxWeight = src.uprightMaxWeight,
                    missingStyleFlags = Typeface.ITALIC,
                )
                else -> ChosenCustomFile(
                    file = src.regularFile,
                    isVariable = src.isVariableUpright,
                    minWeight = src.uprightMinWeight,
                    maxWeight = src.uprightMaxWeight,
                    missingStyleFlags = Typeface.ITALIC,
                )
            }
            mediumDesired && src.mediumFile != null -> ChosenCustomFile(
                file = src.mediumFile,
                isVariable = false,
                minWeight = src.uprightMinWeight,
                maxWeight = src.uprightMaxWeight,
                missingStyleFlags = Typeface.NORMAL,
            )
            else -> ChosenCustomFile(
                file = src.regularFile,
                isVariable = src.isVariableUpright,
                minWeight = src.uprightMinWeight,
                maxWeight = src.uprightMaxWeight,
                missingStyleFlags = Typeface.NORMAL,
            )
        }
    }

    private fun applyMissingStyleIfNeeded(base: Typeface?, missingFlags: Int): Typeface? {
        if (base == null || missingFlags == Typeface.NORMAL) return base
        return runCatching { Typeface.create(base, missingFlags) }.getOrNull() ?: base
    }

    private fun buildVariableResourceTypeface(
        context: Context,
        @FontRes resId: Int,
        targetWeight: Int,
    ): Typeface? {
        val variation = "'wght' $targetWeight"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val builtApi29 = runCatching {
                val font = PlatformFont.Builder(context.resources, resId)
                    .setFontVariationSettings(variation)
                    .build()
                Typeface.CustomFallbackBuilder(PlatformFontFamily.Builder(font).build()).build()
            }.getOrNull()
            if (builtApi29 != null) return builtApi29
        }
        return runCatching {
            val tv = TypedValue()
            context.resources.getValue(resId, tv, true)
            val assetPath = tv.string?.toString()?.takeIf { it.isNotBlank() } ?: return@runCatching null
            Typeface.Builder(context.assets, assetPath)
                .setFontVariationSettings(variation)
                .build()
        }.getOrNull()
    }
}

@OptIn(ExperimentalTextApi::class)
private fun addVariableResourceFonts(
    out: MutableList<Font>,
    @FontRes resId: Int,
    style: FontStyle,
    effectiveWeight: EInkFontWeight,
    minWeight: Int,
    maxWeight: Int,
) {
    val baseW = effectiveWeight.cssWeight.coerceIn(minWeight, maxWeight)
    val semiW = 600.coerceIn(minWeight, maxWeight)
    val boldW = 700.coerceIn(minWeight, maxWeight)
    out += Font(
        resId = resId,
        weight = FontWeight.Normal,
        style = style,
        variationSettings = FontVariation.Settings(FontVariation.weight(baseW)),
    )
    out += Font(
        resId = resId,
        weight = FontWeight.Medium,
        style = style,
        variationSettings = FontVariation.Settings(FontVariation.weight(baseW)),
    )
    out += Font(
        resId = resId,
        weight = FontWeight.SemiBold,
        style = style,
        variationSettings = FontVariation.Settings(FontVariation.weight(semiW)),
    )
    out += Font(
        resId = resId,
        weight = FontWeight.Bold,
        style = style,
        variationSettings = FontVariation.Settings(FontVariation.weight(boldW)),
    )
}

private fun fileFontWithWeight(
    file: File,
    weight: FontWeight,
    style: FontStyle,
    variationWeight: Int,
): Font = Font(
    file = file,
    weight = weight,
    style = style,
    variationSettings = FontVariation.Settings(FontVariation.weight(variationWeight)),
)

fun formatSelectionSummary(
    selection: EInkFontSelection,
    userFonts: List<EInkFontFamily> = emptyList(),
    fallbackId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
): String {
    val resolved = EInkFontCatalog.resolveOrFallback(
        fontId = selection.fontId,
        userFonts = userFonts,
        fallbackId = fallbackId,
    )
    val effectiveWeight = resolved.effectiveWeight(selection.weight)
    return if (resolved.supportsMedium && effectiveWeight == EInkFontWeight.MEDIUM) {
        "${resolved.displayName} · ${effectiveWeight.shortLabel}"
    } else {
        resolved.displayName
    }
}
