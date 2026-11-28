package com.manuu.wifiautologin.ui

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SecurePrefs
    private var pendingForceReconnect: Boolean = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val countdownRunnable = object : Runnable {
        override fun run() {
            renderCountdown(WifiAuthController.uiState.value)
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val startupPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        WifiAuthController.evaluateWifiHealthAsync(this, force = true)
        if (pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            dispatchStart(pendingForceReconnect)
        }
    }

    private var pendingStartAfterPermission: Boolean = false
    private var availableUpdate: AppUpdateManager.UpdateInfo? = null
    private var pendingInstallAfterSettings: AppUpdateManager.UpdateInfo? = null
    private var promptedUpdateCode: Long = -1L
    private var isCheckingUpdate: Boolean = false
    private var pendingWifiSelectionPrompt: Boolean = false

    private val installPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val pending = pendingInstallAfterSettings
        pendingInstallAfterSettings = null
        if (pending != null && AppUpdateManager.canInstallPackages(this)) {
            startInAppUpdate(pending)
        }
    }

    private val locationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showWifiPickerDialog()
        } else {
            Toast.makeText(
                this,
                "Location permission is needed to scan Wi-Fi bands. Opening system Wi-Fi...",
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
        if (!prefs.hasPromptedStartupPermissions) {
            prefs.hasPromptedStartupPermissions = true
            requestMissingStartupPermissions(startAfter = false, includeLocation = true)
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
        uiHandler.post(countdownRunnable)
        WifiAuthController.evaluateWifiHealthAsync(this)
        checkForUpdatesIfOnline()
    }

    override fun onStop() {
        super.onStop()
        clearFieldFocusAndHideKeyboard()
        paddingAnimator?.cancel()
        uiHandler.removeCallbacks(countdownRunnable)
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
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.help_title)
                .setMessage(R.string.help_message)
                .setNeutralButton(R.string.btn_visit_website) { _, _ -> openWebsite() }
                .setPositiveButton("OK", null)
                .show()
        }

        binding.btnVisitWebsite.setOnClickListener {
            openWebsite()
        }

        binding.btnUpdateApp.setOnClickListener {
            availableUpdate?.let { showUpdatePromptDialog(it) }
        }

        binding.btnSelectWifi.setOnClickListener {
            if (!WifiScannerHelper.hasLocationPermission(this)) {
                locationPermLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            } else {
                showWifiPickerDialog()
            }
        }

        binding.btnSaveCredential.setOnClickListener {
            clearFieldFocusAndHideKeyboard()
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

    private fun showWifiPickerDialog() {
        val current = WifiScannerHelper.getCurrentWifiStatus(this)
        val networks = WifiScannerHelper.scanAvailableNetworks(this, triggerNewScan = true)

        if (networks.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Available Wi-Fi Networks")
                .setMessage("No scan results yet (Android throttles scans or GPS/Location is off). You can open the system Wi-Fi switcher directly.")
                .setPositiveButton("Open System Wi-Fi") { _, _ ->
                    WifiScannerHelper.openSystemWifiPicker(this)
                }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        val labels = networks.map { net ->
            val currentMark = if (current != null && current.ssid == net.ssid) " [Current]" else ""
            val security = if (net.isOpenNetwork) "Open" else "Secured"
            "${net.ssid}$currentMark\n${net.bandLabel} • ${net.rssi} dBm (${net.qualityLabel}) • $security"
        }.toTypedArray()

        val currentLine = if (current != null) {
            "Current: ${current.ssid} (${current.bandLabel}, ${current.rssi} dBm - ${current.qualityLabel})"
        } else {
            "Select a high-power Wi-Fi below:"
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Select Wi-Fi Network")
            .setItems(labels) { _, which ->
                val chosen = networks[which]
                handleUserSelectedWifi(chosen, current)
            }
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
            .show()
        Toast.makeText(this, currentLine, Toast.LENGTH_SHORT).show()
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
                    val switched = WifiScannerHelper.requestSwitchToNetwork(this, stronger)
                    if (!switched || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiScannerHelper.openSystemWifiPicker(this)
                    }
                    return
                }
            }
        }

        val suggested = WifiScannerHelper.requestSwitchToNetwork(this, chosen)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val msg = if (suggested) {
                "Preferred ${chosen.ssid} (${chosen.bandLabel}). Confirm in Wi-Fi panel if needed."
            } else {
                "Select ${chosen.ssid} in the Wi-Fi panel to connect."
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            WifiScannerHelper.openSystemWifiPicker(this)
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
        if (includeLocation &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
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

    private fun dispatchStart(reconnect: Boolean) {
        pendingWifiSelectionPrompt = true
        if (reconnect) {
            WifiAuthController.forceReconnectWithNewCredentials(this)
        } else {
            WifiAuthController.startOrLogin(this)
        }
    }

    private fun openWifiSelectorForDisconnectedState() {
        val hasLoc = WifiScannerHelper.hasLocationPermission(this)
        val cachedNetworks = if (hasLoc) {
            WifiScannerHelper.scanAvailableNetworks(this, triggerNewScan = true)
        } else {
            emptyList()
        }
        if (cachedNetworks.isNotEmpty()) {
            Toast.makeText(
                this,
                "Select available MANUU Wi-Fi to connect automatically",
                Toast.LENGTH_SHORT
            ).show()
            showWifiPickerDialog()
        } else {
            Toast.makeText(
                this,
                "Not connected to Wi-Fi — choose a campus network to connect",
                Toast.LENGTH_LONG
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
        val cleanStatus = ui.statusText.ifBlank { "Stopped" }
        val showDetailInTopCard = ui.state == SecurePrefs.STATE_ERROR ||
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
        if (!AppUpdateManager.canInstallPackages(this)) {
            pendingInstallAfterSettings = info
            MaterialAlertDialogBuilder(this)
                .setTitle("Allow App Install")
                .setMessage("Please allow \"Install unknown apps\" for MANUU WIFI LOGIN to install the update.")
                .setPositiveButton("Open Settings") { _, _ ->
                    installPermLauncher.launch(AppUpdateManager.createInstallPermissionIntent(this))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Downloading Update")
            .setMessage("Downloading v${info.remoteVersionName}... 0%")
            .setCancelable(false)
            .create()
        progressDialog.show()

        lifecycleScope.launch {
            val result = AppUpdateManager.downloadAndInstallApk(this@MainActivity, info.apkUrl) { pct ->
                runOnUiThread {
                    if (progressDialog.isShowing) {
                        progressDialog.setMessage("Downloading v${info.remoteVersionName}... $pct%")
                    }
                }
            }
            withContext(Dispatchers.Main) {
                if (progressDialog.isShowing) progressDialog.dismiss()
                result.onSuccess { apkFile ->
                    try {
                        AppUpdateManager.launchApkInstaller(this@MainActivity, apkFile)
                    } catch (_: Throwable) {
                        openWebsite()
                    }
                }.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        "Update download failed: ${err.message ?: "error"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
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
