package com.epod.reader.engine

enum class ReaderFontFamily(
    val displayName: String,
) {
    SERIF(displayName = "Serif"),
    SANS(displayName = "Sans"),
    MONO(displayName = "Mono");

    companion object {
        fun fromStorageKey(value: String?): ReaderFontFamily =
            entries.firstOrNull { it.name == value } ?: SERIF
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

    fun next(isBook: Boolean): ReaderFooterMetricMode = if (isBook) {
        when (this) {
            PAGES_LEFT_IN_BOOK -> TIME_LEFT_IN_BOOK
            TIME_LEFT_IN_BOOK -> PAGES_LEFT_IN_CHAPTER
            PAGES_LEFT_IN_CHAPTER -> TIME_LEFT_IN_CHAPTER
            TIME_LEFT_IN_CHAPTER -> PAGES_LEFT_IN_BOOK
        }
    } else {
        when (this) {
            PAGES_LEFT_IN_BOOK, PAGES_LEFT_IN_CHAPTER -> TIME_LEFT_IN_BOOK
            TIME_LEFT_IN_BOOK, TIME_LEFT_IN_CHAPTER -> PAGES_LEFT_IN_BOOK
        }
    }

    companion object {
        fun fromStorageKey(value: String?): ReaderFooterMetricMode =
            entries.firstOrNull { it.name == value } ?: PAGES_LEFT_IN_BOOK
    }
}

data class ReaderFormatting(
    val fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    val fontSizeSp: Int = DEFAULT_FONT_SIZE_SP,
    val lineHeightMultiplier: Float = DEFAULT_LINE_HEIGHT,
    val marginPreset: MarginPreset = MarginPreset.SMALL,
    val justified: Boolean = DEFAULT_JUSTIFIED,
) {
    companion object {
        const val MIN_FONT_SIZE_SP = 14
        const val MAX_FONT_SIZE_SP = 26
        const val DEFAULT_FONT_SIZE_SP = 16

        const val MIN_LINE_HEIGHT = 1.2f
        const val MAX_LINE_HEIGHT = 1.8f
        const val DEFAULT_LINE_HEIGHT = 1.2f

        const val DEFAULT_JUSTIFIED = false
    }
}
