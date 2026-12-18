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
    val grainAmp: Float,
    val grainStrength: Float,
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
        grainAmp = 10f,
        grainStrength = 0.08f,
    )

    val GOLD_200 = FilmRecipe(
        stock = FilmStock.GOLD_200,
        lutAssetPath = FilmStock.GOLD_200.lutAssetPath,
        bloomThreshold = 0.80f,
        bloomSigmaQuarterPx = 8.5f,
        bloomR = 0.38f,
        bloomG = 0.14f,
        bloomB = 0.04f,
        vignetteAngleRad = (PI / 10.0).toFloat(),
        grainAmp = 18f,
        grainStrength = 0.15f,
    )

    val CLASSIC_CHROME = FilmRecipe(
        stock = FilmStock.CLASSIC_CHROME,
        lutAssetPath = FilmStock.CLASSIC_CHROME.lutAssetPath,
        bloomThreshold = 0.88f,
        bloomSigmaQuarterPx = 5.0f,
        bloomR = 0.08f,
        bloomG = 0.08f,
        bloomB = 0.07f,
        vignetteAngleRad = (PI / 11.5).toFloat(),
        grainAmp = 14f,
        grainStrength = 0.11f,
    )

    /**
     * ProCCD 2004: pre-softening is omitted because `EDGE_MODE_OFF` on raw YUV already removes
     * ISP oversharpening, keeping eyes and fine textures crisp at 100%.
     */
    val PROCCD_2004 = FilmRecipe(
        stock = FilmStock.PROCCD_2004,
        lutAssetPath = FilmStock.PROCCD_2004.lutAssetPath,
        bloomThreshold = 0.74f,
        bloomSigmaQuarterPx = 10.0f,
        bloomR = 0.34f,
        bloomG = 0.31f,
        bloomB = 0.23f,
        vignetteAngleRad = (PI / 8.5).toFloat(),
        grainAmp = 16f,
        grainStrength = 0.14f,
    )

    val TRIX_400 = FilmRecipe(
        stock = FilmStock.TRIX_400,
        lutAssetPath = FilmStock.TRIX_400.lutAssetPath,
        bloomThreshold = 0.82f,
        bloomSigmaQuarterPx = 6.5f,
        bloomR = 0.16f,
        bloomG = 0.16f,
        bloomB = 0.16f,
        vignetteAngleRad = (PI / 9.5).toFloat(),
        grainAmp = 26f,
        grainStrength = 0.22f,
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
