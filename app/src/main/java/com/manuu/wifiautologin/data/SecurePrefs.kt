package com.manuu.wifiautologin.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Offline encrypted storage for user credentials and session state.
 * Zero external database or internet connectivity is required.
 */
class SecurePrefs(context: Context) {

    private val appContext = context.applicationContext

    private val secretPrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                SECRET_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Throwable) {
            appContext.getSharedPreferences(SECRET_PREFS_NAME + "_fallback", Context.MODE_PRIVATE)
        }
    }

    private val statePrefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(STATE_PREFS_NAME, Context.MODE_PRIVATE)
    }

    var username: String
        get() = secretPrefs.getString(KEY_USERNAME, "").orEmpty()
        set(value) {
            secretPrefs.edit().putString(KEY_USERNAME, value.trim()).apply()
        }

    var password: String
        get() = secretPrefs.getString(KEY_PASSWORD, "").orEmpty()
        set(value) {
            secretPrefs.edit().putString(KEY_PASSWORD, value).apply()
        }

    var serviceEnabled: Boolean
        get() = statePrefs.getBoolean(KEY_SERVICE_ENABLED, false)
        set(value) {
            statePrefs.edit().putBoolean(KEY_SERVICE_ENABLED, value).apply()
        }

    var hasPromptedStartupPermissions: Boolean
        get() = statePrefs.getBoolean(KEY_PROMPTED_PERMS, false)
        set(value) {
            statePrefs.edit().putBoolean(KEY_PROMPTED_PERMS, value).apply()
        }

    var hasPromptedBatteryOpt: Boolean
        get() = statePrefs.getBoolean(KEY_PROMPTED_BATTERY, false)
        set(value) {
            statePrefs.edit().putBoolean(KEY_PROMPTED_BATTERY, value).apply()
        }

    var hasPromptedWifiSave: Boolean
        get() = statePrefs.getBoolean(KEY_PROMPTED_WIFI_SAVE, false)
        set(value) {
            statePrefs.edit().putBoolean(KEY_PROMPTED_WIFI_SAVE, value).apply()
        }

    var keepAliveUrl: String?
        get() = statePrefs.getString(KEY_KEEPALIVE_URL, null)
        set(value) {
            statePrefs.edit().putString(KEY_KEEPALIVE_URL, value).apply()
        }

    var logoutUrl: String?
        get() = statePrefs.getString(KEY_LOGOUT_URL, null)
        set(value) {
            statePrefs.edit().putString(KEY_LOGOUT_URL, value).apply()
        }

    var lastStatus: String
        get() = statePrefs.getString(KEY_LAST_STATUS, "Ready").orEmpty()
        set(value) {
            statePrefs.edit().putString(KEY_LAST_STATUS, value).apply()
        }

    var lastStatusState: String
        get() = statePrefs.getString(KEY_LAST_STATE, STATE_IDLE).orEmpty()
        set(value) {
            statePrefs.edit().putString(KEY_LAST_STATE, value).apply()
        }

    var lastKeepAliveTimestamp: Long
        get() = statePrefs.getLong(KEY_LAST_KEEPALIVE_TS, 0L)
        set(value) {
            statePrefs.edit().putLong(KEY_LAST_KEEPALIVE_TS, value).apply()
        }

    var sessionExpiresAtTimestamp: Long
        get() = statePrefs.getLong(KEY_SESSION_EXPIRES_TS, 0L)
        set(value) {
            statePrefs.edit().putLong(KEY_SESSION_EXPIRES_TS, value).apply()
        }

    var lastMagicToken: String?
        get() = statePrefs.getString(KEY_LAST_MAGIC, null)
        set(value) {
            statePrefs.edit().putString(KEY_LAST_MAGIC, value).apply()
        }

    var lastPortalOrigin: String?
        get() = statePrefs.getString(KEY_LAST_PORTAL_ORIGIN, null)
        set(value) {
            statePrefs.edit().putString(KEY_LAST_PORTAL_ORIGIN, value).apply()
        }

    fun getKnownCampusSsids(): Set<String> {
        return statePrefs.getStringSet(KEY_KNOWN_CAMPUS_SSIDS, emptySet()).orEmpty()
    }

    fun addKnownCampusSsid(ssid: String) {
        val clean = ssid.trim()
        if (clean.isBlank() || clean == "Connected Wi-Fi" || clean == "<unknown ssid>") return
        val updated = getKnownCampusSsids().toMutableSet().apply { add(clean) }
        statePrefs.edit().putStringSet(KEY_KNOWN_CAMPUS_SSIDS, updated).apply()
    }

    fun isKnownOrManuuSsid(ssid: String?): Boolean {
        val clean = ssid?.trim().orEmpty()
        if (clean.isBlank()) return false
        if (clean.contains("manuu", ignoreCase = true)) return true
        return getKnownCampusSsids().any { it.equals(clean, ignoreCase = true) }
    }

    fun hasCredentials(): Boolean = username.isNotBlank() && password.isNotBlank()

    fun clearSessionUrls() {
        statePrefs.edit()
            .remove(KEY_KEEPALIVE_URL)
            .remove(KEY_LOGOUT_URL)
            .remove(KEY_SESSION_EXPIRES_TS)
            .remove(KEY_LAST_MAGIC)
            .apply()
    }

    companion object {
        const val PORTAL_BASE_URL = "http://10.140.0.100:1000"
        const val AUTO_KEEPALIVE_MINUTES = 120
        const val THREE_HOURS_MS = 3L * 60L * 60L * 1000L

        const val STATE_IDLE = "STOPPED"
        const val STATE_ACTIVE = "ACTIVE"
        const val STATE_WORKING = "CONNECTING"
        const val STATE_ERROR = "ERROR"

        private const val SECRET_PREFS_NAME = "manuu_wifi_secret_prefs"
        private const val STATE_PREFS_NAME = "manuu_wifi_state_prefs"

        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_KEEPALIVE_URL = "keepalive_url"
        private const val KEY_LOGOUT_URL = "logout_url"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_STATE = "last_state"
        private const val KEY_LAST_KEEPALIVE_TS = "last_keepalive_ts"
        private const val KEY_SESSION_EXPIRES_TS = "session_expires_ts"
        private const val KEY_LAST_MAGIC = "last_magic"
        private const val KEY_LAST_PORTAL_ORIGIN = "last_portal_origin"
        private const val KEY_KNOWN_CAMPUS_SSIDS = "known_campus_ssids"
        private const val KEY_PROMPTED_PERMS = "prompted_startup_perms"
        private const val KEY_PROMPTED_BATTERY = "prompted_battery_opt"
        private const val KEY_PROMPTED_WIFI_SAVE = "prompted_wifi_save"
    }
}
