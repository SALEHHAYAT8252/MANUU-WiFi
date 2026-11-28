package com.manuu.wifiautologin.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * Resolves the active Wi-Fi Network directly via ConnectivityManager so HTTP requests
 * bind to Wi-Fi even when Android routes default traffic over mobile data due to captive portal.
 */
object WifiNetworkProvider {

    @Suppress("DEPRECATION")
    fun findActiveWifiNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null

        val active = cm.activeNetwork
        if (active != null && isWifiNetwork(cm, active)) {
            return active
        }

        for (network in cm.allNetworks) {
            if (isWifiNetwork(cm, network)) {
                return network
            }
        }
        return null
    }

    private fun isWifiNetwork(cm: ConnectivityManager, network: Network): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }
}
