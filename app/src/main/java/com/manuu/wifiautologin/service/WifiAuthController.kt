package com.manuu.wifiautologin.service

import android.content.Context
import android.content.Intent
import com.manuu.wifiautologin.data.SecurePrefs
import com.manuu.wifiautologin.network.FortiGateClient
import com.manuu.wifiautologin.network.WifiNetworkProvider
import com.manuu.wifiautologin.network.WifiScannerHelper
import com.manuu.wifiautologin.worker.KeepAliveWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thread-safe singleton state & network controller shared by MainActivity,
 * WifiKeepAliveService, and KeepAliveWorker.
 */
object WifiAuthController {

    data class UiState(
        val state: String = SecurePrefs.STATE_IDLE,
        val statusText: String = "Stopped",
        val serviceEnabled: Boolean = false,
        val expiresAtMs: Long = 0L,
        val wifiSignalText: String = "Checking Wi-Fi...",
        val isLowSignal: Boolean = false,
        val strongerSuggestion: WifiScannerHelper.ScannedWifiNetwork? = null,
        val needsWifiSelection: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var activeCheckJob: Job? = null
    private var lastSignalScanAtMs: Long = 0L
    private var lastCheckStartAtMs: Long = 0L

    @Volatile
    private var authGeneration: Long = 0L

    @Volatile
    private var activeClient: FortiGateClient? = null

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    @Volatile
    var credentialsRejected: Boolean = false

    fun syncFromPrefs(context: Context) {
        val prefs = SecurePrefs(context)
        val rawStatus = prefs.lastStatus.ifBlank { "Stopped" }
        val cleanStatus = when {
            prefs.lastStatusState == SecurePrefs.STATE_ACTIVE ||
                rawStatus.contains("Auto-refresh", ignoreCase = true) -> "Connected"
            else -> rawStatus
        }
        if (cleanStatus != prefs.lastStatus) {
            prefs.lastStatus = cleanStatus
        }
        val signalInfo = buildSignalSummary(context)
        _uiState.value = UiState(
            state = prefs.lastStatusState,
            statusText = cleanStatus,
            serviceEnabled = prefs.serviceEnabled,
            expiresAtMs = prefs.sessionExpiresAtTimestamp,
            wifiSignalText = signalInfo.first,
            isLowSignal = signalInfo.second,
            strongerSuggestion = _uiState.value.strongerSuggestion
        )
    }

    fun startOrLogin(context: Context) {
        val appContext = context.applicationContext
        val prefs = SecurePrefs(appContext)
        val current = _uiState.value
        if (prefs.serviceEnabled &&
            (current.state == SecurePrefs.STATE_ACTIVE || current.state == SecurePrefs.STATE_WORKING)
        ) {
            return
        }
        if (!prefs.hasCredentials()) {
            publish(appContext, SecurePrefs.STATE_ERROR, "Enter username and password first.", false, 0L)
            return
        }

        val gen = ++authGeneration
        credentialsRejected = false
        activeClient?.cancelPendingRequests()
        activeCheckJob?.cancel()

        prefs.serviceEnabled = true
        publish(appContext, SecurePrefs.STATE_WORKING, "Connecting...", true, prefs.sessionExpiresAtTimestamp)

        scheduleBackgroundKeepers(appContext)
        lastCheckStartAtMs = System.currentTimeMillis()
        activeCheckJob = scope.launch {
            runCheckBlocking(appContext, silentIfActive = false, expectedGeneration = gen)
        }
    }

    fun forceReconnectWithNewCredentials(context: Context) {
        val appContext = context.applicationContext
        val prefs = SecurePrefs(appContext)
        if (!prefs.hasCredentials()) {
            publish(appContext, SecurePrefs.STATE_ERROR, "Enter username and password first.", false, 0L)
            return
        }

        val oldLogoutUrl = prefs.logoutUrl
        val oldKeepAliveUrl = prefs.keepAliveUrl

        val gen = ++authGeneration
        credentialsRejected = false
        activeClient?.cancelPendingRequests()
        activeCheckJob?.cancel()

        prefs.serviceEnabled = true
        prefs.clearSessionUrls()
        publish(appContext, SecurePrefs.STATE_WORKING, "Connecting...", true, 0L)
        scheduleBackgroundKeepers(appContext)

        lastCheckStartAtMs = System.currentTimeMillis()
        activeCheckJob = scope.launch {
            try {
                mutex.withLock {
                    if (gen != authGeneration || !SecurePrefs(appContext).serviceEnabled) return@withLock
                    val wifiNetwork = WifiNetworkProvider.findActiveWifiNetwork(appContext)
                    if (wifiNetwork != null && (!oldLogoutUrl.isNullOrBlank() || !oldKeepAliveUrl.isNullOrBlank())) {
                        val logoutClient = FortiGateClient(wifiNetwork, SecurePrefs.PORTAL_BASE_URL)
                        activeClient = logoutClient
                        try {
                            logoutClient.logout(oldLogoutUrl, oldKeepAliveUrl)
                        } finally {
                            if (activeClient === logoutClient) activeClient = null
                        }
                    }
                }
                if (gen != authGeneration || !SecurePrefs(appContext).serviceEnabled) return@launch
                runCheckBlocking(appContext, silentIfActive = false, expectedGeneration = gen)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    fun stopAll(context: Context) {
        val appContext = context.applicationContext
        val prefs = SecurePrefs(appContext)
        if (!prefs.serviceEnabled && _uiState.value.state == SecurePrefs.STATE_IDLE) {
            return
        }

        authGeneration++
        credentialsRejected = false
        activeClient?.cancelPendingRequests()
        activeClient = null
        activeCheckJob?.cancel()
        activeCheckJob = null

        prefs.serviceEnabled = false
        publish(appContext, SecurePrefs.STATE_IDLE, "Stopped", false, 0L)

        try {
            KeepAliveWorker.cancel(appContext)
        } catch (_: Throwable) {
        }
        try {
            appContext.stopService(Intent(appContext, WifiKeepAliveService::class.java))
        } catch (_: Throwable) {
        }
    }

    fun triggerAsyncCheck(
        context: Context,
        delayMs: Long = 0L,
        silentIfActive: Boolean = true
    ) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        if (mutex.isLocked || (activeCheckJob?.isActive == true && now - lastCheckStartAtMs < 1500L)) {
            return
        }
        val gen = authGeneration
        lastCheckStartAtMs = now
        activeCheckJob = scope.launch {
            try {
                if (delayMs > 0L) {
                    kotlinx.coroutines.delay(delayMs)
                }
                if (gen != authGeneration || !SecurePrefs(appContext).serviceEnabled) return@launch
                runCheckBlocking(appContext, silentIfActive = silentIfActive, expectedGeneration = gen)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    fun handleWifiDisconnected(context: Context) {
        val appContext = context.applicationContext
        val prefs = SecurePrefs(appContext)
        if (!prefs.serviceEnabled) return

        val knownSsids = prefs.getKnownCampusSsids()
        val suggested = if (WifiScannerHelper.hasLocationPermission(appContext)) {
            WifiScannerHelper.suggestOrConnectCampusWifiWhenDisconnected(
                context = appContext,
                triggerNewScan = true,
                fallbackKnownSsids = knownSsids,
                forceSuggestionRefresh = true
            ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }
        } else {
            null
        }

        val statusMsg = if (suggested != null) {
            "Wi-Fi disconnected — connecting to ${suggested.ssid} (${suggested.bandLabel})..."
        } else {
            "Wi-Fi disconnected — searching for campus Wi-Fi..."
        }
        publish(appContext, SecurePrefs.STATE_ERROR, statusMsg, true, 0L)
        if (suggested != null) {
            _uiState.update { it.copy(strongerSuggestion = suggested) }
        }
    }

    fun onDisconnectedScanAvailable(context: Context) {
        val appContext = context.applicationContext
        val prefs = SecurePrefs(appContext)
        if (!prefs.serviceEnabled) return
        if (WifiNetworkProvider.findActiveWifiNetwork(appContext) != null) return

        val knownSsids = prefs.getKnownCampusSsids()
        val suggested = WifiScannerHelper.suggestOrConnectCampusWifiWhenDisconnected(
            context = appContext,
            triggerNewScan = false,
            fallbackKnownSsids = knownSsids,
            forceSuggestionRefresh = false
        ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }

        if (suggested != null) {
            val signalInfo = buildSignalSummary(appContext, suggested)
            _uiState.update { cur ->
                cur.copy(
                    statusText = "Wi-Fi disconnected — available: ${suggested.ssid} (${suggested.bandLabel})",
                    wifiSignalText = signalInfo.first,
                    isLowSignal = signalInfo.second,
                    strongerSuggestion = suggested
                )
            }
        }
    }

    fun evaluateWifiHealthAsync(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        val quickCurrent = WifiScannerHelper.getCurrentWifiStatus(appContext)
        val minIntervalMs = if (quickCurrent != null && (quickCurrent.isLowSignal || quickCurrent.frequencyMhz < 4900)) {
            6_000L
        } else {
            15_000L
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastSignalScanAtMs < minIntervalMs) return
        lastSignalScanAtMs = now

        scope.launch {
            try {
                val prefs = SecurePrefs(appContext)
                val knownSsids = prefs.getKnownCampusSsids()
                val current = WifiScannerHelper.getCurrentWifiStatus(appContext)
                var stronger: WifiScannerHelper.ScannedWifiNetwork? = null

                if (current == null && WifiScannerHelper.hasLocationPermission(appContext)) {
                    // Disconnected: proactively suggest strongest campus/open Wi-Fi.
                    stronger = WifiScannerHelper.suggestOrConnectCampusWifiWhenDisconnected(
                        context = appContext,
                        triggerNewScan = true,
                        fallbackKnownSsids = knownSsids
                    ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                }

                val onCampusWifi = current != null && prefs.isKnownOrManuuSsid(current.ssid)
                if (onCampusWifi && WifiScannerHelper.hasLocationPermission(appContext)) {
                    if (current!!.isLowSignal || current.frequencyMhz < 4900) {
                        stronger = WifiScannerHelper.findStrongerAlternative(
                            appContext,
                            current
                        ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                        if (stronger != null) {
                            WifiScannerHelper.requestSwitchToNetwork(
                                appContext,
                                stronger,
                                currentSsid = current.ssid
                            )
                        } else {
                            val scanned = WifiScannerHelper.scanAvailableNetworks(appContext, triggerNewScan = false)
                            WifiScannerHelper.registerPrioritizedCampusSuggestions(
                                context = appContext,
                                scanned = scanned,
                                fallbackKnownSsids = knownSsids,
                                isCampusSsid = { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                            )
                        }
                    } else {
                        val scanned = WifiScannerHelper.scanAvailableNetworks(appContext, triggerNewScan = true)
                        WifiScannerHelper.registerPrioritizedCampusSuggestions(
                            context = appContext,
                            scanned = scanned,
                            fallbackKnownSsids = knownSsids,
                            isCampusSsid = { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                        )
                    }
                }
                val signalInfo = buildSignalSummary(appContext, stronger)
                _uiState.update { cur ->
                    cur.copy(
                        wifiSignalText = signalInfo.first,
                        isLowSignal = onCampusWifi && signalInfo.second,
                        strongerSuggestion = stronger
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun runCheckBlocking(
        context: Context,
        silentIfActive: Boolean = false,
        expectedGeneration: Long? = null
    ) {
        val appContext = context.applicationContext
        mutex.withLock {
            var localClient: FortiGateClient? = null
            try {
                if (expectedGeneration != null && expectedGeneration != authGeneration) return
                val prefs = SecurePrefs(appContext)
                if (!prefs.serviceEnabled || !prefs.hasCredentials()) return

                val wifiNetwork = WifiNetworkProvider.findActiveWifiNetwork(appContext)
                if (wifiNetwork == null) {
                    val suggested = if (WifiScannerHelper.hasLocationPermission(appContext)) {
                        WifiScannerHelper.suggestOrConnectCampusWifiWhenDisconnected(
                            context = appContext,
                            triggerNewScan = true,
                            fallbackKnownSsids = prefs.getKnownCampusSsids(),
                            forceSuggestionRefresh = true
                        ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                    } else {
                        null
                    }
                    val msg = if (suggested != null) {
                        "Connect to ${suggested.ssid} (${suggested.bandLabel}) in Wi-Fi settings."
                    } else {
                        "Not connected to Wi-Fi. Select MANUU Wi-Fi."
                    }
                    publish(
                        appContext,
                        SecurePrefs.STATE_ERROR,
                        msg,
                        true,
                        0L,
                        needsWifiSelection = true
                    )
                    return
                }

                if (!silentIfActive || _uiState.value.state != SecurePrefs.STATE_ACTIVE) {
                    publish(
                        appContext,
                        SecurePrefs.STATE_WORKING,
                        "Connecting...",
                        true,
                        prefs.sessionExpiresAtTimestamp
                    )
                }

                val client = FortiGateClient(
                    wifiNetwork = wifiNetwork,
                    portalBaseUrl = SecurePrefs.PORTAL_BASE_URL
                )
                localClient = client
                activeClient = client

                val outcome = client.ensureConnectedAndKeepAlive(
                    username = prefs.username,
                    password = prefs.password,
                    savedKeepAliveUrl = prefs.keepAliveUrl
                )

                if (expectedGeneration != null && expectedGeneration != authGeneration) return
                if (!prefs.serviceEnabled) return

                when (outcome) {
                    is FortiGateClient.AuthOutcome.Authenticated -> {
                        credentialsRejected = false
                        WifiScannerHelper.getCurrentWifiStatus(appContext)?.ssid?.let { ssid ->
                            prefs.addKnownCampusSsid(ssid)
                        }
                        val now = System.currentTimeMillis()
                        if (!outcome.keepAliveUrl.isNullOrBlank()) prefs.keepAliveUrl = outcome.keepAliveUrl
                        if (!outcome.logoutUrl.isNullOrBlank()) prefs.logoutUrl = outcome.logoutUrl
                        if (!outcome.magicToken.isNullOrBlank()) prefs.lastMagicToken = outcome.magicToken
                        prefs.lastKeepAliveTimestamp = now
                        val expires = now + (outcome.remainingSeconds ?: (3L * 3600L)) * 1000L
                        publish(appContext, SecurePrefs.STATE_ACTIVE, "Connected", true, expires)
                        evaluateWifiHealthAsync(appContext, force = true)
                    }

                    is FortiGateClient.AuthOutcome.AlreadyOnline -> {
                        credentialsRejected = false
                        WifiScannerHelper.getCurrentWifiStatus(appContext)?.ssid?.let { ssid ->
                            if (ssid.contains("manuu", ignoreCase = true) || !prefs.keepAliveUrl.isNullOrBlank()) {
                                prefs.addKnownCampusSsid(ssid)
                            }
                        }
                        val now = System.currentTimeMillis()
                        prefs.lastKeepAliveTimestamp = now
                        val expires = if (prefs.sessionExpiresAtTimestamp > now) {
                            prefs.sessionExpiresAtTimestamp
                        } else {
                            now + SecurePrefs.THREE_HOURS_MS
                        }
                        publish(appContext, SecurePrefs.STATE_ACTIVE, "Connected", true, expires)
                        evaluateWifiHealthAsync(appContext, force = true)
                    }

                    is FortiGateClient.AuthOutcome.InvalidCredentials -> {
                        credentialsRejected = true
                        publish(appContext, SecurePrefs.STATE_ERROR, outcome.reason, false, 0L)
                    }

                    is FortiGateClient.AuthOutcome.Error -> {
                        publish(appContext, SecurePrefs.STATE_ERROR, outcome.reason, false, 0L)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (expectedGeneration != null && expectedGeneration != authGeneration) return
                val prefs = SecurePrefs(appContext)
                if (prefs.serviceEnabled) {
                    publish(
                        appContext,
                        SecurePrefs.STATE_ERROR,
                        t.message ?: "Connection error",
                        false,
                        0L
                    )
                }
            } finally {
                if (activeClient === localClient) {
                    activeClient = null
                }
            }
        }
    }

    private fun buildSignalSummary(
        context: Context,
        stronger: WifiScannerHelper.ScannedWifiNetwork? = null
    ): Pair<String, Boolean> {
        val current = WifiScannerHelper.getCurrentWifiStatus(context)
        if (current == null) {
            return if (stronger != null) {
                "Available: ${stronger.ssid} (${stronger.bandLabel}) — Tap Select Wi-Fi" to false
            } else {
                "No Wi-Fi connected" to false
            }
        }

        val base = "${current.ssid} • ${current.bandLabel} • ${current.rssi} dBm (${current.qualityLabel})"
        return if (stronger != null) {
            "$base — Tap to switch: ${stronger.ssid} (${stronger.bandLabel})" to true
        } else {
            base to current.isLowSignal
        }
    }

    private fun scheduleBackgroundKeepers(appContext: Context) {
        try {
            KeepAliveWorker.schedule(appContext)
        } catch (_: Throwable) {
        }
        try {
            appContext.startService(Intent(appContext, WifiKeepAliveService::class.java))
        } catch (_: Throwable) {
        }
    }

    private fun publish(
        context: Context,
        state: String,
        statusText: String,
        serviceEnabled: Boolean,
        expiresAtMs: Long,
        needsWifiSelection: Boolean = false
    ) {
        val prefs = SecurePrefs(context)
        prefs.lastStatusState = state
        prefs.lastStatus = statusText
        prefs.serviceEnabled = serviceEnabled
        prefs.sessionExpiresAtTimestamp = expiresAtMs

        val signalInfo = buildSignalSummary(context, _uiState.value.strongerSuggestion)
        _uiState.value = UiState(
            state = state,
            statusText = statusText,
            serviceEnabled = serviceEnabled,
            expiresAtMs = expiresAtMs,
            wifiSignalText = signalInfo.first,
            isLowSignal = signalInfo.second,
            strongerSuggestion = _uiState.value.strongerSuggestion,
            needsWifiSelection = needsWifiSelection
        )
    }
}
