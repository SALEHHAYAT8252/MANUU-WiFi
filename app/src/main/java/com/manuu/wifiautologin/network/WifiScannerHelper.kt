package com.manuu.wifiautologin.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Inspects current Wi-Fi band/signal quality, scans nearby APs, ranks high-frequency (5 GHz)
 * and strong-signal networks, and supports manual selection or switching when signal drops low.
 */
object WifiScannerHelper {

    data class CurrentWifiStatus(
        val ssid: String,
        val bssid: String,
        val rssi: Int,
        val frequencyMhz: Int,
        val linkSpeedMbps: Int
    ) {
        val bandLabel: String
            get() = when {
                frequencyMhz >= 5925 -> "6 GHz"
                frequencyMhz >= 4900 -> "5 GHz"
                frequencyMhz in 2400..2500 -> "2.4 GHz"
                else -> "--"
            }

        val isLowSignal: Boolean
            get() = rssi in -120..-72

        val qualityLabel: String
            get() = when {
                rssi == -127 || rssi == 0 -> "Unknown"
                rssi >= -62 -> "Strong"
                rssi >= -71 -> "Good"
                else -> "Low"
            }
    }

    data class ScannedWifiNetwork(
        val ssid: String,
        val bssid: String,
        val rssi: Int,
        val frequencyMhz: Int,
        val capabilities: String
    ) {
        val bandLabel: String
            get() = when {
                frequencyMhz >= 5925 -> "6 GHz"
                frequencyMhz >= 4900 -> "5 GHz"
                frequencyMhz in 2400..2500 -> "2.4 GHz"
                else -> "Wi-Fi"
            }

        val isOpenNetwork: Boolean
            get() = !capabilities.contains("WPA", ignoreCase = true) &&
                !capabilities.contains("WEP", ignoreCase = true) &&
                !capabilities.contains("EAP", ignoreCase = true)

        val qualityLabel: String
            get() = when {
                rssi >= -65 -> "High Power"
                rssi >= -75 -> "Good"
                else -> "Low"
            }

        /** Higher score = stronger signal + preference for 5 GHz / 6 GHz high-frequency band. */
        val score: Int
            get() = rssi + if (frequencyMhz >= 4900) 12 else 0
    }

    fun hasLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun getCurrentWifiStatus(context: Context): CurrentWifiStatus? {
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        var info: WifiInfo? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cm != null) {
            val wifiNet = WifiNetworkProvider.findActiveWifiNetwork(appContext)
            val caps = wifiNet?.let { cm.getNetworkCapabilities(it) }
            info = caps?.transportInfo as? WifiInfo
        }
        if (info == null) {
            info = wm.connectionInfo
        }
        if (info == null || info.networkId == -1 && info.rssi <= -127) {
            return null
        }

        val rawSsid = info.ssid?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
        val ssid = if (rawSsid.isBlank() || rawSsid == "<unknown ssid>") "Connected Wi-Fi" else rawSsid
        val bssid = info.bssid.orEmpty()
        return CurrentWifiStatus(
            ssid = ssid,
            bssid = bssid,
            rssi = info.rssi,
            frequencyMhz = info.frequency,
            linkSpeedMbps = info.linkSpeed
        )
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun scanAvailableNetworks(context: Context, triggerNewScan: Boolean = true): List<ScannedWifiNetwork> {
        val appContext = context.applicationContext
        if (!hasLocationPermission(appContext)) return emptyList()

        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return emptyList()
        if (triggerNewScan) {
            try {
                wm.startScan()
            } catch (_: Throwable) {
            }
        }

        val results: List<ScanResult> = try {
            wm.scanResults.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }

        // Keep strongest / highest-frequency AP per SSID so user sees clean ranked options.
        val bestBySsid = linkedMapOf<String, ScannedWifiNetwork>()
        for (sr in results) {
            val ssid = sr.SSID?.trim().orEmpty()
            if (ssid.isEmpty()) continue
            val candidate = ScannedWifiNetwork(
                ssid = ssid,
                bssid = sr.BSSID.orEmpty(),
                rssi = sr.level,
                frequencyMhz = sr.frequency,
                capabilities = sr.capabilities.orEmpty()
            )
            val existing = bestBySsid[ssid]
            if (existing == null || candidate.score > existing.score) {
                bestBySsid[ssid] = candidate
            }
        }

        return bestBySsid.values.sortedByDescending { it.score }
    }

    /**
     * Finds a significantly higher-power / high-frequency campus Wi-Fi alternative when current
     * signal is low. Never switches away from non-MANUU / mobile hotspot Wi-Fi networks, and
     * never switches onto unknown non-campus Wi-Fi networks.
     */
    fun findStrongerAlternative(
        context: Context,
        current: CurrentWifiStatus,
        isCampusSsid: (String) -> Boolean
    ): ScannedWifiNetwork? {
        if (!isCampusSsid(current.ssid)) return null
        val scanned = scanAvailableNetworks(context, triggerNewScan = true)
        if (scanned.isEmpty()) return null

        registerPrioritizedCampusSuggestions(context, scanned, isCampusSsid)

        return scanned.firstOrNull { candidate ->
            isCampusSsid(candidate.ssid) &&
                candidate.isOpenNetwork &&
                candidate.rssi >= -68 &&
                (candidate.ssid != current.ssid ||
                    (candidate.frequencyMhz >= 4900 && current.frequencyMhz < 4900)) &&
                (candidate.score >= (current.rssi + 8) ||
                    (candidate.frequencyMhz >= 4900 && current.frequencyMhz < 4900 && candidate.rssi >= -68))
        }
    }

    @SuppressLint("MissingPermission")
    fun registerPrioritizedCampusSuggestions(
        context: Context,
        scanned: List<ScannedWifiNetwork>,
        isCampusSsid: (String) -> Boolean
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val campusNetworks = scanned
            .filter { isCampusSsid(it.ssid) && it.isOpenNetwork }
            .sortedByDescending { it.score }
            .take(5)
        if (campusNetworks.isEmpty()) return

        try {
            val suggestions = campusNetworks.mapIndexed { idx, net ->
                WifiNetworkSuggestion.Builder()
                    .setSsid(net.ssid)
                    .setPriority((100 - idx * 10).coerceAtLeast(10))
                    .setIsAppInteractionRequired(false)
                    .build()
            }
            wm.removeNetworkSuggestions(emptyList())
            wm.addNetworkSuggestions(suggestions)
            if (wm.isWifiEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                // On Android 7-9, auto-connect to strongest MANUU Wi-Fi if disconnected.
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * When user is not connected to Wi-Fi yet, scans for any open/MANUU campus Wi-Fi,
     * registers high-priority OS suggestions (Android 10+) or connects directly (Android 7-9).
     */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun suggestOrConnectCampusWifiWhenDisconnected(
        context: Context,
        isCampusSsid: (String) -> Boolean
    ): ScannedWifiNetwork? {
        val scanned = scanAvailableNetworks(context, triggerNewScan = true)
        if (scanned.isEmpty()) return null

        val preferred = scanned.firstOrNull { isCampusSsid(it.ssid) && it.isOpenNetwork }
            ?: scanned.firstOrNull { it.isOpenNetwork }
            ?: scanned.firstOrNull()
            ?: return null

        val campusOrOpen = scanned.filter {
            (isCampusSsid(it.ssid) || it.isOpenNetwork)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && campusOrOpen.isNotEmpty()) {
            registerPrioritizedCampusSuggestions(context, campusOrOpen) { true }
        } else {
            requestSwitchToNetwork(context, preferred)
        }
        return preferred
    }

    /**
     * Attempts to switch/suggest the chosen Wi-Fi network.
     * Returns true if OS auto-switch/suggestion succeeded, false if Android requires user picker panel.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun requestSwitchToNetwork(context: Context, target: ScannedWifiNetwork): Boolean {
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!target.isOpenNetwork) {
                // Secured networks require user confirmation in Android Wi-Fi panel if password isn't known.
                return false
            }
            return try {
                val suggestion = WifiNetworkSuggestion.Builder()
                    .setSsid(target.ssid)
                    .setPriority(100)
                    .build()
                wm.removeNetworkSuggestions(emptyList())
                val status = wm.addNetworkSuggestions(listOf(suggestion))
                status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS
            } catch (_: Throwable) {
                false
            }
        } else {
            return try {
                val existing = wm.configuredNetworks?.firstOrNull {
                    it.SSID?.trim('"') == target.ssid
                }
                if (existing != null) {
                    wm.disconnect()
                    val ok = wm.enableNetwork(existing.networkId, true)
                    wm.reconnect()
                    ok
                } else if (target.isOpenNetwork) {
                    val cfg = WifiConfiguration().apply {
                        SSID = "\"${target.ssid}\""
                        allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                    }
                    val netId = wm.addNetwork(cfg)
                    if (netId != -1) {
                        wm.disconnect()
                        val ok = wm.enableNetwork(netId, true)
                        wm.reconnect()
                        ok
                    } else {
                        false
                    }
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun openSystemWifiPicker(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) {
            }
        }
    }
}
