package com.epod.reader.ui.theme

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.epod.reader.R
import com.epod.reader.engine.ReaderFontFamily

object ReaderFonts {
    val Serif: FontFamily = FontFamily(
        Font(R.font.reader_serif_regular, FontWeight.Normal, FontStyle.Normal),
        Font(R.font.reader_serif_bold, FontWeight.Bold, FontStyle.Normal),
        Font(R.font.reader_serif_italic, FontWeight.Normal, FontStyle.Italic),
        Font(R.font.reader_serif_bold_italic, FontWeight.Bold, FontStyle.Italic),
    )

    val Sans: FontFamily = FontFamily(
        Font(R.font.reader_sans_regular, FontWeight.Normal, FontStyle.Normal),
    )

    val Mono: FontFamily = FontFamily(
        Font(R.font.reader_mono_regular, FontWeight.Normal, FontStyle.Normal),
        Font(R.font.reader_mono_bold, FontWeight.Bold, FontStyle.Normal),
        Font(R.font.reader_mono_italic, FontWeight.Normal, FontStyle.Italic),
        Font(R.font.reader_mono_bold_italic, FontWeight.Bold, FontStyle.Italic),
    )

    fun forSetting(family: ReaderFontFamily): FontFamily = when (family) {
        ReaderFontFamily.SERIF -> Serif
        ReaderFontFamily.SANS -> Sans
        ReaderFontFamily.MONO -> Mono
    }
}
