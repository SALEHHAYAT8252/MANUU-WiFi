package com.manuu.wifiautologin.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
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
        val currentSignalBars: Int = 0,
        val isLowSignal: Boolean = false,
        val strongerSuggestion: WifiScannerHelper.ScannedWifiNetwork? = null,
        val needsWifiSelection: Boolean = false,
        val isWifiEnabled: Boolean = true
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
        val wifiEnabled = WifiScannerHelper.isWifiEnabled(context)
        val signalInfo = buildSignalSummary(context)
        val bars = if (wifiEnabled) (WifiScannerHelper.getCurrentWifiStatus(context)?.signalBars ?: 0) else 0
        _uiState.value = UiState(
            state = if (!wifiEnabled) SecurePrefs.STATE_IDLE else prefs.lastStatusState,
            statusText = if (!wifiEnabled) "Turn on Wi-Fi first" else cleanStatus,
            serviceEnabled = prefs.serviceEnabled,
            expiresAtMs = if (!wifiEnabled) 0L else prefs.sessionExpiresAtTimestamp,
            wifiSignalText = if (!wifiEnabled) "Wi-Fi is OFF — turn on Wi-Fi first" else signalInfo.first,
            currentSignalBars = bars,
            isLowSignal = if (!wifiEnabled) true else signalInfo.second,
            strongerSuggestion = if (!wifiEnabled) null else _uiState.value.strongerSuggestion,
            isWifiEnabled = wifiEnabled
        )
    }

    fun syncWifiPowerOnResume(context: Context) {
        val appContext = context.applicationContext
        val prefs = SecurePrefs(appContext)
        val wifiEnabled = WifiScannerHelper.isWifiEnabled(appContext)
        if (!wifiEnabled) {
            onWifiPowerChanged(appContext, false)
            return
        }

        val cur = _uiState.value
        if (!cur.isWifiEnabled) {
            onWifiPowerChanged(appContext, true)
            return
        }

        if (prefs.serviceEnabled && prefs.hasCredentials()) {
            scheduleBackgroundKeepers(appContext)
            val now = System.currentTimeMillis()
            if (cur.state == SecurePrefs.STATE_ACTIVE && prefs.sessionExpiresAtTimestamp > now) {
                val wifiNet = WifiNetworkProvider.findActiveWifiNetwork(appContext)
                if (wifiNet != null && !WifiNetworkProvider.isWifiValidated(appContext, wifiNet)) {
                    WifiNetworkProvider.reportWifiConnected(appContext, wifiNet)
                }
                evaluateWifiHealthAsync(appContext)
                if (wifiNet != null) {
                    // Verify real internet silently in background without showing loading spinner unless stalled.
                    scope.launch {
                        val quickClient = FortiGateClient(wifiNet, SecurePrefs.PORTAL_BASE_URL)
                        if (!quickClient.checkInternetWorkingQuick()) {
                            triggerAsyncCheck(appContext, delayMs = 0L, silentIfActive = false)
                        } else if (System.currentTimeMillis() - prefs.lastKeepAliveTimestamp > 90_000L) {
                            triggerAsyncCheck(appContext, delayMs = 0L, silentIfActive = true)
                        }
                    }
                }
            } else if (cur.state != SecurePrefs.STATE_WORKING) {
                triggerAsyncCheck(appContext, delayMs = 0L, silentIfActive = true)
                evaluateWifiHealthAsync(appContext, force = true)
            } else {
                evaluateWifiHealthAsync(appContext)
            }
        } else {
            evaluateWifiHealthAsync(appContext)
        }
    }

    fun onWifiPowerChanged(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        val prefs = SecurePrefs(appContext)
        if (!enabled) {
            activeClient?.cancelPendingRequests()
            activeCheckJob?.cancel()
            activeCheckJob = null
            _uiState.update { cur ->
                cur.copy(
                    state = SecurePrefs.STATE_IDLE,
                    statusText = "Turn on Wi-Fi first",
                    expiresAtMs = 0L,
                    wifiSignalText = "Wi-Fi is OFF — turn on Wi-Fi first",
                    currentSignalBars = 0,
                    isLowSignal = true,
                    strongerSuggestion = null,
                    needsWifiSelection = false,
                    isWifiEnabled = false
                )
            }
            return
        }

        // Ignore duplicate ENABLED signals when Wi-Fi is already ON so active sessions/timers stay intact.
        if (_uiState.value.isWifiEnabled) {
            return
        }

        _uiState.update { cur ->
            cur.copy(
                state = if (prefs.serviceEnabled) SecurePrefs.STATE_WORKING else SecurePrefs.STATE_IDLE,
                statusText = if (prefs.serviceEnabled) "Scanning high-speed Wi-Fi..." else "Stopped",
                wifiSignalText = "Scanning high-speed Wi-Fi...",
                currentSignalBars = 0,
                isLowSignal = false,
                needsWifiSelection = false,
                isWifiEnabled = true
            )
        }
        WifiScannerHelper.triggerWifiScanIfPermitted(appContext, minIntervalMs = 400L)
        evaluateWifiHealthAsync(appContext, force = true)
        if (prefs.serviceEnabled && prefs.hasCredentials()) {
            scheduleBackgroundKeepers(appContext)
            triggerAsyncCheck(appContext, delayMs = 200L, silentIfActive = false)
        }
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
        if (!WifiScannerHelper.isWifiEnabled(appContext)) {
            onWifiPowerChanged(appContext, false)
            return
        }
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
        if (!WifiScannerHelper.isWifiEnabled(appContext)) {
            onWifiPowerChanged(appContext, false)
            return
        }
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

    fun refreshSignalLabelOnly(context: Context) {
        val appContext = context.applicationContext
        if (!WifiScannerHelper.isWifiEnabled(appContext)) return
        val current = WifiScannerHelper.getCurrentWifiStatus(appContext) ?: return
        val signalInfo = buildSignalSummary(appContext, _uiState.value.strongerSuggestion)
        val text = when {
            !WifiScannerHelper.hasLocationPermission(appContext) ->
                "${current.ssid} • ${current.bandLabel} — Tap Select Wi-Fi → Allow Location to scan APs"
            !WifiScannerHelper.isLocationServicesEnabled(appContext) ->
                "${current.ssid} • ${current.bandLabel} — Turn ON Phone GPS/Location to scan nearby Wi-Fi"
            else -> signalInfo.first
        }
        _uiState.update { cur ->
            cur.copy(
                wifiSignalText = text,
                currentSignalBars = current.signalBars,
                isLowSignal = signalInfo.second,
                isWifiEnabled = true
            )
        }
    }

    fun evaluateWifiHealthAsync(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (!WifiScannerHelper.isWifiEnabled(appContext)) {
            onWifiPowerChanged(appContext, false)
            return
        }
        val quickCurrent = WifiScannerHelper.getCurrentWifiStatus(appContext)
        // Throttle radio-heavy scans: 15s when weak/slow to enable auto-switching, 120s when healthy so full speed stays untouched.
        val isGenWeak = quickCurrent != null && (quickCurrent.rssi in -120..-68 || quickCurrent.linkSpeedMbps in 1..30)
        val minIntervalMs = if (isGenWeak) 15_000L else 120_000L
        val now = System.currentTimeMillis()
        if (!force && now - lastSignalScanAtMs < minIntervalMs) {
            if (quickCurrent != null) refreshSignalLabelOnly(appContext)
            return
        }
        lastSignalScanAtMs = now

        scope.launch {
            try {
                val prefs = SecurePrefs(appContext)
                if (!WifiScannerHelper.isWifiEnabled(appContext)) {
                    onWifiPowerChanged(appContext, false)
                    return@launch
                }
                val knownSsids = prefs.getKnownCampusSsids()
                val current = WifiScannerHelper.getCurrentWifiStatus(appContext)
                var stronger: WifiScannerHelper.ScannedWifiNetwork? = null

                if (current == null && WifiScannerHelper.hasLocationPermission(appContext)) {
                    // Disconnected: proactively suggest/connect highest-speed campus/open Wi-Fi.
                    stronger = WifiScannerHelper.suggestOrConnectCampusWifiWhenDisconnected(
                        context = appContext,
                        triggerNewScan = true,
                        fallbackKnownSsids = knownSsids
                    ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                }

                val isOpenCurrent = current != null && WifiScannerHelper.hasLocationPermission(appContext) &&
                    WifiScannerHelper.isCurrentNetworkOpen(appContext, current.ssid)
                val onCampusWifi = current != null && (
                    prefs.isKnownOrManuuSsid(current.ssid) ||
                        isOpenCurrent ||
                        !prefs.keepAliveUrl.isNullOrBlank()
                    )

                if (onCampusWifi && WifiScannerHelper.hasLocationPermission(appContext)) {
                    val genuinelyWeakNow = current!!.rssi in -120..-68 || current.linkSpeedMbps in 1..30
                    if (genuinelyWeakNow) {
                        stronger = WifiScannerHelper.findStrongerAlternative(
                            context = appContext,
                            current = current,
                            allowOpenCurrent = isOpenCurrent || !prefs.keepAliveUrl.isNullOrBlank()
                        ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                        if (stronger != null) {
                            WifiScannerHelper.requestSwitchToNetwork(
                                appContext,
                                stronger,
                                currentSsid = current.ssid
                            )
                        }
                    } else {
                        // Healthy active connection: read passive scan cache only (0 startScan() stalls) and keep suggestion table stable.
                        val cached = WifiScannerHelper.scanAvailableNetworks(appContext, triggerNewScan = false)
                        if (cached.isNotEmpty() || knownSsids.isNotEmpty()) {
                            WifiScannerHelper.registerPrioritizedCampusSuggestions(
                                context = appContext,
                                scanned = cached,
                                fallbackKnownSsids = knownSsids,
                                forceRefresh = false,
                                isCampusSsid = { ssid -> prefs.isKnownOrManuuSsid(ssid) }
                            )
                        }
                    }
                }
                val signalInfo = buildSignalSummary(appContext, stronger)
                val finalSignalText = when {
                    !WifiScannerHelper.hasLocationPermission(appContext) ->
                        "${current?.ssid ?: "Wi-Fi"} — Tap Select Wi-Fi → Allow Location to scan APs"
                    current != null && !WifiScannerHelper.isLocationServicesEnabled(appContext) ->
                        "${current.ssid} • ${current.bandLabel} — Turn ON Phone GPS/Location to scan nearby Wi-Fi"
                    else -> signalInfo.first
                }
                _uiState.update { cur ->
                    cur.copy(
                        wifiSignalText = finalSignalText,
                        currentSignalBars = current?.signalBars ?: 0,
                        isLowSignal = onCampusWifi && signalInfo.second,
                        strongerSuggestion = stronger,
                        isWifiEnabled = true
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

                if (!WifiScannerHelper.isWifiEnabled(appContext)) {
                    onWifiPowerChanged(appContext, false)
                    return
                }

                var wifiNetwork = WifiNetworkProvider.findActiveWifiNetwork(appContext)
                if (wifiNetwork == null) {
                    val hasLoc = WifiScannerHelper.hasLocationPermission(appContext)
                    var suggested: WifiScannerHelper.ScannedWifiNetwork? = null
                    if (hasLoc) {
                        publish(appContext, SecurePrefs.STATE_WORKING, "Connecting to fast Wi-Fi...", true, 0L)
                        suggested = WifiScannerHelper.suggestOrConnectCampusWifiWhenDisconnected(
                            context = appContext,
                            triggerNewScan = true,
                            fallbackKnownSsids = prefs.getKnownCampusSsids(),
                            forceSuggestionRefresh = true
                        ) { ssid -> prefs.isKnownOrManuuSsid(ssid) }

                        // Wait briefly (~1.0s on Android 10+, ~2.5s on older Android) for OS / auto-join without stalling UI spinner.
                        val maxWaitSteps = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) 4 else 10
                        for (attempt in 0 until maxWaitSteps) {
                            kotlinx.coroutines.delay(250L)
                            if (expectedGeneration != null && expectedGeneration != authGeneration) return
                            if (!WifiScannerHelper.isWifiEnabled(appContext)) {
                                onWifiPowerChanged(appContext, false)
                                return
                            }
                            wifiNetwork = WifiNetworkProvider.findActiveWifiNetwork(appContext)
                            if (wifiNetwork != null) break
                            if (attempt == 3 || attempt == 7) {
                                suggested = WifiScannerHelper.suggestOrConnectCampusWifiWhenDisconnected(
                                    context = appContext,
                                    triggerNewScan = false,
                                    fallbackKnownSsids = prefs.getKnownCampusSsids(),
                                    forceSuggestionRefresh = false
                                ) { ssid -> prefs.isKnownOrManuuSsid(ssid) } ?: suggested
                            }
                        }
                    }

                    if (wifiNetwork == null) {
                        val msg = if (suggested != null) {
                            "Tap Select Wi-Fi to save/connect ${suggested.ssid} (${suggested.bandLabel})."
                        } else {
                            "Not connected to Wi-Fi — select a Wi-Fi point."
                        }
                        publish(
                            appContext,
                            SecurePrefs.STATE_IDLE,
                            msg,
                            true,
                            0L,
                            needsWifiSelection = true
                        )
                        return
                    }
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

                val gatewayIp = WifiNetworkProvider.findWifiGatewayIp(appContext, wifiNetwork)
                val fallbackPortals = buildList {
                    prefs.lastPortalOrigin?.takeIf { it.isNotBlank() }?.let { origin ->
                        add(origin)
                        add("$origin/login?")
                    }
                    if (!gatewayIp.isNullOrBlank()) {
                        add("http://$gatewayIp:1000")
                        add("http://$gatewayIp:1000/login?")
                        add("http://$gatewayIp/")
                    }
                }
                val client = FortiGateClient(
                    wifiNetwork = wifiNetwork,
                    portalBaseUrl = SecurePrefs.PORTAL_BASE_URL,
                    fallbackPortalUrls = fallbackPortals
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
                        WifiNetworkProvider.reportWifiConnected(appContext, wifiNetwork)
                        WifiScannerHelper.getCurrentWifiStatus(appContext)?.ssid?.let { ssid ->
                            prefs.addKnownCampusSsid(ssid)
                        }
                        val now = System.currentTimeMillis()
                        val prevExpiry = prefs.sessionExpiresAtTimestamp
                        val sameMagic = outcome.magicToken.isNullOrBlank() || outcome.magicToken == prefs.lastMagicToken
                        if (!outcome.keepAliveUrl.isNullOrBlank()) {
                            prefs.keepAliveUrl = outcome.keepAliveUrl
                            try {
                                val u = java.net.URI(outcome.keepAliveUrl)
                                if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) {
                                    val portPart = if (u.port > 0) ":${u.port}" else ""
                                    prefs.lastPortalOrigin = "${u.scheme}://${u.host}$portPart"
                                }
                            } catch (_: Throwable) {
                            }
                        }
                        if (!outcome.logoutUrl.isNullOrBlank()) prefs.logoutUrl = outcome.logoutUrl
                        if (!outcome.magicToken.isNullOrBlank()) prefs.lastMagicToken = outcome.magicToken
                        prefs.lastKeepAliveTimestamp = now
                        val expires = when {
                            outcome.remainingSeconds != null -> now + outcome.remainingSeconds * 1000L
                            prevExpiry > now + 60_000L && sameMagic -> prevExpiry
                            else -> now + SecurePrefs.THREE_HOURS_MS
                        }
                        publish(appContext, SecurePrefs.STATE_ACTIVE, "Connected", true, expires)
                        evaluateWifiHealthAsync(appContext, force = true)
                    }

                    is FortiGateClient.AuthOutcome.AlreadyOnline -> {
                        credentialsRejected = false
                        WifiNetworkProvider.reportWifiConnected(appContext, wifiNetwork)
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
                        val hasKeepAlive = !outcome.keepAliveUrl.isNullOrBlank()
                        if (hasKeepAlive) {
                            prefs.keepAliveUrl = outcome.keepAliveUrl
                        } else {
                            prefs.clearSessionUrls()
                        }
                        // Keep serviceEnabled = true so background monitoring automatically retries when portal recovers.
                        publish(appContext, SecurePrefs.STATE_ERROR, outcome.reason, true, 0L)
                        scheduleAutoRetryAfterTransientError(
                            appContext,
                            expectedGeneration ?: authGeneration,
                            delayMs = if (hasKeepAlive) 5_000L else 10_000L
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (expectedGeneration != null && expectedGeneration != authGeneration) return
                val prefs = SecurePrefs(appContext)
                if (prefs.serviceEnabled) {
                    prefs.clearSessionUrls()
                    publish(
                        appContext,
                        SecurePrefs.STATE_ERROR,
                        t.message ?: "Connection error",
                        true,
                        0L
                    )
                    scheduleAutoRetryAfterTransientError(appContext, expectedGeneration ?: authGeneration)
                }
            } finally {
                if (activeClient === localClient) {
                    activeClient = null
                }
            }
        }
    }

    private fun scheduleAutoRetryAfterTransientError(
        appContext: Context,
        gen: Long,
        delayMs: Long = 10_000L
    ) {
        scope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (gen != authGeneration) return@launch
            val prefs = SecurePrefs(appContext)
            if (!prefs.serviceEnabled || credentialsRejected || !prefs.hasCredentials()) return@launch
            if (!WifiScannerHelper.isWifiEnabled(appContext)) return@launch
            if (WifiNetworkProvider.findActiveWifiNetwork(appContext) == null) return@launch
            if (_uiState.value.state == SecurePrefs.STATE_ERROR) {
                triggerAsyncCheck(appContext, delayMs = 0L, silentIfActive = true)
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

        val base = "${current.ssid} • ${current.bandLabel} (${current.qualityLabel})"
        return if (stronger != null) {
            "$base — Faster: ${stronger.ssid}" to true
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
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, WifiKeepAliveService::class.java)
            )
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

        val wifiEnabled = WifiScannerHelper.isWifiEnabled(context)
        val bars = if (wifiEnabled) (WifiScannerHelper.getCurrentWifiStatus(context)?.signalBars ?: 0) else 0
        val signalInfo = buildSignalSummary(context, _uiState.value.strongerSuggestion)
        _uiState.value = UiState(
            state = state,
            statusText = statusText,
            serviceEnabled = serviceEnabled,
            expiresAtMs = expiresAtMs,
            wifiSignalText = if (!wifiEnabled) "Wi-Fi is OFF — turn on Wi-Fi first" else signalInfo.first,
            currentSignalBars = bars,
            isLowSignal = if (!wifiEnabled) true else signalInfo.second,
            strongerSuggestion = _uiState.value.strongerSuggestion,
            needsWifiSelection = needsWifiSelection,
            isWifiEnabled = wifiEnabled
        )
    }
}
