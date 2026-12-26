package com.epod.eink.ui.components

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.LoadedFontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.font.resolveAsTypeface
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkFontWidthRange
import com.epod.eink.ui.font.PlatformSlotComposeFont
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoreEInkVariableFontNativeGraphicsTest {

    @Test
    fun variableBundledAndCustomFonts_resolveDistinctComposeWeightsAndItalicTypefaces() {
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = createFontFamilyResolver(context)

        for (fontId in listOf(
            "atkinson_hyperlegible_next",
            "jost",
            "inter",
            "roboto",
            "bitter",
            "literata",
            "noto_serif",
            "vollkorn",
        )) {
            val family = EInkFontCatalog.findById(fontId)!!
            val regCompose = family.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            assertFalse("$fontId must not wrap into LoadedFontFamily", regCompose is LoadedFontFamily)
            assertTrue("$fontId should build FontListFontFamily", regCompose is FontListFontFamily)
            val regList = regCompose as FontListFontFamily
            assertTrue(regList.fonts.all { it is PlatformSlotComposeFont })

            val tfNormal = resolver.resolveAsTypeface(regCompose, FontWeight.Normal, FontStyle.Normal).value
            val tfMedium = resolver.resolveAsTypeface(regCompose, FontWeight.Medium, FontStyle.Normal).value
            val tfSemi = resolver.resolveAsTypeface(regCompose, FontWeight.SemiBold, FontStyle.Normal).value
            val tfBold = resolver.resolveAsTypeface(regCompose, FontWeight.Bold, FontStyle.Normal).value
            val tfItalic = resolver.resolveAsTypeface(regCompose, FontWeight.Normal, FontStyle.Italic).value
            val tfBoldItalic = resolver.resolveAsTypeface(regCompose, FontWeight.Bold, FontStyle.Italic).value

            assertEquals("$fontId Normal weight", 400, tfNormal.weight)
            assertFalse(tfNormal.isBold)
            assertFalse(tfNormal.isItalic)

            assertEquals("$fontId Medium weight", 500, tfMedium.weight)
            assertEquals("$fontId SemiBold weight", 600, tfSemi.weight)
            assertEquals("$fontId Bold weight", 700, tfBold.weight)
            assertTrue("$fontId Bold must report isBold", tfBold.isBold)
            assertFalse(tfBold.isItalic)

            assertTrue("$fontId Italic must report isItalic", tfItalic.isItalic)
            assertFalse(tfItalic.isBold)

            assertEquals("$fontId BoldItalic weight", 700, tfBoldItalic.weight)
            assertTrue("$fontId BoldItalic must report isBold", tfBoldItalic.isBold)
            assertTrue("$fontId BoldItalic must report isItalic", tfBoldItalic.isItalic)

            val medCompose = family.toComposeFontFamily(EInkFontWeight.MEDIUM, context) as FontListFontFamily
            val medBaseTf = resolver.resolveAsTypeface(medCompose, FontWeight.Normal, FontStyle.Normal).value
            val medBoldTf = resolver.resolveAsTypeface(medCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals("$fontId Med-Normal slot weight matches Normal request", 400, medBaseTf.weight)
            assertEquals("$fontId Med-Bold weight", 700, medBoldTf.weight)
            assertTrue("$fontId Med-Bold must remain bold", medBoldTf.isBold)

            fun measureSampleInk(tf: Typeface): Long {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 48f
                    typeface = tf
                }
                val bmp = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                Canvas(bmp).drawText("Heng", 12f, 58f, paint)
                var ink = 0L
                for (y in 0 until bmp.height) {
                    for (x in 0 until bmp.width) {
                        ink += (255 - Color.red(bmp.getPixel(x, y))).toLong()
                    }
                }
                bmp.recycle()
                return ink
            }
            val regInk = measureSampleInk(tfNormal)
            val medSlotInk = measureSampleInk(tfMedium)
            val medBaseInk = measureSampleInk(medBaseTf)
            val boldInk = measureSampleInk(tfBold)
            assertTrue("$fontId Med-Normal ink ($medBaseInk) must exceed Regular ink ($regInk)", medBaseInk > regInk)
            assertEquals("$fontId Med-Normal ink must match Regular->Medium slot ink", medSlotInk, medBaseInk)
            assertTrue("$fontId Bold ink ($boldInk) must exceed Med ink ($medSlotInk)", boldInk > medSlotInk)

            val semiCompose = family.toComposeFontFamily(EInkFontWeight.SEMIBOLD, context) as FontListFontFamily
            val semiBaseTf = resolver.resolveAsTypeface(semiCompose, FontWeight.Normal, FontStyle.Normal).value
            val semiBoldTf = resolver.resolveAsTypeface(semiCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals("$fontId Semi-Normal slot weight", 400, semiBaseTf.weight)
            assertEquals("$fontId Semi-Bold slot weight", 700, semiBoldTf.weight)
            assertTrue("$fontId Semi-Bold must remain bold", semiBoldTf.isBold)

            val semiBaseInk = measureSampleInk(semiBaseTf)
            val semiBoldInk = measureSampleInk(semiBoldTf)
            assertTrue("$fontId Semi-Normal ink ($semiBaseInk) must exceed Med ink ($medBaseInk)", semiBaseInk > medBaseInk)
            assertTrue("$fontId Semi-Bold ink ($semiBoldInk) must exceed Semi-Normal ink ($semiBaseInk)", semiBoldInk > semiBaseInk)

            val androidSemiTf = family.resolveAndroidTypefaceOrNull(context, EInkFontWeight.SEMIBOLD, Typeface.NORMAL)!!
            val androidSemiBoldTf = family.resolveAndroidTypefaceOrNull(context, EInkFontWeight.SEMIBOLD, Typeface.BOLD)!!
            assertEquals("$fontId Android Semi-Normal ink matches Compose", semiBaseInk, measureSampleInk(androidSemiTf))
            assertEquals("$fontId Android Semi-Bold ink matches Compose", semiBoldInk, measureSampleInk(androidSemiBoldTf))
        }

        // Verify wdth axis defaults to 100 and narrows Noto Serif (65..100) and Roboto (75..100)
        // in both Android Typeface and Compose FontFamily resolution
        for ((fontId, narrowPercent) in listOf("noto_serif" to 70, "roboto" to 75)) {
            val family = EInkFontCatalog.findById(fontId)!!
            val defaultTf = family.resolveAndroidTypefaceOrNull(context, EInkFontWeight.REGULAR, Typeface.NORMAL, preferredWidthPercent = null)!!
            val explicit100Tf = family.resolveAndroidTypefaceOrNull(context, EInkFontWeight.REGULAR, Typeface.NORMAL, preferredWidthPercent = 100)!!
            val narrowTf = family.resolveAndroidTypefaceOrNull(context, EInkFontWeight.REGULAR, Typeface.NORMAL, preferredWidthPercent = narrowPercent)!!
            val defaultAdvance = Paint().apply { textSize = 48f; typeface = defaultTf }.measureText("Hamburgefonstiv")
            val explicit100Advance = Paint().apply { textSize = 48f; typeface = explicit100Tf }.measureText("Hamburgefonstiv")
            val narrowAdvance = Paint().apply { textSize = 48f; typeface = narrowTf }.measureText("Hamburgefonstiv")
            assertEquals("$fontId default width must equal 100%", explicit100Advance, defaultAdvance, 0.01f)
            assertTrue(
                "$fontId (wdth=$narrowPercent) advance $narrowAdvance must be narrower than wdth=100 ($defaultAdvance)",
                narrowAdvance < defaultAdvance,
            )

            val composeWide = family.toComposeFontFamily(EInkFontWeight.REGULAR, context, preferredWidthPercent = 100)
            val composeNarrow = family.toComposeFontFamily(EInkFontWeight.REGULAR, context, preferredWidthPercent = narrowPercent)
            val composeWideTf = resolver.resolveAsTypeface(composeWide, FontWeight.Normal, FontStyle.Normal).value
            val composeNarrowTf = resolver.resolveAsTypeface(composeNarrow, FontWeight.Normal, FontStyle.Normal).value
            val composeWideAdvance = Paint().apply { textSize = 48f; typeface = composeWideTf }.measureText("Hamburgefonstiv")
            val composeNarrowAdvance = Paint().apply { textSize = 48f; typeface = composeNarrowTf }.measureText("Hamburgefonstiv")
            assertTrue(
                "$fontId Compose wdth=$narrowPercent ($composeNarrowAdvance) must be narrower than 100 ($composeWideAdvance)",
                composeNarrowAdvance < composeWideAdvance,
            )
        }

        // Verify native Skia/Minikin rasterization actually renders Jost Bold heavier than Jost Medium & Regular
        val jostCompose = EInkFontCatalog.findById("jost")!!.toComposeFontFamily(EInkFontWeight.REGULAR, context)
        fun sampleInkAndWidth(weight: FontWeight): Pair<Long, Float> {
            val tf = resolver.resolveAsTypeface(jostCompose, weight, FontStyle.Normal).value
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 48f
                typeface = tf
            }
            val bmp = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            Canvas(bmp).drawText("Heng", 12f, 58f, paint)
            var ink = 0L
            for (y in 0 until bmp.height) {
                for (x in 0 until bmp.width) {
                    ink += (255 - Color.red(bmp.getPixel(x, y))).toLong()
                }
            }
            bmp.recycle()
            return ink to paint.measureText("Heng")
        }
        val (ink400, w400) = sampleInkAndWidth(FontWeight.Normal)
        val (ink500, w500) = sampleInkAndWidth(FontWeight.Medium)
        val (ink700, w700) = sampleInkAndWidth(FontWeight.Bold)
        assertTrue("Expected Jost 500 ink ($ink500) > 400 ink ($ink400)", ink500 > ink400)
        assertTrue("Expected Jost 700 ink ($ink700) > 500 ink ($ink500)", ink700 > ink500)
        assertTrue("Expected Jost 700 advance ($w700) > 400 advance ($w400)", w700 > w400)

        // Also test CustomFiles (both variable VF files and multi-file static cuts)
        val resFontDir = listOf(File("src/main/res/font"), File("core-eink/src/main/res/font"))
            .firstOrNull { it.isDirectory }
        assertNotNull(resFontDir)
        val tempRoot = File(context.cacheDir, "custom_compose_font_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val customVf = File(tempRoot, "CustomJost.ttf")
            File(resFontDir!!, "jost_vf.ttf").copyTo(customVf, overwrite = true)
            val customVfItal = File(tempRoot, "CustomJost-Italic.ttf")
            File(resFontDir, "jost_italic_vf.ttf").copyTo(customVfItal, overwrite = true)
            val customVfFamily = EInkFontFamily(
                id = "user_jost_vf",
                displayName = "User Jost",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = true,
                supportsSemiBold = true,
                source = EInkFontSource.CustomFiles(
                    regularFile = customVf,
                    italicFile = customVfItal,
                    isVariableUpright = true,
                    isVariableItalic = true,
                    uprightMinWeight = 100,
                    uprightMaxWeight = 900,
                    italicMinWeight = 100,
                    italicMaxWeight = 900,
                    supportsMedium = true,
                    supportsSemiBold = true,
                    fileStamp = 1L,
                ),
            )
            val userVfCompose = customVfFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            assertFalse(userVfCompose is LoadedFontFamily)
            val userVfNormal = resolver.resolveAsTypeface(userVfCompose, FontWeight.Normal, FontStyle.Normal).value
            val userVfMedSlot = resolver.resolveAsTypeface(userVfCompose, FontWeight.Medium, FontStyle.Normal).value
            val userVfBold = resolver.resolveAsTypeface(userVfCompose, FontWeight.Bold, FontStyle.Normal).value
            val userVfItal = resolver.resolveAsTypeface(userVfCompose, FontWeight.Normal, FontStyle.Italic).value
            assertEquals(700, userVfBold.weight)
            assertTrue(userVfBold.isBold)
            assertTrue(userVfItal.isItalic)

            val userVfMedCompose = customVfFamily.toComposeFontFamily(EInkFontWeight.MEDIUM, context)
            val userVfMedNormal = resolver.resolveAsTypeface(userVfMedCompose, FontWeight.Normal, FontStyle.Normal).value
            assertEquals(400, userVfMedNormal.weight)

            val userVfSemiCompose = customVfFamily.toComposeFontFamily(EInkFontWeight.SEMIBOLD, context)
            val userVfSemiNormal = resolver.resolveAsTypeface(userVfSemiCompose, FontWeight.Normal, FontStyle.Normal).value
            val userVfSemiBold = resolver.resolveAsTypeface(userVfSemiCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals(400, userVfSemiNormal.weight)
            assertEquals(700, userVfSemiBold.weight)
            assertTrue(userVfSemiBold.isBold)

            fun measureCustomInk(tf: Typeface): Long {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 48f
                    typeface = tf
                }
                val bmp = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                Canvas(bmp).drawText("Heng", 12f, 58f, paint)
                var ink = 0L
                for (y in 0 until bmp.height) {
                    for (x in 0 until bmp.width) {
                        ink += (255 - Color.red(bmp.getPixel(x, y))).toLong()
                    }
                }
                bmp.recycle()
                return ink
            }
            val userVfRegInk = measureCustomInk(userVfNormal)
            val userVfMedSlotInk = measureCustomInk(userVfMedSlot)
            val userVfMedNormalInk = measureCustomInk(userVfMedNormal)
            val userVfSemiNormalInk = measureCustomInk(userVfSemiNormal)
            val userVfSemiBoldInk = measureCustomInk(userVfSemiBold)
            assertTrue("Custom VF Med Normal ink ($userVfMedNormalInk) > Regular ink ($userVfRegInk)", userVfMedNormalInk > userVfRegInk)
            assertEquals(userVfMedSlotInk, userVfMedNormalInk)
            assertTrue("Custom VF Semi Normal ink ($userVfSemiNormalInk) > Med ink ($userVfMedNormalInk)", userVfSemiNormalInk > userVfMedNormalInk)
            assertTrue("Custom VF Semi Bold ink ($userVfSemiBoldInk) > Semi ink ($userVfSemiNormalInk)", userVfSemiBoldInk > userVfSemiNormalInk)

            val staticReg = File(tempRoot, "StaticLato-Regular.ttf")
            val staticMed = File(tempRoot, "StaticLato-Medium.ttf")
            val staticBold = File(tempRoot, "StaticLato-Bold.ttf")
            File(resFontDir, "lato_regular.ttf").copyTo(staticReg, overwrite = true)
            File(resFontDir, "lato_bold.ttf").copyTo(staticMed, overwrite = true)
            File(resFontDir, "lato_bold.ttf").copyTo(staticBold, overwrite = true)
            val customStaticFamily = EInkFontFamily(
                id = "user_lato_static",
                displayName = "User Lato",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = false,
                source = EInkFontSource.CustomFiles(
                    regularFile = staticReg,
                    boldFile = staticBold,
                    supportsMedium = false,
                    fileStamp = 2L,
                ),
            )
            val userStaticCompose = customStaticFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            assertFalse(userStaticCompose is LoadedFontFamily)
            val userStaticBold = resolver.resolveAsTypeface(userStaticCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals(700, userStaticBold.weight)
            assertTrue(userStaticBold.isBold)

            val customStaticWithMedFamily = EInkFontFamily(
                id = "user_lato_static_med",
                displayName = "User Lato Med",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = true,
                source = EInkFontSource.CustomFiles(
                    regularFile = staticReg,
                    mediumFile = staticMed,
                    boldFile = staticBold,
                    supportsMedium = true,
                    fileStamp = 3L,
                ),
            )
            val userStaticRegCompose = customStaticWithMedFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            val userStaticMedCompose = customStaticWithMedFamily.toComposeFontFamily(EInkFontWeight.MEDIUM, context)
            val userStaticRegNormal = resolver.resolveAsTypeface(userStaticRegCompose, FontWeight.Normal, FontStyle.Normal).value
            val userStaticMedNormal = resolver.resolveAsTypeface(userStaticMedCompose, FontWeight.Normal, FontStyle.Normal).value
            val userStaticMedBold = resolver.resolveAsTypeface(userStaticMedCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals(400, userStaticMedNormal.weight)
            assertEquals(700, userStaticMedBold.weight)
            assertTrue(userStaticMedBold.isBold)
            assertTrue(
                "Custom static Med Normal ink (${measureCustomInk(userStaticMedNormal)}) must exceed Regular ink (${measureCustomInk(userStaticRegNormal)})",
                measureCustomInk(userStaticMedNormal) > measureCustomInk(userStaticRegNormal),
            )

            // Custom variable-width font (both wght+wdth and wdth-only modes) narrows advance width
            val customRoboto = File(tempRoot, "CustomRoboto.ttf")
            File(resFontDir, "roboto_vf.ttf").copyTo(customRoboto, overwrite = true)
            val customWdthRange = EInkFontWidthRange(75, 100, 100)
            val customWdthOnlyFamily = EInkFontFamily(
                id = "user_roboto_wdth_only",
                displayName = "User Roboto Width",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = false,
                widthRange = customWdthRange,
                source = EInkFontSource.CustomFiles(
                    regularFile = customRoboto,
                    isVariableUpright = false,
                    isVariableWdthUpright = true,
                    uprightWidthRange = customWdthRange,
                    fileStamp = 4L,
                ),
            )
            val customWideTf = customWdthOnlyFamily.resolveAndroidTypefaceOrNull(context, EInkFontWeight.REGULAR, Typeface.NORMAL, preferredWidthPercent = 100)!!
            val customNarrowTf = customWdthOnlyFamily.resolveAndroidTypefaceOrNull(context, EInkFontWeight.REGULAR, Typeface.NORMAL, preferredWidthPercent = 75)!!
            val customWideAdv = Paint().apply { textSize = 48f; typeface = customWideTf }.measureText("Hamburgefonstiv")
            val customNarrowAdv = Paint().apply { textSize = 48f; typeface = customNarrowTf }.measureText("Hamburgefonstiv")
            assertTrue(
                "Custom wdth-only VF at 75% ($customNarrowAdv) must be narrower than 100% ($customWideAdv)",
                customNarrowAdv < customWideAdv,
            )
            val customComposeWide = customWdthOnlyFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context, preferredWidthPercent = 100)
            val customComposeNarrow = customWdthOnlyFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context, preferredWidthPercent = 75)
            val customComposeWideAdv = Paint().apply {
                textSize = 48f
                typeface = resolver.resolveAsTypeface(customComposeWide, FontWeight.Normal, FontStyle.Normal).value
            }.measureText("Hamburgefonstiv")
            val customComposeNarrowAdv = Paint().apply {
                textSize = 48f
                typeface = resolver.resolveAsTypeface(customComposeNarrow, FontWeight.Normal, FontStyle.Normal).value
            }.measureText("Hamburgefonstiv")
            assertTrue(
                "Custom wdth-only Compose VF at 75% ($customComposeNarrowAdv) must be narrower than 100% ($customComposeWideAdv)",
                customComposeNarrowAdv < customComposeWideAdv,
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
