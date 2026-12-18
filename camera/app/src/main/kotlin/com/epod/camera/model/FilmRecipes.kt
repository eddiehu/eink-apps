package com.epod.camera.model

import kotlin.math.PI

data class FilmRecipe(
    val stock: FilmStock,
    val lutAssetPath: String?,
    val bloomThreshold: Float,
    /** Gaussian sigma in quarter-resolution pixels (calibrated from 3264x2448 prototype). */
    val bloomSigmaQuarterPx: Float,
    val bloomR: Float,
    val bloomG: Float,
    val bloomB: Float,
    /** Radial vignette angle in radians (matches ffmpeg `cos^4(r * angle)`). */
    val vignetteAngleRad: Float,
    /** Optional pre-softening sigma (0f = disabled to keep fine detail crisp). */
    val softenSigma: Float,
    val grainAmp: Float,
    val grainSigma: Float,
    val grainStrength: Float,
    val grainChroma: Boolean = false,
) {
    val hasBloom: Boolean
        get() = bloomSigmaQuarterPx > 0f && (bloomR > 0f || bloomG > 0f || bloomB > 0f)
}

object FilmRecipes {
    val NEUTRAL = FilmRecipe(
        stock = FilmStock.NEUTRAL,
        lutAssetPath = null,
        bloomThreshold = 1.0f,
        bloomSigmaQuarterPx = 0f,
        bloomR = 0f,
        bloomG = 0f,
        bloomB = 0f,
        vignetteAngleRad = 0f,
        softenSigma = 0f,
        grainAmp = 18f,
        grainSigma = 0.9f,
        grainStrength = 0.14f,
    )

    val GOLD_200 = FilmRecipe(
        stock = FilmStock.GOLD_200,
        lutAssetPath = FilmStock.GOLD_200.lutAssetPath,
        bloomThreshold = 0.72f,
        bloomSigmaQuarterPx = 10.4f, // 26.0 * 1.6 / 4
        bloomR = 0.42f,
        bloomG = 0.18f,
        bloomB = 0.06f,
        vignetteAngleRad = (PI / 8.5).toFloat(),
        softenSigma = 0f,
        grainAmp = 26f,
        grainSigma = 1.05f,
        grainStrength = 0.24f,
    )

    val CLASSIC_CHROME = FilmRecipe(
        stock = FilmStock.CLASSIC_CHROME,
        lutAssetPath = FilmStock.CLASSIC_CHROME.lutAssetPath,
        bloomThreshold = 0.82f,
        bloomSigmaQuarterPx = 7.2f, // 18.0 * 1.6 / 4
        bloomR = 0.14f,
        bloomG = 0.12f,
        bloomB = 0.09f,
        vignetteAngleRad = (PI / 10.0).toFloat(),
        softenSigma = 0f,
        grainAmp = 18f,
        grainSigma = 0.85f,
        grainStrength = 0.16f,
    )

    /**
     * ProCCD 2004: micro-softening intentionally disabled (`0f`) because `EDGE_MODE_OFF` on raw
     * YUV already removes ISP oversharpening, keeping eyes and fine textures crisp at 100%.
     */
    val PROCCD_2004 = FilmRecipe(
        stock = FilmStock.PROCCD_2004,
        lutAssetPath = FilmStock.PROCCD_2004.lutAssetPath,
        bloomThreshold = 0.66f,
        bloomSigmaQuarterPx = 13.6f, // 34.0 * 1.6 / 4
        bloomR = 0.42f,
        bloomG = 0.37f,
        bloomB = 0.28f,
        vignetteAngleRad = (PI / 7.2).toFloat(),
        softenSigma = 0f,
        grainAmp = 24f,
        grainSigma = 1.0f,
        grainStrength = 0.22f,
    )

    val TRIX_400 = FilmRecipe(
        stock = FilmStock.TRIX_400,
        lutAssetPath = FilmStock.TRIX_400.lutAssetPath,
        bloomThreshold = 0.76f,
        bloomSigmaQuarterPx = 8.8f, // 22.0 * 1.6 / 4
        bloomR = 0.22f,
        bloomG = 0.22f,
        bloomB = 0.22f,
        vignetteAngleRad = (PI / 8.5).toFloat(),
        softenSigma = 0f,
        grainAmp = 38f,
        grainSigma = 1.15f,
        grainStrength = 0.36f,
    )

    val ALL: List<FilmRecipe> = listOf(NEUTRAL, GOLD_200, CLASSIC_CHROME, PROCCD_2004, TRIX_400)

    fun forStock(stock: FilmStock): FilmRecipe = when (stock) {
        FilmStock.NEUTRAL -> NEUTRAL
        FilmStock.GOLD_200 -> GOLD_200
        FilmStock.CLASSIC_CHROME -> CLASSIC_CHROME
        FilmStock.PROCCD_2004 -> PROCCD_2004
        FilmStock.TRIX_400 -> TRIX_400
    }
}
