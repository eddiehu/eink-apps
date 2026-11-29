package com.epod.eink.ui.font

import com.epod.eink.R
import java.util.Locale

object EInkFontCatalog {
    const val DEFAULT_UI_FONT_ID = "lato"
    const val DEFAULT_READING_FONT_ID = "literata"
    const val DEFAULT_READING_SANS_ID = "noto_sans"
    const val DEFAULT_READING_MONO_ID = "hack"

    val bundledFonts: List<EInkFontFamily> = listOf(
        // Serif (6)
        EInkFontFamily(
            id = "alegreya",
            displayName = "Alegreya",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.alegreya_vf,
                italicVfRes = R.font.alegreya_italic_vf,
                minWeight = 400,
                maxWeight = 900,
                supportsMedium = true,
            ),
        ),
        EInkFontFamily(
            id = "bitter",
            displayName = "Bitter",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.bitter_vf,
                italicVfRes = R.font.bitter_italic_vf,
                minWeight = 100,
                maxWeight = 900,
                supportsMedium = true,
            ),
        ),
        EInkFontFamily(
            id = "gelasio",
            displayName = "Gelasio",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.gelasio_vf,
                italicVfRes = R.font.gelasio_italic_vf,
                minWeight = 400,
                maxWeight = 700,
                supportsMedium = true,
            ),
        ),
        EInkFontFamily(
            id = "literata",
            displayName = "Literata",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.literata_vf,
                italicVfRes = R.font.literata_italic_vf,
                minWeight = 200,
                maxWeight = 900,
                supportsMedium = true,
                opticalSize = 15f,
            ),
        ),
        EInkFontFamily(
            id = "pt_serif",
            displayName = "PT Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = false,
            supportsMedium = false,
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
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.vollkorn_vf,
                italicVfRes = R.font.vollkorn_italic_vf,
                minWeight = 400,
                maxWeight = 900,
                supportsMedium = true,
            ),
        ),

        // Sans (6)
        EInkFontFamily(
            id = "atkinson_hyperlegible",
            displayName = "Atkinson Hyperlegible",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.atkinson_hyperlegible_vf,
                italicVfRes = R.font.atkinson_hyperlegible_italic_vf,
                minWeight = 200,
                maxWeight = 800,
                supportsMedium = true,
            ),
        ),
        EInkFontFamily(
            id = "fira_sans",
            displayName = "Fira Sans",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.StaticResources(
                regularRes = R.font.fira_sans_regular,
                italicRes = R.font.fira_sans_italic,
                mediumRes = R.font.fira_sans_medium,
                mediumItalicRes = R.font.fira_sans_medium_italic,
                boldRes = R.font.fira_sans_bold,
                boldItalicRes = R.font.fira_sans_bold_italic,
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
            id = "noto_sans",
            displayName = "Noto Sans",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = false,
            source = EInkFontSource.StaticResources(
                regularRes = R.font.noto_sans_regular,
                italicRes = R.font.noto_sans_italic,
                boldRes = R.font.noto_sans_bold,
                boldItalicRes = R.font.noto_sans_bold_italic,
            ),
        ),
        EInkFontFamily(
            id = "pt_sans",
            displayName = "PT Sans",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = false,
            source = EInkFontSource.StaticResources(
                regularRes = R.font.pt_sans_regular,
                italicRes = R.font.pt_sans_italic,
                boldRes = R.font.pt_sans_bold,
                boldItalicRes = R.font.pt_sans_bold_italic,
            ),
        ),
        EInkFontFamily(
            id = "roboto_flex",
            displayName = "Roboto Flex",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.VariableResources(
                uprightVfRes = R.font.roboto_flex_vf,
                italicVfRes = 0,
                minWeight = 100,
                maxWeight = 1000,
                supportsMedium = true,
                opticalSize = 15f,
                italicSlant = -10f,
            ),
        ),

        // Mono (1)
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
    )

    private val bundledById: Map<String, EInkFontFamily> = bundledFonts.associateBy { it.id }

    private val alphabeticalComparator =
        compareBy<EInkFontFamily> { it.displayName.lowercase(Locale.ROOT) }.thenBy { it.id }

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

    fun fontsForCategory(
        category: EInkFontCategory,
        userFonts: List<EInkFontFamily> = emptyList(),
    ): List<EInkFontFamily> {
        val sortedUser = userFonts
            .filter { it.category == category }
            .sortedWith(alphabeticalComparator)
        val sortedBundled = bundledFonts
            .filter { it.category == category }
            .sortedWith(alphabeticalComparator)
        return sortedUser + sortedBundled
    }
}
