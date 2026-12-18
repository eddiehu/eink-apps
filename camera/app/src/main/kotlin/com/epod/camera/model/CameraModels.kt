package com.epod.camera.model

import java.util.Locale
import kotlinx.serialization.Serializable

enum class FilmStock(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val rollCode: String,
    val note: String,
    val isMonochrome: Boolean = false,
    val lutAssetPath: String? = null,
) {
    NEUTRAL(
        id = "neutral",
        displayName = "Neutral",
        shortLabel = "NEUTRAL",
        rollCode = "NEU",
        note = "Calibrated unsharpened output, optional grain",
        isMonochrome = false,
        lutAssetPath = null,
    ),
    GOLD_200(
        id = "gold200",
        displayName = "Gold 200",
        shortLabel = "GOLD 200",
        rollCode = "GLD",
        note = "Warm sunlit highlights, olive greens, red halation",
        isMonochrome = false,
        lutAssetPath = "luts/gold200.cube",
    ),
    CLASSIC_CHROME(
        id = "classic_chrome",
        displayName = "Classic Chrome",
        shortLabel = "CHROME",
        rollCode = "CHR",
        note = "Restrained editorial chroma, crisp contrast",
        isMonochrome = false,
        lutAssetPath = "luts/classic_chrome.cube",
    ),
    PROCCD_2004(
        id = "proccd",
        displayName = "ProCCD 2004",
        shortLabel = "PROCCD",
        rollCode = "CCD",
        note = "Creamy highlight bloom, cool-mint shadow lift",
        isMonochrome = false,
        lutAssetPath = "luts/proccd.cube",
    ),
    TRIX_400(
        id = "trix400",
        displayName = "Tri-X 400",
        shortLabel = "TRI-X",
        rollCode = "TX4",
        note = "Panchromatic B&W, deep blacks, warm silver tone",
        isMonochrome = true,
        lutAssetPath = "luts/trix400.cube",
    ),
    ;

    companion object {
        val DEFAULT: FilmStock = GOLD_200

        fun fromId(raw: String?): FilmStock {
            val key = raw?.trim()?.lowercase(Locale.US) ?: return DEFAULT
            return entries.firstOrNull { it.id == key } ?: DEFAULT
        }
    }
}

enum class GrainLevel(
    val storageKey: String,
    val label: String,
    val multiplier: Float,
) {
    OFF("off", "Off", 0f),
    SUBTLE("subtle", "Subtle", 0.5f),
    NORMAL("normal", "Normal", 1.0f),
    STRONG("strong", "Strong", 1.5f),
    ;

    companion object {
        val DEFAULT: GrainLevel = NORMAL

        fun fromStorageKey(raw: String?): GrainLevel {
            val key = raw?.trim()?.lowercase(Locale.US) ?: return DEFAULT
            return entries.firstOrNull { it.storageKey == key } ?: DEFAULT
        }
    }
}

enum class FlashMode(
    val storageKey: String,
    val label: String,
) {
    OFF("off", "OFF"),
    AUTO("auto", "AUTO"),
    ON("on", "ON"),
    ;

    fun next(): FlashMode = when (this) {
        OFF -> AUTO
        AUTO -> ON
        ON -> OFF
    }

    companion object {
        val DEFAULT: FlashMode = OFF

        fun fromStorageKey(raw: String?): FlashMode {
            val key = raw?.trim()?.lowercase(Locale.US) ?: return DEFAULT
            return entries.firstOrNull { it.storageKey == key } ?: DEFAULT
        }
    }
}

enum class EvBias(
    val storageKey: String,
    val label: String,
    val stops: Float,
) {
    MINUS_HALF("-0.5", "-0.5 EV", -0.5f),
    ZERO("0", "0 EV", 0f),
    PLUS_HALF("+0.5", "+0.5 EV", 0.5f),
    ;

    fun next(): EvBias = when (this) {
        MINUS_HALF -> ZERO
        ZERO -> PLUS_HALF
        PLUS_HALF -> MINUS_HALF
    }

    companion object {
        val DEFAULT: EvBias = ZERO

        fun fromStorageKey(raw: String?): EvBias {
            val key = raw?.trim()?.lowercase(Locale.US) ?: return DEFAULT
            return when (key) {
                "-1", "minus_one" -> MINUS_HALF
                "+1", "plus_one" -> PLUS_HALF
                else -> entries.firstOrNull { it.storageKey == key } ?: DEFAULT
            }
        }
    }
}

enum class WbPreset(
    val storageKey: String,
    val label: String,
) {
    AUTO("auto", "Auto"),
    DAYLIGHT("daylight", "Daylight"),
    SHADE("shade", "Shade"),
    TUNGSTEN("tungsten", "Tungsten"),
    ;

    companion object {
        val DEFAULT: WbPreset = AUTO

        fun fromStorageKey(raw: String?): WbPreset {
            val key = raw?.trim()?.lowercase(Locale.US) ?: return DEFAULT
            return entries.firstOrNull { it.storageKey == key } ?: DEFAULT
        }
    }
}

@Serializable
data class QueuedShotMeta(
    val id: String,
    val stockId: String,
    val grainLevel: String,
    val width: Int,
    val height: Int,
    val i420Bytes: Long,
    val tonemapLogApplied: Boolean,
    val iso: Int,
    val exposureNs: Long,
    val rotationDeg: Int,
    val timestampMs: Long,
    val wbMode: String,
    val retryCount: Int = 0,
    val evBias: String = EvBias.DEFAULT.storageKey,
    val flashMode: String = FlashMode.DEFAULT.storageKey,
    val tonemapModeResult: Int = -1,
) {
    val filmStock: FilmStock
        get() = FilmStock.fromId(stockId)

    val parsedGrainLevel: GrainLevel
        get() = GrainLevel.fromStorageKey(grainLevel)

    val parsedWbPreset: WbPreset
        get() = WbPreset.fromStorageKey(wbMode)
}

sealed interface GalleryItem {
    val id: String
    val timestampMs: Long
    val stockLabel: String?
    val rotationDeg: Int

    data class Developed(
        override val id: String,
        val contentUri: String,
        val displayName: String,
        override val timestampMs: Long,
        val width: Int,
        val height: Int,
        override val stockLabel: String? = null,
        override val rotationDeg: Int = 0,
    ) : GalleryItem

    data class Queued(
        val meta: QueuedShotMeta,
        val thumbPath: String?,
    ) : GalleryItem {
        override val id: String get() = "queued:${meta.id}"
        override val timestampMs: Long get() = meta.timestampMs
        override val stockLabel: String get() = meta.filmStock.displayName
        override val rotationDeg: Int get() = meta.rotationDeg
    }
}
