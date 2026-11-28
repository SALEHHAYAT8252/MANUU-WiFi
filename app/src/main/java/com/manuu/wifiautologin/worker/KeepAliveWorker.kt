package com.manuu.wifiautologin.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.manuu.wifiautologin.data.SecurePrefs
import com.manuu.wifiautologin.service.WifiAuthController
import java.util.concurrent.TimeUnit

/**
 * WorkManager safety net that runs automatically every 2 hours before the 3-hour logout.
 */
class KeepAliveWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        WifiAuthController.runCheckBlocking(applicationContext)
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "manuu_wifi_keepalive_worker"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(
                SecurePrefs.AUTO_KEEPALIVE_MINUTES.toLong(),
                TimeUnit.MINUTES
            )
                // Keep WorkManager as a 2-hour background safety net instead of racing immediate login taps.
                .setInitialDelay(SecurePrefs.AUTO_KEEPALIVE_MINUTES.toLong(), TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}
