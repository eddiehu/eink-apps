package com.epod.eink.ui.font

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import androidx.annotation.FontRes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.font.FontFamily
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
    MEDIUM(cssWeight = 500, shortLabel = "Med", displayName = "Medium", storageKey = "medium"),
    SEMIBOLD(cssWeight = 600, shortLabel = "Semi", displayName = "SemiBold", storageKey = "semibold");

    companion object {
        fun fromStorageKey(value: String?): EInkFontWeight =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "semibold", "semi", "600" -> SEMIBOLD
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

object EInkUiFontScale {
    const val KEY_UI_FONT_SCALE_PERCENT = "ui_font_scale_percent"
    const val MIN_PERCENT = 85
    const val MAX_PERCENT = 140
    const val DEFAULT_PERCENT = 100
    const val STEP_PERCENT = 5

    fun normalizePercent(percent: Int): Int {
        val clamped = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)
        val offset = clamped - MIN_PERCENT
        val snapped = ((offset + STEP_PERCENT / 2) / STEP_PERCENT) * STEP_PERCENT + MIN_PERCENT
        return snapped.coerceIn(MIN_PERCENT, MAX_PERCENT)
    }

    fun stepPercent(currentPercent: Int, deltaSteps: Int): Int {
        val normalized = normalizePercent(currentPercent)
        val target = (normalized.toLong() + deltaSteps.toLong() * STEP_PERCENT)
            .coerceIn(MIN_PERCENT.toLong(), MAX_PERCENT.toLong())
            .toInt()
        return normalizePercent(target)
    }

    fun percentToScale(percent: Int): Float = normalizePercent(percent) / 100f

    fun formatPercent(percent: Int): String = "${normalizePercent(percent)}%"

    fun readFromPrefs(
        prefs: SharedPreferences,
        key: String = KEY_UI_FONT_SCALE_PERCENT,
    ): Int {
        if (!prefs.contains(key)) return DEFAULT_PERCENT
        val raw = runCatching { prefs.getInt(key, DEFAULT_PERCENT) }.getOrElse { return DEFAULT_PERCENT }
        return normalizePercent(raw)
    }

    fun writeToPrefs(
        prefs: SharedPreferences,
        percent: Int,
        key: String = KEY_UI_FONT_SCALE_PERCENT,
    ) {
        prefs.edit().putInt(key, normalizePercent(percent)).apply()
    }
}

fun readUiFontScalePercentFromPrefs(prefs: SharedPreferences): Int =
    EInkUiFontScale.readFromPrefs(prefs)

fun writeUiFontScalePercentToPrefs(prefs: SharedPreferences, percent: Int) {
    EInkUiFontScale.writeToPrefs(prefs, percent)
}

@Immutable
sealed interface EInkFontSource {
    data class System(
        val category: EInkFontCategory,
    ) : EInkFontSource

    data class StaticResources(
        @FontRes val regularRes: Int,
        @FontRes val italicRes: Int = 0,
        @FontRes val mediumRes: Int = 0,
        @FontRes val mediumItalicRes: Int = 0,
        @FontRes val boldRes: Int = 0,
        @FontRes val boldItalicRes: Int = 0,
        @FontRes val semiBoldRes: Int = 0,
        @FontRes val semiBoldItalicRes: Int = 0,
    ) : EInkFontSource

    data class VariableResources(
        @FontRes val uprightVfRes: Int,
        @FontRes val italicVfRes: Int = 0,
        val minWeight: Int = 400,
        val maxWeight: Int = 700,
        val supportsMedium: Boolean = true,
        val opticalSize: Float? = null,
        val italicSlant: Float? = null,
        val supportsSemiBold: Boolean = false,
        val width: Float? = null,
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
        val fileStamp: Long = 0L,
        val semiBoldFile: File? = null,
        val semiBoldItalicFile: File? = null,
        val supportsSemiBold: Boolean = false,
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
    val supportsSemiBold: Boolean = false,
) {
    fun effectiveWeight(preferredWeight: EInkFontWeight): EInkFontWeight = when (preferredWeight) {
        EInkFontWeight.SEMIBOLD -> when {
            supportsSemiBold -> EInkFontWeight.SEMIBOLD
            supportsMedium -> EInkFontWeight.MEDIUM
            else -> EInkFontWeight.REGULAR
        }
        EInkFontWeight.MEDIUM -> if (supportsMedium) EInkFontWeight.MEDIUM else EInkFontWeight.REGULAR
        EInkFontWeight.REGULAR -> EInkFontWeight.REGULAR
    }

    fun toComposeFontFamily(
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        context: Context? = null,
    ): FontFamily = buildComposeFontFamily(
        family = this,
        preferredWeight = preferredWeight,
        context = context,
    )

    fun resolveAndroidTypefaceOrNull(
        context: Context?,
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        styleFlags: Int = Typeface.NORMAL,
    ): Typeface? = resolveAndroidTypefaceOrNullImpl(
        family = this,
        context = context,
        preferredWeight = preferredWeight,
        styleFlags = styleFlags,
    )
}

fun formatFontSelectionSummary(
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
    return if (effectiveWeight != EInkFontWeight.REGULAR) {
        "${resolved.displayName} · ${effectiveWeight.shortLabel}"
    } else {
        resolved.displayName
    }
}

fun formatUiFontSelectionSummary(
    selection: EInkFontSelection,
    uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    userFonts: List<EInkFontFamily> = emptyList(),
    fallbackId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
): String {
    val base = formatFontSelectionSummary(
        selection = selection.copy(weight = EInkFontWeight.REGULAR),
        userFonts = userFonts,
        fallbackId = fallbackId,
    )
    val normalizedScale = EInkUiFontScale.normalizePercent(uiFontScalePercent)
    return if (normalizedScale == EInkUiFontScale.DEFAULT_PERCENT) {
        base
    } else {
        "$base \u00B7 ${EInkUiFontScale.formatPercent(normalizedScale)}"
    }
}
