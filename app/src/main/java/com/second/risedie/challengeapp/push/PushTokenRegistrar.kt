package com.second.risedie.challengeapp.push

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.firebase.messaging.FirebaseMessaging
import com.second.risedie.challengeapp.security.SecureCredentialStore
import com.second.risedie.challengeapp.security.TrustedWebOrigin
import java.util.concurrent.TimeUnit

object PushTokenRegistrar {
    private const val PREFS = "grafit_push"
    private const val KEY_TOKEN = "access_token"
    private const val KEY_API_BASE = "api_base"
    private const val KEY_PUSH_ACTIVE = "push_active"
    private const val LOG_TAG = "GrafitPush"
    private const val REGISTER_WORK = "grafit_push_token_registration"
    private const val CLEAR_WORK = "grafit_push_token_unregistration"

    fun configure(context: Context, accessToken: String, apiBase: String) {
        val normalizedApiBase = TrustedWebOrigin.canonicalOrigin(apiBase) ?: return
        if (accessToken.isBlank()) return

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TOKEN)
            .putString(KEY_API_BASE, normalizedApiBase)
            .apply()

        synchronizePermission(context)
        activateIfPermitted(context)
    }

    private fun notificationPermissionGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    // Called after authenticated native session setup and after notification permission callback.
    fun activateIfPermitted(context: Context) {
        if (credentials(context) == null || !notificationPermissionGranted(context)) return
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(CLEAR_WORK)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PUSH_ACTIVE, true).apply()
        FirebaseMessaging.getInstance().isAutoInitEnabled = true
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token -> register(context, token) }
            .addOnFailureListener { error -> Log.w(LOG_TAG, "Unable to obtain FCM token", error) }
    }

    // When the user revokes Android notification permission, stop collecting
    // FCM tokens and clear the token on the authenticated GraFit device too.
    fun synchronizePermission(context: Context) {
        if (notificationPermissionGranted(context)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_PUSH_ACTIVE, false)) return
        prefs.edit().putBoolean(KEY_PUSH_ACTIVE, false).apply()
        FirebaseMessaging.getInstance().isAutoInitEnabled = false
        FirebaseMessaging.getInstance().deleteToken()
            .addOnFailureListener { error -> Log.w(LOG_TAG, "Token deletion on permission revoke failed", error) }
        val manager = WorkManager.getInstance(context.applicationContext)
        manager.cancelUniqueWork(REGISTER_WORK)
        val clear = OneTimeWorkRequestBuilder<PushTokenRegistrationWorker>()
            .setInputData(Data.Builder().putBoolean(PushTokenRegistrationWorker.KEY_CLEAR_PUSH, true).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        manager.enqueueUniqueWork(CLEAR_WORK, ExistingWorkPolicy.REPLACE, clear)
    }

    fun register(context: Context, fcmToken: String) {
        if (fcmToken.isBlank()) return
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PUSH_ACTIVE, false)
            || credentials(context) == null || !notificationPermissionGranted(context)) return

        val request = OneTimeWorkRequestBuilder<PushTokenRegistrationWorker>()
            .setInputData(Data.Builder().putString(PushTokenRegistrationWorker.KEY_FCM_TOKEN, fcmToken).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(REGISTER_WORK, ExistingWorkPolicy.REPLACE, request)
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        // Disable persisted auto-init before deleting the FCM token (async cleanup).
        FirebaseMessaging.getInstance().isAutoInitEnabled = false
        FirebaseMessaging.getInstance().deleteToken()
            .addOnFailureListener { error -> Log.w(LOG_TAG, "Unable to delete FCM token", error) }
        SecureCredentialStore(context).clearAccessToken()
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(REGISTER_WORK)
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(CLEAR_WORK)
    }

    internal fun credentials(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val accessToken = SecureCredentialStore(context).readAccessToken().orEmpty()
        val apiBase = TrustedWebOrigin.canonicalOrigin(prefs.getString(KEY_API_BASE, null))
        return if (accessToken.isNotBlank() && apiBase != null) accessToken to apiBase else null
    }
}
