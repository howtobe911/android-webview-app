package com.second.risedie.challengeapp.sync

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class HealthReceiptRecoveryTest {
    private val day = "2026-12-22"
    private fun receipt(status: String = "processed") = JSONObject()
        .put("batch_id", 77L).put("source_id", 19L).put("kind", "health_connect_aggregate")
        .put("server_day", day).put("source_active", true).put("processing_status", status)

    @Test fun exactIdentityRequiredForProcessedReceipt() {
        assertEquals("processed", AggregateReceiptVerifier.status(receipt(), 77L, 19L, day))
        for ((key, wrong) in listOf("batch_id" to 78L, "source_id" to 3L, "kind" to "activity_detail_windows",
            "server_day" to "2026-12-21", "source_active" to false)) {
            assertThrows(IOException::class.java) {
                AggregateReceiptVerifier.status(receipt().put(key, wrong), 77L, 19L, day)
            }
        }
        assertThrows(IOException::class.java) {
            AggregateReceiptVerifier.status(JSONObject().put("processing_status", "processed"), 77L, 19L, day)
        }
    }

    @Test fun nonTerminalAndRejectedReceiptsNeverBecomeProcessed() {
        for (status in listOf("processing", "detail_pending", "rejected", "failed", "legacy_unknown")) {
            assertEquals(status, AggregateReceiptVerifier.status(receipt(status), 77L, 19L, day))
        }
        assertEquals("processing", AggregateReceiptVerifier.status(receipt("accepted"), 77L, 19L, day))
    }

    @Test fun allGrantedMetricsMustBeProvenIndependently() {
        val steps = JSONObject().put("steps", "accepted")
        val proof = AggregateReceiptVerifier.proof(receipt().put("metric_proof_version", 1).put("metric_results", steps), 77L, 19L, day)
        assertTrue(proof.complete("true:false"))
        assertFalse(proof.complete("true:true"))
        assertFalse(proof.complete("false:true"))
        assertFalse(proof.complete("false:false"))
        assertEquals("partial", proof.cadenceStatus("true:true"))
        for (disallowed in listOf("rejected", "pending", "partial", "superseded", "unconfirmed", "unknown")) {
            val mixed = AggregateReceiptVerifier.proof(receipt().put("metric_proof_version", 1)
                .put("metric_results", JSONObject().put("steps", "accepted").put("meters", disallowed).put("run_duration", "duplicate")), 77L, 19L, day)
            assertFalse(mixed.complete("true:true"))
            assertTrue(mixed.hasConfirmedMetric())
        }
        val run = JSONObject().put("meters", "duplicate").put("run_duration", "accepted")
        val all = AggregateReceiptVerifier.proof(receipt().put("metric_proof_version", 1).put("metric_results", run.put("steps", "accepted")), 77L, 19L, day)
        assertTrue(all.complete("true:true"))
        assertTrue(all.complete("false:true"))
        assertFalse(AggregateReceiptVerifier.proof(receipt(), 77L, 19L, day).complete("true:false"))
        assertFalse(AggregateReceiptVerifier.proof(receipt("detail_pending").put("metric_proof_version", 1).put("metric_results", run), 77L, 19L, day).complete("true:true"))
    }

    @Test fun partialReceiptDoesNotSuppressNextAggregateRead() {
        val cadence = HealthSyncCadence(memoryPrefs())
        val data = records(12)
        cadence.noteRead(19L, day, data)
        cadence.noteReceipt(19L, day, data, "processing", 77L)
        cadence.refreshReceiptStatus(19L, day, 77L, "partial")
        assertTrue(cadence.readIsRecent(19L, day))
        assertFalse(cadence.aggregateIsRecent(19L, day, data))
        assertFalse(cadence.recentProcessedRead(19L, day))
        assertEquals("partial", cadence.currentReadReceipt(19L, day)?.status)
    }

    private fun records(n: Long) = JSONArray().put(JSONObject().put("activity_type","walk").put("metric_type","steps").put("value",n))

    @Test fun pendingReceiptCanResolveImmediatelyWithoutWaitingForHeartbeatOrReadingAgain() {
        val prefs = memoryPrefs()
        val cadence = HealthSyncCadence(prefs)
        val data = records(12)
        cadence.updatePermissionScope(19L, true, false)
        cadence.noteRead(19L, day, data)
        cadence.noteReceipt(19L, day, data, "detail_pending", 77L)
        assertTrue(cadence.aggregateIsRecent(19L, day, data))
        assertTrue(cadence.readIsRecent(19L, day))
        assertEquals(77L, cadence.currentReadReceipt(19L, day)?.batchId)
        assertFalse(cadence.recentProcessedRead(19L, day))
        cadence.refreshReceiptStatus(19L, day, 78L, "processed")
        cadence.refreshReceiptStatus(3L, day, 77L, "processed")
        cadence.refreshReceiptStatus(19L, "2026-12-21", 77L, "processed")
        assertFalse(cadence.recentProcessedRead(19L, day))
        cadence.refreshReceiptStatus(19L, day, 77L, "processed")
        // Recreate coordinator/cadence after process-local state loss.
        assertTrue(HealthSyncCadence(prefs).recentProcessedRead(19L, day))
    }

    @Test fun changedPermissionScopeAndNewReadCannotReuseUnrelatedReceipt() {
        val cadence = HealthSyncCadence(memoryPrefs())
        cadence.updatePermissionScope(19L, true, false)
        cadence.noteRead(19L, day, records(12))
        cadence.noteReceipt(19L, day, records(12), "processed", 77L)
        assertTrue(cadence.recentProcessedRead(19L, day))
        cadence.updatePermissionScope(19L, true, true)
        assertNull(cadence.currentReadReceipt(19L, day))
        assertFalse(cadence.readIsRecent(19L, day))
        cadence.noteRead(19L, day, records(24))
        assertNull(cadence.currentReadReceipt(19L, day))
        assertFalse(cadence.recentProcessedRead(19L, day))
    }

    /** In-memory SharedPreferences interface; no Android runtime or timing sleeps. */
    private fun memoryPrefs(): SharedPreferences {
        val state = mutableMapOf<String, Any?>()
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putLong", "putString" -> { state[args!![0] as String] = args[1]; editor }
                "remove" -> { state.remove(args!![0] as String); editor }
                "apply" -> null
                "commit" -> true
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getLong", "getString" -> state[args!![0] as String] ?: args[1]
                "edit" -> editor
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences
    }
}
