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
            Case(480, 800, 480, 720, upgradeMono = false, upgradeColor = false),
            Case(640, 960, 640, 960, upgradeMono = true, upgradeColor = false),
            Case(824, 1648, 824, 1236, upgradeMono = true, upgradeColor = true),
            Case(1080, 2400, 1080, 1620, upgradeMono = true, upgradeColor = true),
        )
        for (c in cases) {
            val metrics = DeviceScreenMetricsPx(c.shortPx, c.longPx)
            assertEquals(c.fullW, metrics.fullResInlineWidthPx)
            assertEquals(c.fullH, metrics.fullResInlineHeightPx)
            assertEquals(480, metrics.feedPreviewMaxWidthPx(colorMode = false))
            assertEquals(720, metrics.feedPreviewMaxHeightPx(colorMode = false))
            assertEquals(minOf(c.fullW, 640), metrics.feedPreviewMaxWidthPx(colorMode = true))
            assertEquals(minOf(c.fullH, 960), metrics.feedPreviewMaxHeightPx(colorMode = true))
            assertEquals(c.upgradeMono, metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = false))
            assertEquals(c.upgradeColor, metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = true))
        }
    }
}
