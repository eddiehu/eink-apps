package com.epod.eink.testutil

import com.epod.eink.system.NetworkMonitor
import com.epod.eink.system.NetworkState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class FakeNetworkMonitor(
    initialState: NetworkState = NetworkState(isConnected = true, isUnmeteredWifi = true),
) : NetworkMonitor {
    private val _networkStateFlow = MutableStateFlow(initialState)
    override val networkStateFlow: StateFlow<NetworkState> = _networkStateFlow.asStateFlow()

    fun setState(isConnected: Boolean, isUnmeteredWifi: Boolean = isConnected) {
        _networkStateFlow.value = NetworkState(
            isConnected = isConnected,
            isUnmeteredWifi = isConnected && isUnmeteredWifi,
        )
    }
}
