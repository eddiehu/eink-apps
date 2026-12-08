package com.epod.podcasts.ui

import androidx.compose.ui.graphics.Color
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.podcasts.ui.components.ArtworkTintExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkTintExtractorTest {

    @Test
    fun `monochrome pixels return null seed and neutral surface fallback`() {
        val pixels = IntArray(256) { idx ->
            when (idx % 3) {
                0 -> 0xFF000000.toInt()
                1 -> 0xFFFFFFFF.toInt()
                else -> 0xFF808080.toInt()
            }
        }
        val seed = ArtworkTintExtractor.extractVibrantSeedColorFromPixels(pixels)
        assertNull(seed)

        val resolved = ArtworkTintExtractor.resolveFloatingPillColorsFromSeed(
            seedColor = null,
            colors = LightColorTheme.LIGHT_GRAY.colors,
        )
        assertEquals(LightColorTheme.LIGHT_GRAY.colors.surface, resolved.surface)
        assertEquals(LightColorTheme.LIGHT_GRAY.colors.ink, resolved.playButtonBackground)
    }

    @Test
    fun `vibrant artwork pixels extract dominant hue and tint pill surface`() {
        val pixels = IntArray(256) { idx ->
            if (idx < 200) 0xFF6B3FA0.toInt() else 0xFFFFFFFF.toInt()
        }
        val seed = ArtworkTintExtractor.extractVibrantSeedColorFromPixels(pixels)
        assertNotNull(seed)

        val colors = LightColorTheme.LIGHT_GRAY.colors
        val resolved = ArtworkTintExtractor.resolveFloatingPillColorsFromSeed(seed, colors)
        assertNotEquals(colors.surface, resolved.surface)
        assertEquals(colors.ink, resolved.playButtonBackground)
        assertEquals(resolved.surface, resolved.playButtonForeground)
    }

    @Test
    fun `every tonal theme and hue preserves WCAG contrast for text and progress`() {
        val allThemes = LightColorTheme.entries.map { it.label to it.colors } +
            DarkColorTheme.entries.map { it.label to it.colors }

        val testSeeds = listOf(
            Color(0xFFE53935), // Red
            Color(0xFFFFB300), // Gold / Yellow
            Color(0xFF2E7D32), // Green
            Color(0xFF00897B), // Teal
            Color(0xFF1E88E5), // Blue
            Color(0xFF7B1FA2), // Purple
            Color(0xFFD81B60), // Magenta
        )

        for ((themeName, colors) in allThemes) {
            for (seed in testSeeds) {
                val resolved = ArtworkTintExtractor.resolveFloatingPillColorsFromSeed(seed, colors)
                val primaryContrast = ArtworkTintExtractor.contrastRatio(colors.ink, resolved.surface)
                val secondaryContrast = ArtworkTintExtractor.contrastRatio(colors.inkSecondary, resolved.surface)
                val progressContrast = ArtworkTintExtractor.contrastRatio(resolved.progressFill, resolved.surface)
                val playContrast = ArtworkTintExtractor.contrastRatio(
                    resolved.playButtonForeground,
                    resolved.playButtonBackground,
                )

                assertTrue(
                    "Primary contrast too low for $themeName / $seed: $primaryContrast",
                    primaryContrast >= 7.0,
                )
                assertTrue(
                    "Secondary contrast too low for $themeName / $seed: $secondaryContrast",
                    secondaryContrast >= 4.5,
                )
                assertTrue(
                    "Progress contrast too low for $themeName / $seed: $progressContrast",
                    progressContrast >= 3.0,
                )
                assertTrue(
                    "Play button contrast too low for $themeName / $seed: $playContrast",
                    playContrast >= 7.0,
                )
            }
        }
    }
}
