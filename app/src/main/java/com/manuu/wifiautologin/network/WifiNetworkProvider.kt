package com.manuu.wifiautologin.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address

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

    fun isWifiValidated(context: Context, network: Network?): Boolean {
        if (network == null) return false
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun findWifiGatewayIp(context: Context, network: Network?): String? {
        if (network == null) return null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val lp = cm.getLinkProperties(network) ?: return null
        for (route in lp.routes) {
            val gw = route.gateway
            if (route.isDefaultRoute && gw is Inet4Address) {
                return gw.hostAddress
            }
        }
        for (route in lp.routes) {
            val gw = route.gateway
            if (gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                return gw.hostAddress
            }
        }
        return null
    }

    /**
     * Tells Android ConnectivityService that captive portal login on [wifiNetwork] succeeded
     * so the OS re-probes Wi-Fi and promotes Wi-Fi over Mobile Data system-wide.
     * When Wi-Fi later disconnects, Android automatically reverts to Mobile Data.
     */
    @Suppress("DEPRECATION")
    fun reportWifiConnected(context: Context, wifiNetwork: Network?) {
        if (wifiNetwork == null) return
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        try {
            cm.reportNetworkConnectivity(wifiNetwork, true)
        } catch (_: Throwable) {
        }
    }
}
