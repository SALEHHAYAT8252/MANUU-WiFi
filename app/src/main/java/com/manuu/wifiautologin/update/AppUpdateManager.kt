package com.manuu.wifiautologin.update

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Checks https://manuuwifi.vercel.app/version.json when internet is available,
 * downloads the newer APK into cache, and opens the Android PackageInstaller.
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

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createInstallPermissionIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                android.net.Uri.parse("package:${context.packageName}")
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    suspend fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "MANUU-WiFi-update.apk")
            if (outFile.exists()) outFile.delete()

            val req = Request.Builder()
                .url(apkUrl)
                .header("Cache-Control", "no-cache")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${resp.code}"))
                }
                val body = resp.body
                    ?: return@withContext Result.failure(IllegalStateException("Empty download"))
                val totalBytes = body.contentLength()
                var downloaded = 0L
                val buffer = ByteArray(16 * 1024)

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                onProgress(pct)
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (outFile.length() < 500_000L) {
                return@withContext Result.failure(IllegalStateException("Downloaded APK is incomplete."))
            }

            // Also track download on the website stats best-effort
            try {
                val trackReq = Request.Builder()
                    .url("https://manuuwifi.vercel.app/api/downloads")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                client.newCall(trackReq).execute().close()
            } catch (_: Throwable) {
            }

            Result.success(outFile)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}
