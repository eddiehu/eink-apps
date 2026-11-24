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
        val fileStamp: Long = 0L,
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
    ): FontFamily = buildComposeFontFamily(
        family = this,
        preferredWeight = preferredWeight,
        context = context,
    )

    fun resolveAndroidTypeface(
        context: Context?,
        preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
        styleFlags: Int = Typeface.NORMAL,
    ): Typeface = resolveAndroidTypefaceOrNull(context, preferredWeight, styleFlags) ?: Typeface.DEFAULT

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
    return if (resolved.supportsMedium && effectiveWeight == EInkFontWeight.MEDIUM) {
        "${resolved.displayName} · ${effectiveWeight.shortLabel}"
    } else {
        resolved.displayName
    }
}
