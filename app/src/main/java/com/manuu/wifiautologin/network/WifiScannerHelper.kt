package com.manuu.wifiautologin.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/**
 * Inspects current Wi-Fi band/signal quality, scans nearby APs, ranks high-frequency (5 GHz)
 * and strong-signal networks, and supports manual selection or switching when signal drops low.
 */
object WifiScannerHelper {

    @Volatile
    private var lastScanTriggerMs: Long = 0L

    @Volatile
    private var lastSuggestedKey: String = ""

    @Volatile
    private var cachedScanList: List<ScannedWifiNetwork> = emptyList()

    @Volatile
    private var cachedScanTimeMs: Long = 0L

    @Volatile
    var suggestionsDisallowedByOs: Boolean = false
        private set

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
            get() = rssi in -120..-68

        val signalBars: Int
            get() = signalBarsForRssi(rssi)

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

        /** Number of graphical mobile-style signal bars (1..5) without showing numeric dBm. */
        val signalBars: Int
            get() = signalBarsForRssi(rssi)

        /** Higher score = stronger signal + strong preference for 5 GHz / 6 GHz high-speed bands. */
        val score: Int
            get() = rssi + when {
                frequencyMhz >= 5925 -> 20
                frequencyMhz >= 4900 -> 15
                else -> 0
            }
    }

    fun signalBarsForRssi(rssi: Int): Int = when {
        rssi <= -127 || rssi == 0 -> 0
        rssi >= -55 -> 5
        rssi >= -63 -> 4
        rssi >= -71 -> 3
        rssi >= -79 -> 2
        else -> 1
    }

    fun isWifiEnabled(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        return try {
            wm.isWifiEnabled
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    fun enableWifiOrOpenSettings(context: Context): Boolean {
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && wm != null) {
            try {
                if (!wm.isWifiEnabled && wm.setWifiEnabled(true)) {
                    return true
                }
            } catch (_: Throwable) {
            }
        }
        openSystemWifiPicker(context)
        return false
    }

    fun isCurrentNetworkOpen(context: Context, ssid: String): Boolean {
        val results = scanAvailableNetworks(context, triggerNewScan = false)
        return results.firstOrNull { it.ssid.equals(ssid, ignoreCase = true) }?.isOpenNetwork == true
    }

    fun hasLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            ?: return true
        return try {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Throwable) {
            true
        }
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = android.net.Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) {
            }
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun getCurrentWifiStatus(context: Context): CurrentWifiStatus? {
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        var info: WifiInfo? = null
        var capSignal = Int.MIN_VALUE
        val wifiNet = WifiNetworkProvider.findActiveWifiNetwork(appContext)
        val caps = if (cm != null && wifiNet != null) cm.getNetworkCapabilities(wifiNet) else null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && caps != null) {
            capSignal = caps.signalStrength
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && caps != null) {
            info = caps.transportInfo as? WifiInfo
        }
        if (info == null) {
            info = wm.connectionInfo
        }
        val effectiveRssi = when {
            capSignal in -120..-1 -> capSignal
            info != null && info.rssi in -120..-1 -> info.rssi
            else -> info?.rssi ?: -127
        }
        if (wifiNet == null && (info == null || (info.networkId == -1 && effectiveRssi <= -127))) {
            return null
        }

        val bssid = info?.bssid.orEmpty()
        var rawSsid = info?.ssid?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
        if ((rawSsid.isBlank() || rawSsid == "<unknown ssid>") && bssid.isNotBlank()) {
            val fromCache = cachedScanList.firstOrNull { it.bssid.equals(bssid, ignoreCase = true) }?.ssid
            if (!fromCache.isNullOrBlank()) {
                rawSsid = fromCache
            } else if (hasLocationPermission(appContext)) {
                rawSsid = try {
                    wm.scanResults.orEmpty()
                        .firstOrNull { it.BSSID.equals(bssid, ignoreCase = true) }
                        ?.SSID?.trim().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
            }
        }
        val ssid = if (rawSsid.isBlank() || rawSsid == "<unknown ssid>") "Connected Wi-Fi" else rawSsid
        return CurrentWifiStatus(
            ssid = ssid,
            bssid = bssid,
            rssi = effectiveRssi,
            frequencyMhz = info?.frequency ?: 0,
            linkSpeedMbps = info?.linkSpeed ?: 0
        )
    }

    fun isLocationServicesEnabled(context: Context): Boolean {
        val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return true
        return try {
            LocationManagerCompat.isLocationEnabled(lm)
        } catch (_: Throwable) {
            true
        }
    }

    fun openLocationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
        }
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
            val rawSsid = sr.SSID?.trim().orEmpty().ifBlank {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    sr.wifiSsid?.toString()?.removePrefix("\"")?.removeSuffix("\"").orEmpty().trim()
                } else {
                    ""
                }
            }
            if (rawSsid.isEmpty()) continue
            val candidate = ScannedWifiNetwork(
                ssid = rawSsid,
                bssid = sr.BSSID.orEmpty(),
                rssi = sr.level,
                frequencyMhz = sr.frequency,
                capabilities = sr.capabilities.orEmpty()
            )
            val existing = bestBySsid[rawSsid]
            if (existing == null || candidate.score > existing.score) {
                bestBySsid[rawSsid] = candidate
            }
        }

        val sorted = bestBySsid.values.sortedByDescending { it.score }
        val now = System.currentTimeMillis()
        if (sorted.isNotEmpty()) {
            cachedScanList = sorted
            cachedScanTimeMs = now
            return sorted
        }
        // If OS transiently throttles scanResults while Wi-Fi is ON, serve 2-min cache instead of empty.
        if (isWifiEnabled(appContext) && now - cachedScanTimeMs <= 120_000L && cachedScanList.isNotEmpty()) {
            return cachedScanList
        }
        return emptyList()
    }

    /**
     * Finds a significantly higher-power / high-frequency campus Wi-Fi alternative when current
     * signal is low. Never switches away from non-MANUU / mobile hotspot Wi-Fi networks, and
     * never switches onto unknown non-campus Wi-Fi networks.
     */
    fun findStrongerAlternative(
        context: Context,
        current: CurrentWifiStatus,
        allowOpenCurrent: Boolean = false,
        isCampusSsid: (String) -> Boolean
    ): ScannedWifiNetwork? {
        if (!isCampusSsid(current.ssid) && !allowOpenCurrent) return null
        // Scan only when current connection signal or link speed is low, preserving fast Wi-Fi bandwidth.
        val isGenWeak = current.rssi in -120..-68 || current.linkSpeedMbps in 1..30
        if (!isGenWeak) return null

        val scanned = scanAvailableNetworks(context, triggerNewScan = true)
        if (scanned.isEmpty()) return null

        val candidates = scanned.filter { candidate ->
            val eligibleNetwork = isCampusSsid(candidate.ssid) || candidate.isOpenNetwork
            val differentSsid = !candidate.ssid.equals(current.ssid, ignoreCase = true)
            val clearlyFaster = candidate.rssi >= -68 && (
                candidate.score >= (current.rssi + 10) ||
                    (candidate.frequencyMhz >= 4900 && current.frequencyMhz < 4900 && candidate.rssi >= -66)
                )
            eligibleNetwork && differentSsid && clearlyFaster
        }

        return candidates
            .sortedWith(
                compareByDescending<ScannedWifiNetwork> { isCampusSsid(it.ssid) }
                    .thenByDescending { it.score }
            )
            .firstOrNull()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun triggerWifiScanIfPermitted(context: Context, minIntervalMs: Long = 500L): Boolean {
        val appContext = context.applicationContext
        if (!hasLocationPermission(appContext)) return false
        val now = System.currentTimeMillis()
        if (now - lastScanTriggerMs < minIntervalMs) return false
        lastScanTriggerMs = now
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        return try {
            wm.startScan()
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun registerPrioritizedCampusSuggestions(
        context: Context,
        scanned: List<ScannedWifiNetwork>,
        fallbackKnownSsids: Set<String> = emptySet(),
        forceRefresh: Boolean = false,
        lowPrioritySsids: Set<String> = emptySet(),
        isCampusSsid: (String) -> Boolean
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return

        val prioritizedSsids = linkedSetOf<String>()
        scanned
            .filter { isCampusSsid(it.ssid) && it.isOpenNetwork && it.ssid !in lowPrioritySsids }
            .sortedByDescending { it.score }
            .forEach { prioritizedSsids.add(it.ssid) }

        scanned
            .filter { !isCampusSsid(it.ssid) && it.isOpenNetwork && it.ssid !in lowPrioritySsids }
            .sortedByDescending { it.score }
            .forEach { prioritizedSsids.add(it.ssid) }

        for (known in fallbackKnownSsids) {
            val clean = known.trim()
            if (clean.isNotBlank() && isCampusSsid(clean) && clean !in lowPrioritySsids) {
                prioritizedSsids.add(clean)
            }
        }

        for (deprioritized in lowPrioritySsids) {
            val clean = deprioritized.trim()
            if (clean.isNotBlank() && isCampusSsid(clean)) {
                prioritizedSsids.add(clean)
            }
        }

        val capped = prioritizedSsids.take(10)
        if (capped.isEmpty()) return

        // Preserve exact ranking order in cache key so priority swaps (#1 changes) always update OS suggestions.
        val key = capped.joinToString("|") + "|low=" + lowPrioritySsids.joinToString(",")
        if (!forceRefresh && key == lastSuggestedKey) return

        try {
            val suggestions = capped.mapIndexed { idx, ssid ->
                val prio = if (ssid in lowPrioritySsids) 5 else (100 - idx * 8).coerceAtLeast(15)
                val builder = WifiNetworkSuggestion.Builder()
                    .setSsid(ssid)
                    .setPriority(prio)
                    .setIsAppInteractionRequired(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setIsInitialAutojoinEnabled(true)
                }
                builder.build()
            }
            wm.removeNetworkSuggestions(emptyList())
            val status = wm.addNetworkSuggestions(suggestions)
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                suggestionsDisallowedByOs = false
                lastSuggestedKey = key
            } else if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED) {
                suggestionsDisallowedByOs = true
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * When user is not connected to Wi-Fi yet (or disconnected after moving), scans for any
     * known campus / MANUU / open Wi-Fi, registers high-priority OS suggestions (Android 10+)
     * or connects directly (Android 7-9).
     */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun suggestOrConnectCampusWifiWhenDisconnected(
        context: Context,
        triggerNewScan: Boolean = true,
        fallbackKnownSsids: Set<String> = emptySet(),
        forceSuggestionRefresh: Boolean = false,
        isCampusSsid: (String) -> Boolean
    ): ScannedWifiNetwork? {
        val scanned = scanAvailableNetworks(context, triggerNewScan = triggerNewScan)
        val campusOrOpen = scanned.filter {
            isCampusSsid(it.ssid) || it.isOpenNetwork
        }

        val preferred = campusOrOpen.firstOrNull { isCampusSsid(it.ssid) && it.isOpenNetwork }
            ?: campusOrOpen.firstOrNull { it.isOpenNetwork }
            ?: scanned.firstOrNull()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (campusOrOpen.isNotEmpty() || fallbackKnownSsids.isNotEmpty()) {
                registerPrioritizedCampusSuggestions(
                    context = context,
                    scanned = campusOrOpen,
                    fallbackKnownSsids = fallbackKnownSsids,
                    forceRefresh = forceSuggestionRefresh
                ) { ssid -> isCampusSsid(ssid) || campusOrOpen.any { it.ssid == ssid } }
            }
        } else if (preferred != null) {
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
    fun requestSwitchToNetwork(
        context: Context,
        target: ScannedWifiNetwork,
        currentSsid: String? = null
    ): Boolean {
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!target.isOpenNetwork) {
                // Secured networks require user confirmation in Android Wi-Fi panel if password isn't known.
                return false
            }
            if (target.ssid.equals(currentSsid, ignoreCase = true)) {
                // Do not BSSID-pin or remove/re-add active SSID; let OS driver roam at full speed.
                return false
            }
            return try {
                val orderedSsids = linkedSetOf(target.ssid)
                cachedScanList.filter { it.isOpenNetwork && it.ssid != currentSsid }
                    .forEach { orderedSsids.add(it.ssid) }

                val suggestions = orderedSsids.take(6).mapIndexed { idx, ssid ->
                    val builder = WifiNetworkSuggestion.Builder()
                        .setSsid(ssid)
                        .setPriority((100 - idx * 10).coerceAtLeast(20))
                        .setIsAppInteractionRequired(false)
                    if (Build.VERSION_CODES.R <= Build.VERSION.SDK_INT) {
                        builder.setIsInitialAutojoinEnabled(true)
                    }
                    builder.build()
                }.toMutableList()

                if (!currentSsid.isNullOrBlank() && currentSsid != "Connected Wi-Fi") {
                    val lowBuilder = WifiNetworkSuggestion.Builder()
                        .setSsid(currentSsid)
                        .setPriority(5)
                        .setIsAppInteractionRequired(false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        lowBuilder.setIsInitialAutojoinEnabled(true)
                    }
                    suggestions.add(lowBuilder.build())
                }

                wm.removeNetworkSuggestions(emptyList())
                val status = wm.addNetworkSuggestions(suggestions)
                if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                    suggestionsDisallowedByOs = false
                    lastSuggestedKey = "switch:${target.ssid}<${currentSsid.orEmpty()}"
                    true
                } else {
                    false
                }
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
                    if (target.ssid == currentSsid) {
                        wm.reassociate()
                    } else {
                        wm.reconnect()
                    }
                    ok
                } else if (target.isOpenNetwork) {
                    val cfg = WifiConfiguration().apply {
                        SSID = "\"${target.ssid}\""
                        allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                        status = WifiConfiguration.Status.ENABLED
                        priority = 100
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

    /**
     * On Android 11+ launches the 1-tap system "Save Wi-Fi networks" sheet so open campus SSIDs
     * become native saved networks that Android auto-connects & switches automatically across rooms.
     * Falls back cleanly to the system Wi-Fi panel when not supported.
     */
    fun openWifiSaveOrPanel(context: Context, openNetworks: List<ScannedWifiNetwork>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && openNetworks.isNotEmpty()) {
            try {
                val list = ArrayList(
                    openNetworks.filter { it.isOpenNetwork }
                        .distinctBy { it.ssid }
                        .take(5)
                        .map { WifiNetworkSuggestion.Builder().setSsid(it.ssid).build() }
                )
                if (list.isNotEmpty()) {
                    val addIntent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).apply {
                        putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, list)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(addIntent)
                    return
                }
            } catch (_: Throwable) {
            }
        }
        openSystemWifiPicker(context)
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
