package com.epod.podcasts.ui

import android.app.Application
import android.graphics.Bitmap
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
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

    @Test
    fun `extractVibrantSeedColor handles valid, monochrome, and recycled bitmaps`() {
        val validBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(22, 136, 142))
        }
        val seed = ArtworkTintExtractor.extractVibrantSeedColor(validBitmap)
        assertNotNull(seed)
        val pillColors = ArtworkTintExtractor.resolveFloatingPillColors(
            artworkBitmap = validBitmap,
            colors = LightColorTheme.SEPIA.colors,
        )
        assertNotEquals(LightColorTheme.SEPIA.colors.surface, pillColors.surface)

        val grayBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(120, 120, 120))
        }
        assertNull(ArtworkTintExtractor.extractVibrantSeedColor(grayBitmap))

        val recycledBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        recycledBitmap.recycle()
        assertNull(ArtworkTintExtractor.extractVibrantSeedColor(recycledBitmap))
        val neutralFallback = ArtworkTintExtractor.resolveFloatingPillColors(
            artworkBitmap = recycledBitmap,
            colors = LightColorTheme.LIGHT_GRAY.colors,
        )
        assertEquals(LightColorTheme.LIGHT_GRAY.colors.surface, neutralFallback.surface)
    }

    @Test
    fun `extractVibrantSeedColorFromPixels enforces MIN_CHROMATIC_RATIO and alpha masking`() {
        // 100 pixels: 3 chromatic (3% < 4% MIN_CHROMATIC_RATIO) -> null
        val belowThreshold = IntArray(100) { idx ->
            if (idx < 3) 0xFF1E88E5.toInt() else 0xFFFFFFFF.toInt()
        }
        assertNull(ArtworkTintExtractor.extractVibrantSeedColorFromPixels(belowThreshold))

        // 100 pixels: 4 chromatic (4% >= 4% MIN_CHROMATIC_RATIO) -> non-null
        val atThreshold = IntArray(100) { idx ->
            if (idx < 4) 0xFF1E88E5.toInt() else 0xFFFFFFFF.toInt()
        }
        assertNotNull(ArtworkTintExtractor.extractVibrantSeedColorFromPixels(atThreshold))

        // Alpha < 128 pixels are masked out even when saturated
        val lowAlpha = IntArray(100) { idx ->
            if (idx < 50) 0x7F1E88E5 else 0xFFFFFFFF.toInt()
        }
        assertNull(ArtworkTintExtractor.extractVibrantSeedColorFromPixels(lowAlpha))
    }

    @Test
    fun `extractVibrantSeedColorFromPixels averages red wraparound hues at 355 and 5 degrees cleanly`() {
        // Pure HSV colors at 355° (s=0.8, v=0.8) and 5° (s=0.8, v=0.8) fall in different buckets (23 vs 0)
        // Wait: test both same-bucket wraparound or verify red hue dominance near 0°/360° (r > g && r > b)
        val red355 = android.graphics.Color.HSVToColor(floatArrayOf(355f, 0.8f, 0.8f))
        val red5 = android.graphics.Color.HSVToColor(floatArrayOf(5f, 0.8f, 0.8f))
        // Put both into bucket 23 or bucket 0 (15° bucket width: 345..360 is bucket 23, 0..15 is bucket 0)
        // Test 347° and 358° inside bucket 23 plus 2° & 12° inside bucket 0, ensuring red-channel dominance and no green/cyan inversion
        val wrapPixels = IntArray(100) { idx ->
            when {
                idx < 40 -> android.graphics.Color.HSVToColor(floatArrayOf(355f, 0.8f, 0.8f))
                idx < 75 -> android.graphics.Color.HSVToColor(floatArrayOf(359f, 0.8f, 0.8f))
                else -> red5
            }
        }
        val seed = ArtworkTintExtractor.extractVibrantSeedColorFromPixels(wrapPixels)
        assertNotNull(seed)
        assertTrue(
            "Expected red wraparound seed to keep red (${seed!!.red}) > green (${seed.green}) and blue (${seed.blue})",
            seed.red > seed.green && seed.red > seed.blue,
        )
    }
}
