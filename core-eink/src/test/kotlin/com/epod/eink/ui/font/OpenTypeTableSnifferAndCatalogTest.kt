package com.epod.eink.ui.font

import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.ResourceFont
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.components.shouldShowCompactFontWeightToggle
import com.epod.eink.ui.theme.buildEInkTypography
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenTypeTableSnifferAndCatalogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        clearComposeFontCacheForTest()
    }

    @Test
    fun sniffer_classifiesMonoViaFixedPitchPanoseAndNameTokens() {
        val fixedPitchBytes = buildMinimalSfnt(
            family1 = "Unnamed Font",
            subfamily2 = "Regular",
            isFixedPitch = 1L,
        )
        val fixedResult = OpenTypeTableSniffer.sniffBytes(fixedPitchBytes, File("a.ttf"))
        assertNotNull(fixedResult)
        assertEquals(EInkFontCategory.MONO, fixedResult!!.category)

        val panoseMonoBytes = buildMinimalSfnt(
            family1 = "Grid Type",
            subfamily2 = "Regular",
            panose = byteArrayOf(2, 0, 5, 9, 0, 0, 0, 0, 0, 0),
        )
        assertEquals(
            EInkFontCategory.MONO,
            OpenTypeTableSniffer.sniffBytes(panoseMonoBytes, File("b.ttf"))!!.category,
        )

        for (tokenName in listOf(
            "My Mono",
            "Simple Monospace",
            "Dev Code",
            "Term Console",
            "Old Typewriter",
            "Fake Courier",
        )) {
            val tokenBytes = buildMinimalSfnt(family1 = tokenName, subfamily2 = "Regular")
            assertEquals(
                "Expected MONO for '$tokenName'",
                EInkFontCategory.MONO,
                OpenTypeTableSniffer.sniffBytes(tokenBytes, File("t.ttf"))!!.category,
            )
        }
    }

    @Test
    fun sniffer_classifiesSerifAndSansViaFamilyClassPanoseAndNameHeuristics() {
        for (highClass in listOf(1, 2, 3, 4, 5, 7)) {
            val bytes = buildMinimalSfnt(
                family1 = "Neutral Specimen",
                sFamilyClass = highClass shl 8,
            )
            assertEquals(
                "Expected SERIF for sFamilyClass=$highClass",
                EInkFontCategory.SERIF,
                OpenTypeTableSniffer.sniffBytes(bytes)!!.category,
            )
        }

        val familyClassSans = buildMinimalSfnt(
            family1 = "Neutral Specimen",
            sFamilyClass = 8 shl 8,
        )
        assertEquals(EInkFontCategory.SANS, OpenTypeTableSniffer.sniffBytes(familyClassSans)!!.category)

        for (serifStyle in 11..13) {
            val bytes = buildMinimalSfnt(
                family1 = "Neutral Specimen",
                panose = byteArrayOf(2, serifStyle.toByte(), 5, 3, 0, 0, 0, 0, 0, 0),
            )
            assertEquals(
                "Expected SANS for PANOSE bSerifStyle=$serifStyle",
                EInkFontCategory.SANS,
                OpenTypeTableSniffer.sniffBytes(bytes)!!.category,
            )
        }

        for (serifStyle in (2..10) + (14..15)) {
            val bytes = buildMinimalSfnt(
                family1 = "Neutral Specimen",
                panose = byteArrayOf(0, serifStyle.toByte(), 5, 3, 0, 0, 0, 0, 0, 0),
            )
            assertEquals(
                "Expected SERIF for PANOSE bSerifStyle=$serifStyle",
                EInkFontCategory.SERIF,
                OpenTypeTableSniffer.sniffBytes(bytes)!!.category,
            )
        }

        for (sansName in listOf("Clean Sans", "Neue Grotesk", "Atlas Grotesque", "MS Gothic", "System UI")) {
            assertEquals(
                "Expected SANS for $sansName",
                EInkFontCategory.SANS,
                OpenTypeTableSniffer.sniffBytes(buildMinimalSfnt(family1 = sansName))!!.category,
            )
        }

        for (serifName in listOf("Bookerly", "EB Garamond", "Adobe Caslon", "Charter", "Rockwell Slab")) {
            assertEquals(
                "Expected SERIF for $serifName",
                EInkFontCategory.SERIF,
                OpenTypeTableSniffer.sniffBytes(buildMinimalSfnt(family1 = serifName))!!.category,
            )
        }

        // Neutral final fallback -> SERIF
        assertEquals(
            EInkFontCategory.SERIF,
            OpenTypeTableSniffer.sniffBytes(buildMinimalSfnt(family1 = "Zeta Custom"))!!.category,
        )
    }

    @Test
    fun sniffer_supportsOtfOttoHeaderPrefersName16StripsSuffixesAndDetectsFvarMedium() {
        val otfBytes = buildMinimalSfnt(
            sfntVersion = 0x4F54544F, // OTTO
            family1 = "Bitter Thin",
            subfamily2 = "Regular",
            family16 = "Bitter",
            subfamily17 = "Thin",
            usWeightClass = 100,
            fvarWghtRange = 100f to 900f,
        )
        val otfParsed = OpenTypeTableSniffer.sniffBytes(otfBytes, File("bitter.otf"))!!
        assertEquals("Bitter", otfParsed.familyName)
        assertTrue(otfParsed.isVariableWght)
        assertEquals(100f, otfParsed.wghtMin!!, 0.01f)
        assertEquals(900f, otfParsed.wghtMax!!, 0.01f)

        val stripped = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(
                sfntVersion = 0x74727565, // "true"
                family1 = "Bookerly Bold Italic",
                subfamily2 = "Bold Italic",
                usWeightClass = 700,
                fsSelection = 0x21,
                macStyle = 0x03,
            ),
            File("bookerly_bi.ttf"),
        )!!
        assertEquals("Bookerly", stripped.familyName)
        assertTrue(stripped.isItalic)
        assertEquals(700, stripped.usWeightClass)

        // Variable font with narrow wght axis not covering 500 -> supportsMedium false
        val narrowVf = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(
                family1 = "Narrow VF",
                fvarWghtRange = 400f to 450f,
            ),
            File("narrow_vf.ttf"),
        )!!
        val groupedNarrow = OpenTypeTableSniffer.groupFontFilesIntoFamilies(listOf(narrowVf)).single()
        assertFalse(groupedNarrow.supportsMedium)
    }

    @Test
    fun sniffer_groupsMultiStyleFamilyAndRejectsCorruptInputs() {
        val dir = tempFolder.newFolder("fonts")
        val regFile = File(dir, "Bookerly-Regular.ttf")
        val medFile = File(dir, "Bookerly-Medium.ttf")
        val boldFile = File(dir, "Bookerly-Bold.ttf")
        val italFile = File(dir, "Bookerly-Italic.ttf")
        val biFile = File(dir, "Bookerly-BoldItalic.ttf")

        val parsed = listOf(
            OpenTypeTableSniffer.sniffBytes(
                buildMinimalSfnt(family1 = "Bookerly", subfamily2 = "Regular", usWeightClass = 400),
                regFile,
            )!!,
            OpenTypeTableSniffer.sniffBytes(
                buildMinimalSfnt(family1 = "Bookerly Medium", family16 = "Bookerly", subfamily17 = "Medium", usWeightClass = 500),
                medFile,
            )!!,
            OpenTypeTableSniffer.sniffBytes(
                buildMinimalSfnt(family1 = "Bookerly", subfamily2 = "Bold", usWeightClass = 700, fsSelection = 0x20),
                boldFile,
            )!!,
            OpenTypeTableSniffer.sniffBytes(
                buildMinimalSfnt(family1 = "Bookerly", subfamily2 = "Italic", usWeightClass = 400, fsSelection = 0x01),
                italFile,
            )!!,
            OpenTypeTableSniffer.sniffBytes(
                buildMinimalSfnt(family1 = "Bookerly", subfamily2 = "Bold Italic", usWeightClass = 700, fsSelection = 0x21),
                biFile,
            )!!,
        )

        val families = OpenTypeTableSniffer.groupFontFilesIntoFamilies(parsed)
        assertEquals(1, families.size)
        val family = families.single()
        assertTrue(family.id.startsWith("user_"))
        assertEquals("Bookerly", family.displayName)
        assertEquals(EInkFontCategory.SERIF, family.category)
        assertTrue(family.isUserFont)
        assertTrue(family.supportsMedium)

        val src = family.source as EInkFontSource.CustomFiles
        assertEquals(regFile, src.regularFile)
        assertEquals(medFile, src.mediumFile)
        assertEquals(boldFile, src.boldFile)
        assertEquals(italFile, src.italicFile)
        assertEquals(biFile, src.boldItalicFile)

        // Corrupt / truncated / wrong magic bytes return null safely
        assertNull(OpenTypeTableSniffer.sniffBytes(ByteArray(0)))
        assertNull(OpenTypeTableSniffer.sniffBytes(ByteArray(8)))
        assertNull(OpenTypeTableSniffer.sniffBytes("GIF89a0123456789".toByteArray()))
        assertNull(OpenTypeTableSniffer.sniffBytes("ttcf\u0000\u0001\u0000\u0000\u0000\u0000\u0000\u0001".toByteArray()))

        // SFNT_TYP1 ("typ1") is rejected consistently by both isSupportedSfntHeader and sniffBytes
        val typ1Bytes = buildMinimalSfnt(sfntVersion = 0x74797031, family1 = "Legacy Type1")
        assertFalse(OpenTypeTableSniffer.isSupportedSfntHeader(typ1Bytes.copyOf(12)))
        assertNull(OpenTypeTableSniffer.sniffBytes(typ1Bytes, File("legacy.ttf")))

        val truncatedTable = buildMinimalSfnt(family1 = "Truncated").copyOf(20)
        assertNull(OpenTypeTableSniffer.sniffBytes(truncatedTable))
    }

    @Test
    fun catalog_registers14BundledFontsSortsUserAboveBundledAndResolvesFallbacks() {
        assertEquals("lato", EInkFontCatalog.DEFAULT_UI_FONT_ID)
        assertEquals("literata", EInkFontCatalog.DEFAULT_READING_FONT_ID)
        assertEquals("lato", EInkFontCatalog.DEFAULT_READING_SANS_ID)
        assertEquals("hack", EInkFontCatalog.DEFAULT_READING_MONO_ID)

        val bundled = EInkFontCatalog.bundledFonts
        assertEquals(14, bundled.size)
        assertEquals(6, bundled.count { it.category == EInkFontCategory.SERIF })
        assertEquals(6, bundled.count { it.category == EInkFontCategory.SANS })
        assertEquals(2, bundled.count { it.category == EInkFontCategory.MONO })
        assertEquals(14, bundled.map { it.id }.toSet().size)

        // Verify static 400+700 fonts + System Serif/Mono report supportsMedium = false & supportsSemiBold = false
        for (noMedId in listOf("pt_serif", "system_serif", "lato", "hack", "system_mono")) {
            val font = EInkFontCatalog.findById(noMedId)!!
            assertFalse("Expected supportsMedium=false for $noMedId", font.supportsMedium)
            assertFalse("Expected supportsSemiBold=false for $noMedId", font.supportsSemiBold)
            assertEquals(EInkFontWeight.REGULAR, font.effectiveWeight(EInkFontWeight.MEDIUM))
            assertEquals(EInkFontWeight.REGULAR, font.effectiveWeight(EInkFontWeight.SEMIBOLD))
        }
        // Verify VFs + System Sans support Medium; only VFs support SemiBold
        val vfIds = listOf(
            "bitter",
            "literata",
            "noto_serif",
            "vollkorn",
            "atkinson_hyperlegible_next",
            "inter",
            "jost",
            "roboto",
        )
        for (vfId in vfIds) {
            val font = EInkFontCatalog.findById(vfId)!!
            assertTrue("Expected supportsMedium=true for $vfId", font.supportsMedium)
            assertTrue("Expected supportsSemiBold=true for $vfId", font.supportsSemiBold)
            assertEquals(EInkFontWeight.MEDIUM, font.effectiveWeight(EInkFontWeight.MEDIUM))
            assertEquals(EInkFontWeight.SEMIBOLD, font.effectiveWeight(EInkFontWeight.SEMIBOLD))
        }
        val sysSansFont = EInkFontCatalog.findById("system_sans")!!
        assertTrue(sysSansFont.supportsMedium)
        assertFalse(sysSansFont.supportsSemiBold)
        assertEquals(EInkFontWeight.MEDIUM, sysSansFont.effectiveWeight(EInkFontWeight.MEDIUM))
        assertEquals(EInkFontWeight.MEDIUM, sysSansFont.effectiveWeight(EInkFontWeight.SEMIBOLD))

        // Verify storage key parsing for REGULAR / MEDIUM / SEMIBOLD
        assertEquals(EInkFontWeight.REGULAR, EInkFontWeight.fromStorageKey(null))
        assertEquals(EInkFontWeight.REGULAR, EInkFontWeight.fromStorageKey("regular"))
        assertEquals(EInkFontWeight.MEDIUM, EInkFontWeight.fromStorageKey("medium"))
        assertEquals(EInkFontWeight.MEDIUM, EInkFontWeight.fromStorageKey("med"))
        assertEquals(EInkFontWeight.MEDIUM, EInkFontWeight.fromStorageKey("500"))
        assertEquals(EInkFontWeight.SEMIBOLD, EInkFontWeight.fromStorageKey("semibold"))
        assertEquals(EInkFontWeight.SEMIBOLD, EInkFontWeight.fromStorageKey("semi"))
        assertEquals(EInkFontWeight.SEMIBOLD, EInkFontWeight.fromStorageKey("600"))
        assertEquals(EInkFontWeight.SEMIBOLD, EInkFontWeight.fromStorageKey("  SemiBold  "))

        // Verify opsz and wdth ranges on bundled variable fonts and variation formatting
        val expectedOpsz = mapOf("literata" to 15f, "inter" to 15f)
        val expectedWidthRanges = mapOf(
            "noto_serif" to EInkFontWidthRange(65, 100, 100),
            "roboto" to EInkFontWidthRange(75, 100, 100),
        )
        for (font in bundled) {
            val expectedRange = expectedWidthRanges[font.id]
            assertEquals("Unexpected family widthRange for ${font.id}", expectedRange, font.widthRange)
            assertEquals(expectedRange != null, font.supportsWidth)
            val src = font.source
            if (src is EInkFontSource.VariableResources) {
                val opsz = expectedOpsz[font.id]
                if (opsz != null) {
                    assertEquals("Expected opticalSize=$opsz for ${font.id}", opsz, src.opticalSize!!, 0.01f)
                } else {
                    assertNull("Expected null opticalSize for ${font.id}", src.opticalSize)
                }
                assertEquals("Unexpected source widthRange for ${font.id}", expectedRange, src.widthRange)
            }
        }

        assertEquals("'wght' 500", buildFontVariationSettingsString(weight = 500))
        assertEquals("'wdth' 85", buildFontVariationSettingsString(weight = null, width = 85f))
        assertEquals("", buildFontVariationSettingsString(weight = null, width = null))
        assertEquals("'wght' 400, 'opsz' 15", buildFontVariationSettingsString(weight = 400, opticalSize = 15f))
        assertEquals("'wght' 500, 'opsz' 15.5", buildFontVariationSettingsString(weight = 500, opticalSize = 15.5f))
        assertEquals("'wght' 600, 'wdth' 90", buildFontVariationSettingsString(weight = 600, width = 90f))
        assertEquals(
            "'wght' 600, 'opsz' 20, 'wdth' 80",
            buildFontVariationSettingsString(weight = 600, opticalSize = 20f, width = 80f),
        )
        assertEquals(
            "'wght' 500, 'opsz' 15, 'slnt' -10",
            buildFontVariationSettingsString(weight = 500, opticalSize = 15f, slant = -10f),
        )
        assertEquals("'wght' 400, 'slnt' -9.5", buildFontVariationSettingsString(weight = 400, slant = -9.5f))
        assertEquals("'wght' 400", buildFontVariationSettingsString(weight = 400, slant = 0f, width = 0f))
        assertEquals("'wght' 400", buildFontVariationSettingsString(weight = 400, slant = Float.NaN, width = Float.NaN))

        // User fonts sort alphabetically ABOVE bundled fonts sorted alphabetically
        val userZebra = EInkFontFamily(
            id = "user_zebra",
            displayName = "Zebra Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(File("z.ttf")),
        )
        val userAlpha = EInkFontFamily(
            id = "user_alpha",
            displayName = "Alpha Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = true,
            supportsMedium = true,
            source = EInkFontSource.CustomFiles(File("a.ttf")),
        )
        val userSans = EInkFontFamily(
            id = "user_my_sans",
            displayName = "My Sans",
            category = EInkFontCategory.SANS,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(File("s.ttf")),
        )

        val serifList = EInkFontCatalog.fontsForCategory(
            category = EInkFontCategory.SERIF,
            userFonts = listOf(userZebra, userAlpha, userSans),
        )
        assertEquals(listOf("Alpha Serif", "Zebra Serif"), serifList.take(2).map { it.displayName })
        assertTrue(serifList.take(2).all { it.isUserFont })
        val bundledSerifs = serifList.drop(2)
        assertEquals(
            listOf("Bitter", "Literata", "Noto Serif", "PT Serif", "Vollkorn", "System Serif"),
            bundledSerifs.map { it.displayName },
        )
        assertTrue(bundledSerifs.none { it.isUserFont })

        val sansList = EInkFontCatalog.fontsForCategory(
            category = EInkFontCategory.SANS,
            userFonts = listOf(userZebra, userAlpha, userSans),
        )
        assertEquals(listOf("My Sans"), sansList.take(1).map { it.displayName })
        assertTrue(sansList.take(1).all { it.isUserFont })
        val bundledSans = sansList.drop(1)
        assertEquals(
            listOf("Atkinson Hyperlegible Next", "Inter", "Jost", "Lato", "Roboto", "System Sans"),
            bundledSans.map { it.displayName },
        )
        assertTrue(bundledSans.none { it.isUserFont })

        val monoList = EInkFontCatalog.fontsForCategory(
            category = EInkFontCategory.MONO,
            userFonts = listOf(userZebra, userAlpha, userSans),
        )
        assertEquals(listOf("Hack", "System Mono"), monoList.map { it.displayName })
        assertTrue(monoList.none { it.isUserFont })

        // Grouped selectable sections: empty userFonts omits USER; non-empty places all user fonts
        // (including MONO) alphabetically in USER above SERIF and SANS
        val defaultSections = EInkFontCatalog.groupedSelectableFontSections()
        assertEquals(listOf("SERIF", "SANS"), defaultSections.map { it.title })
        assertEquals(
            listOf("Bitter", "Literata", "Noto Serif", "PT Serif", "Vollkorn", "System Serif"),
            defaultSections[0].fonts.map { it.displayName },
        )
        assertEquals(
            listOf("Atkinson Hyperlegible Next", "Inter", "Jost", "Lato", "Roboto", "System Sans"),
            defaultSections[1].fonts.map { it.displayName },
        )

        val userMono = EInkFontFamily(
            id = "user_mono_custom",
            displayName = "Berkeley Mono",
            category = EInkFontCategory.MONO,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(File("m.ttf")),
        )
        val groupedWithUser = EInkFontCatalog.groupedSelectableFontSections(
            userFonts = listOf(userZebra, userMono, userAlpha, userSans),
        )
        assertEquals(listOf("USER", "SERIF", "SANS"), groupedWithUser.map { it.title })
        assertEquals(
            listOf("Alpha Serif", "Berkeley Mono", "My Sans", "Zebra Serif"),
            groupedWithUser[0].fonts.map { it.displayName },
        )
        assertEquals(6, groupedWithUser[1].fonts.size)
        assertEquals(6, groupedWithUser[2].fonts.size)

        for (sysId in listOf("system_serif", "system_sans", "system_mono")) {
            assertNotNull("Expected findById($sysId)", EInkFontCatalog.findById(sysId))
            assertEquals(sysId, EInkFontCatalog.resolveOrFallback(sysId).id)
        }

        // Missing user font and removed bundled IDs fall back cleanly
        val fallback = EInkFontCatalog.resolveOrFallback(
            fontId = "user_deleted_font",
            userFonts = emptyList(),
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
        assertEquals("literata", fallback.id)
        for (removedId in listOf("alegreya", "gelasio", "roboto_serif", "atkinson_hyperlegible", "fira_sans", "noto_sans", "roboto_flex", "pt_sans", "jetbrains_mono")) {
            assertEquals(
                "lato",
                EInkFontCatalog.resolveOrFallback(removedId, fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID).id,
            )
            assertEquals(
                "literata",
                EInkFontCatalog.resolveOrFallback(removedId, fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID).id,
            )
        }
    }

    @Test
    fun preferencesAndTypography_preserveWeightsAndManifestRoundTrip() {
        val prefs = EphemeralMemorySharedPreferences()
        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR), readUiFontFromPrefs(prefs))

        val customSelection = EInkFontSelection("jost", EInkFontWeight.MEDIUM)
        writeUiFontToPrefs(prefs, customSelection)
        assertEquals(customSelection, readUiFontFromPrefs(prefs))

        val defaultTypo = buildEInkTypography(EInkFontSelection("lato", EInkFontWeight.REGULAR))
        assertTrue(defaultTypo.body.fontFamily != FontFamily.SansSerif)
        assertEquals(FontWeight.Medium, defaultTypo.body.fontWeight)
        assertEquals(FontWeight.Bold, defaultTypo.headerTitle.fontWeight)
        assertEquals(false, defaultTypo.body.platformStyle?.paragraphStyle?.includeFontPadding)

        val jostTypo = buildEInkTypography(EInkFontSelection("jost", EInkFontWeight.MEDIUM))
        assertTrue(jostTypo.body.fontFamily != FontFamily.SansSerif)
        assertEquals(FontWeight.Medium, jostTypo.body.fontWeight)
        assertEquals(FontWeight.SemiBold, jostTypo.caption.fontWeight)
        assertEquals(FontWeight.Bold, jostTypo.rowTitle.fontWeight)
        assertEquals(FontWeight.Bold, jostTypo.headerTitle.fontWeight)

        assertEquals(FontFamily.Serif, buildEInkTypography(EInkFontSelection("system_serif", EInkFontWeight.REGULAR)).body.fontFamily)
        assertEquals(FontFamily.SansSerif, buildEInkTypography(EInkFontSelection("system_sans", EInkFontWeight.REGULAR)).body.fontFamily)
        // Legacy bundled system_mono / hack fall back to DEFAULT_UI_FONT_ID (Lato)
        assertEquals(
            defaultTypo.body.fontFamily,
            buildEInkTypography(EInkFontSelection("system_mono", EInkFontWeight.REGULAR)).body.fontFamily,
        )
        assertEquals(
            defaultTypo.body.fontFamily,
            buildEInkTypography(EInkFontSelection("hack", EInkFontWeight.REGULAR)).body.fontFamily,
        )

        // UI / REGULAR mode keeps distinct Normal (400) vs Medium (500) vs Bold (700) faces for StaticResources
        val sixFaceStatic = EInkFontFamily(
            id = "static_six_face",
            displayName = "Static Six Face",
            category = EInkFontCategory.SANS,
            isUserFont = false,
            supportsMedium = true,
            source = EInkFontSource.StaticResources(
                regularRes = 1,
                italicRes = 2,
                mediumRes = 3,
                mediumItalicRes = 4,
                boldRes = 5,
                boldItalicRes = 6,
            ),
        )
        val staticRegFamily = sixFaceStatic.toComposeFontFamily(EInkFontWeight.REGULAR) as FontListFontFamily
        val staticNormalFont = staticRegFamily.fonts.first { it.weight == FontWeight.Normal } as ResourceFont
        val staticMedFont = staticRegFamily.fonts.first { it.weight == FontWeight.Medium } as ResourceFont
        val staticBoldFont = staticRegFamily.fonts.first { it.weight == FontWeight.Bold } as ResourceFont
        assertTrue(staticNormalFont.resId != staticMedFont.resId)
        assertTrue(staticMedFont.resId != staticBoldFont.resId)

        // Variable fallback in REGULAR mode exposes Light (300), Normal (400), Medium (500), SemiBold (600), Bold (700)
        val literataFallback = EInkFontCatalog.findById("literata")!!.toComposeFontFamily(EInkFontWeight.REGULAR) as FontListFontFamily
        val weights = literataFallback.fonts.map { it.weight }.toSet()
        assertTrue(FontWeight.Light in weights)
        assertTrue(FontWeight.Normal in weights)
        assertTrue(FontWeight.Medium in weights)
        assertTrue(FontWeight.SemiBold in weights)
        assertTrue(FontWeight.Bold in weights)

        // Custom variable regularFile + distinct static mediumFile (boldFile=null) keeps Bold weights in MEDIUM mode
        val customVarDir = tempFolder.newFolder("custom_vf_med_bold")
        val customRegVf = File(customVarDir, "Hybrid-VF.ttf").apply {
            writeBytes(buildMinimalSfnt(family1 = "Hybrid Font", fvarWghtRange = 300f to 800f))
        }
        val customMedStatic = File(customVarDir, "Hybrid-Medium.ttf").apply {
            writeBytes(buildMinimalSfnt(family1 = "Hybrid Font", subfamily2 = "Medium", usWeightClass = 500))
        }
        val hybridFamily = EInkFontFamily(
            id = "user_hybrid_font",
            displayName = "Hybrid Font",
            category = EInkFontCategory.SERIF,
            isUserFont = true,
            supportsMedium = true,
            source = EInkFontSource.CustomFiles(
                regularFile = customRegVf,
                mediumFile = customMedStatic,
                boldFile = null,
                isVariableUpright = true,
                uprightMinWeight = 300,
                uprightMaxWeight = 800,
            ),
        )
        val hybridMedCompose = hybridFamily.toComposeFontFamily(EInkFontWeight.MEDIUM) as FontListFontFamily
        val hybridMedWeights = hybridMedCompose.fonts.map { it.weight }.toSet()
        assertTrue(FontWeight.Normal in hybridMedWeights)
        assertTrue(FontWeight.Medium in hybridMedWeights)
        assertTrue(FontWeight.SemiBold in hybridMedWeights)
        assertTrue(FontWeight.Bold in hybridMedWeights)

        // Manifest write + warm read skips deleted files
        val cacheDir = tempFolder.newFolder("custom_cache")
        val f1 = File(cacheDir, "kept.ttf").apply { writeBytes(buildMinimalSfnt(family1 = "Kept Sans")) }
        val f2 = File(cacheDir, "deleted.ttf")
        CustomFontStore.writeManifest(
            cacheDir = cacheDir,
            files = listOf(
                SniffedFontFile(f1, "Kept Sans", "Regular", EInkFontCategory.SANS, 400, false, false, null, null),
                SniffedFontFile(f2, "Deleted Font", "Regular", EInkFontCategory.SERIF, 400, false, false, null, null),
            ),
        )
        val loaded = CustomFontStore.readCachedManifest(cacheDir)
        assertEquals(1, loaded.size)
        assertEquals("Kept Sans", loaded.single().familyName)

        // Static 4-style bundled family (PT Serif) exposes distinct Regular/Italic/Bold/BoldItalic resources
        for (staticId in listOf("pt_serif")) {
            val composeFamily = EInkFontCatalog.findById(staticId)!!.toComposeFontFamily(EInkFontWeight.REGULAR) as FontListFontFamily
            val regRes = composeFamily.fonts.first { it.weight == FontWeight.Normal && it.style == FontStyle.Normal } as ResourceFont
            val italRes = composeFamily.fonts.first { it.weight == FontWeight.Normal && it.style == FontStyle.Italic } as ResourceFont
            val boldRes = composeFamily.fonts.first { it.weight == FontWeight.Bold && it.style == FontStyle.Normal } as ResourceFont
            val biRes = composeFamily.fonts.first { it.weight == FontWeight.Bold && it.style == FontStyle.Italic } as ResourceFont
            assertEquals(4, setOf(regRes.resId, italRes.resId, boldRes.resId, biRes.resId).size)
        }

        // Validate all 28 bundled font assets in src/main/res/font regardless of module vs repo-root CWD
        val resFontDir = listOf(
            File("src/main/res/font"),
            File("core-eink/src/main/res/font"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected core-eink/src/main/res/font directory to exist", resFontDir)
        val ttfFiles = resFontDir!!.listFiles { f -> f.extension == "ttf" }.orEmpty()
        assertEquals(28, ttfFiles.size)
        for (ttf in ttfFiles) {
            val sniffed = OpenTypeTableSniffer.sniff(ttf)
            assertNotNull("Bundled font failed sniffer: ${ttf.name}", sniffed)
        }
    }

    @Test(timeout = 5_000L)
    fun sniffer_clampsLongNameTableStringsAndSplitsCamelCaseLinearly() {
        val giantUppercase = "A".repeat(65_535)
        // Build name table directly with 65,534 bytes of UTF-16BE 'A's? Wait: UTF-16BE is 2 bytes/char,
        // so 65,534 bytes = 32,767 'A's in UTF-16BE, or Platform 1 (ISO-8859-1) allows 65,535 chars!
        val craftedSfnt = buildMinimalSfnt(
            family1 = giantUppercase.take(32_767),
            subfamily2 = "B".repeat(512),
            family16 = giantUppercase.take(32_767),
            subfamily17 = "C".repeat(512),
        )
        val parsed = OpenTypeTableSniffer.sniffBytes(craftedSfnt, File("long.ttf"))

        assertNotNull(parsed)
        assertEquals(128, parsed!!.familyName.length)
        assertEquals(128, parsed.subfamilyName.length)

        repeat(5) {
            val tokens65k = OpenTypeTableSniffer.tokenizeNameWords(giantUppercase)
            assertEquals(1, tokens65k.size)
            assertEquals(65_535, tokens65k.single().length)
        }

        assertEquals(
            listOf("html", "parser2", "font"),
            OpenTypeTableSniffer.tokenizeNameWords("HTMLParser2Font"),
        )
    }

    @Test
    fun selectorMatricesAndResolvedFontSlot_matchAcrossStaticVariableAndCustomSources() {
        val fullStatic = EInkFontSource.StaticResources(
            regularRes = 1,
            italicRes = 2,
            mediumRes = 3,
            mediumItalicRes = 4,
            boldRes = 5,
            boldItalicRes = 6,
        )
        assertEquals(ChosenStaticRes(1, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.REGULAR, isBold = false, isItalic = false))
        assertEquals(ChosenStaticRes(5, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.REGULAR, isBold = true, isItalic = false))
        assertEquals(ChosenStaticRes(2, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.REGULAR, isBold = false, isItalic = true))
        assertEquals(ChosenStaticRes(6, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.REGULAR, isBold = true, isItalic = true))
        assertEquals(ChosenStaticRes(3, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.MEDIUM, isBold = false, isItalic = false))
        assertEquals(ChosenStaticRes(5, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.MEDIUM, isBold = true, isItalic = false))
        assertEquals(ChosenStaticRes(4, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.MEDIUM, isBold = false, isItalic = true))
        assertEquals(ChosenStaticRes(6, Typeface.NORMAL), selectStaticResource(fullStatic, EInkFontWeight.MEDIUM, isBold = true, isItalic = true))

        val minimalStatic = EInkFontSource.StaticResources(regularRes = 10)
        assertEquals(ChosenStaticRes(10, Typeface.BOLD), selectStaticResource(minimalStatic, EInkFontWeight.REGULAR, isBold = true, isItalic = false))
        assertEquals(ChosenStaticRes(10, Typeface.ITALIC), selectStaticResource(minimalStatic, EInkFontWeight.MEDIUM, isBold = false, isItalic = true))
        assertEquals(ChosenStaticRes(10, Typeface.BOLD_ITALIC), selectStaticResource(minimalStatic, EInkFontWeight.REGULAR, isBold = true, isItalic = true))

        val regFile = File("reg.ttf")
        val medFile = File("med.ttf")
        val boldFile = File("bold.ttf")
        val italFile = File("ital.ttf")
        val medItalFile = File("med_ital.ttf")
        val biFile = File("bi.ttf")
        val fullCustom = EInkFontSource.CustomFiles(
            regularFile = regFile,
            italicFile = italFile,
            mediumFile = medFile,
            mediumItalicFile = medItalFile,
            boldFile = boldFile,
            boldItalicFile = biFile,
            supportsMedium = true,
        )
        assertEquals(regFile, selectCustomFile(fullCustom, EInkFontWeight.REGULAR, isBold = false, isItalic = false).file)
        assertEquals(boldFile, selectCustomFile(fullCustom, EInkFontWeight.REGULAR, isBold = true, isItalic = false).file)
        assertEquals(italFile, selectCustomFile(fullCustom, EInkFontWeight.REGULAR, isBold = false, isItalic = true).file)
        assertEquals(biFile, selectCustomFile(fullCustom, EInkFontWeight.REGULAR, isBold = true, isItalic = true).file)
        assertEquals(medFile, selectCustomFile(fullCustom, EInkFontWeight.MEDIUM, isBold = false, isItalic = false).file)
        assertEquals(boldFile, selectCustomFile(fullCustom, EInkFontWeight.MEDIUM, isBold = true, isItalic = false).file)
        assertEquals(medItalFile, selectCustomFile(fullCustom, EInkFontWeight.MEDIUM, isBold = false, isItalic = true).file)
        assertEquals(biFile, selectCustomFile(fullCustom, EInkFontWeight.MEDIUM, isBold = true, isItalic = true).file)

        val regOnlyCustom = EInkFontSource.CustomFiles(regularFile = regFile)
        assertEquals(Typeface.BOLD, selectCustomFile(regOnlyCustom, EInkFontWeight.REGULAR, isBold = true, isItalic = false).missingStyleFlags)
        assertEquals(Typeface.ITALIC, selectCustomFile(regOnlyCustom, EInkFontWeight.MEDIUM, isBold = false, isItalic = true).missingStyleFlags)
        assertEquals(Typeface.BOLD_ITALIC, selectCustomFile(regOnlyCustom, EInkFontWeight.REGULAR, isBold = true, isItalic = true).missingStyleFlags)

        // VariableResources & CustomFiles ResolvedFontSlot parity with Compose FontFamily
        val vfSrc = EInkFontSource.VariableResources(
            uprightVfRes = 101,
            italicVfRes = 102,
            minWeight = 200,
            maxWeight = 800,
            opticalSize = 15f,
        )
        val regSlots = resolveVariableResourceSlots(vfSrc, EInkFontWeight.REGULAR)
        assertEquals(listOf(300, 400, 500, 600, 700, 300, 400, 500, 600, 700), regSlots.map { it.slotWeight })
        val medSlots = resolveVariableResourceSlots(vfSrc, EInkFontWeight.MEDIUM)
        assertEquals(listOf(400, 500, 600, 700, 400, 500, 600, 700), medSlots.map { it.slotWeight })
        assertEquals(listOf(500, 500, 600, 700, 500, 500, 600, 700), medSlots.map { it.variationWeight })

        val vfFamily = EInkFontFamily("vf_parity", "VF Parity", EInkFontCategory.SERIF, false, true, vfSrc)
        val composeVfList = vfFamily.toComposeFontFamily(EInkFontWeight.MEDIUM) as FontListFontFamily
        assertEquals(medSlots.size, composeVfList.fonts.size)
        medSlots.forEachIndexed { idx, slot ->
            val font = composeVfList.fonts[idx] as ResourceFont
            assertEquals(slot.resId, font.resId)
            assertEquals(FontWeight(slot.slotWeight), font.weight)
            assertEquals(if (slot.isItalic) FontStyle.Italic else FontStyle.Normal, font.style)
        }

        val customHybridSrc = EInkFontSource.CustomFiles(
            regularFile = regFile,
            italicFile = italFile,
            mediumFile = medFile,
            isVariableUpright = true,
            isVariableItalic = false,
            uprightMinWeight = 300,
            uprightMaxWeight = 800,
            supportsMedium = true,
        )
        val customSlots = resolveCustomFileSlots(customHybridSrc, EInkFontWeight.REGULAR, requireExistingFiles = false)
        val customFamily = EInkFontFamily("user_parity", "User Parity", EInkFontCategory.SERIF, true, true, customHybridSrc)
        val composeCustomList = customFamily.toComposeFontFamily(EInkFontWeight.REGULAR) as FontListFontFamily
        assertEquals(customSlots.size, composeCustomList.fonts.size)
        customSlots.forEachIndexed { idx, slot ->
            val font = composeCustomList.fonts[idx]
            assertEquals(FontWeight(slot.slotWeight), font.weight)
            assertEquals(if (slot.isItalic) FontStyle.Italic else FontStyle.Normal, font.style)
        }

        // Slant-axis single-file VF: Regular + Medium slots & Compose ResourceFont variationSettings
        val slantSrc = EInkFontSource.VariableResources(
            uprightVfRes = 301,
            italicVfRes = 0,
            minWeight = 100,
            maxWeight = 1000,
            supportsMedium = true,
            opticalSize = 15f,
            italicSlant = -10f,
        )
        val slantFamily = EInkFontFamily("slant_vf", "Slant VF", EInkFontCategory.SANS, false, true, slantSrc)
        val rfRegSlots = resolveVariableResourceSlots(slantSrc, EInkFontWeight.REGULAR)
        assertEquals(10, rfRegSlots.size)
        assertEquals(listOf(300, 400, 500, 600, 700, 300, 400, 500, 600, 700), rfRegSlots.map { it.slotWeight })
        assertEquals(List(5) { null } + List(5) { -10f }, rfRegSlots.map { it.slant })
        assertTrue(rfRegSlots.all { it.resId == slantSrc.uprightVfRes && it.opticalSize == 15f })

        val rfMedSlots = resolveVariableResourceSlots(slantSrc, EInkFontWeight.MEDIUM)
        assertEquals(8, rfMedSlots.size)
        assertEquals(listOf(400, 500, 600, 700, 400, 500, 600, 700), rfMedSlots.map { it.slotWeight })
        assertEquals(listOf(500, 500, 600, 700, 500, 500, 600, 700), rfMedSlots.map { it.variationWeight })
        assertEquals(List(4) { null } + List(4) { -10f }, rfMedSlots.map { it.slant })

        val composeRfMedList = slantFamily.toComposeFontFamily(EInkFontWeight.MEDIUM) as FontListFontFamily
        assertEquals(rfMedSlots.size, composeRfMedList.fonts.size)
        rfMedSlots.forEachIndexed { idx, slot ->
            val font = composeRfMedList.fonts[idx] as ResourceFont
            assertEquals(slantSrc.uprightVfRes, font.resId)
            assertEquals(FontWeight(slot.slotWeight), font.weight)
            assertEquals(if (slot.isItalic) FontStyle.Italic else FontStyle.Normal, font.style)
            val axes = font.variationSettings.settings.associate {
                it.axisName to it.toVariationValue(null)
            }
            assertEquals(slot.variationWeight!!.toFloat(), axes["wght"]!!, 0.01f)
            assertEquals(15f, axes["opsz"]!!, 0.01f)
            if (slot.isItalic) {
                assertEquals(-10f, axes["slnt"]!!, 0.01f)
            } else {
                assertFalse("Upright slot should not set slnt", "slnt" in axes)
            }
        }

        // resolveVariableResourceSpec matrix across slant-axis VF, dual-file VF, and upright-only VF
        val rfRegUpright = resolveVariableResourceSpec(slantSrc, EInkFontWeight.REGULAR, isBold = false, isItalic = false)
        assertEquals(ResolvedVariableTypefaceSpec(slantSrc.uprightVfRes, 400, false, "'wght' 400, 'opsz' 15", Typeface.NORMAL), rfRegUpright)
        val rfMedUpright = resolveVariableResourceSpec(slantSrc, EInkFontWeight.MEDIUM, isBold = false, isItalic = false)
        assertEquals(ResolvedVariableTypefaceSpec(slantSrc.uprightVfRes, 500, false, "'wght' 500, 'opsz' 15", Typeface.NORMAL), rfMedUpright)
        val rfBoldUpright = resolveVariableResourceSpec(slantSrc, EInkFontWeight.MEDIUM, isBold = true, isItalic = false)
        assertEquals(ResolvedVariableTypefaceSpec(slantSrc.uprightVfRes, 700, false, "'wght' 700, 'opsz' 15", Typeface.NORMAL), rfBoldUpright)
        val rfRegItalic = resolveVariableResourceSpec(slantSrc, EInkFontWeight.REGULAR, isBold = false, isItalic = true)
        assertEquals(ResolvedVariableTypefaceSpec(slantSrc.uprightVfRes, 400, true, "'wght' 400, 'opsz' 15, 'slnt' -10", Typeface.NORMAL), rfRegItalic)
        val rfMedItalic = resolveVariableResourceSpec(slantSrc, EInkFontWeight.MEDIUM, isBold = false, isItalic = true)
        assertEquals(ResolvedVariableTypefaceSpec(slantSrc.uprightVfRes, 500, true, "'wght' 500, 'opsz' 15, 'slnt' -10", Typeface.NORMAL), rfMedItalic)
        val rfBoldItalic = resolveVariableResourceSpec(slantSrc, EInkFontWeight.MEDIUM, isBold = true, isItalic = true)
        assertEquals(ResolvedVariableTypefaceSpec(slantSrc.uprightVfRes, 700, true, "'wght' 700, 'opsz' 15, 'slnt' -10", Typeface.NORMAL), rfBoldItalic)

        val literataSrc = EInkFontCatalog.findById("literata")!!.source as EInkFontSource.VariableResources
        val litItalic = resolveVariableResourceSpec(literataSrc, EInkFontWeight.MEDIUM, isBold = false, isItalic = true)
        assertEquals(ResolvedVariableTypefaceSpec(literataSrc.italicVfRes, 500, true, "'wght' 500, 'opsz' 15", Typeface.NORMAL), litItalic)
        val litSemiBody = resolveVariableResourceSpec(literataSrc, EInkFontWeight.SEMIBOLD, isBold = false, isItalic = false)
        assertEquals(ResolvedVariableTypefaceSpec(literataSrc.uprightVfRes, 600, false, "'wght' 600, 'opsz' 15", Typeface.NORMAL), litSemiBody)
        val litSemiBold = resolveVariableResourceSpec(literataSrc, EInkFontWeight.SEMIBOLD, isBold = true, isItalic = false)
        assertEquals(ResolvedVariableTypefaceSpec(literataSrc.uprightVfRes, 800, false, "'wght' 800, 'opsz' 15", Typeface.NORMAL), litSemiBold)

        val notoSrc = EInkFontCatalog.findById("noto_serif")!!.source as EInkFontSource.VariableResources
        assertEquals(EInkFontWidthRange(65, 100, 100), notoSrc.widthRange)
        assertEquals(
            ResolvedVariableTypefaceSpec(notoSrc.uprightVfRes, 600, false, "'wght' 600, 'wdth' 100", Typeface.NORMAL),
            resolveVariableResourceSpec(notoSrc, EInkFontWeight.SEMIBOLD, isBold = false, isItalic = false),
        )
        assertEquals(
            ResolvedVariableTypefaceSpec(notoSrc.uprightVfRes, 600, false, "'wght' 600, 'wdth' 85", Typeface.NORMAL),
            resolveVariableResourceSpec(notoSrc, EInkFontWeight.SEMIBOLD, isBold = false, isItalic = false, preferredWidthPercent = 85),
        )
        assertEquals(
            ResolvedVariableTypefaceSpec(notoSrc.italicVfRes, 800, true, "'wght' 800, 'wdth' 65", Typeface.NORMAL),
            resolveVariableResourceSpec(notoSrc, EInkFontWeight.SEMIBOLD, isBold = true, isItalic = true, preferredWidthPercent = 50),
        )

        val robotoSrc = EInkFontCatalog.findById("roboto")!!.source as EInkFontSource.VariableResources
        assertEquals(100, robotoSrc.minWeight)
        assertEquals(900, robotoSrc.maxWeight)
        assertEquals(EInkFontWidthRange(75, 100, 100), robotoSrc.widthRange)
        assertNull(robotoSrc.opticalSize)
        assertEquals(
            ResolvedVariableTypefaceSpec(robotoSrc.uprightVfRes, 600, false, "'wght' 600, 'wdth' 100", Typeface.NORMAL),
            resolveVariableResourceSpec(robotoSrc, EInkFontWeight.SEMIBOLD, isBold = false, isItalic = false),
        )
        assertEquals(
            ResolvedVariableTypefaceSpec(robotoSrc.italicVfRes, 800, true, "'wght' 800, 'wdth' 80", Typeface.NORMAL),
            resolveVariableResourceSpec(robotoSrc, EInkFontWeight.SEMIBOLD, isBold = true, isItalic = true, preferredWidthPercent = 80),
        )

        // Variable bold stepping: SEMIBOLD body steps bold to 800 when maxWeight >= 800, else clamps to maxWeight
        assertEquals(700, resolveVariableBoldWeight(EInkFontWeight.REGULAR, 100, 900))
        assertEquals(700, resolveVariableBoldWeight(EInkFontWeight.MEDIUM, 100, 900))
        assertEquals(800, resolveVariableBoldWeight(EInkFontWeight.SEMIBOLD, 100, 900))
        assertEquals(800, resolveVariableBoldWeight(EInkFontWeight.SEMIBOLD, 200, 800))
        assertEquals(700, resolveVariableBoldWeight(EInkFontWeight.SEMIBOLD, 100, 750))
        val semiSlots900 = resolveVariableResourceSlots(robotoSrc, EInkFontWeight.SEMIBOLD, preferredWidthPercent = 85)
        assertEquals(listOf(400, 500, 600, 700, 400, 500, 600, 700), semiSlots900.map { it.slotWeight })
        assertEquals(listOf(600, 600, 700, 800, 600, 600, 700, 800), semiSlots900.map { it.variationWeight })
        assertTrue(semiSlots900.all { it.width == 85f && it.opticalSize == null })
        val vf700Src = EInkFontSource.VariableResources(uprightVfRes = 202, minWeight = 300, maxWeight = 700, supportsSemiBold = true)
        val semiSlots700 = resolveVariableResourceSlots(vf700Src, EInkFontWeight.SEMIBOLD)
        assertEquals(listOf(600, 600, 700, 700), semiSlots700.map { it.variationWeight })

        val uprightOnlyVf = EInkFontSource.VariableResources(uprightVfRes = 201, italicVfRes = 0, minWeight = 100, maxWeight = 900)
        val uprightOnlyItal = resolveVariableResourceSpec(uprightOnlyVf, EInkFontWeight.REGULAR, isBold = false, isItalic = true)
        assertEquals(ResolvedVariableTypefaceSpec(201, 400, false, "'wght' 400", Typeface.ITALIC), uprightOnlyItal)

        // resolveSystemTypefaceSpec matrix across SERIF, SANS, MONO
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.SERIF, false, Typeface.NORMAL), resolveSystemTypefaceSpec(EInkFontCategory.SERIF, EInkFontWeight.REGULAR, isBold = false, isItalic = false))
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.SERIF, false, Typeface.BOLD_ITALIC), resolveSystemTypefaceSpec(EInkFontCategory.SERIF, EInkFontWeight.REGULAR, isBold = true, isItalic = true))
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.SANS, false, Typeface.NORMAL), resolveSystemTypefaceSpec(EInkFontCategory.SANS, EInkFontWeight.REGULAR, isBold = false, isItalic = false))
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.SANS, true, Typeface.NORMAL), resolveSystemTypefaceSpec(EInkFontCategory.SANS, EInkFontWeight.MEDIUM, isBold = false, isItalic = false))
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.SANS, true, Typeface.ITALIC), resolveSystemTypefaceSpec(EInkFontCategory.SANS, EInkFontWeight.MEDIUM, isBold = false, isItalic = true))
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.SANS, false, Typeface.BOLD), resolveSystemTypefaceSpec(EInkFontCategory.SANS, EInkFontWeight.MEDIUM, isBold = true, isItalic = false))
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.SANS, false, Typeface.BOLD_ITALIC), resolveSystemTypefaceSpec(EInkFontCategory.SANS, EInkFontWeight.MEDIUM, isBold = true, isItalic = true))
        assertEquals(ResolvedSystemTypefaceSpec(EInkFontCategory.MONO, false, Typeface.ITALIC), resolveSystemTypefaceSpec(EInkFontCategory.MONO, EInkFontWeight.REGULAR, isBold = false, isItalic = true))
    }

    @Test
    fun composeFontCache_cachesStaticCustomFilesWithoutStatEvictsLruAndPrunesUserFonts() {
        clearComposeFontCacheForTest()

        var statCalls = 0
        val countingFile = object : File("counting_static.ttf") {
            override fun lastModified(): Long {
                statCalls++
                return 999L
            }

            override fun length(): Long {
                statCalls++
                return 1234L
            }
        }
        val staticUser = EInkFontFamily(
            id = "user_static_0",
            displayName = "Static Custom",
            category = EInkFontCategory.SERIF,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(regularFile = countingFile, fileStamp = 42L),
        )
        assertNull(peekCachedComposeFontFamily(staticUser))
        val first = prewarmComposeFontFamily(staticUser)
        val second = staticUser.toComposeFontFamily()
        assertSame(first, second)
        assertSame(first, peekCachedComposeFontFamily(staticUser))
        assertEquals("Expected zero File.lastModified/length stat() calls", 0, statCalls)

        // System fonts return platform Compose families synchronously without touching cache
        val sysSerif = EInkFontCatalog.findById("system_serif")!!
        val sysSans = EInkFontCatalog.findById("system_sans")!!
        val sysMono = EInkFontCatalog.findById("system_mono")!!
        assertEquals(FontFamily.Serif, peekCachedComposeFontFamily(sysSerif))
        assertEquals(FontFamily.Serif, sysSerif.toComposeFontFamily())
        assertEquals(FontFamily.SansSerif, peekCachedComposeFontFamily(sysSans, EInkFontWeight.MEDIUM))
        assertEquals(FontFamily.SansSerif, sysSans.toComposeFontFamily(EInkFontWeight.MEDIUM))
        assertEquals(FontFamily.Monospace, peekCachedComposeFontFamily(sysMono))
        assertEquals(FontFamily.Monospace, sysMono.toComposeFontFamily())
        assertEquals(1, composeFontCacheSizeForTest())

        // Bundled font survives evictCustomComposeFontCache(), user/custom fonts do not
        val bundled = EInkFontCatalog.findById("jost")!!
        val bundledCached = bundled.toComposeFontFamily()
        assertEquals(2, composeFontCacheSizeForTest())
        evictCustomComposeFontCache()
        assertEquals(1, composeFontCacheSizeForTest())
        assertSame(bundledCached, peekCachedComposeFontFamily(bundled))
        assertNull(peekCachedComposeFontFamily(staticUser))

        // Bounded LRU eviction at MAX_COMPOSE_FONT_CACHE_ENTRIES (48)
        clearComposeFontCacheForTest()
        val families = (0 until MAX_COMPOSE_FONT_CACHE_ENTRIES).map { idx ->
            EInkFontFamily(
                id = "user_lru_$idx",
                displayName = "User LRU $idx",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = false,
                source = EInkFontSource.CustomFiles(regularFile = File("lru_$idx.ttf"), fileStamp = idx.toLong()),
            )
        }
        families.forEach { it.toComposeFontFamily() }
        assertEquals(MAX_COMPOSE_FONT_CACHE_ENTRIES, composeFontCacheSizeForTest())

        // Touch index 0 to make it MRU; index 1 becomes LRU
        families[0].toComposeFontFamily()

        val overflowFamily = EInkFontFamily(
            id = "user_lru_overflow",
            displayName = "Overflow",
            category = EInkFontCategory.SANS,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(regularFile = File("lru_overflow.ttf"), fileStamp = 999L),
        )
        overflowFamily.toComposeFontFamily()

        assertEquals(MAX_COMPOSE_FONT_CACHE_ENTRIES, composeFontCacheSizeForTest())
        assertNotNull(peekCachedComposeFontFamily(families[0]))
        assertNull(peekCachedComposeFontFamily(families[1]))
        assertNotNull(peekCachedComposeFontFamily(overflowFamily))
        assertNotSame(first, overflowFamily.toComposeFontFamily())
    }

    @Test
    fun sniffer_handlesBoundsFallbacksPlatformPriorityBookSubfamilyAndGroupingEdgeCases() {
        // 1. Directory table bounds rejection
        val truncatedDir = ByteArrayOutputStream().apply {
            writeInt32(this, 0x00010000)
            writeUInt16(this, 4) // 12 + 4*16 = 76 bytes required, only 20 supplied
            writeUInt16(this, 16)
            writeUInt16(this, 0)
            writeUInt16(this, 0)
            write(ByteArray(8))
        }.toByteArray()
        assertNull(OpenTypeTableSniffer.sniffBytes(truncatedDir))

        val outOfBoundsTableOffset = ByteArrayOutputStream().apply {
            writeInt32(this, 0x00010000)
            writeUInt16(this, 1)
            writeUInt16(this, 16)
            writeUInt16(this, 0)
            writeUInt16(this, 0)
            write("name".toByteArray(StandardCharsets.ISO_8859_1))
            writeInt32(this, 0)
            writeInt32(this, 10) // < 12 invalid
            writeInt32(this, 6)
        }.toByteArray()
        assertNull(OpenTypeTableSniffer.sniffBytes(outOfBoundsTableOffset))

        val zeroLenTable = ByteArrayOutputStream().apply {
            writeInt32(this, 0x00010000)
            writeUInt16(this, 1)
            writeUInt16(this, 16)
            writeUInt16(this, 0)
            writeUInt16(this, 0)
            write("name".toByteArray(StandardCharsets.ISO_8859_1))
            writeInt32(this, 0)
            writeInt32(this, 28)
            writeInt32(this, 0) // <= 0 invalid
        }.toByteArray()
        assertNull(OpenTypeTableSniffer.sniffBytes(zeroLenTable))

        // 2. Missing name & OS/2 tables -> filename fallback + Regular + 400
        val noNameNoOs2 = buildSfntWithTables(mapOf("post" to buildPostTable(0L)))
        val fallbackParsed = OpenTypeTableSniffer.sniffBytes(
            noNameNoOs2,
            File("my_custom-serif_bold.ttf"),
        )!!
        assertEquals("my custom serif", fallbackParsed.familyName)
        assertEquals("Regular", fallbackParsed.subfamilyName)
        assertEquals(400, fallbackParsed.usWeightClass)

        // 3. Missing OS/2 infers usWeightClass from subfamily
        val expectedWeights = listOf(
            "Thin" to 100,
            "Light" to 300,
            "Regular" to 400,
            "Medium" to 500,
            "SemiBold" to 600,
            "DemiBold" to 600,
            "Bold" to 700,
            "ExtraBold" to 800,
            "UltraBold" to 800,
        )
        for ((subfamily, expectedWeight) in expectedWeights) {
            val sfnt = buildSfntWithTables(
                mapOf("name" to buildNameTable(family1 = "NoOs2", subfamily2 = subfamily, family16 = null, subfamily17 = null)),
            )
            val sniffed = OpenTypeTableSniffer.sniffBytes(sfnt)!!
            assertEquals("Expected $expectedWeight for subfamily=$subfamily", expectedWeight, sniffed.usWeightClass)
        }

        // 4. Platform 1 (ISO_8859_1) vs Platform 3 (UTF_16BE) priority & decoding
        val plat1Only = buildSfntWithTables(
            mapOf(
                "name" to buildRawNameTable(
                    listOf(
                        RawNameRecord(platformId = 1, encodingId = 0, languageId = 0, nameId = 1, bytes = "Café Serif".toByteArray(StandardCharsets.ISO_8859_1)),
                        RawNameRecord(platformId = 1, encodingId = 0, languageId = 0, nameId = 2, bytes = "Regular".toByteArray(StandardCharsets.ISO_8859_1)),
                    ),
                ),
            ),
        )
        assertEquals("Café Serif", OpenTypeTableSniffer.sniffBytes(plat1Only)!!.familyName)

        val multiPlatform = buildSfntWithTables(
            mapOf(
                "name" to buildRawNameTable(
                    listOf(
                        RawNameRecord(platformId = 1, encodingId = 0, languageId = 0, nameId = 1, bytes = "Mac Name".toByteArray(StandardCharsets.ISO_8859_1)),
                        RawNameRecord(platformId = 0, encodingId = 3, languageId = 0, nameId = 1, bytes = "Unicode Name".toByteArray(StandardCharsets.UTF_16BE)),
                        RawNameRecord(platformId = 3, encodingId = 1, languageId = 0x0407, nameId = 1, bytes = "Win DE Name".toByteArray(StandardCharsets.UTF_16BE)),
                        RawNameRecord(platformId = 3, encodingId = 1, languageId = 0x0409, nameId = 1, bytes = "Win EN Name".toByteArray(StandardCharsets.UTF_16BE)),
                    ),
                ),
            ),
        )
        assertEquals("Win EN Name", OpenTypeTableSniffer.sniffBytes(multiPlatform)!!.familyName)

        // 5. "Book" subfamily stripping
        val bookSubfamily = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "Charter Book", subfamily2 = "Book"),
        )!!
        assertEquals("Charter", bookSubfamily.familyName)
        val bookFamilyNonBookSub = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "Some Book", subfamily2 = "Regular"),
        )!!
        assertEquals("Some Book", bookFamilyNonBookSub.familyName)

        // 6. groupFontFilesIntoFamilies(emptyList()) & italic-only family
        assertTrue(OpenTypeTableSniffer.groupFontFilesIntoFamilies(emptyList()).isEmpty())
        val italicOnlyFile = File("Slanted-Italic.ttf")
        val italicOnlyParsed = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "Slanted", subfamily2 = "Italic", fsSelection = 0x01),
            italicOnlyFile,
        )!!
        val italicOnlyFamily = OpenTypeTableSniffer.groupFontFilesIntoFamilies(listOf(italicOnlyParsed)).single()
        val italicOnlySrc = italicOnlyFamily.source as EInkFontSource.CustomFiles
        assertEquals(italicOnlyFile, italicOnlySrc.regularFile)
        assertEquals(italicOnlyFile, italicOnlySrc.italicFile)

        // 7. resolveGroupCategory tie-breaking
        val tieWithRegularSans = OpenTypeTableSniffer.groupFontFilesIntoFamilies(
            listOf(
                SniffedFontFile(File("t1.ttf"), "TieFont", "Regular", EInkFontCategory.SANS, 400, false, false, null, null),
                SniffedFontFile(File("t2.ttf"), "TieFont", "Bold", EInkFontCategory.SERIF, 700, false, false, null, null),
            ),
        ).single()
        assertEquals(EInkFontCategory.SANS, tieWithRegularSans.category)

        val tieNoRegularUpright = OpenTypeTableSniffer.groupFontFilesIntoFamilies(
            listOf(
                SniffedFontFile(File("m1.ttf"), "TieNoReg", "Bold", EInkFontCategory.MONO, 700, false, false, null, null),
                SniffedFontFile(File("m2.ttf"), "TieNoReg", "Bold Italic", EInkFontCategory.SANS, 700, true, false, null, null),
            ),
        ).single()
        // EInkFontCategory.entries order is SERIF, SANS, MONO -> SANS beats MONO
        assertEquals(EInkFontCategory.SANS, tieNoRegularUpright.category)
    }

    @Test
    fun platformSlotComposeFont_keysSlotAndFileStampAndWeightToggleFollowsSupportsMedium() {
        val baseSlot = ResolvedFontSlot(
            slotWeight = 700,
            isItalic = false,
            resId = 123,
            variationWeight = 700,
            opticalSize = 15f,
            slant = null,
        )
        val sameSlotA = PlatformSlotComposeFont(slot = baseSlot, fileStamp = 10L, preloadedTypeface = null)
        val sameSlotB = PlatformSlotComposeFont(slot = baseSlot.copy(), fileStamp = 10L, preloadedTypeface = Typeface.DEFAULT_BOLD)
        val differentStamp = PlatformSlotComposeFont(slot = baseSlot, fileStamp = 11L, preloadedTypeface = null)
        val italicSlot = PlatformSlotComposeFont(
            slot = baseSlot.copy(isItalic = true),
            fileStamp = 10L,
            preloadedTypeface = null,
        )
        val mediumSlot = PlatformSlotComposeFont(
            slot = baseSlot.copy(slotWeight = 500, variationWeight = 500),
            fileStamp = 10L,
            preloadedTypeface = null,
        )

        assertEquals(sameSlotA, sameSlotB)
        assertEquals(sameSlotA.hashCode(), sameSlotB.hashCode())
        assertFalse(sameSlotA == differentStamp)
        assertFalse(sameSlotA == italicSlot)
        assertFalse(sameSlotA == mediumSlot)
        assertEquals(FontWeight.Bold, sameSlotA.weight)
        assertEquals(FontStyle.Normal, sameSlotA.style)
        assertEquals(FontWeight.Bold, italicSlot.weight)
        assertEquals(FontStyle.Italic, italicSlot.style)
        assertEquals(FontWeight.Medium, mediumSlot.weight)

        val expectToggleIds = setOf(
            "bitter",
            "literata",
            "noto_serif",
            "vollkorn",
            "atkinson_hyperlegible_next",
            "inter",
            "jost",
            "roboto",
            "system_sans",
        )
        for (font in EInkFontCatalog.bundledFonts) {
            assertEquals(
                "Unexpected weight-toggle visibility for ${font.id}",
                font.id in expectToggleIds,
                shouldShowCompactFontWeightToggle(font),
            )
        }
    }

    @Test
    fun sniffer_detectsStaticAndVariableSemiBoldWithoutStealingOnly600BoldCandidate() {
        val dir = tempFolder.newFolder("semibold_fonts")
        val regFile = File(dir, "SemiTest-Regular.ttf")
        val semiFile = File(dir, "SemiTest-SemiBold.ttf")
        val boldFile = File(dir, "SemiTest-Bold.ttf")
        val semiItalFile = File(dir, "SemiTest-SemiBoldItalic.ttf")

        val regParsed = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "SemiTest", subfamily2 = "Regular", usWeightClass = 400),
            regFile,
        )!!
        val semiParsed = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "SemiTest", subfamily2 = "SemiBold", usWeightClass = 600),
            semiFile,
        )!!
        val semiItalParsed = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "SemiTest", subfamily2 = "SemiBold Italic", usWeightClass = 600, fsSelection = 0x01),
            semiItalFile,
        )!!
        val boldParsed = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "SemiTest", subfamily2 = "Bold", usWeightClass = 700, fsSelection = 0x20),
            boldFile,
        )!!

        // 1. Regular + SemiBold + Bold -> supportsSemiBold=true, distinct semiBoldFile and boldFile
        val fullFamily = OpenTypeTableSniffer.groupFontFilesIntoFamilies(
            listOf(regParsed, semiParsed, semiItalParsed, boldParsed),
        ).single()
        assertTrue(fullFamily.supportsSemiBold)
        val fullSrc = fullFamily.source as EInkFontSource.CustomFiles
        assertEquals(semiFile, fullSrc.semiBoldFile)
        assertEquals(semiItalFile, fullSrc.semiBoldItalicFile)
        assertEquals(boldFile, fullSrc.boldFile)
        assertEquals(semiFile, selectCustomFile(fullSrc, EInkFontWeight.SEMIBOLD, isBold = false, isItalic = false).file)
        assertEquals(semiItalFile, selectCustomFile(fullSrc, EInkFontWeight.SEMIBOLD, isBold = false, isItalic = true).file)
        assertEquals(boldFile, selectCustomFile(fullSrc, EInkFontWeight.SEMIBOLD, isBold = true, isItalic = false).file)

        // 2. Regular + SemiBold only (no >=650 Bold) -> boldFile must NOT be stolen (remains semiFile)
        val regAndSemiOnly = OpenTypeTableSniffer.groupFontFilesIntoFamilies(
            listOf(regParsed, semiParsed),
        ).single()
        assertTrue(regAndSemiOnly.supportsSemiBold)
        val regSemiSrc = regAndSemiOnly.source as EInkFontSource.CustomFiles
        assertEquals(semiFile, regSemiSrc.semiBoldFile)
        assertEquals(semiFile, regSemiSrc.boldFile)
        assertEquals(semiFile, selectCustomFile(regSemiSrc, EInkFontWeight.REGULAR, isBold = true, isItalic = false).file)
        assertEquals(semiFile, selectCustomFile(regSemiSrc, EInkFontWeight.SEMIBOLD, isBold = false, isItalic = false).file)

        // 3. Variable font 400..550 supports Medium but NOT SemiBold; 400..800 supports both
        val vfMedOnly = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "VfMedOnly", fvarWghtRange = 400f to 550f),
            File(dir, "VfMedOnly.ttf"),
        )!!
        val vfMedFamily = OpenTypeTableSniffer.groupFontFilesIntoFamilies(listOf(vfMedOnly)).single()
        assertTrue(vfMedFamily.supportsMedium)
        assertFalse(vfMedFamily.supportsSemiBold)

        val vfSemi = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "VfSemi", fvarWghtRange = 300f to 800f),
            File(dir, "VfSemi.ttf"),
        )!!
        val vfSemiFamily = OpenTypeTableSniffer.groupFontFilesIntoFamilies(listOf(vfSemi)).single()
        assertTrue(vfSemiFamily.supportsMedium)
        assertTrue(vfSemiFamily.supportsSemiBold)
    }

    @Test
    fun widthRange_snifferFvarWdth_customSlotsCacheKeysAndMonoPolicy_workEndToEnd() {
        // 1. EInkFontWidth & EInkFontWidthRange math & bounds
        assertEquals(25, EInkFontWidth.normalizePercent(5))
        assertEquals(25, EInkFontWidth.normalizePercent(27))
        assertEquals(30, EInkFontWidth.normalizePercent(28))
        assertEquals(100, EInkFontWidth.normalizePercent(100))
        assertEquals(200, EInkFontWidth.normalizePercent(250))
        assertEquals("85%", EInkFontWidth.formatPercent(85))

        val notoRange = EInkFontWidthRange.fromAxisBounds(62.5f, 100f, 100f)!!
        assertEquals(EInkFontWidthRange(65, 100, 100), notoRange)
        assertEquals(100, notoRange.effectivePercent(null))
        assertEquals(85, notoRange.effectivePercent(87))
        assertEquals(65, notoRange.effectivePercent(40))
        assertEquals(100, notoRange.effectivePercent(130))
        assertEquals(95, notoRange.stepPercent(100, -1))
        assertEquals(100, notoRange.stepPercent(100, +1))
        assertEquals(65, notoRange.stepPercent(65, -1))

        assertEquals(EInkFontWidthRange(75, 100, 100), EInkFontWidthRange.fromAxisBounds(75f, 100f, 100f))
        assertEquals(EInkFontWidthRange(25, 200, 100), EInkFontWidthRange.fromAxisBounds(10f, 300f, 100f))
        assertEquals(EInkFontWidthRange(80, 120, 100), EInkFontWidthRange.fromAxisBounds(80f, 120f, Float.NaN))
        assertEquals(EInkFontWidthRange(110, 140, 110), EInkFontWidthRange.fromAxisBounds(110f, 140f, 90f))
        assertNull(EInkFontWidthRange.fromAxisBounds(Float.NaN, 100f))
        assertNull(EInkFontWidthRange.fromAxisBounds(0f, 100f))
        assertNull(EInkFontWidthRange.fromAxisBounds(100f, 100f))
        assertNull(EInkFontWidthRange.fromAxisBounds(72f, 74f))
        assertNull(EInkFontWidthRange.fromAxisBounds(250f, 300f))
        assertNull(EInkFontWidthRange.fromAxisBounds(1e20f, 2e20f))

        // 2. Selectable categories & mono fallback policy
        assertEquals(listOf(EInkFontCategory.SERIF, EInkFontCategory.SANS), EInkFontCatalog.selectableCategories)
        assertEquals("lato", EInkFontCatalog.resolveSelectableOrFallback("hack", fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID).id)
        assertEquals("lato", EInkFontCatalog.resolveSelectableOrFallback("system_mono", fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID).id)
        assertEquals("literata", EInkFontCatalog.resolveSelectableOrFallback("hack", fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID).id)
        assertEquals("literata", EInkFontCatalog.resolveSelectableOrFallback("system_mono", fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID).id)
        assertEquals("lato", EInkFontCatalog.resolveSelectableOrFallback("hack", fallbackId = EInkFontCatalog.DEFAULT_READING_MONO_ID).id)
        // Internal resolveOrFallback still finds bundled hack for code blocks
        assertEquals("hack", EInkFontCatalog.resolveOrFallback("hack", fallbackId = EInkFontCatalog.DEFAULT_READING_MONO_ID).id)

        val userMono = EInkFontFamily(
            id = "user_custom_mono",
            displayName = "Arcade Mono",
            category = EInkFontCategory.MONO,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(File("arcade_mono.ttf")),
        )
        val userSans = EInkFontFamily(
            id = "user_custom_sans",
            displayName = "Boreal Sans",
            category = EInkFontCategory.SANS,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(File("boreal_sans.ttf")),
        )
        assertEquals("user_custom_mono", EInkFontCatalog.resolveSelectableOrFallback("user_custom_mono", userFonts = listOf(userMono)).id)
        assertEquals(EInkFontCategory.SANS, EInkFontCatalog.selectableCategoryFor(userMono))
        assertEquals(EInkFontCategory.SERIF, EInkFontCatalog.selectableCategoryFor(EInkFontCatalog.findById("literata")!!))
        val sansWithUserMono = EInkFontCatalog.fontsForCategory(EInkFontCategory.SANS, listOf(userSans, userMono))
        assertEquals(listOf("Arcade Mono", "Boreal Sans"), sansWithUserMono.take(2).map { it.displayName })

        // 3. OpenType fvar wdth sniffing: wdth-only, wght+wdth, and italic intersection
        val dir = tempFolder.newFolder("wdth_fonts")
        val wdthOnlyFile = File(dir, "FlexWidth-Regular.ttf")
        val wdthOnlyParsed = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(
                family1 = "FlexWidth",
                fvarWdthAxis = Triple(75f, 95f, 125f),
            ),
            wdthOnlyFile,
        )!!
        assertFalse(wdthOnlyParsed.isVariableWght)
        assertTrue(wdthOnlyParsed.isVariableWdth)
        assertEquals(75f, wdthOnlyParsed.wdthMin!!, 0.01f)
        assertEquals(95f, wdthOnlyParsed.wdthDefault!!, 0.01f)
        assertEquals(125f, wdthOnlyParsed.wdthMax!!, 0.01f)

        val wdthOnlyFamily = OpenTypeTableSniffer.groupFontFilesIntoFamilies(listOf(wdthOnlyParsed)).single()
        assertEquals(EInkFontWidthRange(75, 125, 95), wdthOnlyFamily.widthRange)
        assertTrue(wdthOnlyFamily.supportsWidth)
        val wdthOnlySrc = wdthOnlyFamily.source as EInkFontSource.CustomFiles
        assertFalse(wdthOnlySrc.isVariableUpright)
        assertTrue(wdthOnlySrc.isVariableWdthUpright)
        assertEquals(EInkFontWidthRange(75, 125, 95), wdthOnlySrc.uprightWidthRange)
        val wdthOnlySlots = resolveCustomFileSlots(wdthOnlySrc, EInkFontWeight.REGULAR, preferredWidthPercent = 85)
        assertTrue(wdthOnlySlots.isNotEmpty())
        assertTrue(wdthOnlySlots.all { it.variationWeight == null && it.width == 85f })
        val wdthOnlyChosen = selectCustomFile(wdthOnlySrc, EInkFontWeight.REGULAR, isBold = false, isItalic = false)
        assertFalse(wdthOnlyChosen.isVariable)
        assertTrue(wdthOnlyChosen.isVariableWdth)
        assertEquals(EInkFontWidthRange(75, 125, 95), wdthOnlyChosen.widthRange)

        // wght+wdth upright (65..125) + italic (75..100) -> intersection 75..100
        val dualUpright = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(
                family1 = "DualAxis",
                fvarWghtRange = 100f to 900f,
                fvarWdthAxis = Triple(62.5f, 100f, 125f),
            ),
            File(dir, "DualAxis-VF.ttf"),
        )!!
        val dualItalic = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(
                family1 = "DualAxis",
                subfamily2 = "Italic",
                fsSelection = 0x01,
                fvarWghtRange = 100f to 900f,
                fvarWdthAxis = Triple(75f, 100f, 100f),
            ),
            File(dir, "DualAxis-Italic-VF.ttf"),
        )!!
        val dualFamily = OpenTypeTableSniffer.groupFontFilesIntoFamilies(listOf(dualUpright, dualItalic)).single()
        assertEquals(EInkFontWidthRange(75, 100, 100), dualFamily.widthRange)
        val dualSrc = dualFamily.source as EInkFontSource.CustomFiles
        assertEquals(EInkFontWidthRange(65, 125, 100), dualSrc.uprightWidthRange)
        assertEquals(EInkFontWidthRange(75, 100, 100), dualSrc.italicWidthRange)
        val dualSlots = resolveCustomFileSlots(dualSrc, EInkFontWeight.MEDIUM, preferredWidthPercent = 80)
        assertTrue(dualSlots.all { it.width == 80f && it.variationWeight != null })

        // Asymmetric upright (65..125 def 100) vs italic (75..100 def 90) clamps consistently via family effectiveWidthPercent
        val asymItalic = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(
                family1 = "AsymAxis",
                subfamily2 = "Italic",
                fsSelection = 0x01,
                fvarWghtRange = 100f to 900f,
                fvarWdthAxis = Triple(75f, 90f, 100f),
            ),
            File(dir, "AsymAxis-Italic-VF.ttf"),
        )!!
        val asymUpright = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(
                family1 = "AsymAxis",
                fvarWghtRange = 100f to 900f,
                fvarWdthAxis = Triple(62.5f, 100f, 125f),
            ),
            File(dir, "AsymAxis-VF.ttf"),
        )!!
        val asymFamily = OpenTypeTableSniffer.groupFontFilesIntoFamilies(listOf(asymUpright, asymItalic)).single()
        val asymSrc = asymFamily.source as EInkFontSource.CustomFiles
        assertEquals(EInkFontWidthRange(75, 100, 100), asymFamily.widthRange)
        val eff65 = asymFamily.effectiveWidthPercent(65)
        val effNull = asymFamily.effectiveWidthPercent(null)
        assertEquals(75, eff65)
        assertEquals(100, effNull)
        assertEquals(
            "'wght' 400, 'wdth' 75",
            resolveCustomFileVariationSettings(
                chosen = selectCustomFile(asymSrc, EInkFontWeight.REGULAR, isBold = false, isItalic = false),
                effectiveWeight = EInkFontWeight.REGULAR,
                effectiveWidthPercent = eff65,
                isBold = false,
            ),
        )
        assertEquals(
            "'wght' 400, 'wdth' 100",
            resolveCustomFileVariationSettings(
                chosen = selectCustomFile(asymSrc, EInkFontWeight.REGULAR, isBold = false, isItalic = true),
                effectiveWeight = EInkFontWeight.REGULAR,
                effectiveWidthPercent = effNull,
                isBold = false,
            ),
        )

        // Malformed/edge fvar tables: truncated axis record, degenerate wdth bounds, and wdth-before-wght ordering
        fun buildRawFvarTable(axisCount: Int, axesBody: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            writeUInt16(out, 1); writeUInt16(out, 0) // major/minor
            writeUInt16(out, 16) // axesArrayOffset
            writeUInt16(out, 2) // reserved
            writeUInt16(out, axisCount)
            writeUInt16(out, 20) // axisSize
            writeUInt16(out, 0); writeUInt16(out, 0) // instances
            out.write(axesBody)
            return out.toByteArray()
        }
        fun axisBytes(tag: String, min: Float, def: Float, max: Float): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag.toByteArray(StandardCharsets.ISO_8859_1))
            writeInt32(out, (min * 65536f).toInt())
            writeInt32(out, (def * 65536f).toInt())
            writeInt32(out, (max * 65536f).toInt())
            writeUInt16(out, 0); writeUInt16(out, 256)
            return out.toByteArray()
        }
        // Truncated wdth axis record (< 20 bytes)
        val truncatedFvar = buildSfntWithTables(
            mapOf(
                "name" to buildRawNameTable(listOf(RawNameRecord(3, 1, 0x0409, 1, "TruncWdth".toByteArray(StandardCharsets.UTF_16BE)))),
                "fvar" to buildRawFvarTable(1, axisBytes("wdth", 75f, 100f, 125f).copyOf(10)),
            ),
        )
        val truncSniffed = OpenTypeTableSniffer.sniffBytes(truncatedFvar, File(dir, "TruncWdth.ttf"))!!
        assertFalse(truncSniffed.isVariableWdth)
        assertNull(truncSniffed.wdthMin)

        // Degenerate wdth bounds (min <= 0 and max <= min)
        val negWdth = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "NegWdth", fvarWdthAxis = Triple(-10f, 100f, 100f)),
            File(dir, "NegWdth.ttf"),
        )!!
        assertFalse(negWdth.isVariableWdth)
        val flatWdth = OpenTypeTableSniffer.sniffBytes(
            buildMinimalSfnt(family1 = "FlatWdth", fvarWdthAxis = Triple(100f, 100f, 100f)),
            File(dir, "FlatWdth.ttf"),
        )!!
        assertFalse(flatWdth.isVariableWdth)

        // wdth appearing before wght in fvar
        val wdthFirstSfnt = buildSfntWithTables(
            mapOf(
                "name" to buildRawNameTable(listOf(RawNameRecord(3, 1, 0x0409, 1, "WdthFirst".toByteArray(StandardCharsets.UTF_16BE)))),
                "fvar" to buildFvarTable(
                    listOf(
                        FvarAxisSpec("wdth", 75f, 100f, 125f),
                        FvarAxisSpec("wght", 200f, 400f, 800f),
                    ),
                ),
            ),
        )
        val wdthFirstSniffed = OpenTypeTableSniffer.sniffBytes(wdthFirstSfnt, File(dir, "WdthFirst.ttf"))!!
        assertTrue(wdthFirstSniffed.isVariableWdth)
        assertTrue(wdthFirstSniffed.isVariableWght)
        assertEquals(75f, wdthFirstSniffed.wdthMin!!, 0.01f)
        assertEquals(125f, wdthFirstSniffed.wdthMax!!, 0.01f)
        assertEquals(200f, wdthFirstSniffed.wghtMin!!, 0.01f)
        assertEquals(800f, wdthFirstSniffed.wghtMax!!, 0.01f)

        // 4. CustomFontStore manifest persists wdth columns and reads legacy 9-column manifests
        val manifestDir = tempFolder.newFolder("wdth_manifest")
        val keptVf = File(manifestDir, "FlexWidth.ttf").apply {
            writeBytes(buildMinimalSfnt(family1 = "FlexWidth", fvarWdthAxis = Triple(75f, 95f, 125f)))
        }
        CustomFontStore.writeManifest(
            manifestDir,
            listOf(wdthOnlyParsed.copy(file = keptVf)),
        )
        val reloadedManifest = CustomFontStore.readCachedManifest(manifestDir).single()
        assertTrue(reloadedManifest.isVariableWdth)
        assertEquals(75f, reloadedManifest.wdthMin!!, 0.01f)
        assertEquals(95f, reloadedManifest.wdthDefault!!, 0.01f)
        assertEquals(125f, reloadedManifest.wdthMax!!, 0.01f)

        File(manifestDir, "manifest.tsv").writeText(
            "FlexWidth.ttf\tFlexWidth\tRegular\tserif\t400\tfalse\tfalse\t\t\n",
        )
        val legacyManifest = CustomFontStore.readCachedManifest(manifestDir).single()
        assertFalse(legacyManifest.isVariableWdth)
        assertNull(legacyManifest.wdthMin)

        // 5. ComposeFontCacheKey distinguishes effective widths and shares default/non-width entries
        clearComposeFontCacheForTest()
        val notoFamily = EInkFontCatalog.findById("noto_serif")!!
        val notoDefault = notoFamily.toComposeFontFamily(EInkFontWeight.REGULAR, preferredWidthPercent = null)
        val noto100 = notoFamily.toComposeFontFamily(EInkFontWeight.REGULAR, preferredWidthPercent = 100)
        val noto85 = notoFamily.toComposeFontFamily(EInkFontWeight.REGULAR, preferredWidthPercent = 85)
        assertSame(notoDefault, noto100)
        assertNotSame(notoDefault, noto85)
        assertSame(noto85, peekCachedComposeFontFamily(notoFamily, EInkFontWeight.REGULAR, preferredWidthPercent = 87))

        val literataFamily = EInkFontCatalog.findById("literata")!!
        val litNull = literataFamily.toComposeFontFamily(EInkFontWeight.REGULAR, preferredWidthPercent = null)
        val lit85 = literataFamily.toComposeFontFamily(EInkFontWeight.REGULAR, preferredWidthPercent = 85)
        assertSame(litNull, lit85)
    }

    private data class RawNameRecord(
        val platformId: Int,
        val encodingId: Int,
        val languageId: Int,
        val nameId: Int,
        val bytes: ByteArray,
    )

    private fun buildRawNameTable(records: List<RawNameRecord>): ByteArray {
        val stringBuf = ByteArrayOutputStream()
        val offsets = records.map { rec ->
            val off = stringBuf.size()
            stringBuf.write(rec.bytes)
            off to rec.bytes.size
        }
        val headerSize = 6 + records.size * 12
        val out = ByteArrayOutputStream()
        writeUInt16(out, 0)
        writeUInt16(out, records.size)
        writeUInt16(out, headerSize)
        records.forEachIndexed { idx, rec ->
            val (off, len) = offsets[idx]
            writeUInt16(out, rec.platformId)
            writeUInt16(out, rec.encodingId)
            writeUInt16(out, rec.languageId)
            writeUInt16(out, rec.nameId)
            writeUInt16(out, len)
            writeUInt16(out, off)
        }
        out.write(stringBuf.toByteArray())
        return out.toByteArray()
    }
}
