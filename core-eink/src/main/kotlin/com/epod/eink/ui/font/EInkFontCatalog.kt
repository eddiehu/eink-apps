package com.epod.eink.ui.font

import com.epod.eink.R
import java.util.Locale

data class EInkFontSection(
    val title: String,
    val fonts: List<EInkFontFamily>,
)

object EInkFontCatalog {
    const val DEFAULT_UI_FONT_ID = "lato"
    const val DEFAULT_READING_FONT_ID = "literata"
    const val DEFAULT_READING_SANS_ID = "lato"
    const val DEFAULT_READING_MONO_ID = "hack"

    private val NOTO_SERIF_WIDTH_RANGE: EInkFontWidthRange? =
        EInkFontWidthRange.fromAxisBounds(62.5f, 100f, 100f)
    private val ROBOTO_WIDTH_RANGE: EInkFontWidthRange? =
        EInkFontWidthRange.fromAxisBounds(75f, 100f, 100f)

    val selectableCategories: List<EInkFontCategory> = listOf(
        EInkFontCategory.SERIF,
        EInkFontCategory.SANS,
    )

    val bundledFonts: List<EInkFontFamily> = listOf(
        // Serif (6)
        EInkFontFamily(
            id = "bitter",
            displayName = "Bitter",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.bitter_vf,
                italicVfRes = R.font.bitter_italic_vf,
                minWeight = 100,
                maxWeight = 900,
                supportsMedium = true,
                supportsSemiBold = true,
            ),
        ),
        EInkFontFamily(
            id = "literata",
            displayName = "Literata",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.literata_vf,
                italicVfRes = R.font.literata_italic_vf,
                minWeight = 200,
                maxWeight = 900,
                supportsMedium = true,
                supportsSemiBold = true,
                opticalSize = 15f,
            ),
        ),
        EInkFontFamily(
            id = "noto_serif",
            displayName = "Noto Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            widthRange = NOTO_SERIF_WIDTH_RANGE,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.noto_serif_vf,
                italicVfRes = R.font.noto_serif_italic_vf,
                minWeight = 100,
                maxWeight = 900,
                supportsMedium = true,
                supportsSemiBold = true,
                widthRange = NOTO_SERIF_WIDTH_RANGE,
            ),
        ),
        EInkFontFamily(
            id = "pt_serif",
            displayName = "PT Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = false,
            supportsSemiBold = false,
            source = EInkFontSource.StaticResources(
                regularRes = R.font.pt_serif_regular,
                italicRes = R.font.pt_serif_italic,
                boldRes = R.font.pt_serif_bold,
                boldItalicRes = R.font.pt_serif_bold_italic,
            ),
        ),
        EInkFontFamily(
            id = "vollkorn",
            displayName = "Vollkorn",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.vollkorn_vf,
                italicVfRes = R.font.vollkorn_italic_vf,
                minWeight = 400,
                maxWeight = 900,
                supportsMedium = true,
                supportsSemiBold = true,
            ),
        ),
        EInkFontFamily(
            id = "system_serif",
            displayName = "System Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = false,
            supportsSemiBold = false,
            source = EInkFontSource.System(EInkFontCategory.SERIF),
        ),

        // Sans (6)
        EInkFontFamily(
            id = "atkinson_hyperlegible_next",
            displayName = "Atkinson Hyperlegible Next",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.atkinson_hyperlegible_next_vf,
                italicVfRes = R.font.atkinson_hyperlegible_next_italic_vf,
                minWeight = 200,
                maxWeight = 800,
                supportsMedium = true,
                supportsSemiBold = true,
            ),
        ),
        EInkFontFamily(
            id = "inter",
            displayName = "Inter",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.inter_vf,
                italicVfRes = R.font.inter_italic_vf,
                minWeight = 100,
                maxWeight = 900,
                supportsMedium = true,
                supportsSemiBold = true,
                opticalSize = 15f,
            ),
        ),
        EInkFontFamily(
            id = "jost",
            displayName = "Jost",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.jost_vf,
                italicVfRes = R.font.jost_italic_vf,
                minWeight = 100,
                maxWeight = 900,
                supportsMedium = true,
                supportsSemiBold = true,
            ),
        ),
        EInkFontFamily(
            id = "lato",
            displayName = "Lato",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = false,
            source = EInkFontSource.StaticResources(
                regularRes = R.font.lato_regular,
                italicRes = R.font.lato_italic,
                boldRes = R.font.lato_bold,
                boldItalicRes = R.font.lato_bold_italic,
            ),
        ),
        EInkFontFamily(
            id = "roboto",
            displayName = "Roboto",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            supportsSemiBold = true,
            widthRange = ROBOTO_WIDTH_RANGE,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.roboto_vf,
                italicVfRes = R.font.roboto_italic_vf,
                minWeight = 100,
                maxWeight = 900,
                supportsMedium = true,
                supportsSemiBold = true,
                widthRange = ROBOTO_WIDTH_RANGE,
            ),
        ),
        EInkFontFamily(
            id = "system_sans",
            displayName = "System Sans",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.System(EInkFontCategory.SANS),
        ),

        // Mono (2)
        EInkFontFamily(
            id = "hack",
            displayName = "Hack",
            category = EInkFontCategory.MONO,
            isUserFont = false,
            supportsMedium = false,
            source = EInkFontSource.StaticResources(
                regularRes = R.font.hack_regular,
                italicRes = R.font.hack_italic,
                boldRes = R.font.hack_bold,
                boldItalicRes = R.font.hack_bold_italic,
            ),
        ),
        EInkFontFamily(
            id = "system_mono",
            displayName = "System Mono",
            category = EInkFontCategory.MONO,
            isUserFont = false,
            supportsMedium = false,
            source = EInkFontSource.System(EInkFontCategory.MONO),
        ),
    )

    private val bundledById: Map<String, EInkFontFamily> = bundledFonts.associateBy { it.id }

    private val alphabeticalComparator =
        compareBy<EInkFontFamily> { it.displayName.lowercase(Locale.ROOT) }.thenBy { it.id }

    private val bundledComparator =
        compareBy<EInkFontFamily> { it.source is EInkFontSource.System }
            .then(alphabeticalComparator)

    fun findById(
        fontId: String,
        userFonts: List<EInkFontFamily> = emptyList(),
    ): EInkFontFamily? {
        val cleaned = fontId.trim()
        if (cleaned.isEmpty()) return null
        return userFonts.firstOrNull { it.id == cleaned } ?: bundledById[cleaned]
    }

    fun resolveOrFallback(
        fontId: String,
        userFonts: List<EInkFontFamily> = emptyList(),
        fallbackId: String = DEFAULT_UI_FONT_ID,
    ): EInkFontFamily =
        findById(fontId, userFonts)
            ?: bundledById[fallbackId]
            ?: bundledById[DEFAULT_UI_FONT_ID]
            ?: bundledFonts.first()

    fun resolveSelectableOrFallback(
        fontId: String,
        userFonts: List<EInkFontFamily> = emptyList(),
        fallbackId: String = DEFAULT_UI_FONT_ID,
    ): EInkFontFamily {
        val resolved = findById(fontId, userFonts)
        if (resolved != null && (resolved.isUserFont || resolved.category != EInkFontCategory.MONO)) {
            return resolved
        }
        return bundledById[fallbackId]?.takeIf { it.category != EInkFontCategory.MONO }
            ?: bundledById[DEFAULT_UI_FONT_ID]
            ?: bundledFonts.first()
    }

    fun selectableCategoryFor(family: EInkFontFamily): EInkFontCategory =
        if (family.category == EInkFontCategory.SERIF) EInkFontCategory.SERIF else EInkFontCategory.SANS

    fun fontsForCategory(
        category: EInkFontCategory,
        userFonts: List<EInkFontFamily> = emptyList(),
    ): List<EInkFontFamily> {
        val sortedUser = userFonts
            .filter { userFont ->
                if (category == EInkFontCategory.SANS) {
                    userFont.category == EInkFontCategory.SANS || userFont.category == EInkFontCategory.MONO
                } else {
                    userFont.category == category
                }
            }
            .sortedWith(alphabeticalComparator)
        val sortedBundled = bundledFonts
            .filter { it.category == category }
            .sortedWith(bundledComparator)
        return sortedUser + sortedBundled
    }

    fun groupedSelectableFontSections(
        userFonts: List<EInkFontFamily> = emptyList(),
    ): List<EInkFontSection> {
        val sections = ArrayList<EInkFontSection>(3)
        if (userFonts.isNotEmpty()) {
            sections += EInkFontSection(
                title = "USER",
                fonts = userFonts.sortedWith(alphabeticalComparator),
            )
        }
        sections += EInkFontSection(
            title = "SERIF",
            fonts = bundledFonts
                .filter { it.category == EInkFontCategory.SERIF }
                .sortedWith(bundledComparator),
        )
        sections += EInkFontSection(
            title = "SANS",
            fonts = bundledFonts
                .filter { it.category == EInkFontCategory.SANS }
                .sortedWith(bundledComparator),
        )
        return sections
    }
}
