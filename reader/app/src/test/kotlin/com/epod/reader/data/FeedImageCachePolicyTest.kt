package com.epod.reader.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.data.content.DeviceScreenMetricsPx
import com.epod.reader.data.content.readDeviceScreenMetricsPx

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FeedImageCachePolicyTest {

    private fun contextWithDisplayMetrics(widthPx: Int, heightPx: Int): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val customMetrics = DisplayMetrics().apply {
            setTo(base.resources.displayMetrics)
            widthPixels = widthPx
            heightPixels = heightPx
        }
        val customResources = object : Resources(
            base.resources.assets,
            customMetrics,
            base.resources.configuration,
        ) {
            override fun getDisplayMetrics(): DisplayMetrics = customMetrics
        }
        return object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.DISPLAY_SERVICE) null else super.getSystemService(name)

            override fun getResources(): Resources = customResources
        }
    }

    @Test
    @Config(qualifiers = "w824dp-h1648dp-mdpi")
    fun readDeviceScreenMetricsPx_reads824x1648FromDisplay() {
        val metrics = readDeviceScreenMetricsPx(ApplicationProvider.getApplicationContext())
        assertEquals(DeviceScreenMetricsPx(824, 1648), metrics)
    }

    @Test
    @Config(qualifiers = "w640dp-h960dp-mdpi")
    fun readDeviceScreenMetricsPx_reads640x960FromDisplay() {
        val metrics = readDeviceScreenMetricsPx(ApplicationProvider.getApplicationContext())
        assertEquals(DeviceScreenMetricsPx(640, 960), metrics)
    }

    @Test
    @Config(qualifiers = "w1648dp-h824dp-mdpi")
    fun readDeviceScreenMetricsPx_normalizesLandscapeDisplayAndDisplayMetricsFallback() {
        val fromDisplay = readDeviceScreenMetricsPx(ApplicationProvider.getApplicationContext())
        assertEquals(DeviceScreenMetricsPx(824, 1648), fromDisplay)

        val fallbackCtx = contextWithDisplayMetrics(widthPx = 1648, heightPx = 824)
        val fromFallback = readDeviceScreenMetricsPx(fallbackCtx)
        assertEquals(DeviceScreenMetricsPx(824, 1648), fromFallback)

        val zeroCtx = contextWithDisplayMetrics(widthPx = 0, heightPx = 0)
        assertEquals(DeviceScreenMetricsPx.KOMPAKT_DEFAULT, readDeviceScreenMetricsPx(zeroCtx))
    }

    @Test
    fun deviceScreenMetricsPx_computesPreviewAndFullResCapsAcrossDeviceTiers() {
        data class Case(
            val shortPx: Int,
            val longPx: Int,
            val fullW: Int,
            val fullH: Int,
            val upgradeMono: Boolean,
            val upgradeColor: Boolean,
        )
        val cases = listOf(
            Case(480, 800, 1080, 1620, upgradeMono = true, upgradeColor = true),
            Case(640, 960, 1080, 1620, upgradeMono = true, upgradeColor = true),
            Case(824, 1648, 1080, 1620, upgradeMono = true, upgradeColor = true),
            Case(1080, 2400, 1080, 1620, upgradeMono = true, upgradeColor = true),
        )
        for (c in cases) {
            val metrics = DeviceScreenMetricsPx(c.shortPx, c.longPx)
            assertEquals(c.fullW, metrics.fullResInlineWidthPx)
            assertEquals(c.fullH, metrics.fullResInlineHeightPx)
            assertEquals(480, metrics.feedPreviewMaxWidthPx(colorMode = false))
            assertEquals(720, metrics.feedPreviewMaxHeightPx(colorMode = false))
            assertEquals(640, metrics.feedPreviewMaxWidthPx(colorMode = true))
            assertEquals(960, metrics.feedPreviewMaxHeightPx(colorMode = true))
            assertEquals(c.upgradeMono, metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = false))
            assertEquals(c.upgradeColor, metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = true))
        }
    }

    @Test
    fun deviceScreenMetricsPx_preservesTallComicBoundsAndClassifiesNaturallySmallStrips() {
        val kompakt = DeviceScreenMetricsPx.KOMPAKT_DEFAULT // 480x800
        val phone = DeviceScreenMetricsPx(1080, 2400)

        // 357 x 6000 xkcd comic (2.14 MP) is naturally small for preview on both Kompakt and 1080p phone
        assertEquals(true, kompakt.isNaturallySmallForFeedPreview(357, 6000, colorMode = false))
        assertEquals(true, phone.isNaturallySmallForFeedPreview(357, 6000, colorMode = false))
        assertEquals(true, phone.isNaturallySmallForFeedPreview(357, 6000, colorMode = true))

        val (kompaktFullW, kompaktFullH) = kompakt.fullResInlineTargetBounds(357, 6000)
        assertEquals(1080, kompaktFullW)
        assertEquals(true, kompaktFullH >= 6000)

        // Huge 2000 x 12000 strip is NOT naturally small for preview; full-res respects 8MP budget
        assertEquals(false, phone.isNaturallySmallForFeedPreview(2000, 12_000, colorMode = false))
        val (phoneFullW, phoneFullH) = phone.fullResInlineTargetBounds(2000, 12_000)
        assertEquals(1080, phoneFullW)
        assertEquals((8_000_000L / 1080L).toInt(), phoneFullH)

        val (phonePreviewW, phonePreviewH) = phone.feedPreviewTargetBounds(2000, 12_000, colorMode = false)
        assertEquals(480, phonePreviewW)
        assertEquals((2_500_000L / 480L).toInt(), phonePreviewH)

        // Normal photos keep standard preview classification
        assertEquals(true, phone.isNaturallySmallForFeedPreview(400, 600, colorMode = false))
        assertEquals(false, phone.isNaturallySmallForFeedPreview(600, 800, colorMode = false))
    }
}
