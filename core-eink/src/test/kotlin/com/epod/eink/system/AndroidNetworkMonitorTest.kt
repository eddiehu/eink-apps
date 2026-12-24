package com.epod.eink.system

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidNetworkMonitorTest {

    @Test
    fun `registerDefaultNetworkCallback tracks active default network and transitions offline on onLost despite stale activeNetwork`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)

        val wifiNetwork = ShadowNetwork.newInstance(101)
        val wifiCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifiCaps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(wifiCaps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(wifiCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowCm.setNetworkCapabilities(wifiNetwork, wifiCaps)
        shadowCm.setDefaultNetworkActive(true)

        val monitor = AndroidNetworkMonitor(context)
        assertTrue(shadowCm.networkCallbacks.contains(monitor.callback))

        // Default network becomes Wi-Fi
        monitor.callback.onAvailable(wifiNetwork)
        monitor.callback.onCapabilitiesChanged(wifiNetwork, wifiCaps)
        assertEquals(NetworkState(isConnected = true, isUnmeteredWifi = true), monitor.networkStateFlow.value)
        assertTrue(monitor.canDownload(wifiOnly = true))

        // Switch default network to metered cellular; stale onLost(wifiNetwork) must NOT clobber cell
        val cellNetwork = ShadowNetwork.newInstance(102)
        val cellCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(cellCaps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cellCaps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowCm.setNetworkCapabilities(cellNetwork, cellCaps)

        monitor.callback.onCapabilitiesChanged(cellNetwork, cellCaps)
        assertEquals(NetworkState(isConnected = true, isUnmeteredWifi = false), monitor.networkStateFlow.value)
        assertFalse(monitor.canDownload(wifiOnly = true))
        assertTrue(monitor.canDownload(wifiOnly = false))

        monitor.callback.onLost(wifiNetwork)
        assertEquals(NetworkState(isConnected = true, isUnmeteredWifi = false), monitor.networkStateFlow.value)

        // Losing the active default network must immediately transition offline even if cm.activeNetwork is stale
        monitor.callback.onLost(cellNetwork)
        assertEquals(NetworkState(isConnected = false, isUnmeteredWifi = false), monitor.networkStateFlow.value)
        assertFalse(monitor.isOnline)
    }

    @Test
    fun `metered wifi hotspot and metered vpn over wifi report isUnmeteredWifi false while unmetered vpn over wifi reports true`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)

        val hotspotNetwork = ShadowNetwork.newInstance(201)
        val hotspotCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(hotspotCaps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(hotspotCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowCm.setNetworkCapabilities(hotspotNetwork, hotspotCaps)
        shadowCm.setDefaultNetworkActive(true)

        val monitor = AndroidNetworkMonitor(context)

        // Metered Wi-Fi hotspot: TRANSPORT_WIFI + INTERNET, no NOT_METERED
        monitor.callback.onAvailable(hotspotNetwork)
        monitor.callback.onCapabilitiesChanged(hotspotNetwork, hotspotCaps)
        assertEquals(NetworkState(isConnected = true, isUnmeteredWifi = false), monitor.networkStateFlow.value)
        assertTrue(monitor.isOnline)
        assertFalse(monitor.canDownload(wifiOnly = true))
        assertTrue(monitor.canDownload(wifiOnly = false))

        // Metered VPN over Wi-Fi: TRANSPORT_WIFI + TRANSPORT_VPN + INTERNET, no NOT_METERED
        val meteredVpnNetwork = ShadowNetwork.newInstance(202)
        val meteredVpnCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(meteredVpnCaps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(meteredVpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(meteredVpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowCm.setNetworkCapabilities(meteredVpnNetwork, meteredVpnCaps)

        monitor.callback.onCapabilitiesChanged(meteredVpnNetwork, meteredVpnCaps)
        assertEquals(NetworkState(isConnected = true, isUnmeteredWifi = false), monitor.networkStateFlow.value)
        assertFalse(monitor.canDownload(wifiOnly = true))

        // Unmetered VPN over Wi-Fi: TRANSPORT_WIFI + TRANSPORT_VPN + INTERNET + NOT_METERED
        val unmeteredVpnNetwork = ShadowNetwork.newInstance(203)
        val unmeteredVpnCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(unmeteredVpnCaps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(unmeteredVpnCaps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(unmeteredVpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(unmeteredVpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowCm.setNetworkCapabilities(unmeteredVpnNetwork, unmeteredVpnCaps)

        monitor.callback.onCapabilitiesChanged(unmeteredVpnNetwork, unmeteredVpnCaps)
        assertEquals(NetworkState(isConnected = true, isUnmeteredWifi = true), monitor.networkStateFlow.value)
        assertTrue(monitor.canDownload(wifiOnly = true))
    }
}
