package com.epod.reader.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        assertEquals(824, metrics.fullResInlineWidthPx)
        assertEquals(1236, metrics.fullResInlineHeightPx)
        assertTrue(metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = false))
        assertTrue(metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = true))
    }

    @Test
    @Config(qualifiers = "w640dp-h960dp-mdpi")
    fun readDeviceScreenMetricsPx_reads640x960FromDisplay() {
        val metrics = readDeviceScreenMetricsPx(ApplicationProvider.getApplicationContext())
        assertEquals(DeviceScreenMetricsPx(640, 960), metrics)
        assertTrue(metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = false))
        assertFalse(metrics.shouldUpgradeFeedPreviewOnOpen(colorMode = true))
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
}
