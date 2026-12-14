package com.second.risedie.challengeapp.observability

import android.content.Context
import com.second.risedie.challengeapp.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Private, bounded, fixed-code outbox. No Throwable, stack, content, user or device ID is accepted. */
object DiagnosticOutbox {
    private val codes = setOf("native_crash", "native_anr", "render_process_gone", "telemetry_delivery_failed", "heartbeat", "foreground_ready", "render_recovered", "render_unresponsive", "render_system_evicted", "main_frame_failed", "main_frame_recovered")
    private val session = UUID.randomUUID().toString()
    @Synchronized fun record(context: Context, code: String, occurredAt: Long = System.currentTimeMillis() / 1000) {
        if (!BuildConfig.GRAFIT_TELEMETRY_ENABLED || code !in codes) return
        runCatching {
            val items = read(context).toMutableList()
            if (items.count { it.optString("code") == code } >= 5) return
            items.add(JSONObject().put("id", UUID.randomUUID().toString()).put("code", code)
                .put("at", occurredAt).put("platform", "android")
                .put("session", session).put("build", BuildConfig.VERSION_CODE))
            write(context, items.takeLast(64))
        }
    }
    @Synchronized fun read(context: Context): List<JSONObject> = runCatching {
        val raw = context.getSharedPreferences("ops_diagnostics_v50", Context.MODE_PRIVATE).getString("outbox", "[]")!!
        if (raw.length > 32768) return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }.filter {
            it.optString("code") in codes && it.optLong("at") > System.currentTimeMillis()/1000 - 172800
        }.takeLast(64).map {
            JSONObject().put("id", it.getString("id")).put("code", it.getString("code"))
                .put("at", it.getLong("at")).put("platform", "android").also { row ->
                    if (it.has("session")) row.put("session", it.getString("session"))
                    if (it.has("build")) row.put("build", it.getInt("build"))
                }
        }
    }.getOrDefault(emptyList())
    @Synchronized fun acknowledge(context: Context, ids: Set<String>) = write(context, read(context).filter { it.optString("id") !in ids })
    private fun write(context: Context, rows: List<JSONObject>) {
        check(context.getSharedPreferences("ops_diagnostics_v50", Context.MODE_PRIVATE).edit()
            .putString("outbox", JSONArray(rows).toString()).commit()) { "diagnostic_persist_failed" }
    }
}
