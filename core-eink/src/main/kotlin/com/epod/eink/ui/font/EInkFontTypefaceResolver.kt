package com.epod.eink.ui.font

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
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

    is EInkFontSource.StaticResources -> buildStaticResourcesComposeFontFamily(source, effective)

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

private fun buildStaticResourcesComposeFontFamily(
    source: EInkFontSource.StaticResources,
    effective: EInkFontWeight,
): FontFamily {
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
    return FontFamily(fonts)
}
