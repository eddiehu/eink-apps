package com.epod.eink.ui.font

import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.ResourceFont
import com.epod.eink.security.EphemeralMemorySharedPreferences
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

        val truncatedTable = buildMinimalSfnt(family1 = "Truncated").copyOf(20)
        assertNull(OpenTypeTableSniffer.sniffBytes(truncatedTable))
    }

    @Test
    fun catalog_registers12BundledFontsSortsUserAboveBundledAndResolvesFallbacks() {
        val bundled = EInkFontCatalog.bundledFonts
        assertEquals(12, bundled.size)
        assertEquals(6, bundled.count { it.category == EInkFontCategory.SERIF })
        assertEquals(5, bundled.count { it.category == EInkFontCategory.SANS })
        assertEquals(1, bundled.count { it.category == EInkFontCategory.MONO })
        assertEquals(12, bundled.map { it.id }.toSet().size)

        // Verify static 400+700 fonts report supportsMedium = false
        for (noMedId in listOf("pt_serif", "lato", "noto_sans", "pt_sans", "hack")) {
            val font = EInkFontCatalog.findById(noMedId)!!
            assertFalse("Expected supportsMedium=false for $noMedId", font.supportsMedium)
            assertEquals(EInkFontWeight.REGULAR, font.effectiveWeight(EInkFontWeight.MEDIUM))
        }
        // Verify VFs + Fira Sans support Medium
        for (medId in listOf("alegreya", "bitter", "gelasio", "literata", "vollkorn", "atkinson_hyperlegible", "fira_sans")) {
            val font = EInkFontCatalog.findById(medId)!!
            assertTrue("Expected supportsMedium=true for $medId", font.supportsMedium)
            assertEquals(EInkFontWeight.MEDIUM, font.effectiveWeight(EInkFontWeight.MEDIUM))
        }

        // Verify opsz=15f optical sizing on [opsz,wght] bundled fonts and variation formatting
        val opszIds = setOf("literata")
        for (font in bundled) {
            val src = font.source
            if (src is EInkFontSource.VariableResources) {
                if (font.id in opszIds) {
                    assertEquals("Expected opticalSize=15f for ${font.id}", 15f, src.opticalSize!!, 0.01f)
                } else {
                    assertNull("Expected null opticalSize for ${font.id}", src.opticalSize)
                }
            }
        }
        assertEquals("'wght' 500", buildFontVariationSettingsString(weight = 500))
        assertEquals("'wght' 400, 'opsz' 15", buildFontVariationSettingsString(weight = 400, opticalSize = 15f))
        assertEquals("'wght' 500, 'opsz' 15.5", buildFontVariationSettingsString(weight = 500, opticalSize = 15.5f))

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
        assertEquals(6, bundledSerifs.size)
        assertTrue(bundledSerifs.none { it.isUserFont })
        assertTrue("PT Serif" in bundledSerifs.map { it.displayName })
        assertEquals(bundledSerifs.map { it.displayName }.sorted(), bundledSerifs.map { it.displayName })

        val sansList = EInkFontCatalog.fontsForCategory(
            category = EInkFontCategory.SANS,
            userFonts = listOf(userZebra, userAlpha, userSans),
        )
        assertEquals(listOf("My Sans"), sansList.take(1).map { it.displayName })
        assertTrue(sansList.take(1).all { it.isUserFont })
        val bundledSans = sansList.drop(1)
        assertEquals(5, bundledSans.size)
        assertTrue(bundledSans.none { it.isUserFont })
        assertTrue("PT Sans" in bundledSans.map { it.displayName })
        assertEquals(bundledSans.map { it.displayName }.sorted(), bundledSans.map { it.displayName })

        // Missing user font and removed legacy bundled IDs fall back cleanly
        val fallback = EInkFontCatalog.resolveOrFallback(
            fontId = "user_deleted_font",
            userFonts = emptyList(),
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
        assertEquals("literata", fallback.id)
        for (removedId in listOf("system_sans", "noto_serif", "inter", "jetbrains_mono")) {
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

        val customSelection = EInkFontSelection("atkinson_hyperlegible", EInkFontWeight.MEDIUM)
        writeUiFontToPrefs(prefs, customSelection)
        assertEquals(customSelection, readUiFontFromPrefs(prefs))

        val defaultTypo = buildEInkTypography(EInkFontSelection("lato", EInkFontWeight.REGULAR))
        assertTrue(defaultTypo.body.fontFamily != FontFamily.SansSerif)
        assertEquals(FontWeight.Medium, defaultTypo.body.fontWeight)
        assertEquals(FontWeight.Bold, defaultTypo.headerTitle.fontWeight)
        assertEquals(false, defaultTypo.body.platformStyle?.paragraphStyle?.includeFontPadding)

        val atkinsonTypo = buildEInkTypography(EInkFontSelection("atkinson_hyperlegible", EInkFontWeight.MEDIUM))
        assertTrue(atkinsonTypo.body.fontFamily != FontFamily.SansSerif)
        assertEquals(FontWeight.Medium, atkinsonTypo.body.fontWeight)
        assertEquals(FontWeight.SemiBold, atkinsonTypo.caption.fontWeight)
        assertEquals(FontWeight.Bold, atkinsonTypo.rowTitle.fontWeight)
        assertEquals(FontWeight.Bold, atkinsonTypo.headerTitle.fontWeight)

        // UI / REGULAR mode keeps distinct Normal (400) vs Medium (500) vs Bold (700) faces for StaticResources
        val firaSans = EInkFontCatalog.findById("fira_sans")!!
        val firaRegFamily = firaSans.toComposeFontFamily(EInkFontWeight.REGULAR) as FontListFontFamily
        val firaNormalFont = firaRegFamily.fonts.first { it.weight == FontWeight.Normal } as ResourceFont
        val firaMedFont = firaRegFamily.fonts.first { it.weight == FontWeight.Medium } as ResourceFont
        val firaBoldFont = firaRegFamily.fonts.first { it.weight == FontWeight.Bold } as ResourceFont
        assertTrue(firaNormalFont.resId != firaMedFont.resId)
        assertTrue(firaMedFont.resId != firaBoldFont.resId)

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

        // Static 4-style bundled families (PT Serif & PT Sans) expose distinct Regular/Italic/Bold/BoldItalic resources
        for (staticId in listOf("pt_serif", "pt_sans")) {
            val composeFamily = EInkFontCatalog.findById(staticId)!!.toComposeFontFamily(EInkFontWeight.REGULAR) as FontListFontFamily
            val regRes = composeFamily.fonts.first { it.weight == FontWeight.Normal && it.style == FontStyle.Normal } as ResourceFont
            val italRes = composeFamily.fonts.first { it.weight == FontWeight.Normal && it.style == FontStyle.Italic } as ResourceFont
            val boldRes = composeFamily.fonts.first { it.weight == FontWeight.Bold && it.style == FontStyle.Normal } as ResourceFont
            val biRes = composeFamily.fonts.first { it.weight == FontWeight.Bold && it.style == FontStyle.Italic } as ResourceFont
            assertEquals(4, setOf(regRes.resId, italRes.resId, boldRes.resId, biRes.resId).size)
        }

        // Validate all 38 bundled font assets in src/main/res/font regardless of module vs repo-root CWD
        val resFontDir = listOf(
            File("src/main/res/font"),
            File("core-eink/src/main/res/font"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected core-eink/src/main/res/font directory to exist", resFontDir)
        val ttfFiles = resFontDir!!.listFiles { f -> f.extension == "ttf" }.orEmpty()
        assertEquals(38, ttfFiles.size)
        for (ttf in ttfFiles) {
            val sniffed = OpenTypeTableSniffer.sniff(ttf)
            assertNotNull("Bundled font failed sniffer: ${ttf.name}", sniffed)
        }

        val expectedPtAssets = listOf(
            Triple("pt_serif_regular.ttf", EInkFontCategory.SERIF, 400 to false),
            Triple("pt_serif_italic.ttf", EInkFontCategory.SERIF, 400 to true),
            Triple("pt_serif_bold.ttf", EInkFontCategory.SERIF, 700 to false),
            Triple("pt_serif_bold_italic.ttf", EInkFontCategory.SERIF, 700 to true),
            Triple("pt_sans_regular.ttf", EInkFontCategory.SANS, 400 to false),
            Triple("pt_sans_italic.ttf", EInkFontCategory.SANS, 400 to true),
            Triple("pt_sans_bold.ttf", EInkFontCategory.SANS, 700 to false),
            Triple("pt_sans_bold_italic.ttf", EInkFontCategory.SANS, 700 to true),
        )
        for ((fileName, expectedCat, stylePair) in expectedPtAssets) {
            val (expectedWeight, expectedItalic) = stylePair
            val sniffed = OpenTypeTableSniffer.sniff(File(resFontDir, fileName))!!
            assertEquals("Category mismatch for $fileName", expectedCat, sniffed.category)
            assertEquals("Weight mismatch for $fileName", expectedWeight, sniffed.usWeightClass)
            assertEquals("Italic mismatch for $fileName", expectedItalic, sniffed.isItalic)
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

        // Bundled font survives evictCustomComposeFontCache(), user/custom fonts do not
        val bundled = EInkFontCatalog.findById("atkinson_hyperlegible")!!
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

    private fun buildSfntWithTables(
        tables: Map<String, ByteArray>,
        sfntVersion: Int = 0x00010000,
    ): ByteArray {
        val numTables = tables.size
        val headerSize = 12 + numTables * 16
        val out = ByteArrayOutputStream()
        writeInt32(out, sfntVersion)
        writeUInt16(out, numTables)
        writeUInt16(out, 16)
        writeUInt16(out, 0)
        writeUInt16(out, 0)

        var currentOffset = headerSize
        for ((tag, data) in tables) {
            out.write(tag.toByteArray(StandardCharsets.ISO_8859_1))
            writeInt32(out, 0)
            writeInt32(out, currentOffset)
            writeInt32(out, data.size)
            currentOffset += data.size
        }
        for ((_, data) in tables) {
            out.write(data)
        }
        return out.toByteArray()
    }

    private fun buildMinimalSfnt(
        sfntVersion: Int = 0x00010000,
        family1: String = "Test Font",
        subfamily2: String = "Regular",
        family16: String? = null,
        subfamily17: String? = null,
        usWeightClass: Int = 400,
        sFamilyClass: Int = 0,
        panose: ByteArray = ByteArray(10),
        fsSelection: Int = 0x40,
        isFixedPitch: Long = 0L,
        macStyle: Int = 0,
        fvarWghtRange: Pair<Float, Float>? = null,
    ): ByteArray {
        val tables = LinkedHashMap<String, ByteArray>()
        tables["name"] = buildNameTable(
            family1 = family1,
            subfamily2 = subfamily2,
            family16 = family16,
            subfamily17 = subfamily17,
        )
        tables["OS/2"] = buildOs2Table(usWeightClass, sFamilyClass, panose, fsSelection)
        tables["post"] = buildPostTable(isFixedPitch)
        tables["head"] = buildHeadTable(macStyle)
        if (fvarWghtRange != null) {
            tables["fvar"] = buildFvarTable(fvarWghtRange.first, fvarWghtRange.second)
        }

        val numTables = tables.size
        val headerSize = 12 + numTables * 16
        val out = ByteArrayOutputStream()
        writeInt32(out, sfntVersion)
        writeUInt16(out, numTables)
        writeUInt16(out, 16)
        writeUInt16(out, 0)
        writeUInt16(out, 0)

        var currentOffset = headerSize
        for ((tag, data) in tables) {
            out.write(tag.toByteArray(StandardCharsets.ISO_8859_1))
            writeInt32(out, 0)
            writeInt32(out, currentOffset)
            writeInt32(out, data.size)
            currentOffset += data.size
        }
        for ((_, data) in tables) {
            out.write(data)
        }
        return out.toByteArray()
    }

    private fun buildNameTable(
        family1: String,
        subfamily2: String,
        family16: String?,
        subfamily17: String?,
    ): ByteArray {
        val records = buildList {
            add(1 to family1)
            add(2 to subfamily2)
            if (family16 != null) add(16 to family16)
            if (subfamily17 != null) add(17 to subfamily17)
        }
        val stringBuf = ByteArrayOutputStream()
        val encodedOffsets = ArrayList<Pair<Int, Int>>(records.size)
        for ((_, value) in records) {
            val bytes = value.toByteArray(StandardCharsets.UTF_16BE)
            encodedOffsets += stringBuf.size() to bytes.size
            stringBuf.write(bytes)
        }
        val headerSize = 6 + records.size * 12
        val out = ByteArrayOutputStream()
        writeUInt16(out, 0)
        writeUInt16(out, records.size)
        writeUInt16(out, headerSize)
        records.forEachIndexed { idx, (nameId, _) ->
            val (off, len) = encodedOffsets[idx]
            writeUInt16(out, 3) // Windows
            writeUInt16(out, 1) // Unicode BMP
            writeUInt16(out, 0x0409) // en-US
            writeUInt16(out, nameId)
            writeUInt16(out, len)
            writeUInt16(out, off)
        }
        out.write(stringBuf.toByteArray())
        return out.toByteArray()
    }

    private fun buildOs2Table(
        usWeightClass: Int,
        sFamilyClass: Int,
        panose: ByteArray,
        fsSelection: Int,
    ): ByteArray {
        val bytes = ByteArray(78)
        putUInt16(bytes, 4, usWeightClass)
        putUInt16(bytes, 30, sFamilyClass)
        panose.copyInto(bytes, destinationOffset = 32, startIndex = 0, endIndex = minOf(10, panose.size))
        putUInt16(bytes, 62, fsSelection)
        return bytes
    }

    private fun buildPostTable(isFixedPitch: Long): ByteArray {
        val bytes = ByteArray(32)
        putInt32(bytes, 12, isFixedPitch.toInt())
        return bytes
    }

    private fun buildHeadTable(macStyle: Int): ByteArray {
        val bytes = ByteArray(54)
        putUInt16(bytes, 44, macStyle)
        return bytes
    }

    private fun buildFvarTable(minWght: Float, maxWght: Float): ByteArray {
        val bytes = ByteArray(16 + 20)
        putUInt16(bytes, 4, 16) // axesArrayOffset
        putUInt16(bytes, 8, 1) // axisCount
        putUInt16(bytes, 10, 20) // axisSize
        "wght".toByteArray(StandardCharsets.ISO_8859_1).copyInto(bytes, 16)
        putInt32(bytes, 20, (minWght * 65536f).toInt())
        putInt32(bytes, 24, (400f * 65536f).toInt())
        putInt32(bytes, 28, (maxWght * 65536f).toInt())
        return bytes
    }

    private fun writeUInt16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeInt32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun putUInt16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    private fun putInt32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }
}
