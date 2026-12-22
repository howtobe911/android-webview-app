package com.second.risedie.challengeapp.sync

import org.json.JSONObject
import java.io.IOException

/** Queue completion and full per-metric confirmation are different facts. */
internal object AggregateReceiptVerifier {
    private val metrics = setOf("steps", "meters", "run_duration")
    private val confirmed = setOf("accepted", "duplicate")
    private val allowed = confirmed + setOf("superseded", "unconfirmed", "partial", "pending", "rejected")

    data class Proof(val status: String, val metricResults: Map<String, String> = emptyMap(), val version: Int = 0) {
        fun complete(scope: String): Boolean {
            val required = when (scope) {
                "true:false" -> setOf("steps")
                "false:true" -> setOf("meters", "run_duration")
                "true:true" -> metrics
                else -> emptySet()
            }
            return status == "processed" && version == 1 && required.isNotEmpty() &&
                required.all { metricResults[it] in confirmed }
        }
        fun hasConfirmedMetric(): Boolean = version == 1 && metricResults.values.any { it in confirmed }
        // Terminal transport without full evidence must not suppress a new
        // aggregate after the normal provider cadence, including after detail resolution.
        fun cadenceStatus(scope: String): String = if (status == "processed" && !complete(scope)) "partial" else status
        fun toJson(): JSONObject = JSONObject(metricResults)
    }

    fun proof(data: JSONObject?, batchId: Long, sourceId: Long, serverDay: String): Proof {
        if (data == null || batchId <= 0L || sourceId <= 0L ||
            data.optLong("batch_id") != batchId || data.optLong("source_id") != sourceId ||
            data.optString("kind") != "health_connect_aggregate" || data.optString("server_day") != serverDay ||
            !data.optBoolean("source_active", false)) throw IOException("Aggregate receipt identity is not proven")
        val status = data.optString("processing_status", "processing").takeIf {
            it in setOf("processing", "processed", "detail_pending", "rejected", "failed", "legacy_unknown")
        } ?: "processing"
        val outcomes = data.optJSONObject("metric_results")
        val version = if (data.optInt("metric_proof_version") == 1 && outcomes != null) 1 else 0
        val results = if (version == 1 && outcomes != null) metrics.mapNotNull { metric ->
            outcomes.optString(metric).takeIf { it in allowed }?.let { metric to it }
        }.toMap() else emptyMap()
        return Proof(status, results, version)
    }

    // Outbox transport handling intentionally does not mean full readiness.
    fun status(data: JSONObject?, batchId: Long, sourceId: Long, serverDay: String): String =
        proof(data, batchId, sourceId, serverDay).status
}
