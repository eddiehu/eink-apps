package com.epod.eink.ui.font

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import androidx.annotation.FontRes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.font.FontFamily
import java.io.File
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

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

object EInkFontWidth {
    const val STEP_PERCENT = 5
    const val DEFAULT_PERCENT = 100
    const val MIN_PERCENT = 25
    const val MAX_PERCENT = 200

    fun normalizePercent(percent: Int): Int {
        val clamped = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)
        val offset = clamped - MIN_PERCENT
        val snapped = ((offset + STEP_PERCENT / 2) / STEP_PERCENT) * STEP_PERCENT + MIN_PERCENT
        return snapped.coerceIn(MIN_PERCENT, MAX_PERCENT)
    }

    fun formatPercent(percent: Int): String = "${percent}%"
}

@Immutable
data class EInkFontWidthRange(
    val minPercent: Int,
    val maxPercent: Int,
    val defaultPercent: Int = EInkFontWidth.DEFAULT_PERCENT,
) {
    fun effectivePercent(preferredPercent: Int?): Int {
        if (preferredPercent == null) return defaultPercent
        return EInkFontWidth.normalizePercent(preferredPercent).coerceIn(minPercent, maxPercent)
    }

    fun stepPercent(currentPercent: Int, deltaSteps: Int): Int {
        val base = effectivePercent(currentPercent)
        val target = (base.toLong() + deltaSteps.toLong() * EInkFontWidth.STEP_PERCENT)
            .coerceIn(minPercent.toLong(), maxPercent.toLong())
            .toInt()
        return EInkFontWidth.normalizePercent(target).coerceIn(minPercent, maxPercent)
    }

    companion object {
        fun fromAxisBounds(
            minAxis: Float,
            maxAxis: Float,
            defaultAxis: Float = EInkFontWidth.DEFAULT_PERCENT.toFloat(),
        ): EInkFontWidthRange? {
            if (!minAxis.isFinite() || !maxAxis.isFinite()) return null
            if (minAxis <= 0f || maxAxis <= minAxis) return null
            val minGridUnits = EInkFontWidth.MIN_PERCENT / EInkFontWidth.STEP_PERCENT
            val maxGridUnits = EInkFontWidth.MAX_PERCENT / EInkFontWidth.STEP_PERCENT
            val minStep = ceil(minAxis.toDouble() / EInkFontWidth.STEP_PERCENT)
                .coerceIn(minGridUnits.toDouble(), maxGridUnits.toDouble())
                .toInt() * EInkFontWidth.STEP_PERCENT
            val maxStep = floor(maxAxis.toDouble() / EInkFontWidth.STEP_PERCENT)
                .coerceIn(minGridUnits.toDouble(), maxGridUnits.toDouble())
                .toInt() * EInkFontWidth.STEP_PERCENT
            if (maxStep <= minStep) return null
            val safeDefault = defaultAxis
                .takeIf { it.isFinite() && it > 0f }
                ?.coerceIn(EInkFontWidth.MIN_PERCENT.toFloat(), EInkFontWidth.MAX_PERCENT.toFloat())
                ?: EInkFontWidth.DEFAULT_PERCENT.toFloat()
            val defStep = EInkFontWidth.normalizePercent(safeDefault.roundToInt())
                .coerceIn(minStep, maxStep)
            return EInkFontWidthRange(
                minPercent = minStep,
                maxPercent = maxStep,
                defaultPercent = defStep,
            )
        }
    }
}

@Immutable
data class EInkFontSelection(
    val fontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
    val weight: EInkFontWeight = EInkFontWeight.REGULAR,
    val widthPercent: Int? = null,
) {
    fun normalized(fallbackFontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID): EInkFontSelection {
        val cleaned = fontId.trim().ifEmpty { fallbackFontId }
        val normalizedWidth = widthPercent?.let(EInkFontWidth::normalizePercent)
        return if (cleaned == fontId && normalizedWidth == widthPercent) {
            this
        } else {
            copy(fontId = cleaned, widthPercent = normalizedWidth)
        }
    }

    companion object {
        const val KEY_UI_FONT_ID = "ui_font_id"
        const val KEY_UI_FONT_WEIGHT = "ui_font_weight"
        const val KEY_UI_FONT_WIDTH = "ui_font_width"

        fun readFromPrefs(
            prefs: SharedPreferences,
            fontIdKey: String = KEY_UI_FONT_ID,
            weightKey: String = KEY_UI_FONT_WEIGHT,
            defaultFontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            widthKey: String? = KEY_UI_FONT_WIDTH,
        ): EInkFontSelection {
            val rawId = prefs.getString(fontIdKey, null)?.trim()?.takeIf { it.isNotEmpty() } ?: defaultFontId
            val rawWeight = EInkFontWeight.fromStorageKey(prefs.getString(weightKey, null))
            val rawWidth = if (widthKey != null && prefs.contains(widthKey)) {
                runCatching { prefs.getInt(widthKey, Int.MIN_VALUE) }
                    .getOrNull()
                    ?.takeIf { it != Int.MIN_VALUE }
                    ?.let(EInkFontWidth::normalizePercent)
            } else {
                null
            }
            return EInkFontSelection(fontId = rawId, weight = rawWeight, widthPercent = rawWidth)
        }

        fun writeToPrefs(
            prefs: SharedPreferences,
            selection: EInkFontSelection,
            fontIdKey: String = KEY_UI_FONT_ID,
            weightKey: String = KEY_UI_FONT_WEIGHT,
            defaultFontId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            widthKey: String? = KEY_UI_FONT_WIDTH,
        ) {
            val normalized = selection.normalized(defaultFontId)
            val editor = prefs.edit()
                .putString(fontIdKey, normalized.fontId)
                .putString(weightKey, normalized.weight.storageKey)
            if (widthKey != null) {
                val width = normalized.widthPercent
                if (width != null) {
                    editor.putInt(widthKey, width)
                } else {
                    editor.remove(widthKey)
                }
            }
            editor.apply()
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
        val widthRange: EInkFontWidthRange? = null,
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
        val uprightWidthRange: EInkFontWidthRange? = null,
        val italicWidthRange: EInkFontWidthRange? = null,
        val isVariableWdthUpright: Boolean = false,
        val isVariableWdthItalic: Boolean = false,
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
    val widthRange: EInkFontWidthRange? = null,
) {
    val supportsWidth: Boolean
        get() = widthRange != null

    fun effectiveWeight(preferredWeight: EInkFontWeight): EInkFontWeight = when (preferredWeight) {
        EInkFontWeight.SEMIBOLD -> when {
            supportsSemiBold -> EInkFontWeight.SEMIBOLD
            supportsMedium -> EInkFontWeight.MEDIUM
            else -> EInkFontWeight.REGULAR
        }
        EInkFontWeight.MEDIUM -> if (supportsMedium) EInkFontWeight.MEDIUM else EInkFontWeight.REGULAR
        EInkFontWeight.REGULAR -> EInkFontWeight.REGULAR
    }

    fun effectiveWidthPercent(preferredWidthPercent: Int?): Int? =
        widthRange?.effectivePercent(preferredWidthPercent)

    fun toComposeFontFamily(
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        context: Context? = null,
        preferredWidthPercent: Int? = null,
    ): FontFamily = buildComposeFontFamily(
        family = this,
        preferredWeight = preferredWeight,
        context = context,
        preferredWidthPercent = preferredWidthPercent,
    )

    fun resolveAndroidTypefaceOrNull(
        context: Context?,
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        styleFlags: Int = Typeface.NORMAL,
        preferredWidthPercent: Int? = null,
    ): Typeface? = resolveAndroidTypefaceOrNullImpl(
        family = this,
        context = context,
        preferredWeight = preferredWeight,
        styleFlags = styleFlags,
        preferredWidthPercent = preferredWidthPercent,
    )
}

fun formatFontSelectionSummary(
    selection: EInkFontSelection,
    userFonts: List<EInkFontFamily> = emptyList(),
    fallbackId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
): String {
    val resolved = EInkFontCatalog.resolveSelectableOrFallback(
        fontId = selection.fontId,
        userFonts = userFonts,
        fallbackId = fallbackId,
    )
    return resolved.displayName
}

@Suppress("UNUSED_PARAMETER")
fun formatUiFontSelectionSummary(
    selection: EInkFontSelection,
    uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    userFonts: List<EInkFontFamily> = emptyList(),
    fallbackId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
): String = formatFontSelectionSummary(
    selection = selection,
    userFonts = userFonts,
    fallbackId = fallbackId,
)
