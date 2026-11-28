package com.manuu.wifiautologin.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.manuu.wifiautologin.R
import com.manuu.wifiautologin.data.SecurePrefs
import com.manuu.wifiautologin.network.FortiGateClient
import com.manuu.wifiautologin.network.WifiNetworkProvider
import com.manuu.wifiautologin.network.WifiScannerHelper
import com.manuu.wifiautologin.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Background service that monitors ALL Wi-Fi / AP (BSSID) / room changes via NetworkCallback
 * and Wi-Fi broadcasts, triggers portal auto-login, checks low signal vs high-power Wi-Fi,
 * and runs the automatic 2-hour keepalive loop.
 */
class WifiKeepAliveService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: SecurePrefs

    private var periodicJob: Job? = null
    private var stateObserverJob: Job? = null
    private var disconnectedRecoveryJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiBroadcastReceiver: BroadcastReceiver? = null
    private var lastLinkSignature: String? = null
    private var lastBssid: String? = null
    private var lastSsid: String? = null
    private var createdAtMs: Long = 0L
    private var lastConnectivityReportMs: Long = 0L
    private var lastBssidCheckMs: Long = 0L
    private var lastUnvalidatedReloginMs: Long = 0L

    @Volatile
    private var wasValidated: Boolean = false

    @Volatile
    private var hadWifiOnCreate: Boolean = false

    @Volatile
    private var wasLostRecently: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createdAtMs = System.currentTimeMillis()
        hadWifiOnCreate = WifiNetworkProvider.findActiveWifiNetwork(this) != null
        prefs = SecurePrefs(this)
        createNotificationChannel()
        registerWifiCallback()
        registerWifiBroadcastReceiver()
        observeUiState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            WifiAuthController.stopAll(this)
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_REFRESH_NOW) {
            WifiAuthController.startOrLogin(this)
        }

        enterForegroundSafely(prefs.lastStatus.ifBlank { "Connected" })
        if (periodicJob?.isActive != true) {
            restartPeriodicLoop()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (prefs.serviceEnabled && prefs.hasCredentials()) {
            try {
                val restartIntent = Intent(applicationContext, WifiKeepAliveService::class.java)
                    .setAction(ACTION_START)
                val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(
                        applicationContext,
                        99,
                        restartIntent,
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                    )
                } else {
                    PendingIntent.getService(
                        applicationContext,
                        99,
                        restartIntent,
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                    )
                }
                val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                am?.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1000L, pending)
                ContextCompat.startForegroundService(applicationContext, restartIntent)
            } catch (_: Throwable) {
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        unregisterWifiCallback()
        unregisterWifiBroadcastReceiver()
        disconnectedRecoveryJob?.cancel()
        periodicJob?.cancel()
        stateObserverJob?.cancel()
        serviceScope.cancel()
        stopForegroundCompat()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeUiState() {
        stateObserverJob?.cancel()
        stateObserverJob = serviceScope.launch {
            WifiAuthController.uiState.collect { ui ->
                if (!ui.serviceEnabled && ui.state == SecurePrefs.STATE_IDLE) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.cancel(NOTIFICATION_ID)
                } else {
                    try {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        nm?.notify(NOTIFICATION_ID, buildNotification(ui.statusText))
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun enterForegroundSafely(text: String) {
        try {
            val notification = buildNotification(text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }

    private fun registerWifiCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) = handleNetworkAvailable(network)
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    handleCapabilitiesChanged(network, networkCapabilities)
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                    handleLinkPropertiesChanged(linkProperties)
                override fun onLost(network: Network) = handleNetworkLost()
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = handleNetworkAvailable(network)
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    handleCapabilitiesChanged(network, networkCapabilities)
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                    handleLinkPropertiesChanged(linkProperties)
                override fun onLost(network: Network) = handleNetworkLost()
            }
        }

        networkCallback = callback
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: Throwable) {
        }
    }

    private fun handleNetworkAvailable(network: Network) {
        disconnectedRecoveryJob?.cancel()
        if (!prefs.serviceEnabled) return
        val recoveredFromDisconnect = wasLostRecently || !hadWifiOnCreate
        wasLostRecently = false
        hadWifiOnCreate = true
        // Skip only the initial duplicate callback if service already started while connected.
        if (!recoveredFromDisconnect && System.currentTimeMillis() - createdAtMs < 1500L) return
        WifiAuthController.credentialsRejected = false
        WifiAuthController.triggerAsyncCheck(
            this@WifiKeepAliveService,
            delayMs = if (recoveredFromDisconnect) 100L else 150L,
            silentIfActive = !recoveredFromDisconnect
        )
        WifiAuthController.evaluateWifiHealthAsync(this@WifiKeepAliveService, force = recoveredFromDisconnect)
    }

    private fun handleCapabilitiesChanged(
        network: Network,
        networkCapabilities: NetworkCapabilities
    ) {
        if (!prefs.serviceEnabled) return
        val hasCaptive = networkCapabilities.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
        )
        val validated = networkCapabilities.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_VALIDATED
        )
        if (hasCaptive && !WifiAuthController.credentialsRejected) {
            WifiAuthController.triggerAsyncCheck(this@WifiKeepAliveService, delayMs = 200L, silentIfActive = false)
        } else if (!validated && WifiAuthController.uiState.value.state == SecurePrefs.STATE_ACTIVE) {
            val now = System.currentTimeMillis()
            if (wasValidated && now - lastUnvalidatedReloginMs >= 15_000L && !WifiAuthController.credentialsRejected) {
                lastUnvalidatedReloginMs = now
                // Internet validation dropped on active Wi-Fi — re-verify & re-authenticate portal immediately.
                WifiAuthController.triggerAsyncCheck(this@WifiKeepAliveService, delayMs = 150L, silentIfActive = false)
            } else if (now - lastConnectivityReportMs >= 20_000L) {
                lastConnectivityReportMs = now
                WifiNetworkProvider.reportWifiConnected(this@WifiKeepAliveService, network)
            }
        }
        wasValidated = validated
        val now = System.currentTimeMillis()
        if (now - lastBssidCheckMs >= 2000L) {
            lastBssidCheckMs = now
            checkForBssidRoam()
        }
    }

    private fun handleLinkPropertiesChanged(linkProperties: LinkProperties) {
        if (!prefs.serviceEnabled) return
        val sig = linkProperties.linkAddresses.joinToString(",") + "|" +
            linkProperties.routes.joinToString(",") { it.gateway?.hostAddress.orEmpty() }
        if (sig != lastLinkSignature) {
            val isInitial = lastLinkSignature == null
            lastLinkSignature = sig
            if (!isInitial && !WifiAuthController.credentialsRejected) {
                WifiAuthController.triggerAsyncCheck(this@WifiKeepAliveService, delayMs = 700L)
            }
        }
    }

    private fun handleNetworkLost() {
        lastLinkSignature = null
        lastBssid = null
        lastSsid = null
        wasLostRecently = true
        if (!WifiScannerHelper.isWifiEnabled(this@WifiKeepAliveService)) {
            disconnectedRecoveryJob?.cancel()
            WifiAuthController.onWifiPowerChanged(this@WifiKeepAliveService, false)
        } else if (prefs.serviceEnabled) {
            startDisconnectedRecoveryLoop()
        }
    }

    private fun startDisconnectedRecoveryLoop() {
        disconnectedRecoveryJob?.cancel()
        disconnectedRecoveryJob = serviceScope.launch {
            // Brief grace period in case Android immediately roams to another AP.
            delay(350L)
            if (!prefs.serviceEnabled) return@launch
            if (!WifiScannerHelper.isWifiEnabled(this@WifiKeepAliveService)) {
                WifiAuthController.onWifiPowerChanged(this@WifiKeepAliveService, false)
                return@launch
            }
            if (WifiNetworkProvider.findActiveWifiNetwork(this@WifiKeepAliveService) != null) return@launch

            WifiScannerHelper.triggerWifiScanIfPermitted(this@WifiKeepAliveService, minIntervalMs = 500L)
            WifiAuthController.handleWifiDisconnected(this@WifiKeepAliveService)

            var cycles = 0
            while (isActive && prefs.serviceEnabled) {
                val waitMs = if (cycles < 12) 2500L else 6000L
                cycles++
                delay(waitMs)
                if (!isActive || !prefs.serviceEnabled) return@launch
                if (!WifiScannerHelper.isWifiEnabled(this@WifiKeepAliveService)) {
                    WifiAuthController.onWifiPowerChanged(this@WifiKeepAliveService, false)
                    return@launch
                }
                if (WifiNetworkProvider.findActiveWifiNetwork(this@WifiKeepAliveService) != null) return@launch
                WifiScannerHelper.triggerWifiScanIfPermitted(this@WifiKeepAliveService, minIntervalMs = 2000L)
                WifiAuthController.onDisconnectedScanAvailable(this@WifiKeepAliveService)
            }
        }
    }

    private fun registerWifiBroadcastReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                        if (isInitialStickyBroadcast) return
                        val state = intent.getIntExtra(
                            WifiManager.EXTRA_WIFI_STATE,
                            WifiManager.WIFI_STATE_UNKNOWN
                        )
                        when (state) {
                            WifiManager.WIFI_STATE_DISABLED -> {
                                disconnectedRecoveryJob?.cancel()
                                WifiAuthController.onWifiPowerChanged(this@WifiKeepAliveService, false)
                            }
                            WifiManager.WIFI_STATE_ENABLED -> {
                                WifiAuthController.onWifiPowerChanged(this@WifiKeepAliveService, true)
                                if (prefs.serviceEnabled &&
                                    WifiNetworkProvider.findActiveWifiNetwork(this@WifiKeepAliveService) == null
                                ) {
                                    startDisconnectedRecoveryLoop()
                                }
                            }
                        }
                    }
                    WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                        if (!prefs.serviceEnabled) return
                        checkForBssidRoam()
                    }
                    WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> {
                        if (!prefs.serviceEnabled) return
                        if (WifiNetworkProvider.findActiveWifiNetwork(this@WifiKeepAliveService) == null) {
                            serviceScope.launch {
                                WifiAuthController.onDisconnectedScanAvailable(this@WifiKeepAliveService)
                            }
                        }
                    }
                    WifiManager.RSSI_CHANGED_ACTION -> {
                        if (!prefs.serviceEnabled) return
                        val rssi = WifiScannerHelper.getCurrentWifiStatus(this@WifiKeepAliveService)?.rssi ?: 0
                        if (rssi in -120..-68) {
                            WifiAuthController.evaluateWifiHealthAsync(this@WifiKeepAliveService)
                        } else {
                            WifiAuthController.refreshSignalLabelOnly(this@WifiKeepAliveService)
                        }
                    }
                }
            }
        }
        wifiBroadcastReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiManager.RSSI_CHANGED_ACTION)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    private fun checkForBssidRoam() {
        val status = WifiScannerHelper.getCurrentWifiStatus(this) ?: return
        val currentBssid = status.bssid
        val currentSsid = status.ssid
        val bssidChanged = currentBssid.isNotBlank() &&
            currentBssid != "02:00:00:00:00:00" &&
            lastBssid != null &&
            currentBssid != lastBssid
        val ssidChanged = currentSsid.isNotBlank() &&
            lastSsid != null &&
            currentSsid != lastSsid

        if (currentBssid.isNotBlank() && currentBssid != "02:00:00:00:00:00") {
            lastBssid = currentBssid
        }
        if (currentSsid.isNotBlank()) {
            lastSsid = currentSsid
        }
        if (bssidChanged || ssidChanged) {
            // New AP / room / SSID — verify & re-authenticate portal immediately.
            WifiAuthController.credentialsRejected = false
            WifiAuthController.triggerAsyncCheck(this, delayMs = 150L, silentIfActive = false)
            WifiAuthController.evaluateWifiHealthAsync(this, force = true)
        }
    }

    private fun unregisterWifiCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkCallback?.let {
            try {
                cm.unregisterNetworkCallback(it)
            } catch (_: Throwable) {
            }
        }
        networkCallback = null
    }

    private fun unregisterWifiBroadcastReceiver() {
        wifiBroadcastReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        wifiBroadcastReceiver = null
    }

    private fun restartPeriodicLoop() {
        periodicJob?.cancel()
        periodicJob = serviceScope.launch {
            var lastKeepAliveMs = prefs.lastKeepAliveTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis()
            while (isActive && prefs.serviceEnabled) {
                // Lightweight 45s connectivity watchdog detects silent firewall/portal stalls while Wi-Fi signal stays high.
                delay(45_000L)
                if (!isActive || !prefs.serviceEnabled || WifiAuthController.credentialsRejected) continue
                val wifiNet = WifiNetworkProvider.findActiveWifiNetwork(this@WifiKeepAliveService) ?: continue

                val now = System.currentTimeMillis()
                if (now - lastKeepAliveMs >= 20L * 60L * 1000L) {
                    lastKeepAliveMs = now
                    WifiAuthController.runCheckBlocking(this@WifiKeepAliveService, silentIfActive = true)
                    continue
                }

                if (WifiAuthController.uiState.value.state == SecurePrefs.STATE_ACTIVE) {
                    val quickClient = FortiGateClient(wifiNet, SecurePrefs.PORTAL_BASE_URL)
                    val ok = quickClient.checkInternetWorkingQuick()
                    if (!ok) {
                        delay(400L)
                        if (!quickClient.checkInternetWorkingQuick()) {
                            lastKeepAliveMs = System.currentTimeMillis()
                            WifiAuthController.runCheckBlocking(this@WifiKeepAliveService, silentIfActive = false)
                        }
                    }
                }
            }
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val refreshIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WifiKeepAliveService::class.java).setAction(ACTION_REFRESH_NOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, WifiKeepAliveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wifi_notify)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.btn_login), refreshIntent)
            .addAction(0, getString(R.string.btn_stop), stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_START = "com.manuu.wifiautologin.action.START"
        const val ACTION_REFRESH_NOW = "com.manuu.wifiautologin.action.REFRESH_NOW"
        const val ACTION_STOP = "com.manuu.wifiautologin.action.STOP"

        private const val CHANNEL_ID = "manuu_wifi_keepalive_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
