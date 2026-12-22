package com.second.risedie.challengeapp.sync

import android.content.Context
import com.second.risedie.challengeapp.security.NativeAuthSession
import com.second.risedie.challengeapp.health.LiveStepTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Owns only foreground scheduling, concurrency and WebView event delivery. */
class ForegroundHealthSyncEngine(
    context: Context,
    @Suppress("UNUSED_PARAMETER") private val liveStepTracker: LiveStepTracker,
    private val emitSyncEvent: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val coordinator = HealthSyncCoordinator(appContext)
    private val logger = HealthSyncLogger(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val syncRequested = AtomicBoolean(false)
    @Volatile private var activeRequestId: String? = null

    @Volatile private var foreground = false
    @Volatile private var loopJob: Job? = null
    @Volatile private var receiptPollJob: Job? = null
    private var receiptPollBatchId = 0L
    private var receiptPollAttempts = 0

    fun configure(token: String, apiBase: String, sourceId: Long) {
        val previous = HealthSyncConfigStore(appContext).load()
        if (previous?.sourceId != sourceId) appStartRequested.set(false)
        coordinator.configure(token, apiBase, sourceId)
    }

    fun requestForegroundSync(reason: String): JSONObject {
        val normalizedReason = reason.ifBlank { "manual_refresh" }
        val requestId = UUID.randomUUID().toString()
        if (mutex.isLocked || !syncRequested.compareAndSet(false, true)) {
            val existing = activeRequestId
            logger.info(requestId, COMPONENT, "sync_joined_existing", JSONObject()
                .put("reason", normalizedReason).put("active_request_id", existing ?: JSONObject.NULL))
            return if (existing != null) JSONObject().put("queued", true).put("joined_existing", true)
                .put("reason", normalizedReason).put("request_id", existing)
            else JSONObject().put("queued", false).put("type", "skipped_already_running")
                .put("success", false).put("fresh", false)
                .put("reason", normalizedReason).put("request_id", requestId)
        }
        if (normalizedReason == "app_start" && !appStartRequested.compareAndSet(false, true)) {
            syncRequested.set(false)
            logger.info(requestId, COMPONENT, "sync_skipped_duplicate_app_start")
            return JSONObject()
                .put("queued", false)
                .put("type", "skipped_duplicate_app_start")
                .put("success", true)
                .put("fresh", false)
                .put("request_id", requestId)
                .put("reason", normalizedReason)
                .put("message", "App-start sync already requested in this process")
                .put("synced_at", Instant.now().toString())
        }
        activeRequestId = requestId
        logger.info(requestId, COMPONENT, "sync_queued", JSONObject().put("reason", normalizedReason))
        scope.launch {
            try { syncNowForeground(normalizedReason, requestId) }
            finally { syncRequested.set(false) }
        }
        return JSONObject()
            .put("queued", true)
            .put("request_id", requestId)
            .put("reason", normalizedReason)
    }

    fun invalidatePermissionScope() {
        appStartRequested.set(false)
        HealthSyncCadence(appContext).invalidateReadScope()
    }

    fun onAppForeground(reason: String = "app_resume") {
        val wasForeground = foreground
        foreground = true
        logger.info("lifecycle", COMPONENT, "app_foreground", JSONObject().put("reason", reason))
        startForegroundLoop()
        if (!wasForeground) requestForegroundSync(reason)
    }

    fun onAppBackground() {
        foreground = false
        loopJob?.cancel()
        loopJob = null
        receiptPollJob?.cancel()
        receiptPollJob = null
        receiptPollBatchId = 0L
        receiptPollAttempts = 0
        logger.info("lifecycle", COMPONENT, "app_background")
    }

    fun cancelSession() {
        onAppBackground()
        scope.coroutineContext.cancelChildren()
        appStartRequested.set(false)
        syncRequested.set(false)
        activeRequestId = null
    }

    fun dispose() {
        onAppBackground()
        scope.cancel()
    }

    fun startForegroundLoop() {
        if (loopJob?.isActive == true) return
        foreground = true
        logger.info("foreground_loop", COMPONENT, "loop_started")
        loopJob = scope.launch {
            while (isActive && foreground) {
                val delayMs = nextForegroundLoopDelayMs()
                logger.info("foreground_loop", COMPONENT, "loop_waiting", JSONObject().put("delay_ms", delayMs))
                delay(delayMs)
                if (!foreground) break
                if (mutex.isLocked || syncRequested.get()) {
                    val payload = JSONObject()
                        .put("type", "skipped_already_running")
                        .put("reason", "foreground_loop")
                        .put("synced_at", Instant.now().toString())
                    logger.warn("foreground_loop", COMPONENT, "sync_skipped_already_running")
                    emit(payload)
                    continue
                }
                syncNowForeground("foreground_loop", UUID.randomUUID().toString())
            }
            logger.info("foreground_loop", COMPONENT, "loop_stopped")
        }
    }

    suspend fun syncNowForeground(
        reason: String,
        requestId: String = UUID.randomUUID().toString(),
    ): JSONObject = mutex.withLock {
        activeRequestId = requestId
        try {
        val sessionGeneration = NativeAuthSession.sessionGeneration()
        val expectedSourceId = HealthSyncConfigStore(appContext).load()?.sourceId
        emit(JSONObject()
            .put("type", "started")
            .put("request_id", requestId)
            .put("reason", reason)
            .put("synced_at", Instant.now().toString()))

        val result = try {
            withTimeout(SYNC_TIMEOUT_MS) { coordinator.sync(reason, requestId) }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            logger.error(requestId, COMPONENT, "sync_timeout", error, JSONObject().put("reason", reason))
            JSONObject()
                .put("type", "timeout")
                .put("success", false)
                .put("fresh", false)
                .put("request_id", requestId)
                .put("reason", reason)
                .put("message", "Foreground sync timeout")
                .put("synced_at", Instant.now().toString())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logger.error(requestId, COMPONENT, "sync_failed", error, JSONObject().put("reason", reason))
            JSONObject()
                .put("type", "failed")
                .put("success", false)
                .put("fresh", false)
                .put("request_id", requestId)
                .put("reason", reason)
                .put("message", error.message ?: error.javaClass.simpleName)
                .put("synced_at", Instant.now().toString())
        }
        if (sessionGeneration != NativeAuthSession.sessionGeneration()) return@withLock JSONObject().put("type", "session_changed").put("fresh", false)
        if (expectedSourceId != HealthSyncConfigStore(appContext).load()?.sourceId) {
            appStartRequested.set(false)
            val changed = JSONObject().put("type", "source_changed").put("success", false)
                .put("fresh", false).put("request_id", requestId).put("reason", reason)
                .put("source_id", expectedSourceId ?: JSONObject.NULL)
            emit(changed)
            return@withLock changed
        }
        if (normalizedRetryNeeded(reason, result)) appStartRequested.set(false)
        if (result.optBoolean("fresh", false)) {
            setLastSuccessfulSyncAt(Instant.now())
            logger.info(requestId, COMPONENT, "last_success_persisted")
        }
        emit(result)
        scheduleReceiptPoll(result)
        result
        } finally {
            activeRequestId = null
        }
    }

    private fun scheduleReceiptPoll(result: JSONObject) {
        receiptPollJob?.cancel()
        receiptPollJob = null
        val batchId = result.optLong("aggregate_batch_id", 0L)
        if (!foreground || result.optString("type") !in setOf("queued", "partial_sync") || batchId <= 0L) {
            receiptPollBatchId = 0L
            receiptPollAttempts = 0
            return
        }
        if (batchId != receiptPollBatchId) {
            receiptPollBatchId = batchId
            receiptPollAttempts = 0
        }
        val interval = maxOf((15_000L shl receiptPollAttempts.coerceIn(0, 3)).coerceAtMost(120_000L), result.optLong("retry_after_ms", 0L))
        receiptPollAttempts = (receiptPollAttempts + 1).coerceAtMost(3)
        val generation = NativeAuthSession.sessionGeneration()
        val sourceId = HealthSyncConfigStore(appContext).load()?.sourceId
        receiptPollJob = scope.launch {
            delay(interval)
            if (foreground && generation == NativeAuthSession.sessionGeneration() &&
                sourceId != null && HealthSyncConfigStore(appContext).load()?.sourceId == sourceId) {
                requestForegroundSync("receipt_poll")
            }
        }
    }

    private fun normalizedRetryNeeded(reason: String, result: JSONObject): Boolean =
        reason == "app_start" && !result.optBoolean("fresh", false)

    private fun setLastSuccessfulSyncAt(value: Instant) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SUCCESS, value.toString())
            .apply()
    }

    private fun nextForegroundLoopDelayMs(): Long = FOREGROUND_LOOP_INTERVAL_MS

    private fun emit(payload: JSONObject) = emitSyncEvent(payload.toString())

    companion object {
        private val appStartRequested = AtomicBoolean(false)
        private const val COMPONENT = "foreground_engine"
        private const val PREFS = "grafit_native_health_sync"
        private const val KEY_LAST_SUCCESS = "last_successful_foreground_sync_at"
        private const val SYNC_TIMEOUT_MS = 90_000L
        private const val FOREGROUND_LOOP_INTERVAL_MS = 120_000L
    }
}
