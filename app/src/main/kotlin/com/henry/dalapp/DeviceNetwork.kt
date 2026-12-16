package com.henry.dalapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Whether Android has a default network, including a LAN with no Internet validation. */
@Composable
internal fun rememberDeviceNetwork(): Boolean? {
    val context = LocalContext.current.applicationContext
    val network = remember(context) {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        callbackFlow<Boolean> {
            val callback = object : ConnectivityManager.NetworkCallback() {
                private var current = manager.activeNetwork
                fun initial() { trySend(current != null) }

                override fun onAvailable(network: Network) {
                    current = network
                    trySend(true)
                }

                override fun onLost(network: Network) {
                    // activeNetwork may still refer to the lost default inside this callback.
                    if (network == current) {
                        current = null
                        trySend(false)
                    }
                }
            }
            callback.initial()
            manager.registerDefaultNetworkCallback(callback)
            awaitClose { manager.unregisterNetworkCallback(callback) }
        }.distinctUntilChanged()
    }
    return network.collectAsStateWithLifecycle(initialValue = null).value
}
