package com.second.risedie.challengeapp.observability

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.second.risedie.challengeapp.BuildConfig
import com.second.risedie.challengeapp.security.SecureCredentialStore
import com.second.risedie.challengeapp.security.TrustedWebOrigin
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class DiagnosticWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (!BuildConfig.GRAFIT_TELEMETRY_ENABLED) return Result.success()
        val token = runCatching { SecureCredentialStore(applicationContext).readAccessToken() }.getOrNull()
            ?: return Result.success() // Expected when logged out; periodic task retries after login.
        val origin = TrustedWebOrigin.canonicalOrigin(BuildConfig.APP_WEB_URL) ?: return Result.failure()
        DiagnosticOutbox.record(applicationContext, "heartbeat")
        val events = DiagnosticOutbox.read(applicationContext).take(20)
        if (events.isEmpty()) return Result.success()
        var connection: HttpURLConnection? = null
        return try {
            connection = URL("$origin/api/v1/ops/client-events").openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5000; connection.readTimeout = 5000
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            val bytes = JSONObject().put("events", JSONArray(events)).toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            if (connection.responseCode in setOf(401, 403, 404)) return Result.success()
            check(connection.responseCode == 200)
            val raw = connection.inputStream.use { stream ->
                val result = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (result.size() <= 8192) {
                    val count = stream.read(buffer, 0, minOf(buffer.size, 8193 - result.size()))
                    if (count < 0) break
                    result.write(buffer, 0, count)
                }
                result.toByteArray()
            }
            check(raw.size <= 8192)
            val accepted = JSONObject(String(raw, Charsets.UTF_8)).getJSONArray("accepted")
            val ids = (0 until accepted.length()).map { accepted.getString(it) }.toSet()
            check(events.all { it.getString("id") in ids })
            DiagnosticOutbox.acknowledge(applicationContext, ids)
            Result.success()
        } catch (_: Exception) {
            DiagnosticOutbox.record(applicationContext, "telemetry_delivery_failed")
            if (runAttemptCount >= 5) Result.success() else Result.retry()
        } finally { connection?.disconnect() }
    }
}
