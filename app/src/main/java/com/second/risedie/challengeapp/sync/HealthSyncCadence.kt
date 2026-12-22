package com.second.risedie.challengeapp.sync

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.security.MessageDigest

/** Shared, session-scoped read cadence and aggregate heartbeat for every sync entry point. */
internal class HealthSyncCadence(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(
        HealthSyncConfigStore.PREFS, Context.MODE_PRIVATE,
    ))

    fun readIsRecent(sourceId: Long, serverDay: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        matches("last_read", sourceId, serverDay) && elapsedUnder("last_read", READ_INTERVAL_MS, nowMs)

    fun noteRead(sourceId: Long, serverDay: String, aggregateRecords: JSONArray?, nowMs: Long = System.currentTimeMillis()) {
        val signature = aggregateRecords?.let { fingerprint(it) }
        prefs.edit().putLong("last_read_source", sourceId).putString("last_read_day", serverDay)
            .putLong("last_read_ms", nowMs).putString("last_read_fingerprint", signature).apply()
    }

    // Device-local authorization changes allow a new measurement immediately,
    // without clearing earlier server receipts or disabling the normal quota guard.
    fun invalidateReadScope() {
        prefs.edit().remove("permission_scope").remove("last_read_ms").remove("last_read_fingerprint").apply()
    }

    fun updatePermissionScope(sourceId: Long, steps: Boolean, run: Boolean) {
        val scope = "$sourceId:$steps:$run"
        if (prefs.getString("permission_scope", null) != scope) {
            prefs.edit().putString("permission_scope", scope).remove("last_read_ms").remove("last_read_fingerprint").apply()
        }
    }

    data class AggregateReceipt(val batchId: Long, val status: String)

    // The local receipt must correspond to the most recent current-window read.
    // Once a scope changes, its fingerprint is cleared and the old receipt cannot
    // be used as evidence until another read yields the same metric fingerprint.
    fun currentReadReceipt(sourceId: Long, serverDay: String): AggregateReceipt? {
        val signature = prefs.getString("last_read_fingerprint", null) ?: return null
        if (!matches("last_read", sourceId, serverDay)) return null
        return receiptForFingerprint(sourceId, serverDay, signature)
    }

    fun receiptForRecords(sourceId: Long, serverDay: String, records: JSONArray): AggregateReceipt? =
        fingerprint(records)?.let { receiptForFingerprint(sourceId, serverDay, it) }

    private fun receiptForFingerprint(sourceId: Long, serverDay: String, signature: String): AggregateReceipt? {
        if (!matches("last_batch", sourceId, serverDay) ||
            prefs.getString("last_batch_fingerprint", null) != signature) return null
        val id = prefs.getLong("last_batch_id", 0L)
        if (id <= 0L) return null
        return AggregateReceipt(id, prefs.getString("last_batch_status", "processing") ?: "processing")
    }

    fun refreshReceiptStatus(sourceId: Long, serverDay: String, batchId: Long, status: String) {
        if (!matches("last_batch", sourceId, serverDay) || prefs.getLong("last_batch_id", 0L) != batchId) return
        if (status !in setOf("processing", "processed", "detail_pending", "rejected", "failed", "legacy_unknown", "partial")) return
        prefs.edit().putString("last_batch_status", status).apply()
    }

    fun detailPollIsRecent(sourceId: Long, serverDay: String): Boolean =
        matches("detail_poll", sourceId, serverDay) && elapsedUnder("detail_poll", READ_INTERVAL_MS, System.currentTimeMillis())

    fun noteDetailPoll(sourceId: Long, serverDay: String) {
        prefs.edit().putLong("detail_poll_source", sourceId).putString("detail_poll_day", serverDay)
            .putLong("detail_poll_ms", System.currentTimeMillis()).apply()
    }

    fun aggregateIsRecent(
        sourceId: Long,
        serverDay: String,
        records: JSONArray,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = matches("last_batch", sourceId, serverDay) &&
        fingerprint(records) != null && prefs.getString("last_batch_fingerprint", null) == fingerprint(records) &&
        receiptForRecords(sourceId, serverDay, records) != null && prefs.getString("last_batch_status", null) in setOf("processing", "processed", "detail_pending") &&
        elapsedUnder("last_batch", HEARTBEAT_INTERVAL_MS, nowMs)

    fun aggregateWasProcessed(sourceId: Long, serverDay: String, records: JSONArray): Boolean =
        matches("last_batch", sourceId, serverDay) &&
            prefs.getString("last_batch_fingerprint", null) == fingerprint(records) &&
            prefs.getString("last_batch_status", null) == "processed"

    fun aggregateStatus(sourceId: Long, serverDay: String, records: JSONArray): String =
        if (matches("last_batch", sourceId, serverDay) &&
            prefs.getString("last_batch_fingerprint", null) == fingerprint(records)) {
            prefs.getString("last_batch_status", null) ?: "not_posted"
        } else "not_posted"

    fun recentProcessedRead(sourceId: Long, serverDay: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        readIsRecent(sourceId, serverDay, nowMs) && matches("last_batch", sourceId, serverDay) &&
            prefs.getString("last_read_fingerprint", null) != null &&
            prefs.getString("last_read_fingerprint", null) == prefs.getString("last_batch_fingerprint", null) &&
            prefs.getString("last_batch_status", null) == "processed"

    fun dayCloseIsRecent(sourceId: Long, activityDate: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        matches("day_close_read", sourceId, activityDate) &&
            elapsedUnder("day_close_read", HEARTBEAT_INTERVAL_MS, nowMs)

    fun noteDayCloseRead(sourceId: Long, activityDate: String, nowMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong("day_close_read_source", sourceId)
            .putString("day_close_read_day", activityDate)
            .putLong("day_close_read_ms", nowMs).apply()
    }

    fun noteReceipt(sourceId: Long, serverDay: String, records: JSONArray, status: String, batchId: Long) {
        if (status !in setOf("processing", "processed", "detail_pending")) return
        val signature = fingerprint(records) ?: return
        prefs.edit().putLong("last_batch_source", sourceId).putString("last_batch_day", serverDay)
            .putString("last_batch_fingerprint", signature).putString("last_batch_status", status)
            .putLong("last_batch_id", batchId).putLong("last_batch_ms", System.currentTimeMillis()).apply()
    }

    /** Update a persisted 202 receipt after outbox replay, without treating 202 as processing success. */
    fun updateReceiptStatus(sourceId: Long, serverDay: String, records: JSONArray, status: String, batchId: Long? = null) {
        if (status !in setOf("processed", "detail_pending", "failed", "rejected", "partial")) return
        if (!matches("last_batch", sourceId, serverDay) ||
            prefs.getString("last_batch_fingerprint", null) != fingerprint(records) ||
            (batchId != null && prefs.getLong("last_batch_id", 0L) != batchId)) return
        prefs.edit().putString("last_batch_status", status).apply()
    }

    private fun matches(prefix: String, sourceId: Long, day: String): Boolean =
        prefs.getLong("${prefix}_source", -1L) == sourceId &&
            prefs.getString("${prefix}_day", null) == day

    private fun elapsedUnder(prefix: String, limitMs: Long, nowMs: Long): Boolean {
        val previous = prefs.getLong("${prefix}_ms", 0L)
        val elapsed = nowMs - previous
        return previous > 0L && elapsed in 0 until limitMs
    }

    private fun fingerprint(records: JSONArray): String? {
        val values = ArrayList<String>(records.length())
        for (index in 0 until records.length()) {
            val record = records.optJSONObject(index) ?: continue
            val kind = record.optString("metric_type")
            if (kind !in setOf("steps", "meters", "run_duration") || !record.has("value")) continue
            // Ignore recorded_to/generated_at: each HC snapshot has different timestamps.
            values.add("${record.optString("activity_type")}:$kind:${record.opt("value")}")
        }
        if (values.isEmpty()) return null
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(values.sorted().joinToString("|").toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val READ_INTERVAL_MS = 2 * 60_000L
        const val HEARTBEAT_INTERVAL_MS = 15 * 60_000L
    }
}
