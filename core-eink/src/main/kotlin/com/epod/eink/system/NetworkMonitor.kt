package com.epod.eink.system

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkState(
    val isConnected: Boolean,
    val isUnmeteredWifi: Boolean,
)

interface NetworkMonitor {
    val networkStateFlow: StateFlow<NetworkState>
    val isOnline: Boolean
        get() = networkStateFlow.value.isConnected

    fun canDownload(wifiOnly: Boolean): Boolean {
        val state = networkStateFlow.value
        if (!state.isConnected) return false
        return if (wifiOnly) state.isUnmeteredWifi else true
    }
}

@SuppressLint("MissingPermission")
class AndroidNetworkMonitor(context: Context) : NetworkMonitor {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val stateLock = Any()
    private var currentDefaultNetwork: Network? = runCatching {
        connectivityManager.activeNetwork
    }.getOrNull()

    private val _networkStateFlow = MutableStateFlow(queryActiveState())
    override val networkStateFlow: StateFlow<NetworkState> = _networkStateFlow.asStateFlow()

    internal val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(stateLock) {
                currentDefaultNetwork = network
                val caps = runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
                if (caps != null) {
                    _networkStateFlow.value = networkStateFromCapabilities(caps)
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            synchronized(stateLock) {
                currentDefaultNetwork = network
                _networkStateFlow.value = networkStateFromCapabilities(networkCapabilities)
            }
        }

        override fun onLost(network: Network) {
            synchronized(stateLock) {
                if (currentDefaultNetwork == null || currentDefaultNetwork == network) {
                    currentDefaultNetwork = null
                    _networkStateFlow.value = NetworkState(isConnected = false, isUnmeteredWifi = false)
                }
            }
        }
    }

    init {
        runCatching {
            connectivityManager.registerDefaultNetworkCallback(callback)
        }
    }

    private fun queryActiveState(): NetworkState {
        return runCatching {
            val activeNetwork = connectivityManager.activeNetwork ?: return NetworkState(false, false)
            val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
                ?: return NetworkState(false, false)
            networkStateFromCapabilities(caps)
        }.getOrDefault(NetworkState(false, false))
    }

    companion object {
        internal fun networkStateFromCapabilities(caps: NetworkCapabilities): NetworkState {
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isWifiOrEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            return NetworkState(
                isConnected = hasInternet,
                isUnmeteredWifi = hasInternet && (isWifiOrEthernet || isUnmetered),
            )
        }
    }
}
