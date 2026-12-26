package com.epod.eink.ui.font

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font as PlatformFont
import android.graphics.fonts.FontFamily as PlatformFontFamily
import android.graphics.fonts.FontStyle as PlatformFontStyle
import android.os.Build
import android.util.TypedValue
import androidx.annotation.FontRes
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.res.ResourcesCompat
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val MAX_COMPOSE_FONT_CACHE_ENTRIES = 48

internal data class ComposeFontCacheKey(
    val fontId: String,
    val effectiveWeight: EInkFontWeight,
    val effectiveWidthPercent: Int?,
    val isUserFont: Boolean,
    val isCustomFiles: Boolean,
    val signature: String,
    val fileStamp: Long,
)

internal data class ResolvedFontSlot(
    val slotWeight: Int,
    val isItalic: Boolean,
    val file: File? = null,
    @FontRes val resId: Int = 0,
    val variationWeight: Int? = null,
    val opticalSize: Float? = null,
    val slant: Float? = null,
    val width: Float? = null,
)

internal data class ChosenStaticRes(
    @FontRes val resId: Int,
    val missingStyleFlags: Int,
)

internal data class ResolvedVariableTypefaceSpec(
    @FontRes val resId: Int,
    val targetWeight: Int,
    val isItalic: Boolean,
    val variationSettings: String,
    val missingStyleFlags: Int,
)

internal data class ResolvedSystemTypefaceSpec(
    val category: EInkFontCategory,
    val useMediumWeight: Boolean,
    val cleanFlags: Int,
)

internal fun resolveSystemTypefaceSpec(
    category: EInkFontCategory,
    effective: EInkFontWeight,
    isBold: Boolean,
    isItalic: Boolean,
): ResolvedSystemTypefaceSpec {
    val cleanFlags = when {
        isBold && isItalic -> Typeface.BOLD_ITALIC
        isBold -> Typeface.BOLD
        isItalic -> Typeface.ITALIC
        else -> Typeface.NORMAL
    }
    val useMedium = category == EInkFontCategory.SANS && !isBold && effective == EInkFontWeight.MEDIUM
    return ResolvedSystemTypefaceSpec(
        category = category,
        useMediumWeight = useMedium,
        cleanFlags = cleanFlags,
    )
}

internal data class ChosenCustomFile(
    val file: File,
    val isVariable: Boolean,
    val minWeight: Int,
    val maxWeight: Int,
    val missingStyleFlags: Int,
    val isVariableWdth: Boolean = false,
    val widthRange: EInkFontWidthRange? = null,
)

private val composeFontCacheLock = Any()
private val composeFontCache = object : LinkedHashMap<ComposeFontCacheKey, FontFamily>(
    MAX_COMPOSE_FONT_CACHE_ENTRIES + 1,
    0.75f,
    true,
) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<ComposeFontCacheKey, FontFamily>?,
    ): Boolean = size > MAX_COMPOSE_FONT_CACHE_ENTRIES
}

fun evictCustomComposeFontCache() {
    synchronized(composeFontCacheLock) {
        val iter = composeFontCache.entries.iterator()
        while (iter.hasNext()) {
            val key = iter.next().key
            if (key.isUserFont || key.isCustomFiles) {
                iter.remove()
            }
        }
    }
}

internal fun clearComposeFontCacheForTest() {
    synchronized(composeFontCacheLock) {
        composeFontCache.clear()
    }
}

internal fun composeFontCacheSizeForTest(): Int =
    synchronized(composeFontCacheLock) { composeFontCache.size }

fun categoryFallbackComposeFontFamily(category: EInkFontCategory): FontFamily = when (category) {
    EInkFontCategory.SERIF -> FontFamily.Serif
    EInkFontCategory.SANS -> FontFamily.SansSerif
    EInkFontCategory.MONO -> FontFamily.Monospace
}

fun peekCachedComposeFontFamily(
    family: EInkFontFamily,
    preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    context: Context? = null,
    preferredWidthPercent: Int? = null,
): FontFamily? {
    val src = family.source
    if (src is EInkFontSource.System) return categoryFallbackComposeFontFamily(src.category)
    val effective = family.effectiveWeight(preferredWeight)
    val effectiveWidth = family.effectiveWidthPercent(preferredWidthPercent)
    val key = buildComposeFontCacheKey(family, effective, effectiveWidth, context) ?: return null
    return synchronized(composeFontCacheLock) { composeFontCache[key] }
}

fun prewarmComposeFontFamily(
    family: EInkFontFamily,
    preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    context: Context? = null,
    preferredWidthPercent: Int? = null,
): FontFamily = family.toComposeFontFamily(
    preferredWeight = preferredWeight,
    context = context,
    preferredWidthPercent = preferredWidthPercent,
)

private fun isRobolectricRuntime(): Boolean =
    "robolectric".equals(Build.FINGERPRINT, ignoreCase = true)

@Composable
fun rememberResolvedComposeFontFamily(
    family: EInkFontFamily,
    preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    customFontGeneration: Long = 0L,
    preferredWidthPercent: Int? = null,
): FontFamily {
    val context = LocalContext.current
    val appContext = context.applicationContext ?: context
    val effectiveWidth = family.effectiveWidthPercent(preferredWidthPercent)
    val cached = remember(family, preferredWeight, effectiveWidth, customFontGeneration, appContext) {
        peekCachedComposeFontFamily(
            family = family,
            preferredWeight = preferredWeight,
            context = appContext,
            preferredWidthPercent = effectiveWidth,
        )
    }
    if (cached != null) return cached

    val fallback = categoryFallbackComposeFontFamily(family.category)
    val resolved by produceState(
        initialValue = fallback,
        family,
        preferredWeight,
        effectiveWidth,
        customFontGeneration,
        appContext,
    ) {
        // Under Robolectric, ShadowFontBuilder uses an unsynchronized HashMap whose reset() runs
        // on the main thread during test teardown. Keep Robolectric resolution on the Compose
        // coroutine dispatcher so waitForIdle() drains it cleanly without racing ShadowFontBuilder.
        value = if (isRobolectricRuntime()) {
            family.toComposeFontFamily(
                preferredWeight = preferredWeight,
                context = appContext,
                preferredWidthPercent = effectiveWidth,
            )
        } else {
            withContext(Dispatchers.IO) {
                family.toComposeFontFamily(
                    preferredWeight = preferredWeight,
                    context = appContext,
                    preferredWidthPercent = effectiveWidth,
                )
            }
        }
    }
    return resolved
}

internal fun buildComposeFontFamily(
    family: EInkFontFamily,
    preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    context: Context? = null,
    preferredWidthPercent: Int? = null,
): FontFamily {
    val src = family.source
    if (src is EInkFontSource.System) {
        return categoryFallbackComposeFontFamily(src.category)
    }
    val effective = family.effectiveWeight(preferredWeight)
    val effectiveWidth = family.effectiveWidthPercent(preferredWidthPercent)
    val key = buildComposeFontCacheKey(family, effective, effectiveWidth, context)
    if (key != null) {
        synchronized(composeFontCacheLock) {
            composeFontCache[key]?.let { return it }
        }
    }

    val built = buildUncachedComposeFontFamily(family.source, effective, effectiveWidth, context)
    if (key != null) {
        synchronized(composeFontCacheLock) {
            composeFontCache[key]?.let { return it }
            composeFontCache[key] = built
        }
    }
    return built
}

private fun buildComposeFontCacheKey(
    family: EInkFontFamily,
    effectiveWeight: EInkFontWeight,
    effectiveWidthPercent: Int?,
    context: Context?,
): ComposeFontCacheKey? {
    val usePlatform = context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    return when (val src = family.source) {
        is EInkFontSource.System -> null
        is EInkFontSource.StaticResources -> ComposeFontCacheKey(
            fontId = family.id,
            effectiveWeight = effectiveWeight,
            effectiveWidthPercent = effectiveWidthPercent,
            isUserFont = family.isUserFont,
            isCustomFiles = false,
            signature = "static:${src.regularRes}:${src.italicRes}:${src.mediumRes}:${src.mediumItalicRes}:${src.semiBoldRes}:${src.semiBoldItalicRes}:${src.boldRes}:${src.boldItalicRes}",
            fileStamp = 0L,
        )
        is EInkFontSource.VariableResources -> {
            val opszBits = src.opticalSize?.takeIf { it.isFinite() && it > 0f }?.toRawBits() ?: 0
            val slntBits = src.italicSlant?.takeIf { it.isFinite() && it != 0f }?.toRawBits() ?: 0
            val widthSig = src.widthRange?.let { "${it.minPercent}-${it.maxPercent}-${it.defaultPercent}" }.orEmpty()
            val mode = if (usePlatform) "pf-res" else "cl-res"
            ComposeFontCacheKey(
                fontId = family.id,
                effectiveWeight = effectiveWeight,
                effectiveWidthPercent = effectiveWidthPercent,
                isUserFont = family.isUserFont,
                isCustomFiles = false,
                signature = "$mode:${src.uprightVfRes}:${src.italicVfRes}:${src.minWeight}:${src.maxWeight}:$opszBits:$slntBits:$widthSig",
                fileStamp = 0L,
            )
        }
        is EInkFontSource.CustomFiles -> {
            val mode = if (usePlatform) "pf-file" else "cl-file"
            val sig = buildString {
                append(mode).append(':')
                append(src.regularFile.path).append('|')
                append(src.mediumFile?.path.orEmpty()).append('|')
                append(src.semiBoldFile?.path.orEmpty()).append('|')
                append(src.boldFile?.path.orEmpty()).append('|')
                append(src.italicFile?.path.orEmpty()).append('|')
                append(src.mediumItalicFile?.path.orEmpty()).append('|')
                append(src.semiBoldItalicFile?.path.orEmpty()).append('|')
                append(src.boldItalicFile?.path.orEmpty()).append('|')
                append(src.isVariableUpright).append('|')
                append(src.isVariableItalic).append('|')
                append(src.uprightMinWeight).append(':').append(src.uprightMaxWeight).append('|')
                append(src.italicMinWeight).append(':').append(src.italicMaxWeight).append('|')
                append(src.isVariableWdthUpright).append(':').append(src.uprightWidthRange).append('|')
                append(src.isVariableWdthItalic).append(':').append(src.italicWidthRange)
            }
            ComposeFontCacheKey(
                fontId = family.id,
                effectiveWeight = effectiveWeight,
                effectiveWidthPercent = effectiveWidthPercent,
                isUserFont = family.isUserFont,
                isCustomFiles = true,
                signature = sig,
                fileStamp = src.fileStamp,
            )
        }
    }
}

private fun buildUncachedComposeFontFamily(
    source: EInkFontSource,
    effective: EInkFontWeight,
    effectiveWidthPercent: Int?,
    context: Context?,
): FontFamily = when (source) {
    is EInkFontSource.System -> categoryFallbackComposeFontFamily(source.category)

    is EInkFontSource.StaticResources -> {
        val fonts = ArrayList<Font>(8)
        val normalUpright = when {
            effective == EInkFontWeight.SEMIBOLD && source.semiBoldRes != 0 -> source.semiBoldRes
            (effective == EInkFontWeight.MEDIUM || effective == EInkFontWeight.SEMIBOLD) && source.mediumRes != 0 -> source.mediumRes
            else -> source.regularRes
        }
        val mediumUpright = when {
            effective == EInkFontWeight.SEMIBOLD && source.semiBoldRes != 0 -> source.semiBoldRes
            source.mediumRes != 0 -> source.mediumRes
            else -> normalUpright
        }
        val semiBoldUpright = when {
            effective == EInkFontWeight.SEMIBOLD && source.boldRes != 0 -> source.boldRes
            source.semiBoldRes != 0 -> source.semiBoldRes
            else -> source.boldRes
        }
        fonts += Font(resId = normalUpright, weight = FontWeight.Normal, style = FontStyle.Normal)
        fonts += Font(resId = mediumUpright, weight = FontWeight.Medium, style = FontStyle.Normal)
        if (source.boldRes != 0) {
            fonts += Font(resId = semiBoldUpright, weight = FontWeight.SemiBold, style = FontStyle.Normal)
            fonts += Font(resId = source.boldRes, weight = FontWeight.Bold, style = FontStyle.Normal)
        } else if (source.semiBoldRes != 0) {
            fonts += Font(resId = source.semiBoldRes, weight = FontWeight.SemiBold, style = FontStyle.Normal)
            fonts += Font(resId = source.semiBoldRes, weight = FontWeight.Bold, style = FontStyle.Normal)
        }

        val normalItalic = when {
            effective == EInkFontWeight.SEMIBOLD && source.semiBoldItalicRes != 0 -> source.semiBoldItalicRes
            (effective == EInkFontWeight.MEDIUM || effective == EInkFontWeight.SEMIBOLD) && source.mediumItalicRes != 0 -> source.mediumItalicRes
            else -> source.italicRes
        }
        val mediumItalic = when {
            effective == EInkFontWeight.SEMIBOLD && source.semiBoldItalicRes != 0 -> source.semiBoldItalicRes
            source.mediumItalicRes != 0 -> source.mediumItalicRes
            else -> normalItalic
        }
        val semiBoldItalic = when {
            effective == EInkFontWeight.SEMIBOLD && source.boldItalicRes != 0 -> source.boldItalicRes
            source.semiBoldItalicRes != 0 -> source.semiBoldItalicRes
            else -> source.boldItalicRes
        }
        if (normalItalic != 0) {
            fonts += Font(resId = normalItalic, weight = FontWeight.Normal, style = FontStyle.Italic)
        }
        if (mediumItalic != 0) {
            fonts += Font(resId = mediumItalic, weight = FontWeight.Medium, style = FontStyle.Italic)
        }
        if (source.boldItalicRes != 0) {
            fonts += Font(resId = semiBoldItalic, weight = FontWeight.SemiBold, style = FontStyle.Italic)
            fonts += Font(resId = source.boldItalicRes, weight = FontWeight.Bold, style = FontStyle.Italic)
        } else if (source.semiBoldItalicRes != 0) {
            fonts += Font(resId = source.semiBoldItalicRes, weight = FontWeight.SemiBold, style = FontStyle.Italic)
            fonts += Font(resId = source.semiBoldItalicRes, weight = FontWeight.Bold, style = FontStyle.Italic)
        }
        FontFamily(fonts)
    }

    is EInkFontSource.VariableResources -> {
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val appCtx = context.applicationContext ?: context
            buildVariableResourceComposeFontFamily(appCtx, source, effective, effectiveWidthPercent)
                ?.let { return it }
        }
        val slots = resolveVariableResourceSlots(source, effective, effectiveWidthPercent)
        FontFamily(slots.map(::toComposeResourceFont))
    }

    is EInkFontSource.CustomFiles -> {
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val appCtx = context.applicationContext ?: context
            buildCustomComposeFontFamily(appCtx, source, effective, effectiveWidthPercent)
                ?.let { return it }
        }
        val slots = resolveCustomFileSlots(
            src = source,
            effectiveWeight = effective,
            requireExistingFiles = false,
            preferredWidthPercent = effectiveWidthPercent,
        )
        FontFamily(slots.map(::toComposeFileFont))
    }
}

internal fun resolveVariableBoldWeight(
    effective: EInkFontWeight,
    minWeight: Int,
    maxWeight: Int,
): Int = (if (effective == EInkFontWeight.SEMIBOLD && maxWeight >= 800) 800 else 700)
    .coerceIn(minWeight, maxWeight)

internal fun resolveVariableResourceSpec(
    src: EInkFontSource.VariableResources,
    effective: EInkFontWeight,
    isBold: Boolean,
    isItalic: Boolean,
    preferredWidthPercent: Int? = null,
): ResolvedVariableTypefaceSpec {
    val useItalicRes = isItalic && src.italicVfRes != 0
    val validSlant = src.italicSlant?.takeIf { it.isFinite() && it != 0f }
    val useItalicSlant = isItalic && !useItalicRes && validSlant != null
    val resId = if (useItalicRes) src.italicVfRes else src.uprightVfRes
    val targetWght = if (isBold) {
        resolveVariableBoldWeight(effective, src.minWeight, src.maxWeight)
    } else {
        effective.cssWeight.coerceIn(src.minWeight, src.maxWeight)
    }
    val targetSlant = if (useItalicSlant) validSlant else null
    val effectiveWidth = src.widthRange?.effectivePercent(preferredWidthPercent)?.toFloat()
    val resolvedItalic = useItalicRes || useItalicSlant
    val missingFlags = if (isItalic && !resolvedItalic) Typeface.ITALIC else Typeface.NORMAL
    return ResolvedVariableTypefaceSpec(
        resId = resId,
        targetWeight = targetWght,
        isItalic = resolvedItalic,
        variationSettings = buildFontVariationSettingsString(
            weight = targetWght,
            opticalSize = src.opticalSize,
            slant = targetSlant,
            width = effectiveWidth,
        ),
        missingStyleFlags = missingFlags,
    )
}

internal fun resolveVariableResourceSlots(
    src: EInkFontSource.VariableResources,
    effectiveWeight: EInkFontWeight,
    preferredWidthPercent: Int? = null,
): List<ResolvedFontSlot> {
    val effectiveWidth = src.widthRange?.effectivePercent(preferredWidthPercent)?.toFloat()
    val out = ArrayList<ResolvedFontSlot>(10)
    appendVariableAxisSlots(
        out = out,
        resId = src.uprightVfRes,
        isItalic = false,
        effectiveWeight = effectiveWeight,
        minWeight = src.minWeight,
        maxWeight = src.maxWeight,
        opticalSize = src.opticalSize,
        slant = null,
        width = effectiveWidth,
    )
    if (src.italicVfRes != 0) {
        appendVariableAxisSlots(
            out = out,
            resId = src.italicVfRes,
            isItalic = true,
            effectiveWeight = effectiveWeight,
            minWeight = src.minWeight,
            maxWeight = src.maxWeight,
            opticalSize = src.opticalSize,
            slant = null,
            width = effectiveWidth,
        )
    } else {
        val validSlant = src.italicSlant?.takeIf { it.isFinite() && it != 0f }
        if (validSlant != null) {
            appendVariableAxisSlots(
                out = out,
                resId = src.uprightVfRes,
                isItalic = true,
                effectiveWeight = effectiveWeight,
                minWeight = src.minWeight,
                maxWeight = src.maxWeight,
                opticalSize = src.opticalSize,
                slant = validSlant,
                width = effectiveWidth,
            )
        }
    }
    return out
}

private fun appendVariableAxisSlots(
    out: MutableList<ResolvedFontSlot>,
    @FontRes resId: Int,
    isItalic: Boolean,
    effectiveWeight: EInkFontWeight,
    minWeight: Int,
    maxWeight: Int,
    opticalSize: Float?,
    slant: Float? = null,
    width: Float? = null,
) {
    val semiSlotW = if (effectiveWeight == EInkFontWeight.SEMIBOLD) {
        700.coerceIn(minWeight, maxWeight)
    } else {
        600.coerceIn(minWeight, maxWeight)
    }
    val boldW = resolveVariableBoldWeight(effectiveWeight, minWeight, maxWeight)
    if (effectiveWeight == EInkFontWeight.REGULAR) {
        for (w in intArrayOf(300, 400, 500)) {
            out += ResolvedFontSlot(
                slotWeight = w,
                isItalic = isItalic,
                resId = resId,
                variationWeight = w.coerceIn(minWeight, maxWeight),
                opticalSize = opticalSize,
                slant = slant,
                width = width,
            )
        }
    } else {
        val baseW = effectiveWeight.cssWeight.coerceIn(minWeight, maxWeight)
        for (w in intArrayOf(400, 500)) {
            out += ResolvedFontSlot(
                slotWeight = w,
                isItalic = isItalic,
                resId = resId,
                variationWeight = baseW,
                opticalSize = opticalSize,
                slant = slant,
                width = width,
            )
        }
    }
    out += ResolvedFontSlot(
        slotWeight = 600,
        isItalic = isItalic,
        resId = resId,
        variationWeight = semiSlotW,
        opticalSize = opticalSize,
        slant = slant,
        width = width,
    )
    out += ResolvedFontSlot(
        slotWeight = 700,
        isItalic = isItalic,
        resId = resId,
        variationWeight = boldW,
        opticalSize = opticalSize,
        slant = slant,
        width = width,
    )
}

internal fun resolveCustomFileSlots(
    src: EInkFontSource.CustomFiles,
    effectiveWeight: EInkFontWeight,
    requireExistingFiles: Boolean = false,
    preferredWidthPercent: Int? = null,
): List<ResolvedFontSlot> {
    val uprightWidth = if (src.isVariableWdthUpright) {
        src.uprightWidthRange?.effectivePercent(preferredWidthPercent)?.toFloat()
    } else {
        null
    }
    val italicWidth = if (src.isVariableWdthItalic) {
        src.italicWidthRange?.effectivePercent(preferredWidthPercent)?.toFloat()
    } else {
        null
    }
    val out = ArrayList<ResolvedFontSlot>(10)
    appendCustomAxisSlots(
        out = out,
        isItalic = false,
        baseFile = src.regularFile,
        mediumFile = src.mediumFile,
        semiBoldFile = src.semiBoldFile,
        boldFile = src.boldFile,
        isVariable = src.isVariableUpright,
        minWeight = src.uprightMinWeight,
        maxWeight = src.uprightMaxWeight,
        effectiveWeight = effectiveWeight,
        requireExistingFiles = requireExistingFiles,
        width = uprightWidth,
    )
    appendCustomAxisSlots(
        out = out,
        isItalic = true,
        baseFile = src.italicFile,
        mediumFile = src.mediumItalicFile,
        semiBoldFile = src.semiBoldItalicFile,
        boldFile = src.boldItalicFile,
        isVariable = src.isVariableItalic,
        minWeight = src.italicMinWeight,
        maxWeight = src.italicMaxWeight,
        effectiveWeight = effectiveWeight,
        requireExistingFiles = requireExistingFiles,
        width = italicWidth,
    )
    return out
}

private fun appendCustomAxisSlots(
    out: MutableList<ResolvedFontSlot>,
    isItalic: Boolean,
    baseFile: File?,
    mediumFile: File?,
    semiBoldFile: File?,
    boldFile: File?,
    isVariable: Boolean,
    minWeight: Int,
    maxWeight: Int,
    effectiveWeight: EInkFontWeight,
    requireExistingFiles: Boolean,
    width: Float? = null,
) {
    fun File?.usable(): File? = this?.takeIf { !requireExistingFiles || it.isFile }
    val usableBase = baseFile.usable()
    val usableMedium = mediumFile.usable()
    val usableSemiBold = semiBoldFile.usable()
    val usableBold = boldFile.usable()

    if (isVariable && usableBase != null) {
        val distinctMedium = usableMedium?.takeIf { it != usableBase }
        val distinctSemiBold = usableSemiBold?.takeIf { it != usableBase }
        val distinctBold = usableBold?.takeIf { it != usableBase }
        when (effectiveWeight) {
            EInkFontWeight.REGULAR -> {
                out += ResolvedFontSlot(300, isItalic, file = usableBase, variationWeight = 300.coerceIn(minWeight, maxWeight), width = width)
                out += ResolvedFontSlot(400, isItalic, file = usableBase, variationWeight = 400.coerceIn(minWeight, maxWeight), width = width)
                if (distinctMedium != null) {
                    out += ResolvedFontSlot(500, isItalic, file = distinctMedium)
                } else {
                    out += ResolvedFontSlot(500, isItalic, file = usableBase, variationWeight = 500.coerceIn(minWeight, maxWeight), width = width)
                }
            }
            EInkFontWeight.MEDIUM -> {
                if (distinctMedium != null) {
                    out += ResolvedFontSlot(400, isItalic, file = distinctMedium)
                    out += ResolvedFontSlot(500, isItalic, file = distinctMedium)
                } else {
                    val baseW = 500.coerceIn(minWeight, maxWeight)
                    out += ResolvedFontSlot(400, isItalic, file = usableBase, variationWeight = baseW, width = width)
                    out += ResolvedFontSlot(500, isItalic, file = usableBase, variationWeight = baseW, width = width)
                }
            }
            EInkFontWeight.SEMIBOLD -> {
                if (distinctSemiBold != null) {
                    out += ResolvedFontSlot(400, isItalic, file = distinctSemiBold)
                    out += ResolvedFontSlot(500, isItalic, file = distinctSemiBold)
                } else {
                    val baseW = 600.coerceIn(minWeight, maxWeight)
                    out += ResolvedFontSlot(400, isItalic, file = usableBase, variationWeight = baseW, width = width)
                    out += ResolvedFontSlot(500, isItalic, file = usableBase, variationWeight = baseW, width = width)
                }
            }
        }
        if (effectiveWeight == EInkFontWeight.SEMIBOLD) {
            if (distinctBold != null && distinctBold != distinctSemiBold) {
                out += ResolvedFontSlot(600, isItalic, file = distinctBold)
                out += ResolvedFontSlot(700, isItalic, file = distinctBold)
            } else {
                out += ResolvedFontSlot(600, isItalic, file = usableBase, variationWeight = 700.coerceIn(minWeight, maxWeight), width = width)
                out += ResolvedFontSlot(
                    700,
                    isItalic,
                    file = usableBase,
                    variationWeight = resolveVariableBoldWeight(EInkFontWeight.SEMIBOLD, minWeight, maxWeight),
                    width = width,
                )
            }
        } else {
            if (distinctBold != null) {
                out += ResolvedFontSlot(600, isItalic, file = distinctBold)
                out += ResolvedFontSlot(700, isItalic, file = distinctBold)
            } else {
                out += ResolvedFontSlot(600, isItalic, file = usableBase, variationWeight = 600.coerceIn(minWeight, maxWeight), width = width)
                out += ResolvedFontSlot(
                    700,
                    isItalic,
                    file = usableBase,
                    variationWeight = resolveVariableBoldWeight(effectiveWeight, minWeight, maxWeight),
                    width = width,
                )
            }
        }
        return
    }

    val normalFile = when {
        effectiveWeight == EInkFontWeight.SEMIBOLD && usableSemiBold != null -> usableSemiBold
        (effectiveWeight == EInkFontWeight.MEDIUM || effectiveWeight == EInkFontWeight.SEMIBOLD) && usableMedium != null -> usableMedium
        else -> usableBase ?: if (!isItalic) usableMedium ?: usableSemiBold else null
    } ?: return
    val mediumTarget = if (effectiveWeight == EInkFontWeight.SEMIBOLD && usableSemiBold != null) {
        usableSemiBold
    } else {
        usableMedium ?: normalFile
    }
    out += ResolvedFontSlot(400, isItalic, file = normalFile, width = width)
    out += ResolvedFontSlot(500, isItalic, file = mediumTarget, width = width)
    val boldTarget = usableBold ?: usableSemiBold
    if (boldTarget != null) {
        val semiTarget = if (effectiveWeight == EInkFontWeight.SEMIBOLD) boldTarget else usableSemiBold ?: boldTarget
        out += ResolvedFontSlot(600, isItalic, file = semiTarget, width = width)
        out += ResolvedFontSlot(700, isItalic, file = boldTarget, width = width)
    }
}

@OptIn(ExperimentalTextApi::class)
private fun toComposeResourceFont(slot: ResolvedFontSlot): Font {
    val weight = FontWeight(slot.slotWeight)
    val style = if (slot.isItalic) FontStyle.Italic else FontStyle.Normal
    val variation = buildVariableComposeSettings(
        weight = slot.variationWeight,
        opticalSize = slot.opticalSize,
        slant = slot.slant,
        width = slot.width,
    )
    return if (variation != null) {
        Font(
            resId = slot.resId,
            weight = weight,
            style = style,
            variationSettings = variation,
        )
    } else {
        Font(resId = slot.resId, weight = weight, style = style)
    }
}

@OptIn(ExperimentalTextApi::class)
private fun toComposeFileFont(slot: ResolvedFontSlot): Font {
    val file = requireNotNull(slot.file)
    val weight = FontWeight(slot.slotWeight)
    val style = if (slot.isItalic) FontStyle.Italic else FontStyle.Normal
    val variation = buildVariableComposeSettings(
        weight = slot.variationWeight,
        opticalSize = slot.opticalSize,
        slant = slot.slant,
        width = slot.width,
    )
    return if (variation != null) {
        Font(
            file = file,
            weight = weight,
            style = style,
            variationSettings = variation,
        )
    } else {
        Font(file = file, weight = weight, style = style)
    }
}

@OptIn(ExperimentalTextApi::class)
internal class PlatformSlotComposeFont(
    val slot: ResolvedFontSlot,
    val fileStamp: Long = 0L,
    private val preloadedTypeface: Typeface? = null,
) : AndroidFont(FontLoadingStrategy.Blocking, PlatformSlotTypefaceLoader, FontVariation.Settings()) {
    override val weight: FontWeight = FontWeight(slot.slotWeight)
    override val style: FontStyle = if (slot.isItalic) FontStyle.Italic else FontStyle.Normal

    internal fun resolveTypeface(context: Context): Typeface? =
        preloadedTypeface ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            buildPlatformSlotTypeface(context, slot)
        } else {
            null
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlatformSlotComposeFont) return false
        return slot == other.slot && fileStamp == other.fileStamp
    }

    override fun hashCode(): Int {
        var result = slot.hashCode()
        result = 31 * result + fileStamp.hashCode()
        return result
    }
}

private object PlatformSlotTypefaceLoader : AndroidFont.TypefaceLoader {
    override fun loadBlocking(context: Context, font: AndroidFont): Typeface? =
        (font as? PlatformSlotComposeFont)?.resolveTypeface(context)

    override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface? =
        loadBlocking(context, font)
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildPlatformSlotTypeface(
    context: Context,
    slot: ResolvedFontSlot,
): Typeface? = runCatching {
    val appCtx = context.applicationContext ?: context
    val slant = if (slot.isItalic) {
        PlatformFontStyle.FONT_SLANT_ITALIC
    } else {
        PlatformFontStyle.FONT_SLANT_UPRIGHT
    }
    if (slot.resId != 0) {
        val builder = PlatformFont.Builder(appCtx.resources, slot.resId)
            .setWeight(slot.slotWeight)
            .setSlant(slant)
        val varSettings = buildFontVariationSettingsString(
            weight = slot.variationWeight,
            opticalSize = slot.opticalSize,
            slant = slot.slant,
            width = slot.width,
        )
        if (varSettings.isNotEmpty()) {
            builder.setFontVariationSettings(varSettings)
        }
        val platformFont = builder.build()
        Typeface.CustomFallbackBuilder(PlatformFontFamily.Builder(platformFont).build())
            .setStyle(PlatformFontStyle(slot.slotWeight, slant))
            .build()
    } else {
        val file = slot.file?.takeIf { it.isFile } ?: return@runCatching null
        val platformFont = buildCustomPlatformFont(
            file = file,
            slotWeight = slot.slotWeight,
            slant = slant,
            variationWeight = slot.variationWeight,
            width = slot.width,
        )
        Typeface.CustomFallbackBuilder(PlatformFontFamily.Builder(platformFont).build())
            .setStyle(PlatformFontStyle(slot.slotWeight, slant))
            .build()
    }
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildVariableResourceComposeFontFamily(
    context: Context,
    src: EInkFontSource.VariableResources,
    effectiveWeight: EInkFontWeight,
    effectiveWidthPercent: Int?,
): FontFamily? = runCatching {
    val slots = resolveVariableResourceSlots(src, effectiveWeight, effectiveWidthPercent)
    val fonts = ArrayList<Font>(slots.size)
    for (slot in slots) {
        val preloaded = buildPlatformSlotTypeface(context, slot) ?: return@runCatching null
        fonts += PlatformSlotComposeFont(
            slot = slot,
            preloadedTypeface = preloaded,
        )
    }
    if (fonts.isEmpty()) null else FontFamily(fonts)
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildCustomComposeFontFamily(
    context: Context,
    src: EInkFontSource.CustomFiles,
    effectiveWeight: EInkFontWeight,
    effectiveWidthPercent: Int?,
): FontFamily? = runCatching {
    if (!src.regularFile.isFile && src.mediumFile?.isFile != true && src.semiBoldFile?.isFile != true) return@runCatching null
    val slots = resolveCustomFileSlots(
        src = src,
        effectiveWeight = effectiveWeight,
        requireExistingFiles = true,
        preferredWidthPercent = effectiveWidthPercent,
    )
    if (slots.isEmpty()) return@runCatching null
    val fonts = ArrayList<Font>(slots.size)
    for (slot in slots) {
        val preloaded = buildPlatformSlotTypeface(context, slot) ?: continue
        fonts += PlatformSlotComposeFont(
            slot = slot,
            fileStamp = src.fileStamp,
            preloadedTypeface = preloaded,
        )
    }
    if (fonts.isEmpty()) null else FontFamily(fonts)
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.Q)
private fun buildCustomPlatformFont(
    file: File,
    slotWeight: Int,
    slant: Int,
    variationWeight: Int?,
    width: Float? = null,
): PlatformFont {
    val builder = PlatformFont.Builder(file)
        .setWeight(slotWeight)
        .setSlant(slant)
    val varSettings = buildFontVariationSettingsString(
        weight = variationWeight,
        width = width,
    )
    if (varSettings.isNotEmpty()) {
        builder.setFontVariationSettings(varSettings)
    }
    return builder.build()
}

@OptIn(ExperimentalTextApi::class)
private fun buildVariableComposeSettings(
    weight: Int? = null,
    opticalSize: Float? = null,
    slant: Float? = null,
    width: Float? = null,
): FontVariation.Settings? {
    val settings = ArrayList<FontVariation.Setting>(4)
    if (weight != null) {
        settings += FontVariation.weight(weight)
    }
    val opsz = opticalSize?.takeIf { it.isFinite() && it > 0f }
    if (opsz != null) {
        settings += FontVariation.Setting("opsz", opsz)
    }
    val wdth = width?.takeIf { it.isFinite() && it > 0f }
    if (wdth != null) {
        settings += FontVariation.Setting("wdth", wdth)
    }
    val slnt = slant?.takeIf { it.isFinite() && it != 0f }
    if (slnt != null) {
        settings += FontVariation.Setting("slnt", slnt)
    }
    return if (settings.isEmpty()) null else FontVariation.Settings(*settings.toTypedArray())
}

private fun formatVariationFloat(value: Float): String {
    val raw = if (value == value.toInt().toFloat()) {
        value.toInt().toString()
    } else {
        String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
    }
    return if (raw == "-0") "0" else raw
}

internal fun buildFontVariationSettingsString(
    weight: Int? = null,
    opticalSize: Float? = null,
    slant: Float? = null,
    width: Float? = null,
): String {
    val parts = ArrayList<String>(4)
    if (weight != null) {
        parts += "'wght' $weight"
    }
    val opsz = opticalSize?.takeIf { it.isFinite() && it > 0f }
    if (opsz != null) {
        parts += "'opsz' ${formatVariationFloat(opsz)}"
    }
    val wdth = width?.takeIf { it.isFinite() && it > 0f }
    if (wdth != null) {
        parts += "'wdth' ${formatVariationFloat(wdth)}"
    }
    val slnt = slant?.takeIf { it.isFinite() && it != 0f }
    if (slnt != null) {
        parts += "'slnt' ${formatVariationFloat(slnt)}"
    }
    return parts.joinToString(", ")
}

internal fun resolveAndroidTypefaceOrNullImpl(
    family: EInkFontFamily,
    context: Context?,
    preferredWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    styleFlags: Int = Typeface.NORMAL,
    preferredWidthPercent: Int? = null,
): Typeface? {
    val isBold = (styleFlags and 1) != 0
    val isItalic = (styleFlags and 2) != 0
    val cleanFlags = when {
        isBold && isItalic -> Typeface.BOLD_ITALIC
        isBold -> Typeface.BOLD
        isItalic -> Typeface.ITALIC
        else -> Typeface.NORMAL
    }
    val effective = family.effectiveWeight(preferredWeight)
    val effectiveWidth = family.effectiveWidthPercent(preferredWidthPercent)
    val fallbackBase = when (family.category) {
        EInkFontCategory.SERIF -> Typeface.SERIF
        EInkFontCategory.SANS -> Typeface.SANS_SERIF
        EInkFontCategory.MONO -> Typeface.MONOSPACE
    }

    val resolved: Typeface? = when (val src = family.source) {
        is EInkFontSource.System -> {
            val spec = resolveSystemTypefaceSpec(src.category, effective, isBold, isItalic)
            val systemBase = when (spec.category) {
                EInkFontCategory.SERIF -> Typeface.SERIF
                EInkFontCategory.SANS -> Typeface.SANS_SERIF
                EInkFontCategory.MONO -> Typeface.MONOSPACE
            }
            if (spec.useMediumWeight) {
                runCatching {
                    Typeface.create(Typeface.SANS_SERIF, EInkFontWeight.MEDIUM.cssWeight, isItalic)
                }.getOrNull() ?: run {
                    val medBase = runCatching { Typeface.create("sans-serif-medium", Typeface.NORMAL) }.getOrNull()
                    if (medBase != null && isItalic) {
                        runCatching { Typeface.create(medBase, Typeface.ITALIC) }.getOrNull() ?: medBase
                    } else {
                        medBase
                    }
                }
            } else {
                runCatching { Typeface.create(systemBase, spec.cleanFlags) }.getOrNull()
            }
        }

        is EInkFontSource.StaticResources -> {
            val appCtx = context?.applicationContext ?: context
            if (appCtx == null) {
                null
            } else {
                val chosen = selectStaticResource(src, effective, isBold, isItalic)
                val loaded = runCatching { ResourcesCompat.getFont(appCtx, chosen.resId) }.getOrNull()
                applyMissingStyleIfNeeded(loaded, chosen.missingStyleFlags)
            }
        }

        is EInkFontSource.VariableResources -> {
            val appCtx = context?.applicationContext ?: context
            if (appCtx == null) {
                null
            } else {
                val spec = resolveVariableResourceSpec(src, effective, isBold, isItalic, effectiveWidth)
                val built = buildVariableResourceTypeface(appCtx, spec)
                    ?: runCatching { ResourcesCompat.getFont(appCtx, spec.resId) }.getOrNull()
                applyMissingStyleIfNeeded(built, spec.missingStyleFlags)
            }
        }

        is EInkFontSource.CustomFiles -> {
            val chosen = selectCustomFile(src, effective, isBold, isItalic)
            if (!chosen.file.isFile) {
                null
            } else {
                val varSettings = resolveCustomFileVariationSettings(
                    chosen = chosen,
                    effectiveWeight = effective,
                    effectiveWidthPercent = effectiveWidth,
                    isBold = isBold,
                )
                val built = if (varSettings.isNotEmpty()) {
                    runCatching {
                        Typeface.Builder(chosen.file)
                            .setFontVariationSettings(varSettings)
                            .build()
                    }.getOrNull() ?: runCatching { Typeface.createFromFile(chosen.file) }.getOrNull()
                } else {
                    runCatching { Typeface.createFromFile(chosen.file) }.getOrNull()
                }
                applyMissingStyleIfNeeded(built, chosen.missingStyleFlags)
            }
        }
    }

    return resolved ?: runCatching { Typeface.create(fallbackBase, cleanFlags) }.getOrNull() ?: fallbackBase
}

internal fun resolveCustomFileVariationSettings(
    chosen: ChosenCustomFile,
    effectiveWeight: EInkFontWeight,
    effectiveWidthPercent: Int?,
    isBold: Boolean,
): String {
    val targetWght = if (chosen.isVariable) {
        if (isBold) {
            resolveVariableBoldWeight(effectiveWeight, chosen.minWeight, chosen.maxWeight)
        } else {
            effectiveWeight.cssWeight.coerceIn(chosen.minWeight, chosen.maxWeight)
        }
    } else {
        null
    }
    val targetWdth = if (chosen.isVariableWdth) {
        chosen.widthRange?.effectivePercent(effectiveWidthPercent)?.toFloat()
    } else {
        null
    }
    return buildFontVariationSettingsString(
        weight = targetWght,
        width = targetWdth,
    )
}

internal fun selectStaticResource(
    src: EInkFontSource.StaticResources,
    effective: EInkFontWeight,
    isBold: Boolean,
    isItalic: Boolean,
): ChosenStaticRes {
    val semiDesired = effective == EInkFontWeight.SEMIBOLD
    val mediumDesired = effective == EInkFontWeight.MEDIUM
    return when {
        isBold && isItalic -> when {
            src.boldItalicRes != 0 -> ChosenStaticRes(src.boldItalicRes, Typeface.NORMAL)
            src.boldRes != 0 -> ChosenStaticRes(src.boldRes, Typeface.ITALIC)
            src.italicRes != 0 -> ChosenStaticRes(src.italicRes, Typeface.BOLD)
            else -> ChosenStaticRes(src.regularRes, Typeface.BOLD_ITALIC)
        }
        isBold -> when {
            src.boldRes != 0 -> ChosenStaticRes(src.boldRes, Typeface.NORMAL)
            else -> ChosenStaticRes(src.regularRes, Typeface.BOLD)
        }
        isItalic -> when {
            semiDesired && src.semiBoldItalicRes != 0 -> ChosenStaticRes(src.semiBoldItalicRes, Typeface.NORMAL)
            (mediumDesired || semiDesired) && src.mediumItalicRes != 0 -> ChosenStaticRes(src.mediumItalicRes, Typeface.NORMAL)
            src.italicRes != 0 -> ChosenStaticRes(src.italicRes, Typeface.NORMAL)
            semiDesired && src.semiBoldRes != 0 -> ChosenStaticRes(src.semiBoldRes, Typeface.ITALIC)
            (mediumDesired || semiDesired) && src.mediumRes != 0 -> ChosenStaticRes(src.mediumRes, Typeface.ITALIC)
            else -> ChosenStaticRes(src.regularRes, Typeface.ITALIC)
        }
        semiDesired && src.semiBoldRes != 0 -> ChosenStaticRes(src.semiBoldRes, Typeface.NORMAL)
        (mediumDesired || semiDesired) && src.mediumRes != 0 -> ChosenStaticRes(src.mediumRes, Typeface.NORMAL)
        else -> ChosenStaticRes(src.regularRes, Typeface.NORMAL)
    }
}

internal fun selectCustomFile(
    src: EInkFontSource.CustomFiles,
    effective: EInkFontWeight,
    isBold: Boolean,
    isItalic: Boolean,
): ChosenCustomFile {
    val semiDesired = effective == EInkFontWeight.SEMIBOLD
    val mediumDesired = effective == EInkFontWeight.MEDIUM
    fun uprightChoice(file: File, isVarWght: Boolean, missingFlags: Int): ChosenCustomFile {
        val supportsWdth = src.isVariableWdthUpright && (!src.isVariableUpright || file == src.regularFile)
        return ChosenCustomFile(
            file = file,
            isVariable = isVarWght,
            minWeight = src.uprightMinWeight,
            maxWeight = src.uprightMaxWeight,
            missingStyleFlags = missingFlags,
            isVariableWdth = supportsWdth,
            widthRange = if (supportsWdth) src.uprightWidthRange else null,
        )
    }
    fun italicChoice(file: File, isVarWght: Boolean, missingFlags: Int): ChosenCustomFile {
        val supportsWdth = src.isVariableWdthItalic && (!src.isVariableItalic || file == src.italicFile)
        return ChosenCustomFile(
            file = file,
            isVariable = isVarWght,
            minWeight = src.italicMinWeight,
            maxWeight = src.italicMaxWeight,
            missingStyleFlags = missingFlags,
            isVariableWdth = supportsWdth,
            widthRange = if (supportsWdth) src.italicWidthRange else null,
        )
    }
    return when {
        isBold && isItalic -> when {
            src.boldItalicFile != null -> italicChoice(
                file = src.boldItalicFile,
                isVarWght = src.isVariableItalic && src.boldItalicFile == src.italicFile,
                missingFlags = Typeface.NORMAL,
            )
            src.italicFile != null && src.isVariableItalic -> italicChoice(
                file = src.italicFile,
                isVarWght = true,
                missingFlags = Typeface.NORMAL,
            )
            src.boldFile != null -> uprightChoice(
                file = src.boldFile,
                isVarWght = src.isVariableUpright && src.boldFile == src.regularFile,
                missingFlags = Typeface.ITALIC,
            )
            src.italicFile != null -> italicChoice(
                file = src.italicFile,
                isVarWght = false,
                missingFlags = Typeface.BOLD,
            )
            else -> uprightChoice(
                file = src.regularFile,
                isVarWght = src.isVariableUpright,
                missingFlags = if (src.isVariableUpright) Typeface.ITALIC else Typeface.BOLD_ITALIC,
            )
        }
        isBold -> when {
            src.boldFile != null -> uprightChoice(
                file = src.boldFile,
                isVarWght = src.isVariableUpright && src.boldFile == src.regularFile,
                missingFlags = Typeface.NORMAL,
            )
            else -> uprightChoice(
                file = src.regularFile,
                isVarWght = src.isVariableUpright,
                missingFlags = if (src.isVariableUpright) Typeface.NORMAL else Typeface.BOLD,
            )
        }
        isItalic -> when {
            semiDesired && src.semiBoldItalicFile != null -> italicChoice(
                file = src.semiBoldItalicFile,
                isVarWght = false,
                missingFlags = Typeface.NORMAL,
            )
            (mediumDesired || semiDesired) && src.mediumItalicFile != null -> italicChoice(
                file = src.mediumItalicFile,
                isVarWght = false,
                missingFlags = Typeface.NORMAL,
            )
            src.italicFile != null -> italicChoice(
                file = src.italicFile,
                isVarWght = src.isVariableItalic,
                missingFlags = Typeface.NORMAL,
            )
            semiDesired && src.semiBoldFile != null -> uprightChoice(
                file = src.semiBoldFile,
                isVarWght = false,
                missingFlags = Typeface.ITALIC,
            )
            (mediumDesired || semiDesired) && src.mediumFile != null -> uprightChoice(
                file = src.mediumFile,
                isVarWght = false,
                missingFlags = Typeface.ITALIC,
            )
            else -> uprightChoice(
                file = src.regularFile,
                isVarWght = src.isVariableUpright,
                missingFlags = Typeface.ITALIC,
            )
        }
        semiDesired && src.semiBoldFile != null -> uprightChoice(
            file = src.semiBoldFile,
            isVarWght = false,
            missingFlags = Typeface.NORMAL,
        )
        (mediumDesired || semiDesired) && src.mediumFile != null -> uprightChoice(
            file = src.mediumFile,
            isVarWght = false,
            missingFlags = Typeface.NORMAL,
        )
        else -> uprightChoice(
            file = src.regularFile,
            isVarWght = src.isVariableUpright,
            missingFlags = Typeface.NORMAL,
        )
    }
}

private fun applyMissingStyleIfNeeded(base: Typeface?, missingFlags: Int): Typeface? {
    if (base == null || missingFlags == Typeface.NORMAL) return base
    return runCatching { Typeface.create(base, missingFlags) }.getOrNull() ?: base
}

private fun buildVariableResourceTypeface(
    context: Context,
    spec: ResolvedVariableTypefaceSpec,
): Typeface? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val platformSlant = if (spec.isItalic) {
            PlatformFontStyle.FONT_SLANT_ITALIC
        } else {
            PlatformFontStyle.FONT_SLANT_UPRIGHT
        }
        val builtApi29 = runCatching {
            val font = PlatformFont.Builder(context.resources, spec.resId)
                .setWeight(spec.targetWeight)
                .setSlant(platformSlant)
                .setFontVariationSettings(spec.variationSettings)
                .build()
            Typeface.CustomFallbackBuilder(PlatformFontFamily.Builder(font).build())
                .setStyle(PlatformFontStyle(spec.targetWeight, platformSlant))
                .build()
        }.getOrNull()
        if (builtApi29 != null) return builtApi29
    }
    return runCatching {
        val tv = TypedValue()
        context.resources.getValue(spec.resId, tv, true)
        val assetPath = tv.string?.toString()?.takeIf { it.isNotBlank() } ?: return@runCatching null
        Typeface.Builder(context.assets, assetPath)
            .setWeight(spec.targetWeight)
            .setItalic(spec.isItalic)
            .setFontVariationSettings(spec.variationSettings)
            .build()
    }.getOrNull()
}
