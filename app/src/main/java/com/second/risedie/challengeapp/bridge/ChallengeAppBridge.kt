package com.second.risedie.challengeapp.bridge

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.ext.SdkExtensions
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import com.second.risedie.challengeapp.BuildConfig
import com.second.risedie.challengeapp.health.HealthConnectRepository
import com.second.risedie.challengeapp.health.LiveStepTracker
import com.second.risedie.challengeapp.ui.ChallengeWebViewActivity
import com.second.risedie.challengeapp.sync.ForegroundHealthSyncEngine
import com.second.risedie.challengeapp.sync.HealthSyncWorker
import com.second.risedie.challengeapp.sync.HealthSyncLogger
import com.second.risedie.challengeapp.push.PushTokenRegistrar
import com.second.risedie.challengeapp.security.NativeAuthSession
import com.second.risedie.challengeapp.security.SecureCredentialStore
import com.second.risedie.challengeapp.security.TrustedWebOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ChallengeAppBridge(
    private val activity: ComponentActivity,
    private val onLaunchPermissions: (Intent) -> Unit,
    private val onLaunchActivityRecognitionPermission: () -> Unit,
    private val isActivityRecognitionGranted: () -> Boolean,
    private val onNotifyJavascript: (String) -> Unit,
    private val onDebugJavascript: (String) -> Unit,
    private val onActivitySyncJavascript: (String) -> Unit,
    private val onPrerequisitesJavascript: (String) -> Unit,
    private val onBackgroundReadinessJavascript: (String) -> Unit,
    private val onLaunchNotificationPermission: () -> Unit,
) : NativeBridgeEndpoint {
    private val context: Context = activity.applicationContext
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val permissionFlowInProgress = AtomicBoolean(false)
    private val notificationPermissionInProgress = AtomicBoolean(false)
    private val physicalPermissionInProgress = AtomicBoolean(false)
    private val permissionStateLock = Any()
    private var permissionRefreshEpoch = 0L
    private var permissionRefreshRunning = false
    private var lastPermissionCheckElapsed = 0L
    private var lastMetricScope: String? = null
    // App-private random identifier, not an Android hardware identifier. Auto
    // backup is disabled in Manifest; a new install has a new identifier.
    private val activityInstallationId: String = context.getSharedPreferences("grafit_activity_installation", Context.MODE_PRIVATE).let { prefs ->
        prefs.getString("id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
    }
    private val permissionStateChecked = AtomicBoolean(false)
    private val stepSourceEvidenceRefreshInProgress = AtomicBoolean(false)
    private val stepSourceEvidenceChecked = AtomicBoolean(false)
    private val stepDataObserved = AtomicBoolean(false)
    private val distanceDataObserved = AtomicBoolean(false)
    private val exerciseDataObserved = AtomicBoolean(false)
    private val detectedStepWriterPackage = AtomicReference<String?>(null)
    private val detectedDistanceWriterPackage = AtomicReference<String?>(null)
    private val detectedExerciseWriterPackage = AtomicReference<String?>(null)
    private val permissionRequestStage = AtomicReference(PermissionRequestStage.NONE)
    private val permissionsMutex = Mutex()
    private val healthSyncLogger = HealthSyncLogger(context)
    private val healthRepository = HealthConnectRepository(context, healthSyncLogger)
    private val liveStepTracker = LiveStepTracker(context)
    private val foregroundSyncEngine = ForegroundHealthSyncEngine(context, liveStepTracker) { eventJson ->
        onActivitySyncJavascript(eventJson)
        // Provider discovery is diagnostic: only inspect it after an exact current
        // aggregate receipt, never compete with the first useful HC read.
        val result = runCatching { JSONObject(eventJson) }.getOrNull()
        if (result?.optBoolean("receipt_verified", false) == true && !onDeviceStepsSupported() && !stepSourceEvidenceChecked.get()) {
            bridgeScope.launch {
                val permission = JSONObject(cachedPermissionPayload)
                if (permissionStateChecked.get() && permission.optBoolean("steps_read_granted", false)) refreshActivitySourceEvidenceAndNotify()
            }
        }
    }
    private val nativeAuthSession = NativeAuthSession(context)

    @Volatile
    private var cachedPermissionPayload: String = permissionPayload(
        available = false,
        granted = false,
        pending = false,
        message = "Проверяем доступность Health Connect.",
    )

    init {
        logDebug("bridge:init")
        emitDebugEvent("bridge:init", mapOf("sdkStatus" to sdkStatus(), "activityRecognitionGranted" to isActivityRecognitionGranted()))
        if (hasNativeSession() && isActivityRecognitionGranted()) liveStepTracker.start() else liveStepTracker.stop()
        refreshPermissionState(notifyJavascript = false, enqueueNativeSync = false)
    }

    private fun sdkStatus(): Int = healthRepository.sdkStatus()

    private fun sdkExtension34(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        runCatching { SdkExtensions.getExtensionVersion(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) }.getOrDefault(0)
    } else {
        0
    }

    private fun onDeviceStepsSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && sdkExtension34() >= 20

    private fun notificationPermissionRequired(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private fun notificationPermissionGranted(): Boolean =
        !notificationPermissionRequired() ||
            activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private val healthClient: HealthConnectClient?
        get() = healthRepository.clientOrNull()

    fun getHealthSyncLog(): String = JSONObject()
        .put("content", healthSyncLogger.tail(400))
        .toString()

    fun clearHealthSyncLog(): String {
        val cleared = healthSyncLogger.clear()
        return JSONObject()
            .put("cleared", cleared)
            .put("content", if (cleared) healthSyncLogger.tail(400) else "Не удалось очистить журнал.")
            .toString()
    }

    fun shareHealthSyncLog(): String {
        val shared = healthSyncLogger.share(activity)
        return JSONObject()
            .put("shared", shared)
            .put("message", if (shared) "Открыто системное меню отправки." else "Журнал ещё не создан.")
            .toString()
    }

    fun getBridgeInfo(): String {
        val status = sdkStatus()
        return JSONObject()
            .put("bridge", "ChallengeAppBridge")
            .put("platform", "android")
            .put("sdk_int", Build.VERSION.SDK_INT)
            .put("sdk_extension_34", sdkExtension34())
            .put("on_device_steps_supported", onDeviceStepsSupported())
            .put("health_connect_package", HealthConnectRepository.HEALTH_CONNECT_PACKAGE_NAME)
            .put("sdk_status", status)
            .put("available", status == HealthConnectClient.SDK_AVAILABLE)
            .put("permissions", JSONArray(healthRepository.dataPermissions.toList()))
            .put("background_read_supported", healthRepository.isBackgroundReadAvailable())
            .put("activity_recognition_granted", isActivityRecognitionGranted())
            .put("app_version", BuildConfig.VERSION_NAME)
            .put("app_version_code", BuildConfig.VERSION_CODE)
            .put("preferred_source", "health_connect")
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("known_health_apps", knownHealthApps())
            .toString()
    }


    fun getActivityPrerequisites(): String = activityPrerequisitesPayload().toString()

    fun getBackgroundActivityReadiness(): String = backgroundActivityReadinessPayload().toString()

    fun openBackgroundActivitySettings(): String {
        val packageUri = Uri.parse("package:${context.packageName}")
        val candidates = listOf(
            "battery" to Intent("android.settings.APP_BATTERY_SETTINGS").setData(packageUri),
            "application_details" to Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(packageUri),
        )

        for ((destination, intent) in candidates) {
            try {
                if (intent.resolveActivity(context.packageManager) == null) continue
                activity.startActivity(intent)
                return JSONObject().put("opened", true).put("destination", destination).toString()
            } catch (_: ActivityNotFoundException) {
            } catch (_: Throwable) {
            }
        }

        return JSONObject()
            .put("opened", false)
            .put("message", "Не удалось открыть системные настройки приложения.")
            .toString()
    }

    fun getBatteryOptimizationState(): String {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val provider = activityProviderPackages().firstOrNull { isPackageInstalled(it.first) }
        fun row(packageName: String, label: String): JSONObject {
            val ignoringOptimizations: Boolean? = pm?.isIgnoringBatteryOptimizations(packageName)
            return JSONObject()
                .put("package", packageName)
                .put("label", label)
                .put("installed", isPackageInstalled(packageName))
                .put("optimization_state_known", ignoringOptimizations != null)
                .put("ignoring_battery_optimizations", ignoringOptimizations ?: JSONObject.NULL)
                .put("unrestricted", ignoringOptimizations ?: JSONObject.NULL) // compatibility alias; not an Android UI-mode claim
        }
        return JSONObject().put("platform", "android")
            .put("app", row(context.packageName, "GraFit"))
            .put("health_connect", row(HealthConnectRepository.HEALTH_CONNECT_PACKAGE_NAME, "Health Connect"))
            .put("provider", if (provider != null) row(provider.first, provider.second) else JSONObject.NULL)
            .toString()
    }

    fun openBatterySettingsFor(target: String?): String {
        val provider = activityProviderPackages().firstOrNull { isPackageInstalled(it.first) }
        val packageName = when (target?.trim()) {
            "app" -> context.packageName
            "health_connect" -> HealthConnectRepository.HEALTH_CONNECT_PACKAGE_NAME
            "provider" -> provider?.first
            else -> null
        } ?: return JSONObject().put("opened", false).put("message", "Приложение не найдено.").toString()
        val uri = Uri.parse("package:$packageName")
        val candidates = listOf(Intent("android.settings.APP_BATTERY_SETTINGS").setData(uri), Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(uri))
        for (intent in candidates) try { if (intent.resolveActivity(context.packageManager) != null) { activity.startActivity(intent); return JSONObject().put("opened", true).put("package", packageName).toString() } } catch (_: Throwable) {}
        return JSONObject().put("opened", false).put("message", "Не удалось открыть настройки батареи.").toString()
    }

    fun performActivityPrerequisiteAction(actionId: String?): String {
        val id = actionId?.trim().orEmpty()
        val packageName = when (id) {
            "health_connect" -> HealthConnectRepository.HEALTH_CONNECT_PACKAGE_NAME
            "google_fit" -> "com.google.android.apps.fitness"
            "samsung_health" -> "com.sec.android.app.shealth"
            "huawei_health" -> "com.huawei.health"
            "honor_health" -> "com.hihonor.health"
            "mi_fitness" -> "com.xiaomi.wearable"
            "zepp_life" -> "com.xiaomi.hm.health"
            "zepp" -> "com.huami.watch.hmwatchmanager"
            else -> return JSONObject().put("opened", false).put("message", "Неизвестное действие readiness gate.").toString()
        }

        val sdkStatus = sdkStatus()
        if (id == "health_connect" && sdkStatus == HealthConnectClient.SDK_UNAVAILABLE) {
            return JSONObject().put("opened", false).put("message", "Health Connect недоступен на этом устройстве.").toString()
        }

        val candidates = mutableListOf<Intent>()
        val healthConnectUpdateRequired = id == "health_connect" &&
            sdkStatus == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED

        if (healthConnectUpdateRequired || !isPackageInstalled(packageName)) {
            candidates += Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).setPackage("com.android.vending")
            candidates += Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$packageName"))
        } else {
            context.packageManager.getLaunchIntentForPackage(packageName)?.let { candidates += it }
            candidates += Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:$packageName"))
        }

        for (intent in candidates) {
            try {
                activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return JSONObject().put("opened", true).put("action_id", id).toString()
            } catch (_: ActivityNotFoundException) {
            } catch (_: Throwable) {
            }
        }
        return JSONObject().put("opened", false).put("action_id", id).put("message", "Не удалось открыть безопасное действие.").toString()
    }

    @Volatile private var sessionEnding = false
    fun authenticate(operation: String?, payload: String?): String {
        val result = nativeAuthSession.authenticate(operation, payload)
        if (runCatching { JSONObject(result).optBoolean("ok") }.getOrDefault(false)) sessionEnding = false
        return result
    }

    override fun endWebSession() {
        sessionEnding = true
        NativeAuthSession.invalidateSession()
        foregroundSyncEngine.cancelSession()
        liveStepTracker.stop()
        HealthSyncWorker.cancelAll(context)
        PushTokenRegistrar.clear(context)
    }

    fun onPermissionLaunchAborted() {
        permissionFlowInProgress.set(false)
        notificationPermissionInProgress.set(false)
        permissionRequestStage.set(PermissionRequestStage.NONE)
    }

    override fun hasNativeSession(): Boolean = !sessionEnding && NativeAuthSession.isSessionActive() && SecureCredentialStore(context).readAccessToken() != null

    fun clearAuthSession(): String {
        nativeAuthSession.clear()
        return JSONObject().put("cleared", true).toString()
    }

    fun refreshAccessToken(): String = nativeAuthSession.refresh()

    fun configureNativeHealthSync(sourceId: String?): String {
        healthSyncLogger.info("configuration", "bridge", "configure_requested")
        val normalizedToken = SecureCredentialStore(context).readAccessToken().orEmpty()
        val normalizedApiBase = TrustedWebOrigin.canonicalOrigin(BuildConfig.APP_WEB_URL)
        val normalizedSourceId = sourceId?.trim()?.toLongOrNull() ?: 0L

        if (normalizedToken.isBlank() || normalizedApiBase == null || normalizedSourceId <= 0L) {
            return JSONObject()
                .put("configured", false)
                .put("message", "Недостаточно данных для фоновой Health Connect синхронизации.")
                .toString()
        }

        foregroundSyncEngine.configure(normalizedToken, normalizedApiBase, normalizedSourceId)
        HealthSyncWorker.enqueuePeriodic(context)
        // Foreground startup/resume owns the immediate request. Reconnect/boot
        // are the only events allowed to schedule the constrained recovery job.
        if (ChallengeWebViewActivity.isInForeground) foregroundSyncEngine.startForegroundLoop()

        runCatching { PushTokenRegistrar.configure(context, normalizedToken, normalizedApiBase) }
            .onFailure { healthSyncLogger.warn("configuration", "bridge", "push_configuration_failed_non_blocking", error = it) }
        // Permission dialogs are owned by the first-launch/recovery coordinator. Configuration must be side-effect free.
        emitDebugEvent("foreground_sync:configured", mapOf("apiBase" to normalizedApiBase, "sourceId" to normalizedSourceId))

        return JSONObject()
            .put("configured", true)
            .put("source_id", normalizedSourceId)
            .put("server_timezone", "UTC")
            .put("foreground_loop_min_seconds", 120)
            .put("foreground_loop_max_seconds", 120)
            .put("immediate_sync_queued", false)
            .toString()
    }



    fun clearNativePushRegistration(): String {
        PushTokenRegistrar.clear(context)
        return JSONObject().put("cleared", true).toString()
    }

    fun resetLiveAnchorFromServer(activityDate: String?, serverSteps: String?, recordedAt: String?): String {
        val day = activityDate?.trim().orEmpty()
        val steps = serverSteps?.trim()?.toLongOrNull() ?: 0L
        val action = liveStepTracker.resetAnchorFromServer(day, steps, recordedAt?.trim()?.takeIf { it.isNotBlank() })
        return JSONObject()
            .put("reset", action.startsWith("hard_reset"))
            .put("action", action)
            .put("activity_date", day)
            .put("server_steps", steps)
            .toString()
    }

    fun triggerNativeHealthSync(): String {
        return requestForegroundSync("manual_refresh")
    }

    fun requestForegroundSync(reason: String?): String {
        return foregroundSyncEngine.requestForegroundSync(reason?.trim().orEmpty()).toString()
    }

    fun getPermissionState(): String {
        val shouldRefresh = synchronized(permissionStateLock) {
            val age = SystemClock.elapsedRealtime() - lastPermissionCheckElapsed
            !permissionRefreshRunning && (lastPermissionCheckElapsed == 0L ||
                age >= (if (permissionStateChecked.get()) 10_000L else 1_000L))
        }
        if (shouldRefresh) refreshPermissionState(notifyJavascript = true, enqueueNativeSync = false, coalesce = true)
        return cachedPermissionPayload
    }

    private fun invalidatePermissionCheck() = synchronized(permissionStateLock) {
        permissionRefreshEpoch++
        permissionRefreshRunning = false
        lastPermissionCheckElapsed = 0L
        permissionStateChecked.set(false)
        cachedPermissionPayload = JSONObject(cachedPermissionPayload).put("state_checked", false)
            .put("permission_revision", permissionRefreshEpoch).toString()
    }

    fun requestActivityPermissions(): String {
        logDebug("permissions:request:start", mapOf("activityRecognitionGranted" to isActivityRecognitionGranted(), "sdkStatus" to sdkStatus()))
        emitDebugEvent("permissions:request:start", mapOf("activityRecognitionGranted" to isActivityRecognitionGranted(), "sdkStatus" to sdkStatus()))

        // Compatibility wrapper for explicit user actions: request only the next missing layer.
        // It intentionally does not chain multiple system dialogs; the coordinator owns sequencing.
        if (isActivityRecognitionGranted()) liveStepTracker.start()
        return requestHealthSourcePermissions()
    }

    fun requestPhysicalActivityPermission(): String {
        logDebug("permissions:physical:request", mapOf("activityRecognitionGranted" to isActivityRecognitionGranted()))
        emitDebugEvent("permissions:physical:request", mapOf("activityRecognitionGranted" to isActivityRecognitionGranted()))

        if (isActivityRecognitionGranted()) {
            if (hasNativeSession()) liveStepTracker.start()
            return JSONObject(cachedPermissionPayload).put("physical_activity_granted", true)
                .put("physical_activity_pending", false).toString()
        }
        if (!physicalPermissionInProgress.compareAndSet(false, true)) {
            return JSONObject(cachedPermissionPayload).put("physical_activity_pending", true).toString()
        }
        return try {
            onLaunchActivityRecognitionPermission()
            JSONObject(cachedPermissionPayload).put("physical_activity_pending", true).toString()
        } catch (error: Throwable) {
            physicalPermissionInProgress.set(false)
            JSONObject(cachedPermissionPayload).put("physical_activity_pending", false)
                .put("message", "Не удалось открыть разрешение физической активности.").toString()
        }
    }

    fun requestHealthSourcePermissions(mode: String = "all"): String {
        val requested = when (mode) {
            "steps" -> setOf(healthRepository.stepsReadPermission)
            "run" -> setOf(healthRepository.distanceReadPermission, healthRepository.exerciseReadPermission)
            else -> healthRepository.dataPermissions
        }
        healthSyncLogger.info("permissions", "bridge", "data_permission_requested")
        logDebug("permissions:source:request", mapOf("sdkStatus" to sdkStatus()))
        emitDebugEvent("permissions:source:request", mapOf("sdkStatus" to sdkStatus()))

        val status = sdkStatus()
        if (status != HealthConnectClient.SDK_AVAILABLE) {
            val payload = unavailablePayload(status)
            cachedPermissionPayload = payload
            return payload
        }

        if (!permissionFlowInProgress.compareAndSet(false, true)) {
            return JSONObject(cachedPermissionPayload)
                .put("pending", permissionRequestStage.get() == PermissionRequestStage.DATA)
                .put("message", "Другое системное окно разрешений уже открыто.").toString()
        }
        permissionRequestStage.set(PermissionRequestStage.DATA)
        invalidatePermissionCheck()
        val pendingPayload = JSONObject(cachedPermissionPayload).put("pending", true)
            .put("message", "Проверяем разрешения Health Connect.").toString()
        cachedPermissionPayload = pendingPayload

        bridgeScope.launch {
            try {
                val client = healthClient
                if (client == null) {
                    permissionFlowInProgress.set(false)
                    permissionRequestStage.set(PermissionRequestStage.NONE)
                    refreshPermissionState(notifyJavascript = true, enqueueNativeSync = false)
                    return@launch
                }

                val grantedPermissions = safeGrantedPermissions(client)
                if (grantedPermissions.containsAll(requested)) {
                    permissionFlowInProgress.set(false)
                    permissionRequestStage.set(PermissionRequestStage.NONE)
                    refreshPermissionState(notifyJavascript = true, enqueueNativeSync = true, forceSourceEvidence = true)
                    return@launch
                }

                val intent = PermissionController.createRequestPermissionResultContract()
                    .createIntent(activity, requested - grantedPermissions)
                onLaunchPermissions(intent)
            } catch (error: CancellationException) {
                permissionFlowInProgress.set(false)
                permissionRequestStage.set(PermissionRequestStage.NONE)
                throw error
            } catch (error: Throwable) {
                logError("permissions:source:request:error", error)
                permissionFlowInProgress.set(false)
                permissionRequestStage.set(PermissionRequestStage.NONE)
                refreshPermissionState(notifyJavascript = true, enqueueNativeSync = false)
            }
        }

        return pendingPayload
    }

    fun onPermissionsFlowFinished() {
        val completedStage = permissionRequestStage.getAndSet(PermissionRequestStage.NONE)
        permissionFlowInProgress.set(false)
        healthSyncLogger.info("permissions", "bridge", "permission_flow_finished_callback",
            JSONObject().put("stage", completedStage.name))
        // Invalidate before any asynchronous permission read. A callback is not
        // evidence of granted permissions; refresh with the permission controller.
        refreshPermissionState(notifyJavascript = true, enqueueNativeSync = true, forceSourceEvidence = completedStage == PermissionRequestStage.DATA)
    }

    fun requestBackgroundReadPermission(): String {
        healthSyncLogger.info("permissions", "bridge", "background_permission_requested")
        val supported = healthRepository.isBackgroundReadAvailable()
        if (permissionFlowInProgress.get()) return JSONObject(cachedPermissionPayload)
            .put("message", "Другое системное окно разрешений уже открыто.").toString()
        if (!supported) {
            return backgroundPermissionPayload(false, false, false, "Фоновое чтение не поддерживается устройством.")
        }
        val payload = backgroundPermissionPayload(
            supported = true,
            granted = backgroundReadGrantedFromCache(),
            pending = true,
            message = "Открываем разрешение на фоновое чтение данных.",
        )
        cachedPermissionPayload = payload
        bridgeScope.launch {
            val launched = runCatching { requestBackgroundReadPermissionInternal() }.getOrElse {
                permissionFlowInProgress.set(false)
                permissionRequestStage.set(PermissionRequestStage.NONE)
                false
            }
            if (!launched) {
                refreshPermissionState(notifyJavascript = true, enqueueNativeSync = false)
            }
        }
        return payload
    }

    private suspend fun requestBackgroundReadPermissionInternal(): Boolean {
        if (!healthRepository.isBackgroundReadAvailable()) return false
        val granted = healthRepository.grantedPermissions()
        if (!healthRepository.canReadAnyMetric(granted)) return false
        if (granted.contains(healthRepository.backgroundReadPermission)) {
            refreshPermissionState(notifyJavascript = true, enqueueNativeSync = false)
            return false
        }
        if (!permissionFlowInProgress.compareAndSet(false, true)) return true

        permissionRequestStage.set(PermissionRequestStage.BACKGROUND)
        val intent = PermissionController.createRequestPermissionResultContract()
            .createIntent(activity, setOf(healthRepository.backgroundReadPermission))
        onLaunchPermissions(intent)
        return true
    }

    fun requestNotificationPermission(): String {
        val required = notificationPermissionRequired()
        val granted = notificationPermissionGranted()
        if (!required || granted) {
            return JSONObject(cachedPermissionPayload)
                .put("notification_required", required)
                .put("notification_granted", true)
                .put("notification_pending", false)
                .put("message", if (required) "Разрешение на уведомления уже выдано." else "Разрешение на уведомления не требуется.")
                .toString()
        }
        if (!notificationPermissionInProgress.compareAndSet(false, true)) {
            return JSONObject(cachedPermissionPayload)
                .put("notification_required", true)
                .put("notification_granted", false)
                .put("notification_pending", true)
                .put("message", "Окно разрешения на уведомления уже открыто.")
                .toString()
        }
        healthSyncLogger.info("permissions", "bridge", "notification_permission_requested")
        onLaunchNotificationPermission()
        return JSONObject(cachedPermissionPayload)
            .put("notification_required", true)
            .put("notification_granted", false)
            .put("notification_pending", true)
            .put("message", "Запрашиваем разрешение на уведомления.")
            .toString()
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        notificationPermissionInProgress.set(false)
        healthSyncLogger.info("permissions", "bridge", "notification_permission_result", JSONObject().put("granted", granted))
        emitDebugEvent("permissions:notification_result", mapOf("granted" to granted))
        refreshPermissionState(notifyJavascript = true, enqueueNativeSync = false)
    }

    fun onActivityRecognitionPermissionResult(granted: Boolean) {
        physicalPermissionInProgress.set(false)
        healthSyncLogger.info("permissions", "bridge", "activity_recognition_result", JSONObject().put("granted", granted))
        if (granted && hasNativeSession()) liveStepTracker.start() else liveStepTracker.stop()
        refreshPermissionState(notifyJavascript = true, enqueueNativeSync = true)
        emitDebugEvent("permissions:activity_recognition_result", mapOf("granted" to granted))
    }

    fun onHostResumed() {
        if (hasNativeSession() && isActivityRecognitionGranted()) liveStepTracker.start() else liveStepTracker.stop()
        foregroundSyncEngine.onAppBackground()
        invalidatePermissionCheck()
        emitDebugEvent("host:resumed", mapOf("activityRecognitionGranted" to isActivityRecognitionGranted(), "sdkStatus" to sdkStatus()))
        refreshPermissionState(notifyJavascript = true, enqueueNativeSync = true, forceSourceEvidence = true)
        try { onPrerequisitesJavascript(activityPrerequisitesPayload().toString()) } catch (_: Throwable) {}
        try { onBackgroundReadinessJavascript(backgroundActivityReadinessPayload().toString()) } catch (_: Throwable) {}
    }

    fun onHostStopped() {
        foregroundSyncEngine.onAppBackground()
    }

    fun dispose() {
        liveStepTracker.dispose()
        foregroundSyncEngine.dispose()
        bridgeScope.cancel()
    }

    fun getLiveActivitySnapshot(): String {
        return try {
            liveStepTracker.snapshot(isActivityRecognitionGranted()).toString()
        } catch (error: Throwable) {
            logError("live_ui:read:error", error)
            JSONObject()
                .put("is_live_ui_only", true)
                .put("available", false)
                .put("message", error.message ?: "Не удалось получить live-шаги.")
                .toString()
        }
    }

    fun openHealthConnectSettings(): String {
        val candidates = listOf(
            Intent("androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:${HealthConnectRepository.HEALTH_CONNECT_PACKAGE_NAME}")),
        )
        for (intent in candidates) {
            try {
                activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return JSONObject().put("opened", true).toString()
            } catch (_: ActivityNotFoundException) {
            } catch (_: Throwable) {
            }
        }
        return JSONObject().put("opened", false).toString()
    }

    fun openKnownHealthApp(packageName: String): String {
        val allowedPackages = knownHealthAppPackages().map { it.first }.toSet()
        if (!allowedPackages.contains(packageName)) {
            return JSONObject().put("opened", false).put("message", "Неизвестное приложение здоровья.").toString()
        }
        return try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                activity.startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                activity.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            JSONObject().put("opened", true).toString()
        } catch (_: Throwable) {
            JSONObject().put("opened", false).put("message", "Не удалось открыть приложение.").toString()
        }
    }

    private fun refreshPermissionState(notifyJavascript: Boolean, enqueueNativeSync: Boolean, forceSourceEvidence: Boolean = false, coalesce: Boolean = false) {
        val epoch = synchronized(permissionStateLock) {
            if (coalesce && permissionRefreshRunning) return
            permissionRefreshRunning = true
            permissionRefreshEpoch++
            permissionStateChecked.set(false)
            cachedPermissionPayload = JSONObject(cachedPermissionPayload).put("state_checked", false)
                .put("permission_revision", permissionRefreshEpoch).toString()
            permissionRefreshEpoch
        }
        bridgeScope.launch {
            var checked = true
            val payload = try {
                val status = sdkStatus()
                if (status != HealthConnectClient.SDK_AVAILABLE) {
                    unavailablePayload(status)
                } else {
                    val client = healthClient
                    if (client == null) {
                        checked = false
                        permissionPayload(false, false, false, "Health Connect не инициализировался.")
                    } else {
                        val grantedPermissions = safeGrantedPermissions(client)
                        val dataGranted = grantedPermissions.containsAll(healthRepository.dataPermissions)
                        if (!grantedPermissions.contains(healthRepository.stepsReadPermission)) {
                            stepSourceEvidenceChecked.set(false)
                            stepDataObserved.set(false)
                            distanceDataObserved.set(false)
                            exerciseDataObserved.set(false)
                            detectedStepWriterPackage.set(null)
                            detectedDistanceWriterPackage.set(null)
                            detectedExerciseWriterPackage.set(null)
                        }
                        permissionPayload(
                            available = true,
                            granted = dataGranted,
                            pending = permissionFlowInProgress.get() && permissionRequestStage.get() == PermissionRequestStage.DATA,
                            message = when {
                                dataGranted -> "Разрешения Health Connect получены."
                                healthRepository.canReadAnyMetric(grantedPermissions) -> "Доступна часть показателей Health Connect."
                                else -> "Разрешения Health Connect на шаги, дистанцию и тренировки пока не выданы."
                            },
                            backgroundSupported = healthRepository.isBackgroundReadAvailable(),
                            backgroundGranted = grantedPermissions.contains(healthRepository.backgroundReadPermission),
                            metricPermissions = grantedPermissions,
                        )
                    }
                }
            } catch (error: CancellationException) {
                synchronized(permissionStateLock) { if (epoch == permissionRefreshEpoch) permissionRefreshRunning = false }
                throw error
            } catch (error: Throwable) {
                checked = false
                permissionPayload(false, false, false, error.message ?: "Не удалось проверить состояние Health Connect.")
            }
            val checkedPayload = synchronized(permissionStateLock) {
                if (epoch != permissionRefreshEpoch) return@launch
                permissionRefreshRunning = false
                lastPermissionCheckElapsed = SystemClock.elapsedRealtime()
                permissionStateChecked.set(checked)
                JSONObject(payload).put("state_checked", checked).put("permission_revision", epoch).toString()
                    .also { cachedPermissionPayload = it }
            }
            val permissionState = JSONObject(checkedPayload)
            var metricScopeChanged = false
            if (checked && permissionState.optBoolean("pending", false) != true) {
                val metricScope = "${permissionState.optBoolean("steps_read_granted")}:${permissionState.optBoolean("run_read_granted")}"
                if (metricScope != lastMetricScope) {
                    lastMetricScope = metricScope
                    metricScopeChanged = true
                    foregroundSyncEngine.invalidatePermissionScope()
                }
            }
            if (enqueueNativeSync) {
                val coreReady = checked && !permissionState.optBoolean("pending", false) && permissionState.optBoolean("sync_permission_granted", false)
                if (coreReady && hasNativeSession() && ChallengeWebViewActivity.isInForeground) {
                    foregroundSyncEngine.onAppForeground("app_resume")
                    if (metricScopeChanged) foregroundSyncEngine.requestForegroundSync("permission_scope_changed")
                } else foregroundSyncEngine.onAppBackground()
            }
            if (notifyJavascript) onNotifyJavascript(checkedPayload)
            if (notifyJavascript) {
                runCatching { onPrerequisitesJavascript(activityPrerequisitesPayload(triggerEvidenceRefresh = false).toString()) }
            }
            // Evidence is scheduled only after a confirmed aggregate by the sync callback.
            if (forceSourceEvidence && metricScopeChanged) stepSourceEvidenceChecked.set(false)
        }
    }

    private suspend fun refreshActivitySourceEvidence(force: Boolean = false) {
        if (!force && stepSourceEvidenceChecked.get()) return
        if (!stepSourceEvidenceRefreshInProgress.compareAndSet(false, true)) return
        try {
            val stepOrigins = if (onDeviceStepsSupported()) emptySet() else healthRepository.observedStepDataOrigins()
            val distanceOrigins = healthRepository.observedDistanceDataOrigins()
            val exerciseOrigins = healthRepository.observedExerciseDataOrigins()

            stepSourceEvidenceChecked.set(true)
            stepDataObserved.set(stepOrigins.isNotEmpty())
            distanceDataObserved.set(distanceOrigins.isNotEmpty())
            exerciseDataObserved.set(exerciseOrigins.isNotEmpty())
            detectedStepWriterPackage.set(stepOrigins.firstOrNull())
            detectedDistanceWriterPackage.set(distanceOrigins.firstOrNull())
            detectedExerciseWriterPackage.set(exerciseOrigins.firstOrNull())
            emitDebugEvent(
                "activity_setup:source_evidence",
                mapOf(
                    "on_device_steps_supported" to onDeviceStepsSupported(),
                    "steps_observed" to stepOrigins.isNotEmpty(),
                    "distance_observed" to distanceOrigins.isNotEmpty(),
                    "exercise_observed" to exerciseOrigins.isNotEmpty(),
                    "known_step_provider" to stepOrigins.firstNotNullOfOrNull { origin ->
                        activityProviderPackages().firstOrNull { it.first == origin }?.second
                    },
                ),
            )
        } finally {
            stepSourceEvidenceRefreshInProgress.set(false)
        }
    }

    private suspend fun refreshActivitySourceEvidenceAndNotify(force: Boolean = false) {
        refreshActivitySourceEvidence(force = force)
        runCatching { onPrerequisitesJavascript(activityPrerequisitesPayload(triggerEvidenceRefresh = false).toString()) }
    }

    private suspend fun safeGrantedPermissions(client: HealthConnectClient): Set<String> {
        return try {
            withTimeout(5_000) {
                permissionsMutex.withLock {
                    withContext(Dispatchers.IO) { client.permissionController.getGrantedPermissions() }
                }
            }
        } catch (error: TimeoutCancellationException) {
            throw IOException("Не удалось вовремя проверить разрешения Health Connect.", error)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logError("permissions:getGranted:error", error)
            throw IOException("Не удалось проверить разрешения Health Connect.", error)
        }
    }

    private fun knownHealthAppPackages(): List<Pair<String, String>> = listOf(
        "com.google.android.apps.healthdata" to "Health Connect",
        "com.google.android.apps.fitness" to "Google Fit",
        "com.sec.android.app.shealth" to "Samsung Health",
        "com.huawei.health" to "Huawei Health",
        "com.hihonor.health" to "Honor Health",
        "com.xiaomi.wearable" to "Mi Fitness",
        "com.xiaomi.hm.health" to "Zepp Life",
        "com.huami.watch.hmwatchmanager" to "Zepp",
    )


    private fun activityProviderPackages(): List<Pair<String, String>> = knownHealthAppPackages()
        .filterNot { it.first == HealthConnectRepository.HEALTH_CONNECT_PACKAGE_NAME }

    private fun backgroundActivityReadinessPayload(): JSONObject {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (activityManager == null) {
            return JSONObject()
                .put("platform", "android")
                .put("supported", false)
                .put("restricted", false)
                .put("status", "unknown")
                .put("action_available", true)
        }
        val restricted = activityManager.isBackgroundRestricted
        return JSONObject()
            .put("platform", "android")
            .put("supported", true)
            .put("restricted", restricted)
            .put("status", if (restricted) "restricted" else "ok")
            .put("action_available", true)
    }

    private fun providerActionId(packageName: String): String? = when (packageName) {
        "com.google.android.apps.fitness" -> "google_fit"
        "com.sec.android.app.shealth" -> "samsung_health"
        "com.huawei.health" -> "huawei_health"
        "com.hihonor.health" -> "honor_health"
        "com.xiaomi.wearable" -> "mi_fitness"
        "com.xiaomi.hm.health" -> "zepp_life"
        "com.huami.watch.hmwatchmanager" -> "zepp"
        else -> null
    }

    private fun activityPrerequisitesPayload(@Suppress("UNUSED_PARAMETER") triggerEvidenceRefresh: Boolean = true): JSONObject {
        val status = sdkStatus()
        val hcAvailable = status == HealthConnectClient.SDK_AVAILABLE
        val hcUpdateRequired = status == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
        val onDeviceSteps = onDeviceStepsSupported()
        val installedProviders = JSONArray()
        val providerCatalog = JSONArray()
        var firstInstalledProvider: Pair<String, String>? = null
        for ((packageName, label) in activityProviderPackages()) {
            val installed = isPackageInstalled(packageName)
            val actionId = providerActionId(packageName)
            providerCatalog.put(
                JSONObject()
                    .put("package", packageName)
                    .put("label", label)
                    .put("installed", installed)
                    .put("action_id", actionId ?: JSONObject.NULL)
            )
            if (installed) {
                if (firstInstalledProvider == null) firstInstalledProvider = packageName to label
                installedProviders.put(
                    JSONObject()
                        .put("package", packageName)
                        .put("label", label)
                        .put("action_id", actionId ?: JSONObject.NULL)
                )
            }
        }

        val externalRequired = !onDeviceSteps
        val observedWriter = stepDataObserved.get()
        val knownProviderPrepared = installedProviders.length() > 0
        val stepSourceReady = hcAvailable && (onDeviceSteps || knownProviderPrepared || observedWriter)
        val detectedPackage = detectedStepWriterPackage.get()
        val detectedKnownProvider = detectedPackage?.let { pkg ->
            activityProviderPackages().firstOrNull { it.first == pkg }
        }
        val stepMode = when {
            onDeviceSteps -> "health_connect_on_device"
            observedWriter || knownProviderPrepared -> "external_health_connect_writer"
            else -> "unknown"
        }
        val distanceObserved = distanceDataObserved.get()
        val exerciseObserved = exerciseDataObserved.get()
        val distanceSourceReady = hcAvailable && (distanceObserved || knownProviderPrepared)
        val exerciseSourceReady = hcAvailable && (exerciseObserved || knownProviderPrepared)

        // The evidence callback runs after a confirmed aggregate. Prerequisite
        // inspection must never make an additional provider read.

        val missing = JSONArray()
        if (!hcAvailable) missing.put("health_connect")
        if (hcAvailable && !stepSourceReady) missing.put("step_source")

        return JSONObject()
            .put("platform", "android")
            .put("ready", hcAvailable)
            .put("blocking", !hcAvailable)
            .put("health_connect", JSONObject()
                .put("status", when { hcAvailable -> "available"; hcUpdateRequired -> "install_or_update_required"; else -> "unsupported" })
                .put("available", hcAvailable)
                .put("action_id", if (hcUpdateRequired) "health_connect" else JSONObject.NULL))
            .put("capabilities", JSONObject()
                .put("sdk_int", Build.VERSION.SDK_INT)
                .put("sdk_extension_34", sdkExtension34())
                .put("on_device_steps_supported", onDeviceSteps)
                .put("background_read_supported", healthRepository.isBackgroundReadAvailable()))
            .put("step_source", JSONObject()
                .put("ready", stepSourceReady)
                .put("external_required", externalRequired)
                .put("mode", stepMode)
                .put("evidence_checked", stepSourceEvidenceChecked.get() || onDeviceSteps || knownProviderPrepared)
                .put("data_observed", observedWriter)
                .put("detected_provider", when {
                    detectedKnownProvider != null -> JSONObject()
                        .put("label", detectedKnownProvider.second)
                        .put("known", true)
                    observedWriter -> JSONObject().put("label", "Источник Health Connect").put("known", false)
                    firstInstalledProvider != null -> JSONObject()
                        .put("label", firstInstalledProvider!!.second)
                        .put("known", true)
                    else -> JSONObject.NULL
                }))
            .put("distance_source", JSONObject()
                .put("ready", distanceSourceReady)
                .put("data_capability", hcAvailable)
                .put("data_observed", distanceObserved)
                .put("external_provider_available", knownProviderPrepared)
                .put("detected_provider", detectedDistanceWriterPackage.get() ?: JSONObject.NULL)
                .put("blocking_for_step_onboarding", false))
            .put("exercise_source", JSONObject()
                .put("ready", exerciseSourceReady)
                .put("data_capability", hcAvailable)
                .put("data_observed", exerciseObserved)
                .put("external_provider_available", knownProviderPrepared)
                .put("detected_provider", detectedExerciseWriterPackage.get() ?: JSONObject.NULL)
                .put("blocking_for_step_onboarding", false))
            .put("permissions", JSONObject()
                .put("activity_recognition_required", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                .put("activity_recognition_granted", isActivityRecognitionGranted())
                .put("notification_required", notificationPermissionRequired())
                .put("notification_granted", notificationPermissionGranted())
                .put("background_read_supported", healthRepository.isBackgroundReadAvailable()))
            // Compatibility fields remain diagnostic only; providers.ready now means step capability, not allowlist membership.
            .put("providers", JSONObject()
                .put("ready", stepSourceReady)
                .put("installed", installedProviders)
                .put("catalog", providerCatalog))
            .put("missing", missing)
    }

    private fun knownHealthApps(): JSONArray {
        val array = JSONArray()
        for ((packageName, label) in knownHealthAppPackages()) {
            array.put(JSONObject().put("package", packageName).put("label", label).put("installed", isPackageInstalled(packageName)))
        }
        return array
    }

    private fun isPackageInstalled(packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: Throwable) {
        false
    }

    private fun permissionPayload(
        available: Boolean,
        granted: Boolean,
        pending: Boolean,
        message: String,
        backgroundSupported: Boolean = healthRepository.isBackgroundReadAvailable(),
        backgroundGranted: Boolean = false,
        metricPermissions: Set<String> = if (granted) healthRepository.dataPermissions else emptySet(),
    ): String {
        return JSONObject()
            .put("available", available)
            .put("state_checked", permissionStateChecked.get())
            .put("installation_id", activityInstallationId)
            .put("physical_activity_pending", physicalPermissionInProgress.get())
            .put("background_read_pending", permissionFlowInProgress.get() && permissionRequestStage.get() == PermissionRequestStage.BACKGROUND)
            .put("granted", granted)
            .put("pending", pending)
            .put("message", message)
            .put("physical_activity_granted", isActivityRecognitionGranted())
            .put("health_connect_granted", granted)
            .put("steps_read_granted", metricPermissions.contains(healthRepository.stepsReadPermission))
            .put("run_read_granted", metricPermissions.containsAll(setOf(healthRepository.distanceReadPermission, healthRepository.exerciseReadPermission)))
            .put("sync_permission_granted", available && healthRepository.canReadAnyMetric(metricPermissions))
            .put("health_connect_available", sdkStatus() == HealthConnectClient.SDK_AVAILABLE)
            .put("background_read_supported", backgroundSupported)
            .put("background_read_granted", backgroundGranted)
            .put("notification_required", notificationPermissionRequired())
            .put("notification_granted", notificationPermissionGranted())
            .put("notification_pending", notificationPermissionInProgress.get())
            .put("setup_permissions_ready", available && healthRepository.canReadAnyMetric(metricPermissions))
            .put("known_health_apps", knownHealthApps())
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .toString()
    }


    private fun backgroundPermissionPayload(supported: Boolean, granted: Boolean, pending: Boolean, message: String): String {
        return JSONObject(cachedPermissionPayload)
            .put("background_read_supported", supported)
            .put("background_read_granted", granted)
            .put("background_read_pending", pending)
            .put("message", message)
            .toString()
    }

    private fun backgroundReadGrantedFromCache(): Boolean {
        return try {
            JSONObject(cachedPermissionPayload).optBoolean("background_read_granted", false)
        } catch (_: Throwable) {
            false
        }
    }

    private enum class PermissionRequestStage { NONE, DATA, BACKGROUND }

    private fun healthConnectGrantedFromCache(): Boolean {
        return try {
            JSONObject(cachedPermissionPayload).optBoolean("health_connect_granted", false)
        } catch (_: Throwable) {
            false
        }
    }

    private fun unavailablePayload(sdkStatus: Int): String = permissionPayload(false, false, false, unavailableMessage(sdkStatus))

    private fun unavailableMessage(sdkStatus: Int): String = when (sdkStatus) {
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "Health Connect нужно обновить или установить из Google Play."
        HealthConnectClient.SDK_UNAVAILABLE -> "Health Connect недоступен на этом устройстве."
        else -> "Health Connect сейчас недоступен."
    }

    private fun emitDebugEvent(stage: String, payload: Map<String, Any?> = emptyMap()) {
        val event = JSONObject()
            .put("stage", stage)
            .put("payload", JSONObject.wrap(payload) ?: JSONObject())
            .put("at", Instant.now().toString())
            .toString()
        try { onDebugJavascript(event) } catch (_: Throwable) {}
    }

    private fun logDebug(message: String, extras: Map<String, Any?> = emptyMap()) {
        if (extras.isEmpty()) Log.d(LOG_TAG, message) else Log.d(LOG_TAG, "$message | ${JSONObject.wrap(extras)}")
    }

    private fun logError(message: String, error: Throwable) {
        Log.e(LOG_TAG, "$message | ${error.message}", error)
    }

    companion object {
        private const val LOG_TAG = "GrafitActivitySync"
    }
    override fun invoke(method: String, args: JSONArray): String = when (method) {
            "getHealthSyncLog" -> getHealthSyncLog()
            "clearHealthSyncLog" -> clearHealthSyncLog()
            "shareHealthSyncLog" -> shareHealthSyncLog()
            "getBridgeInfo" -> getBridgeInfo()
            "getActivityPrerequisites" -> getActivityPrerequisites()
            "getBackgroundActivityReadiness" -> getBackgroundActivityReadiness()
            "openBackgroundActivitySettings" -> openBackgroundActivitySettings()
            "getBatteryOptimizationState" -> getBatteryOptimizationState()
            "openBatterySettingsFor" -> openBatterySettingsFor(args.optString(0))
            "performActivityPrerequisiteAction" -> performActivityPrerequisiteAction(args.optString(0))
            "authenticate" -> authenticate(args.optString(0), args.optString(1))
            "clearAuthSession" -> clearAuthSession()
            "refreshAccessToken" -> refreshAccessToken()
            "configureNativeHealthSync" -> configureNativeHealthSync(args.optString(0))
            "clearNativePushRegistration" -> clearNativePushRegistration()
            "resetLiveAnchorFromServer" -> resetLiveAnchorFromServer(args.optString(0), args.optString(1), args.optString(2))
            "triggerNativeHealthSync" -> triggerNativeHealthSync()
            "requestForegroundSync" -> requestForegroundSync(args.optString(0))
            "getPermissionState" -> getPermissionState()
            "requestActivityPermissions" -> requestActivityPermissions()
            "requestPhysicalActivityPermission" -> requestPhysicalActivityPermission()
            "requestHealthSourcePermissions" -> requestHealthSourcePermissions(args.optString(0, "all"))
            "requestBackgroundReadPermission" -> requestBackgroundReadPermission()
            "requestNotificationPermission" -> requestNotificationPermission()
            "getLiveActivitySnapshot" -> getLiveActivitySnapshot()
            "openHealthConnectSettings" -> openHealthConnectSettings()
            "openKnownHealthApp" -> openKnownHealthApp(args.optString(0))
            else -> throw IllegalArgumentException("Unknown bridge method")
    }
}
