package com.manuu.wifiautologin.update

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Checks https://manuuwifi.vercel.app/version.json when internet is available
 * and opens the official download URL in the system browser when an update exists.
 */
object AppUpdateManager {

    private const val VERSION_CHECK_URL = "https://manuuwifi.vercel.app/version.json"
    private const val FALLBACK_APK_URL = "https://manuuwifi.vercel.app/MANUU-WiFi.apk"

    data class UpdateInfo(
        val remoteVersionCode: Long,
        val remoteVersionName: String,
        val currentVersionName: String,
        val apkUrl: String,
        val notes: String
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun hasActiveInternet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun getCurrentVersionName(context: Context): String {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.versionName ?: "1.0.0"
        } catch (_: Throwable) {
            "1.0.0"
        }
    }

    fun getCurrentVersionCode(context: Context): Long {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            PackageInfoCompat.getLongVersionCode(info)
        } catch (_: Throwable) {
            1L
        }
    }

    suspend fun checkForUpdate(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        if (!hasActiveInternet(context)) return@withContext null

        try {
            val req = Request.Builder()
                .url(VERSION_CHECK_URL)
                .header("Cache-Control", "no-cache")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank()) return@withContext null

                val json = JSONObject(raw)
                val remoteCode = json.optLong("versionCode", 0L)
                val remoteName = json.optString("versionName", "").trim()
                val apkUrl = json.optString("apkUrl", FALLBACK_APK_URL).ifBlank { FALLBACK_APK_URL }
                val notes = json.optString("notes", "Bug fixes and improvements.").trim()

                val currentCode = getCurrentVersionCode(context)
                val currentName = getCurrentVersionName(context)

                if (remoteCode > currentCode && remoteName.isNotEmpty()) {
                    UpdateInfo(
                        remoteVersionCode = remoteCode,
                        remoteVersionName = remoteName,
                        currentVersionName = currentName,
                        apkUrl = apkUrl,
                        notes = notes
                    )
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun openUpdateDownloadInBrowser(context: Context, apkUrl: String): Boolean {
        val target = apkUrl.ifBlank { FALLBACK_APK_URL }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
