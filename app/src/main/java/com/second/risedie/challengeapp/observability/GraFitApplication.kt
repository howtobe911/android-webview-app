package com.second.risedie.challengeapp.observability

import android.app.Application
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Build
import androidx.work.*
import com.second.risedie.challengeapp.BuildConfig
import java.util.concurrent.TimeUnit

class GraFitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (!BuildConfig.GRAFIT_TELEMETRY_ENABLED) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            DiagnosticOutbox.record(this, "native_crash")
            if (previous != null) previous.uncaughtException(thread, error)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching {
            val preferences = getSharedPreferences("ops_diagnostics_v50", MODE_PRIVATE)
            val last = preferences.getLong("last_exit_checked", 0)
            val exits = getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 5)
            exits.filter { it.timestamp > last }.forEach {
                when (it.reason) {
                    ApplicationExitInfo.REASON_ANR -> DiagnosticOutbox.record(this, "native_anr", it.timestamp / 1000)
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> DiagnosticOutbox.record(this, "native_crash", it.timestamp / 1000)
                }
            }
            preferences.edit().putLong("last_exit_checked", System.currentTimeMillis()).apply()
        }
        val request = PeriodicWorkRequestBuilder<DiagnosticWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build()
        runCatching { WorkManager.getInstance(this).enqueueUniquePeriodicWork("grafit_diagnostics_v50", ExistingPeriodicWorkPolicy.KEEP, request) }
    }
}
