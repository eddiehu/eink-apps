package com.epod.reader.engine.model

import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontWeight
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

enum class DisplayConfigBucket(
    val storageKey: String,
) {
    COMPACT_PORTRAIT(storageKey = "compact_portrait"),
    COMPACT_LANDSCAPE(storageKey = "compact_landscape"),
    EXPANDED_PORTRAIT(storageKey = "expanded_portrait"),
    EXPANDED_LANDSCAPE(storageKey = "expanded_landscape");

    val supportsDualPane: Boolean
        get() = this == EXPANDED_LANDSCAPE

    companion object {
        const val EXPANDED_MIN_SMALLEST_WIDTH_DP = 600f

        fun fromDp(widthDp: Float, heightDp: Float): DisplayConfigBucket {
            val safeWidth = widthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
            val safeHeight = heightDp.takeIf { it.isFinite() && it > 0f } ?: 533f
            val smallestWidthDp = minOf(safeWidth, safeHeight)
            val isLandscape = safeWidth >= safeHeight
            return when {
                smallestWidthDp >= EXPANDED_MIN_SMALLEST_WIDTH_DP && isLandscape -> EXPANDED_LANDSCAPE
                smallestWidthDp >= EXPANDED_MIN_SMALLEST_WIDTH_DP -> EXPANDED_PORTRAIT
                isLandscape -> COMPACT_LANDSCAPE
                else -> COMPACT_PORTRAIT
            }
        }
    }
}

data class DisplayCutoutInsets(
    val leftPx: Int = 0,
    val topPx: Int = 0,
    val rightPx: Int = 0,
    val bottomPx: Int = 0,
) {
    companion object {
        val ZERO = DisplayCutoutInsets()
    }
}

enum class ReaderFontFamily(
    val displayName: String,
    val defaultFontId: String,
) {
    SERIF(displayName = "Serif", defaultFontId = EInkFontCatalog.DEFAULT_READING_FONT_ID),
    SANS(displayName = "Sans", defaultFontId = EInkFontCatalog.DEFAULT_READING_SANS_ID),
    MONO(displayName = "Mono", defaultFontId = EInkFontCatalog.DEFAULT_READING_MONO_ID);

    companion object {
        fun fromStorageKey(value: String?): ReaderFontFamily =
            entries.firstOrNull { it.name == value } ?: SERIF

        fun fromCategory(category: EInkFontCategory): ReaderFontFamily = when (category) {
            EInkFontCategory.SERIF -> SERIF
            EInkFontCategory.SANS -> SANS
            EInkFontCategory.MONO -> MONO
        }
    }
}

enum class MarginPreset(
    val shortLabel: String,
    val horizontalDp: Int,
    val verticalDp: Int,
) {
    SMALL(shortLabel = "S", horizontalDp = 14, verticalDp = 10),
    MEDIUM(shortLabel = "M", horizontalDp = 24, verticalDp = 14),
    LARGE(shortLabel = "L", horizontalDp = 36, verticalDp = 18);

    companion object {
        fun fromStorageKey(value: String?): MarginPreset =
            entries.firstOrNull { it.name == value } ?: SMALL
    }
}

enum class ReaderFooterMetricMode {
    PAGES_LEFT_IN_BOOK,
    TIME_LEFT_IN_BOOK,
    PAGES_LEFT_IN_CHAPTER,
    TIME_LEFT_IN_CHAPTER;

    fun normalized(isBook: Boolean, isPaginated: Boolean = true): ReaderFooterMetricMode = when {
        !isBook -> when (this) {
            PAGES_LEFT_IN_CHAPTER -> PAGES_LEFT_IN_BOOK
            TIME_LEFT_IN_CHAPTER -> TIME_LEFT_IN_BOOK
            PAGES_LEFT_IN_BOOK, TIME_LEFT_IN_BOOK -> this
        }
        !isPaginated -> when (this) {
            PAGES_LEFT_IN_BOOK, TIME_LEFT_IN_BOOK -> TIME_LEFT_IN_BOOK
            PAGES_LEFT_IN_CHAPTER, TIME_LEFT_IN_CHAPTER -> TIME_LEFT_IN_CHAPTER
        }
        else -> this
    }

    fun next(isBook: Boolean, isPaginated: Boolean = true): ReaderFooterMetricMode = when {
        !isBook -> when (this) {
            PAGES_LEFT_IN_BOOK, PAGES_LEFT_IN_CHAPTER -> TIME_LEFT_IN_BOOK
            TIME_LEFT_IN_BOOK, TIME_LEFT_IN_CHAPTER -> PAGES_LEFT_IN_BOOK
        }
        !isPaginated -> when (this) {
            PAGES_LEFT_IN_BOOK, TIME_LEFT_IN_BOOK -> TIME_LEFT_IN_CHAPTER
            PAGES_LEFT_IN_CHAPTER, TIME_LEFT_IN_CHAPTER -> TIME_LEFT_IN_BOOK
        }
        else -> when (this) {
            PAGES_LEFT_IN_BOOK -> TIME_LEFT_IN_BOOK
            TIME_LEFT_IN_BOOK -> PAGES_LEFT_IN_CHAPTER
            PAGES_LEFT_IN_CHAPTER -> TIME_LEFT_IN_CHAPTER
            TIME_LEFT_IN_CHAPTER -> PAGES_LEFT_IN_BOOK
        }
    }

    companion object {
        fun fromStorageKey(value: String?): ReaderFooterMetricMode =
            entries.firstOrNull { it.name == value } ?: PAGES_LEFT_IN_BOOK
    }
}

@Serializable
data class PublisherStyleOptions(
    val textSizing: Boolean = true,
    val textTransform: Boolean = true,
    val textDecorations: Boolean = true,
    val alignment: Boolean = true,
    val paragraphSpacing: Boolean = false,
    val blockIndents: Boolean = true,
    val firstLineIndent: Boolean = true,
    val imageSizing: Boolean = true,
) {
    val enabledCount: Int
        get() = listOf(
            textSizing,
            textTransform,
            textDecorations,
            alignment,
            paragraphSpacing,
            blockIndents,
            firstLineIndent,
            imageSizing,
        ).count { it }

    val allEnabled: Boolean
        get() = textSizing &&
            textTransform &&
            textDecorations &&
            alignment &&
            paragraphSpacing &&
            blockIndents &&
            firstLineIndent &&
            imageSizing

    val allDisabled: Boolean
        get() = !textSizing &&
            !textTransform &&
            !textDecorations &&
            !alignment &&
            !paragraphSpacing &&
            !blockIndents &&
            !firstLineIndent &&
            !imageSizing

    fun summaryLabel(): String = when {
        allEnabled -> "All"
        allDisabled -> "Off"
        else -> "$enabledCount/8"
    }

    companion object {
        val DEFAULT = PublisherStyleOptions()
        val ALL_ON = PublisherStyleOptions(
            textSizing = true,
            textTransform = true,
            textDecorations = true,
            alignment = true,
            paragraphSpacing = true,
            blockIndents = true,
            firstLineIndent = true,
            imageSizing = true,
        )
        val ALL_OFF = PublisherStyleOptions(
            textSizing = false,
            textTransform = false,
            textDecorations = false,
            alignment = false,
            paragraphSpacing = false,
            blockIndents = false,
            firstLineIndent = false,
            imageSizing = false,
        )
    }
}

data class ReaderFormatting(
    val fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    val fontSizeSp: Int = DEFAULT_FONT_SIZE_SP,
    val lineHeightMultiplier: Float = DEFAULT_LINE_HEIGHT,
    val horizontalMarginDp: Int = DEFAULT_HORIZONTAL_MARGIN_DP,
    val verticalMarginDp: Int = DEFAULT_VERTICAL_MARGIN_DP,
    val justified: Boolean = DEFAULT_JUSTIFIED,
    val dualPane: Boolean = false,
    val fontId: String = fontFamily.defaultFontId,
    val fontWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    val fontWidthPercent: Int? = null,
    val customFontGeneration: Long = 0L,
    val publisherStyles: PublisherStyleOptions = PublisherStyleOptions.DEFAULT,
) {
    companion object {
        const val MIN_FONT_SIZE_SP = 14
        const val MAX_FONT_SIZE_SP = 26
        const val DEFAULT_FONT_SIZE_SP = 16

        const val MIN_LINE_HEIGHT = 0.7f
        const val MAX_LINE_HEIGHT = 2.0f
        const val LINE_HEIGHT_STEP = 0.1f
        const val DEFAULT_LINE_HEIGHT = 1.2f

        const val MIN_HORIZONTAL_MARGIN_DP = 8
        const val MAX_HORIZONTAL_MARGIN_DP = 140
        const val DEFAULT_HORIZONTAL_MARGIN_DP = 14

        const val MIN_VERTICAL_MARGIN_DP = 8
        const val MAX_VERTICAL_MARGIN_DP = 72
        const val DEFAULT_VERTICAL_MARGIN_DP = 10

        const val MARGIN_STEP_DP = 4

        const val DEFAULT_JUSTIFIED = false

        fun defaultsFor(
            bucket: DisplayConfigBucket,
            fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
            fontId: String = fontFamily.defaultFontId,
            fontWeight: EInkFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration: Long = 0L,
            fontWidthPercent: Int? = null,
        ): ReaderFormatting = when (bucket) {
            DisplayConfigBucket.COMPACT_PORTRAIT -> ReaderFormatting(
                fontFamily = fontFamily,
                fontSizeSp = 16,
                lineHeightMultiplier = 1.2f,
                horizontalMarginDp = 14,
                verticalMarginDp = 10,
                justified = false,
                dualPane = false,
                fontId = fontId,
                fontWeight = fontWeight,
                fontWidthPercent = fontWidthPercent,
                customFontGeneration = customFontGeneration,
            )
            DisplayConfigBucket.COMPACT_LANDSCAPE -> ReaderFormatting(
                fontFamily = fontFamily,
                fontSizeSp = 16,
                lineHeightMultiplier = 1.2f,
                horizontalMarginDp = 28,
                verticalMarginDp = 12,
                justified = false,
                dualPane = false,
                fontId = fontId,
                fontWeight = fontWeight,
                fontWidthPercent = fontWidthPercent,
                customFontGeneration = customFontGeneration,
            )
            DisplayConfigBucket.EXPANDED_PORTRAIT -> ReaderFormatting(
                fontFamily = fontFamily,
                fontSizeSp = 18,
                lineHeightMultiplier = 1.3f,
                horizontalMarginDp = 48,
                verticalMarginDp = 24,
                justified = false,
                dualPane = false,
                fontId = fontId,
                fontWeight = fontWeight,
                fontWidthPercent = fontWidthPercent,
                customFontGeneration = customFontGeneration,
            )
            DisplayConfigBucket.EXPANDED_LANDSCAPE -> ReaderFormatting(
                fontFamily = fontFamily,
                fontSizeSp = 17,
                lineHeightMultiplier = 1.3f,
                horizontalMarginDp = 36,
                verticalMarginDp = 24,
                justified = false,
                dualPane = true,
                fontId = fontId,
                fontWeight = fontWeight,
                fontWidthPercent = fontWidthPercent,
                customFontGeneration = customFontGeneration,
            )
        }

        fun normalizeLineHeight(multiplier: Float): Float {
            if (!multiplier.isFinite()) return DEFAULT_LINE_HEIGHT
            return ((multiplier * 10f).roundToInt() / 10f)
                .coerceIn(MIN_LINE_HEIGHT, MAX_LINE_HEIGHT)
        }

        fun stepLineHeight(current: Float, deltaSteps: Int): Float {
            val normalized = normalizeLineHeight(current)
            return (((normalized * 10f).roundToInt() + deltaSteps) / 10f)
                .coerceIn(MIN_LINE_HEIGHT, MAX_LINE_HEIGHT)
        }

        fun clampHorizontalMarginDp(marginDp: Int): Int =
            marginDp.coerceIn(MIN_HORIZONTAL_MARGIN_DP, MAX_HORIZONTAL_MARGIN_DP)

        fun clampVerticalMarginDp(marginDp: Int): Int =
            marginDp.coerceIn(MIN_VERTICAL_MARGIN_DP, MAX_VERTICAL_MARGIN_DP)

        fun stepHorizontalMarginDp(current: Int, deltaSteps: Int): Int =
            (current + deltaSteps * MARGIN_STEP_DP)
                .coerceIn(MIN_HORIZONTAL_MARGIN_DP, MAX_HORIZONTAL_MARGIN_DP)

        fun stepVerticalMarginDp(current: Int, deltaSteps: Int): Int =
            (current + deltaSteps * MARGIN_STEP_DP)
                .coerceIn(MIN_VERTICAL_MARGIN_DP, MAX_VERTICAL_MARGIN_DP)

        fun formatLineHeight(multiplier: Float): String =
            String.format(Locale.US, "%.1fx", normalizeLineHeight(multiplier))
    }
}
