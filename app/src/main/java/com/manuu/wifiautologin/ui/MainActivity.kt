package com.manuu.wifiautologin.ui

import android.Manifest
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.manuu.wifiautologin.R
import com.manuu.wifiautologin.data.SecurePrefs
import com.manuu.wifiautologin.databinding.ActivityMainBinding
import com.manuu.wifiautologin.network.WifiScannerHelper
import com.manuu.wifiautologin.service.WifiAuthController
import com.manuu.wifiautologin.update.AppUpdateManager
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SecurePrefs
    private var pendingForceReconnect: Boolean = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private var wifiStateReceiver: BroadcastReceiver? = null
    private val countdownRunnable = object : Runnable {
        override fun run() {
            renderCountdown(WifiAuthController.uiState.value)
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val startupPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        WifiScannerHelper.triggerWifiScanIfPermitted(this, minIntervalMs = 300L)
        WifiAuthController.evaluateWifiHealthAsync(this, force = true)
        if (pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            dispatchStart(pendingForceReconnect)
        } else {
            promptPostPermissionSetupIfNeeded()
        }
    }

    private var pendingStartAfterPermission: Boolean = false
    private var availableUpdate: AppUpdateManager.UpdateInfo? = null
    private var promptedUpdateCode: Long = -1L
    private var isCheckingUpdate: Boolean = false
    private var pendingWifiSelectionPrompt: Boolean = false
    private var promptedMissingPermsThisLaunch: Boolean = false

    private val locationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (WifiScannerHelper.hasLocationPermission(this)) {
            showWifiPickerDialog()
        } else {
            Toast.makeText(
                this,
                "Precise Location & Nearby Wi-Fi permissions are needed to scan Wi-Fi bands. Opening system Wi-Fi...",
                Toast.LENGTH_SHORT
            ).show()
            WifiScannerHelper.openSystemWifiPicker(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = true

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        prefs = SecurePrefs(this)
        WifiAuthController.syncFromPrefs(this)
        populateSavedInputs()
        wireButtons()
        observeAuthState()

        val requestedStartup = if (!promptedMissingPermsThisLaunch) {
            promptedMissingPermsThisLaunch = true
            requestMissingStartupPermissions(startAfter = false, includeLocation = true)
        } else {
            false
        }
        if (!requestedStartup) {
            WifiScannerHelper.triggerWifiScanIfPermitted(this, minIntervalMs = 2000L)
            promptPostPermissionSetupIfNeeded()
        }
    }

    private var isImeAnimating = false
    private var lastAppliedBottomPadding = 0
    private var wasImeVisible = false
    private var paddingAnimator: ValueAnimator? = null
    private val clearFocusOnImeCloseRunnable = Runnable {
        val rootInsets = ViewCompat.getRootWindowInsets(binding.rootContainer)
        val stillVisible = rootInsets?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (!stillVisible) {
            clearInputFocusOnly()
        }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = ime.bottom > sysBars.bottom

            binding.headerContainer.setPadding(
                dpToPx(20),
                sysBars.top + dpToPx(16),
                dpToPx(20),
                dpToPx(16)
            )

            if (imeVisible) {
                uiHandler.removeCallbacks(clearFocusOnImeCloseRunnable)
            }

            if (!isImeAnimating) {
                val targetBottom = maxOf(sysBars.bottom, ime.bottom)
                animateRootBottomPadding(view, targetBottom)
                if (imeVisible && !wasImeVisible) {
                    scrollFocusedFieldIntoView()
                } else if (!imeVisible && wasImeVisible) {
                    uiHandler.removeCallbacks(clearFocusOnImeCloseRunnable)
                    uiHandler.postDelayed(clearFocusOnImeCloseRunnable, 350L)
                }
                wasImeVisible = imeVisible
            }
            windowInsets
        }

        ViewCompat.setWindowInsetsAnimationCallback(
            binding.rootContainer,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        isImeAnimating = true
                        paddingAnimator?.cancel()
                        uiHandler.removeCallbacks(clearFocusOnImeCloseRunnable)
                    }
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                    val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                    val bottomInset = maxOf(sysBars.bottom, ime.bottom)
                    lastAppliedBottomPadding = bottomInset
                    binding.rootContainer.setPadding(sysBars.left, 0, sysBars.right, bottomInset)
                    if (ime.bottom > sysBars.bottom) {
                        binding.mainScrollView.scrollTo(0, binding.mainScrollView.bottom)
                    }
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        isImeAnimating = false
                        val rootInsets = ViewCompat.getRootWindowInsets(binding.rootContainer)
                        val imeVisible = rootInsets?.isVisible(WindowInsetsCompat.Type.ime()) == true
                        wasImeVisible = imeVisible
                        if (imeVisible) {
                            uiHandler.removeCallbacks(clearFocusOnImeCloseRunnable)
                        } else {
                            uiHandler.removeCallbacks(clearFocusOnImeCloseRunnable)
                            uiHandler.postDelayed(clearFocusOnImeCloseRunnable, 350L)
                        }
                        ViewCompat.requestApplyInsets(binding.rootContainer)
                    }
                }
            }
        )
    }

    private fun animateRootBottomPadding(view: View, targetBottom: Int) {
        if (lastAppliedBottomPadding == targetBottom && view.paddingBottom == targetBottom) return
        paddingAnimator?.cancel()
        val startBottom = view.paddingBottom
        paddingAnimator = ValueAnimator.ofInt(startBottom, targetBottom).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val value = anim.animatedValue as Int
                lastAppliedBottomPadding = value
                view.setPadding(view.paddingLeft, 0, view.paddingRight, value)
            }
            start()
        }
    }

    private fun scrollFocusedFieldIntoView() {
        binding.mainScrollView.post {
            binding.mainScrollView.smoothScrollTo(0, binding.mainScrollView.bottom)
        }
    }

    private fun clearInputFocusOnly() {
        binding.etUsername.clearFocus()
        binding.etPassword.clearFocus()
        binding.focusSink.requestFocus()
    }

    private fun clearFieldFocusAndHideKeyboard() {
        uiHandler.removeCallbacks(clearFocusOnImeCloseRunnable)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val focusView = currentFocus ?: binding.rootContainer
        imm?.hideSoftInputFromWindow(focusView.windowToken, 0)
        clearInputFocusOnly()
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    override fun onStart() {
        super.onStart()
        clearInputFocusOnly()
        registerWifiPowerReceiver()
        WifiAuthController.syncWifiPowerOnResume(this)
        uiHandler.post(countdownRunnable)
        checkForUpdatesIfOnline()
    }

    override fun onStop() {
        super.onStop()
        unregisterWifiPowerReceiver()
        clearFieldFocusAndHideKeyboard()
        paddingAnimator?.cancel()
        uiHandler.removeCallbacks(countdownRunnable)
    }

    private fun registerWifiPowerReceiver() {
        if (wifiStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (isInitialStickyBroadcast) return
                if (intent?.action == WifiManager.WIFI_STATE_CHANGED_ACTION) {
                    val state = intent.getIntExtra(
                        WifiManager.EXTRA_WIFI_STATE,
                        WifiManager.WIFI_STATE_UNKNOWN
                    )
                    when (state) {
                        WifiManager.WIFI_STATE_DISABLED ->
                            WifiAuthController.onWifiPowerChanged(this@MainActivity, false)
                        WifiManager.WIFI_STATE_ENABLED ->
                            WifiAuthController.onWifiPowerChanged(this@MainActivity, true)
                    }
                }
            }
        }
        wifiStateReceiver = receiver
        val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    private fun unregisterWifiPowerReceiver() {
        wifiStateReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        wifiStateReceiver = null
    }

    private fun ensureWifiOnBeforeAction(): Boolean {
        if (WifiScannerHelper.isWifiEnabled(this)) return true
        MaterialAlertDialogBuilder(this)
            .setTitle("Please Turn On Wi-Fi")
            .setMessage("Your device Wi-Fi is currently OFF. Please turn on Wi-Fi first so all buttons can connect automatically.")
            .setPositiveButton("Turn On Wi-Fi") { _, _ ->
                WifiScannerHelper.enableWifiOrOpenSettings(this)
            }
            .setNegativeButton("Cancel", null)
            .show()
        return false
    }

    private fun populateSavedInputs() {
        binding.etUsername.setText(prefs.username)
        binding.etPassword.setText(prefs.password)

        val keepImeOpenOnFocus = View.OnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                uiHandler.removeCallbacks(clearFocusOnImeCloseRunnable)
                v.post {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        binding.etUsername.onFocusChangeListener = keepImeOpenOnFocus
        binding.etPassword.onFocusChangeListener = keepImeOpenOnFocus
    }

    private fun wireButtons() {
        binding.btnHelp.setOnClickListener {
            showHelpDialog()
        }

        binding.btnVisitWebsite.setOnClickListener {
            openWebsite()
        }

        binding.cardMainDeveloper.setOnClickListener {
            openLinkedInProfile()
        }

        binding.btnUpdateApp.setOnClickListener {
            availableUpdate?.let { showUpdatePromptDialog(it) }
        }

        binding.btnSelectWifi.setOnClickListener {
            if (!ensureWifiOnBeforeAction()) return@setOnClickListener
            if (!WifiScannerHelper.hasLocationPermission(this)) {
                val wifiPerms = mutableListOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    wifiPerms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
                }
                locationPermLauncher.launch(wifiPerms.toTypedArray())
            } else {
                showWifiPickerDialog()
            }
        }

        binding.btnSaveCredential.setOnClickListener {
            clearFieldFocusAndHideKeyboard()
            if (!ensureWifiOnBeforeAction()) return@setOnClickListener
            val newUser = binding.etUsername.text?.toString()?.trim().orEmpty()
            val newPass = binding.etPassword.text?.toString().orEmpty()
            if (newUser.isEmpty() || newPass.isEmpty()) {
                Toast.makeText(this, "Please enter username and password", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val credentialsChanged = (newUser != prefs.username || newPass != prefs.password)
            val currentState = WifiAuthController.uiState.value.state
            val alreadyConnected = prefs.serviceEnabled &&
                (currentState == SecurePrefs.STATE_ACTIVE || currentState == SecurePrefs.STATE_WORKING)

            prefs.username = newUser
            prefs.password = newPass

            when {
                credentialsChanged -> {
                    Toast.makeText(this, "New credential saved — connecting...", Toast.LENGTH_SHORT).show()
                    requestNotifyPermissionAndStart(reconnect = true)
                }

                !alreadyConnected -> {
                    Toast.makeText(this, "Credential saved", Toast.LENGTH_SHORT).show()
                    requestNotifyPermissionAndStart(reconnect = false)
                }

                else -> {
                    Toast.makeText(this, "Credential already saved & connected", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnLoginNow.setOnClickListener {
            if (!ensureWifiOnBeforeAction()) return@setOnClickListener
            val currentState = WifiAuthController.uiState.value.state
            if (currentState == SecurePrefs.STATE_ACTIVE || currentState == SecurePrefs.STATE_WORKING) {
                return@setOnClickListener
            }

            val enteredUser = binding.etUsername.text?.toString()?.trim().orEmpty()
            val enteredPass = binding.etPassword.text?.toString().orEmpty()
            if (enteredUser.isNotEmpty() && enteredPass.isNotEmpty()) {
                prefs.username = enteredUser
                prefs.password = enteredPass
            } else if (!prefs.hasCredentials()) {
                Toast.makeText(this, "Enter username and password first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            requestNotifyPermissionAndStart(reconnect = false)
        }

        binding.btnStopService.setOnClickListener {
            if (!ensureWifiOnBeforeAction()) return@setOnClickListener
            val currentState = WifiAuthController.uiState.value.state
            if (!prefs.serviceEnabled && currentState == SecurePrefs.STATE_IDLE) {
                return@setOnClickListener
            }
            WifiAuthController.stopAll(this)
        }
    }

    private fun openWebsite() {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.website_url)))
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "No browser found to open website", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openLinkedInProfile() {
        try {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse(getString(R.string.developer_linkedin_url))
            )
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "No browser found to open LinkedIn", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showHelpDialog() {
        val helpView = layoutInflater.inflate(R.layout.dialog_help, null)
        val stepsContainer = helpView.findViewById<android.widget.LinearLayout>(R.id.helpStepsContainer)
        val helpCards = listOf(
            "Connect to Campus Wi-Fi" to "Join any MANUU Campus Wi-Fi, or tap Select Wi-Fi to inspect graphical signal bars and pick the strongest 5 GHz access point.",
            "Save Credential Once" to "Enter your MANUU Username and Password in the card below and tap Save Credential. Credentials stay encrypted offline on your phone.",
            "Connected & Protected" to "Once the center circle turns green, internet is verified. The 45-second watchdog keeps your session alive across rooms and resumes.",
            "Auto Switch Stronger Wi-Fi" to "If signal drops low, the app automatically prefers stronger campus Wi-Fi points (Android 10+ may show the system Wi-Fi confirmation panel).",
            "Pause, Login or Switch User" to "Tap Stop to pause auto-login, Login to reconnect immediately, or enter new credentials and tap Save Credential to change accounts."
        )

        helpCards.forEachIndexed { idx, (title, body) ->
            val cardView = layoutInflater.inflate(R.layout.item_help_step_card, stepsContainer, false)
            cardView.findViewById<android.widget.TextView>(R.id.tvHelpStepNumber).text = (idx + 1).toString()
            cardView.findViewById<android.widget.TextView>(R.id.tvHelpStepTitle).text = title
            cardView.findViewById<android.widget.TextView>(R.id.tvHelpStepBody).text = body
            stepsContainer.addView(cardView)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(helpView)
            .setNeutralButton(R.string.btn_visit_website) { _, _ -> openWebsite() }
            .setPositiveButton("Got It", null)
            .create()

        helpView.findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardHelpDeveloper)
            .setOnClickListener {
                dialog.dismiss()
                openLinkedInProfile()
            }

        dialog.show()
        applyCustomDialogWindow(dialog, cornerDp = 2, horizontalInsetDp = 6)
    }

    /** Styles an AlertDialog's outer window card with explicit corner radius and side inset. */
    private fun applyCustomDialogWindow(
        dialog: androidx.appcompat.app.AlertDialog,
        cornerDp: Int,
        horizontalInsetDp: Int = 6
    ) {
        val outerBg = android.graphics.drawable.InsetDrawable(
            android.graphics.drawable.GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@MainActivity, R.color.surface_bg))
                cornerRadius = dpToPx(cornerDp).toFloat()
            },
            dpToPx(horizontalInsetDp),
            dpToPx(12),
            dpToPx(horizontalInsetDp),
            dpToPx(12)
        )
        dialog.window?.apply {
            setBackgroundDrawable(outerBg)
            setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun showWifiPickerDialog() {
        if (!WifiScannerHelper.isLocationServicesEnabled(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Turn On Location (GPS)")
                .setMessage("Android hides available Wi-Fi scan results while Device Location (GPS) is OFF. Turn on Location to scan nearby high-speed Wi-Fi points.")
                .setPositiveButton("Turn On Location") { _, _ ->
                    WifiScannerHelper.openLocationSettings(this)
                }
                .setNeutralButton("System Wi-Fi") { _, _ ->
                    WifiScannerHelper.openSystemWifiPicker(this)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        lifecycleScope.launch {
            // 1. Read existing OS scan cache off main thread immediately (<20ms) while kicking off a background refresh.
            val quickResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val cur = WifiScannerHelper.getCurrentWifiStatus(this@MainActivity)
                val net = WifiScannerHelper.scanAvailableNetworks(this@MainActivity, triggerNewScan = false)
                cur to net
            }
            if (isFinishing || isDestroyed) return@launch
            if (quickResult.second.isNotEmpty()) {
                WifiScannerHelper.triggerWifiScanIfPermitted(this@MainActivity, minIntervalMs = 8000L)
                presentWifiPickerList(quickResult.second.take(20), quickResult.first)
                return@launch
            }

            // 2. Only wait briefly if OS cache was completely cold.
            Toast.makeText(this@MainActivity, "Scanning available Wi-Fi points...", Toast.LENGTH_SHORT).show()
            WifiScannerHelper.triggerWifiScanIfPermitted(this@MainActivity, minIntervalMs = 500L)
            var scannedNetworks = emptyList<WifiScannerHelper.ScannedWifiNetwork>()
            for (i in 0 until 3) {
                kotlinx.coroutines.delay(400L)
                scannedNetworks = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    WifiScannerHelper.scanAvailableNetworks(this@MainActivity, triggerNewScan = false)
                }
                if (scannedNetworks.isNotEmpty()) break
            }
            if (isFinishing || isDestroyed) return@launch
            if (scannedNetworks.isEmpty()) {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Available Wi-Fi Networks")
                    .setMessage("Android throttled background Wi-Fi scanning right now. You can select Wi-Fi in the system Wi-Fi panel.")
                    .setPositiveButton("Open System Wi-Fi") { _, _ ->
                        WifiScannerHelper.openSystemWifiPicker(this@MainActivity)
                    }
                    .setNegativeButton("Close", null)
                    .show()
            } else {
                val cur = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    WifiScannerHelper.getCurrentWifiStatus(this@MainActivity)
                }
                presentWifiPickerList(scannedNetworks.take(20), cur)
            }
        }
    }

    private fun presentWifiPickerList(
        networks: List<WifiScannerHelper.ScannedWifiNetwork>,
        current: WifiScannerHelper.CurrentWifiStatus?
    ) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_wifi_picker, null)
        val tvSubtitle = dialogView.findViewById<android.widget.TextView>(R.id.tvPickerSubtitle)
        val container = dialogView.findViewById<android.widget.LinearLayout>(R.id.wifiCardsContainer)

        tvSubtitle.text = if (current != null) {
            "Current: ${current.ssid} (${current.bandLabel} • ${current.qualityLabel})"
        } else {
            "Select a Wi-Fi card below:"
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Available Wi-Fi Networks")
            .setView(dialogView)
            .setNeutralButton("System Wi-Fi Panel") { _, _ ->
                WifiScannerHelper.openSystemWifiPicker(this)
            }
            .setNegativeButton("Close", null)
            .apply {
                if (current != null && current.isLowSignal) {
                    val best = networks.firstOrNull()
                    if (best != null && best.ssid != current.ssid && best.score > current.rssi + 8) {
                        setPositiveButton("Use Best (${best.ssid})") { _, _ ->
                            handleUserSelectedWifi(best, current)
                        }
                    }
                }
            }
            .create()

        for (net in networks) {
            val cardView = layoutInflater.inflate(R.layout.item_wifi_network_card, container, false)
            val card = cardView.findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardWifiItem)
            val tvSsid = cardView.findViewById<android.widget.TextView>(R.id.tvWifiCardSsid)
            val tvBadge = cardView.findViewById<android.widget.TextView>(R.id.tvWifiCardBadge)
            val tvMeta = cardView.findViewById<android.widget.TextView>(R.id.tvWifiCardMeta)

            val bars = listOf<View>(
                cardView.findViewById(R.id.signalBar1),
                cardView.findViewById(R.id.signalBar2),
                cardView.findViewById(R.id.signalBar3),
                cardView.findViewById(R.id.signalBar4),
                cardView.findViewById(R.id.signalBar5)
            )

            val isCurrent = current != null && current.ssid.equals(net.ssid, ignoreCase = true)
            tvSsid.text = net.ssid
            tvBadge.visibility = if (isCurrent) View.VISIBLE else View.GONE

            val security = if (net.isOpenNetwork) "Open" else "Secured"
            tvMeta.text = "${net.bandLabel} • $security • ${net.qualityLabel}"

            if (isCurrent) {
                card.strokeColor = ContextCompat.getColor(this, R.color.brand_green)
                card.strokeWidth = dpToPx(2)
            }

            val filledCount = net.signalBars
            val activeColor = ContextCompat.getColor(
                this,
                when {
                    filledCount >= 4 -> R.color.brand_green
                    filledCount == 3 -> R.color.brand_cyan_dark
                    filledCount == 2 -> R.color.brand_amber
                    else -> R.color.brand_red
                }
            )
            bars.forEachIndexed { idx, bar ->
                if (idx < filledCount) {
                    bar.setBackgroundResource(R.drawable.bg_signal_bar_filled)
                    bar.backgroundTintList = ColorStateList.valueOf(activeColor)
                } else {
                    bar.setBackgroundResource(R.drawable.bg_signal_bar_empty)
                    bar.backgroundTintList = null
                }
            }

            card.setOnClickListener {
                dialog.dismiss()
                handleUserSelectedWifi(net, current)
            }
            container.addView(cardView)
        }

        dialog.show()
        applyCustomDialogWindow(dialog, cornerDp = 5, horizontalInsetDp = 8)
    }

    private fun handleUserSelectedWifi(
        chosen: WifiScannerHelper.ScannedWifiNetwork,
        current: WifiScannerHelper.CurrentWifiStatus?
    ) {
        if (current != null && current.ssid == chosen.ssid) {
            if (!current.isLowSignal) {
                Toast.makeText(
                    this,
                    "${chosen.ssid} is working well (${chosen.bandLabel}, ${chosen.rssi} dBm)",
                    Toast.LENGTH_SHORT
                ).show()
                if (prefs.hasCredentials() && !prefs.serviceEnabled) {
                    requestNotifyPermissionAndStart(reconnect = false)
                }
                return
            } else {
                val stronger = if (prefs.isKnownOrManuuSsid(current.ssid)) {
                    WifiScannerHelper.findStrongerAlternative(this, current) { ssid ->
                        prefs.isKnownOrManuuSsid(ssid)
                    }
                } else {
                    null
                }
                if (stronger != null) {
                    Toast.makeText(
                        this,
                        "Signal is low — switching to high-power ${stronger.ssid} (${stronger.bandLabel})",
                        Toast.LENGTH_LONG
                    ).show()
                    val switched = WifiScannerHelper.requestSwitchToNetwork(this, stronger, currentSsid = current.ssid)
                    if (!switched || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiScannerHelper.openWifiSaveOrPanel(this, listOf(stronger))
                    }
                    return
                }
            }
        }

        val suggested = WifiScannerHelper.requestSwitchToNetwork(this, chosen, currentSsid = current?.ssid)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val msg = if (suggested) {
                "Preferring ${chosen.ssid} (${chosen.bandLabel}). Save/confirm in Wi-Fi dialog to switch."
            } else {
                "Select ${chosen.ssid} in the Wi-Fi panel to connect."
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            if (chosen.isOpenNetwork && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WifiScannerHelper.openWifiSaveOrPanel(this, listOf(chosen))
            } else {
                WifiScannerHelper.openSystemWifiPicker(this)
            }
        } else {
            if (suggested) {
                Toast.makeText(this, "Switching to ${chosen.ssid}...", Toast.LENGTH_SHORT).show()
            } else {
                WifiScannerHelper.openSystemWifiPicker(this)
            }
        }
    }

    private fun requestNotifyPermissionAndStart(reconnect: Boolean) {
        pendingForceReconnect = reconnect
        if (requestMissingStartupPermissions(startAfter = true, includeLocation = false)) {
            return
        }
        dispatchStart(reconnect)
    }

    private fun requestMissingStartupPermissions(startAfter: Boolean, includeLocation: Boolean): Boolean {
        val needed = mutableListOf<String>()
        if (includeLocation) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) return false
        pendingStartAfterPermission = startAfter
        startupPermissionsLauncher.launch(needed.toTypedArray())
        return true
    }

    private fun promptPostPermissionSetupIfNeeded() {
        if (isFinishing || isDestroyed) return
        if (!prefs.hasPromptedBatteryOpt && !WifiScannerHelper.isIgnoringBatteryOptimizations(this)) {
            prefs.hasPromptedBatteryOpt = true
            MaterialAlertDialogBuilder(this)
                .setTitle("Keep Auto-Connect Active")
                .setMessage("Allow unrestricted battery usage so ManuuNet stays connected and auto-switches Wi-Fi smoothly in the background.")
                .setPositiveButton("Allow Now") { _, _ ->
                    WifiScannerHelper.requestIgnoreBatteryOptimizations(this)
                }
                .setNegativeButton("Later", null)
                .show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !prefs.hasPromptedWifiSave &&
            WifiScannerHelper.isWifiEnabled(this) &&
            WifiScannerHelper.hasLocationPermission(this)
        ) {
            prefs.hasPromptedWifiSave = true
            lifecycleScope.launch {
                val candidates = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    WifiScannerHelper.scanAvailableNetworks(this@MainActivity, triggerNewScan = true)
                        .filter { it.isOpenNetwork }
                }
                if (candidates.isNotEmpty() && !isFinishing && !isDestroyed) {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Enable Auto-Connect Wi-Fi")
                        .setMessage("Save campus open Wi-Fi networks (${candidates.take(3).joinToString { it.ssid }}) once so your phone connects and switches automatically without asking.")
                        .setPositiveButton("Save Wi-Fi Now") { _, _ ->
                            WifiScannerHelper.openWifiSaveOrPanel(this@MainActivity, candidates)
                        }
                        .setNegativeButton("Later", null)
                        .show()
                }
            }
        }
    }

    private fun dispatchStart(reconnect: Boolean) {
        pendingWifiSelectionPrompt = true
        if (reconnect) {
            WifiAuthController.forceReconnectWithNewCredentials(this)
        } else {
            WifiAuthController.startOrLogin(this)
        }
    }

    private fun openWifiSelectorForDisconnectedState() {
        val openScanned = WifiScannerHelper.scanAvailableNetworks(this, triggerNewScan = false)
            .filter { it.isOpenNetwork }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && openScanned.isNotEmpty()) {
            Toast.makeText(
                this,
                "Tap Save once so your phone auto-connects & switches campus Wi-Fi",
                Toast.LENGTH_LONG
            ).show()
            WifiScannerHelper.openWifiSaveOrPanel(this, openScanned)
        } else {
            Toast.makeText(
                this,
                "Opening Wi-Fi panel — choose campus Wi-Fi once to auto-connect",
                Toast.LENGTH_SHORT
            ).show()
            WifiScannerHelper.openSystemWifiPicker(this)
        }
    }

    private fun observeAuthState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WifiAuthController.uiState.collect { ui ->
                    renderState(ui)
                }
            }
        }
    }

    private fun renderState(ui: WifiAuthController.UiState) {
        if (!ui.isWifiEnabled) {
            pendingWifiSelectionPrompt = false

            binding.tvStateBadge.text = "WIFI OFF"
            binding.tvStateBadge.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.brand_amber_soft))
            binding.tvStateBadge.setTextColor(ContextCompat.getColor(this, R.color.brand_amber))

            binding.tvStatusDetail.text = "Please turn on Wi-Fi first"
            binding.tvStatusDetail.visibility = View.VISIBLE

            binding.tvWifiSignal.text = "Wi-Fi is OFF — turn on Wi-Fi first"
            binding.tvWifiSignal.setTextColor(ContextCompat.getColor(this, R.color.brand_red))
            renderMainSignalBars(0, isLow = true)
            binding.btnSelectWifi.text = getString(R.string.btn_select_wifi)

            binding.btnLoginNow.isEnabled = true
            binding.btnLoginNow.alpha = 0.45f
            binding.btnStopService.isEnabled = true
            binding.btnStopService.alpha = 0.45f
            binding.btnSaveCredential.isEnabled = true
            binding.btnSaveCredential.alpha = 0.45f
            binding.btnSelectWifi.isEnabled = true
            binding.btnSelectWifi.alpha = 0.45f

            binding.progressConnecting.visibility = View.GONE
            binding.circleStatusBg.setBackgroundResource(R.drawable.bg_circle_idle)
            binding.ivCircleIcon.setImageResource(R.drawable.ic_wifi_center)
            binding.ivCircleIcon.imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvCircleLabel.text = "Wi-Fi is OFF"
            binding.tvCircleLabel.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvCountdown.text = "Wi-Fi Off"
            return
        }

        binding.btnSaveCredential.isEnabled = true
        binding.btnSaveCredential.alpha = 1.0f
        binding.btnSelectWifi.isEnabled = true
        binding.btnSelectWifi.alpha = 1.0f

        val cleanStatus = ui.statusText.ifBlank { "Stopped" }
        val showDetailInTopCard = ui.state == SecurePrefs.STATE_ERROR ||
            ui.needsWifiSelection ||
            (ui.state == SecurePrefs.STATE_WORKING && cleanStatus != "Connecting...")
        if (showDetailInTopCard) {
            binding.tvStatusDetail.text = cleanStatus
            binding.tvStatusDetail.visibility = View.VISIBLE
        } else {
            binding.tvStatusDetail.visibility = View.GONE
        }
        binding.tvStateBadge.text = ui.state

        binding.tvWifiSignal.text = ui.wifiSignalText
        binding.tvWifiSignal.setTextColor(
            ContextCompat.getColor(
                this,
                if (ui.isLowSignal) R.color.brand_red else R.color.text_secondary
            )
        )
        renderMainSignalBars(ui.currentSignalBars, ui.isLowSignal)
        binding.btnSelectWifi.text = when {
            ui.needsWifiSelection -> getString(R.string.btn_select_wifi)
            ui.strongerSuggestion != null -> "Switch Wi-Fi"
            else -> getString(R.string.btn_select_wifi)
        }

        if (ui.needsWifiSelection && pendingWifiSelectionPrompt) {
            pendingWifiSelectionPrompt = false
            openWifiSelectorForDisconnectedState()
        } else if (!ui.needsWifiSelection &&
            (ui.state == SecurePrefs.STATE_ACTIVE || ui.state == SecurePrefs.STATE_IDLE)
        ) {
            pendingWifiSelectionPrompt = false
        }

        val isConnectedOrConnecting =
            ui.state == SecurePrefs.STATE_ACTIVE || ui.state == SecurePrefs.STATE_WORKING

        binding.btnLoginNow.isEnabled = !isConnectedOrConnecting
        binding.btnLoginNow.alpha = if (isConnectedOrConnecting) 0.45f else 1.0f

        binding.btnStopService.isEnabled = isConnectedOrConnecting
        binding.btnStopService.alpha = if (isConnectedOrConnecting) 1.0f else 0.45f

        val (bgRes, fgRes) = when (ui.state) {
            SecurePrefs.STATE_ACTIVE -> R.color.brand_green_soft to R.color.brand_green
            SecurePrefs.STATE_ERROR -> R.color.brand_red_soft to R.color.brand_red
            else -> R.color.brand_amber_soft to R.color.brand_amber
        }
        binding.tvStateBadge.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        binding.tvStateBadge.setTextColor(ContextCompat.getColor(this, fgRes))

        when (ui.state) {
            SecurePrefs.STATE_ACTIVE -> {
                binding.progressConnecting.visibility = View.GONE
                binding.circleStatusBg.setBackgroundResource(R.drawable.bg_circle_green_filled)
                binding.ivCircleIcon.setImageResource(R.drawable.ic_check_white)
                binding.ivCircleIcon.imageTintList = null
                binding.tvCircleLabel.text = "Connected"
                binding.tvCircleLabel.setTextColor(ContextCompat.getColor(this, R.color.brand_green))
                checkForUpdatesIfOnline()
            }

            SecurePrefs.STATE_WORKING -> {
                binding.circleStatusBg.setBackgroundResource(R.drawable.bg_circle_connecting)
                binding.progressConnecting.visibility = View.VISIBLE
                binding.ivCircleIcon.setImageResource(R.drawable.ic_wifi_center)
                binding.ivCircleIcon.imageTintList = null
                binding.tvCircleLabel.text = "Connecting..."
                binding.tvCircleLabel.setTextColor(ContextCompat.getColor(this, R.color.brand_cyan_dark))
            }

            SecurePrefs.STATE_ERROR -> {
                binding.progressConnecting.visibility = View.GONE
                binding.circleStatusBg.setBackgroundResource(R.drawable.bg_circle_error)
                binding.ivCircleIcon.setImageResource(R.drawable.ic_wifi_center)
                binding.ivCircleIcon.imageTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.brand_red))
                binding.tvCircleLabel.text = cleanStatus
                binding.tvCircleLabel.setTextColor(ContextCompat.getColor(this, R.color.brand_red))
            }

            else -> {
                binding.progressConnecting.visibility = View.GONE
                binding.circleStatusBg.setBackgroundResource(R.drawable.bg_circle_idle)
                binding.ivCircleIcon.setImageResource(R.drawable.ic_wifi_center)
                binding.ivCircleIcon.imageTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_secondary))
                binding.tvCircleLabel.text = "Stopped"
                binding.tvCircleLabel.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        renderCountdown(ui)
    }

    private fun checkForUpdatesIfOnline() {
        if (isCheckingUpdate || availableUpdate != null) return
        isCheckingUpdate = true
        lifecycleScope.launch {
            try {
                val info = AppUpdateManager.checkForUpdate(this@MainActivity)
                if (info != null) {
                    availableUpdate = info
                    binding.btnUpdateApp.text = "Update Available (v${info.remoteVersionName})"
                    binding.btnUpdateApp.visibility = View.VISIBLE
                    if (promptedUpdateCode != info.remoteVersionCode) {
                        promptedUpdateCode = info.remoteVersionCode
                        showUpdatePromptDialog(info)
                    }
                }
            } finally {
                isCheckingUpdate = false
            }
        }
    }

    private fun showUpdatePromptDialog(info: AppUpdateManager.UpdateInfo) {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Update Available (v${info.remoteVersionName})")
            .setMessage(
                "Current version: v${info.currentVersionName}\n" +
                    "New version: v${info.remoteVersionName}\n\n" +
                    info.notes
            )
            .setPositiveButton("Update Now") { _, _ ->
                startInAppUpdate(info)
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun startInAppUpdate(info: AppUpdateManager.UpdateInfo) {
        Toast.makeText(
            this,
            "Opening v${info.remoteVersionName} download in browser...",
            Toast.LENGTH_SHORT
        ).show()
        if (!AppUpdateManager.openUpdateDownloadInBrowser(this, info.apkUrl)) {
            openWebsite()
        }
    }

    private fun renderMainSignalBars(filledCount: Int, isLow: Boolean) {
        val bars = listOf(
            binding.mainSignalBar1,
            binding.mainSignalBar2,
            binding.mainSignalBar3,
            binding.mainSignalBar4,
            binding.mainSignalBar5
        )
        val activeColor = ContextCompat.getColor(
            this,
            when {
                filledCount >= 4 && !isLow -> R.color.brand_green
                filledCount == 3 && !isLow -> R.color.brand_cyan_dark
                filledCount == 2 -> R.color.brand_amber
                else -> R.color.brand_red
            }
        )
        bars.forEachIndexed { idx, bar ->
            if (idx < filledCount) {
                bar.setBackgroundResource(R.drawable.bg_signal_bar_filled)
                bar.backgroundTintList = ColorStateList.valueOf(activeColor)
            } else {
                bar.setBackgroundResource(R.drawable.bg_signal_bar_empty)
                bar.backgroundTintList = null
            }
        }
    }

    private fun renderCountdown(ui: WifiAuthController.UiState) {
        if (!ui.serviceEnabled) {
            binding.tvCountdown.text = "Stopped"
            return
        }
        val expiresAt = ui.expiresAtMs
        val now = System.currentTimeMillis()
        if (expiresAt > now) {
            val totalSec = (expiresAt - now) / 1000L
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            binding.tvCountdown.text = String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        } else {
            binding.tvCountdown.text = "--:--:--"
        }
    }
}
