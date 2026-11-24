package com.epod.eink.ui.font

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.graphics.Typeface
import android.graphics.fonts.Font as PlatformFont
import android.graphics.fonts.FontFamily as PlatformFontFamily
import android.graphics.fonts.FontStyle as PlatformFontStyle
import android.os.Build
import android.util.TypedValue
import androidx.annotation.FontRes
import androidx.annotation.RequiresApi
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
import java.util.concurrent.ConcurrentHashMap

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
        val opticalSize: Float? = null,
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

    fun toComposeFontFamily(
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        context: Context? = null,
    ): FontFamily {
        val effective = effectiveWeight(preferredWeight)
        return when (val src = source) {
            EInkFontSource.SystemSans -> FontFamily.SansSerif

            is EInkFontSource.StaticResources -> {
                val fonts = ArrayList<Font>(8)
                val normalUpright = if (effective == EInkFontWeight.MEDIUM && src.mediumRes != 0) {
                    src.mediumRes
                } else {
                    src.regularRes
                }
                val mediumUpright = if (src.mediumRes != 0) src.mediumRes else normalUpright
                fonts += Font(resId = normalUpright, weight = FontWeight.Normal, style = FontStyle.Normal)
                fonts += Font(resId = mediumUpright, weight = FontWeight.Medium, style = FontStyle.Normal)
                if (src.boldRes != 0) {
                    fonts += Font(resId = src.boldRes, weight = FontWeight.SemiBold, style = FontStyle.Normal)
                    fonts += Font(resId = src.boldRes, weight = FontWeight.Bold, style = FontStyle.Normal)
                }

                val normalItalic = if (effective == EInkFontWeight.MEDIUM && src.mediumItalicRes != 0) {
                    src.mediumItalicRes
                } else {
                    src.italicRes
                }
                val mediumItalic = if (src.mediumItalicRes != 0) src.mediumItalicRes else normalItalic
                if (normalItalic != 0) {
                    fonts += Font(resId = normalItalic, weight = FontWeight.Normal, style = FontStyle.Italic)
                }
                if (mediumItalic != 0) {
                    fonts += Font(resId = mediumItalic, weight = FontWeight.Medium, style = FontStyle.Italic)
                }
                if (src.boldItalicRes != 0) {
                    fonts += Font(resId = src.boldItalicRes, weight = FontWeight.SemiBold, style = FontStyle.Italic)
                    fonts += Font(resId = src.boldItalicRes, weight = FontWeight.Bold, style = FontStyle.Italic)
                }
                FontFamily(fonts)
            }

            is EInkFontSource.VariableResources -> {
                if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val appCtx = context.applicationContext ?: context
                    val opszBits = src.opticalSize?.takeIf { it.isFinite() && it > 0f }?.toRawBits() ?: 0
                    val key = VariableComposeFontCacheKey(
                        fontId = id,
                        effectiveWeight = effective,
                        signature = "res:${src.uprightVfRes}:${src.italicVfRes}:${src.minWeight}:${src.maxWeight}:$opszBits",
                        fileStamp = 0L,
                    )
                    variableComposeFontCache[key]?.let { return it }
                    val built = buildVariableResourceComposeFontFamily(appCtx.resources, src, effective)
                    if (built != null) {
                        return variableComposeFontCache.putIfAbsent(key, built) ?: built
                    }
                }
                val fonts = ArrayList<Font>(8)
                addVariableResourceFonts(
                    out = fonts,
                    resId = src.uprightVfRes,
                    style = FontStyle.Normal,
                    effectiveWeight = effective,
                    minWeight = src.minWeight,
                    maxWeight = src.maxWeight,
                    opticalSize = src.opticalSize,
                )
                if (src.italicVfRes != 0) {
                    addVariableResourceFonts(
                        out = fonts,
                        resId = src.italicVfRes,
                        style = FontStyle.Italic,
                        effectiveWeight = effective,
                        minWeight = src.minWeight,
                        maxWeight = src.maxWeight,
                        opticalSize = src.opticalSize,
                    )
                }
                FontFamily(fonts)
            }

            is EInkFontSource.CustomFiles -> {
                if (context != null &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    (src.isVariableUpright || src.isVariableItalic)
                ) {
                    val stamp = computeCustomFilesStamp(src)
                    val sig = buildString {
                        append("file:")
                        append(src.regularFile.path).append('|')
                        append(src.mediumFile?.path.orEmpty()).append('|')
                        append(src.boldFile?.path.orEmpty()).append('|')
                        append(src.italicFile?.path.orEmpty()).append('|')
                        append(src.mediumItalicFile?.path.orEmpty()).append('|')
                        append(src.boldItalicFile?.path.orEmpty()).append('|')
                        append(src.isVariableUpright).append('|')
                        append(src.isVariableItalic).append('|')
                        append(src.uprightMinWeight).append(':').append(src.uprightMaxWeight).append('|')
                        append(src.italicMinWeight).append(':').append(src.italicMaxWeight)
                    }
                    val key = VariableComposeFontCacheKey(
                        fontId = id,
                        effectiveWeight = effective,
                        signature = sig,
                        fileStamp = stamp,
                    )
                    variableComposeFontCache[key]?.let { return it }
                    val built = buildCustomVariableComposeFontFamily(src, effective)
                    if (built != null) {
                        return variableComposeFontCache.putIfAbsent(key, built) ?: built
                    }
                }
                val fonts = ArrayList<Font>(10)
                if (src.isVariableUpright) {
                    if (effective == EInkFontWeight.REGULAR) {
                        val lightW = 300.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
                        val normalW = 400.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
                        val mediumW = 500.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
                        fonts += fileFontWithWeight(src.regularFile, FontWeight.Light, FontStyle.Normal, lightW)
                        fonts += fileFontWithWeight(src.regularFile, FontWeight.Normal, FontStyle.Normal, normalW)
                        if (src.mediumFile != null && src.mediumFile != src.regularFile) {
                            fonts += Font(file = src.mediumFile, weight = FontWeight.Medium, style = FontStyle.Normal)
                        } else {
                            fonts += fileFontWithWeight(src.regularFile, FontWeight.Medium, FontStyle.Normal, mediumW)
                        }
                    } else if (src.mediumFile != null && src.mediumFile != src.regularFile) {
                        fonts += Font(file = src.mediumFile, weight = FontWeight.Normal, style = FontStyle.Normal)
                        fonts += Font(file = src.mediumFile, weight = FontWeight.Medium, style = FontStyle.Normal)
                    } else {
                        val baseW = effective.cssWeight.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
                        fonts += fileFontWithWeight(src.regularFile, FontWeight.Normal, FontStyle.Normal, baseW)
                        fonts += fileFontWithWeight(src.regularFile, FontWeight.Medium, FontStyle.Normal, baseW)
                    }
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
                    val normalUprightFile = if (effective == EInkFontWeight.MEDIUM && src.mediumFile != null) {
                        src.mediumFile
                    } else {
                        src.regularFile
                    }
                    val mediumUprightFile = src.mediumFile ?: normalUprightFile
                    fonts += Font(file = normalUprightFile, weight = FontWeight.Normal, style = FontStyle.Normal)
                    fonts += Font(file = mediumUprightFile, weight = FontWeight.Medium, style = FontStyle.Normal)
                    if (src.boldFile != null) {
                        fonts += Font(file = src.boldFile, weight = FontWeight.SemiBold, style = FontStyle.Normal)
                        fonts += Font(file = src.boldFile, weight = FontWeight.Bold, style = FontStyle.Normal)
                    }
                }

                if (src.italicFile != null && src.isVariableItalic) {
                    if (effective == EInkFontWeight.REGULAR) {
                        val lightW = 300.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                        val normalW = 400.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                        val mediumW = 500.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                        fonts += fileFontWithWeight(src.italicFile, FontWeight.Light, FontStyle.Italic, lightW)
                        fonts += fileFontWithWeight(src.italicFile, FontWeight.Normal, FontStyle.Italic, normalW)
                        if (src.mediumItalicFile != null && src.mediumItalicFile != src.italicFile) {
                            fonts += Font(file = src.mediumItalicFile, weight = FontWeight.Medium, style = FontStyle.Italic)
                        } else {
                            fonts += fileFontWithWeight(src.italicFile, FontWeight.Medium, FontStyle.Italic, mediumW)
                        }
                    } else if (src.mediumItalicFile != null && src.mediumItalicFile != src.italicFile) {
                        fonts += Font(file = src.mediumItalicFile, weight = FontWeight.Normal, style = FontStyle.Italic)
                        fonts += Font(file = src.mediumItalicFile, weight = FontWeight.Medium, style = FontStyle.Italic)
                    } else {
                        val baseW = effective.cssWeight.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                        fonts += fileFontWithWeight(src.italicFile, FontWeight.Normal, FontStyle.Italic, baseW)
                        fonts += fileFontWithWeight(src.italicFile, FontWeight.Medium, FontStyle.Italic, baseW)
                    }
                    if (src.boldItalicFile != null && src.boldItalicFile != src.italicFile) {
                        fonts += Font(file = src.boldItalicFile, weight = FontWeight.SemiBold, style = FontStyle.Italic)
                        fonts += Font(file = src.boldItalicFile, weight = FontWeight.Bold, style = FontStyle.Italic)
                    } else {
                        val semiW = 600.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                        val boldW = 700.coerceIn(src.italicMinWeight, src.italicMaxWeight)
                        fonts += fileFontWithWeight(src.italicFile, FontWeight.SemiBold, FontStyle.Italic, semiW)
                        fonts += fileFontWithWeight(src.italicFile, FontWeight.Bold, FontStyle.Italic, boldW)
                    }
                } else {
                    val normalItalicFile = if (effective == EInkFontWeight.MEDIUM && src.mediumItalicFile != null) {
                        src.mediumItalicFile
                    } else {
                        src.italicFile
                    }
                    if (normalItalicFile != null) {
                        val mediumItalicFile = src.mediumItalicFile ?: normalItalicFile
                        fonts += Font(file = normalItalicFile, weight = FontWeight.Normal, style = FontStyle.Italic)
                        fonts += Font(file = mediumItalicFile, weight = FontWeight.Medium, style = FontStyle.Italic)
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
                    val built = buildVariableResourceTypeface(appCtx, resId, targetWght, src.opticalSize)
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
                                .setFontVariationSettings(buildFontVariationSettingsString(targetWght))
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
        opticalSize: Float? = null,
    ): Typeface? {
        val variation = buildFontVariationSettingsString(targetWeight, opticalSize)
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

private data class VariableComposeFontCacheKey(
    val fontId: String,
    val effectiveWeight: EInkFontWeight,
    val signature: String,
    val fileStamp: Long,
)

private val variableComposeFontCache = ConcurrentHashMap<VariableComposeFontCacheKey, FontFamily>()

internal fun buildFontVariationSettingsString(
    weight: Int,
    opticalSize: Float? = null,
): String {
    val opsz = opticalSize?.takeIf { it.isFinite() && it > 0f } ?: return "'wght' $weight"
    val opszStr = if (opsz == opsz.toInt().toFloat()) {
        opsz.toInt().toString()
    } else {
        String.format(Locale.US, "%.2f", opsz).trimEnd('0').trimEnd('.')
    }
    return "'wght' $weight, 'opsz' $opszStr"
}

private fun computeCustomFilesStamp(src: EInkFontSource.CustomFiles): Long {
    var acc = 17L
    for (file in listOfNotNull(
        src.regularFile,
        src.mediumFile,
        src.boldFile,
        src.italicFile,
        src.mediumItalicFile,
        src.boldItalicFile,
    )) {
        acc = acc * 31L + file.lastModified()
        acc = acc * 31L + file.length()
    }
    return acc
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildVariableResourceComposeFontFamily(
    resources: Resources,
    src: EInkFontSource.VariableResources,
    effectiveWeight: EInkFontWeight,
): FontFamily? = runCatching {
    val platformFonts = ArrayList<PlatformFont>(8)
    addPlatformVariableResSlots(
        out = platformFonts,
        resources = resources,
        resId = src.uprightVfRes,
        slant = PlatformFontStyle.FONT_SLANT_UPRIGHT,
        effectiveWeight = effectiveWeight,
        minWeight = src.minWeight,
        maxWeight = src.maxWeight,
        opticalSize = src.opticalSize,
    )
    if (src.italicVfRes != 0) {
        addPlatformVariableResSlots(
            out = platformFonts,
            resources = resources,
            resId = src.italicVfRes,
            slant = PlatformFontStyle.FONT_SLANT_ITALIC,
            effectiveWeight = effectiveWeight,
            minWeight = src.minWeight,
            maxWeight = src.maxWeight,
            opticalSize = src.opticalSize,
        )
    }
    buildPlatformComposeFontFamily(platformFonts)
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
private fun addPlatformVariableResSlots(
    out: MutableList<PlatformFont>,
    resources: Resources,
    @FontRes resId: Int,
    slant: Int,
    effectiveWeight: EInkFontWeight,
    minWeight: Int,
    maxWeight: Int,
    opticalSize: Float?,
) {
    val semiW = 600.coerceIn(minWeight, maxWeight)
    val boldW = 700.coerceIn(minWeight, maxWeight)
    val slots = if (effectiveWeight == EInkFontWeight.REGULAR) {
        arrayOf(
            300 to 300.coerceIn(minWeight, maxWeight),
            400 to 400.coerceIn(minWeight, maxWeight),
            500 to 500.coerceIn(minWeight, maxWeight),
            600 to semiW,
            700 to boldW,
        )
    } else {
        val baseW = effectiveWeight.cssWeight.coerceIn(minWeight, maxWeight)
        arrayOf(
            400 to baseW,
            500 to baseW,
            600 to semiW,
            700 to boldW,
        )
    }
    for ((slotWeight, varWeight) in slots) {
        out += PlatformFont.Builder(resources, resId)
            .setWeight(slotWeight)
            .setSlant(slant)
            .setFontVariationSettings(buildFontVariationSettingsString(varWeight, opticalSize))
            .build()
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildCustomVariableComposeFontFamily(
    src: EInkFontSource.CustomFiles,
    effectiveWeight: EInkFontWeight,
): FontFamily? = runCatching {
    val platformFonts = ArrayList<PlatformFont>(10)
    if (!src.regularFile.isFile && src.mediumFile?.isFile != true) return@runCatching null

    if (src.isVariableUpright && src.regularFile.isFile) {
        if (effectiveWeight == EInkFontWeight.REGULAR) {
            val lightW = 300.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
            val normalW = 400.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
            val mediumW = 500.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
            platformFonts += buildCustomPlatformFont(src.regularFile, 300, PlatformFontStyle.FONT_SLANT_UPRIGHT, lightW)
            platformFonts += buildCustomPlatformFont(src.regularFile, 400, PlatformFontStyle.FONT_SLANT_UPRIGHT, normalW)
            if (src.mediumFile != null && src.mediumFile != src.regularFile && src.mediumFile.isFile) {
                platformFonts += buildCustomPlatformFont(src.mediumFile, 500, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
            } else {
                platformFonts += buildCustomPlatformFont(src.regularFile, 500, PlatformFontStyle.FONT_SLANT_UPRIGHT, mediumW)
            }
        } else if (src.mediumFile != null && src.mediumFile != src.regularFile && src.mediumFile.isFile) {
            platformFonts += buildCustomPlatformFont(src.mediumFile, 400, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
            platformFonts += buildCustomPlatformFont(src.mediumFile, 500, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
        } else {
            val baseW = effectiveWeight.cssWeight.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
            platformFonts += buildCustomPlatformFont(src.regularFile, 400, PlatformFontStyle.FONT_SLANT_UPRIGHT, baseW)
            platformFonts += buildCustomPlatformFont(src.regularFile, 500, PlatformFontStyle.FONT_SLANT_UPRIGHT, baseW)
        }
        if (src.boldFile != null && src.boldFile != src.regularFile && src.boldFile.isFile) {
            platformFonts += buildCustomPlatformFont(src.boldFile, 600, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
            platformFonts += buildCustomPlatformFont(src.boldFile, 700, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
        } else {
            val semiW = 600.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
            val boldW = 700.coerceIn(src.uprightMinWeight, src.uprightMaxWeight)
            platformFonts += buildCustomPlatformFont(src.regularFile, 600, PlatformFontStyle.FONT_SLANT_UPRIGHT, semiW)
            platformFonts += buildCustomPlatformFont(src.regularFile, 700, PlatformFontStyle.FONT_SLANT_UPRIGHT, boldW)
        }
    } else {
        val normalUprightFile = if (effectiveWeight == EInkFontWeight.MEDIUM && src.mediumFile?.isFile == true) {
            src.mediumFile
        } else if (src.regularFile.isFile) {
            src.regularFile
        } else {
            src.mediumFile!!
        }
        val mediumUprightFile = src.mediumFile?.takeIf { it.isFile } ?: normalUprightFile
        platformFonts += buildCustomPlatformFont(normalUprightFile, 400, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
        platformFonts += buildCustomPlatformFont(mediumUprightFile, 500, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
        val boldTarget = src.boldFile?.takeIf { it.isFile } ?: mediumUprightFile
        platformFonts += buildCustomPlatformFont(boldTarget, 600, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
        platformFonts += buildCustomPlatformFont(boldTarget, 700, PlatformFontStyle.FONT_SLANT_UPRIGHT, null)
    }

    if (src.isVariableItalic && src.italicFile != null && src.italicFile.isFile) {
        if (effectiveWeight == EInkFontWeight.REGULAR) {
            val lightW = 300.coerceIn(src.italicMinWeight, src.italicMaxWeight)
            val normalW = 400.coerceIn(src.italicMinWeight, src.italicMaxWeight)
            val mediumW = 500.coerceIn(src.italicMinWeight, src.italicMaxWeight)
            platformFonts += buildCustomPlatformFont(src.italicFile, 300, PlatformFontStyle.FONT_SLANT_ITALIC, lightW)
            platformFonts += buildCustomPlatformFont(src.italicFile, 400, PlatformFontStyle.FONT_SLANT_ITALIC, normalW)
            if (src.mediumItalicFile != null && src.mediumItalicFile != src.italicFile && src.mediumItalicFile.isFile) {
                platformFonts += buildCustomPlatformFont(src.mediumItalicFile, 500, PlatformFontStyle.FONT_SLANT_ITALIC, null)
            } else {
                platformFonts += buildCustomPlatformFont(src.italicFile, 500, PlatformFontStyle.FONT_SLANT_ITALIC, mediumW)
            }
        } else if (src.mediumItalicFile != null && src.mediumItalicFile != src.italicFile && src.mediumItalicFile.isFile) {
            platformFonts += buildCustomPlatformFont(src.mediumItalicFile, 400, PlatformFontStyle.FONT_SLANT_ITALIC, null)
            platformFonts += buildCustomPlatformFont(src.mediumItalicFile, 500, PlatformFontStyle.FONT_SLANT_ITALIC, null)
        } else {
            val baseW = effectiveWeight.cssWeight.coerceIn(src.italicMinWeight, src.italicMaxWeight)
            platformFonts += buildCustomPlatformFont(src.italicFile, 400, PlatformFontStyle.FONT_SLANT_ITALIC, baseW)
            platformFonts += buildCustomPlatformFont(src.italicFile, 500, PlatformFontStyle.FONT_SLANT_ITALIC, baseW)
        }
        if (src.boldItalicFile != null && src.boldItalicFile != src.italicFile && src.boldItalicFile.isFile) {
            platformFonts += buildCustomPlatformFont(src.boldItalicFile, 600, PlatformFontStyle.FONT_SLANT_ITALIC, null)
            platformFonts += buildCustomPlatformFont(src.boldItalicFile, 700, PlatformFontStyle.FONT_SLANT_ITALIC, null)
        } else {
            val semiW = 600.coerceIn(src.italicMinWeight, src.italicMaxWeight)
            val boldW = 700.coerceIn(src.italicMinWeight, src.italicMaxWeight)
            platformFonts += buildCustomPlatformFont(src.italicFile, 600, PlatformFontStyle.FONT_SLANT_ITALIC, semiW)
            platformFonts += buildCustomPlatformFont(src.italicFile, 700, PlatformFontStyle.FONT_SLANT_ITALIC, boldW)
        }
    } else {
        val normalItalicFile = if (effectiveWeight == EInkFontWeight.MEDIUM && src.mediumItalicFile?.isFile == true) {
            src.mediumItalicFile
        } else {
            src.italicFile
        }
        if (normalItalicFile != null && normalItalicFile.isFile) {
            val mediumItalicFile = src.mediumItalicFile?.takeIf { it.isFile } ?: normalItalicFile
            platformFonts += buildCustomPlatformFont(normalItalicFile, 400, PlatformFontStyle.FONT_SLANT_ITALIC, null)
            platformFonts += buildCustomPlatformFont(mediumItalicFile, 500, PlatformFontStyle.FONT_SLANT_ITALIC, null)
            val boldItalicTarget = src.boldItalicFile?.takeIf { it.isFile } ?: mediumItalicFile
            platformFonts += buildCustomPlatformFont(boldItalicTarget, 600, PlatformFontStyle.FONT_SLANT_ITALIC, null)
            platformFonts += buildCustomPlatformFont(boldItalicTarget, 700, PlatformFontStyle.FONT_SLANT_ITALIC, null)
        }
    }

    buildPlatformComposeFontFamily(platformFonts)
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildCustomPlatformFont(
    file: File,
    slotWeight: Int,
    slant: Int,
    variationWeight: Int?,
): PlatformFont {
    val builder = PlatformFont.Builder(file)
        .setWeight(slotWeight)
        .setSlant(slant)
    if (variationWeight != null) {
        builder.setFontVariationSettings(buildFontVariationSettingsString(variationWeight))
    }
    return builder.build()
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildPlatformComposeFontFamily(platformFonts: List<PlatformFont>): FontFamily? {
    if (platformFonts.isEmpty()) return null
    val familyBuilder = PlatformFontFamily.Builder(platformFonts[0])
    for (i in 1 until platformFonts.size) {
        familyBuilder.addFont(platformFonts[i])
    }
    val typeface = Typeface.CustomFallbackBuilder(familyBuilder.build()).build()
    return FontFamily(typeface)
}

@OptIn(ExperimentalTextApi::class)
private fun buildVariableComposeSettings(
    weight: Int,
    opticalSize: Float? = null,
): FontVariation.Settings {
    val opsz = opticalSize?.takeIf { it.isFinite() && it > 0f }
    return if (opsz != null) {
        FontVariation.Settings(
            FontVariation.weight(weight),
            FontVariation.Setting("opsz", opsz),
        )
    } else {
        FontVariation.Settings(FontVariation.weight(weight))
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
    opticalSize: Float? = null,
) {
    val semiW = 600.coerceIn(minWeight, maxWeight)
    val boldW = 700.coerceIn(minWeight, maxWeight)
    if (effectiveWeight == EInkFontWeight.REGULAR) {
        val lightW = 300.coerceIn(minWeight, maxWeight)
        val normalW = 400.coerceIn(minWeight, maxWeight)
        val mediumW = 500.coerceIn(minWeight, maxWeight)
        out += Font(
            resId = resId,
            weight = FontWeight.Light,
            style = style,
            variationSettings = buildVariableComposeSettings(lightW, opticalSize),
        )
        out += Font(
            resId = resId,
            weight = FontWeight.Normal,
            style = style,
            variationSettings = buildVariableComposeSettings(normalW, opticalSize),
        )
        out += Font(
            resId = resId,
            weight = FontWeight.Medium,
            style = style,
            variationSettings = buildVariableComposeSettings(mediumW, opticalSize),
        )
    } else {
        val baseW = effectiveWeight.cssWeight.coerceIn(minWeight, maxWeight)
        out += Font(
            resId = resId,
            weight = FontWeight.Normal,
            style = style,
            variationSettings = buildVariableComposeSettings(baseW, opticalSize),
        )
        out += Font(
            resId = resId,
            weight = FontWeight.Medium,
            style = style,
            variationSettings = buildVariableComposeSettings(baseW, opticalSize),
        )
    }
    out += Font(
        resId = resId,
        weight = FontWeight.SemiBold,
        style = style,
        variationSettings = buildVariableComposeSettings(semiW, opticalSize),
    )
    out += Font(
        resId = resId,
        weight = FontWeight.Bold,
        style = style,
        variationSettings = buildVariableComposeSettings(boldW, opticalSize),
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
