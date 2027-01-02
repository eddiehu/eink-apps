package com.epod.eink.ui.font

import android.graphics.Typeface
import androidx.annotation.FontRes
import java.io.File
import java.util.Locale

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

internal data class ChosenCustomFile(
    val file: File,
    val isVariable: Boolean,
    val minWeight: Int,
    val maxWeight: Int,
    val missingStyleFlags: Int,
    val isVariableWdth: Boolean = false,
    val widthRange: EInkFontWidthRange? = null,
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
